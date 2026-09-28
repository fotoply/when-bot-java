package dev.fotoply.discord.listeners.slash;

import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.PollService;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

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
        String userId = event.getInteraction().getUser().getId().asString();
        String channelId = event.getInteraction().getChannelId().asString();
        String roleId = event.getOptionAsSnowflake("role").map(snowflake -> snowflake.asString()).orElse(null);
        pollService.startWhenSession(userId, channelId, roleId);

        List<SelectMenu.Option> firstPage = pollService.buildFirstDateOptionsPage(pollService.listUpcomingUtcDates(90), 0, null);

        SelectMenu first = SelectMenu.of(InteractionIds.WHEN_FIRST, firstPage)
                .withPlaceholder("Choose first date")
                .withMinValues(1)
                .withMaxValues(1);

        SelectMenu last = SelectMenu.of(InteractionIds.WHEN_LAST, List.of(SelectMenu.Option.of("Select first date first", "disabled")))
                .disabled()
                .withMinValues(1)
                .withMaxValues(1)
                .withPlaceholder("Choose last date");

        return event.reply()
                .withEphemeral(true)
                .withContent("Select a date range")
                .withComponents(List.of(ActionRow.of(first), ActionRow.of(last)));
    }
}

