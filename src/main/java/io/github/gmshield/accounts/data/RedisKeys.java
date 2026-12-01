package io.github.gmshield.accounts.data;

import java.util.HexFormat;
import java.util.UUID;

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
