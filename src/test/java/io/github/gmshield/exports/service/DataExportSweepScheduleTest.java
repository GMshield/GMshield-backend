package io.github.gmshield.exports.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

/**
 * The data export's sweep is scheduled every minute by default, runs on the export's own thread as a one-shot pass
 * does, and neither exists when switched off (Story 8.6 part B).
 */
class DataExportSweepScheduleTest {

    @Test
    void theSweepIsScheduledEveryMinuteAndAOneShotPassRunsUnlessSwitchedOff() {
        DataExports exports = mock(DataExports.class);
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(DataExportSweepSchedule.class)
                .withBean(DataExports.class, () -> exports)
                .withBean(ThreadPoolTaskScheduler.class, () -> {
                    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
                    scheduler.initialize();
                    return scheduler;
                })
                // The default of application.yaml, without its environment variable.
                .withPropertyValues("gmshield.exports.sweep-every=${GMSHIELD_EXPORT_SWEEP_EVERY:1m}");

        runner.run(context -> {
            assertThat(context).hasSingleBean(DataExportSweepSchedule.class);
            List<ScheduledTask> tasks = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                    .flatMap(holder -> holder.getScheduledTasks().stream()).toList();
            assertThat(tasks).hasSize(1);
            assertThat(tasks.getFirst().getTask()).isInstanceOfSatisfying(FixedDelayTask.class,
                    task -> assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(1)));
            // The first sweep runs right after the start.
            verify(exports, timeout(5000)).sweep();
            UUID owner = UUID.randomUUID();
            UUID id = UUID.randomUUID();
            context.getBean(DataExportSweepSchedule.class).once(() -> exports.run(owner, id));
            verify(exports, timeout(5000)).run(owner, id);
        });
        runner.withPropertyValues("gmshield.exports.sweep.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(DataExportSweepSchedule.class));
    }
}
