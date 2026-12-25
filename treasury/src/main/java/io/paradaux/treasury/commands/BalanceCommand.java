package io.paradaux.treasury.commands;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.commands.resolvers.KnownPlayer;
import io.paradaux.treasury.commands.resolvers.KnownPlayerLookup;
import io.paradaux.treasury.commands.resolvers.PlayerName;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.PlayerDirectoryService;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

@Command({"bal", "balance", "money"})
@Permission("treasury.balance")
public class BalanceCommand implements CommandHandler {

    private final AccountService accountService;
    private final KnownPlayerLookup knownPlayers;
    private final Message message;

    @Inject
    public BalanceCommand(AccountService accountService, PlayerDirectoryService playerDirectory, Message message) {
        this.accountService = accountService;
        this.knownPlayers = new KnownPlayerLookup(playerDirectory);
        this.message = message;
    }

    @Route("help")
    @Description("Show /balance help")
    public void help(@Sender CommandSender sender) {
        message.send(sender, "treasury.help.balance");
    }

    @Route("")
    @Async
    @Description("Check your balance")
    public void balance(@Sender Player sender) {
        int accountId = accountService.getOrCreatePersonalAccountId(sender.getUniqueId());
        BigDecimal balance = accountService.getBalanceReadOnly(accountId);
        message.send(sender, "treasury.balance.self", "balance", accountService.formatAmount(balance));
    }

    @Route("<target>")
    @Permission("treasury.balance.others")
    @Async
    @Description("Check another player's balance")
    public void balanceOther(@Sender CommandSender sender, @Arg("target") PlayerName target) {
        KnownPlayer known = knownPlayers.find(target);
        if (known == null) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        UUID targetUuid = known.getUniqueId();
        String targetName = known.getName();
        // Use the read-only path: don't auto-create an account just because someone
        // queried this UUID. Bukkit returns a phantom UUID for unknown name lookups,
        // and minting a starting-balance for that phantom would be a faucet exploit.
        BigDecimal balance = accountService.getBalanceByOwnerUuid(targetUuid);
        message.send(
                sender,
                "treasury.balance.other",
                "player",
                targetName,
                "balance",
                accountService.formatAmount(balance));
    }
}
