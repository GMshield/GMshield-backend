package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.administration.service.AuditReads;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.library.service.Language;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The first administrator on PostgreSQL and Redis (Story 9.1, test mode): the confirmation of its address grants it in
 * one transaction with its entry, and of starts at the same time, for two addresses, one grants once.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false"})
@ActiveProfiles("test-mode")
class FirstAdministratorIntegrationTest {

    /** A low-entropy phrase, so Gitleaks reads no secret. */
    private static final String PHRASE = "aaaa bbbb cccc";
    private static final Pattern LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");

    @Autowired
    private SignUp signUp;
    @Autowired
    private Sessions sessions;
    @Autowired
    private Accounts accounts;
    @Autowired
    private AuditLog audit;
    @Autowired
    private AuditReads reads;
    @Autowired
    private MailStandIn outbox;
    @Autowired
    private ObjectProvider<PlatformTransactionManager> transactions;
    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void nobodyIsAnAdministrator() {
        jdbc.sql("delete from account where tier = 'allowlisted'").update();
    }

    @Test
    void theGrantIsOneChangeWithItsEntryAndASecondStartAddsNothing() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Account account = confirmed("adm_" + suffix);
        String address = "ADM_" + suffix + "@Example.test";

        first(address).grantAtStart();
        first(address).grantAtStart();

        Account after = accounts.byId(account.id()).orElseThrow();
        assertThat(after.administrator()).isTrue();
        assertThat(after.sealVersion()).isEqualTo(account.sealVersion() + 1);
        AuditReads.Page page = reads.page("account.allowlisted", "ADM_" + suffix, 0, 50);
        assertThat(page.total()).isOne();
        assertThat(page.items().getFirst().accountUsername()).isEqualTo("adm_" + suffix);
        assertThat(page.items().getFirst().actorUsername()).isNull();
        assertThat(page.items().getFirst().entry().details()).isEqualTo(java.util.Map.of("source", "installation"));
    }

    @Test
    void startsAtTheSameTimeGrantOnce() throws Exception {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            names.add("two_" + UUID.randomUUID().toString().substring(0, 8));
            confirmed(names.get(i));
        }
        long before = audit.page("account.allowlisted", null, 0, 1).total();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> starts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            FirstAdministrator start = first(names.get(i % 2) + "@example.test");
            starts.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                start.grantAtStart();
            }));
        }
        go.countDown();
        for (Thread start : starts) {
            start.join();
        }

        assertThat(accounts.allowlisted()).hasSize(1);
        assertThat(audit.page("account.allowlisted", null, 0, 1).total()).isEqualTo(before + 1);
    }

    private FirstAdministrator first(String address) {
        return new FirstAdministrator(address, accounts, audit, transactions);
    }

    private Account confirmed(String username) {
        String email = username + "@example.test";
        signUp.signUp(username, email, PHRASE, true, Language.PT_BR, null);
        Matcher link = LINK.matcher(outbox.latest(email).orElseThrow().text());
        assertThat(link.find()).isTrue();
        return sessions.account(signUp.confirm(link.group(1), PHRASE).token());
    }
}
