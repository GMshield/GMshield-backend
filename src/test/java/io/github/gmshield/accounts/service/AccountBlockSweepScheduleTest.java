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

/** The sweep of automatic blocks is scheduled every minute by default, and does not exist when switched off (Story 9.8). */
class AccountBlockSweepScheduleTest {

    @Test
    void theSweepIsScheduledEveryMinuteUnlessSwitchedOff() {
        AccountBlocks blocks = mock(AccountBlocks.class);
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(AccountBlockSweepSchedule.class)
                .withBean(AccountBlocks.class, () -> blocks)
                // The default of application.yaml, without its environment variable.
                .withPropertyValues("gmshield.accounts.block-sweep-every=${GMSHIELD_BLOCK_SWEEP_EVERY:1m}");

        runner.run(context -> {
            assertThat(context).hasSingleBean(AccountBlockSweepSchedule.class);
            List<ScheduledTask> tasks = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                    .flatMap(holder -> holder.getScheduledTasks().stream()).toList();
            assertThat(tasks).hasSize(1);
            assertThat(tasks.getFirst().getTask()).isInstanceOfSatisfying(FixedDelayTask.class,
                    task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(1)));
            // The first sweep runs right after the start.
            verify(blocks, timeout(5000)).endDue();
        });
        runner.withPropertyValues("gmshield.accounts.block-sweep.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AccountBlockSweepSchedule.class));
    }
}
