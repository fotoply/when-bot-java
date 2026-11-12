package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;

/**
 * Closes polls that nobody can usefully answer any more. Without this a poll stays open until
 * someone presses "Close poll", and its reminders keep going out long after its dates have passed.
 */
@Service
public class PollExpiryService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollExpiryService.class);

    /** Guard rail for a single poll, so one wedged channel cannot stall the sweep behind it. */
    private static final Duration PER_POLL_TIMEOUT = Duration.ofSeconds(60);

    private final PollService pollService;
    private final PollUpdateBatchService pollUpdateBatchService;
    private final ReminderService reminderService;
    private final Clock clock;

    public PollExpiryService(PollService pollService, PollUpdateBatchService pollUpdateBatchService,
                             ReminderService reminderService, Clock clock) {
        this.pollService = pollService;
        this.pollUpdateBatchService = pollUpdateBatchService;
        this.reminderService = reminderService;
        this.clock = clock;
    }

    /**
     * Closes every open poll whose last date lies before today (UTC), takes down its reminder and
     * redraws its message as closed.
     *
     * @return how many polls were closed
     */
    public Mono<Integer> closeExpiredPolls() {
        return Flux.defer(() -> {
                    LocalDate today = LocalDate.now(clock);
                    return Flux.fromIterable(pollService.listOpenPolls())
                            .filter(poll -> poll.isExpired(today));
                })
                .concatMap(poll -> closeExpired(poll)
                        .timeout(perPollTimeout())
                        .onErrorResume(error -> {
                            LOGGER.warn("Failed closing expired poll {}", poll.getId(), error);
                            return Mono.just(0);
                        }))
                .reduce(0, Integer::sum);
    }

    private Mono<Integer> closeExpired(Poll poll) {
        return Mono.fromCallable(() -> pollService.closePollIfOpen(poll.getId()))
                .filter(Boolean::booleanValue)
                .flatMap(_ -> {
                    LOGGER.info("Closed poll {}: its last date has passed", poll.getId());
                    return reminderService.deleteTrackedReminder(poll)
                            .then(pollUpdateBatchService.flushNow(poll.getId()))
                            .thenReturn(1);
                })
                .defaultIfEmpty(0);
    }

    protected Duration perPollTimeout() {
        return PER_POLL_TIMEOUT;
    }
}
