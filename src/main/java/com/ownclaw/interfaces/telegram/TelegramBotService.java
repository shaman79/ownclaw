package com.ownclaw.interfaces.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownclaw.agent.AgentContext;
import com.ownclaw.agent.TaskChat;
import com.ownclaw.config.OwnClawConfig;
import com.ownclaw.config.SetupWizardService;
import com.ownclaw.conversation.ConversationService;
import com.ownclaw.core.ResultDelivery;
import com.ownclaw.core.TaskQueue;
import com.ownclaw.core.UserMessage;
import com.ownclaw.interfaces.CommandHandler;
import com.ownclaw.observability.ChatStatusEmitter;
import com.ownclaw.observability.DebugSessionService;
import com.ownclaw.skillrunner.SkillInteractionHandler;
import com.ownclaw.users.UserRepository;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Telegram bot that uses the HTTP Bot API directly (no heavy SDK).
 * Long-polls for updates and routes messages through the TaskQueue.
 */
@Service
public class TelegramBotService {

    private static final Logger log = LoggerFactory.getLogger(TelegramBotService.class);

    private final OwnClawConfig.Telegram config;
    private final TaskQueue taskQueue;
    private final UserRepository userRepo;
    private final ChatStatusEmitter statusEmitter;
    private final ConversationService conversationService;
    private final SkillInteractionHandler interactionHandler;
    private final CommandHandler commandHandler;
    private final DebugSessionService debugService;
    private final ObjectMapper mapper;
    private final OkHttpClient httpClient;

    /** What the bot does now, for /status and /setup: whether it is really polling, not what is configured. */
    public enum State {
        OFF("off"),
        CONNECTING("connecting"),
        POLLING("polling"),
        FAILING("not polling: the last try failed, trying again"),
        REFUSED("off: Telegram refused the bot token");

        private final String text;

        State(String text) {
            this.text = text;
        }

        public String text() {
            return text;
        }
    }

    private volatile State state = State.OFF;
    /** The poller at work; null while the bot is stopped. A poller that is no longer this one ends. */
    private volatile Thread poller;
    /** The poller's call under way, which waits up to 30 s for messages: a stop ends it at once. */
    private volatile Call pollerCall;
    /** Held by a poller while it runs: after a restart the new one begins when the old one has ended. */
    private final Object onePoller = new Object();
    /** Between two tries of what failed. A test waits less. */
    long retryMillis = 5000;
    private long lastUpdateId = 0;

    /** Maps Telegram chatId → userId for users that have interacted. */
    private final Map<String, Long> userChatIds = new ConcurrentHashMap<>();

    /**
     * Every message to Telegram is sent from this one thread, in the order it was handed over. A
     * wait Telegram asks for, or a retry after a failure, holds up the messages behind it and
     * nothing else. The sends used to run on the thread that asked for them: a status on the
     * thread of the task that emitted it, a result on the task queue's worker -- which slept out
     * every retry_after while all agent work, the web chat's included, waited on Telegram.
     */
    private final ExecutorService outbox = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "telegram-outbox");
        t.setDaemon(true);
        return t;
    });
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired
    public TelegramBotService(OwnClawConfig ownClawConfig, TaskQueue taskQueue,
                              UserRepository userRepo,
                              ChatStatusEmitter statusEmitter, ObjectMapper mapper,
                              ConversationService conversationService,
                              SkillInteractionHandler interactionHandler,
                              SetupWizardService setupWizard,
                              CommandHandler commandHandler,
                              DebugSessionService debugService,
                              org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this(ownClawConfig, taskQueue, userRepo, statusEmitter, mapper, conversationService,
                interactionHandler, setupWizard, commandHandler, debugService, jdbc,
                new OkHttpClient.Builder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(35, TimeUnit.SECONDS) // long poll timeout + buffer
                        .build());
    }

    /** With the HTTP client given: a test's, which answers for Telegram. */
    @SuppressWarnings("unused") // setupWizard injected to guarantee applyOverrides() runs first
    TelegramBotService(OwnClawConfig ownClawConfig, TaskQueue taskQueue,
                       UserRepository userRepo,
                       ChatStatusEmitter statusEmitter, ObjectMapper mapper,
                       ConversationService conversationService,
                       SkillInteractionHandler interactionHandler,
                       SetupWizardService setupWizard,
                       CommandHandler commandHandler,
                       DebugSessionService debugService,
                       org.springframework.jdbc.core.JdbcTemplate jdbc,
                       OkHttpClient httpClient) {
        this.jdbc = jdbc;
        this.config = ownClawConfig.getTelegram();
        this.taskQueue = taskQueue;
        this.userRepo = userRepo;
        this.statusEmitter = statusEmitter;
        this.conversationService = conversationService;
        this.interactionHandler = interactionHandler;
        this.commandHandler = commandHandler;
        this.debugService = debugService;
        this.mapper = mapper;
        this.httpClient = httpClient;
    }

    /**
     * Start the bot: its poller checks the token until Telegram has answered for it, then polls. The
     * token used to be checked once, here: a server up before its router, after a power cut, had
     * no bot until the next restart.
     */
    @PostConstruct
    public synchronized void start() {
        if (!config.isEnabled()) {
            log.info("Telegram bot disabled in config");
            return;
        }

        String token = config.getBotToken();
        if (token == null || token.isBlank()) {
            log.warn("Telegram bot token not configured — bot disabled");
            return;
        }

        // Log token prefix for debugging (safe — only the numeric bot-id part)
        String tokenPrefix = token.contains(":") ? token.substring(0, token.indexOf(':')) : "(no colon in token)";
        log.info("Telegram bot token prefix: {}, length: {}", tokenPrefix, token.length());

        restoreKnownChats();
        state = State.CONNECTING;
        poller = new Thread(this::poll, "telegram-poller");
        poller.setDaemon(true);
        poller.start();
    }

    @PreDestroy
    public synchronized void stop() {
        Thread stopped = poller;
        poller = null;
        state = State.OFF;
        if (stopped == null) return;
        stopped.interrupt();
        Call call = pollerCall;
        if (call != null) call.cancel();
    }

    /** Restart the bot — called after setup wizard saves a new token. */
    public synchronized void restart() {
        stop();
        start();
    }

    public State state() {
        return state;
    }

    /** Whether this thread is the poller at work: not one that was stopped, or replaced by a restart. */
    private boolean atWork() {
        return poller == Thread.currentThread();
    }

    /** The poller at work has come to this state; a refused token ends it. */
    private synchronized void now(State now) {
        if (!atWork()) return;
        state = now;
        if (now == State.REFUSED) poller = null;
    }

    private void poll() {
        synchronized (onePoller) {
            boolean connected = false;
            while (atWork()) {
                try {
                    if (connected) pollUpdates();
                    else connected = connect();
                } catch (Exception e) {
                    if (!atWork()) return;
                    now(State.FAILING);
                    log.warn("{}: {}. Retrying in {}s...", connected ? "Telegram polling error"
                            : "The Telegram bot token could not be checked", e.getMessage(), retryMillis / 1000);
                    try { Thread.sleep(retryMillis); } catch (InterruptedException ie) { return; }
                }
            }
        }
    }

    /**
     * Check the token with getMe and get ready to poll. Telegram's refusal of it -- 401, or 404 for
     * what does not look like a token -- is final: no later try goes better. Any other failure is
     * thrown, and tried again: Telegram, or the network on the way to it, is not there yet.
     *
     * @return whether Telegram knows the bot
     */
    private boolean connect() throws IOException {
        try (Response response = execute(apiUrl("getMe"))) {
            if (response.code() == 401 || response.code() == 404) {
                log.error("Telegram refused the bot token (HTTP {}): the bot is off until /setup is given "
                        + "another.", response.code());
                now(State.REFUSED);
                return false;
            }
            if (!response.isSuccessful()) throw new IOException("getMe answered HTTP " + response.code());
            JsonNode root = mapper.readTree(response.body().string());
            if (!root.path("ok").asBoolean(false)) throw new IOException("getMe did not answer ok");
            log.info("Telegram bot verified: @{}", root.path("result").path("username").asText());
        }
        // Register bot menu commands so users see a / menu in Telegram
        registerBotCommands();
        now(State.POLLING);
        log.info("Telegram bot polling started");
        return true;
    }

    /** One of the poller's calls, which {@link #stop} ends. */
    private Response execute(String url) throws IOException {
        Call call = httpClient.newCall(new Request.Builder().url(url).get().build());
        pollerCall = call;
        if (!atWork()) throw new IOException("the bot was stopped");
        return call.execute();
    }

    private void pollUpdates() throws IOException, InterruptedException {
        try (Response response = execute(apiUrl("getUpdates") + "?timeout=30&offset=" + (lastUpdateId + 1))) {
            if (!response.isSuccessful()) {
                now(State.FAILING);
                log.warn("Telegram getUpdates failed: HTTP {}. Backing off 10s...", response.code());
                Thread.sleep(10_000);
                return;
            }

            JsonNode root = mapper.readTree(response.body().string());
            if (!root.path("ok").asBoolean(false)) return;
            now(State.POLLING);

            for (JsonNode update : root.path("result")) {
                // Stopped meanwhile: what is left is Telegram's to give the next poller.
                if (!atWork()) return;
                lastUpdateId = Math.max(lastUpdateId, update.path("update_id").asLong());
                handleUpdate(update);
            }
        }
    }

    private void handleUpdate(JsonNode update) {
        JsonNode message = update.path("message");
        if (message.isMissingNode()) return;

        long chatId = message.path("chat").path("id").asLong();
        long telegramUserId = message.path("from").path("id").asLong();
        String text = message.path("text").asText("");

        // Neither text nor a file: a service message -- a pinned message, a changed photo of the chat.
        boolean file = FILES.stream().anyMatch(message::has);
        if (text.isBlank() && !file) return;

        // Only Telegram IDs the owner has linked (/user telegram) may use the bot. Accounts
        // are never created for whoever happens to message it: every account can run code.
        var linkedUser = userRepo.findByTelegramId(telegramUserId);
        if (linkedUser.isEmpty()) {
            log.warn("Ignoring Telegram message from unlinked id={}", telegramUserId);
            sendMessage(chatId, "This bot is private. To get access, ask the owner to link your Telegram ID: "
                    + telegramUserId);
            return;
        }
        String userId = linkedUser.get();

        // Track chatId for this user, and remember it across restarts -- a private chat only
        // (its id is the sender's own): results, private answers included, go to this chat, and
        // a group he once wrote from would hand them to everyone in it.
        if (chatId == telegramUserId) rememberChat(userId, chatId);

        subscribe(userId);

        if (text.isBlank()) {
            // An album is a message for each of its files, the caption on one: one answer, to the first.
            String album = message.path("media_group_id").asText("");
            if (!album.isEmpty() && album.equals(lastAlbum)) return;
            lastAlbum = album;
            sendMessage(chatId, message.path("caption").asText("").isBlank() ? TEXT_ONLY : TEXT_ONLY + CAPTION_NOT_READ);
            return;
        }

        // Forwarded, the words are somebody else's. The line that says so goes in front of them here,
        // before anything reads the text: with it, the text is no command.
        boolean forwarded = message.hasNonNull("forward_origin");
        String written = text;
        if (forwarded) text = forwardedLine(message.path("forward_origin")) + "\n\n" + indented(written);

        // ── /debug — toggle debug mode ──
        if (text.strip().equalsIgnoreCase("/debug")) {
            boolean enabled = debugService.toggle(userId);
            sendMessage(chatId, enabled
                    ? "\uD83D\uDC1B Debug mode ON — the web chat shows full prompts, raw LLM output, critic verdicts, and tool results."
                    : "\uD83D\uDC1B Debug mode OFF");
            return;
        }

        // A secret command anywhere but on its own -- "/bg /cred set KEY VALUE", "store this:
        // /cred set KEY VALUE" -- is removed from the chat and goes nowhere: run, queued or
        // handed to the agent, its secret would have gone on as text. A forwarded one is one of them.
        if (CommandHandler.misplacedSecret(text)) {
            deleteSecret(chatId, message.path("message_id").asLong());
            sendMessage(chatId, CommandHandler.MISPLACED_SECRET_ANSWER);
            return;
        }

        // "/queue <message>" queues its message instead of handing it to the running task, as the
        // web chat's Queue button does.
        String queued = CommandHandler.queued(text);
        if (queued != null) text = written = queued;

        // /forget and /keep answer with the fact itself: in the owner's private chat only, never a
        // group's (the facts are his).
        if (queued == null && CommandHandler.privateOnly(text) && chatId != telegramUserId) {
            sendMessage(chatId, PRIVATE_ONLY);
            return;
        }

        // Handle slash commands consistently with the Web UI
        // Blanks first, as the command grammar reads them (CommandHandler.unblanked), as the web
        // chat does: " /cred set KEY VALUE" was no command, and was saved and run as a task.
        if (queued == null && CommandHandler.isCommand(text)) {
            // "/cred set KEY VALUE" stays in the Telegram chat, on every device he is logged in
            // on, unless it is removed -- asked for first, whatever storing it then does.
            if (CommandHandler.carriesSecret(text)) deleteSecret(chatId, message.path("message_id").asLong());
            // Typed here, a command is of no chat of a tab's: Telegram's messages go on in the
            // account's open chat, which a web tab moves whenever it is written in -- so /cancel
            // here stops everything, as it always did, not the chat the web used last; /bg answers
            // in the chat open when it was sent.
            var cmdResult = commandHandler.handle(userId, text, null);
            if (cmdResult.isPresent()) {
                sendMessage(chatId, cmdResult.get());
                // The list of the chats does not say which of them Telegram's messages go on in.
                if (CommandHandler.unblanked(text).equalsIgnoreCase("/history")) {
                    String open = conversationService.getCurrentSession(userId);
                    conversationService.listSessions(userId, false).stream()
                            .filter(chat -> open.equals(chat.get("id")))
                            .forEach(chat -> sendMessage(chatId, "\uD83D\uDCC2 Open chat: " + chat.get("title")));
                }
                return;
            }
            // Not a command, and nothing waits for an answer: say so, as the web chat does.
            // Handed to the agent, a mistyped "/creds set KEY VALUE" went to the cloud and into
            // the chat history, the chat's title, the events and the episodes.
            if (!interactionHandler.hasPending(userId)) {
                sendMessage(chatId, CommandHandler.UNKNOWN_COMMAND);
                return;
            }
        }

        // A question waiting for an answer -- the setup wizard's -- takes this message instead
        // of a new task, unless it is somebody else's.
        if (queued == null && !forwarded && interactionHandler.hasPending(userId)) {
            boolean handled = interactionHandler.provideInput(userId, text);
            if (!handled) {
                sendMessage(chatId, "No pending input request.");
            }
            return;
        }

        // A reply is handed on with what it replies to in front of his words.
        JsonNode original = message.path("reply_to_message");
        boolean reply = !forwarded && original.isObject();
        if (reply) text = repliedTo(userId, chatId, original.path("message_id").asLong()) + "\n\n" + written;

        // Persist user message for conversation history: as the task reads it, so the chat's later
        // tasks know what it was about, too. The web chat shows of a reply his own words.
        String currentSessionId = conversationService.getCurrentSession(userId);
        conversationService.autoTitleIfNeeded(userId, currentSessionId, written);
        // The row id: the task reads the chat this row was saved in, up to it, and not the row
        // itself, which is its own text (ConversationService#contextOf).
        String currentMessageId = conversationService.saveMessage(userId, currentSessionId, "user", text,
                List.of(), null, reply ? written : null);
        keepRow(chatId, message.path("message_id").asLong(), currentMessageId);

        // To the task running in this chat when it was asked from Telegram too, whose answer comes
        // here; otherwise a task of its own (TaskQueue#send), whose answer is saved and sent here.
        // It came from Telegram, so a task of its own shows its progress messages in Telegram too
        // (forTelegram). Telegram has no choice of time vs cost or thinking effort beside the
        // message: it runs on what its chat has chosen next to the web chat's message box.
        var sent = new UserMessage(userId, currentSessionId, currentMessageId, text, List.of(),
                TaskChat.Channel.TELEGRAM, conversationService.chatOptions(userId, currentSessionId), result -> {
            // Saved as the web chat saves an answer: the web chat shows it on reload, the private
            // answer included, and links it to what the task did. Saving is one half of
            // delivering it, and failing it must not also lose the other: it is still sent.
            String row = null;
            try {
                row = conversationService.saveAnswer(userId, currentSessionId, result);
            } catch (Exception e) {
                log.warn("Could not save the answer for {}: {}", userId, e.getMessage());
            }
            // The owner's own answer, private text included: he decided Telegram gets it in full
            // -- in his private chat (its id is his own). Asked from a group, the group gets the
            // safe text. What is stored above for later turns is the safe text either way. A
            // question comes with the answers it offers, as keys to tap.
            sendMessage(chatId, chatId == telegramUserId ? result.shown() : result.response(), result.choices(), row);
        }, forwarded ? null : written);
        // What became of it, in a line, when there is anything to say.
        String fate = taskQueue.send(sent, queued != null).line();
        if (fate != null) sendMessage(chatId, fate);
    }

    /** The fields of a message that carry a file, which the bot does not read. */
    private static final List<String> FILES =
            List.of("photo", "document", "voice", "audio", "video", "video_note", "sticker");
    /** What a file sent without text is answered: it used to be met with silence, as if OwnClaw were down. */
    static final String TEXT_ONLY = "I read only text here. Send files in the web chat.";
    static final String CAPTION_NOT_READ = " The caption was not read either.";
    /** The album answered last. */
    private String lastAlbum = "";

    /**
     * What stands in front of a reply: the message it replies to, each of its lines indented, as its row
     * holds it for every later prompt -- the cloud-safe text, never the private one Telegram shows
     * and sends along. A reply used to reach the task as his words alone: "why? fix it". A message
     * with no row is not known: a command's reply, an answer to the setup wizard, one whose chat
     * was deleted.
     */
    private String repliedTo(String userId, long chatId, long telegramMessageId) {
        var row = conversationService.inTelegram(userId, chatId, telegramMessageId);
        if (row == null) return "The user replies to an earlier message, which is not known here:";
        return "The user replies to this earlier message" + (row.role().equals("user") ? " of their own" : "") + ":\n"
                + indented(row.content());
    }

    /**
     * Text that is not the user's message of now, each line set in by four blanks: a line of it
     * that reads "USER: ..." does not pass for a turn of the chat. Blanks, not "> ": the privacy
     * filter reads past them, and knows "option key '...'" for a WiFi key only at a line's start.
     */
    private static String indented(String text) {
        return text.lines().map(line -> "    " + line).collect(Collectors.joining("\n"));
    }

    /**
     * The line in front of a forwarded message, from Telegram's {@code forward_origin}: that it was
     * forwarded, by whom as Telegram names the sender -- a person, a person who hides the account, a
     * group or a channel -- and that the user did not write it. A task used to read it as the user's
     * own message. The name is the sender's to choose: it stays on the line and inside its
     * quotation marks, whatever it holds.
     */
    static String forwardedLine(JsonNode origin) {
        String name = Stream.of("/sender_user/first_name", "/sender_user/last_name", "/sender_user_name",
                        "/sender_chat/title", "/chat/title")
                .map(field -> origin.at(field).asText("")).filter(part -> !part.isBlank())
                .collect(Collectors.joining(" "));
        return "Forwarded message, written by \"" + AgentContext.oneLine(name).replaceAll("[\"\\p{Pi}\\p{Pf}]", "'")
                + "\" and not the user's own words:";
    }

    /** What a group is told of /forget or /keep: they work in the private chat only. */
    static final String PRIVATE_ONLY = "Remembered facts are changed in your private chat with the bot, not here.";

    /**
     * Forward this user's status stream to Telegram -- what is meant for him to read, as
     * {@link #forTelegram} says -- to the chat remembered for him, resolved at delivery time.
     * Subscribing again replaces this bot's listener and no other.
     */
    private void subscribe(String userId) {
        statusEmitter.subscribe(userId, this, msg -> {
            if (poller == null || !forTelegram(msg)) return;
            // Resolve the chat at DELIVERY time, not from whichever message happened to create
            // this subscription. The lambda used to capture that message's chatId, so once a
            // user had written from a second chat everything kept going to the first.
            Long target = userChatIds.get(userId);
            if (isOwnersChat(userId, target, id -> userRepo.findByTelegramId(id))) {
                // A result of work nobody waited for -- a scheduled run, /bg -- offers what its
                // task's result offered, as an answer of a task asked here does: the command its
                // ending wrote for a skill that waits for a grant, as a key under it. A key sends
                // its text as his own message, read as one he typed. It came as text alone, to
                // be typed out.
                List<String> choices = ResultDelivery.choicesOf(msg);
                String row = msg.data() != null && msg.data().get(ChatStatusEmitter.ROW) instanceof String r ? r : null;
                if (choices.isEmpty()) outbox.execute(() -> deliver(target, statusText(msg), null, null, row));
                else sendMessage(target, statusText(msg), choices, row);
            }
        });
    }

    /**
     * What Telegram is sent for a status message it gets ({@link #forTelegram}): its text
     * ({@link #telegramText}), the task's steps and tokens when it carries them, and for a fact the
     * local model found in a chat turn (FactCapture) the command that takes it back or keeps it --
     * "/forget_k3j9x2m1qa", "/keep_k3j9x2m1qa" -- which Telegram shows as a link to tap.
     */
    static String statusText(ChatStatusEmitter.StatusMessage msg) {
        StringBuilder sb = new StringBuilder(telegramText(msg));
        Map<String, Object> data = msg.data();
        if (data != null) {
            Object cloud = data.get("cloudTokens");
            Object local = data.get("localTokens");
            Object steps = data.get("totalSteps");
            Object ok = data.get("successCount");
            if (steps != null || cloud != null) {
                sb.append("\n");
                if (steps != null) sb.append("Steps ").append(steps).append(" OK ").append(ok != null ? ok : 0).append(" | ");
                if (cloud != null) sb.append("Cloud ").append(cloud);
                if (local != null) sb.append(" Local ").append(local);
            }
            if (data.get("undo") instanceof String undo) sb.append("\n\nUndo: ").append(undo);
            if (data.get("keep") instanceof String keep) sb.append("\n\nKeep: ").append(keep);
        }
        return sb.toString();
    }

    /**
     * Whether a status message is sent to Telegram: what is meant for the owner to read --
     * results, questions, warnings and failures, and the progress messages of a task that came
     * from Telegram -- and not the queue, step and progress notices of a running task, nor the
     * live state of its model calls, nor debug output. Those went out one message each, the
     * twenty-second heartbeats of a long code
     * generation and every full prompt of debug mode included; a part Telegram refuses for
     * coming too fast is now waited for, not dropped, and a flood of them would hold up the
     * answer queued behind them. A progress message is one per step, written to be read; a
     * task asked from the web chat shows its own there.
     */
    static boolean forTelegram(ChatStatusEmitter.StatusMessage msg) {
        return switch (msg.type()) {
            case RESULT, NEED_INPUT, WARNING, FAILED -> true;
            case PROGRESS_MESSAGE -> msg.data() != null && Boolean.TRUE.equals(msg.data().get("telegram"));
            default -> false;
        };
    }

    /**
     * Record a user's Telegram chat, in memory and on disk.
     * <p>
     * The mapping only existed once a message had arrived in this process. This service deploys
     * on every push and therefore restarts often, so after a restart a scheduled result had
     * nowhere to go: ResultDelivery emitted it, no Telegram subscription existed yet, and the
     * message was simply lost until the owner happened to write to the bot. Persisting the chat
     * lets the subscription be restored at startup.
     */
    private void rememberChat(String userId, long chatId) {
        Long previous = userChatIds.put(userId, chatId);
        if (previous != null && previous == chatId) return;
        try {
            jdbc.update("INSERT INTO system_settings (key, value) VALUES (?, ?) "
                            + "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                    "telegram.chat." + userId, String.valueOf(chatId));
        } catch (Exception e) {
            log.debug("Could not persist the Telegram chat for {}: {}", userId, e.getMessage());
        }
    }

    /**
     * Restore known chats at startup, each subscribed to its user's status stream, so unattended
     * results can be delivered before the user writes anything. The subscription used to be made
     * only when a message arrived, so after every restart -- every deploy -- results reached
     * Telegram only once he had written to the bot again.
     */
    private void restoreKnownChats() {
        try {
            for (var row : jdbc.queryForList(
                    "SELECT key, value FROM system_settings WHERE key LIKE 'telegram.chat.%'")) {
                String userId = String.valueOf(row.get("key")).substring("telegram.chat.".length());
                try {
                    userChatIds.put(userId, Long.parseLong(String.valueOf(row.get("value"))));
                    subscribe(userId);
                } catch (NumberFormatException ignored) { /* a corrupt row is not worth failing on */ }
            }
            if (!userChatIds.isEmpty()) {
                log.info("Restored {} Telegram chat(s); unattended results can be delivered "
                        + "without waiting for an inbound message.", userChatIds.size());
            }
        } catch (Exception e) {
            log.debug("Could not restore Telegram chats: {}", e.getMessage());
        }
    }

    /**
     * What Telegram is sent for a status message: for a result or a progress message that carries
     * the owner's private text, that text -- the owner decided Telegram gets private answers in
     * full, and a private result's summary is his alone as well; otherwise the message as it is
     * formatted everywhere.
     */
    public static String telegramText(ChatStatusEmitter.StatusMessage msg) {
        boolean ownersOwn = msg.type() == ChatStatusEmitter.StatusMessage.Type.RESULT
                || msg.type() == ChatStatusEmitter.StatusMessage.Type.PROGRESS_MESSAGE;
        if (ownersOwn && msg.data() != null && msg.data().get("ownerText") instanceof String owner) {
            return owner;
        }
        return msg.formatted();
    }

    /**
     * Whether a remembered chat may still be sent this user's results: it must be the private
     * chat of a Telegram id that is linked to this user now. Checked at delivery, so unlinking or
     * relinking stops the old chat at once, and a group remembered before this check never gets
     * one.
     */
    static boolean isOwnersChat(String userId, Long chat,
                                java.util.function.LongFunction<java.util.Optional<String>> linkedUser) {
        return chat != null && linkedUser.apply(chat).filter(userId::equals).isPresent();
    }

    /**
     * Telegram takes at most 4,096 characters of text in a message, counted once its HTML is
     * read: the tags are not text, and an escaped character is one. A long answer goes in parts,
     * cut from the text as it is written; a part's HTML holds no more text than the part.
     */
    static final int TELEGRAM_MAX_CHARS = 4096;

    /**
     * The text in parts Telegram accepts: each at most {@code max} UTF-16 units, cut after a line
     * break where one is in the second half of the part, otherwise at the limit -- never between
     * the two halves of a surrogate pair, which would send half a character in each part. Put
     * together, the parts are the text exactly: nothing is stripped at a cut.
     */
    static List<String> telegramParts(String text, int max) {
        var parts = new java.util.ArrayList<String>();
        String rest = text == null ? "" : text;
        while (rest.length() > max) {
            int cut = rest.lastIndexOf('\n', max - 1) + 1;
            if (cut <= max / 2) {
                cut = max;
                if (Character.isHighSurrogate(rest.charAt(cut - 1))) cut--;
            }
            parts.add(rest.substring(0, cut));
            rest = rest.substring(cut);
        }
        parts.add(rest);
        return parts;
    }

    /** Hand a text to the outbox, which sends it in turn, in the parts Telegram accepts. */
    private void sendMessage(long chatId, String text) {
        outbox.execute(() -> deliver(chatId, text));
    }

    /** What takes a question's keys away; Telegram does nothing with it when none are shown. */
    static final Map<String, Object> NO_KEYS = Map.of("remove_keyboard", true);

    /**
     * A task's answer, as {@link #sendMessage(long, String)} sends a text: a question with the
     * answers it offers as keys under its last part, each sent as the owner's reply when tapped, so
     * it goes on as one typed. Any other answer takes away, with its first part, the keys a
     * question before it left under the message box -- hidden once one is tapped, a button away.
     * Every answer, not one known to follow keys: what is known is gone with a restart, which every
     * deploy is. A delivered result is sent here only when it offers something ({@link #subscribe}):
     * one that offers nothing leaves the keys under the box as they are, for a question still
     * waiting there.
     *
     * @param row the row of the chat the text is, or null when it could not be saved
     */
    private void sendMessage(long chatId, String text, List<String> choices, String row) {
        outbox.execute(() -> {
            if (choices.isEmpty()) deliver(chatId, text, NO_KEYS, null, row);
            else deliver(chatId, text, null, keys(choices), row);
        });
    }

    /** The reply_markup of a question's choices: a key for each, one per row, gone once one is tapped. */
    static Map<String, Object> keys(List<String> choices) {
        return Map.of("keyboard", choices.stream().map(c -> List.of(Map.of("text", c))).toList(),
                "one_time_keyboard", true, "resize_keyboard", true);
    }

    /**
     * Send a text in the parts Telegram accepts, in order, each until Telegram takes it: in
     * Telegram's HTML, which {@link TelegramHtml} makes of the Markdown the text is written in.
     * A part Telegram refuses as a bad request (400), as it refuses HTML it cannot read, is sent
     * again as it was written, as plain text; and a text the renderer fails on goes as written,
     * as plain text, every part of it ({@link #html}).
     * <p>
     * A part Telegram does not take in the end -- it refused it, kept failing or could not be
     * reached -- ends the text there, and the owner is told what is missing. The parts after it
     * used to go out as if nothing were missing: an answer with a hole in the middle, and no word
     * of it.
     */
    private void deliver(long chatId, String text) {
        deliver(chatId, text, null, null, null);
    }

    /**
     * @param first the reply_markup the first part goes with, or null
     * @param last  the reply_markup the last part goes with, or null; for a text of one part, it
     *              goes with that part in place of {@code first}. A part Telegram refuses with its
     *              markup (400) is sent again without it: a question arrives, to be answered by
     *              typing.
     * @param row   the row of a chat the text is, or null: kept with each part Telegram took, for a
     *              reply to it
     */
    private void deliver(long chatId, String text, Map<String, Object> first, Map<String, Object> last, String row) {
        List<String> parts = telegramParts(text, TELEGRAM_MAX_CHARS);
        List<String> html = html(parts);
        boolean asHtml = html != null;
        for (int i = 0; i < parts.size(); i++) {
            Map<String, Object> with = i == parts.size() - 1 && last != null ? last : i == 0 ? first : null;
            Sent sent = send(chatId, asHtml ? html.get(i) : parts.get(i), asHtml, with);
            if (sent.status() == 400 && asHtml) {
                log.warn("Telegram refused part {} of {} for chat {} as HTML (HTTP 400); sending it as written",
                        i + 1, parts.size(), chatId);
                sent = send(chatId, parts.get(i), false, with);
            }
            if (sent.status() == 400 && with != null) {
                log.warn("Telegram refused part {} of {} for chat {} with its keys (HTTP 400); sending it without them",
                        i + 1, parts.size(), chatId);
                sent = send(chatId, parts.get(i), false, null);
            }
            if (sent.taken()) {
                keepRow(chatId, sent.messageId(), row);
                continue;
            }
            log.warn("Telegram did not take part {} of {} for chat {}: HTTP {}", i + 1, parts.size(), chatId,
                    sent.status());
            if (!send(chatId, notTaken(i + 1, parts.size(), sent.status()), false, null).taken()) {
                log.warn("Telegram did not take the notice of it either");
            }
            return;
        }
    }

    /** Keep which row a message shows, the bot's or his, or that it shows none. Failing it costs a reply to it what it replies to, nothing now. */
    private void keepRow(long chatId, long messageId, String row) {
        if (messageId == 0) return;
        try {
            conversationService.sentToTelegram(chatId, messageId, row);
        } catch (RuntimeException e) {
            log.warn("Could not keep which row a Telegram message shows: {}", e.getMessage());
        }
    }

    /**
     * The parts in Telegram's HTML, or null when {@link TelegramHtml} fails on them: then they
     * are sent as written. Its patterns can run out of stack on a line nobody foresaw -- a link
     * whose address has over a thousand bracketed parts -- and the error, thrown on the outbox's
     * thread before any part went, lost the whole text: no part, no notice, no line in the log.
     */
    private static List<String> html(List<String> parts) {
        try {
            return TelegramHtml.render(parts);
        } catch (RuntimeException | StackOverflowError e) {
            log.warn("Telegram HTML could not be made of a text ({}); sending it as written",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** What the owner is told when Telegram did not take part {@code part} (from 1) of {@code of}. */
    static String notTaken(int part, int of, int status) {
        String why = status == 0 ? "it could not be reached" : "HTTP " + status;
        return "\u26a0\ufe0f Telegram did not take "
                + (of == 1 ? "a message for you (" + why + ")."
                           : "part " + part + " of " + of + " of a message for you (" + why
                                   + "), so the parts from there on were not sent.")
                + " Answers and results are kept in the web chat.";
    }

    /**
     * One sendMessage call, in Telegram's HTML when {@code html} is true and as plain text when
     * it is not; what came of it, as {@link #call} gives it.
     * <p>
     * Never in Telegram's Markdown, which this text is not written in: it is the web chat's, where
     * an underscore inside a word is a letter. Telegram's takes every pair of underscores or
     * asterisks for italic or bold markers and drops them, so result 1 (smtp_send_email) arrived
     * as smtpsendemail and a network named Home_Net_5G as HomeNet5G.
     *
     * @param markup the message's reply_markup, or null for none
     */
    private Sent send(long chatId, String text, boolean html, Map<String, Object> markup) {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("chat_id", chatId);
        payload.put("text", text);
        if (html) payload.put("parse_mode", "HTML");
        if (markup != null) payload.put("reply_markup", markup);
        return call("sendMessage", payload);
    }

    /**
     * Delete the message that holds a secret, in turn with what is sent to the chat -- so before
     * the command's reply -- and tell the owner if Telegram will not: a bot may delete a message
     * in a private chat, and in a group only as an admin.
     */
    private void deleteSecret(long chatId, long messageId) {
        outbox.execute(() -> {
            Sent deleted = call("deleteMessage", Map.of("chat_id", chatId, "message_id", messageId));
            if (deleted.taken()) return;
            log.warn("Telegram deleteMessage failed: HTTP {}", deleted.status());
            deliver(chatId, "\u26a0\ufe0f I could not delete your message, and it holds the secret: "
                    + "delete it yourself.");
        });
    }

    /** How often a call is tried that fails on Telegram's side (5xx) or on the way to it. */
    private static final int TRIES = 3;

    /** What came of a call: Telegram's HTTP status, 0 if it could not be reached, and the id of the message it sent, 0 for none. */
    private record Sent(int status, long messageId) {
        static final Sent NOT_REACHED = new Sent(0, 0);

        boolean taken() {
            return status / 100 == 2;
        }
    }

    /**
     * One Bot API call, and what came of it.
     * <p>
     * A 429 is waited out, for as long as Telegram's {@code retry_after} says, and the call made
     * again until it is taken. The parts of a long answer go out back to back, and a part
     * refused for going too fast used to be logged and counted as sent: the answer arrived with
     * a piece missing. A failure on Telegram's side (5xx) or on the way to it is tried again
     * after a second, then after two more; a third failure is the answer.
     */
    private Sent call(String method, Map<String, Object> payload) {
        try {
            Request request = new Request.Builder()
                    .url(apiUrl(method))
                    .post(RequestBody.create(mapper.writeValueAsString(payload),
                            MediaType.get("application/json")))
                    .build();
            int failures = 0;
            while (true) {
                long waitSeconds;
                try (Response response = httpClient.newCall(request).execute()) {
                    int status = response.code();
                    if (status == 429) waitSeconds = retryAfterSeconds(response);
                    else if (status >= 500 && ++failures < TRIES) waitSeconds = failures;
                    else return new Sent(status, sentMessageId(response));
                } catch (IOException e) {
                    if (++failures >= TRIES) {
                        log.warn("Telegram {} failed: {}", method, e.getMessage());
                        return Sent.NOT_REACHED;
                    }
                    waitSeconds = failures;
                }
                log.info("Telegram {} did not go through; sending it again in {}s", method, waitSeconds);
                Thread.sleep(waitSeconds * 1000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Telegram {} not sent: interrupted while waiting to send it again", method);
            return Sent.NOT_REACHED;
        } catch (Exception e) {
            log.warn("Telegram {} failed: {}", method, e.getMessage());
            return Sent.NOT_REACHED;
        }
    }

    /** The id Telegram gave the message a call sent; 0 for a call that sent none, or an answer that cannot be read. */
    private long sentMessageId(Response response) {
        try {
            return mapper.readTree(response.body().string()).path("result").path("message_id").asLong();
        } catch (IOException e) {
            return 0;
        }
    }

    /** How long a 429 asks to wait: its {@code parameters.retry_after}, or a second if it names none. */
    private long retryAfterSeconds(Response response) {
        try {
            ResponseBody body = response.body();
            return body == null ? 1
                    : mapper.readTree(body.string()).path("parameters").path("retry_after").asLong(1);
        } catch (Exception e) {
            return 1;
        }
    }

    private String apiUrl(String method) {
        return "https://api.telegram.org/bot" + config.getBotToken() + "/" + method;
    }

    /** Register slash commands so Telegram shows a native “/” menu button. */
    private void registerBotCommands() {
        try {
            var commands = List.of(
                    Map.of("command", "new",     "description", "Start a new chat session"),
                    Map.of("command", "cancel",  "description", "Cancel the running task"),
                    Map.of("command", "queue",   "description", "Run a message after the running task, not in it"),
                    Map.of("command", "debug",   "description", "Toggle debug mode"),
                    Map.of("command", "history", "description", "List your chat sessions"),
                    Map.of("command", "help",    "description", "Show available commands"),
                    Map.of("command", "skills",  "description", "List available tools"),
                    Map.of("command", "status",  "description", "System status"),
                    Map.of("command", "tokens",  "description", "Tokens used today"),
                    Map.of("command", "log",     "description", "Recent events: /log [count|all] [page N]")
            );
            String json = mapper.writeValueAsString(Map.of("commands", commands));
            Request req = new Request.Builder()
                    .url(apiUrl("setMyCommands"))
                    .post(RequestBody.create(json, MediaType.get("application/json")))
                    .build();
            try (Response resp = httpClient.newCall(req).execute()) {
                if (resp.isSuccessful()) {
                    log.info("Telegram bot menu registered ({} commands)", commands.size());
                } else {
                    log.warn("Failed to register Telegram bot commands: HTTP {}", resp.code());
                }
            }
        } catch (Exception e) {
            log.warn("Failed to register Telegram bot commands: {}", e.getMessage());
        }
    }
}
