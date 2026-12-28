package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.dto.apps.AppRequests;
import io.paradaux.treasuryrestapi.security.ActingPlayer;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.AppReviewService;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Staff decisions on apps, sent by Explorer with the acting staff member. */
@Hidden
@RestController
@RequestMapping("/api/v1/admin/apps/{appId}")
public class AdminAppController {

    private final AppReviewService reviews;

    public AdminAppController(AppReviewService reviews) {
        this.reviews = reviews;
    }

    @PostMapping("/versions/{versionId}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decide(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @PathVariable long versionId,
            @RequestBody AppRequests.Decision body) {
        reviews.decide(token, actor, appId, versionId, body);
    }

    @PostMapping("/suspend")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void suspend(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.Reason body) {
        reviews.suspend(token, actor, appId, body.reason());
    }

    @PostMapping("/resume")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resume(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.Reason body) {
        reviews.resume(token, actor, appId, body.reason());
    }

    @PutMapping("/address-exemption")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void exempt(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.Reason body) {
        reviews.setAddressExemption(token, actor, appId, body.reason(), true);
    }

    @DeleteMapping("/address-exemption")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeExemption(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestAttribute(name = ActingPlayer.ATTRIBUTE, required = false) UUID actor,
            @PathVariable String appId,
            @RequestBody AppRequests.Reason body) {
        reviews.setAddressExemption(token, actor, appId, body.reason(), false);
    }
}
