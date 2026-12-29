package com.ownclaw.agent;

import com.ownclaw.interfaces.web.ScheduledTaskController;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.ownclaw.agent.LoopRig.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The tasks running that no chat's Stop stops -- a scheduled run, /bg -- as the Scheduled Tasks page
 * lists and stops them, through the real loop and the real controller: each user his own alone.
 */
@Timeout(60)
class OutsideChatsTest {

    static HttpServletRequest as(String userId) {
        return (HttpServletRequest) Proxy.newProxyInstance(OutsideChatsTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, args) -> "getAttribute".equals(m.getName()) && "userId".equals(args[0]) ? userId : null);
    }

    @SuppressWarnings("unchecked")
    static List<AgentLoop.OutsideChats> running(ScheduledTaskController api, String userId) {
        return ((Map<String, List<AgentLoop.OutsideChats>>) api.listRunning(as(userId)).getBody()).get("tasks");
    }

    @Test
    @DisplayName("a scheduled run under way is listed to its user and stopped by him; another user neither sees nor stops it, and a chat's turn is not in the list")
    void eachUserHisOwn(@TempDir Path tmp) throws Exception {
        var rig = new LoopRig(tmp, List.of());
        var api = new ScheduledTaskController(null, rig.loop, rig.cancellation);
        for (int i = 0; i < 2; i++) rig.cloud.think.add(streaming(30_000, respond("never asked to stop")));
        long before = System.currentTimeMillis();
        String chat = rig.chat.createSession("u1", "Network");
        var turn = CompletableFuture.supplyAsync(() -> rig.turn(chat, "a question in a chat"));
        var run = CompletableFuture.supplyAsync(() -> rig.loop.executeFull("u1", "write the weekly report", true));
        while (rig.cloud.calls("think").size() < 2) Thread.sleep(20);

        var mine = running(api, "u1");
        assertEquals(List.of("write the weekly report"), mine.stream().map(AgentLoop.OutsideChats::asked).toList());
        assertTrue(mine.get(0).startedAt() >= before && !mine.get(0).stopping(), mine.toString());
        String id = mine.get(0).taskId();

        assertEquals(List.of(), running(api, "u2"), "another user's list");
        assertEquals(HttpStatus.NOT_FOUND, api.stopRunning(as("u2"), id).getStatusCode());
        assertFalse(running(api, "u1").get(0).stopping(), "another user's Stop did nothing");

        assertEquals(HttpStatus.OK, api.stopRunning(as("u1"), id).getStatusCode());
        AgentResult stopped = run.get(10, TimeUnit.SECONDS);
        assertEquals(AgentResult.TerminationReason.CANCELLED, stopped.terminationReason());
        assertTrue(stopped.response().contains("you pressed Stop on the Scheduled Tasks page"), stopped.response());
        assertEquals(List.of(), running(api, "u1"));
        assertEquals(HttpStatus.NOT_FOUND, api.stopRunning(as("u1"), id).getStatusCode(), "it has ended");
        assertFalse(turn.isDone(), "the chat's task goes on");
        rig.cancellation.requestChat("u1", chat, "you pressed Stop");
        turn.get(10, TimeUnit.SECONDS);
    }
}
