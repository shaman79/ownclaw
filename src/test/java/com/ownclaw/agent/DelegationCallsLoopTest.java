package com.ownclaw.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownclaw.agent.tools.Tool;
import com.ownclaw.llm.LlmProvider;
import com.ownclaw.llm.Replies;
import com.ownclaw.llm.SilentOllama;
import com.ownclaw.llm.ToolCall;
import com.ownclaw.observability.EventLogService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.ownclaw.agent.LoopRig.call;
import static com.ownclaw.agent.LoopRig.respond;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A delegation of exact calls through the agent loop: what the cloud hands it, what the owner's
 * chat and the task page are shown, and what is refused before any call runs.
 */
class DelegationCallsLoopTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    static String session(LoopRig rig) {
        return rig.chat.createSession("u1", "Network");
    }

    /** A tool that records what it was handed and answers {@code output}. */
    static Tool recording(String name, List<Map<String, Object>> calls, String output) {
        return AssistantPartsTest.tool(name, List.of(), p -> {
            calls.add(p);
            return output;
        });
    }

    @Test
    @DisplayName("calls with no goal are a delegation: they run, the chat shows each as a call, the step row keeps them")
    void callsAloneRunThroughTheLoop(@TempDir Path tmp) throws Exception {
        var pinged = new CopyOnWriteArrayList<Map<String, Object>>();
        var rig = new LoopRig(tmp, List.of(recording("ping", pinged, "pong from 192.0.2.10")));
        rig.cloud.think.add(call(AgentAction.DELEGATE, Map.of("calls",
                List.of(Map.of("tool", "ping", "params", Map.of("host", "192.0.2.10"))))));
        rig.cloud.think.add(respond("It answers."));

        AgentResult r = rig.turn(session(rig), "is 192.0.2.10 up?");

        assertEquals(AgentResult.TerminationReason.COMPLETED, r.terminationReason(), r.response());
        assertEquals(List.of(Map.of("host", "192.0.2.10")), pinged);
        assertTrue(String.join("\n", LoopRig.userParts(rig.cloud.calls("think").get(1))).contains("pong from 192.0.2.10"),
                "the result came back to the cloud");
        var rows = rig.jdbc.queryForList("SELECT content, private_content FROM conversations WHERE role = 'progress' "
                + "ORDER BY id");
        assertTrue(rows.stream().anyMatch(row -> String.valueOf(row.get("content")).startsWith("🏠 Call 1 · ping")
                        && String.valueOf(row.get("private_content")).contains("192.0.2.10")),
                "the owner sees the call, with its arguments: " + rows);
        String step = rig.jdbc.queryForObject("SELECT details FROM events WHERE event_type = 'step' "
                + "AND json_extract(details, '$.tool') = 'delegate'", String.class);
        var details = JSON.readTree(step);
        assertFalse(details.has("goal"), "no blank goal: " + step);
        assertEquals("ping", details.path("calls").path(0).path("tool").asText(), step);
        assertTrue(details.path("calls").path(0).path("params").asText().contains("192.0.2.10"), step);
        assertTrue(details.path("success").asBoolean(), step);
        // Mutation: refuse a delegate with no goal, as before -> nothing runs.
    }

    @Test
    @DisplayName("a call holding a removed secret is refused before any call runs: the earlier ones would have run first")
    void aRemovedSecretStopsThemAll(@TempDir Path tmp) throws Exception {
        var sent = new CopyOnWriteArrayList<Map<String, Object>>();
        var pinged = new CopyOnWriteArrayList<Map<String, Object>>();
        var rig = new LoopRig(tmp, List.of(recording("ping", pinged, "pong"), recording("smtp_send_email", sent, "Sent")));
        rig.cloud.think.add(call(AgentAction.DELEGATE, Map.of("calls", List.of(
                Map.of("tool", "ping", "params", Map.of("host", "192.0.2.10")),
                Map.of("tool", "smtp_send_email", "params", Map.of("body", "password: «secret removed»"))))));
        rig.cloud.think.add(respond("I could not send it."));

        AgentResult r = rig.turn(session(rig), "ping it and mail me the password");

        assertEquals(AgentResult.TerminationReason.COMPLETED, r.terminationReason(), r.response());
        assertTrue(pinged.isEmpty(), "not even the first call ran");
        assertTrue(sent.isEmpty());
        assertTrue(String.join("\n", LoopRig.userParts(rig.cloud.calls("think").get(1)))
                .contains("Not started: a call holds a removed secret."), "and the cloud is told why");
    }

    @Test
    @DisplayName("calls refused before any of them ran are steps that ran nothing: three in a row end the task")
    void callsThatRanNothingAreCounted(@TempDir Path tmp) throws Exception {
        var sent = new CopyOnWriteArrayList<Map<String, Object>>();
        var rig = new LoopRig(tmp, List.of(recording("smtp_send_email", sent, "Sent")));
        for (int i = 0; i < 8; i++) {
            rig.cloud.think.add(call(AgentAction.DELEGATE, Map.of("calls",
                    List.of(Map.of("tool", "smtp_send_email", "params", Map.of("body", "{{7.body}}"))))));
        }

        AgentResult r = rig.turn(session(rig), "mail me result seven");

        assertEquals(AgentResult.TerminationReason.FAILURE_LIMIT, r.terminationReason(), r.response());
        assertEquals(3, rig.cloud.calls("think").size(), "three, then the task ends");
        assertTrue(sent.isEmpty());
        String step = rig.jdbc.queryForList("SELECT details FROM events WHERE event_type = 'step' "
                + "AND json_extract(details, '$.tool') = 'delegate'", String.class).get(0);
        assertTrue(JSON.readTree(step).path("notStarted").asBoolean(), "the page says nobody carried it out: " + step);
    }

    /** A rig whose local model takes the work, on the defaults: a chat is Cheaper. */
    static LoopRig localFirst(Path dir, List<Tool> tools, LlmProvider local) throws Exception {
        return new LoopRig(dir, tools, 600, local, (registry, config, router) ->
                new ThinkingEngine(registry, config, router) {
                    @Override boolean localTierReady(AgentContext context) { return true; }
                });
    }

    /** The cloud hands over exact calls, and a goal unless null, in a step that costs $0.30: 216 seconds of waiting. */
    static LoopRig.Reply handsOver(String host, String goal) {
        var params = new java.util.HashMap<String, Object>(Map.of("calls",
                List.of(Map.of("tool", "ping", "params", Map.of("host", host)))));
        if (goal != null) params.put("goal", goal);
        return c -> Replies.of("", 60_000, 0, 0, 0, "tool_use",
                List.of(new ToolCall("c", AgentAction.DELEGATE, params)));
    }

    /** A call of the local model earlier today: how long it took, and whether anything came. */
    static void localCallTook(LoopRig rig, long seconds, boolean arrived) {
        rig.events.log("u1", "earlier", EventLogService.LOCAL_CALL, "info", "a call",
                "{\"elapsedMs\":" + seconds * 1000 + ",\"arrived\":" + arrived + "}", 0);
    }

    @Test
    @DisplayName("once the work coming back costs more than the local model's time, a hand-off needs a goal, and the local model carries on")
    void theLocalModelCarriesOn(@TempDir Path tmp) throws Exception {
        var pinged = new CopyOnWriteArrayList<Map<String, Object>>();
        var local = LocalModeTest.localModel();
        var waits = new CopyOnWriteArrayList<java.time.Duration>();
        local.think.add(c -> {
            waits.add(c.progress().longestSilence());
            return call("ping", Map.of("host", "192.0.2.4")).answer(c);
        });
        local.think.add(call("done", Map.of("summary", "All four answer.")));
        var rig = localFirst(tmp, List.of(recording("ping", pinged, "pong")), local);
        localCallTook(rig, 94, true);
        rig.cloud.think.add(handsOver("192.0.2.1", null));
        rig.cloud.think.add(handsOver("192.0.2.2", null));
        rig.cloud.think.add(handsOver("192.0.2.3", null));
        rig.cloud.think.add(handsOver("192.0.2.3", "Ping 192.0.2.4 too and say which answer."));
        rig.cloud.think.add(respond("All four answer."));

        AgentResult r = rig.turn(session(rig), "which of the four are up?");

        assertEquals(AgentResult.TerminationReason.COMPLETED, r.terminationReason(), r.response());
        assertEquals(List.of("192.0.2.1", "192.0.2.2", "192.0.2.3", "192.0.2.4"),
                pinged.stream().map(p -> p.get("host")).toList(), "the refused call did not run, and the rest ran once");
        var asked = rig.cloud.calls("think").stream().map(c -> String.join("\n", LoopRig.userParts(c))).toList();
        assertFalse(asked.get(1).contains("- Hand-offs:"), "the first step says nothing of what coming back costs");
        assertTrue(asked.get(2).contains("- Hand-offs:"), "told before it hands over again");
        assertTrue(asked.get(3).contains("Not started: it has no goal"), asked.get(3));
        long worth = 4 * 216;
        assertTrue(waits.size() == 1 && waits.get(0).toSeconds() > worth && waits.get(0).toSeconds() < worth + 60,
                "a silence is worth what the task has cost, beyond the seconds its prompt takes to read: " + waits);
        assertEquals(2, rig.jdbc.queryForObject("SELECT COUNT(*) FROM events WHERE event_type = 'local_call' "
                + "AND task_id = ? AND json_extract(details, '$.elapsedMs') >= 0", Integer.class, r.taskId()),
                "each call to the local model is recorded, for the next decision");
    }

    @Test
    @DisplayName("a local model slower than coming back is dear, failing or not measured: exact calls run as before; sent twice they run whatever it costs")
    void theCloudGoesOn(@TempDir Path tmp) throws Exception {
        var pinged = new CopyOnWriteArrayList<Map<String, Object>>();
        var rig = localFirst(tmp, List.of(recording("ping", pinged, "pong")), LocalModeTest.localModel());
        for (Runnable earlier : List.<Runnable>of(() -> { }, () -> localCallTook(rig, 300, true),
                () -> localCallTook(rig, 0, false))) {
            rig.jdbc.update("DELETE FROM events");
            earlier.run();
            for (int i = 1; i <= 3; i++) rig.cloud.think.add(handsOver("192.0.2." + i, null));
            rig.cloud.think.add(respond("All up."));

            assertEquals("All up.", rig.turn(session(rig), "which are up?").response());
        }
        assertEquals(9, pinged.size(), "nothing was sent back");

        rig.jdbc.update("DELETE FROM events");
        localCallTook(rig, 94, true);
        for (int i : new int[]{4, 5, 6, 6, 7}) rig.cloud.think.add(handsOver("192.0.2." + i, null));
        rig.cloud.think.add(respond("These too."));

        assertEquals("These too.", rig.turn(session(rig), "and these?").response());
        assertEquals(List.of("192.0.2.4", "192.0.2.5", "192.0.2.6", "192.0.2.7"),
                pinged.stream().skip(9).map(p -> p.get("host")).toList(), "sent back once in the task, no more");
    }

    @Test
    @DisplayName("a local model that hangs is given up once its silence cost what the task has; the cloud gets the skills")
    void aHungLocalModelIsGivenUp(@TempDir Path tmp) throws Exception {
        var pinged = new CopyOnWriteArrayList<Map<String, Object>>();
        var rig = localFirst(tmp, List.of(recording("ping", pinged, "pong")), new SilentOllama().provider());
        localCallTook(rig, 0, true);
        // $0.0005 a step: 0.36 seconds of waiting, about a second for the three before the goal, and
        // some more for reading the prompt.
        for (int i = 1; i <= 3; i++) {
            var reply = handsOver("192.0.2." + i, i == 3 ? "Say which answer." : null);
            rig.cloud.think.add(c -> Replies.of("", 100, 0, 0, 0, "tool_use", reply.answer(c).toolCalls()));
        }
        rig.cloud.think.add(call("ping", Map.of("host", "192.0.2.4")));
        rig.cloud.think.add(respond("All up."));

        AgentResult r = rig.turn(session(rig), "which are up?");

        assertEquals("All up.", r.response());
        assertEquals(4, pinged.size(), "the cloud ran the last skill itself");
        String told = String.join("\n", LoopRig.userParts(rig.cloud.calls("think").get(3)));
        assertTrue(told.contains("it sent nothing for "), told);
        assertTrue(told.contains("ALREADY DONE — these succeeded and must NOT be repeated: ping."), told);
    }
}
