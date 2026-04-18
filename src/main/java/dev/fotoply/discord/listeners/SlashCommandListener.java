package dev.fotoply.discord.listeners;

import dev.fotoply.discord.ChannelConfigKeys;
import dev.fotoply.discord.InteractionIds;
import dev.fotoply.discord.service.ConfigValues;
import dev.fotoply.discord.service.ReadyNotificationService;
import dev.fotoply.discord.service.ReminderService;
import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.store.PollStore;
import dev.fotoply.discord.store.SessionStore;
import dev.fotoply.discord.util.DateUtil;
import dev.fotoply.discord.util.GridImageRenderer;
import dev.fotoply.discord.util.PollRender;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.interaction.ButtonInteractionEvent;
import discord4j.core.event.domain.interaction.ChatInputInteractionEvent;
import discord4j.core.event.domain.interaction.MessageInteractionEvent;
import discord4j.core.event.domain.interaction.SelectMenuInteractionEvent;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import discord4j.core.object.command.ApplicationCommandInteractionOption;
import discord4j.core.object.component.ActionRow;
import discord4j.core.object.component.SelectMenu;
import discord4j.core.object.entity.Member;
import discord4j.core.object.entity.Message;
import discord4j.core.object.entity.channel.GuildMessageChannel;
import discord4j.core.object.entity.channel.MessageChannel;
import discord4j.core.spec.MessageCreateFields;
import discord4j.rest.util.Permission;
import discord4j.rest.util.PermissionSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.InputStream;
import java.net.URL;
import java.util.*;

@Component
public class SlashCommandListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(SlashCommandListener.class);

    private final PollStore pollStore;
    private final SessionStore sessionStore;
    private final ReminderService reminderService;
    private final ReadyNotificationService readyNotificationService;

    public SlashCommandListener(
            GatewayDiscordClient client,
            PollStore pollStore,
            SessionStore sessionStore,
            ReminderService reminderService,
            ReadyNotificationService readyNotificationService
    ) {
        this(client, pollStore, sessionStore, reminderService, readyNotificationService, true);
    }

    SlashCommandListener(
            GatewayDiscordClient client,
            PollStore pollStore,
            SessionStore sessionStore,
            ReminderService reminderService,
            ReadyNotificationService readyNotificationService,
            boolean autoSubscribe
    ) {
        this.pollStore = pollStore;
        this.sessionStore = sessionStore;
        this.reminderService = reminderService;
        this.readyNotificationService = readyNotificationService;

        if (autoSubscribe) {
            client.on(ChatInputInteractionEvent.class, this::handleSlash).onErrorResume(this::logAndSwallow).subscribe();
            client.on(SelectMenuInteractionEvent.class, this::handleSelect).onErrorResume(this::logAndSwallow).subscribe();
            client.on(ButtonInteractionEvent.class, this::handleButton).onErrorResume(this::logAndSwallow).subscribe();
            client.on(MessageInteractionEvent.class, this::handleMessageContext).onErrorResume(this::logAndSwallow).subscribe();
            client.on(ReadyEvent.class, this::reconcileOpenPolls).onErrorResume(this::logAndSwallow).subscribe();
        }
    }

    private Mono<Void> logAndSwallow(Throwable error) {
        LOGGER.error("Interaction handler error", error);
        return Mono.empty();
    }

    Mono<Void> handleSlash(ChatInputInteractionEvent event) {
        return switch (event.getCommandName()) {
            case "when" -> onWhen(event);
            case "poll" -> onPoll(event);
            case "remind" -> onRemind(event);
            case "config" -> onConfig(event);
            default -> Mono.empty();
        };
    }

    private Mono<Void> onWhen(ChatInputInteractionEvent event) {
        String userId = event.getInteraction().getUser().getId().asString();
        SessionStore.Session session = sessionStore.getOrCreate(userId);

        Set<String> selectedRoleIds = new HashSet<>();
        event.getOptionAsSnowflake("role").ifPresent(roleId -> selectedRoleIds.add(roleId.asString()));
        session.setRoleIds(selectedRoleIds);
        session.setFirstDateStartIndex(0);

        List<String> candidates = DateUtil.nextUtcDates(90);
        List<SelectMenu.Option> firstPage = buildFirstDateOptions(candidates, 0, null);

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

    private List<SelectMenu.Option> buildFirstDateOptions(List<String> allDates, int startIndex, String selectedFirstDate) {
        int pageSize = 23;
        int start = Math.max(0, Math.min(startIndex, Math.max(0, allDates.size() - 1)));
        int end = Math.min(start + pageSize, allDates.size());

        List<SelectMenu.Option> options = new ArrayList<>();
        if (start > 0) {
            options.add(SelectMenu.Option.of("Previous page", InteractionIds.NAV_FIRST_PREV));
        }
        for (int i = start; i < end; i++) {
            String date = allDates.get(i);
            SelectMenu.Option option = SelectMenu.Option.of(DateUtil.label(date), date);
            if (selectedFirstDate != null && selectedFirstDate.equals(date)) {
                option = option.withDefault(true);
            }
            options.add(option);
        }
        if (end < allDates.size()) {
            options.add(SelectMenu.Option.of("Next page", InteractionIds.NAV_FIRST_NEXT));
        }
        return options;
    }

    private Mono<Void> onPoll(ChatInputInteractionEvent event) {
        Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
        if (sub.isEmpty()) {
            return event.reply().withEphemeral(true).withContent("Missing subcommand");
        }

        return switch (sub.get().getName()) {
            case "list" -> {
                List<Poll> open = pollStore.openPolls();
                if (open.isEmpty()) {
                    yield event.reply().withEphemeral(true).withContent("No open polls.");
                }

                StringBuilder builder = new StringBuilder("Open polls:\n");
                for (Poll poll : open) {
                    builder.append("- #")
                            .append(poll.getId())
                            .append(" in <#")
                            .append(poll.getChannelId())
                            .append(">\n");
                }
                yield event.reply().withEphemeral(true).withContent(builder.toString());
            }
            case "repost" -> {
                String pollId = sub.get().getOption("id")
                        .flatMap(ApplicationCommandInteractionOption::getValue)
                        .map(value -> value.asString())
                        .orElse("");

                Optional<Poll> maybePoll = pollStore.findById(pollId);
                if (maybePoll.isEmpty()) {
                    yield event.reply().withEphemeral(true).withContent("Unknown poll id");
                }

                Poll poll = maybePoll.get();
                String requester = event.getInteraction().getUser().getId().asString();
                if (!poll.getCreatorId().equals(requester)) {
                    yield event.reply().withEphemeral(true).withContent("Only the poll creator can repost.");
                }

                Mono<MessageChannel> targetChannelMono = sub.get().getOption("channel")
                        .flatMap(ApplicationCommandInteractionOption::getValue)
                        .map(value -> value.asChannel().ofType(MessageChannel.class))
                        .orElseGet(() -> event.getInteraction().getChannel().ofType(MessageChannel.class));

                yield targetChannelMono
                        .flatMap(channel -> buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                                .flatMap(gridImage -> {
                                    var createMono = channel.createMessage(PollRender.buildContent(poll))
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
                                                    .onErrorResume(_ -> {
                                                        LOGGER.warn("Failed deleting previous poll message {} during repost for poll {}", poll.getMessageId(), poll.getId());
                                                        return Mono.empty();
                                                    })
                                                    .subscribe();
                                        }

                                        try {
                                            pollStore.setMessageAndChannel(poll.getId(), channel.getId().asString(), message.getId().asString());
                                        } catch (Exception e) {
                                            return Mono.error(e);
                                        }
                                        return event.reply().withEphemeral(true).withContent("Poll reposted.");
                                    });
                                }))
                        .switchIfEmpty(event.reply().withEphemeral(true).withContent("Destination must be a text-sendable channel."));
            }
            default -> event.reply().withEphemeral(true).withContent("Unknown poll subcommand");
        };
    }

    private Mono<Void> onRemind(ChatInputInteractionEvent event) {
        return ensureAdmin(event)
                .flatMap(isAdmin -> {
                    if (!isAdmin) {
                        return event.reply().withEphemeral(true).withContent("Admin only command.");
                    }

                    Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
                    if (sub.isEmpty() || !"now".equals(sub.get().getName())) {
                        return event.reply().withEphemeral(true).withContent("Unknown remind subcommand");
                    }

                    String channelId = event.getInteraction().getChannelId().asString();
                    return reminderService.sendReminders(true, channelId)
                            .flatMap(sentCount -> event.reply().withEphemeral(true)
                                    .withContent("Reminder sweep completed. Poll batches reminded: " + sentCount));
                });
    }

    private Mono<Void> onConfig(ChatInputInteractionEvent event) {
        return ensureAdmin(event)
                .flatMap(isAdmin -> {
                    if (!isAdmin) {
                        return event.reply().withEphemeral(true).withContent("Admin only command.");
                    }

                    String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
                    String channelId = event.getInteraction().getChannelId().asString();
                    if (guildId == null) {
                        return event.reply().withEphemeral(true).withContent("This command can only run in a guild channel.");
                    }

                    Optional<ApplicationCommandInteractionOption> sub = event.getOptions().stream().findFirst();
                    if (sub.isEmpty()) {
                        return event.reply().withEphemeral(true).withContent("Missing subcommand");
                    }

                    return switch (sub.get().getName()) {
                        case "default-role" -> handleDefaultRoleConfig(event, guildId, channelId, sub.get());
                        case "reminders" -> handleRemindersConfig(event, guildId, channelId, sub.get());
                        case "ready" -> handleReadyConfig(event, guildId, channelId, sub.get());
                        default -> event.reply().withEphemeral(true).withContent("Unknown config subcommand");
                    };
                });
    }

    private Mono<Void> handleRemindersConfig(ChatInputInteractionEvent event, String guildId, String channelId,
                                             ApplicationCommandInteractionOption subcommand) {
        String action = subcommand.getOption("action")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(v -> v.asString())
                .orElse("show");

        if ("show".equals(action)) {
            boolean enabled = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_ENABLED)
                    .map(Boolean::parseBoolean)
                    .orElse(true);
            int interval = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS)
                    .flatMap(raw -> {
                        try {
                            return Optional.of(Math.max(1, Integer.parseInt(raw)));
                        } catch (NumberFormatException _) {
                            return Optional.empty();
                        }
                    })
                    .orElse(24);
            String startTime = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME).orElse("(unset)");

            return event.reply().withEphemeral(true)
                    .withContent("Reminders config:\n- enabled: " + enabled + "\n- intervalHours: " + interval + "\n- startTime: " + startTime);
        }

        if (!"set".equals(action)) {
            return event.reply().withEphemeral(true).withContent("Unknown action");
        }

        subcommand.getOption("enabled")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .ifPresent(value -> pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_ENABLED, Boolean.toString(value.asBoolean())));

        subcommand.getOption("interval_hours")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .ifPresent(value -> {
                    int clamped = (int) Math.max(1, value.asLong());
                    pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_INTERVAL_HOURS, Integer.toString(clamped));
                });

        Optional<ApplicationCommandInteractionOption> startOpt = subcommand.getOption("start_time");
        if (startOpt.isPresent()) {
            String raw = startOpt.get().getValue().map(v -> v.asString()).orElse("");
            String normalized = ConfigValues.normalizeStartTime(raw);
            if (normalized == null) {
                return event.reply().withEphemeral(true).withContent("Invalid start_time. Use HH:mm with minutes at 00, or clear.");
            }
            if ("clear".equals(normalized)) {
                pollStore.clearChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME);
                pollStore.clearChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_LAST_SLOT);
            } else {
                pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.REMINDERS_START_TIME, normalized);
            }
        }

        return event.reply().withEphemeral(true).withContent("Reminders config updated.");
    }

    private Mono<Void> handleReadyConfig(ChatInputInteractionEvent event, String guildId, String channelId,
                                         ApplicationCommandInteractionOption subcommand) {
        String action = subcommand.getOption("action")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(v -> v.asString())
                .orElse("show");

        if ("show".equals(action)) {
            boolean enabled = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.READY_ENABLED)
                    .map(Boolean::parseBoolean)
                    .orElse(true);
            long delayMs = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.READY_DELAY_MS)
                    .flatMap(raw -> {
                        try {
                            return Optional.of(Long.parseLong(raw));
                        } catch (NumberFormatException _) {
                            return Optional.empty();
                        }
                    })
                    .orElse(300_000L);

            return event.reply().withEphemeral(true)
                    .withContent("Ready config:\n- enabled: " + enabled + "\n- delayMs: " + delayMs);
        }

        if (!"set".equals(action)) {
            return event.reply().withEphemeral(true).withContent("Unknown action");
        }

        subcommand.getOption("enabled")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .ifPresent(value -> pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.READY_ENABLED, Boolean.toString(value.asBoolean())));

        Optional<ApplicationCommandInteractionOption> delay = subcommand.getOption("delay");
        if (delay.isPresent()) {
            String raw = delay.get().getValue().map(v -> v.asString()).orElse("");
            Long parsed = ConfigValues.parseDelayMillis(raw);
            if (parsed == null || parsed <= 0) {
                return event.reply().withEphemeral(true).withContent("Invalid delay. Use number (minutes) or units like 30s, 5m, 1h, 1d.");
            }
            pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.READY_DELAY_MS, Long.toString(parsed));
        }

        return event.reply().withEphemeral(true).withContent("Ready config updated.");
    }

    private Mono<Void> handleDefaultRoleConfig(ChatInputInteractionEvent event, String guildId, String channelId,
                                               ApplicationCommandInteractionOption subcommand) {
        String action = subcommand.getOption("action")
                .flatMap(ApplicationCommandInteractionOption::getValue)
                .map(v -> v.asString())
                .orElse("show");

        return switch (action) {
            case "show" -> {
                Optional<String> value = pollStore.getChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE);
                yield event.reply().withEphemeral(true).withContent(value.map(roleId -> "Default role: <@&" + roleId + ">")
                        .orElse("Default role is not set."));
            }
            case "clear" -> {
                pollStore.clearChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE);
                yield event.reply().withEphemeral(true).withContent("Default role cleared.");
            }
            case "set" -> subcommand.getOption("role")
                    .flatMap(ApplicationCommandInteractionOption::getValue)
                    .map(value -> value.asRole().flatMap(role -> {
                        pollStore.setChannelConfig(guildId, channelId, ChannelConfigKeys.DEFAULT_ROLE, role.getId().asString());
                        return event.reply().withEphemeral(true).withContent("Default role set to <@&" + role.getId().asString() + ">.");
                    }))
                    .orElseGet(() -> event.reply().withEphemeral(true).withContent("Missing role option."));
            default -> event.reply().withEphemeral(true).withContent("Unknown action");
        };
    }

    private Mono<Boolean> ensureAdmin(ChatInputInteractionEvent event) {
        return event.getInteraction().getMember()
                .map(Member::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .map(perms -> perms.contains(Permission.ADMINISTRATOR));
    }

    Mono<Void> handleSelect(SelectMenuInteractionEvent event) {
        if (InteractionIds.WHEN_FIRST.equals(event.getCustomId())) {
            return onWhenFirstSelect(event);
        }
        if (InteractionIds.WHEN_LAST.equals(event.getCustomId())) {
            return onWhenLastSelect(event);
        }
        return Mono.empty();
    }

    private Mono<Void> onWhenFirstSelect(SelectMenuInteractionEvent event) {
        String userId = event.getInteraction().getUser().getId().asString();
        SessionStore.Session session = sessionStore.getOrCreate(userId);

        if (event.getValues().isEmpty()) {
            return event.reply().withEphemeral(true).withContent("No selection received.");
        }

        String selected = event.getValues().getFirst();
        List<String> candidates = DateUtil.nextUtcDates(90);

        if (InteractionIds.NAV_FIRST_PREV.equals(selected) || InteractionIds.NAV_FIRST_NEXT.equals(selected)) {
            int shift = InteractionIds.NAV_FIRST_NEXT.equals(selected) ? 23 : -23;
            session.setFirstDateStartIndex(session.getFirstDateStartIndex() + shift);

            String selectedFirst = session.getFirstDate();
            String firstPlaceholder = selectedFirst == null ? "Choose first date" : "First date: " + DateUtil.label(selectedFirst);
            SelectMenu first = SelectMenu.of(InteractionIds.WHEN_FIRST, buildFirstDateOptions(candidates, session.getFirstDateStartIndex(), selectedFirst))
                    .withPlaceholder(firstPlaceholder)
                    .withMinValues(1)
                    .withMaxValues(1);

            SelectMenu last = SelectMenu.of(InteractionIds.WHEN_LAST, List.of(SelectMenu.Option.of("Select first date first", "disabled")))
                    .disabled()
                    .withMinValues(1)
                    .withMaxValues(1)
                    .withPlaceholder("Choose last date");

            return event.edit().withContent("Select a date range").withComponents(List.of(ActionRow.of(first), ActionRow.of(last)));
        }

        if (!DateUtil.isValidIsoDate(selected)) {
            return event.reply().withEphemeral(true).withContent("Invalid first date.");
        }

        session.setFirstDate(selected);

        List<SelectMenu.Option> options = new ArrayList<>();
        List<String> all = DateUtil.nextUtcDates(120);
        int start = Math.max(0, all.indexOf(selected));
        for (int i = 0; i < 20 && start + i < all.size(); i++) {
            String date = all.get(start + i);
            options.add(SelectMenu.Option.of(DateUtil.label(date), date));
        }

        SelectMenu first = SelectMenu.of(InteractionIds.WHEN_FIRST, buildFirstDateOptions(candidates, session.getFirstDateStartIndex(), selected))
                .withPlaceholder("First date: " + DateUtil.label(selected))
                .withMinValues(1)
                .withMaxValues(1);

        SelectMenu last = SelectMenu.of(InteractionIds.WHEN_LAST, options)
                .withPlaceholder("Choose last date")
                .withMinValues(1)
                .withMaxValues(1)
                .disabled(false);

        return event.edit().withContent("Select a date range").withComponents(List.of(ActionRow.of(first), ActionRow.of(last)));
    }

    private Mono<Void> onWhenLastSelect(SelectMenuInteractionEvent event) {
        String userId = event.getInteraction().getUser().getId().asString();
        SessionStore.Session session = sessionStore.get(userId);
        if (session == null || session.getFirstDate() == null) {
            return event.reply().withEphemeral(true).withContent("Select first date before selecting last date.");
        }

        if (event.getValues().isEmpty()) {
            return event.reply().withEphemeral(true).withContent("No selection received.");
        }

        String first = session.getFirstDate();
        String last = event.getValues().getFirst();
        if (!DateUtil.isValidIsoDate(last) || last.compareTo(first) < 0) {
            return event.reply().withEphemeral(true).withContent("Last date must be on or after first date.");
        }

        List<String> range = DateUtil.buildInclusiveRange(first, last);
        if (range.isEmpty() || range.size() > 20) {
            return event.reply().withEphemeral(true).withContent("Range must be 1-20 days inclusive.");
        }

        return event.deferEdit()
                .then(event.getInteraction().getChannel()
                        .ofType(MessageChannel.class)
                        .flatMap(channel -> {
                            try {
                                String guildId = event.getInteraction().getGuildId().map(Snowflake::asString).orElse(null);
                                if (session.getRoleIds().isEmpty() && guildId != null) {
                                    pollStore.getChannelConfig(guildId, channel.getId().asString(), ChannelConfigKeys.DEFAULT_ROLE)
                                            .ifPresent(role -> session.getRoleIds().add(role));
                                }

                                Poll poll = pollStore.createPoll(channel.getId().asString(), userId, range, session.getRoleIds());
                                return buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                                        .flatMap(gridImage -> {
                                            var createMono = channel.createMessage(PollRender.buildContent(poll))
                                                    .withComponents(PollRender.buildComponents(poll));
                                            if (gridImage.isPresent()) {
                                                createMono = createMono.withFiles(gridImage.get());
                                            }
                                            return createMono;
                                        })
                                        .flatMap(posted -> {
                                            try {
                                                pollStore.setMessageAndChannel(poll.getId(), channel.getId().asString(), posted.getId().asString());
                                                sessionStore.clear(userId);
                                                readyNotificationService.onPollActivity(poll.getId()).subscribe();
                                                LOGGER.info("Poll {} created in channel {} by {}", poll.getId(), channel.getId().asString(), userId);
                                            } catch (Exception persistError) {
                                                LOGGER.warn("Poll {} created but persistence update failed", poll.getId(), persistError);
                                                return Mono.empty();
                                            }

                                            return event.deleteReply()
                                                    .onErrorResume(deleteError -> {
                                                        LOGGER.warn("Failed deleting /when setup message for user {}", userId, deleteError);
                                                        return Mono.empty();
                                                    });
                                        })
                                        .onErrorResume(sendError -> {
                                            LOGGER.warn("Failed posting poll in channel {}", channel.getId().asString(), sendError);
                                            try {
                                                pollStore.deletePoll(poll.getId());
                                            } catch (Exception _) {
                                                LOGGER.warn("Failed rolling back poll {} after post failure", poll.getId());
                                            }
                                            return Mono.empty();
                                        });
                            } catch (Exception e) {
                                LOGGER.warn("Failed to create poll in channel {}", channel.getId().asString(), e);
                                return Mono.empty();
                            }
                        })
                        .switchIfEmpty(Mono.fromRunnable(() -> LOGGER.warn("Poll creation requires a guild text channel for user {}", userId))));
    }

    Mono<Void> handleButton(ButtonInteractionEvent event) {
        String customId = event.getCustomId();
        if (customId.startsWith(InteractionIds.TOGGLE_PREFIX)) {
            return onToggle(event, customId);
        }
        if (customId.startsWith(InteractionIds.TOGGLE_ALL_PREFIX)) {
            return onToggleAll(event, customId);
        }
        if (customId.startsWith(InteractionIds.VIEW_PREFIX)) {
            return onView(event, customId);
        }
        if (customId.startsWith(InteractionIds.CLOSE_PREFIX)) {
            return onClose(event, customId);
        }
        return Mono.empty();
    }

    private Mono<Void> onToggle(ButtonInteractionEvent event, String customId) {
        String[] parts = customId.split(":", 4);
        if (parts.length != 4) {
            return event.reply().withEphemeral(true).withContent("Invalid vote action.");
        }

        String pollId = parts[2];
        String date = parts[3];
        String userId = event.getInteraction().getUser().getId().asString();

        try {
            if (!pollStore.toggleVote(pollId, date, userId)) {
                return event.reply().withEphemeral(true).withContent("Vote rejected. Poll may be closed or date invalid.");
            }
        } catch (Exception e) {
            return event.reply().withEphemeral(true).withContent("Vote failed: " + e.getMessage());
        }

        return refreshPollMessage(event, pollId)
                .doOnSuccess(_ -> readyNotificationService.onPollActivity(pollId).subscribe());
    }

    private Mono<Void> onToggleAll(ButtonInteractionEvent event, String customId) {
        String pollId = customId.substring(InteractionIds.TOGGLE_ALL_PREFIX.length());
        String userId = event.getInteraction().getUser().getId().asString();

        try {
            if (!pollStore.toggleAll(pollId, userId)) {
                return event.reply().withEphemeral(true).withContent("Toggle all rejected. Poll may be closed or missing.");
            }
        } catch (Exception e) {
            return event.reply().withEphemeral(true).withContent("Toggle all failed: " + e.getMessage());
        }

        return refreshPollMessage(event, pollId)
                .doOnSuccess(_ -> readyNotificationService.onPollActivity(pollId).subscribe());
    }

    private Mono<Void> onView(ButtonInteractionEvent event, String customId) {
        String pollId = customId.substring(InteractionIds.VIEW_PREFIX.length());
        Poll poll = pollStore.findById(pollId).orElse(null);
        if (poll == null || poll.isClosed()) {
            return event.reply().withEphemeral(true).withContent("Cannot toggle view for this poll.");
        }

        Poll.ViewMode next = poll.getViewMode() == Poll.ViewMode.LIST ? Poll.ViewMode.GRID : Poll.ViewMode.LIST;
        try {
            pollStore.setViewMode(pollId, next);
        } catch (Exception e) {
            return event.reply().withEphemeral(true).withContent("Failed to update view mode.");
        }

        return refreshPollMessage(event, pollId);
    }

    private Mono<Void> onClose(ButtonInteractionEvent event, String customId) {
        String pollId = customId.substring(InteractionIds.CLOSE_PREFIX.length());
        Poll poll = pollStore.findById(pollId).orElse(null);
        if (poll == null) {
            return event.reply().withEphemeral(true).withContent("Poll not found.");
        }

        String userId = event.getInteraction().getUser().getId().asString();
        return isAdmin(event)
                .flatMap(admin -> {
                    if (!admin && !poll.getCreatorId().equals(userId)) {
                        return event.reply().withEphemeral(true).withContent("Only poll creator or admin can close this poll.");
                    }

                    try {
                        if (!pollStore.closePoll(pollId)) {
                            return event.reply().withEphemeral(true).withContent("Poll is already closed.");
                        }
                        readyNotificationService.cancelPending(pollId);
                    } catch (Exception e) {
                        return event.reply().withEphemeral(true).withContent("Close failed.");
                    }

                    return refreshPollMessage(event, pollId);
                });
    }

    private Mono<Void> refreshPollMessage(ButtonInteractionEvent event, String pollId) {
        Poll poll = pollStore.findById(pollId).orElse(null);
        if (poll == null) {
            return event.reply().withEphemeral(true).withContent("Poll not found.");
        }

        Message message = event.getInteraction().getMessage().orElse(null);
        if (message == null) {
            return event.reply().withEphemeral(true).withContent("Could not resolve poll message.");
        }

        return buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                .flatMap(gridImage -> {
                    var editMono = message.edit()
                            .withContentOrNull(PollRender.buildContent(poll))
                            .withComponents(PollRender.buildComponents(poll))
                            .withAttachmentsOrNull(List.of());
                    if (gridImage.isPresent()) {
                        editMono = editMono.withFiles(gridImage.get());
                    }

                    return editMono.then(event.deferEdit());
                })
                .onErrorResume(editError -> event.reply().withEphemeral(true).withContent("Failed to refresh poll message."));
    }

    private Mono<Boolean> isAdmin(ButtonInteractionEvent event) {
        return event.getInteraction().getMember()
                .map(Member::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .map(perms -> perms.contains(Permission.ADMINISTRATOR));
    }

    Mono<Void> handleMessageContext(MessageInteractionEvent event) {
        if (!"Reopen poll".equals(event.getCommandName())) {
            return Mono.empty();
        }

        return event.getInteraction().getMember()
                .map(Member::getBasePermissions)
                .orElse(Mono.just(PermissionSet.none()))
                .flatMap(perms -> {
                    boolean admin = perms.contains(Permission.ADMINISTRATOR);
                    if (!admin) {
                        return event.reply().withEphemeral(true).withContent("Only admins can reopen polls.");
                    }

                    Message target = event.getResolvedMessage();
                    Poll poll = pollStore.findByMessageId(target.getId().asString()).orElse(null);
                    if (poll == null) {
                        return event.reply().withEphemeral(true).withContent("Selected message is not a poll.");
                    }
                    if (!poll.isClosed()) {
                        return event.reply().withEphemeral(true).withContent("Poll is already open.");
                    }

                    try {
                        pollStore.reopenPoll(poll.getId());
                        readyNotificationService.onPollActivity(poll.getId()).subscribe();
                    } catch (Exception e) {
                        return event.reply().withEphemeral(true).withContent("Failed to reopen poll.");
                    }

                    return buildGridImageFile(poll, event.getInteraction().getGuildId(), event.getClient())
                            .flatMap(gridImage -> {
                                var editMono = target.edit()
                                        .withContentOrNull(PollRender.buildContent(poll))
                                        .withComponents(PollRender.buildComponents(poll))
                                        .withAttachmentsOrNull(List.of());
                                if (gridImage.isPresent()) {
                                    editMono = editMono.withFiles(gridImage.get());
                                }

                                return editMono.then(event.reply().withEphemeral(true).withContent("Poll reopened."));
                            })
                            .onErrorResume(_ -> event.reply().withEphemeral(true)
                                    .withContent("Poll reopened but original message could not be edited."));
                });
    }

    private Mono<Optional<MessageCreateFields.File>> buildGridImageFile(Poll poll, Optional<Snowflake> guildId, GatewayDiscordClient client) {
        if (poll.getViewMode() != Poll.ViewMode.GRID) {
            return Mono.just(Optional.empty());
        }

        return resolveGridProfiles(poll, guildId, client)
                .map(rows -> PollRender.buildGridImageFile(poll, rows))
                .onErrorResume(error -> {
                    LOGGER.warn("Failed resolving grid profile data for poll {}", poll.getId(), error);
                    return Mono.just(PollRender.buildGridImageFile(poll));
                });
    }

    private Mono<List<GridImageRenderer.RowProfile>> resolveGridProfiles(Poll poll, Optional<Snowflake> guildId, GatewayDiscordClient client) {
        List<String> userIds = poll.voters().stream().sorted().toList();
        return Flux.fromIterable(userIds)
                .flatMapSequential(userId -> resolveGridProfile(userId, guildId, client), 4)
                .collectList();
    }

    private Mono<GridImageRenderer.RowProfile> resolveGridProfile(String userId, Optional<Snowflake> guildId, GatewayDiscordClient client) {
        Mono<Member> memberMono = guildId
                .map(id -> client.getGuildById(id)
                        .flatMap(guild -> guild.getMemberById(Snowflake.of(userId)))
                        .onErrorResume(_ -> Mono.empty()))
                .orElse(Mono.empty());

        return memberMono
                .flatMap(member -> fetchAvatarBytes(member.getEffectiveAvatarUrl())
                        .map(avatar -> new GridImageRenderer.RowProfile(
                                userId,
                                normalizeLabel(member.getDisplayName(), userId),
                                avatar.orElse(null)
                        )))
                .switchIfEmpty(client.getUserById(Snowflake.of(userId))
                        .flatMap(user -> fetchAvatarBytes(user.getAvatarUrl())
                                .map(avatar -> new GridImageRenderer.RowProfile(
                                        userId,
                                        normalizeLabel(user.getGlobalName().orElse(user.getUsername()), userId),
                                        avatar.orElse(null)
                                )))
                        .onErrorResume(_ -> Mono.empty()))
                .switchIfEmpty(Mono.just(new GridImageRenderer.RowProfile(userId, userId, null)));
    }

    private Mono<Optional<byte[]>> fetchAvatarBytes(String avatarUrl) {
        if (avatarUrl == null || avatarUrl.isBlank()) {
            return Mono.just(Optional.empty());
        }

        return Mono.fromCallable(() -> {
                    try (InputStream input = new URL(avatarUrl).openStream()) {
                        return Optional.of(input.readAllBytes());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorReturn(Optional.empty());
    }

    private static String normalizeLabel(String label, String fallback) {
        if (label == null) {
            return fallback;
        }
        String trimmed = label.trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    private Mono<Void> reconcileOpenPolls(ReadyEvent event) {
        return Mono.fromRunnable(() -> {
            for (Poll poll : pollStore.openPolls()) {
                if (poll.getMessageId() == null || poll.getMessageId().isBlank()) {
                    try {
                        pollStore.closePoll(poll.getId());
                    } catch (Exception e) {
                        LOGGER.warn("Failed to auto-close poll without message id {}", poll.getId(), e);
                    }
                    continue;
                }

                event.getClient().getChannelById(Snowflake.of(poll.getChannelId()))
                        .ofType(GuildMessageChannel.class)
                        .flatMap(channel -> channel.getMessageById(Snowflake.of(poll.getMessageId())))
                        .onErrorResume(fetchError -> {
                            String message = fetchError.getMessage() == null ? "" : fetchError.getMessage();
                            if (message.contains("Unknown Channel") || message.contains("Unknown Message")) {
                                try {
                                    pollStore.closePoll(poll.getId());
                                } catch (Exception e) {
                                    LOGGER.warn("Failed to close stale poll {}", poll.getId(), e);
                                }
                            } else {
                                LOGGER.warn("Non-fatal reconciliation error for poll {}", poll.getId(), fetchError);
                            }
                            return Mono.empty();
                        })
                        .subscribe();
            }
        });
    }
}
