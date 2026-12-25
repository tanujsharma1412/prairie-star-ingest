package com.prairiestar.ingest.api;

import com.prairiestar.ingest.store.IngestService;
import com.prairiestar.ingest.web.Caller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Takes the export files unchanged. Sending a file again is safe. */
@RestController
@RequestMapping("/v1/ingest")
public class IngestController {

    private final IngestService ingest;

    public IngestController(IngestService ingest) {
        this.ingest = ingest;
    }

    @PostMapping("/members")
    public IngestService.Summary members(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @RequestBody JsonNode body) {
        caller.requireAdmin();
        return ingest.members(caller.tenant(), body);
    }

    @PostMapping("/claims")
    public IngestService.Summary claims(@RequestAttribute(Caller.ATTRIBUTE) Caller caller, @RequestBody JsonNode body) {
        caller.requireAdmin();
        return ingest.claims(caller.tenant(), body);
    }
}
