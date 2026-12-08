-- =====================================================================
-- Product media (multiple photos / videos per product) - MIGRATION
-- Adds ONE new table. Does not change or touch any existing table or row.
-- Safe to run twice (IF NOT EXISTS).
--
-- products.image_url stays the MAIN photo (first carousel card).
-- product_media holds the EXTRA photos / videos, in sort_order.
-- =====================================================================

CREATE TABLE IF NOT EXISTS `product_media` (
  `id`              BIGINT        NOT NULL AUTO_INCREMENT,
  `organization_id` BIGINT        NOT NULL,
  `product_id`      BIGINT        NOT NULL,
  `media_type`      VARCHAR(10)   COLLATE utf8mb4_unicode_ci NOT NULL,
  `url`             VARCHAR(1000) COLLATE utf8mb4_unicode_ci NOT NULL,
  `sort_order`      INT           NOT NULL DEFAULT 0,
  `created_at`      DATETIME(6)   NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_product_media_product_sort` (`product_id`, `sort_order`),
  KEY `idx_product_media_org` (`organization_id`),
  CONSTRAINT `fk_product_media_product`
    FOREIGN KEY (`product_id`) REFERENCES `products` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_product_media_org`
    FOREIGN KEY (`organization_id`) REFERENCES `organizations` (`id`),
  CONSTRAINT `chk_product_media_type`
    CHECK (`media_type` IN ('IMAGE', 'VIDEO'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
