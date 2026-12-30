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
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    /** Ends the database did not take: written at the next poll, or a finished run would run again after a restart. */
    private final Queue<End> unwritten = new ConcurrentLinkedQueue<>();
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

    /** Deletes a key with its calls and what they sent. A run under way goes on, with its files, and is delivered. */
    public boolean delete(String userId, long id) {
        List<String> sent = jdbc.queryForList("SELECT c.file_id FROM api_calls c JOIN api_keys k ON k.id = c.api_key_id "
                + "WHERE k.id = ? AND k.user_id = ? AND c.status <> 'running' AND c.file_id IS NOT NULL", String.class, id, userId);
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
     * @param type its content type, without parameters
     */
    public Call accept(Key key, String text, String type) throws IOException {
        // Named and typed by code: a caller's own words stand in the file alone.
        String format = type.endsWith("json") ? "json" : type.endsWith("xml") ? "xml" : "txt";
        String sent = text.isBlank() ? "(Nothing was sent with this call.)"
                : type.equalsIgnoreCase("application/x-www-form-urlencoded") ? fields(text) : text;
        String file = files.store(key.userId(),
                "call-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "." + format,
                format.equals("txt") ? "text/plain" : "application/" + format,
                new ByteArrayInputStream(sent.getBytes(StandardCharsets.UTF_8)));
        String id = UUID.randomUUID().toString();
        try {
            // Not private, as an upload is: the cloud model reads it, through the filter, as it reads a
            // page. Private, it would keep every result of the run from the cloud.
            files.setCloud(key.userId(), file, true);
            jdbc.update("INSERT INTO api_calls (id, api_key_id, file_id) VALUES (?, ?, ?)", id, key.id(), file);
        } catch (RuntimeException e) {
            files.delete(key.userId(), file);   // the call is refused, and nothing else knows the file
            throw e;
        }
        log.info("API call {} came in with key #{}: {}, {} chars", id, key.id(), format, text.length());
        return new Call(id, "waiting", null);
    }

    /**
     * A form's fields as plain text, a line each: percent-encoded, an address or a password in one is
     * nothing the privacy filter knows.
     */
    private static String fields(String form) {
        // curl's -d calls whatever it sends a form: JSON or XML under that name stays as it is.
        if ("{[<".indexOf(form.strip().charAt(0)) >= 0) return form;
        return Arrays.stream(form.split("&")).map(field -> field.strip().split("=", 2))
                .map(field -> decoded(field[0]) + (field.length > 1 ? ": " + decoded(field[1]) : ""))
                .collect(Collectors.joining("\n"));
    }

    private static String decoded(String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;   // not encoded, as "100% full": it says what it says
        }
    }

    /** A call made with this key, by the id its caller was given. */
    public Optional<Call> call(Key key, String id) {
        return jdbc.query("SELECT id, status, answer FROM api_calls WHERE id = ? AND api_key_id = ?",
                (row, n) -> new Call(row.getString("id"), row.getString("status"),
                        key.answers() ? row.getString("answer") : null), id, key.id()).stream().findFirst();
    }

    /**
     * Starts a run for each key that has calls waiting and no run under way. Only while it starts at
     * once: until then the calls wait here, where more of them come together, and not in the queue.
     */
    @Scheduled(fixedDelay = 5_000L)
    public void runWaiting() {
        for (int n = unwritten.size(); n > 0; n--) write(unwritten.remove());
        for (Key key : jdbc.query(KEYS + "k.id IN (SELECT api_key_id FROM api_calls WHERE status = 'waiting')", KEY)) {
            if (closing || !taskQueue.startsBackground()) return;
            if (!running.add(key.id())) continue;
            try {
                run(key);
            } catch (RuntimeException e) {
                running.remove(key.id());
                log.error("No run was started for the calls of API key #{}; the next poll tries again", key.id(), e);
            }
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
        taskQueue.submitScheduled(key.userId(), key.task() + "\n\n" + startedBy(key, calls.size(), cutOff > 0),
                        calls.stream().map(Waiting::file).toList())
                .thenAccept(result -> ended(key, calls, result))
                .exceptionally(e -> {
                    log.error("The end of a run for API key #{} was not recorded", key.id(), e);
                    return null;
                });
    }

    /** The last line of a run's text, by code: what started it, and where to find what the callers sent. */
    private static String startedBy(Key key, int calls, boolean again) {
        return "(Started by " + (calls == 1 ? "a call" : calls + " calls") + " to the API key \"" + key.name() + "\". "
                + (calls == 1 ? "What was sent with it is the file" : "What was sent with them is in the files, one for each call,")
                + " given with this task"
                + (again ? ". A restart of OwnClaw cut off an earlier run of this: part of the work may be done" : "") + ".)";
    }

    /** What is written when a run has ended: what became of its calls, and the answer their caller may read, if any. */
    private record End(Key key, List<Waiting> calls, String status, String answer) {}

    /**
     * A run has ended: its calls say so, what they sent is deleted, and its result is delivered. One that
     * OwnClaw stopping cut off has not ended: its calls stay 'running', and the next start runs them again.
     */
    private void ended(Key key, List<Waiting> calls, AgentResult result) {
        if (closing && !result.success()) return;
        running.remove(key.id());
        // The answer of a run that did not complete lists what its tools returned, whole: the owner's to read.
        write(new End(key, calls, result.success() ? "done" : "failed",
                key.answers() && result.success() ? result.response() : null));
        delivery.deliver(key.userId(), () -> conversations.scheduledSession(key.userId()), "API key " + key.name(), result);
    }

    private void write(End end) {
        try {
            mark(end.calls(), end.status(), end.answer());
            end.calls().forEach(call -> files.delete(end.key().userId(), call.file()));
            jdbc.update("UPDATE api_calls SET file_id = NULL WHERE id IN " + marks(end.calls()), ids(end.calls()));
        } catch (DataAccessException e) {
            log.warn("The end of a run for API key #{} was not written; the next poll tries again: {}", end.key().id(), e.getMessage());
            unwritten.add(end);
        }
    }

    /** In one statement: all of a run's calls are marked, or none. */
    private void mark(List<Waiting> calls, String status, String answer) {
        jdbc.update("UPDATE api_calls SET status = ?, answer = ? WHERE id IN " + marks(calls),
                Stream.concat(Stream.of(status, answer), Arrays.stream(ids(calls))).toArray());
    }

    private static String marks(List<Waiting> calls) {
        return "(" + String.join(", ", Collections.nCopies(calls.size(), "?")) + ")";
    }

    private static Object[] ids(List<Waiting> calls) {
        return calls.stream().map(Waiting::id).toArray();
    }
}
