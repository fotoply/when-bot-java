package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.listeners.Replies;
import dev.fotoply.discord.listeners.WhenSetup;
import dev.fotoply.discord.listeners.WhenSetupMenus;
import dev.fotoply.discord.service.PollService;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class WhenCommandHandler implements SlashCommandHandler {

    private final PollService pollService;

    public WhenCommandHandler(PollService pollService) {
        this.pollService = pollService;
    }

    @Override
    public String commandName() {
        return "when";
    }

    @Override
    public Mono<Void> handle(ChatInputInteractionEvent event) {
        // A poll in a direct message could never refresh, remind or notify: those all need a server channel.
        if (event.getInteraction().getGuildId().isEmpty()) {
            return Replies.ephemeral(event, WhenSetup.SERVER_ONLY);
        }
        String channelId = event.getInteraction().getChannelId().asString();
        String roleId = event.getOptionAsSnowflake("role").map(snowflake -> snowflake.asString()).orElse(null);
        if (WhenSetup.isEveryone(roleId, event.getInteraction().getGuildId())) {
            return Replies.ephemeral(event, WhenSetup.EVERYONE_REFUSED);
        }
        Boolean requestedWeekendsOnly = event.getOptionAsBoolean("weekends_only").orElse(null);
        boolean weekendsOnly = pollService.resolveWeekendsOnly(channelId, requestedWeekendsOnly);

        return event.reply()
                .withEphemeral(true)
                .withContent("Select a date range")
                .withComponents(WhenSetupMenus.build(pollService, new WhenSetup(roleId, weekendsOnly, 0, null)));
    }
}
