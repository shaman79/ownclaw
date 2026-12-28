package com.ownclaw.auth;

import com.ownclaw.config.OwnClawConfig;
import com.ownclaw.interfaces.web.AuthController;
import com.ownclaw.users.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A password cannot be guessed at full speed, and guessing it from elsewhere does not keep the owner out. */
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
        var controller = new AuthController(auth);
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
