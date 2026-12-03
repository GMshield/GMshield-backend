package io.github.gmshield.audit.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code audit_entry} through {@link JdbcClient}: one insert and the reads (Story 9.1), and nothing else. The
 * client is looked up on first use, so the unit tests, which start without a database, can still create the
 * application.
 */
@Repository
class JdbcAuditStore implements AuditStore {

    private static final String MATCHING = " from audit_entry where (cast(:action as text) is null or action = :action)"
            + " and (cast(:account as uuid) is null or account_id = :account)";

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcAuditStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void append(AuditRow row) {
        jdbc.getObject().sql("insert into audit_entry (id, at, action, actor_id, account_id, trace_id, details)"
                        + " values (:id, :at, :action, :actor, :account, :trace, cast(:details as jsonb))")
                .param("id", row.id())
                .param("at", OffsetDateTime.ofInstant(row.at(), ZoneOffset.UTC))
                .param("action", row.action())
                .param("actor", row.actorId(), Types.OTHER)
                .param("account", row.accountId(), Types.OTHER)
                .param("trace", row.traceId())
                .param("details", row.details())
                .update();
    }

    @Override
    public List<AuditRow> page(String action, UUID accountId, int offset, int limit) {
        return jdbc.getObject().sql("select id, at, action, actor_id, account_id, trace_id, details" + MATCHING
                        + " order by at desc, id desc limit :limit offset :offset")
                .param("action", action, Types.VARCHAR)
                .param("account", accountId, Types.OTHER)
                .param("limit", limit)
                .param("offset", offset)
                .query(JdbcAuditStore::row)
                .list();
    }

    @Override
    public long count(String action, UUID accountId) {
        Long count = jdbc.getObject().sql("select count(*)" + MATCHING)
                .param("action", action, Types.VARCHAR)
                .param("account", accountId, Types.OTHER)
                .query(Long.class)
                .single();
        return count == null ? 0 : count;
    }

    private static AuditRow row(ResultSet rs, int rowNumber) throws SQLException {
        return new AuditRow(rs.getObject("id", UUID.class), rs.getObject("at", OffsetDateTime.class).toInstant(),
                rs.getString("action"), rs.getObject("actor_id", UUID.class), rs.getObject("account_id", UUID.class),
                rs.getString("trace_id"), rs.getString("details"));
    }
}
