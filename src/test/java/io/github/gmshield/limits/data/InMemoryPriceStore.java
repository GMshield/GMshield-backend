package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * {@code model_price} in memory, with V65's seed. Scanned into every unit context, whose start checks the prices without a
 * database; the integration tests read the table.
 */
@Component
@Primary
@Profile("unit")
public class InMemoryPriceStore implements PriceStore {

    public static final PriceRow TERRA = new PriceRow("azure-openai", "gpt-6.1-terra", LocalDate.of(2026, 10, 1), 1000, 50,
            1250, 5000);
    public static final PriceRow LUNA = new PriceRow("azure-openai", "gpt-6-luna", LocalDate.of(2026, 10, 1), 100, 10,
            125, 500);

    public final List<PriceRow> rows = new CopyOnWriteArrayList<>(List.of(TERRA, LUNA));

    @Override
    public Optional<PriceRow> inForce(String provider, String model, LocalDate day) {
        return rows.stream().filter(row -> row.provider().equals(provider) && row.model().equals(model)
                && !row.startsOn().isAfter(day)).max(Comparator.comparing(PriceRow::startsOn));
    }
}
