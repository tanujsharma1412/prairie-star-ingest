package com.prairiestar.ingest.store;

import java.time.LocalDate;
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

import com.prairiestar.ingest.merge.GoldenMerger;
import com.prairiestar.ingest.merge.MemberRecord;
import com.prairiestar.ingest.store.ExportParser.InvalidRecord;
import com.prairiestar.ingest.store.MemberStore.ClaimRow;
import com.prairiestar.ingest.store.MemberStore.Link;
import com.prairiestar.ingest.store.MemberStore.RawRow;
import com.prairiestar.ingest.store.MemberStore.Rejected;
import com.prairiestar.ingest.store.MemberStore.StoredMember;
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

    IngestService(MemberStore store, JsonMapper json) {
        this.store = store;
        this.json = json;
        this.canonical = json.rebuild().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    }

    public record Summary(int received, int added, int alreadyStored, int rejected) {
    }

    @Transactional
    public Summary members(String tenant, JsonNode body) {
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
        store.savePage(tenant, snapshot, page, totalPages);
        store.saveRejected(tenant, rejected);
        int added = store.saveRaw(tenant, rows);
        rebuild(tenant, rows.stream().map(RawRow::memberId).collect(Collectors.toSet()));
        return new Summary(data.size(), added, rows.size() - added, rejected.size());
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
        rebuild(tenant, rows.stream().map(r -> r.claim().memberId()).collect(Collectors.toSet()));
        return new Summary(data.size(), added, rows.size() - added, rejected.size());
    }

    /**
     * Rebuilds even when every row was already stored, so sending a file again also repairs golden records
     * after a rule change.
     */
    private void rebuild(String tenant, Set<String> touched) {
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

        List<StoredMember> golden = new ArrayList<>();
        List<GoldenMerger.Review> reviews = new ArrayList<>();
        for (List<Link> group : groups.values()) {
            List<String> ids = group.stream().map(Link::memberId).toList();
            GoldenMerger.Result result = GoldenMerger.merge(
                    ids.stream().flatMap(id -> records.get(id).stream()).toList(),
                    ids.stream().flatMap(id -> claims.getOrDefault(id, List.of()).stream()).toList());
            result.members().forEach(m -> golden.add(new StoredMember(linkIds.get(m.memberIds().getFirst()), m)));
            reviews.addAll(result.reviews());
        }
        store.replaceGolden(tenant, oldGolden, golden);
        store.replaceReviews(tenant, linkIds.keySet(), reviews);
    }

    private Map<String, List<MemberRecord>> byMember(List<RawRow> rows) {
        return rows.stream().map(r -> ExportParser.member(json.readTree(r.payload()), r.snapshot(), r.hash()))
                .collect(Collectors.groupingBy(MemberRecord::memberId, TreeMap::new, Collectors.toList()));
    }

    /** One bad row is set aside with a reason; the rest of the file still loads. */
    private void each(JsonNode data, String kind, List<Rejected> rejected, Consumer<JsonNode> accept) {
        for (JsonNode row : data) {
            try {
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
        JsonNode data = body.get("data");
        if (data == null || !data.isArray()) {
            throw badRequest("data must be a list");
        }
        return data;
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
