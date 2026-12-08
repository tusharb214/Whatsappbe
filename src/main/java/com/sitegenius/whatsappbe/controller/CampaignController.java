package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.security.JwtAuthenticationDetails;
import com.sitegenius.whatsappbe.service.CampaignService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Marketing campaigns of the logged-in user's organization.
 *
 *   GET    /api/campaigns
 *   GET    /api/campaigns/{id}
 *   GET    /api/campaigns/{id}/recipients?status=&page=&size=
 *   POST   /api/campaigns                      create draft (ADMIN)
 *   PUT    /api/campaigns/{id}                 edit draft (ADMIN)
 *   DELETE /api/campaigns/{id}                 delete draft (ADMIN)
 *   POST   /api/campaigns/preview-audience     counts + estimated cost
 *   POST   /api/campaigns/{id}/launch          {scheduledAt?} (ADMIN)
 *   POST   /api/campaigns/{id}/pause | resume | cancel | retry-failed (ADMIN)
 *   POST   /api/campaigns/import-csv           multipart file + defaultCountryCode + consentNote (ADMIN)
 *   GET    /api/campaigns/contacts?search=     contacts for the manual picker
 */
@RestController
@RequestMapping("/api/campaigns")
@PreAuthorize("hasAnyRole('ADMIN', 'AGENT')")
public class CampaignController {

    public record PreviewRequest(Long templateId, String audienceType, CampaignService.Audience audience) {
    }

    public record LaunchRequest(String scheduledAt) {
    }

    private static final long MAX_CSV_BYTES = 5L * 1024 * 1024;

    private final CampaignService campaignService;

    public CampaignController(CampaignService campaignService) {
        this.campaignService = campaignService;
    }

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list(Authentication a) {
        return ResponseEntity.ok(campaignService.list(orgId(a)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(campaignService.get(orgId(a), id));
    }

    @GetMapping("/{id}/recipients")
    public ResponseEntity<Map<String, Object>> recipients(Authentication a, @PathVariable Long id,
                                                          @RequestParam(required = false) String status,
                                                          @RequestParam(defaultValue = "0") int page,
                                                          @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(campaignService.recipients(orgId(a), id, status, page, size));
    }

    @GetMapping("/contacts")
    public ResponseEntity<List<Map<String, Object>>> contacts(Authentication a, @RequestParam(required = false) String search) {
        return ResponseEntity.ok(campaignService.contactsForPicker(orgId(a), search));
    }

    @PostMapping("/preview-audience")
    public ResponseEntity<Map<String, Object>> preview(Authentication a, @RequestBody PreviewRequest body) {
        return ResponseEntity.ok(campaignService.preview(orgId(a), body.templateId(), body.audienceType(), body.audience()));
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> create(Authentication a, @RequestBody CampaignService.SaveRequest body) {
        return ResponseEntity.ok(campaignService.create(orgId(a), userId(a), body));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> update(Authentication a, @PathVariable Long id, @RequestBody CampaignService.SaveRequest body) {
        return ResponseEntity.ok(campaignService.update(orgId(a), id, body));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Void> delete(Authentication a, @PathVariable Long id) {
        campaignService.delete(orgId(a), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/launch")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> launch(Authentication a, @PathVariable Long id,
                                                      @RequestBody(required = false) LaunchRequest body) {
        return ResponseEntity.ok(campaignService.launch(orgId(a), id, body == null ? null : body.scheduledAt()));
    }

    @PostMapping("/{id}/pause")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> pause(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(campaignService.pause(orgId(a), id));
    }

    @PostMapping("/{id}/resume")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> resume(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(campaignService.resume(orgId(a), id));
    }

    @PostMapping("/{id}/retry-failed")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> retryFailed(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(campaignService.retryFailed(orgId(a), id));
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> cancel(Authentication a, @PathVariable Long id) {
        return ResponseEntity.ok(campaignService.cancel(orgId(a), id));
    }

    @PostMapping(value = "/import-csv", consumes = "multipart/form-data")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> importCsv(Authentication a,
                                                         @RequestParam("file") MultipartFile file,
                                                         @RequestParam(value = "defaultCountryCode", required = false) String defaultCountryCode,
                                                         @RequestParam(value = "consentNote", required = false) String consentNote) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a CSV file");
        }
        if (file.getSize() > MAX_CSV_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CSV file must be 5 MB or less");
        }
        try {
            String text = new String(file.getBytes(), StandardCharsets.UTF_8);
            return ResponseEntity.ok(campaignService.importCsv(orgId(a), text, defaultCountryCode, consentNote));
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Could not read the file");
        }
    }

    private static Long orgId(Authentication a) {
        if (a != null && a.getDetails() instanceof JwtAuthenticationDetails d && d.getOrganizationId() != null) {
            return d.getOrganizationId();
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This action needs an organization account");
    }

    private static Long userId(Authentication a) {
        return a != null && a.getDetails() instanceof JwtAuthenticationDetails d ? d.getUserId() : null;
    }
}
