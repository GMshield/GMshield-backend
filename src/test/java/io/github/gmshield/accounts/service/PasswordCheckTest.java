package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.vault.service.IntegrityException;
import io.github.gmshield.vault.service.TestVaults;
import io.github.gmshield.vault.service.Vault;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The password check of password sign-in (Story 8.2): which logins name which account, and that every check, of a known
 * login or not, costs exactly one Argon2 verify.
 */
class PasswordCheckTest {

    /** A low-entropy phrase, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";

    private final AtomicInteger verifies = new AtomicInteger();
    private final Vault vault = TestVaults.countingPasswordVerifies(verifies);
    private final InMemoryAccountStore store = new InMemoryAccountStore();
    private final Accounts accounts = new Accounts(store, vault);

    @Test
    void aUsernameOrAnAddressWhateverItsCaseNamesThePasswordAccount() {
        Account created = passwordAccount("Mestre_Ana", "ana@example.test");

        for (String login : new String[] {"Mestre_Ana", "mestre_ana", "MESTRE_ANA", " Mestre_Ana\t", "ana@example.test",
                "  ANA@Example.TEST \t"}) {
            verifies.set(0);
            assertThat(accounts.withPassword(login, PHRASE)).as(login).map(Account::id).contains(created.id());
            assertThat(verifies).as(login).hasValue(1);
        }
    }

    @Test
    void anUnknownLoginAWrongPasswordOrAnAccountWithoutAPasswordCostsOneVerifyAndMatchesNothing() {
        passwordAccount("mestre_bia", "bia@example.test");
        // A Google account: the same address in another row, and its own username, but no password hash.
        UUID googleId = UUID.randomUUID();
        Instant now = Instant.parse("2026-11-30T12:00:00Z");
        accounts.create(googleId, accounts.encryptGoogleId(googleId, "sub-1"), accounts.encryptEmail(googleId,
                "carla@example.test"), "mestra_carla", SignIn.TERMS_VERSION, now);

        for (String[] attempt : new String[][] {{"mestre_bia", "aaaa bbbb dddd"}, {"bia@example.test", ""},
                {"ninguem", PHRASE}, {"ninguem@example.test", PHRASE}, {"", PHRASE}, {"mestra_carla", PHRASE},
                {"carla@example.test", PHRASE}, {"bia @example.test", PHRASE}}) {
            verifies.set(0);
            assertThat(accounts.withPassword(attempt[0], attempt[1])).as(attempt[0]).isEmpty();
            assertThat(verifies).as(attempt[0]).hasValue(1);
        }
    }

    @Test
    void aWrongPasswordIsCheckedBeforeTheSealSoATamperedRowAnswersOnlyTheRightOne() {
        Account created = passwordAccount("mestre_dora", "dora@example.test");
        AccountRow row = store.findById(created.id()).orElseThrow();
        store.put(row.withState(row.state(), row.confirmed(), row.sealVersion(), new byte[32]));

        verifies.set(0);
        assertThat(accounts.withPassword("mestre_dora", "aaaa bbbb dddd")).isEmpty();
        assertThat(verifies).hasValue(1);
        assertThatThrownBy(() -> accounts.withPassword("mestre_dora", PHRASE)).isInstanceOf(IntegrityException.class);
    }

    @Test
    void aPasswordLongerThanAnySignUpAcceptsSkipsArgon2AndOneOfExactlyTheLimitCostsOneVerify() {
        SignUp signUp = mock(SignUp.class);
        when(signUp.open()).thenReturn(true);
        PasswordSignIn signIn = new PasswordSignIn(signUp, accounts, null, mock(Guard.class),
                TestAccounts.noAutomaticBlocks());

        verifies.set(0);
        assertThatThrownBy(() -> signIn.signIn("ninguem", "a".repeat(513), null)).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo("request.credentials_wrong"));
        assertThat(verifies).hasValue(0);
        assertThatThrownBy(() -> signIn.signIn("ninguem", "a".repeat(512), null)).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo("request.credentials_wrong"));
        assertThat(verifies).hasValue(1);
    }

    private Account passwordAccount(String username, String email) {
        UUID id = UUID.randomUUID();
        Account account = accounts.createPassword(id, email, username, vault.hashPassword(PHRASE), SignIn.TERMS_VERSION,
                Instant.parse("2026-11-30T12:00:00Z")).orElseThrow();
        AccountRow row = store.findById(id).orElseThrow();
        assertThat(row.passwordHash()).startsWith("$argon2id$");
        return account;
    }
}
