package com.prairiestar.ingest.merge;

import java.time.Instant;

/** A call result logged through this service, as opposed to one that came in an export. */
public record Contact(String memberId, String outcome, Instant occurredAt) {
}
