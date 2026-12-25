package com.prairiestar.ingest.api;

import java.util.List;
import java.util.stream.IntStream;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.prairiestar.ingest.merge.Prioritizer;
import com.prairiestar.ingest.store.MemberStore;
import com.prairiestar.ingest.store.MemberStore.StoredMember;
import com.prairiestar.ingest.web.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class WorklistController {

    private static final int MAX_LIMIT = 200;

    private final MemberStore store;

    public WorklistController(MemberStore store) {
        this.store = store;
    }

    public record Entry(int rank, List<String> reasons, @JsonUnwrapped StoredMember member) {
    }

    public record Worklist(String careManager, int total, List<Entry> members) {
    }

    /** A care manager nobody is assigned to gets an empty list. */
    @GetMapping("/v1/care-managers/{name}/worklist")
    public Worklist worklist(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @PathVariable String name,
            @RequestParam(required = false) String language,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit) {
        checkLimit(limit);
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "offset must not be negative");
        }
        // shortcut: offset paging can skip or repeat a row if an import lands between pages, use a cursor if that matters.
        List<StoredMember> found = store.worklist(caller.tenant(), name, language, offset, limit);
        return new Worklist(name, store.worklistSize(caller.tenant(), name, language),
                IntStream.range(0, found.size()).mapToObj(i -> new Entry(offset + i + 1,
                        Prioritizer.reasons(found.get(i).member()), found.get(i))).toList());
    }

    static void checkLimit(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and " + MAX_LIMIT);
        }
    }
}
