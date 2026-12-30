package com.ownclaw.agent;

import com.ownclaw.agent.tools.Tool;
import com.ownclaw.agent.tools.ToolRegistry;

import java.util.Map;
import java.util.Set;

/**
 * What unattended work may still do once it has read text a stranger can write: a web page, a mail,
 * or what a system sent that called OwnClaw with an API key.
 * <p>
 * Such text can hold instructions, and a model that takes one for the owner's acts on it with
 * everything the owner granted his skills -- a script as root on a server among them. In a chat
 * he sees each step and can stop it; in a scheduled run or /bg nobody looks. So from the first
 * such result on, an unattended task uses a skill that holds credentials and changes things only
 * when its own text -- the schedule's, or what was typed after /bg -- names that skill. That text
 * was the owner's before anything was read. The same for writing any skill again that holds
 * credentials, as the new code would be handed them whatever the old one did, and for a schedule
 * or a fact, whose text a later run would take for the owner's, and for deleting a skill.
 * <p>
 * A run that such a call started ({@link #called}) is held to more, as anybody who gets a line into
 * a log can write what it reads, and it has read that before its first step. It may use the skills its
 * text names, and still changes none that was there before it and deletes none; nor does it have one
 * repaired when it ends ({@link SkillSelfRepair}). It writes a new skill, which every later task is
 * offered, only when its text names skill_create; and it looks up facts, past tasks and schedules only
 * when its text names that, as a skill that fetches a page could carry them out.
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
        String guarded = guarded(context, name, params, registry);
        if (guarded == null) return null;
        if (called(context) && !name.equals(guarded)
                && (AgentAction.SKILL_CREATE.equals(name) || AgentAction.SKILL_MANAGE.equals(name))) {
            return "a call from another system started this task, with nobody watching: it deletes no skill and "
                    + "changes none that was there before it, '" + guarded + "' neither. Finish without that, and "
                    + "say in the answer what should change and why: the owner can ask for it in a chat.";
        }
        if (LocalExecutor.namedIn(context.originalMessage(), guarded)) return null;
        if (!called(context) && context.artifacts().stream().noneMatch(a -> readOutside(context, registry, a))) return null;
        return "this task runs with nobody watching and has read text from outside: a web page, a mail or what a "
                + "system that called OwnClaw sent. From "
                + "then on it uses '" + guarded + "' only if the task's own text names it, and it does not. Finish "
                + "without it, and say in the answer that it was not used and why: the owner can name it in the "
                + "task's text -- an API key's is in Settings -- or ask for this in a chat.";
    }

    /**
     * Whether a system that called OwnClaw started this task ({@code ApiCallService}): the one
     * unattended work that is given files, what was sent with each call.
     */
    static boolean called(AgentContext context) {
        return context.isUnattended() && !context.attachmentIds().isEmpty();
    }

    /**
     * What of this action is held back, by name: the skill it runs, writes again or deletes, or the
     * action itself, schedule_manage, memory_manage or skill_create; null when nothing.
     */
    private static String guarded(AgentContext context, String name, Map<String, Object> params, ToolRegistry registry) {
        String action = params == null ? null : String.valueOf(params.get("action"));
        if (AgentAction.SCHEDULE_MANAGE.equals(name) || AgentAction.MEMORY_MANAGE.equals(name)) {
            return !called(context) && action != null && LOOKING.contains(action) ? null : name;
        }
        if (AgentAction.SKILL_MANAGE.equals(name)) {
            return "delete".equals(action) ? String.valueOf(params.get("name")) : null;
        }
        boolean written = AgentAction.SKILL_CREATE.equals(name);
        Object skill = written ? params == null ? null : params.get("name") : name;
        if (skill == null) return null;
        if (written && called(context)) {
            return registry.find(String.valueOf(skill)).map(Tool::name).filter(t -> !madeHere(context, t)).orElse(name);
        }
        // One that says nothing of its side effects may have them (Tool#declaredSideEffects). What
        // it says is of the code it has, not of the code it would be given.
        return registry.find(String.valueOf(skill))
                .filter(t -> !t.requiredCredentials().isEmpty()
                        && (written || !Boolean.FALSE.equals(t.declaredSideEffects())))
                .map(Tool::name).orElse(null);
    }

    /**
     * The label on the record of a skill's call: none in a task that another system's call started. The
     * calls that failed with a PUBLIC one are put before the model that writes the skill's code again
     * ({@link SkillCuratorService#failures}), and what a caller sent can have made this one.
     */
    static com.ownclaw.privacy.Label usageLabel(AgentContext context, Artifact result) {
        return called(context) ? null : result.label();
    }

    /** Whether this task made the skill itself: it may correct what it has just written. */
    private static boolean madeHere(AgentContext context, String skill) {
        return context.trajectory().turns().stream().anyMatch(t -> t.action() != null && t.observation() != null
                && t.observation().success() && AgentAction.SKILL_CREATE.equals(t.action().tool())
                && skill.equals(t.action().params().get("name")));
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
