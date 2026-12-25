package com.prairiestar.ingest;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;

class ReviewTest extends DataTest {

    private static final String PHONE = "(713) 555-0149";
    private static final String MISSING = "missing_from_export";

    private static String person(String id, String first, String last, String phone) {
        return """
                {"member_id":"%s","first_name":"%s","last_name":"%s","sex":"F","birth_year":1960,"phone":"%s",
                 "care_manager":"Ito M.","risk_level":"High","open_gaps":["EED"],"outreach_consent":"granted"}"""
                .formatted(id, first, last, phone);
    }

    private static String page(String snapshot, int page, int total, String... rows) {
        return page(snapshot, rows).replace("\"page\":1,\"total_pages\":1", "\"page\":" + page + ",\"total_pages\":" + total);
    }

    @Test
    void unclearPairIsListedKeepsItsDateAndClearsWhenFixed() throws Exception {
        String load = page("2026-12-15", person("T-1", "Jon", "Case", PHONE), person("T-2", "Jonathan", "Case", "N/A"));
        send(ADMIN, "members", load);
        String since = "SELECT created_at::text FROM match_reviews";
        String first = jdbc.sql(since).query(String.class).single();
        send(ADMIN, "members", load);
        assertEquals(first, jdbc.sql(since).query(String.class).single());
        fetch(READER, "/v1/reviews").andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].member_a").value("T-1")).andExpect(jsonPath("$[0].member_b").value("T-2"));
        fetch(OTHER, "/v1/reviews").andExpect(jsonPath("$", hasSize(0)));
        send(ADMIN, "members", page("2026-12-22", person("T-1", "Jon", "Case", PHONE), person("T-2", "Jonathan", "Case", PHONE)));
        fetch(READER, "/v1/reviews").andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void memberIsMissingOnlyWhenAWholeNewerListLacksThem() throws Exception {
        String first = page("2026-12-15", person("T-1", "Ana", "Case", PHONE), person("T-2", "Bea", "Other", PHONE));
        String second = page("2026-12-22", 1, 2, person("T-1", "Ana", "Case", PHONE));
        String third = page("2026-12-22", 2, 2);
        send(ADMIN, "members", first);
        send(ADMIN, "members", second);
        lookup(READER, "T-2").andExpect(jsonPath("$.flags", not(hasItem(MISSING))));
        send(ADMIN, "members", third);
        lookup(READER, "T-1").andExpect(jsonPath("$.flags", not(hasItem(MISSING))));
        lookup(READER, "T-2").andExpect(jsonPath("$.flags", contains(MISSING))).andExpect(jsonPath("$.open_gaps", contains("EED")));
        fetch(READER, "/v1/care-managers/{name}/worklist", "Ito M.")
                .andExpect(jsonPath("$.members[?(@.member_ids[0] == 'T-2')].reasons[*]",
                        hasItem("not in the newest member list, check coverage first")));

        for (String body : List.of(third, second, first)) {
            send(OTHER, "members", body).andExpect(status().isOk());
        }
        assertEquals(golden("prairie-star"), golden("other-plan"));

        send(ADMIN, "members", page("2026-12-29", person("T-1", "Ana", "Case", PHONE), person("T-2", "Bea", "Other", PHONE)));
        lookup(READER, "T-2").andExpect(jsonPath("$.flags", not(hasItem(MISSING))));
    }

    @Test
    void mergesAndSplitsAreRecordedOnce() throws Exception {
        String both = page("2026-12-15", person("T-1", "Jon", "Case", PHONE), person("T-2", "Jonathan", "Case", PHONE));
        send(ADMIN, "members", both);
        send(ADMIN, "members", both);
        fetch(READER, "/v1/members/T-2/merges").andExpect(jsonPath("$[*].action", contains("merged")))
                .andExpect(jsonPath("$[0].member_ids", contains("T-1", "T-2")));
        send(ADMIN, "members", page("2026-12-22", person("T-2", "Jonathan", "Renamed", PHONE)));
        fetch(READER, "/v1/members/T-2/merges").andExpect(jsonPath("$[*].action", contains("merged", "split")));
        fetch(READER, "/v1/members/T-1/merges").andExpect(jsonPath("$[*].action", contains("merged", "split")));
        fetch(OTHER, "/v1/members/T-1/merges").andExpect(status().isNotFound());
    }

    @Test
    void suppliedFilesRecordThreeMerges() throws Exception {
        load(ADMIN, FILES);
        load(ADMIN, FILES);
        assertEquals(3, count("merge_audit"));
    }

    @Test
    void rejectedRowsShowTheReasonToAdminsOnly() throws Exception {
        send(ADMIN, "members", page("2026-12-15", person("T-1", "Ana", "Case", PHONE).replace("1960", "\"soon\"")));
        fetch(ADMIN, "/v1/rejected").andExpect(jsonPath("$[0].reason").value("birth_year is missing or out of range"))
                .andExpect(jsonPath("$[0].payload.member_id").value("T-1"));
        fetch(READER, "/v1/rejected").andExpect(status().isForbidden());
        fetch(OTHER, "/v1/rejected").andExpect(jsonPath("$", hasSize(0)));
    }
}
