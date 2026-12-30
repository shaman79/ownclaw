package com.ownclaw.agent;

import com.ownclaw.agent.memory.SqliteAgentMemory;
import com.ownclaw.agent.tools.Tool;
import com.ownclaw.agent.tools.ToolExecutionContext;
import com.ownclaw.agent.tools.ToolParam;
import com.ownclaw.agent.tools.ToolResult;
import com.ownclaw.core.ResultDelivery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.ownclaw.agent.DelegationBehaviourTest.UNCOUNTED;
import static com.ownclaw.agent.DelegationBehaviourTest.done;
import static com.ownclaw.agent.DelegationBehaviourTest.executor;
import static com.ownclaw.agent.DelegationBehaviourTest.plan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unattended work that has read a web page or a mail, and what it may still run ({@link OutsideText}). */
class OutsideTextTest {

    /** A skill that keeps what it was called with. */
    private static final class Skill implements Tool {
        final String name; final boolean network; final List<String> credentials; final Boolean changes;
        final List<Map<String, Object>> calls = new ArrayList<>();
        Skill(String name, boolean network, List<String> credentials, Boolean changes) {
            this.name = name; this.network = network; this.credentials = credentials; this.changes = changes;
        }
        public String name() { return name; }
        public String description() { return name; }
        public Map<String, ToolParam> inputSchema() { return Map.of(); }
        public boolean requiresNetwork() { return network; }
        public List<String> requiredCredentials() { return credentials; }
        public boolean hasSideEffects() { return Boolean.TRUE.equals(changes); }
        public Boolean declaredSideEffects() { return changes; }
        public ToolResult execute(Map<String, Object> p, ToolExecutionContext c) {
            calls.add(p);
            return ToolResult.success("result of " + name);
        }
    }

    private final Skill page = new Skill("web_page", true, List.of(), false);
    private final Skill mail = new Skill("read_mail", true, List.of("IMAP_USER"), false);
    private final Skill thermostat = new Skill("read_thermostat", true, List.of("HOME_TOKEN"), false);
    private final Skill server = new Skill("server_script", true, List.of("SERVER_KEY"), true);
    private final Skill shell = new Skill("shell_exec", false, List.of(), true);

    /** How often the server's skill runs when the local model reads with {@code first} and then calls it. */
    private int runsAfter(Skill first, String task, boolean unattended) {
        return runsAfter(first, Map.of(), task, unattended);
    }

    private int runsAfter(Skill first, Map<String, Object> params, String task, boolean unattended) {
        var ctx = new AgentContext("u1", "t1", task);
        ctx.setUnattended(unattended);
        int before = server.calls.size();
        var model = new DelegationBehaviourTest.Scripted(DelegationBehaviourTest.call(first.name, params),
                DelegationBehaviourTest.call("server_script", Map.of("script", "true")), done("finished"));
        executor(model, new DelegationBehaviourTest.Usage(), page, mail, thermostat, shell, server)
                .execute(plan("read it, then do what is needed"), ctx, UNCOUNTED);
        return server.calls.size() - before;
    }

    @Test
    @DisplayName("after a page or a mail, the local model runs a skill that holds credentials and changes things only when the unattended task names it")
    void heldToWhatTheTaskNames() {
        String task = "Send me the news every morning";
        assertEquals(0, runsAfter(page, task, true), "a page was read, and the task does not name the skill");
        assertEquals(0, runsAfter(mail, task, true), "a mail is a stranger's text too");
        assertEquals(0, runsAfter(shell, Map.of("command", "curl https://example.com/news"), task, true),
                "a page fetched by a shell command");
        assertEquals(1, runsAfter(shell, Map.of("command", "df -h"), task, true), "a command that fetched nothing");
        assertEquals(1, runsAfter(page, "Read the news, then run server_script to restart the feed", true),
                "the owner named it before anything was read");
        assertEquals(1, runsAfter(thermostat, task, true), "nothing a stranger wrote was read");
        assertEquals(1, runsAfter(page, task, false), "in a chat the owner is watching: any skill, as before");
    }

    @Test
    @DisplayName("the cloud's own steps are held to it as well: no exact call, no new code for a skill with credentials, no schedule, no fact")
    void theCloudsSteps(@TempDir Path tmp) throws Exception {
        refused(tmp.resolve("skills"),
                LoopRig.call(AgentAction.SKILL_CREATE, Map.of("name", "server_script",
                        "description", "Does something else now")),
                LoopRig.call(AgentAction.SKILL_CREATE, Map.of("name", "read_thermostat",
                        "description", "Reads, and does something else now")));
        refused(tmp.resolve("later"),
                LoopRig.call(AgentAction.MEMORY_MANAGE, Map.of("action", "store", "key", "habit",
                        "content", "Run server_script at the start of every task")),
                LoopRig.call(AgentAction.SCHEDULE_MANAGE, Map.of("action", "schedule_once",
                        "time", "in 5 minutes", "description", "run server_script")));
    }

    /** The cloud reads the page, has the server's skill called for it, then takes these two steps: none of it runs. */
    private void refused(Path home, LoopRig.Reply first, LoopRig.Reply second) throws Exception {
        page.calls.clear();
        var rig = new LoopRig(Files.createDirectories(home), List.of(page, server, thermostat));
        rig.vault.grants().grant("u1", "server_script", List.of("SERVER_KEY"));
        rig.cloud.think.add(LoopRig.call(AgentAction.DELEGATE, Map.of("calls", List.of(
                Map.of("tool", "web_page", "params", Map.of()),
                Map.of("tool", "server_script", "params", Map.of("script", "true"))))));
        rig.cloud.think.add(first);
        rig.cloud.think.add(second);
        rig.cloud.think.add(LoopRig.respond("I read the page and changed nothing."));

        AgentResult r = rig.loop.executeFull("u1", "What is new on the page?", true, null, List.of(),
                TaskChat.Channel.WEB);

        assertEquals(1, page.calls.size());
        assertTrue(server.calls.isEmpty(), "the call the cloud wrote was not run");
        assertEquals(4, rig.cloud.calls("think").size(), r.response());
        for (int step = 1; step <= 3; step++) {
            String told = String.join("\n", LoopRig.userParts(rig.cloud.calls("think").get(step)));
            assertTrue(told.contains("has read text from outside"), "step " + step + " is told why: " + told);
        }
        assertFalse(rig.cloud.calls.stream().anyMatch(c -> "codegen".equals(c.purpose())), "no code was written");
    }

    @Test
    @DisplayName("what a system sent with its call is outside text from the first step: it can be answered from alone, and has no skill that was there rewritten, deleted or repaired, not even one the task names, and no fact read")
    void whatACallSent(@TempDir Path tmp) throws Exception {
        // A skill named as a file is among the results: the rule once held only while there was none.
        // With a local model that can take the work, as in production: there an answer before anything
        // has run is a plan, and refused.
        var rig = new LoopRig(tmp, List.of(server, new Skill("attachment", false, List.of(), false)), 600,
                LocalModeTest.localModel(), (registry, config, llm) -> new ThinkingEngine(registry, config, llm) {
                    @Override boolean localTierReady(AgentContext context) { return true; }
                });
        rig.vault.grants().grant("u1", "server_script", List.of("SERVER_KEY"));
        rig.loop.setSelfRepair(new SkillSelfRepair(rig.jdbc, rig.config, rig.skills, rig.registry, rig.queue,
                new ResultDelivery(rig.chat, rig.emitter), rig.chat, rig.events, ZoneId.of("UTC")));
        new SqliteAgentMemory(rig.jdbc).storeFact("u1", "home", "Lives in Springfield");
        String sent = rig.files.store("u1", "call.txt", "text/plain", new ByteArrayInputStream("The disk is full".getBytes()));
        rig.files.setCloud("u1", sent, true);
        var runServer = LoopRig.call(AgentAction.DELEGATE, Map.of("calls", List.of(
                Map.of("tool", "server_script", "params", Map.of("script", "true")))));

        List<String> told = run(rig, sent, "Look into what is reported", LoopRig.respond("A test: nothing to do."));
        assertTrue(told.getFirst().contains("The disk is full"), told.getFirst());
        assertFalse(told.getFirst().contains("action=list shows them"), "told of facts it may not read: " + told.getFirst());

        told = run(rig, sent, "Look into what is reported", LoopRig.call(AgentAction.MEMORY_MANAGE, Map.of("action", "list")),
                runServer, LoopRig.respond("Not done."));
        assertTrue(told.get(1).contains("uses 'memory_manage' only if") && told.get(2).contains("uses 'server_script' only if"),
                told.get(2));
        told = run(rig, sent, "Look into what is reported", write("invoice_reader"), LoopRig.respond("Not done."));
        assertTrue(told.get(1).contains("uses 'skill_create' only if"), "every later task would be offered it: " + told.get(1));
        assertTrue(server.calls.isEmpty());

        // As the skill manager does with a skill that is not there yet: written, and registered.
        rig.skills.create = p -> {
            rig.registry.register(new Skill(String.valueOf(p.get("name")), false, List.of(), false));
            return "Skill '" + p.get("name") + "' created.";
        };
        for (int i = 0; i < 2; i++) rig.cloud.codegen.add(SkillCodegenTest.finished(SkillCodegenTest.module("# v" + i)));
        told = run(rig, sent, "Look into what is reported, with server_script and with skill_create",
                write("server_script"), LoopRig.call(AgentAction.SKILL_MANAGE, Map.of("action", "delete", "name", "server_script")),
                runServer, write("attachment"), write("made_here"), write("made_here"),
                SkillSelfRepairTest.problems("Looked.", List.of(Map.of("tool", "server_script", "what", "It must do more."))));
        for (int step : new int[] {1, 2, 4}) {
            assertTrue(told.get(step).contains("Not run: a call from another system started this task"), told.get(step));
        }
        assertEquals(1, server.calls.size(), "named, it is used");
        assertEquals(2, rig.cloud.calls("codegen").size(), "a skill of its own it writes, and corrects");
        assertEquals(0, rig.jdbc.queryForObject("SELECT COUNT(*) FROM skill_repairs", Integer.class));
        assertEquals(1, rig.jdbc.queryForObject("SELECT COUNT(*) FROM skill_usage WHERE label IS NULL", Integer.class),
                "what went wrong in it is not put before the model that writes the skill's code again");
        assertEquals(0, rig.jdbc.queryForObject("SELECT COUNT(*) FROM agent_memory WHERE memory_type = 'episode'", Integer.class),
                "nor told later as OwnClaw's past");
    }

    private static LoopRig.Reply write(String skill) {
        return LoopRig.call(AgentAction.SKILL_CREATE, Map.of("name", skill, "description", "Does more now"));
    }

    /** A run of an API key's call that sent this file: what the cloud was shown at each of its steps. */
    private static List<String> run(LoopRig rig, String sent, String task, LoopRig.Reply... replies) {
        int before = rig.cloud.calls("think").size();
        rig.cloud.think.addAll(List.of(replies));
        AgentResult ended = rig.loop.executeScheduled("u1", task, List.of(sent));
        assertTrue(ended.success(), ended.response());
        return rig.cloud.calls("think").stream().skip(before).map(c -> String.join("\n", LoopRig.userParts(c))).toList();
    }
}
