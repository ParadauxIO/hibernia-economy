package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.dto.apps.AppFields;
import io.paradaux.treasuryrestapi.dto.apps.AppRequests;
import io.paradaux.treasuryrestapi.security.ActingPlayer;
import io.paradaux.treasuryrestapi.security.ClientAddress;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.AppConnectService;
import io.paradaux.treasuryrestapi.service.DeveloperAppService;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Player actions on apps and grants, sent by Explorer with the acting player. */
@Hidden
@RestController
@RequestMapping("/api/v1/admin/developer")
public class AdminDeveloperController {

    private final DeveloperAppService apps;
    private final AppConnectService connections;

    public AdminDeveloperController(DeveloperAppService apps, AppConnectService connections) {
        this.apps = apps;
        this.connections = connections;
    }

    @PostMapping("/apps")
    public AppRequests.Created create(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @RequestBody AppFields fields) {
        return apps.create(token, actor, fields);
    }

    @PutMapping("/apps/{appId}/draft")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveDraft(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppFields fields) {
        apps.saveDraft(token, actor, appId, fields);
    }

    @PostMapping("/apps/{appId}/submit")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void submit(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.Submit body,
            HttpServletRequest request) {
        apps.submit(token, actor, appId, body.termsVersion(), ClientAddress.resolve(request, token));
    }

    @DeleteMapping("/apps/{appId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId) {
        apps.delete(token, actor, appId);
    }

    @PostMapping("/apps/{appId}/credentials")
    public AppRequests.Credential createCredential(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId) {
        return apps.createCredential(token, actor, appId);
    }

    @DeleteMapping("/apps/{appId}/credentials/{credentialId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeCredential(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @PathVariable long credentialId) {
        apps.revokeCredential(token, actor, appId, credentialId);
    }

    @PostMapping("/apps/{appId}/addresses")
    public AppRequests.Address addAddress(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.AddAddress body) {
        return apps.addAddress(token, actor, appId, body);
    }

    @DeleteMapping("/apps/{appId}/addresses/{addressId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeAddress(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @PathVariable long addressId) {
        apps.removeAddress(token, actor, appId, addressId);
    }

    @PostMapping("/apps/{appId}/domains")
    public AppRequests.DomainCode addDomain(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.AddDomain body) {
        return apps.addDomain(token, actor, appId, body.host());
    }

    @PostMapping("/apps/{appId}/domains/{host}/verify")
    public AppRequests.DomainVerified verifyDomain(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @PathVariable String host) {
        return apps.verifyDomain(token, actor, appId, host);
    }

    @PutMapping("/apps/{appId}/webhook")
    public AppRequests.WebhookSecret setWebhook(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.SetWebhook body) {
        return apps.setWebhook(token, actor, appId, body);
    }

    @PostMapping("/apps/{appId}/webhook/secret")
    public AppRequests.WebhookSecret rotateWebhookSecret(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId) {
        return apps.rotateWebhookSecret(token, actor, appId);
    }

    @DeleteMapping("/apps/{appId}/webhook")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteWebhook(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId) {
        apps.deleteWebhook(token, actor, appId);
    }

    @PostMapping("/apps/{appId}/webhook/test")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void testWebhook(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId) {
        apps.testWebhook(token, actor, appId);
    }

    @PostMapping("/connect/{appId}")
    public AppRequests.Connected connect(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.Connect body) {
        return connections.connect(token, actor, appId, body);
    }

    @PatchMapping("/grants/{grantId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void lowerLimits(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String grantId,
            @RequestBody AppRequests.Limits body) {
        connections.lowerLimits(token, actor, grantId, body);
    }

    @PostMapping("/grants/{grantId}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String grantId) {
        connections.revoke(token, actor, grantId);
    }
}
