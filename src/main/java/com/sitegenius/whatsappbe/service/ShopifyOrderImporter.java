package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.sitegenius.whatsappbe.entity.Contact;
import com.sitegenius.whatsappbe.entity.Conversation;
import com.sitegenius.whatsappbe.entity.EcommerceIntegration;
import com.sitegenius.whatsappbe.entity.Order;
import com.sitegenius.whatsappbe.entity.OrderItem;
import com.sitegenius.whatsappbe.repository.ContactRepository;
import com.sitegenius.whatsappbe.repository.ConversationRepository;
import com.sitegenius.whatsappbe.repository.OrderRepository;
import com.sitegenius.whatsappbe.repository.OrganizationRepository;
import com.sitegenius.whatsappbe.util.PhoneNumberUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Turns Shopify order / fulfillment webhooks into our Contact, Conversation and Order.
 *
 * Consent: a Shopify order NEVER changes WhatsApp marketing consent
 * (buyer_accepts_marketing / email / SMS consent are ignored on purpose).
 *
 * Shopify orders are marked as "already notified" so OrderStatusNotifier never sends
 * them free-form messages; Shopify notifications use approved templates (Phase 3b).
 */
@Slf4j
@Service
public class ShopifyOrderImporter {

    public static final String SOURCE = "SHOPIFY";

    private static final Map<Order.OrderStatus, Integer> RANK = Map.of(
            Order.OrderStatus.NEW, 0,
            Order.OrderStatus.CONFIRMED, 1,
            Order.OrderStatus.PROCESSING, 2,
            Order.OrderStatus.READY, 3,
            Order.OrderStatus.SHIPPED, 4,
            Order.OrderStatus.OUT_FOR_DELIVERY, 5,
            Order.OrderStatus.DELIVERED, 6,
            Order.OrderStatus.CANCELLED, 7
    );

    private final ContactRepository contactRepository;
    private final ConversationRepository conversationRepository;
    private final OrderRepository orderRepository;
    private final OrganizationRepository organizationRepository;

    public ShopifyOrderImporter(
            ContactRepository contactRepository,
            ConversationRepository conversationRepository,
            OrderRepository orderRepository,
            OrganizationRepository organizationRepository
    ) {
        this.contactRepository = contactRepository;
        this.conversationRepository = conversationRepository;
        this.orderRepository = orderRepository;
        this.organizationRepository = organizationRepository;
    }

    /**
     * @return null when processed, otherwise the reason it was ignored
     */
    @Transactional
    public String handle(EcommerceIntegration integration, String topic, JsonNode payload) {
        String t = topic == null ? "" : topic.trim().toLowerCase();
        return switch (t) {
            case "orders/create", "orders/updated", "orders/cancelled", "orders/paid", "orders/fulfilled" ->
                    importOrder(integration, payload);
            case "fulfillments/create", "fulfillments/update" -> applyFulfillment(integration, payload);
            default -> "Topic not handled: " + topic;
        };
    }

    // =========================================================
    // ORDER
    // =========================================================

    private String importOrder(EcommerceIntegration integration, JsonNode o) {
        Long orgId = integration.getOrganizationId();
        String externalId = o.path("id").asText("");
        if (externalId.isBlank()) {
            return "Order payload has no id";
        }

        String phone = PhoneNumberUtil.normalize(firstPhone(o), integration.getDefaultCountryCode());
        if (phone == null) {
            return "Order " + o.path("name").asText(externalId) + " has no valid phone number";
        }

        Order order = orderRepository
                .findByOrganizationIdAndIntegrationIdAndExternalOrderId(orgId, integration.getId(), externalId)
                .orElse(null);
        boolean isNew = order == null;

        Contact contact = findOrCreateContact(orgId, phone, customerName(o), o.path("email").asText(null));
        Conversation conversation = findOrCreateConversation(contact);

        if (isNew) {
            order = new Order();
            order.setItems(new ArrayList<>());
            order.setOrganizationId(orgId);
            order.setIntegrationId(integration.getId());
            order.setExternalOrderId(externalId);
            order.setSource(SOURCE);
            order.setOrderNumber(cut("SHP" + integration.getId() + "-"
                    + o.path("order_number").asText(externalId), 255));
            order.setStatus(Order.OrderStatus.NEW);
            order.setPaymentStatus(Order.PaymentStatus.PENDING);
        }

        order.setContactId(contact.getId());
        order.setConversationId(conversation.getId());
        order.setExternalOrderNumber(cut(o.path("name").asText(null), 100));
        order.setExternalStatus(cut(o.path("financial_status").asText("") + "/"
                + o.path("fulfillment_status").asText("unfulfilled"), 60));
        order.setCurrency(cut(o.path("currency").asText("INR"), 10));
        order.setSubtotal(money(o, "subtotal_price"));
        order.setTaxAmount(money(o, "total_tax"));
        order.setDiscountAmount(money(o, "total_discounts"));
        order.setTotalAmount(money(o, "total_price"));
        order.setCustomerName(cut(customerName(o), 255));
        order.setCustomerPhone(phone);
        order.setCustomerEmail(cut(o.path("email").asText(null), 255));
        order.setShippingAddress(cut(address(o.path("shipping_address")), 255));
        order.setPaymentMethod("SHOPIFY");
        order.setPaymentStatus(paymentStatus(o.path("financial_status").asText(""), order.getPaymentStatus()));

        Order.OrderStatus next = statusFromOrder(o);
        order.setStatus(advance(order.getStatus(), next));
        // Never let OrderStatusNotifier send free-form texts for store orders
        order.setLastNotifiedStatus(order.getStatus());

        replaceItems(order, o.path("line_items"), order.getCurrency());

        order = orderRepository.save(order);

        if (isNew) {
            contact.setTotalOrders((contact.getTotalOrders() == null ? 0 : contact.getTotalOrders()) + 1);
            BigDecimal spent = contact.getTotalSpent() == null ? BigDecimal.ZERO : contact.getTotalSpent();
            contact.setTotalSpent(spent.add(order.getTotalAmount()));
            LocalDateTime now = LocalDateTime.now();
            if (contact.getFirstOrderAt() == null) {
                contact.setFirstOrderAt(now);
            }
            contact.setLastOrderAt(now);
            contactRepository.save(contact);
        }
        return null;
    }

    // =========================================================
    // FULFILLMENT (shipped / out for delivery / delivered)
    // =========================================================

    private String applyFulfillment(EcommerceIntegration integration, JsonNode f) {
        String orderId = f.path("order_id").asText("");
        if (orderId.isBlank()) {
            return "Fulfillment has no order_id";
        }
        Order order = orderRepository
                .findByOrganizationIdAndIntegrationIdAndExternalOrderId(
                        integration.getOrganizationId(), integration.getId(), orderId)
                .orElse(null);
        if (order == null) {
            return "Order " + orderId + " not imported yet";
        }
        if ("cancelled".equalsIgnoreCase(f.path("status").asText(""))) {
            return "Fulfillment cancelled";
        }

        Order.OrderStatus next = switch (f.path("shipment_status").asText("").toLowerCase()) {
            case "delivered" -> Order.OrderStatus.DELIVERED;
            case "out_for_delivery" -> Order.OrderStatus.OUT_FOR_DELIVERY;
            default -> Order.OrderStatus.SHIPPED;
        };
        order.setStatus(advance(order.getStatus(), next));
        order.setLastNotifiedStatus(order.getStatus());
        orderRepository.save(order);
        return null;
    }

    // =========================================================
    // HELPERS
    // =========================================================

    private Contact findOrCreateContact(Long orgId, String phone, String name, String email) {
        Contact contact = contactRepository.findByOrganizationIdAndPhoneNumber(orgId, phone).orElse(null);
        if (contact != null) {
            if ((contact.getEmail() == null || contact.getEmail().isBlank()) && email != null && !email.isBlank()) {
                contact.setEmail(cut(email, 255));
                contact = contactRepository.save(contact);
            }
            return contact;
        }
        contact = new Contact();
        contact.setOrganization(organizationRepository.getReferenceById(orgId));
        contact.setPhoneNumber(phone);
        contact.setName(name == null || name.isBlank() ? phone : cut(name, 255));
        contact.setEmail(email == null || email.isBlank() ? null : cut(email, 255));
        contact.setStatus("ACTIVE");
        contact.setSource(SOURCE);
        // marketing status stays at its default (UNKNOWN): an order is not consent
        return contactRepository.save(contact);
    }

    private Conversation findOrCreateConversation(Contact contact) {
        Long orgId = contact.getOrganization().getId();
        Conversation conversation = conversationRepository
                .findByOrganizationIdAndContactId(orgId, contact.getId())
                .orElse(null);
        if (conversation != null) {
            return conversation;
        }
        conversation = new Conversation();
        conversation.setOrganization(contact.getOrganization());
        conversation.setContact(contact);
        conversation.setStatus("OPEN");
        return conversationRepository.save(conversation);
    }

    private void replaceItems(Order order, JsonNode lineItems, String currency) {
        if (order.getItems() == null) {
            order.setItems(new ArrayList<>());
        }
        List<OrderItem> current = new ArrayList<>(order.getItems());
        for (OrderItem item : current) {
            order.removeItem(item);
        }
        if (!lineItems.isArray()) {
            return;
        }
        for (JsonNode li : lineItems) {
            int qty = Math.max(1, li.path("quantity").asInt(1));
            BigDecimal unit = decimal(li.path("price").asText("0"));
            String title = li.path("title").asText("Item");
            String variant = li.path("variant_title").asText("");
            OrderItem item = new OrderItem();
            item.setProductName(cut(variant.isBlank() ? title : title + " - " + variant, 255));
            item.setSku(cut(li.path("sku").asText(null), 255));
            item.setQuantity(qty);
            item.setUnitPrice(unit);
            item.setTotalPrice(unit.multiply(BigDecimal.valueOf(qty)));
            item.setCurrency(currency);
            order.addItem(item);
        }
    }

    private static Order.OrderStatus statusFromOrder(JsonNode o) {
        if (!o.path("cancelled_at").isMissingNode() && !o.path("cancelled_at").isNull()
                && !o.path("cancelled_at").asText("").isBlank()) {
            return Order.OrderStatus.CANCELLED;
        }
        Order.OrderStatus best = null;
        for (JsonNode f : o.path("fulfillments")) {
            if ("cancelled".equalsIgnoreCase(f.path("status").asText(""))) {
                continue;
            }
            Order.OrderStatus s = switch (f.path("shipment_status").asText("").toLowerCase()) {
                case "delivered" -> Order.OrderStatus.DELIVERED;
                case "out_for_delivery" -> Order.OrderStatus.OUT_FOR_DELIVERY;
                default -> Order.OrderStatus.SHIPPED;
            };
            if (best == null || RANK.get(s) > RANK.get(best)) {
                best = s;
            }
        }
        if (best != null) {
            return best;
        }
        if ("fulfilled".equalsIgnoreCase(o.path("fulfillment_status").asText(""))) {
            return Order.OrderStatus.SHIPPED;
        }
        String financial = o.path("financial_status").asText("").toLowerCase();
        if (financial.equals("paid") || financial.equals("partially_paid") || financial.equals("authorized")) {
            return Order.OrderStatus.CONFIRMED;
        }
        return Order.OrderStatus.NEW;
    }

    /** Moves forward only (Shopify can resend older states); CANCELLED always applies. */
    private static Order.OrderStatus advance(Order.OrderStatus current, Order.OrderStatus next) {
        if (next == null) {
            return current;
        }
        if (current == null || next == Order.OrderStatus.CANCELLED) {
            return next;
        }
        if (current == Order.OrderStatus.CANCELLED) {
            return current;
        }
        return RANK.getOrDefault(next, 0) >= RANK.getOrDefault(current, 0) ? next : current;
    }

    private static Order.PaymentStatus paymentStatus(String financial, Order.PaymentStatus current) {
        return switch (financial == null ? "" : financial.toLowerCase()) {
            case "paid", "partially_paid" -> Order.PaymentStatus.PAID;
            case "refunded", "partially_refunded" -> Order.PaymentStatus.REFUNDED;
            case "voided" -> Order.PaymentStatus.FAILED;
            case "pending", "authorized" -> Order.PaymentStatus.PENDING;
            default -> current == null ? Order.PaymentStatus.PENDING : current;
        };
    }

    private static String firstPhone(JsonNode o) {
        String[] candidates = {
                o.path("phone").asText(""),
                o.path("shipping_address").path("phone").asText(""),
                o.path("billing_address").path("phone").asText(""),
                o.path("customer").path("phone").asText(""),
                o.path("customer").path("default_address").path("phone").asText("")
        };
        for (String c : candidates) {
            if (c != null && !c.isBlank() && !"null".equals(c)) {
                return c;
            }
        }
        return null;
    }

    private static String customerName(JsonNode o) {
        JsonNode c = o.path("customer");
        String name = (c.path("first_name").asText("") + " " + c.path("last_name").asText("")).trim();
        if (name.isBlank() || name.equals("null null")) {
            name = o.path("shipping_address").path("name").asText("").trim();
        }
        if (name.isBlank()) {
            name = o.path("billing_address").path("name").asText("").trim();
        }
        return name.isBlank() ? null : name;
    }

    private static String address(JsonNode a) {
        if (a == null || a.isMissingNode() || a.isNull()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String key : new String[]{"address1", "address2", "city", "province", "zip", "country"}) {
            String v = a.path(key).asText("");
            if (!v.isBlank() && !"null".equals(v)) {
                parts.add(v.trim());
            }
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static BigDecimal money(JsonNode o, String field) {
        return decimal(o.path(field).asText("0"));
    }

    private static BigDecimal decimal(String text) {
        try {
            return new BigDecimal(text == null || text.isBlank() ? "0" : text.trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
