package dev.fotoply.discord.listeners.slash;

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
        String channelId = event.getInteraction().getChannelId().asString();
        String roleId = event.getOptionAsSnowflake("role").map(snowflake -> snowflake.asString()).orElse(null);
        Boolean requestedWeekendsOnly = event.getOptionAsBoolean("weekends_only").orElse(null);
        boolean weekendsOnly = pollService.resolveWeekendsOnly(channelId, requestedWeekendsOnly);

        return event.reply()
                .withEphemeral(true)
                .withContent("Select a date range")
                .withComponents(WhenSetupMenus.build(pollService, new WhenSetup(roleId, weekendsOnly, 0, null)));
    }
}
