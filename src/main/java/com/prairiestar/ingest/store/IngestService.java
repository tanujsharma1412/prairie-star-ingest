package com.prairiestar.ingest.store;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import com.prairiestar.ingest.merge.Contact;
import com.prairiestar.ingest.merge.GoldenMerger;
import com.prairiestar.ingest.merge.MemberRecord;
import com.prairiestar.ingest.merge.Normalizer;
import com.prairiestar.ingest.store.ExportParser.InvalidRecord;
import com.prairiestar.ingest.store.MemberStore.ClaimRow;
import com.prairiestar.ingest.store.MemberStore.Link;
import com.prairiestar.ingest.store.MemberStore.RawRow;
import com.prairiestar.ingest.store.MemberStore.Rejected;
import com.prairiestar.ingest.store.MemberStore.StoredMember;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Stores the rows as received, then rebuilds the affected golden records from everything stored. */
@Service
public class IngestService {

    private final MemberStore store;
    private final JsonMapper json;
    private final JsonMapper canonical;
    private final Set<String> feeds;

    /** feeds is v1,v2 or either one. Switching a feed off refuses its new files and keeps everything already received. */
    IngestService(MemberStore store, JsonMapper json, @Value("${app.feeds}") Set<String> feeds) {
        if (feeds.isEmpty() || !Set.of("v1", "v2").containsAll(feeds)) {
            throw new IllegalStateException("FEEDS must be v1, v2 or v1,v2");
        }
        this.feeds = feeds;
        this.store = store;
        this.json = json;
        this.canonical = json.rebuild().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    }

    public record Summary(int received, int added, int alreadyStored, int rejected, int peopleChanged) {
    }

    /** What a full re-merge did, and what still needs a person. */
    public record RebuildReport(int people, int peopleChanged, int identityConflicts, int careManagerConflicts,
            int possibleDuplicates) {
    }

    /** Takes either feed. v2 files say so in schema_version; v1 files have none. */
    @Transactional
    public Summary members(String tenant, JsonNode body) {
        JsonNode version = body.get("schema_version");
        if (version == null) {
            requireFeed("v1");
            return v1(tenant, body);
        }
        if (!version.isString() || !version.stringValue().startsWith("2.")) {
            throw badRequest("schema_version is not supported");
        }
        requireFeed("v2");
        return v2(tenant, body);
    }

    private void requireFeed(String feed) {
        if (!feeds.contains(feed)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The " + feed + " feed is switched off");
        }
    }

    /** v2 files hold changes only, so they never show that anyone is missing. */
    private Summary v2(String tenant, JsonNode body) {
        List<RawRow> rows = new ArrayList<>();
        List<Rejected> rejected = new ArrayList<>();
        JsonNode records = list(body, "records");
        Instant now = Instant.now();
        each(records, "member", rejected, row -> {
            JsonNode converted = ExportParser.fromV2(row, now);
            LocalDate day = ExportParser.instant(converted, "source_updated_at").atOffset(ZoneOffset.UTC).toLocalDate();
            String hash = ExportParser.sha256("v2\n" + canonicalJson(row));
            rows.add(new RawRow(ExportParser.member(converted, day, hash).memberId(), day, hash, canonicalJson(converted)));
        });
        store.lock(tenant);
        store.saveRejected(tenant, rejected);
        int added = store.saveRaw(tenant, rows);
        int changed = rebuild(tenant, rows.stream().map(RawRow::memberId).collect(Collectors.toSet()));
        return new Summary(records.size(), added, rows.size() - added, rejected.size(), changed);
    }

    /** Re-merges everyone from the stored rows. shortcut: one transaction for the whole plan, batch it for millions. */
    @Transactional
    public RebuildReport rebuildAll(String tenant) {
        store.lock(tenant);
        int changed = rebuild(tenant, Set.copyOf(store.memberIds(tenant)));
        return new RebuildReport(store.people(tenant), changed, store.flagged(tenant, "identity_conflict"),
                store.flagged(tenant, "care_manager_conflict"), store.flagged(tenant, "possible_duplicate"));
    }

    /** Lifts the hold on a member whose ID changed identity. The caller repeats what they checked, so a stale view fails. */
    @Transactional
    public StoredMember confirmIdentity(String tenant, String id, String lastName, int birthYear) {
        store.lock(tenant);
        String member = store.memberId(tenant, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Member not found"));
        String current = store.links(tenant, Set.of(member)).getFirst().nearKey();
        if (!current.equals(Normalizer.name(lastName) + "|" + birthYear)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "last_name and birth_year do not match the current record");
        }
        store.saveConfirmation(tenant, member, current);
        rebuild(tenant, Set.of(member));
        return store.find(tenant, member).orElseThrow();
    }

    private Summary v1(String tenant, JsonNode body) {
        LocalDate snapshot;
        try {
            snapshot = ExportParser.date(body, "snapshot_date");
        } catch (InvalidRecord e) {
            throw badRequest(e.getMessage());
        }
        int page = body.path("page").asInt(0);
        int totalPages = body.path("total_pages").asInt(0);
        if (page < 1 || totalPages < page) {
            throw badRequest("page and total_pages must be positive, with page no greater than total_pages");
        }
        List<RawRow> rows = new ArrayList<>();
        List<Rejected> rejected = new ArrayList<>();
        JsonNode data = data(body);
        each(data, "member", rejected, row -> {
            String payload = canonicalJson(row);
            String hash = ExportParser.sha256(snapshot + "\n" + payload);
            rows.add(new RawRow(ExportParser.member(row, snapshot, hash).memberId(), snapshot, hash, payload));
        });
        store.lock(tenant);
        LocalDate completeBefore = store.newestCompleteSnapshot(tenant);
        store.savePage(tenant, snapshot, page, totalPages);
        store.saveRejected(tenant, rejected);
        int added = store.saveRaw(tenant, rows);
        int changed = rebuild(tenant, rows.stream().map(RawRow::memberId).collect(Collectors.toSet()));
        LocalDate complete = store.newestCompleteSnapshot(tenant);
        if (complete != null && !complete.equals(completeBefore)) {
            store.flagMissing(tenant, complete, null);
        }
        return new Summary(data.size(), added, rows.size() - added, rejected.size(), changed);
    }

    @Transactional
    public Summary claims(String tenant, JsonNode body) {
        List<ClaimRow> rows = new ArrayList<>();
        List<Rejected> rejected = new ArrayList<>();
        JsonNode data = data(body);
        each(data, "claim", rejected, row -> rows.add(new ClaimRow(ExportParser.claim(row),
                ExportParser.date(row, "received_date"), ExportParser.sha256(canonicalJson(row)))));
        store.lock(tenant);
        store.saveRejected(tenant, rejected);
        int added = store.saveClaims(tenant, rows);
        // A claim for a member we have not seen yet stays stored and applies when that member arrives.
        int changed = rebuild(tenant, rows.stream().map(r -> r.claim().memberId()).collect(Collectors.toSet()));
        return new Summary(data.size(), added, rows.size() - added, rejected.size(), changed);
    }

    public record SavedOutcome(MemberStore.Outcome outcome, boolean replayed) {
    }

    /**
     * The tenant lock makes a second request with the same key wait, so it finds the stored row instead of adding one.
     * shortcut: calls wait while a page of the same tenant loads, move to a per-key lock if imports get long.
     */
    @Transactional
    public SavedOutcome outcome(String tenant, String id, String key, Contact request) {
        String member = store.memberId(tenant, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Member not found"));
        // Postgres keeps microseconds.
        Contact contact = new Contact(member, request.outcome(), request.occurredAt().truncatedTo(ChronoUnit.MICROS));
        String hash = ExportParser.sha256(String.join("\n", member, contact.outcome(), contact.occurredAt().toString()));
        store.lock(tenant);
        var stored = store.outcome(tenant, key);
        if (stored.isPresent()) {
            if (!stored.get().requestHash().equals(hash)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency-Key was already used for a different request");
            }
            return new SavedOutcome(stored.get().outcome(), true);
        }
        store.saveOutcome(tenant, key, hash, contact);
        rebuild(tenant, Set.of(member));
        return new SavedOutcome(store.outcome(tenant, key).orElseThrow().outcome(), false);
    }

    /**
     * Rebuilds even when every row was already stored, so sending a file again also repairs golden records
     * after a rule change. Returns how many people ended up different.
     */
    private int rebuild(String tenant, Set<String> touched) {
        Set<String> nearKeys = store.links(tenant, touched).stream().map(Link::nearKey).collect(Collectors.toSet());
        byMember(store.raw(tenant, touched)).forEach((id, versions) -> {
            GoldenMerger.Identity identity = GoldenMerger.identity(versions);
            nearKeys.add(identity.nearKey());
            store.saveIdentity(tenant, id, identity);
        });
        Map<String, List<Link>> groups = store.linksByNearKey(tenant, nearKeys).stream()
                .collect(Collectors.groupingBy(Link::nearKey));
        Map<String, UUID> linkIds = new HashMap<>();
        Set<UUID> oldGolden = new LinkedHashSet<>();
        groups.values().stream().flatMap(Collection::stream).forEach(link -> {
            linkIds.put(link.memberId(), link.linkId());
            oldGolden.add(link.goldenId());
        });
        Map<String, List<MemberRecord>> records = byMember(store.raw(tenant, linkIds.keySet()));
        var claims = store.claims(tenant, linkIds.keySet()).stream().collect(Collectors.groupingBy(c -> c.memberId()));
        var contacts = store.contacts(tenant, linkIds.keySet()).stream().collect(Collectors.groupingBy(c -> c.memberId()));

        Map<String, String> confirmed = store.confirmations(tenant, linkIds.keySet());
        Set<StoredMember> before = Set.copyOf(store.byGoldenId(tenant, oldGolden));

        List<StoredMember> golden = new ArrayList<>();
        List<GoldenMerger.Review> reviews = new ArrayList<>();
        for (List<Link> group : groups.values()) {
            List<String> ids = group.stream().map(Link::memberId).toList();
            GoldenMerger.Result result = GoldenMerger.merge(
                    ids.stream().flatMap(id -> records.get(id).stream()).toList(),
                    ids.stream().flatMap(id -> claims.getOrDefault(id, List.of()).stream()).toList(),
                    ids.stream().flatMap(id -> contacts.getOrDefault(id, List.of()).stream()).toList(), confirmed);
            result.members().forEach(m -> golden.add(new StoredMember(linkIds.get(m.memberIds().getFirst()), m)));
            reviews.addAll(result.reviews());
        }
        store.replaceGolden(tenant, oldGolden, golden);
        recordChanges(tenant, groups.values(), golden);
        LocalDate complete = store.newestCompleteSnapshot(tenant);
        if (complete != null) {
            store.flagMissing(tenant, complete, golden.stream().map(StoredMember::id).toList());
        }
        store.replaceReviews(tenant, linkIds.keySet(), reviews);
        return (int) store.byGoldenId(tenant, golden.stream().map(StoredMember::id).toList()).stream()
                .filter(m -> !before.contains(m)).count();
    }

    /** Writes history only when the IDs that make up a person change, so a replay adds nothing. */
    private void recordChanges(String tenant, Collection<List<Link>> groups, List<StoredMember> golden) {
        Collection<Set<String>> before = groups.stream().flatMap(Collection::stream)
                .collect(Collectors.groupingBy(Link::goldenId, Collectors.mapping(Link::memberId, Collectors.toSet()))).values();
        for (StoredMember person : golden) {
            Set<String> ids = Set.copyOf(person.member().memberIds());
            if (!before.contains(ids)) {
                boolean split = before.stream().anyMatch(old -> old.containsAll(ids));
                store.saveMergeEvent(tenant, person, split ? "split" : "merged");
            }
        }
    }

    private Map<String, List<MemberRecord>> byMember(List<RawRow> rows) {
        return rows.stream().map(r -> ExportParser.member(json.readTree(r.payload()), r.snapshot(), r.hash()))
                .collect(Collectors.groupingBy(MemberRecord::memberId, TreeMap::new, Collectors.toList()));
    }

    /** One bad row is set aside with a reason; the rest of the file still loads. */
    private void each(JsonNode data, String kind, List<Rejected> rejected, Consumer<JsonNode> accept) {
        for (JsonNode row : data) {
            try {
                if (canonicalJson(row).contains("\\u0000")) {
                    throw new InvalidRecord("row holds an invalid character");
                }
                accept.accept(row);
            } catch (InvalidRecord e) {
                String payload = canonicalJson(row);
                // jsonb cannot hold a NUL escape, so keep the reason and hash without the payload.
                rejected.add(new Rejected(kind, ExportParser.sha256(payload), e.getMessage(),
                        payload.contains("\\u0000") ? "{}" : payload));
            }
        }
    }

    private String canonicalJson(JsonNode row) {
        return canonical.writeValueAsString(canonical.treeToValue(row, Object.class));
    }

    private static JsonNode data(JsonNode body) {
        return list(body, "data");
    }

    private static JsonNode list(JsonNode body, String field) {
        JsonNode list = body.get(field);
        if (list == null || !list.isArray()) {
            throw badRequest(field + " must be a list");
        }
        return list;
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
