package io.github.gmshield.accounts.data;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@code account_confirmation} through {@link JdbcClient}, looked up on first use as {@link JdbcAccountStore} does. */
@Repository
class JdbcAccountConfirmationStore implements AccountConfirmationStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcAccountConfirmationStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void replace(AccountConfirmation confirmation) {
        jdbc.getObject().sql("insert into account_confirmation (account_id, token_hash, expires_at)"
                        + " values (:accountId, :tokenHash, :expiresAt)"
                        + " on conflict (account_id) do update set token_hash = excluded.token_hash,"
                        + " expires_at = excluded.expires_at, created_at = now()")
                .param("accountId", confirmation.accountId())
                .param("tokenHash", confirmation.tokenHash())
                .param("expiresAt", OffsetDateTime.ofInstant(confirmation.expiresAt(), ZoneOffset.UTC))
                .update();
    }

    @Override
    public Optional<AccountConfirmation> find(byte[] tokenHash) {
        return jdbc.getObject().sql("select account_id, token_hash, expires_at from account_confirmation"
                        + " where token_hash = :tokenHash")
                .param("tokenHash", tokenHash)
                .query(JdbcAccountConfirmationStore::row)
                .optional();
    }

    @Override
    public Optional<AccountConfirmation> take(byte[] tokenHash) {
        return jdbc.getObject().sql("delete from account_confirmation where token_hash = :tokenHash"
                        + " returning account_id, token_hash, expires_at")
                .param("tokenHash", tokenHash)
                .query(JdbcAccountConfirmationStore::row)
                .optional();
    }

    @Override
    public void deleteByAccount(UUID accountId) {
        jdbc.getObject().sql("delete from account_confirmation where account_id = :accountId")
                .param("accountId", accountId)
                .update();
    }

    private static AccountConfirmation row(java.sql.ResultSet rs, int rowNumber) throws java.sql.SQLException {
        return new AccountConfirmation(rs.getObject("account_id", UUID.class), rs.getBytes("token_hash"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant());
    }
}
