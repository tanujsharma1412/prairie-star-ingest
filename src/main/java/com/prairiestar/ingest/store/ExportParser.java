package com.prairiestar.ingest.store;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import com.prairiestar.ingest.merge.Claim;
import com.prairiestar.ingest.merge.Consent;
import com.prairiestar.ingest.merge.MemberRecord;
import tools.jackson.databind.JsonNode;

/** Reads the v1 export. Errors name the field only, because values can identify a member. */
final class ExportParser {

    private ExportParser() {
    }

    static final class InvalidRecord extends RuntimeException {
        InvalidRecord(String reason) {
            super(reason);
        }
    }

    static MemberRecord member(JsonNode row, LocalDate snapshot, String hash) {
        JsonNode gaps = row.get("open_gaps");
        if (gaps == null || !gaps.isArray()) {
            throw new InvalidRecord("open_gaps must be a list");
        }
        List<String> codes = new ArrayList<>();
        for (JsonNode code : gaps) {
            if (!code.isString() || code.stringValue().isBlank()) {
                throw new InvalidRecord("open_gaps must hold codes");
            }
            codes.add(code.stringValue().trim());
        }
        JsonNode birthYear = row.get("birth_year");
        if (birthYear == null || !birthYear.isInt() || birthYear.intValue() < 1900 || birthYear.intValue() > snapshot.getYear()) {
            throw new InvalidRecord("birth_year is missing or out of range");
        }
        return new MemberRecord(required(row, "member_id"), snapshot, hash,
                required(row, "first_name"), required(row, "last_name"), text(row, "sex"), birthYear.intValue(),
                text(row, "preferred_language"), text(row, "phone"), text(row, "care_manager"), text(row, "risk_level"),
                codes, parsed(row, "last_contact_at", v -> OffsetDateTime.parse(v).toInstant()),
                text(row, "last_contact_outcome"), consent(row), parsed(row, "deceased_date", LocalDate::parse));
    }

    static Claim claim(JsonNode row) {
        LocalDate serviceDate = date(row, "service_date");
        date(row, "received_date");
        return new Claim(required(row, "member_id"), required(row, "code"), serviceDate, text(row, "note"));
    }

    static LocalDate date(JsonNode row, String field) {
        required(row, field);
        return parsed(row, field, LocalDate::parse);
    }

    static String text(JsonNode row, String field) {
        JsonNode value = row.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new InvalidRecord(field + " must be text");
        }
        String text = value.stringValue().trim();
        if (text.indexOf('\0') >= 0) { // Postgres cannot store it
            throw new InvalidRecord(field + " holds an invalid character");
        }
        return text.isEmpty() ? null : text;
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Consent consent(JsonNode row) {
        String value = text(row, "outreach_consent");
        try {
            return value == null ? Consent.UNKNOWN : Consent.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRecord("outreach_consent is not a known value");
        }
    }

    private static String required(JsonNode row, String field) {
        String value = text(row, field);
        if (value == null) {
            throw new InvalidRecord(field + " is missing");
        }
        return value;
    }

    private static <V> V parsed(JsonNode row, String field, Function<String, V> parse) {
        String value = text(row, field);
        try {
            return value == null ? null : parse.apply(value);
        } catch (DateTimeException e) {
            throw new InvalidRecord(field + " is not a valid date");
        }
    }
}
