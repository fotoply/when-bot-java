package dev.fotoply.discord.store;

import dev.fotoply.discord.service.ConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fotoply.discord.service.ReminderService;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static dev.fotoply.discord.TestDates.dates;
import static dev.fotoply.discord.TestDates.date;

class ReminderServiceStoreBackedEligibilityTest {

    @TempDir
    Path tempDir;

    @Test
    void responseStatus_whenPermissionLookupErrors_keepsChannelEligibilityWithoutCrashing() throws Exception {
        Path db = tempDir.resolve("when.db");
        ObjectMapper mapper = new ObjectMapper();

        try (PollStore store = new PollStore(mapper, db)) {
            Poll poll = store.createPoll("1001", "creator", dates("2026-04-19"), null);
            store.toggleVote(poll.getId(), date("2026-04-19"), "9001");
            Poll reloaded = store.findById(poll.getId()).orElseThrow();

            GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
            GuildMessageChannel channel = mock(GuildMessageChannel.class);
            Guild guild = mock(Guild.class);
            Member responder = member("9001", false, Set.of());
            Member missing = member("9002", false, Set.of());

            when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
            when(channel.getMembers()).thenReturn(Flux.just(responder));
            when(channel.getGuild()).thenReturn(Mono.just(guild));
            when(guild.getMembers()).thenReturn(Flux.just(responder, missing));
            when(channel.getEffectivePermissions(Snowflake.of("9002")))
                    .thenReturn(Mono.error(new IllegalStateException("permission lookup failed")));

            ReminderService service = new ReminderService(client, store, new ConfigService(store), Clock.systemUTC());
            ReminderService.PollResponseStatus status = service.responseStatusForPoll(reloaded).block();

            assertThat(status).isNotNull();
            assertThat(status.eligibleIds()).containsExactly("9001");
            assertThat(status.nonResponderIds()).isEmpty();
        }
    }

    @Test
    void responseStatus_whenFallbackMemberCannotViewChannel_excludesMember() throws Exception {
        Path db = tempDir.resolve("when.db");
        ObjectMapper mapper = new ObjectMapper();

        try (PollStore store = new PollStore(mapper, db)) {
            Poll poll = store.createPoll("1001", "creator", dates("2026-04-19"), null);
            store.toggleVote(poll.getId(), date("2026-04-19"), "9001");
            Poll reloaded = store.findById(poll.getId()).orElseThrow();

            GatewayDiscordClient client = mock(GatewayDiscordClient.class, RETURNS_DEEP_STUBS);
            GuildMessageChannel channel = mock(GuildMessageChannel.class);
            Guild guild = mock(Guild.class);
            Member responder = member("9001", false, Set.of());
            Member hidden = member("9002", false, Set.of());

            when(client.getChannelById(Snowflake.of("1001")).ofType(GuildMessageChannel.class)).thenReturn(Mono.just(channel));
            when(channel.getMembers()).thenReturn(Flux.just(responder));
            when(channel.getGuild()).thenReturn(Mono.just(guild));
            when(guild.getMembers()).thenReturn(Flux.just(responder, hidden));
            when(channel.getEffectivePermissions(Snowflake.of("9002")))
                    .thenReturn(Mono.just(PermissionSet.none()));

            ReminderService service = new ReminderService(client, store, new ConfigService(store), Clock.systemUTC());
            ReminderService.PollResponseStatus status = service.responseStatusForPoll(reloaded).block();

            assertThat(status).isNotNull();
            assertThat(status.eligibleIds()).containsExactly("9001");
            assertThat(status.nonResponderIds()).isEmpty();
        }
    }

    private static Member member(String userId, boolean bot, Set<String> roleIds) {
        Member member = mock(Member.class);
        when(member.isBot()).thenReturn(bot);
        when(member.getId()).thenReturn(Snowflake.of(userId));
        when(member.getRoleIds()).thenReturn(roleIds.stream().map(Snowflake::of).collect(java.util.stream.Collectors.toSet()));
        return member;
    }
}


