package dev.fotoply.discord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import java.nio.file.Path;
import java.nio.file.Files;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import discord4j.common.JacksonResources;
import discord4j.discordjson.json.ApplicationCommandData;
import discord4j.discordjson.json.ApplicationCommandRequest;
import org.mockito.ArgumentCaptor;
import discord4j.rest.RestClient;
import discord4j.rest.service.ApplicationService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.ApplicationArguments;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GlobalCommandRegistrarTest {

    @Test
    void registerCommands_run_whenGuildOverrideBlank_registersGlobally() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("21", "when")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("global", result.scope());
        assertEquals(1, result.syncedCount());
        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
        verify(appService, never()).deleteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
    }

    /** Commands in a direct message would have nothing to work on, so every definition is restricted to servers. */
    @Test
    @SuppressWarnings("unchecked")
    void registerCommands_refresh_sendsEveryCommandRestrictedToGuilds() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        ArgumentCaptor<List<ApplicationCommandRequest>> sent = ArgumentCaptor.forClass(List.class);
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), sent.capture())).thenReturn(Flux.empty());

        new TestGlobalCommandRegistrar(client, "").refreshCommands();

        ObjectMapper json = JacksonResources.create().getObjectMapper();
        assertThat(sent.getValue()).extracting(ApplicationCommandRequest::name)
                .containsExactlyInAnyOrder("config", "poll", "remind", "Reopen poll", "when");
        for (ApplicationCommandRequest command : sent.getValue()) {
            JsonNode contexts = json.readTree(json.writeValueAsString(command)).get("contexts");
            assertThat(contexts).as("the contexts of %s on the wire", command.name()).isNotNull();
            assertThat(contexts.toString()).as("the contexts of %s on the wire", command.name()).isEqualTo("[0]");
        }
    }

    @Test
    void registerCommands_run_whenGuildOverrideSet_registersForSpecificGuild() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));

        long guildSnowflake = 517400705095434242L;
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.just(fakeCommand("22", "poll")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("guild", result.scope());
        assertEquals(1, result.syncedCount());
        verify(appService).bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList());
        verify(appService, never()).deleteGlobalApplicationCommand(eq(123L), ArgumentMatchers.anyLong());
        verify(appService, never()).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
    }

    @Test
    void startupRun_whenGuildOverrideBlank_overwritesGlobalCommands() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("31", "config")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        registrar.run(mock(ApplicationArguments.class));

        verify(appService, never()).deleteGlobalApplicationCommand(eq(123L), ArgumentMatchers.anyLong());
        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
    }

    @Test
    void startupRun_whenGuildOverrideSet_overwritesGuildCommands() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        long guildSnowflake = 517400705095434242L;
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.just(fakeCommand("32", "config")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));
        registrar.run(mock(ApplicationArguments.class));

        verify(appService, never()).deleteGuildApplicationCommand(eq(123L), eq(guildSnowflake), ArgumentMatchers.anyLong());
        verify(appService).bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList());
    }

    @Test
    void registerCommands_refresh_neverCallsPerCommandEndpoints() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        long guildSnowflake = 517400705095434242L;
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("71", "when")));
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList())).thenReturn(Flux.just(fakeCommand("72", "when")));

        new TestGlobalCommandRegistrar(client, "").refreshCommands();
        new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake)).refreshCommands();

        verify(appService, never()).getGlobalApplicationCommands(ArgumentMatchers.anyLong());
        verify(appService, never()).getGuildApplicationCommands(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        verify(appService, never()).deleteGlobalApplicationCommand(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        verify(appService, never()).deleteGuildApplicationCommand(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
    }

    @Test
    void registerCommands_refresh_whenApplicationIdMissing_throwsHelpfulFailure() {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.empty());

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");

        NullPointerException failure = assertThrows(NullPointerException.class, registrar::refreshCommands);
        assertEquals("Discord application id must not be null", failure.getMessage());
    }

    @Test
    void registerCommands_refresh_whenNoCommandDefinitionsFound_throwsIOException() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        URLClassLoader emptyClassLoader = new URLClassLoader(new URL[0], null);
        try {
            Thread.currentThread().setContextClassLoader(emptyClassLoader);
            assertThrows(java.io.IOException.class, registrar::refreshCommands);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
            emptyClassLoader.close();
        }
    }

    @Test
    void registerCommands_refresh_whenGuildOverrideNull_routesToGlobalScope() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("61", "when")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, null);
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("global", result.scope());
        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
        verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
    }

    @Test
    void registerCommands_refresh_whenGlobalBulkOverwriteFails_surfacesTheFailure() {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList()))
                .thenReturn(Flux.error(new IllegalStateException("discord rejected the payload")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");

        IllegalStateException failure = assertThrows(IllegalStateException.class, registrar::refreshCommands);
        assertEquals("discord rejected the payload", failure.getMessage());
    }

    @Test
    void registerCommands_refresh_whenGuildBulkOverwriteFails_surfacesTheFailure() {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        long guildSnowflake = 517400705095434242L;
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.error(new IllegalStateException("guild registration refused")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));

        IllegalStateException failure = assertThrows(IllegalStateException.class, registrar::refreshCommands);
        assertEquals("guild registration refused", failure.getMessage());
    }

    /**
     * The production {@code resolveGuildId} is the seam every other test replaces, so it needs
     * covering on its own: unset means "register globally", set means "register to that guild".
     */
    @Test
    void resolveGuildId_whenGuildIdUnset_defaultsToBlank() {
        String previous = System.getProperty("GUILD_ID");
        System.clearProperty("GUILD_ID");
        try {
            GlobalCommandRegistrar registrar = new GlobalCommandRegistrar(mock(RestClient.class));

            assertEquals("", registrar.resolveGuildId());
        } finally {
            if (previous != null) {
                System.setProperty("GUILD_ID", previous);
            }
        }
    }

    @Test
    void resolveGuildId_whenGuildIdConfigured_returnsIt() {
        String previous = System.getProperty("GUILD_ID");
        System.setProperty("GUILD_ID", "517400705095434242");
        try {
            GlobalCommandRegistrar registrar = new GlobalCommandRegistrar(mock(RestClient.class));

            assertEquals("517400705095434242", registrar.resolveGuildId());
        } finally {
            if (previous == null) {
                System.clearProperty("GUILD_ID");
            } else {
                System.setProperty("GUILD_ID", previous);
            }
        }
    }

    private static ApplicationCommandData fakeCommand(String id, String name) {
        return ApplicationCommandData.builder()
                .id(id)
                .applicationId("1")
                .version("1")
                .defaultMemberPermissions(Optional.empty())
                .dmPermission(true)
                .name(name)
                .description("desc")
                .options(List.of())
                .type(1)
                .build();
    }

    private static final class TestGlobalCommandRegistrar extends GlobalCommandRegistrar {
        private final String guildId;

        private TestGlobalCommandRegistrar(RestClient client, String guildId) {
            super(client);
            this.guildId = guildId;
        }

        @Override
        String resolveGuildId() {
            return guildId;
        }
    }

    /** Regression: a placeholder left in GUILD_ID aborted startup with a bare NumberFormatException. */
    @Test
    void registerCommands_refresh_whenGuildIdIsNotANumber_failsNamingTheSettingAndRegistersNothing() {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "<your-server-id>");

        org.assertj.core.api.Assertions.assertThatThrownBy(registrar::refreshCommands)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GUILD_ID")
                .hasMessageContaining("<your-server-id>")
                .hasMessageContaining("globally");
        verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
        verify(appService, never()).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
    }

    @Test
    void registerCommands_refresh_whenGuildIdHasSurroundingWhitespace_stillRegistersForThatGuild() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(517400705095434242L), anyList())).thenReturn(Flux.empty());

        GlobalCommandRegistrar.RefreshCommandsResult result =
                new TestGlobalCommandRegistrar(client, " 517400705095434242 ").refreshCommands();

        assertEquals("guild", result.scope());
        verify(appService).bulkOverwriteGuildApplicationCommand(eq(123L), eq(517400705095434242L), anyList());
    }

    /** The documented setup: copy .env.example to .env and fill in the token, nothing else. */
    @Test
    void registerCommands_run_withEnvExampleAndOnlyTheTokenFilledIn_doesNotFail(@TempDir Path tempDir) throws Exception {
        String example = Files.readString(Path.of(".env.example"));
        Path dotEnv = tempDir.resolve(".env");
        Files.writeString(dotEnv, example.replace("DISCORD_TOKEN=<your-bot-token>", "DISCORD_TOKEN=abc.def.ghi"));

        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.empty());
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList())).thenReturn(Flux.empty());

        Env.setDotEnvPathForTesting(dotEnv);
        try {
            assertThatCode(() -> new GlobalCommandRegistrar(client).run(mock(ApplicationArguments.class)))
                    .doesNotThrowAnyException();
            // With the example's GUILD_ID line left alone, the commands are registered globally.
            verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
            verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
        } finally {
            Env.resetDotEnvPathForTesting();
        }
    }
}
