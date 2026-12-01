package io.github.gmshield.accounts.service;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The mails of sign-up (Story 8.1), the Google-link notices (Story 8.2), password recovery (Story 8.3) and the
 * password-change notice and the email change (Story 8.4), in the visitor's language: emails are the
 * only place where the backend sends translated text. Each template is {@code accounts/mail/<name>.<language tag>.txt}: its first line is the subject,
 * the rest after a blank line the text, with {@code {username}} and {@code {link}} filled in. Links start at the
 * public URL ({@code GMSHIELD_PUBLIC_URL}); in test mode without one they are paths.
 */
@Component
class AccountMails {

    static final String CONFIRMATION_PATH = "/confirm?token=";
    static final String RECOVERY_PATH = "/reset-password?token=";
    static final String FORGOT_PASSWORD_PATH = "/forgot-password";
    static final String EMAIL_CHANGE_PATH = "/confirm-email?token=";

    private final String origin;
    private final Map<String, String> templates = new ConcurrentHashMap<>();

    AccountMails(@Value("${GMSHIELD_PUBLIC_URL:}") String publicUrl) {
        String checked = StartupSettings.publicUrl(publicUrl);
        this.origin = checked == null ? "" : checked;
    }

    /** The mail with the confirmation link of {@code token}. */
    OutgoingMail confirmation(String to, String username, String token, Language language) {
        return mail(OutgoingMail.CONFIRMATION, "confirmation", to, language, username,
                origin + CONFIRMATION_PATH + URLEncoder.encode(token, StandardCharsets.UTF_8));
    }

    /** The mail that tells the owner of an address that it has an account already, and how that account signs in. */
    OutgoingMail accountExists(String to, Account account, Language language) {
        String template = account.googleId() == null ? "account-exists-password"
                : account.hasPassword() ? "account-exists-both" : "account-exists-google";
        return mail(OutgoingMail.ACCOUNT_EXISTS, template, to, language, account.username(), origin + "/");
    }

    /**
     * The notice that Google reached a password account (Story 8.2 part B), sent to the account's address once the link
     * is committed; it tells its owner to reply when this was not them. An active account now also signs in with Google
     * ({@code unconfirmedTaken} false); an unconfirmed one was taken by Google and now signs in only with it.
     */
    OutgoingMail googleLinked(String to, Account account, boolean unconfirmedTaken, Language language) {
        return mail(OutgoingMail.GOOGLE_LINKED, unconfirmedTaken ? "google-took-unconfirmed" : "google-linked", to, language,
                account.username(), origin + "/");
    }

    /** The mail with the password-recovery link of {@code token} (Story 8.3). */
    OutgoingMail recovery(String to, String username, String token, Language language) {
        return mail(OutgoingMail.RECOVERY, "recovery", to, language, username,
                origin + RECOVERY_PATH + URLEncoder.encode(token, StandardCharsets.UTF_8));
    }

    /** The answer to a recovery request for an account that signs in only with Google: no link, no password (Story 8.3). */
    OutgoingMail recoveryGoogle(String to, Account account, Language language) {
        return mail(OutgoingMail.RECOVERY_GOOGLE, "recovery-google", to, language, account.username(), origin + "/");
    }

    /**
     * The notice that the password was changed while signed in (Story 8.4), with the way to recover it when that was not
     * the owner: a link to the recovery request page, which holds no token.
     */
    OutgoingMail passwordChanged(String to, String username, Language language) {
        return mail(OutgoingMail.PASSWORD_CHANGED, "password-changed", to, language, username, origin + FORGOT_PASSWORD_PATH);
    }

    /** The mail with the link that confirms a new address (Story 8.4 part B), sent to that address. */
    OutgoingMail emailChange(String to, String username, String token, Language language) {
        return mail(OutgoingMail.EMAIL_CHANGE, "email-change", to, language, username,
                origin + EMAIL_CHANGE_PATH + URLEncoder.encode(token, StandardCharsets.UTF_8));
    }

    /**
     * The mail to an address another account holds when someone asked to move their account to it (Story 8.4 part B):
     * nothing changed, and it holds no link.
     */
    OutgoingMail emailChangeTaken(String to, String username, Language language) {
        return mail(OutgoingMail.EMAIL_CHANGE_TAKEN, "email-change-taken", to, language, username, "");
    }

    /**
     * The notice that the address was changed (Story 8.4 part B), sent to the old address once the change is committed;
     * it tells its owner to reply when this was not them. It holds no link.
     */
    OutgoingMail emailChanged(String to, String username, Language language) {
        return mail(OutgoingMail.EMAIL_CHANGED, "email-changed", to, language, username, "");
    }

    private OutgoingMail mail(String kind, String template, String to, Language language, String username, String link) {
        String source = templates.computeIfAbsent(template + "." + language.tag(), AccountMails::read);
        int split = source.indexOf("\n\n");
        String subject = source.substring(0, split).strip();
        String text = source.substring(split + 2).replace("{username}", username).replace("{link}", link);
        return new OutgoingMail(kind, to, subject, text);
    }

    private static String read(String name) {
        String path = "/accounts/mail/" + name + ".txt";
        try (InputStream resource = AccountMails.class.getResourceAsStream(path)) {
            if (resource == null) {
                throw new IllegalStateException("a mail template is missing: " + path);
            }
            return new String(resource.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException unreadable) {
            throw new UncheckedIOException("a mail template cannot be read: " + path, unreadable);
        }
    }
}
