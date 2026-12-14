package io.paradaux.treasury.commands.resolvers;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.common.cache.RefreshingCache;
import io.paradaux.hibernia.framework.commander.spi.ParameterResolver;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.cache.OnlinePlayerRoster;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

/**
 * Suggestion + binding resolver for {@code /pay <target>}. Suggests the two
 * things {@code /pay} can actually resolve: online player names and
 * (non-archived) government account display names.
 *
 * <p>Tab-completion runs on the command framework's suggestion thread, <em>not</em>
 * the main server thread, so this resolver must never touch live Bukkit state
 * ({@code Bukkit.getOnlinePlayers()} et al). Online player names come from
 * {@link OnlinePlayerRoster} — a lock-free, UUID-keyed mirror maintained on the main
 * thread by {@code OnlinePlayerRosterListener} — and government names from a small
 * in-memory cache refreshed off-thread. Both are safe to read off-thread.
 *
 * <p>{@link #resolve} never returns empty so the framework does not short-circuit
 * with its generic "Invalid target" — {@code PayCommand} distinguishes
 * player / government / unknown and owns the i18n rejection message.
 */
@Singleton
public class PayTargetResolver implements ParameterResolver<PayTarget> {

    private static final int MAX_SUGGESTIONS = 20;

    /**
     * Government accounts change rarely (created/archived via {@code /gov}). Their names are
     * served from memory: a stale or missing pool schedules a single-flight async refresh and the
     * caller gets the last-known names (none before the first load lands), so tab-completion —
     * which runs per keystroke — never queries the database on the calling thread (PAR-592).
     */
    private static final long GOV_REFRESH_MS = 60_000L;

    private static final long GOV_HARD_TTL_MS = 600_000L;

    private static final Object GOV_KEY = new Object();

    private final OnlinePlayerRoster onlineRoster;
    private final RefreshingCache<Object, List<String>> govNames;

    @Inject
    public PayTargetResolver(AccountService accountService, OnlinePlayerRoster onlineRoster, Treasury plugin) {
        this(
                accountService,
                onlineRoster,
                task -> Bukkit.getScheduler().runTaskAsynchronously(plugin, task),
                System::currentTimeMillis);
    }

    public PayTargetResolver(
            AccountService accountService, OnlinePlayerRoster onlineRoster, Executor executor, LongSupplier clock) {
        this.onlineRoster = onlineRoster;
        this.govNames = new RefreshingCache<>(
                ignored -> {
                    List<String> names = new ArrayList<>();
                    for (Account a : accountService.listGovernmentAccounts()) {
                        if (!a.isArchived() && a.getDisplayName() != null) names.add(a.getDisplayName());
                    }
                    return List.copyOf(names);
                },
                executor,
                clock,
                GOV_REFRESH_MS,
                GOV_HARD_TTL_MS,
                GOV_REFRESH_MS,
                1,
                e -> {});
    }

    @Override
    public Class<PayTarget> type() {
        return PayTarget.class;
    }

    @Override
    public Optional<PayTarget> resolve(String token, CommandSender sender) {
        return Optional.of(new PayTarget(token));
    }

    @Override
    public List<String> suggestions(String prefix, CommandSender sender) {
        String p = prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>(onlineRoster.suggestions(prefix, MAX_SUGGESTIONS));
        for (String gov : governmentNames()) {
            if (gov.toLowerCase(Locale.ROOT).startsWith(p)) out.add(gov);
        }
        return out.size() > MAX_SUGGESTIONS ? out.subList(0, MAX_SUGGESTIONS) : out;
    }

    private List<String> governmentNames() {
        List<String> names = govNames.getAsync(GOV_KEY, List.of());
        return names == null ? List.of() : names;
    }
}
