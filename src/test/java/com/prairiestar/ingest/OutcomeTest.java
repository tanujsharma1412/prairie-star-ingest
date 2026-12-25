package com.prairiestar.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class OutcomeTest extends DataTest {

    private static final String PACO = "SYN-M-650229";
    private static final String FRANCISCO = "SYN-M-526931";
    private static final String CALL = "{\"outcome\":\"reached\",\"occurred_at\":\"2026-12-20T10:00:00Z\"}";

    @BeforeEach
    void loadFiles() throws Exception {
        load(ADMIN, FILES);
    }

    private ResultActions log(String token, String id, String key, String body) throws Exception {
        var request = post("/v1/members/{id}/outcomes", id).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body);
        return mvc.perform(key == null ? request : request.header("Idempotency-Key", key));
    }

    @Test
    void retryReturnsTheOriginalAnswer() throws Exception {
        String first = log(READER, PACO, "k1", CALL).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "false")).andReturn().getResponse().getContentAsString();
        String second = log(READER, PACO, "k1", CALL).andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true")).andReturn().getResponse().getContentAsString();
        assertEquals(first, second);
        assertEquals(1, count("outcomes"));
    }

    @Test
    void simultaneousRequestsStoreOneRow() throws Exception {
        List<Callable<String>> calls = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            calls.add(() -> JsonPath.read(log(READER, PACO, "k1", CALL).andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString(), "$.outcome_id"));
        }
        Set<String> ids = new HashSet<>();
        try (var pool = Executors.newFixedThreadPool(16)) {
            for (var result : pool.invokeAll(calls)) {
                ids.add(result.get());
            }
        }
        assertEquals(1, ids.size());
        assertEquals(1, count("outcomes"));
    }

    @Test
    void sameKeyForADifferentRequestIsRefused() throws Exception {
        log(READER, PACO, "k1", CALL);
        log(READER, PACO, "k1", CALL.replace("reached", "voicemail")).andExpect(status().isConflict());
        log(READER, "SYN-M-669113", "k1", CALL).andExpect(status().isConflict());
        assertEquals(1, count("outcomes"));
    }

    @Test
    void callShowsOnTheMergedPersonAndSurvivesAReload() throws Exception {
        log(READER, PACO, "k1", CALL);
        load(ADMIN, FILES);
        lookup(READER, FRANCISCO).andExpect(jsonPath("$.last_contact_at").value("2026-12-20T10:00:00Z"))
                .andExpect(jsonPath("$.last_contact_outcome").value("reached"));
        assertEquals(112, count("golden_members"));
    }

    @Test
    void callsLoggedLateDoNotReplaceNewerOnes() throws Exception {
        log(READER, PACO, "k1", CALL);
        log(READER, PACO, "k2", CALL.replace("12-20", "12-18").replace("reached", "wrong_number")).andExpect(status().isCreated());
        lookup(READER, PACO).andExpect(jsonPath("$.last_contact_outcome").value("reached"));
        log(READER, "SYN-M-669113", "k3", CALL.replace("2026-12-20", "2026-01-01"));
        lookup(READER, "SYN-M-669113").andExpect(jsonPath("$.last_contact_outcome").value("wrong_number"));
        assertEquals(3, count("outcomes"));
    }

    @Test
    void opaqueIdAndSourceIdAreTheSameRequest() throws Exception {
        String link = jdbc.sql("SELECT link_id::text FROM member_links WHERE member_id = :id").param("id", PACO)
                .query(String.class).single();
        log(READER, link, "k1", CALL).andExpect(status().isCreated());
        log(READER, PACO, "k1", CALL).andExpect(status().isCreated()).andExpect(header().string("Idempotency-Replayed", "true"));
    }

    @Test
    void invalidRequestsAreRefused() throws Exception {
        log(READER, PACO, null, CALL).andExpect(status().isBadRequest());
        log(READER, PACO, " ", CALL).andExpect(status().isBadRequest());
        log(READER, PACO, "k", CALL.replace("reached", "maybe")).andExpect(status().isBadRequest());
        log(READER, PACO, "k", "{\"outcome\":\"reached\"}").andExpect(status().isBadRequest());
        log(READER, PACO, "k", CALL.replace("2026-12-20T10:00:00Z", Instant.now().plusSeconds(3600).toString()))
                .andExpect(status().isBadRequest());
        log(READER, "SYN-M-000000", "k", CALL).andExpect(status().isNotFound());
        assertEquals(0, count("outcomes"));
    }

    @Test
    void tenantsDoNotShareMembersOrKeys() throws Exception {
        log(OTHER, PACO, "k1", CALL).andExpect(status().isNotFound());
        load(OTHER, FILES);
        log(READER, PACO, "k1", CALL);
        log(OTHER, PACO, "k1", CALL.replace("reached", "voicemail")).andExpect(status().isCreated());
        lookup(READER, PACO).andExpect(jsonPath("$.last_contact_outcome").value("reached"));
    }
}
