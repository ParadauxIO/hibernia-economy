package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.dto.DeveloperKeyLabelRequest;
import io.paradaux.treasuryrestapi.dto.DeveloperKeyRequest;
import io.paradaux.treasuryrestapi.dto.DeveloperKeyResponse;
import io.paradaux.treasuryrestapi.security.ActingPlayer;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.DeveloperKeyService;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** A player's own API keys, managed through the Explorer (PAR-668). */
@Hidden
@RestController
@RequestMapping("/api/v1/admin/developer/keys")
public class AdminDeveloperKeyController {

    private final DeveloperKeyService service;

    public AdminDeveloperKeyController(DeveloperKeyService service) {
        this.service = service;
    }

    @PostMapping
    public DeveloperKeyResponse issue(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID player,
            @RequestBody DeveloperKeyRequest request) {
        return service.issue(token, player, request);
    }

    @PostMapping("/{keyId}/reissue")
    public DeveloperKeyResponse reissue(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID player,
            @PathVariable long keyId) {
        return service.reissue(token, player, keyId);
    }

    @PostMapping("/{keyId}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID player,
            @PathVariable long keyId) {
        service.revoke(token, player, keyId);
    }

    @PatchMapping("/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void relabel(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID player,
            @PathVariable long keyId,
            @RequestBody DeveloperKeyLabelRequest request) {
        service.relabel(token, player, keyId, request.label());
    }
}
