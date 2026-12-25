package com.prairiestar.ingest;

import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class IngestTest extends ApiTest {

    private static final List<String> FILES =
            List.of("members_page_1", "members_page_2", "members_page_3", "recent_claims");

    @BeforeEach
    void emptyTestDatabase() {
        jdbc.sql("TRUNCATE raw_records, claims, member_links, golden_members, outcomes, ingest_pages, "
                + "match_reviews, rejected_records, merge_audit").update();
    }

    private ResultActions send(String token, String kind, String body) throws Exception {
        return mvc.perform(post("/v1/ingest/" + kind).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void load(String token, List<String> files) throws Exception {
        for (String file : files) {
            send(token, file.startsWith("members") ? "members" : "claims", Files.readString(Path.of("data", file + ".json")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.rejected").value(0));
        }
    }

    private ResultActions lookup(String token, String id) throws Exception {
        return mvc.perform(get("/v1/members/" + id).header("Authorization", "Bearer " + token));
    }

    private int count(String sql) {
        return jdbc.sql("SELECT count(*) FROM " + sql).query(Integer.class).single();
    }

    /** Everything except the random IDs and write times. */
    private List<String> golden(String tenant) {
        return jdbc.sql("SELECT (to_jsonb(g) - 'tenant_id' - 'golden_id' - 'updated_at')::text FROM golden_members g "
                + "WHERE tenant_id = :t ORDER BY member_ids").param("t", tenant).query(String.class).list();
    }

    private static String page(String snapshot, String... rows) {
        return "{\"snapshot_date\":\"" + snapshot + "\",\"page\":1,\"total_pages\":1,\"data\":[" + String.join(",", rows) + "]}";
    }

    private static String row(String id, String first, String phone, String consent) {
        return """
                {"member_id":"%s","first_name":"%s","last_name":"Testcase","sex":"F","birth_year":1960,"phone":"%s",
                 "care_manager":"Ito M.","risk_level":"High","open_gaps":["EED"],"outreach_consent":"%s"}"""
                .formatted(id, first, phone, consent);
    }

    @Test
    void suppliedFilesGiveTheAgreedNumbers() throws Exception {
        load(ADMIN, FILES);
        assertEquals(115, count("raw_records"));
        assertEquals(112, count("golden_members"));
        assertEquals(4, count("golden_members, jsonb_array_elements(gaps) g WHERE g->>'status' = 'closed_by_claim'"));
        assertEquals(104, count("golden_members WHERE cardinality(exclusions) = 0"));
        assertEquals(5, count("golden_members WHERE cardinality(exclusions) = 0 AND NOT phone_usable"));
        assertEquals(0, count("match_reviews"));
    }

    @Test
    void replayAndReverseOrderChangeNothing() throws Exception {
        load(ADMIN, FILES);
        List<String> first = golden("prairie-star");
        load(ADMIN, FILES);
        assertEquals(first, golden("prairie-star"));
        assertEquals(115, count("raw_records"));
        assertEquals(8, count("claims"));
        load(OTHER, FILES.reversed());
        assertEquals(first, golden("other-plan"));
    }

    @Test
    void everyIdOfAMergedPersonFindsThem() throws Exception {
        load(ADMIN, FILES);
        for (String id : List.of("SYN-M-650229", "SYN-M-526931")) {
            String link = jdbc.sql("SELECT link_id::text FROM member_links WHERE member_id = :id").param("id", id)
                    .query(String.class).single();
            for (String key : List.of(id, link)) {
                lookup(READER, key).andExpect(status().isOk())
                        .andExpect(jsonPath("$.member_ids", contains("SYN-M-526931", "SYN-M-650229")))
                        .andExpect(jsonPath("$.gaps[0].status").value("closed_by_claim"))
                        .andExpect(jsonPath("$.outreach_consent").value("granted"))
                        .andExpect(jsonPath("$.exclusions", contains("no_open_gaps")));
            }
        }
    }

    @Test
    void correctedPhoneMergesLaterAndOldLinksStillWork() throws Exception {
        send(ADMIN, "members", page("2026-12-15", row("T-1", "Jon", "(713) 555-0149", "granted"), row("T-2", "Jonathan", "N/A", "revoked")));
        assertEquals(2, count("golden_members"));
        assertEquals(1, count("match_reviews"));
        String oldLink = jdbc.sql("SELECT link_id::text FROM member_links WHERE member_id = 'T-2'").query(String.class).single();
        send(ADMIN, "members", page("2026-12-22", row("T-2", "Jonathan", "713-555-0149", "granted")));
        assertEquals(1, count("golden_members"));
        assertEquals(0, count("match_reviews"));
        lookup(READER, oldLink).andExpect(jsonPath("$.member_ids", contains("T-1", "T-2")))
                .andExpect(jsonPath("$.exclusions", contains("consent_revoked")));
    }

    @Test
    void changedIdentityMovesTheRecordAndLeavesNoCopyBehind() throws Exception {
        send(ADMIN, "members", page("2026-12-15", row("T-1", "Jon", "(713) 555-0149", "granted"), row("T-2", "Jon", "(713) 555-0149", "granted")));
        assertEquals(1, count("golden_members"));
        send(ADMIN, "members", page("2026-12-22", row("T-1", "Jon", "(713) 555-0149", "granted").replace("Testcase", "Renamed")));
        assertEquals(2, count("golden_members"));
        lookup(READER, "T-1").andExpect(jsonPath("$.member_ids", contains("T-1")));
        lookup(READER, "T-2").andExpect(jsonPath("$.member_ids", contains("T-2")));
    }

    @Test
    void claimBeforeItsMemberStillCloses() throws Exception {
        send(ADMIN, "claims", """
                {"data":[{"member_id":"T-1","code":"EED","service_date":"2026-12-16","received_date":"2026-12-19","note":"closes_gap"}]}""")
                .andExpect(status().isOk());
        send(ADMIN, "members", page("2026-12-15", row("T-1", "Ana", "(713) 555-0149", "granted")));
        lookup(READER, "T-1").andExpect(jsonPath("$.gaps[0].status").value("closed_by_claim"));
    }

    @Test
    void badRowIsSetAsideAndTheRestLoads() throws Exception {
        String nul = row("T-3", "A\\u0000b", "(713) 555-0149", "granted");
        send(ADMIN, "members", page("2026-12-15", row("T-1", "Ana", "(713) 555-0149", "granted"), row("T-2", "Bea", "", "maybe"), nul, "7"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1)).andExpect(jsonPath("$.rejected").value(3));
        assertEquals(3, count("rejected_records"));
    }

    @Test
    void badFilesAndReadersAreRefused() throws Exception {
        send(ADMIN, "members", "{\"data\":[]}").andExpect(status().isBadRequest());
        send(ADMIN, "members", "not json").andExpect(status().isBadRequest());
        send(ADMIN, "claims", "{}").andExpect(status().isBadRequest());
        send(READER, "members", page("2026-12-15")).andExpect(status().isForbidden());
    }

    @Test
    void otherTenantCannotSeeTheMember() throws Exception {
        load(ADMIN, FILES);
        lookup(OTHER, "SYN-M-526931").andExpect(status().isNotFound());
        lookup(READER, "SYN-M-000000").andExpect(status().isNotFound());
    }
}
