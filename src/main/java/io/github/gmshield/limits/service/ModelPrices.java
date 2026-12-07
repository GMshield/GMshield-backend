package io.github.gmshield.limits.service;

import io.github.gmshield.limits.data.PriceRow;
import io.github.gmshield.limits.data.PriceStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * The price of each model (Story 9.2): the row in force on the current UTC day. A start whose active provider has no
 * price for the model of a tier is refused with {@code setting.invalid}, naming the provider and the models only.
 */
@Component
class ModelPrices implements SmartInitializingSingleton {

    private final PriceStore store;
    private final ModelSettings settings;
    private final Clock clock;

    ModelPrices(PriceStore store, ModelSettings settings, ObjectProvider<Clock> clock) {
        this.store = store;
        this.settings = settings;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    @Override
    public void afterSingletonsInstantiated() {
        Instant now = clock.instant();
        List<String> unpriced = List.of(ModelSettings.FULL, ModelSettings.LIGHTWEIGHT).stream().map(settings::model)
                .distinct().filter(model -> inForce(settings.provider(), model, now).isEmpty()).toList();
        if (!unpriced.isEmpty()) {
            throw new IllegalStateException("setting.invalid: no price for " + settings.provider() + " "
                    + String.join(", ", unpriced));
        }
    }

    Optional<PriceRow> inForce(String provider, String model) {
        return inForce(provider, model, clock.instant());
    }

    Optional<PriceRow> inForce(String provider, String model, Instant at) {
        return store.inForce(provider, model, LocalDate.ofInstant(at, ZoneOffset.UTC));
    }
}
