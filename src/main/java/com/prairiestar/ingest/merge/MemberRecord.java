package com.prairiestar.ingest.merge;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** One version of one source row. */
public record MemberRecord(
        String memberId, LocalDate snapshotDate, String contentHash,
        String firstName, String lastName, String sex, int birthYear,
        String preferredLanguage, String phone, String careManager, String riskLevel,
        List<String> openGaps, Instant lastContactAt, String lastContactOutcome,
        Consent consent, LocalDate deceasedDate) {
}
