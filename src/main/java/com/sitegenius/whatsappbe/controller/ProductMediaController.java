package com.sitegenius.whatsappbe.controller;

import com.sitegenius.whatsappbe.dto.product.ProductMediaItem;
import com.sitegenius.whatsappbe.service.ProductMediaService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Extra photos / videos of a product.
 *
 * GET /api/products/{productId}/media   list, in display order
 * PUT /api/products/{productId}/media   replace the whole list (order = array order)
 */
@RestController
@RequestMapping("/api/products/{productId}/media")
public class ProductMediaController {

    private final ProductMediaService productMediaService;

    public ProductMediaController(ProductMediaService productMediaService) {
        this.productMediaService = productMediaService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN', 'AGENT')")
    public ResponseEntity<List<ProductMediaItem>> list(
            @PathVariable Long productId,
            Authentication authentication
    ) {
        return ResponseEntity.ok(productMediaService.list(productId, authentication));
    }

    @PutMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'ADMIN')")
    public ResponseEntity<List<ProductMediaItem>> replace(
            @PathVariable Long productId,
            @RequestBody List<ProductMediaItem> items,
            Authentication authentication
    ) {
        return ResponseEntity.ok(productMediaService.replace(productId, items, authentication));
    }
}
