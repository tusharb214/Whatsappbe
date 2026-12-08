package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.WalletService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Super admin: rate card, special prices, wallets, profit report. SUPER_ADMIN only.
 *
 *   GET    /api/super-admin/rate-cards
 *   POST   /api/super-admin/rate-cards
 *   PUT    /api/super-admin/rate-cards/{id}
 *   DELETE /api/super-admin/rate-cards/{id}
 *   GET    /api/super-admin/organizations/{id}/wallet
 *   POST   /api/super-admin/organizations/{id}/wallet/adjust          {amount, note}
 *   PUT    /api/super-admin/organizations/{id}/wallet/settings        {lowBalanceThreshold, creditLimit}
 *   PUT    /api/super-admin/organizations/{id}/rate-overrides         {countryPrefix, category, sellPrice}
 *   DELETE /api/super-admin/organizations/{id}/rate-overrides/{overrideId}
 *   GET    /api/super-admin/wallet-report?from=YYYY-MM-DD&to=YYYY-MM-DD
 */
@RestController
@RequestMapping("/api/super-admin")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class SuperAdminWalletController {

    public record AdjustRequest(BigDecimal amount, String note) {
    }

    public record SettingsRequest(BigDecimal lowBalanceThreshold, BigDecimal creditLimit) {
    }

    private final WalletService walletService;

    public SuperAdminWalletController(WalletService walletService) {
        this.walletService = walletService;
    }

    // ---------------- rate card ----------------

    @GetMapping("/rate-cards")
    public ResponseEntity<List<Map<String, Object>>> rateCards() {
        return ResponseEntity.ok(walletService.listRateCards());
    }

    @PostMapping("/rate-cards")
    public ResponseEntity<List<Map<String, Object>>> createRateCard(@RequestBody WalletService.RateCardRequest body) {
        return ResponseEntity.ok(walletService.createRateCard(body));
    }

    @PutMapping("/rate-cards/{id}")
    public ResponseEntity<List<Map<String, Object>>> updateRateCard(@PathVariable Long id, @RequestBody WalletService.RateCardRequest body) {
        return ResponseEntity.ok(walletService.updateRateCard(id, body));
    }

    @DeleteMapping("/rate-cards/{id}")
    public ResponseEntity<List<Map<String, Object>>> deleteRateCard(@PathVariable Long id) {
        return ResponseEntity.ok(walletService.deleteRateCard(id));
    }

    // ---------------- wallets ----------------

    @GetMapping("/organizations/{id}/wallet")
    public ResponseEntity<Map<String, Object>> wallet(@PathVariable Long id) {
        return ResponseEntity.ok(walletService.walletDetail(id));
    }

    @PostMapping("/organizations/{id}/wallet/adjust")
    public ResponseEntity<Map<String, Object>> adjust(@PathVariable Long id, @RequestBody AdjustRequest body, Authentication authentication) {
        Long userId = authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
        return ResponseEntity.ok(walletService.adjust(id, userId, body.amount(), body.note()));
    }

    @PutMapping("/organizations/{id}/wallet/settings")
    public ResponseEntity<Map<String, Object>> settings(@PathVariable Long id, @RequestBody SettingsRequest body) {
        return ResponseEntity.ok(walletService.updateSettings(id, body.lowBalanceThreshold(), body.creditLimit()));
    }

    @PutMapping("/organizations/{id}/rate-overrides")
    public ResponseEntity<List<Map<String, Object>>> saveOverride(@PathVariable Long id, @RequestBody WalletService.OverrideRequest body) {
        return ResponseEntity.ok(walletService.saveOverride(id, body));
    }

    @DeleteMapping("/organizations/{id}/rate-overrides/{overrideId}")
    public ResponseEntity<List<Map<String, Object>>> deleteOverride(@PathVariable Long id, @PathVariable Long overrideId) {
        return ResponseEntity.ok(walletService.deleteOverride(id, overrideId));
    }

    // ---------------- report ----------------

    @GetMapping("/wallet-report")
    public ResponseEntity<Map<String, Object>> report(@RequestParam(required = false) String from,
                                                      @RequestParam(required = false) String to) {
        return ResponseEntity.ok(walletService.report(from, to));
    }
}
