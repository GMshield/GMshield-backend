package io.github.gmshield.conversations.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * V77 on rows that exist before it, on a fresh schema of the test-mode PostgreSQL (postgres:5432) with no application
 * started. Migrated to V76, given two owners' conversations written without the summary columns, then migrated to the
 * latest: every existing conversation has no summary and epoch 0, and so has one inserted afterwards without the
 * columns, as the previous release inserts one; a full-row style update that names none of them (the previous
 * release's rename) leaves a stored summary as it is; the summary and its pointer are set and cleared together; and the
 * summary goes with its row.
 */
class ConversationSummaryMigrationTest {

    private static final String SCHEMA = "v77_migration_test";
    private static final UUID OWNER_A = UUID.fromString("0190a0b0-0000-7000-8000-0000000000a7");
    private static final UUID OWNER_B = UUID.fromString("0190a0b0-0000-7000-8000-0000000000b7");
    private static final String SUMMARY = "select summary, summary_through_turn_id, summary_through_at, summary_epoch"
            + " from " + SCHEMA + ".conversation where id = ?";

    private final DriverManagerDataSource dataSource =
            new DriverManagerDataSource("jdbc:postgresql://postgres:5432/gmshield", "gmshield", "gmshield-test-mode");
    private JdbcClient jdbc;

    @BeforeEach
    void freshSchema() {
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("drop schema if exists " + SCHEMA + " cascade").update();
    }

    @AfterEach
    void dropSchema() {
        jdbc.sql("drop schema if exists " + SCHEMA + " cascade").update();
    }

    @Test
    void v77LeavesEveryExistingConversationWithoutASummaryAndKeepsTheSummaryAndItsPointerTogether() {
        flyway().target("76").load().migrate();
        UUID existingA = conversation(OWNER_A, campaign(OWNER_A, system(OWNER_A)));
        UUID campaignB = campaign(OWNER_B, system(OWNER_B));
        UUID existingB = conversation(OWNER_B, campaignB);

        flyway().load().migrate();

        // Existing rows, and one the previous release inserts afterwards: no summary, epoch 0.
        UUID later = conversation(OWNER_B, campaignB);
        for (UUID conversation : new UUID[] {existingA, existingB, later}) {
            Map<String, Object> row = jdbc.sql(SUMMARY).param(conversation).query().singleRow();
            assertThat(row.get("summary")).isNull();
            assertThat(row.get("summary_through_turn_id")).isNull();
            assertThat(row.get("summary_through_at")).isNull();
            assertThat(row).containsEntry("summary_epoch", 0L);
        }
        // A summary with its pointer; the previous release's rename (name and version only) leaves it as it is.
        UUID turn = UUID.randomUUID();
        Timestamp at = Timestamp.from(Instant.parse("2026-12-12T10:00:00Z"));
        jdbc.sql("update " + SCHEMA + ".conversation set summary = ?, summary_through_turn_id = ?,"
                        + " summary_through_at = ?, summary_epoch = summary_epoch + 1 where id = ?")
                .params(new byte[] {9, 9}, turn, at, existingA).update();
        jdbc.sql("update " + SCHEMA + ".conversation set name = ?, version = version + 1 where id = ?")
                .params(new byte[] {4}, existingA).update();
        Map<String, Object> stored = jdbc.sql(SUMMARY).param(existingA).query().singleRow();
        assertThat((byte[]) stored.get("summary")).containsExactly(9, 9);
        assertThat(stored).containsEntry("summary_through_turn_id", turn).containsEntry("summary_epoch", 1L);
        // Set and cleared together only.
        assertThatThrownBy(() -> jdbc.sql("update " + SCHEMA + ".conversation set summary = ? where id = ?")
                .params(new byte[] {1}, existingB).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("update " + SCHEMA + ".conversation set summary_through_turn_id = null"
                + " where id = ?").param(existingA).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("update " + SCHEMA + ".conversation set summary_through_at = null"
                + " where id = ?").param(existingA).update()).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.sql("update " + SCHEMA + ".conversation set summary = null, summary_through_turn_id = null,"
                + " summary_through_at = null where id = ?").param(existingA).update();
        assertThat(jdbc.sql(SUMMARY).param(existingA).query().singleRow().get("summary")).isNull();
        // The pointer references no row: the summary goes with its conversation, whatever its turns.
        jdbc.sql("update " + SCHEMA + ".conversation set summary = ?, summary_through_turn_id = ?,"
                + " summary_through_at = ? where id = ?").params(new byte[] {7}, turn, at, later).update();
        assertThat(jdbc.sql("delete from " + SCHEMA + ".conversation where id = ?").param(later).update()).isOne();
    }

    private FluentConfiguration flyway() {
        return Flyway.configure().dataSource(dataSource).schemas(SCHEMA).defaultSchema(SCHEMA).createSchemas(true)
                .locations("classpath:db/migration");
    }

    private UUID system(UUID owner) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into " + SCHEMA + ".system (id, owner_id, name, name_fingerprint) values (?, ?, ?, ?)")
                .params(id, owner, new byte[] {1}, id.toString().getBytes(StandardCharsets.UTF_8)).update();
        return id;
    }

    private UUID campaign(UUID owner, UUID system) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into " + SCHEMA + ".campaign (id, owner_id, system_id, name, name_fingerprint)"
                        + " values (?, ?, ?, ?, ?)")
                .params(id, owner, system, new byte[] {2}, id.toString().getBytes(StandardCharsets.UTF_8)).update();
        return id;
    }

    /** A conversation as the previous release inserts it: none of V77's columns. */
    private UUID conversation(UUID owner, UUID campaign) {
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.sql("insert into " + SCHEMA + ".conversation (id, owner_id, campaign_id, area, version, created_at,"
                        + " last_asked_at) values (?, ?, ?, 'questions', 0, ?, ?)")
                .params(id, owner, campaign, now, now).update();
        return id;
    }
}
