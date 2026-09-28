package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.listeners.PollAttachmentService;
import dev.fotoply.discord.service.PollService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.PollRender;
import discord4j.common.util.Snowflake;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.MessageCreateMono;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class PollCommandHandler implements SlashCommandHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollCommandHandler.class);
    private static final int DISCORD_MESSAGE_LIMIT = 2000;

    private final PollService pollService;
    private final PollAttachmentService pollAttachmentService;
    private final ReminderService reminderService;

    public PollCommandHandler(PollService pollService, PollAttachmentService pollAttachmentService, ReminderService reminderService) {
        this.pollService = pollService;
        this.pollAttachmentService = pollAttachmentService;
        this.reminderService = reminderService;
    }

    @Override
    public String commandName() {
        return "poll";
    }

    @Override
    public Mono<Void> handle(ChatInputInteractionEvent event) {
        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Missing subcommand");
        }

        return switch (sub.get().getName()) {
            case "list" -> handleList(event);
            case "repost" -> handleRepost(event, sub.get());
            default -> event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown poll subcommand");
        };
    }

    private Mono<Void> handleList(ChatInputInteractionEvent event) {
        List<Poll> open = pollService.listOpenPolls();
        if (open.isEmpty()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("No open polls.");
        }

        return event.reply()
                .withEphemeral(true)
                .withContent(renderOpenPollList(open));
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

        Optional<Poll> maybePoll = pollService.findPoll(pollId);
        if (maybePoll.isEmpty()) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Unknown poll id");
        }

        Poll poll = maybePoll.get();
        String requester = event.getInteraction().getUser().getId().asString();
        if (!poll.getCreatorId().equals(requester)) {
            return event.reply()
                    .withEphemeral(true)
                    .withContent("Only the poll creator can repost.");
        }

        Mono<MessageChannel> targetChannelMono = subcommand.getOption("channel")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(value -> value.asChannel().ofType(MessageChannel.class))
                .orElseGet(() -> event.getInteraction().getChannel().ofType(MessageChannel.class));

        // Resolving the channel, fetching members and rendering the grid image can outlast Discord's
        // 3 second window for a first response, so acknowledge before doing any of it.
        return event.deferReply().withEphemeral(true)
                .then(targetChannelMono
                        .flatMap(channel -> repostToChannel(event, poll, channel).thenReturn("Poll reposted."))
                        .defaultIfEmpty("Destination must be a text-sendable channel.")
                        .onErrorResume(repostError -> {
                            LOGGER.warn("Failed reposting poll {}", poll.getId(), repostError);
                            return Mono.just("Failed to repost poll.");
                        }))
                .flatMap(event::editReply)
                .then();
    }

    private Mono<Void> repostToChannel(ChatInputInteractionEvent event, Poll poll, MessageChannel channel) {
        Mono<Set<String>> nonRespondersMono = reminderService == null
                ? Mono.just(Set.of())
                : reminderService.nonRespondersForPoll(poll).defaultIfEmpty(Set.of());
        return nonRespondersMono
                .flatMap(nonResponders -> pollAttachmentService.buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                        .flatMap(gridImage -> {
                            MessageCreateMono createMono = channel.createMessage(PollRender.buildContent(poll, nonResponders))
                                    .withComponents(PollRender.buildComponents(poll));
                            if (gridImage.isPresent()) {
                                createMono = createMono.withFiles(gridImage.get());
                            }

                            return createMono.flatMap(message -> {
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
                        }));
    }
}

