package org.entur.vehicles.service.planned;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlannedDataReloadTriggerTest {

    @Test
    void schedulesTheReloadWithinTheMaxDelay() {
        PlannedDataService service = mock(PlannedDataService.class);
        when(service.enabled()).thenReturn(true);
        TaskScheduler scheduler = mock(TaskScheduler.class);
        Duration maxDelay = Duration.ofMinutes(10);
        PlannedDataReloadTrigger trigger = new PlannedDataReloadTrigger(service, scheduler, maxDelay);

        Instant before = Instant.now();
        trigger.trigger();
        Instant after = Instant.now();

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        ArgumentCaptor<Instant> at = ArgumentCaptor.forClass(Instant.class);
        verify(scheduler).schedule(task.capture(), at.capture());
        assertThat(at.getValue()).isBetween(before, after.plus(maxDelay));

        verify(service, never()).reload();
        task.getValue().run();
        verify(service).reload();
    }

    @Test
    void delaysAreSpreadOverTheWindow() {
        PlannedDataReloadTrigger trigger = new PlannedDataReloadTrigger(mock(PlannedDataService.class), mock(TaskScheduler.class), Duration.ofMinutes(10));
        long distinct = java.util.stream.IntStream.range(0, 50).mapToObj(i -> trigger.delay()).distinct().count();
        assertThat(distinct).isGreaterThan(40);
    }

    @Test
    void aZeroMaxDelayReloadsAtOnce() {
        PlannedDataReloadTrigger trigger = new PlannedDataReloadTrigger(mock(PlannedDataService.class), mock(TaskScheduler.class), Duration.ZERO);
        assertThat(trigger.delay()).isZero();
    }

    @Test
    void doesNothingWhenPlannedDataIsDisabled() {
        PlannedDataService service = mock(PlannedDataService.class);
        TaskScheduler scheduler = mock(TaskScheduler.class);
        new PlannedDataReloadTrigger(service, scheduler, Duration.ofMinutes(10)).trigger();
        verify(scheduler, never()).schedule(any(Runnable.class), any(Instant.class));
    }
}
