package com.ownclaw.interfaces.web;

import com.ownclaw.core.ApiCallService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** The API keys of the account signed in (Settings → API keys): what other systems call OwnClaw with. */
@RestController
@RequestMapping("/api/keys")
public class ApiKeyController {

    private final ApiCallService apiCalls;

    public ApiKeyController(ApiCallService apiCalls) {
        this.apiCalls = apiCalls;
    }

    /**
     * @param task    what OwnClaw does when it is called with the key
     * @param answers whether whoever has the key may read what a run answered
     */
    public record KeyForm(String name, String task, boolean answers) {}

    @GetMapping
    public ResponseEntity<?> list(@RequestAttribute("userId") String userId) {
        return ResponseEntity.ok(Map.of("keys", apiCalls.list(userId)));
    }

    /** Answers with the key, which is shown this once. */
    @PostMapping
    public ResponseEntity<?> create(@RequestAttribute("userId") String userId, @RequestBody KeyForm form) {
        try {
            return ResponseEntity.ok(made(apiCalls.create(userId, form.name(), form.task(), form.answers())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> change(@RequestAttribute("userId") String userId, @PathVariable long id,
                                    @RequestBody KeyForm form) {
        try {
            return apiCalls.change(userId, id, form.name(), form.task(), form.answers())
                    ? ResponseEntity.ok(Map.of("changed", true)) : gone();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** Another key in place of this one, which stops working at once. */
    @PostMapping("/{id}/renew")
    public ResponseEntity<?> renew(@RequestAttribute("userId") String userId, @PathVariable long id) {
        return apiCalls.renew(userId, id).<ResponseEntity<?>>map(key -> ResponseEntity.ok(made(key)))
                .orElse(gone());
    }

    private static ResponseEntity<?> gone() {
        return ResponseEntity.status(404).body(Map.of("error", "This key no longer exists."));
    }

    private Map<String, Object> made(String key) {
        return Map.of("id", apiCalls.find(key).orElseThrow().id(), "key", key);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@RequestAttribute("userId") String userId, @PathVariable long id) {
        return apiCalls.delete(userId, id) ? ResponseEntity.ok(Map.of("deleted", true)) : gone();
    }
}
