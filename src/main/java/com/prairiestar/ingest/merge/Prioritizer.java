package com.prairiestar.ingest.merge;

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
}
