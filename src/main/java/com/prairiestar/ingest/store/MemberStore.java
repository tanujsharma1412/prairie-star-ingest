package com.prairiestar.ingest.store;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.prairiestar.ingest.merge.Claim;
import com.prairiestar.ingest.merge.Consent;
import com.prairiestar.ingest.merge.Contact;
import com.prairiestar.ingest.merge.Gap;
import com.prairiestar.ingest.merge.GoldenMember;
import com.prairiestar.ingest.merge.GoldenMerger.Identity;
import com.prairiestar.ingest.merge.GoldenMerger.Review;
import com.prairiestar.ingest.merge.MemberRecord;
import com.prairiestar.ingest.merge.Prioritizer;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** All SQL. Every statement is scoped by tenant. */
@Repository
public class MemberStore {

    static final String SOURCE = "orchard";
    private static final String CALLABLE =
            " WHERE tenant_id = :tenant AND care_manager = :manager AND cardinality(exclusions) = 0";
    private static final String LANGUAGE = " AND preferred_language = :language";

    private final JdbcClient jdbc;
    private final NamedParameterJdbcTemplate batch;
    private final JsonMapper json;

    MemberStore(JdbcClient jdbc, NamedParameterJdbcTemplate batch, JsonMapper json) {
        this.jdbc = jdbc;
        this.batch = batch;
        this.json = json;
    }

    public record StoredMember(UUID id, @JsonUnwrapped GoldenMember member) {
    }

    record RawRow(String memberId, LocalDate snapshot, String hash, String payload) {
    }

    record ClaimRow(Claim claim, LocalDate received, String hash) {
    }

    record Rejected(String kind, String hash, String reason, String payload) {
    }

    public record Outcome(UUID outcomeId, String memberId, String outcome, Instant occurredAt, Instant recordedAt) {
    }

    record StoredOutcome(String requestHash, Outcome outcome) {
    }

    public record PendingReview(String memberA, String memberB, String reason, Instant createdAt) {
    }

    /** payload is the row as received, so an operator can see what to fix. */
    public record RejectedRow(String kind, String reason, @JsonRawValue String payload, Instant receivedAt) {
    }

    public record MergeEvent(String action, List<String> memberIds, Instant at) {
    }

    record Link(String memberId, UUID linkId, UUID goldenId, String nearKey) {
    }

    public Optional<StoredMember> find(String tenant, String id) {
        UUID link = linkId(id);
        return jdbc.sql("SELECT g.* FROM member_links l JOIN golden_members g USING (tenant_id, golden_id) "
                        + "WHERE l.tenant_id = :tenant AND " + (link == null ? "l.member_id = :id" : "l.link_id = :id"))
                .param("tenant", tenant).param("id", link == null ? id : link)
                .query(this::golden).optional();
    }

    /** The source ID behind an opaque or source ID. */
    Optional<String> memberId(String tenant, String id) {
        UUID link = linkId(id);
        return jdbc.sql("SELECT member_id FROM member_links WHERE tenant_id = :tenant AND "
                        + (link == null ? "member_id = :id" : "link_id = :id"))
                .param("tenant", tenant).param("id", link == null ? id : link)
                .query(String.class).optional();
    }

    Optional<StoredOutcome> outcome(String tenant, String key) {
        return jdbc.sql("SELECT request_hash, outcome_id, member_id, outcome, occurred_at, created_at FROM outcomes "
                        + "WHERE tenant_id = :tenant AND idempotency_key = :key")
                .param("tenant", tenant).param("key", key)
                .query((rs, n) -> new StoredOutcome(rs.getString(1), new Outcome(rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), instant(rs, "occurred_at"), instant(rs, "created_at")))).optional();
    }

    void saveOutcome(String tenant, String key, String requestHash, Contact contact) {
        jdbc.sql("INSERT INTO outcomes (tenant_id, idempotency_key, request_hash, member_id, outcome, occurred_at) "
                        + "VALUES (:tenant, :key, :hash, :member, :outcome, :at)")
                .param("tenant", tenant).param("key", key).param("hash", requestHash).param("member", contact.memberId())
                .param("outcome", contact.outcome()).param("at", contact.occurredAt().atOffset(ZoneOffset.UTC)).update();
    }

    List<Contact> contacts(String tenant, Collection<String> memberIds) {
        return jdbc.sql("SELECT member_id, outcome, occurred_at FROM outcomes "
                        + "WHERE tenant_id = :tenant AND member_id = ANY(:ids)")
                .param("tenant", tenant).param("ids", array(memberIds))
                .query((rs, n) -> new Contact(rs.getString(1), rs.getString(2), instant(rs, "occurred_at"))).list();
    }

    /** Every filter is optional. Ordered by ID so that the last ID of a page is the cursor for the next. */
    public List<StoredMember> search(String tenant, String careManager, String gap, String language, String flag,
            UUID after, int limit) {
        // shortcut: only care_manager has an index, add one for gap or language if they are used alone on a large plan.
        return jdbc.sql("SELECT * FROM golden_members WHERE tenant_id = :tenant"
                        + (careManager == null ? "" : " AND care_manager = :manager")
                        + (gap == null ? "" : " AND :gap = ANY(open_gaps)")
                        + (language == null ? "" : " AND preferred_language = :language")
                        + (flag == null ? "" : " AND :flag = ANY(flags)")
                        + (after == null ? "" : " AND golden_id > :after")
                        + " ORDER BY golden_id LIMIT :limit")
                .param("tenant", tenant).param("manager", careManager).param("gap", gap).param("language", language)
                .param("flag", flag).param("after", after).param("limit", limit)
                .query(this::golden).list();
    }

    /** People who may be called, most urgent first. The golden_worklist index holds this exact order. */
    public List<StoredMember> worklist(String tenant, String careManager, String language, int offset, int limit) {
        return jdbc.sql("SELECT * FROM golden_members" + CALLABLE + (language == null ? "" : LANGUAGE)
                        + " ORDER BY phone_usable DESC, risk_rank DESC, cardinality(open_gaps) DESC, "
                        + "last_contact_at ASC NULLS FIRST, golden_id LIMIT :limit OFFSET :offset")
                .param("tenant", tenant).param("manager", careManager).param("language", language)
                .param("limit", limit).param("offset", offset)
                .query(this::golden).list();
    }

    public int worklistSize(String tenant, String careManager, String language) {
        return jdbc.sql("SELECT count(*) FROM golden_members" + CALLABLE + (language == null ? "" : LANGUAGE))
                .param("tenant", tenant).param("manager", careManager).param("language", language)
                .query(Integer.class).single();
    }

    /** One ingest at a time per tenant, held until the transaction ends. */
    void lock(String tenant) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:tenant, 0))").param("tenant", tenant)
                .query((rs, n) -> 1).single();
    }

    void savePage(String tenant, LocalDate snapshot, int page, int totalPages) {
        jdbc.sql("INSERT INTO ingest_pages (tenant_id, source, snapshot_date, page, total_pages) "
                        + "VALUES (:tenant, :source, :snapshot, :page, :total) ON CONFLICT DO NOTHING")
                .param("tenant", tenant).param("source", SOURCE).param("snapshot", snapshot)
                .param("page", page).param("total", totalPages).update();
    }

    int saveRaw(String tenant, List<RawRow> rows) {
        return run("INSERT INTO raw_records (tenant_id, source, member_id, content_hash, snapshot_date, payload) "
                        + "VALUES (:tenant, :source, :member, :hash, :snapshot, CAST(:payload AS jsonb)) ON CONFLICT DO NOTHING",
                rows.stream().map(r -> params(tenant).addValue("member", r.memberId()).addValue("hash", r.hash())
                        .addValue("snapshot", r.snapshot()).addValue("payload", r.payload())).toList());
    }

    int saveClaims(String tenant, List<ClaimRow> rows) {
        return run("INSERT INTO claims (tenant_id, source, content_hash, member_id, code, service_date, received_date, note) "
                        + "VALUES (:tenant, :source, :hash, :member, :code, :service, :received, :note) ON CONFLICT DO NOTHING",
                rows.stream().map(r -> params(tenant).addValue("hash", r.hash()).addValue("member", r.claim().memberId())
                        .addValue("code", r.claim().code()).addValue("service", r.claim().serviceDate())
                        .addValue("received", r.received()).addValue("note", r.claim().note())).toList());
    }

    void saveRejected(String tenant, List<Rejected> rows) {
        run("INSERT INTO rejected_records (tenant_id, source, kind, content_hash, reason, payload) "
                        + "VALUES (:tenant, :source, :kind, :hash, :reason, CAST(:payload AS jsonb)) ON CONFLICT DO NOTHING",
                rows.stream().map(r -> params(tenant).addValue("kind", r.kind()).addValue("hash", r.hash())
                        .addValue("reason", r.reason()).addValue("payload", r.payload())).toList());
    }

    List<RawRow> raw(String tenant, Collection<String> memberIds) {
        return jdbc.sql("SELECT member_id, snapshot_date, content_hash, payload FROM raw_records "
                        + "WHERE tenant_id = :tenant AND member_id = ANY(:ids)")
                .param("tenant", tenant).param("ids", array(memberIds))
                .query((rs, n) -> new RawRow(rs.getString(1), rs.getObject(2, LocalDate.class), rs.getString(3), rs.getString(4)))
                .list();
    }

    List<Claim> claims(String tenant, Collection<String> memberIds) {
        return jdbc.sql("SELECT member_id, code, service_date, note FROM claims "
                        + "WHERE tenant_id = :tenant AND member_id = ANY(:ids)")
                .param("tenant", tenant).param("ids", array(memberIds))
                .query((rs, n) -> new Claim(rs.getString(1), rs.getString(2), rs.getObject(3, LocalDate.class), rs.getString(4)))
                .list();
    }

    List<Link> links(String tenant, Collection<String> memberIds) {
        return linksWhere("member_id", tenant, memberIds);
    }

    List<Link> linksByNearKey(String tenant, Collection<String> nearKeys) {
        return linksWhere("near_key", tenant, nearKeys);
    }

    private List<Link> linksWhere(String column, String tenant, Collection<String> values) {
        return jdbc.sql("SELECT member_id, link_id, golden_id, near_key FROM member_links "
                        + "WHERE tenant_id = :tenant AND " + column + " = ANY(:values)")
                .param("tenant", tenant).param("values", array(values))
                .query((rs, n) -> new Link(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4)))
                .list();
    }

    /** A new member starts as its own golden record. Regrouping happens straight after, in the same transaction. */
    void saveIdentity(String tenant, String memberId, Identity identity) {
        jdbc.sql("INSERT INTO member_links (tenant_id, member_id, link_id, golden_id, match_key, near_key) "
                        + "VALUES (:tenant, :member, :link, :link, :match, :near) "
                        + "ON CONFLICT (tenant_id, member_id) DO UPDATE SET match_key = excluded.match_key, near_key = excluded.near_key")
                .param("tenant", tenant).param("member", memberId).param("link", UUID.randomUUID())
                .param("match", identity.matchKey()).param("near", identity.nearKey()).update();
    }

    void replaceGolden(String tenant, Collection<UUID> oldGoldenIds, List<StoredMember> members) {
        jdbc.sql("DELETE FROM golden_members WHERE tenant_id = :tenant AND golden_id = ANY(:ids)")
                .param("tenant", tenant).param("ids", oldGoldenIds.toArray(UUID[]::new)).update();
        run("INSERT INTO golden_members (tenant_id, golden_id, member_ids, first_name, last_name, sex, birth_year, "
                        + "preferred_language, phone, care_manager, risk_level, gaps, open_gaps, last_contact_at, last_contact_outcome, "
                        + "outreach_consent, deceased_date, flags, exclusions, phone_usable, risk_rank, snapshot_date) "
                        + "VALUES (:tenant, :id, :members, :first, :last, :sex, :year, :language, :phone, :manager, :risk, "
                        + "CAST(:gaps AS jsonb), :open, :contactAt, :contactOutcome, :consent, :deceased, :flags, :exclusions, "
                        + ":phoneUsable, :riskRank, :snapshot)",
                members.stream().map(s -> goldenParams(tenant, s)).toList());
        run("UPDATE member_links SET golden_id = :id WHERE tenant_id = :tenant AND member_id = ANY(:members)",
                members.stream().map(s -> params(tenant).addValue("id", s.id())
                        .addValue("members", array(s.member().memberIds()))).toList());
    }

    void replaceReviews(String tenant, Collection<String> memberIds, List<Review> reviews) {
        // Pairs that still need review keep their row, and so the date they were first seen.
        jdbc.sql("DELETE FROM match_reviews WHERE tenant_id = :tenant AND (member_a = ANY(:ids) OR member_b = ANY(:ids)) "
                        + "AND member_a || '|' || member_b <> ALL(:keep)")
                .param("tenant", tenant).param("ids", array(memberIds))
                .param("keep", array(reviews.stream().map(r -> r.memberA() + "|" + r.memberB()).toList())).update();
        run("INSERT INTO match_reviews (tenant_id, member_a, member_b, reason) VALUES (:tenant, :a, :b, :reason) "
                        + "ON CONFLICT DO NOTHING",
                reviews.stream().map(r -> params(tenant).addValue("a", r.memberA()).addValue("b", r.memberB())
                        .addValue("reason", r.reason())).toList());
    }

    void saveMergeEvent(String tenant, StoredMember member, String action) {
        jdbc.sql("INSERT INTO merge_audit (tenant_id, golden_id, member_ids, action) VALUES (:tenant, :id, :members, :action)")
                .param("tenant", tenant).param("id", member.id()).param("members", array(member.member().memberIds()))
                .param("action", action).update();
    }

    /** The newest member list with every page received, or null. A part-loaded list proves nobody missing. */
    LocalDate newestCompleteSnapshot(String tenant) {
        return jdbc.sql("SELECT max(snapshot_date) FROM (SELECT snapshot_date FROM ingest_pages WHERE tenant_id = :tenant "
                        + "GROUP BY source, snapshot_date HAVING count(*) = max(total_pages)) complete")
                .param("tenant", tenant).query((rs, n) -> Optional.ofNullable(rs.getObject(1, LocalDate.class))).single()
                .orElse(null);
    }

    /** Pass null IDs to check the whole plan. Gaps stay open: missing from a list does not mean the care was done. */
    void flagMissing(String tenant, LocalDate newestComplete, Collection<UUID> goldenIds) {
        jdbc.sql("UPDATE golden_members SET flags = CASE WHEN snapshot_date < :newest "
                        + "THEN array_append(flags, 'missing_from_export') ELSE array_remove(flags, 'missing_from_export') END "
                        + "WHERE tenant_id = :tenant AND (snapshot_date < :newest) <> ('missing_from_export' = ANY(flags))"
                        + (goldenIds == null ? "" : " AND golden_id = ANY(:ids)"))
                .param("tenant", tenant).param("newest", newestComplete)
                .param("ids", goldenIds == null ? null : goldenIds.toArray(UUID[]::new)).update();
    }

    List<StoredMember> byGoldenId(String tenant, Collection<UUID> ids) {
        return jdbc.sql("SELECT * FROM golden_members WHERE tenant_id = :tenant AND golden_id = ANY(:ids)")
                .param("tenant", tenant).param("ids", ids.toArray(UUID[]::new)).query(this::golden).list();
    }

    List<String> memberIds(String tenant) {
        return jdbc.sql("SELECT member_id FROM member_links WHERE tenant_id = :tenant").param("tenant", tenant)
                .query(String.class).list();
    }

    int people(String tenant) {
        return jdbc.sql("SELECT count(*) FROM golden_members WHERE tenant_id = :tenant").param("tenant", tenant)
                .query(Integer.class).single();
    }

    int flagged(String tenant, String flag) {
        return jdbc.sql("SELECT count(*) FROM golden_members WHERE tenant_id = :tenant AND :flag = ANY(flags)")
                .param("tenant", tenant).param("flag", flag).query(Integer.class).single();
    }

    void saveConfirmation(String tenant, String memberId, String nearKey) {
        jdbc.sql("INSERT INTO identity_confirmations (tenant_id, member_id, near_key) VALUES (:tenant, :member, :near) "
                        + "ON CONFLICT (tenant_id, member_id) DO UPDATE SET near_key = excluded.near_key, confirmed_at = now()")
                .param("tenant", tenant).param("member", memberId).param("near", nearKey).update();
    }

    /** Member ID to confirmed identity. */
    Map<String, String> confirmations(String tenant, Collection<String> memberIds) {
        return jdbc.sql("SELECT member_id, near_key FROM identity_confirmations "
                        + "WHERE tenant_id = :tenant AND member_id = ANY(:ids)")
                .param("tenant", tenant).param("ids", array(memberIds))
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getString(2))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Oldest first, so nothing waits forever. */
    public List<PendingReview> reviews(String tenant, int limit) {
        return jdbc.sql("SELECT member_a, member_b, reason, created_at FROM match_reviews WHERE tenant_id = :tenant "
                        + "ORDER BY created_at, member_a, member_b LIMIT :limit").param("tenant", tenant).param("limit", limit)
                .query((rs, n) -> new PendingReview(rs.getString(1), rs.getString(2), rs.getString(3), instant(rs, "created_at")))
                .list();
    }

    public List<RejectedRow> rejected(String tenant, int limit) {
        return jdbc.sql("SELECT kind, reason, payload, created_at FROM rejected_records WHERE tenant_id = :tenant "
                        + "ORDER BY created_at DESC, content_hash LIMIT :limit").param("tenant", tenant).param("limit", limit)
                .query((rs, n) -> new RejectedRow(rs.getString(1), rs.getString(2), rs.getString(3), instant(rs, "created_at")))
                .list();
    }

    /** Every merge and split that involved any of these IDs. */
    public List<MergeEvent> mergeHistory(String tenant, Collection<String> memberIds) {
        return jdbc.sql("SELECT action, member_ids, created_at FROM merge_audit "
                        + "WHERE tenant_id = :tenant AND member_ids && CAST(:ids AS text[]) ORDER BY audit_id")
                .param("tenant", tenant).param("ids", array(memberIds))
                .query((rs, n) -> new MergeEvent(rs.getString(1), list(rs.getArray(2)), instant(rs, "created_at"))).list();
    }

    private MapSqlParameterSource goldenParams(String tenant, StoredMember stored) {
        GoldenMember m = stored.member();
        return params(tenant).addValue("id", stored.id()).addValue("members", array(m.memberIds()))
                .addValue("first", m.firstName()).addValue("last", m.lastName()).addValue("sex", m.sex())
                .addValue("year", m.birthYear()).addValue("language", m.preferredLanguage()).addValue("phone", m.phone())
                .addValue("manager", m.careManager()).addValue("risk", m.riskLevel())
                .addValue("gaps", json.writeValueAsString(m.gaps())).addValue("open", array(m.openGaps()))
                .addValue("contactAt", m.lastContactAt() == null ? null : m.lastContactAt().atOffset(ZoneOffset.UTC))
                .addValue("contactOutcome", m.lastContactOutcome())
                .addValue("consent", m.outreachConsent().name().toLowerCase()).addValue("deceased", m.deceasedDate())
                .addValue("flags", array(m.flags())).addValue("exclusions", array(m.exclusions()))
                .addValue("phoneUsable", m.phone() != null).addValue("riskRank", Prioritizer.riskRank(m.riskLevel()))
                .addValue("snapshot", m.snapshotDate());
    }

    private StoredMember golden(ResultSet rs, int row) throws SQLException {
        return new StoredMember(rs.getObject("golden_id", UUID.class), new GoldenMember(
                list(rs.getArray("member_ids")), rs.getString("first_name"), rs.getString("last_name"), rs.getString("sex"),
                rs.getInt("birth_year"), rs.getString("preferred_language"), rs.getString("phone"),
                rs.getString("care_manager"), rs.getString("risk_level"),
                json.readValue(rs.getString("gaps"), new TypeReference<List<Gap>>() { }), list(rs.getArray("open_gaps")),
                instant(rs, "last_contact_at"), rs.getString("last_contact_outcome"),
                Consent.valueOf(rs.getString("outreach_consent").toUpperCase()), rs.getObject("deceased_date", LocalDate.class),
                list(rs.getArray("flags")), list(rs.getArray("exclusions")), rs.getObject("snapshot_date", LocalDate.class)));
    }

    private int run(String sql, List<? extends SqlParameterSource> rows) {
        int changed = 0;
        for (int count : rows.isEmpty() ? new int[0] : batch.batchUpdate(sql, rows.toArray(SqlParameterSource[]::new))) {
            changed += Math.max(count, 0);
        }
        return changed;
    }

    /** Null when the ID is a source ID. */
    private static UUID linkId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static MapSqlParameterSource params(String tenant) {
        return new MapSqlParameterSource("tenant", tenant).addValue("source", SOURCE);
    }

    private static String[] array(Collection<String> values) {
        return values.toArray(String[]::new);
    }

    private static List<String> list(Array value) throws SQLException {
        return List.of((String[]) value.getArray());
    }
}
