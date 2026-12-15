package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.OversightService;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Hidden
@RestController
public class OversightController {
    private final OversightService service;

    public OversightController(OversightService service) {
        this.service = service;
    }

    @PostMapping("/api/v1/admin/direct-debits/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void intervene(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable long id,
            @RequestHeader("X-Acting-Player") UUID actor,
            @RequestBody OversightService.Intervention change) {
        service.intervene(token, actor, id, change);
    }

    @PostMapping("/api/v1/admin/api-keys/{id}/limits")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void limits(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable long id,
            @RequestHeader("X-Acting-Player") UUID actor,
            @RequestBody OversightService.Limits change) {
        service.limits(token, actor, id, change);
    }
}
