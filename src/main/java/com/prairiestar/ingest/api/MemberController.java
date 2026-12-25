package com.prairiestar.ingest.api;

import com.prairiestar.ingest.store.MemberStore;
import com.prairiestar.ingest.web.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/members")
public class MemberController {

    private final MemberStore store;

    public MemberController(MemberStore store) {
        this.store = store;
    }

    /** Takes the opaque ID or a source ID. Either finds the merged person. */
    @GetMapping("/{id}")
    public MemberStore.StoredMember get(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @PathVariable String id) {
        return store.find(caller.tenant(), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Member not found"));
    }
}
