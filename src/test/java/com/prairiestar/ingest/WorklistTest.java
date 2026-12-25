package com.prairiestar.ingest;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;

class WorklistTest extends DataTest {

    private static final String WORKLIST = "/v1/care-managers/{name}/worklist";

    private static String member(String id, String phone, String risk, String gaps, String contact, String consent, String deceased) {
        return """
                {"member_id":"%s","first_name":"Ana","last_name":"Case%s","sex":"F","birth_year":1960,"phone":"%s",
                 "care_manager":"Ito M.","risk_level":"%s","open_gaps":[%s],"last_contact_at":%s,"outreach_consent":"%s",
                 "deceased_date":%s,"preferred_language":"es"}"""
                .formatted(id, (char) ('a' + id.charAt(0) - 'A'), phone, risk, gaps, contact, consent, deceased);
    }

    @Test
    void listIsOrderedAndLeavesOutPeopleWhoMustNotBeCalled() throws Exception {
        String ok = "(713) 555-0149";
        String one = "\"EED\"";
        String two = "\"EED\",\"CBP\"";
        String old = "\"2026-01-01T10:00:00Z\"";
        String recent = "\"2026-11-01T10:00:00Z\"";
        send(ADMIN, "members", page("2026-12-15",
                member("A", "N/A", "Very High", two, "null", "granted", "null"),
                member("B", ok, "High", one, recent, "granted", "null"),
                member("C", ok, "High", one, old, "granted", "null"),
                member("D", ok, "High", one, "null", "unknown", "null"),
                member("E", ok, "High", two, recent, "granted", "null"),
                member("F", ok, "Very High", one, recent, "granted", "null"),
                member("G", ok, "Very High", two, "null", "revoked", "null"),
                member("H", ok, "Very High", two, "null", "granted", "\"2026-10-01\""),
                member("I", ok, "Very High", "", "null", "granted", "null"))).andExpect(status().isOk());
        fetch(READER, WORKLIST, "Ito M.").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(6))
                .andExpect(jsonPath("$.members[*].member_ids[0]", contains("F", "E", "D", "C", "B", "A")))
                .andExpect(jsonPath("$.members[*].rank", contains(1, 2, 3, 4, 5, 6)))
                .andExpect(jsonPath("$.members[2].reasons", contains("usable phone", "risk: High", "open gaps: 1",
                        "never contacted", "consent not asked yet, ask on this call")))
                .andExpect(jsonPath("$.members[5].reasons", hasItem("no usable phone, find a number first")));
        fetch(READER, WORKLIST + "?offset=4&limit=1", "Ito M.").andExpect(jsonPath("$.total").value(6))
                .andExpect(jsonPath("$.members[*].member_ids[0]", contains("B")))
                .andExpect(jsonPath("$.members[0].rank").value(5));
        fetch(READER, WORKLIST + "?language=en", "Ito M.").andExpect(jsonPath("$.total").value(0));
        fetch(OTHER, WORKLIST, "Ito M.").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void suppliedFilesGive104CallsAcrossAllCareManagers() throws Exception {
        load(ADMIN, FILES);
        int total = 0;
        for (String manager : jdbc.sql("SELECT DISTINCT care_manager FROM golden_members").query(String.class).list()) {
            String body = fetch(READER, WORKLIST + "?limit=200", manager).andReturn().getResponse().getContentAsString();
            List<Object> members = JsonPath.read(body, "$.members");
            assertEquals((int) JsonPath.<Integer>read(body, "$.total"), members.size());
            total += members.size();
        }
        assertEquals(104, total);
    }

    @Test
    void filtersNarrowTheSearch() throws Exception {
        load(ADMIN, FILES);
        int expected = count("golden_members WHERE care_manager = 'Engström K.' AND 'EED' = ANY(open_gaps)");
        fetch(READER, "/v1/members?care_manager={m}&gap=EED&limit=200", "Engström K.").andExpect(status().isOk())
                .andExpect(jsonPath("$.members", hasSize(expected)))
                .andExpect(jsonPath("$.members[*].care_manager", everyItem(is("Engström K."))))
                .andExpect(jsonPath("$.members[*].open_gaps", everyItem(hasItem("EED"))));
        fetch(READER, "/v1/members?language=es&limit=200")
                .andExpect(jsonPath("$.members", hasSize(count("golden_members WHERE preferred_language = 'es'"))));
        fetch(OTHER, "/v1/members").andExpect(jsonPath("$.members", hasSize(0)));
    }

    @Test
    void pagesCoverEveryoneOnce() throws Exception {
        load(ADMIN, FILES);
        Set<String> seen = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            String body = fetch(READER, "/v1/members?limit=56" + (cursor == null ? "" : "&cursor=" + cursor))
                    .andReturn().getResponse().getContentAsString();
            seen.addAll(JsonPath.<List<String>>read(body, "$.members[*].id"));
            cursor = JsonPath.read(body, "$.next_cursor");
            pages++;
        } while (cursor != null);
        assertEquals(112, seen.size());
        assertEquals(2, pages);
    }

    @Test
    void badPagingIsRefused() throws Exception {
        for (String query : List.of("?limit=0", "?limit=201", "?limit=x", "?cursor=x")) {
            fetch(READER, "/v1/members" + query).andExpect(status().isBadRequest());
        }
        fetch(READER, WORKLIST + "?offset=-1", "Ito M.").andExpect(status().isBadRequest());
    }
}
