package io.github.gmshield.limits.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The request rates (Story 9.4), Spring properties that the environment overrides ({@code application.yaml},
 * {@code gmshield.request-rates}): how many requests one account, and one visitor address, may send per minute. A start
 * with a value under {@link #MIN} is refused, naming the settings only: below it a 10-second step would give back less
 * than one request.
 */
@Component
public class RequestRateSettings {

    static final int MIN = 6;

    private final int accountPerMinute;
    private final int addressPerMinute;

    RequestRateSettings(@Value("${gmshield.request-rates.account-per-minute:600}") int accountPerMinute,
                        @Value("${gmshield.request-rates.address-per-minute:1200}") int addressPerMinute) {
        if (accountPerMinute < MIN || addressPerMinute < MIN) {
            throw new IllegalStateException("setting.invalid: GMSHIELD_RATE_ACCOUNT_PER_MINUTE,"
                    + " GMSHIELD_RATE_ADDRESS_PER_MINUTE");
        }
        this.accountPerMinute = accountPerMinute;
        this.addressPerMinute = addressPerMinute;
    }

    public int accountPerMinute() {
        return accountPerMinute;
    }

    public int addressPerMinute() {
        return addressPerMinute;
    }
}
