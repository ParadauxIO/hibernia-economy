package io.paradaux.business;

import com.google.inject.Guice;
import com.google.inject.Injector;
import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.commands.AccountCommands;
import io.paradaux.business.commands.ChatCommands;
import io.paradaux.business.commands.FirmCommands;
import io.paradaux.business.commands.HelpCommands;
import io.paradaux.business.commands.MiscCommands;
import io.paradaux.business.commands.ReloadCommand;
import io.paradaux.business.commands.RequestCommands;
import io.paradaux.business.commands.RoleCommands;
import io.paradaux.business.commands.SalesCommands;
import io.paradaux.business.commands.StaffCommands;
import io.paradaux.business.commands.TaxCommands;
import io.paradaux.business.commands.resolvers.FirmNameResolver;
import io.paradaux.business.commands.resolvers.FirmPlayerResolver;
import io.paradaux.business.commands.resolvers.OnlineFirmNameResolver;
import io.paradaux.business.commands.resolvers.RolePermissionResolver;
import io.paradaux.business.guice.BusinessModule;
import io.paradaux.business.guice.DatabaseModule;
import io.paradaux.business.integration.BusinessPlaceholderHook;
import io.paradaux.business.internal.model.config.DatabaseConfiguration;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.jobs.ExpireRequestsJob;
import io.paradaux.business.jobs.ReconcileAccountMembersJob;
import io.paradaux.business.listeners.ChestShopSaleListener;
import io.paradaux.business.listeners.FirmBalanceTaxListener;
import io.paradaux.business.listeners.OnlineRosterListener;
import io.paradaux.business.services.FirmSalesNotificationService;
import io.paradaux.hibernia.framework.commander.CommandManager;
import io.paradaux.hibernia.framework.events.ListenerManager;
import io.paradaux.hibernia.framework.guice.HiberniaModule;
import io.paradaux.treasury.api.SalesQueryApi;
import io.paradaux.treasury.api.TreasuryApi;
import org.bukkit.Bukkit;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

// Non-final so the startup test can load it under MockBukkit (which subclasses the
// plugin main to intercept lifecycle) and drive the real injector (business/testing/0002).
// The class is never extended in production; this only unblocks the wiring test.
public class Business extends JavaPlugin {

    private Injector injector;
    private ExpireRequestsJob expireRequestsJob;
    private Runnable unregisterPlaceholders = () -> {};

    @Override
    public void onEnable() {
        getLogger().info("Loading configuration...");

        // 1) Build the HiberniaModule: it scans the config package, binds the
        //    plugin, the ConfigurationLoader, the discovered @ConfigurationComponents
        //    (DatabaseConfiguration), Message (eager), the command/resolver/listener
        //    multibinders, and the PAPI/dialog support.
        HiberniaModule hiberniaModule = HiberniaModule.forPlugin(this)
                .scanConfiguration("io.paradaux.business.internal.model.config")
                .handlers(
                        AccountCommands.class,
                        io.paradaux.business.commands.MenuCommands.class,
                        FirmCommands.class,
                        HelpCommands.class,
                        MiscCommands.class,
                        RequestCommands.class,
                        RoleCommands.class,
                        StaffCommands.class,
                        ReloadCommand.class,
                        TaxCommands.class,
                        SalesCommands.class,
                        ChatCommands.class,
                        io.paradaux.business.commands.DirectDebitCommands.class)
                .dialogs(io.paradaux.business.dialogs.FirmMenu.class)
                .menus(io.paradaux.business.dialogs.FirmDashboard.class)
                .resolvers(
                        FirmPlayerResolver.class,
                        FirmNameResolver.class,
                        OnlineFirmNameResolver.class,
                        RolePermissionResolver.class)
                .listeners(
                        FirmBalanceTaxListener.class,
                        ChestShopSaleListener.class,
                        OnlineRosterListener.class,
                        io.paradaux.business.listeners.DebitReminders.class)
                .build();

        // Pull the typed DatabaseConfiguration out of the (already-loaded)
        // HiberniaModule so DatabaseModule can wire the DataSource pre-injector.
        DatabaseConfiguration dbCfg = hiberniaModule.configuration(DatabaseConfiguration.class);
        if (dbCfg == null) {
            throw new IllegalStateException(
                    "DatabaseConfiguration not found. Check @ConfigurationComponent and package scan.");
        }

        // Fail fast rather than boot against the shared money DB with the shipped
        // placeholder password — same guard Treasury has, so every writer to the
        // shared DB behaves identically (ADT default-db-creds-in-shipped-config).
        String dbPass = dbCfg.getPassword();
        if ("password".equals(dbPass) || "CHANGE_ME".equals(dbPass)) {
            throw new IllegalStateException(
                    "Refusing to start: the database password is still the placeholder default. "
                            + "Set database.password in config.yml.");
        }

        // 1b) Obtain TreasuryApi from Bukkit services (Treasury plugin must be loaded first)
        RegisteredServiceProvider<TreasuryApi> rsp = Bukkit.getServicesManager().getRegistration(TreasuryApi.class);
        if (rsp == null) {
            getLogger().severe("Treasury plugin not found! Business plugin requires Treasury.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        TreasuryApi treasuryApi = rsp.getProvider();

        // 1c) SalesQueryApi — the read path into Treasury's chestshop_sale tracker,
        // registered by the same Treasury plugin (PAR-176). Required for /firm sales.
        RegisteredServiceProvider<SalesQueryApi> salesRsp =
                Bukkit.getServicesManager().getRegistration(SalesQueryApi.class);
        if (salesRsp == null) {
            getLogger().severe("Treasury SalesQueryApi not found! Update Treasury to a version that provides it.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        SalesQueryApi salesQueryApi = salesRsp.getProvider();

        // 2) Create the injector, wiring:
        //    - HiberniaModule (plugin + config components + Message + command/listener wiring)
        //    - BusinessModule (services, Treasury APIs, hand-rolled config singletons)
        //    - DatabaseModule (needs the typed DatabaseConfiguration)
        getLogger().info("Setting up dependency injection...");
        this.injector = Guice.createInjector(
                hiberniaModule, new BusinessModule(this, treasuryApi, salesQueryApi), new DatabaseModule(dbCfg));

        // 3) Register commands (DI-managed)
        injector.getInstance(CommandManager.class).registerAll();
        injector.getInstance(io.paradaux.hibernia.framework.curator.MenuManager.class)
                .registerAll();

        // Register jobs
        expireRequestsJob = injector.getInstance(ExpireRequestsJob.class);
        expireRequestsJob.schedule();
        injector.getInstance(ReconcileAccountMembersJob.class).schedule();
        injector.getInstance(io.paradaux.business.jobs.DirectDebitJob.class).schedule();
        injector.getInstance(io.paradaux.business.listeners.DebitReminders.class)
                .schedule();

        // 4) Register public API
        BusinessApi api = injector.getInstance(BusinessApi.class);
        getServer().getServicesManager().register(BusinessApi.class, api, this, ServicePriority.Normal);
        var firmNames = injector.getInstance(io.paradaux.business.services.FirmSuggestionCache.class);
        getServer()
                .getServicesManager()
                .register(
                        io.paradaux.treasury.api.BusinessAccountLookup.class,
                        new io.paradaux.treasury.api.BusinessAccountLookup() {
                            @Override
                            public java.util.Set<String> activeFirmNames() {
                                return firmNames.activeFirmNames();
                            }

                            @Override
                            public Integer findDefaultAccount(String name) {
                                var firm = api.firms().getFirmByName(name);
                                return firm == null || Boolean.TRUE.equals(firm.getArchived())
                                        ? null
                                        : firm.getDefaultAccountId();
                            }
                        },
                        this,
                        ServicePriority.Normal);
        unregisterPlaceholders = BusinessPlaceholderHook.register(this, api);

        // 5) Register events via the framework ListenerManager (FirmBalanceTaxListener,
        //    ChestShopSaleListener, OnlineRosterListener — declared in HiberniaModule.listeners(...) above).
        injector.getInstance(ListenerManager.class).registerAll();

        // 6) Drive the firm sale-notification digest: flush buffered sales on a
        // timer so bursts are condensed into one message per firm per window.
        // Asynchronous: the flush reads the database (enabled flag, firm, roster,
        // customer name) and must not stall the main thread.
        FirmSalesNotificationService salesNotifications = injector.getInstance(FirmSalesNotificationService.class);
        long flushTicks = injector.getInstance(FirmConfiguration.class).getSalesNotifyFlushSeconds() * 20L;
        getServer().getScheduler().runTaskTimerAsynchronously(this, salesNotifications::flush, flushTicks, flushTicks);

        // 7) Register the employee-only firm chat channel with CarbonChat (PAR-20).
        // CarbonChat is a soft dependency: initialise() soft-disables the feature
        // itself when Carbon is absent; the catch here is a second line of defence
        // so firm chat can never break enable.
        try {
            injector.getInstance(io.paradaux.business.chat.FirmChatService.class)
                    .initialise();
        } catch (Throwable t) {
            getLogger()
                    .info("CarbonChat unavailable — firm chat disabled ("
                            + t.getClass().getSimpleName() + ").");
        }
    }

    @Override
    public void onDisable() {
        unregisterPlaceholders.run();
        unregisterPlaceholders = () -> {};
        getServer().getServicesManager().unregisterAll(this);
        if (injector != null) {
            injector.getInstance(io.paradaux.hibernia.framework.curator.MenuManager.class)
                    .shutdown();
        }

        // Stop any scheduled tasks (ExpireRequestsJob etc.) before tearing down
        // the DI graph so they can't run with a half-closed DataSource.
        getServer().getScheduler().cancelTasks(this);

        try {
            javax.sql.DataSource ds = injector.getInstance(javax.sql.DataSource.class);
            if (ds instanceof com.zaxxer.hikari.HikariDataSource hikari) hikari.close();
        } catch (Exception ignored) {
        }
        injector = null;
    }
}
