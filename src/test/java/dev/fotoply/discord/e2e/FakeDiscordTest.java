package dev.fotoply.discord.e2e;

import dev.fotoply.discord.MutableClock;
import dev.fotoply.discord.service.PollAttachmentService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.Button;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.Channel;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.legacy.LegacyMessageReferenceSpec;
import discord4j.discordjson.json.MessageReferenceData;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves the fake is strict and that its features work: an unmodelled call fails loudly, the scenario
 * invariants detect what they are meant to detect, and every feature the scenario tests rely on
 * (members, permissions, failures, avatars, message commands, replies with references, restart) behaves.
 * <p>
 * These tests do not use {@link ScenarioTest}, because they provoke violations on purpose and read
 * {@link FakeDiscord#invariantViolations()} themselves.
 */
@Timeout(10)
class FakeDiscordTest {

    private FakeDiscord discord;
    private FakeGuild guild;
    private FakeChannel channel;
    private FakeUser user;

    @BeforeEach
    void setUp() {
        discord = new FakeDiscord();
        guild = discord.guild("1000");
        channel = guild.textChannel("2000");
        user = discord.user("3000");
    }

    @AfterEach
    void tearDown() {
        discord.disconnectGateway();
        discord.close();
    }

    private static GuildMessageChannel asGuildChannel(FakeChannel fake) {
        return (GuildMessageChannel) fake.mock();
    }

    private void listenToSlash(java.util.function.Function<ChatInputInteractionEvent, org.reactivestreams.Publisher<Void>> handler) {
        discord.connectGateway();
        discord.client().on(ChatInputInteractionEvent.class, handler).subscribe();
    }

    // ---------------------------------------------------------------------------------------------
    // Strictness: what the fake refuses
    // ---------------------------------------------------------------------------------------------

    @Test
    void unmodelledCall_failsLoudly() {
        GuildMessageChannel mock = asGuildChannel(channel);

        assertThatThrownBy(mock::getName)
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("unexpected call to GuildMessageChannel")
                .hasMessageContaining("getName()")
                .hasMessageContaining("not modelled by FakeDiscord");
    }

    @Test
    void unmodelledCall_isRecordedEvenWhenTheBotSwallowsTheError() {
        GuildMessageChannel mock = asGuildChannel(channel);

        Mono.fromSupplier(mock::getName).onErrorResume(error -> Mono.empty()).block();

        assertThat(discord.invariantViolations()).singleElement().asString()
                .contains("unexpected call to GuildMessageChannel").contains("getName()");
    }

    @Test
    void unmodelledCalls_onEveryKindOfFakeObject_fail() {
        Message message = channel.userMessage("3000", "hi").mock();
        Message botMessage = asGuildChannel(channel).createMessage("x").block();

        assertThatThrownBy(() -> message.getAuthor()).hasMessageContaining("not modelled by FakeDiscord");
        assertThatThrownBy(() -> botMessage.pin()).hasMessageContaining("not modelled by FakeDiscord");
        assertThatThrownBy(() -> discord.client().getGuilds()).hasMessageContaining("not modelled by FakeDiscord");
        assertThatThrownBy(() -> discord.restClient().getApplicationId()).hasMessageContaining("not modelled by FakeDiscord");
        assertThatThrownBy(() -> ((discord4j.core.object.entity.Guild) guild.mock()).getName())
                .hasMessageContaining("not modelled by FakeDiscord");
        assertThat(discord.invariantViolations()).hasSize(5);
    }

    @Test
    void interactionThatTheBotNeverAnswered_isDetected() {
        listenToSlash(event -> Mono.empty());

        InteractionHandle handle = user.in(channel).slash("ignored").emit();

        assertThat(handle.initialResponseCount()).isZero();
        assertThat(discord.invariantViolations()).singleElement().asString()
                .contains("/ignored").contains("was never answered");
    }

    @Test
    void interactionThatTheBotNeverAnswered_canBeDeclaredAsExpected() {
        listenToSlash(event -> Mono.empty());

        user.in(channel).slash("ignored").emit().expectNoInitialResponse("the bot has no handler for this command");

        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void declaringNoResponse_whenTheBotAnswered_isItselfDetected() {
        listenToSlash(event -> event.reply("hi"));

        user.in(channel).slash("answered").emit().expectNoInitialResponse("wrongly declared");

        assertThat(discord.invariantViolations()).singleElement().asString().contains("declared unanswered");
    }

    @Test
    void interactionAnsweredTwice_isDetectedEvenWhenTheBotSwallowsTheSecondError() {
        listenToSlash(event -> event.reply("one").then(event.reply("two").onErrorResume(error -> Mono.empty())));

        InteractionHandle handle = user.in(channel).slash("twice").emit();

        assertThat(handle.initialResponseCount()).isEqualTo(2);
        assertThat(handle.content()).as("only the first answer counts, as on Discord").isEqualTo("one");
        assertThat(discord.invariantViolations()).singleElement().asString()
                .contains("/twice").contains("2 initial responses");
    }

    @Test
    void interactionAnsweredTwice_canBeDeclaredAsExpected() {
        listenToSlash(event -> event.reply("one").then(event.reply("two").onErrorResume(error -> Mono.empty())));

        user.in(channel).slash("twice").emit().expectRepeatedInitialResponses("the test provokes a second answer");

        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void secondInitialResponse_failsLikeDiscordWithAlreadyAcknowledged() {
        AtomicBoolean refused = new AtomicBoolean();
        listenToSlash(event -> event.reply("one").then(event.deferReply().onErrorResume(error -> {
            refused.set(error instanceof DiscordRestError rest && rest.code() == 40060);
            return Mono.empty();
        })));

        user.in(channel).slash("twice").emit();

        assertThat(refused).isTrue();
    }

    @Test
    void postToAChannelThatDoesNotExist_isDetectedEvenWhenTheBotSwallowsTheError() {
        MessageChannel postingTarget = (MessageChannel) channel.mock();
        channel.delete();

        postingTarget.createMessage("hello?").onErrorResume(error -> Mono.empty()).block();

        assertThat(discord.invariantViolations()).singleElement().asString()
                .contains("posted a message into channel 2000").contains("does not exist");
        assertThat(channel.allMessages()).isEmpty();
    }

    @Test
    void categoryChannel_isAChannelButNotAMessageChannel() {
        guild.categoryChannel("2001");

        Channel found = discord.client().getChannelById(Snowflake.of("2001")).block();

        assertThat(found).isNotNull().isNotInstanceOf(MessageChannel.class);
        assertThat(discord.client().getChannelById(Snowflake.of("2001")).ofType(MessageChannel.class).block()).isNull();
    }

    @Test
    void messageThatDiscordWouldReject_isDetectedAndFailsLikeDiscord() {
        MessageChannel target = asGuildChannel(channel);
        String tooLong = "x".repeat(2001);

        assertThatThrownBy(() -> target.createMessage(tooLong).block())
                .isInstanceOf(DiscordRestError.class).hasMessageContaining("50035");

        assertThat(channel.allMessages()).isEmpty();
        assertThat(discord.invariantViolations()).singleElement().asString().contains("content is 2001 characters");
    }

    @Test
    void componentsThatDiscordWouldReject_areDetected() {
        MessageChannel target = asGuildChannel(channel);
        List<Button> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            six.add(Button.primary("b" + i, "b"));
        }

        assertThatThrownBy(() -> target.createMessage("x").withComponents(ActionRow.of(six)).block())
                .isInstanceOf(DiscordRestError.class);
        assertThatThrownBy(() -> target.createMessage("x")
                .withComponents(ActionRow.of(Button.primary("same", "a")), ActionRow.of(Button.primary("same", "b"))).block())
                .isInstanceOf(DiscordRestError.class);
        assertThatThrownBy(() -> target.createMessage("x")
                .withComponents(ActionRow.of(Button.primary("c".repeat(101), "a"))).block())
                .isInstanceOf(DiscordRestError.class);

        assertThat(discord.invariantViolations()).hasSize(3);
        assertThat(channel.allMessages()).isEmpty();
    }

    @Test
    void errorDroppedByReactor_isDetected() {
        Mono.error(new IllegalStateException("nobody handles this")).subscribe();

        assertThat(discord.invariantViolations()).singleElement().asString()
                .contains("Reactor dropped an error").contains("nobody handles this");
    }

    @Test
    void handlerThatFails_isDetectedUnlessDeclared() {
        listenToSlash(event -> event.reply("one").then(Mono.error(new IllegalStateException("handler bug"))));
        user.in(channel).slash("failing").emit();

        assertThat(discord.invariantViolations()).singleElement().asString().contains("/failing").contains("handler bug");
    }

    @Test
    void handlerThatFails_canBeDeclaredAsExpected() {
        listenToSlash(event -> event.reply("one").then(Mono.error(new IllegalStateException("handler bug"))));

        InteractionHandle handle = user.in(channel).slash("failing").emitWithoutWaiting();
        handle.handler().expectHandlerError("the test provokes a failing handler").awaitCompletion();

        assertThat(discord.invariantViolations()).isEmpty();
        assertThat(handle.handler().error()).get().asString().contains("handler bug");
    }

    @Test
    void handlerThatNeverFinishes_failsWithAClearMessage() {
        listenToSlash(event -> Mono.never());

        assertThatThrownBy(() -> user.in(channel).slash("hanging").emit().handler().awaitCompletion(Duration.ofMillis(200)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("/hanging").hasMessageContaining("still running");
    }

    @Test
    void errorLoggedByTheBot_isDetectedUnlessDeclared() {
        LoggerFactory.getLogger("dev.fotoply.discord.service.Whatever").error("something broke badly");
        LoggerFactory.getLogger("some.library").error("not the bot's business");

        assertThat(discord.invariantViolations()).singleElement().asString().contains("something broke badly");

        discord.allowErrorLogs("the test provokes it");
        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void eventsOfTheBot_cannotBeEmittedWhileNobodyListens() {
        assertThatThrownBy(() -> user.in(channel).slash("x").emit())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("No bot is connected");

        discord.connectGateway();
        assertThatThrownBy(() -> user.in(channel).slash("x").emit())
                .isInstanceOf(AssertionError.class).hasMessageContaining("no handler subscribed");
    }

    // ---------------------------------------------------------------------------------------------
    // The gateway: sessions and restart
    // ---------------------------------------------------------------------------------------------

    @Test
    void restart_deliversEventsOnlyToTheNewRuntime() {
        AtomicInteger oldProcess = new AtomicInteger();
        AtomicInteger newProcess = new AtomicInteger();
        discord.connectGateway();
        discord.client().on(ChatInputInteractionEvent.class, event -> {
            oldProcess.incrementAndGet();
            return event.reply("old");
        }).subscribe();
        user.in(channel).slash("first").emit();

        discord.disconnectGateway();
        discord.connectGateway();
        discord.client().on(ChatInputInteractionEvent.class, event -> {
            newProcess.incrementAndGet();
            return event.reply("new");
        }).subscribe();
        InteractionHandle second = user.in(channel).slash("second").emit();

        assertThat(oldProcess).hasValue(1);
        assertThat(newProcess).hasValue(1);
        assertThat(second.content()).isEqualTo("new");
        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void events_emittedBetweenStopAndStart_areNotDeliveredToTheNextRuntime() {
        AtomicInteger delivered = new AtomicInteger();
        discord.connectGateway();
        discord.disconnectGateway();
        assertThatThrownBy(() -> user.in(channel).slash("lost").emit()).isInstanceOf(IllegalStateException.class);

        discord.connectGateway();
        discord.client().on(ChatInputInteractionEvent.class, event -> {
            delivered.incrementAndGet();
            return event.reply("x");
        }).subscribe();

        assertThat(delivered).hasValue(0);
    }

    @Test
    void handlerErrors_doNotEndTheSubscription() {
        AtomicInteger handled = new AtomicInteger();
        discord.connectGateway();
        discord.client().on(ChatInputInteractionEvent.class, event -> {
            handled.incrementAndGet();
            return Mono.error(new IllegalStateException("boom"));
        }).subscribe();

        user.in(channel).slash("a").emitWithoutWaiting().handler().expectHandlerError("test").awaitCompletion();
        user.in(channel).slash("b").emitWithoutWaiting().handler().expectHandlerError("test").awaitCompletion();

        assertThat(handled).hasValue(2);
    }

    @Test
    void readyEvent_reachesTheListenerWithTheClient() {
        AtomicBoolean seen = new AtomicBoolean();
        discord.connectGateway();
        discord.client().on(discord4j.core.event.domain.lifecycle.ReadyEvent.class, event -> {
            seen.set(event.getClient() == discord.client());
            return Mono.empty();
        }).subscribe();

        discord.emitReady().awaitCompletion();

        assertThat(seen).isTrue();
    }

    // ---------------------------------------------------------------------------------------------
    // Lookups answer from state; unknown ids fail like Discord
    // ---------------------------------------------------------------------------------------------

    @Test
    void lookups_answerFromState() {
        Channel found = discord.client().getChannelById(Snowflake.of("2000")).block();
        Message posted = asGuildChannel(channel).createMessage("hello").block();

        assertThat(found).isSameAs(channel.mock());
        assertThat(asGuildChannel(channel).getMessageById(posted.getId()).block()).isSameAs(posted);
        assertThat(discord.client().getGuildById(Snowflake.of("1000")).block().getId().asString()).isEqualTo("1000");
        assertThat(discord.client().getUserById(Snowflake.of("3000")).block().getId().asString()).isEqualTo("3000");
        guild.member("3000").withRoles("70");
        assertThat(discord.client().getMemberById(Snowflake.of("1000"), Snowflake.of("3000")).block().getRoleIds())
                .containsExactly(Snowflake.of("70"));
        guild.role("70", "Players");
        assertThat(discord.client().getRoleById(Snowflake.of("1000"), Snowflake.of("70")).block().getName()).isEqualTo("Players");
    }

    @Test
    void unknownIds_failLikeDiscord() {
        assertThatThrownBy(() -> discord.client().getChannelById(Snowflake.of("999")).block())
                .isInstanceOf(DiscordRestError.class).hasMessageContaining("Unknown Channel");
        assertThatThrownBy(() -> discord.client().getGuildById(Snowflake.of("999")).block())
                .hasMessageContaining("Unknown Guild");
        assertThatThrownBy(() -> discord.client().getUserById(Snowflake.of("999")).block())
                .hasMessageContaining("Unknown User");
        assertThatThrownBy(() -> discord.client().getRoleById(Snowflake.of("1000"), Snowflake.of("999")).block())
                .hasMessageContaining("Unknown Role");
        assertThatThrownBy(() -> asGuildChannel(channel).getMessageById(Snowflake.of("999")).block())
                .isInstanceOf(DiscordRestError.class).hasMessageContaining("Unknown Message");
        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void deletedChannel_isUnknown_andEmptyLookupCanBeInjected() {
        FakeChannel other = guild.textChannel("2002");
        other.answerLookupsWithNothing();
        channel.delete();

        assertThatThrownBy(() -> discord.client().getChannelById(Snowflake.of("2000")).block())
                .hasMessageContaining("Unknown Channel");
        assertThat(discord.client().getChannelById(Snowflake.of("2002")).block()).isNull();
    }

    // ---------------------------------------------------------------------------------------------
    // Messages: real builders, complete recording
    // ---------------------------------------------------------------------------------------------

    @Test
    void postedMessage_recordsEverythingTheBuilderSet() throws Exception {
        MessageReferenceData reference = new LegacyMessageReferenceSpec()
                .setMessageId(Snowflake.of("555")).setChannelId(Snowflake.of("2000")).setFailIfNotExists(false).asRequest();
        Button button = Button.primary("toggle:1", "One");

        channel.nextMessageId("9999");
        Message created = asGuildChannel(channel).createMessage("content")
                .withComponents(ActionRow.of(button))
                .withMessageReference(reference)
                .withFiles(discord4j.core.spec.MessageCreateFields.File.of("grid.png",
                        new java.io.ByteArrayInputStream("png".getBytes(StandardCharsets.UTF_8))))
                .block();

        FakeMessage message = channel.lastMessage();
        assertThat(created.getId().asString()).isEqualTo("9999");
        assertThat(message.id()).isEqualTo("9999");
        assertThat(message.isFromBot()).isTrue();
        assertThat(message.content()).isEqualTo("content");
        assertThat(message.customIds()).containsExactly("toggle:1");
        assertThat(message.fileNames()).containsExactly("grid.png");
        assertThat(new String(message.files().getFirst().bytes(), StandardCharsets.UTF_8)).isEqualTo("png");
        assertThat(message.messageReference()).get().satisfies(ref -> {
            assertThat(ref.messageId().get().asString()).isEqualTo("555");
            assertThat(ref.failIfNotExists().get()).isFalse();
        });
        assertThat(message.createSpec()).isNotNull();
        assertThat(message.history()).extracting(FakeMessage.Revision::change).containsExactly("created");
        assertThat(discord.nextSnowflake()).isNotEqualTo("9999");
    }

    @Test
    void messageIds_areMonotonicSnowflakes() {
        MessageChannel target = asGuildChannel(channel);
        Message first = target.createMessage("a").block();
        Message second = target.createMessage("b").block();

        assertThat(second.getId().asLong()).isGreaterThan(first.getId().asLong());
    }

    @Test
    void edit_recordsHistory_andClearsAttachments() {
        Message created = asGuildChannel(channel).createMessage("v1")
                .withFiles(discord4j.core.spec.MessageCreateFields.File.of("grid.png",
                        new java.io.ByteArrayInputStream(new byte[]{1})))
                .block();

        created.edit().withContentOrNull("v2").withComponents(ActionRow.of(Button.primary("x", "X")))
                .withAttachmentsOrNull(List.of()).then().block();

        FakeMessage message = channel.lastMessage();
        assertThat(message.content()).isEqualTo("v2");
        assertThat(message.customIds()).containsExactly("x");
        assertThat(message.files()).isEmpty();
        assertThat(message.history()).extracting(FakeMessage.Revision::change).containsExactly("created", "edited");
        assertThat(message.history().getFirst().files()).hasSize(1);
    }

    @Test
    void edit_ofADeletedMessage_failsAsUnknownMessage_andDeleteRemovesItFromTheChannel() {
        Message created = asGuildChannel(channel).createMessage("v1").block();

        created.delete().block();

        assertThat(channel.messages()).isEmpty();
        assertThat(channel.allMessages()).singleElement().extracting(FakeMessage::isDeleted).isEqualTo(true);
        assertThatThrownBy(() -> created.edit().withContentOrNull("late").then().block())
                .hasMessageContaining("Unknown Message");
        assertThatThrownBy(() -> created.delete().block()).hasMessageContaining("Unknown Message");
    }

    @Test
    void failuresCanBeInjected_forPostingEditsAndDeletes() {
        MessageChannel target = asGuildChannel(channel);
        Message existing = target.createMessage("v1").block();

        channel.failPostingWith(new RuntimeException("no permission"));
        assertThatThrownBy(() -> target.createMessage("blocked").block()).hasMessage("no permission");
        channel.failPostingWith(null);

        channel.failNextPostWith(new RuntimeException("once"));
        assertThatThrownBy(() -> target.createMessage("blocked").block()).hasMessage("once");
        assertThat(target.createMessage("fine").block()).isNotNull();

        channel.lastMessage().failEditsWith(new RuntimeException("edit denied")).failDeletionWith(new RuntimeException("delete denied"));
        Message last = target.getMessageById(Snowflake.of(channel.lastMessage().id())).block();
        assertThatThrownBy(() -> last.edit().withContentOrNull("x").then().block()).hasMessage("edit denied");
        assertThatThrownBy(() -> last.delete().block()).hasMessage("delete denied");

        channel.failMessageLookupWith(new RuntimeException("rate limited"));
        assertThatThrownBy(() -> target.getMessageById(existing.getId()).block()).hasMessage("rate limited");

        assertThat(channel.messages()).extracting(FakeMessage::content).containsExactly("v1", "fine");
        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void userMessage_isNotFromTheBot() {
        FakeMessage written = channel.userMessage("3000", "hello");

        assertThat(written.isFromBot()).isFalse();
        assertThat(written.authorId()).isEqualTo("3000");
        assertThat(channel.botMessages()).isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // Members, permissions, avatars
    // ---------------------------------------------------------------------------------------------

    @Test
    void channelMembers_haveRolesBotFlagAndPermissions() {
        channel.member("41", "70", "71");
        channel.member("42").asBot();
        channel.member("43").asAdmin().nicknamed("Boss");

        List<Member> members = asGuildChannel(channel).getMembers().collectList().block();

        assertThat(members).extracting(member -> member.getId().asString()).containsExactly("41", "42", "43");
        assertThat(members.get(0).getRoleIds()).containsExactly(Snowflake.of("70"), Snowflake.of("71"));
        assertThat(members.get(1).isBot()).isTrue();
        assertThat(members.get(2).getDisplayName()).isEqualTo("Boss");
        assertThat(members.get(2).getBasePermissions().block()).isEqualTo(PermissionSet.of(Permission.ADMINISTRATOR));
        assertThat(members.get(0).getBasePermissions().block()).isEqualTo(PermissionSet.none());
    }

    @Test
    void effectivePermissions_followOverridesThenAdministratorThenBasePermissions() {
        guild.member("51").withBasePermissions(PermissionSet.of(Permission.VIEW_CHANNEL));
        guild.member("52").asAdmin();
        guild.member("53");
        channel.permissions("53", PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));
        GuildMessageChannel target = asGuildChannel(channel);

        assertThat(target.getEffectivePermissions(Snowflake.of("51")).block()).isEqualTo(PermissionSet.of(Permission.VIEW_CHANNEL));
        assertThat(target.getEffectivePermissions(Snowflake.of("52")).block()).isEqualTo(PermissionSet.all());
        assertThat(target.getEffectivePermissions(Snowflake.of("53")).block())
                .isEqualTo(PermissionSet.of(Permission.VIEW_CHANNEL, Permission.SEND_MESSAGES));
        assertThat(target.getEffectivePermissions(Snowflake.of("54")).block()).isEqualTo(PermissionSet.none());
    }

    @Test
    void memberListAndGuildLookupFailures_canBeInjected() {
        channel.member("61");
        GuildMessageChannel target = asGuildChannel(channel);

        channel.failMembersWith(new RuntimeException("member chunk timed out"));
        guild.failLookupWith(new RuntimeException("guild unavailable"));

        assertThatThrownBy(() -> target.getMembers().collectList().block()).hasMessage("member chunk timed out");
        assertThatThrownBy(() -> target.getGuild().block()).hasMessage("guild unavailable");
        assertThatThrownBy(() -> discord.client().getGuildById(Snowflake.of("1000")).block()).hasMessage("guild unavailable");

        channel.failMembersWith(null);
        guild.failLookupWith(null);
        assertThat(target.getMembers().collectList().block()).hasSize(1);
        assertThat(target.getGuild().block().getId().asString()).isEqualTo("1000");
    }

    @Test
    void avatars_areServedFromTheRegistry_andUnregisteredOnesAreViolations() {
        byte[] picture = {1, 2, 3};
        FakeMember member = guild.member("71").withAvatar(picture);
        String memberUrl = member.toMember().getEffectiveAvatarUrl();
        discord.user("72").withAvatar(new byte[]{9});
        String userUrl = discord.client().getUserById(Snowflake.of("72")).block().getAvatarUrl();

        assertThat(discord.downloadAvatar(memberUrl)).contains(picture);
        assertThat(discord.downloadAvatar(userUrl)).contains(new byte[]{9});
        assertThat(discord.invariantViolations()).isEmpty();

        assertThat(discord.downloadAvatar("https://cdn.example/unknown.png")).isEmpty();
        assertThat(discord.invariantViolations()).singleElement().asString().contains("https://cdn.example/unknown.png");
        assertThat(discord.avatarDownloads()).hasSize(3);
    }

    @Test
    void avatarsUnavailable_answersNothingWithoutViolation() {
        discord.avatarsUnavailable();

        assertThat(discord.downloadAvatar("https://cdn.example/none.png")).isEmpty();

        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    @Timeout(20)
    void avatarDownloadsOfTheRunningBot_neverTouchTheNetwork() throws Exception {
        MutableClock clock = new MutableClock();
        try (Bot bot = new Bot(discord, clock)) {
            bot.start();
            guild.member("81").withAvatar(new byte[]{7, 7});
            channel.member("81");
            Poll poll = bot.pollStore().createPoll("2000", "1000", "3000", List.of(LocalDate.now(clock).plusDays(3)), null);
            bot.pollStore().toggleVote(poll.getId(), LocalDate.now(clock).plusDays(3), "81");
            bot.pollStore().setViewMode(poll.getId(), Poll.ViewMode.GRID);
            Poll grid = bot.pollStore().findById(poll.getId()).orElseThrow();
            PollAttachmentService attachments = bot.context().getBean(PollAttachmentService.class);

            var image = attachments.buildGridImageFile(grid, Optional.of(Snowflake.of("1000")), discord.client()).block();

            assertThat(image).isPresent();
            assertThat(discord.avatarDownloads()).hasSize(1);
            assertThat(discord.invariantViolations()).isEmpty();

            guild.member("82");
            bot.pollStore().toggleVote(poll.getId(), LocalDate.now(clock).plusDays(3), "82");
            attachments.buildGridImageFile(bot.pollStore().findById(poll.getId()).orElseThrow(),
                    Optional.of(Snowflake.of("1000")), discord.client()).block();
            assertThat(discord.invariantViolations()).singleElement().asString().contains("the scenario provided none");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Interactions: what the bot did with them
    // ---------------------------------------------------------------------------------------------

    @Test
    void slashCommand_deliversRealOptionsAndTheEphemeralReplyIsRecordedInFull() {
        listenToSlash(event -> event.reply()
                .withEphemeral(true)
                .withContent(event.getCommandName() + "/" + event.getOptions().getFirst().getName()
                        + " id=" + event.getOptions().getFirst().getOption("id").flatMap(o -> o.getValue()).orElseThrow().asString()
                        + " role=" + event.getOptions().getFirst().getOption("role").flatMap(o -> o.getValue()).orElseThrow().asSnowflake().asString()
                        + " on=" + event.getOptions().getFirst().getOption("on").flatMap(o -> o.getValue()).orElseThrow().asBoolean()
                        + " n=" + event.getOptions().getFirst().getOption("n").flatMap(o -> o.getValue()).orElseThrow().asLong()
                        + " in=" + event.getInteraction().getChannelId().asString()
                        + " guild=" + event.getInteraction().getGuildId().orElseThrow().asString()
                        + " user=" + event.getInteraction().getUser().getId().asString())
                .withComponents(ActionRow.of(Button.primary("go", "Go"))));

        InteractionHandle handle = user.in(channel).slash("poll").sub("repost")
                .option("id", "42").roleOption("role", "70").option("on", true).option("n", 5L).emit();

        assertThat(handle.initialResponse()).contains(InteractionHandle.Response.REPLY);
        assertThat(handle.isEphemeral()).isTrue();
        assertThat(handle.content()).isEqualTo("poll/repost id=42 role=70 on=true n=5 in=2000 guild=1000 user=3000");
        assertThat(handle.buttons()).extracting(Button::getCustomId).containsExactly("go");
        assertThat(handle.reply().isEphemeral()).isTrue();
        assertThat(channel.messages()).as("an ephemeral reply is not a channel message").isEmpty();
        assertThat(handle.description()).contains("/poll repost").contains("user 3000");
        assertThat(discord.invariantViolations()).isEmpty();
    }

    @Test
    void optionsKeepTheirType_soReadingThemWithTheWrongTypeFails() {
        AtomicBoolean failed = new AtomicBoolean();
        listenToSlash(event -> {
            try {
                event.getOption("name").orElseThrow().getValue().orElseThrow().asBoolean();
            } catch (RuntimeException wrongType) {
                failed.set(true);
            }
            return event.reply("done");
        });

        user.in(channel).slash("x").option("name", "text").emit();

        assertThat(failed).isTrue();
    }

    @Test
    void publicReply_isAChannelMessageOfTheBot() {
        listenToSlash(event -> event.reply("hello everyone"));

        InteractionHandle handle = user.in(channel).slash("hi").emit();

        assertThat(handle.isEphemeral()).isFalse();
        assertThat(channel.messages()).containsExactly(handle.reply());
        assertThat(handle.reply().isFromBot()).isTrue();
    }

    @Test
    void deferredReply_isFilledInByEditReply_andFollowupsAreCollected() {
        listenToSlash(event -> event.deferReply().withEphemeral(true)
                .then(event.editReply("working").withComponents(ActionRow.of(Button.primary("c", "C"))))
                .then(event.createFollowup("extra").withEphemeral(true))
                .then());

        InteractionHandle handle = user.in(channel).slash("slow").emit();

        assertThat(handle.initialResponse()).contains(InteractionHandle.Response.DEFER_REPLY);
        assertThat(handle.content()).isEqualTo("working");
        assertThat(handle.reply().isThinking()).isFalse();
        assertThat(handle.buttons()).hasSize(1);
        assertThat(handle.followups()).singleElement().satisfies(followup -> {
            assertThat(followup.content()).isEqualTo("extra");
            assertThat(followup.isEphemeral()).isTrue();
        });
        assertThat(handle.calls()).hasSize(3);
    }

    @Test
    void deletedReply_isMarkedDeleted() {
        listenToSlash(event -> event.reply("gone soon").then(event.deleteReply()));

        InteractionHandle handle = user.in(channel).slash("flash").emit();

        assertThat(handle.message().isDeleted()).isTrue();
        assertThat(channel.messages()).isEmpty();
    }

    @Test
    void editReplyBeforeAnyResponse_isDetected() {
        listenToSlash(event -> event.editReply("too early").onErrorResume(error -> Mono.empty()).then());

        user.in(channel).slash("early").emit().expectNoInitialResponse("the bot only calls editReply");

        assertThat(discord.invariantViolations()).singleElement().asString().contains("editReply").contains("before answering");
    }

    @Test
    void anEventMethodThatIsNotModelled_failsInsteadOfTalkingToTheNetwork() {
        listenToSlash(event -> event.presentModal("t", "id", List.of()).onErrorResume(error -> Mono.empty()));

        user.in(channel).slash("modal").emit().expectNoInitialResponse("modals are not modelled");

        assertThat(discord.invariantViolations()).anyMatch(problem -> problem.contains("createInteractionResponse")
                || problem.contains("not modelled"));
    }

    @Test
    void buttonClick_usesTheCustomIdOfARenderedButton_andEditsTheMessageItSitsOn() {
        asGuildChannel(channel).createMessage("poll").withComponents(ActionRow.of(Button.primary("toggle:7:2030-01-01", "Jan 1"))).block();
        FakeMessage poll = channel.lastMessage();
        discord.connectGateway();
        List<String> seenIds = new ArrayList<>();
        discord.client().on(ButtonInteractionEvent.class, event -> {
            seenIds.add(event.getCustomId() + "@" + event.getMessageId().asString());
            return event.edit().withContent("changed");
        }).subscribe();

        InteractionHandle click = user.in(channel).clicks(poll.button("toggle:")).emit();

        assertThat(seenIds).containsExactly("toggle:7:2030-01-01@" + poll.id());
        assertThat(click.initialResponse()).contains(InteractionHandle.Response.EDIT);
        assertThat(poll.content()).isEqualTo("changed");
        assertThat(poll.customIds()).as("fields the edit did not set stay").containsExactly("toggle:7:2030-01-01");
        assertThat(poll.history()).extracting(FakeMessage.Revision::change).containsExactly("created", "updated");
    }

    @Test
    void deferredEdit_leavesTheSourceMessageAlone_andDeleteReplyDeletesIt() {
        asGuildChannel(channel).createMessage("ephemeral-like").withComponents(ActionRow.of(Button.primary("b", "B"))).block();
        FakeMessage source = channel.lastMessage();
        discord.connectGateway();
        discord.client().on(ButtonInteractionEvent.class, event -> event.deferEdit().then(event.deleteReply())).subscribe();

        InteractionHandle click = user.in(channel).clicks(source.button("b")).emit();

        assertThat(click.initialResponse()).contains(InteractionHandle.Response.DEFER_EDIT);
        assertThat(click.message()).isSameAs(source);
        assertThat(source.isDeleted()).isTrue();
        assertThat(source.content()).isEqualTo("ephemeral-like");
    }

    @Test
    void selectMenu_acceptsOnlyWhatAUserCouldChoose() {
        SelectMenu menu = SelectMenu.of("pick", SelectMenu.Option.of("A", "a"), SelectMenu.Option.of("B", "b"))
                .withMinValues(1).withMaxValues(1);
        asGuildChannel(channel).createMessage("menu").withComponents(ActionRow.of(menu)).block();
        FakeMessage message = channel.lastMessage();
        discord.connectGateway();
        List<List<String>> chosen = new ArrayList<>();
        discord.client().on(SelectMenuInteractionEvent.class, event -> {
            chosen.add(event.getValues());
            return event.deferEdit();
        }).subscribe();

        user.in(channel).selects(message.selectMenus().getFirst(), "b").emit();

        assertThat(chosen).containsExactly(List.of("b"));
        assertThatThrownBy(() -> user.in(channel).selects(message.selectMenus().getFirst(), "zzz"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("offers [a, b]");
        assertThatThrownBy(() -> user.in(channel).selects(message.selectMenus().getFirst()))
                .isInstanceOf(AssertionError.class).hasMessageContaining("allows 1-1 values");
        assertThatThrownBy(() -> user.in(channel).selects(message.selectMenus().getFirst(), "a", "b"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("allows 1-1 values");
    }

    @Test
    void forgedSelect_deliversWhatAnHonestClientCouldNotSend() {
        discord.connectGateway();
        List<String> seen = new ArrayList<>();
        discord.client().on(SelectMenuInteractionEvent.class, event -> {
            seen.add(event.getCustomId() + event.getValues());
            return event.reply("expired");
        }).subscribe();

        InteractionHandle handle = user.in(channel).forgedSelect("when:first", "legacy id", "x", "y").emit();

        assertThat(seen).containsExactly("when:first[x, y]");
        assertThat(handle.content()).isEqualTo("expired");
        assertThat(handle.description()).contains("forged: legacy id");
    }

    @Test
    void disabledComponents_cannotBeUsed_andDeletedMessagesLoseTheirComponents() {
        SelectMenu disabled = SelectMenu.of("off", SelectMenu.Option.of("A", "a")).disabled();
        asGuildChannel(channel).createMessage("x")
                .withComponents(ActionRow.of(disabled), ActionRow.of(Button.primary("dead", "D").disabled()), ActionRow.of(Button.primary("live", "L")))
                .block();
        FakeMessage message = channel.lastMessage();

        assertThatThrownBy(() -> user.in(channel).selects(message, message.selectMenus().getFirst(), "a"))
                .hasMessageContaining("disabled");
        assertThatThrownBy(() -> user.in(channel).clicks(message.button("dead")))
                .hasMessageContaining("disabled");

        message.channel().allMessages();
        asGuildChannel(channel).getMessageById(Snowflake.of(message.id())).block().delete().block();
        assertThatThrownBy(() -> user.in(channel).clicks(message, message.button("live")).emit())
                .hasMessageContaining("was deleted");
    }

    @Test
    void clickingAComponentThatIsOnSeveralMessagesOrNone_mustBeSpecific() {
        MessageChannel target = asGuildChannel(channel);
        target.createMessage("one").withComponents(ActionRow.of(Button.primary("same", "S"))).block();
        target.createMessage("two").withComponents(ActionRow.of(Button.primary("same", "S"))).block();
        Button same = channel.messages().getFirst().button("same");

        assertThatThrownBy(() -> user.in(channel).clicks(same)).hasMessageContaining("exactly one message");
        assertThatThrownBy(() -> user.in(channel).clicks(channel.messages().getFirst(), Button.primary("other", "O")))
                .hasMessageContaining("not on message");
    }

    @Test
    void messageCommand_resolvesTheTargetMessage_andPermissionsComeFromTheGuildMember() {
        guild.member("3000").asAdmin();
        Message posted = asGuildChannel(channel).createMessage("a poll").block();
        FakeMessage target = channel.lastMessage();
        discord.connectGateway();
        discord.client().on(MessageInteractionEvent.class, event -> event.getInteraction().getMember()
                .map(Member::getBasePermissions).orElseThrow()
                .flatMap(permissions -> event.reply()
                        .withEphemeral(true)
                        .withContent(event.getCommandName() + " on " + event.getResolvedMessage().getId().asString()
                                + " admin=" + permissions.contains(Permission.ADMINISTRATOR)))).subscribe();

        InteractionHandle handle = user.in(channel).messageCommand("Reopen poll", target).emit();

        assertThat(posted.getId().asString()).isEqualTo(target.id());
        assertThat(handle.content()).isEqualTo("Reopen poll on " + target.id() + " admin=true");
        assertThat(handle.isEphemeral()).isTrue();
    }

    @Test
    void interactionInADirectMessage_carriesAUserButNoMemberAndNoGuild() {
        FakeChannel dm = discord.dmChannel("4000");
        listenToSlash(event -> event.reply("guild=" + event.getInteraction().getGuildId().isPresent()
                + " member=" + event.getInteraction().getMember().isPresent()
                + " user=" + event.getInteraction().getUser().getId().asString()));

        InteractionHandle handle = user.in(dm).slash("when").emit();

        assertThat(handle.content()).isEqualTo("guild=false member=false user=3000");
        assertThat(dm.kind()).isEqualTo(FakeChannel.Kind.DIRECT_MESSAGE);
        assertThatThrownBy(dm::guild).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void replyToAnotherMessage_isRecordedWithItsReference() {
        FakeMessage poll = channel.userMessage("3000", "the poll");
        MessageReferenceData reference = new LegacyMessageReferenceSpec()
                .setMessageId(Snowflake.of(poll.id())).setChannelId(Snowflake.of(channel.id())).setFailIfNotExists(false).asRequest();

        asGuildChannel(channel).createMessage("Reminder: please respond to the poll above\n<@41>").withMessageReference(reference).block();

        FakeMessage reminder = channel.lastMessage();
        assertThat(reminder.messageReference()).get().satisfies(ref -> assertThat(ref.messageId().get().asString()).isEqualTo(poll.id()));
        assertThat(reminder.content()).contains("<@41>");
    }

    // ---------------------------------------------------------------------------------------------
    // Waiting
    // ---------------------------------------------------------------------------------------------

    @Test
    void await_pollsUntilAsynchronousWorkHasHappened() {
        MessageChannel target = asGuildChannel(channel);
        Mono.delay(Duration.ofMillis(100)).flatMap(tick -> target.createMessage("late")).subscribe();

        assertThat(channel.messages()).isEmpty();
        Await.untilAsserted(() -> assertThat(channel.messages()).hasSize(1));
        Await.until("the message is there", () -> !channel.messages().isEmpty());
    }

    @Test
    void await_failsWithTheLastAssertionOrADescription() {
        assertThatThrownBy(() -> Await.untilAsserted(Duration.ofMillis(100), () -> assertThat(channel.messages()).hasSize(1)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Expected size: 1");
        assertThatThrownBy(() -> Await.until(Duration.ofMillis(100), "a message exists", () -> !channel.messages().isEmpty()))
                .hasMessageContaining("waiting until a message exists");
    }

    @Test
    void staysFalse_detectsSomethingThatHappensWithinTheWindow() {
        MessageChannel target = asGuildChannel(channel);
        Await.staysFalse(Duration.ofMillis(100), "a message is posted", () -> !channel.messages().isEmpty());

        Mono.delay(Duration.ofMillis(30)).flatMap(tick -> target.createMessage("surprise")).subscribe();
        assertThatThrownBy(() -> Await.staysFalse(Duration.ofMillis(500), "a message is posted", () -> !channel.messages().isEmpty()))
                .hasMessageContaining("a message is posted");
    }

    @Test
    void flux_of_members_isFreshOnEveryCall() {
        channel.member("91");
        Flux<Member> members = asGuildChannel(channel).getMembers();

        assertThat(members.collectList().block()).hasSize(1);
        channel.member("92");
        assertThat(members.collectList().block()).hasSize(2);
    }
}
