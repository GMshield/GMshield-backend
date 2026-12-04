package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/**
 * Custom GMSHIELD_GUARD_* values reach the {@link GuardSettings} the guard uses (Story 8.5). Its context is used once,
 * so it is closed afterwards rather than kept in the test context cache.
 */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "GMSHIELD_GUARD_FAILURES_BEFORE_WAIT=7",
        "GMSHIELD_GUARD_FIRST_WAIT=90s", "GMSHIELD_GUARD_FORGET_AFTER=12h", "GMSHIELD_GUARD_MAILS_PER_ADDRESS_PER_HOUR=2",
        "GMSHIELD_GUARD_MAILS_PER_DAY=250", "GMSHIELD_GUARD_INCIDENT_MAILS_PER_DAY=200"})
@ActiveProfiles({"test-mode", "unit"})
@DirtiesContext
class GuardSettingsTest {

    @Autowired
    private GuardSettings settings;

    @Test
    void customGuardSettingsReachTheSettingsBean() {
        assertThat(settings.failuresBeforeWait()).isEqualTo(7);
        assertThat(settings.firstWait()).isEqualTo(Duration.ofSeconds(90));
        assertThat(settings.forgetAfter()).isEqualTo(Duration.ofHours(12));
        assertThat(settings.mailsPerAddressPerHour()).isEqualTo(2);
        assertThat(settings.mailsPerDay()).isEqualTo(250);
        assertThat(settings.incidentMailsPerDay()).isEqualTo(200);
    }
}
