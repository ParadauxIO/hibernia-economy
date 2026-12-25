package io.paradaux.treasury.commands.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.services.PlayerDirectoryService;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** ADT-252: one lookup, usercache first and then the economy's player directory. */
class KnownPlayerLookupTest {

    private PlayerDirectoryService directory;
    private MockedStatic<Bukkit> bukkit;
    private KnownPlayerLookup lookup;

    @BeforeEach
    void setUp() {
        directory = mock(PlayerDirectoryService.class);
        bukkit = mockStatic(Bukkit.class);
        lookup = new KnownPlayerLookup(directory);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    void find_usercachePlayer_isReturnedWithoutTheDirectory() {
        UUID uuid = UUID.randomUUID();
        OfflinePlayer cached = mock(OfflinePlayer.class);
        when(cached.hasPlayedBefore()).thenReturn(true);
        when(cached.getUniqueId()).thenReturn(uuid);
        when(cached.getName()).thenReturn("Alice");
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("alice")).thenReturn(cached);

        KnownPlayer found = lookup.find("alice");

        assertThat(found.getUniqueId()).isEqualTo(uuid);
        assertThat(found.getName()).isEqualTo("Alice");
        verifyNoInteractions(directory);
    }

    @Test
    void find_nameMissingFromTheUsercache_isResolvedThroughTheDirectory() {
        UUID uuid = UUID.randomUUID();
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached(".Bedrock1")).thenReturn(null);
        when(directory.resolveUuidByName(".Bedrock1")).thenReturn(Optional.of(uuid));
        when(directory.resolveNameByUuid(uuid)).thenReturn(Optional.of(".Bedrock1"));

        KnownPlayer found = lookup.find(new PlayerName(".Bedrock1"));

        assertThat(found.getUniqueId()).isEqualTo(uuid);
        assertThat(found.getName()).isEqualTo(".Bedrock1");
    }

    @Test
    void find_cachedEntryThatNeverJoined_fallsBackToTheDirectory() {
        UUID uuid = UUID.randomUUID();
        OfflinePlayer phantom = mock(OfflinePlayer.class);
        when(phantom.hasPlayedBefore()).thenReturn(false);
        when(phantom.isOnline()).thenReturn(false);
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("Bob")).thenReturn(phantom);
        when(directory.resolveUuidByName("Bob")).thenReturn(Optional.of(uuid));
        when(directory.resolveNameByUuid(uuid)).thenReturn(Optional.empty());

        KnownPlayer found = lookup.find("Bob");

        assertThat(found.getUniqueId()).isEqualTo(uuid);
        assertThat(found.getName()).isEqualTo("Bob");
    }

    @Test
    void find_unknownOrBlankName_isNull() {
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("ghost")).thenReturn(null);
        when(directory.resolveUuidByName("ghost")).thenReturn(Optional.empty());

        assertThat(lookup.find("ghost")).isNull();
        assertThat(lookup.find("  ")).isNull();
        assertThat(lookup.find((PlayerName) null)).isNull();
    }
}
