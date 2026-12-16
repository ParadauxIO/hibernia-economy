package io.paradaux.business.commands;

import com.google.inject.Inject;
import com.mojang.brigadier.LiteralMessage;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.paradaux.business.Business;
import io.paradaux.business.internal.model.directdebit.*;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.*;
import io.paradaux.business.services.FirmChoiceService;
import io.paradaux.hibernia.framework.commander.SuggestionQueries;
import io.paradaux.treasury.api.TreasuryApi;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.entity.Player;

/** Private choices share only an in-flight lookup. Recheck access after every completed request. */
public final class BusinessSuggestions {
    private final DirectDebitService debits;
    private final TreasuryApi treasury;

    private final FirmService firms;
    private final FirmStaffService staff;
    private final FirmAccountService accounts;
    private final FirmRoleService roles;
    private final FirmChoiceService choices;
    private final FirmSuggestionCache names;
    private final Executor executor;
    private final Map<Query, CompletableFuture<List<Choice>>> pending = new ConcurrentHashMap<>();

    private SuggestionQueries queries;
    private RegionValidator plots;
    private Business plugin;
    private FirmPlayerNameIndex players;

    enum Kind {
        OWNER,
        MANAGE_ACCOUNT,
        ARCHIVE,
        RELEASE,
        OUTGOING,
        INVITE,
        BEGIN,
        SENT,
        RECEIVED,
        SENT_USER,
        RECEIVED_USER,
        ORDER,
        PLOTS,
        OFFERS,
        PENDING,
        RESUME,
        REVOKE_DEBIT,
        CANCEL,
        CHARGE,
        ACCOUNTS,
        ROLES,
        DELETABLE,
        GRANT,
        REVOKE,
        FIRE,
        PROMOTE,
        DEMOTE,
        FIRMS,
        MEMBER,
        VIEW_ROLE_FIRMS,
        VIEW_ROLES,
        ASSIGN,
        ASSIGN_ROLE,
        INSPECT
    }

    record Query(UUID actor, Kind kind, String firm, String role, RolePermission action) {}

    record Choice(String value, String label) {
        Choice(String value) {
            this(value, "");
        }
    }

    @Inject
    public BusinessSuggestions(
            Business plugin,
            FirmService firms,
            FirmStaffService staff,
            FirmAccountService accounts,
            FirmRoleService roles,
            FirmChoiceService choices,
            FirmSuggestionCache names,
            TreasuryApi treasury,
            DirectDebitService debits,
            RegionValidator plots,
            FirmPlayerNameIndex players) {
        this(
                firms,
                staff,
                accounts,
                roles,
                choices,
                names,
                treasury,
                debits,
                task -> plugin.getServer().getScheduler().runTaskAsynchronously(plugin, task));
        this.queries = new SuggestionQueries(plugin);
        this.plots = plots;
        this.plugin = plugin;
        this.players = players;
    }

    BusinessSuggestions(
            FirmService firms,
            FirmStaffService staff,
            FirmAccountService accounts,
            FirmRoleService roles,
            FirmChoiceService choices,
            FirmSuggestionCache names,
            TreasuryApi treasury,
            DirectDebitService debits,
            Executor executor) {
        this.debits = debits;
        this.treasury = treasury;

        this.firms = firms;
        this.staff = staff;
        this.accounts = accounts;
        this.roles = roles;
        this.choices = choices;
        this.names = names;
        this.executor = executor;
    }

    public Map<String, SuggestionProvider<CommandSourceStack>> providers() {
        Map<String, SuggestionProvider<CommandSourceStack>> result = new HashMap<>();
        for (String action : List.of("accept", "reject")) {
            result.put("firm offer " + action + " <firm>", lookup(Kind.OFFERS));
        }
        for (String action : List.of(
                "transfer",
                "pay player",
                "pay business",
                "pay firm",
                "pay gov",
                "pay government",
                "pay account",
                "balance",
                "transactions",
                "withdraw",
                "deposit")) {
            String path = "firm account " + action + " <firm>";
            var permission = financeAction(action);
            result.put(path, permitted(permission));
            if (!action.equals("transfer")) result.put(path + " <accountId>", lookup(Kind.ACCOUNTS, permission));
        }
        result.put("firm account transfer <firm> <fromAccountId>", lookup(Kind.ACCOUNTS));
        result.put(
                "firm account transfer <firm> <fromAccountId> <toAccountId>",
                (ctx, b) -> suggest(
                        ctx,
                        b,
                        Kind.ACCOUNTS,
                        ctx.getArgument("fromAccountId", Integer.class).toString(),
                        RolePermission.MONEY_SPEND));
        for (String action : List.of(
                "pay player",
                "pay business",
                "pay firm",
                "pay gov",
                "pay government",
                "pay account",
                "balance",
                "transactions",
                "withdraw")) {
            result.put("firm " + action + " <firm>", permitted(financeAction(action)));
        }
        for (String kind : List.of("gov", "government")) {
            for (String path : List.of(
                    "firm pay " + kind + " <firm> <name>", "firm account pay " + kind + " <firm> <accountId> <name>")) {
                result.put(
                        path,
                        (ctx, b) -> complete(
                                b,
                                treasury.governmentAccountNames().stream()
                                        .map(Choice::new)
                                        .toList(),
                                ""));
            }
        }
        for (String action : List.of("fire", "staff fire", "staff promote", "staff demote")) {
            Kind operation = Kind.valueOf(action.replace("staff ", "").toUpperCase(Locale.ROOT));
            result.put("firm " + action + " <firm>", permitted(staffAction(operation)));
            result.put("firm " + action + " <firm> <user>", lookup(operation));
        }
        for (String root : List.of("firm role ", "firm staff role ")) {
            for (String action : List.of(
                    "rename", "delete", "list", "create", "permission add", "permission remove", "permission list")) {
                String path = root + action + " <firm>";
                boolean viewing = action.endsWith("list");
                result.put(path, viewing ? lookup(Kind.VIEW_ROLE_FIRMS) : permitted(RolePermission.ROLES_MANAGE));
                if (!action.equals("create") && !action.equals("list")) {
                    Kind kind = switch (action) {
                        case "delete" -> Kind.DELETABLE;
                        case "permission list" -> Kind.VIEW_ROLES;
                        default -> Kind.ROLES;
                    };
                    result.put(path + " <role>", lookup(kind));
                }
            }
            result.put(root + "permission add <firm> <role> <permission>", lookup(Kind.GRANT));
            result.put(root + "permission remove <firm> <role> <permission>", lookup(Kind.REVOKE));
        }
        for (String path : List.of(
                "deposit <firm>",
                "pay into <firm>",
                "account pay into <firm>",
                "info <firm>",
                "pay firm <firm> <target>",
                "pay business <firm> <target>",
                "account pay firm <firm> <accountId> <target>",
                "account pay business <firm> <accountId> <target>",
                "send <source> <target>")) {
            result.put(
                    "firm " + path,
                    (ctx, b) -> complete(
                            b,
                            names.activeFirmNames().stream().map(Choice::new).toList(),
                            path.endsWith("<target>")
                                    ? ctx.getArgument(path.startsWith("send") ? "source" : "firm", String.class)
                                    : ""));
        }
        for (String path : List.of(
                "list <user>",
                "pay player <firm> <player>",
                "account pay player <firm> <accountId> <player>",
                "debit propose recurring <firm> <player>",
                "debit propose ondemand <firm> <player>")) {
            result.put("firm " + path, (ctx, b) -> {
                if (!(ctx.getSource().getSender() instanceof Player viewer)) return b.buildFuture();
                String prefix = b.getRemaining();
                var indexed = prefix.isBlank() ? List.<String>of() : players.suggest(prefix, 40);
                return CompletableFuture.supplyAsync(
                                () -> {
                                    var candidates = new ArrayList<Choice>();
                                    for (var online : plugin.getServer().getOnlinePlayers())
                                        if (viewer.canSee(online)) candidates.add(new Choice(online.getName()));
                                    for (String name : indexed) {
                                        var online = plugin.getServer().getPlayerExact(name);
                                        if (online == null || viewer.canSee(online)) candidates.add(new Choice(name));
                                    }
                                    return candidates;
                                },
                                task -> plugin.getServer().getScheduler().runTask(plugin, task))
                        .thenCompose(items -> complete(b, items, ""));
            });
        }
        result.put("firm debit accept <id>", lookup(Kind.PENDING));
        result.put("firm debit reject <id>", lookup(Kind.PENDING));
        result.put("firm debit revoke <id>", lookup(Kind.REVOKE_DEBIT));
        result.put("firm debit resume <id>", lookup(Kind.RESUME));
        result.put("firm debit cancel <firm> <id>", lookup(Kind.CANCEL));
        result.put("firm debit charge <firm> <id>", lookup(Kind.CHARGE));
        for (String action : List.of("charge", "cancel", "list", "propose recurring", "propose ondemand")) {
            result.put("firm debit " + action + " <firm>", permitted(RolePermission.MONEY_SPEND));
        }
        for (String type : List.of("recurring", "ondemand")) {
            result.put(
                    "firm debit propose " + type + " <firm> <player> <period>",
                    (ctx, b) ->
                            complete(b, List.of(new Choice("daily"), new Choice("weekly"), new Choice("monthly")), ""));
        }
        for (String root : List.of("firm tax", "firm admin tax")) {
            result.put(
                    root + " exempt <firm> <exempt>",
                    (ctx, b) -> complete(b, List.of(new Choice("true"), new Choice("false")), ""));
        }
        for (String action :
                List.of("set alias", "alias", "clear alias", "clearalias", "default", "setdefault", "archive")) {
            String path = "firm account " + action + " <firm>";
            var permission = switch (action) {
                case "archive" -> RolePermission.ACCOUNT_ARCHIVE;
                case "default", "setdefault" -> RolePermission.ACCOUNT_DEFAULT;
                default -> RolePermission.ACCOUNT_ALIAS;
            };
            result.put(path, permitted(permission));
            result.put(
                    path + " <accountId>",
                    lookup(action.equals("archive") ? Kind.ARCHIVE : Kind.MANAGE_ACCOUNT, permission));
        }
        for (String action : List.of("members", "authorizers", "sync")) {
            String path = "firm account " + action + " <firm>";
            result.put(path, permitted(RolePermission.MONEY_AUTHORIZE));
            result.put(path + " <accountId>", lookup(Kind.ACCOUNTS, RolePermission.MONEY_AUTHORIZE));
        }
        for (String action :
                List.of("set hq", "set discord", "attribute set hq", "attribute set discord", "offer rescind")) {
            result.put(
                    "firm " + action + " <firm>",
                    permitted(
                            action.endsWith("hq")
                                    ? RolePermission.PROFILE_HQ
                                    : action.endsWith("discord")
                                            ? RolePermission.PROFILE_DISCORD
                                            : RolePermission.STAFF_RESCIND));
        }
        for (String path : List.of("set hq", "attribute set hq", "admin set hq"))
            result.put("firm " + path + " <firm> <plot>", lookup(Kind.PLOTS));
        result.put("firm account create <firm>", permitted(RolePermission.ACCOUNT_CREATE));
        result.put("firm disband <firm>", lookup(Kind.OWNER));
        for (String path : List.of("firm admin release-name <firmId>", "firm admin releasename <firmId>"))
            result.put(path, lookup(Kind.RELEASE));
        for (String action : List.of("staff invite", "offer", "hire")) {
            String path = "firm " + action + " <firm>";
            result.put(path, permitted(RolePermission.STAFF_INVITE));
            result.put(path + " <user>", lookup(Kind.INVITE));
        }
        result.put("firm offer rescind <firm> <user>", lookup(Kind.OUTGOING));
        for (String prefix : List.of("firm transfer ", "firm owner ")) {
            result.put(prefix + "begin <firm>", lookup(Kind.OWNER));
            result.put(prefix + "begin <firm> <user>", lookup(Kind.BEGIN));
            for (String action : List.of("confirm", "cancel", "complete", "reject")) {
                String path = prefix + action + " <firm>";
                var mode = switch (action) {
                    case "complete", "reject" -> Kind.RECEIVED;

                    default -> Kind.SENT;
                };
                result.put(path, lookup(mode));
                result.put(path + " <user>", lookup(Kind.valueOf(mode.name() + "_USER")));
            }
        }
        for (String root : List.of("firm role ", "firm staff role "))
            result.put(root + "create <firm> <role> <order>", lookup(Kind.ORDER));
        for (String action : List.of("sales", "sales summary", "sales export", "sales toggle"))
            result.put("firm " + action + " <firm>", permitted(financeAction(action)));
        for (String action : List.of("sales summary", "sales export"))
            result.put(
                    "firm " + action + " <firm> <days>",
                    (ctx, b) -> complete(
                            b, List.of(new Choice("1"), new Choice("7"), new Choice("14"), new Choice("30")), ""));
        result.put("firm send <source>", permitted(RolePermission.MONEY_SPEND));
        for (String root : List.of("firm staff assign", "firm assign")) {
            result.put(root + " <firm>", permitted(RolePermission.STAFF_ASSIGN));
            result.put(root + " <firm> <user>", lookup(Kind.ASSIGN));
            result.put(root + " <firm> <user> <role>", lookup(Kind.ASSIGN_ROLE));
        }
        result.put("firm access <firm>", lookup(Kind.MEMBER));
        result.put("firm access <firm> <user>", lookup(Kind.INSPECT));
        return Map.copyOf(result);
    }

    private SuggestionProvider<CommandSourceStack> lookup(Kind kind) {
        return lookup(kind, RolePermission.MONEY_SPEND);
    }

    private static RolePermission financeAction(String action) {
        return switch (action) {
            case "balance" -> RolePermission.FINANCE_BALANCE;
            case "transactions" -> RolePermission.FINANCE_HISTORY;
            case "sales" -> RolePermission.SALES_READ;
            case "sales summary" -> RolePermission.SALES_SUMMARY;
            case "sales export" -> RolePermission.SALES_EXPORT;
            case "sales toggle" -> RolePermission.SALES_CONFIGURE;
            default -> RolePermission.MONEY_SPEND;
        };
    }

    private static RolePermission staffAction(Kind kind) {
        return switch (kind) {
            case PLOTS -> RolePermission.PROFILE_HQ;
            case OUTGOING -> RolePermission.STAFF_RESCIND;
            case INVITE -> RolePermission.STAFF_INVITE;
            case FIRE -> RolePermission.STAFF_REMOVE;
            case ASSIGN, ASSIGN_ROLE -> RolePermission.STAFF_ASSIGN;
            case PROMOTE -> RolePermission.STAFF_PROMOTE;
            case DEMOTE -> RolePermission.STAFF_DEMOTE;
            default -> RolePermission.ROLES_MANAGE;
        };
    }

    private SuggestionProvider<CommandSourceStack> permitted(RolePermission action) {
        return lookup(Kind.FIRMS, action);
    }

    private SuggestionProvider<CommandSourceStack> lookup(Kind kind, RolePermission action) {
        return (ctx, b) -> suggest(ctx, b, kind, "", action);
    }

    private CompletableFuture<Suggestions> suggest(
            CommandContext<CommandSourceStack> ctx,
            SuggestionsBuilder builder,
            Kind kind,
            String excluded,
            RolePermission action) {
        if (kind == Kind.RELEASE)
            return queries.query(
                            "release",
                            () -> choices.releasable().stream()
                                    .map(String::valueOf)
                                    .toList())
                    .thenCompose(items ->
                            complete(builder, items.stream().map(Choice::new).toList(), excluded));
        if (!(ctx.getSource().getSender() instanceof Player player)) return builder.buildFuture();
        String firm = switch (kind) {
            case OWNER, SENT, RECEIVED, OFFERS, FIRMS, MEMBER, VIEW_ROLE_FIRMS, PENDING, RESUME, REVOKE_DEBIT -> "";
            default -> ctx.getArgument("firm", String.class);
        };
        String role = kind == Kind.GRANT || kind == Kind.REVOKE ? ctx.getArgument("role", String.class) : "";
        Query query = new Query(player.getUniqueId(), kind, firm, role, action);
        if (pending.size() >= 256) return builder.buildFuture();
        var future = pending.computeIfAbsent(query, q -> CompletableFuture.supplyAsync(() -> load(q), executor));
        var loaded = future.whenComplete((ignored, error) -> pending.remove(query, future))
                .completeOnTimeout(List.of(), 2, TimeUnit.SECONDS)
                .exceptionally(error -> List.of());
        if (kind == Kind.INVITE || kind == Kind.BEGIN) {
            return loaded.thenCombine(queries.visible(player), (blocked, online) -> {
                        if (blocked.isEmpty()) return List.<Choice>of();
                        var unavailable = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
                        blocked.forEach(item -> unavailable.add(item.value()));
                        return online.stream()
                                .filter(p -> !unavailable.contains(p.id().toString()))
                                .map(p -> new Choice(p.name()))
                                .toList();
                    })
                    .thenCompose(items -> complete(builder, items, excluded));
        }
        if (plugin != null
                && EnumSet.of(
                                Kind.FIRE,
                                Kind.PROMOTE,
                                Kind.DEMOTE,
                                Kind.ASSIGN,
                                Kind.INSPECT,
                                Kind.OUTGOING,
                                Kind.SENT_USER,
                                Kind.RECEIVED_USER)
                        .contains(kind)) {
            return loaded.thenApplyAsync(
                            items -> items.stream()
                                    .filter(item -> {
                                        var online = plugin.getServer().getPlayerExact(item.value());
                                        return online == null || player.canSee(online);
                                    })
                                    .toList(),
                            task -> plugin.getServer().getScheduler().runTask(plugin, task))
                    .thenCompose(items -> complete(builder, items, excluded));
        }
        return loaded.thenCompose(items -> complete(builder, items, excluded));
    }

    List<Choice> load(Query q) {
        if (q.kind() == Kind.VIEW_ROLE_FIRMS && !choices.granularEnabled()) {
            return choices.permittedFirms(q.actor().toString(), RolePermission.ROLES_MANAGE).stream()
                    .map(Choice::new)
                    .toList();
        }
        if (q.kind() == Kind.OWNER || q.kind() == Kind.MEMBER || q.kind() == Kind.VIEW_ROLE_FIRMS)
            return firms.listOwnedOrMemberFirms(q.actor()).stream()
                    .filter(f -> !Boolean.TRUE.equals(f.getArchived())
                            && (q.kind() != Kind.OWNER || q.actor().toString().equalsIgnoreCase(f.getProprietorUuid())))
                    .map(f -> new Choice(f.getDisplayName()))
                    .toList();
        if (EnumSet.of(Kind.SENT, Kind.SENT_USER, Kind.RECEIVED, Kind.RECEIVED_USER)
                .contains(q.kind())) {
            return choices
                    .transfers(
                            q.actor().toString(),
                            q.firm(),
                            q.kind() != Kind.SENT && q.kind() != Kind.SENT_USER,
                            q.kind() == Kind.RECEIVED || q.kind() == Kind.RECEIVED_USER)
                    .stream()
                    .map(Choice::new)
                    .toList();
        }
        if (q.kind() == Kind.OFFERS)
            return choices.pendingFirmNames(q.actor().toString()).stream()
                    .map(Choice::new)
                    .toList();
        if (q.kind() == Kind.FIRMS) {
            return choices.permittedFirms(q.actor().toString(), q.action()).stream()
                    .map(Choice::new)
                    .toList();
        }
        if (q.kind() == Kind.PENDING || q.kind() == Kind.RESUME || q.kind() == Kind.REVOKE_DEBIT) {
            if (!debits.isEnabled()) return List.of();
            return mandates(q.kind(), debits.listForPayer(q.actor()));
        }
        var firm = firms.getFirmByNameOrId(q.firm());
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) return List.of();
        int id = firm.getFirmId();
        if (q.kind() == Kind.CANCEL || q.kind() == Kind.CHARGE) {
            if (!debits.isEnabled() || !CommandSupport.canAccessFirmFinances(firms, staff, id, q.actor()))
                return List.of();
            return mandates(q.kind(), debits.listForFirm(id));
        }
        if (q.kind() == Kind.BEGIN)
            return firms.isProprietor(id, q.actor())
                    ? List.of(new Choice(q.actor().toString()))
                    : List.of();
        if (q.kind() == Kind.ACCOUNTS || q.kind() == Kind.MANAGE_ACCOUNT || q.kind() == Kind.ARCHIVE) {
            if (!staff.hasPermission(id, q.actor(), q.action())) return List.of();
            if (q.kind() == Kind.ARCHIVE && firm.getDefaultAccountId() == null) return List.of();
            return accounts.listAccounts(id).stream()
                    .filter(a -> !a.isArchived()
                            && (q.kind() != Kind.ARCHIVE
                                    || !Objects.equals(a.getAccountId(), firm.getDefaultAccountId())))
                    .map(a -> new Choice(Integer.toString(a.getAccountId()), a.getDisplayName()))
                    .toList();
        }
        if (q.kind() == Kind.INSPECT || (q.kind() == Kind.VIEW_ROLES && choices.granularEnabled())) {
            if (!firms.isProprietor(id, q.actor()) && !staff.isEmployedBy(id, q.actor())) return List.of();
        } else if (!staff.hasPermission(id, q.actor(), staffAction(q.kind()))) return List.of();
        if (q.kind() == Kind.PLOTS)
            return plots.suggestions(q.actor()).stream().map(Choice::new).toList();
        if (q.kind() == Kind.OUTGOING)
            return choices.outgoing(id).stream().map(Choice::new).toList();
        if (q.kind() == Kind.INVITE) {
            var excluded = new ArrayList<Choice>();
            excluded.add(new Choice(q.actor().toString()));
            excluded.add(new Choice(firm.getProprietorUuid()));
            choices.unavailable(id).forEach(uuid -> excluded.add(new Choice(uuid)));
            return excluded;
        }
        if (q.kind() == Kind.ASSIGN
                || q.kind() == Kind.INSPECT
                || q.kind() == Kind.FIRE
                || q.kind() == Kind.PROMOTE
                || q.kind() == Kind.DEMOTE) {
            return choices.actionCandidates(id, q.actor().toString(), q.kind().name()).stream()
                    .map(Choice::new)
                    .toList();
        }
        var available = roles.getFirmRoles(id);
        if (q.kind() == Kind.ORDER) {
            var used = new TreeSet<Integer>();
            available.forEach(r -> used.add(r.getRoleRankOrder()));
            if (used.isEmpty()) return List.of();
            return java.util.stream.IntStream.rangeClosed(1, used.size() + 20)
                    .mapToLong(i -> (long) i + used.first())
                    .filter(i -> i <= Integer.MAX_VALUE && !used.contains((int) i))
                    .mapToObj(i -> new Choice(Long.toString(i)))
                    .toList();
        }
        if (q.kind() == Kind.DELETABLE || q.kind() == Kind.ASSIGN_ROLE) {
            var highest =
                    available.stream().mapToInt(r -> r.getRoleRankOrder()).min().orElse(Integer.MIN_VALUE);
            return available.stream()
                    .filter(r -> r.getRoleRankOrder() > highest)
                    .map(r -> new Choice(r.getRoleName()))
                    .toList();
        }
        if (q.kind() == Kind.ROLES || q.kind() == Kind.VIEW_ROLES)
            return available.stream().map(r -> new Choice(r.getRoleName())).toList();
        if (available.stream().noneMatch(r -> r.getRoleName().equalsIgnoreCase(q.role()))) return List.of();
        var granted = EnumSet.noneOf(RolePermission.class);
        roles.getFirmRolePermissions(id, q.role()).forEach(p -> granted.add(p.getPermission()));
        boolean granular = choices.granularEnabled();
        return Arrays.stream(RolePermission.values())
                .filter(p -> p != RolePermission.DEFAULT && p.actions().contains(p) == granular)
                .filter(p -> granted.contains(p) == (q.kind() == Kind.REVOKE))
                .map(p -> new Choice(p.getNode()))
                .toList();
    }

    private static List<Choice> mandates(Kind action, List<DirectDebitMandate> mandates) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return mandates.stream()
                .filter(m -> !m.getStatus().isTerminal())
                .filter(m -> switch (action) {
                    case PENDING ->
                        m.getStatus() == DirectDebitStatus.PENDING
                                && m.getExpiresAt() != null
                                && m.getExpiresAt().isAfter(now);
                    case RESUME -> m.getStatus() == DirectDebitStatus.SUSPENDED;
                    case CHARGE ->
                        m.getKind() == DirectDebitKind.ON_DEMAND && m.getStatus() == DirectDebitStatus.ACTIVE;
                    case CANCEL, REVOKE_DEBIT -> true;
                    default -> false;
                })
                .map(m -> new Choice(m.getMandateId().toString()))
                .toList();
    }

    static CompletableFuture<Suggestions> complete(SuggestionsBuilder b, List<Choice> items, String excluded) {
        var seen = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        items.stream()
                .filter(c -> !c.value().equalsIgnoreCase(excluded)
                        && c.value().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase()))
                .filter(c -> seen.add(c.value()))
                .limit(20)
                .forEach(c -> {
                    if (c.label() == null || c.label().isBlank()) b.suggest(c.value());
                    else b.suggest(c.value(), new LiteralMessage(c.label()));
                });
        return b.buildFuture();
    }
}
