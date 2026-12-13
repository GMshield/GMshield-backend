package io.github.gmshield.accounts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.AccountDeletion;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.DeletionLedger;
import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.accounts.service.SignIn;
import io.github.gmshield.accounts.service.SignUp;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.artifacts.service.Artifacts;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.conversations.service.Conversations;
import io.github.gmshield.exports.service.DataExports;
import io.github.gmshield.jobs.service.JobClaims;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.Rolls;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.materials.service.Uploads;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import io.github.gmshield.vault.service.FileStore;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Story 8.7 part A on PostgreSQL and Redis (test mode), sharing the cached context of the deletion integration classes
 * (same properties, profile and files folder): V63's kind, a whole account deleted (a material with its files and a
 * running ingestion job, a conversation, an artifact, a stored roll, a ready export, a usage row) until no row of the
 * owner is left in any table with an {@code owner_id}, no file, session or key, and no account; a sign-up of the same
 * username and address right after the confirmation; the pass stopped and run again (no second index job), the index
 * job failing (a new one, and the key stays until one is done); the ledger's replay of a restored account (and the restore
 * check's look at it, Story 10.6 part B); and another
 * account untouched throughout. The worker is played through {@link JobClaims}.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class AccountDeletionIntegrationTest {

    /** Low-entropy phrases, so Gitleaks reads no secret. */
    private static final String PHRASE = "Aaaa bbbb ccc1";
    private static final Pattern CONFIRM_LINK = Pattern.compile("/confirm\\?token=([A-Za-z0-9_-]{43})");
    private static final String OWNED_TABLES = """
            select c.table_name from information_schema.columns c
            join information_schema.tables t on t.table_schema = c.table_schema and t.table_name = c.table_name
            where c.table_schema = current_schema() and c.column_name = 'owner_id' and t.table_type = 'BASE TABLE'
            order by c.table_name""";
    private static final int KIB = 1024;

    @Autowired
    private SignUp signUp;
    @Autowired
    private Sessions sessions;
    @Autowired
    private AccountDeletion accountDeletion;
    @Autowired
    private Accounts accounts;
    @Autowired
    private AuditLog audit;
    @Autowired
    private ObjectProvider<PlatformTransactionManager> transactions;
    @Autowired
    private DeletionLedger ledger;
    @Autowired
    private SystemDeletion deletion;
    @Autowired
    private MailStandIn outbox;
    @Autowired
    private Library library;
    @Autowired
    private Uploads uploads;
    @Autowired
    private Conversations conversations;
    @Autowired
    private Artifacts artifacts;
    @Autowired
    private Rolls rolls;
    @Autowired
    private DataExports exports;
    @Autowired
    private JobClaims claims;
    @Autowired
    private FileStore files;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private StringRedisTemplate redis;
    @Value("${gmshield.files.dir}")
    private Path filesDir;

    /** A signed-up, confirmed account: its id, username, address and the session its confirmation started. */
    private record Signed(UUID id, String username, String email, String session) {
    }

    @BeforeEach
    void freeTheIngestionLane() {
        // One ingestion job at a time: whatever another test left offered or running would hold this test's jobs back.
        jdbc.sql("update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null"
                + " where lane = 'ingestion' and state in ('waiting', 'offered', 'running')").update();
    }

    @Test
    void theDeletionKindIsAccountAndNoOtherNewKindIsAllowed() {
        UUID owner = Ids.newId();
        jdbc.sql("insert into deletion (id, owner_id, kind, target_id, not_before, created_at) values (?, ?, 'account', ?,"
                + " now(), now())").params(Ids.newId(), owner, owner).update();
        assertThatThrownBy(() -> jdbc.sql("insert into deletion (id, owner_id, kind, target_id, not_before, created_at)"
                + " values (?, ?, 'owner', ?, now(), now())").params(Ids.newId(), owner, owner).update())
                .hasMessageContaining("deletion_kind_check");
        jdbc.sql("delete from deletion where owner_id = ?").param(owner).update();
    }

    @Test
    void aDeletedAccountLeavesNoRowFileSessionJobKeyOrAccountAndItsNamesAreFreeAtOnce() throws Exception {
        Signed a = signed("del");
        Signed b = signed("keep");
        Map<String, Long> bBefore = ownedRows(b.id());
        UUID campaign = as(a.id(), () -> library.currentCampaign().orElseThrow().id());
        UUID system = as(a.id(), () -> library.currentCampaign().orElseThrow().system().id());
        // A running ingestion job of a material with its files, a conversation, an artifact, a roll, a ready export
        // and a usage row.
        Completed material = completed(a.id(), new Uploads.Details("rulebook", "pt-BR", campaign.toString(),
                (String) null));
        JobClaims.Claim running = claims.claim(material.jobId());
        as(a.id(), () -> conversations.ask(campaign, "Quanto dano?"));
        UUID artifact = as(a.id(), () -> artifacts.create(campaign,
                new Artifacts.Written("item", "Arco", List.of(), "Teixo"))).orElseThrow().id();
        UUID shield = jdbc.sql("select id from shield where owner_id = ? limit 1").param(a.id()).query(UUID.class)
                .single();
        as(a.id(), () -> rolls.keep(campaign, shield, UUID.randomUUID(), "1d20", List.of(7), "Teste",
                Instant.now().minusSeconds(60))).orElseThrow();
        // The artifact shared into the owner's other campaign (shares stay within one owner): the share goes too.
        UUID otherCampaign = as(a.id(), () -> library.createCampaign(system, "Mesa de quinta")).orElseThrow().id();
        as(a.id(), () -> artifacts.share(campaign, artifact, List.of(otherCampaign))).orElseThrow();
        assertThat(count("artifact_share", a.id())).isOne();
        as(a.id(), () -> artifacts.setSystemWide(campaign, artifact, true)).orElseThrow();
        assertThat(count("artifact_system_scope", a.id())).isOne();
        UUID export = as(a.id(), () -> exports.request(Language.PT_BR)).id();
        assertThat(exports.run(a.id(), export)).isTrue();
        jdbc.sql("insert into model_call_usage (call_id, owner_id, job_id, provider, model, tier, input_tokens,"
                + " cache_read, cache_write, output_tokens, reasoning, created_at) values (?, ?, ?, 'azure-openai',"
                + " 'm', 'full', 1, 0, 0, 1, 0, now())").params(Ids.newId(), a.id(), material.jobId()).update();
        jdbc.sql("insert into account_usage_lock (owner_id) values (?) on conflict do nothing").param(a.id()).update();
        jdbc.sql("insert into account_day_questions (owner_id, day, questions) values (?, date '2001-01-01', 7)")
                .param(a.id()).update();
        jdbc.sql("insert into version_pages (version_id, owner_id, month, pages) values (?, ?, date '2001-01-01', 7)")
                .params(Ids.newId(), a.id()).update();
        jdbc.sql("insert into account_month_cost (owner_id, month, cost_nanos) values (?, date '2001-01-01', 7)")
                .param(a.id()).update();
        jdbc.sql("insert into installation_month_cost (month, cost_nanos) values (date '2001-01-01', 7)"
                + " on conflict (month) do update set cost_nanos = 7").update();
        // An extracted record of the material's version with its passage link, and a proposal from that version.
        extractedRecordAndProposal(a.id(), system, material);
        assertThat(count("record_passage", a.id())).isOne();
        assertThat(count("proposal", a.id())).isOne();
        Account account = sessions.freshAccount(a.session(), Duration.ofMinutes(10));
        SystemDeletion.AccountCounts counts = as(a.id(), () -> accountDeletion.counts());
        assertThat(counts).isEqualTo(new SystemDeletion.AccountCounts(1, 2, 1, 1, 1, 1));

        accountDeletion.delete(account);

        assertThat(jdbc.sql("select state from account where id = ?").param(a.id()).query(String.class).single())
                .isEqualTo("deleting");
        assertThat(redis.opsForSet().members("gmshield:session:account:" + a.id())).isNullOrEmpty();
        assertCode(() -> sessions.account(a.session()), "session.required");
        assertThat(ledger.entries()).contains(new DeletionLedger.Entry(a.id(), true));
        assertThat(jdbc.sql("select count(*) from audit_entry where account_id = ? and action = ?")
                .params(a.id(), "account.deletion_requested").query(Long.class).single()).isOne();
        assertThat(jobState(material.jobId())).isEqualTo("cancelled");
        // Sign-up again, at once: the same username and address make a new account.
        Account again = signUp.signUp(a.username(), a.email(), PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        assertThat(again.id()).isNotEqualTo(a.id());

        UUID deletionId = deletionOf(a.id());
        // The running claim: the pass waits for it to lapse, and nothing goes meanwhile.
        assertThat(notBefore(deletionId)).isEqualTo(running.lapsesAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        assertThat(deletion.run(a.id(), deletionId)).isFalse();
        assertThat(count("material", a.id())).isOne();
        due(deletionId);

        // The first pass removes every module's rows and starts one index removal, then waits for it.
        assertThat(deletion.run(a.id(), deletionId)).isFalse();
        List<UUID> indexJobs = ownerRemovals(a.id());
        assertThat(indexJobs).hasSize(1);
        assertThat(count("material", a.id())).isZero();
        assertThat(count("record", a.id())).isZero();
        assertThat(count("data_export", a.id())).isZero();
        assertThat(count("model_call_usage", a.id())).isZero();
        assertThat(count("account_month_cost", a.id())).isZero();
        assertThat(count("account_usage_lock", a.id())).isZero();
        assertThat(count("account_day_questions", a.id())).isZero();
        assertThat(count("version_pages", a.id())).isZero();
        // The installation's total keeps the money (Story 9.2).
        assertThat(jdbc.sql("select cost_nanos from installation_month_cost where month = date '2001-01-01'")
                .query(Long.class).single()).isEqualTo(7);
        assertThat(count("vault_data_key", a.id())).isOne();
        assertThat(count("job", a.id())).isOne();
        // Stopped and run again (a restart): no second job while the first has not ended.
        due(deletionId);
        assertThat(deletion.run(a.id(), deletionId)).isFalse();
        assertThat(ownerRemovals(a.id())).isEqualTo(indexJobs);

        // The worker fails it for good (Qdrant down for every attempt): the next pass starts another; the key stays.
        JobClaims.Claim failing = claim(indexJobs.getFirst());
        assertThat(failing.input().path("owner").asString()).isEqualTo(a.id().toString());
        claims.report(failing.jobId(), failing.claimId(), failing.grant(), "failed", "index.store_unavailable", false,
                null);
        due(deletionId);
        assertThat(deletion.run(a.id(), deletionId)).isFalse();
        List<UUID> retried = ownerRemovals(a.id());
        assertThat(retried).hasSize(2);
        assertThat(count("vault_data_key", a.id())).isOne();

        // Done: the next pass removes the rest, the files, the key and the account.
        UUID second = retried.stream().filter(id -> !id.equals(indexJobs.getFirst())).findFirst().orElseThrow();
        JobClaims.Claim done = claim(second);
        claims.report(done.jobId(), done.claimId(), done.grant(), "done", null, JsonNodeFactory.instance.objectNode());
        due(deletionId);
        assertThat(deletion.run(a.id(), deletionId)).isTrue();

        Map<String, Long> left = ownedRows(a.id());
        assertThat(left).as("rows of the deleted owner").allSatisfy((table, rows) -> assertThat(rows).as(table).isZero());
        assertThat(jdbc.sql("select count(*) from account where id = ?").param(a.id()).query(Long.class).single())
                .isZero();
        assertThat(Files.exists(filesDir.resolve(a.id().toString()))).isFalse();
        assertThat(redis.keys("gmshield:session:account:" + a.id())).isEmpty();
        // Audit entries hold ids only: they stay.
        assertThat(jdbc.sql("select count(*) from audit_entry where account_id = ?").param(a.id()).query(Long.class)
                .single()).isPositive();
        // The other account is untouched, its session still works, and the new account is there.
        assertThat(ownedRows(b.id())).isEqualTo(bBefore);
        assertThat(sessions.account(b.session()).id()).isEqualTo(b.id());
        assertThat(jdbc.sql("select state from account where id = ?").param(again.id()).query(String.class).single())
                .isEqualTo("unconfirmed");
    }

    @Test
    void theLedgerDeletesARestoredAccountAgainAndSkipsOneWhoseConfirmationNeverCommitted() throws Exception {
        Signed restored = signed("rest");
        Signed rolledBack = signed("roll");
        ledger.pending(restored.id(), Instant.now());
        ledger.confirmed(restored.id(), Instant.now());
        ledger.pending(rolledBack.id(), Instant.now());
        // The restore check (Story 10.6 part B) finds the confirmed account still active before the replay.
        assertThat(accountDeletion.ledgerApplied().notApplied()).contains(restored.id()).doesNotContain(rolledBack.id());

        assertThat(accountDeletion.replay()).isGreaterThanOrEqualTo(1);
        assertThat(accountDeletion.ledgerApplied().notApplied()).doesNotContain(restored.id(), rolledBack.id());

        assertThat(jdbc.sql("select state from account where id = ?").param(restored.id()).query(String.class)
                .single()).isEqualTo("deleting");
        assertCode(() -> sessions.account(restored.session()), "session.required");
        assertThat(jdbc.sql("select state from account where id = ?").param(rolledBack.id()).query(String.class)
                .single()).isEqualTo("active");
        assertThat(sessions.account(rolledBack.session()).id()).isEqualTo(rolledBack.id());
        assertThat(jdbc.sql("select count(*) from audit_entry where account_id = ? and action = ?")
                .params(restored.id(), "account.deletion_replayed").query(Long.class).single()).isOne();
        // A second replay changes nothing: the account is deleting already.
        assertThat(accountDeletion.replay()).isZero();

        UUID deletionId = deletionOf(restored.id());
        assertThat(deletion.run(restored.id(), deletionId)).isFalse();
        JobClaims.Claim done = claim(ownerRemovals(restored.id()).getFirst());
        claims.report(done.jobId(), done.claimId(), done.grant(), "done", null, JsonNodeFactory.instance.objectNode());
        due(deletionId);
        assertThat(deletion.run(restored.id(), deletionId)).isTrue();
        assertThat(ownedRows(restored.id())).allSatisfy((table, rows) -> assertThat(rows).as(table).isZero());
        assertThat(jdbc.sql("select count(*) from account where id = ?").param(restored.id()).query(Long.class)
                .single()).isZero();
        // Gone: a later replay finds nothing to do.
        assertThat(accountDeletion.replay()).isZero();
        // The restore check counts the confirmed line of an account gone from the copy, and finds it applied.
        AccountDeletion.LedgerCheck goneCheck = accountDeletion.ledgerApplied();
        assertThat(goneCheck.notApplied()).doesNotContain(restored.id());
        assertThat(ledger.entries()).contains(new DeletionLedger.Entry(restored.id(), true));
        assertThat(goneCheck.confirmed()).isEqualTo((int) ledger.entries().stream()
                .filter(DeletionLedger.Entry::confirmed).count());

        // A pending line alone whose account is gone (its confirmation committed, the confirmed line was lost): the
        // replay adds the confirmed line.
        UUID gone = Ids.newId();
        ledger.pending(gone, Instant.now());
        assertThat(ledger.entries()).contains(new DeletionLedger.Entry(gone, false));
        assertThat(accountDeletion.replay()).isZero();
        assertThat(ledger.entries()).contains(new DeletionLedger.Entry(gone, true));
    }

    @Test
    void anAdministratorsDeletionRemovesTheTargetsRowsAndNoOneElses() throws Exception {
        Signed target = signed("tgt");
        Signed other = signed("oth");
        Signed actor = signed("adm");
        TestAccounts.allowlist(accounts, actor.id());
        try {
            completed(target.id(), new Uploads.Details("rulebook", "pt-BR", as(target.id(),
                    () -> library.currentCampaign().orElseThrow().id()).toString(), (String) null));
            Map<String, Long> otherBefore = ownedRows(other.id());
            Map<String, Long> actorBefore = ownedRows(actor.id());

            // The ledger of a failing disk: nothing changes.
            DeletionLedger failing = mock(DeletionLedger.class);
            doThrow(new IllegalStateException("no disk")).when(failing).pending(any(), any());
            Map<String, Long> targetBefore = ownedRows(target.id());
            AccountDeletion broken = TestAccounts.deletion(accounts, sessions, audit, deletion, failing, transactions);
            assertThatThrownBy(() -> broken.deleteBy(actor.id(), target.id())).isInstanceOf(IllegalStateException.class);
            assertThat(ownedRows(target.id())).isEqualTo(targetBefore);
            assertThat(sessions.account(target.session()).id()).isEqualTo(target.id());

            accountDeletion.deleteBy(actor.id(), target.id());

            assertCode(() -> sessions.account(target.session()), "session.required");
            assertThat(jdbc.sql("select actor_id from audit_entry where account_id = ? and action = ?")
                    .params(target.id(), "account.deletion_requested").query(UUID.class).list())
                    .containsExactly(actor.id());
            UUID deletionId = deletionOf(target.id());
            due(deletionId);
            assertThat(deletion.run(target.id(), deletionId)).isFalse();
            JobClaims.Claim done = claim(ownerRemovals(target.id()).getFirst());
            claims.report(done.jobId(), done.claimId(), done.grant(), "done", null,
                    JsonNodeFactory.instance.objectNode());
            due(deletionId);
            assertThat(deletion.run(target.id(), deletionId)).isTrue();

            assertThat(ownedRows(target.id())).allSatisfy((table, rows) -> assertThat(rows).as(table).isZero());
            assertThat(jdbc.sql("select count(*) from account where id = ?").param(target.id()).query(Long.class)
                    .single()).isZero();
            assertThat(ownedRows(other.id())).isEqualTo(otherBefore);
            assertThat(ownedRows(actor.id())).isEqualTo(actorBefore);
            assertThat(sessions.account(other.session()).id()).isEqualTo(other.id());
        } finally {
            // An administrator left behind would change what the first-administrator tests find.
            jdbc.sql("delete from account where id = ?").param(actor.id()).update();
        }
    }

    // --- helpers

    private record Completed(UUID materialId, UUID versionId, UUID uploadId, UUID jobId) {
    }

    private Signed signed(String prefix) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "it-" + prefix + "-" + suffix + "@example.test";
        String username = prefix + "_" + suffix;
        signUp.signUp(username, email, PHRASE, true, SignIn.TERMS_VERSION, Language.PT_BR, null);
        Sessions.Grant confirmed = signUp.confirm(link(email), PHRASE);
        UUID id = sessions.account(confirmed.token()).id();
        // Story 10.5: no starter library at sign-up; the system and campaign the first-run guidance creates.
        OwnerContext.runAs(id, () -> TestLibraries.starter(library, Language.PT_BR));
        return new Signed(id, username, email, confirmed.token());
    }

    private String link(String email) {
        Matcher link = CONFIRM_LINK.matcher(outbox.latest(email).orElseThrow().text());
        assertThat(link.find()).isTrue();
        return link.group(1);
    }

    /** A verified PDF with its details: its version is waiting, its first step offered. */
    private Completed completed(UUID owner, Uploads.Details details) throws Exception {
        byte[] content = pdf(5 * KIB);
        UUID id = as(owner, () -> uploads.create(content.length, "Livro.pdf", details)).uploadId();
        as(owner, () -> uploads.patch(id, 0, content.length, sha256(content), new ByteArrayInputStream(content)));
        Uploads.Completed done = as(owner, () -> uploads.complete(id, sha256(content)));
        UUID jobId = jdbc.sql("select job_id from ingestion_step where version_id = ?").param(done.versionId())
                .query(UUID.class).single();
        files.writePiece(owner, Ids.newId(), 0, content);
        return new Completed(done.materialId(), done.versionId(), id, jobId);
    }

    /**
     * An extracted record of the material's version linked to a passage of it, and a pending proposal from that version,
     * as ingestion and its records step store them (rows of {@code knowledge} that name {@code materials}' rows).
     */
    private void extractedRecordAndProposal(UUID owner, UUID system, Completed material) {
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        UUID passage = Ids.newId();
        UUID record = Ids.newId();
        jdbc.sql("insert into passage (id, owner_id, version_id, ordinal, page, text, place, created_at)"
                + " values (?, ?, ?, 0, 1, ?, ?, now())").params(passage, owner, material.versionId(), bytes, bytes)
                .update();
        jdbc.sql("insert into record (id, owner_id, version_id, ordinal, first_page, type, name, fields, created_at)"
                + " values (?, ?, ?, 0, 1, 'spell', ?, ?, now())").params(record, owner, material.versionId(), bytes,
                bytes).update();
        jdbc.sql("insert into record_passage (owner_id, record_id, passage_id) values (?, ?, ?)")
                .params(owner, record, passage).update();
        jdbc.sql("insert into proposal (id, owner_id, system_id, material_id, version_id, kind, name, name_fingerprint,"
                + " examples, state, created_at) values (?, ?, ?, ?, ?, 'record_type', ?, ?, ?, 'pending', now())")
                .params(Ids.newId(), owner, system, material.materialId(), material.versionId(), bytes, bytes, bytes)
                .update();
    }

    /** Claims a job as the worker does, once it is offered (the ingestion lane is this test's). */
    private JobClaims.Claim claim(UUID jobId) {
        jdbc.sql("update job set state = 'offered', offered_at = now() where id = ? and state = 'waiting'")
                .param(jobId).update();
        return claims.claim(jobId);
    }

    /** Every table with an {@code owner_id} column, and how many rows of the owner it holds. */
    private Map<String, Long> ownedRows(UUID owner) {
        Map<String, Long> rows = new LinkedHashMap<>();
        for (String table : jdbc.sql(OWNED_TABLES).query(String.class).list()) {
            rows.put(table, jdbc.sql("select count(*) from \"" + table + "\" where owner_id = ?").param(owner)
                    .query(Long.class).single());
        }
        return rows;
    }

    private List<UUID> ownerRemovals(UUID owner) {
        return jdbc.sql("select id from job where owner_id = ? and kind = 'index.owner_removal' order by created_at, id")
                .param(owner).query(UUID.class).list();
    }

    private UUID deletionOf(UUID owner) {
        return jdbc.sql("select id from deletion where owner_id = ? and kind = 'account'").param(owner)
                .query(UUID.class).single();
    }

    private Instant notBefore(UUID deletionId) {
        return jdbc.sql("select not_before from deletion where id = ?").param(deletionId)
                .query(OffsetDateTime.class).single().toInstant();
    }

    /** The deletion is due now, as the clock reaching its not_before would make it. */
    private void due(UUID deletionId) {
        jdbc.sql("update deletion set not_before = ? where id = ?")
                .params(OffsetDateTime.now().minusSeconds(1), deletionId).update();
    }

    private long count(String table, UUID owner) {
        return jdbc.sql("select count(*) from \"" + table + "\" where owner_id = ?").param(owner).query(Long.class)
                .single();
    }

    private String jobState(UUID job) {
        return jdbc.sql("select state from job where id = ?").param(job).query(String.class).single();
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.problem().code()).isEqualTo(code));
    }

    private static <T> T as(UUID owner, Callable<T> work) throws Exception {
        return OwnerContext.callAs(owner, work::call);
    }

    private static byte[] sha256(byte[] content) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(content);
    }

    private static byte[] pdf(int size) {
        byte[] content = new byte[size];
        byte[] head = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(head, 0, content, 0, head.length);
        for (int i = head.length; i < size; i++) {
            content[i] = (byte) (i * 7 + (i >>> 9));
        }
        return content;
    }
}
