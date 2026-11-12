package dev.fotoply.discord.service;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.PollRender;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.component.TopLevelMessageComponent;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.MessageCreateFields;
import discord4j.core.spec.MessageCreateMono;
import discord4j.core.spec.MessageEditMono;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

/**
 * Owns what the message of a poll looks like right now and how it gets onto Discord: who still has
 * to vote, the grid image (when the poll wants one), the content and the buttons. Everything that
 * posts or edits a poll message goes through here, so the three of them cannot drift apart.
 */
@Service
public class PollMessageService {

    private final ReminderService reminderService;
    private final PollAttachmentService pollAttachmentService;
    private final GatewayDiscordClient client;

    public PollMessageService(ReminderService reminderService, PollAttachmentService pollAttachmentService, GatewayDiscordClient client) {
        this.reminderService = reminderService;
        this.pollAttachmentService = pollAttachmentService;
        this.client = client;
    }

    /** What a poll message consists of; the grid image is absent when the poll has none. */
    public record PollMessage(String content, List<TopLevelMessageComponent> components, Optional<MessageCreateFields.File> gridImage) {
    }

    public Mono<PollMessage> render(Poll poll, Optional<Snowflake> guildId) {
        return reminderService.nonRespondersForDisplay(poll)
                .flatMap(nonResponders -> pollAttachmentService.buildGridImageFile(poll, guildId, client)
                        .map(gridImage -> new PollMessage(
                                PollRender.buildContent(poll, nonResponders),
                                PollRender.buildComponents(poll),
                                gridImage)));
    }

    public Mono<Message> post(MessageChannel channel, Poll poll, Optional<Snowflake> guildId) {
        return render(poll, guildId).flatMap(message -> {
            MessageCreateMono createMono = channel.createMessage(message.content())
                    .withComponents(message.components());
            if (message.gridImage().isPresent()) {
                createMono = createMono.withFiles(message.gridImage().get());
            }
            return createMono;
        });
    }

    /** Replaces content and buttons and drops the old image, so a poll that left grid view loses it. */
    public Mono<Void> edit(Message target, Poll poll, Optional<Snowflake> guildId) {
        return render(poll, guildId).flatMap(message -> {
            MessageEditMono editMono = target.edit()
                    .withContentOrNull(message.content())
                    .withComponents(message.components())
                    .withAttachmentsOrNull(List.of());
            if (message.gridImage().isPresent()) {
                editMono = editMono.withFiles(message.gridImage().get());
            }
            return editMono.then();
        });
    }
}
