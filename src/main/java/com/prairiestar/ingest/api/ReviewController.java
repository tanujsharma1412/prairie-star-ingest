package com.prairiestar.ingest.api;

import java.util.List;

import com.prairiestar.ingest.store.IngestService;
import com.prairiestar.ingest.store.MemberStore;
import com.prairiestar.ingest.web.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Things a person has to look at. */
@RestController
public class ReviewController {

    private final MemberStore store;
    private final IngestService ingest;

    public ReviewController(MemberStore store, IngestService ingest) {
        this.store = store;
        this.ingest = ingest;
    }

    /** Who the admin found the member to be. */
    public record Identity(String lastName, Integer birthYear) {
    }

    /** Puts a member held for an identity conflict back on the call list. */
    @PostMapping("/v1/members/{id}/identity-confirmation")
    public MemberStore.StoredMember confirm(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @PathVariable String id,
            @RequestBody Identity identity) {
        caller.requireAdmin();
        if (identity.lastName() == null || identity.birthYear() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "last_name and birth_year are required");
        }
        return ingest.confirmIdentity(caller.tenant(), id, identity.lastName(), identity.birthYear());
    }

    /** Pairs that may be the same person. Fixing the phone or name in the source system settles them on the next load. */
    @GetMapping("/v1/reviews")
    public List<MemberStore.PendingReview> reviews(@RequestAttribute(Caller.ATTRIBUTE) Caller caller,
            @RequestParam(defaultValue = "50") int limit) {
        WorklistController.checkLimit(limit);
        return store.reviews(caller.tenant(), limit);
    }

    /** Rows that could not be read, with the reason. */
    @GetMapping("/v1/rejected")
    public List<MemberStore.RejectedRow> rejected(@RequestAttribute(Caller.ATTRIBUTE) Caller caller,
            @RequestParam(defaultValue = "50") int limit) {
        caller.requireAdmin();
        WorklistController.checkLimit(limit);
        return store.rejected(caller.tenant(), limit);
    }
}
