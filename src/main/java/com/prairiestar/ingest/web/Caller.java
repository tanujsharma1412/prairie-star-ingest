package com.prairiestar.ingest.web;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Who is calling. The tenant comes only from the token, never from a URL or body. */
public record Caller(String tenant, Role role) {

    public static final String ATTRIBUTE = "caller";

    public enum Role { ADMIN, READER }

    public void requireAdmin() {
        if (role != Role.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin token required");
        }
    }
}
