package io.paradaux.treasuryrestapi.controller;

import io.paradaux.treasuryrestapi.ratelimit.RateLimit;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.service.DepartmentService;
import io.swagger.v3.oas.annotations.Hidden;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class DepartmentController {
    private final DepartmentService departments;

    public DepartmentController(DepartmentService departments) {
        this.departments = departments;
    }

    @PostMapping("/government/fines")
    @RateLimit(personalPerMinute = 10, businessPerMinute = 10, failClosed = true)
    public Map<String, Long> issue(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestBody DepartmentService.Fine fine,
            @RequestHeader("Idempotency-Key") String key) {
        return Map.of("id", departments.issue(token, fine, key));
    }

    @GetMapping("/government/fines")
    @RateLimit(personalPerMinute = 60, businessPerMinute = 60)
    public List<Map<String, Object>> fines(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestParam(defaultValue = "9223372036854775807") long before) {
        return departments.fines(token, before);
    }

    @DeleteMapping("/government/fines/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RateLimit(personalPerMinute = 30, businessPerMinute = 30, failClosed = true)
    public void withdraw(@AuthenticationPrincipal VerifiedToken token, @PathVariable long id) {
        departments.withdraw(token, id);
    }

    @Hidden
    @PostMapping("/admin/fine-notices/{id}/pay")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RateLimit(personalPerMinute = 30, businessPerMinute = 30, failClosed = true)
    public void settle(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestHeader("X-Acting-Player") UUID player,
            @PathVariable long id) {
        departments.payFine(token, player, id);
    }

    @GetMapping("/government/payroll")
    @RateLimit(personalPerMinute = 60, businessPerMinute = 60)
    public List<Map<String, Object>> roster(
            @AuthenticationPrincipal VerifiedToken token, @RequestParam(defaultValue = "0") int offset) {
        return departments.roster(token, offset);
    }

    @PutMapping("/government/payroll/{player}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RateLimit(personalPerMinute = 60, businessPerMinute = 60, failClosed = true)
    public void salary(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable UUID player,
            @RequestBody DepartmentService.Salary salary) {
        departments.salary(token, player, salary);
    }

    @DeleteMapping("/government/payroll/{player}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RateLimit(personalPerMinute = 60, businessPerMinute = 60, failClosed = true)
    public void remove(@AuthenticationPrincipal VerifiedToken token, @PathVariable UUID player) {
        departments.remove(token, player);
    }

    @PostMapping("/government/payroll/{player}/pay")
    @RateLimit(personalPerMinute = 30, businessPerMinute = 30, failClosed = true)
    public Map<String, Long> pay(
            @AuthenticationPrincipal VerifiedToken token,
            @PathVariable UUID player,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody DepartmentService.Salary salary) {
        return Map.of("txnId", departments.pay(token, player, key, salary));
    }

    @GetMapping("/government/payroll/payments")
    @RateLimit(personalPerMinute = 60, businessPerMinute = 60)
    public List<Map<String, Object>> payments(
            @AuthenticationPrincipal VerifiedToken token,
            @RequestParam(defaultValue = "9223372036854775807") long before) {
        return departments.history(token, before);
    }

    @GetMapping("/government/report")
    @RateLimit(personalPerMinute = 10, businessPerMinute = 10)
    public Map<String, Object> report(
            @AuthenticationPrincipal VerifiedToken token, @RequestParam LocalDate from, @RequestParam LocalDate until) {
        return departments.report(token, from, until);
    }
}
