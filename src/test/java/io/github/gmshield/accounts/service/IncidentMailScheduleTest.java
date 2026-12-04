package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

/** The incident notices' mail round is scheduled every minute by default, and does not exist when switched off (Story 10.3). */
class IncidentMailScheduleTest {

    @Test
    void theRoundIsScheduledEveryMinuteUnlessSwitchedOff() {
        IncidentNotices notices = mock(IncidentNotices.class);
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(IncidentMailSchedule.class)
                .withBean(IncidentNotices.class, () -> notices)
                // The default of application.yaml, without its environment variable.
                .withPropertyValues("gmshield.accounts.incident-mail-every=${GMSHIELD_INCIDENT_MAIL_EVERY:1m}");

        runner.run(context -> {
            assertThat(context).hasSingleBean(IncidentMailSchedule.class);
            List<ScheduledTask> tasks = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                    .flatMap(holder -> holder.getScheduledTasks().stream()).toList();
            assertThat(tasks).hasSize(1);
            assertThat(tasks.getFirst().getTask()).isInstanceOfSatisfying(FixedDelayTask.class,
                    task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(1)));
            // The first round runs right after the start, on its own thread.
            verify(notices, timeout(5000)).sendRound();
        });
        runner.withPropertyValues("gmshield.accounts.incident-mail.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(IncidentMailSchedule.class));
    }
}
