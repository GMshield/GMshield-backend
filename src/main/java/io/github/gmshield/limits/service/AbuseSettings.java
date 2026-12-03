package io.github.gmshield.limits.service;

import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How many events of each kind, in which window, block an account (Story 9.8): Spring properties that the environment
 * overrides ({@code application.yaml}, {@code gmshield.automatic-blocks}). Reaching the number blocks. A start with a
 * number under 1 or a window under {@link #MIN_WINDOW} or over {@link #MAX_WINDOW} is refused, naming the settings only.
 */
@Component
public class AbuseSettings {

    static final Duration MIN_WINDOW = Duration.ofMinutes(1);
    static final Duration MAX_WINDOW = Duration.ofDays(30);

    private final Threshold limit;
    private final Threshold upload;
    private final Threshold rate;

    /** Reaching {@code count} events in {@code window} blocks. */
    record Threshold(int count, Duration window) {

        private boolean valid() {
            return count >= 1 && window.compareTo(MIN_WINDOW) >= 0 && window.compareTo(MAX_WINDOW) <= 0;
        }
    }

    AbuseSettings(@Value("${gmshield.automatic-blocks.limit-count:20}") int limitCount,
                  @Value("${gmshield.automatic-blocks.limit-window:24h}") Duration limitWindow,
                  @Value("${gmshield.automatic-blocks.upload-count:10}") int uploadCount,
                  @Value("${gmshield.automatic-blocks.upload-window:24h}") Duration uploadWindow,
                  @Value("${gmshield.automatic-blocks.rate-count:10}") int rateCount,
                  @Value("${gmshield.automatic-blocks.rate-window:1h}") Duration rateWindow) {
        this.limit = new Threshold(limitCount, limitWindow);
        this.upload = new Threshold(uploadCount, uploadWindow);
        this.rate = new Threshold(rateCount, rateWindow);
        if (!limit.valid() || !upload.valid() || !rate.valid()) {
            throw new IllegalStateException("setting.invalid: GMSHIELD_BLOCK_LIMIT_COUNT, GMSHIELD_BLOCK_LIMIT_WINDOW,"
                    + " GMSHIELD_BLOCK_UPLOAD_COUNT, GMSHIELD_BLOCK_UPLOAD_WINDOW, GMSHIELD_BLOCK_RATE_COUNT,"
                    + " GMSHIELD_BLOCK_RATE_WINDOW");
        }
    }

    Threshold of(Kind kind) {
        return switch (kind) {
            case LIMIT -> limit;
            case UPLOAD -> upload;
            case RATE -> rate;
        };
    }
}
