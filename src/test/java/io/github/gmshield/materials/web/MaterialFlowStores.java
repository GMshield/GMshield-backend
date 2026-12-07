package io.github.gmshield.materials.web;

import io.github.gmshield.accounts.data.AccountConfirmationStore;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.data.GuardStore;
import io.github.gmshield.accounts.data.InMemoryAccountConfirmationStore;
import io.github.gmshield.accounts.data.InMemoryAccountStore;
import io.github.gmshield.accounts.data.InMemoryGuardStore;
import io.github.gmshield.accounts.data.InMemorySessionStore;
import io.github.gmshield.accounts.data.InMemorySignInAttemptStore;
import io.github.gmshield.accounts.data.InMemorySignUpPendingStore;
import io.github.gmshield.accounts.data.SessionStore;
import io.github.gmshield.accounts.data.SignInAttemptStore;
import io.github.gmshield.accounts.data.SignUpPendingStore;
import io.github.gmshield.audit.data.AuditStore;
import io.github.gmshield.audit.data.InMemoryAuditStore;
import io.github.gmshield.conversations.data.ConversationTestStores;
import io.github.gmshield.jobs.data.JobMemoryStores;
import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.library.data.LibraryTestStores;
import io.github.gmshield.materials.data.MaterialTestStores;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.InMemoryDataKeyStore;
import java.time.Instant;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/**
 * The in-memory stores of the materials HTTP flow tests that need no database or Redis
 * ({@code MaterialDeletionFlowTest}, {@code MaterialOriginalFlowTest}) and, from Story 8.6 part B, of the data export's
 * ({@code exports.web.DataExportFlowTest}). They import this one configuration with the same annotations, so they share
 * one cached application context instead of starting one each (Story 8.6: one more context ran the unit test JVM out
 * of memory). From Story 8.6 part C it also holds password sign-up's stores, so the export's test can make an account
 * that signs in with a password and with Google.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import({LibraryTestStores.class, MaterialTestStores.class, JobMemoryStores.class, ConversationTestStores.class})
public class MaterialFlowStores {

    /** Where the clock starts; each test sets it again before it begins. */
    public static final Instant START = Instant.parse("2026-11-21T12:00:00Z");

    @Bean
    @Primary
    MutableClock mutableClock() {
        return new MutableClock(START);
    }

    @Bean
    @Primary
    DataKeyStore inMemoryDataKeys() {
        return new InMemoryDataKeyStore();
    }

    @Bean
    @Primary
    AccountStore inMemoryAccounts() {
        return new InMemoryAccountStore();
    }

    @Bean
    @Primary
    SignInAttemptStore inMemoryAttempts() {
        return new InMemorySignInAttemptStore();
    }

    @Bean
    @Primary
    AccountConfirmationStore inMemoryConfirmations() {
        return new InMemoryAccountConfirmationStore();
    }

    @Bean
    @Primary
    SignUpPendingStore inMemoryPendings(MutableClock clock) {
        return new InMemorySignUpPendingStore(clock);
    }

    @Bean
    @Primary
    GuardStore inMemoryGuard(MutableClock clock) {
        return new InMemoryGuardStore(clock);
    }

    @Bean
    @Primary
    SessionStore inMemorySessions(MutableClock clock) {
        return new InMemorySessionStore(clock);
    }

    @Bean
    @Primary
    AuditStore inMemoryAudit() {
        return new InMemoryAuditStore();
    }
}
