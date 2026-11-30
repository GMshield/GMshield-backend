package io.github.gmshield.accounts.service;

/**
 * One plain-text mail of accounts (Story 8.1): its kind ({@value #CONFIRMATION}, {@value #ACCOUNT_EXISTS} or
 * {@value #GOOGLE_LINKED}, Story 8.2), the
 * address, the subject and the text, in the visitor's language. Its {@code toString} shows the kind only, never the
 * address or the text (which may hold a link).
 */
public record OutgoingMail(String kind, String to, String subject, String text) {

    public static final String CONFIRMATION = "confirmation";
    public static final String ACCOUNT_EXISTS = "account_exists";
    public static final String GOOGLE_LINKED = "google_linked";

    @Override
    public String toString() {
        return "OutgoingMail[kind=" + kind + "]";
    }
}
