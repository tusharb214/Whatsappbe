package com.sitegenius.whatsappbe.dto.product;

/**
 * One extra photo or video of a product.
 *
 * Request (PUT): send mediaType + url, in the order they should appear.
 *                id and sortOrder are ignored on input.
 * Response (GET): all four fields.
 */
public record ProductMediaItem(

        Long id,

        /* IMAGE or VIDEO */
        String mediaType,

        String url,

        Integer sortOrder

) {
}
