package io.paradaux.treasury.commands;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.BalanceEntry;
import io.paradaux.treasury.services.AccountService;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

@Command({"baltop"})
@Permission("treasury.baltop")
public class BaltopCommand implements CommandHandler {

    private static final int PAGE_SIZE = 10;

    private final Treasury plugin;
    private final AccountService accountService;
    private final Message message;

    @Inject
    public BaltopCommand(Treasury plugin, AccountService accountService, Message message) {
        this.plugin = plugin;
        this.accountService = accountService;
        this.message = message;
    }

    @Route("help")
    @Description("Show /baltop help")
    public void help(@Sender CommandSender sender) {
        message.send(sender, "treasury.help.balance");
    }

    @Route("")
    @Async
    @Description("View top balances")
    public void baltop(@Sender CommandSender sender) {
        showBaltop(sender, 1);
    }

    @Route("<page>")
    @Async
    @Description("View top balances")
    public void baltopPage(@Sender CommandSender sender, @Arg("page") int page) {
        showBaltop(sender, page);
    }

    // Not @Async: who is online, and who the sender can see, is read on the main
    // thread. The balance lookup then runs off it.
    @Route("online")
    @Description("View top balances among online players")
    public void baltopOnline(@Sender CommandSender sender) {
        showOnlineBaltop(sender, 1);
    }

    @Route("online <page>")
    @Description("View top balances among online players")
    public void baltopOnlinePage(@Sender CommandSender sender, @Arg("page") int page) {
        showOnlineBaltop(sender, page);
    }

    private void showBaltop(CommandSender sender, int page) {
        int offset = offsetFor(page);
        if (offset < 0) {
            message.send(sender, "treasury.baltop.empty");
            return;
        }

        Page<BalanceEntry> result = accountService.getTopBalances(offset, PAGE_SIZE);

        if (result.items().isEmpty()) {
            message.send(sender, "treasury.baltop.empty");
            return;
        }

        message.send(
                sender,
                "treasury.baltop.header",
                "page",
                String.valueOf(result.pageNumber()),
                "pages",
                String.valueOf(result.totalPages()));

        sendEntries(sender, result, offset, entry -> resolvePlayerName(entry.getOwnerUuid(), entry.getDisplayName()));

        if (result.hasMore()) {
            message.send(sender, "treasury.baltop.footer", "next", String.valueOf(result.pageNumber() + 1));
        }
    }

    private void showOnlineBaltop(CommandSender sender, int page) {
        Map<UUID, String> visible = visibleOnlinePlayers(sender);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            int offset = offsetFor(page);
            if (offset < 0) {
                message.send(sender, "treasury.baltop.online.empty");
                return;
            }

            Page<BalanceEntry> result = accountService.getTopBalancesAmong(visible.keySet(), offset, PAGE_SIZE);

            if (result.items().isEmpty()) {
                message.send(sender, "treasury.baltop.online.empty");
                return;
            }

            message.send(
                    sender,
                    "treasury.baltop.online.header",
                    "page",
                    String.valueOf(result.pageNumber()),
                    "pages",
                    String.valueOf(result.totalPages()));

            sendEntries(
                    sender,
                    result,
                    offset,
                    entry -> visible.getOrDefault(entry.getOwnerUuid(), entry.getDisplayName()));

            if (result.hasMore()) {
                message.send(sender, "treasury.baltop.online.footer", "next", String.valueOf(result.pageNumber() + 1));
            }
        });
    }

    /**
     * Online players the sender can see, with their current names. Players hidden
     * from a player sender (PremiumVanish hides staff this way) are left out, so the
     * leaderboard can't reveal who is vanished. The console sees everyone.
     */
    private static Map<UUID, String> visibleOnlinePlayers(CommandSender sender) {
        Map<UUID, String> visible = new HashMap<>();
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (sender instanceof Player viewer && !viewer.canSee(online)) continue;
            visible.put(online.getUniqueId(), online.getName());
        }
        return visible;
    }

    /** Zero-based row offset for a page; pages below 1 show page 1, and -1 means the offset overflows. */
    private static int offsetFor(int page) {
        long requestedOffset = (long) (Math.max(page, 1) - 1) * PAGE_SIZE;
        return requestedOffset > Integer.MAX_VALUE ? -1 : (int) requestedOffset;
    }

    private void sendEntries(
            CommandSender sender, Page<BalanceEntry> result, int offset, Function<BalanceEntry, String> names) {
        for (int i = 0; i < result.items().size(); i++) {
            BalanceEntry entry = result.items().get(i);
            message.send(
                    sender,
                    "treasury.baltop.entry",
                    "rank",
                    String.valueOf(offset + i + 1),
                    "player",
                    names.apply(entry),
                    "balance",
                    accountService.formatAmount(entry.getBalance()));
        }
    }

    private static String resolvePlayerName(UUID uuid, String fallback) {
        OfflinePlayer player = Bukkit.getOfflinePlayer(uuid);
        String name = player.getName();
        return name != null ? name : fallback;
    }
}
