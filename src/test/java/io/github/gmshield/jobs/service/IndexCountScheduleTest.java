package io.github.gmshield.jobs.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

/**
 * Story 10.6 part A: the index count runs one minute after the start, then every 24 hours by default, and not at all
 * when its own switch or the index retry sweep's is off.
 */
class IndexCountScheduleTest {

    @Test
    void theCountRunsAMinuteAfterTheStartThenEveryDayUnlessSwitchedOff() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(IndexCountSchedule.class)
                .withBean(IndexCount.class, () -> mock(IndexCount.class))
                // The default of application.yaml, without its environment variable.
                .withPropertyValues("gmshield.materials.index-count-every=${GMSHIELD_INDEX_COUNT_EVERY:24h}");

        runner.run(context -> {
            assertThat(context).hasSingleBean(IndexCountSchedule.class);
            List<ScheduledTask> tasks = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                    .flatMap(holder -> holder.getScheduledTasks().stream()).toList();
            assertThat(tasks).hasSize(1);
            assertThat(tasks.getFirst().getTask()).isInstanceOfSatisfying(FixedDelayTask.class, task -> {
                assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(24));
                assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(1));
            });
        });
        runner.withPropertyValues("gmshield.materials.index-count.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(IndexCountSchedule.class));
        // The index retry sweep's switch is its own: it leaves the count on.
        runner.withPropertyValues("gmshield.materials.index-retry-sweep.enabled=false")
                .run(context -> assertThat(context).hasSingleBean(IndexCountSchedule.class));
    }
}
