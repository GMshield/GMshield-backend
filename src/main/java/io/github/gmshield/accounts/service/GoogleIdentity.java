package io.github.gmshield.accounts.service;

import java.util.Locale;

/**
 * What Google confirmed: its stable id for the person ({@code sub}), a verified email address, and whether Google hosts
 * that address, so proves who owns it (Story 8.2 part B): a Gmail address, or a verified address with the Workspace
 * claim {@code hd}. Only a hosted address may reach a password account at the same address.
 */
public record GoogleIdentity(String subject, String email, boolean googleHosted) {

    private static final String GMAIL = "@gmail.com";

    /** An identity whose address Google hosts only when it is a Gmail address. */
    public GoogleIdentity(String subject, String email) {
        this(subject, email, gmail(email));
    }

    /** Whether the address ends in {@value #GMAIL}, ignoring case. */
    static boolean gmail(String email) {
        return email != null && email.toLowerCase(Locale.ROOT).endsWith(GMAIL);
    }

    @Override
    public String toString() {
        return "GoogleIdentity[hidden]";
    }
}
