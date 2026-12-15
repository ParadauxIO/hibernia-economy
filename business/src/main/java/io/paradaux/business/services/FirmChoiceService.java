package io.paradaux.business.services;

import com.google.inject.Inject;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import java.util.*;

/** Read-only projections for command completion. Never returns credentials or confirmation tokens. */
public final class FirmChoiceService {
    private final FirmRequestMapper requests;
    private final FirmStaffMapper employees;

    @Inject
    public FirmChoiceService(FirmRequestMapper requests, FirmStaffMapper employees) {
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

    public List<String> permittedFirms(String actor, boolean finance) {
        return employees.permittedFirms(actor, finance);
    }

    public List<String> actionCandidates(int id, String actor, String action) {
        return employees.actionCandidates(id, actor, action);
    }
}
