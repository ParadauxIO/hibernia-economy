package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.dto.AccountRedirectChangeResponse;
import io.paradaux.treasuryrestapi.dto.AccountRedirectRequest;
import io.paradaux.treasuryrestapi.dto.RetirePlayerNameRequest;
import io.paradaux.treasuryrestapi.dto.RetirePlayerNameResponse;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.AdminAccountRedirectService;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * SERVICE-scoped admin management of Vault account redirects, and of the player name
 * a redirect makes redundant. Hidden from OpenAPI;
 * gated in {@link AdminAccountRedirectService}.
 */
@Hidden
@RestController
@RequestMapping("/api/v1/admin/account-redirects")
public class AdminAccountRedirectController {

    private final AdminAccountRedirectService service;

    public AdminAccountRedirectController(AdminAccountRedirectService service) {
        this.service = service;
    }

    @PutMapping("/{playerUuid}")
    public ResponseEntity<AccountRedirectChangeResponse> save(
            @AuthenticationPrincipal VerifiedToken verified,
            @PathVariable UUID playerUuid,
            @Valid @RequestBody AccountRedirectRequest req) {
        return ResponseEntity.ok(
                service.save(verified, playerUuid, req.accountId(), req.note(), req.expectedAccountId()));
    }

    /** {@code expectedAccountId} is optional here only so its absence is a 400 in the API's error envelope. */
    @DeleteMapping("/{playerUuid}")
    public ResponseEntity<AccountRedirectChangeResponse> remove(
            @AuthenticationPrincipal VerifiedToken verified,
            @PathVariable UUID playerUuid,
            @RequestParam(required = false) Long expectedAccountId) {
        return ResponseEntity.ok(service.remove(verified, playerUuid, expectedAccountId));
    }

    @PostMapping("/{playerUuid}/retire-player-name")
    public ResponseEntity<RetirePlayerNameResponse> retirePlayerName(
            @AuthenticationPrincipal VerifiedToken verified,
            @PathVariable UUID playerUuid,
            @Valid @RequestBody RetirePlayerNameRequest req) {
        return ResponseEntity.ok(
                service.retirePlayerName(verified, playerUuid, req.expectedAccountId(), req.expectedName()));
    }
}
