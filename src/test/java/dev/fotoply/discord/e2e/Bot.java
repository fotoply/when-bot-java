package dev.fotoply.discord.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.GlobalCommandRegistrar;
import dev.fotoply.discord.MutableClock;
import dev.fotoply.discord.service.PollAttachmentService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderScheduler;
import dev.fotoply.discord.store.PollStore;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.AssignableTypeFilter;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ScheduledExecutorService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * The bot under test: the real Spring wiring (component scan of the service and listener packages,
 * a real SQLite store, the scenario's clock and the {@link FakeDiscord} gateway client), started,
 * stopped and restarted against the same database and the same fake Discord.
 * <p>
 * A restart is a new process: the old context stops listening (the gateway session ends), the store
 * is reopened from the database file, and the new context listens on fresh event streams.
 */
public final class Bot implements AutoCloseable {

    private static final String DB_PATH_PROPERTY = "WHEN_DB_PATH";
    private static final String BATCH_DELAY_PROPERTY = "WHEN_POLL_UPDATE_BATCH_DELAY_MS";

    private final FakeDiscord discord;
    private final MutableClock clock;
    private final Path databaseFile;
    private final String previousDbPath;
    private PollStore store;
    private AnnotationConfigApplicationContext context;
    private Long batchDelayMs = 0L;
    private String previousBatchDelay;

    public Bot(FakeDiscord discord, MutableClock clock) {
        this.discord = discord;
        this.clock = clock;
        try {
            this.databaseFile = Files.createTempFile("when-e2e", ".db");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.previousDbPath = System.getProperty(DB_PATH_PROPERTY);
        System.setProperty(DB_PATH_PROPERTY, databaseFile.toString());
        this.store = openStore();
    }

    /**
     * How long the bot batches poll message refreshes. The default is 0: a vote is applied to the message at once,
     * which is what most scenarios want. Call before {@link #start()} with a real delay to test batching, or with
     * {@code null} to leave the bot's production default in place.
     */
    public Bot batchDelayMs(Long delayMs) {
        requireStopped();
        this.batchDelayMs = delayMs;
        return this;
    }

    /** Starts the bot: it subscribes to a new gateway session of the fake Discord. */
    public Bot start() {
        requireStopped();
        discord.connectGateway();
        previousBatchDelay = System.getProperty(BATCH_DELAY_PROPERTY);
        if (batchDelayMs == null) {
            System.clearProperty(BATCH_DELAY_PROPERTY);
        } else {
            System.setProperty(BATCH_DELAY_PROPERTY, Long.toString(batchDelayMs));
        }
        try {
            context = createContext();
        } catch (RuntimeException | Error startFailure) {
            discord.disconnectGateway();
            restoreBatchDelay();
            throw startFailure;
        }
        return this;
    }

    /** Stops the bot: its subscriptions end, nothing emitted afterwards reaches it. The database stays. */
    public void stop() {
        if (context == null) {
            return;
        }
        discord.disconnectGateway();
        context.close();
        context = null;
        restoreBatchDelay();
    }

    /** A new process: stop, reopen the store from the database file, start with fresh event streams. */
    public Bot restart() {
        stop();
        store.close();
        store = openStore();
        return start();
    }

    public boolean isRunning() {
        return context != null;
    }

    /** The store the running (or next) bot uses; a restart replaces it, so do not keep the reference across one. */
    public PollStore pollStore() {
        return store;
    }

    public PollService pollService() {
        requireRunning();
        return context.getBean(PollService.class);
    }

    public AnnotationConfigApplicationContext context() {
        requireRunning();
        return context;
    }

    @Override
    public void close() {
        try {
            stop();
        } finally {
            try {
                store.close();
            } finally {
                if (previousDbPath == null) {
                    System.clearProperty(DB_PATH_PROPERTY);
                } else {
                    System.setProperty(DB_PATH_PROPERTY, previousDbPath);
                }
                deleteDatabaseFiles();
            }
        }
    }

    private PollStore openStore() {
        try {
            return new PollStore(new ObjectMapper().findAndRegisterModules(), clock);
        } catch (Exception e) {
            throw new IllegalStateException("Could not open the poll store at " + databaseFile, e);
        }
    }

    /** The wiring of production's Spring context, with Discord replaced by the fake. */
    private AnnotationConfigApplicationContext createContext() {
        AnnotationConfigApplicationContext created = new AnnotationConfigApplicationContext();
        created.getDefaultListableBeanFactory().registerSingleton("clock", clock);
        created.getDefaultListableBeanFactory().registerSingleton("pollStore", store);
        created.getDefaultListableBeanFactory().registerSingleton("gatewayDiscordClient", discord.client());
        created.getDefaultListableBeanFactory().registerSingleton("restClient", discord.restClient());
        created.getDefaultListableBeanFactory().registerSingleton("pollAttachmentService", offlineAttachmentService());

        created.registerBean(GlobalCommandRegistrar.class);
        created.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof ReminderScheduler) {
                    withoutRealTimer(bean);
                }
                return bean;
            }
        });

        ClassPathBeanDefinitionScanner scanner = new ClassPathBeanDefinitionScanner(created);
        scanner.addExcludeFilter(new AssignableTypeFilter(PollAttachmentService.class));
        scanner.scan(
                "dev.fotoply.discord.service",
                "dev.fotoply.discord.listeners",
                "dev.fotoply.discord.listeners.slash"
        );
        created.refresh();
        return created;
    }

    /**
     * The real attachment service, except that avatar downloads never touch the network: they are answered from
     * the avatars the scenario registered ({@link FakeDiscord#registerAvatar}); an avatar the scenario did not
     * provide is a violation, unless it declared {@link FakeDiscord#avatarsUnavailable()}.
     */
    private PollAttachmentService offlineAttachmentService() {
        return mock(PollAttachmentService.class, withSettings()
                .spiedInstance(new PollAttachmentService())
                .defaultAnswer(invocation -> {
                    if (invocation.getMethod().getName().equals("fetchAvatarBytes")) {
                        String url = invocation.getArgument(0);
                        if (url != null && !url.isBlank()) {
                            return Mono.just(discord.downloadAvatar(url));
                        }
                    }
                    return invocation.callRealMethod();
                }));
    }

    /**
     * The hourly sweep is real wall-clock machinery: the scheduler computes its initial delay from the scenario's clock
     * and starts a real timer, so a scenario that starts the bot with its clock a moment before the top of an hour (or a
     * real run that happens to start just before one) would get a sweep nobody asked for in the middle of the test.
     * Scenarios run the sweep themselves with {@code runHourlySweep()}, on the real {@link ReminderScheduler} bean, so
     * the scheduler stays wired as in production and only its executor is replaced, before its {@code @PostConstruct}
     * schedules anything, by one that accepts the schedule and never runs it. (The unit tests of the scheduler cover
     * the delay it computes.)
     */
    private static void withoutRealTimer(Object scheduler) {
        try {
            java.lang.reflect.Field executor = ReminderScheduler.class.getDeclaredField("scheduler");
            executor.setAccessible(true);
            ((ScheduledExecutorService) executor.get(scheduler)).shutdownNow();
            executor.set(scheduler, mock(ScheduledExecutorService.class));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not take the real timer away from the reminder scheduler", e);
        }
    }

    private void restoreBatchDelay() {
        if (previousBatchDelay == null) {
            System.clearProperty(BATCH_DELAY_PROPERTY);
        } else {
            System.setProperty(BATCH_DELAY_PROPERTY, previousBatchDelay);
        }
    }

    private void deleteDatabaseFiles() {
        try {
            Files.deleteIfExists(databaseFile);
            Files.deleteIfExists(databaseFile.resolveSibling(databaseFile.getFileName() + "-wal"));
            Files.deleteIfExists(databaseFile.resolveSibling(databaseFile.getFileName() + "-shm"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void requireStopped() {
        if (context != null) {
            throw new IllegalStateException("The bot is running; stop it first");
        }
    }

    private void requireRunning() {
        if (context == null) {
            throw new IllegalStateException("The bot is not running; call start()");
        }
    }
}
