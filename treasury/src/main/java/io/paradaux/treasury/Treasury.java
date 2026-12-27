package io.paradaux.treasury;

import com.google.inject.*;
import com.google.inject.Module;
import com.zaxxer.hikari.HikariDataSource;
import io.paradaux.common.DataSourceProvider;
import io.paradaux.common.flags.FeatureFlagRuntime;
import io.paradaux.hibernia.framework.commander.CommandManager;
import io.paradaux.hibernia.framework.events.ListenerManager;
import io.paradaux.hibernia.framework.guice.HiberniaModule;
import io.paradaux.treasury.adapters.VaultEconomyRegistrar;
import io.paradaux.treasury.api.BalanceDisplayApi;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.SalesQueryApi;
import io.paradaux.treasury.api.ShopQueryApi;
import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.commands.*;
import io.paradaux.treasury.commands.resolvers.PayTargetResolver;
import io.paradaux.treasury.commands.resolvers.PlayerNameResolver;
import io.paradaux.treasury.dialogs.WrappedDialog;
import io.paradaux.treasury.events.FirstPlayerJoinEvent;
import io.paradaux.treasury.events.OnlinePlayerRosterListener;
import io.paradaux.treasury.events.PlayerLoginListener;
import io.paradaux.treasury.events.WrappedReminderListener;
import io.paradaux.treasury.guice.*;
import io.paradaux.treasury.integration.TreasuryPlaceholderHook;
import io.paradaux.treasury.internal.api.MarketApiImpl;
import io.paradaux.treasury.internal.api.SalesQueryApiImpl;
import io.paradaux.treasury.internal.api.ShopQueryApiImpl;
import io.paradaux.treasury.internal.api.TaxApiImpl;
import io.paradaux.treasury.internal.api.TreasuryApiImpl;
import io.paradaux.treasury.internal.model.config.CoreConfigValidation;
import io.paradaux.treasury.internal.model.config.DatabaseConfiguration;
import io.paradaux.treasury.internal.model.config.ExternalAnnouncementConfiguration;
import io.paradaux.treasury.internal.model.config.GovernmentConfiguration;
import io.paradaux.treasury.internal.model.config.LoggingConfiguration;
import io.paradaux.treasury.internal.model.config.SalaryConfiguration;
import io.paradaux.treasury.internal.model.config.TaxCycleConfiguration;
import io.paradaux.treasury.internal.utils.LoggingConfigurer;
import io.paradaux.treasury.services.AccountResolutionAuditService;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.ConfigPublishService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.SalaryService;
import io.paradaux.treasury.services.TaxCycleRegistry;
import io.paradaux.treasury.services.TaxWebhookService;
import io.paradaux.treasury.services.cache.AccountRedirectCache;
import io.paradaux.treasury.services.cache.BalanceDisplayCache;
import io.paradaux.treasury.services.impl.ExternalAnnouncementService;
import io.paradaux.treasury.tasks.AccountRedirectRefreshTask;
import io.paradaux.treasury.tasks.AccountResolutionAuditTask;
import io.paradaux.treasury.tasks.ExternalAnnouncementTask;
import io.paradaux.treasury.tasks.SalaryTask;
import io.paradaux.treasury.tasks.TaxCycleTask;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

@Slf4j
// Non-final so the startup test can load it under MockBukkit (which subclasses the
// plugin main to intercept lifecycle) and drive the real injector (treasury/testing/0001).
// The class is never extended in production; this only unblocks the wiring test.
public class Treasury extends JavaPlugin {

    @Getter
    private Injector injector;

    private DataSource dataSource;
    private FeatureFlagRuntime featureFlags;
    private BalanceDisplayCache displayBalances;
    private BukkitTask displayBalanceTask;
    private Runnable unregisterPlaceholders = () -> {};

    @Override
    public void onEnable() {
        try {
            enableEconomy();
        } catch (RuntimeException | LinkageError failure) {
            getLogger()
                    .log(
                            java.util.logging.Level.SEVERE,
                            "Economy startup failed; stopping the server. Resolve the release/schema failure before restarting.",
                            failure);
            try {
                getServer().getPluginManager().disablePlugin(this);
            } finally {
                getServer().shutdown();
            }
            throw failure;
        }
    }

    private void enableEconomy() {
        io.paradaux.treasury.startup.ReleaseCohort.verify(getDescription().getVersion(), name -> {
            var member = getServer().getPluginManager().getPlugin(name);
            return member == null ? null : member.getDescription().getVersion();
        });
        // The same range and format checks /treasury reload applies. A bad value is logged by key
        // and the server starts as it always has; reload refuses it outright.
        for (String problem : CoreConfigValidation.problems(getConfig())) {
            getLogger().severe("Invalid config.yml: " + problem);
        }
        // 1) Build the framework module. HiberniaModule scans the config package and
        //    binds the plugin, ConfigurationLoader, every @ConfigurationComponent,
        //    Message, the command/resolver/listener multibinders, PapiSupport and the
        //    dialog renderer. We fetch the configs needed for early bootstrap (log
        //    level, DataSource) off the module before the injector exists.
        HiberniaModule hiberniaModule = HiberniaModule.forPlugin(this)
                .scanConfiguration("io.paradaux.treasury.internal.model.config")
                .handlers(
                        TreasuryCommand.class,
                        PayCommand.class,
                        PayAccountCommand.class,
                        BalanceCommand.class,
                        BaltopCommand.class,
                        EconomyCommand.class,
                        SalesCommand.class,
                        TransactionsCommand.class,
                        EcoCommand.class,
                        GovCommand.class,
                        FineCommand.class,
                        TaxCommand.class,
                        WrappedCommand.class)
                .resolvers(PayTargetResolver.class, PlayerNameResolver.class)
                .dialogs(WrappedDialog.class)
                .listeners(
                        FirstPlayerJoinEvent.class,
                        PlayerLoginListener.class,
                        OnlinePlayerRosterListener.class,
                        WrappedReminderListener.class)
                .build();

        // Apply the configured log level before anything else spams the console.
        LoggingConfiguration logCfg = hiberniaModule.configuration(LoggingConfiguration.class);
        if (logCfg != null) {
            LoggingConfigurer.apply(logCfg.getLevel());
        }

        log.info("Loading Treasury…");

        DatabaseConfiguration dbCfg = hiberniaModule.configuration(DatabaseConfiguration.class);
        if (dbCfg == null) {
            throw new IllegalStateException(
                    "DatabaseConfiguration not found. Check @ConfigurationComponent and package scan.");
        }

        // Fail fast instead of silently booting against the shared money DB with the
        // documented default password — the guard treasury-api-plugin already has,
        // back-ported here so all writers to the shared DB behave the same (ADT-187).
        String dbPass = dbCfg.getPassword();
        if ("password".equals(dbPass) || "CHANGE_ME".equals(dbPass)) {
            throw new IllegalStateException(
                    "Refusing to start: the database password is still the placeholder default. "
                            + "Set database.password in config.yml.");
        }

        // Migrate before creating the application pool, injector, accounts or public services.
        var migration = io.paradaux.treasury.startup.SchemaMigrator.configure(dbCfg)
                .load()
                .migrate();
        getLogger().info("Economy schema ready: " + migration.migrationsExecuted + " migration(s) applied.");

        // 2) Build the Guice injector. VaultModule is only installed when Vault
        //    is on the classpath, so VaultEconomyAdapter is bound conditionally.
        dataSource = DataSourceProvider.builder(
                        dbCfg.getHost(),
                        Integer.parseInt(dbCfg.getPort()),
                        dbCfg.getDatabase(),
                        dbCfg.getUsername(),
                        dbCfg.getPassword())
                .poolName("Treasury-Hikari")
                .maximumPoolSize(Integer.parseInt(dbCfg.getPoolMaximumSize()))
                .minimumIdle(Integer.parseInt(dbCfg.getPoolMinimumIdle()))
                .connectionTimeoutMs(Long.parseLong(dbCfg.getPoolConnectionTimeoutMs()))
                .maxLifetimeMs(Long.parseLong(dbCfg.getPoolMaxLifetimeMs()))
                .keepaliveMs(Long.parseLong(dbCfg.getPoolKeepaliveMs()))
                .leakDetectionThresholdMs(30_000L)
                .statementCaching(true)
                .build()
                .get();

        List<Module> modules = new ArrayList<>();
        modules.add(hiberniaModule);
        modules.add(new TreasuryModule(this));
        modules.add(new DatabaseModule(dataSource));
        if (isVaultAvailable()) {
            modules.add(new VaultModule());
        }
        this.injector = Guice.createInjector(modules);

        // 3) Bootstrap primitive GOVERNMENT accounts (starting-balances, tax-income, fines).
        GovernmentConfiguration govCfg = injector.getInstance(GovernmentConfiguration.class);
        log.info(
                "Government accounts: starting-balances='{}', tax-income='{}', fines='{}'",
                govCfg.getStartingBalancesAccount(),
                govCfg.getTaxIncomeAccount(),
                govCfg.getFinesAccount());
        injector.getInstance(LedgerService.class).bootstrapGovernmentAccounts();

        // Publish the live tax rates for the explorer docs and REST API (PAR-80).
        // Informational only, so a failure must not stop the economy loading.
        try {
            injector.getInstance(ConfigPublishService.class).publish();
        } catch (RuntimeException e) {
            log.warn("Could not publish config to economy_config (is economy-flyway V32 applied?): {}", e.toString());
        }

        featureFlags = new FeatureFlagRuntime(dataSource, message -> log.warn(message));
        Bukkit.getServicesManager()
                .register(FeatureFlagApi.class, featureFlags::isEnabled, this, ServicePriority.Highest);
        featureFlags.start();

        // 4) Register commands.
        injector.getInstance(CommandManager.class).registerAll();

        // 5) Register listeners (Set<Listener> bound via HiberniaModule.listeners(...)).
        injector.getInstance(ListenerManager.class).registerAll();

        // 6) Register Vault economy if available.
        if (isVaultAvailable()) {
            VaultEconomyRegistrar.register(this, injector);
        } else {
            log.info("Vault not found. Vault economy provider will not be registered.");
        }

        // 7) Register Treasury and Tax APIs as Bukkit services.
        registerTreasuryApi();
        registerTaxApi();
        registerMarketApi();
        registerSalesQueryApi();
        registerShopQueryApi();
        displayBalances =
                new BalanceDisplayCache(injector.getInstance(AccountService.class)::getDisplayBalances, getLogger());
        Bukkit.getServicesManager().register(BalanceDisplayApi.class, displayBalances, this, ServicePriority.Highest);
        displayBalanceTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, displayBalances, 20L, 20L);
        unregisterPlaceholders = TreasuryPlaceholderHook.register(this, displayBalances);
        scheduleSalaries();
        new AccountResolutionAuditTask(injector.getInstance(AccountResolutionAuditService.class)).schedule(this);
        new AccountRedirectRefreshTask(injector.getInstance(AccountRedirectCache.class)).schedule(this);
        // Idle until the treasury.external_announcements flag is on (ADT-310).
        new ExternalAnnouncementTask(injector.getInstance(ExternalAnnouncementService.class))
                .schedule(
                        this,
                        injector.getInstance(ExternalAnnouncementConfiguration.class)
                                .getIntervalSeconds());

        log.info("Treasury enabled.");
        io.paradaux.treasury.deployment.TasklieDeploymentListener.register(this);
    }

    private void scheduleSalaries() {
        SalaryConfiguration salaryCfg = injector.getInstance(SalaryConfiguration.class);
        if (!salaryCfg.isEnabled()) {
            return;
        }
        SalaryService salaryService = injector.getInstance(SalaryService.class);
        new SalaryTask(this, salaryService).schedule(salaryCfg.getIntervalSeconds());
        log.info(
                "Government salaries enabled (every {}s, {} group(s), from {})",
                salaryCfg.getIntervalSeconds(),
                salaryCfg.getAmounts().size(),
                salaryCfg.getGovernmentAccount());
    }

    @Override
    public void onDisable() {
        unregisterPlaceholders.run();
        unregisterPlaceholders = () -> {};
        if (displayBalanceTask != null) displayBalanceTask.cancel();
        if (displayBalances != null) displayBalances.close();
        Bukkit.getServicesManager().unregisterAll(this);
        if (featureFlags != null) featureFlags.close();
        if (dataSource instanceof HikariDataSource hds) {
            hds.close();
        }
        dataSource = null;
        injector = null;
        log.info("Treasury disabled.");
    }

    // ---- Helpers ----

    private void registerTreasuryApi() {
        TreasuryApi api = injector.getInstance(TreasuryApiImpl.class);
        var existing = Bukkit.getServicesManager().getRegistration(TreasuryApi.class);
        if (existing != null) {
            log.info(
                    "Replacing existing TreasuryApi provider: {}",
                    existing.getPlugin().getName());
            Bukkit.getServicesManager().unregister(existing.getProvider());
        }
        Bukkit.getServicesManager().register(TreasuryApi.class, api, this, ServicePriority.Highest);
    }

    private void registerTaxApi() {
        TaxApi taxApi = injector.getInstance(TaxApiImpl.class);
        Bukkit.getServicesManager().register(TaxApi.class, taxApi, this, ServicePriority.Highest);

        TaxCycleConfiguration cycleCfg = injector.getInstance(TaxCycleConfiguration.class);
        TaxCycleRegistry registry = injector.getInstance(TaxCycleRegistry.class);
        TaxWebhookService webhook = injector.getInstance(TaxWebhookService.class);

        if (cycleCfg.isDailyEnabled()) {
            TaxCycleTask.daily(this, taxApi, registry, webhook, cycleCfg.getDailyHour())
                    .scheduleNext();
            log.info("Daily tax cycle enabled (hour={})", cycleCfg.getDailyHour());
        }
        if (cycleCfg.isWeeklyEnabled()) {
            TaxCycleTask.weekly(
                            this, taxApi, registry, webhook, cycleCfg.getWeeklyHour(), cycleCfg.getWeeklyDayOfWeek())
                    .scheduleNext();
            log.info(
                    "Weekly tax cycle enabled (day={}, hour={})",
                    cycleCfg.getWeeklyDayOfWeek(),
                    cycleCfg.getWeeklyHour());
        }
        if (cycleCfg.isMonthlyEnabled()) {
            TaxCycleTask.monthly(
                            this, taxApi, registry, webhook, cycleCfg.getMonthlyHour(), cycleCfg.getMonthlyDayOfMonth())
                    .scheduleNext();
            log.info(
                    "Monthly tax cycle enabled (day-of-month={}, hour={})",
                    cycleCfg.getMonthlyDayOfMonth(),
                    cycleCfg.getMonthlyHour());
        }
    }

    private void registerMarketApi() {
        MarketApi marketApi = injector.getInstance(MarketApiImpl.class);
        Bukkit.getServicesManager().register(MarketApi.class, marketApi, this, ServicePriority.Highest);
    }

    private void registerSalesQueryApi() {
        SalesQueryApi salesQueryApi = injector.getInstance(SalesQueryApiImpl.class);
        Bukkit.getServicesManager().register(SalesQueryApi.class, salesQueryApi, this, ServicePriority.Highest);
    }

    private void registerShopQueryApi() {
        ShopQueryApi shopQueryApi = injector.getInstance(ShopQueryApiImpl.class);
        Bukkit.getServicesManager().register(ShopQueryApi.class, shopQueryApi, this, ServicePriority.Highest);
    }

    private boolean isVaultAvailable() {
        try {
            Class.forName("net.milkbowl.vault.economy.Economy");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
