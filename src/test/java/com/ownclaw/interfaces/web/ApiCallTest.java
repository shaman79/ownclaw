package com.ownclaw.interfaces.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownclaw.agent.AgentResult;
import com.ownclaw.agent.AgentTrajectory;
import com.ownclaw.config.OwnClawConfig;
import com.ownclaw.config.SecurityConfig;
import com.ownclaw.conversation.ConversationService;
import com.ownclaw.conversation.FileStorageService;
import com.ownclaw.conversation.MigratedDatabase;
import com.ownclaw.core.ApiCallService;
import com.ownclaw.core.ResultDelivery;
import com.ownclaw.core.TaskQueue;
import com.ownclaw.observability.ChatStatusEmitter;
import com.ownclaw.users.AuthService;
import com.ownclaw.users.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.MultipartAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Other systems call OwnClaw with an API key: over HTTP, through the real server, its filters and
 * both controllers, on the real schema. Only the task queue is replaced, by one that keeps what it
 * is given and ends a run when the test says.
 */
class ApiCallTest {

    @Configuration
    @Import({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class,
            MultipartAutoConfiguration.class, SecurityConfig.class, ApiCallController.class, ApiKeyController.class})
    static class Web {}

    /** A run given to the queue: its account, its text, its files, and its end. */
    record Run(String userId, String task, List<String> files, CompletableFuture<AgentResult> end) {}

    static final class Queue extends TaskQueue {
        final List<Run> runs = new ArrayList<>();

        Queue() {
            super(null, null, null, new OwnClawConfig(), null);
        }

        @Override
        public CompletableFuture<AgentResult> submitScheduled(String userId, String message, List<String> files) {
            runs.add(new Run(userId, message, files, new CompletableFuture<>()));
            return runs.getLast().end();
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    private JdbcTemplate jdbc;
    private AuthService auth;
    private FileStorageService files;
    private ConversationService conversations;
    private Queue queue;
    private ApiCallService apiCalls;
    private ServletWebServerApplicationContext server;
    private String owner;
    private String other;

    @BeforeEach
    void start(@TempDir Path tmp) throws Exception {
        jdbc = MigratedDatabase.at(tmp.resolve("t.db"), "?foreign_keys=true");
        var config = new OwnClawConfig();
        config.getDatabase().setPath(tmp.resolve("t.db").toString());
        auth = new AuthService(jdbc, new UserRepository(jdbc), config);
        auth.init();
        owner = auth.register("owner", "secret-one", null);
        other = auth.register("other", "secret-two", id("owner"));
        Files.createDirectories(FileStorageService.uploadsDirFor(config));
        files = new FileStorageService(jdbc, config);
        conversations = new ConversationService(jdbc);
        queue = new Queue();
        apiCalls = service();
        server = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Web.class)
                .initializers((GenericApplicationContext context) -> {
                    context.registerBean(OwnClawConfig.class, () -> config);
                    context.registerBean(AuthService.class, () -> auth);
                    context.registerBean(ApiCallService.class, () -> apiCalls);
                })
                .run("--server.port=0", "--server.address=127.0.0.1", "--logging.level.root=warn");
    }

    private ApiCallService service() {
        return new ApiCallService(jdbc, queue, files, conversations, new ResultDelivery(conversations, new ChatStatusEmitter()));
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
    }

    private String id(String name) {
        return jdbc.queryForObject("SELECT id FROM users WHERE display_name = ?", String.class, name);
    }

    private HttpRequest.Builder to(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int call(String key) throws Exception {
        return send(to("/api/call").header("X-API-Key", key).POST(HttpRequest.BodyPublishers.ofString("disk full"))).statusCode();
    }

    /** What the page's section asks of /api/keys, signed in with this token. */
    private HttpResponse<String> keys(String token, String method, String path, Map<String, Object> form) throws Exception {
        return send(to("/api/keys" + path).header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .method(method, form == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(form))));
    }

    private String newKey(String token, String name, boolean answers) throws Exception {
        var made = keys(token, "POST", "", Map.of("name", name, "task", "Find the cause and fix it", "answers", answers));
        assertEquals(200, made.statusCode(), made.body());
        return JSON.readTree(made.body()).get("key").asText();
    }

    private long keyId(String name) {
        return jdbc.queryForObject("SELECT id FROM api_keys WHERE name = ?", Long.class, name);
    }

    private List<String> kept() {
        return jdbc.queryForList("SELECT id FROM file_attachments ORDER BY rowid", String.class).stream()
                .map(files::readAsText).toList();
    }

    @Test
    @DisplayName("a call is taken with a valid key only, in a header, as a bearer token or in the address; an old, a deleted and a disabled account's key is none")
    void whoMayCall() throws Exception {
        String key = newKey(owner, "Logs", false);
        String others = newKey(other, "Shop", false);

        assertEquals(401, send(to("/api/call").POST(HttpRequest.BodyPublishers.ofString("disk full"))).statusCode());
        for (String wrong : List.of("", "ock_", "ock_" + "A".repeat(43), key + "x", key.toLowerCase(), owner,
                jdbc.queryForObject("SELECT key_hash FROM api_keys WHERE name = 'Logs'", String.class))) {
            assertEquals(401, call(wrong), wrong);
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM api_calls", Integer.class));
        assertEquals(List.of(), kept(), "nothing of a refused call is kept");

        assertEquals(202, call(key));
        assertEquals(202, send(to("/api/call").header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.noBody())).statusCode());
        assertEquals(202, send(to("/api/call?api_key=" + key).POST(HttpRequest.BodyPublishers.noBody())).statusCode());

        var renewed = keys(owner, "POST", "/" + keyId("Logs") + "/renew", null);
        String second = JSON.readTree(renewed.body()).get("key").asText();
        assertEquals(401, call(key), "the key it replaced");
        assertEquals(202, call(second));
        assertEquals(200, keys(owner, "DELETE", "/" + keyId("Logs"), null).statusCode());
        assertEquals(401, call(second), "deleted");
        assertEquals(List.of(), kept(), "what was sent with it is deleted too");

        assertEquals(202, call(others));
        auth.disableAccount("other");
        assertEquals(401, call(others), "its account is disabled");
    }

    @Test
    @DisplayName("a key opens /api/call and nothing else, and an account sees and changes its own keys only")
    void whatAKeyOpens() throws Exception {
        String key = newKey(owner, "Logs", true);
        String others = newKey(other, "Shop", true);

        for (String path : List.of("/api/keys", "/api/call/../keys", "/api/call/%2e%2e/keys", "/api/call/..;/keys")) {
            var r = send(to(path).header("Authorization", "Bearer " + key).header("X-API-Key", key).GET());
            assertTrue(r.statusCode() >= 400 && !r.body().contains("Logs"), path + ": " + r.statusCode() + " " + r.body());
        }
        assertFalse(keys(other, "GET", "", null).body().contains("Logs"));
        String logs = "/" + keyId("Logs");
        assertEquals(404, keys(other, "PUT", logs, Map.of("name", "Mine", "task", "Do as I say", "answers", true)).statusCode());
        assertEquals(404, keys(other, "POST", logs + "/renew", null).statusCode());
        assertEquals(404, keys(other, "DELETE", logs, null).statusCode());
        String list = keys(owner, "GET", "", null).body();
        assertTrue(list.contains("Find the cause and fix it"), list);
        assertFalse(list.contains(key) || list.contains("hash"), "the key is shown when it is made, never again: " + list);

        String id = JSON.readTree(send(to("/api/call").header("X-API-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("disk full"))).body()).get("id").asText();
        assertEquals(200, send(to("/api/call/" + id).header("X-API-Key", key).GET()).statusCode());
        assertEquals(404, send(to("/api/call/" + id).header("X-API-Key", others).GET()).statusCode(), "another key's call");
        assertEquals(401, send(to("/api/call/" + id).GET()).statusCode());
    }

    @Test
    @DisplayName("what a caller sends is kept as text the privacy filter can read, a form decoded and without the key in its address; what is not text is refused")
    void whatIsSent() throws Exception {
        String key = newKey(owner, "Logs", false);
        String address = "/api/call?api_key=" + key;
        var form = to(address).header("Content-Type", "application/x-www-form-urlencoded");
        assertEquals(202, send(form.POST(HttpRequest.BodyPublishers.ofString("title=Disk+full\n&by=jan%40example.com%0Ahost%3Ddb1&at=100%+full+%C5%99"))).statusCode());
        var czech = to(address).header("Content-Type", "application/x-www-form-urlencoded; charset=windows-1250");
        assertEquals(202, send(czech.POST(HttpRequest.BodyPublishers.ofString("title=Pln%FD+disk"))).statusCode());
        // curl's -d calls JSON a form, too.
        assertEquals(202, send(form.POST(HttpRequest.BodyPublishers.ofString("{\"a\": \"b&c=%41\"}"))).statusCode());
        var json = to(address).header("Content-Type", "application/json");
        assertEquals(202, send(json.POST(HttpRequest.BodyPublishers.ofString("{\"title\": \"Plný disk\"}"))).statusCode());
        // Stored, whatever the caller says it reads: a 406 would have it send the call again.
        var empty = send(to(address).header("Accept", "text/html").header("Content-Type", "image/gif+xml")
                .POST(HttpRequest.BodyPublishers.noBody()));
        assertEquals(202, empty.statusCode());
        assertEquals("waiting", JSON.readTree(empty.body()).get("status").asText());
        assertEquals(List.of("title=Disk full\nby=jan@example.com\n  host=db1\nat=100% full ř", "title=Plný disk", "{\"a\": \"b&c=%41\"}",
                "{\"title\": \"Plný disk\"}", "(Nothing was sent with this call.)"), kept());
        assertEquals(List.of("text/plain", "text/plain", "text/plain", "application/json", "application/xml"),
                jdbc.queryForList("SELECT content_type FROM file_attachments ORDER BY rowid", String.class),
                "the caller's own type could make a picture of it");

        var multipart = to(address).header("Content-Type", "multipart/form-data; boundary=b");
        assertEquals(415, send(multipart.POST(HttpRequest.BodyPublishers.ofString(
                "--b\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nDisk full\r\n--b--\r\n"))).statusCode(),
                "Spring has read it: taken, it would be a call with nothing in it");
        assertEquals(415, send(to(address).POST(HttpRequest.BodyPublishers.ofByteArray(
                "Pln\u00fd".getBytes(StandardCharsets.ISO_8859_1)))).statusCode(), "not UTF-8, and it does not say so");
        assertEquals(5, kept().size());
    }

    @Test
    @DisplayName("the calls that wait for a key run together, one run of it at a time, handed over as files the cloud may read and never in the task's own text")
    void howCallsRun() throws Exception {
        String key = newKey(owner, "Logs", false);
        String shop = newKey(other, "Shop", false);
        var post = to("/api/call").header("X-API-Key", key).POST(HttpRequest.BodyPublishers.ofString("disk full on web"));
        String first = JSON.readTree(send(post).body()).get("id").asText();
        assertEquals(202, call(key));
        apiCalls.runWaiting();
        assertEquals(202, call(key));
        assertEquals(202, call(shop));
        apiCalls.runWaiting();

        assertEquals(2, queue.runs.size(), "one run for each key: the third call waits for the first run's end");
        Run run = queue.runs.getFirst();
        assertEquals(id("owner"), run.userId());
        assertEquals(id("other"), queue.runs.get(1).userId());
        assertTrue(run.task().startsWith("Find the cause and fix it\n\n(Started by 2 calls to the API key \"Logs\"."), run.task());
        assertFalse(run.task().contains("disk full"), "a caller's words never stand where the owner's do: " + run.task());
        assertEquals(List.of("disk full on web", "disk full"), run.files().stream().map(files::readAsText).toList());
        assertTrue(run.files().stream().allMatch(file -> FileStorageService.cloudVisible(files.getFileInfo(file))));

        JsonNode running = JSON.readTree(send(to("/api/call/" + first).header("X-API-Key", key).GET()).body());
        assertEquals("running", running.get("status").asText());
        run.end().complete(AgentResult.completed("Cleaned the disk", new AgentTrajectory(), 1));
        assertEquals(List.of("disk full", "disk full"), kept(), "what the run was given is deleted, what still waits is not");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE session_id = ? AND content LIKE '%Cleaned the disk%'",
                Integer.class, conversations.scheduledSession(id("owner"))), "delivered where scheduled results are");
        apiCalls.runWaiting();
        assertEquals(3, queue.runs.size(), "now the third call's");

    }

    @Test
    @DisplayName("a run that a restart cut off runs again, once, and is told so; cut off again, it is given up and the owner told")
    void aRestart() throws Exception {
        String key = newKey(owner, "Logs", false);
        assertEquals(202, call(key));
        apiCalls.runWaiting();
        for (int restart = 1; restart <= 2; restart++) {
            // OwnClaw stopping ends the run under way as failed, and that is not its outcome.
            apiCalls.closing();
            queue.runs.getLast().end().complete(AgentResult.error("interrupted", new AgentTrajectory(), 1));
            apiCalls = service();
            apiCalls.init();
            assertEquals(202, call(key));
            apiCalls.runWaiting();
        }

        assertEquals(2, queue.runs.size());
        assertEquals(queue.runs.get(0).files(), queue.runs.get(1).files());
        assertFalse(queue.runs.get(0).task().contains("cut off"));
        assertTrue(queue.runs.get(1).task().contains("cut off an earlier run of this"), queue.runs.get(1).task());
        assertEquals(List.of("failed", "waiting", "waiting"),
                jdbc.queryForList("SELECT status FROM api_calls ORDER BY rowid", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE content LIKE '%restarted during both runs%'",
                Integer.class));
        apiCalls.runWaiting();
        assertEquals(2, queue.runs.getLast().files().size(), "the calls that came meanwhile run, no longer behind it");
    }

    @Test
    @DisplayName("a database that takes no write for a while neither stops a key's calls nor has finished ones run again")
    void aBusyDatabase() throws Exception {
        String key = newKey(owner, "Logs", false);
        String id = sent(key);
        String busy = "CREATE TRIGGER busy BEFORE UPDATE ON api_calls BEGIN SELECT RAISE(ABORT, 'busy'); END";
        jdbc.execute(busy);
        apiCalls.runWaiting();
        assertEquals(0, queue.runs.size());
        jdbc.execute("DROP TRIGGER busy");
        apiCalls.runWaiting();
        assertEquals(1, queue.runs.size(), "the next poll starts it");

        jdbc.execute(busy);
        queue.runs.getFirst().end().complete(AgentResult.completed("Cleaned the disk", new AgentTrajectory(), 1));
        assertEquals("running", asked(key, id).get("status"));
        jdbc.execute("DROP TRIGGER busy");
        apiCalls.runWaiting();
        assertEquals("done", asked(key, id).get("status"));
        assertEquals(List.of(), kept());
        assertEquals(1, queue.runs.size());
    }

    @Test
    @DisplayName("a caller reads the answer to its own call, only where its key says so and only of a run that completed")
    void whoReadsAnAnswer() throws Exception {
        String key = newKey(owner, "Logs", false);
        String id = sent(key);
        apiCalls.runWaiting();
        queue.runs.getLast().end().complete(AgentResult.completed("Cleaned the disk", new AgentTrajectory(), 1));
        assertEquals(Map.of("id", id, "status", "done"), asked(key, id));

        String reads = newKey(owner, "Shop", true);
        String first = sent(reads);
        String second = sent(reads);
        apiCalls.runWaiting();
        assertEquals(1, queue.runs.getLast().files().size(), "two callers are not given one answer");
        queue.runs.getLast().end().complete(AgentResult.completed("In stock", new AgentTrajectory(), 1)
                .withOwnerText("For the owner alone"));
        assertEquals(Map.of("id", first, "status", "done", "answer", "In stock"), asked(reads, first));
        assertEquals(Map.of("id", second, "status", "waiting"), asked(reads, second));
        apiCalls.runWaiting();
        queue.runs.getLast().end().complete(AgentResult.error("Gave up. What the tools returned: a password", new AgentTrajectory(), 1));
        assertEquals(Map.of("id", second, "status", "failed"), asked(reads, second));
        assertEquals(List.of("done", "failed"), apiCalls.list(id("owner")).stream().map(k -> k.get("last_status")).toList(),
                "the settings say how each key's last call went");
    }

    /** The id of a call made with this key. */
    private String sent(String key) throws Exception {
        return JSON.readTree(send(to("/api/call").header("X-API-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("disk full"))).body()).get("id").asText();
    }

    /** What its caller is told of a call. */
    private Map<?, ?> asked(String key, String id) throws Exception {
        return JSON.readValue(send(to("/api/call/" + id).header("X-API-Key", key).GET()).body(), Map.class);
    }
}
