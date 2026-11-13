package dev.fotoply.discord.e2e;

/**
 * What Discord answers when a request is refused. The message carries the status, the Discord error
 * code and its text, like the message of Discord4J's {@code ClientException} does, because the bot
 * recognises "Unknown Message" and "Unknown Channel" by that text.
 */
public final class DiscordRestError extends RuntimeException {

    private final int status;
    private final int code;

    public DiscordRestError(int status, int code, String text) {
        super(status + " {\"message\": \"" + text + "\", \"code\": " + code + "}");
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public int code() {
        return code;
    }

    public static DiscordRestError unknownChannel() {
        return new DiscordRestError(404, 10003, "Unknown Channel");
    }

    public static DiscordRestError unknownGuild() {
        return new DiscordRestError(404, 10004, "Unknown Guild");
    }

    public static DiscordRestError unknownMember() {
        return new DiscordRestError(404, 10007, "Unknown Member");
    }

    public static DiscordRestError unknownMessage() {
        return new DiscordRestError(404, 10008, "Unknown Message");
    }

    public static DiscordRestError unknownRole() {
        return new DiscordRestError(404, 10011, "Unknown Role");
    }

    public static DiscordRestError unknownUser() {
        return new DiscordRestError(404, 10013, "Unknown User");
    }

    public static DiscordRestError unknownWebhook() {
        return new DiscordRestError(404, 10015, "Unknown Webhook");
    }

    public static DiscordRestError missingPermissions() {
        return new DiscordRestError(403, 50013, "Missing Permissions");
    }

    public static DiscordRestError alreadyAcknowledged() {
        return new DiscordRestError(400, 40060, "Interaction has already been acknowledged.");
    }

    public static DiscordRestError invalidFormBody(String detail) {
        return new DiscordRestError(400, 50035, "Invalid Form Body: " + detail);
    }
}
