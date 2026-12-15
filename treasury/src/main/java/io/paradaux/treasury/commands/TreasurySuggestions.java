package io.paradaux.treasury.commands;

import com.google.inject.Inject;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.paradaux.hibernia.framework.commander.SuggestionQueries;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.api.BusinessAccountLookup;
import io.paradaux.treasury.api.ingest.IngestApi;
import io.paradaux.treasury.commands.resolvers.PayTargetResolver;
import io.paradaux.treasury.model.tax.TaxCycleType;
import io.paradaux.treasury.services.AccountChoiceService;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.MembershipService;
import java.util.*;
import java.util.concurrent.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public final class TreasurySuggestions {
    private static final List<String> KINDS = List.of("player", "firm", "gov", "account");
    private final Treasury plugin;
    private final PayTargetResolver targets;
    private final AccountService accounts;

    private final SuggestionQueries queries;
    private final MembershipService membership;
    private final AccountChoiceService choices;

    @Inject
    public TreasurySuggestions(
            Treasury plugin,
            PayTargetResolver targets,
            AccountService accounts,
            MembershipService membership,
            AccountChoiceService choices) {
        this.membership = membership;
        this.choices = choices;

        this.queries = new SuggestionQueries(plugin);
        this.plugin = plugin;
        this.targets = targets;
        this.accounts = accounts;
    }

    public Map<String, SuggestionProvider<CommandSourceStack>> providers() {
        Map<String, SuggestionProvider<CommandSourceStack>> result = new HashMap<>();
        for (String root : List.of("pay-account", "treasury admin balance", "treasury admin info")) {
            result.put(root + " <type>", (ctx, b) -> complete(b, KINDS));
            result.put(root + " <type> " + (root.equals("pay-account") ? "<account>" : "<id>"), typed("type"));
        }
        String transfer = "treasury admin transfer <fromType>";
        result.put(transfer, (ctx, b) -> complete(b, KINDS));
        result.put(transfer + " <from>", typed("fromType"));
        result.put(transfer + " <from> <toType>", (ctx, b) -> complete(b, KINDS));
        result.put(transfer + " <from> <toType> <to>", typed("toType"));
        for (String path : List.of(
                "gov account pay player <from>",
                "gov account pay firm <from>",
                "gov account pay account <from>",
                "gov account transfer <from>",
                "gov payout <from>",
                "gov pay <from>",
                "gov payout-account <from>")) {
            result.put(path, this::sources);
        }
        for (String path : List.of("gov account transfer <from> <to>", "gov pay <from> <to>")) {
            result.put(
                    path,
                    (ctx, b) -> complete(
                            b,
                            targets.governmentNames().stream()
                                    .filter(name -> !name.equalsIgnoreCase(ctx.getArgument("from", String.class)))
                                    .toList()));
        }
        for (String action : List.of("balance", "history", "transactions")) {
            result.put("gov account " + action + " <name>", scope("VIEW"));
        }
        result.put("gov account archive <name>", (ctx, b) -> complete(b, targets.governmentNames()));
        for (String role : List.of("member", "viewer", "authorizer")) {
            String access = "gov access " + role + " ";
            String legacy = "gov account " + (role.equals("authorizer") ? "auth" : role) + " ";
            for (String root : List.of(access, legacy)) result.put(root + "list <account>", scope("SPEND"));
            for (String action : List.of("add", "remove")) {
                String path = access + action + " <account>";
                result.put(path, scope("MANAGE"));
                for (boolean group : List.of(true, false)) {
                    String old = legacy + action + (group ? "group" : "") + " <account>";
                    result.put(old, scope("MANAGE"));
                    var provider = grants(role, action.equals("remove"), group);
                    result.put(path + (group ? " group <group>" : " player <player>"), provider);
                    result.put(old + (group ? " <group>" : " <player>"), provider);
                }
            }
        }
        for (boolean revoke : List.of(true, false)) {
            result.put(revoke ? "fine revoke <id>" : "fine info <id>", (ctx, b) -> {
                if (!(ctx.getSource().getSender() instanceof Player p)) return b.buildFuture();
                UUID actor = p.getUniqueId();
                boolean admin = p.hasPermission("treasury.gov.admin");
                return queries.query(List.of("fine", actor, revoke, admin), () -> {
                            if (!revoke)
                                return choices.personalIds(actor).stream()
                                        .map(String::valueOf)
                                        .toList();
                            var names = admin ? List.<String>of() : governments(actor, "SPEND");
                            if (!admin && names.isEmpty()) return List.of();
                            return choices.revocableIds(names, admin).stream()
                                    .map(String::valueOf)
                                    .toList();
                        })
                        .thenCompose(items -> complete(b, items));
            });
        }
        result.put(
                "treasury admin ingest <source>",
                (ctx, b) -> CompletableFuture.supplyAsync(
                                () -> plugin.getServer().getServicesManager().getRegistrations(IngestApi.class).stream()
                                        .flatMap(r -> r.getProvider().supportedSources().stream())
                                        .toList(),
                                task -> plugin.getServer().getScheduler().runTask(plugin, task))
                        .thenCompose(items -> complete(b, items)));
        result.put("sales summary <days>", (ctx, b) -> complete(b, List.of("1", "7", "14", "30")));
        result.put(
                "pay <target>",
                (ctx, b) -> queries.visible(ctx.getSource().getSender())
                        .thenCompose(online -> queries.query("quick", choices::unambiguousGovernments)
                                .thenCompose(names -> {
                                    var gov = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
                                    gov.addAll(targets.governmentNames());
                                    var choices = new ArrayList<String>();
                                    for (var player : online)
                                        if (!gov.contains(player.name())) choices.add(player.name());
                                    choices.addAll(names);
                                    // Paper sends no response packet for an empty suggestion list.
                                    return complete(b, choices)
                                            .thenApply(matches -> matches.isEmpty()
                                                    ? b.suggest("<target>").build()
                                                    : matches);
                                })));
        for (String path : List.of(
                "fine create player <account>",
                "fine create firm <account>",
                "fine create account <account>",
                "fine issue <account>",
                "fine firm <account>",
                "fine account <account>")) {
            result.put(path, (ctx, b) -> {
                CommandSender sender = ctx.getSource().getSender();
                if (!(sender instanceof Player) || sender.hasPermission("treasury.gov.admin")) {
                    return complete(b, targets.governmentNames());
                }
                return scoped(sender, b, "SPEND");
            });
        }
        result.put(
                "gov account pay player <from> <to>",
                (ctx, b) -> recipient("player", ctx.getSource().getSender(), b));
        for (String path : List.of(
                "gov account pay firm <from> <to>",
                "fine create firm <account> <firm>",
                "fine firm <account> <firm>")) {
            result.put(path, (ctx, b) -> recipient("firm", ctx.getSource().getSender(), b));
        }
        result.put(
                "transactions export <accountId>",
                (ctx, b) -> scoped(ctx.getSource().getSender(), b, "EXPORT"));
        for (String path : List.of("tax trigger <cycle>", "treasury admin tax trigger <cycle>")) {
            result.put(
                    path,
                    (ctx, b) -> complete(
                            b,
                            Arrays.stream(TaxCycleType.values())
                                    .map(t -> t.name().toLowerCase(Locale.ROOT))
                                    .toList()));
        }
        return Map.copyOf(result);
    }

    private SuggestionProvider<CommandSourceStack> typed(String argument) {
        return (ctx, b) -> recipient(
                ctx.getArgument(argument, String.class), ctx.getSource().getSender(), b);
    }

    private CompletableFuture<Suggestions> sources(
            com.mojang.brigadier.context.CommandContext<CommandSourceStack> ctx, SuggestionsBuilder b) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(sender instanceof Player)
                || sender.hasPermission("treasury.gov.admin")
                || sender.hasPermission("treasury.gov.account.transfer")) return complete(b, targets.governmentNames());
        return scoped(sender, b, "SPEND");
    }

    private SuggestionProvider<CommandSourceStack> scope(String scope) {
        return (ctx, b) -> scoped(ctx.getSource().getSender(), b, scope);
    }

    private List<String> governments(UUID actor, String scope) {
        return choices.accessibleGovernments(actor, membership.getGroupsForUuid(actor), scope);
    }

    private CompletableFuture<Suggestions> scoped(CommandSender sender, SuggestionsBuilder b, String scope) {
        if (!scope.equals("EXPORT") && (!(sender instanceof Player) || sender.hasPermission("treasury.gov.admin")))
            return complete(b, targets.governmentNames());
        if (!(sender instanceof Player p)) return b.buildFuture();
        UUID actor = p.getUniqueId();
        return queries.query(
                        List.of(actor, scope),
                        () -> scope.equals("EXPORT")
                                ? choices.exportableIds(actor).stream()
                                        .map(String::valueOf)
                                        .toList()
                                : governments(actor, scope))
                .thenCompose(items -> complete(b, items));
    }

    private SuggestionProvider<CommandSourceStack> grants(String role, boolean remove, boolean group) {
        return (ctx, b) -> {
            CommandSender sender = ctx.getSource().getSender();
            boolean admin = !(sender instanceof Player) || sender.hasPermission("treasury.gov.admin");
            UUID actor = sender instanceof Player p ? p.getUniqueId() : new UUID(0, 0);
            String name = ctx.getArgument("account", String.class);
            if (!admin && role.equals("authorizer")) return b.buildFuture();
            var roster = group
                    ? CompletableFuture.completedFuture(List.<SuggestionQueries.Online>of())
                    : queries.visible(sender);
            return roster.thenCompose(online ->
                            queries.query(List.of(actor, admin, role, remove, group, name, online), () -> {
                                var account = accounts.getGovernmentAccountByName(name);
                                if (account == null || account.isArchived()) return List.of();
                                int id = account.getAccountId();
                                if (!admin && !membership.isAuthorizer(id, actor)) return List.of();
                                if (group) {
                                    var members = membership.getGroupMembers(id);
                                    var current = switch (role) {
                                        case "viewer" -> membership.getGroupViewers(id);
                                        case "authorizer" -> membership.getGroupAuthorizers(id);
                                        default -> members;
                                    };
                                    if (remove) return current;
                                    return (role.equals("authorizer") ? members : membership.knownGroups())
                                            .stream()
                                                    .filter(g ->
                                                            current.stream().noneMatch(g::equalsIgnoreCase)
                                                                    && (!role.equals("viewer")
                                                                            || members.stream()
                                                                                    .noneMatch(g::equalsIgnoreCase)))
                                                    .toList();
                                }
                                var members = membership.getMembers(id);
                                var current = switch (role) {
                                    case "viewer" -> membership.getViewers(id);
                                    case "authorizer" -> membership.getAuthorizers(id);
                                    default -> members;
                                };
                                return online.stream()
                                        .filter(p -> current.stream().anyMatch(x -> p.id().equals(x.getMemberUuid()))
                                                == remove)
                                        .filter(p -> remove
                                                || role.equals("member")
                                                || members.stream().anyMatch(x -> p.id().equals(x.getMemberUuid()))
                                                        == role.equals("authorizer"))
                                        .map(SuggestionQueries.Online::name)
                                        .toList();
                            }))
                    .thenCompose(items -> complete(b, items));
        };
    }

    private CompletableFuture<Suggestions> recipient(String kind, CommandSender sender, SuggestionsBuilder b) {
        return switch (kind.toLowerCase(Locale.ROOT)) {
            case "gov", "government" -> complete(b, targets.governmentNames());
            case "player", "firm", "business" ->
                CompletableFuture.supplyAsync(
                                () -> {
                                    var server = plugin.getServer();
                                    if (kind.equalsIgnoreCase("player")) {
                                        return server.getOnlinePlayers().stream()
                                                .filter(p -> !(sender instanceof Player viewer) || viewer.canSee(p))
                                                .map(Player::getName)
                                                .toList();
                                    }
                                    var lookup = server.getServicesManager().load(BusinessAccountLookup.class);
                                    return lookup == null ? List.<String>of() : List.copyOf(lookup.activeFirmNames());
                                },
                                task -> plugin.getServer().getScheduler().runTask(plugin, task))
                        .thenCompose(items -> complete(b, items));
            // A known account number remains valid input without exposing a directory of IDs.
            default -> b.buildFuture();
        };
    }

    static CompletableFuture<Suggestions> complete(SuggestionsBuilder b, List<String> items) {
        Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        items.stream()
                .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase()))
                .filter(seen::add)
                .limit(20)
                .forEach(b::suggest);
        return b.buildFuture();
    }
}
