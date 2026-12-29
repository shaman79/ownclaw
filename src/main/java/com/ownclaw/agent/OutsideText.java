package com.ownclaw.agent;

import com.ownclaw.agent.tools.Tool;
import com.ownclaw.agent.tools.ToolRegistry;

import java.util.Map;

/**
 * What unattended work may still do once it has read text a stranger can write: a web page, a
 * search result, a mail.
 * <p>
 * Such text can hold instructions, and a model that takes one for the owner's acts on it with
 * everything the owner granted his skills -- a script as root on a server among them. In a chat
 * he sees each step and can stop it; in a scheduled run or /bg nobody looks. So from the first
 * such result on, an unattended task uses a skill that holds credentials and changes things only
 * when its own text -- the schedule's, or what was typed after /bg -- names that skill. That text
 * was the owner's before anything was read. The same for writing such a skill again, whose new
 * code would be handed its credentials, and for a schedule, whose text a later run would take for
 * the owner's.
 * <p>
 * One rule for both models: asked by the loop before each of its steps, and by a delegation before
 * each of its calls, whoever wrote them. A self-repair is held to its own, stricter scope instead
 * ({@link SkillSelfRepair#outOfScope}).
 */
final class OutsideText {

    private OutsideText() {}

    /** Why this task may not take this action now, or null when it may. */
    static String refusal(AgentContext context, String name, Map<String, Object> params,
                          ToolRegistry registry) {
        if (!context.isUnattended() || context.repair() != null || name == null) return null;
        String guarded = guarded(name, params, registry);
        if (guarded == null || LocalExecutor.namedIn(context.originalMessage(), guarded)) return null;
        if (context.artifacts().stream().noneMatch(a -> readOutside(context, registry, a.tool()))) return null;
        return "this task runs with nobody watching and has read text from outside, a web page or a mail. From "
                + "then on it uses '" + guarded + "' only if the task's own text names it, and it does not. Finish "
                + "without it, and say in the answer that it was not used and why: the owner can name it in the "
                + "task's text, or ask for this in a chat.";
    }

    /** What of this action is held back, by name: the skill it runs or writes again, or schedule_manage; null when nothing. */
    private static String guarded(String name, Map<String, Object> params, ToolRegistry registry) {
        if (AgentAction.SCHEDULE_MANAGE.equals(name)) {
            return params != null && "list".equals(String.valueOf(params.get("action"))) ? null : name;
        }
        Object skill = AgentAction.SKILL_CREATE.equals(name) ? params == null ? null : params.get("name") : name;
        if (skill == null) return null;
        // One that says nothing of its side effects may have them (Tool#declaredSideEffects).
        return registry.find(String.valueOf(skill))
                .filter(t -> !t.requiredCredentials().isEmpty() && !Boolean.FALSE.equals(t.declaredSideEffects()))
                .map(Tool::name).orElse(null);
    }

    /**
     * Whether a result of this tool can be a stranger's text: mail, or what a skill with no
     * credentials got from the network. One that logs in somewhere else is taken to read the
     * owner's own systems, and a tool that is gone since it ran to have read a stranger's.
     */
    private static boolean readOutside(AgentContext context, ToolRegistry registry, String tool) {
        return registry.find(tool).map(t -> context.readsPersonalSource(t.requiredCredentials())
                || t.requiresNetwork() && t.requiredCredentials().isEmpty()).orElse(true);
    }
}
