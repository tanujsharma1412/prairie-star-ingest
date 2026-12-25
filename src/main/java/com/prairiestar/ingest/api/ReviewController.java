package com.prairiestar.ingest.api;

import java.util.List;

import com.prairiestar.ingest.store.MemberStore;
import com.prairiestar.ingest.web.Caller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Things a person has to look at. */
@RestController
public class ReviewController {

    private final MemberStore store;

    public ReviewController(MemberStore store) {
        this.store = store;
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
