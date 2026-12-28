--liquibase formatted sql

--changeset ownclaw:030-schedules-in-local-time
-- The server's clock is the owner's from here on (TZ in deploy/ownclaw.service); it was UTC, and a
-- schedule's cron expression is read on the server's clock. These two were written as UTC times.
-- Written as the local times they run at this winter, they run at them all year. The next run of
-- every schedule is worked out again when the scheduler starts.
UPDATE scheduled_tasks SET cron_expression = '0 0 6 * * *' WHERE id = 10 AND cron_expression = '0 0 5 * * *';
UPDATE scheduled_tasks SET cron_expression = '0 30 7 * * mon-fri' WHERE id = 12 AND cron_expression = '0 30 6 * * mon-fri';
