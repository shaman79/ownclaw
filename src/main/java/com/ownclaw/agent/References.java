package com.ownclaw.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.ownclaw.agent.tools.ToolResult;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolving the references in a tool call — the one function both paths call.
 * <p>
 * Three pieces of code used to share this job: one substituted, one decided the label by
 * parsing the arguments again, one refused dangling references by parsing the substituted
 * values a third time. Every disagreement between them was a defect, and there were many. Here
 * the substitution happens once, and what it pulled in is returned as {@link Resolved#used}:
 * the label is computed from that list, so it describes what actually moved and cannot
 * disagree with it. The refusal is part of the same pass, over the values as the model WROTE
 * them — never over substituted content, which may legitimately begin with anything.
 */
final class References {

    private References() {}

    /**
     * The outcome of resolving one call.
     *
     * @param params  the arguments with every reference replaced by the bytes it names
     * @param used    the results those bytes came from — what the label is decided from
     * @param refused the parameter that could not be resolved, or null when the call may run
     * @param reason  why, in words the model can act on; null when nothing was refused
     */
    record Resolved(Map<String, Object> params, List<Artifact> used, String refused,
                    String reason) {
        boolean ok() {
            return refused == null;
        }
    }

    /**
     * Resolve {@code written} against {@code namespace}, where {@code {{n}}} is the n-th
     * element.
     * <p>
     * Every WHOLE value a model plausibly meant as a reference is either substituted or refused;
     * none is passed on as literal text, which is how an email whose whole body was "$1.body" went
     * out and was recorded as a success. Refused, specifically:
     * a handle beyond the list; a field the result does not have; a reference to a result that
     * FAILED (by {@link Artifact#succeeded}, which also reads an {@code "ok": false} envelope),
     * whose output is an error message and never what anyone meant to send; a malformed
     * reference; and one nested in a list or an object, which cannot be substituted. A reference
     * inside other text is not recognised at all — it is text, and so is ordinary code or a
     * template that happens to contain braces and a digit. A tool's arguments are resolved with
     * {@link #resolveInText}, which fills those in too.
     */
    static Resolved resolve(Map<String, Object> written, List<Artifact> namespace) {
        return resolve(written, namespace, false, Map.of());
    }

    /**
     * As {@link #resolve}, for a tool's arguments: a reference inside text is filled in as well --
     * "čtvrtek 8. 10. 2026\n\n{{1}}" is the date and the menu, and an email went out to the owner
     * and his wife with the literal "{{1}}" in place of the menu. Only a handle the task has: one
     * past the last result is left as text, a template's own placeholder. One to a result that
     * failed, or a field it does not have, is refused, as a whole value is.
     */
    static Resolved resolveInText(Map<String, Object> written, List<Artifact> namespace) {
        return resolve(written, namespace, true, Map.of());
    }

    /**
     * As {@link #resolveInText}, for a delegation's tool arguments, with the texts the cloud
     * handed it by name ({@link DelegationPlan#texts}): {@code {{name}}} anywhere in an argument's
     * text -- the whole of it or inside it, at the top level or in a list or an object -- is
     * replaced with that text exactly. One pass over what the model wrote: nothing inserted, a
     * text or a result, is read for references again, so a script holding "{{1}}" or a template
     * holding "{{name}}" goes in as it is. A name that is no text is left as text, as a handle
     * past the last result is.
     */
    static Resolved resolveInText(Map<String, Object> written, List<Artifact> namespace,
                                  Map<String, String> texts) {
        return resolve(written, namespace, true, texts);
    }

    private static Resolved resolve(Map<String, Object> written, List<Artifact> namespace, boolean inText,
                                    Map<String, String> texts) {
        if (written == null || written.isEmpty()) return new Resolved(Map.of(), List.of(), null, null);
        var out = new LinkedHashMap<String, Object>(written);
        var used = new ArrayList<Artifact>();
        for (var e : out.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s) {
                ArtifactRef ref = ArtifactRef.parse(s);
                if (ref == null && inText && ArtifactRef.TOKEN_OR_NAME.matcher(s).find()) {
                    var m = ArtifactRef.TOKEN_OR_NAME.matcher(s);
                    var filled = new StringBuilder();
                    var mentioned = new ArrayList<Artifact>();
                    boolean inserted = false;
                    while (m.find()) {
                        if (m.group(1) != null) {
                            String text = texts.get(m.group(1));
                            if (text == null) continue;   // text: a template's own placeholder
                            m.appendReplacement(filled, java.util.regex.Matcher.quoteReplacement(text));
                            inserted = true;
                            continue;
                        }
                        ArtifactRef inner = ArtifactRef.parse(m.group());
                        if (inner == null || inner.handle() > namespace.size()) continue;   // text
                        Artifact a = namespace.get(inner.handle() - 1);
                        String value = !a.succeeded() ? null
                                : inner.field() == null ? a.output() : field(a.output(), inner);
                        // A template's number expression -- {{ 3.6 * states('x') }} -- that cannot
                        // be filled is text, as on a call the cloud wrote (resolveExactly).
                        if (value == null && templateText(m.group(), namespace.size())) continue;
                        if (!a.succeeded()) {
                            return refuse(written, e.getKey(), inner + " in it is a FAILED result — its "
                                    + "output is an error message, not something to pass on.");
                        }
                        if (value == null) {
                            return refuse(written, e.getKey(), inner + " in it names a field that "
                                    + "result does not have.");
                        }
                        m.appendReplacement(filled, java.util.regex.Matcher.quoteReplacement(value));
                        mentioned.add(a);
                    }
                    if (inserted || !mentioned.isEmpty()) {
                        m.appendTail(filled);
                        e.setValue(filled.toString());
                        for (Artifact a : mentioned) if (!used.contains(a)) used.add(a);
                        continue;
                    }
                }
                if (ref == null) {
                    String legacy = legacyReference(s, namespace);
                    if (legacy != null) {
                        return refuse(written, e.getKey(), "'" + s.strip() + "' is the old way of "
                                + "writing a reference, and it would have gone out as literal text. "
                                + "Write " + legacy + " instead.");
                    }
                    if (ArtifactRef.looksLikeReference(s, t -> templateText(t, namespace.size()))) {
                        return refuse(written, e.getKey(), "'" + s.strip() + "' looks like a "
                                + "reference but is not a valid one. Write exactly {{N}} or "
                                + "{{N.field}} as the whole value, with N a result you have.");
                    }
                    continue;
                }
                // A template written as the whole value -- {{ 3.6 * states('x') }} for a
                // value_template -- is text when it cannot be filled.
                Artifact whole = ref.handle() > namespace.size() ? null : namespace.get(ref.handle() - 1);
                String filled = whole == null || !whole.succeeded() ? null
                        : ref.field() == null ? whole.output() : field(whole.output(), ref);
                if (filled == null && templateText(s, namespace.size())) continue;
                if (ref.handle() > namespace.size()) {
                    return refuse(written, e.getKey(), ref + " refers to a result that does not "
                            + "exist.");
                }
                Artifact a = namespace.get(ref.handle() - 1);
                if (!a.succeeded()) {
                    return refuse(written, e.getKey(), ref + " is a FAILED result — its output "
                            + "is an error message, not something to pass on.");
                }
                String value = filled;
                if (value == null) {
                    return refuse(written, e.getKey(), ref + " names a field that result does "
                            + "not have.");
                }
                e.setValue(value);
                if (!used.contains(a)) used.add(a);
            } else if (v instanceof Map<?, ?> || v instanceof Collection<?>) {
                String nested = nestedReference(v, namespace.size());
                if (nested != null) {
                    return refuse(written, e.getKey(), "'" + nested + "' is inside a list or an "
                            + "object. A reference only works as the whole value of a top-level "
                            + "parameter.");
                }
                if (!texts.isEmpty()) e.setValue(withTexts(v, texts));
            }
        }
        return new Resolved(out, List.copyOf(used), null, null);
    }

    /**
     * A call the cloud wrote whole, resolved for code to run as written (LocalExecutor#runCalls):
     * against the task's results, where {@code {{N}}} is the task's result N -- the numbering the
     * cloud reads in every observation and descriptor -- at any depth of the arguments, and
     * strictly: every reference in it is filled in, or the call is refused.
     * <p>
     * The local model's calls leave a handle past its last result as text (a template's own
     * placeholder) and a reference inside a nested value as text. A call the cloud wrote is meant
     * exactly, and its arguments are real JSON -- an object, a list -- where the cloud's own tool
     * calls are flat: on 2026-11-11 a review sent "Here is what Jana wrote: {{4.body_text}}" out
     * literally, and "Battery at {{1.level}}%" inside an object likewise. A text's
     * {@code {{name}}} is put in at any depth, as everywhere; a name that is no text stays text.
     * The reasons name only what the cloud wrote -- never a result's fields, which can be private
     * data (a contacts lookup keyed by people's names).
     */
    static Resolved resolveExactly(Map<String, Object> written, List<Artifact> namespace, Map<String, String> texts) {
        if (written == null || written.isEmpty()) return new Resolved(Map.of(), List.of(), null, null);
        var out = new LinkedHashMap<String, Object>();
        var used = new ArrayList<Artifact>();
        for (var e : written.entrySet()) {
            String[] why = {null};
            Object value = exactly(e.getValue(), namespace, texts, used, why);
            if (why[0] != null) return refuse(written, e.getKey(), why[0]);
            out.put(e.getKey(), value);
        }
        return new Resolved(out, List.copyOf(used), null, null);
    }

    /** One value of {@link #resolveExactly}, at any depth; {@code why[0]} set when it is refused. */
    private static Object exactly(Object v, List<Artifact> namespace, Map<String, String> texts,
                                  List<Artifact> used, String[] why) {
        if (v instanceof Map<?, ?> map) {
            var out = new LinkedHashMap<Object, Object>();
            for (var e : map.entrySet()) {
                // A key is not filled in: one written as a reference would go out as braces.
                String inKey = ArtifactRef.nearReferenceIn(String.valueOf(e.getKey()),
                        t -> templateText(t, namespace.size()));
                if (inKey != null || LocalExecutor.CALL_REF.matcher(String.valueOf(e.getKey())).find()) {
                    why[0] = "'" + e.getKey() + "' is a key written as a reference, and a key is not filled in. "
                            + "Put the reference in a value.";
                    return v;
                }
                out.put(e.getKey(), exactly(e.getValue(), namespace, texts, used, why));
                if (why[0] != null) return v;
            }
            return out;
        }
        if (v instanceof Collection<?> list) {
            var out = new ArrayList<Object>();
            for (Object x : list) {
                out.add(exactly(x, namespace, texts, used, why));
                if (why[0] != null) return v;
            }
            return out;
        }
        if (!(v instanceof String s)) return v;
        ArtifactRef whole = ArtifactRef.parse(s);
        if (whole != null) {
            String value = filled(whole, namespace, used, why);
            if (value != null) return value;
            // A template written as the whole value -- {{ 3.6 * states('x') }} for a value_template
            // -- is text, as the same inside a longer string is.
            if (templateText(s, namespace.size())) why[0] = null;
            return v;
        }
        if (ArtifactRef.LEGACY.matcher(ArtifactRef.trim(s)).matches() && legacyReference(s, namespace) != null) {
            why[0] = "'" + s.strip() + "' is the old way of writing a reference. Write "
                    + legacyReference(s, namespace) + " instead.";
            return v;
        }
        var m = ArtifactRef.TOKEN_OR_NAME.matcher(s);
        var sb = new StringBuilder();
        var rest = new StringBuilder();
        int last = 0;
        while (m.find()) {
            rest.append(s, last, m.start());
            last = m.end();
            String replacement;
            if (m.group(1) != null) {
                String text = texts.get(m.group(1));
                // A call's result that code could not place -- written as no call it knows -- is
                // no template's placeholder: no text has that name (LocalExecutor#texts).
                if (text == null && m.group(1).matches("(?i)call\\d+")) {
                    why[0] = "'" + m.group().strip() + "' names a call that has not run before this one.";
                    return v;
                }
                replacement = text == null ? m.group() : text;   // no such text: a template's own
            } else {
                ArtifactRef inner = ArtifactRef.parse(m.group());
                if (inner == null && templateText(m.group(), namespace.size())) {
                    m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(m.group()));
                    continue;   // a template's expression, {{ 2.4 * x }}: text
                }
                if (inner == null) {
                    why[0] = "'" + m.group().strip() + "' looks like a reference but is not a valid one. "
                            + "Write {{N}} or {{N.field}}, with N one of the task's results.";
                    return v;
                }
                replacement = filled(inner, namespace, used, why);
                if (replacement == null) {
                    // What cannot be filled, written as a template's number expression, is one:
                    // {{ 3.6 * states('x') }} is result 3's field "6 * states(...)" to the grammar.
                    if (!templateText(m.group(), namespace.size())) return v;
                    why[0] = null;
                    replacement = m.group();
                }
                // A field hung outside the braces, {{1}}.body_text: the whole of a JSON result and
                // the literal ".body_text" would go out. Only a whole reference to a JSON object:
                // {{1.path}}.bak is a file name, and {{1}}.json one too when result 1 is text.
                String after = s.startsWith(".", m.end()) && m.end() + 1 < s.length()
                        && Character.isLetter(s.charAt(m.end() + 1))
                        ? s.substring(m.end() + 1).split("[^\\p{L}\\p{N}_]", 2)[0] : null;
                if (inner.field() == null && after != null && isJson(namespace.get(inner.handle() - 1).output())) {
                    var asField = new ArtifactRef(inner.handle(), after);
                    why[0] = "'" + m.group().strip() + "." + after + "': " + inner + " is a JSON result, and what "
                            + "follows the braces is text, so all of it and a literal '." + after + "' would go out. "
                            + (field(namespace.get(inner.handle() - 1).output(), asField) != null
                                    ? "Write " + asField + " for its field."
                                    : com.ownclaw.agent.tools.ToolResult.jsonObject(namespace.get(inner.handle() - 1).output()) != null
                                    ? "Put the field you mean inside the braces, as {{" + inner.handle() + ".name}}."
                                    : "It is a list, which has no field to name after its braces; pass it whole, or "
                                            + "take the part you need with another call.");
                    return v;
                }
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        rest.append(s, last, s.length());
        // What is left once every well-formed one is taken out: a reference written wrong
        // ({{1.}}, {{ 1 }}x}) would otherwise go out as literal text.
        String near = ArtifactRef.nearReferenceIn(rest.toString(), t -> templateText(t, namespace.size()));
        if (near != null) {
            why[0] = "'" + near + "' looks like a reference but is not "
                    + "a valid one. Write {{N}} or {{N.field}}, with N one of the task's results.";
            return v;
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Whether braces that are not filled in are a template's own text, to go out as written --
     * asked once filling them has failed, or where nothing is filled in: a nested value, a key, a
     * text. A number expression ({@link ArtifactRef#numberExpression}) is one --
     * {{ 3.6 * states('x') }}, {{ 1.5 if on else 1.0 }}, {{ 2.4 }} -- unless it is a number and
     * nothing else, no blank and no operator, naming one of the {@code results} there are
     * ({@link ArtifactRef#bareNumber}): {{2.0}} on a list is an index tried and {{3.5}} on a
     * failed result a field of it, each refused as the reference it is. Taken for text, both went
     * out as braces (review, 2026-11-11). Every path asks this, so none can read the same braces
     * differently from another.
     */
    static boolean templateText(String token, int results) {
        if (!ArtifactRef.numberExpression(token)) return false;
        int handle = ArtifactRef.bareNumber(token);
        return handle < 1 || handle > results;
    }

    /** Whether {@code ref} is filled in from {@code namespace}, as {@link #resolveExactly} fills one. */
    static boolean fills(ArtifactRef ref, List<Artifact> namespace) {
        return ref != null && filled(ref, namespace, new ArrayList<>(), new String[1]) != null;
    }

    /** Whether a result is JSON, an object or a list: a field written after its braces is no field of it. */
    private static boolean isJson(String output) {
        if (output == null || output.isBlank()) return false;
        try {
            var node = com.ownclaw.agent.TextCalls.MAPPER.readTree(output);
            return node != null && (node.isObject() || node.isArray());
        } catch (Exception notJson) {
            return false;
        }
    }

    /** What a reference in a call the cloud wrote stands for, or null with {@code why[0]} set. */
    private static String filled(ArtifactRef ref, List<Artifact> namespace, List<Artifact> used, String[] why) {
        if (ref.handle() > namespace.size()) {
            why[0] = ref + " refers to a result the task does not have: the task's results are {{1}} to "
                    + ArtifactRef.handle(namespace.size()) + ", and a call's own result is {{callN}}.";
            if (namespace.isEmpty()) why[0] = ref + " refers to a result the task does not have: it has none yet.";
            return null;
        }
        Artifact a = namespace.get(ref.handle() - 1);
        if (!a.succeeded()) {
            why[0] = ref + " is a FAILED result — its output is an error message, not something to pass on.";
            return null;
        }
        String value = ref.field() == null ? a.output() : field(a.output(), ref);
        if (value == null) {
            why[0] = ref + " names a field that result does not have.";
            return null;
        }
        if (!used.contains(a)) used.add(a);
        return value;
    }

    /**
     * A list's or an object's values with every {@code {{name}}} of a text replaced with it, in
     * one pass over each string, at any depth. A reference to a result there is left as written:
     * one that is the whole of a value is refused before this ({@link #nestedReference}), and one
     * inside text is text.
     */
    private static Object withTexts(Object v, Map<String, String> texts) {
        if (v instanceof String s) {
            var m = ArtifactRef.TOKEN_OR_NAME.matcher(s);
            var filled = new StringBuilder();
            while (m.find()) {
                String text = m.group(1) == null ? null : texts.get(m.group(1));
                if (text != null) m.appendReplacement(filled, java.util.regex.Matcher.quoteReplacement(text));
            }
            m.appendTail(filled);
            return filled.toString();
        }
        if (v instanceof Map<?, ?> map) {
            var out = new LinkedHashMap<Object, Object>();
            map.forEach((k, x) -> out.put(k, withTexts(x, texts)));
            return out;
        }
        if (v instanceof Collection<?> list) {
            var out = new ArrayList<Object>();
            for (Object x : list) out.add(withTexts(x, texts));
            return out;
        }
        return v;
    }

    /**
     * The new spelling of an old-style {@code $N.field} value, if -- and only if -- it names a
     * field that result really has. Such a value can only have been meant as a reference; a
     * value like "$1.jpg" that names nothing is text, a regex replacement perhaps.
     */
    private static String legacyReference(String value, List<Artifact> namespace) {
        var m = ArtifactRef.LEGACY.matcher(ArtifactRef.trim(value));
        if (!m.matches()) return null;
        int n = Integer.parseInt(m.group(1));
        if (n < 1 || n > namespace.size()) return null;
        var ref = new ArtifactRef(n, m.group(2));
        return field(namespace.get(n - 1).output(), ref) == null ? null : ref.toString();
    }

    /**
     * The results that can be referenced, so a refusal is actionable rather than just a no.
     * Every field of each, named the way the descriptor names it for the cloud, so there is one
     * way to write a reference to any field.
     */
    static String available(List<Artifact> namespace) {
        if (namespace.isEmpty()) {
            return "Nothing has produced a result yet, so there is nothing to reference.";
        }
        var sb = new StringBuilder("Results you can reference: ");
        for (int i = 0; i < namespace.size(); i++) {
            if (i > 0) sb.append("; ");
            Artifact a = namespace.get(i);
            sb.append(ArtifactRef.handle(i + 1)).append(" = ").append(a.tool())
              .append(a.succeeded() ? " (ok" : " (FAILED — not referenceable");
            if (a.succeeded()) {
                List<String> fields = a.fieldRefs().stream().map(ArtifactRef::field).toList();
                if (!fields.isEmpty()) sb.append("; fields: ").append(String.join(", ", fields));
            }
            sb.append(')');
        }
        return sb.append(". Use one exactly, e.g. {{1}} or {{1.body_text}}, as the whole value.")
                .toString();
    }

    /**
     * The reason alone. The list of what can be referenced is appended by the caller that may
     * see it: the local model gets it ({@link #available}), the cloud does not -- it has the
     * descriptors. A refusal on the cloud path once listed every field name of every result,
     * PRIVATE ones included and uncut, which disclosed names under 32 characters and tripped the
     * canary on longer ones.
     */
    private static Resolved refuse(Map<String, Object> written, String param, String why) {
        return new Resolved(written, List.of(), param, why);
    }

    /**
     * A delegation's arguments in the task's numbering, for the cloud and the repair log.
     * <p>
     * Only the references the resolver filled in ({@link #resolveInText}): whole values and
     * handles inside text that are in range. Rewriting every {{k}} anywhere turned a WhatsApp
     * template's {{9}} into {{5}} in the failure evidence, so the evidence described a call that
     * never ran.
     */
    static Map<String, Object> argsForTask(Map<String, Object> written, List<Artifact> mine) {
        if (written == null) return null;
        var out = new LinkedHashMap<String, Object>(written);
        for (var e : out.entrySet()) {
            if (!(e.getValue() instanceof String s)) continue;
            ArtifactRef ref = ArtifactRef.parse(s);
            if (ref != null) {
                if (ref.handle() <= mine.size()) {
                    e.setValue(new ArtifactRef(mine.get(ref.handle() - 1).n(), ref.field()).toString());
                }
                continue;
            }
            var m = ArtifactRef.TOKEN.matcher(s);
            var sb = new StringBuilder();
            while (m.find()) {
                ArtifactRef inner = ArtifactRef.parse(m.group());
                String to = inner == null || inner.handle() > mine.size() ? m.group()
                        : new ArtifactRef(mine.get(inner.handle() - 1).n(), inner.field()).toString();
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(to));
            }
            m.appendTail(sb);
            e.setValue(sb.toString());
        }
        return out;
    }

    /**
     * The local model's own prose in the task's numbering: its summary says "sent {{1}}" meaning
     * its first step, and the cloud reads task handles everywhere else and may copy one into a
     * call of its own. A handle it has no result for becomes {{?}}, so a miscount cannot resolve
     * task-wide to somebody else's result.
     */
    static String proseForTask(String text, List<Artifact> mine) {
        if (text == null) return null;
        var m = ArtifactRef.TOKEN.matcher(text);
        var sb = new StringBuilder();
        while (m.find()) {
            ArtifactRef ref = ArtifactRef.parse(m.group());
            String out = ref == null || ref.handle() > mine.size() ? "{{?}}"
                    : new ArtifactRef(mine.get(ref.handle() - 1).n(), ref.field()).toString();
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(out));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * One field of a JSON result, or null: the field of exactly that name, or for {@code #k} the
     * k-th in key order -- or a field inside one, by the path to it ({@link #at}). Never a guess:
     * matching a name by its beginning turned refusals into silent wrong answers -- "body" matched
     * body_html, "o" matched ok, and the owner got an email whose whole body was "true". A result
     * is JSON as {@link ToolResult#jsonObject} reads it, the reading the descriptor that offered
     * the field was made from.
     */
    private static String field(String output, ArtifactRef ref) {
        JsonNode node = ToolResult.jsonObject(output);
        if (node == null) return null;
        Integer k = ref.position();
        JsonNode value = k == null ? at(node, ref.field(), 0) : nth(node, k);
        if (value == null || value.isNull()) return null;
        return value.isTextual() ? value.asText() : value.toString();
    }

    /**
     * The value at {@code path} from {@code from} inside {@code node}, or null: a key of exactly
     * the rest of the path -- an entity id is a key with dots in it, "sensor.example_soc" -- or else
     * a key or a list's item by its number up to a dot, and the path after the dot inside it:
     * {{3.data.flow_id}}, {{3.data.0.state}}. Every result of Home Assistant's API is under
     * "data", and the cloud model wrote such paths, which were refused as fields the result did
     * not have (2 December 2026). Each step is an exact key; the whole key before a shorter one.
     * A value is reached only through its one parent, so each is looked in at most once for each
     * dot of the path: keys made to share their beginnings cost a lookup each, never more.
     */
    private static JsonNode at(JsonNode node, String path, int from) {
        JsonNode whole = child(node, path.substring(from));
        if (whole != null) return whole;
        for (int dot = path.indexOf('.', from); dot > from; dot = path.indexOf('.', dot + 1)) {
            JsonNode step = child(node, path.substring(from, dot));
            JsonNode found = step == null || dot + 1 >= path.length() ? null : at(step, path, dot + 1);
            if (found != null) return found;
        }
        return null;
    }

    /** An object's value of exactly {@code key}, or a list's item numbered {@code key} from 0; else null. */
    private static JsonNode child(JsonNode node, String key) {
        if (node.isObject()) return node.get(key);
        if (node.isArray() && key.matches("[0-9]{1,9}")) return node.get(Integer.parseInt(key));
        return null;
    }

    /** The k-th field of an object, in key order, or null when it has fewer. */
    private static JsonNode nth(JsonNode node, int k) {
        var values = node.elements();
        for (int i = 1; values.hasNext(); i++) {
            JsonNode value = values.next();
            if (i == k) return value;
        }
        return null;
    }

    /** The first reference-shaped string anywhere inside a list or an object, or null. */
    private static String nestedReference(Object v, int results) {
        if (v instanceof String s) {
            return ArtifactRef.looksLikeReference(s, t -> templateText(t, results)) ? s.strip() : null;
        }
        if (v instanceof Map<?, ?> m) {
            for (Object x : m.values()) {
                String r = nestedReference(x, results);
                if (r != null) return r;
            }
        } else if (v instanceof Collection<?> c) {
            for (Object x : c) {
                String r = nestedReference(x, results);
                if (r != null) return r;
            }
        }
        return null;
    }
}
