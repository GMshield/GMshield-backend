package io.github.gmshield.limits.data;

import java.time.LocalDate;

/** One row of {@code model_price} (Story 9.2): a model's rates from a UTC day on, in nano-dollars per token. */
public record PriceRow(String provider, String model, LocalDate startsOn, long input, long cacheRead, long cacheWrite,
                       long output) {
}
