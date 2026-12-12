package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The parts of password sign-up (Story 8.1) that need no application: the rules, the list, the seal and the mails. */
class SignUpPartsTest {

    private static final BreachedPasswords BREACHED = new BreachedPasswords();
    private final PasswordRules rules = new PasswordRules(BREACHED);

    @Test
    void theBreachedListHoldsAbout100kPasswordsOfAtLeast12Characters() {
        assertThat(BREACHED.size()).isBetween(90_000, 110_000);
        assertThat(BREACHED.contains("qwerty123456")).isTrue();
        assertThat(BREACHED.contains("1qaz2wsx3edc")).isTrue();
        assertThat(BREACHED.contains("Lanterna-Azul-77")).isFalse();
    }

    @Test
    void aPasswordHas12To128CodePointsAndIsNotBreached() {
        assertThat(rules.checked("a".repeat(9) + "Z1!")).hasSize(12);
        assertThat(rules.checked("x".repeat(125) + "Z1!")).hasSize(128);
        assertCode(() -> rules.checked("a".repeat(11)), "request.password_too_short");
        assertCode(() -> rules.checked(null), "request.password_too_short");
        assertCode(() -> rules.checked("x".repeat(129)), "request.password_too_long");
        // On the list, which is compared without case, and meeting every other rule.
        assertCode(() -> rules.checked("G00dpa$$w0rd"), "request.password_breached");
        // NFC: "e" and a combining acute accent count as one character, and are hashed as "é".
        assertCode(() -> rules.checked("e\u0301".repeat(8) + "É1!"), "request.password_too_short");
        assertThat(rules.checked("e\u0301".repeat(9) + "É1!")).isEqualTo("é".repeat(9) + "É1!");
    }

    @Test
    void aPasswordHasAnUppercaseLetterADigitAndASpecialCharacterAndOneRefusalListsEveryKindMissing() {
        assertThat(rules.checked("Dragao-Verde42")).isEqualTo("Dragao-Verde42");
        // Non-ASCII: É is uppercase, the space is special, 7 is a digit.
        assertThat(rules.checked("Ébano escuro 7")).isEqualTo("Ébano escuro 7");
        // Any Nd digit counts (Arabic-Indic seven), and a space alone is special.
        assertThat(rules.checked("Dragao verde\u0667")).isEqualTo("Dragao verde\u0667");
        assertMissing("dragaoverde-42x", "uppercase");
        assertMissing("dragaoverdeazul", "uppercase", "digit", "special");
        assertMissing("DragaoVerde-xx", "digit");
        assertMissing("DragaoVerde42x", "special");
        // A non-Nd number (one half) is no digit, and as no letter it is special.
        assertMissing("dragaoverde\u00bd", "uppercase", "digit");
        // Length comes first, then the composition, then the list.
        assertCode(() -> rules.checked("Ab1!"), "request.password_too_short");
        assertCode(() -> rules.checked("qwerty123456"), "request.password_too_simple");
        assertThat(PasswordRules.missingKinds("")).containsExactly("uppercase", "digit", "special");
    }

    private void assertMissing(String password, String... missing) {
        assertThatThrownBy(() -> rules.checked(password)).as(password).isInstanceOfSatisfying(ApiException.class, failure -> {
            assertThat(failure.problem().code()).isEqualTo("request.password_too_simple");
            assertThat(failure.problem().status()).isEqualTo(400);
            assertThat(failure.problem().params()).containsOnlyKeys("missing");
            assertThat(failure.problem().params().get("missing")).isEqualTo(List.of(missing));
        });
    }

    @Test
    void aGoogleAccountsSealIsTheOneItAlwaysHadAndAPasswordAccountsAppendsTheHash() {
        byte[] google = {1, 2};
        byte[] username = {3};
        byte[] email = {4};
        assertThat(Accounts.sealed("ordinary", "active", google, username, email, true, 1, null))
                .containsExactly("ordinary", "active", "0102", "03", "04", "true", "1");
        assertThat(Accounts.sealed("ordinary", "unconfirmed", null, username, email, false, 1, "$argon2id$x"))
                .containsExactly("ordinary", "unconfirmed", "", "03", "04", "false", "1", "$argon2id$x");
        assertThat(HexFormat.of().formatHex(google)).isEqualTo("0102");
    }

    @Test
    void anAddressIsOnePlainAddrSpecWithADottedDomain() {
        assertThat(SignUp.validAddress("ana@example.test")).isTrue();
        assertThat(SignUp.validAddress("ana.maria+rpg@mail.example.test")).isTrue();
        assertThat(SignUp.validAddress("o'brien_{x}@sub-domain.example.test")).isTrue();
        assertThat(SignUp.validAddress("a".repeat(64) + "@example.test")).isTrue();
        for (String bad : new String[] {"<ana@example.test>", "Ana <ana@example.test>", "ana@example.test,b@example.test",
                "a;b@example.test", "a:b@example.test", "\"a\"@example.test", "a(b)@example.test", "a@[127.0.0.1]",
                "a\\b@example.test", "ana@localhost", "ana@example.", "ana@.test", "ana@example..test", "ana@@example.test",
                "an a@example.test", "ana@exam\tple.test", "a".repeat(65) + "@example.test",
                "a@" + "b".repeat(250) + ".test",
                // Printable ASCII only: no IDN, accented or other non-ASCII letter, and no Unicode space.
                "joão@example.test", "ana@exämple.test", "ana@例え.テスト", "ana\u00a0b@example.test",
                "ana@example\u2003.test", "ana\u200b@example.test",
                // A local part with a leading, trailing or doubled dot; a domain label with another character.
                ".ana@example.test", "ana.@example.test", "an..a@example.test", "ana@exa_mple.test",
                "ana@exa!mple.test"}) {
            assertThat(SignUp.validAddress(bad)).as(bad).isFalse();
        }
    }

    @Test
    void theSwitchIsOnOnlyForTrueAndASetButEmptyValueIsOff() {
        assertThat(SignUp.switchOn("true")).isTrue();
        assertThat(SignUp.switchOn(" true ")).isTrue();
        assertThat(SignUp.switchOn("")).isFalse();
        assertThat(SignUp.switchOn("  ")).isFalse();
        assertThat(SignUp.switchOn(null)).isFalse();
        assertThat(SignUp.switchOn("false")).isFalse();
    }

    @Test
    void theMailsAreInTheVisitorsLanguageWithTheLinkAtThePublicUrl() {
        AccountMails mails = new AccountMails("https://gmshield.example/");
        String token = "T".repeat(43);

        OutgoingMail pt = mails.confirmation("ana@example.test", "mestre_ana", token, Language.PT_BR);
        OutgoingMail en = mails.confirmation("ana@example.test", "mestre_ana", token, Language.EN);

        assertThat(pt.kind()).isEqualTo("confirmation");
        assertThat(pt.subject()).isEqualTo("Confirme seu endereço no GMshield");
        assertThat(pt.text()).contains("digite a senha que você escolheu");
        assertThat(en.text()).contains("type the password you chose");
        assertThat(pt.text()).startsWith("Olá, mestre_ana!").contains("https://gmshield.example/confirm?token=" + token)
                .doesNotContain("{");
        assertThat(en.subject()).isEqualTo("Confirm your address on GMshield");
        assertThat(en.text()).startsWith("Hello, mestre_ana!").contains("https://gmshield.example/confirm?token=" + token);
        assertThat(pt.toString()).doesNotContain("ana@example.test").doesNotContain(token);

        Account google = new Account(UUID.randomUUID(), "ordinary", "active", true, "sub", "ana@example.test", "ana", 1);
        Account password = new Account(UUID.randomUUID(), "ordinary", "active", true, null, "ana@example.test", "ana", 2);
        assertThat(mails.accountExists("ana@example.test", google, Language.PT_BR).text())
                .contains("entra com o Google").contains("https://gmshield.example/\n");
        assertThat(mails.accountExists("ana@example.test", password, Language.EN).text())
                .contains("signs in with a password").doesNotContain("token");
        Account both = new Account(UUID.randomUUID(), "ordinary", "active", true, "sub", "ana@example.test", "ana", 3, true);
        assertThat(mails.accountExists("ana@example.test", both, Language.EN).text())
                .contains("signs in with Google or with its password");
        assertThat(mails.accountExists("ana@example.test", both, Language.PT_BR).text())
                .contains("entra com o Google ou com a senha dela");
        // The Google-link notices (Story 8.2 part B): "also" for an active account, Google only for a taken one.
        assertThat(mails.googleLinked("ana@example.test", both, false, Language.EN).subject())
                .isEqualTo("Your account now also signs in with Google");
        OutgoingMail taken = mails.googleLinked("ana@example.test", google, true, Language.EN);
        assertThat(taken.kind()).isEqualTo("google_linked");
        assertThat(taken.subject()).isEqualTo("Your account now signs in with Google");
        assertThat(taken.text()).contains("signs in only with Google").doesNotContain("recovery")
                .contains("reply to this email").doesNotContain("{");
        assertThat(mails.googleLinked("ana@example.test", google, true, Language.PT_BR).text())
                .startsWith("Olá, ana!").contains("https://gmshield.example/\n");
        // Password recovery (Story 8.3): a link at the public URL, or for a Google-only account no link at all.
        OutgoingMail recovery = mails.recovery("ana@example.test", "ana", token, Language.EN);
        assertThat(recovery.kind()).isEqualTo("recovery");
        assertThat(recovery.subject()).isEqualTo("Set a new password on GMshield");
        assertThat(recovery.text()).contains("\nhttps://gmshield.example/reset-password?token=" + token + "\n")
                .contains("30 minutes").doesNotContain("{");
        assertThat(mails.recovery("ana@example.test", "ana", token, Language.PT_BR).text()).startsWith("Olá, ana!")
                .contains("30 minutos");
        OutgoingMail googleOnly = mails.recoveryGoogle("ana@example.test", google, Language.PT_BR);
        assertThat(googleOnly.kind()).isEqualTo("recovery_google");
        assertThat(googleOnly.text()).contains("Continuar com Google").contains("https://gmshield.example/\n")
                .doesNotContain("token").doesNotContain("{");
        assertThat(mails.recoveryGoogle("ana@example.test", google, Language.EN).text()).contains("Continue with Google");
        // Test mode without a public URL: the link is a path.
        assertThat(new AccountMails("").confirmation("a@example.test", "ana", token, Language.EN).text())
                .contains("\n/confirm?token=" + token + "\n");
    }

    @Test
    void everyMailHasAnHtmlVersionWithTheHeaderTheButtonTheFallbackLinkAndTheSignature() {
        AccountMails mails = new AccountMails("https://gmshield.example/");
        String token = "T".repeat(43);
        String link = "https://gmshield.example/confirm?token=" + token;

        // Matrix row "HTML part": confirmation, pt-BR, with a username that must stay text.
        OutgoingMail pt = mails.confirmation("ana@example.test", "<b>ana&\"x'", token, Language.PT_BR);

        assertThat(pt.text()).contains("\n" + link + "\n");
        assertThat(pt.html()).startsWith("<!DOCTYPE html>").contains("<html lang=\"pt-BR\">")
                .contains(">GMshield</td>")
                .contains("Olá, &lt;b&gt;ana&amp;&quot;x&#39;!").doesNotContain("<b>ana")
                .contains("<a href=\"" + link + "\"").contains(">Confirmar endereço</a>")
                .contains("Se o botão não funcionar, copie este endereço:")
                .contains("word-break:break-all;\">" + link + "</span>")
                .contains("digite a senha que você escolheu")
                .contains("font-weight:700;\">GMshield</p>")
                .contains("#FAFAFA").contains("max-width:560px").contains("border:1px solid #D0D0D0")
                .contains("background-color:#000000").contains("color:#FFFFFF").contains("'DM Sans',Arial,sans-serif")
                .doesNotContain("{").doesNotContain("<img").doesNotContain("<script").doesNotContain("http://");
        // The plain text keeps the raw username: it is no HTML.
        assertThat(pt.text()).startsWith("Olá, <b>ana&\"x'!");

        OutgoingMail en = mails.confirmation("ana@example.test", "ana", token, Language.EN);
        assertThat(en.html()).contains("<html lang=\"en\">").contains(">Confirm address</a>")
                .contains("If the button does not work, copy this address:").contains("Hello, ana!");

        Account google = new Account(UUID.randomUUID(), "ordinary", "active", true, "sub", "ana@example.test", "ana", 1);
        Account password = new Account(UUID.randomUUID(), "ordinary", "active", true, null, "ana@example.test", "ana", 2);
        Account both = new Account(UUID.randomUUID(), "ordinary", "active", true, "sub", "ana@example.test", "ana", 3, true);
        // Each template's button, in both languages.
        assertButton(mails.recovery("a@example.test", "ana", token, Language.PT_BR), "Criar nova senha",
                "https://gmshield.example/reset-password?token=" + token);
        assertButton(mails.recovery("a@example.test", "ana", token, Language.EN), "Set a new password",
                "https://gmshield.example/reset-password?token=" + token);
        assertButton(mails.emailChange("a@example.test", "ana", token, Language.PT_BR), "Confirmar novo e-mail",
                "https://gmshield.example/confirm-email?token=" + token);
        assertButton(mails.emailChange("a@example.test", "ana", token, Language.EN), "Confirm new email",
                "https://gmshield.example/confirm-email?token=" + token);
        assertButton(mails.passwordChanged("a@example.test", "ana", Language.PT_BR), "Recuperar a senha",
                "https://gmshield.example/forgot-password");
        assertButton(mails.passwordChanged("a@example.test", "ana", Language.EN), "Recover the password",
                "https://gmshield.example/forgot-password");
        for (Language language : Language.values()) {
            String open = language == Language.EN ? "Open GMshield" : "Abrir o GMshield";
            String site = "https://gmshield.example/";
            for (Account account : new Account[] {google, password, both}) {
                assertButton(mails.accountExists("a@example.test", account, language), open, site);
            }
            assertButton(mails.googleLinked("a@example.test", both, false, language), open, site);
            assertButton(mails.googleLinked("a@example.test", google, true, language), open, site);
            assertButton(mails.recoveryGoogle("a@example.test", google, language), open, site);
            // Matrix row "No-button kinds": no button and no fallback line.
            for (OutgoingMail plain : new OutgoingMail[] {mails.emailChanged("a@example.test", "ana", language),
                    mails.emailChangeTaken("a@example.test", "ana", language)}) {
                assertThat(plain.html()).as(plain.kind()).contains(">GMshield</td>").contains("font-weight:700;\">GMshield</p>")
                        .doesNotContain("<a ").doesNotContain("border-radius:999px").doesNotContain("copie este")
                        .doesNotContain("copy this address").doesNotContain("{");
            }
        }
    }

    @Test
    void theHiddenPreheaderHoldsTheFirstParagraphAfterTheGreeting() {
        AccountMails mails = new AccountMails("https://gmshield.example");
        OutgoingMail confirmation = mails.confirmation("a@example.test", "<ana>", "T".repeat(43), Language.PT_BR);
        assertThat(preheader(confirmation.html())).isEqualTo("Para ativar sua conta no GMshield, abra este link nas "
                + "próximas 24 horas e digite a senha que você escolheu no cadastro:");
        // No greeting: the first paragraph, escaped.
        Account password = new Account(UUID.randomUUID(), "ordinary", "active", true, null, "a@example.test", "ana", 2);
        assertThat(preheader(mails.accountExists("a@example.test", password, Language.EN).html()))
                .startsWith("Someone, perhaps you, tried to create a GMshield account");
        assertThat(preheader(mails.emailChanged("a@example.test", "ana", Language.EN).html()))
                .startsWith("The email address of your GMshield account was just changed").doesNotContain("\n");
        assertThat(confirmation.html()).contains("display:none").contains("mso-hide:all");
    }

    @Test
    void everyTemplateInBothLanguagesEndsWithTheGmshieldSignature() throws Exception {
        String[] names = {"confirmation", "recovery", "email-change", "password-changed", "account-exists-password",
                "account-exists-google", "account-exists-both", "google-linked", "google-took-unconfirmed",
                "recovery-google", "email-change-taken", "email-changed"};
        for (String name : names) {
            for (Language language : Language.values()) {
                String path = "/accounts/mail/" + name + "." + language.tag() + ".txt";
                try (java.io.InputStream resource = AccountMails.class.getResourceAsStream(path)) {
                    assertThat(resource).as(path).isNotNull();
                    String text = new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                            .replace("\r\n", "\n").strip();
                    assertThat(text).as(path).endsWith("\n\nGMshield");
                }
            }
        }
        // And the HTML renders it as the signature, not as a paragraph.
        assertThat(new AccountMails("").emailChangeTaken("a@example.test", "ana", Language.EN).html())
                .contains("font-weight:700;\">GMshield</p>").doesNotContain("<p style=\"margin:0 0 16px 0;\">GMshield</p>");
    }

    private static String preheader(String html) {
        int start = html.indexOf("mso-hide:all;");
        int open = html.indexOf('>', start) + 1;
        return html.substring(open, html.indexOf("</div>", open));
    }

    @Test
    void anIncidentMailFillsEachTextOnceEvenWhenATextHoldsTheOtherPlaceholder() {
        OutgoingMail mail = new AccountMails("").incident("ana@example.test", "ana", null, "Veja {notice:en} $1 \\",
                "See {notice:pt-BR}");
        assertThat(mail.text()).contains("Veja {notice:en} $1 \\").contains("See {notice:pt-BR}")
                .doesNotContain("Veja See");
        assertThat(mail.html()).contains("Veja {notice:en} $1 \\").contains("See {notice:pt-BR}");
        assertThat(AccountMails.filledNotices("{notice:pt-BR}|{notice:en}|{notice:fr}", "<a>", "b", true))
                .isEqualTo("&lt;a&gt;|b|{notice:fr}");
    }

    @Test
    void aMailsToStringShowsItsKindOnly() {
        OutgoingMail mail = new AccountMails("").confirmation("ana@example.test", "ana", "T".repeat(43), Language.EN);
        assertThat(mail.toString()).isEqualTo("OutgoingMail[kind=confirmation]");
    }

    private static void assertButton(OutgoingMail mail, String label, String link) {
        assertThat(mail.text()).as(mail.kind()).contains("\n" + link + "\n");
        assertThat(mail.html()).as(mail.kind()).contains("<a href=\"" + link + "\"").contains(">" + label + "</a>")
                .contains(">" + link + "</span>").doesNotContain("{");
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }
}
