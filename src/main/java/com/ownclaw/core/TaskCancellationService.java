package com.ownclaw.core;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks requests to stop tasks, per task and per user -- and who made each one.
 *
 * <p>Cancellation used to be keyed on the user alone: one flag, set by Stop, cleared at the
 * start of every task. With a single worker thread that was indistinguishable from correct,
 * because a user only ever had one task running. It stops being correct the moment two can run
 * at once — Stop would cancel both, and the flag cleared at the start of one task would discard
 * a cancellation aimed at the other.
 *
 * <p>So a task is cancellable by its own id, and there is a separate "stop everything this user
 * is running", which is what the Stop button does. Keeping both is deliberate: the per-task form
 * is what concurrency needs, and the user-wide form is what a person means when they press Stop
 * without choosing a task.
 *
 * <p>Every request says why, in words the task's ending shows the owner ("you pressed Stop", "a
 * stop request from the ops API"). Without it a Stop, an ops request and the stall watchdog all
 * ended on the same "Task was cancelled.", and the next turn could not tell which had happened.
 * The stall watchdog does not come through here: it marks the task itself
 * ({@code AgentContext.stall}), so the task ends STALLED with the watchdog's facts.
 */
@Service
public class TaskCancellationService {

    /** Tasks individually stopped, by task id, with why. The first request's why is kept. */
    private final Map<String, String> stoppedTasks = new ConcurrentHashMap<>();

    /**
     * When each user last stopped everything, and why.
     *
     * A time rather than a flag, because a flag has no way to end. Stop means "cancel what is
     * running now"; it cannot mean "and everything I start later". Clearing on start would let a
     * task that begins a moment after Stop swallow a cancellation aimed at the task still running
     * beside it, and NOT clearing would make Stop permanent. Comparing against when the task
     * began answers both — a task started after the Stop is simply not covered by it.
     */
    private final Map<String, Stop> stoppedAll = new ConcurrentHashMap<>();

    private record Stop(long atMs, String why) {}

    /**
     * When each chat was last stopped, and why: what the Stop button of a chat's page and /cancel
     * typed in it do, now that tasks of different chats run side by side -- the work of the other
     * chats goes on. Bounded by time as the user-wide Stop is.
     */
    private final Map<ChatKey, Stop> stoppedChats = new ConcurrentHashMap<>();

    private record ChatKey(String userId, String sessionId) {}

    /** Told after every request: see {@link #onRequest}. */
    private final List<Runnable> onRequest = new CopyOnWriteArrayList<>();

    /**
     * Run {@code listener} after every stop request. The agent loop ends the model calls its
     * stopped tasks are waiting on: a task hears a stop where it checks for one, and a call that
     * sends nothing -- a local model still loading, a cloud call before its first event -- has
     * nowhere to check.
     */
    public void onRequest(Runnable listener) {
        onRequest.add(listener);
    }

    /** Stop one specific task, saying why. */
    public void request(String userId, String taskId, String why) {
        if (taskId != null) stoppedTasks.putIfAbsent(taskId, why);
        onRequest.forEach(Runnable::run);
    }

    /**
     * Stop everything this user is currently running, saying why.
     * <p>
     * What the Stop button does: a person pressing Stop without naming a task means "whatever is
     * going on, stop it".
     */
    public void requestAll(String userId, String why) {
        if (userId != null) stoppedAll.put(userId, new Stop(System.currentTimeMillis(), why));
        onRequest.forEach(Runnable::run);
    }

    /**
     * Stop what runs in this chat, and what waits in it -- the tasks asked there -- saying why.
     * The other chats' work goes on. The Stop of a deleted chat ({@link #requestDeletedChat}) stays.
     */
    public void requestChat(String userId, String sessionId, String why) {
        if (userId != null && sessionId != null) {
            stoppedChats.merge(new ChatKey(userId, sessionId), new Stop(System.currentTimeMillis(), why),
                    (before, now) -> before.atMs() > now.atMs() ? before : now);
        }
        onRequest.forEach(Runnable::run);
    }

    /**
     * The chat has been deleted: what runs and waits in it stops, and so does what comes to run in
     * it later -- a message its running task had not read, which becomes a task of its own.
     */
    public void requestDeletedChat(String userId, String sessionId) {
        stoppedChats.put(new ChatKey(userId, sessionId), new Stop(Long.MAX_VALUE, "you deleted its chat"));
        onRequest.forEach(Runnable::run);
    }

    /** {@link #why(String, String, String, long)} of a task asked in no chat. */
    public String why(String userId, String taskId, long taskStartedAtMs) {
        return why(userId, taskId, null, taskStartedAtMs);
    }

    /**
     * Why this task should stop, or null when nothing has asked it to: itself, the chat it was
     * asked in ({@code sessionId}, null for a task asked in none), or everything of its user.
     *
     * @param taskStartedAtMs when this task began -- or, for one still waiting in the queue, when
     *                        it was queued: a user-wide Stop covers only what was already there
     *                        when it came. Asked with the start alone, work that was waiting when
     *                        Stop was pressed would start after it, read as new work, and run --
     *                        though the owner queued it, changed his mind and pressed Stop.
     */
    public String why(String userId, String taskId, String sessionId, long taskStartedAtMs) {
        String own = taskId == null ? null : stoppedTasks.get(taskId);
        if (own != null) return own;
        Stop chat = userId == null || sessionId == null ? null : stoppedChats.get(new ChatKey(userId, sessionId));
        if (chat != null && taskStartedAtMs <= chat.atMs()) return chat.why();
        Stop all = userId == null ? null : stoppedAll.get(userId);
        return all != null && taskStartedAtMs <= all.atMs() ? all.why() : null;
    }

    /** Whether this task should stop, given when it started. */
    public boolean isCancelled(String userId, String taskId, long taskStartedAtMs) {
        return why(userId, taskId, taskStartedAtMs) != null;
    }

    /** Whether this task, asked in this chat, should stop, given when it started. */
    public boolean isCancelled(String userId, String taskId, String sessionId, long taskStartedAtMs) {
        return why(userId, taskId, sessionId, taskStartedAtMs) != null;
    }

    /**
     * Clear this task's own request at the start of a task, so a stale per-task request cannot
     * stop the work that follows it.
     * <p>
     * It does not touch the user-wide Stop, and must not: that is bounded by its time instead,
     * so a task starting now already falls outside it. Clearing it here would discard a Stop
     * that another task, still running, has not yet noticed — which is exactly the bug that
     * appears the moment more than one task can run at a time.
     */
    public void clear(String userId, String taskId) {
        if (taskId != null) stoppedTasks.remove(taskId);
    }

    /** Forget this task's own request: it has ended, and nothing asks about it any more. */
    public void forget(String taskId) {
        if (taskId != null) stoppedTasks.remove(taskId);
    }

    /**
     * Thrown into a model call when its task has been stopped: the call's progress hook throws
     * it on the next event of the streamed reply -- or, for a call ended before any event, when
     * its provider asks the hook once more -- so a stop ends the call instead of waiting for it
     * to finish. The loop turns it into the task's ending.
     */
    public static class TaskCancelledException extends RuntimeException {
        public TaskCancelledException(String taskId) {
            super("task " + taskId + " was stopped");
        }
    }
}
