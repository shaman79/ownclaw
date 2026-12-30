package com.ownclaw.core;

import com.ownclaw.agent.AgentContext;
import com.ownclaw.agent.AgentResult;
import com.ownclaw.agent.AgentTrajectory;
import com.ownclaw.conversation.ConversationService;
import com.ownclaw.conversation.FileStorageService;
import com.ownclaw.interfaces.CommandHandler;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Other systems call OwnClaw: each with an API key of an account's, which says in the account's own
 * words what OwnClaw does when it is called. A log service that reports a problem is one such caller.
 * <p>
 * A call is stored and answered at once, and run later ({@link #runWaiting}): a caller waits seconds,
 * a run takes minutes. One key runs one task at a time, with the calls that wait for it by then: a
 * burst of alerts is one run or two, and no two runs of it work on the same server at once. Where the
 * caller reads the answer, each call is a run of its own, as a run has one answer.
 * <p>
 * A run is a scheduled run whose files are what its callers sent. That text is a stranger's -- a log
 * line is written by whoever made the request -- so it is handed over as files, data to the model, and
 * never becomes a part of the task's own text, which alone says what an unattended run may change
 * ({@code OutsideText}).
 */
@Service
public class ApiCallService {

    private static final Logger log = LoggerFactory.getLogger(ApiCallService.class);

    /** What every key begins with, so the privacy filter knows one wherever it stands ({@code Redactor}). */
    static final String PREFIX = "ock_";

    /** A key, as its account made it. The key itself is shown once, when it is made, and kept as a hash. */
    public record Key(long id, String userId, String name, String task, boolean answers) {}

    /** A call, for its caller: {@code answer} only where its key lets the caller read it, once there is one. */
    public record Call(String id, String status, String answer) {}

    private static final String KEYS = "SELECT k.* FROM api_keys k JOIN users u ON u.id = k.user_id "
            // A disabled account has no password (UserRepository#disable): its keys end with it.
            + "WHERE u.password_hash IS NOT NULL AND ";

    private static final RowMapper<Key> KEY = (row, n) -> new Key(row.getLong("id"), row.getString("user_id"),
            row.getString("name"), row.getString("task"), row.getBoolean("answers"));

    private final JdbcTemplate jdbc;
    private final TaskQueue taskQueue;
    private final FileStorageService files;
    private final ConversationService conversations;
    private final ResultDelivery delivery;
    private final SecureRandom random = new SecureRandom();
    /** The keys a run works for now. */
    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    /** OwnClaw is stopping, which cuts off the runs under way: see {@link #ended}. */
    private volatile boolean closing;

    public ApiCallService(JdbcTemplate jdbc, TaskQueue taskQueue, FileStorageService files,
                          ConversationService conversations, ResultDelivery delivery) {
        this.jdbc = jdbc;
        this.taskQueue = taskQueue;
        this.files = files;
        this.conversations = conversations;
        this.delivery = delivery;
    }

    /** Calls whose run a restart cut off wait again: see {@link #run}. */
    @PostConstruct
    public void init() {
        int cutOff = jdbc.update("UPDATE api_calls SET status = 'waiting', cut_off = cut_off + 1 WHERE status = 'running'");
        if (cutOff > 0) log.info("The run of {} API calls was cut off by the restart", cutOff);
    }

    /** Published before any bean is destroyed, so before the task queue stops its workers. */
    @EventListener(ContextClosedEvent.class)
    public void closing() {
        closing = true;
    }

    // ── keys ──

    /** The account's keys, each with how often it was called and when last. */
    public List<Map<String, Object>> list(String userId) {
        return jdbc.queryForList("""
            SELECT k.id, k.name, k.task, k.answers, k.created_at,
                   COUNT(c.id) AS calls, MAX(c.received_at) AS last_call_at
            FROM api_keys k LEFT JOIN api_calls c ON c.api_key_id = k.id
            WHERE k.user_id = ? GROUP BY k.id ORDER BY k.name
            """, userId);
    }

    /** @return the key: shown now, and never again */
    public String create(String userId, String name, String task, boolean answers) {
        String key = newKey();
        jdbc.update("INSERT INTO api_keys (user_id, name, task, answers, key_hash) VALUES (?, ?, ?, ?, ?)",
                userId, checkedName(name), checkedTask(task), answers, hash(key));
        return key;
    }

    /** @return false when the account has no such key */
    public boolean change(String userId, long id, String name, String task, boolean answers) {
        return jdbc.update("UPDATE api_keys SET name = ?, task = ?, answers = ? WHERE id = ? AND user_id = ?",
                checkedName(name), checkedTask(task), answers, id, userId) > 0;
    }

    /** Another key in place of this one, which stops working. Empty when the account has no such key. */
    public Optional<String> renew(String userId, long id) {
        String key = newKey();
        return jdbc.update("UPDATE api_keys SET key_hash = ? WHERE id = ? AND user_id = ?", hash(key), id, userId) > 0
                ? Optional.of(key) : Optional.empty();
    }

    /** Deletes a key with its calls and what those that wait sent. A run under way goes on, and is delivered. */
    public boolean delete(String userId, long id) {
        List<String> sent = jdbc.queryForList("SELECT c.file_id FROM api_calls c JOIN api_keys k ON k.id = c.api_key_id "
                + "WHERE k.id = ? AND k.user_id = ? AND c.status = 'waiting' AND c.file_id IS NOT NULL", String.class, id, userId);
        if (jdbc.update("DELETE FROM api_keys WHERE id = ? AND user_id = ?", id, userId) == 0) return false;
        sent.forEach(file -> files.delete(userId, file));
        return true;
    }

    private String newKey() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 256 random bits need no slow hash: nobody guesses one from its hash. */
    private static String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String checkedName(String name) {
        String line = AgentContext.oneLine(name);
        if (line.isEmpty()) throw new IllegalArgumentException("Give the key a name.");
        return line;
    }

    /** As a schedule's text: no empty one, and none that holds a secret command. */
    private static String checkedTask(String task) {
        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("Say what OwnClaw does when it is called with this key.");
        }
        if (CommandHandler.carriesSecret(task)) throw new IllegalArgumentException(CommandHandler.MISPLACED_SECRET_ANSWER);
        return task.strip();
    }

    // ── calls ──

    /** The key a caller gave, or empty when there is none like it. */
    public Optional<Key> find(String key) {
        if (key == null || !key.startsWith(PREFIX)) return Optional.empty();
        return jdbc.query(KEYS + "k.key_hash = ?", KEY, hash(key)).stream().findFirst();
    }

    /**
     * Stores a call, to be run soon.
     *
     * @param text what the caller sent, empty when nothing
     * @param type its content type, without parameters, or null
     */
    public Call accept(Key key, String text, String type) throws IOException {
        String file = null;
        if (!text.isBlank()) {
            // Named and typed by code: a caller's own words stand in the file alone. A text of a type the
            // model is not shown the text of (a form) is given as plain text.
            String kept = files.isTextContent(type) ? type : "text/plain";
            String extension = kept.endsWith("json") ? ".json" : kept.endsWith("xml") ? ".xml" : ".txt";
            String name = "call-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + extension;
            file = files.store(key.userId(), name, kept, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
            // Not private, as an upload is: the cloud model reads it, through the filter, as it reads a
            // page. Private, it would keep every result of the run from the cloud.
            files.setCloud(key.userId(), file, true);
        }
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO api_calls (id, api_key_id, file_id) VALUES (?, ?, ?)", id, key.id(), file);
        log.info("API call {} came in with key #{}: {}, {} chars", id, key.id(), type, text.length());
        return new Call(id, "waiting", null);
    }

    /** A call made with this key, by the id its caller was given. */
    public Optional<Call> call(Key key, String id) {
        return jdbc.query("SELECT id, status, answer FROM api_calls WHERE id = ? AND api_key_id = ?",
                (row, n) -> new Call(row.getString("id"), row.getString("status"),
                        key.answers() ? row.getString("answer") : null), id, key.id()).stream().findFirst();
    }

    /** Starts a run for each key that has calls waiting and no run under way; none while the queue would refuse it. */
    @Scheduled(fixedDelay = 5_000L)
    public void runWaiting() {
        for (Key key : jdbc.query(KEYS + "k.id IN (SELECT api_key_id FROM api_calls WHERE status = 'waiting')", KEY)) {
            if (taskQueue.isFull()) return;
            if (running.add(key.id())) run(key);
        }
    }

    /** How many calls one run takes at most; the rest wait for the next. More could be too much text for a model at once. */
    private static final int TOGETHER = 20;

    private record Waiting(String id, String file, int cutOff) {}

    /** Runs the key's oldest waiting calls: together, unless each caller is owed an answer of its own. */
    private void run(Key key) {
        List<Waiting> oldest = jdbc.query("SELECT id, file_id, cut_off FROM api_calls WHERE api_key_id = ? "
                        + "AND status = 'waiting' ORDER BY rowid LIMIT ?",
                (row, n) -> new Waiting(row.getString("id"), row.getString("file_id"), row.getInt("cut_off")),
                key.id(), key.answers() ? 1 : TOGETHER);
        // Those whose run was cut off run again among themselves: what their run is told is not true of the rest.
        int cutOff = oldest.getFirst().cutOff();
        List<Waiting> calls = oldest.stream().filter(call -> call.cutOff() == cutOff).toList();
        mark(calls, "running", null);
        if (cutOff > 1) {
            // The run itself may be what restarts OwnClaw: a third one could go on for ever.
            ended(key, calls, AgentResult.error("OwnClaw restarted during both runs of what came in with this key, "
                    + "so it is not run again.", new AgentTrajectory(), 0));
            return;
        }
        List<String> sent = calls.stream().map(Waiting::file).filter(Objects::nonNull).toList();
        taskQueue.submitScheduled(key.userId(), key.task() + "\n\n" + startedBy(key, calls.size(), sent.size(), cutOff > 0), sent)
                .thenAccept(result -> ended(key, calls, result))
                .exceptionally(e -> {
                    log.error("The end of a run for API key #{} was not recorded", key.id(), e);
                    return null;
                });
    }

    /** The last line of a run's text, by code: what started it, and where to find what the callers sent. */
    private static String startedBy(Key key, int calls, int sent, boolean again) {
        return "(Started by " + (calls == 1 ? "a call" : calls + " calls") + " to the API key \"" + key.name() + "\". "
                + (sent == 0 ? "Nothing was sent with " + (calls == 1 ? "it" : "them")
                : "What was sent with " + (calls == 1 ? "it is the file" : "them is in the files, one for each call,")
                        + " given with this task")
                + (again ? ". A restart of OwnClaw cut off an earlier run of this: part of the work may be done" : "") + ".)";
    }

    /**
     * A run has ended: its calls say so, what they sent is deleted, and its result is delivered. One that
     * OwnClaw stopping cut off has not ended: its calls stay 'running', and the next start runs them again.
     */
    private void ended(Key key, List<Waiting> calls, AgentResult result) {
        if (closing && !result.success()) return;
        running.remove(key.id());
        try {
            // The answer of a run that did not complete lists what its tools returned, whole: the owner's to read.
            mark(calls, result.success() ? "done" : "failed", key.answers() && result.success() ? result.response() : null);
            for (Waiting call : calls) {
                if (call.file() == null) continue;
                files.delete(key.userId(), call.file());
                jdbc.update("UPDATE api_calls SET file_id = NULL WHERE id = ?", call.id());
            }
        } finally {
            delivery.deliver(key.userId(), () -> conversations.scheduledSession(key.userId()),
                    "API key " + key.name(), result);
        }
    }

    private void mark(List<Waiting> calls, String status, String answer) {
        jdbc.batchUpdate("UPDATE api_calls SET status = ?, answer = ? WHERE id = ?",
                calls.stream().map(call -> new Object[] {status, answer, call.id()}).toList());
    }
}
