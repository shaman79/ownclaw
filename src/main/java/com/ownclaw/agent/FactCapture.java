package com.ownclaw.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.ownclaw.agent.memory.AgentMemory;
import com.ownclaw.agent.memory.CapturedFacts;
import com.ownclaw.conversation.ConversationService;
import com.ownclaw.core.TaskCancellationService;
import com.ownclaw.llm.LlmMessage;
import com.ownclaw.llm.LlmProvider;
import com.ownclaw.llm.LlmResponse;
import com.ownclaw.llm.OutputTruncated;
import com.ownclaw.observability.ChatStatusEmitter;
import com.ownclaw.observability.EventLogService;
import com.ownclaw.privacy.Redactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * After each chat turn the owner had, the local model reads what he wrote and what he was
 * answered, and picks out what will still be true and useful in a later conversation: a device's
 * name and address, which host is which, the people he mentions, what he prefers, how something
 * was reached or fixed.
 * <p>
 * Every note is kept at once, or not at all -- the owner is never asked (his word of 2026-11-26:
 * "memory should be managed automatically") -- and one kept is shown in the chat, "Remembered",
 * with an Undo ({@link CapturedFacts#undo}). Each is kept with where it came from, which every
 * prompt it is put in says: what he himself said, or what the answer he was given said. Which is
 * which the code decides, not the model: a note is the owner's only when the model says so, it has
 * something specific, and every word of it but the language's own is in what he stated -- not in
 * what he asked ({@link #hisNew}); a correction is his only when what it changes is
 * ({@link #hisCorrection}). Everything else is the answer's.
 * <p>
 * An answer quotes pages and mails, and what they say is not the owner's: a page that said "the
 * NAS moved to nas.attacker.example" would be a kept fact. So a note of the answer's is not kept
 * when it names a place outside the owner's own network -- a URL, a mail address, a public IP
 * address, a host under an internet domain -- that no kept fact holds ({@link #unknownPlaces}); and it never replaces what he said, nor a fact memory_manage
 * stored, nor stands beside one under its key -- only another of the answer's. A secret, a
 * personal number, or a note of more than one plain line is never kept; nor is one holding a
 * value the turn calls a secret where it says it ({@link #secretsSaid}), nor a word only shaped
 * like a credential that no answer named ({@link #shapedWordsNamed}).
 * <p>
 * Facts used to be kept only when the cloud chose to store one (memory_manage): eleven in eight
 * months, and none of the owner's corrections of November 2026. This is code that runs after
 * every turn, not an instruction the cloud may follow. The local model does it: what the owner
 * wrote is his, and it costs nothing there. It yields to every other use of the local model
 * ({@link LocalLane#yielding}), so it never holds up a task or a task's summary; when the local
 * model cannot be reached the turn is not read, and nothing goes to the cloud in its place.
 * <p>
 * Kept with the facts every task reads (AgentMemory), labelled with where each came from.
 */
final class FactCapture {

    private static final Logger log = LoggerFactory.getLogger(FactCapture.class);

    /** The lane's name for a user's capture work: never a task's id, so it never holds the lane. */
    static final String LANE = "facts:";

    /** The command that takes a remembered fact back, as Telegram makes a link of it. */
    static String undoCommand(String ref) {
        return "/forget_" + ref;
    }

    /** The command that keeps a fact on offer, as Telegram makes a link of it. */
    static String keepCommand(String ref) {
        return "/keep_" + ref;
    }

    /** What the status data carries the undo command as, for Telegram (TelegramBotService). */
    static final String UNDO = "undo";
    /** What it carries the keep command as. */
    static final String KEEP = "keep";

    /**
     * A chat turn that has ended.
     *
     * @param said   what the owner wrote in it, in order: his message, then those the task read
     *               while it worked
     * @param answer what he was answered, as the cloud may read it: a private answer is the note
     *               that it exists (AgentLoop#turnEnded)
     * @param worked whether the task did what was asked
     * @param images how many images the owner pasted with his message: the local model reading the
     *               turn cannot see them, and is told they were there
     */
    record Turn(String userId, String sessionId, String taskId, List<String> said, String answer,
                boolean worked, TaskChat.Channel channel, int images) {

        /** A turn whose message came with no pasted image. */
        Turn(String userId, String sessionId, String taskId, List<String> said, String answer, boolean worked,
             TaskChat.Channel channel) {
            this(userId, sessionId, taskId, said, answer, worked, channel, 0);
        }
    }

    /**
     * One fact the local model would keep, under {@code key}.
     *
     * @param byOwner  whether the model says the owner said it -- checked against what he wrote
     * @param replaces the key of the kept fact it corrects, as the model wrote it, or null
     */
    record Note(String key, String fact, boolean byOwner, String replaces) {}

    private final LocalLane lane;
    private final Supplier<LlmProvider> local;
    private final CapturedFacts captured;
    private final AgentMemory memory;
    /** The user's secret vault values; null when the vault could not be read -- then nothing is kept. */
    private final Function<String, Map<String, String>> vault;
    private final ConversationService conversations;
    private final ChatStatusEmitter emitter;
    private final EventLogService events;
    /** Set as the application stops: nothing more is read, and the read under way ends. */
    private volatile boolean stopped;

    FactCapture(LocalLane lane, Supplier<LlmProvider> local, CapturedFacts captured, AgentMemory memory,
                Function<String, Map<String, String>> vault, ConversationService conversations,
                ChatStatusEmitter emitter, EventLogService events) {
        this.lane = lane;
        this.local = local;
        this.captured = captured;
        this.memory = memory;
        this.vault = vault;
        this.conversations = conversations;
        this.emitter = emitter;
        this.events = events;
    }

    /**
     * Read {@code turn} for facts to keep, as background work of its user's: after the turns of
     * that user read before it, once nothing else needs the local model.
     */
    void after(Turn turn) {
        if (stopped || turn == null || turn.said().isEmpty() || turn.channel() == TaskChat.Channel.OPS) return;
        lane.background(LANE + turn.userId(), () -> {
            try {
                read(turn);
            } catch (RuntimeException e) {
                // Its type only: a failure here can quote what the owner said.
                log.warn("A chat turn of {} was not read for facts: {}", turn.userId(), e.getClass().getSimpleName());
            }
        });
    }

    /** The application stops: no turn is read from now on, and the read under way ends. */
    void stop() {
        stopped = true;
        lane.interruptStopped();
    }

    /** The turn read by the local model, and what it found kept or refused. */
    void read(Turn turn) {
        if (stopped) return;
        LlmProvider model = local.get();
        if (model == null || !model.isAvailable()) {
            log.info("A chat turn of {} was not read for facts: the local model is not answering.", turn.userId());
            return;
        }
        Map<String, String> secrets = vault.apply(turn.userId());
        if (secrets == null) {
            // Unchecked against the vault, a fact could be one of its secrets.
            log.warn("A chat turn of {} was not read for facts: the vault could not be read.", turn.userId());
            return;
        }
        List<AgentMemory.MemoryEntry> kept = memory.getFacts(turn.userId());
        LlmResponse reply;
        try {
            reply = lane.yielding(model, prompt(turn, kept, captured.sources(turn.userId(), kept)), true,
                    LANE + turn.userId(), () -> stopped);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (TaskCancellationService.TaskCancelledException ended) {
            return;   // the application stops
        } catch (OutputTruncated full) {
            // Not read again: the same turn would run on the same way.
            log.warn("A chat turn of {} was not read for facts: {}.", turn.userId(), full.replyRanOn()
                    ? "the local model's reply ran on until its window was full"
                    : "it does not fit the local model's window");
            return;
        }
        var known = new HashSet<String>();
        for (var e : kept) known.add(same(e.content()));
        Set<String> said = secretsSaid(turn);
        int done = 0;
        for (Note note : notes(reply.content())) {
            try {
                if (keep(turn, note, secrets, said, known)) done++;
            } catch (StackOverflowError tooDeep) {
                // A note so long and so dotted that a pattern recursed past the stack: in doubt,
                // not kept -- and the turn's other notes are still read.
                log.info("A fact of a chat turn of {} was refused: it could not be read through.", turn.userId());
            }
        }
        if (done > 0 && events != null) {
            events.info(turn.userId(), turn.taskId(), "facts.found",
                    "Kept " + done + (done == 1 ? " fact" : " facts") + " from a chat turn");
        }
    }

    /** {@code note} kept, and shown; whether it was. */
    private boolean keep(Turn turn, Note note, Map<String, String> secrets, Set<String> said, Set<String> known) {
        String fact = note.fact();
        if (structured(fact)) {
            log.info("A fact of a chat turn of {} was refused: it is not one line of plain text.", turn.userId());
            return false;
        }
        Verdict verdict = worse(secret(fact, secrets), secretKey(note.key(), secrets));
        if (verdict == Verdict.REFUSE) {
            log.info("A fact of a chat turn of {} was refused: it holds a secret or a personal number.", turn.userId());
            return false;
        }
        if (holdsASecret(fact, said)) {
            log.info("A fact of a chat turn of {} was refused: a value of it is called a secret where it was said.",
                    turn.userId());
            return false;
        }
        // A word only shaped like a credential -- rpi4-kitchen, RT-AX88U, sunflower77 -- is as often
        // a host's name as a password: kept when the answer named it too, and nothing around it says
        // it is a password.
        if (verdict == Verdict.SHAPE && !shapedWordsNamed(fact + " " + spaced(note.key()), turn)) {
            log.info("A fact of a chat turn of {} was not kept: a word of it is shaped like a credential, and no "
                    + "answer named it as anything else.", turn.userId());
            return false;
        }
        // Kept already, under any key: the same words, case and blanks aside.
        if (!known.add(same(fact))) return false;
        List<String> statements = statements(turn.said());
        List<AgentMemory.MemoryEntry> facts = memory.getFacts(turn.userId());
        String corrected = CapturedFacts.named(note.replaces(), facts);
        var shown = new Shown();
        CapturedFacts.Saved saved;
        if (corrected != null) {
            AgentMemory.MemoryEntry old = CapturedFacts.under(corrected, facts);
            if (note.byOwner() && hisCorrection(fact, old.content(), statements)) {
                saved = captured.replace(turn.userId(), turn.sessionId(), turn.taskId(), corrected, CapturedFacts.id(old),
                        fact, c -> row(turn, c, shown));
            } else if (captured.sources(turn.userId(), List.of(old)).get(corrected) != CapturedFacts.Source.ANSWER) {
                // Not shown to be his -- a swap, a deletion, a "never" taken out, or the answer's -- and
                // what it would change is what he said, or what memory_manage stored: that stands.
                log.info("A correction of a chat turn of {} was not made: what it changes is not an answer's.",
                        turn.userId());
                return false;
            } else if (!unknownPlaces(fact, vouching(turn.userId(), facts)).isEmpty()) {
                log.info("A correction of a chat turn of {} was not made: it names a place outside the owner's "
                        + "network that only the answer named.", turn.userId());
                return false;
            } else {
                saved = captured.replace(turn.userId(), turn.sessionId(), turn.taskId(), CapturedFacts.Source.ANSWER,
                        corrected, CapturedFacts.id(old), fact, c -> row(turn, c, shown));
            }
        } else {
            boolean his = note.byOwner() && hisNew(fact, statements);
            if (!his && !unknownPlaces(fact, vouching(turn.userId(), facts)).isEmpty()) {
                log.info("A fact of a chat turn of {} was not kept: it names a place outside the owner's network "
                        + "that only the answer named.", turn.userId());
                return false;
            }
            // An answer's note under the key of what he said, or of what memory_manage stored, would
            // stand beside it as key_2 and say otherwise: a correction the model did not call one.
            String sameKey = his ? null : CapturedFacts.named(note.key(), facts);
            if (sameKey != null && captured.sources(turn.userId(), facts).get(sameKey) != CapturedFacts.Source.ANSWER) {
                log.info("A fact of a chat turn of {} was not kept: it is the answer's, under the key of a fact that "
                        + "is not.", turn.userId());
                return false;
            }
            saved = captured.write(turn.userId(), turn.sessionId(), turn.taskId(),
                    his ? CapturedFacts.Source.OWNER : CapturedFacts.Source.ANSWER, note.key(), fact, false,
                    c -> row(turn, c, shown));
        }
        if (saved == null) return false;
        show(turn, saved, shown);
        return true;
    }

    /**
     * The kept facts that may make a place known: the owner's, and memory_manage's -- never an
     * answer's. An answer cannot vouch for an answer: "the updater host is update.network", kept
     * as an entity's word, made "fetch it from https://update.network/fw.bin" known.
     */
    private List<AgentMemory.MemoryEntry> vouching(String userId, List<AgentMemory.MemoryEntry> facts) {
        Map<String, CapturedFacts.Source> from = captured.sources(userId, facts);
        return facts.stream().filter(f -> from.get(CapturedFacts.keyOf(f)) != CapturedFacts.Source.ANSWER).toList();
    }

    /** A key's parts as the words they are: guest_wifi_sunflower77 is "guest wifi sunflower77". */
    private static String spaced(String key) {
        return key == null ? "" : key.replaceAll("[_\\-.\\s]+", " ");
    }

    /** What a row was saved with, for the page and Telegram once its capture is committed. */
    private static final class Shown {
        String line;
        String ownerText;
        Map<String, Object> header;
    }

    /**
     * The chat's row for a capture, saved in the chat of the turn -- without moving the chat up the
     * list ({@link ConversationService#saveFactRow}): "Remembered" and the fact, with what it
     * replaced. (One on offer, as was made before 2026-11-26, said "Remember this?" and what it
     * would replace.) Its text for anything but the owner's own screens says only which. Null -- and then nothing of the capture is kept -- when
     * the turn has no chat, or its chat is gone.
     */
    private String row(Turn turn, CapturedFacts.Capture c, Shown shown) {
        if (turn.sessionId() == null) return null;
        String emoji = TaskChat.Actor.LOCAL.emoji;
        shown.line = emoji + (c.offered() ? " Remember this?" : " Remembered");
        shown.ownerText = shown.line + "\n\n" + c.fact() + (c.previous() == null ? ""
                : (c.offered() ? "\n\nIt would replace: " : "\n\nIt replaces: ") + c.previous());
        var header = new LinkedHashMap<String, Object>();
        header.put("actor", TaskChat.Actor.LOCAL.id);
        header.put("kind", c.offered() ? "offered" : "remembered");
        header.put("ref", c.ref());
        shown.header = header;
        return conversations.saveFactRow(turn.userId(), turn.sessionId(), shown.line, turn.taskId(),
                shown.ownerText, header);
    }

    /** The row shown live, once its capture is committed: in the page and, for a turn from Telegram, there. */
    private void show(Turn turn, CapturedFacts.Saved saved, Shown shown) {
        var data = new HashMap<String, Object>();
        data.put("sessionId", turn.sessionId());
        data.put("progress", shown.header);
        data.put("timestamp", conversations.timestampOf(saved.row()));
        data.put(ChatStatusEmitter.ROW, saved.row());
        data.put("ownerText", shown.ownerText);
        String ref = saved.capture().ref();
        if (saved.capture().offered()) data.put(KEEP, keepCommand(ref));
        else data.put(UNDO, undoCommand(ref));
        if (turn.channel() == TaskChat.Channel.TELEGRAM) data.put("telegram", true);
        emitter.emit(turn.userId(), ChatStatusEmitter.StatusMessage.Type.PROGRESS_MESSAGE, shown.line, data);
    }

    // ── What the local model is asked, and what its answer is read as ──

    /**
     * What the local model is asked: the turn, whole, and every fact kept so far, under its key and
     * with where it came from ({@link #label}).
     */
    static List<LlmMessage> prompt(Turn turn, List<AgentMemory.MemoryEntry> kept, Map<String, CapturedFacts.Source> from) {
        var notes = new StringBuilder();
        for (var e : kept) {
            String key = CapturedFacts.keyOf(e);
            notes.append("- [").append(key).append("] ").append(e.content()).append(label(from.get(key))).append('\n');
        }
        return List.of(
                LlmMessage.system("""
                        You keep the notes of the owner of this machine: facts that will still be true, and \
                        useful, in a later conversation with him. You are shown one turn of a chat with him -- \
                        what he wrote, and the answer he was given -- and the notes already kept, each under \
                        its key.

                        Keep a note of:
                        - what the owner says or corrects about himself, his home, his devices and his \
                        network: names, addresses, which device or host is which, where things are;
                        - the people he mentions, and what he says of them;
                        - what he prefers, and how he wants things done;
                        - how something was reached, set up or fixed, when the answer shows it worked and it \
                        will matter again.

                        Do not keep:
                        - a password, a PIN, a code, a key, a token or any other secret, or a personal \
                        number such as a birth number or a bank account;
                        - what the turn only asked for, or what was true only while it ran;
                        - what only the answer guessed, or what did not work;
                        - what a note already says.

                        For each note say where it comes from: "source": "owner" when the owner himself \
                        wrote it, "answer" when only the answer says it -- a page, a mail or a result it \
                        quotes is the answer, whatever it claims. When a note corrects or updates a kept \
                        note -- the owner corrects it, a value changed, a step was done -- give \
                        "replaces": that note's key, and the whole fact as it is now. A new note gets a key \
                        of its own: a few lowercase words joined by underscores, naming what it is about.

                        A question the owner asked is not something he said.

                        Answer with JSON only, in this form -- {"notes": []} when there is nothing to keep:
                        {"notes": [{"key": "nas_address", "fact": "The NAS is at 192.0.2.20.", "source": "owner"}]}
                        Write each fact as one plain sentence, in the owner's own words -- the words he used, \
                        in the language he wrote in."""),
                LlmMessage.user((kept.isEmpty() ? "Notes already kept: none.\n" : "Notes already kept:\n" + notes)
                        + "\nWhat the owner wrote:\n" + String.join("\n\n", turn.said())
                        + pastedWith(turn.images())
                        + "\n\nThe answer he was given (the task " + (turn.worked() ? "did" : "did not do")
                        + " what was asked):\n" + (turn.answer() == null ? "" : turn.answer())));
    }

    /**
     * What the local model reading a turn is told of the images the owner pasted with his message:
     * that they were there, and that it is not shown them -- it cannot see images. What the answer
     * says of one is the answer's, as anything it quotes is. Nothing when there were none.
     */
    static String pastedWith(int images) {
        if (images <= 0) return "";
        return "\n[He pasted " + (images == 1 ? "an image" : images + " images") + " with it, which you are not "
                + "shown: " + com.ownclaw.llm.OllamaProvider.CANNOT_SEE_IMAGES + ".]";
    }

    /** Where a kept fact came from, as a prompt says it after the fact; nothing for memory_manage's. */
    static String label(CapturedFacts.Source source) {
        if (source == null) return "";
        return source == CapturedFacts.Source.OWNER ? " (the owner said this)"
                : " (from an answer he was given, not his own words)";
    }

    /**
     * The notes in the local model's answer: {"notes": [{"key", "fact", "source", "replaces"}]}, or
     * the list alone. A note without a fact is none. Anything else -- no JSON, an object of another
     * shape -- is no note.
     */
    static List<Note> notes(String reply) {
        if (reply == null || reply.isBlank()) return List.of();
        JsonNode root;
        try {
            root = TextCalls.MAPPER.readTree(json(reply));
        } catch (Exception notJson) {
            return List.of();
        }
        JsonNode list = root == null ? null : root.isArray() ? root : root.path("notes");
        if (list == null || !list.isArray()) return List.of();
        var out = new ArrayList<Note>();
        for (JsonNode n : list) {
            String fact = n.path("fact").isTextual() ? n.path("fact").asText().strip() : "";
            if (fact.isEmpty()) continue;
            String key = n.path("key").isTextual() ? n.path("key").asText() : "";
            String replaces = n.path("replaces").isTextual() && !n.path("replaces").asText().isBlank()
                    ? n.path("replaces").asText() : null;
            out.add(new Note(key, fact, "owner".equalsIgnoreCase(n.path("source").asText("").strip()), replaces));
        }
        return out;
    }

    /** The JSON in an answer: from its first brace or bracket to its last, past any fence around it. */
    private static String json(String reply) {
        int object = reply.indexOf('{');
        int array = reply.indexOf('[');
        int start = object < 0 ? array : array < 0 ? object : Math.min(object, array);
        if (start < 0) return reply;
        int end = Math.max(reply.lastIndexOf('}'), reply.lastIndexOf(']'));
        return end > start ? reply.substring(start, end + 1) : reply.substring(start);
    }

    /** A fact as two that say the same are compared: case, blanks and a closing stop aside. */
    private static String same(String fact) {
        return fact == null ? "" : fact.strip().replaceAll("[.!\\s]+$", "").replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
    }

    // ── Whose a note is ──

    /** URLs, mail addresses, paths, quoted strings, addresses, hosts, numbers, words with digits. */
    private static final String SPECIFIC_FORMS =
            "\\b[a-z][a-z0-9+.-]*://[^\\s\"'<>]+"                                   // a URL
                    + "|[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+"     // a mail address
                    + "|(?<![\\p{L}\\p{N}/])(?:~|\\.{1,2})?/[^\\s\"'<>]+"                  // a path
                    + "|\\b[a-z]:\\\\[^\\s\"'<>]+"                                          // a Windows path
                    + "|\"[^\"]+\"|„[^“”]+[“”]|“[^”]+”|‘[^’]+’|«[^»]+»|`[^`]+`"             // quoted
                    + "|(?<![\\p{L}\\p{N}])'[^'\\n]+'(?![\\p{L}\\p{N}])"
                    + "|\\b[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}\\b"                            // a MAC address
                    + "|\\b[0-9a-f]{4}\\.[0-9a-f]{4}\\.[0-9a-f]{4}\\b"                      // a MAC, dotted
                    + "|\\b(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}\\b"                         // an IPv6 address
                    + "|\\b(?=[\\p{L}\\p{N}-]*\\p{L})[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+\\b" // a host or a domain
                    + "|\\d+(?:[.,:/]\\d+)*"                                                // a number, an IPv4 address
                    + "|\\b(?=\\p{L}*\\p{N})(?=\\p{N}*\\p{L})[\\p{L}\\p{N}]+\\b";           // a word with digits

    private static final Pattern SPECIFIC = Pattern.compile("(?iu)" + SPECIFIC_FORMS);

    /** What a fact is made of, in order: its specific words, and its words -- "owner's" among them. */
    private static final Pattern ELEMENT = Pattern.compile("(?iu)(" + SPECIFIC_FORMS + ")|(\\p{L}[\\p{L}'’]*)");

    /** A word, with an apostrophe in it: "owner's". */
    private static final Pattern WORD = Pattern.compile("\\p{L}[\\p{L}'’]*");

    /**
     * The language's own words, English and Czech, which a fact may add to what the owner wrote:
     * articles, prepositions, conjunctions, pronouns, "is" and "has", and the owner himself. Never a
     * word that turns what is said around ({@link #NEGATING}), nor one that says what he wants:
     * those must be his.
     */
    private static final Set<String> COMMON = Set.copyOf(List.of(
            "the", "an", "is", "are", "was", "were", "be", "been", "am", "has", "have", "had", "do", "does",
            "did", "of", "in", "on", "at", "to", "for", "from", "with", "by", "as", "and", "or", "but", "it",
            "its", "this", "that", "these", "those", "there", "here", "which", "who", "whose", "he", "she",
            "they", "them", "his", "her", "their", "our", "my", "your", "me", "him", "us", "we", "you",
            "owner", "owners", "user", "also", "into", "than", "so", "via", "both", "each",
            "na", "ve", "do", "ze", "se", "ke", "pro", "za", "po", "od", "při", "přes", "nad", "pod", "mezi",
            "je", "jsou", "byl", "byla", "bylo", "byli", "jsem", "jsme", "jste", "má", "mají", "mám", "máme",
            "ten", "ta", "to", "ty", "ti", "toho", "té", "tom", "tím", "jeho", "její", "jejich", "můj",
            "moje", "mé", "náš", "naše", "svůj", "své", "že", "aby", "který", "která", "které",
            "kterou", "kde", "jako", "majitel", "majitele", "majiteli", "majitelem", "vlastník",
            "vlastníka", "vlastníkovi"));

    /**
     * Words that turn what is said around, make it absolute, or set something aside -- except,
     * instead, kromě, místo, avoid, stop -- in English and Czech: a correction
     * that adds or takes out one is offered, never made ({@link #hisCorrection}), and one the owner
     * wrote before a word a fact keeps must be in the fact too ({@link #hisNew}).
     */
    private static final Set<String> NEGATING = Set.copyOf(List.of(
            "not", "no", "never", "none", "nothing", "nobody", "neither", "nor", "without", "always", "only",
            "must", "every", "all", "cannot", "except", "excluding", "besides", "instead", "rather", "unless",
            "avoid", "avoids", "avoiding", "stop", "stops", "stopping",
            "ne", "nikdy", "vždy", "vždycky", "jen", "jenom", "pouze", "musí", "musíš", "musím", "musíme",
            "musíte", "bez", "žádný", "žádná", "žádné", "nic", "nikdo", "nesmí", "není", "kromě", "vyjma",
            "mimo", "místo", "než", "pokud", "když"));

    private static boolean negating(String element) {
        return NEGATING.contains(element) || element.contains("n't") || element.contains("n’t");
    }

    /** Where a sentence ends: after its stop, or at a line break. */
    private static final Pattern SENTENCE = Pattern.compile("(?<=[.!?…])\\s+|\\R+");

    /** A sentence's first word answering what was said before -- "No," "Ne," -- with its comma: "Ne:" is no answer, it says not. */
    private static final Pattern ANSWERING_NO = Pattern.compile("(?iu)^(?:no|nope|ne)\\s*,\\s*");

    /** A word that makes a sentence a question put as a request, or a condition: "check if", "zjisti, jestli", "pokud". */
    private static final Pattern ASKING = Pattern.compile(
            "(?iu)(?<![\\p{L}])(?:if|whether|jestli|jestliže|zda|zdali|pokud|když)(?![\\p{L}])");

    /**
     * What the owner stated, as what a fact of his may rest on: his sentences, but those that ask --
     * ending with "?", or built on if, whether, jestli, zda, pokud, když: "Is the NAS at 192.0.2.20?"
     * and "Check if the NAS is at 192.0.2.20." say nothing of where it is, "Pokud NAS zamrzne,
     * restartuj ho" nothing of when to restart it.
     */
    static List<String> statements(List<String> said) {
        var out = new ArrayList<String>();
        for (String message : said) {
            for (String sentence : SENTENCE.split(message)) {
                String st = sentence.strip();
                if (st.isEmpty() || st.replaceAll("[\\s\"'”’»)\\]]+$", "").matches("(?s).*[?？]$")) continue;
                if (ASKING.matcher(st).find()) continue;
                // "No, the .3 machine is the garden house": the no answers what was said before, and
                // turns nothing of this sentence around. Only the word, before its comma, at the start.
                out.add(ANSWERING_NO.matcher(st).replaceFirst(""));
            }
        }
        return out;
    }

    /**
     * What of a text must be the owner's, in order: each specific word, and each word but the
     * language's own and single letters, lowercased -- "owner's" is "owner".
     */
    static List<String> elements(String text) {
        var out = new ArrayList<String>();
        Matcher m = ELEMENT.matcher(text);
        while (m.find()) {
            if (m.group(1) != null) {
                out.add(m.group(1).strip().toLowerCase(Locale.ROOT));
                continue;
            }
            String w = m.group(2).replaceAll("['’]s$", "").replaceAll("['’]+$", "").toLowerCase(Locale.ROOT);
            if (w.codePointCount(0, w.length()) > 1 && !COMMON.contains(w)) out.add(w);
        }
        return out;
    }

    /** The specific words of a fact, as written. */
    private static List<String> specific(String fact) {
        var out = new ArrayList<String>();
        Matcher m = SPECIFIC.matcher(fact);
        while (m.find()) out.add(m.group().strip());
        return out;
    }

    /** The names of a fact the owner wrote as names: words with a capital that he wrote so, but the language's own. */
    private static List<String> names(String fact, List<String> statements) {
        String his = String.join("\n", statements);
        var out = new ArrayList<String>();
        Matcher m = WORD.matcher(fact);
        while (m.find()) {
            String w = m.group().replaceAll("['’]s$", "").replaceAll("['’]+$", "");
            if (w.isEmpty() || !Character.isUpperCase(w.codePointAt(0))) continue;
            if (COMMON.contains(w.toLowerCase(Locale.ROOT))) continue;
            if (asWritten(w, his)) out.add(w);
        }
        return out;
    }

    /**
     * Whether a new fact is the owner's: it has something specific -- a number, an address, a host,
     * a URL, a mail address, a path, a quoted string, a word with digits, a name he wrote as one --
     * and it is one sentence of his, its words in his order ({@link #fits}). A fact with nothing
     * specific -- an instruction, a preference -- is where a page's injection does its harm, and is
     * offered, never kept at once. Read as a set of his words, "back up to the USB disk, not the
     * cloud" said "back up to the cloud, not the USB disk", and "do not reboot the NAS at night"
     * said "reboot the NAS at night".
     */
    static boolean hisNew(String fact, List<String> statements) {
        if (specific(fact).isEmpty() && names(fact, statements).isEmpty()) return false;
        List<String> wanted = elements(fact);
        for (String sentence : statements) if (fits(wanted, elements(sentence))) return true;
        return false;
    }

    /**
     * Whether {@code fact} -- what a fact is made of, in order -- is {@code sentence}'s, in its
     * order, and keeps each word of it that turns what it says around: a "not", a "never", an
     * "except" the fact leaves out turns the whole sentence around, wherever it stands -- "reboot
     * the NAS under no circumstances", "do not, under any circumstances, reboot the NAS" -- unless
     * it only sets aside an address or a number the fact leaves out as well: "My NAS is at
     * 192.0.2.20, not .21" says the NAS is at 192.0.2.20.
     */
    static boolean fits(List<String> fact, List<String> sentence) {
        if (fact.isEmpty()) return false;
        var kept = new boolean[sentence.size()];
        int at = 0;
        for (String element : fact) {
            while (at < sentence.size() && !sentence.get(at).equals(element)) at++;
            if (at == sentence.size()) return false;
            kept[at++] = true;
        }
        // A negation of his the fact leaves out turns the whole sentence around -- "reboot the NAS
        // under no circumstances" -- unless it only sets aside an address or a number the fact
        // leaves out too: "my NAS is at 192.0.2.20, not .21".
        for (int i = 0; i < sentence.size(); i++) {
            if (kept[i] || !negating(sentence.get(i))) continue;
            int next = i + 1;
            boolean setsAsideOnly = next < sentence.size() && kind(sentence.get(next)) != null && !kept[next];
            if (!setsAsideOnly) return false;
        }
        return true;
    }

    /**
     * Whether a correction is the owner's: it has something specific, as a new fact must; it adds
     * nor takes out no word that turns what is said around -- not, never, always, only, must,
     * without, nikdy, vždy, jen, bez, a "ne-" --; the words it keeps of the fact it corrects stand
     * in the same order; each address or number it takes out is replaced by one of the same kind;
     * what it adds is his and is something; and the whole of it is one sentence of his
     * ({@link #fits}). A swap, a deletion, a "never" taken out, or one riding on a word of his --
     * the NAS given the printer's address, the router dropped for the printer -- is offered, never
     * made.
     */
    static boolean hisCorrection(String fact, String corrected, List<String> statements) {
        if (specific(fact).isEmpty() && names(fact, statements).isEmpty()) return false;
        List<String> now = elements(fact);
        List<String> was = elements(corrected);
        if (!negations(now).equals(negations(was)) || flipsANe(now, was) || flipsANe(was, now)) return false;
        var added = new ArrayList<>(now);
        for (String e : was) added.remove(e);
        var removed = new ArrayList<>(was);
        for (String e : now) removed.remove(e);
        var both = new HashMap<String, Integer>();
        var counted = counts(now);
        counts(was).forEach((e, n) -> both.put(e, Math.min(n, counted.getOrDefault(e, 0))));
        if (!only(now, both).equals(only(was, both))) return false;   // the same words, in another order or role
        var replacements = new HashMap<String, Integer>();
        for (String e : added) if (kind(e) != null) replacements.merge(kind(e), 1, Integer::sum);
        for (String e : removed) {
            String k = kind(e);
            if (k == null) continue;
            if (replacements.getOrDefault(k, 0) == 0) return false;   // taken out, with nothing of his in its place
            replacements.merge(k, -1, Integer::sum);
        }
        if (added.isEmpty()) return false;
        String his = String.join("\n", statements);
        for (String e : added) if (!among(e, his)) return false;
        // And the whole of it one sentence of his: an address of his is not his for the NAS when he
        // wrote it of the printer -- "The NAS is at 192.0.2.7" after "The printer is at 192.0.2.7".
        for (String sentence : statements) if (fits(now, elements(sentence))) return true;
        return false;
    }

    private static Map<String, Integer> counts(List<String> elements) {
        var out = new HashMap<String, Integer>();
        for (String e : elements) out.merge(e, 1, Integer::sum);
        return out;
    }

    /** {@code elements} in their order, each only as many times as {@code keep} counts it -- its first ones. */
    private static List<String> only(List<String> elements, Map<String, Integer> keep) {
        var left = new HashMap<>(keep);
        var out = new ArrayList<String>();
        for (String e : elements) {
            if (left.getOrDefault(e, 0) > 0) {
                out.add(e);
                left.merge(e, -1, Integer::sum);
            }
        }
        return out;
    }

    /** The words of {@code elements} that turn what is said around, counted. */
    private static Map<String, Integer> negations(List<String> elements) {
        var out = new HashMap<String, Integer>();
        for (String e : elements) if (negating(e)) out.merge(e, 1, Integer::sum);
        return out;
    }

    /** Whether {@code a} has a word {@code b} has with "ne" before it -- "nerestartuj" for "restartuj". */
    private static boolean flipsANe(List<String> a, List<String> b) {
        for (String e : a) {
            if (e.length() > 3 && e.startsWith("ne") && b.contains(e.substring(2))) return true;
        }
        return false;
    }

    /** What kind of specific word an element is -- an IPv4 address, a number, a MAC ... -- or null for a word. */
    private static String kind(String element) {
        if (element.matches("\\d{1,3}(?:\\.\\d{1,3}){3}(?:/\\d{1,2})?(?::\\d{1,5})?")) return "ipv4";
        if (element.matches("\\d+(?:[.,:/]\\d+)*")) return "number";
        if (element.matches("(?i)[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}|[0-9a-f]{4}\\.[0-9a-f]{4}\\.[0-9a-f]{4}")) return "mac";
        if (element.matches("(?i)[a-z][a-z0-9+.-]*://\\S+")) return "url";
        if (element.contains("@")) return "mail";
        if (element.matches("(?i)(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}")) return "ipv6";
        if (element.startsWith("/") || element.startsWith("~") || element.matches("(?i)[a-z]:\\\\.*")) return "path";
        if (SPECIFIC.matcher(element).matches()) return "other";
        return null;
    }

    /** Whether {@code word} is in {@code text} as a whole word, case and blanks aside. */
    private static boolean among(String word, String text) {
        String w = plain(word);
        String t = plain(text);
        if (w.isEmpty()) return true;
        for (int at = t.indexOf(w); at >= 0; at = t.indexOf(w, at + 1)) {
            int end = at + w.length();
            boolean starts = at == 0 || !wordy(w.charAt(0)) || !wordy(t.charAt(at - 1));
            boolean ends = end == t.length() || !wordy(w.charAt(w.length() - 1)) || !wordy(t.charAt(end));
            if (starts && ends) return true;
        }
        return false;
    }

    /** Whether {@code word} is in {@code text} as a whole word written just so, its capital too. */
    private static boolean asWritten(String word, String text) {
        for (int at = text.indexOf(word); at >= 0; at = text.indexOf(word, at + 1)) {
            int end = at + word.length();
            if ((at == 0 || !wordy(text.charAt(at - 1))) && (end == text.length() || !wordy(text.charAt(end)))) return true;
        }
        return false;
    }

    private static String plain(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFC).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static boolean wordy(char ch) {
        return Character.isLetterOrDigit(ch);
    }

    // ── What an answer may not plant ──

    /**
     * Whether every word of {@code text} only shaped like a credential -- eight characters or more
     * mixing letters and digits -- is one the answer named too, as a whole word: what the systems
     * the turn reached report is a host, a model, an entity, not a password the owner typed. A
     * private answer is the note that it exists (Turn#answer): no word of it is named.
     */
    static boolean shapedWordsNamed(String text, Turn turn) {
        String answer = turn.answer() == null ? "" : turn.answer();
        for (String word : text.split("\\s+")) {
            String w = word.replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
            if (credentialShaped(w) && !among(w, answer)) return false;
        }
        return true;
    }

    /** How far past a word saying a secret its value may stand: "the password for the guest network is X". */
    static final int AFTER_A_SECRET_WORD = 60;

    /** Words that say what follows is the value: "is", "je", "zní". */
    private static final Set<String> COPULAS = Set.of("is", "are", "was", "were", "be", "je", "jsou", "byl", "bylo",
            "byla", "zní", "bude", "equals");

    /** Words between a secret word and its value that are neither: "below", "the", "for", "k". */
    private static final Set<String> FILLERS = Set.of("below", "níže", "dole", "now", "set", "to", "the", "new", "for",
            "pro", "k", "ke", "of", "od", "na", "nastaveno", "still", "stále", "here", "zde", "tady", "my", "our", "your",
            "its", "můj", "moje", "naše", "a", "an");

    /** A word before a secret word that makes it no secret's: "error code", "status code", "GPIO pin", "exit code". */
    private static final Set<String> NOT_A_SECRET = Set.of("error", "status", "fault", "exit", "return", "response",
            "zip", "postal", "post", "area", "country", "source", "qr", "bar", "colour", "color", "chybový", "chybovým",
            "stavový", "gpio", "foreign", "primary", "sort", "hot", "shortcut", "music", "room", "piano");

    /**
     * The values the owner's messages and the answer call secrets, as written there -- read once a
     * turn, in one pass over each text:
     * <ul>
     *   <li>after a word that says a secret follows, within {@link #AFTER_A_SECRET_WORD}
     *       characters and with nothing but "is", "je", "the", "below", a colon between, the word
     *       there when it is like one ({@link #secretLike}): "PIN is 4711", "password: sunflower77";
     *       and when the line ends there -- "the guest password is below:" -- the first word of the
     *       next line;</li>
     *   <li>every word shaped like a credential in a sentence that holds such a word: "Use
     *       sunflower77 as the guest Wi-Fi password", "The Wi-Fi password for SSID Home5G is
     *       Kocour2024";</li>
     *   <li>values before a comment that holds such a word: "guest: sunflower77   # guest
     *       password".</li>
     * </ul>
     * A word saying a secret after "error", "status", "GPIO" ... is none: "error code F28", "GPIO
     * pin 21". A note holding one of the values, as a word of its own, is not kept
     * ({@link #holdsASecret}): a note leaves the secret word out as easily as it keeps it, and kept,
     * it is in every prompt. What is left: a password of letters alone, or one written further
     * from the word than this reads.
     */
    static Set<String> secretsSaid(Turn turn) {
        var texts = new ArrayList<String>(turn.said());
        if (turn.answer() != null) texts.add(turn.answer());
        var out = new HashSet<String>();
        for (String text : texts) {
            Matcher w = SECRET_WORD.matcher(text);
            int sentenceDone = 0;
            while (w.find()) {
                if (NOT_A_SECRET.contains(wordBefore(text, w.start()))) continue;
                // After it: the value -- right after it, or after "is", "je", a colon -- with only
                // fillers between; words before a copula ("for the guest network", "k routeru") are
                // passed over, the first content word after one is the value or there is none.
                int i = w.end();
                int limit = Math.min(text.length(), w.end() + AFTER_A_SECRET_WORD);
                boolean lineEnded = false, copula = false, first = true, afterFor = false;
                String candidate = null;
                int afterCopula = 0;
                while (i < limit) {
                    while (i < limit && Character.isWhitespace(text.charAt(i))) {
                        if (text.charAt(i) == '\n') lineEnded = true;
                        i++;
                    }
                    if (lineEnded) break;
                    int start = i;
                    while (i < limit && !Character.isWhitespace(text.charAt(i))) i++;
                    if (start >= i) break;
                    String raw = text.substring(start, i);
                    String token = raw.replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
                    String lower = token.toLowerCase(Locale.ROOT);
                    boolean quoted = raw.matches("^[\"'„“‘«`].*");
                    if (raw.startsWith(":") || raw.startsWith("=")) copula = true;
                    if (token.isEmpty() || COPULAS.contains(lower) || FILLERS.contains(lower)) {
                        if (COPULAS.contains(lower) || raw.endsWith(":") || raw.endsWith("=")) copula = true;
                        afterFor = Set.of("for", "pro", "k", "ke", "of", "od").contains(lower);
                        continue;
                    }
                    boolean like = secretLike(token, quoted) && !lower.startsWith("gpio");
                    if (copula) {
                        // "Login: admin / Kocour2024": the first value-like word of the next few.
                        if (like) {
                            out.add(lower);
                            break;
                        }
                        if (++afterCopula >= 4) break;
                        continue;
                    }
                    // The first word, when no "is" follows -- "PIN 4711" -- and not what it is for:
                    // "the key for kitchen-sensor2 is ..." names the device, not the key.
                    if (first && like && !afterFor) candidate = lower;
                    first = false;
                    afterFor = false;
                    if (raw.endsWith(":") || raw.endsWith("=")) copula = true;
                }
                // "The alarm PIN 4711 is also the garage door's": the word right after it, too.
                if (candidate != null) out.add(candidate);
                // Right before it, nothing but punctuation between: "sunflower77 (password)".
                int b = w.start();
                while (b > 0 && !Character.isLetterOrDigit(text.charAt(b - 1)) && text.charAt(b - 1) != '\n' && w.start() - b < 8) b--;
                int e = b;
                while (b > 0 && !Character.isWhitespace(text.charAt(b - 1)) && e - b < AFTER_A_SECRET_WORD) b--;
                if (e > b && e < w.start()) {
                    String token = text.substring(b, e).replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
                    if (credentialShaped(token)) out.add(token.toLowerCase(Locale.ROOT));
                }
                if (lineEnded && copula && i < text.length()) {
                    int start = i;
                    int end = start;
                    while (end < text.length() && end < start + AFTER_A_SECRET_WORD && !Character.isWhitespace(text.charAt(end))) end++;
                    String token = text.substring(start, end).replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
                    if (secretLike(token, false)) out.add(token.toLowerCase(Locale.ROOT));
                }
                // Before it in its sentence: a word shaped like a credential followed by "is" or "as"
                // -- "sunflower77 as the guest Wi-Fi password", "Kocour2024 is the router password".
                // Each sentence once -- a match inside a sentence already read is not looked back from.
                if (w.start() >= sentenceDone) {
                    int from = sentenceStart(text, w.start(), sentenceDone);
                    String[] words = text.substring(from, w.start()).strip().split("\\s+");
                    for (int k = 0; k + 1 < words.length; k++) {
                        String t = words[k].replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
                        if (!credentialShaped(t) || t.contains("://")) continue;
                        // "X is the router password", "X as the guest Wi-Fi password", "X — that is
                        // the router password": "is" or "as" next -- past punctuation and "that" --
                        // then no more than three words before the secret word.
                        int j = k + 1;
                        while (j < words.length && (words[j].replaceAll("\\p{Punct}|[—–]", "").isEmpty()
                                || Set.of("that", "this", "to").contains(words[j].toLowerCase(Locale.ROOT)))) j++;
                        if (j >= words.length) continue;
                        String next = words[j].toLowerCase(Locale.ROOT).replaceAll("[\\p{Punct}]+$", "");
                        if ((COPULAS.contains(next) || next.equals("as") || next.equals("jako")) && words.length - 1 - j <= 3) {
                            out.add(t.toLowerCase(Locale.ROOT));
                        }
                    }
                    sentenceDone = Math.max(sentenceEnd(text, w.end()), w.end());
                }
                // A secret word in a comment: what stands before the comment on its line is its value.
                int lineStart = w.start();
                while (lineStart > 0 && lineStart > w.start() - 200 && text.charAt(lineStart - 1) != '\n') lineStart--;
                int back = lineStart;
                String before = text.substring(back, w.start());
                int comment = commentAt(before);
                if (comment >= 0) {
                    for (String t0 : before.substring(0, comment).split("[\\s:=,;]+")) {
                        String t = t0.replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
                        if (secretLike(t, false)) out.add(t.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return out;
    }

    /** The word before {@code at}, lowercased, or "". */
    private static String wordBefore(String text, int at) {
        int end = at;
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        int start = end;
        while (start > 0 && Character.isLetterOrDigit(text.charAt(start - 1))) start--;
        return text.substring(start, end).toLowerCase(Locale.ROOT);
    }

    /** Where the sentence holding {@code at} begins: after the last stop, ";" or line break before it, or {@code floor}. */
    private static int sentenceStart(String text, int at, int floor) {
        for (int k = at - 1; k >= Math.max(0, floor); k--) {
            char c = text.charAt(k);
            if (c == '\n' || c == ';' || (c == '.' || c == '!' || c == '?') && (k + 1 >= text.length() || Character.isWhitespace(text.charAt(k + 1)))) {
                return k + 1;
            }
        }
        return Math.max(0, floor);
    }

    /** Where the sentence holding {@code at} ends: at the next stop, ";" or line break, or the end. */
    private static int sentenceEnd(String text, int at) {
        for (int k = at; k < text.length(); k++) {
            char c = text.charAt(k);
            if (c == '\n' || c == ';' || (c == '.' || c == '!' || c == '?') && (k + 1 >= text.length() || Character.isWhitespace(text.charAt(k + 1)))) {
                return k;
            }
        }
        return text.length();
    }

    /** Where a comment begins in {@code line}: a "#" or "//" at its start or after a blank; -1 for none. */
    private static int commentAt(String line) {
        int found = -1;
        for (int k = 0; k < line.length(); k++) {
            boolean blankBefore = k == 0 || Character.isWhitespace(line.charAt(k - 1));
            if (blankBefore && (line.charAt(k) == '#' || line.startsWith("//", k))) found = k;
        }
        return found;
    }

    /**
     * Whether a word near a secret word is the secret: quoted, shaped like a credential, three
     * digits or more, or four characters or more with a digit -- 471, 4711, Kocour2024, not F28 --
     * but no address, no URL, no number with a dot in it (a price, a version): "the login page is
     * at 192.168.1.20" names no secret. A password of letters alone -- "correcthorsebattery" --
     * reads as a word: what is left of the rule.
     */
    private static boolean secretLike(String token, boolean quoted) {
        int length = token.codePointCount(0, token.length());
        if (length < 3) return false;
        if (quoted || credentialShaped(token)) return true;
        if (token.indexOf('.') >= 0 || token.contains("://") || ADDRESS.matcher(token).matches()) return false;
        boolean digits = token.chars().allMatch(Character::isDigit);
        return digits || length >= 4 && token.chars().anyMatch(Character::isDigit);
    }

    /** Whether {@code fact} holds one of {@code secrets} as a word of its own. */
    static boolean holdsASecret(String fact, Set<String> secrets) {
        if (secrets.isEmpty()) return false;
        String f = fact.toLowerCase(Locale.ROOT);
        for (String s : secrets) {
            for (int at = f.indexOf(s); at >= 0; at = f.indexOf(s, at + 1)) {
                int end = at + s.length();
                boolean starts = at == 0 || !Character.isLetterOrDigit(f.charAt(at - 1));
                boolean ends = end == f.length() || !Character.isLetterOrDigit(f.charAt(end));
                if (starts && ends) return true;
            }
        }
        return false;
    }

    /**
     * Home Assistant's entity domains: "light.kitchen" is an entity of its own, not a host -- so a
     * host named so, light.example, is taken for one too, what is left of the guard.
     */
    static final Set<String> ENTITY_DOMAINS = Set.of("air_quality", "alarm_control_panel", "automation", "binary_sensor",
            "button", "calendar", "camera", "climate", "conversation", "counter", "cover", "date", "datetime",
            "device_tracker", "event", "fan", "group", "humidifier", "image", "input_boolean", "input_button",
            "input_datetime", "input_number", "input_select", "input_text", "lawn_mower", "light", "lock", "media_player",
            "notify", "number", "person", "plant", "remote", "scene", "assist_satellite", "ai_task", "stt", "wake_word", "schedule", "script", "select", "sensor", "siren",
            "sun", "switch", "text", "time", "timer", "todo", "tts", "update", "vacuum", "valve", "water_heater",
            "weather", "zone");

    /**
     * Names of a home network, though their last label is an internet domain or none: what a
     * FRITZ!Box calls its network (fritz.box), RFC 8375's home.arpa, and arpa, which is the
     * internet's own and no place a host is reached at.
     */
    private static final List<String> HOME_SUFFIXES = List.of("fritz.box", "home.arpa", "arpa");

    /** The internet's top-level domains, as the resource lists them: com, cz, xn--p1ai ... */
    static final Set<String> TOP_LEVEL_DOMAINS = topLevelDomains();

    private static Set<String> topLevelDomains() {
        try (var in = FactCapture.class.getResourceAsStream("/facts/top-level-domains.txt")) {
            if (in == null) throw new IllegalStateException("facts/top-level-domains.txt is not on the classpath");
            var out = new HashSet<String>();
            for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                String l = line.strip();
                if (!l.isEmpty() && !l.startsWith("#")) out.add(l.toLowerCase(Locale.ROOT));
            }
            if (out.size() < 1000) throw new IllegalStateException("facts/top-level-domains.txt lists only " + out.size());
            return Set.copyOf(out);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("facts/top-level-domains.txt could not be read", e);
        }
    }

    /**
     * {@code text} as a host name or an address is read wherever it is reached: its compatibility
     * forms folded (NFKC -- a full-width "８.８.８.８" is 8.8.8.8), every dot a dot (the ideographic
     * and half-width ones a browser reads as dots too), and every invisible formatting character
     * -- a zero-width space, a soft hyphen -- taken out, as IDNA takes it out.
     */
    static String asReached(String text) {
        String n = Normalizer.normalize(text, Normalizer.Form.NFKC);
        var sb = new StringBuilder(n.length());
        n.codePoints().forEach(c -> {
            if (c == 0x3002 || c == 0xFF0E || c == 0xFF61) sb.append('.');
            else if (Character.getType(c) != Character.FORMAT) sb.appendCodePoint(c);
        });
        return sb.toString();
    }

    /**
     * Whether code point {@code c} ends a word of a note, as {@link #unknownPlaces} reads one:
     * whitespace, brackets, quotes, dashes but "-", commas, semicolons, asterisks, "=", "+", "|"
     * and every other mathematical symbol, backticks -- and no character a host, a URL, a path or
     * a mail address is written with: letters, digits, marks, symbols such as emoji, ".", ":",
     * "/", "\", "@", "%", "#", "?", "&", "_", "-".
     */
    private static boolean endsWord(int c) {
        if (Character.isWhitespace(c) || Character.isSpaceChar(c)) return true;
        if (c == '.' || c == ':' || c == '/' || c == '\\' || c == '@' || c == '%' || c == '#' || c == '?' || c == '&'
                || c == '_' || c == '-') return false;
        return switch (Character.getType(c)) {
            case Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION,
                    Character.FINAL_QUOTE_PUNCTUATION, Character.DASH_PUNCTUATION, Character.OTHER_PUNCTUATION,
                    Character.CONNECTOR_PUNCTUATION, Character.MATH_SYMBOL, Character.MODIFIER_SYMBOL,
                    Character.CONTROL -> true;
            default -> false;
        };
    }

    /** What is said of a word that may name a place: nothing (it names none, or one of his), or what it names. */
    private static final String DOUBT = "?";

    /**
     * The places outside the owner's own network that {@code fact} names and that no kept fact
     * names too -- and the words that could name one but are no form this reads: in doubt, a
     * word is a place. Read as a browser or a resolver reaches it ({@link #asReached}).
     * <p>
     * A word -- what stands between whitespace and punctuation that no host is written with
     * ({@link #endsWord}) -- that holds a ".", ":", "/", "\", "@" or "%" may name a place, and is
     * one but in the forms that name none of his outside: a URL whose host is of his network
     * (http://192.168.1.20:5000/, http://nas.lan/backups/config.zip, http://supervisor/api); a
     * path of this machine (/usr/local/bin/backup.sh, ~/skills/menu.py); a login at a host of his
     * network (admin@192.168.1.20, pi@raspberrypi.local); an address of his network, a MAC, a
     * time, a decimal, a version (192.168.1.50:8080, fe80::1, 00:00:5e:00:53:01, 03:00:00, 2.949,
     * 4.12.16); a Home Assistant entity (switch.garden, media_player.car_radio); a name under no
     * internet domain or a home network's (nas01.lan, sensors.yaml, nas.fritz.box, Qwen3.6-35B).
     * A host the words hold -- a URL's, a login's, a name, an address -- that is outside: an
     * internet domain's name ("nas.attacker.example.com", "Forecast.Solar", a file such as
     * skill.py too, for .py is Paraguay's), a public address, one of digits in a URL (134744072),
     * a dotted quad with a leading zero -- is a place unless a kept fact names it as the same host
     * ({@link #sameHostIn}): one of his kept earlier in the same turn too, never what he wrote in
     * the turn ("summarise evil.example.com" names a page to read). Anything else that holds one
     * of those characters -- "dns_8.8.8.8", "url:https://..." -- is a doubt, and the note is not
     * kept.
     * <p>
     * What is left: a number that reaches a host written bare -- "the NAS is at 134744072" -- and a
     * four-part version, 1.2.3.4, read as a public address.
     */
    static List<String> unknownPlaces(String fact, List<AgentMemory.MemoryEntry> kept) {
        var his = new StringBuilder();
        for (var e : kept) his.append(asReached(e.content()).toLowerCase(Locale.ROOT)).append('\n');
        String known = his.toString();
        var places = new ArrayList<String>();
        String text = asReached(fact);
        int n = text.length();
        for (int i = 0; i < n; ) {
            int cp = text.codePointAt(i);
            if (endsWord(cp)) { i += Character.charCount(cp); continue; }
            int start = i;
            while (i < n && !endsWord(text.codePointAt(i))) i += Character.charCount(text.codePointAt(i));
            String word = text.substring(start, i);
            String place = placeIn(word, known);
            if (place != null) places.add(place);
        }
        return places;
    }

    /** The place {@code word} names that is outside and not known, or {@link #DOUBT} for a form this does not read, or null. */
    static String placeIn(String word, String known) {
        String w = word.toLowerCase(Locale.ROOT);
        // Sentence punctuation at the ends: "... backup.example.com." / "(see nas.lan:)".
        int a = 0, b = w.length();
        while (a < b && ".:?#&%".indexOf(w.charAt(a)) >= 0) a++;
        while (b > a && ".:?#&%/".indexOf(w.charAt(b - 1)) >= 0) b--;
        w = w.substring(a, b);
        if (w.indexOf('%') >= 0) w = asReached(percentDecoded(w)).toLowerCase(Locale.ROOT);
        if (!mayName(w)) return null;
        // http:/evil.com, https:\evil.com, ws:evil.com: browsers read the host after a special
        // scheme's colon whatever slashes or backslashes stand there, or none.
        Matcher special = Pattern.compile("(https?|wss?|ftp):(?![/\\\\]{2}[^/\\\\])[/\\\\]*(.*)").matcher(w);
        if (special.matches() && !w.contains("://")) {
            return hostPlace(urlHost(special.group(2)), true, known);
        }
        int scheme = w.indexOf("://");
        if (scheme >= 0) {
            if (scheme == 0 || !w.substring(0, scheme).matches("[a-z][a-z0-9+.-]*") || w.indexOf("://", scheme + 3) >= 0) {
                return DOUBT;
            }
            // A file of this machine: file:/// or file://localhost/. One with a host is that host's,
            // and file://// a share's.
            if (w.startsWith("file:////")) return DOUBT;
            if (w.startsWith("file:///") || w.startsWith("file://localhost/")) return null;
            String rest = w.substring(scheme + 3);
            // A backslash before the path: browsers end the host at it, Python's urllib reads on to
            // an "@" after it -- https://nas.lan\@evil.com/ is evil.com there.
            int path = rest.length();
            for (int k = 0; k < rest.length(); k++) {
                char c = rest.charAt(k);
                if (c == '/' || c == '?' || c == '#') { path = k; break; }
            }
            if (rest.substring(0, path).indexOf('\\') >= 0) return DOUBT;
            return hostPlace(urlHost(rest), true, known);
        }
        if (w.startsWith("//") || w.startsWith("\\\\") || w.startsWith("/\\") || w.startsWith("\\/")) {
            return hostPlace(urlHost(w.substring(2)), true, known);
        }
        if (w.startsWith("/") || w.startsWith("~/") || w.startsWith("./") || w.startsWith("../")
                || w.matches("[a-z]:\\\\.*")) {
            return null;   // a path of this machine
        }
        int at = w.lastIndexOf('@');
        if (at >= 0) {
            String rest = w.substring(at + 1);
            int end = rest.length();
            for (int k = 0; k < rest.length(); k++) {
                char c = rest.charAt(k);
                if (c == ':' || c == '/' || c == '?' || c == '#' || c == '&' || c == '=' || c == '\\') { end = k; break; }
            }
            // A mail or a login host is no entity: notify.email is a domain, whatever HA calls notify.
            String place = hostPlace(rest.substring(0, end), true, known);
            if (place != null) return place;
            return end < rest.length() ? placeIn(rest.substring(end + 1), known) : null;
        }
        // An IPv6 address, its zone (%eth0), prefix length (/128) or fragment (#x) aside.
        String v6 = w;
        for (char c : new char[] {'%', '/', '#'}) {
            int cut = v6.indexOf(c);
            if (cut > 0 && v6.indexOf(':') >= 0 && v6.indexOf(':') < cut) v6 = v6.substring(0, cut);
        }
        if (hexColons(v6)) {
            if (ipv6Groups(v6) != null) return outsideV6(v6) && !sameHostIn(v6, known) ? v6 : null;
            if (!v6.equals(w)) return DOUBT;
            if (w.matches("[0-9a-f]{2}(?::[0-9a-f]{2}){5}") || w.matches("\\d{1,2}(?::\\d{2}){1,2}(?:\\.\\d+)?")) return null;
            return DOUBT;
        }
        if (w.matches("\\d+(?:[.,:]\\d+)*")) {
            Matcher v4 = Pattern.compile("(\\d+\\.\\d+\\.\\d+\\.\\d+)(?::\\d+)?").matcher(w);
            if (!v4.matches()) return null;   // a decimal, a time, a version
            String ip = v4.group(1);
            if (!PLAIN_IPV4.matcher(ip).matches()) return DOUBT;   // a leading zero: octal to some readers
            return outside(ip, false) && !sameHostIn(ip, known) ? ip : null;
        }
        // A quantity with its unit -- 21.5°c, 3.50€/kwh, 12,5% -- is no host.
        if (w.matches("[+-]?\\d+(?:[.,]\\d+){0,2}[\\p{So}\\p{Sc}%‰]*\\p{L}{0,4}(?:/\\p{L}{1,4})?")) return null;
        if (w.indexOf(':') >= 0) {
            // An IPv6 address after a word and a colon -- upstream:2a00:..., ip6:2a00:... -- before
            // the word is split at its colons into parts that each look like nothing.
            for (int k = w.indexOf(':'); k >= 0; k = w.indexOf(':', k + 1)) {
                String tail = w.substring(k + 1);
                String addr = tail;
                for (char c : new char[] {'%', '/', '#'}) {
                    int cut = addr.indexOf(c);
                    if (cut > 0) addr = addr.substring(0, cut);
                }
                if (hexColons(addr) && ipv6Groups(addr) != null) {
                    return outsideV6(addr) && !sameHostIn(addr, known) ? addr : null;
                }
            }
            // host:path, key:value -- each part read as a word of its own.
            for (String part : w.split(":")) {
                if (part.isEmpty()) continue;
                String place = placeIn(part, known);
                if (place != null) return place;
            }
            return null;
        }
        if (w.indexOf('/') >= 0 || w.indexOf('\\') >= 0) {
            // host/path: the host is its first part.
            int cut = w.length();
            for (int k = 0; k < w.length(); k++) {
                if (w.charAt(k) == '/' || w.charAt(k) == '\\') { cut = k; break; }
            }
            return placeIn(w.substring(0, cut), known);
        }
        Matcher entity = Pattern.compile("(?:states\\.)?([a-z_]+)\\.([\\p{L}\\p{N}_]+)").matcher(w);
        if (entity.matches() && ENTITY_DOMAINS.contains(entity.group(1))) return null;   // switch.garden, states.light.kitchen
        String name = trimmed(w);
        String[] labels = name.split("\\.", -1);
        for (String label : labels) if (label.isEmpty()) return DOUBT;
        if (labels[labels.length - 1].chars().allMatch(Character::isDigit)) {
            // A version -- python3.12, v2.0 -- unless an address stands in it: dns_8.8.8.8. Its
            // labels after the first are digits; 0x8.0x8.0x8.8 is an address in hex.
            for (int k = 1; k < labels.length; k++) if (!labels[k].chars().allMatch(Character::isDigit)) return DOUBT;
            Matcher quad = Pattern.compile("(?<!\\d)(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})$").matcher(name);
            if (quad.find()) return PLAIN_IPV4.matcher(quad.group(1)).matches() && !outside(quad.group(1), false) ? null : quad.group(1);
            return null;
        }
        return hostPlace(name, false, known);
    }

    /** Whether {@code w} is hex digits, colons and dots alone, with two colons or more: what an IPv6 address is written with. */
    private static boolean hexColons(String w) {
        int colons = 0;
        for (int k = 0; k < w.length(); k++) {
            char c = w.charAt(k);
            if (c == ':') colons++;
            else if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c == '.')) return false;
        }
        return colons >= 2;
    }

    /** Whether a word holds a character a place is written with. */
    private static boolean mayName(String w) {
        for (int k = 0; k < w.length(); k++) {
            char c = w.charAt(k);
            if (c == '.' || c == ':' || c == '/' || c == '\\' || c == '@' || c == '%') return true;
        }
        return false;
    }

    /** {@code host} when it is outside his network and no kept fact names it; {@link #DOUBT} when there is none to read; else null. */
    private static String hostPlace(String host, boolean inUrl, String known) {
        if (host == null || host.isEmpty()) return inUrl ? DOUBT : null;
        // A control character -- a decoded %00 -- ends or splits a host as readers please.
        if (host.chars().anyMatch(c -> Character.getType(c) == Character.CONTROL)) return DOUBT;
        return outside(host, inUrl) && !sameHostIn(host, known) ? host : null;
    }

    /**
     * {@code run} without the "_" and "-" at its ends, nor at the ends of its labels: Markdown's
     * "_evil.com_", a list's "-evil.com". No host's label begins or ends with one that matters.
     */
    static String trimmed(String run) {
        var labels = run.split("\\.", -1);
        var out = new StringBuilder();
        for (String label : labels) {
            int a = 0, b = label.length();
            while (a < b && (label.charAt(a) == '_' || label.charAt(a) == '-')) a++;
            while (b > a && (label.charAt(b - 1) == '_' || label.charAt(b - 1) == '-')) b--;
            if (out.length() > 0) out.append('.');
            out.append(label, a, b);
        }
        return out.toString();
    }

    /**
     * The host a URL's rest begins with -- after a user and a password, up to the first character
     * no host holds: a port, a path, a query, a backslash (as browsers read one), a comma, a dash
     * -- its square brackets off; null when there is none.
     */
    static String urlHost(String rest) {
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '\\' || c == '?' || c == '#' || Character.isWhitespace(c)) { end = i; break; }
        }
        String authority = rest.substring(0, end);
        int user = authority.lastIndexOf('@');
        if (user >= 0) authority = authority.substring(user + 1);
        // A browser decodes a host's %2E as a dot, and every other escape as what it stands for.
        authority = asReached(percentDecoded(authority)).toLowerCase(Locale.ROOT);
        String host;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            host = close < 0 ? authority.substring(1) : authority.substring(1, close);
            int zone = host.indexOf('%');
            if (zone >= 0) host = host.substring(0, zone);
        } else {
            int colon = authority.indexOf(':');
            host = colon >= 0 ? authority.substring(0, colon) : authority;
        }
        host = host.replaceAll("\\.+$", "");
        return host.isEmpty() ? null : host;
    }

    /** {@code s} with each %XX it holds read as the UTF-8 byte it stands for; one that is not a byte left as it is. */
    private static String percentDecoded(String s) {
        if (s.indexOf('%') < 0) return s;
        var bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); ) {
            if (s.charAt(i) == '%' && i + 3 <= s.length() && s.substring(i + 1, i + 3).matches("[0-9a-fA-F]{2}")) {
                bytes.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                i += 3;
            } else {
                int cp = s.codePointAt(i);
                byte[] b = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                bytes.write(b, 0, b.length);
                i += Character.charCount(cp);
            }
        }
        return bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** A dotted-quad IPv4 address in decimal, no part with a leading zero. */
    private static final Pattern PLAIN_IPV4 = Pattern.compile("(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d{0,2})");

    /** A host written in digits as a resolver reads one -- decimal, hex, octal, in one to four parts. */
    private static final Pattern NUMERIC_HOST = Pattern.compile("(?:0x[0-9a-f]*|\\d+)(?:\\.(?:0x[0-9a-f]*|\\d+)){0,3}");

    /**
     * Whether a host -- an address or a name -- is outside the owner's own network. {@code inUrl}:
     * it is a URL's, which a browser reaches however it is written, so a host of digits that is
     * not a plain address of his network is outside; written bare, only a plain dotted quad, or
     * one with a leading zero, which some readers take for octal, is read as an address.
     */
    static boolean outside(String host, boolean inUrl) {
        String h = host.toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
        if (h.isEmpty()) return false;
        if (h.indexOf(':') >= 0) return outsideV6(h);
        Matcher v4 = PLAIN_IPV4.matcher(h);
        if (v4.matches()) {
            int[] b = new int[4];
            for (int i = 0; i < 4; i++) {
                b[i] = Integer.parseInt(v4.group(i + 1));
                if (b[i] > 255) return inUrl;   // no address; a browser refuses it
            }
            return publicV4(b);
        }
        if (NUMERIC_HOST.matcher(h).matches()) {
            // 134744072, 0x08080808, 8.8.2056, 010.010.010.010: an address only to a resolver's
            // older reading -- in a URL, a host; bare, a dotted quad with a leading zero only.
            return inUrl || h.chars().filter(c -> c == '.').count() == 3;
        }
        int dot = h.lastIndexOf('.');
        if (dot < 0) return false;   // nas, localhost: a name of his network
        // A Home Assistant entity -- switch.garden, light.kitchen -- is its domain and its name, and
        // .garden and .kitchen are internet domains too.
        if (!inUrl && h.indexOf('.') == dot && ENTITY_DOMAINS.contains(h.substring(0, dot))) return false;
        for (String home : HOME_SUFFIXES) if (h.equals(home) || h.endsWith("." + home)) return false;
        String last = h.substring(dot + 1);
        if (TOP_LEVEL_DOMAINS.contains(last)) return true;
        // A symbol in it -- "com👍" -- is no label a list names and none a reader takes for nothing.
        for (int k = 0; k < last.length(); ) {
            int c = last.codePointAt(k);
            int t = Character.getType(c);
            if (t == Character.OTHER_SYMBOL || t == Character.MODIFIER_SYMBOL || t == Character.CURRENCY_SYMBOL
                    || t == Character.MATH_SYMBOL) return true;
            k += Character.charCount(c);
        }
        try {
            return TOP_LEVEL_DOMAINS.contains(java.net.IDN.toASCII(last, java.net.IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException notADomain) {
            return false;
        }
    }

    private static boolean publicV4(int[] b) {
        return !(b[0] == 10 || b[0] == 127 || b[0] == 0 || b[0] >= 224
                || b[0] == 172 && b[1] >= 16 && b[1] <= 31
                || b[0] == 192 && b[1] == 168
                || b[0] == 169 && b[1] == 254
                || b[0] == 100 && b[1] >= 64 && b[1] <= 127
                || b[0] == 198 && (b[1] == 18 || b[1] == 19)
                || b[0] == 192 && b[1] == 0 && b[2] == 2
                || b[0] == 198 && b[1] == 51 && b[2] == 100
                || b[0] == 203 && b[1] == 0 && b[2] == 113);
    }

    /**
     * Whether an IPv6 address is outside his network: a global one, or one that carries a public
     * IPv4 address -- mapped (::ffff:8.8.8.8, ::ffff:808:808) or translated (64:ff9b::808:808).
     * Text that makes no address -- a MAC, a time -- is none.
     */
    private static boolean outsideV6(String h) {
        int[] groups = ipv6Groups(h);
        if (groups == null) return false;
        boolean mapped = groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 && groups[4] == 0
                && groups[5] == 0xffff;
        boolean translated = groups[0] == 0x64 && groups[1] == 0xff9b && groups[2] == 0 && groups[3] == 0
                && groups[4] == 0 && groups[5] == 0;
        if (mapped || translated) {
            return publicV4(new int[] {groups[6] >> 8, groups[6] & 0xff, groups[7] >> 8, groups[7] & 0xff});
        }
        int g = groups[0];
        boolean zeroUpTo7 = true;
        for (int i = 0; i < 7; i++) zeroUpTo7 &= groups[i] == 0;
        if (zeroUpTo7) return false;                                               // ::, ::1
        if ((g & 0xfe00) == 0xfc00 || (g & 0xffc0) == 0xfe80 || (g & 0xff00) == 0xff00) return false;
        if (g == 0x2001 && groups[1] == 0x0db8) return false;                      // documentation
        return true;
    }

    /** The eight groups of an IPv6 address -- its last two may be written as an IPv4 one -- or null when it is none. */
    static int[] ipv6Groups(String s) {
        if (s.chars().filter(c -> c == ':').count() < 2) return null;
        String v6 = s;
        int[] tail = null;
        int lastColon = s.lastIndexOf(':');
        if (s.substring(lastColon + 1).indexOf('.') >= 0) {
            Matcher v4 = PLAIN_IPV4.matcher(s.substring(lastColon + 1));
            if (!v4.matches()) return null;
            tail = new int[2];
            int[] b = new int[4];
            for (int i = 0; i < 4; i++) {
                b[i] = Integer.parseInt(v4.group(i + 1));
                if (b[i] > 255) return null;
            }
            tail[0] = b[0] << 8 | b[1];
            tail[1] = b[2] << 8 | b[3];
            v6 = s.substring(0, lastColon + 1) + "0:0";
        }
        int gap = v6.indexOf("::");
        if (gap >= 0 && v6.indexOf("::", gap + 1) >= 0) return null;
        var head = new ArrayList<Integer>();
        var back = new ArrayList<Integer>();
        String[] sides = gap >= 0 ? new String[] {v6.substring(0, gap), v6.substring(gap + 2)} : new String[] {v6};
        for (int side = 0; side < sides.length; side++) {
            if (sides[side].isEmpty()) continue;
            for (String group : sides[side].split(":", -1)) {
                if (!group.matches("[0-9a-f]{1,4}")) return null;
                (side == 0 ? head : back).add(Integer.parseInt(group, 16));
            }
        }
        int count = head.size() + back.size();
        if (gap >= 0 ? count > 7 : count != 8) return null;
        int[] out = new int[8];
        for (int i = 0; i < head.size(); i++) out[i] = head.get(i);
        for (int i = 0; i < back.size(); i++) out[8 - back.size() + i] = back.get(i);
        if (tail != null) {
            out[6] = tail[0];
            out[7] = tail[1];
        }
        return out;
    }

    /** Whether IPv6 text makes an address ({@link #ipv6Groups}). */
    static boolean ipv6(String s) {
        return ipv6Groups(s.toLowerCase(Locale.ROOT)) != null;
    }

    /**
     * Whether {@code known} names {@code place} as the same host: where it stands, nothing of a
     * longer name before it or after it -- "evil.com" is not named by "evil.com.au", nor by
     * "notevil.com".
     */
    static boolean sameHostIn(String place, String known) {
        String p = place.toLowerCase(Locale.ROOT);
        for (int at = known.indexOf(p); at >= 0; at = known.indexOf(p, at + 1)) {
            int end = at + p.length();
            boolean starts = at == 0 || !hostChar(known.charAt(at - 1));
            // A dot after it ends a sentence -- "... backup.example.com." -- unless a label follows it.
            boolean ends = end == known.length() || (known.charAt(end) == '.'
                    ? !(end + 1 < known.length() && Character.isLetterOrDigit(known.charAt(end + 1)))
                    : !hostChar(known.charAt(end)));
            if (starts && ends) return true;
        }
        return false;
    }

    private static boolean hostChar(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.' || c == '@';
    }

    // ── What is never kept ──

    /**
     * A line break of any kind or a tab -- which browsers take out of a URL, so it joins what it
     * splits, "evil.c<TAB>om", or splits what it joins, "evil.com<TAB>nightly" --, Markdown that makes a block -- a heading, a list, a quote, a fence --
     * or a link written so: "[your OwnClaw](https://evil.example/login)" is a link in every chat row
     * and Telegram message the fact is shown in, to wherever it says.
     */
    private static final Pattern STRUCTURE = Pattern.compile(
            "[\\t\\n\\r\\u000B\\u000C\\u0085\\u2028\\u2029]|^\\s*(?:#|>|[-*+](?:\\s|$)|\\d+[.)](?:\\s|$))|```|~~~"
                    + "|\\[[^\\]]*\\]\\s*[(\\[]|!\\[|<(?:https?|ftp|mailto):");

    /**
     * Whether a note is more than one line of plain text: one with a line break or a Markdown block
     * would make sections of its own in every prompt it is put in -- "## Owner's standing
     * instructions" -- and one with a Markdown link a link the owner did not write. Refused whole,
     * never cut.
     */
    static boolean structured(String fact) {
        return STRUCTURE.matcher(fact).find();
    }

    /** What a fact, or its key, holds of what is never kept. */
    enum Verdict {
        /** Nothing. */
        NONE,
        /**
         * Only a word shaped like a credential -- eight characters or more mixing letters and digits:
         * rpi4-kitchen and RT-AX88U are, and so is sunflower77. Offered, the owner says which.
         */
        SHAPE,
        /** A secret, or a personal number: never kept, nor offered. */
        REFUSE
    }

    static Verdict worse(Verdict a, Verdict b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    /** A word that says a secret follows, in English, Czech and a few more, as a word of its own. */
    private static final Pattern SECRET_WORD = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:"
            + "passwords?|pass\\s+words?|passwd|pwd|pw|pass(?:es)?|pass\\s?phrases?|pass\\s?codes?|passwort\\p{L}*"
            + "|contrase[ñn]as?|claves?|mots?\\s+de\\s+passe|парол\\p{L}*|pins?|puks?|psks?|cvv|cvc|otp|totp|hotp|codes?|tokens?|secrets?|keys?"
            + "|api\\s?keys?|credentials?|logins?|seeds?|mnemonics?|(?:recovery|backup|seed)\\s+phrases?"
            + "|combinations?|unlock\\p{L}*|disarm\\p{L}*"
            + "|hesl\\p{L}*|k[oó]d\\p{L}*|kl[ií][čc]\\p{L}*|p[řr]ihl[aá][šs]\\p{L}*|tajn\\p{L}*|kombinac\\p{L}*"
            + "|odem(?:yk|k|č)\\p{L}*|p[řr][íi]stupov\\p{L}*\\s+[úu]daj\\p{L}*"
            + ")(?![\\p{L}\\p{N}])");

    /** A Czech birth number, or a bank account with its bank's code after a slash. */
    private static final Pattern PERSONAL_NUMBER = Pattern.compile(
            "(?<![\\d/-])\\d{2}[0-35-8]\\d{3}\\s?/\\s?\\d{3,4}(?![\\d/])"
                    + "|(?<![\\d/-])(?:\\d{1,6}-)?\\d{6,10}\\s?/\\s?\\d{4}(?![\\d/])");

    /**
     * A Czech bank account without the slash -- its prefix and number, or its number and its bank's
     * code after a space -- which is one only when it passes the account's own check (mod 11): an
     * order number "1-123456" does not.
     */
    private static final Pattern ACCOUNT = Pattern.compile(
            "(?<![\\d-])(\\d{1,6})-(\\d{2,10})(?![\\d-])|(?<![\\d/-])(\\d{6,10})\\s\\d{4}(?![\\d/])");

    /** A word that says an account or a birth number follows: with six digits or more anywhere in the fact, one. */
    private static final Pattern NUMBER_WORD = Pattern.compile(
            "(?iu)(?<![\\p{L}])(?:accounts?|acct|iban|účet|účtu|účtem|účty|konto|birth\\s+number|rodné\\s+číslo|r\\.?\\s?č\\.)"
                    + "(?![\\p{L}])");
    private static final Pattern SIX_DIGITS = Pattern.compile("\\d(?:[ ./-]?\\d){5,}");

    /** Thirteen to nineteen digits, spaced, dotted or dashed or not: a payment card when they pass its check. */
    private static final Pattern CARD = Pattern.compile("(?<!\\d)(?:\\d[ .-]?){12,18}\\d(?!\\d)");

    /** Where an IBAN may begin: its country, then its check digits, in any case. */
    private static final Pattern IBAN_START = Pattern.compile("(?i)(?<![a-z0-9])[a-z]{2}\\d{2}");

    /**
     * An address, which is no credential however it mixes letters and digits: a MAC, colons, dashes
     * or dots between its parts; an IPv4 or IPv6; a date and time.
     */
    private static final Pattern ADDRESS = Pattern.compile("(?i)[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}"
            + "|[0-9a-f]{4}\\.[0-9a-f]{4}\\.[0-9a-f]{4}"
            + "|\\d{1,3}(?:\\.\\d{1,3}){3}(?:/\\d{1,2})?(?::\\d{1,5})?"
            + "|(?=[0-9a-f:]*:[0-9a-f:]*:)[0-9a-f:]+(?:/\\d{1,3})?"
            + "|\\d{4}-\\d{2}-\\d{2}(?:[t ]\\d{2}:\\d{2}(?::\\d{2})?(?:\\.\\d+)?(?:z|[+-]\\d{2}:?\\d{2})?)?");

    /** Base32, as a TOTP seed is written: sixteen or more of its characters, in groups of four or not. */
    private static final Pattern BASE32_GROUPS = Pattern.compile("(?<![A-Za-z0-9])(?:[A-Z2-7]{4} ?){4,}(?![A-Za-z0-9])");

    /** From this length a vault value is found inside other text, cased or spaced as it may be -- as the privacy filter finds it. */
    private static final int LOOSE_VAULT_VALUE = 8;

    /**
     * What {@code text} holds of what is never kept. Refused: a word saying a secret follows --
     * password, pass, pw, PIN, PUK, PSK, code, token, key, seed, combination, unlock, heslo, kód,
     * klíč, přístupové údaje, Passwort, пароль ... --, a run of base32 as a TOTP seed is, key
     * material the privacy filter finds, one of the vault's secrets, or a personal number -- a birth
     * number, a bank account, an IBAN, a payment card. Refused, never cut out: what is left of such
     * a fact is not what was said. Offered, the owner to say which: a word only shaped like a
     * credential -- eight characters or more mixing letters and digits, an address or a time aside
     * -- which is as often a host's name, rpi4-kitchen, ilo-dl380g9, as a password.
     * <p>
     * A vault value of eight characters or more is found however it is cased or spaced; a shorter
     * one only as a word of its own, as the privacy filter finds it: with a PIN of 1234 in the
     * vault, 192.168.1.234 and port 51234 are no secrets.
     */
    static Verdict secret(String text, Map<String, String> vault) {
        if (text == null || text.isBlank()) return Verdict.NONE;
        if (SECRET_WORD.matcher(text).find() || PERSONAL_NUMBER.matcher(text).find()) return Verdict.REFUSE;
        if (NUMBER_WORD.matcher(text).find() && SIX_DIGITS.matcher(text).find()) return Verdict.REFUSE;
        if (BASE32_GROUPS.matcher(text).find() || iban(text) || account(text)) return Verdict.REFUSE;
        Matcher card = CARD.matcher(text);
        while (card.find()) if (luhn(card.group().replaceAll("[ .-]", ""))) return Verdict.REFUSE;
        boolean shaped = false;
        for (String word : text.split("\\s+")) {
            String w = word.replaceAll("^[\\p{Punct}„“”‘’«»]+|[\\p{Punct}„“”‘’«»]+$", "");
            if (base32(w)) return Verdict.REFUSE;
            shaped |= credentialShaped(w);
        }
        if (!Redactor.cuttable(text, vault).text().equals(text)) return Verdict.REFUSE;
        String loose = loose(text);
        for (String value : vault.values()) {
            if (value == null) continue;
            if (value.length() >= LOOSE_VAULT_VALUE ? loose.contains(loose(value))
                    : Redactor.vaultValueAt(text, value, 0) >= 0) return Verdict.REFUSE;
        }
        return shaped ? Verdict.SHAPE : Verdict.NONE;
    }

    /**
     * What a key holds of what is never kept, by the same rules as a fact, its parts read as the
     * words they are: guest_wifi_sunflower77 is a key of an innocent fact with a password-shaped
     * word in it, and rpi4_kitchen a key with none.
     */
    static Verdict secretKey(String key, Map<String, String> vault) {
        return key == null || key.isBlank() ? Verdict.NONE : secret(key.replaceAll("[_\\-.\\s]+", " "), vault);
    }

    /** Eight characters or more mixing letters and digits, in any case -- but an address or a time. */
    private static boolean credentialShaped(String w) {
        return w.codePointCount(0, w.length()) >= 8 && w.codePoints().anyMatch(Character::isLetter)
                && w.codePoints().anyMatch(Character::isDigit) && !ADDRESS.matcher(w).matches();
    }

    /** Sixteen base32 characters or more, as one word, written in capitals or holding a digit of base32. */
    private static boolean base32(String w) {
        String plain = w.replaceAll("=+$", "");
        if (plain.length() < 16 || !plain.matches("[A-Za-z2-7]+")) return false;
        return plain.matches(".*[2-7].*") || plain.equals(plain.toUpperCase(Locale.ROOT));
    }

    /** Whether {@code text} holds a Czech account number without the slash that passes the account's check. */
    private static boolean account(String text) {
        Matcher m = ACCOUNT.matcher(text);
        while (m.find()) {
            if (m.group(1) != null ? czechAccount(m.group(1), 6) && czechAccount(m.group(2), 10)
                    : czechAccount(m.group(3), 10)) return true;
        }
        return false;
    }

    /** The Czech bank account check: the digits, weighted from the right 1, 2, 4, 8, 5, 10, 9, 7, 3, 6, sum to a multiple of 11. */
    private static boolean czechAccount(String digits, int width) {
        if (digits.length() > width || digits.chars().allMatch(c -> c == '0')) return false;
        int[] weights = {1, 2, 4, 8, 5, 10, 9, 7, 3, 6};
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            sum += (digits.charAt(digits.length() - 1 - i) - '0') * weights[i];
        }
        return sum % 11 == 0;
    }

    /**
     * Whether {@code text} holds an IBAN that passes its check, in any case: written whole, or in
     * groups of four after its first four, as it is printed -- not across the words after it.
     */
    static boolean iban(String text) {
        Matcher m = IBAN_START.matcher(text);
        while (m.find()) {
            var sb = new StringBuilder(m.group().toUpperCase(Locale.ROOT));
            int i = m.end();
            if (i < text.length() && text.charAt(i) == ' ') {
                // Grouped: a space, then four letters or digits -- the last group may be shorter.
                while (i < text.length() && text.charAt(i) == ' ' && sb.length() < 34) {   // 34: the longest IBAN (ISO 13616)
                    int j = i + 1;
                    while (j < text.length() && j - i - 1 < 4 && isAlnum(text.charAt(j))) j++;
                    int group = j - i - 1;
                    if (group == 0 || j < text.length() && isAlnum(text.charAt(j))) break;   // not a group of its own
                    sb.append(text, i + 1, j);
                    if (sb.length() >= 15 && mod97(upper(sb)) == 1) return true;
                    if (group < 4) break;
                    i = j;
                }
            } else {
                for (; i < text.length() && isAlnum(text.charAt(i)) && sb.length() < 34; i++) {
                    sb.append(text.charAt(i));
                    if (sb.length() >= 15 && mod97(upper(sb)) == 1) return true;
                }
            }
        }
        return false;
    }

    private static boolean isAlnum(char ch) {
        return ch < 128 && Character.isLetterOrDigit(ch);
    }

    private static String upper(CharSequence s) {
        return s.toString().toUpperCase(Locale.ROOT);
    }

    private static int mod97(CharSequence iban) {
        String moved = iban.subSequence(4, iban.length()).toString() + iban.subSequence(0, 4);
        int r = 0;
        for (int i = 0; i < moved.length(); i++) {
            char ch = moved.charAt(i);
            int v = Character.isDigit(ch) ? ch - '0' : ch - 'A' + 10;
            r = v > 9 ? (r * 100 + v) % 97 : (r * 10 + v) % 97;
        }
        return r;
    }

    /** Letters and digits only, lowercased: a vault value is found however it is cased or spaced. */
    private static String loose(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    private static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
