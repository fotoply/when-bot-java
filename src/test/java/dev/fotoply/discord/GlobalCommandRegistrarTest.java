package dev.fotoply.discord;

import discord4j.discordjson.json.ApplicationCommandData;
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
        when(appService.getGlobalApplicationCommands(eq(123L))).thenReturn(Flux.just(
                fakeCommand("10", "legacy-global"),
                fakeCommand("11", "config")
        ));
        when(appService.deleteGlobalApplicationCommand(eq(123L), eq(10L))).thenReturn(Mono.empty());
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("21", "when")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("global", result.scope());
        assertEquals(1, result.deletedCount());
        assertEquals(1, result.syncedCount());
        verify(appService).deleteGlobalApplicationCommand(eq(123L), eq(10L));
        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
        verify(appService, never()).deleteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong());
        verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
    }

    @Test
    void registerCommands_run_whenGuildOverrideSet_registersForSpecificGuild() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));

        long guildSnowflake = 517400705095434242L;
        when(appService.getGuildApplicationCommands(eq(123L), eq(guildSnowflake))).thenReturn(Flux.just(
                fakeCommand("12", "legacy-guild"),
                fakeCommand("13", "poll")
        ));
        when(appService.deleteGuildApplicationCommand(eq(123L), eq(guildSnowflake), eq(12L))).thenReturn(Mono.empty());
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.just(fakeCommand("22", "poll")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("guild", result.scope());
        assertEquals(1, result.deletedCount());
        assertEquals(1, result.syncedCount());
        verify(appService).deleteGuildApplicationCommand(eq(123L), eq(guildSnowflake), eq(12L));
        verify(appService).bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList());
        verify(appService, never()).deleteGlobalApplicationCommand(eq(123L), ArgumentMatchers.anyLong());
        verify(appService, never()).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
    }

    @Test
    void startupRun_whenGuildOverrideBlank_doesNotPruneLegacyCommands() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("31", "config")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        registrar.run(mock(ApplicationArguments.class));

        verify(appService, never()).getGlobalApplicationCommands(eq(123L));
        verify(appService, never()).deleteGlobalApplicationCommand(eq(123L), ArgumentMatchers.anyLong());
        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
    }

    @Test
    void startupRun_whenGuildOverrideSet_doesNotPruneLegacyCommands() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        long guildSnowflake = 517400705095434242L;
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.just(fakeCommand("32", "config")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));
        registrar.run(mock(ApplicationArguments.class));

        verify(appService, never()).getGuildApplicationCommands(eq(123L), eq(guildSnowflake));
        verify(appService, never()).deleteGuildApplicationCommand(eq(123L), eq(guildSnowflake), ArgumentMatchers.anyLong());
        verify(appService).bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList());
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
        when(appService.getGlobalApplicationCommands(eq(123L))).thenReturn(Flux.empty());
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("61", "when")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, null);
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("global", result.scope());
        assertEquals(0, result.deletedCount());
        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
        verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
    }

    @Test
    void registerCommands_refresh_whenNoStaleGlobalCommands_deletedCountIsZero() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.getGlobalApplicationCommands(eq(123L))).thenReturn(Flux.just(
                fakeCommand("101", "when"),
                fakeCommand("102", "poll"),
                fakeCommand("103", "remind"),
                fakeCommand("104", "config")
        ));
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("105", "when")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("global", result.scope());
        assertEquals(0, result.deletedCount());
        verify(appService, never()).deleteGlobalApplicationCommand(eq(123L), ArgumentMatchers.anyLong());
    }

    @Test
    void registerCommands_refresh_whenNoStaleGuildCommands_deletedCountIsZero() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        long guildSnowflake = 517400705095434242L;
        when(appService.getGuildApplicationCommands(eq(123L), eq(guildSnowflake))).thenReturn(Flux.just(
                fakeCommand("201", "when"),
                fakeCommand("202", "poll"),
                fakeCommand("203", "remind"),
                fakeCommand("204", "config")
        ));
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.just(fakeCommand("205", "poll")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));
        GlobalCommandRegistrar.RefreshCommandsResult result = registrar.refreshCommands();

        assertEquals("guild", result.scope());
        assertEquals(0, result.deletedCount());
        verify(appService, never()).deleteGuildApplicationCommand(eq(123L), eq(guildSnowflake), ArgumentMatchers.anyLong());
    }

    @Test
    void registerCommands_refresh_whenGlobalBulkOverwriteFails_surfacesTheFailure() {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));
        when(appService.getGlobalApplicationCommands(eq(123L))).thenReturn(Flux.empty());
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
        when(appService.getGuildApplicationCommands(eq(123L), eq(guildSnowflake))).thenReturn(Flux.empty());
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
}




