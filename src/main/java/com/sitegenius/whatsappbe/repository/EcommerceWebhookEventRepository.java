package com.sitegenius.whatsappbe.repository;

import com.sitegenius.whatsappbe.entity.EcommerceWebhookEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EcommerceWebhookEventRepository extends JpaRepository<EcommerceWebhookEvent, Long> {

    boolean existsByIntegrationIdAndExternalEventId(Long integrationId, String externalEventId);

    List<EcommerceWebhookEvent> findTop20ByIntegrationIdAndOrganizationIdOrderByReceivedAtDesc(
            Long integrationId, Long organizationId);
}
