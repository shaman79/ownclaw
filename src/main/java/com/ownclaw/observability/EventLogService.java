package com.ownclaw.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Writes and queries structured events to the events table.
 * Every significant system action goes through here.
 */
@Service
public class EventLogService {

    private static final Logger log = LoggerFactory.getLogger(EventLogService.class);

    private final JdbcTemplate jdbc;

    public EventLogService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Log a structured event.
     * <p>
     * The summary is kept whole in the row and not repeated in the application log, which gets
     * its length: a summary can be the owner's own message (task_completed) or a scheduled run's
     * whole ending, and the log is read back through the ops API. The row is where to read it.
     */
    public void log(String userId, String taskId, String eventType,
                    String severity, String summary, String detailsJson, int tokensUsed) {
        jdbc.update("""
            INSERT INTO events (user_id, task_id, event_type, severity, summary, details, tokens_used)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, userId, taskId, eventType, severity, summary, detailsJson, tokensUsed);

        int chars = summary == null ? 0 : summary.length();
        if ("error".equals(severity)) {
            log.error("[{}] {} task={}: {} chars", eventType, userId, taskId, chars);
        } else if ("warn".equals(severity)) {
            log.warn("[{}] {} task={}: {} chars", eventType, userId, taskId, chars);
        } else {
            log.info("[{}] {} task={}: {} chars", eventType, userId, taskId, chars);
        }
    }

    /** Convenience: info event with no token cost. */
    public void info(String userId, String taskId, String eventType, String summary) {
        log(userId, taskId, eventType, "info", summary, null, 0);
    }

    /** Convenience: warn event. */
    public void warn(String userId, String taskId, String eventType, String summary) {
        log(userId, taskId, eventType, "warn", summary, null, 0);
    }

    /** Convenience: error event. */
    public void error(String userId, String taskId, String eventType, String summary) {
        log(userId, taskId, eventType, "error", summary, null, 0);
    }

    /**
     * A page of a user's events, newest first.
     *
     * @param limit  how many; a negative limit is every row from {@code offset} on
     * @param offset how many of the newest to skip
     */
    public List<Map<String, Object>> recentEvents(String userId, long limit, long offset) {
        return jdbc.queryForList("""
            SELECT id, timestamp, task_id, event_type, severity, summary, tokens_used
            FROM events WHERE user_id = ? ORDER BY id DESC LIMIT ? OFFSET ?
            """, userId, limit, offset);
    }

    /** All events for a specific task. */
    public List<Map<String, Object>> taskEvents(String userId, String taskId) {
        return jdbc.queryForList("""
            SELECT id, timestamp, event_type, severity, summary, details, tokens_used
            FROM events WHERE user_id = ? AND task_id = ? ORDER BY id
            """, userId, taskId);
    }

    /** A page of a user's errors, newest first; {@code limit} and {@code offset} as in {@link #recentEvents}. */
    public List<Map<String, Object>> recentErrors(String userId, long limit, long offset) {
        return jdbc.queryForList("""
            SELECT id, timestamp, task_id, event_type, severity, summary
            FROM events WHERE user_id = ? AND severity = 'error' ORDER BY id DESC LIMIT ? OFFSET ?
            """, userId, limit, offset);
    }

    /**
     * The event type of the local tokens billed to a task after its ending was recorded: a
     * summary of one of its private results whose reply came back just as it ended. Its details hold
     * {@code localTokens}, as an ending's do.
     */
    public static final String TOKENS_AFTER_END = "tokens_after_end";

    /**
     * The event type of a call to the local model made for a task: a step of it, a turn of a
     * delegation, a skill's code. Its details hold what the owner was shown of the call as it
     * ended: how long it ran in {@code elapsedMs}, and in {@code arrived} whether anything of a reply came.
     */
    public static final String LOCAL_CALL = "local_call";

    /**
     * How long a call to the local model takes now: the middle one of the last day's, or of the
     * last thirty days' when that day had none -- so a day on which it hung does not speak against
     * it for good -- and null when none is recorded. The middle one, because a skill's code is
     * written for many minutes, and one call that hung is no measure of the others. A call that got
     * nothing counts as the hour its provider waits at most: one refused at once is not a fast one.
     */
    public Duration localCallTime() {
        List<Long> ms = localCallTimes("-1 day");
        if (ms.isEmpty()) ms = localCallTimes("-30 days");
        return ms.isEmpty() ? null : Duration.ofMillis(ms.get(ms.size() / 2));
    }

    private List<Long> localCallTimes(String since) {
        return jdbc.queryForList("""
            SELECT CASE WHEN json_extract(details, '$.arrived') THEN json_extract(details, '$.elapsedMs')
                        ELSE 3600000 END AS ms
            FROM events WHERE event_type = ? AND timestamp >= datetime('now', ?) ORDER BY ms
            """, Long.class, LOCAL_CALL, since);
    }

    /**
     * Detailed token usage for today, broken down by cloud vs local: from task_completed events,
     * and the local tokens billed after a task's ending ({@link #TOKENS_AFTER_END}).
     */
    public Map<String, Object> tokenUsageDetailToday(String userId) {
        return jdbc.queryForMap("""
            SELECT COALESCE(SUM(tokens_used), 0) AS total_tokens,
                   COALESCE(SUM(json_extract(details, '$.cloudTokens')), 0) AS cloud_tokens,
                   COALESCE(SUM(json_extract(details, '$.localTokens')), 0) AS local_tokens,
                   COALESCE(SUM(event_type = 'task_completed'), 0) AS task_count
            FROM events
            WHERE user_id = ? AND event_type IN ('task_completed', ?)
              AND timestamp >= date('now')
            """, userId, TOKENS_AFTER_END);
    }

    /**
     * Token usage for one task; none when no id is given.
     * <p>
     * The id matters. Without it this returns the newest task_completed row for the user, which
     * is a different task as soon as two can overlap — a scheduled digest finishing while a chat
     * message is also running would record the chat's token counts against the digest's run.
     * Even single-threaded it was wrong whenever delivery of one result took long enough for the
     * next task to finish first.
     */
    public long[] completedTaskTokens(String userId, String taskId) {
        // No id, no tokens: a run that never got one -- refused for a full queue, dropped while it
        // waited, broken before it began -- spent none, and the user's newest finished task is,
        // with tasks of different chats side by side, another chat's.
        if (taskId == null) return new long[]{0, 0};
        try {
            var row = jdbc.queryForMap("""
                SELECT COALESCE(json_extract(details, '$.cloudTokens'), 0) AS cloud,
                       COALESCE(json_extract(details, '$.localTokens'), 0) AS local
                FROM events
                WHERE user_id = ? AND event_type = 'task_completed' AND task_id = ?
                ORDER BY id DESC LIMIT 1
                """, userId, taskId);
            return new long[]{
                    ((Number) row.get("cloud")).longValue(),
                    ((Number) row.get("local")).longValue()
            };
        } catch (Exception e) {
            return new long[]{0, 0};
        }
    }
}
