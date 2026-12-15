package io.paradaux.treasury.commands;

import com.google.inject.Inject;
import com.google.inject.Provider;
import io.paradaux.common.AmountInput;
import io.paradaux.hibernia.framework.commander.CommandManager;
import io.paradaux.hibernia.framework.commander.HelpGenerator;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.*;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.GovService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.MembershipService;
import io.paradaux.treasury.services.PlayerDirectoryService;
import io.paradaux.treasury.services.exceptions.GovAccountNotFoundException;
import io.paradaux.treasury.services.exceptions.PrimitiveAccountException;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

@Command({"government", "gov"})
@Permission("treasury.gov")
public class GovCommand implements CommandHandler, io.paradaux.hibernia.framework.commander.spi.RouteVisibility {
    @Override
    public boolean visible(CommandSender sender, String pattern) {
        if (!(sender instanceof Player)) return true;
        if (pattern.startsWith("account create ")) return isAllowed(sender, "treasury.gov.account.create");
        if (pattern.equals("account list")) return isAllowed(sender, "treasury.gov.account.list");
        if (pattern.startsWith("account archive ")) return isAllowed(sender, "treasury.gov.admin");
        if (pattern.startsWith("account balance ")
                || pattern.startsWith("account history ")
                || pattern.startsWith("account transactions ")
                || pattern.contains(" list <account>")) return isAllowed(sender, "treasury.gov.account.view");
        if (pattern.startsWith("access authorizer ") || pattern.startsWith("account auth "))
            return isAllowed(sender, "treasury.gov.admin");
        if (pattern.startsWith("access ")
                || pattern.startsWith("account member ")
                || pattern.startsWith("account viewer ")) return isAllowed(sender, "treasury.gov.account.manage");
        return true;
    }

    private static final int PAGE_SIZE = 10;
    /** Hard cap so /gov account history <name> <huge> can't push MariaDB into a giant OFFSET scan. */
    private static final int MAX_PAGE = 10_000;

    private final AccountService accountService;
    private final LedgerService ledgerService;
    private final MembershipService membershipService;
    private final GovService govService;
    private final PlayerDirectoryService playerDirectory;
    private final Message message;
    // Provider breaks the construction cycle: CommandManager injects Set<CommandHandler>
    // (which includes this handler), so resolve it lazily when help is rendered.
    private final Provider<CommandManager> commandManager;

    @Inject
    public GovCommand(
            AccountService accountService,
            LedgerService ledgerService,
            MembershipService membershipService,
            GovService govService,
            PlayerDirectoryService playerDirectory,
            Message message,
            Provider<CommandManager> commandManager) {
        this.accountService = accountService;
        this.ledgerService = ledgerService;
        this.membershipService = membershipService;
        this.govService = govService;
        this.playerDirectory = playerDirectory;
        this.message = message;
        this.commandManager = commandManager;
    }

    // =====================================================================
    // HELP
    // =====================================================================

    @Route("")
    @Description("Show /government help")
    public void root(@Sender CommandSender sender) {
        helpPage(sender, 1);
    }

    @Route("help")
    @Description("Show /government help")
    public void help(@Sender CommandSender sender) {
        helpPage(sender, 1);
    }

    @Route("help <page>")
    @Description("Show a page of the /government help index")
    public void helpPage(@Sender CommandSender sender, @Arg("page") int page) {
        var routes = commandManager.get().routeIndex().stream()
                .filter(route ->
                        !route.pattern().startsWith("pay ") && !route.pattern().startsWith("payout "))
                .toList();
        sender.sendMessage(HelpGenerator.render(routes, sender, "gov", page, HelpGenerator.DEFAULT_PAGE_SIZE));
    }

    // =====================================================================
    // ACCOUNT MANAGEMENT
    // =====================================================================

    @Route("account create <name>")
    @Async
    @Description("Create a new government department account")
    public void accountCreate(@Sender CommandSender sender, @Arg("name") String name) {
        if (!isAllowed(sender, "treasury.gov.account.create")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        try {
            Account account = govService.createDepartmentAccount(name, actorOf(sender));
            message.send(sender, "treasury.gov.account.created", "name", account.getDisplayName());
        } catch (IllegalArgumentException e) {
            message.send(sender, "treasury.gov.account.already-exists", "name", name);
        }
    }

    @Route("account archive <name>")
    @Async
    @Description("Archive a government department account")
    public void accountArchive(@Sender CommandSender sender, @Arg("name") String name) {
        if (!isAllowed(sender, "treasury.gov.admin")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        try {
            govService.archiveDepartmentAccount(name, actorOf(sender));
            message.send(sender, "treasury.gov.account.archived", "name", name);
        } catch (PrimitiveAccountException e) {
            message.send(sender, "treasury.gov.account.primitive-archive");
        } catch (GovAccountNotFoundException e) {
            message.send(sender, "treasury.gov.not-found", "account", name);
        }
    }

    @Route("account list")
    @Async
    @Description("List all government accounts")
    public void accountList(@Sender CommandSender sender) {
        if (!isAllowed(sender, "treasury.gov.account.list")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        List<Account> accounts = govService.listGovernmentAccounts();
        if (accounts.isEmpty()) {
            message.send(sender, "treasury.gov.account.list.empty");
            return;
        }
        message.send(sender, "treasury.gov.account.list.header");
        for (Account acc : accounts) {
            BigDecimal balance = accountService.getBalanceReadOnly(acc.getAccountId());
            message.send(
                    sender,
                    "treasury.gov.account.list.entry",
                    "id",
                    String.valueOf(acc.getAccountId()),
                    "name",
                    acc.getDisplayName(),
                    "balance",
                    accountService.formatAmount(balance));
        }
    }

    @Route("account balance <name>")
    @Async
    @Description("View the balance of a government account")
    public void accountBalance(@Sender CommandSender sender, @Arg("name") String name) {
        if (!isAllowed(sender, "treasury.gov.account.view")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(name, sender);
        if (account == null) return;
        if (!hasViewAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        BigDecimal balance = accountService.getBalanceReadOnly(account.getAccountId());
        message.send(
                sender,
                "treasury.gov.account.balance",
                "name",
                account.getDisplayName(),
                "balance",
                accountService.formatAmount(balance));
    }

    @Route("account transactions <name>")
    @Route("account history <name>")
    @Async
    @Description("View the transaction history of a government account")
    public void accountHistory(@Sender CommandSender sender, @Arg("name") String name) {
        showHistory(sender, name, 1);
    }

    @Route("account transactions <name> <page>")
    @Route("account history <name> <page>")
    @Async
    @Description("View the transaction history of a government account (paged)")
    public void accountHistoryPage(@Sender CommandSender sender, @Arg("name") String name, @Arg("page") int page) {
        showHistory(sender, name, page);
    }

    @Route("account transfer <from> <to> <amount>")
    @Async
    @Description("Transfer funds between government accounts")
    public void accountTransfer(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount) {
        doTransfer(sender, fromName, toName, amount, null);
    }

    @Route("account transfer <from> <to> <amount> <reason>")
    @Async
    @Description("Transfer funds between government accounts with a reason")
    public void accountTransferReason(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("reason") String reason) {
        doTransfer(sender, fromName, toName, amount, reason);
    }

    @Route("pay <from> <to> <amount>")
    @Async
    @Description("Transfer funds between government accounts (alias)")
    public void pay(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount) {
        doTransfer(sender, fromName, toName, amount, null);
    }

    @Route("pay <from> <to> <amount> <reason>")
    @Async
    @Description("Transfer funds between government accounts with a reason (alias)")
    public void payReason(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("reason") String reason) {
        doTransfer(sender, fromName, toName, amount, reason);
    }

    @Route("account pay player <from> <to> <amount>")
    @Async
    @Description("Pay a player from a government account")
    public void payPlayer(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount) {
        doExternalPayout(sender, fromName, toName, amount, null, null, Recipient.PLAYER);
    }

    @Route("account pay player <from> <to> <amount> <reason>")
    @Async
    @Description("Pay a player from a government account")
    public void payPlayerReason(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("reason") String reason) {
        doExternalPayout(sender, fromName, toName, amount, reason, null, Recipient.PLAYER);
    }

    @Route("account pay firm <from> <to> <amount>")
    @Async
    @Description("Pay a firm from a government account")
    public void payFirm(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount) {
        doExternalPayout(sender, fromName, toName, amount, null, null, Recipient.FIRM);
    }

    @Route("account pay firm <from> <to> <amount> <reason>")
    @Async
    @Description("Pay a firm from a government account")
    public void payFirmReason(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("reason") String reason) {
        doExternalPayout(sender, fromName, toName, amount, reason, null, Recipient.FIRM);
    }

    @Route("payout <from> <to> <amount>")
    @Async
    @Description("Pay a player or business account from a government account")
    public void payout(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount) {
        doExternalPayout(sender, fromName, toName, amount, null, null, Recipient.LEGACY);
    }

    @Route("payout <from> <to> <amount> <reason>")
    @Async
    @Description("Pay a player or business account from a government account with a reason")
    public void payoutReason(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("to") String toName,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("reason") String reason) {
        doExternalPayout(sender, fromName, toName, amount, reason, null, Recipient.LEGACY);
    }

    @Route("account pay account <from> <id> <amount>")
    @Route("payout-account <from> <id> <amount>")
    @Async
    @Description("Pay an account by number from a government account")
    public void payoutAccount(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("id") int accountId,
            @Arg("amount") BigDecimal amount) {
        doExternalPayout(sender, fromName, null, amount, null, accountId, Recipient.ACCOUNT);
    }

    @Route("account pay account <from> <id> <amount> <reason>")
    @Route("payout-account <from> <id> <amount> <reason>")
    @Async
    @Description("Pay an account by number from a government account with a reason")
    public void payoutAccountReason(
            @Sender CommandSender sender,
            @Arg("from") String fromName,
            @Arg("id") int accountId,
            @Arg("amount") BigDecimal amount,
            @GreedyArg("reason") String reason) {
        doExternalPayout(sender, fromName, null, amount, reason, accountId, Recipient.ACCOUNT);
    }

    // =====================================================================
    // MEMBER MANAGEMENT
    // =====================================================================

    @Route("access member add <account> player <player>")
    @Route("account member add <account> <player>")
    @Async
    @Description("Add a player as a member of a government account")
    public void memberAdd(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("player") OfflinePlayer target) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        membershipService.addMember(account.getAccountId(), target.getUniqueId(), actorOf(sender));
        message.send(
                sender, "treasury.gov.member.added", "player", target.getName(), "account", account.getDisplayName());
    }

    @Route("access member remove <account> player <player>")
    @Route("account member remove <account> <player>")
    @Async
    @Description("Remove a player's membership from a government account")
    public void memberRemove(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("player") OfflinePlayer target) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        membershipService.removeMember(account.getAccountId(), target.getUniqueId());
        message.send(
                sender, "treasury.gov.member.removed", "player", target.getName(), "account", account.getDisplayName());
    }

    @Route("access member add <account> group <group>")
    @Route("account member addgroup <account> <group>")
    @Async
    @Description("Add an LP group as a member of a government account")
    public void memberAddGroup(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("group") String group) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        membershipService.addGroupMember(account.getAccountId(), group, actorOf(sender));
        message.send(sender, "treasury.gov.member.group-added", "group", group, "account", account.getDisplayName());
        warnIfUnknownGroup(sender, group);
    }

    @Route("access member remove <account> group <group>")
    @Route("account member removegroup <account> <group>")
    @Async
    @Description("Remove an LP group's membership from a government account")
    public void memberRemoveGroup(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("group") String group) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        membershipService.removeGroupMember(account.getAccountId(), group);
        message.send(sender, "treasury.gov.member.group-removed", "group", group, "account", account.getDisplayName());
    }

    @Route("access member list <account>")
    @Route("account member list <account>")
    @Async
    @Description("List members of a government account")
    public void memberList(@Sender CommandSender sender, @Arg("account") String accountName) {
        if (!isAllowed(sender, "treasury.gov.account.view")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasMemberAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }

        List<AccountMember> uuidMembers = membershipService.getMembers(account.getAccountId());
        List<String> groupMembers = membershipService.getGroupMembers(account.getAccountId());

        if (uuidMembers.isEmpty() && groupMembers.isEmpty()) {
            message.send(sender, "treasury.gov.member.list.empty");
            return;
        }

        message.send(sender, "treasury.gov.member.list.header", "account", account.getDisplayName());
        for (AccountMember m : uuidMembers) {
            String name = resolvePlayerName(m.getMemberUuid());
            message.send(sender, "treasury.gov.member.list.uuid", "player", name);
        }
        for (String g : groupMembers) {
            message.send(sender, "treasury.gov.member.list.group", "group", g);
        }
    }

    // =====================================================================
    // VIEWER MANAGEMENT  (read-only access tier — PAR-237)
    // =====================================================================

    @Route("access viewer add <account> player <player>")
    @Route("account viewer add <account> <player>")
    @Async
    @Description("Grant a player read-only view (balance + history) of a government account")
    public void viewerAdd(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("player") OfflinePlayer target) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        membershipService.addViewer(account.getAccountId(), target.getUniqueId(), actorOf(sender));
        message.send(
                sender, "treasury.gov.viewer.added", "player", target.getName(), "account", account.getDisplayName());
    }

    @Route("access viewer remove <account> player <player>")
    @Route("account viewer remove <account> <player>")
    @Async
    @Description("Revoke a player's read-only view of a government account")
    public void viewerRemove(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("player") OfflinePlayer target) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        membershipService.removeViewer(account.getAccountId(), target.getUniqueId());
        message.send(
                sender, "treasury.gov.viewer.removed", "player", target.getName(), "account", account.getDisplayName());
    }

    @Route("access viewer add <account> group <group>")
    @Route("account viewer addgroup <account> <group>")
    @Async
    @Description("Grant an LP group read-only view of a government account")
    public void viewerAddGroup(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("group") String group) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        membershipService.addGroupViewer(account.getAccountId(), group, actorOf(sender));
        message.send(sender, "treasury.gov.viewer.group-added", "group", group, "account", account.getDisplayName());
        warnIfUnknownGroup(sender, group);
    }

    @Route("access viewer remove <account> group <group>")
    @Route("account viewer removegroup <account> <group>")
    @Async
    @Description("Revoke an LP group's read-only view of a government account")
    public void viewerRemoveGroup(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("group") String group) {
        if (!isAllowed(sender, "treasury.gov.account.manage")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasAuthorizerAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        membershipService.removeGroupViewer(account.getAccountId(), group);
        message.send(sender, "treasury.gov.viewer.group-removed", "group", group, "account", account.getDisplayName());
    }

    @Route("access viewer list <account>")
    @Route("account viewer list <account>")
    @Async
    @Description("List read-only viewers of a government account")
    public void viewerList(@Sender CommandSender sender, @Arg("account") String accountName) {
        if (!isAllowed(sender, "treasury.gov.account.view")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasMemberAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }

        List<AccountMember> uuidViewers = membershipService.getViewers(account.getAccountId());
        List<String> groupViewers = membershipService.getGroupViewers(account.getAccountId());

        if (uuidViewers.isEmpty() && groupViewers.isEmpty()) {
            message.send(sender, "treasury.gov.viewer.list.empty");
            return;
        }

        message.send(sender, "treasury.gov.viewer.list.header", "account", account.getDisplayName());
        for (AccountMember v : uuidViewers) {
            String name = resolvePlayerName(v.getMemberUuid());
            message.send(sender, "treasury.gov.viewer.list.uuid", "player", name);
        }
        for (String g : groupViewers) {
            message.send(sender, "treasury.gov.viewer.list.group", "group", g);
        }
    }

    // =====================================================================
    // AUTHORIZER MANAGEMENT
    // =====================================================================

    @Route("access authorizer add <account> player <player>")
    @Route("account auth add <account> <player>")
    @Async
    @Description("Add a player as an authorizer of a government account")
    public void authAdd(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("player") OfflinePlayer target) {
        if (!isAllowed(sender, "treasury.gov.admin")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        // Authorizers must be explicit members first. The earlier
        // implementation auto-promoted to member silently, which made the
        // `treasury.gov.auth.not-member` i18n key unreachable and meant
        // operators couldn't tell at a glance whether a player had been
        // intentionally added as a member or implicitly granted via auth.
        boolean isMember = membershipService.getMembers(account.getAccountId()).stream()
                .anyMatch(m -> m.getMemberUuid().equals(target.getUniqueId()));
        if (!isMember) {
            message.send(sender, "treasury.gov.auth.not-member", "player", target.getName());
            return;
        }
        try {
            membershipService.addAuthorizer(account.getAccountId(), target.getUniqueId(), actorOf(sender));
        } catch (IllegalStateException e) {
            message.send(sender, "treasury.gov.auth.not-member", "player", target.getName());
            return;
        }
        message.send(
                sender, "treasury.gov.auth.added", "player", target.getName(), "account", account.getDisplayName());
    }

    @Route("access authorizer remove <account> player <player>")
    @Route("account auth remove <account> <player>")
    @Async
    @Description("Remove a player's authorizer status from a government account")
    public void authRemove(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("player") OfflinePlayer target) {
        if (!isAllowed(sender, "treasury.gov.admin")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            message.send(sender, "treasury.general.unknown-player");
            return;
        }
        membershipService.removeAuthorizer(account.getAccountId(), target.getUniqueId());
        message.send(
                sender, "treasury.gov.auth.removed", "player", target.getName(), "account", account.getDisplayName());
    }

    @Route("access authorizer add <account> group <group>")
    @Route("account auth addgroup <account> <group>")
    @Async
    @Description("Add an LP group as an authorizer of a government account")
    public void authAddGroup(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("group") String group) {
        if (!isAllowed(sender, "treasury.gov.admin")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        // Symmetric with the per-UUID authAdd path: a group must be an
        // explicit group MEMBER before it can be made a group AUTHORIZER.
        // The earlier implementation silently auto-promoted, which made the
        // `treasury.gov.auth.group-not-member` i18n key unreachable and
        // hid mis-typed group names behind a successful-looking message.
        List<String> groupMembers = membershipService.getGroupMembers(account.getAccountId());
        if (groupMembers.stream().noneMatch(group::equalsIgnoreCase)) {
            message.send(sender, "treasury.gov.auth.group-not-member", "group", group);
            return;
        }
        try {
            membershipService.addGroupAuthorizer(account.getAccountId(), group, actorOf(sender));
        } catch (IllegalStateException e) {
            message.send(sender, "treasury.gov.auth.group-not-member", "group", group);
            return;
        }
        message.send(sender, "treasury.gov.auth.group-added", "group", group, "account", account.getDisplayName());
        warnIfUnknownGroup(sender, group);
    }

    @Route("access authorizer remove <account> group <group>")
    @Route("account auth removegroup <account> <group>")
    @Async
    @Description("Remove an LP group's authorizer status from a government account")
    public void authRemoveGroup(
            @Sender CommandSender sender, @Arg("account") String accountName, @Arg("group") String group) {
        if (!isAllowed(sender, "treasury.gov.admin")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        membershipService.removeGroupAuthorizer(account.getAccountId(), group);
        message.send(sender, "treasury.gov.auth.group-removed", "group", group, "account", account.getDisplayName());
    }

    @Route("access authorizer list <account>")
    @Route("account auth list <account>")
    @Async
    @Description("List authorizers of a government account")
    public void authList(@Sender CommandSender sender, @Arg("account") String accountName) {
        if (!isAllowed(sender, "treasury.gov.account.view")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(accountName, sender);
        if (account == null) return;
        if (!hasMemberAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }

        List<AccountMember> uuidAuths = membershipService.getAuthorizers(account.getAccountId());
        List<String> groupAuths = membershipService.getGroupAuthorizers(account.getAccountId());

        if (uuidAuths.isEmpty() && groupAuths.isEmpty()) {
            message.send(sender, "treasury.gov.auth.list.empty");
            return;
        }

        message.send(sender, "treasury.gov.auth.list.header", "account", account.getDisplayName());
        for (AccountMember a : uuidAuths) {
            String name = resolvePlayerName(a.getMemberUuid());
            message.send(sender, "treasury.gov.auth.list.uuid", "player", name);
        }
        for (String g : groupAuths) {
            message.send(sender, "treasury.gov.auth.list.group", "group", g);
        }
    }

    // =====================================================================
    // Private helpers
    // =====================================================================

    private void showHistory(CommandSender sender, String name, int page) {
        if (!isAllowed(sender, "treasury.gov.account.view")) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        Account account = resolveGovAccount(name, sender);
        if (account == null) return;
        if (!hasViewAccess(sender, account)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }
        if (page < 1) page = 1;
        if (page > MAX_PAGE) page = MAX_PAGE;
        int offset = (page - 1) * PAGE_SIZE;
        Page<TransactionEntry> result = ledgerService.getTransactionHistory(account.getAccountId(), offset, PAGE_SIZE);

        if (result.items().isEmpty()) {
            message.send(sender, "treasury.gov.account.history.empty");
            return;
        }

        message.send(
                sender,
                "treasury.gov.account.history.header",
                "name",
                account.getDisplayName(),
                "page",
                String.valueOf(result.pageNumber()),
                "pages",
                String.valueOf(result.totalPages()));

        for (TransactionEntry entry : result.items()) {
            TransactionEntryRenderer.send(sender, message, accountService, entry);
        }

        if (result.hasMore()) {
            message.send(sender, "treasury.transactions.footer", "next", String.valueOf(page + 1));
        }
    }

    private void doTransfer(CommandSender sender, String fromName, String toName, BigDecimal amount, String reason) {
        // Access is decided per-source-account by canTransferFrom (member /
        // authorizer / global node / admin) once the account is resolved below.
        // Sub-cent, non-positive and out-of-ledger-range amounts are rejected
        // (not rounded) — see AmountInput.
        BigDecimal normalized = normalizeTransferAmount(sender, amount);
        if (normalized == null) return;

        Account from = resolveGovAccount(fromName, sender);
        if (from == null) return;
        Account to = resolveGovAccount(toName, sender);
        if (to == null) return;

        if (rejectSameAccount(sender, from.getAccountId(), to.getAccountId(), from.getDisplayName())) return;

        if (!canTransferFrom(sender, from)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }

        if (from.getAccountType() != AccountType.GOVERNMENT || to.getAccountType() != AccountType.GOVERNMENT) {
            message.send(
                    sender,
                    "treasury.gov.account.not-government",
                    "name",
                    from.getAccountType() != AccountType.GOVERNMENT ? fromName : toName);
            return;
        }

        String memo = reason != null
                ? "Gov transfer: " + reason
                : "Gov transfer from " + from.getDisplayName() + " to " + to.getDisplayName();

        executeGovernmentTransfer(
                sender,
                from,
                to.getAccountId(),
                to.getDisplayName(),
                normalized,
                memo,
                "treasury.gov.account.transfer.success");
    }

    private enum Recipient {
        LEGACY,
        PLAYER,
        FIRM,
        ACCOUNT
    }

    private void doExternalPayout(
            CommandSender sender,
            String fromName,
            String toName,
            BigDecimal amount,
            String reason,
            Integer explicitAccountId,
            Recipient recipient) {
        // Access is decided per-source-account by canTransferFrom (member /
        // authorizer / global node / admin) once the account is resolved below.
        // Sub-cent, non-positive and out-of-ledger-range amounts are rejected
        // (not rounded) — see AmountInput.
        BigDecimal normalized = normalizeTransferAmount(sender, amount);
        if (normalized == null) return;

        Account from = resolveGovAccount(fromName, sender);
        if (from == null) return;

        if (!canTransferFrom(sender, from)) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }

        int toAccountId;
        String toDisplayName;
        OfflinePlayer onlineTarget = null;

        if (recipient == Recipient.ACCOUNT) {
            Account target = accountService.getAccountById(explicitAccountId);
            if (target == null || target.isArchived()) {
                message.send(sender, "treasury.account.target.not-found", "id", String.valueOf(explicitAccountId));
                return;
            }
            toAccountId = target.getAccountId();
            toDisplayName = target.getDisplayName();
            if (target.getAccountType() == AccountType.PERSONAL && target.getOwnerUuid() != null) {
                onlineTarget = Bukkit.getPlayer(target.getOwnerUuid());
            }
        } else {
            OfflinePlayer targetPlayer = recipient == Recipient.FIRM ? null : Bukkit.getOfflinePlayerIfCached(toName);
            boolean knownPlayer = targetPlayer != null && (targetPlayer.hasPlayedBefore() || targetPlayer.isOnline());

            java.util.Optional<java.util.UUID> directoryUuid = knownPlayer || recipient == Recipient.FIRM
                    ? java.util.Optional.empty()
                    : playerDirectory.resolveUuidByName(toName);

            // PAR-144: a name that is both a known player and a non-archived GOVERNMENT
            // account is ambiguous. Don't silently pay the personal account (which is
            // what the player branches below would do) — refuse so the operator types
            // the recipient explicitly rather than relying on cache/lookup order.
            if (recipient == Recipient.LEGACY
                    && (knownPlayer || directoryUuid.isPresent())
                    && accountService.governmentAccountExists(toName)) {
                message.send(sender, "treasury.gov.payout.ambiguous", "name", toName);
                return;
            }

            if (knownPlayer) {
                toAccountId = accountService.getOrCreatePersonalAccountId(targetPlayer.getUniqueId());
                toDisplayName = targetPlayer.getName();
                onlineTarget = targetPlayer;
            } else if (directoryUuid.isPresent()) {
                // Player not in the usercache but known to the directory — pay them by
                // name regardless of cache state (PAR-150). The directory only holds
                // real players who have logged in, so creating their account is safe.
                java.util.UUID uuid = directoryUuid.get();
                toAccountId = accountService.getOrCreatePersonalAccountId(uuid);
                toDisplayName = playerDirectory.resolveNameByUuid(uuid).orElse(toName);
                onlineTarget = Bukkit.getPlayer(uuid);
            } else {
                // BUSINESS account display names follow the convention
                // "<FirmName> Corporate Account" (FirmServiceImpl line 109). The
                // <to> arg type is word()-tokenised, so a user typing the full
                // multi-word display name would split across two args. Try the
                // bare token first, then fall back to the canonical suffix —
                // letting `/gov payout DCGov Acme 100 …` resolve to Acme's
                // corporate account without users having to know the convention.
                Account businessAccount =
                        recipient == Recipient.PLAYER ? null : accountService.resolveBusinessAccountByToken(toName);
                if (businessAccount == null
                        || businessAccount.isArchived()
                        || businessAccount.getAccountType() != AccountType.BUSINESS) {
                    message.send(sender, "treasury.gov.payout.unknown-recipient", "name", toName);
                    return;
                }
                toAccountId = businessAccount.getAccountId();
                toDisplayName = businessAccount.getDisplayName();
            }
        }

        if (rejectSameAccount(sender, from.getAccountId(), toAccountId, toDisplayName)) return;

        String memo = reason != null
                ? "Gov payout: " + reason
                : "Gov payout from " + from.getDisplayName() + " to " + toDisplayName;

        try {
            if (!executeGovernmentTransfer(
                    sender, from, toAccountId, toDisplayName, normalized, memo, "treasury.gov.payout.success")) return;
        } catch (SecurityException e) {
            message.send(sender, "treasury.gov.no-access");
            return;
        }

        if (onlineTarget != null) {
            Player onlinePlayer = onlineTarget.getPlayer();
            if (onlinePlayer != null) {
                message.send(
                        onlinePlayer,
                        "treasury.gov.payout.received",
                        "amount",
                        accountService.formatAmount(normalized),
                        "from",
                        from.getDisplayName());
            }
        }
    }

    private BigDecimal normalizeTransferAmount(CommandSender sender, BigDecimal amount) {
        BigDecimal normalized = AmountInput.positive(amount).orElse(null);
        if (normalized == null) message.send(sender, "treasury.general.invalid-amount");
        return normalized;
    }

    private boolean rejectSameAccount(CommandSender sender, int fromId, int toId, String name) {
        // Primitive IDs avoid reference equality for boxed IDs outside the Integer cache.
        if (fromId != toId) return false;
        message.send(sender, "treasury.gov.account.transfer.same-account", "name", name);
        return true;
    }

    /**
     * Returns true only after settlement, so callers can safely notify the recipient.
     *
     * <p>Sends no dedup key: a command invocation has no retry path, so two identical
     * commands — e.g. a vote crate running the same reward payout several times in one
     * tick — are separate payments and must each move money (PAR-570).
     */
    private boolean executeGovernmentTransfer(
            CommandSender sender,
            Account from,
            int toAccountId,
            String toDisplayName,
            BigDecimal normalized,
            String memo,
            String successKey) {
        try {
            TransferRequest request = new TransferRequest(
                    from.getAccountId(),
                    toAccountId,
                    normalized,
                    memo,
                    actorOf(sender),
                    null,
                    TreasuryConstants.TREASURY_PLUGIN_NAME,
                    null);
            // Console/RCON bypasses requires_authorization; players retain the normal ledger gate.
            if (sender instanceof Player) {
                ledgerService.transfer(request);
            } else {
                ledgerService.adminTransfer(request);
            }
        } catch (IllegalStateException e) {
            BigDecimal balance = accountService.getBalanceReadOnly(from.getAccountId());
            message.send(
                    sender,
                    "treasury.gov.account.transfer.insufficient",
                    "from",
                    from.getDisplayName(),
                    "balance",
                    accountService.formatAmount(balance));
            return false;
        }
        message.send(
                sender,
                successKey,
                "from",
                from.getDisplayName(),
                "to",
                toDisplayName,
                "amount",
                accountService.formatAmount(normalized));
        return true;
    }

    private Account resolveGovAccount(String name, CommandSender sender) {
        Account account = accountService.getGovernmentAccountByName(name);
        if (account == null || account.isArchived()) {
            message.send(sender, "treasury.gov.not-found", "account", name);
            return null;
        }
        return account;
    }

    private boolean hasMemberAccess(CommandSender sender, Account account) {
        if (!(sender instanceof Player p)) {
            return true; // console / RCON
        }
        return p.hasPermission("treasury.gov.admin")
                || membershipService.isMember(account.getAccountId(), p.getUniqueId());
    }

    /**
     * Read-only view gate for balance + transaction history: admin, or anyone who
     * may read the account — a member, an authorizer (who is a member), or a
     * read-only <em>viewer</em> (PAR-237, e.g. a department secretary). Viewers get
     * no spend or management rights; those still require {@link #canTransferFrom}
     * and {@link #hasAuthorizerAccess}.
     */
    private boolean hasViewAccess(CommandSender sender, Account account) {
        if (!(sender instanceof Player p)) {
            return true; // console / RCON
        }
        return p.hasPermission("treasury.gov.admin")
                || membershipService.canView(account.getAccountId(), p.getUniqueId());
    }

    /**
     * Who may move money <em>out of</em> a government account. Members and
     * authorizers of the account can transfer/pay out from it to anyone (this is
     * how access is delegated: add an LP group as a member with
     * {@code /gov account member addgroup} and that group can spend, without
     * being able to modify members — that needs {@code treasury.gov.account.manage}
     * <em>and</em> authorizer access, see {@link #hasAuthorizerAccess}).
     * {@code treasury.gov.account.transfer} is a global grant over all gov
     * accounts; {@code treasury.gov.admin} is full access.
     */
    private boolean canTransferFrom(CommandSender sender, Account account) {
        // Console / RCON bypasses the per-account membership gate — the server is
        // the authority. A plain player needs the global transfer/admin node, or
        // membership/authorizer on this specific account. The per-account
        // member/authorizer predicate lives in the service
        // (MembershipService.canSpend); this command enforces it by denying when it
        // returns false. The coarse @Permission gate and these global nodes stay at
        // the command layer.
        if (!(sender instanceof Player p)) {
            return true;
        }
        return p.hasPermission("treasury.gov.admin")
                || p.hasPermission("treasury.gov.account.transfer")
                || membershipService.canSpend(account.getAccountId(), p.getUniqueId());
    }

    /**
     * Stricter gate for <em>managing</em> an account's members/authorizers:
     * authorizer (or admin) only — a plain member must not be able to add or
     * remove other members.
     */
    private boolean hasAuthorizerAccess(CommandSender sender, Account account) {
        if (!(sender instanceof Player p)) {
            return true; // console / RCON
        }
        return p.hasPermission("treasury.gov.admin")
                || membershipService.isAuthorizer(account.getAccountId(), p.getUniqueId());
    }

    /**
     * A group grant is stored whether or not the group exists, and a name that
     * matches no LuckPerms group never grants anyone anything. Say so at the point
     * of the mistake (usually a typo, or the display name in place of the internal
     * one); the grant is kept, so creating the group later makes it take effect.
     */
    private void warnIfUnknownGroup(CommandSender sender, String group) {
        if (!membershipService.isKnownGroup(group)) {
            message.send(sender, "treasury.gov.group-unknown", "group", group);
        }
    }

    /** A permission gate that always passes for console / RCON (non-player
     *  senders), since many gov nodes are {@code default: false} and would
     *  otherwise deny even the console. Players get the normal permission check. */
    private static boolean isAllowed(CommandSender sender, String node) {
        return !(sender instanceof Player) || sender.hasPermission(node);
    }

    private static UUID actorOf(CommandSender sender) {
        return CommandSenders.actorOf(sender);
    }

    private String resolvePlayerName(UUID uuid) {
        return CommandSenders.resolvePlayerName(uuid);
    }
}
