package com.prairiestar.ingest.merge;

import java.time.LocalDate;

public record Claim(String memberId, String code, LocalDate serviceDate, String note) {

    public boolean closesGap() {
        return "closes_gap".equals(note);
    }
}
