package dev.fotoply.discord.e2e;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import discord4j.common.util.Snowflake;
import discord4j.core.DiscordClient;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.Event;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.Role;
import discord4j.core.object.entity.User;
import discord4j.core.object.entity.channel.Channel;
import discord4j.rest.RestClient;
import org.reactivestreams.Publisher;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * A hand-written stand-in for Discord: guilds, channels, members, messages and interactions with
 * real state, behind a {@link GatewayDiscordClient} the bot can use. It records and answers like
 * Discord; it knows nothing about what the bot is supposed to do, so every expectation lives in
 * the tests.
 * <p>
 * It is strict. The objects handed to the bot are thin Mockito mocks that throw on any method the
 * fake does not model, spec builders are real Discord4J classes whose terminal call is recorded in
 * full, unknown ids fail like Discord's 404, and {@link #invariantViolations()} lists everything the
 * bot did wrong that a test did not ask about: unmodelled calls, interactions answered zero or
 * several times, posts into channels that do not exist, Reactor errors nobody handled, event
 * handlers that failed, and ERROR log entries of the bot.
 */
public final class FakeDiscord implements AutoCloseable {

    /** The bot's own account: author of everything the bot posts. */
    public static final String BOT_USER_ID = "800000000000000001";

    /** What happened to an event the bot's handler was given. */
    public static final class Tracker {
        private final String description;
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private volatile Throwable error;
        private volatile String expectedErrorReason;

        Tracker(String description) {
            this.description = description;
        }

        public String description() {
            return description;
        }

        public boolean isDone() {
            return done.isDone();
        }

        /** The error that escaped the bot's handler, if any (Discord4J logs and discards it). */
        public Optional<Throwable> error() {
            return Optional.ofNullable(error);
        }

        /** Declares that this handler is expected to fail; the reason belongs in the test as documentation. */
        public Tracker expectHandlerError(String reason) {
            this.expectedErrorReason = reason;
            return this;
        }

        /** Waits until the bot's handler for this event has finished (completed, failed or was cancelled). */
        public Tracker awaitCompletion() {
            return awaitCompletion(Await.DEFAULT_TIMEOUT);
        }

        public Tracker awaitCompletion(Duration timeout) {
            try {
                done.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new AssertionError("The bot's handler for " + description + " was still running after " + timeout.toMillis()
                        + " ms. Either it waits for something that never happens, or it hangs.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for the handler of " + description, e);
            } catch (ExecutionException e) {
                throw new AssertionError(e);
            }
            return this;
        }

        void finish(Throwable failure) {
            this.error = failure;
            done.complete(null);
        }
    }

    private static final String HOOK_KEY = "FakeDiscord";
    private static final List<Class<? extends Event>> EVENT_TYPES = List.of(
            ReadyEvent.class, ChatInputInteractionEvent.class, SelectMenuInteractionEvent.class,
            ButtonInteractionEvent.class, MessageInteractionEvent.class);

    private final AtomicLong snowflakes = new AtomicLong(710_000_000_000_000_000L);
    private final Map<String, FakeGuild> guilds = new LinkedHashMap<>();
    private final Map<String, FakeChannel> channels = new ConcurrentHashMap<>();
    private final Map<String, FakeUser> users = new ConcurrentHashMap<>();
    private final Map<String, byte[]> avatars = new ConcurrentHashMap<>();
    private final List<String> avatarDownloads = Collections.synchronizedList(new ArrayList<>());
    private final List<InteractionHandle> interactions = Collections.synchronizedList(new ArrayList<>());
    private final List<String> violations = Collections.synchronizedList(new ArrayList<>());
    private final List<Throwable> droppedErrors = Collections.synchronizedList(new ArrayList<>());
    private final List<Throwable> operatorErrors = Collections.synchronizedList(new ArrayList<>());
    private final List<String> handlerErrors = Collections.synchronizedList(new ArrayList<>());
    private final Map<Object, Tracker> trackers = Collections.synchronizedMap(new IdentityHashMap<>());
    private final ListAppender<ILoggingEvent> errorLog = new ListAppender<>();
    private final ch.qos.logback.classic.Logger rootLogger;
    private volatile String allowedErrorLogReason;
    private volatile boolean avatarsUnavailable;
    private volatile Map<Class<?>, Sinks.Many<Object>> gateway;
    private final GatewayDiscordClient client;
    private final RestClient restClient;
    private final DiscordClient discordClient;

    public FakeDiscord() {
        this.rootLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        errorLog.setContext(rootLogger.getLoggerContext());
        errorLog.start();
        rootLogger.addAppender(errorLog);
        Hooks.onErrorDropped(droppedErrors::add);
        Hooks.onOperatorError(HOOK_KEY, (error, value) -> {
            operatorErrors.add(error);
            return error;
        });
        this.restClient = Strict.mockOf(this, RestClient.class, "rest client").build();
        this.discordClient = Strict.mockOf(this, DiscordClient.class, "discord client").build();
        this.client = buildClient();
        users.put(BOT_USER_ID, new FakeUser(this, BOT_USER_ID).asBot());
    }

    /** Uninstalls the Reactor hooks and the log capture; invariants must be read before. */
    @Override
    public void close() {
        Hooks.resetOnErrorDropped();
        Hooks.resetOnOperatorError(HOOK_KEY);
        rootLogger.detachAppender(errorLog);
        errorLog.stop();
    }

    // ---------------------------------------------------------------------------------------------
    // The world
    // ---------------------------------------------------------------------------------------------

    /** A guild; the first call creates it, later calls return it. */
    public synchronized FakeGuild guild(String guildId) {
        return guilds.computeIfAbsent(guildId, key -> new FakeGuild(this, key));
    }

    /** A direct-message channel between the bot and a user. */
    public FakeChannel dmChannel(String channelId) {
        return channels.computeIfAbsent(channelId, key -> new FakeChannel(this, key, null, FakeChannel.Kind.DIRECT_MESSAGE));
    }

    /** The account with this (numeric) id; the first call creates it. */
    public FakeUser user(String userId) {
        if (!userId.matches("\\d{1,19}")) {
            throw new IllegalArgumentException("Discord ids are numeric snowflakes: " + userId);
        }
        return users.computeIfAbsent(userId, key -> new FakeUser(this, key));
    }

    /** A channel the scenario created, by id. */
    public FakeChannel channel(String channelId) {
        FakeChannel channel = channels.get(channelId);
        if (channel == null) {
            throw new AssertionError("The scenario never created a channel " + channelId);
        }
        return channel;
    }

    /** The next unused snowflake; ids grow monotonically across everything the fake creates. */
    public String nextSnowflake() {
        return Long.toString(snowflakes.incrementAndGet());
    }

    FakeChannel register(FakeChannel channel) {
        channels.put(channel.id(), channel);
        return channel;
    }

    public GatewayDiscordClient client() {
        return client;
    }

    public RestClient restClient() {
        return restClient;
    }

    /** Declares that avatar downloads for this URL return {@code bytes}. */
    public FakeDiscord registerAvatar(String url, byte[] bytes) {
        avatars.put(url, bytes);
        return this;
    }

    /** Every avatar download the bot did not find a registered picture for answers "nothing" instead of failing the scenario. */
    public FakeDiscord avatarsUnavailable() {
        this.avatarsUnavailable = true;
        return this;
    }

    /** The URLs the bot downloaded avatars from, in order. */
    public List<String> avatarDownloads() {
        return List.copyOf(avatarDownloads);
    }

    Optional<byte[]> downloadAvatar(String url) {
        avatarDownloads.add(url);
        byte[] bytes = avatars.get(url);
        if (bytes != null) {
            return Optional.of(bytes);
        }
        if (!avatarsUnavailable) {
            violation("The bot downloaded the avatar " + url + " but the scenario provided none: give the member or user "
                    + "withAvatar(bytes), or declare discord.avatarsUnavailable()");
        }
        return Optional.empty();
    }

    // ---------------------------------------------------------------------------------------------
    // The gateway
    // ---------------------------------------------------------------------------------------------

    /**
     * Opens a new gateway session: fresh event streams the bot's listeners subscribe to. Called by
     * {@link Bot#start()}; a restarted bot must listen on new streams, or the old process would keep handling events.
     */
    public synchronized void connectGateway() {
        if (gateway != null) {
            throw new IllegalStateException("The gateway is still connected; stop the bot before starting another one");
        }
        Map<Class<?>, Sinks.Many<Object>> sinks = new LinkedHashMap<>();
        for (Class<? extends Event> type : EVENT_TYPES) {
            sinks.put(type, Sinks.many().multicast().onBackpressureBuffer());
        }
        this.gateway = sinks;
    }

    /** Ends the gateway session: every subscription of the bot completes and no later event reaches it. */
    public synchronized void disconnectGateway() {
        Map<Class<?>, Sinks.Many<Object>> sinks = this.gateway;
        this.gateway = null;
        if (sinks != null) {
            sinks.values().forEach(Sinks.Many::tryEmitComplete);
        }
    }

    public boolean isGatewayConnected() {
        return gateway != null;
    }

    /** Sends the ready event, as Discord does after (re)connecting. */
    public Tracker emitReady() {
        ReadyEvent event = Strict.mockOf(this, ReadyEvent.class, "ready event")
                .on("getClient()", invocation -> client)
                .build();
        return emit(ReadyEvent.class, event, "ready event");
    }

    Tracker emit(Class<?> type, Object event, String description) {
        Map<Class<?>, Sinks.Many<Object>> sinks = this.gateway;
        if (sinks == null) {
            throw new IllegalStateException("No bot is connected to the gateway: start the bot before " + description);
        }
        Sinks.Many<Object> sink = sinks.get(type);
        if (sink == null || sink.currentSubscriberCount() == 0) {
            throw new AssertionError("The bot has no handler subscribed for " + type.getSimpleName() + ", so " + description + " would be lost");
        }
        Tracker tracker = new Tracker(description);
        trackers.put(event, tracker);
        Sinks.EmitResult result = sink.tryEmitNext(event);
        if (result.isFailure()) {
            throw new AssertionError("Could not deliver " + description + ": " + result);
        }
        return tracker;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Flux<?> subscribeHandler(Class<?> type, Function<Object, Publisher<?>> mapper) {
        Map<Class<?>, Sinks.Many<Object>> sinks = this.gateway;
        Sinks.Many<Object> sink = sinks == null ? null : sinks.get(type);
        if (sink == null) {
            throw violationError("The bot subscribed to " + type.getSimpleName() + " events while no gateway session is open, "
                    + "or to an event type the fake does not deliver");
        }
        // Like Discord4J's own on(Class, Function): errors of one event are logged and discarded, the stream lives on.
        return sink.asFlux().flatMap(event -> Flux.defer(() -> (Publisher) mapper.apply(event))
                .onErrorResume(error -> {
                    Tracker tracker = trackers.get(event);
                    if (tracker == null) {
                        handlerErrors.add("The bot's handler for an event nobody emitted through the fake failed: " + error);
                    } else {
                        tracker.error = (Throwable) error;
                    }
                    return Flux.empty();
                })
                .doFinally(signal -> {
                    Tracker tracker = trackers.get(event);
                    if (tracker != null) {
                        tracker.finish(tracker.error);
                    }
                }));
    }

    // ---------------------------------------------------------------------------------------------
    // Strictness bookkeeping
    // ---------------------------------------------------------------------------------------------

    /** Records that the bot did something Discord would refuse or the scenario never provided for. */
    void violation(String message) {
        violations.add(message);
    }

    private Strict.UnmodelledCallError violationError(String message) {
        violation(message);
        return new Strict.UnmodelledCallError(message);
    }

    /** The error for a call the fake does not model; recorded so that a bot that swallows it still fails the scenario. */
    Strict.UnmodelledCallError unmodelled(String what, String signature) {
        return violationError("unexpected call to " + what + "." + signature + " - not modelled by FakeDiscord");
    }

    InteractionHandle register(InteractionHandle interaction) {
        interactions.add(interaction);
        return interaction;
    }

    /** Every message the scenario knows of: in channels, and ephemeral replies and follow-ups of interactions. */
    List<FakeMessage> knownMessages() {
        java.util.Set<FakeMessage> all = new java.util.LinkedHashSet<>();
        channels.values().forEach(channel -> all.addAll(channel.allMessages()));
        synchronized (interactions) {
            interactions.forEach(interaction -> all.addAll(interaction.ownMessages()));
        }
        return new ArrayList<>(all);
    }

    /** Every interaction the scenario sent to the bot, in order. */
    public List<InteractionHandle> interactions() {
        return List.copyOf(interactions);
    }

    /** Errors Reactor dropped because no subscriber could take them (for example a fire-and-forget subscribe that failed). */
    public List<Throwable> droppedErrors() {
        return List.copyOf(droppedErrors);
    }

    /** Declares that the bot is expected to log at ERROR level in this scenario. */
    public void allowErrorLogs(String reason) {
        this.allowedErrorLogReason = reason;
    }

    /** ERROR-level log entries of the bot so far. */
    public List<String> errorLogs() {
        return errorLog.list.stream()
                .filter(entry -> entry.getLevel().isGreaterOrEqual(Level.ERROR) && entry.getLoggerName().startsWith("dev.fotoply"))
                .map(entry -> entry.getLoggerName() + ": " + entry.getFormattedMessage())
                .toList();
    }

    /**
     * Everything the bot did wrong that no test asked about; empty when the scenario was clean. The scenario base
     * class asserts that this is empty after every test.
     */
    public List<String> invariantViolations() {
        List<String> problems = new ArrayList<>();
        synchronized (violations) {
            problems.addAll(violations);
        }
        synchronized (interactions) {
            interactions.forEach(interaction -> problems.addAll(interaction.invariantProblems()));
        }
        synchronized (droppedErrors) {
            droppedErrors.forEach(error -> problems.add("Reactor dropped an error that nobody handled: " + error));
        }
        synchronized (handlerErrors) {
            problems.addAll(handlerErrors);
        }
        synchronized (trackers) {
            trackers.values().stream()
                    .filter(tracker -> tracker.error != null && tracker.expectedErrorReason == null)
                    .forEach(tracker -> problems.add("The bot's handler for " + tracker.description + " failed: " + tracker.error));
        }
        if (allowedErrorLogReason == null) {
            errorLogs().forEach(entry -> problems.add("The bot logged an error: " + entry));
        }
        return problems;
    }

    // ---------------------------------------------------------------------------------------------
    // The client the bot talks to
    // ---------------------------------------------------------------------------------------------

    private GatewayDiscordClient buildClient() {
        return Strict.mockOf(this, GatewayDiscordClient.class, "gateway client")
                .on("on(Class,Function)", invocation -> {
                    Class<?> type = invocation.getArgument(0);
                    Function<Object, Publisher<?>> mapper = invocation.getArgument(1);
                    return subscribeHandler(type, mapper);
                })
                .on("rest()", invocation -> discordClient)
                .on("getRestClient()", invocation -> restClient)
                .on("getChannelById(Snowflake)", invocation -> channelById(invocation.getArgument(0)))
                .on("getGuildById(Snowflake)", invocation -> guildById(invocation.getArgument(0)))
                .on("getUserById(Snowflake)", invocation -> userById(invocation.getArgument(0)))
                .on("getMemberById(Snowflake,Snowflake)", invocation -> memberById(invocation.getArgument(0), invocation.getArgument(1)))
                .on("getRoleById(Snowflake,Snowflake)", invocation -> roleById(invocation.getArgument(0), invocation.getArgument(1)))
                .on("getMessageById(Snowflake,Snowflake)", invocation -> messageById(invocation.getArgument(0), invocation.getArgument(1)))
                .build();
    }

    private Mono<Channel> channelById(Snowflake channelId) {
        return Mono.defer(() -> {
            FakeChannel channel = channels.get(channelId.asString());
            if (channel == null || channel.isDeleted()) {
                return Mono.error(DiscordRestError.unknownChannel());
            }
            if (channel.answersLookupsWithNothing()) {
                return Mono.empty();
            }
            return Mono.just(channel.mock());
        });
    }

    private Mono<Guild> guildById(Snowflake guildId) {
        return Mono.defer(() -> {
            FakeGuild guild;
            synchronized (this) {
                guild = guilds.get(guildId.asString());
            }
            if (guild == null) {
                return Mono.error(DiscordRestError.unknownGuild());
            }
            if (guild.lookupFailure() != null) {
                return Mono.error(guild.lookupFailure());
            }
            return Mono.just(guild.mock());
        });
    }

    private Mono<User> userById(Snowflake userId) {
        return Mono.defer(() -> {
            FakeUser user = users.get(userId.asString());
            return user == null ? Mono.error(DiscordRestError.unknownUser()) : Mono.just(user.toUser());
        });
    }

    private Mono<Member> memberById(Snowflake guildId, Snowflake userId) {
        return Mono.defer(() -> {
            FakeGuild guild;
            synchronized (this) {
                guild = guilds.get(guildId.asString());
            }
            if (guild == null) {
                return Mono.error(DiscordRestError.unknownGuild());
            }
            FakeMember member = guild.membersById().get(userId.asString());
            return member == null ? Mono.error(DiscordRestError.unknownMember()) : Mono.just(member.toMember());
        });
    }

    private Mono<Role> roleById(Snowflake guildId, Snowflake roleId) {
        return Mono.defer(() -> {
            FakeGuild guild;
            synchronized (this) {
                guild = guilds.get(guildId.asString());
            }
            return guild == null ? Mono.error(DiscordRestError.unknownGuild()) : guild.role(roleId);
        });
    }

    private Mono<Message> messageById(Snowflake channelId, Snowflake messageId) {
        return Mono.defer(() -> {
            FakeChannel channel = channels.get(channelId.asString());
            if (channel == null || channel.isDeleted()) {
                return Mono.error(DiscordRestError.unknownChannel());
            }
            return channel.allMessages().stream()
                    .filter(message -> message.id().equals(messageId.asString()) && !message.isDeleted())
                    .findFirst()
                    .map(message -> Mono.just(message.mock()))
                    .orElseGet(() -> Mono.error(DiscordRestError.unknownMessage()));
        });
    }
}
