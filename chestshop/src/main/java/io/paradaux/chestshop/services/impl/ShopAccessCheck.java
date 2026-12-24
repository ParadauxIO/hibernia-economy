package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.BusinessAccountService;
import io.paradaux.chestshop.services.BusinessAccountService.Action;
import io.paradaux.chestshop.services.TradeScheduler;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.entity.Player;

/** A single interaction's ledger reads. Never reuse an allow on a later interaction. */
@Singleton
@Slf4j
public final class ShopAccessCheck {
    record Decision(UUID player, Account account, Set<Action> allowed) {}

    private static final ScopedValue<Map<String, Decision>> ACTIVE = ScopedValue.newInstance();
    private final Set<UUID> pending = new HashSet<>();
    private final TradeScheduler scheduler;
    private final AccountService accounts;
    private final BusinessAccountService business;

    @Inject
    public ShopAccessCheck(TradeScheduler scheduler, AccountService accounts, BusinessAccountService business) {
        this.scheduler = scheduler;
        this.accounts = accounts;
        this.business = business;
    }

    static Decision current(String name) {
        return ACTIVE.isBound() ? ACTIVE.get().get(name) : null;
    }

    public boolean resolving(String name, UUID player) {
        Decision d = current(name);
        return d != null && d.player().equals(player);
    }

    public void request(Player player, Set<String> names, Set<Action> actions, Runnable resume) {
        UUID id = player.getUniqueId();
        if (!pending.add(id)) return;
        try {
            scheduler.async(() -> {
                ScopedValue.Carrier decision;
                try {
                    decision = read(id, names, actions);
                } catch (RuntimeException failure) {
                    log.warn("Could not check shop access for {}", id, failure);
                    scheduler.main(() -> pending.remove(id));
                    return;
                }
                scheduler.main(() -> {
                    pending.remove(id);
                    if (player.isOnline() && !player.isDead()) decision.run(resume);
                });
            });
        } catch (RuntimeException failure) {
            pending.remove(id);
            throw failure;
        }
    }

    ScopedValue.Carrier read(UUID id, Set<String> names, Set<Action> actions) {
        Map<String, Decision> decisions = new HashMap<>();
        for (String name : names) {
            Account account = accounts.resolveAccount(name);
            Set<Action> allowed = EnumSet.noneOf(Action.class);
            if (account != null) {
                for (Action action : actions) {
                    if (business.canAccessBusinessAccount(id, account, action)) allowed.add(action);
                }
            }
            Decision result = new Decision(id, account, allowed);
            decisions.put(name, result);
            if (account != null) decisions.putIfAbsent(account.getShortName(), result);
        }
        return ScopedValue.where(ACTIVE, decisions);
    }
}
