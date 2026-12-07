package io.github.gmshield.accounts.service;

import io.github.gmshield.shared.service.ApiException;
import java.text.Normalizer;
import org.springframework.stereotype.Component;

/**
 * The password rules (Story 8.1): 12 to 128 code points once in NFC, and not on the list of passwords known from
 * breaches ({@link BreachedPasswords}). The password is taken in NFC, so the same text typed on another device
 * hashes the same; it is never logged or put in a problem.
 */
@Component
public class PasswordRules {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 128;

    private final BreachedPasswords breached;

    PasswordRules(BreachedPasswords breached) {
        this.breached = breached;
    }

    /**
     * The password as it is hashed (NFC), or {@code request.password_too_short}, {@code request.password_too_long}
     * or {@code request.password_breached}.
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
        if (breached.contains(normalized)) {
            throw new ApiException(AccountProblems.PASSWORD_BREACHED);
        }
        return normalized;
    }

    /** The form a password is hashed and compared in. */
    static String normalized(String password) {
        return Normalizer.normalize(password, Normalizer.Form.NFC);
    }
}
