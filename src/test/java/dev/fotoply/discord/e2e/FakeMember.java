package dev.fotoply.discord.e2e;

import discord4j.common.util.Snowflake;
import discord4j.core.object.entity.Member;
import discord4j.discordjson.Id;
import discord4j.discordjson.json.MemberData;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** A user's membership of a guild: roles, the permissions those roles grant, nickname and avatar. */
public final class FakeMember {

    private final FakeDiscord discord;
    private final FakeGuild guild;
    private final FakeUser user;
    private final Set<String> roleIds = new LinkedHashSet<>();
    private PermissionSet basePermissions = PermissionSet.none();
    private String nickname;
    private String avatarHash;

    FakeMember(FakeDiscord discord, FakeGuild guild, FakeUser user) {
        this.discord = discord;
        this.guild = guild;
        this.user = user;
    }

    public FakeUser user() {
        return user;
    }

    public String id() {
        return user.id();
    }

    public FakeGuild guild() {
        return guild;
    }

    public Set<String> roleIds() {
        return Set.copyOf(roleIds);
    }

    public FakeMember withRoles(String... roles) {
        roleIds.addAll(List.of(roles));
        return this;
    }

    /** The guild-wide permissions the member's roles grant (what {@code Member.getBasePermissions()} answers). */
    public FakeMember withBasePermissions(PermissionSet permissions) {
        this.basePermissions = permissions;
        return this;
    }

    public FakeMember asAdmin() {
        return withBasePermissions(PermissionSet.of(Permission.ADMINISTRATOR));
    }

    public FakeMember asBot() {
        user.asBot();
        return this;
    }

    public FakeMember nicknamed(String nick) {
        this.nickname = nick;
        return this;
    }

    /** Gives the member a server profile picture the avatar download will return {@code bytes} for. */
    public FakeMember withAvatar(byte[] bytes) {
        this.avatarHash = "memberavatar" + user.id();
        discord.registerAvatar(toMember().getEffectiveAvatarUrl(), bytes);
        return this;
    }

    PermissionSet basePermissions() {
        return basePermissions;
    }

    MemberData toMemberData() {
        List<Id> roles = new ArrayList<>();
        roleIds.forEach(role -> roles.add(Id.of(role)));
        var builder = MemberData.builder()
                .user(user.toUserData())
                .roles(roles)
                .joinedAt(Optional.of("2024-01-01T00:00:00.000000+00:00"))
                .deaf(false)
                .mute(false)
                .avatar(Optional.ofNullable(avatarHash));
        if (nickname != null) {
            builder.nick(discord4j.discordjson.possible.Possible.of(Optional.of(nickname)));
        }
        return builder.build();
    }

    /** A real Discord4J member whose only fake part is the permission lookup, which would need the guild's role cache. */
    Member toMember() {
        long guildId = Snowflake.asLong(guild.id());
        Member member = mock(Member.class, withSettings()
                .useConstructor(discord.client(), toMemberData(), guildId)
                .defaultAnswer(CALLS_REAL_METHODS));
        doReturn(Mono.just(basePermissions)).when(member).getBasePermissions();
        return member;
    }

    @Override
    public String toString() {
        return "FakeMember{user=" + user.id() + ", guild=" + guild.id() + ", roles=" + roleIds + "}";
    }
}
