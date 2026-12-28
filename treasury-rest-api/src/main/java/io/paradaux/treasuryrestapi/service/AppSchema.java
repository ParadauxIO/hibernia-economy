package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.mapper.AppSchemaMapper;
import org.springframework.stereotype.Service;

/**
 * Whether the V79 tables exist. The API deploys before the migration runs, so code with no
 * player to gate (app authentication, the scheduled tick) asks this first.
 */
@Service
public class AppSchema {

    private final AppSchemaMapper mapper;
    private volatile boolean present;

    public AppSchema(AppSchemaMapper mapper) {
        this.mapper = mapper;
    }

    public boolean present() {
        if (!present) present = mapper.tablesPresent();
        return present;
    }
}
