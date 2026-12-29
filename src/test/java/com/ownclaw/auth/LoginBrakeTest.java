package com.ownclaw.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ownclaw.config.OwnClawConfig;
import com.ownclaw.config.SetupWizardService;
import com.ownclaw.conversation.ConversationService;
import com.ownclaw.conversation.MigratedDatabase;
import com.ownclaw.core.TaskQueue;
import com.ownclaw.interfaces.CommandHandler;
import com.ownclaw.interfaces.web.AuthController;
import com.ownclaw.interfaces.web.ChatWebSocketHandler;
import com.ownclaw.observability.ChatStatusEmitter;
import com.ownclaw.skillrunner.SkillInteractionHandler;
import com.ownclaw.users.AuthService;
import com.ownclaw.users.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A password cannot be guessed at full speed, and guessing it from elsewhere does not keep the owner out;
 * changed, it ends every login made with the one before.
 */
class LoginBrakeTest {

    /** A clock the test moves. */
    static final class Hand extends Clock {
        Instant now = Instant.parse("2026-12-28T12:00:00Z");
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    /** A request the proxy at 192.0.2.1 passes on, as everybody's is; from this visitor, as Cloudflare names him. */
    static HttpServletRequest from(String visitor) {
        return (HttpServletRequest) Proxy.newProxyInstance(LoginBrakeTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getRemoteAddr" -> "192.0.2.1";
                    case "getHeader" -> "CF-Connecting-IP".equals(args[0]) ? visitor : null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    @DisplayName("after five failures in a row the right password is refused too, from that address alone; a login clears the count")
    void theLoginWaits() {
        var auth = new AuthService(null, null, new OwnClawConfig()) {
            @Override public String login(String username, String password) {
                if (password.equals("right")) return "a token";
                throw new IllegalArgumentException("Invalid username or password");
            }
        };
        var controller = new AuthController(auth, null);
        var wrong = Map.of("username", "owner", "password", "wrong");
        var right = Map.of("username", "owner", "password", "right");

        for (int i = 0; i < 4; i++) assertEquals(401, controller.login(wrong, from("203.0.113.7")).getStatusCode().value());
        assertEquals(200, controller.login(right, from("203.0.113.7")).getStatusCode().value());
        for (int i = 0; i < 5; i++) assertEquals(401, controller.login(wrong, from("203.0.113.7")).getStatusCode().value());

        ResponseEntity<?> refused = controller.login(right, from("203.0.113.7"));
        assertEquals(429, refused.getStatusCode().value(), "a guess that is right is not told so either");
        assertEquals("10", refused.getHeaders().getFirst("Retry-After"));
        assertEquals(Map.of("error", "Too many failed logins. Try again in 10 seconds."), refused.getBody());
        assertEquals(200, controller.login(right, from("198.51.100.4")).getStatusCode().value(), "the owner, elsewhere");
    }

    /** An open socket of the chat page, signed in with this token; what became of it is in {@code closed}. */
    static WebSocketSession socket(String token, List<CloseStatus> closed) {
        var attributes = new HashMap<String, Object>();
        return (WebSocketSession) Proxy.newProxyInstance(LoginBrakeTest.class.getClassLoader(),
                new Class<?>[]{WebSocketSession.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getAttributes" -> attributes;
                    case "getUri" -> URI.create("ws://localhost/ws/chat?token=" + token);
                    case "isOpen" -> closed.isEmpty();
                    case "close" -> closed.add((CloseStatus) args[0]) ? null : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    @Test
    @DisplayName("a changed password ends the account's every login and open socket; the device it was changed on has a new token")
    void aChangedPasswordEndsEveryLogin(@TempDir Path tmp) throws Exception {
        var jdbc = MigratedDatabase.at(tmp.resolve("t.db"));
        var auth = new AuthService(jdbc, new UserRepository(jdbc), new OwnClawConfig());
        auth.init();
        String mine = auth.register("owner", "first-one", null), theirs = auth.register("guest", "guests-own",
                auth.validateToken(mine).orElseThrow());
        String userId = auth.validateToken(mine).orElseThrow();
        var ran = new ArrayList<String>();
        var chat = new ChatWebSocketHandler(new TaskQueue(null, null, null, new OwnClawConfig(), null), null,
                new ConversationService(jdbc), new ChatStatusEmitter(),
                new CommandHandler(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null) {
                    @Override public Optional<String> handle(String user, String text, String session) {
                        ran.add(text);
                        return Optional.of("done");
                    }
                },
                new SetupWizardService(null, new OwnClawConfig(), null, null, null) {
                    @Override public boolean isSetupNeeded() { return false; }
                }, auth, new SkillInteractionHandler(), null, null, new ObjectMapper());
        var controller = new AuthController(auth, chat);
        List<CloseStatus> stolenClosed = new ArrayList<>(), guestClosed = new ArrayList<>();
        var stolen = socket(mine, stolenClosed);
        var guest = socket(theirs, guestClosed);
        chat.afterConnectionEstablished(stolen);
        chat.afterConnectionEstablished(guest);

        // Not with a wrong current password, nor to one too short; and each guess is a failed login.
        var wrong = Map.of("current", "a guess", "password", "second-one");
        assertEquals(400, controller.changePassword("Bearer " + mine, Map.of("current", "first-one", "password", "abc"),
                from("203.0.113.7")).getStatusCode().value());
        assertEquals(401, controller.changePassword(null, wrong, from("203.0.113.7")).getStatusCode().value());
        for (int i = 0; i < 5; i++) {
            assertEquals(403, controller.changePassword("Bearer " + mine, wrong, from("203.0.113.7")).getStatusCode().value());
        }
        var right = Map.of("current", "first-one", "password", "second-one");
        assertEquals(429, controller.changePassword("Bearer " + mine, right, from("203.0.113.7")).getStatusCode().value());
        assertEquals(userId, auth.validateToken(mine).orElseThrow(), "nothing has changed so far");
        assertEquals(List.of(), stolenClosed);

        var changed = controller.changePassword("Bearer " + mine, right, from("198.51.100.4"));
        assertEquals(200, changed.getStatusCode().value());
        String token = ((Map<?, ?>) changed.getBody()).get("token").toString();
        assertEquals(userId, auth.validateToken(token).orElseThrow(), "this device stays signed in");
        assertTrue(auth.validateToken(mine).isEmpty(), "every login before is over");
        assertEquals(userId, auth.validateToken(auth.login("owner", "second-one")).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> auth.login("owner", "first-one"));
        assertEquals(List.of(CloseStatus.NORMAL), stolenClosed);
        chat.handleMessage(stolen, new TextMessage("{\"message\":\"/cred list\"}"));
        assertEquals(List.of(), ran, "nor is what a closed socket still sends read");
        assertTrue(auth.validateToken(theirs).isPresent(), "another account is not touched");
        assertEquals(List.of(), guestClosed);

        // A token that names no password, as they were issued before: signed out, once.
        byte[] key = jdbc.queryForObject("SELECT value FROM system_settings WHERE key = 'jwt_secret'", String.class)
                .getBytes(StandardCharsets.UTF_8);
        assertTrue(auth.validateToken(Jwts.builder().subject(userId).signWith(Keys.hmacShaKeyFor(key)).compact()).isEmpty());
    }

    @Test
    @DisplayName("what a stranger types to register and asks of the ops API adds no line to the log")
    void strangersWriteNoLines(@TempDir Path tmp) throws Exception {
        var jdbc = MigratedDatabase.at(tmp.resolve("t.db"));
        var auth = new AuthService(jdbc, new UserRepository(jdbc), new OwnClawConfig());
        auth.init();
        auth.register("owner", "first-one", null);
        String typed = "x\nsecond line";
        var ops = (HttpServletRequest) Proxy.newProxyInstance(LoginBrakeTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getServletPath" -> "/api/ops/" + typed;                 // as the container decodes it
                    case "getRequestURI" -> "/api/ops/x%0asecond%20line";
                    case "getMethod" -> "GET";
                    case "getRemoteAddr" -> "192.0.2.1";
                    case "getHeader" -> "X-Ops-Token".equals(args[0]) ? opsToken : null;
                    default -> null;
                });
        var config = new OwnClawConfig();
        config.getOps().setToken("t".repeat(OpsAuthFilter.MIN_TOKEN_LENGTH));
        var response = (HttpServletResponse) Proxy.newProxyInstance(LoginBrakeTest.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class}, (proxy, method, args) ->
                        method.getName().equals("getWriter") ? new PrintWriter(new StringWriter()) : null);

        var log = new ListAppender<ILoggingEvent>();
        log.start();
        var root = (Logger) LoggerFactory.getLogger("com.ownclaw");
        root.addAppender(log);
        try {
            assertThrows(AuthService.RegistrationClosedException.class, () -> auth.register(typed, "password", null));
            var filter = new OpsAuthFilter(config);
            filter.doFilter(ops, response, (q, s) -> { });
            opsToken = config.getOps().getToken();
            filter.doFilter(ops, response, (q, s) -> { });
        } finally {
            root.detachAppender(log);
        }
        var lines = log.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertTrue(lines.stream().noneMatch(line -> line.contains("\n")), lines.toString());
        assertEquals(2, lines.stream().filter(line -> line.contains("GET /api/ops/x%0asecond%20line")).count(),
                "refused and served alike: " + lines);
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Rejected account creation")), lines.toString());
    }

    /** What the ops request presents. */
    private String opsToken;

    @Test
    @DisplayName("each further failure doubles the wait, up to fifteen minutes; a day after the last the address starts anew")
    void theWaitGrows() {
        var clock = new Hand();
        var brake = new LoginBrake(clock);
        for (int i = 0; i < 5; i++) assertEquals(Duration.ZERO, brake.attempt("a"));
        for (int seconds : new int[]{10, 20, 40, 80, 160, 320, 640, 900, 900}) {
            assertEquals(Duration.ofSeconds(seconds), brake.attempt("a"));
            clock.now = clock.now.plusSeconds(seconds);
            assertEquals(Duration.ZERO, brake.attempt("a"), "after " + seconds + " seconds");
        }
        clock.now = clock.now.plus(Duration.ofDays(2));
        for (int i = 0; i < 5; i++) assertEquals(Duration.ZERO, brake.attempt("a"));
    }

    @Test
    @DisplayName("the address is the visitor's, not the proxy's; an IPv6 visitor is his whole network, and a name is never looked up")
    void whoseAddress() {
        assertEquals("203.0.113.7", LoginBrake.addressOf(from("203.0.113.7")));
        assertEquals("192.0.2.1", LoginBrake.addressOf(from(null)));
        assertEquals(LoginBrake.addressOf(from("2001:db8:1:2:aaaa::1")), LoginBrake.addressOf(from("2001:db8:1:ff:bbbb::9")));
        assertNotEquals(LoginBrake.addressOf(from("2001:db8:1:2::1")), LoginBrake.addressOf(from("2001:db8:1:102::1")));
        assertEquals("g::x", LoginBrake.addressOf(from("g::x")));
    }
}
