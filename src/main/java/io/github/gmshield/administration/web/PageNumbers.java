package io.github.gmshield.administration.web;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/** The limit and offset of a page of the administration routes; outside their form: {@code request.invalid}. */
final class PageNumbers {

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    private static final int MAX_OFFSET = 100_000;
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,6}");

    private PageNumbers() {
    }

    static int limit(String text) {
        return number(text, DEFAULT_LIMIT, 1, MAX_LIMIT);
    }

    static int offset(String text) {
        return number(text, 0, 0, MAX_OFFSET);
    }

    static ApiException invalid() {
        return new ApiException(ApiProblem.forStatus(HttpStatus.BAD_REQUEST.value()));
    }

    private static int number(String text, int absent, int min, int max) {
        if (text == null) {
            return absent;
        }
        if (!NUMBER.matcher(text).matches()) {
            throw invalid();
        }
        int value = Integer.parseInt(text);
        if (value < min || value > max) {
            throw invalid();
        }
        return value;
    }
}
