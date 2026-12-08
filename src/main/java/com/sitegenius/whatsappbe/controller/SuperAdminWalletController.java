package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.MetaPricingSyncService;
import com.sitegenius.whatsappbe.service.PlatformSettingsService;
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
 *   GET    /api/super-admin/meta-cost/status     last sync + billed usage with no rate card row
 *   POST   /api/super-admin/meta-cost/sync       fetch Meta's billing now and update the rate card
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
    private final MetaPricingSyncService metaPricingSyncService;
    private final PlatformSettingsService settings;

    public SuperAdminWalletController(WalletService walletService, MetaPricingSyncService metaPricingSyncService,
                                      PlatformSettingsService settings) {
        this.walletService = walletService;
        this.metaPricingSyncService = metaPricingSyncService;
        this.settings = settings;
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

    // ---------------- Meta cost sync ----------------

    @GetMapping("/meta-cost/status")
    public ResponseEntity<Map<String, Object>> metaCostStatus() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("lastSyncAt", settings.get(PlatformSettingsService.META_COST_LAST_SYNC_AT));
        m.put("lastSyncResult", settings.get(PlatformSettingsService.META_COST_LAST_SYNC_RESULT));
        m.put("windowDays", settings.metaCostWindowDays());
        m.put("unpriced", metaPricingSyncService.unpricedUsage());
        return ResponseEntity.ok(m);
    }

    @PostMapping("/meta-cost/sync")
    public ResponseEntity<Map<String, Object>> metaCostSync(Authentication authentication) {
        Long userId = authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
        return ResponseEntity.ok(metaPricingSyncService.syncAll(userId));
    }

    // ---------------- report ----------------

    @GetMapping("/wallet-report")
    public ResponseEntity<Map<String, Object>> report(@RequestParam(required = false) String from,
                                                      @RequestParam(required = false) String to) {
        return ResponseEntity.ok(walletService.report(from, to));
    }
}
