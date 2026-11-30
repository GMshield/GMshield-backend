package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.shared.service.ApiException;
import java.util.HexFormat;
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
        assertThat(rules.checked("a".repeat(11) + "Z")).hasSize(12);
        assertThat(rules.checked("x".repeat(128))).hasSize(128);
        assertCode(() -> rules.checked("a".repeat(11)), "request.password_too_short");
        assertCode(() -> rules.checked(null), "request.password_too_short");
        assertCode(() -> rules.checked("x".repeat(129)), "request.password_too_long");
        assertCode(() -> rules.checked("Qwerty123456"), "request.password_breached");
        // NFC: "e" and a combining acute accent count as one character, and are hashed as "é".
        assertCode(() -> rules.checked("é".repeat(11)), "request.password_too_short");
        assertThat(rules.checked("é".repeat(12))).isEqualTo("é".repeat(12));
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

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }
}
