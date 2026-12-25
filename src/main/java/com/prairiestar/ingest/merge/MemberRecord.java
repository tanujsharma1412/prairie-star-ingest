package com.prairiestar.ingest.merge;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

/** One version of one source row. */
public record MemberRecord(
        String memberId, LocalDate snapshotDate, String contentHash,
        String firstName, String lastName, String sex, int birthYear,
        String preferredLanguage, String phone, String careManager, String riskLevel,
        List<String> openGaps, Instant lastContactAt, String lastContactOutcome,
        Consent consent, LocalDate deceasedDate, Instant sourceUpdatedAt) {

    /** When the source last vouched for this row. v1 rows carry only the date of their list. */
    public Instant observedAt() {
        return sourceUpdatedAt != null ? sourceUpdatedAt : snapshotDate.atStartOfDay(ZoneOffset.UTC).toInstant();
    }
}
