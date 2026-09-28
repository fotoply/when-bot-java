package dev.fotoply.discord.listeners;

import dev.fotoply.discord.store.Poll;
import dev.fotoply.discord.util.GridImageRenderer;
import dev.fotoply.discord.util.GridImageRenderer.RowProfile;
import dev.fotoply.discord.util.PollRender;
import discord4j.common.util.Snowflake;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Member;
import discord4j.core.spec.MessageCreateFields;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.InputStream;
import java.net.URI;
import java.net.URLConnection;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Component
public class PollAttachmentService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PollAttachmentService.class);

    static final Duration AVATAR_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration AVATAR_READ_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration AVATAR_DOWNLOAD_TIMEOUT = Duration.ofSeconds(10);

    protected Duration avatarDownloadTimeout() {
        return AVATAR_DOWNLOAD_TIMEOUT;
    }

    static String normalizeLabel(String label, String fallback) {
        if (label == null) {
            return fallback;
        }
        String normalized = label.trim().replaceAll("\\s+", " ");
        if (normalized.isEmpty()) {
            return fallback;
        }

        String twoWords = firstTwoWordsIgnoringSlash(normalized);
        String firstFifteen = normalized.length() <= 15 ? normalized : normalized.substring(0, 15).trim();

        return firstFifteen.length() <= twoWords.length() ? firstFifteen : twoWords;
    }

    private static String firstTwoWordsIgnoringSlash(String value) {
        String[] tokens = value.split(" ");
        StringBuilder out = new StringBuilder();
        int wordCount = 0;

        for (String token : tokens) {
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(token);

            if (!"/".equals(token)) {
                wordCount++;
            }
            if (wordCount >= 2) {
                break;
            }
        }
        return out.toString();
    }

    public @NonNull Mono<Optional<MessageCreateFields.File>> buildGridImageFile(Poll poll, Optional<Snowflake> guildId, GatewayDiscordClient client) {
        if (poll.getViewMode() != Poll.ViewMode.GRID && !poll.isClosed()) {
            return Mono.just(Optional.empty());
        }

        return resolveGridProfiles(poll, guildId, client)
                .map(rows -> PollRender.buildGridImageFile(poll, rows))
                .onErrorResume(error -> {
                    LOGGER.warn("Failed resolving grid profile data for poll {}", poll.getId(), error);
                    return Mono.just(PollRender.buildGridImageFile(poll));
                });
    }

    @NonNull Mono<List<GridImageRenderer.RowProfile>> resolveGridProfiles(Poll poll, Optional<Snowflake> guildId, GatewayDiscordClient client) {
        List<String> userIds = poll.voters().stream().sorted().toList();
        return Flux.fromIterable(userIds)
                .flatMapSequential(userId -> resolveGridProfile(userId, guildId, client), 4)
                .collectList();
    }

    private @NonNull Mono<RowProfile> resolveGridProfile(String userId, Optional<Snowflake> guildId, GatewayDiscordClient client) {
        Mono<Member> memberMono = guildId
                .map(id -> client.getGuildById(id)
                        .flatMap(guild -> guild.getMemberById(Snowflake.of(userId)))
                        .onErrorResume(error -> {
                            LOGGER.warn("Failed resolving guild member {} for grid image", userId, error);
                            return Mono.empty();
                        }))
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
                        .onErrorResume(error -> {
                            LOGGER.warn("Failed resolving user {} for grid image", userId, error);
                            return Mono.empty();
                        }))
                .switchIfEmpty(Mono.just(new GridImageRenderer.RowProfile(userId, userId, null)));
    }

    @NonNull Mono<Optional<byte[]>> fetchAvatarBytes(String avatarUrl) {
        if (avatarUrl == null || avatarUrl.isBlank()) {
            return Mono.just(Optional.empty());
        }

        return Mono.fromCallable(() -> {
                    // URLConnection defaults to no timeouts at all, so a stalled CDN connection would
                    // hang this download - and with it the whole poll refresh - indefinitely.
                    URLConnection connection = URI.create(avatarUrl).toURL().openConnection();
                    connection.setConnectTimeout((int) AVATAR_CONNECT_TIMEOUT.toMillis());
                    connection.setReadTimeout((int) AVATAR_READ_TIMEOUT.toMillis());
                    try (InputStream input = connection.getInputStream()) {
                        return Optional.of(input.readAllBytes());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                // The read timeout bounds each read, not the whole body, so a trickling response still
                // needs an overall cap.
                .timeout(avatarDownloadTimeout())
                .onErrorResume(error -> {
                    LOGGER.warn("Failed downloading avatar for grid image from {}", avatarUrl, error);
                    return Mono.just(Optional.empty());
                });
    }
}

