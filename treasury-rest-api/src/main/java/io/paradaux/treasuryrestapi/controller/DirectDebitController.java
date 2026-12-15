package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.ratelimit.RateLimit;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.DirectDebitApi;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class DirectDebitController {
    private final DirectDebitApi api;

    public DirectDebitController(DirectDebitApi api) {
        this.api = api;
    }

    @PostMapping("/direct-debits")
    @RateLimit(personalPerMinute = 10, businessPerMinute = 10, failClosed = true)
    public Map<String, Object> propose(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestBody DirectDebitApi.Proposal request,
            @RequestHeader("Idempotency-Key") String key) {
        return api.propose(token, request, key);
    }

    @GetMapping("/direct-debits")
    @RateLimit(personalPerMinute = 60, businessPerMinute = 120)
    public List<Map<String, Object>> list(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestParam(defaultValue = "9223372036854775807") long before) {
        return api.list(token, before);
    }

    @GetMapping("/direct-debits/{id}")
    @RateLimit(personalPerMinute = 60, businessPerMinute = 120)
    public DirectDebitApi.Detail detail(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable long id,
            @RequestParam(defaultValue = "9223372036854775807") long before) {
        return api.detail(token, id, before);
    }

    @PostMapping("/direct-debits/{id}/charge")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @RateLimit(personalPerMinute = 30, businessPerMinute = 120, failClosed = true)
    public Map<String, Object> charge(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable long id,
            @RequestBody DirectDebitApi.Charge request,
            @RequestHeader("Idempotency-Key") String key) {
        return api.charge(token, id, request, key);
    }

    @PostMapping("/direct-debits/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RateLimit(personalPerMinute = 30, businessPerMinute = 60, failClosed = true)
    public void cancel(@AuthenticationPrincipal VerifiedToken token, @PathVariable long id) {
        api.cancel(token, id);
    }

    @PutMapping("/webhooks/{id}/direct-debits")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RateLimit(personalPerMinute = 30, businessPerMinute = 30, failClosed = true)
    public void events(
            @AuthenticationPrincipal VerifiedToken token, @PathVariable long id, @RequestParam boolean enabled) {
        api.subscribe(token, id, enabled);
    }

    @Hidden
    @PostMapping("/admin/direct-debits/{id}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decide(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable long id,
            @RequestHeader("X-Acting-Player") UUID player,
            @RequestParam boolean approve) {
        api.decide(token, player, id, approve);
    }
}
