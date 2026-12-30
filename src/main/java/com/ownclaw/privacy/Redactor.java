package com.ownclaw.privacy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The privacy filter: what a cloud model may read of a text, and the way back. The only place
 * these rules live; the cloud gateway is the only caller that sends or receives through it.
 * <p>
 * Out, every part of a cloud request goes through {@link #filter}:
 * <ul>
 *   <li>Secrets are REMOVED and never come back: every vault value, as {@code «vault:KEY»}
 *       ({@link #scrubVault}), and secrets found by code, as {@link #SECRET_REMOVED} -- the value
 *       of a key or option named like a password, a key, a token or a secret (UCI, INI and env,
 *       JSON, YAML, query strings, command-line flags, {@code name=value} in a log line), the
 *       password in a URL, a WiFi QR code's key, a PEM private key, a password hash, a JWT, a
 *       token in a well-known format.</li>
 *   <li>Identifiers are REPLACED by placeholders such as {@code <email_3>} or {@code <ssid_1>}:
 *       e-mail addresses, international phone numbers, IBANs, card numbers, MAC addresses,
 *       public IP addresses, SSIDs and the hostnames of clients. The same value always gets the
 *       same placeholder for a user -- a table kept here and in {@code privacy_placeholders},
 *       never sent anywhere -- so a request is the same bytes every time it is the same text,
 *       and the provider's prompt cache keeps working. A value written inside a quoted string is
 *       kept as it reads, its escapes undone -- á, not the escape json.dumps writes for it. An
 *       SSID or a hostname is found by the name it is written under, and once found it is
 *       replaced wherever it stands as a word -- in the owner's answer that names it, in the
 *       next task's history, as json.dumps writes it -- since nothing else marks it there.</li>
 *   <li>Text that has a placeholder's shape is given a placeholder of its own ({@code <text_n>}),
 *       so it comes back as the text it was and never as a value of the table.</li>
 * </ul>
 * Everything else goes as it is. In, {@link #restore} puts the values back wherever the reply
 * names a placeholder the user's table knows; one it does not know stays as written.
 * <p>
 * The detectors are plain code, each one pass over the text, with no model involved: a guard
 * that a model decides is not a guard. They find what has a shape or a name. A secret with
 * neither -- a password in prose, an unlabelled key -- is not found unless it is in the vault, and
 * a name in free text is not an identifier here.
 */
@Component
public final class Redactor {

    private static final Logger log = LoggerFactory.getLogger(Redactor.class);

    /** What a secret found by code becomes: removed, and nothing to put back. */
    public static final String SECRET_REMOVED = "«secret removed»";

    /** A vault value from this length up is removed wherever it stands, inside a word too. */
    private static final int MIN_SECRET_LENGTH = 8;

    /**
     * A shorter vault value from this length up is removed where it stands as a word of its own:
     * "admin12" in {@code 'sshpass', '-p', 'admin12'}, not inside another word. One to three
     * characters are not removed -- every text has them -- and neither is a word such as "true"
     * that every JSON result holds.
     */
    private static final int MIN_VAULT_WORD = 4;

    /** How a vault value's marker starts: {@code «vault:KEY»}. */
    private static final String VAULT_MARK = "«vault:";

    /**
     * An SSID or hostname shorter than this is replaced only where it is found under its name,
     * not wherever it stands: "nas" or "ap" is a word more often than it is that device.
     */
    static final int MIN_KNOWN_LENGTH = 4;

    /**
     * What programs print where an SSID or a host's name would stand when there is none: the name
     * of no device. Compared ignoring case.
     */
    private static final Set<String> SENTINELS = Set.of("unavailable", "unknown", "none", "null", "nil",
            "undefined", "n/a", "na", "on", "off", "true", "false", "off/any", "any", "-", "*", "?",
            "(none)", "<none>", "(null)", "(unknown)", "<unknown>", "<hidden>", "(hidden)");

    /** Host names every machine has, which name none of them. Compared ignoring case. */
    private static final Set<String> GENERIC_HOSTS = Set.of("host", "localhost", "localdomain",
            "localhost.localdomain", "ip6-localhost", "ip6-loopback", "broadcasthost");

    /**
     * Whether a value found where an SSID or a host's name is written names no device: a sentinel a
     * program prints in a name's place, or a name every machine has. It is no identifier, and is
     * neither replaced nor learned. Production's table held "unavailable" -- a Home Assistant
     * WiFi sensor's state, read as an SSID -- and "host", and replaced each wherever it stood as a
     * word: in the owner's chats, in every tool description that held it, and in the system prompt
     * ("NEVER say a package is <ssid_28>"), which changed the front of every cached prompt at once.
     * <p>
     * Only these. Any other value found under its name is looked for everywhere from then on,
     * however it reads -- too long for an SSID, an escape in it, a tab: the cloud writes its
     * placeholder where it means it, the value is put back in what is kept -- the owner's answer, a
     * call's arguments, a delegation's goal -- and the next request holds it without its name. Only
     * looking for it everywhere replaces it there.
     */
    static boolean namesNoDevice(Kind kind, String value) {
        if (kind != Kind.SSID && kind != Kind.HOST || value == null) return false;
        String lower = value.strip().toLowerCase(Locale.ROOT);
        return lower.isEmpty() || SENTINELS.contains(lower) || kind == Kind.HOST && GENERIC_HOSTS.contains(lower);
    }

    /**
     * The kinds of identifier, each replaced by {@code <kind_n>}; and TEXT, text written in a
     * placeholder's shape, which is no identifier and is not counted as one.
     */
    public enum Kind {
        EMAIL, PHONE, IBAN, CARD, MAC, IP, SSID, HOST, KEY, TEXT;

        String tag() { return name().toLowerCase(Locale.ROOT); }
    }

    /** How many secrets were removed and identifiers replaced, over one text or a whole request. */
    public static final class Tally {
        private int secrets;
        private int identifiers;

        public int secretsRemoved() { return secrets; }
        public int identifiersReplaced() { return identifiers; }
        public boolean any() { return secrets + identifiers > 0; }
    }

    /** A vault scrub's result: the text, and how many values were removed. */
    public record Scrubbed(String text, int count) {}

    /**
     * One span the detectors found: a secret ({@code kind} null) or an identifier, with its value
     * when that is not the span as written -- a quoted string's escapes undone.
     */
    record Finding(int start, int end, Kind kind, String value) {
        Finding(int start, int end, Kind kind) {
            this(start, end, kind, null);
        }

        String valueIn(String s) {
            return value != null ? value : s.substring(start, end);
        }
    }

    /** Null: the table lives in memory only. */
    private final JdbcTemplate jdbc;
    private final Map<String, Table> tables = new ConcurrentHashMap<>();

    /** @param jdbc where the placeholder table is kept; null keeps it in memory only */
    public Redactor(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ── out ──

    /**
     * {@code text} as a cloud model may read it: the vault values removed, then every secret the
     * detectors find removed and every identifier replaced by the user's placeholder for it.
     * Counted into {@code tally}.
     */
    public String filter(String userId, String text, Map<String, String> vault, Tally tally) {
        if (text == null || text.isEmpty()) return text;
        Scrubbed scrubbed = scrubVault(text, vault);
        tally.secrets += scrubbed.count();
        String s = scrubbed.text();
        Table table = table(userId);
        List<Finding> found = find(s, table.named());
        if (found.isEmpty()) return s;
        var sb = new StringBuilder(s.length());
        int from = 0;
        for (Finding f : found) {
            sb.append(s, from, f.start());
            if (f.kind() == null) {
                sb.append(SECRET_REMOVED);
                tally.secrets++;
            } else {
                sb.append(table.placeholder(f.kind(), f.valueIn(s)));
                if (f.kind() != Kind.TEXT) tally.identifiers++;
            }
            from = f.end();
        }
        return sb.append(s, from, s.length()).toString();
    }

    /**
     * {@code text} with every vault value and every secret the detectors find removed, as
     * {@link #filter} removes them, and the identifiers left as they are; with where each
     * identifier lies in what is returned. For a text a model reads in parts -- a result folded
     * to fit its context window ({@code ContextFit}): a part cut from the text as it was would
     * hold a piece of a secret that no detector knows for one -- the value after
     * "password=" without its key, a vault value without its first letter -- and the gateway
     * would send it. Cut from this, a part holds no secret, and is cut around an identifier,
     * never through one ({@link Cuttable#from}, {@link Cuttable#to}). The user's own named
     * values are looked for only by {@link #cuttable(String, String, Map)}, which knows whose.
     */
    public static Cuttable cuttable(String text, Map<String, String> vault) {
        return cuttable(text, vault, Map.of());
    }

    /**
     * {@link #cuttable(String, Map)} with the user's own named values -- the SSIDs and hostnames
     * the placeholder table holds -- among the identifiers no cut falls inside: the gateway
     * replaces one wherever it stands, and "Home5G" cut from "ExampleHome5G" is no longer one it
     * knows.
     */
    public Cuttable cuttable(String userId, String text, Map<String, String> vault) {
        return cuttable(text, vault, table(userId).named());
    }

    private static Cuttable cuttable(String text, Map<String, String> vault, Map<Kind, java.util.Set<String>> known) {
        if (text == null || text.isEmpty()) return new Cuttable(text == null ? "" : text, List.of());
        String s = scrubVault(text, vault).text();
        var sb = new StringBuilder(s.length());
        var ids = new ArrayList<int[]>();
        int from = 0;
        for (Finding f : find(s, known)) {
            sb.append(s, from, f.start());
            int at = sb.length();
            if (f.kind() == null) {
                sb.append(SECRET_REMOVED);
            } else {
                sb.append(s, f.start(), f.end());
            }
            // A marker is no more cut than an identifier is: "«secret remove…" reads as nothing.
            ids.add(new int[] {at, sb.length()});
            from = f.end();
        }
        String out = sb.append(s, from, s.length()).toString();
        // And the vault's markers the scrub wrote, «vault:NAME».
        var vaultMarker = java.util.regex.Pattern.compile("«vault:[^«»\\s]{1,200}»").matcher(out);
        while (vaultMarker.find()) ids.add(new int[] {vaultMarker.start(), vaultMarker.end()});
        ids.sort(java.util.Comparator.comparingInt((int[] a) -> a[0]));
        return new Cuttable(out, List.copyOf(ids));
    }

    /**
     * A text with its secrets removed ({@link #cuttable}), and the spans of its identifiers and of
     * the markers that stand for what was removed, in order: where a cut may not fall.
     */
    public record Cuttable(String text, List<int[]> identifiers) {
        /** {@code at}, or the start of the identifier it falls inside: where a part may begin. */
        public int from(int at) {
            for (int[] id : identifiers) {
                if (id[0] < at && at < id[1]) return id[0];
                if (id[0] >= at) break;
            }
            return at;
        }

        /** {@code at}, or the end of the identifier it falls inside: where a part may end. */
        public int to(int at) {
            for (int[] id : identifiers) {
                if (id[0] < at && at < id[1]) return id[1];
                if (id[0] >= at) break;
            }
            return at;
        }
    }

    /**
     * {@link #filter} over every string in a JSON-shaped value -- a tool's input schema, a map of
     * arguments -- keys and all other values left as they are.
     */
    public Object filterTree(String userId, Object value, Map<String, String> vault, Tally tally) {
        if (value instanceof String s) return filter(userId, s, vault, tally);
        if (value instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<Object, Object>();
            for (var e : m.entrySet()) out.put(e.getKey(), filterTree(userId, e.getValue(), vault, tally));
            return out;
        }
        if (value instanceof List<?> l) {
            var out = new ArrayList<Object>(l.size());
            for (Object o : l) out.add(filterTree(userId, o, vault, tally));
            return out;
        }
        return value;
    }

    /**
     * {@code text} that this application's code wrote -- the think call's system prompt, the
     * special actions' descriptions -- as a cloud model may read it: the vault's values removed,
     * and nothing replaced. Such text holds no identifier of the user's, and the words of it that
     * the user's table holds by coincidence -- "unavailable", once read as a WiFi's name from a
     * sensor's state -- were rewritten as placeholders in every request from the moment they were
     * learned: the instructions read "NEVER say a package is <ssid_28>", and the front of every
     * cached prompt changed at once, so every chat's prompt was written to the cache again.
     */
    public static String filterAuthored(String text, Map<String, String> vault, Tally tally) {
        Scrubbed scrubbed = scrubVault(text, vault);
        tally.secrets += scrubbed.count();
        return scrubbed.text();
    }

    /** {@link #filterAuthored} over every string in a JSON-shaped value: an action's input schema. */
    public static Object filterAuthoredTree(Object value, Map<String, String> vault, Tally tally) {
        if (value instanceof String s) return filterAuthored(s, vault, tally);
        if (value instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<Object, Object>();
            for (var e : m.entrySet()) out.put(e.getKey(), filterAuthoredTree(e.getValue(), vault, tally));
            return out;
        }
        if (value instanceof List<?> l) {
            var out = new ArrayList<Object>(l.size());
            for (Object o : l) out.add(filterAuthoredTree(o, vault, tally));
            return out;
        }
        return value;
    }

    /**
     * A known value shorter than this is replaced in skill code only where it stands as a word of
     * its own ({@link #filterCode}): "AP7" in {@code GUEST = 'AP7'}; "ap" inside {@code map(} is no
     * value, and replaced there it would break the code the model is shown.
     */
    private static final int MIN_CODE_SUBSTRING = 3;

    /**
     * What a text the task declared stands for in a part ({@link #filter(String, String, Map, Tally, Map)}).
     * <ul>
     *   <li>CODE_AS_WRITTEN: a skill's code exactly as the model wrote it, kept beside the skill --
     *   its placeholders are the model's, and go as they are where the table knows them.</li>
     *   <li>CODE: a skill's code as it is on disk, its values in its literals.</li>
     *   <li>OUTPUT: what a skill printed -- a run's output, a traceback, a load error.</li>
     * </ul>
     */
    public enum Declared { CODE_AS_WRITTEN, CODE, OUTPUT }

    /**
     * A declared text shorter than this is not looked for: "0", a run's whole output, stood in every
     * part, and found everywhere it was nothing of the code's.
     */
    static final int MIN_DECLARED = 16;

    /**
     * {@link #filter}, over the whole of {@code text} -- the detectors see all of it, as they always
     * do -- and, inside every stretch of it that is one of the texts the task {@code declared}, every
     * value the user's table holds also replaced wherever it stands: inside a longer word, and as
     * Python, JSON or a bytes literal writes it ({@link Table#byValue}), a short one only as a word.
     * A skill's code holds the values in its literals, where they were put back, and a run's output
     * prints them inside paths and names: the filter of text replaces a value only as a word, so one
     * inside a longer word, or a short one known only by the name written before it, went out in
     * clear. Every finding the detectors make is replaced and learned as anywhere -- in code too: an
     * address, a number or a key in skill.py that the table does not know is the user's all the
     * same. A placeholder's shape is given one of its own (TEXT), except in CODE_AS_WRITTEN where
     * the table knows it. The text is never
     * filtered in pieces: split at each declared text, a part's detectors saw only fragments -- an
     * address, an IBAN or a token cut at every "0" went out whole.
     */
    public String filter(String userId, String text, Map<String, String> vault, Tally tally,
                         Map<String, Declared> declared) {
        return filter(userId, text, vault, tally, declared, null);
    }

    /**
     * {@link #filter(String, String, Map, Tally, Map)}, telling {@code sentAs} what each declared text
     * that stands in {@code text} went out as: the text as the task declared it, and the stretch of
     * what is returned that it became -- cut from what this very pass wrote, never worked out a
     * second time. For a caller that must know exactly what a model was shown of a text: a skill's
     * code that the model changes by naming the lines to replace ({@code SkillEdits}) is changed in
     * the text the model read, and that is not the text the task holds. The filter of the code
     * alone does not give it: an SSID named anywhere in the part -- the specification above the
     * code -- is replaced in the code as a word, from that part on. Told null where it cannot be
     * cut out: a finding lies across the beginning or the end of the declared text, so what the
     * text became has no beginning or no end of its own in what was sent.
     *
     * @param sentAs told once for every place a declared text stands at, in order; or null
     */
    public String filter(String userId, String text, Map<String, String> vault, Tally tally,
                         Map<String, Declared> declared, java.util.function.BiConsumer<String, String> sentAs) {
        if (text == null || text.isEmpty()) return text;
        if (declared == null || declared.isEmpty()) return filter(userId, text, vault, tally);
        var told = sentAs == null ? null : new ArrayList<String>();
        return filtered(userId, text, vault, tally, s -> stretches(s, declared, vault, told), told, sentAs);
    }

    /**
     * {@code text} -- skill code -- as {@link #filter(String, String, Map, Tally, Map)} sends it when
     * the whole of it is declared: the code as the model wrote it ({@code keepPlaceholders}), or as
     * it is on disk.
     */
    public String filterCode(String userId, String text, Map<String, String> vault, Tally tally,
                             boolean keepPlaceholders) {
        if (text == null || text.isEmpty()) return text;
        Declared as = keepPlaceholders ? Declared.CODE_AS_WRITTEN : Declared.CODE;
        return filtered(userId, text, vault, tally, s -> List.of(new int[] {0, s.length(), as.ordinal()}), null, null);
    }

    /**
     * The filter over all of {@code text}, its declared stretches -- in the text the vault scrub left -- as they are.
     *
     * @param told   the text each stretch was declared as, in the stretches' order, when {@code sentAs} is told
     * @param sentAs told what each stretch went out as ({@link #filter(String, String, Map, Tally, Map,
     *               java.util.function.BiConsumer)}), or null
     */
    private String filtered(String userId, String text, Map<String, String> vault, Tally tally,
                            java.util.function.Function<String, List<int[]>> stretchesOf, List<String> told,
                            java.util.function.BiConsumer<String, String> sentAs) {
        Scrubbed scrubbed = scrubVault(text, vault);
        tally.secrets += scrubbed.count();
        String s = scrubbed.text();
        List<int[]> stretches = stretchesOf.apply(s);
        Table table = table(userId);
        var found = new ArrayList<Finding>();
        for (Finding f : find(s, table.named())) {
            Declared in = within(stretches, f.start(), f.end());
            boolean identifier = f.kind() != null && f.kind() != Kind.TEXT;
            // In code, an identifier the table knows is left to the pass over every form a value
            // takes there, longest first -- {{ExampleNet}} in an f-string whole, not the {ExampleNet}
            // inside it. Every other finding is replaced, and learned, as the filter does anywhere:
            // an address, a number or a key the table does not know went out in clear from skill.py
            // when code was taken for the model's own writing.
            if (identifier && (in == Declared.CODE || in == Declared.CODE_AS_WRITTEN)
                    && table.knows(f.kind(), f.valueIn(s))) {
                continue;
            }
            // Learned first, so a value the same part names -- a specification and the code it
            // fixes -- is known inside the code.
            if (identifier) table.placeholder(f.kind(), f.valueIn(s));
            found.add(f);
        }
        Map<String, String> known = stretches.isEmpty() ? Map.of() : table.byValue();
        var sb = new StringBuilder(s.length());
        // Where in sb each stretch begins and ends, for sentAs: noted as the pass writes that end of
        // it, and never where a finding lies across it -- there the stretch has no end of its own.
        int[][] wrote = sentAs == null ? null : new int[stretches.size()][];
        if (wrote != null) {
            for (int i = 0; i < wrote.length; i++) wrote[i] = new int[] {-1, -1};
        }
        int from = 0;
        for (Finding f : found) {
            knownReplacedIn(sb, s, from, f.start(), stretches, known, tally, wrote);
            String span = s.substring(f.start(), f.end());
            Declared in = within(stretches, f.start(), f.end());
            // A finding that begins a stretch it lies inside: the stretch begins where it is written.
            for (int i = 0; wrote != null && i < wrote.length; i++) {
                int[] st = stretches.get(i);
                if (f.start() == st[0] && f.end() <= st[1]) wrote[i][0] = sb.length();
            }
            if (f.kind() == null) {
                sb.append(SECRET_REMOVED);
                tally.secrets++;
            } else if (f.kind() == Kind.TEXT) {
                sb.append(in == Declared.CODE_AS_WRITTEN && table.value(span) != null ? span
                        : table.placeholder(Kind.TEXT, f.valueIn(s)));
            } else {
                sb.append(table.placeholder(f.kind(), f.valueIn(s)));
                tally.identifiers++;
            }
            // And one that ends a stretch it lies inside: the stretch ends after it.
            for (int i = 0; wrote != null && i < wrote.length; i++) {
                int[] st = stretches.get(i);
                if (f.end() == st[1] && f.start() >= st[0]) wrote[i][1] = sb.length();
            }
            from = f.end();
        }
        knownReplacedIn(sb, s, from, s.length(), stretches, known, tally, wrote);
        String out = sb.toString();
        for (int i = 0; wrote != null && i < wrote.length; i++) {
            sentAs.accept(told.get(i), wrote[i][0] >= 0 && wrote[i][1] >= wrote[i][0]
                    ? out.substring(wrote[i][0], wrote[i][1]) : null);
        }
        return out;
    }

    /**
     * Where the {@code declared} texts stand in {@code s}, each as the vault scrub left it: {start, end,
     * the Declared's ordinal}, in order, none inside another -- the longer first. One shorter than
     * {@link #MIN_DECLARED} is not looked for.
     *
     * @param told filled, when not null, with the text each stretch was declared as, in the order
     *             returned -- of two declared texts the vault scrub leaves the same, the one that
     *             sorts first
     */
    private static List<int[]> stretches(String s, Map<String, Declared> declared, Map<String, String> vault,
                                         List<String> told) {
        var texts = new ArrayList<Map.Entry<String, Declared>>();
        var declaredAs = new HashMap<String, String>();   // as the vault scrub left it, to as it was declared
        for (var e : declared.entrySet()) {
            String t = scrubVault(e.getKey(), vault).text();
            if (t.length() < MIN_DECLARED) continue;
            texts.add(Map.entry(t, e.getValue()));
            declaredAs.merge(t, e.getKey(), (a, b) -> a.compareTo(b) <= 0 ? a : b);
        }
        texts.sort(Comparator.comparingInt((Map.Entry<String, Declared> e) -> e.getKey().length()).reversed());
        var taken = new BitSet(s.length());
        var out = new ArrayList<int[]>();
        for (var e : texts) {
            String t = e.getKey();
            for (int at = s.indexOf(t); at >= 0; at = s.indexOf(t, at + 1)) {
                int end = at + t.length();
                int set = taken.nextSetBit(at);
                if (set >= 0 && set < end) continue;
                taken.set(at, end);
                out.add(new int[] {at, end, e.getValue().ordinal()});
            }
        }
        out.sort(Comparator.comparingInt((int[] a) -> a[0]));
        if (told != null) {
            for (int[] st : out) told.add(declaredAs.get(s.substring(st[0], st[1])));
        }
        return out;
    }

    /** The declared kind of the stretch [{@code from}, {@code to}) lies inside, or null. */
    private static Declared within(List<int[]> stretches, int from, int to) {
        for (int[] st : stretches) {
            if (st[0] <= from && to <= st[1]) return Declared.values()[st[2]];
            if (st[0] >= to) break;
        }
        return null;
    }

    /**
     * Appends to {@code out} {@code s} from {@code from} to {@code to}, the known values replaced where
     * it lies inside a stretch -- each stretch's piece by itself, so a stretch that begins or ends
     * here does so at a place of its own in {@code out}: noted in {@code wrote}, when that is kept.
     */
    private static void knownReplacedIn(StringBuilder out, String s, int from, int to, List<int[]> stretches,
                                        Map<String, String> known, Tally tally, int[][] wrote) {
        if (from >= to) return;
        int at = from;
        for (int i = 0; i < stretches.size(); i++) {
            int[] st = stretches.get(i);
            if (st[1] <= at) continue;
            if (st[0] >= to) break;
            int a = Math.max(at, st[0]), b = Math.min(to, st[1]);
            out.append(s, at, a);
            if (wrote != null && a == st[0]) wrote[i][0] = out.length();
            out.append(knownReplaced(s.substring(a, b), known, tally));
            if (wrote != null && b == st[1]) wrote[i][1] = out.length();
            at = b;
        }
        out.append(s, at, to);
    }

    /**
     * {@code s} with every value of {@code known} (value to placeholder) replaced wherever it stands --
     * a short one only as a word -- longest first, and none inside another's replacement.
     */
    private static String knownReplaced(String s, Map<String, String> known, Tally tally) {
        if (s.isEmpty() || known.isEmpty()) return s;
        var spans = new ArrayList<int[]>();   // start, end, index of the value
        var values = new ArrayList<>(known.keySet());
        values.sort(Comparator.comparingInt(String::length).reversed());
        var taken = new BitSet(s.length());
        for (int v = 0; v < values.size(); v++) {
            String value = values.get(v);
            for (int at = s.indexOf(value); at >= 0; at = s.indexOf(value, at + 1)) {
                int end = at + value.length();
                if (taken.nextSetBit(at) >= 0 && taken.nextSetBit(at) < end) continue;
                if (value.length() < MIN_CODE_SUBSTRING && (at > 0 && wordChar(s.charAt(at - 1))
                        || end < s.length() && wordChar(s.charAt(end)))) continue;
                taken.set(at, end);
                spans.add(new int[] {at, end, v});
            }
        }
        if (spans.isEmpty()) return s;
        spans.sort(Comparator.comparingInt((int[] a) -> a[0]));
        var sb = new StringBuilder(s.length());
        int from = 0;
        for (int[] span : spans) {
            sb.append(s, from, span[0]).append(known.get(values.get(span[2])));
            tally.identifiers++;
            from = span[1];
        }
        return sb.append(s, from, s.length()).toString();
    }

    /**
     * What {@link #filter} would remove and replace in {@code text}, counted without adding to the
     * placeholder table: what a step's progress message says of its result.
     */
    public Tally count(String userId, String text, Map<String, String> vault) {
        var tally = new Tally();
        if (text == null || text.isEmpty()) return tally;
        Scrubbed scrubbed = scrubVault(text, vault);
        tally.secrets += scrubbed.count();
        for (Finding f : find(scrubbed.text(), table(userId).named())) {
            if (f.kind() == null) tally.secrets++;
            else if (f.kind() != Kind.TEXT) tally.identifiers++;
        }
        return tally;
    }

    /**
     * Replace every vault value in {@code text}, in each of its {@link #vaultForms}, with
     * {@code «vault:KEY»}, wherever {@link #vaultValueAt} finds it. Deterministic, so a prompt's cached prefix stays
     * byte-stable across steps. Also what everything stored for display is scrubbed with: the
     * owner's chat, the task record, the usage rows.
     */
    public static Scrubbed scrubVault(String text, Map<String, String> vault) {
        if (text == null || text.isEmpty() || vault == null || vault.isEmpty()) {
            return new Scrubbed(text, 0);
        }
        String out = text;
        int count = 0;
        for (VaultForm f : vaultForms(vault)) {
            String value = f.form();
            if (f.at(out, 0) < 0) continue;
            String marker = VAULT_MARK + f.key() + "»";
            // A key whose name embeds the value -- or a value that is literally "vault:PASS" --
            // would leave the secret inside its own replacement. Fall back to a marker that
            // cannot contain it.
            if (f.at(marker, 0) >= 0) marker = VAULT_MARK + "redacted»";
            // Scan forward from after each replacement. Restarting from zero never terminated
            // when the value was a substring of its own marker -- a vault value of "vault:pass"
            // rewrote itself for ever and hung the call, holding the task's only worker thread.
            var sb = new StringBuilder();
            int from = 0, at;
            while ((at = f.at(out, from)) >= 0) {
                sb.append(out, from, at).append(marker);
                from = at + value.length();
                count++;
            }
            out = sb.append(out, from, out.length()).toString();
        }
        return new Scrubbed(out, count);
    }

    /**
     * Each vault value in every form a text holds it in, by name. A value is removed wherever it
     * stands as the program that printed it wrote it, and those forms passed every door as no
     * value at all:
     * <ul>
     *   <li>as stored, and with its lines ended by CR LF, as a program on another host prints it;</li>
     *   <li>as a JSON string holds it -- a skill's stderr and a result without an {@code output}
     *       are kept as JSON, where an SSH key's line breaks are {@code \n} and a quote is
     *       {@code \"} -- and as Python's {@code json.dumps} writes it by default, every letter
     *       past ASCII as a backslash, a {@code u} and four hex digits;</li>
     *   <li>as Python's {@code repr} writes it, inside the command line a failed
     *       {@code subprocess} call prints: each backslash doubled;</li>
     *   <li>percent-encoded, as in a URL, and with HTML's entities;</li>
     *   <li>each part of a value of more than one line that is a secret of its own
     *       ({@link #piecesOf});</li>
     *   <li>without the quotes it was typed in: {@code /cred set P "hunter2"} stores them.</li>
     * </ul>
     * The one list {@link #scrubVault} removes and the cloud gateway checks that it did.
     * <p>
     * Longest first: a value inside another -- a PIN inside the password it starts -- taken
     * first broke the longer one up with its marker, the longer one was no longer found, and the
     * rest of it stayed in the text. Then by name and form, so the order is the same on every
     * run, as Map.copyOf's is not.
     */
    public static List<VaultForm> vaultForms(Map<String, String> vault) {
        if (vault == null || vault.isEmpty()) return List.of();
        for (var e : vault.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) return formsOf(vault);   // no copy of it
        }
        synchronized (recentForms) {
            var forms = recentForms.get(vault);
            if (forms != null) return forms;
        }
        var forms = formsOf(vault);
        synchronized (recentForms) {
            recentForms.put(Map.copyOf(vault), forms);
        }
        return forms;
    }

    /**
     * The vaults {@link #vaultForms} last worked out the forms of, and they: the same vaults are
     * scrubbed with for every frame of a task and every log line -- a user's own, and everyone's
     * for the log -- and an SSH key has some hundreds of forms.
     */
    private static final Map<Map<String, String>, List<VaultForm>> recentForms =
            new LinkedHashMap<>(8, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Map<String, String>, List<VaultForm>> e) {
                    return size() > 8;
                }
            };

    /**
     * One form of a vault value, and how it is found: as a word of its own when it is the very
     * text of a value shorter than {@link #MIN_SECRET_LENGTH}, as {@link #vaultValueAt} finds such
     * a value; anywhere when it is not. A short value's encoded forms -- "%40dmin1", a JSON
     * string's escapes -- are found anywhere: their neighbours in a text encoded alike are
     * escapes too, which end in a letter or a digit, and as words they were never found.
     */
    public record VaultForm(String key, String form, boolean word) {
        /** Where the form stands in {@code text}, from {@code from} on, or -1. */
        public int at(String text, int from) {
            if (text == null) return -1;
            return word ? wordAt(text, form, from) : text.indexOf(form, from);
        }
    }

    private static List<VaultForm> formsOf(Map<String, String> vault) {
        var forms = new ArrayList<VaultForm>();
        for (var e : vault.entrySet()) {
            String value = e.getValue();
            if (value == null || e.getKey() == null) continue;
            var bases = new java.util.LinkedHashSet<String>();
            bases.add(value);
            if (value.length() >= 2 && "\"'`".indexOf(value.charAt(0)) >= 0
                    && value.charAt(value.length() - 1) == value.charAt(0)) {
                bases.add(value.substring(1, value.length() - 1));
            }
            for (String base : List.copyOf(bases)) {
                bases.add(base.replace("\r\n", "\n").replace("\n", "\r\n"));
            }
            var pieces = new java.util.LinkedHashSet<String>();
            for (String base : bases) pieces.addAll(piecesOf(base));
            pieces.removeAll(bases);
            var seen = new java.util.HashSet<String>();
            var texts = new java.util.LinkedHashSet<String>(bases);
            texts.addAll(pieces);
            for (String base : texts) {
                // What a value itself is not removed as -- fewer than MIN_VAULT_WORD characters, a
                // word like "true" -- none of its forms is, judged for each base, without the
                // quotes it was typed in: a vault value "<" took every "&lt;" out, and a stored
                // "12" every 12 of a date.
                if (base.length() < MIN_VAULT_WORD || NOT_VALUES.contains(base.toLowerCase(Locale.ROOT))) continue;
                boolean shortValue = base.length() < MIN_SECRET_LENGTH;
                for (String form : encodings(base)) {
                    if (seen.add(form)) forms.add(new VaultForm(e.getKey(), form, shortValue && form.equals(base)));
                }
            }
        }
        forms.sort(Comparator.comparingInt((VaultForm f) -> -f.form().length())
                .thenComparing(VaultForm::key).thenComparing(VaultForm::form));
        return List.copyOf(forms);
    }

    /**
     * What splits a line into the words that can be key material: blanks, what stands around a
     * value, and an '=' that is no padding -- "WG_PRIVATE_KEY=yAnz...=" is a name and a key.
     */
    private static final java.util.regex.Pattern PIECE_SPLIT = java.util.regex.Pattern.compile(
            "[\\s\\p{Cf}:,;'\"()\\[\\]{}<>]+|=(?=[^=])", java.util.regex.Pattern.UNICODE_CHARACTER_CLASS);

    /** A JSON Web Token: three base64url segments joined by dots. */
    private static final java.util.regex.Pattern JWT = java.util.regex.Pattern.compile(
            "[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");

    /** Key material's alphabet: base64's, base64url's and hex's. */
    private static final java.util.regex.Pattern KEY_ALPHABET = java.util.regex.Pattern.compile("[A-Za-z0-9+/=_-]+");

    /**
     * The parts of a value of more than one line that a text can hold on their own: each line of
     * {@link #MIN_SECRET_LENGTH} characters or more but a PEM block's armor -- a text shown a line
     * at a time, the live call's reasoning, held an SSH key whole, a line in each frame; a
     * config's "PrivateKey = ...=" line, alone, held its key -- and each word of a line that is
     * key material ({@link #keyLike}), printed without its line, and the value a line pairs with
     * a secret's name ({@link #pairedValue}). Lines are split also at "\n"
     * written inside the value, as a JSON credential writes its key. Not a PEM armor line: it is
     * every such key's, and taken as this one's, no other key's block was found by it
     * (secretsIn). Other lines of a structured credential -- a kubeconfig's "clusters:" -- are
     * replaced where the very line stands elsewhere: store a token, not the whole config.
     */
    private static java.util.Set<String> piecesOf(String value) {
        var out = new java.util.LinkedHashSet<String>();
        if (value.indexOf('\n') < 0 && !value.contains("\\n")) return out;
        for (String line : value.split("\r?\n|\\\\n")) {
            String l = line.strip();
            if (l.length() >= MIN_SECRET_LENGTH && !l.startsWith("-----")) out.add(l);
            for (String word : PIECE_SPLIT.split(l)) {
                if (keyLike(word)) out.add(word);
            }
            String paired = pairedValue(l);
            if (paired != null) out.add(paired);
        }
        return out;
    }

    /**
     * The value a line pairs with a secret's name, however short: "DB_PASSWORD=Xk9#mP2v",
     * "password: Xk9#mP2v", .netrc's "... password Xk9#mP2v", and the last field of a .pgpass
     * line, "host:port:db:user:password" -- printed alone, in a curl -u or a URL, it was found by
     * no form. Read by hand, a character at a time: a line's length is no one's to cap.
     */
    private static String pairedValue(String line) {
        int sep = -1;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '=' || c == ':') { sep = i; break; }
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-')) break;
        }
        if (sep > 0 && isSecretName(line.substring(0, sep))) return unquoted(line.substring(sep + 1).strip());
        String[] words = line.split("[\\s\\p{Cf}]+");
        for (int i = 0; i + 1 < words.length; i++) {
            // Not a word of prose after one: "the token value" -- a password has more than
            // lower-case letters in it.
            if (isSecretName(words[i]) && !words[i + 1].chars().allMatch(Character::isLowerCase)) {
                return unquoted(words[i + 1]);
            }
        }
        String[] fields = line.split(":", -1);
        if (fields.length == 5 && !fields[4].isEmpty() && fields[4].indexOf(' ') < 0) return fields[4];
        return null;
    }

    /** {@code s} without the quotes around it, if it is in a pair of them. */
    private static String unquoted(String s) {
        return s.length() >= 2 && "\"'`".indexOf(s.charAt(0)) >= 0 && s.charAt(s.length() - 1) == s.charAt(0)
                ? s.substring(1, s.length() - 1) : s;
    }

    /**
     * Whether a word is key material: a JSON Web Token, or sixteen characters or more of base64's
     * or hex's alphabet, letters and digits both, and of both cases or thirty-two characters long
     * -- a WireGuard key, a token. Not a host name with a digit, a version, a path or an identifier
     * ("db01.internal", "v1.2.3-rc4", "auth_provider_x509_cert_url"), which, taken as the
     * value's own, were replaced in every unrelated text.
     */
    private static boolean keyLike(String word) {
        int end = word.length();
        while (end > 0 && word.charAt(end - 1) == '=') end--;
        String w = word.substring(0, end);
        if (w.length() >= 32 && JWT.matcher(w).matches()) return true;
        if (w.length() < 16 || !KEY_ALPHABET.matcher(w).matches()) return false;
        boolean digit = w.chars().anyMatch(Character::isDigit);
        boolean upper = w.chars().anyMatch(Character::isUpperCase), lower = w.chars().anyMatch(Character::isLowerCase);
        return digit && (upper || lower) && (upper && lower || w.length() >= 32);
    }

    /** A text in every form a program writes it in ({@link #vaultForms}), itself first. */
    private static java.util.Set<String> encodings(String base) {
        var each = new java.util.LinkedHashSet<String>();
        String repr = pythonRepr(base);
        each.add(base);
        each.add(jacksonString(base));
        each.add(pythonJson(base, false));
        each.add(pythonJson(base, true));
        each.add(repr);
        // Composed, as this service composes them: a repr in a skill's result or progress,
        // which the runner writes with json.dumps; a JSON stderr kept inside a JSON column.
        each.add(pythonJson(repr, false));
        each.add(pythonJson(repr, true));
        each.add(jacksonString(jacksonString(base)));
        each.add(pythonJson(pythonJson(base, true), true));
        each.add(java.net.URLEncoder.encode(base, java.nio.charset.StandardCharsets.UTF_8));
        each.add(percentEncoded(base, "_.-~", true));    // Python's quote_plus, requests' query
        each.add(percentEncoded(base, "_.-~/", false));  // Python's quote
        String html = base.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
        each.add(html.replace("'", "&#39;"));
        each.add(html.replace("'", "&#x27;"));           // Python's html.escape
        each.add(base.replace("'", "'\"'\"'"));         // inside shlex.quote's quotes
        each.remove("");
        return each;
    }

    /** {@code s} as the inside of a JSON string, as Jackson writes it. */
    private static String jacksonString(String s) {
        return new String(com.fasterxml.jackson.core.io.JsonStringEncoder.getInstance().quoteAsString(s));
    }

    /**
     * {@code s} as the inside of a JSON string, as Python's {@code json.dumps} writes it: a
     * control character as a backslash, a {@code u} and four lower-case hex digits; with
     * {@code ascii} -- its default -- DEL and everything past ASCII so too, a letter past the
     * basic plane as its two halves.
     */
    private static String pythonJson(String s, boolean ascii) {
        var sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || ascii && c >= 0x7f) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /**
     * {@code s} as Python's {@code repr} writes it, without its quotes: in single quotes, or in
     * double ones when it holds a single quote and no double; the quote it is in, and a
     * backslash, escaped; tab, line feed and carriage return as such; another character Python
     * does not print as itself as a backslash, an x, u or U and its hex digits. What a failed
     * {@code subprocess} call prints its command line in, and {@code str()} of a list or a dict.
     */
    private static String pythonRepr(String s) {
        return pythonEscaped(s, s.indexOf('\'') >= 0 && s.indexOf('"') < 0 ? '"' : '\'');
    }

    /**
     * {@code s} escaped as {@link #pythonRepr} escapes it, inside {@code quote}: as a value put back
     * into a skill's code stands in a literal of that quote (the code's restore_values.py).
     */
    private static String pythonEscaped(String s, char quote) {
        var sb = new StringBuilder(s.length() + 8);
        s.codePoints().forEach(c -> {
            if (c == '\\') sb.append("\\\\");
            else if (c == quote) sb.append('\\').append(quote);
            else if (c == '\t') sb.append("\\t");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == ' ' || c >= 0x20 && c < 0x7f) sb.appendCodePoint(c);
            else if (!pythonPrintable(c)) {
                sb.append(c <= 0xff ? String.format(Locale.ROOT, "\\x%02x", c)
                        : c <= 0xffff ? String.format(Locale.ROOT, "\\u%04x", c)
                        : String.format(Locale.ROOT, "\\U%08x", c));
            } else sb.appendCodePoint(c);
        });
        return sb.toString();
    }

    /**
     * Every way skill code holds {@code value}: as it is; as the code's restore_values.py writes it
     * into a string literal of either quote, an f-string's text (its braces doubled), a bytes
     * literal (UTF-8, every byte but printable ASCII as \xNN), a comment, and after an octal escape
     * (its first digit as \xNN) -- every character but printable ASCII as an escape, the same in
     * every Python whatever Unicode it knows; as Python's repr writes it; and as json.dumps does.
     */
    public static List<String> restoredForms(String value) {
        var forms = new java.util.LinkedHashSet<String>();
        forms.add(value);
        for (char q : new char[] {'\'', '"'}) {
            String str = restoredInString(value, q);
            forms.add(str);
            forms.add(str.replace("{", "{{").replace("}", "}}"));
            forms.add(restoredInBytes(value, q));
            if (!value.isEmpty() && value.charAt(0) >= '0' && value.charAt(0) <= '7') {
                String first = String.format(Locale.ROOT, "\\x%02x", (int) value.charAt(0));
                forms.add(first + restoredInString(value.substring(1), q));
                forms.add(first + restoredInBytes(value.substring(1), q));
            }
            forms.add(pythonEscaped(value, q));
        }
        forms.add(restoredInComment(value));
        forms.add(pythonJson(value, false));
        forms.add(pythonJson(value, true));
        forms.remove("");
        return List.copyOf(forms);
    }

    /** {@code value} as restore_values.py writes it inside a string literal of {@code quote}. */
    static String restoredInString(String value, char quote) {
        var sb = new StringBuilder(value.length() + 8);
        value.codePoints().forEach(c -> {
            if (c == '\\') sb.append("\\\\");
            else if (c == quote) sb.append('\\').append(quote);
            else if (c >= 0x20 && c < 0x7f) sb.appendCodePoint(c);
            else sb.append(escapedChar(c));
        });
        return sb.toString();
    }

    /** {@code value} as restore_values.py writes it inside a bytes literal of {@code quote}: its UTF-8. */
    static String restoredInBytes(String value, char quote) {
        var sb = new StringBuilder(value.length() * 2);
        for (byte b : value.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c == '\\') sb.append("\\\\");
            else if (c == quote) sb.append('\\').append(quote);
            else if (c >= 0x20 && c < 0x7f) sb.append((char) c);
            else sb.append(String.format(Locale.ROOT, "\\x%02x", c));
        }
        return sb.toString();
    }

    /** {@code value} as restore_values.py writes it into a comment. */
    static String restoredInComment(String value) {
        var sb = new StringBuilder(value.length() + 8);
        value.codePoints().forEach(c -> {
            if (c >= 0x20 && c < 0x7f) sb.appendCodePoint(c);
            else sb.append(escapedChar(c));
        });
        return sb.toString();
    }

    /** A character that is not printable ASCII, as restore_values.py escapes it. */
    private static String escapedChar(int c) {
        return switch (c) {
            case '\n' -> "\\n";
            case '\r' -> "\\r";
            case '\t' -> "\\t";
            default -> c < 0x100 ? String.format(Locale.ROOT, "\\x%02x", c)
                    : c < 0x10000 ? String.format(Locale.ROOT, "\\u%04x", c)
                    : String.format(Locale.ROOT, "\\U%08x", c);
        };
    }

    /** Whether Python's {@code str.isprintable} holds for the character: not a control, format, separator or unassigned one. */
    private static boolean pythonPrintable(int c) {
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
                 Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                 Character.SPACE_SEPARATOR -> false;
            default -> true;
        };
    }

    /**
     * {@code s} percent-encoded as Python's {@code urllib.parse} does it -- and so {@code requests}
     * -- leaving letters, digits and {@code safe} as they are, a blank as {@code +} when
     * {@code plus}: Java's URLEncoder encodes '~' and leaves '*', and Python the other way.
     */
    private static String percentEncoded(String s, String safe, boolean plus) {
        var sb = new StringBuilder(s.length() * 2);
        for (byte b : s.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c < 0x80 && (Character.isLetterOrDigit(c) || safe.indexOf(c) >= 0)) sb.append((char) c);
            else if (c == ' ' && plus) sb.append('+');
            else sb.append(String.format(Locale.ROOT, "%%%02X", c));
        }
        return sb.toString();
    }

    /**
     * Where the vault value {@code value} stands in {@code text}, from {@code from} on, or -1:
     * anywhere, from {@link #MIN_SECRET_LENGTH} characters; as a word of its own -- no letter,
     * digit or '_' just before or after it -- from {@link #MIN_VAULT_WORD}. The one rule the
     * filter removes vault values by and the gateway checks that it did.
     */
    public static int vaultValueAt(String text, String value, int from) {
        if (text == null || value == null || value.length() < MIN_VAULT_WORD) return -1;
        if (value.length() >= MIN_SECRET_LENGTH) return text.indexOf(value, from);
        if (NOT_VALUES.contains(value.toLowerCase(Locale.ROOT))) return -1;
        return wordAt(text, value, from);
    }

    /**
     * Where {@code value} stands in {@code text} as a word of its own -- no letter, digit or '_'
     * just before or after it -- from {@code from} on, or -1. A JSON escape before it is no part
     * of a word: in {@code "Password:\nadmin12"} the {@code n} is the line break's.
     */
    /**
     * Whether a JSON escape ends just before {@code at}: n, t, r, b or f after a backslash that is
     * not itself escaped -- in {@code C:\\nadmin12} the n is a letter of the word.
     */
    private static boolean escapeBefore(String text, int at) {
        if (at < 2 || "ntrbf".indexOf(text.charAt(at - 1)) < 0) return false;
        int backslashes = 0;
        for (int i = at - 2; i >= 0 && text.charAt(i) == '\\'; i--) backslashes++;
        return backslashes % 2 == 1;
    }

    private static int wordAt(String text, String value, int from) {
        for (int at = text.indexOf(value, from); at >= 0; at = text.indexOf(value, at + 1)) {
            int end = at + value.length();
            boolean startsWord = at == 0 || !wordChar(text.charAt(at - 1)) || escapeBefore(text, at);
            if (startsWord && (end >= text.length() || !wordChar(text.charAt(end)))) {
                return at;
            }
        }
        return -1;
    }

    /**
     * Whether {@code value} -- a tool call's arguments, a skill's code -- holds a secret this
     * filter removed: {@link #SECRET_REMOVED} or a {@code «vault:KEY»} marker. Neither is a value,
     * and written anywhere -- as a router's WiFi key, in a config file -- it replaces the secret
     * with the marker's own text.
     */
    public static boolean holdsRemovedSecret(Object value) {
        if (value instanceof String s) return s.contains(SECRET_REMOVED) || s.contains(VAULT_MARK);
        if (value instanceof Map<?, ?> m) {
            for (var e : m.entrySet()) {
                if (holdsRemovedSecret(e.getKey()) || holdsRemovedSecret(e.getValue())) return true;
            }
        }
        if (value instanceof List<?> l) {
            for (Object o : l) if (holdsRemovedSecret(o)) return true;
        }
        return false;
    }

    // ── in ──

    /**
     * {@code text} with every placeholder the user's table knows put back to its value. A
     * placeholder that is the whole of a quoted string whose value holds that quote is put back
     * between the other quotes, so code stays code: {@code '<ssid_1>'} for Example Guest's WiFi is
     * {@code "Example Guest's WiFi"}.
     */
    public String restore(String userId, String text) {
        if (text == null || text.indexOf('<') < 0) return text;
        Table table = null;
        StringBuilder sb = null;
        int from = 0;
        int n = text.length();
        for (int i = text.indexOf('<'); i >= 0 && i < n; i = text.indexOf('<', i + 1)) {
            int end = placeholderEnd(text, i);
            if (end < 0) continue;
            if (table == null) table = table(userId);
            String value = table.value(text.substring(i, end));
            if (value == null) continue;
            if (sb == null) sb = new StringBuilder(n);
            sb.append(text, from, i);
            char quote = i > from ? text.charAt(i - 1) : 0;
            char other = quote == '\'' ? '"' : '\'';
            if (isQuote(quote) && end < n && text.charAt(end) == quote && value.indexOf(quote) >= 0
                    && value.indexOf(other) < 0) {
                sb.setCharAt(sb.length() - 1, other);
                sb.append(value).append(other);
                from = end + 1;
            } else {
                sb.append(value);
                from = end;
            }
            i = from - 1;
        }
        return sb == null ? text : sb.append(text, from, n).toString();
    }

    /** The end of a placeholder's shape -- {@code <kind_n>} -- that starts at {@code i}, or -1. */
    private static int placeholderEnd(String text, int i) {
        int n = text.length();
        if (i >= n || text.charAt(i) != '<') return -1;
        int j = i + 1;
        while (j < n && text.charAt(j) >= 'a' && text.charAt(j) <= 'z') j++;
        if (j == i + 1 || j >= n || text.charAt(j) != '_') return -1;
        int k = j + 1;
        while (k < n && isDigit(text.charAt(k))) k++;
        if (k == j + 1 || k >= n || text.charAt(k) != '>') return -1;
        return k + 1;
    }

    /**
     * {@link #restore} over every string in a JSON-shaped value, keys and values: a tool call's
     * arguments. The same object when it names no placeholder the table knows.
     */
    public Object restoreTree(String userId, Object value) {
        if (value instanceof String s) return restore(userId, s);
        boolean changed = false;
        if (value instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<Object, Object>();
            for (var e : m.entrySet()) {
                Object k = restoreTree(userId, e.getKey());
                Object v = restoreTree(userId, e.getValue());
                changed |= k != e.getKey() || v != e.getValue();
                out.put(k, v);
            }
            return changed ? out : value;
        }
        if (value instanceof List<?> l) {
            var out = new ArrayList<Object>(l.size());
            for (Object o : l) {
                Object v = restoreTree(userId, o);
                changed |= v != o;
                out.add(v);
            }
            return changed ? out : value;
        }
        return value;
    }

    // ── the table ──

    private Table table(String userId) {
        String user = userId == null ? "system" : userId;
        return tables.computeIfAbsent(user, Table::new);
    }

    /** One user's placeholders, both ways, as the database holds them. */
    private final class Table {
        private final String user;
        private final Map<String, Integer> numbers = new HashMap<>();   // kind tag + NUL + value -> n
        private final Map<String, String> values = new HashMap<>();     // "<kind_n>" -> value
        private final int[] last = new int[Kind.values().length];

        Table(String user) {
            this.user = user;
            if (jdbc == null) return;
            for (var row : jdbc.queryForList(
                    "SELECT kind, n, value FROM privacy_placeholders WHERE user_id = ?", user)) {
                Kind kind;
                try {
                    kind = Kind.valueOf(String.valueOf(row.get("kind")).toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException unknown) {
                    continue;
                }
                int n = ((Number) row.get("n")).intValue();
                remember(kind, n, String.valueOf(row.get("value")));
            }
        }

        private void remember(Kind kind, int n, String value) {
            numbers.put(kind.tag() + '\0' + value, n);
            values.put("<" + kind.tag() + "_" + n + ">", value);
            last[kind.ordinal()] = Math.max(last[kind.ordinal()], n);
        }

        synchronized String placeholder(Kind kind, String value) {
            Integer n = numbers.get(kind.tag() + '\0' + value);
            if (n == null) {
                n = last[kind.ordinal()] + 1;
                remember(kind, n, value);
                if (jdbc != null) {
                    try {
                        jdbc.update("INSERT INTO privacy_placeholders (user_id, kind, n, value) "
                                + "VALUES (?, ?, ?, ?)", user, kind.tag(), n, value);
                    } catch (RuntimeException e) {
                        // Replaced all the same: only its number may differ after a restart.
                        log.warn("A placeholder could not be stored: {}", e.getClass().getSimpleName());
                    }
                }
            }
            return "<" + kind.tag() + "_" + n + ">";
        }

        synchronized String value(String placeholder) {
            return values.get(placeholder);
        }

        /** Whether it holds {@code value} as an identifier of {@code kind}. */
        synchronized boolean knows(Kind kind, String value) {
            return numbers.containsKey(kind.tag() + '\0' + value);
        }

        /**
         * Every identifier it holds, each as written and as Python and JSON escape it inside a
         * string, to its placeholder: what skill code is searched for ({@link #filterCode}). Not the
         * values that name no device ({@link #namesNoDevice}), nor TEXT.
         */
        synchronized Map<String, String> byValue() {
            var out = new HashMap<String, String>();
            for (var e : numbers.entrySet()) {
                int nul = e.getKey().indexOf('\0');
                Kind kind = Kind.valueOf(e.getKey().substring(0, nul).toUpperCase(Locale.ROOT));
                String value = e.getKey().substring(nul + 1);
                if (kind == Kind.TEXT || value.isEmpty() || namesNoDevice(kind, value)) continue;
                String placeholder = "<" + kind.tag() + "_" + e.getValue() + ">";
                for (String form : restoredForms(value)) out.putIfAbsent(form, placeholder);
            }
            return out;
        }

        /** The SSIDs and hostnames it holds that are long enough to be looked for anywhere. */
        synchronized Map<Kind, java.util.Set<String>> named() {
            var out = new java.util.EnumMap<Kind, java.util.Set<String>>(Kind.class);
            for (Kind kind : List.of(Kind.SSID, Kind.HOST)) out.put(kind, new java.util.HashSet<>());
            for (var e : numbers.keySet()) {
                int nul = e.indexOf('\0');
                Kind kind = Kind.valueOf(e.substring(0, nul).toUpperCase(Locale.ROOT));
                String value = e.substring(nul + 1);
                // A value learned before the rule that names no device (namesNoDevice) -- "host",
                // "unavailable" -- keeps its number, and is put back where a reply names it, but is
                // looked for nowhere: the rows are kept, not deleted.
                if (out.containsKey(kind) && value.length() >= MIN_KNOWN_LENGTH && !namesNoDevice(kind, value)) {
                    out.get(kind).add(value);
                }
            }
            return out;
        }
    }

    // ── the detectors ──

    /**
     * Every secret and identifier in {@code s}, in order, none overlapping: a secret wins an
     * overlap, then what a detector found, then a known SSID or hostname standing as a word --
     * one in {@code known} (the user's table), as it reads or as json.dumps writes it, or one
     * this text names.
     */
    static List<Finding> find(String s, Map<Kind, java.util.Set<String>> known) {
        var secrets = new ArrayList<Finding>();
        var ids = new ArrayList<Finding>();
        pemBlocks(s, secrets);
        sshKeys(s, ids);
        passwordHashes(s, secrets);
        tokens(s, secrets);
        urlPasswords(s, secrets);
        wifiQr(s, secrets, ids);
        namedValues(s, secrets, ids);
        emails(s, ids);
        phones(s, ids);
        ibans(s, ids);
        cards(s, ids);
        macs(s, ids);
        ipv4(s, ids);
        ipv6(s, ids);
        literals(s, ids);
        // A sentinel or a generic name found where an SSID or a host's name is written names no
        // device: it is not replaced, and not learned (namesNoDevice).
        ids.removeIf(f -> namesNoDevice(f.kind(), f.valueIn(s)));
        // What to look for as a word, each as it is written, with the kind and value it stands for.
        var needles = new HashMap<String, Finding>();
        for (var e : known.entrySet()) {
            for (String v : e.getValue()) {
                needles.put(v, new Finding(0, 0, e.getKey(), v));
                needles.putIfAbsent(asciiJson(v), new Finding(0, 0, e.getKey(), v));
            }
        }
        for (Finding f : ids) {
            if ((f.kind() == Kind.SSID || f.kind() == Kind.HOST) && f.end() - f.start() >= MIN_KNOWN_LENGTH) {
                needles.putIfAbsent(s.substring(f.start(), f.end()), f);
            }
        }
        var again = standingAsWords(s, needles);
        if (secrets.isEmpty() && ids.isEmpty() && again.isEmpty()) return List.of();
        var covered = new BitSet(s.length());
        var kept = new ArrayList<Finding>();
        Comparator<Finding> order = Comparator.comparingInt(Finding::start)
                .thenComparing(Comparator.comparingInt(Finding::end).reversed());
        for (List<Finding> kind : List.of(secrets, ids, again)) {
            kind.sort(order);
            for (Finding f : kind) {
                if (f.end() <= f.start()) continue;
                int taken = covered.nextSetBit(f.start());
                if (taken >= 0 && taken < f.end()) continue;
                covered.set(f.start(), f.end());
                kept.add(f);
            }
        }
        kept.sort(Comparator.comparingInt(Finding::start));
        return kept;
    }

    /**
     * Where each of {@code needles} stands in {@code s} as a word: with no letter, digit or '_'
     * just before or after it. One pass, looking up the needles that start with the two
     * characters at each word's start, the longest first.
     */
    private static List<Finding> standingAsWords(String s, Map<String, Finding> needles) {
        var byStart = new HashMap<Integer, List<String>>();
        for (String v : needles.keySet()) {
            byStart.computeIfAbsent((v.charAt(0) << 16) | v.charAt(1), k -> new ArrayList<>()).add(v);
        }
        var out = new ArrayList<Finding>();
        if (byStart.isEmpty()) return out;
        for (var list : byStart.values()) list.sort((a, b) -> b.length() - a.length());
        int n = s.length();
        for (int i = 0; i + 1 < n; i++) {
            if (i > 0 && wordChar(s.charAt(i - 1))) continue;
            var candidates = byStart.get((s.charAt(i) << 16) | s.charAt(i + 1));
            if (candidates == null) continue;
            for (String c : candidates) {
                int end = i + c.length();
                if (s.startsWith(c, i) && (end >= n || !wordChar(s.charAt(end)))) {
                    Finding what = needles.get(c);
                    out.add(new Finding(i, end, what.kind(), what.valueIn(s)));
                    i = end - 1;
                    break;
                }
            }
        }
        return out;
    }

    /**
     * {@code v} as json.dumps writes it inside a string: quotes and backslashes escaped, and
     * every character but printable ASCII as a u-escape of four hex digits.
     */
    private static String asciiJson(String v) {
        var sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20 || c > 0x7e) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }

    private static boolean wordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    // PEM private keys: from -----BEGIN ...PRIVATE KEY----- to its -----END ...-----, or to the
    // end of the text when it was cut off -- half a key is still a key.
    private static void pemBlocks(String s, List<Finding> out) {
        int from = 0, at;
        while ((at = s.indexOf("-----BEGIN ", from)) >= 0) {
            int label = at + "-----BEGIN ".length();
            int close = label;
            while (close < s.length() && s.charAt(close) != '\n' && !s.startsWith("-----", close)) close++;
            if (close >= s.length() || !s.startsWith("-----", close)
                    || !s.substring(label, close).contains("PRIVATE KEY")) {
                from = label;
                continue;
            }
            int end = s.indexOf("-----END ", close + 5);
            int stop;
            if (end < 0) {
                stop = s.length();
            } else {
                int tail = s.indexOf("-----", end + "-----END ".length());
                stop = tail < 0 ? s.length() : tail + 5;
            }
            out.add(new Finding(at, stop, null));
            from = stop;
        }
    }

    /** The key types whose SSH key blob {@link #sshKeys} removes; each blob begins with "AAAA". */
    private static final List<String> SSH_KEY_TYPES = List.of(
            "sk-ssh-ed25519@openssh.com", "sk-ecdsa-sha2-nistp256@openssh.com",
            "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521",
            "ssh-ed25519", "ssh-rsa", "ssh-dss");

    /**
     * SSH key material: a key-type word, whitespace, then the base64 blob, which for each of these
     * types begins with "AAAA" -- the wire format's length-prefixed type name. The blob is removed
     * and the type word kept, so a line reads {@code ... ssh-ed25519 <key_1> comment}. The fixed
     * type word plus the "AAAA" start make a match near-certain; a bare high-entropy token in
     * prose -- a service secret a journal printed -- has no such anchor and is left to the named-value
     * and vault passes, where a generic entropy rule here would take git shas, sha256 digests and
     * base64 data with it. The longer {@code sk-}/{@code ecdsa} names come first so the shorter ones
     * do not match inside them. The blob is public-key material -- an identifier, not a secret (the
     * private key is the PEM, {@link #pemBlocks}) -- so it is a reversible {@code <key_n>} placeholder,
     * put back on the way out ({@link #restore}), and a task that adds the key still has it.
     */
    private static void sshKeys(String s, List<Finding> out) {
        for (String type : SSH_KEY_TYPES) {
            int from = 0, at;
            while ((at = s.indexOf(type, from)) >= 0) {
                from = at + type.length();
                // A word boundary before the type: not "my-ssh-rsa-helper".
                if (at > 0 && (isAsciiAlnum(s.charAt(at - 1)) || s.charAt(at - 1) == '-'
                        || s.charAt(at - 1) == '.')) continue;
                int p = from;
                while (p < s.length() && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
                if (p == from || !s.startsWith("AAAA", p)) continue;   // a blob, set off from the word
                int end = run(s, p, Redactor::isBase64Char);
                if (end - p < 40) continue;   // too short to be a real key blob
                out.add(new Finding(p, end, Kind.KEY));
                from = end;
            }
        }
    }

    private static boolean isBase64Char(int c) {
        return isAsciiAlnum(c) || c == '+' || c == '/' || c == '=';
    }

    private static final Set<String> HASH_IDS =
            Set.of("1", "5", "6", "2a", "2b", "2x", "2y", "y", "apr1", "argon2i", "argon2d", "argon2id");

    // crypt(3) hashes: $id$[params$]salt$hash -- $1$, $5$, $6$, bcrypt's $2a$/$2b$/$2y$, yescrypt's
    // $y$, Apache's $apr1$, $argon2...$. The part after the last '$' has at least 16 characters, so
    // $1$2$3 in a shell line is not one.
    private static void passwordHashes(String s, List<Finding> out) {
        int n = s.length();
        for (int i = s.indexOf('$'); i >= 0; i = s.indexOf('$', i + 1)) {
            if (i > 0 && (Character.isLetterOrDigit(s.charAt(i - 1)) || s.charAt(i - 1) == '$')) continue;
            int idEnd = i + 1;
            while (idEnd < n && idEnd - i <= 9 && Character.isLetterOrDigit(s.charAt(idEnd))) idEnd++;
            if (idEnd >= n || s.charAt(idEnd) != '$' || !HASH_IDS.contains(s.substring(i + 1, idEnd))) continue;
            int end = idEnd + 1;
            while (end < n && hashChar(s.charAt(end))) end++;
            int lastDollar = s.lastIndexOf('$', end - 1);
            if (lastDollar <= idEnd || end - lastDollar - 1 < 16) continue;
            out.add(new Finding(i, end, null));
            i = end - 1;
        }
    }

    private static boolean hashChar(char c) {
        return isAsciiAlnum(c) || c == '.' || c == '/' || c == '$' || c == '=' || c == ',' || c == '+' || c == '-';
    }

    // JWTs, and tokens in a format a provider made recognisable on purpose. A Telegram bot's token
    // is found after the "bot" its API URLs write before it, too, and that word is kept.
    private static void tokens(String s, List<Finding> out) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            if (i > 0 && tokenChar(s.charAt(i - 1))
                    && !(isDigit(s.charAt(i)) && i >= 3 && s.startsWith("bot", i - 3)
                            && (i == 3 || !tokenChar(s.charAt(i - 4))))) continue;
            int end = knownToken(s, i);
            if (end > i) {
                out.add(new Finding(i, end, null));
                i = end - 1;
            }
        }
    }

    /** The end of a token in a known format starting at {@code i}, or -1. */
    private static int knownToken(String s, int i) {
        char c = s.charAt(i);
        if (c == 'e' && s.startsWith("eyJ", i)) {
            int e1 = run(s, i, Redactor::tokenChar);
            if (e1 - i < 10 || e1 >= s.length() || s.charAt(e1) != '.' || !s.startsWith("eyJ", e1 + 1)) return -1;
            int e2 = run(s, e1 + 1, Redactor::tokenChar);
            if (e2 - e1 - 1 < 10 || e2 >= s.length() || s.charAt(e2) != '.') return -1;
            return run(s, e2 + 1, Redactor::tokenChar);
        }
        if (c == 's' && s.startsWith("sk-", i)) {
            int end = run(s, i, Redactor::tokenChar);
            String body = s.substring(i + 3, end);
            if (s.startsWith("sk-ant-", i)) return end - i - 7 >= 20 ? end : -1;
            return body.length() >= 20 && body.chars().anyMatch(Character::isDigit)
                    && body.chars().anyMatch(Character::isUpperCase)
                    && body.chars().anyMatch(Character::isLowerCase) ? end : -1;
        }
        if (c == 'g') {
            for (String p : List.of("ghp_", "gho_", "ghu_", "ghs_", "ghr_")) {
                if (s.startsWith(p, i)) {
                    int end = run(s, i + 4, Redactor::isAsciiAlnum);
                    return end - i - 4 >= 30 && boundaryAfter(s, end) ? end : -1;
                }
            }
            if (s.startsWith("github_pat_", i)) {
                int end = run(s, i + 11, ch -> isAsciiAlnum(ch) || ch == '_');
                return end - i - 11 >= 22 ? end : -1;
            }
        }
        if (c == 'x' && s.startsWith("xox", i) && i + 4 < s.length()
                && "bpas".indexOf(s.charAt(i + 3)) >= 0 && s.charAt(i + 4) == '-') {
            int end = run(s, i + 5, ch -> isAsciiAlnum(ch) || ch == '-');
            return end - i - 5 >= 10 ? end : -1;
        }
        if (c == 'o' && s.startsWith("ock_", i)) {   // a key of our own (ApiCallService)
            int end = run(s, i + 4, Redactor::tokenChar);
            return end - i - 4 >= 30 ? end : -1;
        }
        if (c == 'A' && s.startsWith("AKIA", i)) {
            int end = run(s, i + 4, ch -> ch >= '0' && ch <= '9' || ch >= 'A' && ch <= 'Z');
            return end - i - 4 == 16 && boundaryAfter(s, end) ? end : -1;
        }
        if (c == 'A' && s.startsWith("AIza", i)) {
            int end = run(s, i + 4, Redactor::tokenChar);
            return end - i - 4 == 35 ? end : -1;
        }
        if (isDigit(c)) {
            // A Telegram bot's: its id, ':', and 35 characters.
            int id = run(s, i, ch -> ch >= '0' && ch <= '9');
            if (id - i < 6 || id - i > 12 || id >= s.length() || s.charAt(id) != ':') return -1;
            int end = run(s, id + 1, Redactor::tokenChar);
            return end - id - 1 == 35 ? end : -1;
        }
        return -1;
    }

    // The password in a URL's user part: scheme://user:password@host. The user stays.
    private static void urlPasswords(String s, List<Finding> out) {
        int n = s.length();
        for (int at = s.indexOf("://"); at >= 0; at = s.indexOf("://", at + 3)) {
            int colon = -1, i = at + 3;
            while (i < n && "@/?#<>\"' \t\r\n".indexOf(s.charAt(i)) < 0) {
                if (s.charAt(i) == ':' && colon < 0) colon = i;
                i++;
            }
            if (i < n && s.charAt(i) == '@' && colon >= 0 && i > colon + 1 && s.charAt(colon + 1) != '«') {
                out.add(new Finding(colon + 1, i, null));
            }
        }
    }

    // A WiFi QR code's text: WIFI:T:WPA;S:<ssid>;P:<key>;H:false;; -- fields in any order, a ';'
    // ',' ':' '"' or backslash inside a value escaped with a backslash. The SSID is an identifier,
    // the key a secret.
    private static void wifiQr(String s, List<Finding> secrets, List<Finding> ids) {
        int n = s.length();
        for (int at = s.indexOf("WIFI:"); at >= 0; at = s.indexOf("WIFI:", at)) {
            int i = at + 5;
            int scanned = i;   // read up to here: the next code is looked for after it
            while (i + 1 < n && Character.isUpperCase(s.charAt(i)) && s.charAt(i + 1) == ':') {
                char field = s.charAt(i);
                int v = i + 2, end = v;
                var value = new StringBuilder();
                while (end < n && s.charAt(end) != ';' && s.charAt(end) != '\n') {
                    if (s.charAt(end) == '\\' && end + 1 < n && s.charAt(end + 1) != '\n') end++;
                    value.append(s.charAt(end++));
                }
                if (end > v && field == 'S') ids.add(new Finding(v, end, Kind.SSID, value.toString()));
                if (end > v && field == 'P' && s.charAt(v) != '«') secrets.add(new Finding(v, end, null));
                scanned = end;
                if (end >= n || s.charAt(end) != ';') break;
                i = end + 1;
            }
            at = Math.max(scanned, at + 5);
        }
    }

    // Text in a placeholder's shape, <kind_n>: given a placeholder of its own, so a reply that
    // quotes it gets the text back and not a value of the table.
    private static void literals(String s, List<Finding> out) {
        for (int i = s.indexOf('<'); i >= 0; i = s.indexOf('<', i + 1)) {
            int end = placeholderEnd(s, i);
            if (end < 0) continue;
            out.add(new Finding(i, end, Kind.TEXT));
            i = end - 1;
        }
    }

    private static final Set<String> SECRET_WORDS = Set.of("password", "passwd", "pass", "pwd",
            "passphrase", "psk", "secret", "token", "auth", "credential", "credentials",
            "authorization", "apikey", "privatekey", "pincode", "session", "cookie", "sysauth", "bearer");
    /** The words before "token" that make it a paging cursor, not a credential: nextPageToken. */
    private static final Set<String> CURSORS = Set.of("page", "next", "continuation", "sync", "cursor");
    /** An auth scheme, written before the token it carries: "Bearer xyz". */
    private static final Set<String> AUTH_SCHEMES = Set.of("bearer", "basic", "token", "digest", "bot");
    /** Unquoted words that are a type or a constant, not a value: password: str, token = None. */
    private static final Set<String> NOT_VALUES = Set.of("none", "null", "nil", "true", "false",
            "undefined", "yes", "no", "str", "string", "int", "integer", "bool", "boolean", "bytes",
            "float", "number", "any", "object");
    /** What can stand before a name at the start of a line: export, a YAML list item, curl -v's arrows. */
    private static final Set<String> LINE_PREFIXES = Set.of("export", "-", ">", "<");

    /** What a named value is. */
    private enum Field { SECRET, SSID, HOST }

    /**
     * Whether a name -- a vault key, an option, a field -- says its value is a secret: the one
     * rule the filter finds secrets by, the vault's values are chosen for removal by, and a
     * failed call's stored arguments are redacted by (SkillCuratorService). Its last
     * word, digits after it dropped (key1, ssid2): a password, a passphrase, a psk, a token (but a
     * paging cursor's), a secret, a session, a cookie...; a key (but a public one); a pin with a
     * word before it (sim_pin, ROUTER_PIN -- a bare pin is a GPIO's).
     */
    public static boolean isSecretName(String name) {
        return name != null && fieldOf(name, null) == Field.SECRET;
    }

    /**
     * Values found by the name they are written under, line by line: UCI ({@code option ssid
     * 'x'}, {@code config host} sections), {@code uci show} and INI, env and hostapd lines
     * ({@code name=value}), YAML and header lines ({@code name: value}), JSON and Python dicts
     * ({@code "name": "value"}), query strings ({@code ?token=x&}), command-line flags
     * ({@code --password=x}, {@code --password x}, {@code -u user:pass}), Kubernetes' {@code name:}
     * and {@code value:} pairs and {@code iw}'s {@code ssid x}; and the name column of dnsmasq and
     * odhcpd lease lines, {@code arp -a} and dnsmasq's DHCP log lines.
     * <p>
     * An unquoted value where its name starts the line is the rest of the line when the name is
     * a machine's -- {@code name=value} with nothing between, or a name of more than one word or
     * a dotted path ({@code wpa_passphrase: a b c}, nmcli's {@code 802-11-wireless-security.psk:});
     * after a name of one word and a blank, one word, since {@code token: the API token} is prose.
     * In the middle of a line an unquoted value is taken only after {@code name=} with no blank on
     * either side (a log line's {@code password=x}), up to the next blank or delimiter, or as an
     * auth scheme and its token; code is full of {@code name: type}, {@code name = expression}
     * and {@code f(password=password)}, and none of those is taken.
     */
    private static void namedValues(String s, List<Finding> secrets, List<Finding> ids) {
        int n = s.length();
        String section = null;
        boolean secretNext = false;   // the line before named a secret: "- name: DB_PASSWORD"
        for (int ls = 0; ls <= n; ) {
            int nl = s.indexOf('\n', ls);
            int lineEnd = nl < 0 ? n : nl;
            int le = lineEnd > ls && s.charAt(lineEnd - 1) == '\r' ? lineEnd - 1 : lineEnd;
            int first = ls;
            while (first < le && isBlank(s.charAt(first))) first++;
            boolean valueOfSecret = secretNext;
            secretNext = false;
            if (s.startsWith("config ", first)) {
                int w = skipBlanks(s, first + 7, le);
                section = unquote(s.substring(w, runEnd(s, w, le)));
            } else if (s.startsWith("package ", first)) {
                section = null;
            } else if (s.startsWith("option ", first) || s.startsWith("list ", first)) {
                uciOption(s, first, le, section, secrets, ids);
            } else if (valueOfSecret && s.startsWith("value:", first)) {
                int v = skipBlanks(s, first + 6, le);
                int[] span = v < le && isQuote(s.charAt(v)) ? quoted(s, v, le) : trimmed(s, v, le);
                if (span != null) add(Field.SECRET, s, span, true, secrets, ids);
            } else if (!iwSsid(s, first, le, ids) && !nameColumn(s, first, le, ids)
                    && !dhcpLog(s, first, le, ids)) {
                separated(s, ls, first, le, section, secrets, ids);
                flags(s, first, le, secrets, ids);
                secretNext = namesSecret(s, first, le);
            }
            if (nl < 0) break;
            ls = nl + 1;
        }
    }

    /** {@code option NAME VALUE}: the value quoted, or the rest of the line. */
    private static void uciOption(String s, int first, int le, String section,
                                  List<Finding> secrets, List<Finding> ids) {
        int nameStart = skipBlanks(s, s.indexOf(' ', first), le);
        int nameEnd = runEnd(s, nameStart, le);
        Field field = fieldOf(unquote(s.substring(nameStart, nameEnd)), section);
        if (field == null) return;
        int v = skipBlanks(s, nameEnd, le);
        if (v >= le) return;
        int[] span = isQuote(s.charAt(v)) ? quoted(s, v, le) : trimmed(s, v, le);
        if (span != null) add(field, s, span, true, secrets, ids);
    }

    /** Every {@code name=value} and {@code name: value} in the line. */
    private static void separated(String s, int ls, int first, int le, String section,
                                  List<Finding> secrets, List<Finding> ids) {
        int opened = -1, closed = -1;   // where the last '(' and ')' passed in the line are
        for (int p = first; p < le; p++) {
            char c = s.charAt(p);
            if (c == '(') opened = p;
            if (c == ')') closed = p;
            if (c != '=' && c != ':') continue;
            char prev = p > ls ? s.charAt(p - 1) : 0;
            char next = p + 1 < le ? s.charAt(p + 1) : 0;
            if (c == '=' && (next == '=' || next == '>' || prev == '=' || prev == '!' || prev == '<'
                    || prev == '>' || prev == ':')) continue;
            if (c == ':' && (next == '=' || next == ':' || prev == ':' || next == '/')) continue;
            // The name before it, quoted or bare, with blanks allowed between.
            int q = p;
            while (q > ls && isBlank(s.charAt(q - 1))) q--;
            int nameStart, nameEnd, before;
            boolean quotedName = false;
            if (q > ls && isQuote(s.charAt(q - 1))) {
                char quote = s.charAt(q - 1);
                int open = q - 2;
                while (open >= ls && nameChar(s.charAt(open))) open--;
                if (open < ls || s.charAt(open) != quote || open == q - 2) continue;
                nameStart = open + 1;
                nameEnd = q - 1;
                before = open;
                quotedName = true;
            } else {
                nameEnd = q;
                nameStart = q;
                while (nameStart > ls && nameChar(s.charAt(nameStart - 1))) nameStart--;
                if (nameStart == nameEnd) continue;
                before = nameStart;
            }
            String name = s.substring(nameStart, nameEnd);
            boolean flag = !quotedName && name.startsWith("-");
            Field field = fieldOf(name, section);
            if (field == null) continue;
            char ahead = before > ls ? s.charAt(before - 1) : 0;
            boolean query = !quotedName && c == '=' && (ahead == '?' || ahead == '&');
            boolean lineStart = before <= first
                    || before - first <= 8 && LINE_PREFIXES.contains(s.substring(first, before).strip());
            // name=value with nothing between: an env, hostapd or systemd line, a log's field.
            boolean tight = !quotedName && c == '=' && q == p && next != 0 && !isBlank(next);
            int v = skipBlanks(s, p + 1, le);
            int[] span;
            boolean whole = false;
            if (v < le && isQuote(s.charAt(v))) {
                span = quoted(s, v, le);
            } else if (query) {
                int end = v;
                while (end < le && "&# \t\"'<>)]}".indexOf(s.charAt(end)) < 0) end++;
                span = new int[] {v, end, 0};
            } else if (flag && c == '=') {
                span = new int[] {v, runEnd(s, v, le), 0};
            } else if (lineStart) {
                span = trimmed(s, v, le);
                whole = tight || c == ':' && (words(name).size() > 1 || name.indexOf('.') >= 0);
                if (span != null && quotedName && s.charAt(span[1] - 1) == ',') span[1]--;
            } else if (field == Field.SECRET && (span = schemeAndToken(s, v, le)) != null) {
                whole = true;
            } else if (tight) {
                int end = v;
                while (end < le && " \t\"'`;&,)]}<>".indexOf(s.charAt(end)) < 0) end++;
                span = new int[] {v, end, 0};
                // A keyword argument: f(user, password=password) names a variable.
                if (opened > closed && identifier(s.substring(v, end))) continue;
            } else {
                continue;
            }
            if (span == null) continue;
            add(field, s, span, whole, secrets, ids);
            p = Math.max(p, span[1]);
        }
    }

    /** An auth scheme and its token from {@code v} -- {@code Basic dXNlcjpwYXNz}: {start, end, 0}, or null. */
    private static int[] schemeAndToken(String s, int v, int le) {
        int word = run(s, v, Character::isLetter);
        if (word >= le || !isBlank(s.charAt(word))
                || !AUTH_SCHEMES.contains(s.substring(v, word).toLowerCase(Locale.ROOT))) return null;
        int t = skipBlanks(s, word, le);
        int end = t;
        while (end < le && !isBlank(s.charAt(end)) && !isQuote(s.charAt(end))) end++;
        return end > t ? new int[] {v, end, 0} : null;
    }

    /**
     * Command-line flags with their value after a blank: {@code --password x} -- not when the
     * value is the flag's own name in capitals, a help text's placeholder -- and
     * {@code -u user:pass} or {@code --user user:pass}, whose password follows the ':'.
     */
    private static void flags(String s, int first, int le, List<Finding> secrets, List<Finding> ids) {
        for (int i = first; i < le; ) {
            int end = runEnd(s, i, le);
            String flag = s.substring(i, end);
            int v = skipBlanks(s, end, le);
            if (flag.startsWith("--") && flag.indexOf('=') < 0 && v < le && s.charAt(v) != '-'
                    && isSecretName(flag)) {
                int[] span = isQuote(s.charAt(v)) ? quoted(s, v, le) : new int[] {v, runEnd(s, v, le), 0};
                if (span != null && !s.substring(span[0], span[1])
                        .equals(flag.substring(2).toUpperCase(Locale.ROOT).replace('-', '_'))) {
                    add(Field.SECRET, s, span, false, secrets, ids);
                }
            } else if ((flag.equals("-u") || flag.equals("--user")) && v < le) {
                int[] span = isQuote(s.charAt(v)) ? quoted(s, v, le) : new int[] {v, runEnd(s, v, le), 0};
                int colon = span == null ? -1 : span[0];
                while (colon >= 0 && colon < span[1] && s.charAt(colon) != ':') colon++;
                // Not a uid:gid pair, as docker run -u writes one.
                if (colon >= 0 && colon + 1 < span[1] && s.charAt(colon + 1) != '«'
                        && !allDigits(s.substring(colon + 1, span[1]))) {
                    secrets.add(new Finding(colon + 1, span[1], null));
                }
            }
            i = skipBlanks(s, end, le);
        }
    }

    /**
     * Whether the line is {@code name: X} or {@code - name: X} where X is a secret's name, as
     * Kubernetes lists a variable before its {@code value:}.
     */
    private static boolean namesSecret(String s, int first, int le) {
        int i = s.startsWith("- ", first) ? skipBlanks(s, first + 2, le) : first;
        if (!s.startsWith("name:", i)) return false;
        int[] span = trimmed(s, skipBlanks(s, i + 5, le), le);
        return span != null && isSecretName(unquote(s.substring(span[0], span[1])));
    }

    /** {@code iw dev}'s {@code ssid NAME}: the name, and whether the line was one. */
    private static boolean iwSsid(String s, int first, int le, List<Finding> ids) {
        if (!s.startsWith("ssid", first) || first + 4 >= le || !isBlank(s.charAt(first + 4))) return false;
        int v = skipBlanks(s, first + 4, le);
        if (v >= le || s.charAt(v) == '=' || s.charAt(v) == ':') return false;
        int[] span = trimmed(s, v, le);
        if (span != null) ids.add(new Finding(span[0], span[1], Kind.SSID));
        return true;
    }

    /**
     * The name column of a lease line: dnsmasq's {@code <expiry> <mac> <ip> <name> <client-id>},
     * odhcpd's {@code # <iface> <duid> <iaid> <name> <valid> <id> <length> <addresses>}, and
     * {@code arp -a}'s {@code <name> (<ip>) at <mac>}. Whether the line was one.
     */
    private static boolean nameColumn(String s, int first, int le, List<Finding> ids) {
        var starts = new ArrayList<Integer>();
        var ends = new ArrayList<Integer>();
        for (int i = first; i < le && starts.size() < 6; ) {
            int e = runEnd(s, i, le);
            starts.add(i);
            ends.add(e);
            i = skipBlanks(s, e, le);
        }
        java.util.function.IntFunction<String> t = k -> s.substring(starts.get(k), ends.get(k));
        if (starts.size() >= 4 && allDigits(t.apply(0)) && macAt(s, starts.get(1)) == ends.get(1)
                && (t.apply(2).indexOf('.') >= 0 || t.apply(2).indexOf(':') >= 0)) {
            if (!t.apply(3).equals("*")) ids.add(new Finding(starts.get(3), ends.get(3), Kind.HOST));
            return true;
        }
        if (starts.size() >= 6 && t.apply(0).equals("#") && t.apply(2).length() >= 8 && allHex(t.apply(2))
                && (allHex(t.apply(3)) || t.apply(3).equals("ipv4"))
                && (allDigits(t.apply(5)) || t.apply(5).equals("-1"))) {
            if (!t.apply(4).equals("-")) ids.add(new Finding(starts.get(4), ends.get(4), Kind.HOST));
            return true;
        }
        String inParens = starts.size() >= 3 && t.apply(1).startsWith("(") && t.apply(1).endsWith(")")
                ? t.apply(1).substring(1, t.apply(1).length() - 1) : "";
        if (!inParens.isEmpty() && t.apply(2).equals("at")
                && (dottedQuad(inParens) || inParens.indexOf(':') >= 0 && ipv6Head(inParens) != null)) {
            if (!t.apply(0).equals("?")) ids.add(new Finding(starts.get(0), ends.get(0), Kind.HOST));
            return true;
        }
        return false;
    }

    /**
     * dnsmasq's DHCP log line, {@code DHCPACK(br-lan) <ip> <mac> <name>}: the name after the MAC.
     * Whether the line was one.
     */
    private static boolean dhcpLog(String s, int first, int le, List<Finding> ids) {
        int at = -1;
        for (int i = first; i + 5 < le && at < 0; i++) {
            if (s.startsWith("DHCP", i) && (i == first || isBlank(s.charAt(i - 1)))) at = i;
        }
        if (at < 0) return false;
        int open = run(s, at + 4, ch -> ch >= 'A' && ch <= 'Z');
        if (open == at + 4 || open >= le || s.charAt(open) != '(') return false;
        int close = open;
        while (close < le && s.charAt(close) != ')') close++;
        if (close >= le) return false;
        for (int i = skipBlanks(s, close + 1, le); i < le; ) {
            int e = runEnd(s, i, le);
            if (macAt(s, i) == e) {
                int name = skipBlanks(s, e, le);
                if (name < le) ids.add(new Finding(name, runEnd(s, name, le), Kind.HOST));
                break;
            }
            i = skipBlanks(s, e, le);
        }
        return true;
    }

    /** What a value is by its name, or null for a name that says nothing. */
    private static Field fieldOf(String name, String section) {
        String path = name;
        while (path.startsWith("-")) path = path.substring(1);
        String last = path.substring(path.lastIndexOf('.') + 1);
        int bracket = last.indexOf('[');
        if (bracket >= 0) last = last.substring(0, bracket);
        List<String> words = words(last);
        if (words.isEmpty()) return null;
        String w = words.get(words.size() - 1);
        int digits = w.length();
        while (digits > 0 && isDigit(w.charAt(digits - 1))) digits--;
        if (digits > 0) w = w.substring(0, digits);
        String before = words.size() > 1 ? words.get(words.size() - 2) : null;
        if (w.equals("ssid") || w.equals("essid")) return Field.SSID;
        if (w.equals("hostname") || w.equals("name") && "host".equals(before)) return Field.HOST;
        if (words.size() == 1 && w.equals("name") && ("host".equals(section) || path.contains("@host["))) {
            return Field.HOST;
        }
        if (w.equals("token") && before != null && CURSORS.contains(before)) return null;
        if (SECRET_WORDS.contains(w)) return Field.SECRET;
        if (w.equals("key") && !"public".equals(before)) return Field.SECRET;
        if (w.equals("pin") && before != null) return Field.SECRET;
        return null;
    }

    /** A name's words, lowercased: split at '_', '-' and a lower-to-upper case change. */
    private static List<String> words(String name) {
        var out = new ArrayList<String>();
        var w = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean split = c == '_' || c == '-';
            if (!split && Character.isUpperCase(c) && i > 0 && Character.isLowerCase(name.charAt(i - 1))
                    && w.length() > 0) {
                out.add(w.toString());
                w.setLength(0);
            }
            if (split) {
                if (w.length() > 0) out.add(w.toString());
                w.setLength(0);
            } else {
                w.append(Character.toLowerCase(c));
            }
        }
        if (w.length() > 0) out.add(w.toString());
        return out;
    }

    /**
     * The value at {@code span} -- {start, end, the quote around it or 0} -- under a name, if it
     * is a value and not code or nothing. {@code whole}: an unquoted value that is the rest of a
     * line a machine wrote, blanks and all, and no prose.
     */
    private static void add(Field field, String s, int[] span, boolean whole,
                            List<Finding> secrets, List<Finding> ids) {
        int start = span[0], end = span[1];
        char quote = (char) span[2];
        boolean quoted = quote != 0;
        String v = s.substring(start, end);
        String t = v.strip();
        if (t.isEmpty() || t.startsWith("«") || isPlaceholder(t)) return;
        String lower = t.toLowerCase(Locale.ROOT);
        if (field != Field.SECRET) {
            if (t.equals("*") || t.equals("-") || !quoted && NOT_VALUES.contains(lower)) return;
            ids.add(new Finding(start, end, field == Field.SSID ? Kind.SSID : Kind.HOST, unescaped(v, quote)));
            return;
        }
        if (t.chars().allMatch(ch -> ch == '*')) return;              // masked already
        if (t.indexOf('{') >= 0 || t.indexOf('}') >= 0) return;       // a template, an f-string
        if (t.startsWith("$") || t.startsWith("%")) return;           // $PASS, ${PASS}, %s
        if (AUTH_SCHEMES.contains(lower)) return;                     // "Bearer " + token
        if (!quoted) {
            if (call(t)) return;                                      // os.environ["X"], getpass()
            String head = lower.split("[\\s=|,]", 2)[0];
            if (NOT_VALUES.contains(head)) return;                    // None, str, true
            if (dottedIdentifier(t)) return;                          // args.password
            String[] parts = t.split("\\s+");
            if (!whole && parts.length > 1
                    && !(parts.length == 2 && AUTH_SCHEMES.contains(parts[0].toLowerCase(Locale.ROOT)))) {
                return;                                               // prose: "token: the API token"
            }
        }
        secrets.add(new Finding(start, end, null));
    }

    /**
     * Code that reads a value: a name, dotted or not, called or subscripted -- {@code getpass()},
     * {@code os.environ["X"]}.
     */
    private static boolean call(String t) {
        int i = 0;
        if (t.isEmpty() || !(Character.isLetter(t.charAt(0)) || t.charAt(0) == '_')) return false;
        while (i < t.length() && (Character.isLetterOrDigit(t.charAt(i)) || t.charAt(i) == '_'
                || t.charAt(i) == '.')) i++;
        return i < t.length() && (t.charAt(i) == '(' || t.charAt(i) == '[');
    }

    private static boolean identifier(String t) {
        if (t.isEmpty() || !(Character.isLetter(t.charAt(0)) || t.charAt(0) == '_')) return false;
        return t.chars().allMatch(ch -> Character.isLetterOrDigit(ch) || ch == '_');
    }

    private static boolean dottedIdentifier(String t) {
        String[] parts = t.split("\\.", -1);
        if (parts.length < 2) return false;
        for (String p : parts) {
            if (p.isEmpty() || !(Character.isLetter(p.charAt(0)) || p.charAt(0) == '_')) return false;
            for (int i = 1; i < p.length(); i++) {
                char c = p.charAt(i);
                if (!(Character.isLetterOrDigit(c) || c == '_')) return false;
            }
        }
        return true;
    }

    private static boolean isPlaceholder(String t) {
        return placeholderEnd(t, 0) == t.length();
    }

    /**
     * A quoted value from the quote at {@code q}: {start, end, the quote}, or null when it does
     * not close in the line. UCI and the shell write an apostrophe inside a single-quoted value
     * as {@code '\''}, which is part of the value.
     */
    private static int[] quoted(String s, int q, int le) {
        char quote = s.charAt(q);
        for (int j = q + 1; j < le; j++) {
            char c = s.charAt(j);
            if (c == '\\') { j++; continue; }
            if (c != quote) continue;
            if (quote == '\'' && s.startsWith("'\\''", j)) {
                j += 3;
                continue;
            }
            return new int[] {q + 1, j, quote};
        }
        return null;
    }

    /**
     * A quoted value as it reads: a double-quoted one with its JSON escapes undone ({@code \"},
     * {@code \\}, {@code \n}, the u-escapes json.dumps writes for all but ASCII), a single-quoted
     * one with UCI's {@code '\''} an apostrophe again. An unquoted one as it is.
     */
    private static String unescaped(String v, char quote) {
        if (quote == '\'') return v.replace("'\\''", "'");
        if (quote != '"' || v.indexOf('\\') < 0) return v;
        var sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c != '\\' || i + 1 >= v.length()) {
                sb.append(c);
                continue;
            }
            char e = v.charAt(++i);
            switch (e) {
                case 'n' -> sb.append('\n');
                case 't' -> sb.append('\t');
                case 'r' -> sb.append('\r');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'u' -> {
                    if (i + 4 < v.length() && allHex(v.substring(i + 1, i + 5))) {
                        sb.append((char) Integer.parseInt(v.substring(i + 1, i + 5), 16));
                        i += 4;
                    } else {
                        sb.append('u');
                    }
                }
                default -> sb.append(e);
            }
        }
        return sb.toString();
    }

    /** The rest of the line from {@code v}, without the blanks at its end: {start, end, 0}. */
    private static int[] trimmed(String s, int v, int le) {
        int end = le;
        while (end > v && isBlank(s.charAt(end - 1))) end--;
        return end > v ? new int[] {v, end, 0} : null;
    }

    // e-mail addresses: a local part, '@', a domain with a dot and a top-level domain of letters.
    // The '@' may be written as a URL writes it, %40, or as JSON may, as a u-escape: the value is
    // the address with an '@'.
    private static void emails(String s, List<Finding> out) {
        int n = s.length();
        int floor = 0;   // where the last '@' ended: no local part reaches back past it
        for (int at = 0; at < n; at++) {
            int sep = s.charAt(at) == '@' ? 1
                    : s.startsWith("%40", at) ? 3 : s.startsWith("\\u0040", at) ? 6 : 0;
            if (sep == 0) continue;
            int l = at;
            while (l > floor && localChar(s.charAt(l - 1))) l--;
            floor = at + sep;
            while (l < at && s.charAt(l) == '.') l++;
            if (l == at) continue;
            int r = at + sep;
            while (r < n && (isAsciiAlnum(s.charAt(r)) || s.charAt(r) == '.' || s.charAt(r) == '-')) r++;
            while (r > at + sep && (s.charAt(r - 1) == '.' || s.charAt(r - 1) == '-')) r--;
            String domain = s.substring(at + sep, r);
            int dot = domain.lastIndexOf('.');
            if (dot <= 0 || domain.startsWith("-") || domain.contains("..")) continue;
            String tld = domain.substring(dot + 1);
            if (tld.length() < 2 || !tld.chars().allMatch(Character::isLetter)) continue;
            out.add(new Finding(l, r, Kind.EMAIL, s.substring(l, at) + "@" + domain));
        }
    }

    private static boolean localChar(char c) {
        return isAsciiAlnum(c) || c == '.' || c == '_' || c == '%' || c == '+' || c == '-';
    }

    // Phone numbers in international form: '+', a country code, 8 to 15 digits in all, grouped
    // by spaces, dashes, dots or brackets.
    private static void phones(String s, List<Finding> out) {
        int n = s.length();
        for (int i = s.indexOf('+'); i >= 0; i = s.indexOf('+', i + 1)) {
            if (i > 0 && (Character.isLetterOrDigit(s.charAt(i - 1)) || s.charAt(i - 1) == '+')) continue;
            if (i + 1 >= n || s.charAt(i + 1) < '1' || s.charAt(i + 1) > '9') continue;
            int digits = 0, j = i + 1, last = -1;
            while (j < n && digits <= 15) {
                char c = s.charAt(j);
                if (isDigit(c)) {
                    digits++;
                    last = j++;
                    continue;
                }
                int k = j;
                while (k < n && k - j < 2 && " -.()".indexOf(s.charAt(k)) >= 0) k++;
                if (k == j || k >= n || !isDigit(s.charAt(k))) break;
                j = k;
            }
            if (digits < 8 || digits > 15) continue;
            if (last + 1 < n && Character.isLetterOrDigit(s.charAt(last + 1))) continue;
            out.add(new Finding(i, last + 1, Kind.PHONE));
            i = last;
        }
    }

    // IBANs: a country, two check digits and up to 30 more letters and digits, compact or in
    // groups of four, valid by ISO 7064 mod 97.
    private static void ibans(String s, List<Finding> out) {
        int n = s.length();
        for (int i = 0; i + 15 <= n; i++) {
            if (!upper(s.charAt(i)) || !upper(s.charAt(i + 1)) || !isDigit(s.charAt(i + 2))
                    || !isDigit(s.charAt(i + 3))) continue;
            if (i > 0 && Character.isLetterOrDigit(s.charAt(i - 1))) continue;
            char[] chars = new char[34];
            int[] endAt = new int[34];
            int count = 0;
            for (int j = i; j < n && count < 34; ) {
                char c = s.charAt(j);
                if (upper(c) || isDigit(c)) {
                    chars[count] = c;
                    endAt[count++] = ++j;
                } else if (c == ' ' && count % 4 == 0 && j + 1 < n
                        && (upper(s.charAt(j + 1)) || isDigit(s.charAt(j + 1)))) {
                    j++;
                } else {
                    break;
                }
            }
            for (int len = count; len >= 15; len--) {
                int e = endAt[len - 1];
                if (e < n && Character.isLetterOrDigit(s.charAt(e))) continue;
                if (mod97(chars, len) == 1) {
                    out.add(new Finding(i, e, Kind.IBAN));
                    i = e - 1;
                    break;
                }
            }
        }
    }

    private static int mod97(char[] chars, int len) {
        int r = 0;
        for (int k = 0; k < len; k++) {
            char c = chars[(k + 4) % len];
            if (isDigit(c)) {
                r = (r * 10 + (c - '0')) % 97;
            } else {
                r = (r * 100 + (c - 'A' + 10)) % 97;
            }
        }
        return r;
    }

    // Payment card numbers: 13 to 19 digits, compact or in groups of 4 to 6 split by a space or a
    // dash, starting as an issuer's do, valid by Luhn.
    private static void cards(String s, List<Finding> out) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            if (!isDigit(s.charAt(i))) continue;
            int start = i;
            char prev = start > 0 ? s.charAt(start - 1) : ' ';
            boolean okStart = !(Character.isLetterOrDigit(prev) || prev == '_'
                    || (prev == '.' || prev == '-' || prev == ',') && start >= 2 && isDigit(s.charAt(start - 2)));
            var digits = new StringBuilder();
            int j = i, last = i, group = 0;
            boolean groupsOk = true;
            while (j < n) {
                char c = s.charAt(j);
                if (isDigit(c)) {
                    digits.append(c);
                    group++;
                    last = j++;
                } else if ((c == ' ' || c == '-') && j + 1 < n && isDigit(s.charAt(j + 1))) {
                    if (group < 4 || group > 6) groupsOk = false;
                    group = 0;
                    j++;
                } else {
                    break;
                }
            }
            i = last;
            char after = last + 1 < n ? s.charAt(last + 1) : ' ';
            boolean okEnd = !(Character.isLetterOrDigit(after) || after == '_'
                    || (after == '.' || after == ',') && last + 2 < n && isDigit(s.charAt(last + 2)));
            int len = digits.length();
            if (okStart && okEnd && groupsOk && len >= 13 && len <= 19 && issuer(digits) && luhn(digits)) {
                out.add(new Finding(start, last + 1, Kind.CARD));
            }
        }
    }

    private static boolean issuer(CharSequence d) {
        char c = d.charAt(0);
        if (c == '3' || c == '4' || c == '5' || c == '6') return true;
        int four = Integer.parseInt(d.subSequence(0, 4).toString());
        return four >= 2221 && four <= 2720;
    }

    private static boolean luhn(CharSequence d) {
        int sum = 0;
        boolean twice = false;
        for (int k = d.length() - 1; k >= 0; k--) {
            int x = d.charAt(k) - '0';
            if (twice) {
                x *= 2;
                if (x > 9) x -= 9;
            }
            sum += x;
            twice = !twice;
        }
        return sum % 10 == 0;
    }

    // MAC addresses: six pairs of hex digits split by ':' or '-'. The all-zero and broadcast
    // addresses are nobody's.
    private static void macs(String s, List<Finding> out) {
        int n = s.length();
        for (int i = 0; i + 17 <= n; i++) {
            int end = macAt(s, i);
            if (end < 0) continue;
            String v = s.substring(i, end).toLowerCase(Locale.ROOT).replace('-', ':');
            if (!v.equals("00:00:00:00:00:00") && !v.equals("ff:ff:ff:ff:ff:ff")) {
                out.add(new Finding(i, end, Kind.MAC));
            }
            i = end - 1;
        }
    }

    /** The end of a MAC address starting at {@code i}, or -1. */
    private static int macAt(String s, int i) {
        int n = s.length();
        if (i + 17 > n) return -1;
        if (i > 0 && (Character.isLetterOrDigit(s.charAt(i - 1)) || s.charAt(i - 1) == ':'
                || s.charAt(i - 1) == '-')) return -1;
        char sep = s.charAt(i + 2);
        if (sep != ':' && sep != '-') return -1;
        for (int k = 0; k < 6; k++) {
            int g = i + 3 * k;
            if (!isHex(s.charAt(g)) || !isHex(s.charAt(g + 1))) return -1;
            if (k < 5 && s.charAt(g + 2) != sep) return -1;
        }
        int end = i + 17;
        if (end < n && (Character.isLetterOrDigit(s.charAt(end)) || s.charAt(end) == sep)) return -1;
        return end;
    }

    // Public IPv4 addresses. Private, loopback, link-local, CGNAT, documentation, benchmarking,
    // multicast and reserved addresses stay as they are, and so does a dotted number after a
    // letter or among more than four parts -- a version.
    private static void ipv4(String s, List<Finding> out) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            if (!isDigit(s.charAt(i))) continue;
            if (i > 0 && (Character.isLetterOrDigit(s.charAt(i - 1)) || s.charAt(i - 1) == '.'
                    || s.charAt(i - 1) == '_')) continue;
            int[] octets = new int[4];
            int j = i;
            boolean ok = true;
            for (int k = 0; k < 4 && ok; k++) {
                int d = j;
                int v = 0;
                while (j < n && j - d < 3 && isDigit(s.charAt(j))) v = v * 10 + (s.charAt(j++) - '0');
                if (j == d || v > 255 || (j < n && isDigit(s.charAt(j)))) ok = false;
                octets[k] = v;
                if (ok && k < 3) {
                    if (j < n && s.charAt(j) == '.') j++;
                    else ok = false;
                }
            }
            if (!ok) continue;
            if (j < n && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_'
                    || s.charAt(j) == '.' && j + 1 < n && isDigit(s.charAt(j + 1)))) {
                i = j;
                continue;
            }
            if (publicV4(octets[0], octets[1], octets[2])) out.add(new Finding(i, j, Kind.IP));
            i = j - 1;
        }
    }

    private static boolean publicV4(int a, int b, int c) {
        if (a == 0 || a == 10 || a == 127 || a >= 224) return false;
        if (a == 100 && b >= 64 && b <= 127) return false;
        if (a == 169 && b == 254) return false;
        if (a == 172 && b >= 16 && b <= 31) return false;
        if (a == 192 && b == 168) return false;
        if (a == 192 && b == 0 && (c == 0 || c == 2)) return false;
        if (a == 198 && (b == 18 || b == 19)) return false;
        if (a == 198 && b == 51 && c == 100) return false;
        return !(a == 203 && b == 0 && c == 113);
    }

    // Public IPv6 addresses: global unicast, 2000::/3, but the documentation prefix 2001:db8::/32.
    private static void ipv6(String s, List<Finding> out) {
        int n = s.length();
        for (int i = 0; i < n; ) {
            char c = s.charAt(i);
            if (!isHex(c) && c != ':') {
                i++;
                continue;
            }
            int start = i, j = i, colons = 0;
            while (j < n && (isHex(s.charAt(j)) || s.charAt(j) == ':' || s.charAt(j) == '.')) {
                if (s.charAt(j) == ':') colons++;
                j++;
            }
            boolean okStart = start == 0 || !(Character.isLetterOrDigit(s.charAt(start - 1)) || s.charAt(start - 1) == '_');
            boolean okEnd = j >= n || !(Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_');
            int e = j;
            while (e > start && (s.charAt(e - 1) == '.'
                    || s.charAt(e - 1) == ':' && !(e - 2 >= start && s.charAt(e - 2) == ':'))) e--;
            if (okStart && okEnd && colons >= 2) {
                int[] head = ipv6Head(s.substring(start, e));
                if (head != null && head[0] >= 0x2000 && head[0] <= 0x3fff
                        && !(head[0] == 0x2001 && head[1] == 0x0db8)) {
                    out.add(new Finding(start, e, Kind.IP));
                }
            }
            i = j;
        }
    }

    /** The first two groups of a valid IPv6 address, or null when it is not one. */
    private static int[] ipv6Head(String a) {
        int gap = a.indexOf("::");
        if (gap >= 0 && a.indexOf("::", gap + 1) >= 0) return null;
        String[] sides = gap >= 0 ? new String[] {a.substring(0, gap), a.substring(gap + 2)}
                : new String[] {a};
        var head = new ArrayList<Integer>();
        int count = 0;
        for (int side = 0; side < sides.length; side++) {
            if (sides[side].isEmpty()) continue;
            String[] parts = sides[side].split(":", -1);
            for (int k = 0; k < parts.length; k++) {
                String p = parts[k];
                if (p.indexOf('.') >= 0) {
                    // An IPv4 address can only be the last two groups.
                    if (side != sides.length - 1 || k != parts.length - 1 || !dottedQuad(p)) return null;
                    count += 2;
                } else if (p.isEmpty() || p.length() > 4 || !allHex(p)) {
                    return null;
                } else {
                    if (side == 0) head.add(Integer.parseInt(p, 16));
                    count++;
                }
            }
        }
        if (gap >= 0 ? count > 7 : count != 8) return null;
        return new int[] {head.isEmpty() ? 0 : head.get(0), head.size() < 2 ? 0 : head.get(1)};
    }

    private static boolean dottedQuad(String p) {
        String[] o = p.split("\\.", -1);
        if (o.length != 4) return false;
        for (String x : o) {
            if (x.isEmpty() || x.length() > 3 || !allDigits(x) || Integer.parseInt(x) > 255) return false;
        }
        return true;
    }

    // ── characters ──

    private static int run(String s, int from, java.util.function.IntPredicate in) {
        int i = from;
        while (i < s.length() && in.test(s.charAt(i))) i++;
        return i;
    }

    /** The end of the run of non-blank characters from {@code i}, within the line. */
    private static int runEnd(String s, int i, int le) {
        while (i < le && !isBlank(s.charAt(i))) i++;
        return i;
    }

    private static int skipBlanks(String s, int i, int le) {
        if (i < 0) return le;
        while (i < le && isBlank(s.charAt(i))) i++;
        return i;
    }

    private static String unquote(String t) {
        return t.length() >= 2 && isQuote(t.charAt(0)) && t.charAt(t.length() - 1) == t.charAt(0)
                ? t.substring(1, t.length() - 1) : t;
    }

    private static boolean boundaryAfter(String s, int end) {
        return end >= s.length() || !tokenChar(s.charAt(end));
    }

    private static boolean nameChar(char c) {
        return isAsciiAlnum(c) || c == '_' || c == '-' || c == '.' || c == '@' || c == '[' || c == ']';
    }

    private static boolean tokenChar(int c) {
        return isAsciiAlnum(c) || c == '_' || c == '-';
    }

    private static boolean isAsciiAlnum(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
    }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    private static boolean upper(char c) { return c >= 'A' && c <= 'Z'; }

    private static boolean isHex(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    private static boolean isQuote(char c) { return c == '"' || c == '\''; }

    private static boolean isBlank(char c) { return c == ' ' || c == '\t'; }

    private static boolean allDigits(String t) {
        return !t.isEmpty() && t.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static boolean allHex(String t) {
        return !t.isEmpty() && t.chars().allMatch(c -> isHex((char) c));
    }
}
