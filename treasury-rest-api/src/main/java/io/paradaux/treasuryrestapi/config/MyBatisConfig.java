package io.paradaux.treasuryrestapi.config;

import io.paradaux.common.mybatis.UuidBinaryTypeHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the shared {@code UUID} to {@code BINARY(16)} type handler from
 * {@code :common} (ADT-299). The MyBatis starter picks up {@code TypeHandler}
 * beans, so the handler is registered without a package scan.
 */
@Configuration(proxyBeanMethods = false)
public class MyBatisConfig {

    @Bean
    public UuidBinaryTypeHandler uuidBinaryTypeHandler() {
        return new UuidBinaryTypeHandler();
    }
}
