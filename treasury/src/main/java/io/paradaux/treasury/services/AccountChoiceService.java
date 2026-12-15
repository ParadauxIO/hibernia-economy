package io.paradaux.treasury.services;

import com.google.inject.Inject;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.mappers.GovernmentFineMapper;
import java.util.*;

/** Read-only projections for command completion. Never returns credentials or confirmation tokens. */
public final class AccountChoiceService {
    private final AccountMapper directory;
    private final GovernmentFineMapper fines;

    @Inject
    public AccountChoiceService(AccountMapper directory, GovernmentFineMapper fines) {
        this.directory = directory;
        this.fines = fines;
    }

    public List<String> accessibleGovernments(UUID actor, Set<String> groups, String scope) {
        return directory.accessibleGovernments(actor, groups, scope);
    }

    public List<Integer> exportableIds(UUID actor) {
        return directory.exportableIds(actor);
    }

    public List<String> unambiguousGovernments() {
        return directory.unambiguousGovernments();
    }

    public List<Long> personalIds(UUID actor) {
        return fines.personalIds(actor);
    }

    public List<Long> revocableIds(List<String> names, boolean admin) {
        return !admin && names.isEmpty() ? List.of() : fines.revocableIds(names, admin);
    }
}
