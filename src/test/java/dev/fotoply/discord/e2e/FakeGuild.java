package dev.fotoply.discord.e2e;

import discord4j.common.util.Snowflake;
import discord4j.core.object.entity.Guild;
import discord4j.core.object.entity.Role;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A guild: its channels, its members and the roles that exist in it. */
public final class FakeGuild {

    private final FakeDiscord discord;
    private final String id;
    private final Map<String, FakeChannel> channels = new LinkedHashMap<>();
    private final Map<String, FakeMember> members = new LinkedHashMap<>();
    private final Map<String, Role> roles = new LinkedHashMap<>();
    private RuntimeException lookupFailure;
    private final Guild mock;

    FakeGuild(FakeDiscord discord, String id) {
        this.discord = discord;
        this.id = id;
        this.mock = Strict.mockOf(discord, Guild.class, "guild " + id)
                .on("getId()", invocation -> Snowflake.of(id))
                .on("getMemberById(Snowflake)", invocation -> Mono.defer(() -> {
                    String userId = ((Snowflake) invocation.getArgument(0)).asString();
                    FakeMember member = members.get(userId);
                    return member == null ? Mono.error(DiscordRestError.unknownMember()) : Mono.just(member.toMember());
                }))
                .build();
    }

    public String id() {
        return id;
    }

    /** A text channel of this guild; the first call creates it, later calls return it. */
    public FakeChannel textChannel(String channelId) {
        return channels.computeIfAbsent(channelId, key -> discord.register(new FakeChannel(discord, key, this, FakeChannel.Kind.GUILD_TEXT)));
    }

    /** A channel that cannot carry messages (a category), for destinations that must be refused. */
    public FakeChannel categoryChannel(String channelId) {
        return channels.computeIfAbsent(channelId, key -> discord.register(new FakeChannel(discord, key, this, FakeChannel.Kind.CATEGORY)));
    }

    /** The user's membership of this guild; the first call creates it with no roles and no permissions. */
    public FakeMember member(String userId) {
        return members.computeIfAbsent(userId, key -> new FakeMember(discord, this, discord.user(key)));
    }

    public FakeMember member(FakeUser user) {
        return member(user.id());
    }

    /** The user leaves the guild: no longer a member, and no longer among those who can see its channels. */
    public FakeGuild removeMember(String userId) {
        members.remove(userId);
        channels.values().forEach(channel -> channel.forget(userId));
        return this;
    }

    /** Declares that a role exists in this guild, as the bot can only resolve roles that exist. */
    public FakeGuild role(String roleId, String name) {
        Role role = Strict.mockOf(discord, Role.class, "role " + roleId + " in guild " + id)
                .on("getId()", invocation -> Snowflake.of(roleId))
                .on("getName()", invocation -> name)
                .on("getMention()", invocation -> "<@&" + roleId + ">")
                .build();
        roles.put(roleId, role);
        return this;
    }

    public List<FakeChannel> channels() {
        return new ArrayList<>(channels.values());
    }

    /** Every guild lookup (by id, and through a channel's {@code getGuild()}) fails with {@code error}; {@code null} lifts it. */
    public FakeGuild failLookupWith(RuntimeException error) {
        this.lookupFailure = error;
        return this;
    }

    Guild mock() {
        return mock;
    }

    RuntimeException lookupFailure() {
        return lookupFailure;
    }

    Mono<Role> role(Snowflake roleId) {
        Role role = roles.get(roleId.asString());
        return role == null ? Mono.error(DiscordRestError.unknownRole()) : Mono.just(role);
    }

    Map<String, FakeMember> membersById() {
        return members;
    }

    @Override
    public String toString() {
        return "FakeGuild{" + id + "}";
    }
}
