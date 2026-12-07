package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@code model_price} through {@link JdbcClient}, looked up on first use as in {@link JdbcUsageStore}. */
@Repository
class JdbcPriceStore implements PriceStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcPriceStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<PriceRow> inForce(String provider, String model, LocalDate day) {
        return jdbc.getObject().sql("""
                        select provider, model, starts_on, input_nanos, cache_read_nanos, cache_write_nanos, output_nanos
                        from model_price
                        where provider = :provider and model = :model and starts_on <= :day
                        order by starts_on desc limit 1""")
                .param("provider", provider)
                .param("model", model)
                .param("day", day)
                .query((row, number) -> new PriceRow(row.getString("provider"), row.getString("model"),
                        row.getObject("starts_on", LocalDate.class), row.getLong("input_nanos"),
                        row.getLong("cache_read_nanos"), row.getLong("cache_write_nanos"),
                        row.getLong("output_nanos")))
                .optional();
    }
}
