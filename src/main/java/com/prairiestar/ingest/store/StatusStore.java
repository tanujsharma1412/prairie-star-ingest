package com.prairiestar.ingest.store;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Counts for the status page. Nothing here identifies a member. */
@Repository
public class StatusStore {

    private final JdbcClient jdbc;

    StatusStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The newest member list, or null snapshot when nothing has loaded. */
    public record Snapshot(LocalDate date, int pagesReceived, int pagesExpected) {
    }

    public Snapshot snapshot(String tenant) {
        return jdbc.sql("SELECT snapshot_date, count(*), max(total_pages) FROM ingest_pages WHERE tenant_id = :tenant "
                        + "GROUP BY snapshot_date ORDER BY snapshot_date DESC LIMIT 1").param("tenant", tenant)
                .query((rs, n) -> new Snapshot(rs.getObject(1, LocalDate.class), rs.getInt(2), rs.getInt(3)))
                .optional().orElse(new Snapshot(null, 0, 0));
    }

    /** When the source last changed a member we hold from the v2 feed, or empty before the first v2 file. */
    public String newestV2Record(String tenant) {
        return jdbc.sql("SELECT coalesce(max(payload ->> 'source_updated_at'), '') FROM raw_records WHERE tenant_id = :tenant")
                .param("tenant", tenant).query(String.class).single();
    }

    // shortcut: counts every row on each view, keep running totals once a plan has millions of members.
    public Map<String, Integer> totals(String tenant) {
        return counts("""
                SELECT 'Member rows received', count(*) FROM raw_records WHERE tenant_id = :tenant
                UNION ALL SELECT 'People after merging', count(*) FROM golden_members WHERE tenant_id = :tenant
                UNION ALL SELECT 'People who can be called', count(*) FROM golden_members
                    WHERE tenant_id = :tenant AND cardinality(exclusions) = 0
                UNION ALL SELECT 'Claims received', count(*) FROM claims WHERE tenant_id = :tenant
                UNION ALL SELECT 'Gaps closed by a claim', count(*) FROM golden_members, jsonb_array_elements(gaps) gap
                    WHERE tenant_id = :tenant AND gap ->> 'status' = 'closed_by_claim'
                UNION ALL SELECT 'Call results saved', count(*) FROM outcomes WHERE tenant_id = :tenant
                UNION ALL SELECT 'Possible duplicates to review', count(*) FROM match_reviews WHERE tenant_id = :tenant
                UNION ALL SELECT 'Rows set aside as invalid', count(*) FROM rejected_records WHERE tenant_id = :tenant
                """, tenant);
    }

    public Map<String, Integer> exclusions(String tenant) {
        return counts("SELECT reason, count(*) FROM golden_members, unnest(exclusions) reason "
                + "WHERE tenant_id = :tenant GROUP BY reason ORDER BY 2 DESC, 1", tenant);
    }

    public Map<String, Integer> flags(String tenant) {
        return counts("SELECT flag, count(*) FROM golden_members, unnest(flags) flag "
                + "WHERE tenant_id = :tenant GROUP BY flag ORDER BY 2 DESC, 1", tenant);
    }

    public Map<String, Integer> callsByManager(String tenant) {
        return counts("SELECT coalesce(care_manager, 'Nobody assigned'), count(*) FROM golden_members "
                + "WHERE tenant_id = :tenant AND cardinality(exclusions) = 0 GROUP BY 1 ORDER BY 2 DESC, 1", tenant);
    }

    private Map<String, Integer> counts(String sql, String tenant) {
        Map<String, Integer> result = new LinkedHashMap<>();
        jdbc.sql(sql).param("tenant", tenant).query(rs -> {
            result.put(rs.getString(1), rs.getInt(2));
        });
        return result;
    }
}
