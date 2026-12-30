package com.ownclaw.core;

import com.ownclaw.conversation.ConversationService;
import com.ownclaw.interfaces.CommandHandler;
import com.ownclaw.observability.ChatStatusEmitter;
import com.ownclaw.observability.ChatStatusEmitter.StatusMessage;
import com.ownclaw.observability.EventLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages scheduled and deferred tasks.
 *
 * <h3>Task types</h3>
 * <ul>
 *   <li><b>Deferred</b> (one-shot): "Remind me in 2 hours" — fires once at the
 *       scheduled time, then moves to {@code completed}.</li>
 *   <li><b>Recurring</b>: "Backup notes every night at 3am" — fires on a cron
 *       schedule, automatically calculates the next run after each execution.</li>
 * </ul>
 *
 * <h3>How it works</h3>
 * <ol>
 *   <li>Tasks are created via {@link #scheduleDeferred} or {@link #scheduleRecurring}
 *       and persisted to the {@code scheduled_tasks} table.</li>
 *   <li>A periodic poller ({@link #pollDueTasks}) runs every N seconds (configurable)
 *       and finds tasks whose {@code next_run_at} has passed.</li>
 *   <li>Due tasks are submitted to the {@link TaskQueue} at P2 (background) priority.</li>
 *   <li>After execution, the result is recorded and (for recurring tasks) the next
 *       run time is computed from the cron expression.</li>
 *   <li>The result is delivered into the owner's pinned chat of scheduled results
 *       ({@link ConversationService#scheduledSession}), not whichever chat is open.</li>
 * </ol>
 */
@Service
public class ScheduledTaskService {

    private static final Logger log = LoggerFactory.getLogger(ScheduledTaskService.class);

    private final JdbcTemplate jdbc;
    private final TaskQueue taskQueue;
    private final ChatStatusEmitter statusEmitter;
    private final EventLogService eventLog;
    private final ConversationService conversationService;
    private final ResultDelivery resultDelivery;

    // Track task submission timestamps for duration calculation
    private final Map<Long, Long> taskStartTimes = new java.util.concurrent.ConcurrentHashMap<>();

    // ── Natural language time patterns ──

    private static final Pattern DURATION_PATTERN = Pattern.compile(
            "(?:in\\s+)?(\\d+)\\s*(second|minute|hour|day|week|month)s?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern AT_TIME_PATTERN = Pattern.compile(
            "(?:at\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TOMORROW_PATTERN = Pattern.compile(
            "tomorrow(?:\\s+at\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?)?",
            Pattern.CASE_INSENSITIVE);

    public ScheduledTaskService(JdbcTemplate jdbc, TaskQueue taskQueue,
                                ChatStatusEmitter statusEmitter, EventLogService eventLog,
                                ConversationService conversationService,
                                ResultDelivery resultDelivery) {
        this.jdbc = jdbc;
        this.taskQueue = taskQueue;
        this.statusEmitter = statusEmitter;
        this.eventLog = eventLog;
        this.conversationService = conversationService;
        this.resultDelivery = resultDelivery;
    }

    @PostConstruct
    public void init() {
        // Mark any tasks that were in a "running" state as failed on startup
        // (they were interrupted by a restart).
        int recovered = jdbc.update("""
            UPDATE scheduled_tasks SET status = 'active',
                   last_error = 'Server restarted during execution'
            WHERE status = 'running'
            """);
        if (recovered > 0) {
            log.info("Recovered {} scheduled tasks that were running during shutdown", recovered);
        }

        // A next run is stored as an instant, worked out from the cron expression in the server's
        // time zone. Worked out again here, so one from before the zone or the expression changed is
        // not kept. One already due stays: it was missed while the server was down, and runs now.
        // In whole seconds, as the next runs are stored: as text, 05:00:00Z comes after 05:00:00.3Z.
        ZonedDateTime now = ZonedDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        for (var task : jdbc.queryForList("SELECT id, cron_expression FROM scheduled_tasks "
                + "WHERE task_type = 'recurring' AND status IN ('active', 'paused') AND next_run_at > ?",
                now.toInstant().toString())) {
            ZonedDateTime next = nextRun(String.valueOf(task.get("cron_expression")), now);
            if (next == null) continue; // it never fires
            jdbc.update("UPDATE scheduled_tasks SET next_run_at = ? WHERE id = ?",
                    next.toInstant().toString(), task.get("id"));
        }

        int active = countActiveAll();
        log.info("Scheduled task service started — {} active tasks", active);
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Creating tasks
    // ──────────────────────────────────────────────────────────────────────

    /**
     * A task's text never holds a secret command ({@link CommandHandler#carriesSecret}): run, it
     * would hand the secret to the model on every run, and the row keeps it. The chats refuse
     * one as it is typed; this refuses it wherever else a task's text comes from -- the page's
     * edit form, the agent's own schedule actions.
     */
    private static void refuseSecret(String description) {
        if (CommandHandler.carriesSecret(description)) {
            throw new IllegalArgumentException(CommandHandler.MISPLACED_SECRET_ANSWER);
        }
    }

    /**
     * Schedule a one-shot deferred task.
     *
     * @param userId    the user who owns this task
     * @param description the message/task to execute when the time comes
     * @param runAt     when to execute
     * @return the created task ID
     */
    public long scheduleDeferred(String userId, String description, Instant runAt) {
        refuseSecret(description);
        long taskId = insertReturningId(
                "INSERT INTO scheduled_tasks (user_id, task_type, description, next_run_at, status) "
                        + "VALUES (?, 'deferred', ?, ?, 'active')",
                userId, description, runAt.toString());

        eventLog.info(userId, null, "scheduled.created",
                "Deferred task #" + taskId + " scheduled for " + formatTime(runAt));
        statusEmitter.emit(userId, StatusMessage.Type.SCHEDULED,
                "Task scheduled for " + formatTime(runAt) + ": " + description);

        log.info("Deferred task #{} created for user {} — runs at {}", taskId, userId, runAt);
        return taskId;
    }

    /**
     * Schedule a recurring task with a cron expression.
     *
     * @param userId         the user who owns this task
     * @param description    the message/task to execute each time
     * @param cronExpression Spring cron expression (6 fields: sec min hour day month weekday)
     * @param maxRuns        optional max number of executions (null = unlimited)
     * @return the created task ID
     */
    public long scheduleRecurring(String userId, String description, String cronExpression,
                                  Integer maxRuns) {
        refuseSecret(description);
        // Validate the cron expression
        ZonedDateTime nextRun = nextRun(cronExpression, ZonedDateTime.now());
        if (nextRun == null) {
            throw new IllegalArgumentException("Cron expression never fires: " + cronExpression);
        }
        Instant nextRunInstant = nextRun.toInstant();

        long taskId = insertReturningId(
                "INSERT INTO scheduled_tasks (user_id, task_type, description, cron_expression, "
                        + "next_run_at, max_runs, status) VALUES (?, 'recurring', ?, ?, ?, ?, 'active')",
                userId, description, cronExpression, nextRunInstant.toString(), maxRuns);

        eventLog.info(userId, null, "scheduled.created",
                "Recurring task #" + taskId + " [" + cronExpression + "], next run: " + formatTime(nextRunInstant));
        statusEmitter.emit(userId, StatusMessage.Type.SCHEDULED,
                "Recurring task scheduled [" + cronExpression + "], next run: "
                        + formatTime(nextRunInstant) + " — " + description);

        log.info("Recurring task #{} created for user {} — cron={}, next={}",
                taskId, userId, cronExpression, nextRunInstant);
        return taskId;
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Natural-language time parsing
    // ──────────────────────────────────────────────────────────────────────

    /**
     * Parse a natural-language time expression into an {@link Instant}.
     * Supports: "in 30 minutes", "in 2 hours", "in 1 day", "tomorrow",
     * "tomorrow at 9am", "at 14:30".
     * <p>
     * The whole expression must be one of these. Found anywhere in it, "2 hours" made "2 hours
     * backup my notes" a time too, and /schedule, which takes the longest run of leading words
     * that is a time, kept only "notes" of the task. A time that does not exist -- "30" read as
     * a clock time, "14:75" -- is not one either: it used to throw.
     *
     * @return the parsed instant, or empty if the expression is not recognized
     */
    public Optional<Instant> parseTimeExpression(String expression) {
        if (expression == null || expression.isBlank()) return Optional.empty();
        try {
            return parseTime(expression.trim().toLowerCase());
        } catch (DateTimeException | ArithmeticException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    private Optional<Instant> parseTime(String expr) {
        // "in N unit(s)"
        Matcher durMatch = DURATION_PATTERN.matcher(expr);
        if (durMatch.matches()) {
            int amount = Integer.parseInt(durMatch.group(1));
            String unit = durMatch.group(2).toLowerCase();
            Instant result = switch (unit) {
                case "second" -> Instant.now().plus(amount, ChronoUnit.SECONDS);
                case "minute" -> Instant.now().plus(amount, ChronoUnit.MINUTES);
                case "hour"   -> Instant.now().plus(amount, ChronoUnit.HOURS);
                case "day"    -> Instant.now().plus(amount, ChronoUnit.DAYS);
                case "week"   -> Instant.now().plus(amount * 7L, ChronoUnit.DAYS);
                case "month"  -> Instant.now().plus(amount * 30L, ChronoUnit.DAYS);
                default -> null;
            };
            return Optional.ofNullable(result);
        }

        // "tomorrow" or "tomorrow at HH:mm"
        Matcher tomorrowMatch = TOMORROW_PATTERN.matcher(expr);
        if (tomorrowMatch.matches()) {
            LocalDate tomorrow = LocalDate.now().plusDays(1);
            int hour = tomorrowMatch.group(1) != null ? Integer.parseInt(tomorrowMatch.group(1)) : 9;
            int minute = tomorrowMatch.group(2) != null ? Integer.parseInt(tomorrowMatch.group(2)) : 0;
            String ampm = tomorrowMatch.group(3);
            hour = adjustAmPm(hour, ampm);
            LocalDateTime dt = LocalDateTime.of(tomorrow, LocalTime.of(hour, minute));
            return Optional.of(dt.atZone(ZoneId.systemDefault()).toInstant());
        }

        // "at HH:mm" — today if in the future, otherwise tomorrow
        Matcher atMatch = AT_TIME_PATTERN.matcher(expr);
        if (atMatch.matches()) {
            int hour = Integer.parseInt(atMatch.group(1));
            int minute = atMatch.group(2) != null ? Integer.parseInt(atMatch.group(2)) : 0;
            String ampm = atMatch.group(3);
            hour = adjustAmPm(hour, ampm);
            LocalDateTime dt = LocalDateTime.of(LocalDate.now(), LocalTime.of(hour, minute));
            if (dt.isBefore(LocalDateTime.now())) {
                dt = dt.plusDays(1);
            }
            return Optional.of(dt.atZone(ZoneId.systemDefault()).toInstant());
        }

        return Optional.empty();
    }

    /**
     * Try to parse a simple cron-like schedule description.
     * Examples: "every day at 3am" → "0 0 3 * * *"
     *           "every hour" → "0 0 * * * *"
     *           "every monday at 9:00" → "0 0 9 * * MON"
     * Falls back to treating it as a raw cron expression.
     *
     * @return a valid Spring cron expression, or empty if not parseable
     */
    public Optional<String> parseScheduleExpression(String expression) {
        if (expression == null || expression.isBlank()) return Optional.empty();
        String expr = expression.trim().toLowerCase();

        // "every N minutes/hours"
        Matcher durMatch = Pattern.compile("every\\s+(\\d+)\\s*(minute|hour|day|week)s?",
                Pattern.CASE_INSENSITIVE).matcher(expr);
        if (durMatch.find()) {
            int amount = Integer.parseInt(durMatch.group(1));
            String unit = durMatch.group(2).toLowerCase();
            return switch (unit) {
                case "minute" -> Optional.of("0 */" + amount + " * * * *");
                case "hour"   -> Optional.of("0 0 */" + amount + " * * *");
                case "day"    -> Optional.of("0 0 0 */" + amount + " * *");
                default -> Optional.empty();
            };
        }

        // "every minute" / "every hour" / "every day"
        if (expr.equals("every minute"))  return Optional.of("0 * * * * *");
        if (expr.equals("every hour"))    return Optional.of("0 0 * * * *");
        if (expr.equals("every day") || expr.equals("daily"))
            return Optional.of("0 0 0 * * *");

        // "every day at HH(:mm)?(am|pm)?"
        Matcher dailyAt = Pattern.compile(
                "every\\s+day\\s+at\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?",
                Pattern.CASE_INSENSITIVE).matcher(expr);
        if (dailyAt.find()) {
            int hour = Integer.parseInt(dailyAt.group(1));
            int minute = dailyAt.group(2) != null ? Integer.parseInt(dailyAt.group(2)) : 0;
            hour = adjustAmPm(hour, dailyAt.group(3));
            return Optional.of("0 " + minute + " " + hour + " * * *");
        }

        // "every <weekday> at HH(:mm)?"
        Matcher weeklyAt = Pattern.compile(
                "every\\s+(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|wed|thu|fri|sat|sun)" +
                "(?:\\s+at\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?)?",
                Pattern.CASE_INSENSITIVE).matcher(expr);
        if (weeklyAt.find()) {
            String day = weeklyAt.group(1).substring(0, 3).toUpperCase();
            int hour = weeklyAt.group(2) != null ? Integer.parseInt(weeklyAt.group(2)) : 0;
            int minute = weeklyAt.group(3) != null ? Integer.parseInt(weeklyAt.group(3)) : 0;
            hour = adjustAmPm(hour, weeklyAt.group(4));
            return Optional.of("0 " + minute + " " + hour + " * * " + day);
        }

        // Try as raw cron expression
        try {
            CronExpression.parse(expr);
            return Optional.of(expr);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private int adjustAmPm(int hour, String ampm) {
        if (ampm == null) return hour;
        if (ampm.equalsIgnoreCase("pm") && hour < 12) return hour + 12;
        if (ampm.equalsIgnoreCase("am") && hour == 12) return 0;
        return hour;
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Querying tasks
    // ──────────────────────────────────────────────────────────────────────

    /**
     * List scheduled tasks for a user, optionally filtering by status.
     */
    public List<Map<String, Object>> listTasks(String userId, String status) {
        if (status != null && !status.isBlank()) {
            return jdbc.queryForList("""
                SELECT * FROM scheduled_tasks
                WHERE user_id = ? AND status = ?
                ORDER BY next_run_at ASC
                """, userId, status);
        }
        return jdbc.queryForList("""
            SELECT t.*, (SELECT SUM(""" + RUN_COST + """
                ) FROM scheduled_task_runs r WHERE r.task_id = t.id AND r.user_id = t.user_id
                  AND r.executed_at >= datetime('now', '-30 days')) AS cost_30_days
            FROM scheduled_tasks t
            WHERE user_id = ?
            ORDER BY CASE status
                WHEN 'active' THEN 0
                WHEN 'paused' THEN 1
                ELSE 2
            END, next_run_at ASC
            """, userId);
    }

    /**
     * Get a single task by ID (for the owning user).
     */
    public Optional<Map<String, Object>> getTask(String userId, long taskId) {
        var list = jdbc.queryForList("""
            SELECT * FROM scheduled_tasks WHERE id = ? AND user_id = ?
            """, taskId, userId);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /**
     * Every scheduled task of a user, each with its instruction in full: the owner reads this
     * through /schedule, and the model through schedule_manage 'list' before it cancels, pauses
     * or edits one -- it used to see 60 characters of each, and nothing after the 20th task.
     */
    public String formatTasksSummary(String userId) {
        var tasks = listTasks(userId, null);
        if (tasks.isEmpty()) return "No scheduled tasks.";

        var sb = new StringBuilder("### Scheduled Tasks\n");
        for (var t : tasks) {
            String type = String.valueOf(t.get("task_type"));
            String status = String.valueOf(t.get("status"));
            String desc = String.valueOf(t.get("description"));
            String nextRun = t.get("next_run_at") != null
                    ? formatTime(Instant.parse(String.valueOf(t.get("next_run_at"))))
                    : "—";
            String cron = t.get("cron_expression") != null
                    ? " [" + t.get("cron_expression") + "]"
                    : "";
            int runs = ((Number) t.get("run_count")).intValue();
            String icon = switch (status) {
                case "active"    -> "🟢";
                case "paused"    -> "⏸️";
                case "completed" -> "✅";
                case "cancelled" -> "⛔";
                case "failed"    -> "❌";
                case "partial"   -> "⚠️";
                default -> "❓";
            };

            sb.append("  ").append(icon).append(" **#").append(t.get("id")).append("** ")
              .append(type.equals("recurring") ? "🔁" : "⏰").append(" ")
              .append(desc).append(cron)
              .append(" — next: ").append(nextRun)
              .append(runs > 0 ? " (ran " + runs + "×)" : "")
              .append(" [").append(status).append("]\n");
        }
        return sb.toString();
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Managing tasks
    // ──────────────────────────────────────────────────────────────────────

    /**
     * Update a scheduled task's description and/or cron expression.
     */
    public boolean updateTask(String userId, long taskId, String description,
                              String cronExpression) {
        refuseSecret(description);
        var task = getTask(userId, taskId);
        if (task.isEmpty()) return false;

        var t = task.get();
        String status = String.valueOf(t.get("status"));
        if (!status.equals("active") && !status.equals("paused")) return false;

        String taskType = String.valueOf(t.get("task_type"));
        var updates = new ArrayList<String>();
        var params = new ArrayList<Object>();

        if (description != null && !description.isBlank()) {
            updates.add("description = ?");
            params.add(description.trim());
        }

        if (cronExpression != null && taskType.equals("recurring")) {
            // Validate cron expression
            try {
                Instant nextRun = calculateNextRun(cronExpression.trim());
                updates.add("cron_expression = ?");
                params.add(cronExpression.trim());
                updates.add("next_run_at = ?");
                params.add(nextRun.toString());
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid cron expression: " + e.getMessage());
            }
        }

        if (updates.isEmpty()) return false;

        updates.add("updated_at = datetime('now')");
        params.add(taskId);
        params.add(userId);

        String sql = "UPDATE scheduled_tasks SET " + String.join(", ", updates)
                + " WHERE id = ? AND user_id = ?";
        int rows = jdbc.update(sql, params.toArray());
        if (rows > 0) {
            eventLog.info(userId, null, "scheduled.updated", "Task #" + taskId + " updated");
            log.info("Scheduled task #{} updated by user {}", taskId, userId);
        }
        return rows > 0;
    }

    /**
     * Permanently delete a scheduled task and its run history.
     */
    public boolean deleteTask(String userId, long taskId) {
        // Delete run history first
        jdbc.update("DELETE FROM scheduled_task_runs WHERE task_id = ? AND user_id = ?",
                taskId, userId);
        int rows = jdbc.update("DELETE FROM scheduled_tasks WHERE id = ? AND user_id = ?",
                taskId, userId);
        if (rows > 0) {
            eventLog.info(userId, null, "scheduled.deleted", "Task #" + taskId + " permanently deleted");
            log.info("Scheduled task #{} deleted by user {}", taskId, userId);
        }
        return rows > 0;
    }

    /**
     * Cancel a scheduled task.
     */
    public boolean cancel(String userId, long taskId) {
        int rows = jdbc.update("""
            UPDATE scheduled_tasks SET status = 'cancelled', updated_at = datetime('now')
            WHERE id = ? AND user_id = ? AND status IN ('active', 'paused')
            """, taskId, userId);
        if (rows > 0) {
            eventLog.info(userId, null, "scheduled.cancelled", "Task #" + taskId + " cancelled");
            log.info("Scheduled task #{} cancelled by user {}", taskId, userId);
        }
        return rows > 0;
    }

    /**
     * Pause a scheduled task (it won't fire until resumed).
     */
    public boolean pause(String userId, long taskId) {
        int rows = jdbc.update("""
            UPDATE scheduled_tasks SET status = 'paused', updated_at = datetime('now')
            WHERE id = ? AND user_id = ? AND status = 'active'
            """, taskId, userId);
        if (rows > 0) {
            eventLog.info(userId, null, "scheduled.paused", "Task #" + taskId + " paused");
        }
        return rows > 0;
    }

    /**
     * Resume a paused scheduled task.
     */
    public boolean resume(String userId, long taskId) {
        int rows = jdbc.update("""
            UPDATE scheduled_tasks SET status = 'active', updated_at = datetime('now')
            WHERE id = ? AND user_id = ? AND status = 'paused'
            """, taskId, userId);
        if (rows > 0) {
            eventLog.info(userId, null, "scheduled.resumed", "Task #" + taskId + " resumed");
        }
        return rows > 0;
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Poller — checks for due tasks periodically
    // ──────────────────────────────────────────────────────────────────────

    /**
     * Periodic poll for due tasks. Runs on a fixed delay defined by
     * {@code ownclaw.tasks.scheduler-poll-interval}.
     */
    @Scheduled(fixedDelayString = "${ownclaw.tasks.scheduler-poll-interval:30}000",
               initialDelayString = "${ownclaw.tasks.scheduler-poll-interval:30}000")
    public void pollDueTasks() {
        String now = Instant.now().toString();

        List<Map<String, Object>> dueTasks = jdbc.queryForList("""
            SELECT * FROM scheduled_tasks
            WHERE status = 'active' AND next_run_at <= ?
            ORDER BY next_run_at ASC
            LIMIT 10
            """, now);

        for (var task : dueTasks) {
            long taskId = ((Number) task.get("id")).longValue();
            String userId = String.valueOf(task.get("user_id"));
            String description = String.valueOf(task.get("description"));
            String taskType = String.valueOf(task.get("task_type"));

            // A row made before the scheduler refused one (refuseSecret) can still hold a secret
            // command: run, it would hand the secret to the model every time. It is paused, and
            // the owner told which, by number -- not by its text.
            if (CommandHandler.carriesSecret(description)) {
                jdbc.update("UPDATE scheduled_tasks SET status = 'paused', updated_at = datetime('now') "
                        + "WHERE id = ? AND status = 'active'", taskId);
                log.warn("Scheduled task #{} holds a secret command: paused, not run", taskId);
                background(userId, StatusMessage.Type.WARNING, "Scheduled task #" + taskId
                        + " was paused, not run: its text holds a /cred set or /user add, which would "
                        + "have gone to the model as text. Edit or cancel it.");
                continue;
            }

            log.info("Firing scheduled task #{} for user {}", taskId, userId);

            // Mark as running to prevent re-pickup
            // Claim the task, and skip it if the claim fails.
            //
            // The return value was ignored. The poller SELECTs due tasks and then updates them,
            // and between those two statements the owner can cancel: the cancel matches
            // status IN ('active','paused'), succeeds, and reports "Task cancelled". This UPDATE
            // then matched nothing -- but the code carried on, ran the task anyway, and on
            // completion rescheduled it to 'active' with a fresh next_run_at. A recurring task
            // cancelled at the moment it fired therefore came back to life and kept running,
            // with no way to stop it except catching it outside that window.
            int claimed = jdbc.update("""
                UPDATE scheduled_tasks SET status = 'running', updated_at = datetime('now')
                WHERE id = ? AND status = 'active'
                """, taskId);
            if (claimed == 0) {
                log.info("Scheduled task #{} was not claimed (cancelled or already running); "
                        + "skipping this firing.", taskId);
                continue;
            }

            // Notify user
            background(userId, StatusMessage.Type.SCHEDULED, "Scheduled task firing: " + description);

            // Track start time for duration calculation
            taskStartTimes.put(taskId, System.currentTimeMillis());

            // Submit to task queue at P2 (background priority)
            taskQueue.submitScheduled(userId, description, List.of())
                    .thenAccept(result -> {
                        // Every run used to land in onTaskCompleted. The exceptionally() branch
                        // below only fires if the future itself breaks, and the agent loop does
                        // not throw — it returns an outcome. So a run that hit the step cap, gave
                        // up after repeated reasoning failures, or asked a question nobody was
                        // there to answer was recorded status='completed', with the failure text
                        // stored as that run's result. onTaskFailed already knew how to do the
                        // right thing, including keeping a recurring task alive to retry; it was
                        // simply unreachable.
                        String used = skillsUsed(result);
                        String agentTaskId = result.taskId();
                        if (result.success()) {
                            onTaskCompleted(taskId, userId, taskType, description,
                                    result.response(), result.ownerText(), used, agentTaskId,
                                    ResultDelivery.withheldLine(result), result.choices());
                        } else if (result.terminationReason()
                                == com.ownclaw.agent.AgentResult.TerminationReason.PRIVACY_BLOCKED) {
                            // The door refused to send. Delivered and rescheduled like a failure,
                            // recorded as partial: the run row plus the delivered message ARE the
                            // owner's review item -- a scheduled run never asks, it finishes
                            // partial and says what stopped it.
                            onTaskFailed(taskId, userId, taskType, description,
                                    describeFailure(result, result.response()),
                                    ownersFailure(result), used, agentTaskId, "partial", result.choices());
                        } else {
                            onTaskFailed(taskId, userId, taskType, description,
                                    describeFailure(result, result.response()),
                                    ownersFailure(result), used, agentTaskId, "failed", result.choices());
                        }
                    })
                    .exceptionally(ex -> {
                        onTaskFailed(taskId, userId, taskType, description, ex.getMessage(), null,
                                null, null, "failed", List.of());
                        return null;
                    });
        }
    }

    /**
     * Which skills a run actually invoked, comma-separated, or null if none.
     * <p>
     * The {@code skills_used} column has existed all along and was never written — it was absent
     * from the INSERT, so every row held null. That made it impossible to answer "what does this
     * scheduled task depend on" from the data, which matters now that skill maintenance retires
     * unused skills: without it, the only evidence linking a task to its skills is whether the
     * owner happened to name them in the task description.
     */
    private static String skillsUsed(com.ownclaw.agent.AgentResult result) {
        if (result == null || result.trajectory() == null) return null;
        var names = new java.util.LinkedHashSet<String>();
        for (var t : result.trajectory().turns()) {
            String tool = t.action() == null ? null : t.action().tool();
            if (tool == null || tool.isBlank()
                    || com.ownclaw.agent.AgentAction.RESPOND.equals(tool)) {
                continue;
            }
            names.add(tool);
            // A delegated step shows up here as one 'delegate' entry, and the skills that
            // actually ran are inside it. Recording only 'delegate' is how a skill used every
            // morning comes to look untouched -- which matters, because that is the evidence
            // maintenance uses to decide a skill is dead.
            if (com.ownclaw.agent.AgentAction.DELEGATE.equals(tool)
                    && t.observation() != null && t.observation().structured() != null
                    && t.observation().structured().get("delegatedTools") instanceof List<?> run) {
                run.stream().filter(java.util.Objects::nonNull)
                        .map(Object::toString)
                        .filter(n -> !n.isBlank())
                        .forEach(names::add);
            }
        }
        return names.isEmpty() ? null : String.join(",", names);
    }

    /**
     * Why a scheduled run did not deliver: the run's whole ending, which says why it stopped and
     * what it did ({@code TaskEnding}) -- said once, there. Prefixed with the reason and a step
     * count, it said both twice, and the count disagreed with the ending's own: it counted the
     * loop's reflection turns as steps. A question from unattended work is named as such, because
     * the fix is to give the task enough detail up front rather than to retry it unchanged.
     *
     * @param ending the run's response, or the owner's private text in its place
     */
    private static String describeFailure(com.ownclaw.agent.AgentResult result, String ending) {
        if (result.awaitingUser()) {
            return "The task stopped to ask a question, and scheduled runs have nobody to answer: "
                    + ending;
        }
        return ending;
    }

    /** The failure as the owner is shown it, with his private text, or null if the run has none. */
    private static String ownersFailure(com.ownclaw.agent.AgentResult result) {
        return result.ownerText() == null ? null : describeFailure(result, result.ownerText());
    }

    /**
     * Called when a scheduled task completes successfully.
     *
     * @param withheld the one line on what stayed on this machine, or "". The scheduler calls
     *                 the String overload of deliver (it has a header of its own), so the
     *                 AgentResult overload that computes this never ran for a scheduled task --
     *                 the line reached /bg runs only, and the morning digest, which is the run
     *                 with private results in it, said nothing.
     * @param ownerText the owner's private answer, or null. Delivered beside the response and
     *                  nowhere else: the run's record and last_result keep the response, as every
     *                  reader but the owner's chat does -- ops and the schedule list read them.
     * @param choices   what the run's result offers to click (AgentResult#choices) -- the command
     *                  its ending wrote for a skill that waits for a grant -- delivered with it, as
     *                  an attended answer's are. The String overload of deliver it calls offered
     *                  nothing, so the command reached the owner as text to type.
     */
    private void onTaskCompleted(long taskId, String userId, String taskType,
                                 String description, String response, String ownerText,
                                 String skillsUsed, String agentTaskId, String withheld, List<String> choices) {
        String owner = ownerText == null ? null : ownerText + withheld;
        // Bookkeeping must not be able to rewrite the outcome. This method used to run
        // unguarded inside the completion callback, so anything that threw here -- most easily
        // incrementRunCount finding no row, because the owner deleted the schedule while it was
        // running -- propagated into the future's exceptionally() branch and reported a run that
        // had SUCCEEDED as failed, after which the result itself was dropped. The work is done
        // by the time we are called; the worst a bookkeeping error may cost is a log line.
        int newRunCount;
        try {
            newRunCount = incrementRunCount(taskId);
        } catch (Exception e) {
            log.warn("Scheduled task #{} finished but its run count could not be updated ({}). "
                    + "Delivering the result anyway.", taskId, e.getMessage());
            resultDelivery.deliver(userId, () -> conversationService.scheduledSession(userId),
                    "Scheduled task: " + description, response + withheld, agentTaskId, owner, choices);
            return;
        }

        // Deliver the output, not just a note that output happened. Until this line the result
        // went into scheduled_tasks.last_result and the user saw "Recurring task #3 completed.
        // Next run: 07:00" — so a digest was written in full every morning and read by nobody.
        resultDelivery.deliver(userId, () -> conversationService.scheduledSession(userId),
                "Scheduled task: " + description, response + withheld, agentTaskId, owner, choices);

        // Record full execution history
        recordRun(taskId, userId, description, taskType, "completed", response, null,
                newRunCount, skillsUsed, agentTaskId);

        if (taskType.equals("recurring")) {
            // Check if max runs reached
            var task = jdbc.queryForList(
                    "SELECT max_runs, cron_expression FROM scheduled_tasks WHERE id = ?", taskId);
            if (!task.isEmpty()) {
                Integer maxRuns = task.get(0).get("max_runs") != null
                        ? ((Number) task.get(0).get("max_runs")).intValue() : null;
                String cronExpr = String.valueOf(task.get(0).get("cron_expression"));

                if (maxRuns != null && newRunCount >= maxRuns) {
                    // Max runs reached — complete the task
                    jdbc.update("""
                        UPDATE scheduled_tasks SET status = 'completed',
                               last_run_at = datetime('now'), last_result = ?,
                               updated_at = datetime('now')
                        WHERE id = ?
                        """, response, taskId);
                    background(userId, StatusMessage.Type.COMPLETED,
                            "Recurring task #" + taskId + " completed (max runs reached): "
                                    + description);
                } else {
                    // Calculate next run
                    Instant nextRun = calculateNextRun(cronExpr);
                    jdbc.update("""
                        UPDATE scheduled_tasks SET status = 'active',
                               next_run_at = ?, last_run_at = datetime('now'),
                               last_result = ?, updated_at = datetime('now')
                        WHERE id = ?
                        """, nextRun.toString(), response, taskId);
                    background(userId, StatusMessage.Type.SCHEDULED,
                            "Recurring task #" + taskId + " completed. Next run: "
                                    + formatTime(nextRun));
                }
            }
        } else {
            // Deferred — one-shot, mark completed
            jdbc.update("""
                UPDATE scheduled_tasks SET status = 'completed',
                       last_run_at = datetime('now'), last_result = ?,
                       updated_at = datetime('now')
                WHERE id = ?
                """, response, taskId);
            background(userId, StatusMessage.Type.COMPLETED,
                    "Deferred task #" + taskId + " completed: " + description);
        }

        eventLog.info(userId, null, "scheduled.completed",
                "Task #" + taskId + " completed (run #" + newRunCount + ")");
    }

    /** Where a failed run's status line sends the owner: to its report, delivered whole. */
    static final String WHERE_ITS_REPORT_IS = "Its report is in the chat of scheduled results.";

    /**
     * Called when a scheduled task fails.
     *
     * @param error      what the run said, safe text: delivered, recorded and stored as last_error
     * @param ownerError the same with the owner's private text, or null. Delivered beside
     *                   {@code error} to the owner's chat alone, as a successful run's private
     *                   answer is; it used to be dropped, so a failed run's private results
     *                   never reached him at all.
     * @param status     'failed', or 'partial' for a run the privacy door stopped
     * @param choices    what the run's result offers to click, as {@link #onTaskCompleted} delivers
     *                   them: a run refused a skill three times in a row ends here, its ending
     *                   offering the command that grants it
     */
    private void onTaskFailed(long taskId, String userId, String taskType,
                              String description, String error, String ownerError,
                              String skillsUsed, String agentTaskId, String status, List<String> choices) {
        // A failed scheduled run is worth as much of the user's attention as a successful one —
        // arguably more, since a silent failure is how a job stops working without anyone
        // noticing. The status emissions below say a run failed and where its report is; this
        // is the report. They used to repeat it, so Telegram, which is sent both, got every
        // ending twice, part by part.
        resultDelivery.deliver(userId, () -> conversationService.scheduledSession(userId),
                "Scheduled task did not finish: " + description, error, agentTaskId, ownerError, choices);

        // Delivered before the bookkeeping, which is guarded as onTaskCompleted guards it: a
        // schedule the owner deleted while its run was failing has no row to count the run in,
        // and counting it unguarded threw before the report was delivered -- into the
        // exceptionally() branch, which came back here and threw again, so the report was lost.
        int newRunCount;
        try {
            newRunCount = incrementRunCount(taskId);
        } catch (Exception e) {
            log.warn("Scheduled task #{} failed and its run count could not be updated ({}). "
                    + "Its report was delivered.", taskId, e.getMessage());
            return;
        }

        // Record full execution history
        recordRun(taskId, userId, description, taskType, status, null, error,
                newRunCount, skillsUsed, agentTaskId);

        if (taskType.equals("recurring")) {
            // For recurring tasks, try to schedule next run despite the failure
            var task = jdbc.queryForList(
                    "SELECT cron_expression FROM scheduled_tasks WHERE id = ?", taskId);
            if (!task.isEmpty()) {
                String cronExpr = String.valueOf(task.get(0).get("cron_expression"));
                Instant nextRun = calculateNextRun(cronExpr);
                jdbc.update("""
                    UPDATE scheduled_tasks SET status = 'active',
                           next_run_at = ?, last_run_at = datetime('now'),
                           last_error = ?, updated_at = datetime('now')
                    WHERE id = ?
                    """, nextRun.toString(), error, taskId);
                background(userId, StatusMessage.Type.WARNING,
                        "Recurring task #" + taskId + " failed and runs again at "
                                + formatTime(nextRun) + ". " + WHERE_ITS_REPORT_IS);
            }
        } else {
            // Deferred — mark failed
            jdbc.update("""
                UPDATE scheduled_tasks SET status = 'failed',
                       last_run_at = datetime('now'), last_error = ?,
                       updated_at = datetime('now')
                WHERE id = ?
                """, error, taskId);
            background(userId, StatusMessage.Type.FAILED,
                    "Deferred task #" + taskId + " failed. " + WHERE_ITS_REPORT_IS);
        }

        eventLog.warn(userId, null, "scheduled.failed",
                "Task #" + taskId + " failed: " + error);
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Helpers
    // ──────────────────────────────────────────────────────────────────────

    /**
     * When {@code cronExpression} next fires after {@code after}, in that time's zone, or null when it
     * never does. What runs every hour, or every few, goes by the time that passes, so the hour the
     * clock repeats has its runs twice. What names its hours runs once at each: a 02:30 the clock goes
     * back over is not run again, and one it skips is run at 03:30.
     */
    static ZonedDateTime nextRun(String cronExpression, ZonedDateTime after) {
        CronExpression cron = CronExpression.parse(cronExpression);
        if (cron.toString().split("\\s+")[2].startsWith("*")) return cron.next(after);
        // From an hour back: at 03:10 on the day of the skipped hour, the 02:30 is still to come.
        LocalDateTime clock = cron.next(after.toLocalDateTime().minusHours(1));
        while (clock != null && !clock.atZone(after.getZone()).isAfter(after)) clock = cron.next(clock);
        return clock == null ? null : clock.atZone(after.getZone());
    }

    private Instant calculateNextRun(String cronExpression) {
        ZonedDateTime next = nextRun(cronExpression, ZonedDateTime.now());
        return next != null
                ? next.toInstant()
                : Instant.now().plus(1, ChronoUnit.DAYS); // fallback
    }

    private int incrementRunCount(long taskId) {
        jdbc.update("UPDATE scheduled_tasks SET run_count = run_count + 1 WHERE id = ?", taskId);
        Integer count = jdbc.queryForObject(
                "SELECT run_count FROM scheduled_tasks WHERE id = ?", Integer.class, taskId);
        return count != null ? count : 1;
    }

    private int countActiveAll() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM scheduled_tasks WHERE status IN ('active', 'paused')",
                Integer.class);
        return count != null ? count : 0;
    }

    /** When a task runs, for the owner and the model: on the server's clock, and which clock that is. */
    public static String formatTime(Instant instant) {
        return DateTimeFormatter.ofPattern("MMM d, HH:mm zzz")
                .withZone(ZoneId.systemDefault())
                .format(instant);
    }

    /**
     * Record a task execution run in the scheduled_task_runs history table.
     */
    /**
     * Insert a row and return its id, on the connection that did the insert.
     * <p>
     * This used to be an INSERT followed by a separate {@code SELECT last_insert_rowid()}. That
     * is two calls through a pooled DataSource, and last_insert_rowid() is per-connection state:
     * with four connections shared by the scheduler poll, the agent loop and every request,
     * the second call can land on a different connection and return another statement's id, or
     * zero on a connection that has inserted nothing. The scheduler would then confirm
     * "Task #N scheduled" for an N belonging to someone else's row, and cancel or pause that id
     * later.
     * <p>
     * Generated keys come back from the same statement, so there is no window.
     */
    private long insertReturningId(String sql, Object... args) {
        var keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Insert returned no generated key: " + sql);
        }
        return key.longValue();
    }

    private void recordRun(long taskId, String userId, String description, String taskType,
                           String status, String result, String error, int runNumber,
                           String skillsUsed, String agentTaskId) {
        Long startTime = taskStartTimes.remove(taskId);
        Long durationMs = (startTime != null) ? System.currentTimeMillis() - startTime : null;

        // Retrieve token usage from the most recent task_completed event
        // Attributed to THIS run. Asking for "the user's most recent task_completed" recorded
        // whichever task happened to finish last, which is a different one as soon as two can
        // overlap -- or simply whenever delivering one result took long enough for the next to
        // finish first.
        long[] tokens = eventLog.completedTaskTokens(userId, agentTaskId);

        try {
            jdbc.update("""
                INSERT INTO scheduled_task_runs
                    (task_id, user_id, description, task_type, status, result, error,
                     duration_ms, run_number, executed_at, cloud_tokens, local_tokens, skills_used,
                     agent_task_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, datetime('now'), ?, ?, ?, ?)
                """,
                taskId, userId, description, taskType, status,
                result, error, durationMs, runNumber,
                tokens[0], tokens[1], skillsUsed, agentTaskId);
        } catch (Exception e) {
            log.error("Failed to record task run for task #{}: {}", taskId, e.getMessage());
        }
    }

    /**
     * What the cloud calls of a run {@code r} cost, as its task's page adds it up; null when it made none.
     * The plus keeps SQLite off the index of event_type, by which it would read every cloud call
     * there ever was for each run, and on the one of the task.
     */
    private static final String RUN_COST = """
            (SELECT SUM(json_extract(e.details, '$.costUsd')) FROM events e
             WHERE e.user_id = r.user_id AND e.task_id = r.agent_task_id AND +e.event_type = 'egress')
            """;

    /**
     * A page of the runs of all of a user's scheduled tasks, newest first.
     *
     * @param limit  how many; a negative limit is every run from {@code offset} on
     * @param offset how many of the newest to skip
     */
    public List<Map<String, Object>> getRunHistory(String userId, long limit, long offset) {
        return jdbc.queryForList("""
            SELECT r.*, """ + RUN_COST + """
                   AS cost_usd, t.cron_expression, t.next_run_at, t.max_runs,
                   t.status as task_status
            FROM scheduled_task_runs r
            LEFT JOIN scheduled_tasks t ON r.task_id = t.id
            WHERE r.user_id = ?
            ORDER BY r.executed_at DESC
            LIMIT ? OFFSET ?
            """, userId, limit, offset);
    }

    /**
     * Get summary stats for a user's scheduled tasks.
     */
    public Map<String, Object> getTaskStats(String userId) {
        int totalRuns = Optional.ofNullable(jdbc.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_runs WHERE user_id = ?",
                Integer.class, userId)).orElse(0);
        int completedRuns = Optional.ofNullable(jdbc.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_runs WHERE user_id = ? AND status = 'completed'",
                Integer.class, userId)).orElse(0);
        int failedRuns = Optional.ofNullable(jdbc.queryForObject(
                "SELECT COUNT(*) FROM scheduled_task_runs WHERE user_id = ? AND status = 'failed'",
                Integer.class, userId)).orElse(0);
        int activeTasks = Optional.ofNullable(jdbc.queryForObject(
                "SELECT COUNT(*) FROM scheduled_tasks WHERE user_id = ? AND status IN ('active', 'paused')",
                Integer.class, userId)).orElse(0);
        double cost30Days = Optional.ofNullable(jdbc.queryForObject(
                "SELECT SUM(" + RUN_COST + ") FROM scheduled_task_runs r WHERE r.user_id = ? "
                        + "AND r.executed_at >= datetime('now', '-30 days')",
                Double.class, userId)).orElse(0.0);
        long totalLocalTokens = Optional.ofNullable(jdbc.queryForObject(
                "SELECT COALESCE(SUM(local_tokens), 0) FROM scheduled_task_runs WHERE user_id = ?",
                Long.class, userId)).orElse(0L);
        return Map.of(
                "totalRuns", totalRuns,
                "completedRuns", completedRuns,
                "failedRuns", failedRuns,
                "activeTasks", activeTasks,
                "cost30Days", cost30Days,
                "totalLocalTokens", totalLocalTokens
        );
    }

    /**
     * A notice about a run nobody is waiting on in the chat on screen -- one firing, completed or
     * failed -- marked as unattended work's (ChatStatusEmitter#BACKGROUND), as the run's own
     * steps are: unmarked, it showed in whatever chat was open, and a completed or failed one
     * ended the working state of a task asked there.
     */
    private void background(String userId, StatusMessage.Type type, String text) {
        statusEmitter.emit(userId, type, text, Map.of(ChatStatusEmitter.BACKGROUND, true));
    }
}
