package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.ApiException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * The password rules (Story 8.1): 12 to 128 code points once in NFC; at least one uppercase letter (Unicode
 * {@code Uppercase}), one decimal digit ({@code Nd}) and one special character (a code point that is neither a letter
 * nor a decimal digit, spaces included); and not on the list of passwords known from breaches
 * ({@link BreachedPasswords}). The rules apply where a password is set; signing in compares only. The password is
 * taken in NFC, so the same text typed on another device hashes the same; it is never logged or put in a problem.
 */
@Component
public class PasswordRules {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 128;
    /** The kinds a password may lack, in the order {@code params.missing} lists them. */
    public static final String UPPERCASE = "uppercase";
    public static final String DIGIT = "digit";
    public static final String SPECIAL = "special";

    private final BreachedPasswords breached;

    PasswordRules(BreachedPasswords breached) {
        this.breached = breached;
    }

    /**
     * The password as it is hashed (NFC), or, checked in this order, {@code request.password_too_short},
     * {@code request.password_too_long}, {@code request.password_too_simple} (with {@code params.missing}, every kind
     * lacking) or {@code request.password_breached}.
     */
    public String checked(String password) {
        String normalized = normalized(password == null ? "" : password);
        int length = normalized.codePointCount(0, normalized.length());
        if (length < MIN_LENGTH) {
            throw new ApiException(AccountProblems.PASSWORD_TOO_SHORT);
        }
        if (length > MAX_LENGTH) {
            throw new ApiException(AccountProblems.PASSWORD_TOO_LONG);
        }
        List<String> missing = missingKinds(normalized);
        if (!missing.isEmpty()) {
            throw new ApiException(AccountProblems.PASSWORD_TOO_SIMPLE.withParams(Map.<String, Object>of("missing", missing)));
        }
        if (breached.contains(normalized)) {
            throw new ApiException(AccountProblems.PASSWORD_BREACHED);
        }
        return normalized;
    }

    /** The kinds the password lacks: {@link #UPPERCASE}, {@link #DIGIT}, {@link #SPECIAL}, in that order. */
    static List<String> missingKinds(String password) {
        boolean upper = password.codePoints().anyMatch(Character::isUpperCase);
        boolean digit = password.codePoints().anyMatch(Character::isDigit);
        boolean special = password.codePoints().anyMatch(c -> !Character.isLetter(c) && !Character.isDigit(c));
        List<String> missing = new ArrayList<>(3);
        if (!upper) {
            missing.add(UPPERCASE);
        }
        if (!digit) {
            missing.add(DIGIT);
        }
        if (!special) {
            missing.add(SPECIAL);
        }
        return List.copyOf(missing);
    }

    /** The form a password is hashed and compared in. */
    static String normalized(String password) {
        return Normalizer.normalize(password, Normalizer.Form.NFC);
    }
}
