package dev.fotoply.discord.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class ReminderScheduler {

    private static final Logger LOGGER = LoggerFactory.getLogger(ReminderScheduler.class);

    private final ReminderService reminderService;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    public ReminderScheduler(ReminderService reminderService) {
        this.reminderService = reminderService;
    }

    @PostConstruct
    public void start() {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        ZonedDateTime nextHour = now.plusHours(1).withMinute(0).withSecond(0).withNano(0);
        long initialDelayMs = Duration.between(now, nextHour).toMillis();

        scheduler.scheduleAtFixedRate(() -> reminderService.sendReminders(false, null)
                        .doOnNext(count -> LOGGER.debug("Scheduled reminder sweep sent {} reminder batches", count))
                        .onErrorResume(error -> {
                            LOGGER.warn("Scheduled reminder sweep failed", error);
                            return reactor.core.publisher.Mono.empty();
                        })
                        .subscribe(),
                initialDelayMs,
                Duration.ofHours(1).toMillis(),
                TimeUnit.MILLISECONDS);

        LOGGER.info("Reminder scheduler initialized for next UTC top-of-hour at {}", Instant.now().plusMillis(initialDelayMs));
    }

    @PreDestroy
    public void stop() {
        scheduler.shutdownNow();
    }
}

