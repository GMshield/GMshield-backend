package io.github.gmshield.accounts.service;

/**
 * One mail of accounts (Story 8.1): its kind ({@value #CONFIRMATION}, {@value #ACCOUNT_EXISTS},
 * {@value #GOOGLE_LINKED} (Story 8.2), {@value #RECOVERY} or {@value #RECOVERY_GOOGLE} (Story 8.3), {@value #PASSWORD_CHANGED}, {@value #EMAIL_CHANGE}, {@value #EMAIL_CHANGE_TAKEN} or {@value #EMAIL_CHANGED} (Story 8.4), {@value #INCIDENT} (Story 10.3)), the
 * address, the subject, the plain text and its HTML version, whether its place was reserved already (Story 8.5) (the same words in the shared layout, see
 * {@link AccountMails}), in the visitor's language. Its {@code toString} shows the kind only, never the address or the
 * text (which may hold a link).
 */
public record OutgoingMail(String kind, String to, String subject, String text, String html, boolean reserved) {

    /** A mail the {@link GuardedMailer} still has to let through (Story 8.5). */
    public OutgoingMail(String kind, String to, String subject, String text, String html) {
        this(kind, to, subject, text, html, false);
    }

    /**
     * This mail, its place already reserved through {@link Guard#mayMail} (Story 8.5): a flow whose mail carries a link
     * reserves first and saves the link only when the mail may go, and the {@link GuardedMailer} does not count it again.
     */
    OutgoingMail asReserved() {
        return new OutgoingMail(kind, to, subject, text, html, true);
    }

    public static final String CONFIRMATION = "confirmation";
    public static final String ACCOUNT_EXISTS = "account_exists";
    public static final String GOOGLE_LINKED = "google_linked";
    /** A password-recovery link. */
    public static final String RECOVERY = "recovery";
    /** The answer to a recovery request for an account that signs in only with Google: no link. */
    public static final String RECOVERY_GOOGLE = "recovery_google";
    /** The notice that the password was changed while signed in (Story 8.4): no token, a link to recovery. */
    public static final String PASSWORD_CHANGED = "password_changed";
    /** The link that confirms a new address (Story 8.4 part B), sent to the new address. */
    public static final String EMAIL_CHANGE = "email_change";
    /**
     * The answer to an email change towards an address another account holds (Story 8.4 part B), sent to that address:
     * nothing changed, no link.
     */
    public static final String EMAIL_CHANGE_TAKEN = "email_change_taken";
    /** The notice that the address was changed (Story 8.4 part B), sent to the old address: no link. */
    public static final String EMAIL_CHANGED = "email_changed";

    /** A security-incident notice (Story 10.3), mailed to every confirmed account: no link. */
    public static final String INCIDENT = "incident";

    @Override
    public String toString() {
        return "OutgoingMail[kind=" + kind + "]";
    }
}
