package com.prairiestar.ingest;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class V2FeedTest extends DataTest {

    private static final String CALLABLE = "golden_members WHERE cardinality(exclusions) = 0";

    private ResultActions loadV2(String token) throws Exception {
        return send(token, "members", Files.readString(Path.of("data/members_v2_delta.json"))).andExpect(status().isOk());
    }

    private static String v2(String id, String family, int yob, String updated, String extra) {
        return """
                {"schema_version":"2.0","generated_at":"2026-12-21T05:10:00Z","records":[
                {"member_ref":"%s","source_updated_at":"%s","name":{"given":"Ana","family":"%s"},"gender":"F","yob":%d,"lang":"en",
                 "contact":{"phone":"713-555-0149","preferences":{"outreach":"granted"}},"assigned_cm":"Ito M.",
                 "risk":{"tier_label":"High"},"gaps":[{"measure":"EED"}],"last_touch":{"at":null,"outcome":null},
                 "vital":{"deceased_on":null}%s}]}""".formatted(id, updated, family, yob, extra);
    }

    private static String v1(String snapshot, String contact) {
        return page(snapshot, """
                {"member_id":"T-1","first_name":"Ana","last_name":"Case","sex":"F","birth_year":1960,"phone":"(713) 555-0149",
                 "care_manager":"Brooks T.","risk_level":"Low","open_gaps":["CBP"],"last_contact_at":%s,
                 "last_contact_outcome":"voicemail","outreach_consent":"granted"}""".formatted(contact));
    }

    private ResultActions confirm(String token, String id, String lastName, int birthYear) throws Exception {
        return mvc.perform(post("/v1/members/{id}/identity-confirmation", id).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"last_name\":\"" + lastName + "\",\"birth_year\":" + birthYear + "}"));
    }

    @Test
    void suppliedFileGivesTheExpectedResultForEveryRecord() throws Exception {
        load(ADMIN, FILES);
        loadV2(ADMIN).andExpect(jsonPath("$.received").value(6)).andExpect(jsonPath("$.added").value(5))
                .andExpect(jsonPath("$.already_stored").value(1)).andExpect(jsonPath("$.rejected").value(0))
                .andExpect(jsonPath("$.people_changed").value(5));
        assertEquals(113, count("golden_members"));
        assertEquals(101, count(CALLABLE));
        // Consent moved in v2 and is now revoked.
        lookup(READER, "SYN-M-982819").andExpect(jsonPath("$.exclusions", hasItem("consent_revoked")));
        // Older than our list, so v1 details stay, unmixed.
        lookup(READER, "SYN-M-233704").andExpect(jsonPath("$.last_name").value("Bautista"))
                .andExpect(jsonPath("$.phone").value("(713) 555-0192")).andExpect(jsonPath("$.open_gaps", contains("CBP", "EED")))
                .andExpect(jsonPath("$.last_contact_outcome").value("voicemail"))
                .andExpect(jsonPath("$.exclusions", contains("identity_unconfirmed")));
        // Newer, so v2 details win, unmixed.
        lookup(READER, "SYN-M-354862").andExpect(jsonPath("$.last_name").value("Okafor"))
                .andExpect(jsonPath("$.care_manager").value("Farouk S.")).andExpect(jsonPath("$.open_gaps", contains("BCS-E")))
                .andExpect(jsonPath("$.exclusions", contains("identity_unconfirmed")));
        lookup(READER, "SYN-M-622914").andExpect(jsonPath("$.exclusions", hasItem("deceased")))
                .andExpect(jsonPath("$.last_contact_at").doesNotExist());
        lookup(READER, "SYN-M-900417").andExpect(jsonPath("$.exclusions", hasSize(0)))
                .andExpect(jsonPath("$.care_manager").value("Chandra P."));
        fetch(READER, "/v1/members?flag=identity_conflict").andExpect(jsonPath("$.members", hasSize(4)));
        assertEquals(0, count("golden_members WHERE 'missing_from_export' = ANY(flags)"));
    }

    @Test
    void feedsGiveTheSameResultInAnyOrderAndOnReplay() throws Exception {
        load(ADMIN, FILES);
        loadV2(ADMIN);
        List<String> expected = golden("prairie-star");
        loadV2(ADMIN).andExpect(jsonPath("$.added").value(0)).andExpect(jsonPath("$.people_changed").value(0));
        load(ADMIN, FILES);
        assertEquals(expected, golden("prairie-star"));
        loadV2(OTHER);
        load(OTHER, FILES.reversed());
        assertEquals(expected, golden("other-plan"));
    }

    @Test
    void sameMemberInBothFeedsBecomesOneRecord() throws Exception {
        send(ADMIN, "members", v1("2026-12-15", "\"2026-12-01T10:00:00Z\""));
        send(ADMIN, "members", v2("T-1", "Case", 1960, "2026-12-18T10:00:00Z", ",\"x_new\":{\"a\":1}"));
        lookup(READER, "T-1").andExpect(jsonPath("$.care_manager").value("Ito M.")).andExpect(jsonPath("$.open_gaps", contains("EED")))
                .andExpect(jsonPath("$.last_contact_at").value("2026-12-01T10:00:00Z"))
                .andExpect(jsonPath("$.flags", hasSize(0))).andExpect(jsonPath("$.exclusions", hasSize(0)));
        assertEquals(1, count("golden_members"));
        // A v1 list dated after the v2 change is the newer word.
        send(ADMIN, "members", v1("2026-12-20", "null"));
        lookup(READER, "T-1").andExpect(jsonPath("$.care_manager").value("Brooks T."));
    }

    @Test
    void renameOrCorrectedBirthYearAloneIsNotAConflict() throws Exception {
        send(ADMIN, "members", v1("2026-12-15", "null"));
        send(ADMIN, "members", v2("T-1", "Married", 1960, "2026-12-18T10:00:00Z", ""));
        lookup(READER, "T-1").andExpect(jsonPath("$.last_name").value("Married")).andExpect(jsonPath("$.exclusions", hasSize(0)));
    }

    @Test
    void adminConfirmationLiftsTheHoldUntilIdentityChangesAgain() throws Exception {
        load(ADMIN, FILES);
        loadV2(ADMIN);
        confirm(READER, "SYN-M-354862", "Okafor", 1956).andExpect(status().isForbidden());
        confirm(ADMIN, "SYN-M-354862", "Fairweather", 1950).andExpect(status().isConflict());
        confirm(OTHER, "SYN-M-354862", "Okafor", 1956).andExpect(status().isNotFound());
        confirm(ADMIN, "SYN-M-354862", "Okafor", 1956).andExpect(status().isOk()).andExpect(jsonPath("$.exclusions", hasSize(0)));
        loadV2(ADMIN);
        assertEquals(102, count(CALLABLE));
        // Confirming who they are never undoes a revocation.
        confirm(ADMIN, "SYN-M-982819", "Vasquez", 1951).andExpect(jsonPath("$.exclusions", contains("consent_revoked", "no_open_gaps")));
        send(ADMIN, "members", v2("SYN-M-354862", "Third", 1970, "2026-12-21T10:00:00Z", ""));
        lookup(READER, "SYN-M-354862").andExpect(jsonPath("$.exclusions", contains("identity_unconfirmed")));
    }

    @Test
    void rebuildReportsWhatChanged() throws Exception {
        load(ADMIN, FILES);
        loadV2(ADMIN);
        jdbc.sql("UPDATE golden_members SET care_manager = 'Wrong' WHERE 'SYN-M-900417' = ANY(member_ids)").update();
        for (int changed : List.of(1, 0)) {
            send(ADMIN, "rebuild", "").andExpect(status().isOk()).andExpect(jsonPath("$.people").value(113))
                    .andExpect(jsonPath("$.people_changed").value(changed)).andExpect(jsonPath("$.identity_conflicts").value(4));
        }
        send(READER, "rebuild", "").andExpect(status().isForbidden());
    }

    @Test
    void badV2InputIsRefusedOrSetAside() throws Exception {
        send(ADMIN, "members", "{\"schema_version\":\"3.0\",\"records\":[]}").andExpect(status().isBadRequest());
        send(ADMIN, "members", "{\"schema_version\":\"2.0\"}").andExpect(status().isBadRequest());
        String good = v2("T-1", "Case", 1960, "2026-12-18T10:00:00Z", "");
        for (String bad : List.of(good.replace("\"outreach\"", "\"moved\""), good.replace("\"2026-12-18T10:00:00Z\"", "null"),
                good.replace("2026-12-18", "2099-12-18"), good.replace("\"measure\"", "\"code\""), good.replace("member_ref", "id"),
                v2("T-1", "Case", 1960, "2026-12-18T10:00:00Z", ",\"x\":\"\\u0000\""))) {
            send(ADMIN, "members", bad).andExpect(status().isOk()).andExpect(jsonPath("$.rejected").value(1));
        }
        assertEquals(0, count("golden_members"));
        lookup(READER, "T-1").andExpect(status().isNotFound());
    }
}
