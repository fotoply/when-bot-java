package dev.fotoply.discord.e2e;

import discord4j.core.object.entity.User;
import discord4j.discordjson.Id;
import discord4j.discordjson.json.UserData;
import discord4j.discordjson.possible.Possible;

import java.util.Optional;

/**
 * A Discord account. Ids must be numeric, as real snowflakes are. A user acts in a channel through
 * {@link #in(FakeChannel)}; what the user may do in a guild is held by the guild's {@link FakeMember}.
 */
public final class FakeUser {

    private final FakeDiscord discord;
    private final String id;
    private String username;
    private String globalName;
    private boolean bot;
    private String avatarHash;

    FakeUser(FakeDiscord discord, String id) {
        this.discord = discord;
        this.id = id;
        this.username = "user" + id;
    }

    public String id() {
        return id;
    }

    /** The name other members see on this account; unset by default, so the username shows. */
    public FakeUser named(String globalName) {
        this.globalName = globalName;
        return this;
    }

    public FakeUser asBot() {
        this.bot = true;
        return this;
    }

    /** Gives the account a profile picture the avatar download will return {@code bytes} for. */
    public FakeUser withAvatar(byte[] bytes) {
        this.avatarHash = "avatar" + id;
        discord.registerAvatar(toUser().getAvatarUrl(), bytes);
        return this;
    }

    /** Starts building what this user does in {@code channel}: slash commands, clicks and selections. */
    public Interactions.UserInChannel in(FakeChannel channel) {
        return new Interactions.UserInChannel(discord, this, channel);
    }

    UserData toUserData() {
        return UserData.builder()
                .id(Id.of(id))
                .username(username)
                .discriminator("0")
                .globalName(Optional.ofNullable(globalName))
                .avatar(Optional.ofNullable(avatarHash))
                .bot(bot ? Possible.of(true) : Possible.absent())
                .build();
    }

    User toUser() {
        return new User(discord.client(), toUserData());
    }

    @Override
    public String toString() {
        return "FakeUser{" + id + "}";
    }
}
