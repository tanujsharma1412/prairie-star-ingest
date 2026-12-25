package com.prairiestar.ingest.merge;

import java.text.Normalizer.Form;
import java.util.Locale;
import java.util.Map;

/** Puts names and phones into one form so that records can be compared. */
public final class Normalizer {

    // shortcut: short hand-written list, replace with a reviewed nickname set when duplicates slip through.
    // A missing nickname leaves a duplicate, which is safer than a false merge.
    private static final Map<String, String> NICKNAMES = Map.ofEntries(
            Map.entry("jon", "jonathan"), Map.entry("cliff", "clifford"), Map.entry("paco", "francisco"),
            Map.entry("bob", "robert"), Map.entry("rob", "robert"), Map.entry("bill", "william"),
            Map.entry("will", "william"), Map.entry("liz", "elizabeth"), Map.entry("beth", "elizabeth"),
            Map.entry("peggy", "margaret"), Map.entry("maggie", "margaret"), Map.entry("dick", "richard"),
            Map.entry("rick", "richard"), Map.entry("jim", "james"), Map.entry("mike", "michael"),
            Map.entry("tom", "thomas"), Map.entry("kathy", "katherine"), Map.entry("pepe", "jose"),
            Map.entry("lola", "dolores"), Map.entry("nacho", "ignacio"));

    private Normalizer() {
    }

    public static String name(String value) {
        return java.text.Normalizer.normalize(value, Form.NFD).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}]", "");
    }

    public static String firstName(String value) {
        String name = name(value);
        return NICKNAMES.getOrDefault(name, name);
    }

    /** Ten digits, or null when the number cannot be dialled. */
    public static String phone(String value) {
        if (value == null) {
            return null;
        }
        String digits = value.replaceAll("\\D", "");
        if (digits.length() == 11 && digits.startsWith("1")) {
            digits = digits.substring(1);
        }
        return digits.matches("[2-9]\\d{2}[2-9]\\d{6}") ? digits : null;
    }
}
