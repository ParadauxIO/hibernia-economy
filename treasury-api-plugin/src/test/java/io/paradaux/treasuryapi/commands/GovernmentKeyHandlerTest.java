package io.paradaux.treasuryapi.commands;

import static org.mockito.Mockito.*;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasuryapi.services.ApiKeyService;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

class GovernmentKeyHandlerTest {
    @Test
    void disabledCommandsDoNotCallKeyService() {
        var keys = mock(ApiKeyService.class);
        var message = mock(Message.class);
        var player = mock(Player.class);
        var handler = new GovernmentKeyHandler(keys, message, FeatureFlagApi.DISABLED);
        handler.doIssue(player, 42);
        handler.doReissue(player, 7);
        verifyNoInteractions(keys);
        verify(message, times(2)).send(player, "treasuryapi.government.disabled");
    }

    @Test
    void listShowsKeysFromTheServiceListing() {
        var keys = mock(ApiKeyService.class);
        var message = mock(Message.class);
        var player = mock(Player.class);
        var uuid = java.util.UUID.randomUUID();
        org.mockito.Mockito.when(player.getUniqueId()).thenReturn(uuid);
        org.mockito.Mockito.when(keys.listGovernmentKeys(uuid)).thenReturn(java.util.List.of());
        var handler = new GovernmentKeyHandler(keys, message, key -> true);
        handler.doList(player);
        verify(message).send(player, "treasuryapi.government.list.empty");
    }

    @Test
    void revokeReportsNoAccessWhenTheServiceRefuses() {
        var keys = mock(ApiKeyService.class);
        var message = mock(Message.class);
        var player = mock(Player.class);
        var uuid = java.util.UUID.randomUUID();
        org.mockito.Mockito.when(player.getUniqueId()).thenReturn(uuid);
        var key = new io.paradaux.treasuryapi.model.economy.ApiKey();
        key.setKeyType(io.paradaux.treasuryapi.model.economy.KeyType.GOVERNMENT);
        org.mockito.Mockito.when(keys.getKey(9)).thenReturn(key);
        org.mockito.Mockito.doThrow(new io.paradaux.hibernia.framework.exceptions.NoPermissionException("x"))
                .when(keys)
                .revokeKey(9, uuid);
        new GovernmentKeyHandler(keys, message, key2 -> true).doRevoke(player, 9);
        verify(message).send(player, "treasuryapi.government.revoke.no-access");
    }
}
