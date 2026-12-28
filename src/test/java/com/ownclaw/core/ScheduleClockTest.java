package com.ownclaw.core;

import com.ownclaw.conversation.MigratedDatabase;
import com.ownclaw.observability.ChatStatusEmitter;
import com.ownclaw.observability.EventLogService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.*;

/** A schedule runs at the time it says on the owner's clock, all year. */
class ScheduleClockTest {

    static final ZoneId PRAGUE = ZoneId.of("Europe/Prague");

    @Test
    @DisplayName("a daily task keeps its hour across both clock changes, once a day")
    void theHourHoldsAllYear() {
        ZonedDateTime run = ZonedDateTime.of(2026, 12, 28, 18, 0, 0, 0, PRAGUE);
        for (int day = 1; day <= 366; day++) {
            ZonedDateTime next = ScheduledTaskService.nextRun("0 30 5 * * *", run);
            assertEquals(LocalTime.of(5, 30), next.toLocalTime());
            assertEquals(1, ChronoUnit.DAYS.between(run.toLocalDate(), next.toLocalDate()));
            run = next;
        }
    }

    @Test
    @DisplayName("a daily task at 02:30 runs once on the day the clock skips 02:30 and once on the day it repeats it")
    void theHourSkippedAndTheHourRepeated() {
        ZonedDateTime skipped = ZonedDateTime.of(2027, 3, 27, 2, 30, 0, 0, PRAGUE);
        ZonedDateTime on28March = ScheduledTaskService.nextRun("0 30 2 * * *", skipped);
        assertEquals("2027-03-28T03:30+02:00[Europe/Prague]", on28March.toString());
        assertEquals("2027-03-28T03:30+02:00[Europe/Prague]", ScheduledTaskService.nextRun("0 30 2 * * *",
                on28March.minusMinutes(20)).toString(), "worked out again at a start in between");
        assertEquals("2027-03-29T02:30+02:00[Europe/Prague]",
                ScheduledTaskService.nextRun("0 30 2 * * *", on28March).toString());

        ZonedDateTime on31October = ZonedDateTime.of(2027, 10, 31, 2, 30, 0, 0, PRAGUE);
        assertEquals("2027-11-01T02:30+01:00[Europe/Prague]",
                ScheduledTaskService.nextRun("0 30 2 * * *", on31October.plusMinutes(1)).toString());
    }

    @Test
    @DisplayName("in the hour the clock goes back, the next run is still ahead, not an hour ago")
    void theHourTwice() {
        ZonedDateTime now = ZonedDateTime.of(2027, 10, 31, 1, 55, 0, 0, PRAGUE);
        for (int run = 0; run < 18; run++) {
            ZonedDateTime next = ScheduledTaskService.nextRun("0 */10 * * * *", now);
            assertTrue(next.isAfter(now) && !next.isAfter(now.plusMinutes(10)), now + " -> " + next);
            now = next.plusSeconds(20);
        }
    }

    @Test
    @DisplayName("at a start each next run still ahead is worked out again on the server's clock, a paused one's too; one already due is kept")
    void nextRunsAreWorkedOutAgain(@TempDir Path tmp) throws Exception {
        JdbcTemplate jdbc = MigratedDatabase.at(tmp.resolve("t.db"));
        var scheduler = new ScheduledTaskService(jdbc, null, new ChatStatusEmitter(), new EventLogService(jdbc), null, null);
        long active = scheduler.scheduleRecurring("u1", "news", "0 0 6 * * *", null);
        long paused = scheduler.scheduleRecurring("u1", "menus", "0 0 6 * * *", null);
        long missed = scheduler.scheduleRecurring("u1", "backup", "0 0 6 * * *", null);
        scheduler.pause("u1", paused);
        Instant due = Instant.now().minus(3, ChronoUnit.HOURS), other = Instant.now().plus(9, ChronoUnit.DAYS);
        jdbc.update("UPDATE scheduled_tasks SET next_run_at = ? WHERE id IN (?, ?)", other.toString(), active, paused);
        jdbc.update("UPDATE scheduled_tasks SET next_run_at = ? WHERE id = ?", due.toString(), missed);

        scheduler.init();

        String next = ScheduledTaskService.nextRun("0 0 6 * * *", ZonedDateTime.now()).toInstant().toString();
        assertEquals(next, nextRunOf(jdbc, active));
        assertEquals(next, nextRunOf(jdbc, paused));
        assertEquals(due.toString(), nextRunOf(jdbc, missed), "missed while the server was down: it runs now");
    }

    @Test
    @DisplayName("the two schedules written in UTC are written in local time; the same numbers with another schedule are left alone")
    void theChangeset(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("t.db");
        JdbcTemplate before = MigratedDatabase.before(file, "030-schedules-in-local-time.sql");
        insert(before, 10, "0 0 5 * * *");
        insert(before, 11, "0 0 5 * * *");
        insert(before, 12, "0 15 6 * * mon-fri");

        JdbcTemplate jdbc = MigratedDatabase.at(file);

        assertEquals("0 0 6 * * *", cronOf(jdbc, 10));
        assertEquals("0 0 5 * * *", cronOf(jdbc, 11));
        assertEquals("0 15 6 * * mon-fri", cronOf(jdbc, 12));
    }

    private static void insert(JdbcTemplate jdbc, long id, String cron) {
        jdbc.update("INSERT INTO scheduled_tasks (id, user_id, task_type, description, cron_expression, next_run_at, status) "
                + "VALUES (?, 'u1', 'recurring', 'x', ?, '2026-12-29T05:00:00Z', 'active')", id, cron);
    }

    private static String nextRunOf(JdbcTemplate jdbc, long id) {
        return jdbc.queryForObject("SELECT next_run_at FROM scheduled_tasks WHERE id = ?", String.class, id);
    }

    private static String cronOf(JdbcTemplate jdbc, long id) {
        return jdbc.queryForObject("SELECT cron_expression FROM scheduled_tasks WHERE id = ?", String.class, id);
    }
}
