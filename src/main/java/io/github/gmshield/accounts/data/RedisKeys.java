package io.github.gmshield.accounts.data;

import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/** The Redis key names of the accounts module. Every key is under {@code gmshield:}, the backend's ACL. */
final class RedisKeys {

    static final String SIGN_IN = "gmshield:sign-in:";
    static final String SESSION = "gmshield:session:";
    static final String SESSION_TOKEN = "gmshield:session:token:";
    static final String ACCOUNT_SESSIONS = "gmshield:session:account:";
    static final String SIGN_UP_PENDING = "gmshield:sign-up:pending:";
    static final String RECOVERY = "gmshield:recovery:";
    static final String EMAIL_CHANGE = "gmshield:email-change:";
    static final String EMAIL_CHANGE_ACCOUNT = "gmshield:email-change:account:";
    /** The counters of Story 8.5 ({@link GuardStore}): ids and keyed hashes only, never an address, login or IP. */
    static final String GUARD = "gmshield:guard:";
    /** What a guard subject may hold: lower-case words, digits, "-" and ":" (an id or the hex of a keyed hash). */
    private static final Pattern GUARD_SUBJECT = Pattern.compile("[a-z0-9-]++(?::[a-z0-9-]++)*+");
    private static final int GUARD_SUBJECT_MAX_LENGTH = 160;

    private RedisKeys() {
    }

    static String signIn(byte[] tokenHash) {
        return SIGN_IN + hex(tokenHash);
    }

    static String signUpPending(byte[] pendingHash) {
        return SIGN_UP_PENDING + hex(pendingHash);
    }

    static String recovery(byte[] linkHash) {
        return RECOVERY + hex(linkHash);
    }

    static String emailChange(byte[] linkHash) {
        return EMAIL_CHANGE + hex(linkHash);
    }

    static String emailChangeAccount(UUID accountId) {
        return EMAIL_CHANGE_ACCOUNT + accountId;
    }

    static String guard(String subject) {
        if (subject == null || subject.length() > GUARD_SUBJECT_MAX_LENGTH || !GUARD_SUBJECT.matcher(subject).matches()) {
            throw new IllegalArgumentException("a guard subject is lower-case words, digits, \"-\" and \":\"");
        }
        return GUARD + subject;
    }

    static String session(UUID sessionId) {
        return SESSION + sessionId;
    }

    static String sessionToken(byte[] tokenHash) {
        return SESSION_TOKEN + hex(tokenHash);
    }

    static String sessionToken(String tokenHashHex) {
        return SESSION_TOKEN + tokenHashHex;
    }

    static String accountSessions(UUID accountId) {
        return ACCOUNT_SESSIONS + accountId;
    }

    static String hex(byte[] tokenHash) {
        if (tokenHash == null || tokenHash.length != 32) {
            throw new IllegalArgumentException("a token hash is 32 bytes");
        }
        return HexFormat.of().formatHex(tokenHash);
    }
}
