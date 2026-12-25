package com.prairiestar.ingest.merge;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class Prioritizer {

    private Prioritizer() {
    }

    public static int riskRank(String riskLevel) {
        return switch (riskLevel == null ? "" : riskLevel.trim().toLowerCase(Locale.ROOT)) {
            case "very high" -> 4;
            case "high" -> 3;
            case "moderate" -> 2;
            case "low" -> 1;
            default -> 0;
        };
    }

    /** Why a member sits where they do, in the order the list is sorted. The sort itself is in MemberStore.worklist. */
    public static List<String> reasons(GoldenMember m) {
        List<String> reasons = new ArrayList<>();
        reasons.add(m.phone() == null ? "no usable phone, find a number first" : "usable phone");
        reasons.add("risk: " + (m.riskLevel() == null ? "not given" : m.riskLevel()));
        reasons.add("open gaps: " + m.openGaps().size());
        reasons.add(m.lastContactAt() == null ? "never contacted"
                : "last contact: " + m.lastContactAt().atOffset(ZoneOffset.UTC).toLocalDate());
        if (m.phone() != null && m.flags().contains("last_contact_wrong_number")) {
            reasons.add("last call was a wrong number, check the phone");
        }
        if (m.outreachConsent() == Consent.UNKNOWN) {
            reasons.add("consent not asked yet, ask on this call");
        }
        if (m.flags().contains("missing_from_export")) {
            reasons.add("not in the newest member list, check coverage first");
        }
        return reasons;
    }
}
