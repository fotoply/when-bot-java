package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.listeners.Replies;
import dev.fotoply.discord.service.PollMessageService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.store.Poll;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildChannel;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.rest.util.Permission;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

@Component
public class PollCommandHandler implements SlashCommandHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollCommandHandler.class);
    private static final int DISCORD_MESSAGE_LIMIT = 2000;

    private final PollService pollService;
    private final PollMessageService pollMessageService;

    public PollCommandHandler(PollService pollService, PollMessageService pollMessageService) {
        this.pollService = pollService;
        this.pollMessageService = pollMessageService;
    }

    @Override
    public String commandName() {
        return "poll";
    }

    @Override
    public Mono<Void> handle(ChatInputInteractionEvent event) {
        // Polls live in servers, so there is nothing to list or repost in a direct message.
        if (event.getInteraction().getGuildId().isEmpty()) {
            return Replies.ephemeral(event, "The /poll command only works in a server.");
        }
        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty()) {
            return Replies.ephemeral(event, "Missing subcommand");
        }

        return switch (sub.get().getName()) {
            case "list" -> handleList(event);
            case "repost" -> handleRepost(event, sub.get());
            default -> Replies.ephemeral(event, "Unknown poll subcommand");
        };
    }

    private Mono<Void> handleList(ChatInputInteractionEvent event) {
        List<Poll> open = pollService.listOpenPollsInGuild(guildIdOf(event));
        if (open.isEmpty()) {
            return Replies.ephemeral(event, "No open polls.");
        }

        return Replies.ephemeral(event, renderOpenPollList(open));
    }

    /**
     * A busy guild can accumulate more open polls than fit in one message, and Discord rejects the
     * whole reply when that happens - which shows up as the command simply never answering. Drop the
     * overflow instead and say how many were left out.
     */
    private static String renderOpenPollList(List<Poll> open) {
        StringBuilder builder = new StringBuilder("Open polls:\n");
        for (int i = 0; i < open.size(); i++) {
            Poll poll = open.get(i);
            String line = "- #" + poll.getId() + " in <#" + poll.getChannelId() + ">\n";
            String remainderNotice = "... and " + (open.size() - i) + " more\n";
            if (builder.length() + line.length() + remainderNotice.length() > DISCORD_MESSAGE_LIMIT) {
                return builder.append(remainderNotice).toString();
            }
            builder.append(line);
        }
        return builder.toString();
    }

    private Mono<Void> handleRepost(ChatInputInteractionEvent event, ApplicationCommandInteractionOption subcommand) {
        String pollId = subcommand.getOption("id")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(value -> value.asString())
                .orElse("");
        // /poll list prints ids as "#id", so that is how people paste them.
        pollId = pollId.strip();
        if (pollId.startsWith("#")) {
            pollId = pollId.substring(1).strip();
        }

        String guildId = guildIdOf(event);
        // A poll from another guild is none of this guild's business, so it is simply unknown here.
        // Polls from before guilds were recorded carry no guild and are still found by their id.
        Optional<Poll> maybePoll = pollService.findPoll(pollId)
                .filter(candidate -> candidate.getGuildId() == null || candidate.getGuildId().equals(guildId));
        if (maybePoll.isEmpty()) {
            return Replies.ephemeral(event, "Unknown poll id");
        }

        Poll poll = maybePoll.get();
        String requester = event.getInteraction().getUser().getId().asString();
        if (!poll.getCreatorId().equals(requester)) {
            return Replies.ephemeral(event, "Only the poll creator can repost.");
        }

        Mono<MessageChannel> targetChannelMono = subcommand.getOption("channel")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(value -> value.asChannel().ofType(MessageChannel.class))
                .orElseGet(() -> event.getInteraction().getChannel().ofType(MessageChannel.class));

        // Resolving the channel, fetching members and rendering the grid image can outlast Discord's
        // 3 second window for a first response, so acknowledge before doing any of it.
        return event.deferReply().withEphemeral(true)
                .then(targetChannelMono
                        .flatMap(channel -> mayPostIn(channel, event.getInteraction().getUser().getId(), guildId)
                                .flatMap(allowed -> allowed
                                        ? repostToChannel(event, poll, channel).thenReturn("Poll reposted.")
                                        : Mono.just("You need permission to send messages in the destination channel.")))
                        .defaultIfEmpty("Destination must be a text-sendable channel.")
                        .onErrorResume(repostError -> {
                            LOGGER.warn("Failed reposting poll {}", poll.getId(), repostError);
                            return Mono.just("Failed to repost poll.");
                        }))
                .flatMap(event::editReply)
                .then();
    }

    private static @Nullable String guildIdOf(ChatInputInteractionEvent event) {
        return event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
    }

    /**
     * The bot posts on the requester's behalf, so it only posts where the requester could have
     * posted themselves: a channel of the guild the command was used in, which they can see and
     * write to. Outside a guild the only possible destination is the DM the command came from.
     */
    private static Mono<Boolean> mayPostIn(MessageChannel channel, Snowflake requesterId, @Nullable String guildId) {
        if (!(channel instanceof GuildChannel guildChannel)) {
            return Mono.just(true);
        }
        if (!guildChannel.getGuildId().asString().equals(guildId)) {
            return Mono.just(false);
        }
        return guildChannel.getEffectivePermissions(requesterId)
                .map(permissions -> permissions.contains(Permission.VIEW_CHANNEL) && permissions.contains(Permission.SEND_MESSAGES));
    }

    private Mono<Void> repostToChannel(ChatInputInteractionEvent event, Poll poll, MessageChannel channel) {
        return pollMessageService.post(channel, poll, event.getInteraction().getGuildId())
                .flatMap(message -> {
                    if (!poll.isClosed() && poll.getMessageId() != null) {
                        event.getClient().getChannelById(Snowflake.of(poll.getChannelId()))
                                .ofType(MessageChannel.class)
                                .flatMap(ch -> ch.getMessageById(Snowflake.of(poll.getMessageId())))
                                .flatMap(Message::delete)
                                .onErrorResume(deleteError -> {
                                    LOGGER.warn("Failed deleting previous poll message {} during repost for poll {}", poll.getMessageId(), poll.getId(), deleteError);
                                    return Mono.empty();
                                })
                                .subscribe();
                    }

                    try {
                        pollService.linkPollMessage(poll.getId(), channel.getId().asString(), message.getId().asString());
                    } catch (Exception e) {
                        return Mono.error(e);
                    }
                    return Mono.<Void>empty();
                });
    }
}
