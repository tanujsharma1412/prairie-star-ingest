package com.prairiestar.ingest;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "app.feeds=v1")
class FeedSwitchTest extends DataTest {

    @Test
    void switchedOffFeedIsRefusedAndTheOtherStillWorks() throws Exception {
        load(ADMIN, FILES);
        send(ADMIN, "members", Files.readString(Path.of("data/members_v2_delta.json"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("The v2 feed is switched off"));
    }
}
