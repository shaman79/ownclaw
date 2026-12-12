package com.ownclaw.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownclaw.config.OwnClawConfig;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Checks at startup that the configured local model can actually be driven, and says plainly
 * what is wrong when it cannot.
 * <p>
 * Two failures were silent before this existed, and both were live on this deployment:
 * <ul>
 *   <li><b>The model is not installed.</b> Every local call returns
 *       {@code {"error":"model '...' not found"}}, which the callers swallow as an ordinary
 *       failure. The effect is a local tier that never works and never says so.</li>
 *   <li><b>The model has no chat template.</b> Ollama reports
 *       {@code capabilities: ["completion"]} and a template of {@code {{ .Prompt }}}. The chat
 *       endpoint then cannot render the messages array, so the system prompt and the role
 *       structure are discarded — {@code prompt_eval_count} comes back far smaller than the
 *       prompt and the model answers something unrelated. Delegation, and every other call
 *       made to the local model, returns nonsense.</li>
 * </ul>
 * Runs on a daemon thread so a cold or unreachable Ollama never delays startup. The same facts
 * are available on demand, with a live chat round-trip, from {@code GET /api/ops/ollama}.
 */
@Component
public class LocalModelCheck {

    private static final Logger log = LoggerFactory.getLogger(LocalModelCheck.class);
    private static final MediaType JSON = MediaType.get("application/json");

    private final OwnClawConfig config;
    private final ObjectMapper mapper;
    private final OkHttpClient http;

    /**
     * The configured model this process gave up on, or null if it is using what it was told to.
     * <p>
     * Written once by the startup check and read by {@link #status()}, so the substitution is
     * visible wherever local health is reported rather than only in a log line nobody tails.
     */
    private volatile String substitutedFrom;

    /**
     * Whether the model actually in use advertises tool calling.
     * <p>
     * Recorded as state by the startup check rather than probed per request: {@code /api/show}
     * is a network round trip, and this is read on the hot path of every reasoning step. It
     * reflects the model AFTER any substitution, which is the one that will really be called.
     * <p>
     * Volatile and defaulting to false, so a process that has not finished its check yet uses
     * the text protocol rather than offering tools to a model that may not understand them.
     */
    private volatile boolean toolsCapable = false;

    /** Whether the configured (or substituted) local model advertises tool calling. */
    public boolean toolsCapable() {
        return toolsCapable;
    }

    /**
     * Each model's context length, from the first {@code /api/show} this process made for it --
     * at startup, for a substitute, on a status check, or when a call needed it.
     */
    private final Map<String, Integer> contextLengths = new ConcurrentHashMap<>();

    /**
     * Whether each model's chat template writes tool calls in the text format
     * {@link TextToolCalls} reads, from the same {@code /api/show} as its context length.
     */
    private final Map<String, Boolean> callsAsText = new ConcurrentHashMap<>();

    @Autowired
    public LocalModelCheck(OwnClawConfig config, ObjectMapper mapper) {
        // Seconds, not the chat client's hour: every question here is answered from the model
        // files without inference, so a server silent for longer has stopped answering.
        this(config, mapper, new OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build());
    }

    /** With the HTTP client given, so a test can answer the calls itself. */
    LocalModelCheck(OwnClawConfig config, ObjectMapper mapper, OkHttpClient http) {
        this.config = config;
        this.mapper = mapper;
        this.http = http;
    }

    /** The smallest context window the owner can choose, 4k: the steps double from it. */
    static final int SMALLEST_CONTEXT_WINDOW = 4096;

    /**
     * The context window a local model is used with, in tokens: the one chosen on the settings
     * page ({@link OwnClawConfig.Executor#getContextWindow}), or the model's own maximum
     * ({@link #modelContextLength}) when none is chosen or the one chosen is larger. Every
     * {@code /api/chat} this application sends carries it as num_ctx
     * ({@link OllamaProvider#streamChat}), so all of them agree and Ollama keeps the model loaded.
     *
     * @throws LlmException when the model's maximum cannot be read
     */
    public int contextLength(String model) {
        int maximum = modelContextLength(model);
        int chosen = config.getExecutor().getContextWindow();
        return chosen > 0 ? Math.min(chosen, maximum) : maximum;
    }

    /**
     * The context windows the owner chooses from for a model whose own maximum is
     * {@code maximum}: 4k, 8k, 16k, 32k ... each below it. The maximum itself is chosen as 0.
     * With {@link Integer#MAX_VALUE}, every step any model can be given.
     */
    public static List<Integer> contextWindowSteps(int maximum) {
        var steps = new ArrayList<Integer>();
        for (long step = SMALLEST_CONTEXT_WINDOW; step < maximum; step *= 2) steps.add((int) step);
        return steps;
    }

    /**
     * The model's maximum, for the settings page: known from an {@code /api/show} already made for
     * it, or null.
     */
    public Integer knownModelContextLength(String model) {
        return model == null ? null : contextLengths.get(model);
    }

    /**
     * A local model's own maximum context window in tokens:
     * {@code <general.architecture>.context_length} from Ollama's {@code /api/show}.
     * <p>
     * Known from the first {@code /api/show} made for the model, whoever made it; for a model
     * none has been made for yet -- a substitute chosen at runtime, a model named by a request --
     * it is read now. When it cannot be read, the call that needed it fails with the reason, and
     * the next call reads again.
     *
     * @throws LlmException when Ollama cannot be asked, or does not say
     */
    int modelContextLength(String model) {
        Integer known = contextLengths.get(model);
        if (known != null) return known;
        String url = config.getExecutor().getUrl();
        try {
            show(url, model);
        } catch (Exception e) {
            throw new LlmException("ollama", "could not read the context window of '" + model
                    + "' from /api/show: " + e.getMessage(), 0, e);
        }
        known = contextLengths.get(model);
        if (known == null) {
            throw new LlmException("ollama", "/api/show gives no context length for '" + model
                    + "', so its context window is unknown");
        }
        return known;
    }

    /**
     * Whether a model's chat template writes its tool calls in the text format
     * {@link TextToolCalls} reads ({@link TextToolCalls#writtenBy}): known from the first
     * {@code /api/show} made for the model, and read now when none has been. A model that cannot
     * be asked is offered its tools natively, as every model was before.
     */
    public boolean writesToolCallsAsText(String model) {
        Boolean known = callsAsText.get(model);
        if (known != null) return known;
        try {
            show(config.getExecutor().getUrl(), model);
        } catch (Exception e) {
            log.debug("Could not read the chat template of '{}': {}", model, e.getMessage());
            return false;
        }
        return callsAsText.getOrDefault(model, false);
    }

    /** {@code <general.architecture>.context_length} from an {@code /api/show} reply, or null. */
    static Integer contextLengthIn(JsonNode show) {
        JsonNode info = show.path("model_info");
        String architecture = info.path("general.architecture").asText("");
        JsonNode length = info.path(architecture + ".context_length");
        return architecture.isEmpty() || !length.canConvertToInt() || length.asInt() <= 0
                ? null : length.asInt();
    }

    /**
     * Probe the local tier once the context is up — deliberately NOT {@code @PostConstruct}.
     * <p>
     * The executor URL lives in two places: the yaml default {@code http://localhost:11434} and
     * the {@code ollama_url} row that {@link com.ownclaw.config.SetupWizardService} copies into
     * config at its own startup. Running this probe from {@code @PostConstruct} raced that copy,
     * and on the startups it lost it probed localhost, found nothing, and logged "Local tier
     * unavailable" on a host whose local tier was fine — while leaving {@code toolsCapable}
     * false. Two of this morning's restarts did exactly that.
     * <p>
     * {@code ApplicationReadyEvent} fires after every bean has initialised, so the setting has
     * been applied and there is one URL rather than a race between two.
     */
    @org.springframework.context.event.EventListener(
            org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void scheduleCheck() {
        Thread t = new Thread(this::check, "local-model-check");
        t.setDaemon(true);
        t.start();
    }

    /** Package-private rather than private so the tests can run it without a Spring context. */
    void check() {
        String url = config.getExecutor().getUrl();
        String model = config.getExecutor().getModel();
        if (url == null || url.isBlank() || model == null || model.isBlank()) {
            log.warn("Local model check skipped: executor url or model is not configured");
            return;
        }

        List<String> installed;
        try {
            installed = installedModels(url);
        } catch (Exception e) {
            log.warn("Local tier unavailable: {} is not reachable ({}). Delegation, and every "
                            + "other local call, will fail until it is.",
                    url, e.getMessage());
            return;
        }

        if (!installed.contains(model)) {
            log.error("LOCAL TIER BROKEN: model '{}' is not installed on {}. Every local call will "
                            + "fail with \"model not found\". Installed: {}. Fix with `ollama pull <model>` "
                            + "on that host, or point ownclaw.executor.model (OWNCLAW_EXECUTOR_MODEL) at one "
                            + "of the models listed.",
                    model, url, installed.isEmpty() ? "(none)" : installed);
            substitute(url, model, installed);
            return;
        }

        try {
            JsonNode show = show(url, model);
            var capabilities = new ArrayList<String>();
            for (JsonNode c : show.path("capabilities")) {
                capabilities.add(c.asText());
            }
            String template = show.path("template").asText("").trim();
            boolean chatUsable = chatUsable(template, capabilities);

            if (!chatUsable) {
                log.error("LOCAL TIER BROKEN: model '{}' cannot be used through /api/chat. "
                                + "capabilities={}, template is the bare \"{{ .Prompt }}\" placeholder and "
                                + "Ollama has no built-in renderer for this architecture, so it cannot "
                                + "render the message list: the system prompt and the roles are discarded "
                                + "(prompt_eval_count comes back near 1) and delegation, like every other "
                                + "local call, receives unrelated text. The weights are almost certainly "
                                + "fine — the GGUF simply "
                                + "ships without a chat_template, which is common for community HuggingFace "
                                + "GGUF uploads. Either point OWNCLAW_EXECUTOR_MODEL at a model whose "
                                + "template renders messages, or re-create this one with a Modelfile that "
                                + "supplies the right template for its tokeniser. Confirm either way with "
                                + "GET /api/ops/ollama — promptEvalCount must match the prompt size.",
                        model, capabilities);
                substitute(url, model, installed);
                return;
            }

            toolsCapable = capabilities.contains("tools");
            Integer window = contextLengths.get(model);
            log.info("Local model '{}' ready on {} (capabilities={}, context window {}, tool calls {})", model, url,
                    capabilities, window == null ? "not stated by /api/show"
                            : contextLength(model) + " of its " + window + " tokens",
                    !callsAsText.getOrDefault(model, false) ? "offered natively"
                            : config.getExecutor().isToolCallsAsText() ? "read as text as they stream"
                            : "offered natively (text calls switched off)");
            if (toolsCapable && !(callsAsText.getOrDefault(model, false) && config.getExecutor().isToolCallsAsText())) {
                // Offered natively, a tool call reaches this application only once it is written
                // whole: the owner sees no progress while it is, and a call that takes longer to
                // write than the read timeout allows is ended by it (TextToolCalls).
                log.warn("Local model '{}': its tool calls cannot stream ({}): each arrives only once the model has "
                        + "written all of it, with no progress shown meanwhile, and one that takes longer than the "
                        + "read timeout to write is ended by it", model, !callsAsText.getOrDefault(model, false)
                        ? "its chat template writes them in no format this application reads as text"
                        : "text calls are switched off, OWNCLAW_EXECUTOR_TOOL_CALLS_AS_TEXT=false");
            }
        } catch (Exception e) {
            log.warn("Could not inspect local model '{}' on {}: {}", model, url, e.getMessage());
        }
    }

    /**
     * Run on a model that works instead of a model that does not.
     * <p>
     * The check above could already tell, at startup, that the configured model would fail every
     * call — and then let it fail every call for months. On this deployment the working model was
     * sitting on the same host the whole time: the configured GGUF ships without a chat template,
     * while {@code nemotron-cascade-2} beside it renders messages fine. Detecting a fault and
     * then doing nothing about it is not a diagnostic, it is a slower way to be broken.
     * <p>
     * So: if anything installed can be driven, use it. The substitution lasts for this process
     * only and is never written back to configuration, which keeps the owner's setting
     * authoritative — correcting {@code OWNCLAW_EXECUTOR_MODEL} takes effect on the next restart,
     * and nothing here has quietly rewritten it in the meantime. It is logged at WARN and carried
     * in {@link #status()}, because a system that swaps its own model and says nothing is worse
     * than one that stops.
     * <p>
     * Doing nothing is still the right outcome when nothing installed is usable; a bad
     * substitution would be harder to diagnose than the original fault.
     */
    private void substitute(String url, String configured, List<String> installed) {
        record Candidate(String name, List<String> capabilities) {}
        var usable = new ArrayList<Candidate>();
        for (String name : installed) {
            if (name.equals(configured)) continue;
            try {
                JsonNode show = show(url, name);
                var caps = new ArrayList<String>();
                for (JsonNode c : show.path("capabilities")) caps.add(c.asText());
                // An embedding model renders no conversation no matter what else it says.
                if (caps.contains("embedding")) continue;
                if (chatUsable(show.path("template").asText("").trim(), caps)) {
                    usable.add(new Candidate(name, caps));
                }
            } catch (Exception e) {
                log.debug("Could not inspect candidate '{}': {}", name, e.getMessage());
            }
        }
        if (usable.isEmpty()) {
            log.error("No installed model on {} can be driven through /api/chat, so the local tier "
                    + "stays down. Install one that renders messages, or upgrade Ollama — a model "
                    + "that looks unusable is often a server too old to read its Jinja template.", url);
            return;
        }
        // Prefer the most capable: tool use first, then reasoning. Name breaks ties so the choice
        // is the same on every boot rather than following whatever order /api/tags happened to
        // return -- a fallback that picks differently each restart is its own kind of bug.
        usable.sort(java.util.Comparator
                .comparing((Candidate c) -> c.capabilities().contains("tools"))
                .thenComparing(c -> c.capabilities().contains("thinking"))
                .reversed()
                .thenComparing(Candidate::name));
        Candidate chosen = usable.get(0);

        config.getExecutor().setModel(chosen.name());
        substitutedFrom = configured;
        toolsCapable = chosen.capabilities().contains("tools");
        log.warn("LOCAL TIER SELF-HEALED: '{}' cannot be driven, so this process is using '{}' "
                        + "instead (capabilities={}). The local tier works now. This lasts until "
                        + "restart and nothing has been written to your configuration — set "
                        + "OWNCLAW_EXECUTOR_MODEL to '{}' to make it permanent, or fix the "
                        + "configured model and restart. Other usable models: {}.",
                configured, chosen.name(), chosen.capabilities(), chosen.name(),
                usable.size() == 1 ? "(none)"
                        : usable.subList(1, usable.size()).stream().map(Candidate::name).toList());
    }

    /** The configured model that was abandoned this boot, or null if none was. */
    public String substitutedFrom() {
        return substitutedFrom;
    }

    /**
     * Whether the server answers {@code /api/tags} now, within this check's timeouts: the probe
     * {@link OllamaProvider#isAvailable()} makes. It only proves the server answers -- whether
     * the model can be driven is {@link #status()}'s question.
     */
    public boolean reachable() {
        try {
            installedModels(config.getExecutor().getUrl());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * A live status probe for the local tier, cheap enough to run on a settings page load.
     *
     * @param ok     the configured model is installed AND can actually be driven
     * @param detail one line explaining why, for display
     */
    public record LocalStatus(boolean ok, String model, boolean reachable,
                              boolean installed, boolean usable, String detail) {}

    /**
     * Ask the local tier whether it is genuinely usable right now.
     * <p>
     * Written because the Settings page rendered a hardcoded green dot next to Ollama, so the
     * one screen reporting local health said it was fine throughout the months it was broken.
     * The obvious fix — binding that dot to the setup wizard's {@code ollamaReachable} — would
     * not have helped: that is a boot-time snapshot, and Ollama <em>was</em> reachable the whole
     * time. The server answered, the model was installed, and every call still returned
     * nonsense, because the server could not render a chat template for that architecture.
     * Reachability was never the question.
     * <p>
     * So this checks what actually matters: is the configured model installed, and can it be
     * driven through {@code /api/chat}. Both come from {@code /api/tags} and {@code /api/show},
     * which cost milliseconds — no inference, so no 60-133 second round trip on a page load.
     */
    public LocalStatus status() {
        String url = config.getExecutor().getUrl();
        String model = config.getExecutor().getModel();
        if (url == null || url.isBlank() || model == null || model.isBlank()) {
            return new LocalStatus(false, model, false, false, false,
                    "Local model or URL is not configured.");
        }
        List<String> installed;
        try {
            installed = installedModels(url);
        } catch (Exception e) {
            return new LocalStatus(false, model, false, false, false,
                    "Not reachable at " + url + " (" + e.getMessage() + ")");
        }
        if (!installed.contains(model)) {
            return new LocalStatus(false, model, true, false, false,
                    "Reachable, but '" + model + "' is not installed. Installed: "
                            + (installed.isEmpty() ? "(none)" : String.join(", ", installed)));
        }
        try {
            JsonNode show = show(url, model);
            var capabilities = new ArrayList<String>();
            for (JsonNode c : show.path("capabilities")) capabilities.add(c.asText());
            String template = show.path("template").asText("").trim();
            if (!chatUsable(template, capabilities)) {
                return new LocalStatus(false, model, true, true, false,
                        "Installed but NOT usable through /api/chat — no renderer for this "
                        + "architecture, so prompts are discarded and answers are unrelated. "
                        + "capabilities=" + capabilities + ". Upgrading Ollama often fixes this.");
            }
            // Refresh it here rather than leaving it set at boot. A model swap -- which happens
            // on this host every time an Ollama upgrade clobbers the unit file -- would
            // otherwise leave the protocol choice keyed to whatever was loaded at startup.
            toolsCapable = capabilities.contains("tools");
            String from = substitutedFrom;
            return new LocalStatus(true, model, true, true, true,
                    from == null
                            ? "Ready (capabilities=" + capabilities + ")"
                            : "Ready (capabilities=" + capabilities + ") — substituted for '" + from
                              + "', which cannot be driven through /api/chat. Set "
                              + "OWNCLAW_EXECUTOR_MODEL to '" + model + "' to make this permanent.");
        } catch (Exception e) {
            return new LocalStatus(false, model, true, true, false,
                    "Installed, but could not be inspected: " + e.getMessage());
        }
    }

    /**
     * Whether this model can be driven through {@code /api/chat}.
     * <p>
     * Ollama has no "chat" capability — the real values are completion, tools, insert, vision,
     * embedding and thinking — so asking for one was a bug that flagged every model as broken.
     * The chat path works when something renders the message list. Three things can:
     * <ol>
     *   <li><b>A Go template</b> that walks {@code .Messages} or inserts {@code .System}.</li>
     *   <li><b>A Jinja chat template</b>, which Ollama 0.34 and later read straight from the
     *       GGUF's {@code tokenizer.chat_template} metadata. Jinja statement syntax
     *       ({@code {%- if ... %}}) is the giveaway; the bare {@code {{ .Prompt }}} fallback
     *       contains none of it.</li>
     *   <li><b>A built-in renderer</b> for the architecture. Ollama does not expose which
     *       architectures have one, but a model left with the bare placeholder that still
     *       advertises tools or thinking must have it, because neither capability is reachable
     *       without structured messages.</li>
     * </ol>
     * The Jinja case is not hypothetical and is the reason this method is not just a capability
     * check. On this deployment, {@code qwen35moe} under Ollama 0.18.3 reported
     * {@code capabilities: [completion]} with a {@code {{ .Prompt }}} template and received one
     * token of a fifty-token prompt — the GGUF's Jinja template was there all along, but 0.18.3
     * could not parse Jinja and silently fell back. Upgrading the server to 0.34.2 turned the
     * same unmodified model into {@code [tools, thinking, completion]} with a 7.7 kB Jinja
     * template. So a model that looks unusable is often a server too old to render it, and the
     * fix is the Ollama version rather than the model.
     */
    public static boolean chatUsable(String template, List<String> capabilities) {
        String t = template == null ? "" : template.trim();
        if (t.contains(".Messages") || t.contains(".System")) {
            return true;    // Go template that renders a conversation itself
        }
        if (t.contains("{%")
                && (t.contains("messages") || t.contains("im_start")
                    || t.contains("add_generation_prompt"))) {
            return true;    // Jinja chat template from the GGUF metadata
        }
        // A bare placeholder plus a richer capability set means a built-in renderer is in play.
        return capabilities.contains("tools") || capabilities.contains("thinking");
    }

    private List<String> installedModels(String url) throws Exception {
        Request req = new Request.Builder().url(OllamaProvider.endpoint(url, "/api/tags")).get().build();
        try (Response resp = http.newCall(req).execute()) {
            String body = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                throw new IllegalStateException("HTTP " + resp.code());
            }
            var names = new ArrayList<String>();
            for (JsonNode n : mapper.readTree(body).path("models")) {
                names.add(n.path("name").asText());
            }
            return names;
        }
    }

    /** The one place this class asks Ollama about a model; what it says of the window is kept. */
    private JsonNode show(String url, String model) throws Exception {
        RequestBody body = RequestBody.create(
                mapper.writeValueAsString(java.util.Map.of("model", model)), JSON);
        Request req = new Request.Builder().url(OllamaProvider.endpoint(url, "/api/show")).post(body).build();
        try (Response resp = http.newCall(req).execute()) {
            String text = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                throw new IllegalStateException("HTTP " + resp.code() + ": " + text);
            }
            JsonNode show = mapper.readTree(text);
            Integer window = contextLengthIn(show);
            if (window != null) contextLengths.put(model, window);
            callsAsText.put(model, TextToolCalls.writtenBy(show.path("template").asText("")));
            return show;
        }
    }
}
