package io.paradaux.chestshop;

import io.paradaux.chestshop.commands.GiveCommand;
import io.paradaux.chestshop.commands.ItemInfoCommand;
import io.paradaux.chestshop.commands.ShopInfoCommand;
import io.paradaux.chestshop.commands.ToggleCommand;
import io.paradaux.chestshop.commands.VersionCommand;
import io.paradaux.chestshop.dialogs.PurchasePreviewMenu;
import io.paradaux.chestshop.dialogs.ShopVariantsMenu;
import io.paradaux.chestshop.integration.IntegrationRegistrar;
import io.paradaux.chestshop.integration.WorldGuardIntegration;
import io.paradaux.chestshop.listeners.BlockPlaceListener;
import io.paradaux.chestshop.listeners.ChestBreakListener;
import io.paradaux.chestshop.listeners.GarbageTextListener;
import io.paradaux.chestshop.listeners.ItemMoveListener;
import io.paradaux.chestshop.listeners.MarketListener;
import io.paradaux.chestshop.listeners.PlayerConnectListener;
import io.paradaux.chestshop.listeners.PlayerInteractListener;
import io.paradaux.chestshop.listeners.PlayerInventoryListener;
import io.paradaux.chestshop.listeners.PlayerTeleportListener;
import io.paradaux.chestshop.listeners.RestrictedSignListener;
import io.paradaux.chestshop.listeners.SignBreakListener;
import io.paradaux.chestshop.listeners.SignCreateListener;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.hibernia.framework.curator.MenuManager;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.event.Event;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Main file of the plugin
 *
 * @author Acrobot
 */
@Slf4j
public class ChestShop extends JavaPlugin {
    private static ChestShop plugin;
    private static Server server;
    private static PluginDescriptionFile description;
    /** How long disable waits for in-flight trades to finish their stages. */
    private static final long TRADE_DRAIN_MILLIS = 10_000;

    private static final ExecutorService executorService = Executors.newCachedThreadPool();

    // Instance references the plugin main class resolves at enable for its own
    // orchestration (DB migration, account-cache load). Not a service locator — every
    // other class injects its collaborators (PAR-282, PAR-300).
    private ItemCodeService itemCodes;
    private io.paradaux.chestshop.services.AccountService accounts;

    private static File dataFolder;

    private com.google.inject.Injector injector;
    private io.paradaux.hibernia.framework.configurator.ConfigurationLoader configurationLoader;
    // The framework Configurator repopulates this same component instance in place on
    // reload() (identity preserved), so injected references stay valid and this field can
    // be captured once for the plugin's own metrics/logging reads (PAR-282).
    private ChestShopConfiguration config;

    public ChestShop() {
        dataFolder = getDataFolder();
        description = getDescription();
        server = getServer();
        plugin = this;
    }

    @Override
    public void onLoad() {
        // WorldGuard's custom allow-shop flag must be registered before WorldGuard enables
        // (onLoad) — this runs pre-Guice, so it's the one integration concern outside the
        // IntegrationRegistrar. Everything else hooks at enable via Integration#hook.
        if (getServer().getPluginManager().getPlugin("WorldGuard") != null) {
            WorldGuardIntegration.registerFlag();
        }
    }

    @Override
    public void onEnable() {

        int migratedAliases = io.paradaux.chestshop.services.LegacyConfigurationMigration.mergeAliases(getDataFolder());
        if (migratedAliases > 0) getLogger().info("Migrated " + migratedAliases + " missing Utilities item aliases.");

        // HiberniaFramework DI: loads ChestShopConfiguration from config.yml (and
        // additively reconciles new default keys on upgrade). The framework also
        // owns command registration now (PAR-264): the seven ChestShop commands
        // are CommandHandlers registered through Brigadier via CommandManager.
        // The framework Message bean is bound (no withoutMessages()) so both the
        // commander's error feedback and ChestShop's own command/listener output
        // render from messages.properties via the injected framework Message bean.
        io.paradaux.hibernia.framework.guice.HiberniaModule hibernia =
                io.paradaux.hibernia.framework.guice.HiberniaModule.forPlugin(this)
                        .scanConfiguration("io.paradaux.chestshop.model.config")
                        .handlers(
                                io.paradaux.chestshop.commands.ChestShopCommand.class,
                                io.paradaux.chestshop.commands.BypassCommand.class,
                                ItemInfoCommand.class,
                                ShopInfoCommand.class,
                                VersionCommand.class,
                                io.paradaux.chestshop.commands.MetricsCommand.class,
                                GiveCommand.class,
                                ToggleCommand.class,
                                io.paradaux.chestshop.commands.FindCommand.class,
                                io.paradaux.chestshop.commands.LegacyFindCommand.class,
                                io.paradaux.chestshop.commands.ShopToggleCommand.class,
                                io.paradaux.chestshop.commands.ResyncCommand.class,
                                io.paradaux.chestshop.commands.ImportShopsCommand.class)
                        .resolvers(io.paradaux.chestshop.commands.resolvers.FindItemResolver.class)
                        // Usher dialog handlers — the /find search flow (first Usher use).
                        .dialogs(
                                io.paradaux.chestshop.dialogs.FindDialog.class,
                                io.paradaux.chestshop.dialogs.PurchaseQuantityDialog.class)
                        .menus(
                                io.paradaux.chestshop.dialogs.FindResultsMenu.class,
                                PurchasePreviewMenu.class,
                                ShopVariantsMenu.class)
                        // Bukkit entrypoints — Guice-constructed so each injects the
                        // services it needs (listener → service → persistence), and
                        // registered in one call via ListenerManager#registerAll (PAR-282).
                        .listeners(
                                IntegrationRegistrar.class,
                                io.paradaux.chestshop.integration.LegacyCompatibility.class,
                                io.paradaux.chestshop.listeners.ShopAccessListener.class,
                                SignBreakListener.class,
                                io.paradaux.chestshop.listeners.PhysicsBreakListener.class,
                                io.paradaux.chestshop.listeners.PaperBlockDestroyListener.class,
                                ChestBreakListener.class,
                                SignCreateListener.class,
                                BlockPlaceListener.class,
                                io.paradaux.chestshop.listeners.SignBacksideProtectorListener.class,
                                MarketListener.class,
                                PlayerConnectListener.class,
                                PlayerInteractListener.class,
                                PlayerInventoryListener.class,
                                PlayerTeleportListener.class,
                                GarbageTextListener.class,
                                RestrictedSignListener.class,
                                ItemMoveListener.class,
                                io.paradaux.chestshop.listeners.PreviewListener.class)
                        .build();
        this.injector = com.google.inject.Guice.createInjector(
                hibernia,
                new io.paradaux.chestshop.guice.ChestShopModule(getDataFolder()),
                new io.paradaux.chestshop.guice.DatabaseModule(loadFile("users.db"), loadFile("items.db")));
        this.configurationLoader =
                injector.getInstance(io.paradaux.hibernia.framework.configurator.ConfigurationLoader.class);
        itemCodes = injector.getInstance(io.paradaux.chestshop.services.ItemCodeService.class);
        accounts = injector.getInstance(io.paradaux.chestshop.services.AccountService.class);

        injector.getInstance(io.paradaux.hibernia.framework.commander.CommandManager.class)
                .registerAll();

        io.paradaux.chestshop.integration.LegacyCompatibility.install(injector);
        injector.getInstance(MenuManager.class).registerAll();

        loadConfig(true);

        boolean dataVersionChanged = itemCodes.migrateIfNeeded();
        if (dataVersionChanged) {
            // Keep registry item keys as stored until the item audit has read them: the listeners
            // registered below would otherwise rewrite them as chunks load.
            injector.getInstance(MarketService.class).holdShopWrites(true);
        }

        if (!injector.getInstance(IntegrationRegistrar.class).hookAll()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // Register every Bukkit listener bound via HiberniaModule.listeners(...) above.
        injector.getInstance(io.paradaux.hibernia.framework.events.ListenerManager.class)
                .registerAll();
        injector.getInstance(io.paradaux.chestshop.services.HopperStockRefreshService.class)
                .start();
        injector.getInstance(MarketService.class).init();
        injector.getInstance(io.paradaux.chestshop.commands.resolvers.FindItemResolver.class)
                .start();
        // The first CraftSign text conversion can take an entire tick on a cold server.
        // Initialise it on an unplaced block state before discovery touches a live chunk.
        try {
            if (org.bukkit.Material.OAK_SIGN.createBlockData().createBlockState()
                    instanceof org.bukkit.block.Sign sign) {
                sign.getLines();
            }
        } catch (UnsupportedOperationException ignored) {
            // Some test servers do not support unplaced block states.
        }
        // Chunks already loaded at enable never fire a ChunkLoadEvent for us — give them their previews.
        injector.getInstance(io.paradaux.chestshop.services.PreviewService.class)
                .loadAll();
        // Discovery rewrites registry item keys, so after a data-version change the audit reads the
        // registry first and discovery starts once that snapshot is in memory.
        Runnable discoverLoadedChunks =
                () -> injector.getInstance(io.paradaux.chestshop.services.MarketResyncService.class)
                        .discoverLoadedChunks();
        if (dataVersionChanged) {
            injector.getInstance(io.paradaux.chestshop.services.ShopItemAuditService.class)
                    .queue(() -> {
                        injector.getInstance(MarketService.class).holdShopWrites(false);
                        discoverLoadedChunks.run();
                    });
        } else {
            discoverLoadedChunks.run();
        }

        // Optional: keep the shop registry clean when WorldEdit/FAWE bulk-removes
        // shops (WE bypasses Bukkit block events). Only touched when WE is present,
        // so its classes are never loaded otherwise.
        if (getServer().getPluginManager().isPluginEnabled("WorldEdit")
                || getServer().getPluginManager().isPluginEnabled("FastAsyncWorldEdit")) {
            try {
                new io.paradaux.chestshop.listeners.WorldEditShopCleanupListener(
                                this,
                                injector.getInstance(io.paradaux.chestshop.services.MarketService.class),
                                injector.getInstance(io.paradaux.chestshop.services.MarketSyncService.class),
                                injector.getInstance(io.paradaux.chestshop.services.HopperStockRefreshService.class))
                        .register();
            } catch (Throwable t) {
                log.warn("WorldEdit shop-cleanup adapter unavailable", t);
            }
        }
    }

    /** Reload the configuration; returns the names of the reload steps that failed. */
    public List<String> loadConfig() {
        return loadConfig(false);
    }

    private List<String> loadConfig(boolean startup) {
        // Re-read config.yml through the framework. reload() repopulates the same
        // ChestShopConfiguration component instance in place, so the reference cached
        // here (and every injected reference elsewhere) reflects the new values.
        configurationLoader.reload();
        config = configurationLoader.getComponent(ChestShopConfiguration.class);

        // Each step is independent: one that fails must not skip the rest of the reload.
        Map<String, Runnable> steps = new LinkedHashMap<>();
        steps.put("legacy compatibility", () -> io.paradaux.chestshop.integration.LegacyCompatibility.refresh(config));
        steps.put(
                "finder settings",
                () -> ReloadSteps.require(
                        injector.getInstance(io.paradaux.chestshop.services.FindPresentation.class)
                                .reload(),
                        "finder settings"));
        steps.put(
                "finder aliases",
                () -> ReloadSteps.require(
                        injector.getInstance(io.paradaux.chestshop.services.FindAliases.class)
                                .reload(),
                        "finder aliases"));
        steps.put(
                "previews",
                () -> injector.getInstance(io.paradaux.chestshop.services.PreviewService.class)
                        .resize());
        steps.put(ReloadSteps.ACCOUNTS, accounts::load);
        steps.put(
                "reload event",
                () -> io.paradaux.chestshop.integration.LegacyCompatibility.fire(
                        new com.Acrobot.ChestShop.Events.ChestShopReloadEvent()));
        return ReloadSteps.run(steps, startup);
    }

    public static File loadFile(String string) {
        File file = new File(dataFolder, string);

        return loadFile(file);
    }

    private static File loadFile(File file) {
        if (!file.exists()) {
            try {
                if (file.getParent() != null) {
                    file.getParentFile().mkdirs();
                }

                file.createNewFile();
            } catch (IOException e) {
                log.error("Unable to load file " + file.getName(), e);
            }
        }

        return file;
    }

    public void onDisable() {
        // First: trades still between their stages hold goods that moved but money that may not have.
        // Finish them (their main-thread stages run here, as the scheduler no longer can) before the
        // services they react through are closed below.
        if (injector != null) {
            injector.getInstance(io.paradaux.chestshop.services.TransactionService.class)
                    .shutdown(TRADE_DRAIN_MILLIS);
        }
        io.paradaux.chestshop.integration.LegacyCompatibility.clear();
        executorService.shutdown();
        try {
            executorService.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }

        if (injector != null) {
            injector.getInstance(io.paradaux.chestshop.services.HopperStockRefreshService.class)
                    .stop();
            injector.getInstance(MarketService.class).close();
            injector.getInstance(MenuManager.class).shutdown();
            // The preview displays are live entities; untracked, they'd float on until chunk unload.
            injector.getInstance(io.paradaux.chestshop.services.PreviewService.class)
                    .destroyAll();
            injector.getInstance(io.paradaux.chestshop.guice.ChestShopDatabases.class)
                    .close();
        }
    }

    // The static ChestShop.<service>() locator is gone (PAR-282): every class takes its
    // collaborators through constructor DI. The plugin main class keeps private references
    // only for the few services it drives itself at enable time (migration, account load).

    public static File getFolder() {
        return dataFolder;
    }

    public static void logDebug(String message) {
        if (plugin.config != null && plugin.config.isDebug()) {
            log.info("[DEBUG] " + message);
        }
    }

    public static Server getBukkitServer() {
        return server;
    }

    public static String getVersion() {
        return description.getVersion();
    }

    public static String getPluginName() {
        return description.getName();
    }

    public static List<String> getDependencies() {
        return description.getSoftDepend();
    }

    public static ChestShop getPlugin() {
        return plugin;
    }

    public static <E extends Event> E callEvent(E event) {
        Bukkit.getPluginManager().callEvent(event);
        return event;
    }

    public static void runInAsyncThread(Runnable runnable) {
        // execute, not submit: submit parks a task's exception in a Future nobody reads, so a
        // failed async write (e.g. storeUsername) vanished silently. execute lets it reach the
        // worker's uncaught-exception handler and the server log.
        executorService.execute(runnable);
    }
}
