package io.github.gmshield.accounts.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code account_block} through {@link JdbcClient}, looked up on first use: the unit tests start without a database.
 */
@Repository
class JdbcAccountBlockStore implements AccountBlockStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcAccountBlockStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void put(AccountBlockRow row) {
        jdbc.getObject().sql("insert into account_block (account_id, kind, event_count, events, started_at, ends_at,"
                        + " seal_version, seal) values (:accountId, :kind, :count, :events, :startedAt, :endsAt,"
                        + " :sealVersion, :seal) on conflict (account_id) do update set kind = excluded.kind,"
                        + " event_count = excluded.event_count, events = excluded.events,"
                        + " started_at = excluded.started_at, ends_at = excluded.ends_at,"
                        + " seal_version = excluded.seal_version, seal = excluded.seal")
                .param("accountId", row.accountId())
                .param("kind", row.kind())
                .param("count", row.count())
                .param("events", row.events())
                .param("startedAt", utc(row.startedAt()))
                .param("endsAt", utc(row.endsAt()))
                .param("sealVersion", row.sealVersion())
                .param("seal", row.seal())
                .update();
    }

    @Override
    public List<AccountBlockRow> of(Collection<UUID> accountIds) {
        if (accountIds.isEmpty()) {
            return List.of();
        }
        return jdbc.getObject().sql("select account_id, kind, event_count, events, started_at, ends_at, seal_version,"
                        + " seal from account_block where account_id in (:ids)")
                .param("ids", accountIds)
                .query(JdbcAccountBlockStore::row)
                .list();
    }

    @Override
    public void delete(UUID accountId) {
        jdbc.getObject().sql("delete from account_block where account_id = :id").param("id", accountId).update();
    }

    @Override
    public List<UUID> due(Instant now) {
        return jdbc.getObject().sql("select block.account_id from account_block block"
                        + " join account on account.id = block.account_id and account.state = 'blocked'"
                        + " and account.seal_version = block.seal_version"
                        + " where block.ends_at <= :now order by block.ends_at, block.account_id")
                .param("now", utc(now))
                .query(UUID.class)
                .list();
    }

    private static OffsetDateTime utc(Instant at) {
        return OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    private static AccountBlockRow row(ResultSet rs, int rowNumber) throws SQLException {
        return new AccountBlockRow(rs.getObject("account_id", UUID.class), rs.getString("kind"),
                rs.getLong("event_count"), rs.getString("events"),
                rs.getObject("started_at", OffsetDateTime.class).toInstant(),
                rs.getObject("ends_at", OffsetDateTime.class).toInstant(), rs.getInt("seal_version"),
                rs.getBytes("seal"));
    }
}
