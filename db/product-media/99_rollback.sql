-- =====================================================================
-- Product media - ROLLBACK
-- DESTRUCTIVE: deletes the product_media table and every extra
-- photo/video link saved in it. Products and their main image are NOT
-- affected. Run ONLY if you decide to remove this feature.
-- =====================================================================

DROP TABLE IF EXISTS `product_media`;
