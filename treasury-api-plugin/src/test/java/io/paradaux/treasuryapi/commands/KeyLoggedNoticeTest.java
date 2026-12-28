package io.paradaux.treasuryapi.commands;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.api.FirmApi;
import io.paradaux.business.model.Firm;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasuryapi.model.economy.ApiKey;
import io.paradaux.treasuryapi.model.economy.KeyType;
import io.paradaux.treasuryapi.services.ApiKeyService;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Issue and reissue say that key use is logged, only while {@code treasury.api_activity_log} is on. */
class KeyLoggedNoticeTest {

    private static final String NOTICE = "treasuryapi.key.logged-notice";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyIssueAndReissueFollowsTheFlag(boolean logging) {
        UUID uuid = UUID.randomUUID();
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(uuid);
        Message message = mock(Message.class);
        ApiKeyService keys = mock(ApiKeyService.class);
        TreasuryApi treasury = mock(TreasuryApi.class);
        BusinessApi business = mock(BusinessApi.class);
        FirmApi firms = mock(FirmApi.class);
        when(business.firms()).thenReturn(firms);
        Firm firm = mock(Firm.class);
        when(firm.getFirmId()).thenReturn(3);
        when(firms.getFirm("Acme")).thenReturn(firm);
        when(firms.isProprietor(3, uuid)).thenReturn(true);
        Account account = mock(Account.class);
        when(treasury.resolveOrCreatePersonal(uuid)).thenReturn(account);
        ApiKey personal = key(1, KeyType.PERSONAL, uuid);
        ApiKey firmKey = key(2, KeyType.BUSINESS, uuid);
        ApiKey government = key(3, KeyType.GOVERNMENT, uuid);
        when(keys.issuePersonalKey(0, uuid)).thenReturn(personal);
        when(keys.issueBusinessKey(3, uuid)).thenReturn(firmKey);
        when(keys.issueGovernmentKey(9, uuid)).thenReturn(government);
        for (ApiKey key : new ApiKey[] {personal, firmKey, government}) {
            when(keys.getKey(key.getKeyId())).thenReturn(key);
            when(keys.reissueKey(key.getKeyId(), uuid)).thenReturn(key);
        }
        var flags = (io.paradaux.treasury.api.FeatureFlagApi) name ->
                name.equals("treasury.government_api_keys") || (logging && name.equals("treasury.api_activity_log"));

        var personalHandler = new PersonalKeyHandler(keys, treasury, message, flags);
        personalHandler.doIssue(player);
        personalHandler.doReissue(player, 1);
        var businessHandler = new BusinessKeyHandler(keys, business, message, flags);
        businessHandler.doIssue(player, "Acme");
        businessHandler.doReissue(player, 2);
        var governmentHandler = new GovernmentKeyHandler(keys, message, flags);
        governmentHandler.doIssue(player, 9);
        governmentHandler.doReissue(player, 3);

        verify(message, logging ? times(6) : never()).send(player, NOTICE);
        // Listing and revoking hand out no key, so they stay silent.
        personalHandler.doList(player);
        personalHandler.doRevoke(player, 1);
        verify(message, logging ? times(6) : never()).send(player, NOTICE);
        verify(keys, times(1)).revokeKey(any(Integer.class), any());
    }

    private static ApiKey key(int id, KeyType type, UUID owner) {
        ApiKey key = new ApiKey();
        key.setKeyId(id);
        key.setKeyType(type);
        key.setOwnerUuid(owner);
        key.setFirmId(3);
        key.setToken("t");
        return key;
    }
}
