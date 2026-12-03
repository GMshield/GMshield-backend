package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code model_call_usage} through {@link JdbcClient} on the application's data source, so a write takes part in the
 * caller's transaction (the one that stores the event batch). The client is looked up on first use, so the unit tests,
 * which start without a database, can still create the application.
 */
@Repository
class JdbcUsageStore implements UsageStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcUsageStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insertOnce(UsageRow row) {
        return jdbc.getObject().sql("""
                        insert into model_call_usage (call_id, owner_id, job_id, provider, model, tier, response_id,
                            input_tokens, cache_read, cache_write, output_tokens, reasoning, estimated, created_at,
                            cost_nanos)
                        values (:callId, :ownerId, :jobId, :provider, :model, :tier, :responseId, :input, :cacheRead,
                            :cacheWrite, :output, :reasoning, :estimated, :createdAt, :cost)
                        on conflict (call_id) do nothing""")
                .param("callId", row.callId())
                .param("ownerId", row.ownerId())
                .param("jobId", row.jobId())
                .param("provider", row.provider())
                .param("model", row.model())
                .param("tier", row.tier())
                .param("responseId", row.responseId())
                .param("input", row.input())
                .param("cacheRead", row.cacheRead())
                .param("cacheWrite", row.cacheWrite())
                .param("output", row.output())
                .param("reasoning", row.reasoning())
                .param("estimated", row.estimated())
                .param("createdAt", OffsetDateTime.ofInstant(row.createdAt(), ZoneOffset.UTC))
                .param("cost", row.costNanos())
                .update() == 1;
    }

    @Override
    public int deleteOwner(UUID ownerId) {
        return jdbc.getObject().sql("delete from model_call_usage where owner_id = :owner").param("owner", ownerId)
                .update();
    }

    @Override
    public void addCost(UUID ownerId, LocalDate month, long costNanos) {
        // Each upsert adds on the locked row, so concurrent reports all count.
        jdbc.getObject().sql("""
                        insert into account_month_cost as total (owner_id, month, cost_nanos)
                        values (:owner, :month, :cost)
                        on conflict (owner_id, month) do update set cost_nanos = total.cost_nanos + excluded.cost_nanos""")
                .param("owner", ownerId).param("month", month).param("cost", costNanos).update();
        jdbc.getObject().sql("""
                        insert into installation_month_cost as total (month, cost_nanos) values (:month, :cost)
                        on conflict (month) do update set cost_nanos = total.cost_nanos + excluded.cost_nanos""")
                .param("month", month).param("cost", costNanos).update();
    }

    @Override
    public Map<UUID, Long> costs(Collection<UUID> ownerIds, LocalDate month) {
        Map<UUID, Long> costs = new HashMap<>();
        if (ownerIds.isEmpty()) {
            return costs;
        }
        jdbc.getObject().sql("select owner_id, cost_nanos from account_month_cost"
                        + " where owner_id in (:owners) and month = :month")
                .param("owners", ownerIds).param("month", month)
                .query((rs, n) -> costs.put(rs.getObject("owner_id", UUID.class), rs.getLong("cost_nanos"))).list();
        return costs;
    }

    @Override
    public long installationCost(LocalDate month) {
        Long cost = jdbc.getObject().sql("select cost_nanos from installation_month_cost where month = :month")
                .param("month", month).query(Long.class).optional().orElse(null);
        return cost == null ? 0 : cost;
    }

    @Override
    public int deleteTotals(UUID ownerId) {
        return jdbc.getObject().sql("delete from account_month_cost where owner_id = :owner").param("owner", ownerId)
                .update();
    }
}
