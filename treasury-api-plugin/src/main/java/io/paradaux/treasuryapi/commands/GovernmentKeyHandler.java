package io.paradaux.treasuryapi.commands;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasuryapi.model.economy.ApiKey;
import io.paradaux.treasuryapi.model.economy.KeyType;
import io.paradaux.treasuryapi.services.ApiKeyService;
import java.util.List;
import org.bukkit.entity.Player;

@Singleton
public class GovernmentKeyHandler {

    private final ApiKeyService apiKeyService;
    private final Message message;
    private final FeatureFlagApi flags;

    @Inject
    public GovernmentKeyHandler(ApiKeyService apiKeyService, Message message, FeatureFlagApi flags) {
        this.apiKeyService = apiKeyService;
        this.message = message;
        this.flags = flags;
    }

    public void doIssue(Player sender, int accountId) {
        if (!requireEnabled(sender)) return;
        ApiKey key = apiKeyService.issueGovernmentKey(accountId, sender.getUniqueId());
        message.send(
                sender,
                "treasuryapi.government.issue.success",
                "keyId",
                String.valueOf(key.getKeyId()),
                "accountId",
                String.valueOf(key.getAccountId()),
                "token",
                key.getToken());
        ApiKeyView.noticeIfLogged(flags, message, sender);
    }

    public void doList(Player sender) {
        List<ApiKey> keys = apiKeyService.listGovernmentKeys(sender.getUniqueId());
        if (keys.isEmpty()) {
            message.send(sender, "treasuryapi.government.list.empty");
            return;
        }
        message.send(sender, "treasuryapi.government.list.header", "count", String.valueOf(keys.size()));
        for (ApiKey key : keys) {
            message.send(
                    sender,
                    "treasuryapi.government.list.entry",
                    "keyId",
                    String.valueOf(key.getKeyId()),
                    "accountId",
                    String.valueOf(key.getAccountId()),
                    "status",
                    ApiKeyView.status(key, message),
                    "expiry",
                    ApiKeyView.expiry(key, message));
        }
    }

    public void doReissue(Player sender, int keyId) {
        if (!requireEnabled(sender)) return;
        ApiKey key = apiKeyService.getKey(keyId);
        if (key == null || key.getKeyType() != KeyType.GOVERNMENT) {
            message.send(sender, "treasuryapi.government.reissue.not-found");
            return;
        }
        // The service decides who may rotate the key and rejects a revoked one
        // (ADT-110); a refusal is reported with a key-specific message.
        ApiKey updated;
        try {
            updated = apiKeyService.reissueKey(keyId, sender.getUniqueId());
        } catch (NoPermissionException e) {
            // A refusal for the key's owner comes from the account checks and carries
            // its own message; only a non-owner is told the key is not theirs.
            if (sender.getUniqueId().equals(key.getOwnerUuid())) throw e;
            message.send(sender, "treasuryapi.government.reissue.no-access");
            return;
        } catch (ConflictException e) {
            if (!key.isRevoked()) throw e;
            message.send(sender, "treasuryapi.government.reissue.revoked");
            return;
        }
        message.send(
                sender,
                "treasuryapi.government.reissue.success",
                "keyId",
                String.valueOf(updated.getKeyId()),
                "token",
                updated.getToken());
        ApiKeyView.noticeIfLogged(flags, message, sender);
    }

    public void doRevoke(Player sender, int keyId) {
        ApiKey key = apiKeyService.getKey(keyId);
        if (key == null || key.getKeyType() != KeyType.GOVERNMENT) {
            message.send(sender, "treasuryapi.government.revoke.not-found");
            return;
        }
        // The service decides who may revoke (owner or a current authorizer of the account)
        // and is the authoritative check; a refusal is reported with the same message.
        try {
            apiKeyService.revokeKey(keyId, sender.getUniqueId());
        } catch (NoPermissionException e) {
            message.send(sender, "treasuryapi.government.revoke.no-access");
            return;
        }
        message.send(sender, "treasuryapi.government.revoke.success", "keyId", String.valueOf(keyId));
    }

    private boolean requireEnabled(Player sender) {
        if (flags.isEnabled("treasury.government_api_keys")) return true;
        message.send(sender, "treasuryapi.government.disabled");
        return false;
    }
}
