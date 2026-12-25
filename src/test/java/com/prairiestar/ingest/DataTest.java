package com.prairiestar.ingest;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** Starts each test with empty tables. Only ever points at the test database. */
abstract class DataTest extends ApiTest {

    static final List<String> FILES =
            List.of("members_page_1", "members_page_2", "members_page_3", "recent_claims");

    @BeforeEach
    void emptyTestDatabase() {
        jdbc.sql("TRUNCATE raw_records, claims, member_links, golden_members, outcomes, ingest_pages, "
                + "match_reviews, rejected_records, merge_audit, identity_confirmations").update();
    }

    ResultActions send(String token, String kind, String body) throws Exception {
        return mvc.perform(post("/v1/ingest/" + kind).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    void load(String token, List<String> files) throws Exception {
        for (String file : files) {
            send(token, file.startsWith("members") ? "members" : "claims", Files.readString(Path.of("data", file + ".json")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.rejected").value(0));
        }
    }

    ResultActions fetch(String token, String path, Object... values) throws Exception {
        return mvc.perform(get(path, values).header("Authorization", "Bearer " + token));
    }

    ResultActions lookup(String token, String id) throws Exception {
        return fetch(token, "/v1/members/{id}", id);
    }

    int count(String sql) {
        return jdbc.sql("SELECT count(*) FROM " + sql).query(Integer.class).single();
    }

    static String page(String snapshot, String... rows) {
        return "{\"snapshot_date\":\"" + snapshot + "\",\"page\":1,\"total_pages\":1,\"data\":[" + String.join(",", rows) + "]}";
    }

    /** Everything except the random IDs and write times. */
    List<String> golden(String tenant) {
        return jdbc.sql("SELECT (to_jsonb(g) - 'tenant_id' - 'golden_id' - 'updated_at')::text FROM golden_members g "
                + "WHERE tenant_id = :t ORDER BY member_ids").param("t", tenant).query(String.class).list();
    }
}
