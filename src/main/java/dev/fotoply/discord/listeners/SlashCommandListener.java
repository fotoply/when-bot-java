package dev.fotoply.discord.listeners;

import dev.fotoply.discord.listeners.slash.SlashCommandHandler;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class SlashCommandListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(SlashCommandListener.class);

    private final PollButtonInteractionHandler pollButtonInteractionHandler;
    private final WhenSelectInteractionHandler whenSelectInteractionHandler;
    private final PollMessageContextHandler pollMessageContextHandler;
    private final PollReconciliationHandler pollReconciliationHandler;
    private final Map<String, SlashCommandHandler> slashHandlersByName;

    @Autowired
    public SlashCommandListener(
            GatewayDiscordClient client,
            PollButtonInteractionHandler pollButtonInteractionHandler,
            WhenSelectInteractionHandler whenSelectInteractionHandler,
            PollMessageContextHandler pollMessageContextHandler,
            PollReconciliationHandler pollReconciliationHandler,
            List<SlashCommandHandler> slashCommandHandlers
    ) {
        this(client, pollButtonInteractionHandler, whenSelectInteractionHandler, pollMessageContextHandler, pollReconciliationHandler, slashCommandHandlers, true);
    }


    SlashCommandListener(
            GatewayDiscordClient client,
            PollButtonInteractionHandler pollButtonInteractionHandler,
            WhenSelectInteractionHandler whenSelectInteractionHandler,
            PollMessageContextHandler pollMessageContextHandler,
            PollReconciliationHandler pollReconciliationHandler,
            List<SlashCommandHandler> slashCommandHandlers,
            boolean autoSubscribe
    ) {
        this.pollButtonInteractionHandler = pollButtonInteractionHandler;
        this.whenSelectInteractionHandler = whenSelectInteractionHandler;
        this.pollMessageContextHandler = pollMessageContextHandler;
        this.pollReconciliationHandler = pollReconciliationHandler;
        this.slashHandlersByName = slashCommandHandlers.stream()
                .collect(Collectors.toUnmodifiableMap(SlashCommandHandler::commandName, Function.identity(), (first, second) -> second));

        if (autoSubscribe) {
            client.on(ChatInputInteractionEvent.class, this::handleSlash)
                    .onErrorResume(this::logAndSwallow)
                    .subscribe();
            client.on(SelectMenuInteractionEvent.class, this::handleSelect)
                    .onErrorResume(this::logAndSwallow)
                    .subscribe();
            client.on(ButtonInteractionEvent.class, this::handleButton)
                    .onErrorResume(this::logAndSwallow)
                    .subscribe();
            client.on(MessageInteractionEvent.class, this::handleMessageContext)
                    .onErrorResume(this::logAndSwallow)
                    .subscribe();
            client.on(ReadyEvent.class, this::reconcileOpenPolls)
                    .onErrorResume(this::logAndSwallow)
                    .subscribe();
        }
    }

    private Mono<Void> logAndSwallow(Throwable error) {
        LOGGER.error("Interaction handler error", error);
        return Mono.empty();
    }

    Mono<Void> handleSlash(ChatInputInteractionEvent event) {
        SlashCommandHandler handler = slashHandlersByName.get(event.getCommandName());
        if (handler == null) {
            return Mono.empty();
        }
        return handler.handle(event);
    }

    Mono<Void> handleSelect(SelectMenuInteractionEvent event) {
        return whenSelectInteractionHandler.handleSelect(event);
    }

    Mono<Void> handleButton(ButtonInteractionEvent event) {
        return pollButtonInteractionHandler.handleButton(event);
    }

    Mono<Void> handleMessageContext(MessageInteractionEvent event) {
        return pollMessageContextHandler.handleMessageContext(event);
    }

    private Mono<Void> reconcileOpenPolls(ReadyEvent event) {
        return pollReconciliationHandler.reconcileOpenPolls(event);
    }
}
