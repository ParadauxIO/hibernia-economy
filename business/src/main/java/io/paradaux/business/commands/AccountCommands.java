package io.paradaux.business.commands;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.commands.resolvers.ExactFirmPlayer;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.commands.resolvers.OnlineFirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmTransactionService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.business.threading.MainThreadAccess;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountMember;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.model.economy.TransactionEntry;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import org.bukkit.entity.Player;

@Singleton
@Command({"db", "democracybusiness", "business", "firm", "company"})
public class AccountCommands implements CommandHandler {

    private static final int TX_PAGE_SIZE = 10;

    private final FirmAccountService accounts;
    private final FirmService firms;
    private final FirmGate firmGate;
    private final FirmTransactionService audit;
    private final TreasuryApi treasury;
    private final BusinessMessages message;
    private final FirmNotificationService notifications;
    private final FirmPlayerService firmPlayers;
    private final MainThreadAccess mainThread;
    private final FeatureFlagApi flags;

    @Inject
    public AccountCommands(
            FirmAccountService accounts,
            FirmService firms,
            FirmGate firmGate,
            FirmTransactionService audit,
            TreasuryApi treasury,
            BusinessMessages message,
            FirmNotificationService notifications,
            FirmPlayerService firmPlayers,
            MainThreadAccess mainThread,
            FeatureFlagApi flags) {
        this.accounts = accounts;
        this.firms = firms;
        this.firmGate = firmGate;
        this.audit = audit;
        this.treasury = treasury;
        this.message = message;
        this.notifications = notifications;
        this.firmPlayers = firmPlayers;
        this.mainThread = mainThread;
        this.flags = flags;
    }

    /**
     * Resolve a player's display name from the DB-backed FirmPlayer cache rather
     * than {@code Bukkit.getOfflinePlayer(uuid).getName()}, which blocks on the
     * Mojang API / usercache off the main thread and can return null (ADT-70).
     * Falls back to the raw UUID if the player isn't in the cache.
     */
    private String resolveName(java.util.UUID uuid) {
        return firmPlayers
                .findByUuid(uuid)
                .map(FirmPlayer::getCurrentName)
                .filter(n -> n != null && !n.isBlank())
                .orElse(uuid.toString());
    }

    @Route("account create <firm> <name>")
    @Permission("business.account.create")
    @Async
    @Description("Create a new Treasury account for your firm")
    public void createAccount(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("name") String accountName) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        Account account = accounts.createAccount(firm.getFirmId(), accountName, sender.getUniqueId());
        message.send(
                sender,
                "business.account.create.success",
                "firm",
                firm.getDisplayName(),
                "account",
                account.getDisplayName(),
                "accountId",
                account.getAccountId());
    }

    @Route("account alias <firm> <accountId> <alias>")
    @Permission("business.account.alias")
    @Async
    @Description("Set a short shop alias for a firm account")
    public void setShopAlias(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("alias") String alias) {
        updateShopAlias(sender, firmRef, accountId, alias);
    }

    @Route("account clearalias <firm> <accountId>")
    @Permission("business.account.alias")
    @Async
    @Description("Clear a firm account's shop alias")
    public void clearShopAlias(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        updateShopAlias(sender, firmRef, accountId, null);
    }

    private void updateShopAlias(Player sender, FirmName firmRef, int accountId, String alias) {
        Firm firm = firms.getFirmByNameOrId(firmRef.value());
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }
        accounts.setShopAlias(firm.getFirmId(), accountId, alias, sender.getUniqueId());
        if (alias == null) {
            message.send(sender, "business.account.alias.cleared", "accountId", accountId);
        } else {
            message.send(sender, "business.account.alias.set", "accountId", accountId, "alias", alias);
        }
    }

    @Route("account list <firm>")
    @Permission("business.account.list")
    @Async
    @Description("List all Treasury accounts for a firm")
    public void listAccounts(@Sender Player sender, @Arg("firm") FirmName firmRef) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        List<Account> accountList = accounts.listAccounts(firm.getFirmId());

        if (accountList.isEmpty()) {
            message.send(sender, "business.account.list.empty", "firm", firm.getDisplayName());
            return;
        }

        message.send(
                sender, "business.account.list.header", "firm", firm.getDisplayName(), "count", accountList.size());
        for (Account account : accountList) {
            String defaultMarker = (firm.getDefaultAccountId() != null
                            && firm.getDefaultAccountId().equals(account.getAccountId()))
                    ? " [DEFAULT]"
                    : "";
            String shopId = "B:" + Integer.toString(account.getAccountId(), 36).toUpperCase(Locale.ROOT);
            message.send(
                    sender,
                    "business.account.list.entry",
                    "accountId",
                    account.getAccountId(),
                    "name",
                    account.getDisplayName(),
                    "archived",
                    account.isArchived() ? " [ARCHIVED]" : "",
                    "default",
                    defaultMarker,
                    "shopId",
                    shopId);
            String alias = accounts.getShopAlias(firm.getFirmId(), account.getAccountId());
            if (alias != null) {
                message.send(sender, "business.account.alias.entry", "alias", alias);
            }
        }
    }

    @Route("account setdefault <firm> <accountId>")
    @Permission("business.account.setdefault")
    @Async
    @Description("Set the default Treasury account for a firm")
    public void setDefaultAccount(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        accounts.setDefaultAccount(firm.getFirmId(), accountId, sender.getUniqueId());
        message.send(
                sender, "business.account.setdefault.success", "firm", firm.getDisplayName(), "accountId", accountId);
    }

    @Route("account archive <firm> <accountId>")
    @Permission("business.account.archive")
    @Async
    @Description("Archive a Treasury account for a firm")
    public void archiveAccount(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        accounts.archiveAccount(firm.getFirmId(), accountId, sender.getUniqueId());
        message.send(sender, "business.account.archive.success", "firm", firm.getDisplayName(), "accountId", accountId);
    }

    @Route("account sync <firm> <accountId>")
    @Permission("business.account.sync")
    @Async
    @Description("Manually sync firm staff to a Treasury account based on their roles")
    public void syncAccount(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        // Relationship check (ADT-293): the proprietor or staff who manage the firm's
        // accounts, or staff holding the admin override node. With granular firm
        // permissions off, no role holds account.create, so the legacy ADMIN role
        // manages accounts instead. Anyone else is refused.
        Firm firm = firms.getFirmByNameOrId(firmRef.value());
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }
        boolean allowed = mainThread.read(() -> sender.hasPermission("business.admin.sync"))
                || firmGate.holds(sender, firm, RolePermission.ACCOUNT_CREATE)
                || (!flags.isEnabled("business.permissions.enabled")
                        && firmGate.holds(sender, firm, RolePermission.ADMIN));
        if (!allowed) {
            message.send(sender, "business.general.no-permission");
            return;
        }

        accounts.syncAccountMembers(firm.getFirmId(), accountId);
        message.send(sender, "business.account.sync.success", "firm", firm.getDisplayName(), "accountId", accountId);
    }

    @Route("account members <firm> <accountId>")
    @Permission("business.account.members")
    @Async
    @Description("List all members of a firm's Treasury account")
    public void listMembers(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        List<AccountMember> members = accounts.getAccountMembers(firm.getFirmId(), accountId);

        if (members.isEmpty()) {
            message.send(
                    sender, "business.account.members.empty", "firm", firm.getDisplayName(), "accountId", accountId);
            return;
        }

        message.send(
                sender,
                "business.account.members.header",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "count",
                members.size());

        for (AccountMember member : members) {
            String playerName = resolveName(member.getMemberUuid());
            message.send(
                    sender, "business.account.members.entry", "player", playerName, "uuid", member.getMemberUuid());
        }
    }

    @Route("account authorizers <firm> <accountId>")
    @Permission("business.account.authorizers")
    @Async
    @Description("List all authorizers of a firm's Treasury account")
    public void listAuthorizers(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        List<AccountMember> authorizers = accounts.getAccountAuthorizers(firm.getFirmId(), accountId);

        if (authorizers.isEmpty()) {
            message.send(
                    sender,
                    "business.account.authorizers.empty",
                    "firm",
                    firm.getDisplayName(),
                    "accountId",
                    accountId);
            return;
        }

        message.send(
                sender,
                "business.account.authorizers.header",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "count",
                authorizers.size());

        for (AccountMember authorizer : authorizers) {
            String playerName = resolveName(authorizer.getMemberUuid());
            message.send(
                    sender,
                    "business.account.authorizers.entry",
                    "player",
                    playerName,
                    "uuid",
                    authorizer.getMemberUuid());
        }
    }

    // ---- ACCOUNT BALANCE --------------------------------------------------------

    @Route("account balance <firm> <accountId>")
    @Permission("business.account.finance")
    @Async
    @Description("Show the balance of a specific firm account")
    public void accountBalance(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        var resolved = firmGate.resolveForAction(sender, firmRef.value(), RolePermission.FINANCE_BALANCE);
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();

        String balance = audit.getFormattedAccountBalance(firm.getFirmId(), accountId);
        message.send(
                sender,
                "business.account.balance",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "balance",
                balance);
    }

    // ---- ACCOUNT DEPOSIT --------------------------------------------------------

    @Route("account deposit <firm> <accountId> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Deposit from your personal account into a specific firm account")
    public void accountDeposit(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("amount") BigDecimal amount) {
        accountDeposit(sender, firmRef, accountId, amount, null);
    }

    @Route("account deposit <firm> <accountId> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Deposit from your personal account into a specific firm account with a memo")
    public void accountDeposit(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        var resolved = firmGate.resolveForFinances(sender, firmRef.value());
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();

        // The service throws framework semantic exceptions that the ErrorRenderer maps
        // to the player's locale via each exception's key (plugin-architecture/0002).
        audit.depositToAccount(firm.getFirmId(), accountId, sender.getUniqueId(), amount, memo);
        String formatted = treasury.formatAmount(amount);
        message.send(
                sender,
                "business.account.deposit.success",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "amount",
                formatted);
    }

    // ---- ACCOUNT WITHDRAW -------------------------------------------------------

    @Route("account withdraw <firm> <accountId> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Withdraw from a specific firm account into your personal account")
    public void accountWithdraw(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("amount") BigDecimal amount) {
        accountWithdraw(sender, firmRef, accountId, amount, null);
    }

    @Route("account withdraw <firm> <accountId> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Withdraw from a specific firm account into your personal account with a memo")
    public void accountWithdraw(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        var resolved = firmGate.resolveForFinances(sender, firmRef.value());
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();

        audit.withdrawFromAccount(firm.getFirmId(), accountId, sender.getUniqueId(), amount, memo);
        String formatted = treasury.formatAmount(amount);
        message.send(
                sender,
                "business.account.withdraw.success",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "amount",
                formatted);
    }

    @Route("account transfer <firm> <fromAccountId> <toAccountId> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Move money directly between two accounts belonging to the same firm")
    public void accountTransfer(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("fromAccountId") Integer fromAccountId,
            @Arg("toAccountId") Integer toAccountId,
            @Arg("amount") BigDecimal amount) {
        doAccountTransfer(sender, firmRef, fromAccountId, toAccountId, amount, null);
    }

    @Route("account transfer <firm> <fromAccountId> <toAccountId> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Move money between the firm's accounts with a memo recorded in the ledger")
    public void accountTransfer(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("fromAccountId") Integer fromAccountId,
            @Arg("toAccountId") Integer toAccountId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        doAccountTransfer(sender, firmRef, fromAccountId, toAccountId, amount, memo);
    }

    private void doAccountTransfer(
            Player sender,
            FirmName firmRef,
            Integer fromAccountId,
            Integer toAccountId,
            BigDecimal amount,
            String memo) {
        var resolved = firmGate.resolveForFinances(sender, firmRef.value());
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();
        audit.transferBetweenAccounts(firm.getFirmId(), fromAccountId, toAccountId, sender.getUniqueId(), amount, memo);
        message.send(
                sender,
                "business.account.transfer.success",
                "firm",
                firm.getDisplayName(),
                "fromAccountId",
                fromAccountId,
                "toAccountId",
                toAccountId,
                "amount",
                treasury.formatAmount(amount));
    }

    // ---- ACCOUNT PAY: PLAYER -> BUSINESS ----------------------------------------

    @Route("account pay into <firm> <accountId> <amount>")
    @Permission("business.pay")
    @Async
    @Description("Pay money from your personal account into a specific firm account")
    public void accountPayInto(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("amount") BigDecimal amount) {
        accountPayInto(sender, firmRef, accountId, amount, null);
    }

    @Route("account pay into <firm> <accountId> <amount> <memo>")
    @Permission("business.pay")
    @Async
    @Description("Pay money from your personal account into a specific firm account with a memo")
    public void accountPayInto(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        String firmName = firmRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        audit.payIntoAccount(firm.getFirmId(), accountId, sender.getUniqueId(), amount, memo);
        String formatted = treasury.formatAmount(amount);
        message.send(
                sender,
                "business.account.pay.into.success",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "amount",
                formatted);
    }

    // ---- ACCOUNT PAY: BUSINESS -> PLAYER ----------------------------------------

    @Route("account pay player <firm> <accountId> <player> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay money from a specific firm account to a player")
    public void accountPayPlayer(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("player") ExactFirmPlayer exact,
            @Arg("amount") BigDecimal amount) {
        accountPayPlayer(sender, firmRef, accountId, exact, amount, null);
    }

    @Route("account pay player <firm> <accountId> <player> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay money from a specific firm account to a player with a memo")
    public void accountPayPlayer(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("player") ExactFirmPlayer exact,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        FirmPlayer target = exact.player();
        var resolved = firmGate.resolveForFinances(sender, firmRef.value());
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();

        audit.payPlayerFromAccount(
                firm.getFirmId(), accountId, target.getUniqueId(), sender.getUniqueId(), amount, memo);
        String formatted = treasury.formatAmount(amount);
        message.send(
                sender,
                "business.account.pay.player.success",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "player",
                target.getCurrentName(),
                "amount",
                formatted);
    }

    // ---- ACCOUNT PAY: BUSINESS -> BUSINESS --------------------------------------

    @Route("account pay business <firm> <accountId> <target> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay money from a specific firm account to another business")
    public void accountPayBusiness(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("target") OnlineFirmName targetRef,
            @Arg("amount") BigDecimal amount) {
        accountPayBusiness(sender, firmRef, accountId, targetRef, amount, null);
    }

    @Route("account pay business <firm> <accountId> <target> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay money from a specific firm account to another business with a memo")
    public void accountPayBusiness(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("target") OnlineFirmName targetRef,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        String firmName = firmRef.value();
        String targetFirm = targetRef.value();
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        Firm targetF = firms.getFirmByNameOrId(targetFirm);
        if (targetF == null) {
            message.send(sender, "business.general.firm-not-found");
            return;
        }

        if (targetF.getFirmId().equals(firm.getFirmId())) {
            message.send(sender, "business.finance.pay.same-firm");
            return;
        }

        if (!firmGate.requireFinanceAccess(sender, firm)) return;

        audit.payFirmFromAccount(firm.getFirmId(), accountId, targetF.getFirmId(), sender.getUniqueId(), amount, memo);
        String formatted = treasury.formatAmount(amount);
        message.send(
                sender,
                "business.account.pay.business.success",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "target",
                targetF.getDisplayName(),
                "amount",
                formatted);
        notifyRecipient(sender, firm, targetF, formatted);
    }

    private void notifyRecipient(Player sender, Firm firm, Firm targetF, String formatted) {
        notifications.notifyFirmExcept(
                targetF.getFirmId(),
                sender.getUniqueId(),
                "business.notify.transfer.incoming",
                "firm",
                targetF.getDisplayName(),
                "amount",
                formatted,
                "sender",
                firm.getDisplayName());
    }

    @Route("pay account <firm> <targetId> <amount>")
    @Permission("business.finance")
    @Async
    @Description("Pay a Treasury account by number from the default firm account")
    public void payAccount(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("targetId") Integer targetId,
            @Arg("amount") BigDecimal amount) {
        payAccount(sender, firmRef, targetId, amount, null);
    }

    @Route("pay account <firm> <targetId> <amount> <memo>")
    @Permission("business.finance")
    @Async
    @Description("Pay a Treasury account by number from the default firm account with a memo")
    public void payAccount(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("targetId") Integer targetId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        doPayAccount(sender, firmRef, null, () -> treasury.getAccountById(targetId), amount, memo);
    }

    @Route("pay government <firm> <name> <amount>")
    @Permission("business.finance")
    @Async
    @Description("Pay a government account by name from the default firm account")
    public void payGovernment(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("name") String name,
            @Arg("amount") BigDecimal amount) {
        payGovernment(sender, firmRef, name, amount, null);
    }

    @Route("pay government <firm> <name> <amount> <memo>")
    @Permission("business.finance")
    @Async
    @Description("Pay a government account by name from the default firm account with a memo")
    public void payGovernment(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("name") String name,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        doPayAccount(sender, firmRef, null, () -> treasury.getGovernmentAccountByName(name), amount, memo);
    }

    @Route("account pay account <firm> <accountId> <targetId> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay a Treasury account by number from a specific firm account")
    public void accountPayAccount(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("targetId") Integer targetId,
            @Arg("amount") BigDecimal amount) {
        accountPayAccount(sender, firmRef, accountId, targetId, amount, null);
    }

    @Route("account pay account <firm> <accountId> <targetId> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay a Treasury account by number from a specific firm account with a memo")
    public void accountPayAccount(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("targetId") Integer targetId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        doPayAccount(sender, firmRef, accountId, () -> treasury.getAccountById(targetId), amount, memo);
    }

    @Route("account pay government <firm> <accountId> <name> <amount>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay a government account by name from a specific firm account")
    public void accountPayGovernment(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("name") String name,
            @Arg("amount") BigDecimal amount) {
        accountPayGovernment(sender, firmRef, accountId, name, amount, null);
    }

    @Route("account pay government <firm> <accountId> <name> <amount> <memo>")
    @Permission("business.account.finance")
    @Async
    @Description("Pay a government account by name from a specific firm account with a memo")
    public void accountPayGovernment(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("name") String name,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("memo") String memo) {
        doPayAccount(sender, firmRef, accountId, () -> treasury.getGovernmentAccountByName(name), amount, memo);
    }

    private void doPayAccount(
            Player sender,
            FirmName firmRef,
            Integer sourceId,
            Supplier<Account> lookup,
            BigDecimal amount,
            String memo) {
        var resolved = sourceId == null
                ? firmGate.resolveNamedForFinances(sender, firmRef.value())
                : firmGate.resolveForFinances(sender, firmRef.value());
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();
        Account target = lookup.get();
        if (target == null) {
            message.send(sender, "business.finance.pay.unknown-account");
            return;
        }

        Integer recipientId = target.getAccountType() == AccountType.BUSINESS
                ? accounts.getFirmIdByAccountId(target.getAccountId())
                : null;
        Firm recipient = recipientId == null ? null : firms.getFirmById(recipientId);
        audit.payAccount(firm.getFirmId(), sourceId, target, sender.getUniqueId(), amount, memo);
        String formatted = treasury.formatAmount(amount);
        message.send(
                sender,
                "business.finance.pay.account.success",
                "firm",
                firm.getDisplayName(),
                "targetId",
                target.getAccountId(),
                "target",
                target.getDisplayName(),
                "amount",
                formatted);
        if (recipient != null) notifyRecipient(sender, firm, recipient, formatted);
    }

    // ---- ACCOUNT TRANSACTIONS ---------------------------------------------------

    @Route("account transactions <firm> <accountId>")
    @Permission("business.account.finance")
    @Async
    @Description("Show transaction history for a specific firm account (page 1)")
    public void accountTransactions(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("accountId") Integer accountId) {
        accountTransactions(sender, firmRef, accountId, 1);
    }

    @Route("account transactions <firm> <accountId> <page>")
    @Permission("business.account.finance")
    @Async
    @Description("Show transaction history for a specific firm account")
    public void accountTransactions(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("accountId") Integer accountId,
            @Arg("page") Integer page) {
        var resolved = firmGate.resolveForAction(sender, firmRef.value(), RolePermission.FINANCE_HISTORY);
        if (resolved.isEmpty()) return;
        Firm firm = resolved.get();

        Page<TransactionEntry> txPage = audit.getAccountTransactions(firm.getFirmId(), accountId, page, TX_PAGE_SIZE);

        if (txPage.items().isEmpty()) {
            message.send(
                    sender,
                    "business.account.transactions.empty",
                    "firm",
                    firm.getDisplayName(),
                    "accountId",
                    accountId);
            return;
        }

        message.send(
                sender,
                "business.account.transactions.header",
                "firm",
                firm.getDisplayName(),
                "accountId",
                accountId,
                "page",
                txPage.pageNumber(),
                "totalPages",
                txPage.totalPages());

        CommandSupport.renderTransactionLines(message, treasury, sender, txPage, "business.account.transactions.line");

        if (txPage.hasMore()) {
            message.send(
                    sender,
                    "business.account.transactions.next-page",
                    "firm",
                    firm.getDisplayName(),
                    "accountId",
                    accountId,
                    "nextPage",
                    txPage.pageNumber() + 1);
        }
    }
}
