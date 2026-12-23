package com.prairiestar.ingest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** Runs the whole app against a real Postgres. The tokens are test-only values. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://${DB_HOST:localhost}:${DB_PORT:5432}/${TEST_DB_NAME:prairie_test}?logServerErrorDetail=false",
        "app.api-tokens=" + ApiTest.ADMIN + ":prairie-star:admin," + ApiTest.READER + ":prairie-star:reader,"
                + ApiTest.OTHER + ":other-plan:admin"
})
@AutoConfigureMockMvc
abstract class ApiTest {

    static final String ADMIN = "test-admin-token-prairie-star";
    static final String READER = "test-reader-token-prairie-star";
    static final String OTHER = "test-admin-token-other-plan";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;
}
