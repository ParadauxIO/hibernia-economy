package io.paradaux.chestshop.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.hibernia.framework.i18n.Message;
import java.math.BigDecimal;
import org.bukkit.Material;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PurchasePreviewServiceTest extends ServerTest {
    private TransactionService transactions;
    private AccountService accounts;
    private PurchasePreviewService service;
    private Sign sign;
    private Player player;
    private PendingTransaction trade;
    private ProtectionService protection;
    private io.paradaux.chestshop.model.config.ChestShopConfiguration config;
    private MaterialService materials;
    private Message message;
    /** The trades the stubbed pipeline let through its gate, i.e. that would have gone on to settle. */
    private final java.util.List<PendingTransaction> settled = new java.util.ArrayList<>();

    @BeforeEach
    void setUpPreview() {
        var world = server.addSimpleWorld("preview");
        var block = world.getBlockAt(0, 64, 0);
        block.setType(Material.OAK_SIGN);
        sign = (Sign) block.getState();
        sign.setLine(0, "Seller");
        sign.setLine(1, "2");
        sign.setLine(2, "B 10");
        sign.setLine(3, "DIAMOND");
        sign.update();
        player = server.addPlayer("Buyer");
        player.teleport(sign.getLocation().clone());
        transactions = mock(TransactionService.class);
        message = mock(Message.class);
        accounts = mock(AccountService.class);
        config = TestConfigs.defaults();
        protection = mock(ProtectionService.class);
        materials = new io.paradaux.chestshop.services.impl.MaterialServiceImpl(config);
        when(protection.canAccess(any(), any(), anyBoolean())).thenReturn(true);
        service = new PurchasePreviewService(
                transactions,
                accounts,
                protection,
                new SignService(config),
                config,
                message,
                materials,
                io.paradaux.chestshop.support.ManualTradeScheduler.inline());
        trade = new PendingTransaction(
                null,
                player.getInventory(),
                new ItemStack[] {new ItemStack(Material.DIAMOND, 2)},
                new BigDecimal("10"),
                player,
                mock(Account.class),
                sign,
                Transaction.TransactionType.BUY,
                true);
        when(transactions.prepare(any(), any(), eq(player), eq(Action.RIGHT_CLICK_BLOCK), any(), any()))
                .thenAnswer(call -> trade);
        // The staged validation reports the trade valid unless a test cancelled it, as the real one does.
        when(transactions.validateStaged(any())).thenAnswer(call -> {
            PendingTransaction checked = call.getArgument(0);
            return java.util.concurrent.CompletableFuture.completedFuture(!checked.isCancelled());
        });
        // The pipeline runs the gate on the main thread just before the goods would move.
        when(transactions.submit(any(), any())).thenAnswer(call -> {
            PendingTransaction submitted = call.getArgument(0);
            java.util.function.Predicate<PendingTransaction> gate = call.getArgument(1);
            boolean passed = gate.test(submitted);
            if (passed) settled.add(submitted);
            return java.util.concurrent.CompletableFuture.completedFuture(passed);
        });
    }

    private PurchasePreviewService.Offer offer() {
        var result = service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join();
        assertThat(result).isNotNull();
        return result;
    }

    @Test
    void fixedItemOfferCannotBeResizedButCanStillBeConfirmed() {
        var offer = offer();
        assertThat(offer.adjustable()).isFalse();
        assertThat(service.resize(offer, player, 3).join()).isNull();
        assertThat(settled).isEmpty();
        assertThat(service.confirm(offer, player).join()).isTrue();
    }

    @Test
    void anotherPlayerCannotConsumeTheOffer() {
        var offer = offer();
        assertThat(service.confirm(offer, server.addPlayer("Other")).join()).isFalse();
        assertThat(service.confirm(offer, player).join()).isTrue();
        assertThat(settled).hasSize(1);
    }

    @Test
    void remoteOrDifferentWorldConfirmationIsRejected() {
        var offer = offer();
        player.teleport(sign.getLocation().clone().add(20, 0, 0));
        assertThat(service.confirm(offer, player).join()).isFalse();
        player.teleport(server.addSimpleWorld("other").getSpawnLocation());
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();
        assertThat(settled).isEmpty();
    }

    @Test
    void rejectsInvalidSignAndUnavailableTrade() {
        when(transactions.prepare(any(), any(), any(), any(), any(), any())).thenReturn(null);
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();
        sign.setLine(1, "bad");
        assertThat(service.canUseWorld(sign, player)).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void revokedTerrainAccessAndStaffAccessAreRechecked() {
        TestConfigs.with(config, "checkAccessForShopUse", true);
        var offer = offer();
        when(protection.canAccess(any(), any(), anyBoolean())).thenReturn(false);
        assertThat(service.confirm(offer, player).join()).isFalse();
        when(protection.canAccess(any(), any(), anyBoolean())).thenReturn(true);
        TestConfigs.with(config, "ignoreAccessPerms", true);
        when(accounts.canAccessName(eq(player), any())).thenReturn(true);
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();
        assertThat(settled).isEmpty();
    }

    @Test
    void ignoredMetadataCannotSilentlySubstituteThePreview() {
        TestConfigs.with(config, "excludedItemAttributesRaw", java.util.List.of("display-name"));
        var altered = new ItemStack(Material.DIAMOND, 2);
        altered.editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Different")));
        player.getInventory().addItem(altered);
        assertThat(materials.equals(altered, new ItemStack(Material.DIAMOND, 2)))
                .isTrue();
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();
        assertThat(settled).isEmpty();
    }

    @Test
    void previewDoesNotTradeAndDisplayCopiesCannotChangeTheOffer() {
        var offer = offer();
        offer.stock()[0].setAmount(64);
        assertThat(offer.stock()[0].getAmount()).isEqualTo(2);
        assertThat(settled).isEmpty();
        assertThat(player.getInventory().contains(Material.DIAMOND)).isFalse();
    }

    @Test
    void aReloadCannotTurnAPurchaseIntoASaleAtTheSamePrice() {
        var offer = offer();
        trade = new PendingTransaction(
                null,
                player.getInventory(),
                trade.getStock(),
                trade.getExactPrice(),
                player,
                trade.getOwnerAccount(),
                sign,
                Transaction.TransactionType.SELL,
                true);
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void confirmsExactOfferOnlyOnce() {
        var offer = offer();
        assertThat(service.confirm(offer, player).join()).isTrue();
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).hasSize(1);
        assertThat(settled.get(0).getStock()).containsExactly(new ItemStack(Material.DIAMOND, 2));
        assertThat(settled.get(0).getExactPrice()).isEqualByComparingTo("10");
    }

    @Test
    void rejectsAChangedPriceOnTheSign() {
        var offer = offer();
        sign.setLine(2, "B 100");
        sign.update();
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void rejectsPartialFillChangesAfterPreview() {
        var offer = offer();
        trade.setStock(new ItemStack(Material.DIAMOND, 1));
        trade.setExactPrice(new BigDecimal("5"));
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void rejectsDifferentMetadataEvenAtSamePriceAndQuantity() {
        var offer = offer();
        var altered = new ItemStack(Material.DIAMOND, 2);
        altered.editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Different item")));
        trade.setStock(altered);
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void rejectsRemovedShopAndRemoteConfirmation() {
        var offer = offer();
        sign.getBlock().setType(Material.AIR);
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void rechecksAccessBeforeConfirming() {
        var offer = offer();
        when(accounts.isOwnerName(eq(player), any())).thenReturn(true);
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void aTradeStillInFlightWhenConfirmReturnsCountsAsAccepted() {
        var offer = offer();
        doReturn(new java.util.concurrent.CompletableFuture<Boolean>())
                .when(transactions)
                .submit(any(), any());

        assertThat(service.confirm(offer, player).join()).isTrue();
    }

    @Test
    void theGateRefusesAnInventoryWhoseSimilarItemsDifferInIgnoredMetadata() {
        TestConfigs.with(config, "excludedItemAttributesRaw", java.util.List.of("display-name"));
        var offer = offer();
        var altered = new ItemStack(Material.DIAMOND, 2);
        altered.editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Different")));
        player.getInventory().addItem(altered);

        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    @Test
    void rejectsInvalidatedTradeWithoutSettlement() {
        var offer = offer();
        // The pipeline validated the rebuilt trade and rejected it (and told the player why).
        doReturn(java.util.concurrent.CompletableFuture.completedFuture(false))
                .when(transactions)
                .submit(any(), any());
        assertThat(service.confirm(offer, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    // ── the offer, as shown ─────────────────────────────────────────────────────────────────────

    @Test
    void anOfferDescribesTheTradeItWasBuiltFrom() {
        var offer = offer();

        assertThat(offer.buying()).isTrue();
        assertThat(offer.price()).isEqualByComparingTo("10");
        assertThat(offer.bundleQuantity()).isEqualTo(2);
        assertThat(offer.stock()).containsExactly(new ItemStack(Material.DIAMOND, 2));
    }

    @Test
    void aSellingOfferIsMarkedAsNotBuying() {
        trade = new PendingTransaction(
                null,
                player.getInventory(),
                trade.getStock(),
                trade.getExactPrice(),
                player,
                trade.getOwnerAccount(),
                sign,
                Transaction.TransactionType.SELL,
                true);

        assertThat(offer().buying()).isFalse();
    }

    @Test
    void aRejectedValidationShowsNoOfferAndNeverReachesTheMetadataCheck() {
        doReturn(java.util.concurrent.CompletableFuture.completedFuture(false))
                .when(transactions)
                .validateStaged(any());

        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();

        verify(message, never()).send(any(Player.class), eq("shop.purchase.metadata-conflict"));
    }

    @Test
    void theOfferWaitsForTheLedgerCheckBeforeItExists() {
        var pending = new java.util.concurrent.CompletableFuture<Boolean>();
        doReturn(pending).when(transactions).validateStaged(any());

        var offer = service.preview(sign, player, Action.RIGHT_CLICK_BLOCK);

        assertThat(offer).isNotDone();
        pending.complete(true);
        assertThat(offer.join()).isNotNull();
    }

    @Test
    void anInventoryThatCouldBeConfusedWithTheOfferedItemIsRefusedAndExplained() {
        TestConfigs.with(config, "excludedItemAttributesRaw", java.util.List.of("display-name"));
        var altered = new ItemStack(Material.DIAMOND, 2);
        altered.editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Different")));
        player.getInventory().addItem(altered);

        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();

        verify(message).send(player, "shop.purchase.metadata-conflict");
    }

    @Test
    void theShopsOwnChestIsCheckedForConfusableItemsUnlessTheShopIsUnlimited() {
        TestConfigs.with(config, "excludedItemAttributesRaw", java.util.List.of("display-name"));
        var chest = server.createInventory(null, 27);
        var altered = new ItemStack(Material.DIAMOND, 2);
        altered.editMeta(meta -> meta.displayName(net.kyori.adventure.text.Component.text("Different")));
        chest.addItem(altered);
        trade = new PendingTransaction(
                chest,
                player.getInventory(),
                trade.getStock(),
                trade.getExactPrice(),
                player,
                trade.getOwnerAccount(),
                sign,
                Transaction.TransactionType.BUY,
                false);
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();

        trade = new PendingTransaction(
                chest,
                player.getInventory(),
                trade.getStock(),
                trade.getExactPrice(),
                player,
                trade.getOwnerAccount(),
                sign,
                Transaction.TransactionType.BUY,
                true);
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNotNull();
    }

    // ── who may look at and confirm an offer ────────────────────────────────────────────────────

    @Test
    void aPlayerExactlyEightBlocksAwayMayUseTheShopButNotFurther() {
        player.teleport(sign.getLocation().clone().add(8, 0, 0));
        assertThat(service.canUseWorld(sign, player)).isTrue();

        player.teleport(sign.getLocation().clone().add(8.1, 0, 0));
        assertThat(service.canUseWorld(sign, player)).isFalse();
    }

    @Test
    void anOfflinePlayerCannotUseAShop() {
        ((org.mockbukkit.mockbukkit.entity.PlayerMock) player).disconnect();

        assertThat(service.canUseWorld(sign, player)).isFalse();
    }

    @Test
    void theOwnerMayNotTradeWithTheirOwnShopButAnAdminShopHasNoOwnerToExclude() {
        when(accounts.isOwnerName(eq(player), any())).thenReturn(true);
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();

        sign.setLine(0, config.getAdminShopName());
        sign.update();
        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNotNull();
    }

    @Test
    void terrainProtectionIsOnlyConsultedWhenTheConfigAsksForIt() {
        assertThat(service.canUseWorld(sign, player)).isTrue();
        verify(protection, never()).canAccess(any(), any(), anyBoolean());

        TestConfigs.with(config, "checkAccessForShopUse", true);
        assertThat(service.canUseWorld(sign, player)).isTrue();
        verify(protection).canAccess(sign.getBlock(), player, true);
    }

    @Test
    void aFailedConfirmationConsumesTheOfferAndTellsThePlayerWhy() {
        var offer = offer();
        sign.setLine(2, "B 100");
        sign.update();

        assertThat(service.confirm(offer, player).join()).isFalse();
        verify(message).send(player, "shop.purchase.changed");

        sign.setLine(2, "B 10");
        sign.update();
        assertThat(service.confirm(offer, player).join()).isFalse(); // single use, even though it matches again
        assertThat(settled).isEmpty();
    }

    @Test
    void anotherPlayersConfirmationDoesNotUseUpTheOffer() {
        var offer = offer();

        assertThat(service.confirm(offer, server.addPlayer("Other")).join()).isFalse();

        assertThat(service.confirm(offer, player).join()).isTrue();
    }

    @Test
    void aConfirmationWhoseTradeCannotBeRebuiltSubmitsNothing() {
        var offer = offer();
        when(transactions.prepare(any(), any(), eq(player), eq(Action.RIGHT_CLICK_BLOCK), any(), any()))
                .thenReturn(null);

        assertThat(service.confirm(offer, player).join()).isFalse();

        verify(transactions, never()).submit(any(), any());
        verify(message, never()).send(any(Player.class), eq("shop.purchase.changed"));
    }

    @Test
    void everyFieldOfTheSignMustStillMatchOrTheConfirmationIsRefused() {
        for (int line : new int[] {0, 2, 3}) {
            String before = sign.getLine(line);
            var offer = offer();
            sign.setLine(line, line == 0 ? "Someone" : line == 2 ? "B 11" : "EMERALD");
            sign.update();

            assertThat(service.confirm(offer, player).join())
                    .as("line %d changed", line)
                    .isFalse();

            sign.setLine(line, before);
            sign.update();
        }
        var quantity = offer();
        sign.setLine(1, "3");
        sign.update();
        assertThat(service.confirm(quantity, player).join()).isFalse();
        assertThat(settled).isEmpty();
    }

    // ── the access check runs off the main thread ───────────────────────────────────────────────

    private PurchasePreviewService staged(io.paradaux.chestshop.support.ManualTradeScheduler scheduler) {
        return new PurchasePreviewService(
                transactions, accounts, protection, new SignService(config), config, message, materials, scheduler);
    }

    @Test
    void thePreviewReadsNoLedgerUntilAWorkerRunsAndAnswersOnMain() {
        var scheduler = io.paradaux.chestshop.support.ManualTradeScheduler.manual();
        var pending = staged(scheduler).preview(sign, player, Action.RIGHT_CLICK_BLOCK);

        verifyNoInteractions(accounts);
        assertThat(pending).isNotDone();
        scheduler.runAsync();
        assertThat(pending).isNotDone();
        scheduler.runMain();
        assertThat(pending.join()).isNotNull();
        verify(accounts).isOwnerName(player, "Seller");
    }

    @Test
    void aShopChangedWhileTheLedgerWasReadIsNotPreviewed() {
        var scheduler = io.paradaux.chestshop.support.ManualTradeScheduler.manual();
        var pending = staged(scheduler).preview(sign, player, Action.RIGHT_CLICK_BLOCK);
        scheduler.runAsync();
        sign.setLine(2, "B 99");
        sign.update();
        scheduler.runMain();

        assertThat(pending.join()).isNull();
        verify(transactions, never()).prepare(any(), any(), any(), any(), any(), any());
    }

    @Test
    void accessRevokedWhileAConfirmationWaitsRefusesItAndSaysTheOfferChanged() {
        var offer = offer();
        var scheduler = io.paradaux.chestshop.support.ManualTradeScheduler.manual();
        var confirmation = staged(scheduler).confirm(offer, player);
        when(accounts.isOwnerName(eq(player), any())).thenReturn(true);
        scheduler.runAll();

        assertThat(confirmation.join()).isFalse();
        verify(message).send(player, "shop.purchase.changed");
        assertThat(settled).isEmpty();
    }

    @Test
    void aLedgerFailureWhileCheckingAccessTellsThePlayerAndYieldsNothing() {
        when(accounts.isOwnerName(any(), any())).thenThrow(new IllegalStateException("db down"));

        assertThat(service.preview(sign, player, Action.RIGHT_CLICK_BLOCK).join())
                .isNull();
        verify(message).send(player, "chestshop.TRADE_FAILED");
    }

    @Test
    void aClosedOrDisabledSchedulerFailsTheCheckInsteadOfHangingIt() {
        var closed = io.paradaux.chestshop.support.ManualTradeScheduler.manual();
        closed.close();
        assertThat(staged(closed)
                        .preview(sign, player, Action.RIGHT_CLICK_BLOCK)
                        .join())
                .isNull();

        var disabled = io.paradaux.chestshop.support.ManualTradeScheduler.manual();
        var pending = staged(disabled).preview(sign, player, Action.RIGHT_CLICK_BLOCK);
        disabled.disableMain();
        disabled.runAsync();
        assertThat(pending.join()).isNull();
        verify(message, org.mockito.Mockito.times(2)).send(player, "chestshop.TRADE_FAILED");
    }

    // ── resizing an offer ───────────────────────────────────────────────────────────────────────

    private PurchasePreviewService.Offer adjustableOffer() {
        var chosen = new ItemStack(Material.DIAMOND, 1);
        when(transactions.prepare(any(), any(), eq(player), eq(Action.RIGHT_CLICK_BLOCK), any(ItemStack.class), any()))
                .thenAnswer(call -> trade);
        var offer =
                service.preview(sign, player, Action.RIGHT_CLICK_BLOCK, chosen).join();
        assertThat(offer).isNotNull();
        assertThat(offer.adjustable()).isTrue();
        return offer;
    }

    @Test
    void anAmountOutsideTheAllowedRangeIsRefusedWithoutUsingUpTheOffer() {
        TestConfigs.with(config, "maxShopAmount", 64);
        var offer = adjustableOffer();

        for (int bad : new int[] {0, -1, 65}) {
            assertThat(service.resize(offer, player, bad).join()).isNull();
        }
        verify(message, org.mockito.Mockito.times(3)).send(player, "shop.quantity.invalid", "max", 64);

        assertThat(service.resize(offer, player, 64).join())
                .as("the limit itself is allowed")
                .isNotNull();
    }

    @Test
    void theSmallestAmountIsAllowedAndAResizedOfferCannotBeResizedAgainFromTheOldOne() {
        var offer = adjustableOffer();

        assertThat(service.resize(offer, player, 1).join()).isNotNull();
        assertThat(service.resize(offer, player, 2).join()).isNull();
    }

    @Test
    void aSignThatChangedSinceTheOfferRefusesTheResizeAndTellsThePlayer() {
        for (int line : new int[] {0, 2, 3}) {
            String before = sign.getLine(line);
            var offer = adjustableOffer();
            sign.setLine(line, line == 0 ? "Someone" : line == 2 ? "B 11" : "EMERALD");
            sign.update();

            assertThat(service.resize(offer, player, 2).join())
                    .as("line %d changed", line)
                    .isNull();

            sign.setLine(line, before);
            sign.update();
        }
        var quantity = adjustableOffer();
        sign.setLine(1, "3");
        sign.update();
        assertThat(service.resize(quantity, player, 2).join()).isNull();
        verify(message, org.mockito.Mockito.times(4)).send(player, "shop.purchase.changed");
    }
}
