package io.paradaux.treasury.commands;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import java.math.BigDecimal;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** Canonical operator paths. Retain the original group permission and each action's permission. */
@Command({"treasury", "tr"})
@Permission("treasury.command")
public final class AdminCommands
        implements CommandHandler, io.paradaux.hibernia.framework.commander.spi.RouteVisibility {
    @Override
    public boolean visible(CommandSender sender, String pattern) {
        if (pattern.startsWith("admin money ")) return sender.hasPermission("treasury.eco");
        if (pattern.startsWith("admin audit ")) return sender.hasPermission("treasury.transactions");
        return true;
    }

    private final EcoCommand money;

    private final TaxCommand tax;
    private final TransactionsCommand transactions;

    @Inject
    public AdminCommands(EcoCommand money, TaxCommand tax, TransactionsCommand transactions) {
        this.money = money;
        this.tax = tax;
        this.transactions = transactions;
    }

    private static void requireGroup(CommandSender sender, String permission) {
        if (!sender.hasPermission(permission)) throw new NoPermissionException("treasury.admin.no-permission");
    }

    @Route("admin tax trigger <cycle>")
    @Permission("treasury.admin.tax")
    @Async
    @Description("Trigger a tax cycle")
    public void trigger(@Sender CommandSender sender, @Arg("cycle") String cycle) {
        tax.trigger(sender, cycle);
    }

    @Route("admin audit player <target> [page]")
    @Permission("treasury.transactions.audit")
    @Async
    @Description("Audit a player's transaction history")
    public void audit(
            @Sender Player sender,
            @Arg("target") OfflinePlayer target,
            @OptionalArg(value = "page", defaultValue = "1") int page) {
        requireGroup(sender, "treasury.transactions");
        transactions.showPlayerAudit(sender, target, page, "/treasury admin audit player ");
    }

    @Route("admin audit account <accountId> [page]")
    @Permission("treasury.transactions.audit")
    @Async
    @Description("Audit an account's transaction history")
    public void auditAccount(
            @Sender Player sender,
            @Arg("accountId") int id,
            @OptionalArg(value = "page", defaultValue = "1") int page) {
        requireGroup(sender, "treasury.transactions");
        transactions.showAccountAudit(sender, id, page, "/treasury admin audit account ");
    }

    @Route("admin money give <target> <amount>")
    @Permission("treasury.eco.give")
    @Description("Give money to a player")
    @Async
    public void give(
            @Sender CommandSender sender, @Arg("target") OfflinePlayer target, @Arg("amount") BigDecimal amount) {
        requireGroup(sender, "treasury.eco");
        money.give(sender, target, amount);
    }

    @Route("admin money take <target> <amount>")
    @Permission("treasury.eco.take")
    @Description("Take money from a player")
    @Async
    public void take(
            @Sender CommandSender sender, @Arg("target") OfflinePlayer target, @Arg("amount") BigDecimal amount) {
        requireGroup(sender, "treasury.eco");
        money.take(sender, target, amount);
    }

    @Route("admin money set <target> <amount>")
    @Permission("treasury.eco.set")
    @Description("Set a player balance")
    @Async
    public void set(
            @Sender CommandSender sender, @Arg("target") OfflinePlayer target, @Arg("amount") BigDecimal amount) {
        requireGroup(sender, "treasury.eco");
        money.set(sender, target, amount);
    }

    @Route("admin money reset <target>")
    @Permission("treasury.eco.reset")
    @Description("Reset a player balance")
    @Async
    public void reset(@Sender CommandSender sender, @Arg("target") OfflinePlayer target) {
        requireGroup(sender, "treasury.eco");
        money.reset(sender, target);
    }
}
