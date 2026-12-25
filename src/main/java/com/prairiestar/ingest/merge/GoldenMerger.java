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

    /** Newest contact first, then newest snapshot. ID and hash only make ties repeatable. */
    private static final Comparator<MemberRecord> NEWEST_FIRST = Comparator
            .comparing(MemberRecord::lastContactAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder())).reversed()
            .thenComparing(MemberRecord::snapshotDate, Comparator.reverseOrder())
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
        List<MemberRecord> sorted = versions.stream().sorted(NEWEST_FIRST).toList();
        MemberRecord newest = sorted.getFirst();
        String first = Normalizer.firstName(newest.firstName());
        String near = Normalizer.name(newest.lastName()) + "|" + newest.birthYear();
        String phone = Normalizer.phone(newestValidPhone(sorted));
        String sex = newest.sex();
        return new Identity(near, phone == null || sex == null ? null : String.join("|", near, first, sex, phone), first);
    }

    /** Merges every member ID that shares a last name and birth year. Neither merges nor reviews cross that boundary. */
    public static Result merge(Collection<MemberRecord> records, Collection<Claim> claims, Collection<Contact> contacts) {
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
        List<GoldenMember> merged = groups.stream().map(ids -> combine(ids, byId, claims, contacts)).toList();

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
            Collection<Contact> contacts) {
        List<MemberRecord> all = ids.stream().flatMap(id -> byId.get(id).stream()).sorted(NEWEST_FIRST).toList();
        List<MemberRecord> current = ids.stream().map(id -> byId.get(id).stream().min(NEWEST_FIRST).orElseThrow())
                .sorted(NEWEST_FIRST).toList();
        MemberRecord newest = all.getFirst();
        // The last contact is whichever happened latest, whether we logged it or an export reported it.
        Contact lastContact = contacts.stream().filter(c -> ids.contains(c.memberId()))
                .max(Comparator.comparing(Contact::occurredAt).thenComparing(Contact::outcome))
                .filter(c -> newest.lastContactAt() == null || !c.occurredAt().isBefore(newest.lastContactAt()))
                .orElse(new Contact(newest.memberId(), newest.lastContactOutcome(), newest.lastContactAt()));
        String phone = newestValidPhone(all);
        List<Gap> gaps = gaps(ids, byId, claims);
        List<String> open = gaps.stream().filter(g -> g.status().equals(Gap.OPEN)).map(Gap::code).toList();
        // Consent has no timestamp, so a revocation seen in any version stands.
        Consent consent = all.stream().map(MemberRecord::consent).anyMatch(Consent.REVOKED::equals)
                ? Consent.REVOKED
                : current.stream().map(MemberRecord::consent).max(Comparator.naturalOrder()).orElseThrow();
        LocalDate deceased = all.stream().map(MemberRecord::deceasedDate).filter(Objects::nonNull)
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
        List<String> exclusions = new ArrayList<>();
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
            MemberRecord latest = byId.get(id).stream()
                    .min(Comparator.comparing(MemberRecord::snapshotDate).reversed().thenComparing(NEWEST_FIRST)).orElseThrow();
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
