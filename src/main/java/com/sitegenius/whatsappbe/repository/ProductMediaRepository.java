package com.sitegenius.whatsappbe.repository;

import com.sitegenius.whatsappbe.entity.ProductMedia;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ProductMediaRepository extends JpaRepository<ProductMedia, Long> {

    List<ProductMedia> findByProductIdAndOrganizationIdOrderBySortOrderAscIdAsc(
            Long productId,
            Long organizationId
    );

    @Modifying
    @Query("DELETE FROM ProductMedia m WHERE m.productId = :productId AND m.organizationId = :organizationId")
    int deleteForProduct(
            @Param("productId") Long productId,
            @Param("organizationId") Long organizationId
    );
}
