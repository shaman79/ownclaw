package com.ownclaw.agent;

import com.ownclaw.agent.tools.Tool;
import com.ownclaw.agent.tools.ToolRegistry;

import java.util.Map;
import java.util.Set;

/**
 * What unattended work may still do once it has read text a stranger can write: a web page or a
 * mail.
 * <p>
 * Such text can hold instructions, and a model that takes one for the owner's acts on it with
 * everything the owner granted his skills -- a script as root on a server among them. In a chat
 * he sees each step and can stop it; in a scheduled run or /bg nobody looks. So from the first
 * such result on, an unattended task uses a skill that holds credentials and changes things only
 * when its own text -- the schedule's, or what was typed after /bg -- names that skill. That text
 * was the owner's before anything was read. The same for writing any skill again that holds
 * credentials, as the new code would be handed them whatever the old one did, and for a schedule
 * or a fact, whose text a later run would take for the owner's.
 * <p>
 * One rule for both models: asked by the loop before each of its steps, and by a delegation before
 * each of its calls, whoever wrote them. A self-repair is held to its own, stricter scope instead
 * ({@link SkillSelfRepair#outOfScope}).
 */
final class OutsideText {

    /** What schedule_manage and memory_manage do that changes nothing. */
    private static final Set<String> LOOKING = Set.of("list", "recall");

    private OutsideText() {}

    /** Why this task may not take this action now, or null when it may. */
    static String refusal(AgentContext context, String name, Map<String, Object> params,
                          ToolRegistry registry) {
        if (!context.isUnattended() || context.repair() != null || name == null) return null;
        String guarded = guarded(name, params, registry);
        if (guarded == null || LocalExecutor.namedIn(context.originalMessage(), guarded)) return null;
        if (context.artifacts().stream().noneMatch(a -> readOutside(context, registry, a))) return null;
        return "this task runs with nobody watching and has read text from outside, a web page or a mail. From "
                + "then on it uses '" + guarded + "' only if the task's own text names it, and it does not. Finish "
                + "without it, and say in the answer that it was not used and why: the owner can name it in the "
                + "task's text, or ask for this in a chat.";
    }

    /**
     * What of this action is held back, by name: the skill it runs or writes again, schedule_manage
     * or memory_manage; null when nothing.
     */
    private static String guarded(String name, Map<String, Object> params, ToolRegistry registry) {
        if (AgentAction.SCHEDULE_MANAGE.equals(name) || AgentAction.MEMORY_MANAGE.equals(name)) {
            return params != null && LOOKING.contains(String.valueOf(params.get("action"))) ? null : name;
        }
        boolean written = AgentAction.SKILL_CREATE.equals(name);
        Object skill = written ? params == null ? null : params.get("name") : name;
        if (skill == null) return null;
        // One that says nothing of its side effects may have them (Tool#declaredSideEffects). What
        // it says is of the code it has, not of the code it would be given.
        return registry.find(String.valueOf(skill))
                .filter(t -> !t.requiredCredentials().isEmpty()
                        && (written || !Boolean.FALSE.equals(t.declaredSideEffects())))
                .map(Tool::name).orElse(null);
    }

    /**
     * Whether this result can be a stranger's text: mail, or what a skill with no credentials got
     * from the network -- it declares that it uses it, or its call names a web address, as a shell
     * command that fetches a page does. A skill that logs in somewhere else is taken to read the
     * owner's own systems, so a search with a key of its own is not seen here; one that is gone
     * since it ran is taken to have read a stranger's text.
     */
    private static boolean readOutside(AgentContext context, ToolRegistry registry, Artifact result) {
        return registry.find(result.tool()).map(t -> context.readsPersonalSource(t.requiredCredentials())
                || t.requiredCredentials().isEmpty()
                        && (t.requiresNetwork() || result.resolved().toString().contains("://"))).orElse(true);
    }
}
