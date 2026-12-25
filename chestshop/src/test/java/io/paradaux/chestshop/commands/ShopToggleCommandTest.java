package io.paradaux.chestshop.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.impl.ShopAccessCheck;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.treasury.api.MarketApi;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** The toggles register the shop off-thread first, then apply their flag writes inside a main-thread task. */
class ShopToggleCommandTest extends ServerTest {

    private MarketService marketService;
    private MarketApi market;
    private MarketSyncService marketSync;
    private PreviewService previews;
    private io.paradaux.hibernia.framework.i18n.Message message;
    private Player player;
    private Sign sign;
    private AccountService accounts;
    private ShopAccessCheck accessChecks;
    private final List<Runnable> scheduled = new ArrayList<>();
    private ShopToggleCommand command;

    @BeforeEach
    void wire() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        Server mockServer = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(mockServer);
        when(mockServer.getScheduler()).thenReturn(scheduler);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            scheduled.add(call.getArgument(1));
            return null;
        });
        marketService = mock(MarketService.class);
        market = mock(MarketApi.class);
        when(marketService.enabled()).thenReturn(true);
        when(marketService.market()).thenReturn(market);
        marketSync = mock(MarketSyncService.class);
        previews = mock(PreviewService.class);
        message = mock(io.paradaux.hibernia.framework.i18n.Message.class);
        SignService signService = mock(SignService.class);
        accounts = mock(AccountService.class);
        accessChecks = mock(ShopAccessCheck.class);

        player = mock(Player.class);
        Block block = mock(Block.class);
        sign = mock(Sign.class);
        World world = mock(World.class);
        when(world.getName()).thenReturn("world");
        Location l = mock(Location.class);
        when(l.getWorld()).thenReturn(world);
        when(l.getBlockX()).thenReturn(1);
        when(l.getBlockY()).thenReturn(64);
        when(l.getBlockZ()).thenReturn(2);
        when(sign.getLocation()).thenReturn(l);
        when(block.getType()).thenReturn(Material.OAK_WALL_SIGN);
        when(block.getState(false)).thenReturn(sign);
        when(player.getTargetBlockExact(5)).thenReturn(block);
        when(sign.getLines()).thenReturn(new String[] {"Owner", "1", "B 1", "STONE"});
        when(signService.isValid(sign)).thenReturn(true);
        when(accounts.isOwner(player, sign)).thenReturn(true);

        command = new ShopToggleCommand(
                plugin,
                marketService,
                marketSync,
                signService,
                accounts,
                mock(AdminBypassService.class),
                previews,
                message,
                accessChecks);
    }

    @Test
    void visibility_notRegistered_messagesAndWritesNoFlag() {
        when(marketSync.registerShop(sign)).thenReturn(CompletableFuture.completedFuture(false));

        command.toggleVisibility(player, true);
        assertThat(scheduled).hasSize(1);
        scheduled.forEach(Runnable::run);

        verify(message).send(player, "shop.not-registered");
        verify(market, never()).setShopVisibility(anyString(), anyInt(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void visibility_registered_writesFlagOnlyInsideTheScheduledTask() {
        when(marketSync.registerShop(sign)).thenReturn(CompletableFuture.completedFuture(true));

        command.toggleVisibility(player, false);
        verifyNoInteractions(market); // nothing before the main-thread task runs
        assertThat(scheduled).hasSize(1);
        scheduled.forEach(Runnable::run);

        verify(market).setShopVisibility("world", 1, 64, 2, false);
        verify(message).send(player, "shop.visibility-set", "value", "hidden");
    }

    @Test
    void hologramOn_registered_refreshesFromTheRegistryRow() {
        when(marketSync.registerShop(sign)).thenReturn(CompletableFuture.completedFuture(true));

        command.toggleHologram(player, true);
        verifyNoInteractions(market, previews);
        scheduled.forEach(Runnable::run);

        verify(market).setShopHologram("world", 1, 64, 2, true);
        verify(previews).refresh("world", 1, 64, 2);
        verify(message).send(player, "shop.hologram-set", "value", "shown");
    }

    @Test
    void hologramOff_registered_destroysPreview() {
        when(marketSync.registerShop(sign)).thenReturn(CompletableFuture.completedFuture(true));

        command.toggleHologram(player, false);
        scheduled.forEach(Runnable::run);

        verify(market).setShopHologram("world", 1, 64, 2, false);
        verify(previews).destroy("world", 1, 64, 2);
    }

    @Test
    void hologram_notRegistered_writesNothing() {
        when(marketSync.registerShop(sign)).thenReturn(CompletableFuture.completedFuture(false));

        command.toggleHologram(player, true);
        scheduled.forEach(Runnable::run);

        verify(message).send(player, "shop.not-registered");
        verify(market, never()).setShopHologram(anyString(), anyInt(), anyInt(), anyInt(), anyBoolean());
        verify(previews, never()).refresh(anyString(), anyInt(), anyInt(), anyInt());
    }

    @Test
    void marketDisabled_neverRegisters() {
        when(marketService.enabled()).thenReturn(false);

        command.toggleVisibility(player, true);

        verify(message).send(player, "find.no-search");
        verify(marketSync, never()).registerShop(any());
        assertThat(scheduled).isEmpty();
    }

    @Test
    void firmShop_ownershipIsReadThroughTheAccessCheckNotInline() {
        when(sign.getLines()).thenReturn(new String[] {"B:Acme", "1", "B 1", "STONE"});
        when(marketSync.registerShop(sign)).thenReturn(CompletableFuture.completedFuture(true));

        command.toggleVisibility(player, true);

        var resume = ArgumentCaptor.forClass(Runnable.class);
        verify(accessChecks).request(eq(player), eq(java.util.Set.of("B:Acme")), any(), resume.capture());
        verify(accounts, never()).isOwner(any(), any());
        verifyNoInteractions(marketSync, market);

        resume.getValue().run();

        verify(accounts).isOwner(player, sign);
        verify(marketSync).registerShop(sign);
    }

    @Test
    void firmShop_aPlayerWhoIsNotAnOwnerIsRefusedWhenTheCheckResumes() {
        when(sign.getLines()).thenReturn(new String[] {"B:Acme", "1", "B 1", "STONE"});
        when(accounts.isOwner(player, sign)).thenReturn(false);

        command.toggleHologram(player, true);
        var resume = ArgumentCaptor.forClass(Runnable.class);
        verify(accessChecks).request(eq(player), any(), any(), resume.capture());
        resume.getValue().run();

        verify(message).send(player, "shop.sign-no-access");
        verifyNoInteractions(marketSync, market);
    }
}
