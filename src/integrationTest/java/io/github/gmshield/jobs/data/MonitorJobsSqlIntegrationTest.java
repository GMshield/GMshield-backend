package io.github.gmshield.jobs.data;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.shared.service.Ids;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * Story 10.7 on PostgreSQL (test mode, with {@code AdministrationDashboardIntegrationTest}'s context): the monitor's
 * failed-jobs query ({@link #PIPELINE_JOBS_SQL}) runs against the {@code job} table of V5 and counts, by kind, the
 * jobs that reached {@code failed} in the last 60 minutes, their ids newest first; older failures and jobs in any other
 * state are left out. The rows of this class have kinds of their own, so what other classes left does not count.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false", "gmshield.limits.questions-per-day=50",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-limits-it"})
@ActiveProfiles("test-mode")
class MonitorJobsSqlIntegrationTest {

    /**
     * GMshield-pipeline {@code gmshield_ci/monitor.py} {@code JOBS_SQL}, character for character: the monitor's
     * {@code jobs.failing} alert comes from it. The pipeline's {@code tests/test_monitor.py} holds the same string and
     * fails when it changes: change all three together.
     */
    static final String PIPELINE_JOBS_SQL = "select kind, count(*),"
            + " string_agg(id::text, ',' order by updated_at desc, id)"
            + " from job where state = 'failed' and updated_at > now() - interval '60 minutes'"
            + " group by kind order by kind";

    private static final String PREFIX = "monitor-it-";

    @Autowired
    private JdbcClient jdbc;

    private record Row(String kind, long count, String ids) {
    }

    @AfterEach
    void removeTheJobs() {
        jdbc.sql("delete from job where kind like ?").param(PREFIX + "%").update();
    }

    @Test
    void theFailedJobsOfTheLastHourAreCountedByKindWithTheirIdsNewestFirst() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        UUID newest = job("ingestion", "failed", now.minus(Duration.ofMinutes(5)));
        UUID middle = job("ingestion", "failed", now.minus(Duration.ofMinutes(20)));
        UUID oldest = job("ingestion", "failed", now.minus(Duration.ofMinutes(50)));
        UUID change = job("index.change", "failed", now.minus(Duration.ofMinutes(1)));
        job("ingestion", "failed", now.minus(Duration.ofMinutes(61)));      // outside the window
        job("index.removal", "failed", now.minus(Duration.ofHours(3)));     // outside the window
        job("ingestion", "done", now.minus(Duration.ofMinutes(2)));         // not failed
        job("index.artifact", "waiting", now.minus(Duration.ofMinutes(2)));
        job("index.artifact", "cancelled", now.minus(Duration.ofMinutes(2)));

        List<Row> rows = jdbc.sql(PIPELINE_JOBS_SQL)
                .query((row, n) -> new Row(row.getString(1), row.getLong(2), row.getString(3))).list().stream()
                .filter(row -> row.kind().startsWith(PREFIX)).toList();

        assertThat(rows).containsExactly(
                new Row(PREFIX + "index.change", 1, change.toString()),
                new Row(PREFIX + "ingestion", 3, newest + "," + middle + "," + oldest));
    }

    @Test
    void noFailedJobInTheLastHourIsNoRow() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        job("ingestion", "failed", now.minus(Duration.ofHours(2)));
        job("ingestion", "running", now);

        List<String> kinds = jdbc.sql(PIPELINE_JOBS_SQL).query((row, n) -> row.getString(1)).list();

        assertThat(kinds).noneMatch(kind -> kind.startsWith(PREFIX));
    }

    private UUID job(String kind, String state, Instant updatedAt) {
        UUID id = Ids.newId();
        jdbc.sql("insert into job (id, owner_id, kind, lane, state, trace_id, created_at, updated_at)"
                        + " values (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, Ids.newId(), PREFIX + kind, "ingestion", state, "0".repeat(32),
                        OffsetDateTime.ofInstant(updatedAt.minus(Duration.ofHours(1)), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC)).update();
        return id;
    }
}
