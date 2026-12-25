package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.hibernia.framework.configurator.ConfigurationLoader;
import io.paradaux.hibernia.framework.configurator.ConfigurationProcessor;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.internal.model.config.BalanceTaxConfiguration;
import io.paradaux.treasury.internal.model.config.CoreConfigValidation;
import io.paradaux.treasury.internal.model.config.LoggingConfiguration;
import io.paradaux.treasury.internal.model.config.SalaryConfiguration;
import io.paradaux.treasury.internal.model.config.SourceIncomeTaxConfiguration;
import io.paradaux.treasury.internal.model.config.TaxCycleConfiguration;
import io.paradaux.treasury.internal.utils.LoggingConfigurer;
import io.paradaux.treasury.services.ConfigPublishService;
import io.paradaux.treasury.services.ConfigReloadService;
import java.io.File;
import java.io.IOException;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Default {@link ConfigReloadService}: re-reads the config files and refreshes the
 * live config objects in place for {@code /treasury reload}. See {@link ConfigReloadService}
 * for what is and isn't reloaded.
 */
@Slf4j
@Singleton
public class ConfigReloadServiceImpl implements ConfigReloadService {

    private final Treasury plugin;
    private final Message message;
    private final ConfigurationLoader configurationLoader;
    private final SalaryConfiguration salaryConfiguration;
    private final BalanceTaxConfiguration balanceTaxConfiguration;
    private final SourceIncomeTaxConfiguration sourceIncomeTaxConfiguration;
    private final LoggingConfiguration loggingConfiguration;
    private final ConfigPublishService configPublishService;
    private final TaxCycleConfiguration taxCycleConfiguration;

    @Inject
    public ConfigReloadServiceImpl(
            Treasury plugin,
            Message message,
            ConfigurationLoader configurationLoader,
            SalaryConfiguration salaryConfiguration,
            BalanceTaxConfiguration balanceTaxConfiguration,
            SourceIncomeTaxConfiguration sourceIncomeTaxConfiguration,
            LoggingConfiguration loggingConfiguration,
            ConfigPublishService configPublishService,
            TaxCycleConfiguration taxCycleConfiguration) {
        this.plugin = plugin;
        this.message = message;
        this.configurationLoader = configurationLoader;
        this.salaryConfiguration = salaryConfiguration;
        this.balanceTaxConfiguration = balanceTaxConfiguration;
        this.sourceIncomeTaxConfiguration = sourceIncomeTaxConfiguration;
        this.loggingConfiguration = loggingConfiguration;
        this.configPublishService = configPublishService;
        this.taxCycleConfiguration = taxCycleConfiguration;
    }

    private String taxCycleSettings() {
        var c = taxCycleConfiguration;
        return List.of(
                        c.isDailyEnabled(),
                        c.getDailyHour(),
                        c.isWeeklyEnabled(),
                        c.getWeeklyHour(),
                        c.getWeeklyDayOfWeek(),
                        c.isMonthlyEnabled(),
                        c.getMonthlyHour(),
                        c.getMonthlyDayOfMonth())
                .toString();
    }

    @Override
    public synchronized void reloadAll() {
        // Bukkit reloadConfig logs malformed YAML and falls back to defaults.
        // Load strictly first so an invalid file cannot replace a working config.
        YamlConfiguration candidate = new YamlConfiguration();
        try {
            candidate.load(new File(plugin.getDataFolder(), "config.yml"));
        } catch (IOException | InvalidConfigurationException e) {
            throw new IllegalArgumentException("Cannot reload config.yml", e);
        }
        var defaults = plugin.getConfig().getDefaults();
        if (defaults != null) candidate.setDefaults(defaults);
        // Range and format checks for the settings applied in place below; a bad value
        // refuses the whole reload and leaves the running configuration untouched.
        CoreConfigValidation.validate(candidate);
        // Parse every manual config before publishing any of them. A parse failure
        // leaves all three live snapshots intact.
        var salary = salaryConfiguration.prepareReload(candidate);
        var balanceTax = balanceTaxConfiguration.prepareReload(candidate);
        var sourceIncomeTax = sourceIncomeTaxConfiguration.prepareReload(candidate);
        plugin.reloadConfig();
        message.reload();

        // 2) Re-populate the @ConfigurationComponent singletons in place (same
        //    instances injected into services), reading the now-fresh config.
        //
        //    INTENTIONAL — do NOT "simplify" this to ConfigurationLoader.reload().
        //    Under hibernia-framework 1.2.0, ConfigurationLoader.reload() constructs
        //    *fresh* component instances; the existing singletons that Guice already
        //    injected into every service would then be stale (services would keep
        //    reading the old objects while the loader's map points at new ones). By
        //    re-running ConfigurationProcessor over the live component instances we
        //    mutate the exact objects the injector handed out, so the reload is
        //    visible everywhere without rebuilding the injector.
        String taxCyclesBefore = taxCycleSettings();
        ConfigurationProcessor processor = new ConfigurationProcessor(plugin);
        configurationLoader.getComponents().values().forEach(processor::process);
        if (!taxCyclesBefore.equals(taxCycleSettings())) {
            // The cycle tasks are scheduled once at startup, so a changed setting is stored
            // (and shown by /tax status) but only takes effect after a restart.
            log.warn("A tax.cycles setting changed on reload; the running cycle schedule keeps its old "
                    + "values until the server restarts.");
        }

        // 3) Refresh the manually-parsed config POJOs.
        salaryConfiguration.publish(salary);
        balanceTaxConfiguration.publish(balanceTax);
        sourceIncomeTaxConfiguration.publish(sourceIncomeTax);

        // 4) Re-apply startup side effects that are cheap and safe to redo.
        LoggingConfigurer.apply(loggingConfiguration.getLevel());

        // 5) Republish the tax rates so the docs follow a reload, not just a restart.
        //    Informational only: a failed write must not fail the reload.
        try {
            configPublishService.publish();
        } catch (RuntimeException e) {
            log.warn("Could not publish config to economy_config: {}", e.toString());
        }

        log.info("Configuration reloaded (config.yml + messages.properties).");
    }
}
