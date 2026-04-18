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
        when(appService.bulkOverwriteGlobalApplicationCommand(eq(123L), anyList())).thenReturn(Flux.just(fakeCommand("when")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, "");
        registrar.run(mock(ApplicationArguments.class));

        verify(appService).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
        verify(appService, never()).bulkOverwriteGuildApplicationCommand(eq(123L), ArgumentMatchers.anyLong(), anyList());
    }

    @Test
    void registerCommands_run_whenGuildOverrideSet_registersForSpecificGuild() throws Exception {
        RestClient client = mock(RestClient.class);
        ApplicationService appService = mock(ApplicationService.class);
        when(client.getApplicationService()).thenReturn(appService);
        when(client.getApplicationId()).thenReturn(Mono.just(123L));

        long guildSnowflake = 517400705095434242L;
        when(appService.bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList()))
                .thenReturn(Flux.just(fakeCommand("poll")));

        GlobalCommandRegistrar registrar = new TestGlobalCommandRegistrar(client, Long.toString(guildSnowflake));
        registrar.run(mock(ApplicationArguments.class));

        verify(appService).bulkOverwriteGuildApplicationCommand(eq(123L), eq(guildSnowflake), anyList());
        verify(appService, never()).bulkOverwriteGlobalApplicationCommand(eq(123L), anyList());
    }

    private static ApplicationCommandData fakeCommand(String name) {
        return ApplicationCommandData.builder()
                .id("1")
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




