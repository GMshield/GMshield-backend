package io.github.gmshield.shared.service;

import java.util.regex.Pattern;

/** What an email address may look like, wherever one is accepted. */
public final class EmailAddresses {

    /**
     * One plain addr-spec in printable ASCII: a local part of dot-separated runs of RFC 5322 atext (no leading,
     * trailing or doubled dot), one "@", and a domain of at least two labels of letters, digits and hyphens. No space,
     * quote, comment, literal, display name or non-ASCII character can reach the mail library (Gmail's SMTP would
     * refuse one after the account was committed). Possessive quantifiers keep the match linear.
     */
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]++(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]++)*+"
                    + "@(?:[A-Za-z0-9-]++\\.)++[A-Za-z0-9-]++");
    private static final int LOCAL_PART_MAX_LENGTH = 64;
    private static final int MAX_LENGTH = 254;

    private EmailAddresses() {
    }

    public static boolean valid(String address) {
        return address.length() <= MAX_LENGTH && EMAIL.matcher(address).matches()
                && address.indexOf('@') <= LOCAL_PART_MAX_LENGTH;
    }
}
