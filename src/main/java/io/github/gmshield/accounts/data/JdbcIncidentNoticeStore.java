package io.github.gmshield.accounts.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code incident_notice} through {@link JdbcClient}, looked up on first use as in {@link JdbcAccountStore}. A second
 * shown notice meets the partial unique index and is not stored ({@code on conflict do nothing}).
 */
@Repository
class JdbcIncidentNoticeStore implements IncidentNoticeStore {

    private static final String COLUMNS = "select id, text_pt_br, text_en, published_at, published_by, withdrawn_at,"
            + " withdrawn_by, mail_state, mail_started_at, mail_started_by, mail_up_to, mail_cursor, mail_total, mail_sent,"
            + " mail_failed, mail_attempts, mail_wait_until, mail_finished_at from incident_notice ";

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcIncidentNoticeStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<IncidentNoticeRow> shown() {
        return jdbc.getObject().sql(COLUMNS + "where withdrawn_at is null").query(JdbcIncidentNoticeStore::row).optional();
    }

    @Override
    public Optional<IncidentNoticeRow> latest() {
        return jdbc.getObject().sql(COLUMNS + "order by published_at desc, id desc limit 1")
                .query(JdbcIncidentNoticeStore::row).optional();
    }

    @Override
    public Optional<IncidentNoticeRow> lock(UUID id) {
        return jdbc.getObject().sql(COLUMNS + "where id = :id for update").param("id", id)
                .query(JdbcIncidentNoticeStore::row).optional();
    }

    @Override
    public boolean insert(IncidentNoticeRow row) {
        return jdbc.getObject().sql("insert into incident_notice (id, text_pt_br, text_en, published_at, published_by,"
                        + " mail_state) values (:id, :textPtBr, :textEn, :publishedAt, :publishedBy, :mailState)"
                        + " on conflict do nothing")
                .param("id", row.id())
                .param("textPtBr", row.textPtBr())
                .param("textEn", row.textEn())
                .param("publishedAt", time(row.publishedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("publishedBy", row.publishedBy())
                .param("mailState", row.mailState())
                .update() == 1;
    }

    @Override
    public void update(IncidentNoticeRow row) {
        jdbc.getObject().sql("update incident_notice set withdrawn_at = :withdrawnAt, withdrawn_by = :withdrawnBy,"
                        + " mail_state = :mailState, mail_started_at = :mailStartedAt, mail_started_by = :mailStartedBy,"
                        + " mail_up_to = :mailUpTo, mail_cursor = :mailCursor, mail_total = :mailTotal,"
                        + " mail_sent = :mailSent, mail_failed = :mailFailed, mail_attempts = :mailAttempts,"
                        + " mail_wait_until = :mailWaitUntil, mail_finished_at = :mailFinishedAt where id = :id")
                .param("withdrawnAt", time(row.withdrawnAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("withdrawnBy", row.withdrawnBy(), Types.OTHER)
                .param("mailState", row.mailState())
                .param("mailStartedAt", time(row.mailStartedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("mailStartedBy", row.mailStartedBy(), Types.OTHER)
                .param("mailUpTo", row.mailUpTo(), Types.OTHER)
                .param("mailCursor", row.mailCursor(), Types.OTHER)
                .param("mailTotal", row.mailTotal())
                .param("mailSent", row.mailSent())
                .param("mailFailed", row.mailFailed())
                .param("mailAttempts", row.mailAttempts())
                .param("mailWaitUntil", time(row.mailWaitUntil()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("mailFinishedAt", time(row.mailFinishedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("id", row.id())
                .update();
    }

    @Override
    public List<UUID> sending() {
        return jdbc.getObject().sql("select id from incident_notice where withdrawn_at is null and mail_state = 'sending'")
                .query((rs, n) -> rs.getObject("id", UUID.class)).list();
    }

    private static OffsetDateTime time(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static IncidentNoticeRow row(ResultSet rs, int rowNumber) throws SQLException {
        return new IncidentNoticeRow(rs.getObject("id", UUID.class), rs.getString("text_pt_br"), rs.getString("text_en"),
                instant(rs, "published_at"), rs.getObject("published_by", UUID.class), instant(rs, "withdrawn_at"),
                rs.getObject("withdrawn_by", UUID.class), rs.getString("mail_state"), instant(rs, "mail_started_at"),
                rs.getObject("mail_started_by", UUID.class), rs.getObject("mail_up_to", UUID.class),
                rs.getObject("mail_cursor", UUID.class), rs.getInt("mail_total"), rs.getInt("mail_sent"),
                rs.getInt("mail_failed"), rs.getInt("mail_attempts"), instant(rs, "mail_wait_until"),
                instant(rs, "mail_finished_at"));
    }
}
