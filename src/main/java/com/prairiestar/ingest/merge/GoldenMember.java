package com.prairiestar.ingest.merge;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** One person after merging. An empty exclusions list means they may be called. */
public record GoldenMember(
        List<String> memberIds, String firstName, String lastName, String sex, int birthYear,
        String preferredLanguage, String phone, String careManager, String riskLevel,
        List<Gap> gaps, List<String> openGaps, Instant lastContactAt, String lastContactOutcome,
        Consent outreachConsent, LocalDate deceasedDate,
        List<String> flags, List<String> exclusions, LocalDate snapshotDate) {
}
