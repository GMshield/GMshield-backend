package io.github.gmshield.accounts.data;

/**
 * How a session was signed in (F15): {@code google} by Google sign-in, {@code password} by password sign-in, password
 * recovery or sign-up confirmation. A password change keeps the method of the session that asked for it, a renewal keeps
 * it too. An administrator administers only in a {@code google} session.
 */
public enum SignInMethod {
    GOOGLE("google"),
    PASSWORD("password");

    private final String stored;

    SignInMethod(String stored) {
        this.stored = stored;
    }

    /** The value Redis holds, and the logs show. */
    public String stored() {
        return stored;
    }

    /**
     * The method of a stored value. A session stored before F15 has none, and anything else this version does not
     * write counts as {@code password} too: it fails closed.
     */
    public static SignInMethod ofStored(String value) {
        return GOOGLE.stored.equals(value) ? GOOGLE : PASSWORD;
    }
}
