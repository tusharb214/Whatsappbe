package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitegenius.whatsappbe.entity.Contact;
import com.sitegenius.whatsappbe.entity.Conversation;
import com.sitegenius.whatsappbe.entity.Message;
import com.sitegenius.whatsappbe.entity.Organization;
import com.sitegenius.whatsappbe.entity.WhatsAppNumber;
import com.sitegenius.whatsappbe.repository.ContactRepository;
import com.sitegenius.whatsappbe.repository.ConversationRepository;
import com.sitegenius.whatsappbe.repository.MessageRepository;
import com.sitegenius.whatsappbe.repository.WhatsAppNumberRepository;
import com.sitegenius.whatsappbe.service.FlowExecutionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Optional;
import java.time.LocalDateTime;

@Service
public class WhatsAppWebhookService {

    private final ObjectMapper objectMapper;
    private final WhatsAppNumberRepository whatsAppNumberRepository;
    private final ContactRepository contactRepository;
    private final ConversationRepository conversationRepository;
    private final FlowExecutionService flowExecutionService;
    private final MessageRepository messageRepository;
    private final OrderingService orderingService;
    private final SubscriptionFlowService subscriptionFlowService;
    private final AccessControlService accessControlService;
    private final WalletService walletService;
    private final WhatsAppTemplateService templateService;
    private final MarketingConsentService marketingConsentService;
    private final WhatsAppCloudApiService whatsAppCloudApiService;
    private final CampaignService campaignService;
    private final AppointmentBotService appointmentBotService;

    public WhatsAppWebhookService(
            ObjectMapper objectMapper,
            WhatsAppNumberRepository whatsAppNumberRepository,
            ContactRepository contactRepository,
            ConversationRepository conversationRepository,
            FlowExecutionService flowExecutionService,
            MessageRepository messageRepository,
            OrderingService orderingService,
            SubscriptionFlowService subscriptionFlowService,
            AccessControlService accessControlService,
            WalletService walletService,
            WhatsAppTemplateService templateService,
            MarketingConsentService marketingConsentService,
            WhatsAppCloudApiService whatsAppCloudApiService,
            CampaignService campaignService,
            AppointmentBotService appointmentBotService) {

        this.objectMapper = objectMapper;
        this.whatsAppNumberRepository = whatsAppNumberRepository;
        this.contactRepository = contactRepository;
        this.conversationRepository = conversationRepository;
        this.flowExecutionService = flowExecutionService;
        this.messageRepository = messageRepository;
        this.orderingService = orderingService;
        this.subscriptionFlowService = subscriptionFlowService;
        this.accessControlService = accessControlService;
        this.walletService = walletService;
        this.templateService = templateService;
        this.marketingConsentService = marketingConsentService;
        this.whatsAppCloudApiService = whatsAppCloudApiService;
        this.campaignService = campaignService;
        this.appointmentBotService = appointmentBotService;
    }

    // =========================================================
    // PROCESS WHATSAPP WEBHOOK
    // =========================================================

    @Transactional
    public void processWebhook(String payload) {

        try {

            JsonNode root = objectMapper.readTree(payload);

            JsonNode entries = root.path("entry");

            if (!entries.isArray()) {
                return;
            }

            for (JsonNode entry : entries) {

                JsonNode changes = entry.path("changes");

                if (!changes.isArray()) {
                    continue;
                }

                for (JsonNode change : changes) {

                    JsonNode value = change.path("value");

                    // Template approved / rejected / paused (no phone number in this event;
                    // entry.id is the WhatsApp Business Account id).
                    if ("message_template_status_update".equals(change.path("field").asText())) {
                        try {
                            templateService.applyStatusUpdate(entry.path("id").asText(""), value);
                        } catch (Exception templateError) {
                            System.out.println("Template status update failed: " + templateError.getMessage());
                        }
                        continue;
                    }

                    JsonNode metadata = value.path("metadata");

                    String phoneNumberId =
                            metadata
                                    .path("phone_number_id")
                                    .asText(null);

                    if (phoneNumberId == null) {
                        continue;
                    }

                    WhatsAppNumber whatsAppNumber =
                            whatsAppNumberRepository
                                    .findByPhoneNumberId(phoneNumberId)
                                    .orElse(null);

                    if (whatsAppNumber == null) {

                        System.out.println(
                                "WhatsApp Number not found for phoneNumberId: "
                                        + phoneNumberId
                        );

                        continue;
                    }

                    Organization organization =
                            whatsAppNumber.getOrganization();
                    JsonNode statuses =
                            value.path("statuses");

                    if (statuses.isArray()) {

                        for (JsonNode status : statuses) {

                            processStatus(
                                    status,
                                    organization
                            );
                        }
                    }

                    JsonNode messages =
                            value.path("messages");

                    if (!messages.isArray()) {
                        continue;
                    }

                    for (JsonNode whatsappMessage : messages) {

                        processMessage(
                                whatsappMessage,
                                value,
                                organization
                        );
                    }
                }
            }

        } catch (Exception exception) {

            System.out.println(
                    "WhatsApp webhook processing failed: "
                            + exception.getMessage()
            );

            throw new RuntimeException(
                    "Failed to process WhatsApp webhook",
                    exception
            );
        }
    }


    // =========================================================
    // PROCESS SINGLE MESSAGE
    // =========================================================

    private void processMessage(
            JsonNode whatsappMessage,
            JsonNode value,
            Organization organization) {

        String from =
                whatsappMessage
                        .path("from")
                        .asText(null);

        String whatsappMessageId =
                whatsappMessage
                        .path("id")
                        .asText(null);

        String messageType =
                whatsappMessage
                        .path("type")
                        .asText("TEXT");

        if (from == null || whatsappMessageId == null) {
            return;
        }

        // =====================================================
        // PREVENT DUPLICATE MESSAGE
        // =====================================================

        if (messageRepository
                .findByWhatsappMessageId(whatsappMessageId)
                .isPresent()) {

            System.out.println(
                    "Duplicate WhatsApp message ignored: "
                            + whatsappMessageId
            );

            return;
        }

        // =====================================================
        // NORMALIZE CUSTOMER PHONE NUMBER
        // =====================================================

        String normalizedPhoneNumber =
                normalizePhoneNumber(from);

        if (normalizedPhoneNumber == null
                || normalizedPhoneNumber.isBlank()) {

            System.out.println(
                    "Invalid WhatsApp phone number: "
                            + from
            );

            return;
        }

        // =====================================================
        // EXTRACT MESSAGE TEXT
        // =====================================================

        String messageText =
                extractMessageText(
                        whatsappMessage,
                        messageType
                );

        // =====================================================
        // GET WHATSAPP PROFILE NAME
        // =====================================================

        JsonNode contacts =
                value.path("contacts");

        String profileName = null;

        if (contacts.isArray()
                && !contacts.isEmpty()) {

            JsonNode firstContact =
                    contacts.get(0);

            profileName =
                    firstContact
                            .path("profile")
                            .path("name")
                            .asText(null);
        }

        final String finalProfileName =
                profileName;

        // =====================================================
        // FIND OR CREATE CONTACT
        // =====================================================

        Contact contact =
                contactRepository
                        .findByOrganizationIdAndPhoneNumber(
                                organization.getId(),
                                normalizedPhoneNumber
                        )
                        .orElseGet(() ->
                                createContact(
                                        organization,
                                        normalizedPhoneNumber,
                                        finalProfileName
                                )
                        );

        // =====================================================
        // UPDATE WHATSAPP PROFILE NAME
        // =====================================================

        if (profileName != null
                && !profileName.isBlank()) {

            contact.setProfileName(profileName);

            if (contact.getName() == null
                    || contact.getName().isBlank()
                    || contact.getName()
                    .equals(contact.getPhoneNumber())) {

                contact.setName(profileName);
            }

            contactRepository.save(contact);
        }

        // =====================================================
        // FIND OR CREATE CONVERSATION
        // =====================================================

        Conversation conversation =
                conversationRepository
                        .findByOrganizationIdAndContactId(
                                organization.getId(),
                                contact.getId()
                        )
                        .orElseGet(() ->
                                createConversation(
                                        organization,
                                        contact
                                )
                        );

        // =====================================================
        // CREATE MESSAGE
        // =====================================================

        Message message = new Message();

        message.setOrganization(organization);

        message.setConversation(conversation);

        message.setDirection("INCOMING");

        message.setMessageType(
                messageType.toUpperCase()
        );

        message.setMessageText(messageText);

        message.setWhatsappMessageId(
                whatsappMessageId
        );

        messageRepository.save(message);

        // =====================================================
        // UPDATE CONVERSATION LAST MESSAGE TIME
        // =====================================================

        conversation.setLastMessageAt(
                LocalDateTime.now()
        );

        conversationRepository.save(conversation);


        // =====================================================
        // MARKETING CONSENT: STOP / START keywords and the
        // opt-out button. Handled here; no automation runs.
        // =====================================================
        MarketingConsentService.Action consentAction = MarketingConsentService.Action.NONE;
        try {
            consentAction = marketingConsentService.handleIncoming(
                    organization.getId(), contact.getId(), messageType, whatsappMessage, messageText, whatsappMessageId);
        } catch (Exception consentError) {
            System.out.println("Consent handling failed: " + consentError.getMessage());
        }
        if (consentAction != MarketingConsentService.Action.NONE) {
            String reply = marketingConsentService.replyFor(consentAction);
            if (reply != null) {
                try {
                    whatsAppCloudApiService.sendTextMessage(organization.getId(), from, reply);
                } catch (Exception replyError) {
                    System.out.println("Consent confirmation not sent: " + replyError.getMessage());
                }
            }
            System.out.println("Marketing consent " + consentAction + " for contact " + contact.getId());
            return;
        }

        // =========================================================
// FLOW AUTOMATION
// =========================================================

        try {

            String flowInput = messageText;
            if ("interactive".equalsIgnoreCase(messageType)) {
                String replyId = whatsappMessage.path("interactive").path("button_reply").path("id").asText("");
                if (replyId.isBlank()) {
                    replyId = whatsappMessage.path("interactive").path("list_reply").path("id").asText("");
                }
                if (!replyId.isBlank()) {
                    flowInput = replyId;
                }
            } else if ("button".equalsIgnoreCase(messageType)) {
                // Some quick-reply taps arrive as type "button" with a payload
                String payload = whatsappMessage.path("button").path("payload").asText("");
                if (payload.startsWith("ord:") || payload.startsWith("apt:")) {
                    flowInput = payload;
                }
            }

            Long orgId = organization.getId();

            // Super admin control: suspended organization = message is saved, no automation.
            // A feature turned OFF for the organization (covering these API paths) stops its automation too.
            if (accessControlService.isOrganizationBlocked(orgId)) {
                System.out.println("Automation skipped: organization " + orgId + " is suspended");
            } else {
                // Appointment booking (keywords + "apt:" replies), only when the
                // organization has the Appointments feature.
                boolean handledByOrdering = accessControlService.isPathAllowed(orgId, "/api/appointments")
                        && appointmentBotService.handle(orgId, contact.getId(),
                                contact.getName() == null || contact.getName().equals(from) ? null : contact.getName(),
                                from, flowInput);

                if (!handledByOrdering && accessControlService.isPathAllowed(orgId, "/api/orders")) {
                    handledByOrdering = orderingService.handle(orgId, contact, conversation, from, flowInput);
                }

                if (!handledByOrdering
                        && accessControlService.isPathAllowed(orgId, "/api/subscription-plans")) {
                    handledByOrdering = subscriptionFlowService.handle(orgId, from, flowInput);
                }

                if (!handledByOrdering
                        && accessControlService.isPathAllowed(orgId, "/api/flows")) {
                    flowExecutionService.processIncomingMessage(
                            orgId,
                            from,
                            flowInput,
                            messageType
                    );
                }
            }

        } catch (Exception exception) {

            System.err.println(
                    "Flow execution failed: "
                            + exception.getMessage()
            );
        }

        // =====================================================
        // LOG
        // =====================================================

        System.out.println(
                "WhatsApp message saved successfully. "
                        + "Contact ID: "
                        + contact.getId()
                        + ", Conversation ID: "
                        + conversation.getId()
                        + ", Message ID: "
                        + message.getId()
        );
    }

    // =========================================================
// PROCESS WHATSAPP DELIVERY STATUS
// =========================================================

    private void processStatus(
            JsonNode status,
            Organization organization) {

        String whatsappMessageId =
                status
                        .path("id")
                        .asText(null);

        String deliveryStatus =
                status
                        .path("status")
                        .asText(null);

        if (whatsappMessageId == null ||
                whatsappMessageId.isBlank()) {

            return;
        }

        if (deliveryStatus == null ||
                deliveryStatus.isBlank()) {

            return;
        }

        String normalizedStatus =
                deliveryStatus.toUpperCase();

        // Wallet: deduct the rate-card price once per billable, delivered
        // message. Never blocks status handling if it fails.
        try {
            walletService.chargeForStatus(organization.getId(), status);
        } catch (Exception walletError) {
            System.out.println("Wallet charge failed for " + whatsappMessageId + ": " + walletError.getMessage());
        }

        // Campaign recipient: sent / delivered / read / failed (+ opt-out on Meta 131050)
        try {
            campaignService.applyStatus(organization.getId(), status);
        } catch (Exception campaignError) {
            System.out.println("Campaign status update failed for " + whatsappMessageId + ": " + campaignError.getMessage());
        }

        // Log Meta's reason for failed deliveries (error code, title,
        // details). No tokens or message content are logged.
        if ("FAILED".equals(normalizedStatus)) {
            System.out.println(
                    "WhatsApp delivery FAILED for "
                            + whatsappMessageId
                            + " to "
                            + maskRecipient(status.path("recipient_id").asText(""))
                            + ": "
                            + status.path("errors").toString()
            );
        }

        switch (normalizedStatus) {

            case "SENT":
                break;

            case "DELIVERED":
                break;

            case "READ":
                break;

            case "FAILED":
                break;

            default:
                return;
        }

        Optional<Message> messageOptional =
                messageRepository
                        .findByWhatsappMessageIdAndOrganizationId(
                                whatsappMessageId,
                                organization.getId()
                        );

        if (messageOptional.isEmpty()) {

            System.out.println(
                    "Message not found for WhatsApp status: "
                            + whatsappMessageId
                            + " (status " + normalizedStatus + ")"
            );

            return;
        }

        Message message =
                messageOptional.get();

        message.setDeliveryStatus(
                normalizedStatus
        );

        messageRepository.save(message);

        System.out.println(
                "WhatsApp delivery status updated: "
                        + whatsappMessageId
                        + " -> "
                        + normalizedStatus
        );
    }

    // =========================================================
    // CREATE CONTACT
    // =========================================================

    private Contact createContact(
            Organization organization,
            String phoneNumber,
            String profileName) {

        Contact contact = new Contact();

        contact.setOrganization(organization);

        contact.setPhoneNumber(
                phoneNumber
        );

        if (profileName != null
                && !profileName.isBlank()) {

            contact.setName(profileName);

            contact.setProfileName(profileName);

        } else {

            contact.setName(phoneNumber);
        }

        contact.setStatus("ACTIVE");

        return contactRepository.save(contact);
    }

    // =========================================================
    // CREATE CONVERSATION
    // =========================================================

    private Conversation createConversation(
            Organization organization,
            Contact contact) {

        Conversation conversation =
                new Conversation();

        conversation.setOrganization(
                organization
        );

        conversation.setContact(
                contact
        );

        conversation.setStatus("OPEN");

        conversation.setLastMessageAt(
                LocalDateTime.now()
        );

        return conversationRepository.save(
                conversation
        );
    }

    // =========================================================
    // EXTRACT MESSAGE TEXT
    // =========================================================

    private String extractMessageText(
            JsonNode message,
            String messageType) {

        if ("text".equalsIgnoreCase(messageType)) {
            String text = message.path("text").path("body").asText(null);
            if (text != null) {
                return text;
            }
        }

        if ("interactive".equalsIgnoreCase(messageType)) {
            JsonNode interactive = message.path("interactive");

            String listReplyId = interactive
                    .path("list_reply")
                    .path("id")
                    .asText(null);

            if (listReplyId != null && !listReplyId.isBlank()) {
                return listReplyId;
            }

            String listReplyTitle = interactive
                    .path("list_reply")
                    .path("title")
                    .asText(null);

            if (listReplyTitle != null && !listReplyTitle.isBlank()) {
                return listReplyTitle;
            }

            String buttonReplyId = interactive
                    .path("button_reply")
                    .path("id")
                    .asText(null);

            if (buttonReplyId != null && !buttonReplyId.isBlank()) {
                return buttonReplyId;
            }

            String buttonReplyTitle = interactive
                    .path("button_reply")
                    .path("title")
                    .asText(null);

            if (buttonReplyTitle != null && !buttonReplyTitle.isBlank()) {
                return buttonReplyTitle;
            }
        }

        // Meta tells us the customer did something but sends no content.
        if ("system".equalsIgnoreCase(messageType)) {
            JsonNode system = message.path("system");
            String body = system.path("body").asText("");
            if (!body.isBlank()) {
                return "[System] " + body;
            }
            String kind = system.path("type").asText("");
            if ("customer_changed_number".equalsIgnoreCase(kind)) {
                String newId = system.path("new_wa_id").asText(system.path("wa_id").asText(""));
                return "[System] Customer changed their WhatsApp number" + (newId.isBlank() ? "" : " to +" + newId);
            }
            if ("customer_identity_changed".equalsIgnoreCase(kind)) {
                return "[System] Customer's security code changed (new phone or WhatsApp reinstalled)";
            }
            return "[System] WhatsApp system notice" + (kind.isBlank() ? "" : " (" + kind + ")");
        }

        if ("unsupported".equalsIgnoreCase(messageType)) {
            JsonNode err = message.path("errors").path(0);
            String details = err.path("error_data").path("details").asText(err.path("title").asText(""));
            String code = err.path("code").asText("");
            System.out.println("Unsupported WhatsApp message " + message.path("id").asText("")
                    + (code.isBlank() ? "" : " code " + code) + (details.isBlank() ? "" : ": " + details));
            return "[Not supported] The customer sent something WhatsApp does not pass to business apps "
                    + "(for example a poll, view-once photo, video note, or an edited/deleted message). "
                    + "Ask them to send it as text or a normal photo."
                    + (details.isBlank() || details.toLowerCase().contains("not supported") ? "" : " Meta: " + details);
        }

        if ("reaction".equalsIgnoreCase(messageType)) {
            String emoji = message.path("reaction").path("emoji").asText("");
            return emoji.isBlank() ? "[Reaction removed]" : "[Reacted " + emoji + "]";
        }

        if ("location".equalsIgnoreCase(messageType)) {
            JsonNode loc = message.path("location");
            String place = (loc.path("name").asText("") + " " + loc.path("address").asText("")).trim();
            return "[Location] " + (place.isBlank() ? "" : place + " ")
                    + "https://maps.google.com/?q=" + loc.path("latitude").asText("") + "," + loc.path("longitude").asText("");
        }

        if ("contacts".equalsIgnoreCase(messageType)) {
            JsonNode c = message.path("contacts").path(0);
            String name = c.path("name").path("formatted_name").asText("");
            String phone = c.path("phones").path(0).path("phone").asText("");
            return "[Contact] " + (name + " " + phone).trim();
        }

        return "[" + messageType.toUpperCase() + " MESSAGE]";
    }

    // =========================================================
    // NORMALIZE PHONE NUMBER
    // =========================================================

    private String normalizePhoneNumber(
            String phoneNumber) {

        if (phoneNumber == null
                || phoneNumber.isBlank()) {

            return null;
        }

        /*
         * Removes:
         *
         * +
         * spaces
         * -
         * brackets
         * other special characters
         *
         * Examples:
         *
         * +919876543210
         * 919876543210
         * +91 9876543210
         * +91-9876543210
         *
         * Result:
         *
         * 919876543210
         */

        return phoneNumber.replaceAll(
                "[^0-9]",
                ""
        );
    }

    /** e.g. 919876543210 -> 91******3210 (never log full customer numbers) */
    private static String maskRecipient(String phone) {
        if (phone == null || phone.length() < 6) {
            return "****";
        }
        return phone.substring(0, 2)
                + "*".repeat(phone.length() - 6)
                + phone.substring(phone.length() - 4);
    }
}
