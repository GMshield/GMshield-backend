package io.github.gmshield.accounts.service;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Ends the automatic blocks that are due (Story 9.8) every {@code gmshield.accounts.block-sweep-every} (1 min). Switched
 * off by {@code gmshield.accounts.block-sweep.enabled=false} (the unit tests and some integration tests).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "gmshield.accounts.block-sweep.enabled", havingValue = "true", matchIfMissing = true)
class AccountBlockSweepSchedule {

    private final ObjectProvider<AccountBlocks> blocks;

    AccountBlockSweepSchedule(ObjectProvider<AccountBlocks> blocks) {
        this.blocks = blocks;
    }

    @Scheduled(fixedDelayString = "${gmshield.accounts.block-sweep-every}")
    void run() {
        blocks.getObject().endDue();
    }
}
