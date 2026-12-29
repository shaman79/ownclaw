package com.ownclaw.interfaces.web;

import com.ownclaw.auth.LoginBrake;
import com.ownclaw.users.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * REST controller for authentication: register, login, and an account's own password.
 * Returns JWT tokens for WebSocket authentication.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService authService;
    private final ChatWebSocketHandler chat;
    private final LoginBrake loginBrake = new LoginBrake(Clock.systemUTC());

    public AuthController(AuthService authService, ChatWebSocketHandler chat) {
        this.authService = authService;
        this.chat = chat;
    }

    /**
     * Auth status — tells the frontend whether to show register or login.
     * Also validates an existing token if provided.
     * GET /api/auth/status
     */
    @GetMapping("/status")
    public ResponseEntity<?> status(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        boolean hasUsers = authService.hasRegisteredUsers();
        var userId = bearerUserId(authHeader);
        boolean authenticated = userId.isPresent();

        return ResponseEntity.ok(Map.of(
                "hasUsers", hasUsers,
                "authenticated", authenticated,
                // Self-registration exists only for first-run setup (see AuthService.register)
                "registrationOpen", !hasUsers,
                "owner", authService.isOwner(userId.orElse(null))
        ));
    }

    private Optional<String> bearerUserId(String authHeader) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authService.validateToken(authHeader.substring(7));
        }
        return Optional.empty();
    }

    /**
     * Register a new user.
     * POST /api/auth/register
     * Body: {"username": "...", "password": "..."}
     * Returns: {"token": "jwt...", "username": "..."} for the first account (first-run setup).
     * Once an account exists this needs the owner's Bearer token and returns no token,
     * so that adding an account for someone else does not sign the owner out of theirs.
     */
    @PostMapping("/register")
    public ResponseEntity<?> register(@RequestHeader(value = "Authorization", required = false) String authHeader,
                                      @RequestBody Map<String, String> body) {
        String username = body.get("username");
        String password = body.get("password");

        if (username == null || username.isBlank() || AuthService.tooShort(password)) {
            return ResponseEntity.badRequest().body(Map.of("error", "Username required, password must be at least "
                    + AuthService.MIN_PASSWORD_LENGTH + " characters"));
        }

        String requesterId = bearerUserId(authHeader).orElse(null);
        try {
            String token = authService.register(username.trim(), password, requesterId);
            if (requesterId != null) {
                return ResponseEntity.ok(Map.of("username", username.trim(), "created", true));
            }
            return ResponseEntity.ok(Map.of("token", token, "username", username.trim()));
        } catch (AuthService.RegistrationClosedException e) {
            return ResponseEntity.status(403).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Login with existing credentials.
     * POST /api/auth/login
     * Body: {"username": "...", "password": "..."}
     * Returns: {"token": "jwt..."}, or 429 while the address has to wait after failed logins.
     */
    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String username = body.get("username");
        String password = body.get("password");

        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Username and password required"));
        }

        String address = LoginBrake.addressOf(request);
        Duration wait = loginBrake.attempt(address);
        if (!wait.isZero()) return tooMany(wait);

        try {
            String token = authService.login(username.trim(), password);
            loginBrake.succeeded(address);
            return ResponseEntity.ok(Map.of("token", token, "username", username.trim()));
        } catch (IllegalArgumentException e) {
            // Never what was typed: a password typed into the name's field is one too.
            log.warn("Failed login from {}", address);
            return ResponseEntity.status(401).body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Change the password of the account that is signed in.
     * POST /api/auth/password
     * Body: {"current": "...", "password": "..."}
     * Returns: {"token": "jwt..."} for this device. Every other login of the account ends, with its open
     * sockets -- a socket is asked for its token only when it connects. 403 for a wrong current
     * password, which counts as a failed login: 429 while the address has to wait.
     */
    @PostMapping("/password")
    public ResponseEntity<?> changePassword(@RequestHeader(value = "Authorization", required = false) String authHeader,
                                            @RequestBody Map<String, String> body, HttpServletRequest request) {
        Optional<String> userId = bearerUserId(authHeader);
        if (userId.isEmpty()) return ResponseEntity.status(401).body(Map.of("error", "Authentication required"));

        String current = body.get("current");
        String password = body.get("password");
        if (current == null || AuthService.tooShort(password)) {
            return ResponseEntity.badRequest().body(Map.of("error", "Current password required, the new one must be at least "
                    + AuthService.MIN_PASSWORD_LENGTH + " characters"));
        }

        String address = LoginBrake.addressOf(request);
        Duration wait = loginBrake.attempt(address);
        if (!wait.isZero()) return tooMany(wait);

        try {
            String token = authService.changePassword(userId.get(), current, password);
            loginBrake.succeeded(address);
            chat.closeSockets(userId.get());
            return ResponseEntity.ok(Map.of("token", token));
        } catch (AuthService.WrongPasswordException e) {
            log.warn("Wrong current password from {}", address);
            return ResponseEntity.status(403).body(Map.of("error", e.getMessage()));
        }
    }

    private static ResponseEntity<?> tooMany(Duration wait) {
        long seconds = wait.toSeconds() + 1;
        return ResponseEntity.status(429).header("Retry-After", String.valueOf(seconds))
                .body(Map.of("error", "Too many failed logins. Try again in " + seconds + " seconds."));
    }
}
