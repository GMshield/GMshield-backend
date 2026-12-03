package io.github.gmshield.accounts.data;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@link AccountActivityStore} through {@link JdbcClient}, looked up on first use as in {@link JdbcAccountStore}. */
@Repository
class JdbcAccountActivityStore implements AccountActivityStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcAccountActivityStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean record(UUID accountId, Instant at, Instant storedUntil) {
        return jdbc.getObject().sql("""
                        insert into account_activity as stored (account_id, last_active_at) values (:account, :at)
                        on conflict (account_id) do update set last_active_at = excluded.last_active_at
                        where stored.last_active_at <= :until""")
                .param("account", accountId)
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
                .param("until", OffsetDateTime.ofInstant(storedUntil, ZoneOffset.UTC))
                .update() == 1;
    }

    @Override
    public Map<UUID, Instant> of(Collection<UUID> accountIds) {
        Map<UUID, Instant> times = new HashMap<>();
        if (accountIds.isEmpty()) {
            return times;
        }
        jdbc.getObject().sql("select account_id, last_active_at from account_activity where account_id in (:accounts)")
                .param("accounts", accountIds)
                .query((rs, n) -> times.put(rs.getObject("account_id", UUID.class),
                        rs.getObject("last_active_at", OffsetDateTime.class).toInstant()))
                .list();
        return times;
    }
}
