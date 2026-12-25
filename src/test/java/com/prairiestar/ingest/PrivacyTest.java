package com.prairiestar.ingest;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import com.prairiestar.ingest.api.ErrorHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;

@ExtendWith(OutputCaptureExtension.class)
class PrivacyTest extends DataTest {

    private static final String CALL = "{\"outcome\":\"reached\",\"occurred_at\":\"2026-12-20T10:00:00Z\"}";

    /** Values that identify someone in the supplied files. */
    private List<String> identifiers() {
        return jdbc.sql("SELECT member_id FROM raw_records UNION SELECT payload->>'last_name' FROM raw_records "
                + "UNION SELECT payload->>'phone' FROM raw_records WHERE length(payload->>'phone') > 6").query(String.class).list();
    }

    private static String basic(String token) {
        return "Basic " + Base64.getEncoder().encodeToString(("status:" + token).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void logsNeverHoldMemberDetails(CapturedOutput output) throws Exception {
        load(ADMIN, FILES);
        lookup(READER, "SYN-M-526931");
        lookup(OTHER, "SYN-M-526931").andExpect(status().isNotFound());
        fetch(READER, "/v1/members?cursor=SYN-M-526931").andExpect(status().isBadRequest());
        fetch(READER, "/v1/Saldana/SYN-M-526931").andExpect(status().isNotFound());
        send(ADMIN, "members", "{\"member_id\":\"SYN-M-526931\",\"last_name\":\"Saldana").andExpect(status().isBadRequest());
        send(ADMIN, "members", page("2026-12-15", "{\"member_id\":\"SYN-M-526931\",\"last_name\":\"Saldana\"}"))
                .andExpect(jsonPath("$.rejected").value(1));
        for (String body : List.of(CALL, CALL.replace("reached", "Saldana"), CALL.replace("2026-12-20T10:00:00Z", "Saldana"))) {
            mvc.perform(post("/v1/members/SYN-M-526931/outcomes").header("Authorization", "Bearer " + READER)
                    .header("Idempotency-Key", "SYN-M-526931").contentType(MediaType.APPLICATION_JSON).content(body));
        }
        new ErrorHandler().unexpected(new IllegalStateException("SYN-M-526931 Saldana"));

        String log = output.getAll();
        assertTrue(log.contains("\"route\":\"/v1/members/{id}\""));
        assertTrue(log.contains("unexpected error"));
        List<String> identifiers = identifiers();
        assertTrue(identifiers.size() > 200);
        for (String value : identifiers) {
            assertFalse(log.contains(value), "a member identifier reached the log");
        }
    }

    @Test
    void plansWithTheSameMemberIdsStaySeparate() throws Exception {
        load(ADMIN, FILES);
        List<String> before = golden("prairie-star");
        load(OTHER, FILES);
        send(OTHER, "members", page("2026-12-22", """
                {"member_id":"SYN-M-526931","first_name":"Francisco","last_name":"Saldana","sex":"M","birth_year":1967,
                 "phone":"(713) 555-0153","care_manager":"Other M.","open_gaps":["CBP"],"outreach_consent":"revoked"}"""))
                .andExpect(jsonPath("$.added").value(1));
        assertEquals(before, golden("prairie-star"));
        lookup(READER, "SYN-M-526931").andExpect(jsonPath("$.outreach_consent").value("granted"));
        lookup(OTHER, "SYN-M-526931").andExpect(jsonPath("$.outreach_consent").value("revoked"));

        // One plan's opaque ID means nothing to another, and a tenant in the request is ignored.
        String link = jdbc.sql("SELECT link_id::text FROM member_links WHERE tenant_id = 'prairie-star' AND member_id = 'SYN-M-526931'")
                .query(String.class).single();
        lookup(OTHER, link).andExpect(status().isNotFound());
        fetch(OTHER, "/v1/members/" + link + "?tenant_id=prairie-star").andExpect(status().isNotFound());
        mvc.perform(post("/v1/members/" + link + "/outcomes").header("Authorization", "Bearer " + OTHER)
                .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content(CALL)).andExpect(status().isNotFound());
    }

    @Test
    void statusPageShowsCountsAndNoMembers() throws Exception {
        load(ADMIN, FILES);
        String html = mvc.perform(get("/admin").header("Authorization", basic(ADMIN))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(containsString("People after merging</th><td>112")))
                .andExpect(content().string(containsString("People who can be called</th><td>104")))
                .andExpect(content().string(containsString("3 of 3 pages received")))
                .andReturn().getResponse().getContentAsString();
        // Staff names belong on the page, and one care manager shares a surname with a member.
        for (String manager : jdbc.sql("SELECT DISTINCT care_manager FROM golden_members").query(String.class).list()) {
            html = html.replace(manager, "");
        }
        for (String value : identifiers()) {
            assertFalse(html.contains(value), "a member identifier reached the status page");
        }
        fetch(OTHER, "/admin").andExpect(content().string(containsString("No member list has been loaded yet")));
    }

    @Test
    void statusPageNeedsAnAdminAndPasswordSignInWorksNowhereElse() throws Exception {
        mvc.perform(get("/admin")).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", containsString("Basic")));
        mvc.perform(get("/admin").header("Authorization", "Basic !!")).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin").header("Authorization", basic(READER))).andExpect(status().isForbidden());
        mvc.perform(get("/v1/members").header("Authorization", basic(ADMIN))).andExpect(status().isUnauthorized());
    }
}
