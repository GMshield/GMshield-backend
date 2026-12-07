package io.github.gmshield.limits.data;

import java.time.LocalDate;
import java.util.Optional;

/** {@code model_price} (Story 9.2), read only: migrations add its rows. */
public interface PriceStore {

    /** The model's price in force on {@code day}: the latest that does not start after it. */
    Optional<PriceRow> inForce(String provider, String model, LocalDate day);
}
