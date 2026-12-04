package com.ownclaw.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The two guards that stand between forced delegation and a bad morning.
 * <p>
 * Once unattended work must go through the local model, every gate on the cloud path stops
 * applying to the work that actually runs. {@code AgentLoop} handles {@code delegate} and
 * continues before {@code CriticAgent} is consulted, and {@link LocalExecutor} calls
 * {@code tool.execute} straight off the registry. Two of those gates matter enough to rebuild
 * here, where nothing counts a delegation's turns:
 * <ul>
 *   <li>The critic blocks an identical action after three tries. Without it, a local model that
 *       is unsure whether {@code smtp_send_email} worked sends the owner ten copies.</li>
 *   <li>Success was "the result string does not start with ERROR", so a model that fetched
 *       nothing and wrote a confident summary produced a delivered scheduled run.</li>
 * </ul>
 */
class DelegationSafetyTest {

    private static Artifact step(String tool, Map<String, Object> params, String output) {
        return new Artifact(tool, params, output, true);
    }

    /** Resolve and require success: the substituted arguments. */
    private static Map<String, Object> sub(Map<String, Object> written, List<Artifact> done) {
        var r = References.resolve(written, done);
        assertTrue(r.ok(), "refused: " + r.reason());
        return r.params();
    }

    /** The parameter the resolver refused, or null when the call may run. */
    private static String refusedParam(Map<String, Object> written, List<Artifact> done) {
        return References.resolve(written, done).refused();
    }

    /** A PUBLIC artifact with a task-wide handle — the shape the store produces. */
    private static Artifact numbered(int n, String tool, String output) {
        return new Artifact(n, tool, Map.of(), Map.of(), output, true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
    }

    private static Artifact privateStep(int n, String tool, String output, boolean ok) {
        return new Artifact(n, tool, Map.of(), Map.of(), output, ok,
                com.ownclaw.privacy.Label.PRIVATE, List.of("credentials: SMTP_PASS"));
    }

    // ── a change is never made twice in one task ──

    /** A tool that declares side effects, which is all the guard asks of it. */
    /** The argument the copy rule refuses, or null. */
    private static String refused(LocalExecutor.Retyped r) {
        return r == null ? null : r.param();
    }

    private static com.ownclaw.agent.tools.Tool sideEffecting(String name) {
        return new com.ownclaw.agent.tools.Tool() {
            public String name() { return name; }
            public String description() { return name; }
            public Map<String, com.ownclaw.agent.tools.ToolParam> inputSchema() { return Map.of(); }
            public boolean hasSideEffects() { return true; }
            public com.ownclaw.agent.tools.ToolResult execute(Map<String, Object> p,
                    com.ownclaw.agent.tools.ToolExecutionContext c) { return null; }
        };
    }

    @Test
    @DisplayName("an identical earlier success is found, whenever it happened")
    void identicalCallIsFound() {
        var sent = step("smtp_send_email", Map.of("to", "petr@example.com", "subject", "Digest"),
                "Sent, message id 42");
        var done = List.of(sent, step("daily_news_digest", Map.of(), "...headlines..."));
        assertSame(sent, LocalExecutor.priorSideEffect(sideEffecting("smtp_send_email"),
                        Map.of("to", "petr@example.com", "subject", "Digest"), done, true),
                "not only the immediately preceding call: re-sending the same email with one "
                        + "unrelated call in between is still sending it twice");
    }

    @Test
    @DisplayName("different arguments are a different call")
    void differentArgumentsAreNotARepeat() {
        var done = List.of(step("smtp_send_email", Map.of("to", "a@example.com"), "ok"));
        assertNull(LocalExecutor.priorSideEffect(sideEffecting("smtp_send_email"),
                        Map.of("to", "b@example.com"), done, true),
                "two recipients is two emails, which is the goal, not a mistake");
    }

    @Test
    @DisplayName("no arguments and null arguments are the same call")
    void nullParamsMatchEmptyParams() {
        var done = List.of(step("publish_report", Map.of(), "published"));
        assertNotNull(LocalExecutor.priorSideEffect(sideEffecting("publish_report"), null, done, true),
                "a model that omits an empty argument object has not made a different call");
    }

    @Test
    @DisplayName("a call that never happened is not suppressed, and neither is a read")
    void freshCallIsAllowed() {
        assertNull(LocalExecutor.priorSideEffect(sideEffecting("smtp_send_email"),
                Map.of("to", "a@example.com"), List.of(), true));
        var read = new com.ownclaw.agent.tools.Tool() {
            public String name() { return "web_fetch"; }
            public String description() { return "read"; }
            public Map<String, com.ownclaw.agent.tools.ToolParam> inputSchema() { return Map.of(); }
            public com.ownclaw.agent.tools.ToolResult execute(Map<String, Object> p,
                    com.ownclaw.agent.tools.ToolExecutionContext c) { return null; }
        };
        assertNull(LocalExecutor.priorSideEffect(read, Map.of(),
                List.of(step("web_fetch", Map.of(), "page")), true), "a second read costs only time");
    }

    @Test
    @DisplayName("a send reported as ok:false did not happen, and may be retried")
    void anOkFalseEnvelopeIsNotASuccess() {
        // The production smtp_send_email reports every SMTP error as success with "ok": false
        // inside. Trusting the success flag told the model the send had happened and refused
        // the retry that would have delivered it: no email, and the run recorded complete.
        var failedSend = step("smtp_send_email", Map.of("to", "petr@example.com"),
                "{\"ok\": false, \"error\": \"SMTP connection error: timed out\"}");
        assertFalse(failedSend.succeeded());
        assertNull(LocalExecutor.priorSideEffect(sideEffecting("smtp_send_email"),
                Map.of("to", "petr@example.com"), List.of(failedSend), true));
    }

    // ── a claim of completion needs evidence ──

    @Test
    @DisplayName("finishing without running anything is not a success")
    void zeroStepsIsNotSuccess() {
        var outcome = LocalExecutor.completed("I have fetched today's headlines and emailed the digest.", "send the digest", List.of(), List.of(), null);

        assertFalse(outcome.ok(),
                "the summary reads like a delivered job; nothing ran. With the registry "
                        + "withheld the cloud cannot check this, so it has to fail here");
        assertEquals(0, outcome.stepCount());
        assertTrue(outcome.text().contains("No tool was executed"),
                "and the reason has to be visible in what the cloud reads back");
    }

    @Test
    @DisplayName("a real delegation carries its ledger with the claim")
    void successCarriesEvidence() {
        var outcome = LocalExecutor.completed("Digest sent.", "send it", List.of(), List.of(
                step("daily_news_digest", Map.of(), "...headlines..."),
                step("smtp_send_email", Map.of("to", "petr@example.com"), "Sent")), null);

        assertTrue(outcome.ok());
        assertEquals(2, outcome.stepCount());
        assertEquals(List.of("daily_news_digest", "smtp_send_email"), outcome.toolsRun(),
                "these names are what skills_used and skill curation record; without them a "
                        + "skill used every morning looks untouched to maintenance");
        assertTrue(outcome.text().startsWith("Digest sent."));
        assertTrue(outcome.text().contains("daily_news_digest ok"),
                "the claim and the evidence travel together, or a false success is not even "
                        + "auditable afterwards");
    }

    // ── passing a result on without retyping it ──

    @Test
    @DisplayName("a parameter that is exactly {{1}} becomes step 1's output")
    void referenceIsSubstituted() {
        var done = List.of(step("daily_news_digest", Map.of(), "DIGEST 2026-09-22\nline two"));
        var out = sub(
                Map.of("to", "petr@example.com", "body", "{{1}}"), done);

        assertEquals("DIGEST 2026-09-22\nline two", out.get("body"),
                "the text the owner reads must never pass through the model as output tokens");
        assertEquals("petr@example.com", out.get("to"), "other parameters are untouched");
    }

    @Test
    @DisplayName("{{1.field}} takes one field out of a JSON result")
    void fieldReferenceIsResolved() {
        // Exactly what daily_news_digest returns, and exactly what smtp_send_email needs out
        // of it: the text, not the envelope around the text.
        var done = List.of(step("daily_news_digest", Map.of(),
                "{\"ok\":true,\"date\":\"2026-09-22\",\"body_text\":\"Digest line one\\nline two\"}"));

        var out = sub(Map.of("body", "{{1.body_text}}"), done);
        assertEquals("Digest line one\nline two", out.get("body"),
                "whole-output substitution would email the owner raw JSON, and retyping is the "
                        + "failure everything here exists to prevent");

        assertEquals("2026-09-22",
                sub(Map.of("subject", "{{1.date}}"), done).get("subject"));
    }

    @Test
    @DisplayName("{{1}} still gives the whole output when no field is named")
    void wholeOutputStillWorks() {
        String json = "{\"ok\":true,\"body_text\":\"text\"}";
        var done = List.of(step("x", Map.of(), json));
        assertEquals(json, sub(Map.of("c", "{{1}}"), done).get("c"));
    }

    @Test
    @DisplayName("a non-string field is serialised rather than dropped")
    void nonStringFieldsSurvive() {
        var done = List.of(step("x", Map.of(), "{\"count\":7,\"items\":[1,2]}"));
        assertEquals("7", sub(Map.of("n", "{{1.count}}"), done).get("n"));
        assertEquals("[1,2]",
                sub(Map.of("n", "{{1.items}}"), done).get("n"));
    }

    @Test
    @DisplayName("an unresolvable field is refused, not sent as text and not silently emptied")
    void missingFieldIsRefused() {
        // It used to be left as the literal "$1.body_text" on the theory that a visible token
        // is better than an empty email. It is -- and a refusal is better than both: the literal
        // went out as the body, the tool reported success, and the run was recorded green.
        var done = List.of(step("x", Map.of(), "{\"ok\":true}"));
        assertEquals("b", refusedParam(Map.of("b", "{{1.body_text}}"), done));
        var plain = List.of(step("x", Map.of(), "not json at all"));
        assertEquals("b", refusedParam(Map.of("b", "{{1.body_text}}"), plain));
        assertEquals("b", refusedParam(Map.of("b", "{{1.}}"), done), "an empty field");
    }

    @Test
    @DisplayName("text is text: shell, code and templates are never touched or refused")
    void onlyWholeValuesAreReferences() {
        var done = List.of(step("x", Map.of(), "OUTPUT"));
        for (String text : List.of("for f in *; do echo \"$1\"; done", "Here is the menu: {{1}}",
                "rf\"\\d{{4}}-\\d{{2}}\"", "\\frac{{1}}{{2}}", "int a[2][2] = {{1,2},{3,4}};",
                "Hello {{1}}, your order {{2}} ships today", "{{ 0 if is_state('x','on') else 1 }}")) {
            assertEquals(text, sub(Map.of("command", text), done).get("command"), text);
        }
        // Known limit, chosen over refusing all of the above: a reference inside a sentence goes
        // out as written. It is visible in what arrives, which the refusals were not.
    }

    @Test
    @DisplayName("a reference to a step that has not run is refused")
    void outOfRangeReferenceIsRefused() {
        var done = List.of(step("x", Map.of(), "OUTPUT"));
        assertEquals("body", refusedParam(Map.of("body", "{{7}}"), done),
                "silently substituting the wrong step would be worse, and sending the literal is "
                        + "what used to happen");
        assertEquals("body", refusedParam(Map.of("body", "{{1}}"), List.of()),
                "and on the first step there is nothing to reference yet");
    }

    @Test
    @DisplayName("dollar signs are money again; a malformed {{…}} is refused")
    void malformedReferences() {
        var done = List.of(step("x", Map.of(), "OUTPUT"));
        for (String money : List.of("$0", "$abc", "$", "$50", "$5.50", "$1")) {
            assertEquals(money, sub(Map.of("b", money), done).get("b"), money);
        }
        assertEquals("b", refusedParam(Map.of("b", "{{0}}"), done), "handles start at 1");
    }

    // ── a result is passed on by reference, not typed out again ──

    /** A digest whose every 32-character run is its own: distinct headlines, distinct numbers. */
    static String digest() {
        var sb = new StringBuilder("📰 Digest — 2026-09-22\n");
        String[] topics = {"tram line", "council budget", "river level", "rail strike",
                "museum reopening", "bridge repair", "school funding", "heat record"};
        for (int i = 1; i <= 40; i++) {
            sb.append(i).append(". Prague ").append(topics[i % topics.length]).append(": item ")
              .append(1000 + i * 37).append(" reported at ").append(String.format("%02d:%02d", i % 24, i % 60))
              .append('\n');
        }
        return sb.toString();
    }

    /** Text the model wrote itself: nothing in it is a run of {@link #digest()}. */
    static String composed(int length) {
        var sb = new StringBuilder("Dobré ráno, Petře!\n");
        String[] words = {"weather", "stays", "mild", "in", "Brno", "while", "the", "orchard",
                "harvest", "begins", "early", "this", "autumn", "with", "plums", "and", "pears"};
        for (int i = 0; sb.length() < length; i++) {
            sb.append(words[i % words.length]).append(i % 7 == 0 ? ".\n" : " ");
        }
        return sb.toString();
    }

    @Test
    @DisplayName("a partial or altered copy of an earlier result is refused on a tool that changes something")
    void aRetypedResultIsRefused() {
        String digest = digest();
        var done = List.of(step("daily_news_digest", Map.of(), digest));
        var smtp = sideEffecting("smtp_send_email");

        String half = digest.substring(0, digest.length() / 2);
        assertEquals("body", refused(LocalExecutor.retyped(smtp,
                        Map.of("to", "petr@example.com", "body", half), done, List.of())),
                "a copy that stops halfway is the morning email with its end missing");
        assertEquals("body", refused(LocalExecutor.retyped(smtp,
                        Map.of("body", digest.replace("2026-09-22", "2025-07-10")), done, List.of())),
                "one wrong date in an otherwise perfect copy is still a copy typed out by hand");
        assertEquals("body", refused(LocalExecutor.retyped(smtp,
                        Map.of("body", composed(400) + "\n" + half), done, List.of())),
                "and so is one wrapped in a greeting");
    }

    @Test
    @DisplayName("an exact copy, a reference, and composed text of any length are not refused")
    void copiesReferencesAndCompositionPass() {
        String digest = digest();
        var done = List.of(step("daily_news_digest", Map.of(), digest));
        var smtp = sideEffecting("smtp_send_email");

        assertNull(LocalExecutor.retyped(smtp, Map.of("body", digest), done, List.of()),
                "byte-identical: it paid for the output tokens, but nothing was invented");
        assertNull(LocalExecutor.retyped(smtp, Map.of("body", "{{1}}"), done, List.of()));
        assertNull(LocalExecutor.retyped(smtp, Map.of("body", composed(5_000)), done, List.of()),
                "the local model may write: there is no length at which composing becomes copying");
        assertNull(LocalExecutor.retyped(smtp,
                        Map.of("body", "Headline «" + digest.substring(30, 61) + "»"), done, List.of()),
                "31 characters of it is a quote, not a copy: shorter than the canary's window");
    }

    @Test
    @DisplayName("a short result quoted in composed text is not a copy: it is shorter than a window")
    void aShortResultMayBeQuoted() {
        var done = List.of(step("net_scan", Map.of(), "3 hosts up at 192.0.2.10"));
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                        Map.of("body", "Good morning. The scan found 3 hosts up at 192.0.2.10 today."), done, List.of()),
                "a 24-character result is a fact to mention, not a text to forward");
    }

    @Test
    @DisplayName("an exact copy of any earlier result passes, not only of the latest")
    void anExactCopyOfAnyResultPasses() {
        String digest = digest();
        var done = List.of(step("daily_news_digest", Map.of(), digest),
                step("weather", Map.of(), "Brno: 14 °C, light rain until noon, then clearing"));
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", digest), done, List.of()),
                "byte for byte the first result: nothing was retyped wrong");
    }

    @Test
    @DisplayName("text the model wrote itself, or was given in the plan, is not a copy of the result echoing it")
    void theModelsOwnWordsAreNotACopy() {
        var smtp = sideEffecting("smtp_send_email");
        // The send echoes the body it was given; the same body to a second recipient is not a
        // copy of the echo.
        String body = composed(600);
        var sent = List.of(new Artifact(1, "smtp_send_email", Map.of("to", "petr@example.com", "body", body),
                Map.of(), "Sent to petr@example.com:\n" + body, true, com.ownclaw.privacy.Label.PUBLIC, List.of()));
        assertNull(LocalExecutor.retyped(smtp, Map.of("to", "jana@example.com", "body", body), sent, List.of()));

        // Text the plan handed it, which a result then echoed: the model had it from the plan.
        var echoed = List.of(step("smtp_send_email", Map.of(), "Sent:\n" + body));
        String most = body.substring(0, 500);
        assertNull(LocalExecutor.retyped(smtp, Map.of("body", most), echoed,
                LocalExecutor.planText(new DelegationPlan("Send this: " + body, List.of(), List.of()))));
        assertEquals("body", refused(LocalExecutor.retyped(smtp, Map.of("body", most), echoed, List.of())),
                "from nowhere but the echo, most of it typed out again is a copy");
    }

    @Test
    @DisplayName("a path picked out of a listing is a quote: a short result is a value to use, not a text to pass on")
    void aShortResultIsAValue() {
        // The rule used to refuse this: one run of 32 characters of any result was a copy.
        String forwarded = "/tmp/ownclaw_forward_45243a4.txt";
        var listed = List.of(step("list_dir", Map.of("dir", "/tmp"), "files:\n" + forwarded + "\n/tmp/other.txt"));
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("attachment", forwarded),
                listed, List.of()));
    }

    /** A Home Assistant templates.yaml the model has read: thirty sensors, each its own lines. */
    static String config() {
        var sb = new StringBuilder("### power sensors\n");
        for (int i = 1; i <= 30; i++) {
            sb.append("- sensor:\n    - name: \"inverter output ").append(i).append(" in kW\"\n")
              .append("      unique_id: inverter_output_kw_").append(i).append('\n')
              .append("      state: \"{{ states('sensor.inverter_").append(i).append("') | float / 1000 }}\"\n");
        }
        return sb.toString();
    }

    @Test
    @DisplayName("an edit quotes what it changes: a replacement, a script naming a path, an API body with an entity id")
    void anEditIsNotACopy() throws Exception {
        // Four delegations of 8 to 10 November 2026 ended on three such refusals in a row, the
        // battery's "stop the charging" among them.
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        String config = config();
        var read = List.of(step("ha_config_file", Map.of("action", "read"), config));
        String find = "      unique_id: inverter_output_kw_7\n      state: \"{{ states('sensor.inverter_7') | float / 1000 }}\"";
        String replace = find.replace("/ 1000 }}", "/ 1000 | round(2) }}");
        assertNull(LocalExecutor.retyped(sideEffecting("ha_config_file"), Map.of("replacements",
                json.writeValueAsString(List.of(Map.of("find", find, "replace", replace)))), read, List.of()),
                "the text to find and the text to put there");
        assertNull(LocalExecutor.retyped(sideEffecting("ha_config_file"), Map.of("find", find, "replace", replace),
                read, List.of()), "and the same as arguments of their own");
        assertNull(LocalExecutor.retyped(sideEffecting("fileserver_ssh_run"), Map.of("script",
                "cp /homeassistant/templates.yaml /homeassistant/templates.yaml.bak\n"
                        + "grep -n \"states('sensor.inverter_7') | float / 1000\" /homeassistant/templates.yaml"),
                read, List.of()), "a script naming what it read");
        assertNull(LocalExecutor.retyped(sideEffecting("ha_api"), Map.of("body",
                "{\"entity_id\": \"sensor.inverter_7\", \"unique_id\": \"inverter_output_kw_7\", \"value\": 15}"),
                read, List.of()), "an API body holding an entity id");
    }

    @Test
    @DisplayName("a whole configuration typed out again with one line broken is refused; exactly, with an addition, it passes")
    void aRewrittenConfigurationIsJudgedByWhatItLost() {
        String config = config();
        var read = List.of(step("ha_config_file", Map.of("action", "read"), config));
        var write = sideEffecting("ha_config_file");
        // The break the 2026-10-08 replays found in five copies of seven: a space lost before a bracket.
        String broken = config.replace("states('sensor.inverter_12') | float", "states('sensor.inverter_12')| float");
        assertNotEquals(config, broken);
        String added = "\n- sensor:\n    - name: EV Charge Rank\n      unique_id: ownclaw_ev_charge_rank\n";
        assertEquals("content", refused(LocalExecutor.retyped(write,
                Map.of("path", "/homeassistant/templates.yaml", "content", broken + added), read, List.of())));
        assertNull(LocalExecutor.retyped(write,
                Map.of("path", "/homeassistant/templates.yaml", "content", config + added), read, List.of()),
                "the whole file exactly, with a block after it: nothing of it went missing");
    }

    /** A text of exactly {@code n} characters that normalisation leaves alone, every run of it its own. */
    static String plain(int n) {
        var sb = new StringBuilder();
        for (int i = 1000; sb.length() < n; i++) sb.append("item ").append(i).append(" reported at ").append(i % 97).append("; ");
        return sb.substring(0, n);
    }

    @Test
    @DisplayName("a text is 200 characters or more: a lossy copy of 199 passes, of 200 is refused")
    void theTextLengthEdge() {
        var send = sideEffecting("smtp_send_email");
        for (int n : new int[]{199, 200}) {
            String text = plain(n);
            String lossy = text.substring(0, 100) + text.substring(101);
            var r = LocalExecutor.retyped(send, Map.of("body", lossy), List.of(step("fetch", Map.of(), text)), List.of());
            assertEquals(n >= LocalExecutor.TEXT_LENGTH ? "body" : null, refused(r), n + " characters");
        }
    }

    @Test
    @DisplayName("a copy covering 40% of a text is it passed on; 39% is a quote")
    void theCoverageEdge() {
        String text = plain(2_000);
        var done = List.of(step("fetch", Map.of(), text));
        var send = sideEffecting("smtp_send_email");
        assertEquals("body", refused(LocalExecutor.retyped(send, Map.of("body", text.substring(0, 800)), done, List.of())));
        assertNull(LocalExecutor.retyped(send, Map.of("body", text.substring(0, 780)), done, List.of()));
    }

    @Test
    @DisplayName("half the stretch a copy spans is copied: refused; a hair under, passed")
    void theShareEdge() {
        String text = plain(2_000);
        var done = List.of(step("fetch", Map.of(), text));
        var send = sideEffecting("smtp_send_email");
        // Two copied pieces of 500 with words of the model's own between them: 1,000 of the
        // 2,000 characters from the first copied run to the last.
        String atHalf = text.substring(0, 500) + "z".repeat(1_000) + text.substring(1_000, 1_500);
        String underHalf = text.substring(0, 500) + "z".repeat(1_002) + text.substring(1_000, 1_500);
        assertEquals("body", refused(LocalExecutor.retyped(send, Map.of("body", atHalf), done, List.of())));
        assertNull(LocalExecutor.retyped(send, Map.of("body", underHalf), done, List.of()));
    }

    @Test
    @DisplayName("words around a lossy copy do not dilute it: a long introduction, then the digest with lines lost")
    void wordsAroundACopyDoNotHideIt() {
        String digest = digest();
        var done = List.of(step("daily_news_digest", Map.of(), digest));
        assertEquals("body", refused(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                Map.of("body", composed(2_000) + "\n" + everySixthLineLost(digest)), done, List.of())));
    }

    static String everySixthLineLost(String text) {
        var sb = new StringBuilder();
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) if (i % 6 != 5) sb.append(lines[i]).append('\n');
        return sb.toString();
    }

    @Test
    @DisplayName("a copy whole but for its indentation, its line breaks or its case is no exact copy; CRLF and trailing blanks are")
    void wholeMeansAsWritten() {
        String config = config();
        var done = List.of(step("ha_config_file", Map.of("action", "read"), config));
        var write = sideEffecting("ha_config_file");
        String added = "\n- sensor:\n    - name: EV Charge Rank\n";
        String dedented = config.replace("      unique_id: inverter_output_kw_12\n", "  unique_id: inverter_output_kw_12\n");
        String joined = config.replace("inverter_output_kw_12\n      state:", "inverter_output_kw_12 state:");
        String upper = config.replace("sensor.inverter_7'", "SENSOR.INVERTER_7'");
        for (String broken : List.of(dedented, joined, upper)) {
            assertNotEquals(config, broken);
            assertEquals("content", refused(LocalExecutor.retyped(write, Map.of("content", broken + added), done, List.of())));
        }
        String crlf = config.replace("\n", "\r\n");
        String trailing = config.replace("\n", "  \n");
        for (String same : List.of(crlf, trailing)) {
            assertNull(LocalExecutor.retyped(write, Map.of("content", same + added), done, List.of()),
                    "nothing a reader of it depends on changed");
        }
    }

    @Test
    @DisplayName("a JSON result's long strings are texts of their own: a lossy copy of body_text is refused and named, an exact one passes")
    void aFieldIsATextOfItsOwn() throws Exception {
        String digest = digest();
        var envelope = new java.util.LinkedHashMap<String, Object>();
        envelope.put("ok", true);
        envelope.put("subject", "Daily News Digest");
        envelope.put("body_text", digest);
        envelope.put("body_html", "<html><body><p>" + digest.replace("\n", "</p><p>") + "</p></body></html>");
        String result = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(envelope);
        var done = List.of(step("daily_news_digest", Map.of(), result));
        var send = sideEffecting("smtp_send_email");
        var r = LocalExecutor.retyped(send, Map.of("body", everySixthLineLost(digest)), done, List.of());
        assertEquals("body", refused(r));
        assertEquals("body_text", r.field());
        assertNull(LocalExecutor.retyped(send, Map.of("body", digest), done, List.of()),
                "the field exactly: nothing lost, though the envelope around it was never typed");
        assertEquals("body", refused(LocalExecutor.retyped(send, Map.of("body", digest.substring(0, digest.length() / 2)),
                done, List.of())), "half of it");
    }

    @Test
    @DisplayName("an earlier argument that held a text whole excuses none of it: the next lossy copy is still refused")
    void aWholeCopyLaundersNothing() {
        String digest = digest();
        var done = List.of(step("daily_news_digest", Map.of(), digest),
                step("smtp_send_email", Map.of("to", "petr@example.com", "body", "Hi Petr,\n\n" + digest), "Sent"));
        assertEquals("body", refused(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                Map.of("to", "jana@example.com", "body", digest.substring(0, digest.length() / 2)), done, List.of())));
    }

    @Test
    @DisplayName("a log of repeated lines with one lost is a lossy copy: the copy is followed along the text")
    void aRepetitiveTextWithALineLost() {
        String line = "2026-11-10 12:00:00 sensor.battery_state_of_charge unavailable\n";
        String log = line.repeat(12);
        var done = List.of(step("journal", Map.of(), log));
        assertEquals("body", refused(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                Map.of("body", line.repeat(11)), done, List.of())));
        // Longer than the log, the argument is the side read through: each repeated line is placed
        // where the copy goes on, not all at the first line -- which would cover one line in twelve.
        assertEquals("body", refused(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                Map.of("body", line.repeat(11) + composed(1_000)), done, List.of())));
    }

    @Test
    @DisplayName("a large result costs no table of its windows: a 5 MB result and a short script are judged at once")
    void aLargeResultIsCheap() {
        String big = plain(5_000_000);
        var done = List.of(step("journal", Map.of(), big));
        long start = System.nanoTime();
        assertNull(LocalExecutor.retyped(sideEffecting("fileserver_ssh_run"),
                Map.of("script", "grep -n '" + big.substring(1_000, 1_060) + "' /var/log/syslog"), done, List.of()));
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "well under five seconds");
    }

    @Test
    @DisplayName("what the cloud wrote into its calls is the model's to repeat, as the rest of the plan is")
    void theCallsTextIsGiven() {
        String body = composed(600);
        var echoed = List.of(step("smtp_send_email", Map.of(), "Sent:\n" + body));
        var plan = new DelegationPlan("", List.of(), List.of(), List.of(), Map.of(),
                List.of(new DelegationPlan.Call("smtp_send_email", Map.of("body", body), false)));
        String most = body.substring(0, 500);
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", most), echoed,
                LocalExecutor.planText(plan)));
        assertEquals("body", refused(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", most),
                echoed, List.of())));
    }

    /** Block {@code i} of {@link #config()}: one sensor, the shape every block of it shares. */
    static String block(int i) {
        return "- sensor:\n    - name: \"inverter output " + i + " in kW\"\n"
                + "      unique_id: inverter_output_kw_" + i + "\n"
                + "      state: \"{{ states('sensor.inverter_" + i + "') | float / 1000 }}\"\n";
    }

    @Test
    @DisplayName("an edit of a repetitive file is not a copy of it: a new block, a whole block replaced, a block quoted in prose")
    void aRepetitiveFileCanBeEdited() {
        // Round 2 of the 2026-11-11 review: with the argument the shorter side, every run the
        // file repeats covered every place it occurs, and a brand-new block "covered" 80% of it.
        String config = config();
        var done = List.of(step("ha_config_file", Map.of("action", "read"), config));
        var write = sideEffecting("ha_config_file");
        assertNull(LocalExecutor.retyped(write, Map.of("content", block(31)), done, List.of()), "a new block appended");
        assertNull(LocalExecutor.retyped(write, Map.of("content", block(31) + block(32)), done, List.of()), "two");
        assertNull(LocalExecutor.retyped(write, Map.of("find", block(7), "replace",
                block(7).replace("/ 1000 }}", "/ 1000 | round(2) }}")), done, List.of()), "a whole block replaced");
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body",
                composed(1_500) + "\n" + block(12)), done, List.of()), "a block quoted in an email");
        var journal = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            journal.append(String.format("2026-11-10 12:%02d:%02d homeassistant sensor.battery_state_of_charge unavailable%n",
                    i / 60 % 60, i % 60));
        }
        String lines = journal.toString().lines().skip(200).limit(3).reduce("", (a, b) -> a + b + "\n");
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", composed(1_500) + "\n" + lines),
                List.of(step("journal", Map.of(), journal.toString())), List.of()), "three lines of a long journal in an alert");
        // Mutation: drop the once-placed rule -> each of these is refused as a copy of the file.
    }

    @Test
    @DisplayName("a copy that loses a text's paragraph breaks is no exact copy; more blank lines between them are")
    void paragraphBreaksCount() {
        String text = "Dear Petr,\n\n" + plain(400) + "\n\n" + plain(300).toUpperCase() + "\n\nRegards";
        var done = List.of(step("mail_read", Map.of(), text));
        var send = sideEffecting("smtp_send_email");
        assertEquals("body", refused(LocalExecutor.retyped(send, Map.of("body", text.replace("\n\n", "\n")), done, List.of())));
        assertNull(LocalExecutor.retyped(send, Map.of("body", text.replace("\n\n", "\n\n\n")), done, List.of()));
        // A mail turned into text from HTML separates its paragraphs with lines of no-break spaces.
        String html = text.replace("\n\n", "\n\u00A0\n");
        assertNull(LocalExecutor.retyped(send, Map.of("body", text), List.of(step("mail_read", Map.of(), html)), List.of()),
                "typed with empty lines, it is still the whole mail");
        // No-break spaces inside lines too -- "45 Kč", "tel. 777 123 456" -- typed as spaces.
        String czech = "Dobrý den,\n\nfaktura na 45\u00A0Kč je v příloze, tel.\u00A0777\u00A0123\u00A0456.\n\n" + plain(300)
                + "\n\nS\u00A0pozdravem";
        assertNull(LocalExecutor.retyped(send, Map.of("body", czech.replace('\u00A0', ' ')),
                List.of(step("mail_read", Map.of(), czech)), List.of()));
    }

    @Test
    @DisplayName("a crafted run of combining marks normalises in linear time, for the canary and the copy rule alike")
    void combiningMarksAreCheap() {
        var marks = new StringBuilder("a");
        for (int i = 0; i < 400_000; i++) marks.append(i % 2 == 0 ? '́' : '̖');
        long start = System.nanoTime();
        com.ownclaw.privacy.PrivateIndex.normalise(marks.toString());
        LocalExecutor.light(marks.toString());
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "about 90 seconds each before");
        // Marks outside the first plane, two chars each, and a halfwidth voiced-sound mark that is
        // a letter modifier until NFKC makes it a combining mark: neither may slip the count.
        var astral = new StringBuilder("a");
        for (int i = 0; i < 100_000; i++) astral.appendCodePoint(i % 2 == 0 ? 0x1D185 : 0x1D17B);
        var halfwidth = new StringBuilder("a");
        for (int i = 0; i < 100_000; i++) halfwidth.append('\u0334').append('\uFF9E');
        start = System.nanoTime();
        com.ownclaw.privacy.PrivateIndex.normalise(astral.toString());
        LocalExecutor.light(astral.toString());
        com.ownclaw.privacy.PrivateIndex.normalise(halfwidth.toString());
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "16 and 22 seconds before");
        assertEquals(com.ownclaw.privacy.PrivateIndex.normalise("Příliš žluťoučký kůň"),
                com.ownclaw.privacy.PrivateIndex.normalise(java.text.Normalizer.normalize("Příliš žluťoučký kůň",
                        java.text.Normalizer.Form.NFD)), "ordinary text normalises as before");
    }

    @Test
    @DisplayName("a line of a hundred thousand blanks is read at once, not tried at every blank")
    void blanksInsideALineAreCheap() {
        String mail = plain(350) + " ".repeat(100_000) + "x\n" + plain(300);
        long start = System.nanoTime();
        LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", plain(350)),
                List.of(step("mail_read", Map.of(), mail)), List.of());
        assertTrue(System.nanoTime() - start < 3_000_000_000L, "48 seconds before");
    }

    @Test
    @DisplayName("a message quoting a few lines of a long result is the model's own text")
    void quotingAFewLinesIsComposing() {
        String digest = digest();
        String[] lines = digest.split("\n");
        String message = "Dobré ráno! Three items worth a look today:\n" + lines[3] + "\n" + lines[17] + "\n"
                + lines[29] + "\nThe rest is routine.";
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", message),
                List.of(step("daily_news_digest", Map.of(), digest)), List.of()));
    }

    @Test
    @DisplayName("an earlier argument that is a whole result typed out is that result, not the model's words")
    void aTypedOutResultExcusesNothing() {
        String digest = digest();
        var done = List.of(step("daily_news_digest", Map.of(), digest),
                step("smtp_send_email", Map.of("to", "petr@example.com", "body", digest), "Sent"));
        assertEquals("body", refused(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                        Map.of("to", "jana@example.com", "body", digest.substring(0, digest.length() / 2)),
                        done, List.of())),
                "half of it, after one whole copy, is still half of it");
    }

    @Test
    @DisplayName("only where a reference could be written instead: a change, a forwardable result")
    void retypingIsJudgedOnlyWhereAReferenceWorks() {
        String digest = digest();
        String half = digest.substring(0, digest.length() / 2);
        var read = new com.ownclaw.agent.tools.Tool() {
            public String name() { return "web_search"; }
            public String description() { return "read"; }
            public Map<String, com.ownclaw.agent.tools.ToolParam> inputSchema() { return Map.of(); }
            public com.ownclaw.agent.tools.ToolResult execute(Map<String, Object> p,
                    com.ownclaw.agent.tools.ToolExecutionContext c) { return null; }
        };
        assertNull(LocalExecutor.retyped(read, Map.of("q", half),
                List.of(step("daily_news_digest", Map.of(), digest)), List.of()), "a read changes nothing");
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"), Map.of("body", half),
                        List.of(new Artifact("daily_news_digest", Map.of(), digest, false)), List.of()),
                "a failed result cannot be referenced, so quoting it is the only way to pass it on");
        assertNull(LocalExecutor.retyped(sideEffecting("smtp_send_email"),
                        Map.of("recipients", List.of(half)), List.of(step("daily_news_digest", Map.of(), digest)), List.of()),
                "nor can a reference sit inside a list");
    }

    // ── finishing has to work in both protocols ──

    @Test
    @DisplayName("a text action naming the done tool is a finish, not a tool call")
    void textDoneIsAFinish() {
        // Exactly what a real delegation emitted, three times, before dying on max steps with
        // the work already complete: "Tool 'done' not found".
        var action = LocalExecutor.normalizeDone(new LocalExecutor.ExecutorAction(
                false, null, "done", Map.of("summary", "Digest written to the file.")));

        assertTrue(action.done(), "it said it was finished; nothing else was going to happen");
        assertEquals("Digest written to the file.", action.summary());
    }

    @Test
    @DisplayName("a summary under another name still finishes")
    void improvisedSummaryKeysAreAccepted() {
        assertEquals("all done", LocalExecutor.normalizeDone(new LocalExecutor.ExecutorAction(
                false, null, "done", Map.of("message", "all done"))).summary());
        assertEquals("all done", LocalExecutor.normalizeDone(new LocalExecutor.ExecutorAction(
                false, null, "done", Map.of("result", "all done"))).summary());
        assertTrue(LocalExecutor.normalizeDone(new LocalExecutor.ExecutorAction(
                        false, null, "done", Map.of())).done(),
                "an empty summary is still a finish — the ledger supplies the body");
    }

    @Test
    @DisplayName("a real tool call is left alone")
    void ordinaryActionsAreUntouched() {
        var call = new LocalExecutor.ExecutorAction(
                false, null, "smtp_send_email", Map.of("to", "petr@example.com"));
        assertSame(call, LocalExecutor.normalizeDone(call));
        assertNull(LocalExecutor.normalizeDone(null));
    }

    // ── a reference that resolves to nothing must not be sent ──

    @Test
    @DisplayName("an unresolved reference is caught before it reaches a tool")
    void unresolvedReferenceIsDetected() {
        // The symmetrical failure to the retyped excerpt, and it had no guard: the owner got an
        // email whose entire body was the seven characters "$1.body", sent and recorded green.
        var done = List.of(step("a", Map.of(), "{\"body_text\":\"x\"}"), step("b", Map.of(), "y"),
                step("c", Map.of(), "z"), step("d", Map.of(), "w"));
        assertEquals("body", refusedParam(Map.of("to", "petr@example.com", "body", "{{1.body}}"), done));
        assertEquals("body", refusedParam(Map.of("body", "{{2.body_text}}"), done));
        assertEquals("body", refusedParam(Map.of("body", "{{9}}"), done));
    }

    @Test
    @DisplayName("a resolved reference is not mistaken for an unresolved one")
    void resolvedReferencesAreClean() {
        var done = List.of(step("daily_news_digest", Map.of(),
                "{\"ok\":true,\"body_text\":\"the digest\"}"));
        assertNull(refusedParam(Map.of("body", "{{1.body_text}}"), done),
                "it resolved, so what is left is content, not a reference");
        assertNull(refusedParam(Map.of("body", "Costs $5 and $10"), done), "money is not a reference");
        assertNull(refusedParam(Map.of("command", "echo \"$1\" | wc -c"), done));
        assertNull(refusedParam(Map.of(), done));
        assertNull(refusedParam(null, done));
    }

    // ── a failed delegation must not invite the work to be done twice ──

    @Test
    @DisplayName("a failure that already sent the email says so first")
    void failureNamesWhatAlreadySucceeded() {
        var outcome = LocalExecutor.completed("Could not verify.", "send it", List.of(), List.of(
                step("daily_news_digest", Map.of(), "...digest..."),
                step("smtp_send_email", Map.of("to", "petr@example.com"), "Sent, id 42"),
                new Artifact("verify_delivery", Map.of(), "ERROR: no such tool",
                        false)), null);

        assertFalse(outcome.ok(), "a failed step still hands the registry back");
        assertTrue(outcome.text().startsWith("ALREADY DONE"),
                "the cloud is told to try a different approach on a failure, and the different "
                        + "approach is sending the owner a second digest — so what already "
                        + "happened has to be the first thing it reads, not a tick in a ledger "
                        + "that head-and-tail truncation can drop");
        assertTrue(outcome.text().contains("smtp_send_email"));
        assertFalse(outcome.text().contains("verify_delivery,"),
                "only what succeeded is listed as done");
    }

    @Test
    @DisplayName("a clean delegation is not prefixed with a warning about itself")
    void successHasNoAlreadyDoneHeader() {
        var outcome = LocalExecutor.completed("Digest sent.", "send it", List.of(), List.of(
                step("smtp_send_email", Map.of(), "Sent")), null);
        assertTrue(outcome.ok());
        assertTrue(outcome.text().startsWith("Digest sent."));
    }

    @Test
    @DisplayName("a failure with nothing successful carries no misleading header")
    void allFailedHasNoHeader() {
        var outcome = LocalExecutor.completed("Nothing worked.", "send it", List.of(), List.of(
                new Artifact("x", Map.of(), "ERROR: boom", false)), null);
        assertFalse(outcome.text().startsWith("ALREADY DONE"));
    }

    // ── what the cloud reads of a delegation: every public output whole ──

    @Test
    @DisplayName("a completed delegation carries each public output whole, and each failure")
    void delegationOutputsAreWhole() {
        String big = digest().repeat(20) + "THE LAST LINE OF THE DIGEST";
        String trace = "Traceback (most recent call last):\n" + "  File \"skill.py\", line 9\n".repeat(900)
                + "KeyError: 'menu'";
        var fetched = new Artifact(1, "daily_news_digest", Map.of(), Map.of(), big, true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var broken = new Artifact(2, "web_fetch_and_parse", Map.of(), Map.of(), trace, false,
                com.ownclaw.privacy.Label.PUBLIC, List.of());

        var outcome = LocalExecutor.completed("Fetched.", "fetch", List.of(), List.of(fetched, broken), null);

        assertTrue(big.length() > 20_000 && trace.length() > 20_000);
        assertTrue(outcome.text().contains(big),
                "the cloud judges the delegation on this; its end is evidence like its start");
        assertTrue(LocalExecutor.verbatimFailures(List.of(fetched, broken)).endsWith(trace),
                "a traceback over 20,000 characters used to lose its exception line");
        assertTrue(outcome.text().endsWith(LocalExecutor.verbatimFailures(List.of(fetched, broken))));
    }

    // ── what the cloud reads of a delegation that touched private data ──

    @Test
    @DisplayName("a private result is rendered as its descriptor; the local summary is withheld only when it was kept private")
    void privateResultsAreDescribedNotShown() {
        String digest = "📰 Digest — 2026-09-23\n" + "line ".repeat(200);
        var pub = new Artifact(1, "daily_news_digest", Map.of(), Map.of(), digest, true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var priv = privateStep(2, "smtp_send_email", "Sent, message id 42", true);

        var outcome = LocalExecutor.completed("Local prose about the mailbox", "send it", List.of(),
                List.of(pub, priv), null);

        assertTrue(outcome.ok());
        assertTrue(outcome.text().contains("📰 Digest — 2026-09-23"), "the public result, in full");
        assertTrue(outcome.text().contains("{{2}} smtp_send_email"), "the private one by its task handle");
        assertTrue(outcome.text().contains("PRIVATE"));
        assertFalse(outcome.text().contains("message id 42"), "and never by content");
        assertTrue(outcome.text().startsWith("Local prose about the mailbox"),
                "an answer that quotes none of what was read is the cloud's (recordAnswer decides)");
        assertTrue(outcome.text().contains("withheld"));
        assertTrue(outcome.text().contains("When you have a tool that takes one"),
                "and the cloud is told how to move it without reading it");

        // One that quotes it was kept as a private result, and the cloud is told only its handle.
        var kept = new Artifact(3, "local_answer", Map.of(), Map.of(), "Local prose about the mailbox", true,
                com.ownclaw.privacy.Label.PRIVATE, List.of("quotes {{2}}"), false);
        var withheld = LocalExecutor.completed("Local prose about the mailbox", "send it", List.of(),
                List.of(pub, priv), kept);
        assertFalse(withheld.text().contains("Local prose"), withheld.text());
        assertTrue(withheld.text().startsWith("(The local model's answer is {{3}}: private, 29 characters -- "
                + "it quotes {{2}}, which you are shown only as a description"), withheld.text());
    }

    @Test
    @DisplayName("an all-public delegation reads exactly as before, summary included")
    void allPublicIsUnchanged() {
        var outcome = LocalExecutor.completed("Digest sent.", "send it", List.of(), List.of(
                step("daily_news_digest", Map.of(), "the digest"),
                step("smtp_send_email", Map.of("to", "petr@example.com"), "Sent")), null);

        assertTrue(outcome.text().startsWith("Digest sent."));
        assertTrue(outcome.text().contains("the digest"));
        assertFalse(outcome.text().contains("withheld"));
    }

    @Test
    @DisplayName("a private failure keeps its traceback off the cloud; a public one keeps it verbatim")
    void privateFailureIsDescribed() {
        var priv = privateStep(1, "imap_fetch", "Traceback: petr@x SMTP AUTH failed", false);
        var pub = new Artifact(2, "web_fetch_and_parse", Map.of("url", "https://x"),
                Map.of("url", "https://x"), "Traceback: KeyError 'menu'", false,
                com.ownclaw.privacy.Label.PUBLIC, List.of());

        var outcome = LocalExecutor.completed("", "fetch", List.of(), List.of(priv, pub), null);

        assertFalse(outcome.text().contains("petr@x"));
        assertTrue(outcome.text().contains("{{1}}"));
        assertTrue(outcome.text().contains("✗"));
        assertTrue(outcome.text().contains("KeyError 'menu'"),
                "the public traceback is the self-repair loop's evidence and stays verbatim");
    }

    @Test
    @DisplayName("failed steps print the arguments as written, in the task's numbering")
    void failuresPrintWrittenParams() {
        // To the local model {{1}} was its first step; the cloud reads task handles everywhere
        // else in this text and may copy the arguments into a call of its own.
        var digest = new Artifact(5, "daily_news_digest", Map.of(), Map.of(),
                "{\"body_text\":\"THE WHOLE SUBSTITUTED DIGEST\"}", true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var send = new Artifact(6, "smtp_send_email", Map.of("body", "{{1.body_text}}"),
                Map.of("body", "THE WHOLE SUBSTITUTED DIGEST"), "ERROR: auth", false,
                com.ownclaw.privacy.Label.PUBLIC, List.of());

        String failures = LocalExecutor.verbatimFailures(List.of(digest, send));
        assertTrue(failures.contains("{{5.body_text}}"), failures);
        assertFalse(failures.contains("{{1.body_text}}"), "never the delegation's own numbering");
        assertFalse(failures.contains("THE WHOLE SUBSTITUTED DIGEST"),
                "and never the bytes the reference pulled in");
    }

    @Test
    @DisplayName("only the references that were filled in are renumbered; the rest of the text is shown as it ran")
    void onlyReferencesAreRenumbered() {
        var first = new Artifact(5, "digest", Map.of(), Map.of(), "{\"body_text\":\"x\"}", true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var written = Map.<String, Object>of("body", "{{1.body_text}}",
                "template", "Hello {{1}}, your order {{2}} ships today");
        var out = References.argsForTask(written, List.of(first));
        assertEquals("{{5.body_text}}", out.get("body"));
        assertEquals("Hello {{5}}, your order {{2}} ships today", out.get("template"),
                "{{1}} was filled in with result 1 (resolveInText), {{2}} -- no such result -- left as "
                        + "text: the failure evidence has to describe the call that actually ran");
        assertEquals("sent {{5}}, then {{?}}", References.proseForTask("sent {{1}}, then {{3}}", List.of(first)),
                "a handle the delegation has no result for cannot resolve task-wide to someone else's");
    }

    @Test
    @DisplayName("the ledger the cloud reads says FAILED for an ok:false step")
    void theLedgerUsesTheHonestVerdict() {
        var send = new Artifact(3, "smtp_send_email", Map.of(), Map.of(),
                "{\"ok\": false, \"error\": \"timed out\"}", true,
                com.ownclaw.privacy.Label.PRIVATE, List.of("personal source"));
        var outcome = LocalExecutor.completed("sent", "send", List.of(), List.of(send), null);
        assertTrue(outcome.text().contains("{{3}} smtp_send_email FAILED"), outcome.text());
        assertFalse(outcome.ok());
    }

    @Test
    @DisplayName("the local summary reaches the cloud in the task's numbering")
    void theSummaryIsRenumbered() {
        var digest = new Artifact(7, "daily_news_digest", Map.of(), Map.of(), "digest", true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var outcome = LocalExecutor.completed("Forwarded {{1}} to Petr.", "send it", List.of(), List.of(digest), null);
        assertTrue(outcome.text().startsWith("Forwarded {{7}} to Petr."), outcome.text());
    }

    @Test
    @DisplayName("the local tier keeps full access: a reference into a PRIVATE artifact still resolves")
    void privateStillResolvesLocally() {
        var priv = privateStep(1, "imap_fetch", "{\"body_text\":\"the mail\"}", true);
        assertEquals("the mail",
                sub(Map.of("body", "{{1.body_text}}"), List.of(priv)).get("body"),
                "private means withheld from the cloud, not from the machine it lives on");
    }

    @Test
    @DisplayName("a side effect that succeeded anywhere in the task is found — and only a success")
    void sideEffectsAreNeverRepeatedInATask() {
        // The within-delegation repeat shows the model what the earlier call returned. Across
        // delegations it must not: that is how a PRIVATE result from outside a delegation reached
        // the local model and then, paraphrased, the cloud. So the task-wide check only answers
        // "already done", and it is the same check the cloud path uses.
        var smtp = new com.ownclaw.agent.tools.Tool() {
            public String name() { return "smtp_send_email"; }
            public String description() { return "send"; }
            public Map<String, com.ownclaw.agent.tools.ToolParam> inputSchema() { return Map.of(); }
            public boolean hasSideEffects() { return true; }
            public com.ownclaw.agent.tools.ToolResult execute(Map<String, Object> p,
                    com.ownclaw.agent.tools.ToolExecutionContext c) { return null; }
        };
        var args = Map.<String, Object>of("to", "petr@example.com", "body", "menu");
        var sent = new Artifact(3, "smtp_send_email", args, args, "Sent", true,
                com.ownclaw.privacy.Label.PRIVATE, List.of());
        var failed = new Artifact(4, "smtp_send_email", args, args, "ERROR: 421", false,
                com.ownclaw.privacy.Label.PRIVATE, List.of());

        assertSame(sent, LocalExecutor.priorSideEffect(smtp, args, List.of(failed, sent), true));
        assertNull(LocalExecutor.priorSideEffect(smtp, args, List.of(failed), true),
                "a send that failed is exactly what a retry is for");
        assertNull(LocalExecutor.priorSideEffect(smtp,
                Map.of("to", "someone@example.net", "body", "menu"), List.of(sent), true),
                "different arguments are a different change");
    }

    @Test
    @DisplayName("a failed tool is named as failed in the ledger")
    void failuresAreVisibleInTheLedger() {
        var outcome = LocalExecutor.completed("Done.", "send it", List.of(), List.of(
                new Artifact("smtp_send_email", Map.of(), "ERROR: auth", false)), null);

        assertTrue(outcome.text().contains("smtp_send_email FAILED"),
                "a summary that says 'Done.' over a failed send is exactly what the ledger is "
                        + "there to contradict");
    }

    @Test
    @DisplayName("the results a plan's prose names are given to it, named in words; a name of no result is taken out; step parameters keep theirs")
    void thePlanIsGivenWhatItNames() {
        var page = new Artifact(1, "web_fetch", Map.of(), Map.of(), "the page", true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var menu = new Artifact(2, "daily_menu_fetcher", Map.of(), Map.of(), "the menu", true,
                com.ownclaw.privacy.Label.PUBLIC, List.of());
        var mail = new Artifact(3, "imap_fetch", Map.of(), Map.of(), "{\"body_text\":\"the mail\"}", true,
                com.ownclaw.privacy.Label.PRIVATE, List.of("personal source"));
        var plan = new DelegationPlan("Email {{3.body_text}} to Petr, not {{9}}",
                List.of(new DelegationPlan.Step("fetch the menu", "daily_menu_fetcher", Map.of()),
                        new DelegationPlan.Step("send {{3}}", "smtp_send_email",
                                Map.of("body", "{{1.body_text}}"))),
                List.of("{{1}} was read"));

        var given = LocalExecutor.given(plan, List.of(page, menu, mail));

        assertEquals("Email result 3.body_text to Petr, not (a result that does not exist)", given.plan().goal(),
                "left as {{3}}, the local model would read it as its own third result");
        assertEquals("send result 3", given.plan().steps().get(1).description());
        assertEquals(List.of("result 1 was read"), given.plan().checkpoints());
        assertEquals("{{1.body_text}}", given.plan().steps().get(1).params().get("body"),
                "in a plan, {{1}} means the plan's own step 1 -- exactly how the delegation numbers");
        assertEquals(List.of(mail, page), given.results(), "each once, in the order first named");
        assertEquals(1, given.missing());
    }

    @Test
    @DisplayName("a refusal carries no field names — the cloud reads it")
    void refusalsListNothing() {
        var priv = new Artifact(1, "contacts", Map.of(), Map.of(),
                "{\"jana.novakova.private@example.com\":\"x\"}", true,
                com.ownclaw.privacy.Label.PRIVATE, List.of("personal source"));
        var r = References.resolve(Map.of("body", "{{1.nope}}"), List.of(priv));
        assertFalse(r.ok());
        assertFalse(r.reason().contains("jana.novakova"),
                "a key can be data; on the cloud path this listed every one of them, uncut");
    }

    @Test
    @DisplayName("a field named by its position resolves; a shortened name never does")
    void aFieldResolvesByItsPosition() {
        // A name of 32 characters or more could be a window of private text, so the descriptor
        // offers such a field by its position. Its exact name resolves too; a guess never does.
        var done = List.of(step("render", Map.of(),
                "{\"ok\":true,\"rendered_html_for_email_body_with_css\":\"<p>Polévka</p>\"}"));
        assertEquals(Map.of("body", "<p>Polévka</p>"), sub(Map.of("body", "{{1.#2}}"), done));
        assertEquals(Map.of("body", "<p>Polévka</p>"),
                sub(Map.of("body", "{{1.rendered_html_for_email_body_with_css}}"), done));
        assertEquals("body", refusedParam(Map.of("body", "{{1.rendered_html_for_email…}}"), done),
                "matching by a visible beginning is gone: two keys sharing it made it a guess");
        assertEquals("body", refusedParam(Map.of("body", "{{1.#3}}"), done),
                "a position the result does not have");
    }

    @Test
    @DisplayName("prices are not references and references are not prices")
    void pricesAndReferencesCannotBeConfused() {
        var done = List.of(step("a", Map.of(), "{\"body_text\":\"x\"}"));
        for (String money : List.of("$50", "$5.50", "$1.99", "$1.234,56", "$5.00/kg", "$1.jpg",
                "$5.50 Polévka" + System.lineSeparator() + "Hlavní chod")) {
            assertNull(refusedParam(Map.of("amount", money), done), money);
        }
        assertEquals("body", refusedParam(Map.of("body", "{{1.rendered_html_for_ema…}}"), done),
                "a cut name with no match is refused, not sent");
    }

    @Test
    @DisplayName("a private step is described once in the consolidated result, not twice")
    void privateStepsAreNotDoublePrefixed() {
        var priv = new Artifact(1, "imap_unread_summarizer", Map.of(), Map.of(), "{\"ok\":true}",
                true, com.ownclaw.privacy.Label.PRIVATE, List.of("personal source"));
        String text = LocalExecutor.buildConsolidatedResult("fetch mail", List.of(priv));
        assertEquals(1, text.split("imap_unread_summarizer", -1).length - 1,
                "the descriptor already names the handle and the tool: " + text);
        assertTrue(text.contains("### {{1}} imap_unread_summarizer ✓ — PRIVATE"), text);
    }

    @Test
    @DisplayName("a failed PRIVATE step contributes neither its output nor its arguments")
    void privateFailuresWithholdTheirArgumentsToo() {
        var pub = new Artifact(1, "daily_news_digest", Map.of("topic", "rust"), Map.of(),
                "ERROR: feed timed out", false, com.ownclaw.privacy.Label.PUBLIC, List.of());
        var priv = new Artifact(2, "smtp_send_email",
                Map.of("to", "ucetni@firma.example.com", "body", "Faktura 2026-09 od Novák s.r.o."),
                Map.of(), "Traceback: smtplib.SMTPAuthenticationError", false,
                com.ownclaw.privacy.Label.PRIVATE, List.of("personal source"));

        String text = LocalExecutor.verbatimFailures(List.of(pub, priv));

        assertTrue(text.contains("feed timed out"), "a public failure IS the repair evidence");
        assertTrue(text.contains("topic"), "together with the arguments that produced it");
        assertTrue(text.contains("(arguments withheld)"));
        assertFalse(text.contains("ucetni@firma.example.com"),
                "a tainted step's arguments are what the local model wrote AFTER reading private "
                        + "content — the recipient it was given, the body it forwarded — so "
                        + "printing them hands the cloud exactly what the descriptor two lines "
                        + "further up is withholding");
        assertFalse(text.contains("Faktura 2026-09"));
    }
}
