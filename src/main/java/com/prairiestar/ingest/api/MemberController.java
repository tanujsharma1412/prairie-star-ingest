package com.prairiestar.ingest.api;

import java.util.List;
import java.util.UUID;

import com.prairiestar.ingest.store.MemberStore;
import com.prairiestar.ingest.store.MemberStore.StoredMember;
import com.prairiestar.ingest.web.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/members")
public class MemberController {

    private final MemberStore store;

    public MemberController(MemberStore store) {
        this.store = store;
    }

    /** nextCursor is null on the last page. */
    public record Page(List<StoredMember> members, UUID nextCursor) {
    }

    @GetMapping
    public Page search(@RequestAttribute(Caller.ATTRIBUTE) Caller caller,
            @RequestParam(name = "care_manager", required = false) String careManager,
            @RequestParam(required = false) String gap,
            @RequestParam(required = false) String language,
            @RequestParam(required = false) String flag,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(defaultValue = "50") int limit) {
        WorklistController.checkLimit(limit);
        List<StoredMember> found = store.search(caller.tenant(), careManager, gap, language, flag, cursor, limit + 1);
        boolean more = found.size() > limit;
        List<StoredMember> page = more ? found.subList(0, limit) : found;
        return new Page(page, more ? page.getLast().id() : null);
    }

    /** Takes the opaque ID or a source ID. Either finds the merged person. */
    @GetMapping("/{id}")
    public StoredMember get(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @PathVariable String id) {
        return find(caller, id);
    }

    /** Shows which IDs were joined or separated, and when. */
    @GetMapping("/{id}/merges")
    public List<MemberStore.MergeEvent> merges(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @PathVariable String id) {
        return store.mergeHistory(caller.tenant(), find(caller, id).member().memberIds());
    }

    private StoredMember find(Caller caller, String id) {
        return store.find(caller.tenant(), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Member not found"));
    }
}
