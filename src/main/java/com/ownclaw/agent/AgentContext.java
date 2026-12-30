package com.ownclaw.agent;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Carries all contextual information for a single agent execution.
 * This is the unified state object threaded through the agent loop.
 */
public class AgentContext {

    private final String userId;
    private final String taskId;
    private final String originalMessage;
    private final AgentTrajectory trajectory;
    private final Map<String, Object> metadata;
    private final long startTimeMs;
    /**
     * When the task last moved: a step finished, an event of a model's reply arrived, a model
     * call ended, or a skill reported its progress. See {@link #msSinceLastProgress}.
     */
    private volatile long lastProgressMs;

    /**
     * True when nobody is waiting for this task — the scheduler submitted it, or the user
     * explicitly sent it to the background. It is a fact about ORIGIN, not a guess: the
     * scheduler genuinely has no one watching. What it buys is permission to spend local
     * inference time, which is free but slow, where nobody is waiting for it.
     */
    private boolean unattended;

    /**
     * How this task runs: decided when it starts ({@link AgentLoop}), the configuration's own
     * defaults until then.
     */
    private TaskOptions options = TaskOptions.of(com.ownclaw.conversation.ChatOptions.NONE,
            new com.ownclaw.config.OwnClawConfig.Mentor());

    /** What the stall watchdog stopped this task on, or null. See {@link #stall}. */
    private volatile String stalled;
    /** How to end the model call this task is waiting on, or null. See {@link #progress}. */
    private volatile Runnable callInFlight;
    /**
     * Tool calls of this task executing now ({@link #runningTool}). A tool run is bounded by its
     * own timeout -- a skill's, the sandbox's, an SSH command's -- so, like a model call under
     * way, the stall watchdog does not count it as silence: a 20-minute backup test, run with no
     * model call and no progress line between its start and its end, used to be stopped at the
     * ten-minute stall limit while it was still working, and the change set it had made went
     * unreported. The watchdog stays a backstop for a task stuck with neither a call nor a tool
     * running.
     */
    private final java.util.concurrent.atomic.AtomicInteger toolsInFlight =
            new java.util.concurrent.atomic.AtomicInteger();
    /** Authoritative external cancellation source (the Stop button). See {@link #isCancelled()}. */
    private volatile java.util.function.BooleanSupplier externalCancel;
    /** Counts what a model call's attempt without a reply was billed for. See {@link #setBilledWithoutReply}. */
    private volatile java.util.function.Consumer<com.ownclaw.llm.LlmResponse.Usage> billedWithoutReply = usage -> { };
    private String conversationSummary;
    /** The facts kept for the user before this task's chat began, all of them for a task from no chat. */
    private String factsBeforeChat;
    /** The facts kept since, or a line on why none are here. */
    private String userPreferences;

    /** Deterministic capability hint from CapabilityResolver (null if no gap detected). */
    private CapabilityResolver.CapabilityHint capabilityHint;

    /** Credential keys available in the vault for this user (loaded once at task start). */
    private List<String> credentialKeys = List.of();
    private java.util.function.Supplier<List<String>> vaultNames;

    /** See {@link #setPersonalSources}. */
    private List<String> personalSources = com.ownclaw.config.OwnClawConfig.Privacy.DEFAULT_PERSONAL_SOURCES;

    /** Null until a step restricts the set; see {@link #offeredTools()}. */
    private volatile java.util.Set<String> offeredTools;

    /** Null until the local tier is checked; see {@link #localTierReady()}. */
    private volatile Boolean localTierReady;

    // Per-task token usage counters, and what the cloud calls cost: the cloud's tokens kind by
    // kind, as they are billed -- new input, output, read from the cache, written to it.
    private int localTokens;
    private int cloudInputTokens, cloudOutputTokens, cloudCacheReadTokens, cloudCacheWriteTokens;
    private double cloudCostUsd;
    /** See {@link #closeCounters}. */
    private boolean countersClosed;

    /** Where the task reports its progress; see {@link TaskChat}. */
    private volatile TaskChat chat = TaskChat.NONE;

    /** See {@link #setCallsNotRun}. */
    private String callsNotRun;

    /**
     * The files sent with this message, as registered, in the order they came, each one this
     * user's: a private file ({@link #addFile}), a PRIVATE artifact that makes every result of the
     * task PRIVATE ({@link #decide}); or an image the owner pasted, which the cloud model is shown
     * ({@link #addPastedImage}), a PUBLIC artifact that does not. Skills are handed both
     * ({@link #attachmentIds}). One list, so what a skill is given and what is labelled by cannot
     * drift apart: {@link #files} and {@link #pasted} are views of it.
     */
    private final List<Attachment> attachments = new java.util.ArrayList<>();

    /**
     * A file sent with this message, as registered: its artifact, and -- for an image the owner
     * pasted, shown to the cloud model -- the image; null for a private file. Shared: a file the
     * owner lets the cloud model read, or an image whose file data it is given -- the artifact's
     * output is that text ({@link #addSharedFile}, {@link #addPastedImage}).
     */
    public record Attachment(Artifact artifact, com.ownclaw.conversation.FileStorageService.PastedImage image,
                             boolean shared, String name) {
        public Attachment(Artifact artifact, com.ownclaw.conversation.FileStorageService.PastedImage image) {
            this(artifact, image, false, null);
        }
    }

    /** {@code text} on one line: each run of control characters and line breaks, Unicode's too, a space. */
    public static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ").strip();
    }

    // ── the task's results, and what may be said about them ──

    /** Every result this task has produced, numbered {{1}}, {{2}} ... — the bytes live here only. */
    private final List<Artifact> artifacts = new java.util.ArrayList<>();
    /** The skills a call of which was not run because their user has not granted them a credential. */
    private final java.util.Set<String> notAllowed =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    /** The canary index over every PRIVATE artifact's bytes. */
    private final com.ownclaw.privacy.PrivateIndex privateIndex = new com.ownclaw.privacy.PrivateIndex();
    /** Decrypted secret vault values, by key — decrypted once at task start, scrubbed at the door (see {@link #secretValues}). */
    private Map<String, String> secretValues = Map.of();

    /** See {@link #setSkillSource}. */
    private Function<String, String> skillSource = n -> null;

    public AgentContext(String userId, String taskId, String originalMessage) {
        this.userId = userId;
        this.taskId = taskId;
        this.originalMessage = originalMessage;
        this.trajectory = new AgentTrajectory();
        this.metadata = new HashMap<>();
        this.startTimeMs = System.currentTimeMillis();
        this.lastProgressMs = this.startTimeMs;
    }

    public String userId() { return userId; }
    public String taskId() { return taskId; }
    public String originalMessage() { return originalMessage; }
    public AgentTrajectory trajectory() { return trajectory; }
    public Map<String, Object> metadata() { return metadata; }
    public long startTimeMs() { return startTimeMs; }

    public long elapsedMs() {
        return System.currentTimeMillis() - startTimeMs;
    }

    /** Mark forward progress (resets stall timer). */
    public void markProgress() { this.lastProgressMs = System.currentTimeMillis(); }

    /**
     * Milliseconds since the last forward progress -- what the stall watchdog reads -- and none
     * while a model call is under way ({@link #progress}): a request sent and not yet returned,
     * or a wait before trying one again. Such a call is bounded by its own timeouts, and Ollama
     * sends nothing, not even its headers, while it loads the model and reads the prompt: at the
     * hundred tokens a second the production host reads, a result of 60,000 tokens is ten minutes
     * of silence from a model that is working. Counted, that silence was the stall limit, and a
     * task that had handed a long result to its local model ended STALLED while the model read it.
     */
    public long msSinceLastProgress() {
        return callInFlight != null || toolsInFlight.get() > 0
                ? 0 : System.currentTimeMillis() - lastProgressMs;
    }

    /**
     * Run a tool call of this task. While it runs the stall watchdog does not count the task as
     * silent ({@link #msSinceLastProgress}): the call is bounded by the tool's own timeout, as a
     * model call is bounded by the model's. Its end is progress, so the task stays alive through a
     * run of several back-to-back calls. Used on both paths a tool runs on -- the loop's own step
     * and a delegation's ({@code AgentLoop.executeTool}, {@code LocalExecutor.act}).
     */
    public <T> T runningTool(java.util.function.Supplier<T> call) {
        toolsInFlight.incrementAndGet();
        try {
            return call.get();
        } finally {
            toolsInFlight.decrementAndGet();
            markProgress();
        }
    }

    public boolean isUnattended() { return unattended; }

    /** The chat this task was asked in, or null: what a Stop of that chat stops. */
    private volatile String chatSession;
    public String chatSession() { return chatSession; }
    public void setChatSession(String sessionId) { this.chatSession = sessionId; }
    public void setUnattended(boolean unattended) { this.unattended = unattended; }

    // ── self-repair (SkillSelfRepair) ──

    /** Whether the ops API started this task: its problems are the operator's to see, not repaired. */
    private volatile boolean ops;
    public boolean isOps() { return ops; }
    public void setOps(boolean ops) { this.ops = ops; }

    /**
     * The repair this task is, or null: set by code when the task starts
     * ({@link AgentLoop#executeRepair}), never from anything a model or a message says. It is
     * what keeps a repair to its one skill and away from every tool that changes anything
     * ({@link SkillSelfRepair#outOfScope}), and what keeps its own problems from starting another.
     */
    private volatile SkillSelfRepair.Job repair;
    public SkillSelfRepair.Job repair() { return repair; }
    public void setRepair(SkillSelfRepair.Job repair) { this.repair = repair; }

    /**
     * What the task was asked, as its user is shown it while it runs; a repair by its skill -- its
     * goal, written by code for the model, is its evidence and its rules.
     */
    public String asked() {
        return repair == null ? originalMessage : "Self-repair of the skill '" + repair.skill() + "'";
    }

    /**
     * How many results the task had when the skill under repair was last changed: the runs of it
     * after that are the check of the change. -1 while it has not been changed.
     */
    private volatile int changedAfter = -1;
    public int changedAfter() { return changedAfter; }
    public synchronized void skillChanged() { this.changedAfter = artifacts.size(); }

    /**
     * What the task's delivered final answer said in {@code problems}, as the model wrote it, or
     * null: read by {@link SkillSelfRepair#parseProblems} when the task ends.
     */
    private volatile Object reportedProblems;
    public Object reportedProblems() { return reportedProblems; }
    public void setReportedProblems(Object problems) { this.reportedProblems = problems; }

    /**
     * What a repair's delivered final answer said in {@code check} -- or, where it was asked for
     * that once, its reply ({@code AgentLoop#askedOnce}); the same holds of {@code problems} above
     * -- as written, or null ({@link SkillSelfRepair#checked}).
     */
    private volatile Object reportedCheck;
    public Object reportedCheck() { return reportedCheck; }
    public void setReportedCheck(Object check) { this.reportedCheck = check; }

    public TaskOptions options() { return options; }
    public void setOptions(TaskOptions options) { this.options = options; }

    /**
     * Whether this task should stop: the stall watchdog stopped it, or the external source the
     * Stop button and the ops API write to says so.
     * <p>
     * Every check inside a step reads this -- the per-step check in {@code LocalExecutor}, the
     * {@code context::isCancelled} supplier handed to every tool, the {@link #progress} hook of
     * the task's model calls -- so a stop reaches a running step wherever that step checks, not
     * only the top of the next one. A skill does not check: it runs until it returns.
     */
    public boolean isCancelled() {
        if (stalled != null) return true;
        java.util.function.BooleanSupplier ext = externalCancel;
        return ext != null && ext.getAsBoolean();
    }

    /**
     * Attach the authoritative cancellation source for this task, normally
     * {@code () -> cancellationService.isCancelled(userId, taskId, startTimeMs)}. Set once at task
     * start.
     */
    public void setExternalCancel(java.util.function.BooleanSupplier supplier) { this.externalCancel = supplier; }

    /**
     * Attach what counts the tokens of a model call's attempt that ended without a reply --
     * stopped part-way, or cut by a timeout, a dropped connection or an error event -- which the
     * call's hook is told of ({@link com.ownclaw.llm.LlmProgress#billed}). Set once at task start,
     * to the loop's own accounting, so they are counted as a reply's tokens are.
     */
    public void setBilledWithoutReply(java.util.function.Consumer<com.ownclaw.llm.LlmResponse.Usage> account) {
        this.billedWithoutReply = account;
    }

    /**
     * The stall watchdog's stop, with the facts it stopped on: from here {@link #isCancelled()}
     * is true, and the task ends STALLED saying them. The watchdog stops no task while a model
     * call of it is under way ({@link #msSinceLastProgress}), but one can begin as it stops the
     * task: that call is ended too ({@link #interruptCall}), or at once when it hands over its
     * cancel ({@link #progress}). The first facts are kept.
     */
    public void stall(String facts) {
        if (stalled == null) stalled = facts;
        interruptCall();
    }

    /**
     * End the model call this task is waiting on, if it is waiting on one. A stop is otherwise
     * heard on the next event of the reply ({@link #progress}), and a call that sends nothing --
     * Ollama loading the model and reading the prompt, a cloud call before its first event, a
     * call waiting minutes to try again after an overload -- has no next event: it ran until its
     * read timeout, most of an hour for Ollama, or to the end of its wait.
     */
    public void interruptCall() {
        Runnable cancel = callInFlight;
        if (cancel != null) cancel.run();
    }

    /** What the stall watchdog stopped this task on, or null when it has not. */
    public String stalled() { return stalled; }

    /**
     * The hook for every model call made on this task's behalf ({@code withProgress}): each event
     * of the streamed reply is progress, and the time a call is under way is not counted as
     * silence at all ({@link #msSinceLastProgress}), so the stall watchdog never takes a call
     * that is still reading or answering for a stalled task; its end is progress too. Once the
     * task has been stopped, the next event ends the call by throwing
     * {@code TaskCancelledException}, instead of the stop waiting minutes for it. While the call
     * runs its cancel is kept here, so a stop ends it before any event too
     * ({@link #interruptCall}); one stopped before the call was under way ends it at once. What
     * an attempt that ended without a reply was billed for is counted
     * ({@link #setBilledWithoutReply}).
     */
    public com.ownclaw.llm.LlmProgress progress() {
        return new com.ownclaw.llm.LlmProgress() {
            @Override
            public void onProgress() {
                markProgress();
                if (isCancelled()) throw new com.ownclaw.core.TaskCancellationService.TaskCancelledException(taskId);
            }

            @Override
            public void calling(Runnable cancel) {
                // Marked before the call is let go, so the watchdog never reads the call gone
                // and the clock from before it.
                if (cancel == null) markProgress();
                callInFlight = cancel;
                if (cancel != null && isCancelled()) cancel.run();
            }

            @Override
            public void billed(com.ownclaw.llm.LlmResponse.Usage usage) {
                billedWithoutReply.accept(usage);
            }
        };
    }

    /** The step of the loop the task is on, from 1; 0 before its first. See {@link #setStep}. */
    private volatile int step;

    public int step() { return step; }

    /** Set by the loop as each step begins: the step a model call is made for ({@link #call}). */
    public void setStep(int step) { this.step = step; }

    /**
     * What a model call is for, as the owner reads it: "step 6", or "step 6, " and {@code what};
     * before the loop's first step, {@code what} alone, or "a model call" when there is none.
     */
    public String atStep(String what) {
        if (step == 0) return what == null ? "a model call" : what;
        return "step " + step + (what == null ? "" : ", " + what);
    }

    /** The model call of this task under way, or null. See {@link #call}. */
    private volatile LiveCall liveCall;

    /** Told when each model call of this task begins and ends. See {@link #setCallWatch}. */
    private volatile LiveCall.Watch callWatch = LiveCall.Watch.NONE;

    /**
     * Attach what is told when a model call of this task begins, and run when it ends -- the loop's,
     * which shows the owner the call's live state while it runs. Set once at task start; a context
     * made without the loop tells nobody.
     */
    public void setCallWatch(LiveCall.Watch watch) {
        this.callWatch = watch == null ? LiveCall.Watch.NONE : watch;
    }

    /**
     * A model call of this task, about to be made: its hook, which carries this task's own
     * ({@link #progress}) and keeps the call's live state ({@link LiveCall}). From here until it is
     * closed it is the task's call under way ({@link #liveCall}), and the watch is told of it.
     * Close it when the call has returned or failed.
     *
     * @param local   whether the call goes to the local model
     * @param purpose what it is for, as the owner reads it: "step 6", "step 6, delegation turn 1"
     */
    public LiveCall call(com.ownclaw.llm.LlmProvider provider, boolean local, String purpose) {
        LiveCall call = new LiveCall(this, progress(), provider, local, purpose);
        liveCall = call;
        call.whenEnded(callWatch.started(call));
        return call;
    }

    /** The model call of this task under way -- made with {@link #call} and not yet closed -- or null. */
    public LiveCall liveCall() { return liveCall; }

    /** {@code call} has ended, and is no longer the task's call under way. */
    void callEnded(LiveCall call) {
        if (liveCall == call) liveCall = null;
    }

    public String conversationSummary() { return conversationSummary; }
    public void setConversationSummary(String summary) { this.conversationSummary = summary; }

    /** The chat's messages as {@link #conversationSummary} writes them, each with its record and files. */
    private List<String> conversation = List.of();

    /** Each chat message the task folded to fit a model's window, as it is shown now, by its index. */
    private final Map<Integer, ContextFit.ChatFold> chatFolded = new HashMap<>();

    public synchronized void setConversation(List<String> messages) {
        setConversation(messages, Map.of());
    }

    /**
     * The chat's messages, and the images pasted with each, by the message's index: images the
     * cloud model is shown, each before the text of the message it came with
     * ({@code ThinkingEngine#anthropicTask}) -- the message's text says one was pasted there either way.
     */
    public synchronized void setConversation(List<String> messages,
                                             Map<Integer, List<com.ownclaw.conversation.FileStorageService.PastedImage>> images) {
        conversation = List.copyOf(messages);
        var flat = new java.util.ArrayList<ChatImage>();
        for (int i = 0; i < conversation.size(); i++) {
            for (var image : images.getOrDefault(i, List.of())) flat.add(new ChatImage(i, image));
        }
        chatImages = List.copyOf(flat);
        chatImagesFolded = 0;
    }

    /** An image pasted with message {@code message} of the chat. */
    private record ChatImage(int message, com.ownclaw.conversation.FileStorageService.PastedImage image) {}

    /** The chat's images, oldest first. */
    private List<ChatImage> chatImages = List.of();

    /**
     * How many of the chat's images, from the oldest, are shown by their lines alone, to keep a
     * request within what the API takes ({@link #fitImages}): a run from the oldest, so a number.
     */
    private int chatImagesFolded;

    /** Every image pasted with message {@code message} of the chat, shown or not. */
    public synchronized List<com.ownclaw.conversation.FileStorageService.PastedImage> conversationImages(int message) {
        return chatImages.stream().filter(c -> c.message() == message).map(ChatImage::image).toList();
    }

    /**
     * The images of message {@code message} of the chat a request shows the cloud model, before its
     * text: none once the message is folded to a line ({@link #fit}), and none of the oldest that
     * the API's limits leave no room for ({@link #fitImages}).
     */
    public synchronized List<com.ownclaw.conversation.FileStorageService.PastedImage> conversationImagesShown(int message) {
        ContextFit.ChatFold fold = chatFolded.get(message);
        if (fold != null && fold.line()) return List.of();
        var out = new java.util.ArrayList<com.ownclaw.conversation.FileStorageService.PastedImage>();
        for (int k = chatImagesFolded; k < chatImages.size(); k++) {
            if (chatImages.get(k).message() == message) out.add(chatImages.get(k).image());
        }
        return out;
    }

    /** How many images the chat holds. */
    public synchronized int conversationImageCount() {
        return chatImages.size();
    }

    /** Whether the task's pasted images were measured against one request's limits yet. */
    private volatile boolean imagesMeasured;

    /** The cloud model's window as this task asked it of the Models API: asked once, null when that failed. */
    private volatile Integer windowAsked;
    private volatile boolean windowAskedOnce;

    public boolean imagesMeasured() {
        return imagesMeasured;
    }

    public void measureImages() {
        imagesMeasured = true;
    }

    /** Whether the task did nothing worth remembering -- refused before any step -- so it is no episode. */
    private volatile boolean episodeForgotten;

    public void forgetEpisode() {
        episodeForgotten = true;
    }

    public boolean episodeForgotten() {
        return episodeForgotten;
    }

    /**
     * The cloud model's context window, as {@code provider} knows it -- or as the Models API tells it,
     * asked at most once in this task: a lookup that failed is not made again on every step, each
     * waiting out its timeout. Null when it is not known. Not under the context's lock: the lookup
     * is a request, and a Stop must reach the task meanwhile.
     */
    public Integer cloudWindow(com.ownclaw.llm.LlmProvider provider) {
        Integer known = provider.knownContextWindow();
        if (known != null) return known;
        if (windowAskedOnce) return windowAsked;
        Integer asked = provider.contextWindow(progress());
        windowAsked = asked;
        windowAskedOnce = true;
        return asked;
    }

    /**
     * Fold the chat's oldest images to their lines -- each message still says an image was pasted
     * with it -- so that a request's images are within what the Messages API takes: {@code maxImages}
     * images and {@code maxBytes} of them base64-encoded, this message's own counted with them. Those
     * are never folded. Returns how many fold now that this request had not folded already: on a
     * turn's first request, beyond those the last turn's had.
     * <p>
     * Only what the limits force, and no more: a folded image is gone for the model, and the owner
     * asked that nothing be dropped that need not be (folding to half the limit at once took 301 of
     * 601 where one would do). So past the limits, each turn that pastes an image folds one more of
     * the oldest, and writes the chat to the cache again -- the price of showing every image the
     * request can carry. Where the chat is folded to is a function of its images and this message's
     * alone: the fewest of the oldest that bring the request within both limits. It only moves on,
     * as the chat grows; folded, an image stays so for the rest of the task.
     */
    public synchronized int fitImages(int maxImages, long maxBytes) {
        int count = 0;
        long bytes = 0;
        for (Attachment p : pasted()) {
            count++;
            bytes += com.ownclaw.llm.LlmMessage.Image.base64Bytes(p.image().bytes());
        }
        // The chat as the last turn's request left it: its own images were that request's.
        int was = Math.max(chatImagesFolded, foldFor(0, 0, maxImages, maxBytes));
        int now = Math.max(was, foldFor(count, bytes, maxImages, maxBytes));
        chatImagesFolded = now;
        return now - was;
    }

    /** How many of the chat's images are shown by their lines alone now ({@link #fitImages}). */
    public synchronized int conversationImagesFolded() {
        return chatImagesFolded;
    }

    /**
     * The fewest of the chat's oldest images that, folded, bring a request carrying the rest and
     * {@code count} images of its own -- {@code bytes} of them -- within both limits; all of them
     * when even that does not.
     */
    private int foldFor(int count, long bytes, int maxImages, long maxBytes) {
        int shown = chatImages.size();
        long shownBytes = 0;
        for (ChatImage c : chatImages) shownBytes += com.ownclaw.llm.LlmMessage.Image.base64Bytes(c.image().bytes());
        int folded = 0;
        while (folded < chatImages.size() && (shown + count > maxImages || shownBytes + bytes > maxBytes)) {
            shownBytes -= com.ownclaw.llm.LlmMessage.Image.base64Bytes(chatImages.get(folded).image().bytes());
            shown--;
            folded++;
        }
        return folded;
    }

    /** The chat's messages, whole, in order. */
    public synchronized List<String> conversation() {
        return conversation;
    }

    /** The line the chat starts with under Prior Context. */
    public static final String CONVERSATION_HEADER = "### The conversation so far\n";

    /**
     * The chat as the prompt shows it under Prior Context: {@link #conversationSummary} itself,
     * the same bytes, until a message of it is folded ({@link #fitToWindow}); then each folded
     * message as it was folded, the rest whole.
     */
    public synchronized String conversationShown() {
        if (chatFolded.isEmpty() || conversation.isEmpty()) return conversationSummary;
        return CONVERSATION_HEADER + String.join("", conversationShownMessages()).strip();
    }

    /**
     * {@link #conversationShown}'s messages one by one, each as the chat holds it -- folded, once
     * it has been, else whole -- with nothing taken from its end: what Anthropic's request sends as
     * a block of its own, the same bytes on every later turn of the chat
     * ({@code ThinkingEngine#anthropicTask}). Empty for a task that came from no chat.
     */
    public synchronized List<String> conversationShownMessages() {
        var out = new java.util.ArrayList<String>(conversation.size());
        for (int i = 0; i < conversation.size(); i++) {
            ContextFit.ChatFold f = chatFolded.get(i);
            out.add(f != null ? f.shown() : conversation.get(i));
        }
        return out;
    }

    public String factsBeforeChat() { return factsBeforeChat; }
    public void setFactsBeforeChat(String facts) { this.factsBeforeChat = facts; }

    public String userPreferences() { return userPreferences; }
    public void setUserPreferences(String prefs) { this.userPreferences = prefs; }

    public CapabilityResolver.CapabilityHint capabilityHint() { return capabilityHint; }
    public void setCapabilityHint(CapabilityResolver.CapabilityHint hint) { this.capabilityHint = hint; }

    // ── Credential keys ──

    /**
     * The tool names offered to the model on the current step, or null for "no restriction".
     * <p>
     * Set by {@link ThinkingEngine} each step and read by {@link AgentLoop} before a registry
     * tool runs. It exists because withholding a tool from the provider's tools array is not
     * enforcement: the text protocol is still parsed, {@code tryParseAction} accepts any name,
     * and the loop resolves it straight off the full registry. This is the one place the
     * restriction becomes structural rather than advisory.
     */
    /**
     * Whether the local tier is usable, decided once for this task, or null if not yet asked.
     * <p>
     * A fact settled at task origin, like {@link #isUnattended()} and {@link #credentialKeys()}.
     * It was being re-probed on every reasoning step, which is a synchronous HTTP round trip on
     * the hot path — and worse, the answer feeds the tools array, which sits inside the
     * Anthropic cache prefix. One blipped probe mid-task would change the array, invalidate the
     * whole prefix and re-bill six figures of cached tokens at full rate, while handing the
     * cloud the registry for one step and taking it away the next.
     * <p>
     * Nothing is lost by deciding once. A local tier that dies mid-task fails its next
     * delegation, and that failed turn is exactly what restores the registry for the rest of
     * the task.
     */
    public Boolean localTierReady() { return localTierReady; }
    public void setLocalTierReady(boolean ready) { this.localTierReady = ready; }

    public java.util.Set<String> offeredTools() { return offeredTools; }
    public void setOfferedTools(java.util.Set<String> names) { this.offeredTools = names; }

    public List<String> credentialKeys() { return credentialKeys; }

    /**
     * The names the vault holds now, or null when that is not known -- nothing was given to
     * read it with, or it cannot be read. For what is said to be missing from it (a skill that
     * was refused is told which credentials have yet to be stored): {@link #credentialKeys()} is
     * what it held when the task began, so one stored since was still named, and it is no names
     * at all when the start could not read it, so every one was.
     */
    public List<String> vaultNamesNow() {
        if (vaultNames == null) return null;
        try {
            return vaultNames.get();
        } catch (RuntimeException unread) {
            return null;
        }
    }

    /** How {@link #vaultNamesNow()} reads the vault: set where the task starts. */
    public void setVaultNames(java.util.function.Supplier<List<String>> names) { this.vaultNames = names; }
    /**
     * The names the vault holds, as the prompts name them -- those made of letters, digits, '_',
     * '.' and '-'. One stored before /cred set checked names can be a value typed where the name
     * goes, "SMTP_PASS=HUNTER2", "P@SSW0RD!", and every prompt carried it to the cloud model. A
     * name of an older spelling that is only a name -- "ROUTER-PASS" -- stays: a skill reads it.
     */
    public void setCredentialKeys(List<String> keys) {
        this.credentialKeys = keys == null ? List.of()
                : keys.stream().filter(k -> k.matches("[A-Za-z][A-Za-z0-9_.-]*")).toList();
    }

    /** The owner's most used skills, best first: some of the tools the local model starts with. */
    private volatile List<String> usualTools = List.of();

    public List<String> usualTools() { return usualTools; }
    public void setUsualTools(List<String> names) { this.usualTools = names != null ? names : List.of(); }

    /**
     * Skills this task's model was offered beyond its usual ones, and when: seeded on its first
     * step, then added to -- find_tools's matches, a skill it creates. Each addition is a TOOLS
     * message after the steps there were when it was made ({@code ThinkingEngine}), so what the
     * model has read stays as it was. Null until seeded.
     *
     * @param afterSteps how many steps the trajectory held when the tools were added
     */
    public record ToolsAdded(int afterSteps, List<String> names) {}

    private List<ToolsAdded> toolsAdded;

    /** Every addition, in order; null until the task's tools were seeded. */
    public synchronized List<ToolsAdded> toolsAdded() {
        return toolsAdded == null ? null : List.copyOf(toolsAdded);
    }

    /** The task's first tools, offered before the step about to be asked for. */
    public synchronized void seedTaskTools(java.util.Collection<String> names) {
        add(names, trajectory.size());
    }

    /** Tools the step being taken found or made, offered after it: from the next step. */
    public synchronized void addTaskTools(java.util.Collection<String> names) {
        add(names, trajectory.size() + 1);
    }

    /** The names not offered before, as one addition. */
    private void add(java.util.Collection<String> names, int afterSteps) {
        if (toolsAdded == null) toolsAdded = new java.util.ArrayList<>();
        var known = new java.util.HashSet<String>();
        toolsAdded.forEach(a -> known.addAll(a.names()));
        List<String> fresh = names.stream().distinct().filter(n -> !known.contains(n)).toList();
        if (!fresh.isEmpty() || toolsAdded.isEmpty()) toolsAdded.add(new ToolsAdded(afterSteps, fresh));
    }

    /** See {@link #orchestratedFirst}; null before the task's first native cloud step. */
    private Boolean orchestratedFirst;
    /** See {@link #skillsOfferedAfter}. */
    private Integer skillsOfferedAfter;

    /**
     * A native step of the cloud model is about to be asked ({@code ThinkingEngine}), and whether
     * it orchestrates only -- is given no skill to run -- or is given skills. The first such step
     * decides the task's {@link #orchestratedFirst}; the first that is given skills, its
     * {@link #skillsOfferedAfter}.
     */
    public synchronized void cloudStep(boolean orchestratesOnly) {
        if (orchestratedFirst == null) orchestratedFirst = orchestratesOnly;
        if (!orchestratesOnly && skillsOfferedAfter == null) skillsOfferedAfter = trajectory.size();
    }

    /**
     * Whether this task's cloud model was asked to orchestrate only on its first step: then every
     * skill is deferred in its tools for the whole task, the usual ones too, so that the tools --
     * the front of the provider's cached prefix -- are the same bytes when a failed delegation
     * gives it the skills after all.
     */
    public synchronized boolean orchestratedFirst() {
        return Boolean.TRUE.equals(orchestratedFirst);
    }

    /** See {@link #orchestrationNote}; null until the task's first step that sends it. */
    private String orchestrationNote;

    /**
     * What delegate's description adds on this task ({@code ThinkingEngine#orchestrationNote}):
     * written by {@code first} on the first step that sends it, and those bytes on every step
     * after, whatever the skills it names have become. The description is in the tools, the front
     * of the provider's cached prefix, and the note quotes each skill's own first sentence and
     * parameters -- which a task's own skill_create can change, and then the next request wrote
     * the whole conversation to the cache again (97,000 tokens, $0.53, on 2026-11-16).
     */
    public synchronized String orchestrationNote(java.util.function.Supplier<String> first) {
        if (orchestrationNote == null) orchestrationNote = first.get();
        return orchestrationNote;
    }

    /**
     * How many steps the trajectory held when this task's cloud model was first given skills to
     * run -- on its first step, or when a delegation had failed -- or null while it has not been.
     */
    public synchronized Integer skillsOfferedAfter() {
        return skillsOfferedAfter;
    }

    /**
     * The credential key prefixes that mark a personal-content source
     * ({@code ownclaw.privacy.personal-sources}), set from the configuration at task start.
     */
    public void setPersonalSources(List<String> prefixes) {
        this.personalSources = prefixes == null ? List.of() : List.copyOf(prefixes);
    }

    /**
     * Whether a skill that needs these credentials reads a personal-content source: one of the
     * keys starts with a {@link #setPersonalSources} prefix -- IMAP_ and POP3_ by default, which
     * is reading mail.
     */
    public boolean readsPersonalSource(List<String> requiredCredentials) {
        if (requiredCredentials == null) return false;
        for (String key : requiredCredentials) {
            if (key == null) continue;
            String k = key.toUpperCase(java.util.Locale.ROOT);
            for (String prefix : personalSources) {
                if (k.startsWith(prefix.toUpperCase(java.util.Locale.ROOT))) return true;
            }
        }
        return false;
    }

    // ── Token tracking ──

    // Synchronized: the local model's summaries of private results are counted from their own
    // thread (TaskChat), beside the task's.

    /**
     * Count local tokens on the task -- unless its ending has been written ({@link #closeCounters}):
     * then they are not counted here, and the caller records them apart.
     *
     * @return whether they were counted
     */
    public synchronized boolean addLocalTokens(int tokens) {
        if (countersClosed) return false;
        this.localTokens += tokens;
        return true;
    }
    /** Count what a cloud reply was billed for, each kind of token apart. */
    public synchronized void addCloudTokens(com.ownclaw.llm.LlmResponse reply) {
        cloudInputTokens += reply.promptTokens();
        cloudOutputTokens += reply.completionTokens();
        cloudCacheReadTokens += reply.cacheReadTokens();
        cloudCacheWriteTokens += reply.cacheCreationTokens();
    }

    public synchronized int localTokens() { return localTokens; }

    /**
     * Every cloud token billed, the four kinds together: what the task's records, its ending and
     * the day's usage count. A cache read costs a tenth of a new input token, so this is no measure
     * of cost: {@link #cloudUse} is.
     */
    public synchronized int cloudTokens() {
        return cloudInputTokens + cloudOutputTokens + cloudCacheReadTokens + cloudCacheWriteTokens;
    }

    /**
     * The cloud's tokens kind by kind and what they cost, under the names the task page's totals
     * use (promptTokens is the new input, the cache's tokens apart), for the page to show live.
     */
    public synchronized Map<String, Object> cloudUse() {
        var use = new java.util.LinkedHashMap<String, Object>();
        use.put("promptTokens", cloudInputTokens);
        use.put("completionTokens", cloudOutputTokens);
        use.put("cacheReadTokens", cloudCacheReadTokens);
        use.put("cacheWriteTokens", cloudCacheWriteTokens);
        use.put("costUsd", cloudCostUsd);
        return use;
    }

    /**
     * The task is ending: from now on its counters stay as its ending reads and records them. A
     * summary of a private result whose reply came back just as the task ended is billed after
     * it (TaskChat), and its tokens are then not added here ({@link #addLocalTokens}).
     */
    public synchronized void closeCounters() { countersClosed = true; }

    /** What a cloud call made for this task cost, in USD, at the rates ModelPricing knows. */
    public synchronized void addCloudCost(double usd) { this.cloudCostUsd += usd; }
    /** What this task's cloud calls have cost so far, in USD; a progress message's header shows it. */
    public synchronized double cloudCostUsd() { return cloudCostUsd; }

    /** Whether the cloud model has taken a step of this task, and what its latest cost; see {@link #returnCostUsd}. */
    private boolean cloudLooked;
    private Double returnCostUsd;

    /** The cloud model has taken a step of this task, which cost {@code usd}. */
    void cloudLooked(double usd) {
        if (cloudLooked) returnCostUsd = usd;
        cloudLooked = true;
    }

    /**
     * What it costs, in USD, that the work comes back to the cloud model once more: what its latest
     * step cost, or null before its second. The first tells nothing of it: it writes the tools and
     * the chat to the provider's cache, which the steps after it read at a tenth of the price.
     */
    Double returnCostUsd() { return returnCostUsd; }

    /** See {@link #goalNeeded}. */
    private boolean goalNeeded;

    /**
     * Whether what the cloud model hands over in this step needs a goal, for the local model to
     * carry on with after the exact calls: the work coming back to the cloud costs more than the
     * local model's time ({@code AgentLoop#goalNeeded}, which decides it before each step).
     */
    boolean goalNeeded() { return goalNeeded; }
    void setGoalNeeded(boolean needed) { this.goalNeeded = needed; }

    // ── Progress ──

    /** The chat this task reports its progress in; {@link TaskChat#NONE} when it has none. */
    public TaskChat chat() { return chat; }
    public void setChat(TaskChat chat) { this.chat = chat == null ? TaskChat.NONE : chat; }

    /** What the owner sends in this task's chat while it runs; null when nobody can write to it. */
    private volatile com.ownclaw.core.Inbox inbox;

    public com.ownclaw.core.Inbox inbox() { return inbox; }
    public void setInbox(com.ownclaw.core.Inbox inbox) { this.inbox = inbox; }

    /**
     * What the model is told of the tool calls its last reply made beyond the one a step runs,
     * or null: the loop sets it after the step is decided and adds it to the observation the
     * step records ({@code AgentLoop.recordAndEmitObservation}), once.
     */
    void setCallsNotRun(String note) { this.callsNotRun = note; }

    /** Whether there is a {@link #setCallsNotRun} note still to be taken. */
    boolean hasCallsNotRun() { return callsNotRun != null; }

    /** {@link #setCallsNotRun}'s note, taken: null after the first time. */
    String takeCallsNotRun() {
        String note = callsNotRun;
        callsNotRun = null;
        return note;
    }

    // ── File attachments ──

    /**
     * Register a file sent with this message: a PRIVATE artifact, and one of the task's files.
     * <p>
     * PRIVATE whoever is watching: a file sent to this assistant is not a file sent to the
     * cloud, and a statement or a contract is exactly what should not go there. The text of a
     * text upload is indexed for the canary; a file that is not text has none, and
     * {@link #decide} is its guard.
     */
    public synchronized Artifact addFile(String fileId, String text, List<String> why) {
        Artifact a = addArtifact("attachment", Map.of("fileId", fileId), Map.of("fileId", fileId),
                text == null ? "" : text, true,
                new Artifact.Decision(com.ownclaw.privacy.Label.PRIVATE, why));
        attachments.add(new Attachment(a, null));
        return a;
    }

    /** {@link #addPastedImage(com.ownclaw.conversation.FileStorageService.PastedImage, List, String)}, of a file that holds the picture alone. */
    public synchronized Artifact addPastedImage(com.ownclaw.conversation.FileStorageService.PastedImage image,
                                                List<String> why) {
        return addPastedImage(image, why, null);
    }

    /**
     * Register an image the owner pasted into the web chat box, which the cloud model is shown --
     * its file marked so when it was uploaded (FileStorageService): a PUBLIC artifact. Every skill is
     * handed it as it is handed a file ({@link #attachmentIds}), and it makes no result private: the
     * owner lets the cloud model see it, and it sees it whole (his decision of 2026-11-26) -- the
     * picture, and what its file carries beside it, {@code fileData} ({@code ImageFileData}): the
     * artifact's text, given as a shared file's is ({@link #sharedFiles}), folded and read as one's.
     * Null when the file holds the picture alone. A private file sent with it still makes every
     * result private ({@link #decide}).
     */
    public synchronized Artifact addPastedImage(com.ownclaw.conversation.FileStorageService.PastedImage image,
                                                List<String> why, String fileData) {
        Artifact a = addArtifact("attachment", Map.of("fileId", image.fileId()), Map.of("fileId", image.fileId()),
                fileData == null ? "" : fileData, true, new Artifact.Decision(com.ownclaw.privacy.Label.PUBLIC, why));
        attachments.add(new Attachment(a, image, fileData != null, null));
        return a;
    }

    /**
     * The files registered for this task that make every result of it PRIVATE, in order: each private
     * file ({@link #privateFiles}). An image the owner lets the cloud model see makes none: it is
     * given what its file carries beside the picture too.
     */
    public synchronized List<Artifact> files() {
        return privateFiles();
    }

    /** The private files registered for this task, in order: those the cloud is never shown. */
    public synchronized List<Artifact> privateFiles() {
        return attachments.stream().filter(p -> !p.shared() && p.image() == null).map(Attachment::artifact).toList();
    }

    /**
     * The files the owner lets the cloud model read, registered for this task, in order
     * ({@link #addSharedFile}) -- and the images whose file data it is given ({@link #addPastedImage}).
     */
    public synchronized List<Artifact> sharedFiles() {
        return attachments.stream().filter(Attachment::shared).map(Attachment::artifact).toList();
    }

    /** The name of the {@code index}th of {@link #sharedFiles}, from 0, on one line. */
    public synchronized String sharedFileName(int index) {
        return oneLine(attachments.stream().filter(Attachment::shared).toList().get(index).name());
    }

    /** The file of this task the owner lets the cloud model read whose handle is {{handle}}; null for any other. */
    public synchronized Artifact sharedFile(long handle) {
        return sharedFiles().stream().filter(f -> f.n() == handle).findFirst().orElse(null);
    }

    /**
     * Register a file the owner lets the cloud model read (his choice of 2026-11-26, file by file):
     * a PUBLIC artifact, its text whole when it is text, which no result of the task is made private
     * by. Every skill is handed it, as any file. Its name is kept beside it, not in the why: the why
     * is in the task's events, which the ops page shows.
     */
    public synchronized Artifact addSharedFile(String fileId, String text, List<String> why, String name) {
        Artifact a = addArtifact("attachment", Map.of("fileId", fileId), Map.of("fileId", fileId),
                text == null ? "" : text, true, new Artifact.Decision(com.ownclaw.privacy.Label.PUBLIC, why));
        attachments.add(new Attachment(a, null, true, name));
        return a;
    }

    /**
     * The {@code index}th of {@link #sharedFiles}' text, from 0, as the prompts show it: folded, once
     * it has been ({@link #fit}), and otherwise whole.
     */
    public synchronized String sharedFileShown(int index) {
        String f = filesFolded.get(index);
        return f != null ? f : sharedFiles().get(index).output();
    }

    /** Each shared file's text the task folded to fit a model's window, as it is shown now, by its index in sharedFiles. */
    private final Map<Integer, String> filesFolded = new HashMap<>();

    /** The images pasted with this message, shown to the cloud model, in order. */
    public synchronized List<Attachment> pasted() {
        return attachments.stream().filter(p -> p.image() != null).toList();
    }

    /**
     * The ids of the registered files, private ones and pasted images, in the order they came:
     * what every skill is handed as {@code _attached_files}.
     * <p>
     * Derived from the one list {@link #files()} and {@link #pasted()} are views of, rather than
     * set beside it, so the list a skill is given and the list {@link #decide} labels by cannot
     * drift apart. An id that was not registered -- missing, or another user's file -- is never
     * handed to a skill.
     */
    public synchronized List<String> attachmentIds() {
        return attachments.stream().map(p -> String.valueOf(p.artifact().written().get("fileId"))).toList();
    }

    /**
     * What a skill run for this task is handed, the loop's call and a delegation's alike: the
     * stop to poll, the task's files, and where its progress reports go. Each report is progress
     * for the stall watchdog ({@link #markProgress}) and then shown, as {@code shown} shows it.
     * One rule for both paths: a report counted on one of them only let the watchdog stop a scan
     * the owner watched report its progress for ten minutes, and tell him nothing had moved.
     */
    public com.ownclaw.agent.tools.ToolExecutionContext toolContext(
            com.ownclaw.sandbox.SandboxManager.ProgressCallback shown) {
        return new com.ownclaw.agent.tools.ToolExecutionContext(userId, taskId, null, this::isCancelled,
                (message, percent) -> {
                    markProgress();
                    shown.onProgress(message, percent);
                },
                attachmentIds());
    }

    /** Whether the chat has been told the pasted images are not seen on the local model ({@code AgentLoop#imagesNotSeen}). */
    private boolean imagesNotSeenTold;

    /** True the first time only: the chat is told once. */
    synchronized boolean imagesNotSeenTold() {
        if (imagesNotSeenTold) return false;
        imagesNotSeenTold = true;
        return true;
    }

    // ── artifacts ──

    /**
     * Record a result as the next artifact of this task and return it, numbered.
     * <p>
     * Numbering is task-wide and never resets: {@code {{3}}} means one thing to the cloud's
     * descriptor, the egress ledger and the events row. (Inside a delegation the local model
     * counts only that delegation's results, from {{1}}.) A PRIVATE artifact's bytes are indexed
     * for the canary here — unless the decision says it is PRIVATE only for when it was made; a
     * PUBLIC one's never are, because they may go.
     */
    public synchronized Artifact addArtifact(String tool, Map<String, Object> written,
                                             Map<String, Object> resolved, String output,
                                             boolean success, Artifact.Decision decision) {
        Artifact a = new Artifact(artifacts.size() + 1, tool, written, resolved, output, success,
                decision.label(), decision.why(), decision.indexed(), decision.shownError());
        artifacts.add(a);
        if (a.isPrivate() && a.indexed()) privateIndex.addPrivate(a.n(), a.output());
        return a;
    }

    /**
     * The label for a result about to be recorded — one place, for both paths.
     * <p>
     * From the call's own facts ({@link Artifact#labelFor}: a personal-content source, a PRIVATE
     * result pulled in); then, inside a delegation whose local model has read private data
     * ({@code tainted}), PRIVATE regardless, because anything it typed from then on can carry
     * what it read. Such a result is not indexed for the canary, and neither is one that is
     * PRIVATE only because it pulled in such a result: its bytes are the same public page one hop
     * on, and indexing them is what made the cloud's own later fetch of that page trip the
     * canary. In a task holding a private file every result is PRIVATE and unindexed -- so the
     * cloud sees each as a handle, a kind and a size. An image the owner pasted is no such file: the
     * cloud model is shown it ({@link #addPastedImage}).
     * <p>
     * Last, the bytes themselves: a result its own facts call PUBLIC whose {@code output} repeats
     * a PRIVATE one ({@link #firstLeakIn}) is PRIVATE -- "repeats {{N}}" -- and unindexed, like
     * every result that is PRIVATE only because of what it carries from another: the run it
     * repeats is {{N}}'s, and {{N}} is indexed. It is the question the gateway asks of each part
     * it scans, asked here first. Shown to the cloud, the result would have been refused at the
     * door on the next step and the task would have ended there; labelled, the cloud reads a
     * description of it and the task goes on.
     * <p>
     * A run is 32 characters, and some runs are nobody's in particular: a Python traceback opens
     * with "Traceback (most recent call last)", which is one window, and web pages share their
     * standard head. After a skill that reads a personal source has failed with a traceback, or
     * returned a page, a public result carrying the same boilerplate repeats it, and is withheld
     * whole: the cloud
     * is told that the public skill failed but not why, and cannot repair it from the error. The
     * same collision used to end the task at the door.
     *
     * @param output the result's text, as it will be recorded
     */
    public Artifact.Decision decide(List<String> requiredCredentials, List<Artifact> used,
                                    boolean tainted, String output) {
        return decide(requiredCredentials, used, tainted, output, null);
    }

    /**
     * {@link #decide(List, List, boolean, String)} of a call that failed with {@code error}
     * ({@code ToolResult#error}): null for one that did not fail, or said nothing of its own.
     * <p>
     * A result that is PRIVATE only because the task holds a private file -- not a personal
     * source's, not one that pulled in a private result, not one written after the local model
     * read private data -- and that failed, is shown to the cloud with its error beside its
     * descriptor ({@code Artifact#shownError}): the owner's decision of 2026-11-26, after a task's
     * cloud spent three steps asking the local model which kind of error a skill had hit, unable
     * to repair it. Never its output, which is what the skill read; never an error that repeats a
     * run of a private result of the task -- the text of a file the owner sent, what a skill read
     * out of a PDF ({@link #firstRunOf}): then it is withheld, and the descriptor says the error
     * repeats it.
     */
    public Artifact.Decision decide(List<String> requiredCredentials, List<Artifact> used,
                                    boolean tainted, String output, String error) {
        boolean personal = readsPersonalSource(requiredCredentials);
        Artifact.Decision own = Artifact.labelFor(personal, used);
        if (own.label() == com.ownclaw.privacy.Label.PUBLIC) {
            if (tainted) {
                return new Artifact.Decision(com.ownclaw.privacy.Label.PRIVATE,
                        List.of("after private data in this delegation"), false);
            }
            // Every skill run in a task holding a file is handed it, and can reach it without a
            // reference -- through _attached_files, or by opening the uploads directory itself --
            // so what it returns is the file's as far as anyone can tell.
            List<Artifact> files = files();
            if (!files.isEmpty()) {
                if (error == null || error.isBlank()) {
                    return new Artifact.Decision(com.ownclaw.privacy.Label.PRIVATE,
                            List.of(givenTheFiles(files)), false);
                }
                List<Artifact> held;
                synchronized (this) {
                    held = List.copyOf(artifacts);
                }
                com.ownclaw.privacy.PrivateIndex.Hit repeats = firstRunOf(held, error);
                return repeats == null
                        ? new Artifact.Decision(com.ownclaw.privacy.Label.PRIVATE, List.of(givenTheFiles(files)), false,
                                error.strip())
                        : new Artifact.Decision(com.ownclaw.privacy.Label.PRIVATE,
                                List.of(givenTheFiles(files), "its error repeats {{" + repeats.handle() + "}}"), false);
            }
            com.ownclaw.privacy.PrivateIndex.Hit repeated = firstLeakIn(output);
            if (repeated != null) {
                return new Artifact.Decision(com.ownclaw.privacy.Label.PRIVATE,
                        List.of("repeats {{" + repeated.handle() + "}}"), false);
            }
            return own;
        }
        // Not indexed on a file task, a personal source's result or not: an indexed result's
        // descriptor shows its JSON key names and booleans, which for a statement parser are the
        // statement. Every skill is handed the file, a mail reader too, so its keys can be the
        // file's data. References still resolve; the cloud forwards the whole {{N}} instead of a
        // field. (What the local model writes after reading such a result is checked against it
        // all the same: LocalExecutor.recordAnswer.)
        boolean unindexed = !files().isEmpty() || (!personal && used != null
                && used.stream().filter(Artifact::isPrivate).noneMatch(Artifact::indexed));
        return unindexed ? new Artifact.Decision(own.label(), own.why(), false) : own;
    }

    /** "given the file {{1}}" -- the reason, by handle, never by name. */
    private static String givenTheFiles(List<Artifact> files) {
        return (files.size() == 1 ? "given the file " : "given the files ")
                + String.join(", ", files.stream().map(Artifact::handle).toList());
    }

    /**
     * Whether a delegation in this task has had its local model read private data. A later
     * delegation starts from that: the local model can have written what it read into a file or
     * a note, and the next delegation reading it back would otherwise see a PUBLIC result.
     */
    private volatile boolean localTierReadPrivate;

    public boolean localTierReadPrivate() {
        return localTierReadPrivate;
    }

    public void markLocalTierReadPrivate() {
        localTierReadPrivate = true;
    }

    /**
     * Why the rest of this task runs on the local model -- the cloud model could not be reached
     * ({@code AgentLoop}) -- or null while it does not. Every model call of the task chooses
     * through {@link LlmRouter#selectProvider}, which reads it. The next task tries the cloud again.
     */
    private volatile String onLocalBecause;

    public boolean onLocal() {
        return onLocalBecause != null;
    }

    public String onLocalBecause() {
        return onLocalBecause;
    }

    public void goLocal(String because) {
        onLocalBecause = because;
    }

    /**
     * Cloud calls of this task in a row whose connection failed. The first is asked again on the
     * cloud -- a connection that broke off once is often back -- and the second moves the task to
     * the local model ({@code AgentLoop}); a cloud reply sets it back to none.
     */
    private volatile int cloudConnectionFailures;

    public int countCloudConnectionFailure() {
        return ++cloudConnectionFailures;
    }

    public void cloudAnswered() {
        cloudConnectionFailures = 0;
    }

    /**
     * Whether the provider has declined a step of this task as reasoning extraction. From then on
     * the model is asked for no words beside its calls ({@code ThinkingEngine#quiet}): the progress
     * update a chat's steps ask for is what is left that could set the check off -- the words the
     * model wrote beside its earlier calls are never replayed to the cloud
     * ({@link AgentTrajectory.Turn#actionText}). That is asked at the end of the conversation, so
     * the request is the one the provider has cached up to there. A step declined although it
     * asked for nothing is the same request again: it goes the way of any refusal
     * ({@code AgentLoop}).
     * <p>
     * There was a second stage, after a second decline: the earlier words no longer replayed,
     * which rewrote every step the provider had cached. In the two weeks to 18 Nov 2026 the first
     * stage's retry -- nothing asked for, the earlier words still replayed under a key called
     * "reasoning" -- was declined 9 times out of 10 and the second's passed 10 times out of 10, so
     * what the second stage withheld is withheld from every task's first step, and the stage is gone.
     */
    private volatile boolean declinedAsReasoning;

    /** Whether the provider has declined a step of this task as reasoning extraction. */
    public boolean declinedAsReasoning() {
        return declinedAsReasoning;
    }

    public void markDeclinedAsReasoning() {
        declinedAsReasoning = true;
    }

    /** The steps whose results are shown folded ({@link ContextFit}), by their index in the trajectory. */
    private final Map<Integer, ContextFit.Fold> folded = new java.util.HashMap<>();

    /** How many rounds of folding this overflow has had: none again once a request fits ({@link #fitted}). */
    private int fitRounds;

    /** The size of the last request a think call sent, in characters ({@link #requestSize}). */
    private long lastRequestChars;

    /**
     * The characters that fit, by the last overflow: the window it named, at
     * {@link ContextFit#CHARS_PER_TOKEN}, or the size its last round aimed under where it named
     * none. 0 before any.
     */
    private long fitBudget;

    /** The model the last overflow was on: its budget holds for it alone. */
    private String fitModel;

    /**
     * The size of the request a think call is about to send to {@code model}: its messages and the
     * tools it offers in full, in characters. What a fold measures the request that did not fit by.
     * A request to another model than the last overflow's drops that overflow's budget: a cloud
     * window's worth read on the local model overflows it ({@link #readChunk}).
     */
    public synchronized void requestSize(long chars, String model) {
        requestSize(chars, model, false);
    }

    /**
     * {@link #requestSize(long, String)} of a request that carried images, or did not: a fold then
     * counts what folding a chat message frees of its images only where they were sent.
     */
    public synchronized void requestSize(long chars, String model, boolean images) {
        lastRequestImages = images;
        lastRequestChars = chars;
        if (fitModel != null && !fitModel.equals(model)) {
            fitBudget = 0;
            fitModel = null;
        }
        lastModel = model;
    }

    /** {@link #requestSize(long, String)} to the model of the last request. */
    public void requestSize(long chars) {
        requestSize(chars, lastModel, lastRequestImages);
    }

    /** Whether the last request carried images ({@link #requestSize(long, String, boolean)}). */
    private boolean lastRequestImages;

    private String lastModel;

    /** How a result is cut to be read in parts; by default without the user's named values. */
    private volatile java.util.function.Function<String, com.ownclaw.privacy.Redactor.Cuttable> cutter;

    /** The cut with the user's named values ({@code Redactor#cuttable(String, String, Map)}). */
    public void setCutter(java.util.function.Function<String, com.ownclaw.privacy.Redactor.Cuttable> cutter) {
        this.cutter = cutter;
    }

    /** A request fitted the model's window: a later overflow starts its rounds again. */
    public synchronized void fitted() {
        fitRounds = 0;
    }

    /**
     * A step's result as the think prompts show it: folded, once it has been ({@link #fitToWindow}),
     * and otherwise whole ({@link AgentTrajectory.Turn#observationText}).
     *
     * @param index the step's index in the trajectory, from 0
     */
    public synchronized String observationShown(int index, AgentTrajectory.Turn turn) {
        ContextFit.Fold f = folded.get(index);
        return f != null ? f.shown() : turn.observationText();
    }

    /**
     * How much of a result read_result reads when the model does not say: half the room the last
     * request left in the window ({@link ContextFit#chunk}); 0, the rest of it, before anything was
     * folded.
     */
    public synchronized long readChunk() {
        return fitBudget <= 0 ? 0 : ContextFit.chunk(fitBudget, lastRequestChars);
    }

    /**
     * A result of this task as a model may read it in parts: its secrets and the vault's values
     * removed ({@link com.ownclaw.privacy.Redactor#cuttable}).
     */
    public com.ownclaw.privacy.Redactor.Cuttable readable(String output) {
        var c = cutter;
        return c != null ? c.apply(output) : com.ownclaw.privacy.Redactor.cuttable(output, secretValues());
    }

    /**
     * The last request did not fit the model's window: fold the results that make it fit, as far
     * as there are results left to fold ({@link ContextFit#plan}). Returns the steps folded now,
     * by index from 0, largest first; none when nothing is left to fold, and the task cannot be
     * made to fit.
     *
     * @param window the model's window in tokens, as the provider named it; null when it did not
     */
    public synchronized List<Integer> fitToWindow(Integer window) {
        return fit(window).steps();
    }

    /**
     * {@link #fitToWindow}, the chat's messages among what folds: the task's results and the
     * chat's longest messages first, by size, then the chat's oldest messages, each to a line
     * ({@link ContextFit#planChat}). Returns what was folded; nothing when nothing is left to fold.
     */
    public synchronized ContextFit.Folded fit(Integer window) {
        // A chat message's images count towards it, as the model reads them; a message folded to a
        // line shows them no longer (conversationImagesShown).
        var plan = ContextFit.plan(trajectory.turns(), folded, conversation, chatFolded,
                sharedFiles().stream().map(f -> new ContextFit.FileText(f.n(), f.output())).toList(), filesFolded,
                lastRequestChars, window, fitRounds, this::readable,
                i -> !lastRequestImages ? 0L : (long) Math.ceil(conversationImagesShown(i).stream()
                        .mapToLong(im -> com.ownclaw.llm.LlmMessage.Image.tokens(im.width(), im.height())).sum()
                        * ContextFit.CHARS_PER_TOKEN),
                i -> conversationImages(i).size());
        if (plan.isEmpty()) return plan;
        fitBudget = window != null && window > 0 ? (long) (window * ContextFit.CHARS_PER_TOKEN)
                : ContextFit.target(lastRequestChars, null, fitRounds);
        fitModel = lastModel;
        fitRounds++;
        for (int i : plan.steps()) folded.put(i, plan.stepFolds().get(i));
        chatFolded.putAll(plan.chat());
        filesFolded.putAll(plan.files());
        return plan;
    }

    /**
     * Every artifact so far, in handle order — a read-only VIEW, not a copy, so a delegation
     * that records results sees them in the same list it resolves references against.
     */
    /** A call of this skill was not run: its user has not granted it a credential it declares. */
    public void notAllowed(String skill) {
        notAllowed.add(skill);
    }

    /** The skills {@link #notAllowed(String)} named, in the order they were first refused. */
    public List<String> notAllowed() {
        synchronized (notAllowed) {
            return List.copyOf(notAllowed);
        }
    }

    public List<Artifact> artifacts() {
        return java.util.Collections.unmodifiableList(artifacts);
    }

    /** The most recently recorded artifact — the one the step just executed. */
    /**
     * True once: for the step that recorded this artifact, and no later step.
     * <p>
     * {@code attributedThrough} is the highest artifact number already reported in the ops log.
     * An artifact belongs to exactly one step. Without the mark, a step that recorded nothing —
     * a tool not found, a critic block — inherited the previous step's handle, label and hash,
     * and the ops page named a tool that had never run.
     */
    private int attributedThrough = 0;

    public synchronized boolean claimArtifact(int n) {
        if (n <= attributedThrough) return false;
        attributedThrough = n;
        return true;
    }

    /** Claim everything recorded so far — a delegation reports its own artifacts. */
    public synchronized void claimAllArtifacts() {
        attributedThrough = lastArtifact().map(Artifact::n).orElse(attributedThrough);
    }

    public synchronized java.util.Optional<Artifact> lastArtifact() {
        return artifacts.isEmpty() ? java.util.Optional.empty()
                : java.util.Optional.of(artifacts.get(artifacts.size() - 1));
    }

    /** See {@link #markShown}. */
    private final java.util.Set<Integer> shown = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The task's answer or question shows this result in full: the one it placed, and each local
     * answer it carries for the owner ({@code AgentLoop.answerFor}). The ending of a task waiting
     * for an answer then lists it as shown above instead of repeating it.
     */
    public void markShown(Artifact a) { shown.add(a.n()); }

    /** Whether the task's answer or question shows this result in full. See {@link #markShown}. */
    public boolean isShown(Artifact a) { return shown.contains(a.n()); }

    /**
     * The answer that showed results was not delivered after all -- the task was stopped while it
     * was being asked about it ({@code AgentLoop#askedOnce}) -- so no result is on the screen: the
     * ending lists each in full, where "shown above" would leave a private one nowhere.
     */
    public void nothingShown() { shown.clear(); }

    /**
     * The secret vault values this task's text is scrubbed of: those the vault holds now
     * ({@link com.ownclaw.privacy.VaultSecrets}), and every one decrypted as it started -- a
     * password stored with /cred set while the task runs reaches its skills at once, and is
     * scrubbed from what it says from then on; the one it replaced still is, and so is one
     * deleted while it runs, for the task's earlier results hold them and are read again for
     * every model call.
     */
    public Map<String, String> secretValues() {
        Map<String, String> now = com.ownclaw.privacy.VaultSecrets.of(userId);
        if (now.isEmpty() || now.equals(secretValues)) return secretValues;
        if (secretValues.isEmpty()) return now;
        return Map.copyOf(com.ownclaw.privacy.VaultSecrets.withRetired(now, secretValues, true));
    }
    public void setSecretValues(Map<String, String> values) {
        this.secretValues = values == null ? Map.of() : Map.copyOf(values);
    }

    /**
     * The first run of an indexed PRIVATE artifact in a result that {@link Excuses} does not
     * excuse, or null -- what the gateway would refuse to send. One question, over one index
     * and one set of excuses: {@link #decide} asks it of every result before it is labelled, and
     * the gateway of each part it scans, with what {@link #egress} hands it.
     * <p>
     * The door sees the result in its frame ({@link AgentTrajectory.Turn#observationText}: a line
     * naming the tool and how it went, then the output, then whatever follows it). The line
     * breaks around the output are whitespace: the label scans the result with a space at each
     * end ({@code PrivateIndex.firstLeakInResult}) and the scan strips whitespace from what it
     * asks about, so the label and the door see the same windows of the result and excuse them
     * alike. What can still set them apart is a coincidence at the output's two edges: a window
     * that takes in a visible character of the frame (the ')' ending the line before the output,
     * the first character of whatever follows it) is refused at the door if a private result has
     * that character in that place too, though the label passed the result -- a collision, like
     * any other the door refuses. And the door reads what the privacy filter left of the result:
     * a run that holds an identifier or a secret is not in what it sends, so the door can pass a
     * short repeat the label withholds -- the label errs on the private side, never the other.
     *
     * @param output the result's text, as it will be recorded
     */
    public com.ownclaw.privacy.PrivateIndex.Hit firstLeakIn(String output) {
        return privateIndex.firstLeakInResult(output, new Excuses());
    }

    /**
     * {@link #firstLeakIn}, asked of {@code output} against the PRIVATE results among
     * {@code sources}, indexed for the canary or not: the first run of one of them that
     * {@link Excuses} does not excuse, or null. What the local model writes after reading private
     * data goes to the cloud only when this finds nothing in it ({@code LocalExecutor.recordAnswer}),
     * and what it read includes results the canary does not index -- the text a skill read out of
     * a PDF the owner sent.
     * <p>
     * A run here is also a word of a source shaped like a credential -- {@link #credentialShaped}
     * -- that the output repeats: "the wifi password is Kolibri-2291" is shorter than a window
     * and no whole value of the mail it came from, and is the one thing the owner named that
     * must not leave.
     */
    public com.ownclaw.privacy.PrivateIndex.Hit firstRunOf(List<Artifact> sources, String output) {
        var index = new com.ownclaw.privacy.PrivateIndex();
        var words = new HashMap<String, Integer>();
        for (Artifact a : sources) {
            if (!a.isPrivate()) continue;
            index.addPrivate(a.n(), a.output());
            for (String w : credentialShaped(a.output())) words.putIfAbsent(w, a.n());
        }
        var hit = index.firstLeakInResult(output, new Excuses());
        if (hit != null) return hit;
        for (String w : credentialShaped(output)) {
            Integer handle = words.get(w);
            if (handle != null) {
                return new com.ownclaw.privacy.PrivateIndex.Hit(handle,
                        com.ownclaw.privacy.PrivateIndex.normalise(output).indexOf(w), w.length());
            }
        }
        return null;
    }

    /**
     * The words of {@code text} shaped like a credential, lowercased: split at blanks, quotes and
     * the punctuation that delimits a value, without the punctuation at their ends, of
     * {@link com.ownclaw.privacy.PrivateIndex#MIN_SHORT} characters or more, with letters and
     * digits both -- Kolibri-2291, not "password" or 48,213.07.
     */
    static java.util.Set<String> credentialShaped(String text) {
        var out = new java.util.HashSet<String>();
        if (text == null) return out;
        for (String raw : text.split("[\\s\"'`,;=()\\[\\]{}<>]+")) {
            int a = 0, b = raw.length();
            while (a < b && !Character.isLetterOrDigit(raw.charAt(a))) a++;
            while (b > a && !Character.isLetterOrDigit(raw.charAt(b - 1))) b--;
            String w = raw.substring(a, b);
            if (w.length() >= com.ownclaw.privacy.PrivateIndex.MIN_SHORT
                    && w.chars().anyMatch(Character::isLetter) && w.chars().anyMatch(Character::isDigit)) {
                out.add(w.toLowerCase(java.util.Locale.ROOT));
            }
        }
        return out;
    }

    /** See {@link #givenEarlier}. */
    private final List<String> fromEarlierTasks = new java.util.ArrayList<>();

    /**
     * Text an earlier task gave the cloud, which this task is handing it again: the past tasks
     * memory_manage recall returns -- a task's message and its response, the cloud's copy and
     * never the owner's private one -- and a skill's recorded PUBLIC failures, in the request for
     * its repair; and the facts memory_manage list returns, which every chat is given. A source of
     * {@link Excuses} like the message: a past answer or a past
     * public traceback that shares a run with a private result of this task was the cloud's to
     * read before this task began. "Traceback (most recent call last" is a window of every Python
     * traceback, so once a skill whose result is private had failed with one, recalling a task
     * that had failed so too ended the task at the next request, and the repair of a skill whose
     * recorded failures held one was refused.
     */
    public synchronized void givenEarlier(String text) {
        if (text != null && !text.isEmpty()) fromEarlierTasks.add(text);
    }

    /** See {@link #fromTheOwner}. */
    private final List<String> fromTheOwner = new java.util.ArrayList<>();

    /**
     * A message the owner sent while the task worked, which the task has read: his own words, a
     * source of {@link Excuses} like the task's message. Quoting a private result in it is his to
     * do, as it is in the message that started the task.
     */
    public synchronized void fromTheOwner(String text) {
        if (text != null && !text.isEmpty()) fromTheOwner.add(text);
    }

    /**
     * Whether a stretch of normalised text the canary matched is material the cloud was already
     * given, and may go: true when one source below holds the whole of it. The label asks it of a
     * result ({@link #firstLeakIn}) and the gateway of each part it scans ({@link #egress}).
     * <p>
     * Four sources count. What the task started with — the message, the conversation summary,
     * the preferences — with what the owner sent it while it worked ({@link #fromTheOwner}), and
     * what earlier tasks gave the cloud that this one hands it again ({@link #givenEarlier}). The
     * output of every PUBLIC artifact recorded BEFORE the private
     * one that hit; the order matters there. What the CLOUD itself wrote —
     * its own tool-call arguments and reasoning, as typed (its placeholders put back by the
     * gateway), where they reach a part the gateway
     * scans: a result that echoes an argument it was given (which would otherwise make the next
     * prompt unsendable), the code generator's request, the correction after a reply that could
     * not be parsed, the OpenAI history. Its own turns, which the Anthropic renderer replays as
     * JSON, are assistant parts and are not scanned at all. And the SOURCE of the skill that
     * produced the hit artifact: a Python traceback quotes the line that threw, so the failure of
     * a skill whose result is private -- one that reads mail -- would otherwise make its own
     * repair prompt — the loop this project exists for — impossible. A public artifact recorded
     * after a private one can be that private content laundered — a skill that echoes what it was
     * given, a summary the local model wrote — and whitelisting it would let the leak through as
     * "already public". The smtp confirmation that quotes the public digest it just sent is the
     * case the order exists to allow; a public result quoting a private one is the case it
     * exists to refuse.
     * <p>
     * A scan asks once per stretch, not once per window ({@code PrivateIndex.firstLeakIn}), and
     * reads each source normalised once for all the stretches it asks about: each is normalised
     * the first time it is needed and kept after that. An Excuses is made per label and per
     * request to the cloud, so a source costs one normalisation per request, not one per window.
     * Kept by identity, since nothing recorded changes while a request is made; what is recorded
     * later is read when it is first met. Normalising every source again for every window made
     * labelling a quoted public digest quadratic in its length.
     */
    private final class Excuses implements java.util.function.BiPredicate<Integer, String> {
        private final Map<Object, String> normalised = new java.util.IdentityHashMap<>();
        private final Map<String, String> skillSources = new HashMap<>();

        private boolean holds(Object source, String stretch) {
            if (source == null) return false;
            return normalised.computeIfAbsent(source,
                    s -> com.ownclaw.privacy.PrivateIndex.normalise(String.valueOf(s)))
                    .contains(stretch);
        }

        @Override
        public boolean test(Integer hitHandle, String stretch) {
            if (stretch == null || stretch.isEmpty()) return false;
            synchronized (AgentContext.this) {
                for (Object given : new Object[] {originalMessage, conversationSummary,
                        factsBeforeChat, userPreferences}) {
                    if (holds(given, stretch)) return true;
                }
                for (String given : fromEarlierTasks) {
                    if (holds(given, stretch)) return true;
                }
                for (String given : fromTheOwner) {
                    if (holds(given, stretch)) return true;
                }
                // A file the owner lets the cloud read, whatever its place among the task's files:
                // its text is read from the file he chose to share, never made by a skill, and the
                // cloud is given it whole. A private CSV and a shared one with the same header made
                // the shared one's own section unsendable when the private one came first.
                for (Attachment p : attachments) {
                    if (p.shared() && holds(p.artifact().output(), stretch)) return true;
                }
                for (Artifact a : artifacts) {
                    if (a.n() > hitHandle) break;
                    // An error the cloud was shown, as it was shown: released as a PUBLIC result's
                    // bytes are -- the hit's own too, when a second failure says what the first one
                    // did.
                    // What stands at its ends where it is quoted -- "[ERROR] ", a "[" on the next line --
                    // is punctuation, which holds nothing: the rest must be the error's, whole.
                    if (a.shownError() != null) {
                        String core = core(stretch);
                        if (!core.isEmpty() && holds(a.shownError(), core)) return true;
                    }
                    if (a.n() == hitHandle) break;
                    if (!a.isPrivate() && holds(a.output(), stretch)) return true;
                }
                for (var turn : trajectory.turns()) {
                    var action = turn.action();
                    if (action == null) continue;
                    if (holds(action.reasoning(), stretch)) return true;
                    for (Object v : action.params().values()) {
                        if (holds(v, stretch)) return true;
                    }
                }
                Artifact hit = hitHandle >= 1 && hitHandle <= artifacts.size()
                        ? artifacts.get(hitHandle - 1) : null;
                if (hit == null) return false;
                if (inSource(hit.tool(), stretch)) return true;
                // What the hit quotes, when it is the local model's answer quoting a result: the
                // source of the skill that made that result. Its error quotes the skill's own code
                // -- "tesseract is not installed" is a literal of skill.py -- and the repair request
                // carries that code: the answer that said why the skill failed refused its repair
                // twice (2026-11-25).
                for (int quoted : hit.quoted()) {
                    if (quoted >= 1 && quoted < hitHandle && inSource(artifacts.get(quoted - 1).tool(), stretch)) return true;
                }
                return false;
            }
        }

        /** {@code stretch} without what is no letter and no digit at its ends. */
        private static String core(String stretch) {
            int a = 0, b = stretch.length();
            while (a < b && !Character.isLetterOrDigit(stretch.codePointAt(a))) a += Character.charCount(stretch.codePointAt(a));
            while (b > a && !Character.isLetterOrDigit(stretch.codePointBefore(b))) b -= Character.charCount(stretch.codePointBefore(b));
            return stretch.substring(a, b);
        }

        /** Whether the source of skill {@code tool} holds {@code stretch}, normalised. */
        private boolean inSource(String tool, String stretch) {
            return skillSources.computeIfAbsent(tool, t -> {
                String source = skillSource.apply(t);
                return source == null ? "" : com.ownclaw.privacy.PrivateIndex.normalise(source);
            }).contains(stretch);
        }
    }

    /**
     * How to read a skill's source, for the clause above. Supplied once per task by the loop;
     * the default answers nothing, so a context built without it is no more permissive.
     */
    public void setSkillSource(Function<String, String> reader) {
        this.skillSource = reader == null ? n -> null : reader;
    }

    /**
     * What a cloud call made on behalf of this task carries to the door: its excuses are read
     * once for every part of the call.
     */
    public com.ownclaw.llm.EgressContext egress(String purpose) {
        return new com.ownclaw.llm.EgressContext(userId, taskId, purpose, privateIndex,
                secretValues(), new Excuses(), this::toolOf, null, Map.copyOf(skillCode));
    }

    /** Texts of this task that are skill code, or what a skill printed, each with what it is ({@link #declareSkillCode}). */
    private final Map<String, com.ownclaw.privacy.Redactor.Declared> skillCode = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@code text} is a skill's code -- as the model wrote it, kept beside the skill (CODE_AS_WRITTEN),
     * or as it is on disk, its values in it (CODE) -- or what a skill printed: a run's output, a
     * traceback, a load error (OUTPUT). Wherever it stands in a call this task makes, the gateway
     * filters the part as any, and inside it also replaces every value the user's table holds
     * wherever it stands ({@code Redactor#filter(String, String, Map, Redactor.Tally, Map)}): the
     * filter of text, which replaces a value only as a word, left one inside a longer word, or a
     * short one, in clear. Declared twice as different things, it is the one filtered most as text.
     */
    public void declareSkillCode(String text, com.ownclaw.privacy.Redactor.Declared what) {
        if (text == null || text.isBlank() || what == null) return;
        skillCode.merge(text, what, (was, now) -> was.ordinal() >= now.ordinal() ? was : now);
    }

    /** The tool that produced result {@code n}, or null when there is no such result. */
    private synchronized String toolOf(int n) {
        return n >= 1 && n <= artifacts.size() ? artifacts.get(n - 1).tool() : null;
    }
}
