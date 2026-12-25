package com.prairiestar.ingest.merge;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Turns stored rows into one record per person. The result depends only on which rows are stored,
 * not on the order they arrived in, so replays and late files cannot change it.
 */
public final class GoldenMerger {

    private static final Comparator<MemberRecord> NEWEST_CONTACT_FIRST =
            Comparator.comparing(MemberRecord::lastContactAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder())).reversed();

    /** Newest source row first, whichever feed it came from, then newest contact. ID and hash only make ties repeatable. */
    private static final Comparator<MemberRecord> NEWEST_FIRST = Comparator
            .comparing(MemberRecord::observedAt).reversed()
            .thenComparing(NEWEST_CONTACT_FIRST)
            .thenComparing(MemberRecord::memberId)
            .thenComparing(MemberRecord::contentHash);

    private GoldenMerger() {
    }

    /** Fields that decide who a member ID belongs to. matchKey is null when the ID must not be merged automatically. */
    public record Identity(String nearKey, String matchKey, String firstName) {
    }

    /** Two people who may be the same person. A human decides. */
    public record Review(String memberA, String memberB, String reason) {
    }

    public record Result(List<GoldenMember> members, List<Review> reviews) {
    }

    public static Identity identity(Collection<MemberRecord> versions) {
        List<MemberRecord> sorted = samePerson(versions);
        MemberRecord newest = sorted.getFirst();
        String first = Normalizer.firstName(newest.firstName());
        String near = nearKey(newest);
        String phone = Normalizer.phone(newestValidPhone(sorted));
        String sex = newest.sex();
        return new Identity(near, phone == null || sex == null ? null : String.join("|", near, first, sex, phone), first);
    }

    public static String nearKey(MemberRecord r) {
        return Normalizer.name(r.lastName()) + "|" + r.birthYear();
    }

    /**
     * The versions that describe the same person as the newest one, newest first. A changed last name or a corrected
     * birth year is normal. When both change, the ID may have been given to someone else, so their details are not mixed.
     */
    private static List<MemberRecord> samePerson(Collection<MemberRecord> versions) {
        List<MemberRecord> sorted = versions.stream().sorted(NEWEST_FIRST).toList();
        MemberRecord newest = sorted.getFirst();
        return sorted.stream().filter(r -> r.birthYear() == newest.birthYear()
                || Normalizer.name(r.lastName()).equals(Normalizer.name(newest.lastName()))).toList();
    }

    public static Result merge(Collection<MemberRecord> records, Collection<Claim> claims, Collection<Contact> contacts) {
        return merge(records, claims, contacts, Map.of());
    }

    /**
     * Merges every member ID that shares a last name and birth year. Neither merges nor reviews cross that boundary.
     * confirmed maps a member ID to the identity an admin has checked.
     */
    public static Result merge(Collection<MemberRecord> records, Collection<Claim> claims, Collection<Contact> contacts,
            Map<String, String> confirmed) {
        Map<String, List<MemberRecord>> byId =
                records.stream().collect(Collectors.groupingBy(MemberRecord::memberId, TreeMap::new, Collectors.toList()));
        Map<String, List<String>> clusters = new TreeMap<>();
        Map<String, String> similarity = new TreeMap<>();
        byId.forEach((id, versions) -> {
            Identity identity = identity(versions);
            String cluster = identity.matchKey() == null ? "unmatched|" + id : identity.matchKey();
            clusters.computeIfAbsent(cluster, k -> new ArrayList<>()).add(id);
            similarity.put(id, identity.nearKey() + "|" + identity.firstName());
        });

        List<List<String>> groups = clusters.values().stream()
                .sorted(Comparator.comparing((List<String> ids) -> ids.getFirst())).toList();
        List<GoldenMember> merged = groups.stream().map(ids -> combine(ids, byId, claims, contacts, confirmed)).toList();

        List<GoldenMember> members = new ArrayList<>();
        List<Review> reviews = new ArrayList<>();
        for (int i = 0; i < merged.size(); i++) {
            GoldenMember member = merged.get(i);
            List<GoldenMember> lookalikes = new ArrayList<>();
            for (int j = 0; j < merged.size(); j++) {
                String a = groups.get(i).getFirst();
                String b = groups.get(j).getFirst();
                if (i != j && similarity.get(a).equals(similarity.get(b))) {
                    lookalikes.add(merged.get(j));
                    if (i < j) {
                        reviews.add(new Review(a, b, "same name and birth year, but phone or sex does not match"));
                    }
                }
            }
            members.add(lookalikes.isEmpty() ? member : flagPossibleDuplicate(member, lookalikes));
        }
        return new Result(members, reviews);
    }

    private static GoldenMember combine(List<String> ids, Map<String, List<MemberRecord>> byId, Collection<Claim> claims,
            Collection<Contact> contacts, Map<String, String> confirmed) {
        List<MemberRecord> everyVersion = ids.stream().flatMap(id -> byId.get(id).stream()).sorted(NEWEST_FIRST).toList();
        List<MemberRecord> all = ids.stream().flatMap(id -> samePerson(byId.get(id)).stream()).sorted(NEWEST_FIRST).toList();
        List<MemberRecord> current = ids.stream().map(id -> samePerson(byId.get(id)).getFirst()).sorted(NEWEST_FIRST).toList();
        boolean identityConflict = current.stream().anyMatch(r -> samePerson(byId.get(r.memberId())).size()
                < byId.get(r.memberId()).size() && !nearKey(r).equals(confirmed.get(r.memberId())));
        MemberRecord newest = all.getFirst();
        MemberRecord exported = all.stream().min(NEWEST_CONTACT_FIRST.thenComparing(NEWEST_FIRST)).orElseThrow();
        // The last contact is whichever happened latest, whether we logged it or an export reported it.
        Contact lastContact = contacts.stream().filter(c -> ids.contains(c.memberId()))
                .max(Comparator.comparing(Contact::occurredAt).thenComparing(Contact::outcome))
                .filter(c -> exported.lastContactAt() == null || !c.occurredAt().isBefore(exported.lastContactAt()))
                .orElse(new Contact(exported.memberId(), exported.lastContactOutcome(), exported.lastContactAt()));
        String phone = newestValidPhone(all);
        List<Gap> gaps = gaps(ids, byId, claims);
        List<String> open = gaps.stream().filter(g -> g.status().equals(Gap.OPEN)).map(Gap::code).toList();
        // Neither feed says when consent changed, so a revocation seen in any version stands, even under another name.
        Consent consent = everyVersion.stream().map(MemberRecord::consent).anyMatch(Consent.REVOKED::equals)
                ? Consent.REVOKED
                : current.stream().map(MemberRecord::consent).max(Comparator.naturalOrder()).orElseThrow();
        LocalDate deceased = everyVersion.stream().map(MemberRecord::deceasedDate).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);

        List<String> flags = new ArrayList<>();
        if (phone == null) {
            flags.add("phone_unusable");
        }
        if ("wrong_number".equals(lastContact.outcome())) {
            flags.add("last_contact_wrong_number");
        }
        if (current.stream().map(MemberRecord::careManager).filter(Objects::nonNull).distinct().count() > 1) {
            flags.add("care_manager_conflict");
        }
        if (gaps.stream().anyMatch(Gap::needsQualityReview)) {
            flags.add("needs_quality_review");
        }
        if (identityConflict) {
            flags.add("identity_conflict");
        }
        List<String> exclusions = new ArrayList<>();
        // Discussing care with the wrong person is worse than a late call.
        if (identityConflict) {
            exclusions.add("identity_unconfirmed");
        }
        if (consent == Consent.REVOKED) {
            exclusions.add("consent_revoked");
        }
        if (deceased != null) {
            exclusions.add("deceased");
        }
        if (open.isEmpty()) {
            exclusions.add("no_open_gaps");
        }
        return new GoldenMember(ids, newest.firstName(), newest.lastName(), newest.sex(), newest.birthYear(),
                firstPresent(all, MemberRecord::preferredLanguage), phone, firstPresent(all, MemberRecord::careManager),
                current.stream().map(MemberRecord::riskLevel).filter(Objects::nonNull)
                        .max(Comparator.comparingInt(Prioritizer::riskRank)).orElse(null),
                gaps, open, lastContact.occurredAt(), lastContact.outcome(), consent, deceased,
                List.copyOf(flags), List.copyOf(exclusions),
                all.stream().map(MemberRecord::snapshotDate).max(Comparator.naturalOrder()).orElseThrow());
    }

    /** Union of each ID's newest gap list, then claims close what they match in the same measure year. */
    private static List<Gap> gaps(List<String> ids, Map<String, List<MemberRecord>> byId, Collection<Claim> claims) {
        Map<String, Integer> measureYears = new TreeMap<>();
        for (String id : ids) {
            MemberRecord latest = samePerson(byId.get(id)).getFirst();
            latest.openGaps().forEach(code -> measureYears.merge(code, latest.snapshotDate().getYear(), Math::max));
        }
        List<Gap> gaps = new ArrayList<>();
        measureYears.forEach((code, year) -> {
            LocalDate closed = claims.stream()
                    .filter(c -> c.closesGap() && ids.contains(c.memberId()) && c.code().equals(code)
                            && c.serviceDate().getYear() == year)
                    .map(Claim::serviceDate).max(Comparator.naturalOrder()).orElse(null);
            // A CBP claim shows a visit, not that blood pressure was controlled.
            gaps.add(closed == null ? new Gap(code, Gap.OPEN, null, false)
                    : new Gap(code, Gap.CLOSED_BY_CLAIM, closed, code.equals("CBP")));
        });
        return gaps;
    }

    /** Until a human decides, a block on either record blocks both. */
    private static GoldenMember flagPossibleDuplicate(GoldenMember m, List<GoldenMember> lookalikes) {
        List<String> flags = new ArrayList<>(m.flags());
        flags.add("possible_duplicate");
        List<String> exclusions = new ArrayList<>(m.exclusions());
        if (lookalikes.stream().anyMatch(o -> o.outreachConsent() == Consent.REVOKED || o.deceasedDate() != null)) {
            exclusions.add("possible_duplicate_blocked");
        }
        return new GoldenMember(m.memberIds(), m.firstName(), m.lastName(), m.sex(), m.birthYear(),
                m.preferredLanguage(), m.phone(), m.careManager(), m.riskLevel(), m.gaps(), m.openGaps(),
                m.lastContactAt(), m.lastContactOutcome(), m.outreachConsent(), m.deceasedDate(),
                List.copyOf(flags), List.copyOf(exclusions), m.snapshotDate());
    }

    private static String newestValidPhone(List<MemberRecord> newestFirst) {
        return newestFirst.stream().map(MemberRecord::phone).filter(p -> Normalizer.phone(p) != null)
                .findFirst().orElse(null);
    }

    private static String firstPresent(List<MemberRecord> newestFirst, Function<MemberRecord, String> field) {
        return newestFirst.stream().map(field).filter(Objects::nonNull).findFirst().orElse(null);
    }
}
