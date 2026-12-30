package com.ownclaw.interfaces.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ownclaw.core.ApiCallService;
import com.ownclaw.core.ApiCallService.Call;
import com.ownclaw.core.ApiCallService.Key;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Where other systems call OwnClaw ({@link ApiCallService}), with an API key in place of a login: in
 * {@code X-API-Key}, as {@code Authorization: Bearer}, or, for a caller that can only be given an
 * address, as {@code ?api_key=} in it. JwtAuthFilter lets these paths through: each method here checks
 * the key first.
 */
@RestController
@RequestMapping("/api/call")
public class ApiCallController {

    private static final int LARGEST = (int) FileUploadController.MAX_FILE_SIZE;

    private final ApiCallService apiCalls;

    public ApiCallController(ApiCallService apiCalls) {
        this.apiCalls = apiCalls;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Answered(String id, String status, String answer) {
        Answered(Call call) {
            this(call.id(), call.status(), call.answer());
        }
    }

    /**
     * Takes any text -- JSON, XML, a form, plain text, or nothing -- and answers 202 with the call's id
     * once it is stored. The body is read as it came: Spring makes a form's from the parameters, and
     * the key in the address is one of them.
     */
    @PostMapping
    public ResponseEntity<?> call(HttpServletRequest request) throws IOException {
        Optional<Key> key = keyOf(request);
        if (key.isEmpty()) return refused();

        MediaType type;
        try {
            type = request.getContentType() == null ? MediaType.TEXT_PLAIN : MediaType.parseMediaType(request.getContentType());
        } catch (InvalidMediaTypeException e) {
            return error(415, "The Content-Type is not valid.");
        }
        // Read already, as an upload: what is left of it here is nothing.
        if ("multipart".equalsIgnoreCase(type.getType())) return error(415, "Send the text itself, not a multipart form.");
        byte[] body = request.getInputStream().readNBytes(LARGEST + 1);
        if (body.length > LARGEST) return error(413, "More than " + LARGEST + " bytes.");
        String text;
        try {
            Charset charset = type.getCharset() == null ? StandardCharsets.UTF_8 : type.getCharset();
            text = charset.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            if (MediaType.APPLICATION_FORM_URLENCODED.equalsTypeAndSubtype(type)) text = fields(text, charset);
        } catch (CharacterCodingException | IllegalCharsetNameException | UnsupportedCharsetException e) {
            return error(415, "The body is not text in its charset (UTF-8 when it names none).");
        }
        return json(202).body(new Answered(apiCalls.accept(key.get(), text, type.getType() + "/" + type.getSubtype())));
    }

    /** How a call goes: waiting, running, done or failed, and its answer where the key allows that. */
    @GetMapping("/{id}")
    public ResponseEntity<?> status(HttpServletRequest request, @PathVariable String id) {
        Optional<Key> key = keyOf(request);
        if (key.isEmpty()) return refused();
        return apiCalls.call(key.get(), id).<ResponseEntity<?>>map(call -> json(200).body(new Answered(call)))
                .orElseGet(() -> error(404, "No such call."));
    }

    /**
     * A form's fields as plain text, name=value, a line each: percent-encoded, an address or a password
     * in one is nothing the privacy filter knows.
     */
    private static String fields(String form, Charset charset) {
        // curl's -d calls whatever it sends a form: JSON or XML under that name stays as it is.
        if (form.isBlank() || "{[<".indexOf(form.strip().charAt(0)) >= 0) return form;
        return Arrays.stream(form.split("&")).map(field -> field.strip()
                        // A percent sign that encodes nothing, as in "100% full", is one.
                        .replaceAll("%(?![0-9A-Fa-f]{2})", "%25"))
                // A further line of a value is set in, or it would read as a field of the caller's.
                .map(field -> URLDecoder.decode(field, charset).replace("\n", "\n  "))
                .collect(Collectors.joining("\n"));
    }

    private Optional<Key> keyOf(HttpServletRequest request) {
        String given = request.getHeader("X-API-Key");
        String authorization = request.getHeader("Authorization");
        if (given == null && authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            given = authorization.substring(7);
        }
        if (given == null) {
            given = UriComponentsBuilder.newInstance().query(request.getQueryString()).build()
                    .getQueryParams().getFirst("api_key");
        }
        return apiCalls.find(given == null ? null : given.strip());
    }

    private static ResponseEntity<?> refused() {
        return error(401, "A valid API key is required. Send the key alone, it begins with ock_, as Authorization: Bearer, "
                + "as X-API-Key, or as ?api_key= in the address. One that was replaced or deleted no longer works.");
    }

    private static ResponseEntity<?> error(int status, String message) {
        return json(status).body(Map.of("error", message));
    }

    /** JSON whatever the caller's Accept says: a call that is stored would otherwise be answered 406. */
    private static ResponseEntity.BodyBuilder json(int status) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
    }
}
