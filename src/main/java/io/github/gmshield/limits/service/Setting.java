package io.github.gmshield.limits.service;

import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import java.util.Arrays;
import java.util.Optional;

/**
 * A setting that an administrator can change (Story 9.9), with the smallest and largest value, in its whole unit: bytes
 * for sizes, seconds for windows (whole minutes), US dollar cents for the ceiling, a count otherwise.
 */
enum Setting {
    /** At most {@code materials.service.Uploads.MAX_LENGTH}, which this module cannot name. */
    FILE_SIZE("file_size", 1, 2L << 30),
    STORAGE("storage", 1, 1L << 40),
    PAGES("pages", 0, Setting.MOST),
    QUESTIONS("questions", 0, Setting.MOST),
    LIMIT_COUNT("limit_count", 1, Setting.MOST),
    LIMIT_WINDOW("limit_window"),
    UPLOAD_COUNT("upload_count", 1, Setting.MOST),
    UPLOAD_WINDOW("upload_window"),
    RATE_COUNT("rate_count", 1, Setting.MOST),
    RATE_WINDOW("rate_window"),
    SPENDING_CEILING("spending_ceiling", 1, Setting.MOST * 100);

    /** The most of a count, and the most dollars of the ceiling. */
    private static final long MOST = 1_000_000;
    static final long MINUTE = 60;

    private final String code;
    private final long least;
    private final long most;

    Setting(String code, long least, long most) {
        this.code = code;
        this.least = least;
        this.most = most;
    }

    /** A window. */
    Setting(String code) {
        this(code, AbuseSettings.MIN_WINDOW.toSeconds(), AbuseSettings.MAX_WINDOW.toSeconds());
    }

    String code() {
        return code;
    }

    /** Whether it may have no value. */
    boolean optional() {
        return this == SPENDING_CEILING;
    }

    boolean window() {
        return this == LIMIT_WINDOW || this == UPLOAD_WINDOW || this == RATE_WINDOW;
    }

    long least() {
        return least;
    }

    long most() {
        return most;
    }

    static Optional<Setting> of(String code) {
        return Arrays.stream(values()).filter(setting -> setting.code.equals(code)).findFirst();
    }

    static Setting count(Kind kind) {
        return switch (kind) {
            case LIMIT -> LIMIT_COUNT;
            case UPLOAD -> UPLOAD_COUNT;
            case RATE -> RATE_COUNT;
        };
    }

    static Setting window(Kind kind) {
        return switch (kind) {
            case LIMIT -> LIMIT_WINDOW;
            case UPLOAD -> UPLOAD_WINDOW;
            case RATE -> RATE_WINDOW;
        };
    }
}
