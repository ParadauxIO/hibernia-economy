package io.paradaux.business.services;

import com.google.inject.Inject;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.business.model.RolePermission;
import java.util.*;

/** Read-only projections for command completion. Never returns credentials or confirmation tokens. */
public final class FirmChoiceService {
    private final FirmRequestMapper requests;
    private final FirmStaffMapper employees;
    private final FirmRoleMapper roles;

    @Inject
    public FirmChoiceService(FirmRequestMapper requests, FirmStaffMapper employees, FirmRoleMapper roles) {
        this.roles = roles;
        this.requests = requests;
        this.employees = employees;
    }

    public List<Integer> releasable() {
        return requests.releasable();
    }

    public List<String> transfers(String actor, String firm, boolean incoming, boolean confirmed) {
        return requests.transfers(actor, firm, incoming, confirmed);
    }

    public List<String> pendingFirmNames(String actor) {
        return requests.pendingFirmNames(actor);
    }

    public List<String> outgoing(int id) {
        return requests.outgoing(id);
    }

    public List<String> unavailable(int id) {
        return requests.unavailable(id);
    }

    public boolean granularEnabled() {
        return roles.granularEnabled();
    }

    public List<String> permittedFirms(String actor, RolePermission action) {
        var grants = Arrays.stream(RolePermission.values())
                .filter(p -> p.grants(action))
                .map(RolePermission::getNode)
                .toList();
        return employees.permittedFirms(actor, grants);
    }

    public List<String> actionCandidates(int id, String actor, String action) {
        return employees.actionCandidates(id, actor, action);
    }
}
