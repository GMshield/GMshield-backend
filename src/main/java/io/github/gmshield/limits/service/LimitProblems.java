package io.github.gmshield.limits.service;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The refusals of the limits (Story 9.3). Params: {@code limit} (its name), {@code value}, {@code used} and, for pages and
 * questions, {@code resetsAt}; bytes for a file (its own size) and for storage, whole percent for the server's disk.
 * From Story 9.4 {@link #requestRate}, with {@code limit} and {@code retryAfterSeconds} only: it never says which count was
 * passed.
 */
final class LimitProblems {

    static final String CATEGORY = "limit";
    static final String FILE_SIZE = "file_size";
    static final String STORAGE = "storage";
    static final String PAGES = "pages";
    static final String QUESTIONS = "questions";
    static final String SERVER_STORAGE = "server_storage";
    static final String REQUEST_RATE = "request_rate";

    private LimitProblems() {
    }

    static ApiException fileSize(long value, long length) {
        return refused(413, FILE_SIZE, "File over the limit", params(FILE_SIZE, value, length, null));
    }

    static ApiException storage(long value, long used) {
        return refused(403, STORAGE, "Storage limit reached", params(STORAGE, value, used, null));
    }

    static ApiException pages(long value, long used, Instant resetsAt) {
        return refused(403, PAGES, "Page limit reached", params(PAGES, value, used, resetsAt));
    }

    static ApiException questions(long value, long used, Instant resetsAt, long retryAfterSeconds) {
        Map<String, Object> params = params(QUESTIONS, value, used, resetsAt);
        params.put("retryAfterSeconds", retryAfterSeconds);
        return refused(429, QUESTIONS, "Question limit reached", params);
    }

    static ApiException serverStorage(long value, long used) {
        return refused(403, SERVER_STORAGE, "Server storage full", params(SERVER_STORAGE, value, used, null));
    }

    static ApiException requestRate(long retryAfterSeconds) {
        return refused(429, REQUEST_RATE, "Too many requests",
                Map.of("limit", REQUEST_RATE, "retryAfterSeconds", retryAfterSeconds));
    }

    /** The account is missing or its seal fails: no tier may be assumed, so nothing is allowed. */
    static ApiException accountUnreadable() {
        return refused(403, "account_unreadable", "Account unreadable", Map.of());
    }

    private static Map<String, Object> params(String limit, long value, long used, Instant resetsAt) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("limit", limit);
        params.put("value", value);
        params.put("used", used);
        if (resetsAt != null) {
            params.put("resetsAt", resetsAt.toString());
        }
        return params;
    }

    private static ApiException refused(int status, String reason, String title, Map<String, Object> params) {
        return new ApiException(ApiProblem.of(status, CATEGORY, reason, title).withParams(params));
    }
}
