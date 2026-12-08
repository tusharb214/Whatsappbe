package com.sitegenius.whatsappbe.service;

import com.sitegenius.whatsappbe.dto.product.ProductMediaItem;
import com.sitegenius.whatsappbe.dto.product.ProductResponse;
import com.sitegenius.whatsappbe.entity.ProductMedia;
import com.sitegenius.whatsappbe.repository.ProductMediaRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Extra photos / videos per product (multi-tenant).
 *
 * Access is checked through ProductService.getProductById(...), which already
 * applies the organization rules (SUPER_ADMIN: any product, others: own
 * organization only). Every query here is also filtered by organization_id.
 */
@Service
public class ProductMediaService {

    public static final int MAX_IMAGES = 10;
    public static final int MAX_VIDEOS = 2;

    private final ProductService productService;
    private final ProductMediaRepository productMediaRepository;

    public ProductMediaService(
            ProductService productService,
            ProductMediaRepository productMediaRepository
    ) {
        this.productService = productService;
        this.productMediaRepository = productMediaRepository;
    }

    // =========================================================
    // ADMIN API
    // =========================================================

    @Transactional(readOnly = true)
    public List<ProductMediaItem> list(Long productId, Authentication authentication) {
        ProductResponse product = productService.getProductById(productId, authentication);
        return productMediaRepository
                .findByProductIdAndOrganizationIdOrderBySortOrderAscIdAsc(product.id(), product.organizationId())
                .stream()
                .map(ProductMediaService::toItem)
                .toList();
    }

    /**
     * Replaces the product's extra media with the given list, in that order.
     * An empty list removes all extra media. The main photo (image_url) is not touched.
     */
    @Transactional
    public List<ProductMediaItem> replace(
            Long productId,
            List<ProductMediaItem> items,
            Authentication authentication
    ) {
        ProductResponse product = productService.getProductById(productId, authentication);
        Long organizationId = product.organizationId();

        List<ProductMedia> rows = validate(items, organizationId, product.id());

        productMediaRepository.deleteForProduct(product.id(), organizationId);
        productMediaRepository.flush();
        productMediaRepository.saveAll(rows);

        return productMediaRepository
                .findByProductIdAndOrganizationIdOrderBySortOrderAscIdAsc(product.id(), organizationId)
                .stream()
                .map(ProductMediaService::toItem)
                .toList();
    }

    // =========================================================
    // INTERNAL (WhatsApp sending). No user, so caller passes the org.
    // =========================================================

    @Transactional(readOnly = true)
    public List<ProductMedia> mediaFor(Long organizationId, Long productId) {
        if (organizationId == null || productId == null) {
            return List.of();
        }
        return productMediaRepository
                .findByProductIdAndOrganizationIdOrderBySortOrderAscIdAsc(productId, organizationId);
    }

    // =========================================================
    // VALIDATION
    // =========================================================

    private List<ProductMedia> validate(List<ProductMediaItem> items, Long organizationId, Long productId) {
        List<ProductMedia> rows = new ArrayList<>();
        if (items == null) {
            return rows;
        }

        int images = 0;
        int videos = 0;

        for (ProductMediaItem item : items) {
            if (item == null) {
                continue;
            }

            String type = item.mediaType() == null ? "" : item.mediaType().trim().toUpperCase(Locale.ROOT);
            String url = item.url() == null ? "" : item.url().trim();

            if (!ProductMedia.TYPE_IMAGE.equals(type) && !ProductMedia.TYPE_VIDEO.equals(type)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mediaType must be IMAGE or VIDEO");
            }
            if (url.isEmpty() || url.length() > 1000 || !url.toLowerCase(Locale.ROOT).startsWith("https://")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Each media URL must be a public https:// link (max 1000 characters)");
            }

            String path = url.toLowerCase(Locale.ROOT).split("[?#]")[0];
            if (ProductMedia.TYPE_IMAGE.equals(type)) {
                if (!path.matches(".*\\.(jpe?g|png)$")) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "WhatsApp accepts JPG or PNG images only");
                }
                images++;
            } else {
                if (!path.matches(".*\\.(mp4|3gp)$")) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "WhatsApp accepts MP4 (or 3GP) videos only");
                }
                videos++;
            }

            ProductMedia row = new ProductMedia();
            row.setOrganizationId(organizationId);
            row.setProductId(productId);
            row.setMediaType(type);
            row.setUrl(url);
            row.setSortOrder(rows.size());
            rows.add(row);
        }

        if (images > MAX_IMAGES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A product can have at most " + MAX_IMAGES + " extra images");
        }
        if (videos > MAX_VIDEOS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A product can have at most " + MAX_VIDEOS + " videos");
        }
        return rows;
    }

    private static ProductMediaItem toItem(ProductMedia m) {
        return new ProductMediaItem(m.getId(), m.getMediaType(), m.getUrl(), m.getSortOrder());
    }
}
