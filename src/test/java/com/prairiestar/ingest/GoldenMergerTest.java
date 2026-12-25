package com.prairiestar.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import com.prairiestar.ingest.merge.Claim;
import com.prairiestar.ingest.merge.Consent;
import com.prairiestar.ingest.merge.Gap;
import com.prairiestar.ingest.merge.GoldenMember;
import com.prairiestar.ingest.merge.GoldenMerger;
import com.prairiestar.ingest.merge.MemberRecord;
import com.prairiestar.ingest.merge.Normalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class GoldenMergerTest {

    private static final String PHONE = "(713) 555-0149";
    private static final LocalDate DEC = LocalDate.parse("2026-12-15");

    private static MemberRecord row(String id, String first, String sex, String phone, String contact, LocalDate snapshot,
            Consent consent, LocalDate deceased, String... gaps) {
        return new MemberRecord(id, snapshot, id + snapshot + contact, first, "Testcase", sex, 1960, "en", phone, "Ito M.",
                "High", List.of(gaps), contact == null ? null : Instant.parse(contact), contact == null ? null : "voicemail",
                consent, deceased, null);
    }

    private static MemberRecord row(String id, String first, String phone, String contact, String... gaps) {
        return row(id, first, "F", phone, contact, DEC, Consent.GRANTED, null, gaps);
    }

    private static GoldenMember only(List<MemberRecord> rows, Claim... claims) {
        List<GoldenMember> members = GoldenMerger.merge(rows, List.of(claims), List.of()).members();
        assertEquals(1, members.size());
        return members.getFirst();
    }

    @Test
    void newestContactWinsWhateverOrderRowsArriveIn() {
        MemberRecord older = row("M1", "Jon", PHONE, "2026-08-01T10:00:00Z", "EED");
        MemberRecord newer = row("M2", "Jonathan", PHONE, "2026-09-01T10:00:00Z", "CBP");
        GoldenMember golden = only(List.of(older, newer));
        assertEquals(golden, only(List.of(newer, older)));
        assertEquals("Jonathan", golden.firstName());
        assertEquals(List.of("M1", "M2"), golden.memberIds());
        assertEquals(List.of("CBP", "EED"), golden.openGaps());
    }

    @Test
    void oldContactInNewerSnapshotDoesNotReplaceNewerContactButGapsDoRefresh() {
        MemberRecord newerContact = row("M1", "Ana", "F", PHONE, "2026-12-10T10:00:00Z", DEC, Consent.GRANTED, null, "EED", "CBP");
        MemberRecord newerSnapshot = row("M1", "Ana", "F", PHONE, "2026-11-01T10:00:00Z", DEC.plusDays(7), Consent.GRANTED, null, "CBP");
        GoldenMember golden = only(List.of(newerSnapshot, newerContact));
        assertEquals(Instant.parse("2026-12-10T10:00:00Z"), golden.lastContactAt());
        assertEquals(List.of("CBP"), golden.openGaps());
    }

    @Test
    void differentPhoneOrSexGoesToReviewInsteadOfMerging() {
        var phone = GoldenMerger.merge(List.of(row("M1", "Jon", PHONE, null, "EED"),
                row("M2", "Jonathan", "(713) 555-0150", null, "EED")), List.of(), List.of());
        var sex = GoldenMerger.merge(List.of(row("M1", "Jon", PHONE, null, "EED"),
                row("M2", "Jon", "M", PHONE, null, DEC, Consent.GRANTED, null, "EED")), List.of(), List.of());
        for (var result : List.of(phone, sex)) {
            assertEquals(2, result.members().size());
            assertEquals(1, result.reviews().size());
            assertTrue(result.members().stream().allMatch(m -> m.flags().contains("possible_duplicate")));
        }
    }

    @Test
    void unusablePhoneNeverMerges() {
        var result = GoldenMerger.merge(List.of(row("M1", "Jon", "N/A", null, "EED"), row("M2", "Jon", "N/A", null, "EED")), List.of(), List.of());
        assertEquals(2, result.members().size());
        assertEquals(1, result.reviews().size());
    }

    @Test
    void householdSharingPhoneAndLastNameStaysSeparate() {
        var result = GoldenMerger.merge(List.of(row("M1", "Ana", PHONE, null, "EED"), row("M2", "Rosa", PHONE, null, "EED")), List.of(), List.of());
        assertEquals(2, result.members().size());
        assertTrue(result.reviews().isEmpty());
    }

    @Test
    void revokedConsentAndDeathSurviveLaterExports() {
        GoldenMember revoked = only(List.of(row("M1", "Ana", "F", PHONE, null, DEC, Consent.REVOKED, null, "EED"),
                row("M1", "Ana", "F", PHONE, "2026-12-18T10:00:00Z", DEC.plusDays(7), Consent.GRANTED, null, "EED")));
        assertEquals(List.of("consent_revoked"), revoked.exclusions());
        GoldenMember deceased = only(List.of(row("M1", "Ana", "F", PHONE, null, DEC, Consent.GRANTED, DEC, "EED"),
                row("M1", "Ana", "F", PHONE, null, DEC.plusDays(7), Consent.GRANTED, null, "EED")));
        assertEquals(List.of("deceased"), deceased.exclusions());
    }

    @Test
    void blockOnPossibleDuplicateBlocksBoth() {
        var members = GoldenMerger.merge(List.of(row("M1", "Jon", PHONE, null, "EED"),
                row("M2", "Jon", "F", "N/A", null, DEC, Consent.REVOKED, null, "EED")), List.of(), List.of()).members();
        assertEquals(List.of("possible_duplicate_blocked"), members.get(0).exclusions());
        assertEquals(List.of("consent_revoked"), members.get(1).exclusions());
    }

    @Test
    void unknownConsentMayBeCalled() {
        assertTrue(only(List.of(row("M1", "Ana", "F", PHONE, null, DEC, Consent.UNKNOWN, null, "EED"))).exclusions().isEmpty());
    }

    @Test
    void claimOnOneIdClosesGapForMergedPerson() {
        GoldenMember golden = only(List.of(row("M1", "Paco", PHONE, null, "EED"), row("M2", "Francisco", PHONE, null, "EED")),
                new Claim("M2", "EED", LocalDate.parse("2026-03-01"), "closes_gap"));
        assertEquals(Gap.CLOSED_BY_CLAIM, golden.gaps().getFirst().status());
        assertEquals(List.of("no_open_gaps"), golden.exclusions());
    }

    @Test
    void onlyMatchingClaimsInTheMeasureYearCloseGaps() {
        List<MemberRecord> rows = List.of(row("M1", "Ana", PHONE, null, "CBP", "EED"));
        assertEquals(2, only(rows, new Claim("M1", "EED", LocalDate.parse("2025-12-31"), "closes_gap"),
                new Claim("M1", "EED", DEC, "informational"), new Claim("M9", "EED", DEC, "closes_gap")).openGaps().size());
        GoldenMember cbp = only(rows, new Claim("M1", "CBP", DEC, "closes_gap"));
        assertEquals(List.of("EED"), cbp.openGaps());
        assertTrue(cbp.flags().contains("needs_quality_review"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "N/A", "000-000-0000", "5550100", "(713) 555-01"})
    void unusablePhones(String phone) {
        assertNull(Normalizer.phone(phone));
    }

    @Test
    void phoneFormatsAgree() {
        assertEquals("7135550149", Normalizer.phone("+1 713.555.0149"));
        assertEquals("7135550149", Normalizer.phone(PHONE));
    }
}
