package io.paradaux.chestshop.services;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.paradaux.chestshop.model.FoundShop;
import io.paradaux.chestshop.support.ServerTest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FindPresentationTest extends ServerTest {
    @TempDir
    Path root;

    private final EconomyService economy = mock(EconomyService.class);

    @BeforeEach
    void formatMoneyAsTheServerDoes() {
        when(economy.format(any(BigDecimal.class)))
                .thenAnswer(call -> call.getArgument(0, BigDecimal.class).setScale(2, RoundingMode.HALF_EVEN) + "kr");
    }

    @Test
    void importsLegacyPresentationOnceAndHonorsSubsequentNativeChanges() throws Exception {
        Files.createDirectories(root.resolve("ChestShopDatabase"));
        Files.createDirectories(root.resolve("ChestShop"));
        Files.writeString(
                root.resolve("ChestShopDatabase/settings.yml"),
                "shop-preview-scale: 0.85\nshop-preview-default-visibility: false\nshop-icon-left-click-command: 'compass transit <x> <y> <z>'\nshop-template-both:\n  material: ENDER_CHEST\n  display-name: '%owner%'\n  lore: ['Quantity %quantity% Capacity %capacity%']\n");
        var presentation = new FindPresentation(root.resolve("ChestShop").toFile(), economy);
        assertThat(presentation.previewScale()).isEqualTo(0.85f);
        assertThat(presentation.defaultVisible()).isFalse();
        assertThat(presentation.command(shop(), true)).isEqualTo("compass transit -3 64 8");
        assertThat(presentation.icon(shop()).getType()).isEqualTo(org.bukkit.Material.ENDER_CHEST);
        var displays = mock(ShopDisplayService.class);
        var text = PlainTextComponentSerializer.plainText().serialize(presentation.details(shop(), displays));
        assertThat(text).contains("Quantity 16 Capacity 27").contains("<red>Owner");
        Files.writeString(root.resolve("ChestShop/find.yml"), "shop-preview-scale: 0.7\n");
        assertThat(presentation.reload()).isTrue();
        assertThat(presentation.previewScale()).isEqualTo(0.7f);
    }

    @Test
    void navigationRunsAsPlayerAndRefusesCrossWorldDestinations() {
        var presentation = new FindPresentation();
        Player player = mock(Player.class);
        World world = mock(World.class);
        when(player.getWorld()).thenReturn(world);
        when(world.getName()).thenReturn("world");
        presentation.navigate(player, shop(), false);
        verify(player).performCommand("compass -3 64 8");
        when(world.getName()).thenReturn("other");
        presentation.navigate(player, shop(), true);
        verify(player, times(1)).performCommand(anyString());
    }

    @Test
    void invalidIconsAndMultiLineNavigationCannotBeUsedFromAResultPage() throws Exception {
        Path config = root.resolve("find.yml");
        Player player = mock(Player.class);
        World world = mock(World.class);
        when(player.getWorld()).thenReturn(world);
        when(world.getName()).thenReturn("world");
        for (String material : new String[] {"AIR", "WATER", "NOT_A_MATERIAL"}) {
            Files.writeString(
                    config,
                    "shop-template-both:\n  material: " + material
                            + "\nshop-icon-left-click-command: \"one\\ntwo\"\nshop-icon-right-click-command: \"one\\rtwo\"\n");
            var presentation = new FindPresentation(root.toFile(), economy);
            assertThat(presentation.icon(shop())).isNull();
            presentation.navigate(player, shop(), true);
            presentation.navigate(player, shop(), false);
        }
        verify(player, never()).performCommand(anyString());
        Files.writeString(config, "shop-icon-left-click-command: '/find <x>'\nshop-icon-right-click-command: ''\n");
        var presentation = new FindPresentation(root.toFile(), economy);
        presentation.navigate(player, shop(), true);
        presentation.navigate(player, shop(), false);
        verify(player).performCommand("find -3");
    }

    @Test
    void unreadableSettingsKeepThePreviousValuesAndTheFile() throws Exception {
        Files.createDirectories(root.resolve("ChestShop"));
        Path file = root.resolve("ChestShop/find.yml");
        Files.writeString(file, "shop-preview-scale: 2\n");
        var presentation = new FindPresentation(file.getParent().toFile(), economy);
        Files.writeString(file, "shop-preview-scale: [unterminated");
        assertThat(presentation.reload()).isFalse(); // logs the error and reports it instead of throwing
        assertThat(presentation.previewScale()).isEqualTo(2f);
        assertThat(Files.readString(file)).isEqualTo("shop-preview-scale: [unterminated");
        assertThat(new FindPresentation(file.getParent().toFile(), economy).previewScale())
                .isEqualTo(0.5f); // defaults when there is nothing earlier to keep
    }

    @Test
    void invalidScaleFallsBackToSaneDefault() throws Exception {
        Files.createDirectories(root.resolve("ChestShop"));
        Files.writeString(root.resolve("ChestShop/find.yml"), "shop-preview-scale: -1\n");
        assertThat(new FindPresentation(root.resolve("ChestShop").toFile(), economy).previewScale())
                .isEqualTo(0.5f);
    }

    @Test
    void customLoreGetsBuyingPowerWithoutRewritingSettings() throws Exception {
        Files.createDirectories(root.resolve("ChestShop"));
        Path config = root.resolve("ChestShop/find.yml");
        String yaml = "shop-template-both:\n  lore: ['Custom capacity %capacity%']\n";
        Files.writeString(config, yaml);
        var presentation = new FindPresentation(config.getParent().toFile(), economy);
        var displays = mock(ShopDisplayService.class);
        var shop = funded(new BigDecimal("31.99"), new BigDecimal("16.00"), false);
        String lore = String.join(
                "\n",
                presentation.lore(shop, displays).stream()
                        .map(PlainTextComponentSerializer.plainText()::serialize)
                        .toList());
        assertThat(lore)
                .contains("Custom capacity 27", "Account balance: 31.99kr", "Affordable batches: 1 | Items: 16");
        assertThat(PlainTextComponentSerializer.plainText().serialize(presentation.details(shop, displays)))
                .contains(lore);
        assertThat(Files.readString(config)).isEqualTo(yaml);
    }

    @Test
    void pricesUseTheServersCurrencyFormat() throws Exception {
        Files.writeString(
                root.resolve("find.yml"),
                "shop-template-both:\n  lore: ['%buy-price% %buy-price-unit% %sell-price% %sell-price-unit%']\n");
        var presentation = new FindPresentation(root.toFile(), economy);
        var shop = funded(BigDecimal.TEN, new BigDecimal("8"), false);
        BigDecimal buy = shop.buyPrice().setScale(2);
        BigDecimal unitBuy = shop.buyPrice().divide(BigDecimal.valueOf(shop.batchQty()), 2, RoundingMode.HALF_EVEN);
        assertThat(PlainTextComponentSerializer.plainText()
                        .serialize(presentation
                                .lore(shop, mock(ShopDisplayService.class))
                                .getFirst()))
                .isEqualTo(buy + "kr " + unitBuy + "kr 8.00kr 0.50kr");
    }

    @Test
    void explicitBuyingPowerPlaceholdersDoNotGetDuplicateLines() throws Exception {
        Files.createDirectories(root.resolve("ChestShop"));
        Files.writeString(
                root.resolve("ChestShop/find.yml"),
                "shop-template-both:\n  lore: ['Funds %account-balance%; batches %affordable-batches%; items %affordable-items%']\n");
        var presentation = new FindPresentation(root.resolve("ChestShop").toFile(), economy);
        assertThat(presentation.lore(
                        funded(new BigDecimal("32"), new BigDecimal("16"), false), mock(ShopDisplayService.class)))
                .singleElement()
                .satisfies(line -> assertThat(
                                PlainTextComponentSerializer.plainText().serialize(line))
                        .isEqualTo("Funds 32.00kr; batches 2; items 32"));
    }

    @Test
    void distinguishesUnlimitedFundsFreeOffersAndUnknownBalance() {
        var presentation = new FindPresentation();
        var displays = mock(ShopDisplayService.class);
        assertThat(PlainTextComponentSerializer.plainText()
                        .serialize(presentation.details(funded(null, BigDecimal.TEN, true), displays)))
                .contains("Account balance: Unlimited", "Affordable batches: Unlimited");
        assertThat(PlainTextComponentSerializer.plainText()
                        .serialize(presentation.details(funded(BigDecimal.ZERO, BigDecimal.ZERO, false), displays)))
                .contains("Account balance: 0", "Affordable batches: Unlimited");
        assertThat(PlainTextComponentSerializer.plainText()
                        .serialize(presentation.details(funded(null, BigDecimal.ZERO, false), displays)))
                .contains("Account balance: Unknown", "Affordable batches: Unlimited");
        assertThat(PlainTextComponentSerializer.plainText()
                        .serialize(presentation.details(funded(null, BigDecimal.TEN, false), displays)))
                .contains("Account balance: Unknown", "Affordable batches: Unknown");
        assertThat(PlainTextComponentSerializer.plainText()
                        .serialize(presentation.details(funded(BigDecimal.TEN, null, false), displays)))
                .doesNotContain("Account balance", "Affordable batches");
    }

    @Test
    void placeholdersWorkInsideTagArgumentsAndValuesStayEscaped() throws Exception {
        Files.createDirectories(root.resolve("ChestShop"));
        Files.writeString(
                root.resolve("ChestShop/find.yml"),
                "shop-template-both:\n  lore:\n    - \"<hover:show_text:'%owner% in %region-name%'>Hover</hover>\"\n    - 'Region %region-name%'\n    - '%region-name% at %x%'\n");
        var presentation = new FindPresentation(root.resolve("ChestShop").toFile(), economy);
        var displays = mock(ShopDisplayService.class);
        when(displays.format(anyString(), anyString(), anyInt(), anyInt(), anyInt()))
                .thenReturn("<b>Spawn");
        var lore = presentation.lore(shop(), displays);
        var plain = PlainTextComponentSerializer.plainText();
        assertThat(lore.subList(0, 3).stream().map(plain::serialize))
                .containsExactly("Hover", "Region <b>Spawn", "<b>Spawn at -3");
        var hover = lore.getFirst().children().isEmpty()
                ? lore.getFirst().hoverEvent()
                : lore.getFirst().children().getFirst().hoverEvent();
        assertThat(plain.serialize((net.kyori.adventure.text.Component) hover.value()))
                .isEqualTo("<red>Owner in <b>Spawn");
        // One region lookup per shop, however many lines use it.
        verify(displays, times(1)).format(anyString(), anyString(), anyInt(), anyInt(), anyInt());
    }

    @Test
    void regionIsNotLookedUpWhenNoTemplateUsesIt() {
        var displays = mock(ShopDisplayService.class);
        var presentation = new FindPresentation();
        presentation.title(shop(), displays);
        presentation.lore(shop(), displays);
        verifyNoInteractions(displays);
    }

    private static FoundShop funded(BigDecimal balance, BigDecimal sellPrice, boolean unlimited) {
        FoundShop s = shop();
        return new FoundShop(
                s.itemKey(),
                s.itemName(),
                s.material(),
                s.itemCustom(),
                s.itemData(),
                s.ownerName(),
                s.buyPrice(),
                sellPrice,
                s.batchQty(),
                s.stock(),
                s.capacity(),
                s.world(),
                s.x(),
                s.y(),
                s.z(),
                s.distanceSquared(),
                balance,
                unlimited);
    }

    static FoundShop shop() {
        return new FoundShop(
                "STONE",
                "Stone",
                "STONE",
                false,
                null,
                "<red>Owner",
                BigDecimal.valueOf(32),
                BigDecimal.valueOf(16),
                16,
                64,
                27,
                "world",
                -3,
                64,
                8,
                100,
                null,
                false);
    }
}
