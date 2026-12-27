package io.paradaux.treasury.guice;

import com.google.inject.AbstractModule;
import com.google.inject.name.Names;
import io.paradaux.common.mybatis.NoParameterMetadataLanguageDriver;
import io.paradaux.common.mybatis.UuidBinaryTypeHandler;
import io.paradaux.treasury.mappers.*;
import io.paradaux.treasury.mappers.typehandlers.Sha256BinaryTypeHandler;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.mybatis.guice.MyBatisModule;
import org.mybatis.guice.datasource.helper.JdbcHelper;

public class DatabaseModule extends AbstractModule {

    private final DataSource dataSource;

    public DatabaseModule(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    protected void configure() {
        bind(DataSource.class).toInstance(dataSource);

        install(new MyBatisModule() {
            @Override
            protected void initialize() {
                install(JdbcHelper.MySQL);

                bindTransactionFactoryType(JdbcTransactionFactory.class);

                environmentId("paper-mybatis");
                // Bind parameters without a per-parameter metadata round trip to MariaDB (PAR-610).
                bindDefaultScriptingLanguageType(NoParameterMetadataLanguageDriver.class);
                bindConstant()
                        .annotatedWith(Names.named("mybatis.configuration.mapUnderscoreToCamelCase"))
                        .to(true);

                addMapperClass(AccountMapper.class);
                addMapperClass(LedgerMapper.class);
                addMapperClass(MembershipMapper.class);
                addMapperClass(GovernmentFineMapper.class);
                addMapperClass(GroupMembershipMapper.class);
                addMapperClass(EconomyPlayerMapper.class);
                addMapperClass(AccountRedirectMapper.class);
                addMapperClass(ChestShopMarketMapper.class);
                addMapperClass(ChestShopSalesReadMapper.class);
                addMapperClass(ShopQueryMapper.class);
                addMapperClass(ExplorerAuditMapper.class);
                addMapperClass(EconomyConfigMapper.class);
                addMapperClass(WrappedMapper.class);
                addMapperClass(ExternalAnnouncementMapper.class);

                addTypeHandlerClass(UuidBinaryTypeHandler.class);
                addTypeHandlerClass(Sha256BinaryTypeHandler.class);
            }
        });
    }
}
