package com.prairiestar.ingest.merge;

import java.time.LocalDate;

public record Gap(String code, String status, LocalDate claimServiceDate, boolean needsQualityReview) {

    public static final String OPEN = "open";
    public static final String CLOSED_BY_CLAIM = "closed_by_claim";
}
