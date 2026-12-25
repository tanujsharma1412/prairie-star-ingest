package com.prairiestar.ingest.store;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import com.prairiestar.ingest.merge.Claim;
import com.prairiestar.ingest.merge.Consent;
import com.prairiestar.ingest.merge.MemberRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Reads the v1 layout, and converts v2 records to it. Errors name the field only, because values can identify a member. */
final class ExportParser {

    private ExportParser() {
    }

    static final class InvalidRecord extends RuntimeException {
        InvalidRecord(String reason) {
            super(reason);
        }
    }

    /**
     * Converts a v2 record to the v1 layout, which every reader of stored rows understands, and keeps the original beside it.
     * Fields we do not know are kept and ignored.
     */
    static ObjectNode fromV2(JsonNode row, Instant now) {
        Instant updated = instant(row, "source_updated_at");
        if (updated == null) {
            throw new InvalidRecord("source_updated_at is missing");
        }
        // A future time would outrank every later correction.
        if (updated.isAfter(now.plus(Duration.ofDays(1)))) {
            throw new InvalidRecord("source_updated_at is in the future");
        }
        JsonNode consent = row.path("contact").path("preferences").path("outreach");
        // Consent moved in v2, so if it is not where we expect, do not guess.
        if (!consent.isString() || consent.stringValue().isBlank()) {
            throw new InvalidRecord("contact.preferences.outreach is missing");
        }
        ObjectNode v1 = JsonNodeFactory.instance.objectNode();
        v1.set("member_id", row.path("member_ref"));
        v1.set("first_name", row.path("name").path("given"));
        v1.set("last_name", row.path("name").path("family"));
        v1.set("sex", row.path("gender"));
        v1.set("birth_year", row.path("yob"));
        v1.set("preferred_language", row.path("lang"));
        v1.set("phone", row.path("contact").path("phone"));
        v1.set("care_manager", row.path("assigned_cm"));
        v1.set("risk_level", row.path("risk").path("tier_label"));
        v1.set("last_contact_at", row.path("last_touch").path("at"));
        v1.set("last_contact_outcome", row.path("last_touch").path("outcome"));
        v1.set("outreach_consent", consent);
        v1.set("deceased_date", row.path("vital").path("deceased_on"));
        v1.properties().stream().filter(e -> e.getValue().isMissingNode()).map(Map.Entry::getKey).toList().forEach(v1::remove);
        if (row.path("gaps").isArray()) {
            ArrayNode codes = v1.putArray("open_gaps");
            for (JsonNode gap : row.path("gaps")) {
                JsonNode measure = gap.path("measure");
                codes.add(measure.isMissingNode() ? JsonNodeFactory.instance.nullNode() : measure);
            }
        }
        v1.put("source_updated_at", updated.toString());
        v1.set("v2", row);
        return v1;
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
                codes, instant(row, "last_contact_at"),
                text(row, "last_contact_outcome"), consent(row), parsed(row, "deceased_date", LocalDate::parse),
                instant(row, "source_updated_at"));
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

    static Instant instant(JsonNode row, String field) {
        return parsed(row, field, v -> OffsetDateTime.parse(v).toInstant());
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
