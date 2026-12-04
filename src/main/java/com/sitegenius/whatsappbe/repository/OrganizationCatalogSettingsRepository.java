package com.sitegenius.whatsappbe.repository;

import com.sitegenius.whatsappbe.entity.OrganizationCatalogSettings;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface OrganizationCatalogSettingsRepository
        extends JpaRepository<OrganizationCatalogSettings, Long> {

    Optional<OrganizationCatalogSettings> findByOrganizationId(Long organizationId);
}
