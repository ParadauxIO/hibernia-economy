package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.BusinessAccountService;
import io.paradaux.chestshop.services.BusinessAccountService.Action;
import io.paradaux.chestshop.services.TradeScheduler;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

class ShopAccessCheckTest {
    private final AccountService accounts = mock(AccountService.class);
    private final BusinessAccountService firms = mock(BusinessAccountService.class);
    private final ArrayDeque<Runnable> reads = new ArrayDeque<>(), continuations = new ArrayDeque<>();
    private final TradeScheduler scheduler = new TradeScheduler() {
        @Override
        public void async(Runnable job) {
            reads.add(job);
        }

        @Override
        public void main(Runnable job) {
            continuations.add(job);
        }

        @Override
        public void close() {}
    };
    private final ShopAccessCheck checks = new ShopAccessCheck(scheduler, accounts, firms);
    private final Player player = mock(Player.class);

    @Test
    void decisionsBelongToOnePlayerAndExpireBeforeTheNextAction() {
        String name = "B:7";
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        var account = new Account("Store", name, UUID.randomUUID());
        when(accounts.resolveAccount(name)).thenReturn(account);
        when(firms.canAccessBusinessAccount(id, account, Action.STOCK)).thenReturn(true, false);
        for (boolean granted : new boolean[] {true, false}) {
            checks.request(player, Set.of(name), Set.of(Action.STOCK), () -> {
                assertThat(checks.resolving(name, UUID.randomUUID())).isFalse();
                assertThat(ShopAccessCheck.current(name).allowed().contains(Action.STOCK))
                        .isEqualTo(granted);
                assertThat(ShopAccessCheck.current(name).allowed()).doesNotContain(Action.DESTROY);
            });
            checks.request(player, Set.of(name), Set.of(Action.STOCK), () -> {
                throw new AssertionError("duplicate click");
            });
            assertThat(reads).hasSize(1);
            assertThat(ShopAccessCheck.current(name)).isNull();
            reads.remove().run();
            assertThat(ShopAccessCheck.current(name)).isNull();
            continuations.remove().run();
            assertThat(ShopAccessCheck.current(name)).isNull();
        }
        verify(firms, times(2)).canAccessBusinessAccount(id, account, Action.STOCK);
    }

    @Test
    void playerWhoDiedWhileWaitingDoesNotResumeAnOldAction() {
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        when(player.isDead()).thenReturn(true, false);
        Runnable resume = mock(Runnable.class);
        checks.request(player, Set.of("B:42"), Set.of(Action.DESTROY), resume);
        reads.remove().run();
        continuations.remove().run();
        verifyNoInteractions(resume);
        checks.request(player, Set.of("B:42"), Set.of(Action.STOCK), resume);
        reads.remove().run();
        continuations.remove().run();
        verify(resume).run();
    }

    @Test
    void disconnectedPlayerAndReadFailureCannotResume() {
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(accounts.resolveAccount("A:Store"))
                .thenThrow(new IllegalStateException("unavailable"))
                .thenReturn(null);
        Runnable resume = mock(Runnable.class);
        for (int i = 0; i < 2; i++) {
            checks.request(player, Set.of("A:Store"), Set.of(Action.STOCK), resume);
            reads.remove().run();
            continuations.remove().run();
        }
        verifyNoInteractions(resume);
    }
}
