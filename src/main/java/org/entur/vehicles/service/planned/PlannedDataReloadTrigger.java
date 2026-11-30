package org.entur.vehicles.service.planned;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Starts the daily planned-data reload at a random point within {@code maxDelay} after the cron.
 * <p>
 * Without the delay every pod reloads at the same moment: all of them miss the snapshot of the
 * new export and parse it themselves. Spread out, the first pod parses and uploads the snapshot
 * (about 35 s) and most of the others replay it. The reload is handed to the scheduler instead of
 * waiting on the scheduling thread, which the store purges share.
 */
@Component
class PlannedDataReloadTrigger {

    private static final Logger LOG = LoggerFactory.getLogger(PlannedDataReloadTrigger.class);

    private final PlannedDataService service;
    private final TaskScheduler scheduler;
    private final Duration maxDelay;

    PlannedDataReloadTrigger(PlannedDataService service,
                             TaskScheduler scheduler,
                             @Value("${vehicle.planned.data.reload.max.delay:PT10M}") Duration maxDelay) {
        this.service = service;
        this.scheduler = scheduler;
        this.maxDelay = maxDelay;
    }

    @Scheduled(cron = "${vehicle.planned.data.reload.cron:0 0 10 * * *}", zone = "Europe/Oslo")
    void trigger() {
        if (!service.enabled()) {
            return;
        }
        Duration delay = delay();
        LOG.info("Planned data reload starts in {} s", delay.toSeconds());
        scheduler.schedule(service::reload, Instant.now().plus(delay));
    }

    Duration delay() {
        long max = maxDelay.toMillis();
        return max <= 0 ? Duration.ZERO : Duration.ofMillis(ThreadLocalRandom.current().nextLong(max + 1));
    }
}
