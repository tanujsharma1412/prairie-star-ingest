package com.prairiestar.ingest;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.prairiestar.ingest.web.TokenRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HealthAndAuthTest extends ApiTest {

    @ParameterizedTest
    @ValueSource(strings = {"/", "/healthz", "/readyz"})
    void publicPathsNeedNoToken(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isOk());
    }

    @Test
    void otherPathsRejectMissingOrWrongToken() throws Exception {
        mvc.perform(get("/v1/anything")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/anything").header("Authorization", "Bearer wrong")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/anything").header("Authorization", "Bearer " + READER)).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "short:prairie-star:admin", "a-token-that-is-long-enough:prairie-star:owner"})
    void badTokenSettingStopsStartup(String setting) {
        assertThrows(IllegalStateException.class, () -> new TokenRegistry(setting));
    }
}
