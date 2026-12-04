package io.github.gmshield.jobs.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the {@link IndexCount} (Story 10.6 part A) once soon after the start ({@value #FIRST_AFTER}; it waits for the
 * worker's first index recipe when none was stated yet) and then every {@code gmshield.materials.index-count-every}
 * (24 h). Switched off by {@code gmshield.materials.index-count.enabled=false}, and with the index retry sweep's own
 * switch ({@code gmshield.materials.index-retry-sweep.enabled=false}: {@code application-unit.yaml}, and the
 * integration tests, which drive the count themselves).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = {"gmshield.materials.index-count.enabled", "gmshield.materials.index-retry-sweep.enabled"},
        havingValue = "true", matchIfMissing = true)
class IndexCountSchedule {

    /** How long after the start the first run comes. */
    static final String FIRST_AFTER = "1m";

    private final IndexCount count;

    IndexCountSchedule(IndexCount count) {
        this.count = count;
    }

    @Scheduled(fixedDelayString = "${gmshield.materials.index-count-every}", initialDelayString = FIRST_AFTER)
    void run() {
        count.scheduled();
    }
}
