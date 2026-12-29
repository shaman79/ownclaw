package com.ownclaw.agent;

import com.ownclaw.agent.tools.ToolParam;
import com.ownclaw.agent.tools.ToolSchemas;
import com.ownclaw.llm.ToolSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The actions the loop handles itself, described so a provider can offer them natively.
 *
 * <p>These are not {@link com.ownclaw.agent.tools.Tool} beans and never will be: the owner
 * removed built-in Java tools by decree, and every real capability is a Python skill the agent
 * writes at runtime. But {@link AgentLoop} branches on these eight names before it ever consults
 * the registry, so a model offered only registry tools could not answer, ask a question or write
 * a skill. They are declared here purely so the provider knows they exist.
 *
 * <p>The descriptions are the prose already in the system prompt, restated as structure. When
 * native tools are on, that prose is omitted from the prompt — otherwise every action is
 * described twice and the change costs tokens instead of saving them.
 */
public final class SpecialActionSchemas {

    private SpecialActionSchemas() { /* static only */ }

    /**
     * A special action's spec: the code's own text, so the cloud gateway replaces no identifier in
     * it ({@link ToolSpec#authored}) -- a word of it the privacy filter had learned as a name would
     * otherwise change the front of every cached prompt.
     */
    private static ToolSpec spec(String name, String description, Map<String, ToolParam> params) {
        return new ToolSpec(name, description, ToolSchemas.toJsonSchema(params), false, true);
    }

    private static Map<String, ToolParam> params(Object... pairs) {
        var m = new LinkedHashMap<String, ToolParam>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], (ToolParam) pairs[i + 1]);
        }
        return m;
    }

    /** For the model that writes a schedule's text: what {@link OutsideText} holds the run to, which nothing else tells it. */
    static final String NAMES_ITS_SKILLS = "Name in it each skill the run needs, by its exact name, and "
            + "schedule_manage or memory_manage if it is to use those: once a run has read a web page or a mail, it "
            + "uses a skill that holds credentials and changes things, changes a schedule or stores a fact only when "
            + "this text names it.";

    /** Every action {@link AgentLoop} handles before consulting the tool registry. */
    public static final List<ToolSpec> ALL = List.of(

            spec(AgentAction.RESPOND,
                    "Deliver the final answer to the user and end the task. Put the whole answer "
                            + "in 'message' — it is what the user reads.",
                    params("message", ToolParam.required("string", "The complete answer."))),

            withStringItems(spec(AgentAction.ASK_USER,
                    "Ask the user one question and stop until they answer. Only when you genuinely "
                            + "cannot proceed: on unattended work nobody is there to reply, so "
                            + "prefer deciding and stating the assumption. When the answer is one "
                            + "of a few, list them in 'choices': the user picks one with a click.",
                    params("message", ToolParam.required("string", "The question to ask."),
                            "choices", ToolParam.optional("array", "The likely answers, each a short "
                                    + "string, sent as the user's reply when picked (\"Delete them\", "
                                    + "\"Keep them\"). The user can still type their own."))), "choices"),

            // No 'code' parameter, deliberately. AgentLoop calls generateSkillCode
            // before SkillManager ever sees these params and injects the code it produced, so
            // anything the model writes here is discarded -- it was being asked to generate a
            // whole Python module on every skill_create for nothing. The description is the
            // specification; that is the thing to spend output tokens on.
            spec(AgentAction.SKILL_CREATE,
                    "Create or replace a Python skill, which then becomes a tool you can call. "
                            + "You do NOT write the code: describe the behaviour and it is "
                            + "generated. Specify WHAT, not HOW, and think about edge cases, "
                            + "output format and failure modes first — rework is expensive. Reuse "
                            + "the SAME name to fix an existing skill; never _v2, _fixed or _new. "
                            + "Any OS package or library is installable, so never claim something "
                            + "is unavailable.",
                    params(
                            "name", ToolParam.required("string", "Skill name: lowercase, underscores."),
                            "description", ToolParam.required("string",
                                    "The behaviour spec: what it does, edge cases, output format."),
                            // A JSON *string*, not a nested object: SkillManager.createSkill parses
                            // it that way, and changing that is a different change wearing this
                            // one's clothes.
                            // Required, because SkillManager rejects a missing value outright
                            // -- and the prose that used to say so was removed from the prompt
                            // when the tools array took over describing these. The cost of the
                            // gap is not a clear error either: AgentLoop generates the whole
                            // Python module with a cloud call FIRST, and only then finds out.
                            "parameters", ToolParam.required("string",
                                    "JSON object of parameter definitions, as a string: "
                                            + "{\"arg\": {\"type\": ..., \"description\": ..., "
                                            + "\"required\": ...}}. Pass {} for a skill that "
                                            + "takes no arguments."),
                            "requirements", ToolParam.optional("string", "pip requirements, one per line."),
                            "credentials", ToolParam.optional("string", "Comma-separated vault key names."),
                            "system_packages", ToolParam.optional("string",
                                    "Space-separated apt packages, installed into the container."),
                            "container_image", ToolParam.optional("string",
                                    "Docker base image. Omit unless a specific one is needed."),
                            "requires_network", ToolParam.optional("boolean", "Does it reach the network?"),
                            "has_side_effects", ToolParam.optional("boolean", "Does it change anything?"),
                            "timeout", ToolParam.optional("integer", "Seconds before it is killed."),
                            // Read by the duplicate gate and by nothing else (CriticAgent).
                            CriticAgent.FORCE, ToolParam.optional("boolean", "True creates it although "
                                    + "an existing skill looks similar; say in the description how it "
                                    + "differs."))),

            spec(AgentAction.SKILL_MANAGE,
                    "Inspect or remove skills: list them, read one's source, or delete one.",
                    params(
                            "action", ToolParam.required("string", "list | read | delete"),
                            "name", ToolParam.optional("string", "Skill name, for read and delete."))),

            spec(AgentAction.CREDENTIAL_MANAGE,
                    "List or check stored credentials. Never carries a secret VALUE: to store one, "
                            + "tell the user to type '/cred set KEY value', which writes straight "
                            + "to the vault without the secret passing through you.",
                    params(
                            "action", ToolParam.required("string", "list | check"),
                            "key", ToolParam.optional("string", "Vault key name, for check."))),

            spec(AgentAction.MEMORY_MANAGE,
                    "Store, list or delete facts that should survive this conversation, or recall "
                            + "past tasks. Of past tasks you are shown only this chat's, under Prior "
                            + "Context: recall with a query lists every past task whose record matches "
                            + "it, the most relevant first, each by its id, when it ran, whether it "
                            + "succeeded, its size and how its request began; recall with open reads "
                            + "the ones you name, each in full.",
                    params(
                            "action", ToolParam.required("string", "store | list | delete | recall"),
                            "key", ToolParam.optional("string", "Identifier for the fact."),
                            "content", ToolParam.optional("string", "The fact, for store."),
                            "query", ToolParam.optional("string", "What to look for, for recall."),
                            "open", ToolParam.optional("string", "For recall: the ids of past tasks a "
                                    + "recall listed, comma-separated, to read each in full; no "
                                    + "query is needed then."))),

            spec(AgentAction.SCHEDULE_MANAGE,
                    "Schedule work for later, or manage what is already scheduled.",
                    params(
                            "action", ToolParam.required("string",
                                    "schedule_once | schedule_recurring | list | cancel | pause | resume"),
                            "description", ToolParam.optional("string",
                                    "The task to run, as a self-contained message: the run does not see this chat. "
                                            + NAMES_ITS_SKILLS),
                            "time", ToolParam.optional("string",
                                    "When, in natural language, in the time zone DateTime is in."),
                            "schedule", ToolParam.optional("string",
                                    "Recurrence, natural language or cron, in the time zone DateTime is in."),
                            "max_runs", ToolParam.optional("integer", "Stop after this many runs."),
                            "task_id", ToolParam.optional("integer", "Which task, for cancel/pause/resume."))),

            withCallsAsCalls(withTextsAsStrings(spec(AgentAction.DELEGATE,
                    // The cloud's; the local model running a task itself is given its own below.
                    "Hand a sub-goal to the local model, which runs it on this machine with the "
                            + "tools you name and your credentials, and costs nothing. It reads "
                            + "what you cannot: a private result or a file the user sent reaches "
                            + "you only as a description, so to read, summarise, search, compare "
                            + "or answer a question about one, delegate and name its handle "
                            + "({{N}}) in the goal -- every earlier result the goal names is given "
                            + "to it whole, and it sees no other. Its answer comes back to you -- "
                            + "as a handle to pass on when it quotes private data. Never create a "
                            + "skill only to read or summarise data: a skill is for a deterministic program "
                            + "(parsing at scale, changing configuration, repeated runs). For work "
                            + "on this machine, the LAN and its servers, delegate a sequence of "
                            + "tool calls it can run. Speed: it reads about 100 tokens a second "
                            + "and writes about 8, so reading a long result or writing a long "
                            + "answer takes minutes. Give it a goal; it works out the steps. "
                            + "Observations name results as {{N}}. When you have a tool that "
                            + "takes a result, put {{N}} or {{N.field}} in that argument -- as the "
                            + "whole value, or inside text such as a message body -- and the result "
                            + "is filled in when the call runs, without your reading it. Any text "
                            + "it must use exactly -- a script, a configuration file, a message body "
                            + "-- goes in 'texts' under a name, and the goal says where by writing "
                            + "{{name}}: the local model writes {{name}} in its tool call and the text "
                            + "is put there exactly, never retyped. It does not retype long text "
                            + "exactly, so a goal holding a heredoc or a fenced block of more than "
                            + "one line is refused. When you know calls exactly -- the tool and every "
                            + "argument -- put them in 'calls': code runs them on this machine in your "
                            + "order, exactly as written, in seconds; the local model types every call "
                            + "it makes, at a few tokens a second. In a call's params {{N}} is the "
                            + "task's result N, as in every argument you write, and {{call1}} or "
                            + "{{call1.field}} the result of call 1 of the list -- as the whole value or "
                            + "inside text, at any depth; {{name}} is one of the texts. A reference that "
                            + "cannot be filled in stops the calls; nothing goes out as literal braces. "
                            + "The calls stop at the first that fails. With no goal, their results come "
                            + "back to you -- a private one as its description. With a goal, the local "
                            + "model goes on from them: give one only for what needs judgement on what "
                            + "they return, or a long result read here rather than by you.",
                    params(
                            "goal", ToolParam.optional("string", "What the local model is to achieve, "
                                    + "stated fully, with the handle of each earlier result it should "
                                    + "read, and {{name}} where each of the texts is to be used. Leave "
                                    + "it out when the calls are all there is to do."),
                            "calls", ToolParam.optional("array", "Exact tool calls, run by code in this "
                                    + "order before anything else: [{\"tool\": \"exact_name\", \"params\": "
                                    + "{...}}]. Params hold real JSON values -- an object or a list where "
                                    + "the tool takes one. {{N}} is the task's result N and {{call1}} the "
                                    + "first call's result, in the params as in the goal. A call the same as "
                                    + "one that already succeeded in this task -- the same tool and "
                                    + "arguments -- is not run again: add \"again\": true to one meant to "
                                    + "run again on what has changed since, as a configuration checked "
                                    + "again after an edit -- never a message already sent."),
                            // A string, not an array: OpenAI rejects an array schema with no
                            // items, and one bad schema fails every request that carries it.
                            "tools", ToolParam.optional("string", "Comma-separated exact names of "
                                    + "the tools it will need. Only these, and any the goal or an "
                                    + "unattended (scheduled or /bg) task names, are loaded: every tool "
                                    + "definition takes room in the local model's context that the work needs."),
                            "texts", ToolParam.optional("object", "Exact texts by name, as in "
                                    + "{\"watchdog_script\": \"#!/bin/sh\\n...\"}. A name is a lowercase "
                                    + "letter, then lowercase letters, digits and underscores. Each "
                                    + "text is inserted exactly where the local model writes its "
                                    + "{{name}} in a tool call."))))),

            spec(AgentAction.READ_RESULT,
                    "Read part of an earlier step's result, of a message of this chat or of a file the "
                            + "user lets you read, or find text in it. One too long to show whole with the "
                            + "rest of the task in the model's context window is folded: you see its "
                            + "beginning, or one line of it, and a note naming its step, its message or its "
                            + "file. Nothing of it was dropped: read the part you need, or find where "
                            + "something is first.",
                    params(
                            "step", ToolParam.optional("integer", "The step whose result to read, as "
                                    + "its folded result names it."),
                            "message", ToolParam.optional("integer", "Instead of a step: the message of "
                                    + "this chat to read, as its folded text names it."),
                            "file", ToolParam.optional("integer", "Instead of a step: the number of the "
                                    + "file the user lets you read, as its folded text names it -- 2 for {{2}}."),
                            "from", ToolParam.optional("integer", "The character offset to read "
                                    + "from; 0 when left out."),
                            "length", ToolParam.optional("integer", "How many characters to read; "
                                    + "what fits at a time when left out."),
                            "find", ToolParam.optional("string", "A text to look for instead of "
                                    + "reading, case aside: every place it occurs, with its offset "
                                    + "and the text around it."))));

    /**
     * respond as unattended work is offered it -- a scheduled run, /bg, a self-repair: with
     * {@code problems}, the report of each tool that ran but did not do its whole job. Nobody reads
     * an unattended answer as it is written, so what it says went wrong is what starts the repair
     * of the skill ({@link SkillSelfRepair}), read by code when the task ends. Not offered to a
     * chat, whose owner reads the answer and is there to ask for a fix.
     */
    static final ToolSpec RESPOND_UNATTENDED = withProblemItems(spec(AgentAction.RESPOND,
            "Deliver the final answer to the user and end the task. Put the whole answer "
                    + "in 'message' — it is what the user reads.",
            params("message", ToolParam.required("string", "The complete answer."),
                    SkillSelfRepair.PROBLEMS, ToolParam.optional("array", "Every tool that ran in this "
                            + "task but did not do its whole job: a part of what it should have produced "
                            + "is missing, it took a fallback, its output holds a warning or an error, or "
                            + "what it returned is stale or wrong -- even when it reported success. One "
                            + "entry per tool: 'tool' its exact name, 'what' one sentence saying what it "
                            + "did not do. Each skill listed is repaired after this task, in the "
                            + "background. Leave it out when every tool did its whole job."))));

    /**
     * respond as a self-repair is offered it: with {@code check}, how the check of its change went
     * -- the repair's own judgement, which code weighs with whether it ran the skill after its last
     * change and that run worked ({@link SkillSelfRepair}). Not {@code problems}: nothing a repair
     * says starts another repair. Required: left optional, it was left out, and a repair that had
     * checked its fix was told to the owner as one that had not. A schema binds a call, not a model
     * that answers without one, so the loop asks too ({@link SkillSelfRepair#owed}).
     */
    static final ToolSpec RESPOND_REPAIR = withCheckValues(spec(AgentAction.RESPOND,
            "Deliver the final answer to the user and end the task. Put the whole answer "
                    + "in 'message' — it is what the user reads.",
            params("message", ToolParam.required("string", "The complete answer."),
                    SkillSelfRepair.CHECK, ToolParam.required("string", "How the check of your change "
                            + "went: 'passed' -- you ran the skill after your last change and it did its "
                            + "whole job; 'failed' -- run after your change, it still did not; 'not_run' -- "
                            + "you did not run it after your change."))));

    /** The spec with its 'check' parameter's values listed, which {@link ToolParam} has no way to say. */
    @SuppressWarnings("unchecked")
    private static ToolSpec withCheckValues(ToolSpec spec) {
        var properties = (Map<String, Map<String, Object>>) spec.inputSchema().get("properties");
        properties.get(SkillSelfRepair.CHECK).put("enum", SkillSelfRepair.CHECKS);
        return spec;
    }

    /**
     * The spec with its 'problems' parameter's items declared what one is -- a tool and a sentence
     * -- which {@link ToolParam} has no way to say: OpenAI rejects an array schema with no items,
     * and an entry in any other shape is not read ({@link SkillSelfRepair#parseProblems}).
     */
    @SuppressWarnings("unchecked")
    private static ToolSpec withProblemItems(ToolSpec spec) {
        var properties = (Map<String, Map<String, Object>>) spec.inputSchema().get("properties");
        var problem = new java.util.LinkedHashMap<String, Object>();
        problem.put("type", "object");
        problem.put("properties", Map.of(
                "tool", Map.of("type", "string", "description", "The tool's exact name."),
                "what", Map.of("type", "string", "description", "One sentence: what it did not do.")));
        problem.put("required", List.of("tool", "what"));
        properties.get(SkillSelfRepair.PROBLEMS).put("items", problem);
        return spec;
    }

    /**
     * The spec with its 'texts' parameter declared an object of strings, which {@link ToolParam}
     * has no way to say: a text that is not a string is refused (LocalExecutor#texts), so the
     * schema says so first.
     */
    @SuppressWarnings("unchecked")
    private static ToolSpec withTextsAsStrings(ToolSpec spec) {
        var properties = (Map<String, Map<String, Object>>) spec.inputSchema().get("properties");
        properties.get("texts").put("additionalProperties", Map.of("type", "string"));
        return spec;
    }

    /**
     * The spec with its 'calls' parameter's items declared calls -- an object with the tool's name
     * and its arguments -- which {@link ToolParam} has no way to say: OpenAI rejects an array schema
     * with no items, and a call in any other shape is refused (LocalExecutor#calls), so the schema
     * says so first.
     */
    @SuppressWarnings("unchecked")
    private static ToolSpec withCallsAsCalls(ToolSpec spec) {
        var properties = (Map<String, Map<String, Object>>) spec.inputSchema().get("properties");
        // In insertion order, as every map of a schema is: Map.of iterates in an order seeded anew
        // in every JVM, so the tools' JSON -- the front of every request's cached prompt -- came out
        // different on some restarts, and every chat's hour-long cache was missed.
        var call = new java.util.LinkedHashMap<String, Object>();
        call.put("type", "object");
        call.put("properties", ordered(
                "tool", ordered("type", "string", "description", "The tool's exact name."),
                "params", ordered("type", "object", "description", "Its arguments, as the tool takes them."),
                "again", ordered("type", "boolean", "description", "True when the same call already succeeded in "
                        + "this task and is meant to run again on what has changed since: a check, a read or a "
                        + "trigger -- never a message already sent.")));
        call.put("required", List.of("tool"));
        properties.get("calls").put("items", call);
        return spec;
    }

    /**
     * The spec with an array parameter's items declared strings, which {@link ToolParam} has no way
     * to say: OpenAI rejects an array schema with no items, and one bad schema fails every request
     * that carries it.
     */
    /** A map of these keys and values, in this order. */
    static Map<String, Object> ordered(Object... pairs) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static ToolSpec withStringItems(ToolSpec spec, String param) {
        var properties = (Map<String, Map<String, Object>>) spec.inputSchema().get("properties");
        properties.get(param).put("items", Map.of("type", "string"));
        return spec;
    }

    /**
     * The local model running a task itself is given the tools likeliest to fit it, not all of
     * them ({@code ThinkingEngine#toolsFor}); this finds the rest. Never offered to the cloud.
     */
    static final ToolSpec FIND_TOOLS = spec(AgentAction.FIND_TOOLS,
            "Search all the skills for what you need -- 'send email', 'router wifi settings', 'fetch a web "
                    + "page' -- by English keywords. The matches are listed best first, " + ToolFinder.PAGE
                    + " at a time, and you can call each of them from your next step, with its whole "
                    + "description and parameters. Search before creating a skill: one may already exist.",
            params(
                    "query", ToolParam.required("string", "What the tool should do, in English keywords."),
                    "page", ToolParam.optional("integer", "Which page of the matches, from 1: an answer "
                            + "says how many matches there are.")));

    /**
     * Delegate, as the local model running a task itself reads it ({@code ThinkingEngine#toolsFor}):
     * every skill is its own to call, so the work is its own, and a delegation is a run of itself --
     * the way a private result, which it too sees only as a description, is read.
     */
    static final String DELEGATE_ON_THE_LOCAL_MODEL = "Hand a sub-goal to a separate run of the local "
            + "model. You are the local model too, and every skill is yours to call -- find_tools finds "
            + "the ones you were not given -- so do the work yourself; delegate only to read private data. "
            + "A private result or a file the user sent reaches you only as a description: to read, summarise, search, compare or answer a question about one, delegate "
            + "and name its handle ({{N}}) in the goal -- every earlier result the goal names is given to "
            + "it whole, and it sees no other. Its answer comes back to you -- as a handle to pass on when "
            + "it quotes private data. Observations name results as {{N}}. When you have a tool that takes "
            + "a result, put {{N}} or {{N.field}} in that argument -- as the whole value, or inside text "
            + "such as a message body -- and the result is filled in when the call runs, without your "
            + "reading it.";
}
