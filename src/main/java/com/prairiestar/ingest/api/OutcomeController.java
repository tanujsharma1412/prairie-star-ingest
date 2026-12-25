package com.prairiestar.ingest.api;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Set;

import com.prairiestar.ingest.merge.Contact;
import com.prairiestar.ingest.store.IngestService;
import com.prairiestar.ingest.store.MemberStore;
import com.prairiestar.ingest.web.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class OutcomeController {

    /** The values the source system uses. */
    private static final Set<String> OUTCOMES = Set.of("reached", "voicemail", "no_answer", "wrong_number");
    private static final int MAX_KEY_LENGTH = 200;
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    private final IngestService ingest;

    public OutcomeController(IngestService ingest) {
        this.ingest = ingest;
    }

    public record Request(String outcome, OffsetDateTime occurredAt) {
    }

    /** Care managers log calls with a reader token. A retry gets the original answer with Idempotency-Replayed: true. */
    @PostMapping("/v1/members/{id}/outcomes")
    public ResponseEntity<MemberStore.Outcome> log(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @PathVariable String id,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, @RequestBody Request request) {
        require(key != null && !key.isBlank() && key.length() <= MAX_KEY_LENGTH,
                "Idempotency-Key header is required, up to " + MAX_KEY_LENGTH + " characters");
        require(request.outcome() != null && OUTCOMES.contains(request.outcome()),
                "outcome must be reached, voicemail, no_answer or wrong_number");
        require(request.occurredAt() != null, "occurred_at is required");
        // A future time would hide every later call.
        require(request.occurredAt().toInstant().isBefore(Instant.now().plus(CLOCK_SKEW)), "occurred_at is in the future");
        var saved = ingest.outcome(caller.tenant(), id, key,
                new Contact(id, request.outcome(), request.occurredAt().toInstant()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotency-Replayed", String.valueOf(saved.replayed())).body(saved.outcome());
    }

    private static void require(boolean ok, String reason) {
        if (!ok) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
        }
    }
}
