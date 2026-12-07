package io.github.gmshield.accounts.service;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.StartupSettings;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The mails of sign-up (Story 8.1), the Google-link notices (Story 8.2), password recovery (Story 8.3) and the
 * password-change notice and the email change (Story 8.4) and the security-incident notices (Story 10.3), in the visitor's language: emails are the
 * only place where the backend sends translated text. Each template is {@code accounts/mail/<name>.<language tag>.txt}: its first line is the subject,
 * the rest after a blank line the text, with {@code {username}} and {@code {link}} filled in. Every mail also has an
 * HTML version of the same words in one shared layout ({@link #html}). Links start at the
 * public URL ({@code GMSHIELD_PUBLIC_URL}); in test mode without one they are paths.
 */
@Component
class AccountMails {

    static final String CONFIRMATION_PATH = "/confirm?token=";
    static final String RECOVERY_PATH = "/reset-password?token=";
    static final String FORGOT_PASSWORD_PATH = "/forgot-password";
    static final String EMAIL_CHANGE_PATH = "/confirm-email?token=";

    private static final String LINK = "{link}";
    private static final String SIGNATURE = "GMshield";
    private static final String INCIDENT = "incident";
    private static final String NOTICE = "{notice}";

    private final String origin;
    private final Map<String, String> templates = new ConcurrentHashMap<>();
    private final Map<String, Properties> buttons = new ConcurrentHashMap<>();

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

    /**
     * A security-incident notice (Story 10.3) in the account's language; an account without one ({@code language} null)
     * gets pt-BR followed by en in the same mail, both subjects joined. The notice's text is plain text: it is put in
     * after every other value, so nothing in it is read as a placeholder, and the HTML version escapes it. No link.
     */
    OutgoingMail incident(String to, String username, Language language, String textPtBr, String textEn) {
        List<Language> languages = language == null ? List.of(Language.PT_BR, Language.EN) : List.of(language);
        List<String> subjects = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        for (Language each : languages) {
            String source = templates.computeIfAbsent(INCIDENT + "." + each.tag() + ".txt", AccountMails::read);
            int split = source.indexOf("\n\n");
            subjects.add(source.substring(0, split).strip());
            String body = source.substring(split + 2).strip();
            if (body.endsWith(SIGNATURE)) {
                body = body.substring(0, body.length() - SIGNATURE.length()).strip();
            }
            bodies.add(body.replace(NOTICE, notice(each)));
        }
        String subject = String.join(" / ", subjects);
        String body = String.join("\n\n", bodies) + "\n\n" + SIGNATURE + "\n";
        String text = filledNotices(body.replace("{username}", username).replace(LINK, ""), textPtBr, textEn, false);
        String html = filledNotices(html(INCIDENT, languages.getFirst(), subject, body, username, ""), textPtBr, textEn,
                true);
        return new OutgoingMail(OutgoingMail.INCIDENT, to, subject, text, html);
    }

    /** The two placeholders of an incident notice's text. */
    private static final Pattern NOTICES = Pattern.compile("\\{notice:(" + Pattern.quote(Language.PT_BR.tag()) + "|"
            + Pattern.quote(Language.EN.tag()) + ")}");

    /** The placeholder of the notice's text in one language, inside a body built from several templates. */
    private static String notice(Language language) {
        return "{notice:" + language.tag() + "}";
    }

    /**
     * Fills both placeholders in one pass, so a text that holds the other one's placeholder ({@code {notice:en}} in the
     * pt-BR text) stays as written and never takes the other text in.
     */
    static String filledNotices(String filled, String textPtBr, String textEn, boolean escaped) {
        return NOTICES.matcher(filled).replaceAll(found -> {
            String text = Language.EN.tag().equals(found.group(1)) ? textEn : textPtBr;
            return Matcher.quoteReplacement(escaped ? escape(text) : text);
        });
    }

    private OutgoingMail mail(String kind, String template, String to, Language language, String username, String link) {
        String source = templates.computeIfAbsent(template + "." + language.tag() + ".txt", AccountMails::read);
        int split = source.indexOf("\n\n");
        String subject = source.substring(0, split).strip();
        String body = source.substring(split + 2);
        String text = body.replace("{username}", username).replace("{link}", link);
        return new OutgoingMail(kind, to, subject, text, html(template, language, subject, body, username, link));
    }

    /**
     * The HTML version of a mail: the shared layout ({@code accounts/mail/layout.html}: the "GMshield" header in a
     * white card) around the paragraphs of the plain text. The paragraph that is only {@code {link}} becomes the
     * action button of the template ({@code accounts/mail/buttons.<language tag>.properties}) with the fallback line
     * and the link as text under it; the last paragraph, "GMshield", is the signature. A hidden preheader holds the
     * first paragraph after the greeting ({@link #preheader}). The username, the link and every word are HTML-escaped.
     */
    private String html(String template, Language language, String subject, String body, String username, String link) {
        Properties buttons = this.buttons.computeIfAbsent(language.tag(), AccountMails::buttons);
        StringBuilder content = new StringBuilder();
        String[] paragraphs = body.strip().split("\n\n+");
        for (int index = 0; index < paragraphs.length; index++) {
            String paragraph = paragraphs[index].strip();
            if (LINK.equals(paragraph)) {
                String label = buttons.getProperty(template);
                if (label == null) {
                    throw new IllegalStateException("a mail template has a link but no button: " + template);
                }
                content.append(templates.computeIfAbsent("button.html", AccountMails::read).strip()
                        .replace("{label}", escape(label))
                        .replace("{fallback}", escape(buttons.getProperty("fallback")))
                        .replace(LINK, escape(link))).append('\n');
            } else if (index == paragraphs.length - 1 && SIGNATURE.equals(paragraph)) {
                content.append("<p style=\"margin:24px 0 0 0;font-weight:700;\">").append(SIGNATURE).append("</p>");
            } else {
                String words = escape(paragraph).replace("{username}", escape(username)).replace(LINK, escape(link))
                        .replace("\n", "<br>\n");
                content.append("<p style=\"margin:0 0 16px 0;\">").append(words).append("</p>\n");
            }
        }
        return templates.computeIfAbsent("layout.html", AccountMails::read)
                .replace("{lang}", language.tag())
                .replace("{subject}", escape(subject))
                .replace("{preheader}", escape(preheader(paragraphs, username, link)))
                .replace("{content}", content.toString().strip());
    }

    /**
     * The hidden preheader an inbox shows after the subject: the first paragraph after the greeting (a first paragraph
     * that names the user), never the link line, on one line.
     */
    private static String preheader(String[] paragraphs, String username, String link) {
        for (int index = 0; index < paragraphs.length; index++) {
            String paragraph = paragraphs[index].strip();
            boolean greeting = index == 0 && paragraph.contains("{username}");
            if (!greeting && !LINK.equals(paragraph)) {
                return paragraph.replace("{username}", username).replace(LINK, link).replaceAll("\\s+", " ");
            }
        }
        return "";
    }

    /** The text with {@code & < > " '} as HTML entities, so it stays text in an element or an attribute. */
    static String escape(String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            switch (character) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&#39;");
                default -> escaped.append(character);
            }
        }
        return escaped.toString();
    }

    private static Properties buttons(String tag) {
        Properties labels = new Properties();
        try (Reader reader = new StringReader(read("buttons." + tag + ".properties"))) {
            labels.load(reader);
        } catch (IOException unreadable) {
            throw new UncheckedIOException("the mail buttons cannot be read: " + tag, unreadable);
        }
        return labels;
    }

    private static String read(String name) {
        String path = "/accounts/mail/" + name;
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
