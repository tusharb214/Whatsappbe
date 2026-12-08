package com.sitegenius.whatsappbe.repository;

import com.sitegenius.whatsappbe.entity.EcommerceIntegration;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EcommerceIntegrationRepository extends JpaRepository<EcommerceIntegration, Long> {

    Optional<EcommerceIntegration> findByIntegrationKey(String integrationKey);

    Optional<EcommerceIntegration> findByIdAndOrganizationId(Long id, Long organizationId);

    List<EcommerceIntegration> findByOrganizationIdOrderByCreatedAtDesc(Long organizationId);

    Optional<EcommerceIntegration> findFirstByPlatformAndStoreUrlAndStatus(
            String platform, String storeUrl, String status);
}
