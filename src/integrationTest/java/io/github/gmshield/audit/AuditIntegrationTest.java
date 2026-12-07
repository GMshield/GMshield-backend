package io.github.gmshield.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.audit.service.AuditEntry;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.audit.service.AuditPage;
import io.github.gmshield.shared.service.Ids;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;

/**
 * Story 9.1 on PostgreSQL (test mode): the insert with and without an actor, the paged read with its filters, and
 * V64's refusals. Test mode's account is a superuser, which ignores revoked rights, so the refusals run as a
 * plain role that owns its schema and migrated it, as the application's account does in production.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false"})
@ActiveProfiles("test-mode")
class AuditIntegrationTest {

    private static final String PLAIN = "gm_audit_it";
    private static final String SCHEMA = "v64_audit_test";

    @Autowired
    private AuditLog audit;
    @Autowired
    private JdbcClient jdbc;

    @Test
    void entriesAreInsertedWithOrWithoutAnActorAndReadNewestFirst() {
        UUID account = Ids.newId();
        UUID actor = Ids.newId();
        AuditEntry first = audit.append("audit_it.first", account, Map.of("source", "installation", "count", 2));
        AuditEntry second = audit.appendBy(actor, "audit_it.second", account, Map.of("flag", true));
        audit.append("audit_it.second", null, Map.of());

        AuditPage page = audit.page(null, account, 0, 50);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.entries()).containsExactly(second, first);
        assertThat(audit.page(null, account, 1, 1)).isEqualTo(new AuditPage(List.of(first), 2));
        assertThat(audit.page("audit_it.first", account, 0, 50).entries()).containsExactly(first);
        assertThat(audit.page("audit_it.second", null, 0, 50).total()).isGreaterThanOrEqualTo(2);
        assertThat(audit.page(null, null, 0, 3).entries()).hasSize(3);
        // The same time: by id, newest first.
        jdbc.sql("update audit_entry set at = (select at from audit_entry where id = ?) where id = ?")
                .params(first.id(), second.id()).update();
        assertThat(audit.page(null, account, 0, 50).entries()).extracting(AuditEntry::id).containsExactlyElementsOf(
                java.util.stream.Stream.of(first.id(), second.id())
                        .sorted(java.util.Comparator.comparing(UUID::toString).reversed()).toList());
    }

    @Test
    void theApplicationsAccountCanInsertAndReadButNotUpdateDeleteOrTruncate() {
        dropPlainRole();
        jdbc.sql("create role " + PLAIN + " login nosuperuser password '" + PLAIN + "'").update();
        jdbc.sql("create schema " + SCHEMA + " authorization " + PLAIN).update();
        DriverManagerDataSource plain = new DriverManagerDataSource(
                "jdbc:postgresql://postgres:5432/gmshield?currentSchema=" + SCHEMA, PLAIN, PLAIN);
        Flyway.configure().dataSource(plain).schemas(SCHEMA).defaultSchema(SCHEMA).createSchemas(false)
                .locations("classpath:db/migration").load().migrate();
        JdbcClient application = JdbcClient.create(plain);
        String table = SCHEMA + ".audit_entry";
        application.sql("insert into " + table + " (id, at, action, actor_id, account_id, trace_id)"
                + " values (?, now(), 'audit_it.row', ?, ?, ?)")
                .params(Ids.newId(), Ids.newId(), Ids.newId(), "0".repeat(32)).update();

        for (String change : List.of("update " + table + " set action = 'audit_it.changed'", "delete from " + table,
                "truncate " + table)) {
            assertThatThrownBy(() -> application.sql(change).update()).as(change)
                    .rootCause().isInstanceOfSatisfying(SQLException.class,
                            refused -> assertThat(refused.getSQLState()).isEqualTo("42501"));
        }
        assertThat(application.sql("select action from " + table).query(String.class).list())
                .containsExactly("audit_it.row");
    }

    @AfterEach
    void removePlainRole() {
        dropPlainRole();
    }

    private void dropPlainRole() {
        jdbc.sql("drop schema if exists " + SCHEMA + " cascade").update();
        jdbc.sql("drop role if exists " + PLAIN).update();
    }
}
