package io.github.gmshield.conversations.data;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.accounts.service.TestAccounts;
import io.github.gmshield.conversations.service.Area;
import io.github.gmshield.conversations.service.Conversations;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.TestLibraries;
import io.github.gmshield.shared.service.OwnerContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Story 3.10 part B on PostgreSQL: only the store's bulk updates write {@code conversation.state} and
 * {@code last_asked_at}. A rename whose entity was loaded before a delete (and a question) committed on another
 * connection flushes its name and version only: the row stays {@code deleting}, with the newer {@code last_asked_at}.
 *
 * <p>Story 3.11 on PostgreSQL: only the store's bulk updates write {@code turn.dismissed_at}. A stop whose turn was
 * loaded before a dismissal committed on another connection flushes its {@code stopped_at} only: the turn keeps both.
 *
 * <p>Story 3.12 on PostgreSQL: the same for {@code turn.bookmarked_at}, written by the store's bulk updates only.
 *
 * <p>V77 on PostgreSQL: only the store's bulk updates write a conversation's summary, pointer and epoch. A rename
 * loaded before a summary committed keeps it; a summary is stored only on the epoch it was read at (a dismissal
 * committed meanwhile, or a repeated report, changes nothing); a turn at or before the pointer clears it; another owner
 * neither reads nor writes it.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false",
    "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-deletion-it"})
@ActiveProfiles("test-mode")
class ConversationStateIntegrationTest {

    private static final String STOPPED_AT = "select stopped_at from turn where id = ?";
    private static final String DISMISSED_AT = "select dismissed_at from turn where id = ?";
    private static final String BOOKMARKED_AT = "select bookmarked_at from turn where id = ?";

    @Autowired
    private Accounts accounts;
    @Autowired
    private Library library;
    @Autowired
    private Conversations conversations;
    @Autowired
    private ConversationStore store;
    @Autowired
    private EntityManagerFactory entities;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void aRenameLoadedBeforeADeleteCommittedKeepsTheRowDeletingAndItsLastQuestionTime() {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID campaign = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            TestLibraries.starter(library, Language.PT_BR);
            return library.currentCampaign().orElseThrow().id();
        }));
        UUID conversation = OwnerContext.callAs(owner, () -> conversations.ask(campaign, "Quanto dano?", null,
                Area.QUESTIONS)).conversationId();
        OffsetDateTime later = OffsetDateTime.now().plusMinutes(5).truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(entities);
            // The rename's transaction holds the row as it was: ready, at version 0.
            ConversationEntity loaded = em.createQuery("select c from Conversation c where c.id = :id",
                    ConversationEntity.class).setParameter("id", conversation).getSingleResult();
            // Another connection commits the delete's mark and a question's time.
            other.executeWithoutResult(moved -> {
                assertThat(store.markDeleting(conversation)).isTrue();
                jdbc.sql("update conversation set last_asked_at = ? where id = ?").params(later, conversation)
                        .update();
            });
            loaded.rename(new byte[] {1, 2, 3});
            em.flush();
            return null;
        }));

        Map<String, Object> row = jdbc.sql("select state, version, last_asked_at, name from conversation where id = ?")
                .param(conversation).query().singleRow();
        assertThat(row).containsEntry("state", "deleting").containsEntry("version", 1L);
        assertThat(row.get("name")).isNotNull();
        assertThat(jdbc.sql("select last_asked_at from conversation where id = ?").param(conversation)
                .query(OffsetDateTime.class).single().toInstant()).isEqualTo(later.toInstant());
    }

    @Test
    void aStopLoadedBeforeADismissalCommittedKeepsTheDismissalAndTheStop() {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID campaign = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            TestLibraries.starter(library, Language.PT_BR);
            return library.currentCampaign().orElseThrow().id();
        }));
        UUID turn = OwnerContext.callAs(owner, () -> conversations.ask(campaign, "Quanto dano?", null,
                Area.QUESTIONS)).turnId();
        Instant dismissedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant stoppedAt = dismissedAt.plusSeconds(1);
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(entities);
            // The stop's transaction holds the turn as it was: shown, not stopped.
            TurnEntity loaded = em.createQuery("select t from Turn t where t.id = :id", TurnEntity.class)
                    .setParameter("id", turn).getSingleResult();
            assertThat(loaded.row(java.util.Set.of()).dismissedAt()).isNull();
            // Another connection commits the GM's dismissal.
            other.executeWithoutResult(moved -> assertThat(store.markDismissed(turn, dismissedAt)).isTrue());
            // The stop flushes the entity it holds, whose dismissed_at is still null in memory.
            assertThat(store.markStopped(turn, stoppedAt)).isTrue();
            return null;
        }));

        assertThat(turnTime(turn, STOPPED_AT)).isEqualTo(stoppedAt);
        assertThat(turnTime(turn, DISMISSED_AT)).isEqualTo(dismissedAt);

        // And the other way round: an undo's bulk update leaves the stop as it is.
        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status ->
                store.clearDismissed(turn)));
        assertThat(turnTime(turn, DISMISSED_AT)).isNull();
        assertThat(turnTime(turn, STOPPED_AT)).isEqualTo(stoppedAt);
    }

    @Test
    void aStopLoadedBeforeABookmarkCommittedKeepsTheBookmarkAndTheStop() {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID campaign = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            TestLibraries.starter(library, Language.PT_BR);
            return library.currentCampaign().orElseThrow().id();
        }));
        UUID turn = OwnerContext.callAs(owner, () -> conversations.ask(campaign, "Quanto dano?", null,
                Area.QUESTIONS)).turnId();
        Instant bookmarkedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant stoppedAt = bookmarkedAt.plusSeconds(1);
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(entities);
            TurnEntity loaded = em.createQuery("select t from Turn t where t.id = :id", TurnEntity.class)
                    .setParameter("id", turn).getSingleResult();
            assertThat(loaded.row(java.util.Set.of()).bookmarkedAt()).isNull();
            // Another connection commits a bookmark (the store's bulk update, whatever the turn's state).
            other.executeWithoutResult(moved -> assertThat(store.markBookmarked(turn, bookmarkedAt)).isTrue());
            // The stop flushes the entity it holds, whose bookmarked_at is still null in memory.
            assertThat(store.markStopped(turn, stoppedAt)).isTrue();
            return null;
        }));

        assertThat(turnTime(turn, STOPPED_AT)).isEqualTo(stoppedAt);
        assertThat(turnTime(turn, BOOKMARKED_AT)).isEqualTo(bookmarkedAt);
        // A second mark keeps the first time; the clear leaves the stop as it is.
        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status ->
                assertThat(store.markBookmarked(turn, stoppedAt)).isFalse()));
        assertThat(turnTime(turn, BOOKMARKED_AT)).isEqualTo(bookmarkedAt);
        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status ->
                store.clearBookmarked(turn)));
        assertThat(turnTime(turn, BOOKMARKED_AT)).isNull();
        assertThat(turnTime(turn, STOPPED_AT)).isEqualTo(stoppedAt);
    }

    @Test
    void aRenameLoadedBeforeASummaryCommittedKeepsTheSummaryAndTheSummaryNeverRaisesTheVersion() {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID campaign = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            TestLibraries.starter(library, Language.PT_BR);
            return library.currentCampaign().orElseThrow().id();
        }));
        Conversations.Asked asked = OwnerContext.callAs(owner, () -> conversations.ask(campaign, "Quanto dano?", null,
                Area.QUESTIONS));
        UUID conversation = asked.conversationId();
        Instant at = Instant.now().truncatedTo(ChronoUnit.MICROS);
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(entities);
            // The rename's transaction holds the row as it was: no summary, epoch 0.
            ConversationEntity loaded = em.createQuery("select c from Conversation c where c.id = :id",
                    ConversationEntity.class).setParameter("id", conversation).getSingleResult();
            // Another connection commits a job's summary.
            other.executeWithoutResult(moved -> assertThat(store.storeSummary(conversation, 0, new byte[] {5, 6},
                    asked.turnId(), at)).isTrue());
            // Read in this transaction after it: the committed row, not the entity loaded before.
            assertThat(store.summaryOf(conversation).orElseThrow().epoch()).isEqualTo(1);
            loaded.rename(new byte[] {1, 2, 3});
            em.flush();
            return null;
        }));

        Map<String, Object> row = jdbc.sql("select version, name, summary, summary_through_turn_id, summary_epoch"
                + " from conversation where id = ?").param(conversation).query().singleRow();
        assertThat(row).containsEntry("version", 1L).containsEntry("summary_epoch", 1L)
                .containsEntry("summary_through_turn_id", asked.turnId());
        assertThat((byte[]) row.get("summary")).containsExactly(5, 6);
        assertThat(row.get("name")).isNotNull();
        SummaryRow stored = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status ->
                store.summaryOf(conversation).orElseThrow()));
        assertThat(stored.throughAt()).isEqualTo(at);
        assertThat(stored.present()).isTrue();
    }

    @Test
    void aSummaryWhoseEpochMovedIsNotStoredAndAnotherOwnerNeverReadsOrWritesIt() {
        UUID owner = TestAccounts.ordinary(accounts);
        UUID campaign = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            TestLibraries.starter(library, Language.PT_BR);
            return library.currentCampaign().orElseThrow().id();
        }));
        Conversations.Asked asked = OwnerContext.callAs(owner, () -> conversations.ask(campaign, "Quanto dano?", null,
                Area.QUESTIONS));
        UUID conversation = asked.conversationId();
        Instant turnAt = jdbc.sql("select created_at from turn where id = ?").param(asked.turnId())
                .query(OffsetDateTime.class).single().toInstant();
        TransactionTemplate other = new TransactionTemplate(transactions);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        // A report read the epoch (0); a dismissal committed on another connection before it stored.
        Boolean stored = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            long epoch = store.summaryOf(conversation).orElseThrow().epoch();
            other.executeWithoutResult(moved -> assertThat(store.summaryTurnChanged(conversation, turnAt)).isFalse());
            return store.storeSummary(conversation, epoch, new byte[] {5}, asked.turnId(), turnAt);
        }));
        assertThat(stored).isFalse();
        assertThat(epochOf(conversation)).isEqualTo(1);
        assertThat(jdbc.sql("select summary from conversation where id = ?").param(conversation).query(byte[].class)
                .list().getFirst()).isNull();

        // Stored on the current epoch, once: a repeated report changes nothing.
        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            assertThat(store.storeSummary(conversation, 1, new byte[] {5}, asked.turnId(), turnAt)).isTrue();
            assertThat(store.storeSummary(conversation, 1, new byte[] {6}, asked.turnId(), turnAt)).isFalse();
            return null;
        }));
        assertThat(epochOf(conversation)).isEqualTo(2);
        // A turn after the pointer moves the epoch only; one at or before it clears the summary.
        OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions).execute(status -> {
            assertThat(store.summaryTurnChanged(conversation, turnAt.plusSeconds(1))).isFalse();
            assertThat(store.summaryOf(conversation).orElseThrow().present()).isTrue();
            assertThat(store.summaryTurnChanged(conversation, turnAt)).isTrue();
            assertThat(store.summaryOf(conversation).orElseThrow()).isEqualTo(SummaryRow.none(4));
            return null;
        }));
        // Another owner: not read, not written.
        UUID stranger = TestAccounts.ordinary(accounts);
        OwnerContext.callAs(stranger, () -> new TransactionTemplate(transactions).execute(status -> {
            assertThat(store.summaryOf(conversation)).isEmpty();
            assertThat(store.storeSummary(conversation, 4, new byte[] {7}, asked.turnId(), turnAt)).isFalse();
            assertThat(store.summaryTurnChanged(conversation, turnAt)).isFalse();
            assertThat(store.shownTurnsFrom(conversation, Instant.EPOCH, 0, 10)).isEmpty();
            return null;
        }));
        assertThat(epochOf(conversation)).isEqualTo(4);
        java.util.List<TurnRow> shown = OwnerContext.callAs(owner, () -> new TransactionTemplate(transactions)
                .execute(status -> store.shownTurnsFrom(conversation, turnAt, 0, 10)));
        assertThat(shown).extracting(TurnRow::id).containsExactly(asked.turnId());
    }

    private long epochOf(UUID conversation) {
        return jdbc.sql("select summary_epoch from conversation where id = ?").param(conversation).query(Long.class)
                .single();
    }

    /** The turn's time read by {@code query} (one of those above), or null. */
    private Instant turnTime(UUID turn, String query) {
        OffsetDateTime time = jdbc.sql(query).param(turn).query(OffsetDateTime.class).list().getFirst();
        return time == null ? null : time.toInstant();
    }
}
