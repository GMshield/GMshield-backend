package io.github.gmshield.limits.data;

/** A changed setting (V69): its value, null for none, and how many times it was changed. */
public record SettingRow(String name, Long value, long version) {
}
