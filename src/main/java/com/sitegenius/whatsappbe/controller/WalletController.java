package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.WalletService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Wallet of the logged-in user's organization.
 *
 *   GET  /api/wallet                          balance, low-balance state, this month's usage
 *   GET  /api/wallet/transactions?page&size   ledger
 *   GET  /api/wallet/rates                    price per message type (special prices applied)
 *   POST /api/wallet/recharge-orders          {amount}  -> Razorpay order for Checkout (ADMIN)
 *   POST /api/wallet/recharge-orders/verify   {razorpayOrderId, razorpayPaymentId, razorpaySignature} (ADMIN)
 */
@RestController
@RequestMapping("/api/wallet")
@PreAuthorize("hasAnyRole('ADMIN', 'AGENT')")
public class WalletController {

    public record RechargeRequest(BigDecimal amount) {
    }

    public record VerifyRequest(String razorpayOrderId, String razorpayPaymentId, String razorpaySignature) {
    }

    private final WalletService walletService;

    public WalletController(WalletService walletService) {
        this.walletService = walletService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> wallet(Authentication authentication) {
        return ResponseEntity.ok(walletService.summary(orgId(authentication)));
    }

    @GetMapping("/transactions")
    public ResponseEntity<Map<String, Object>> transactions(Authentication authentication,
                                                            @RequestParam(defaultValue = "0") int page,
                                                            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(walletService.transactions(orgId(authentication), page, size));
    }

    @GetMapping("/rates")
    public ResponseEntity<List<Map<String, Object>>> rates(Authentication authentication) {
        return ResponseEntity.ok(walletService.ratesForOrganization(orgId(authentication)));
    }

    @PostMapping("/recharge-orders")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> createRecharge(Authentication authentication, @RequestBody RechargeRequest body) {
        return ResponseEntity.ok(walletService.createRechargeOrder(orgId(authentication), userId(authentication), body.amount()));
    }

    @PostMapping("/recharge-orders/verify")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> verify(Authentication authentication, @RequestBody VerifyRequest body) {
        return ResponseEntity.ok(walletService.verifyCheckout(orgId(authentication),
                body.razorpayOrderId(), body.razorpayPaymentId(), body.razorpaySignature()));
    }

    private static Long orgId(Authentication authentication) {
        if (authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d && d.getOrganizationId() != null) {
            return d.getOrganizationId();
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This action needs an organization account");
    }

    private static Long userId(Authentication authentication) {
        return authentication != null && authentication.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
    }
}
