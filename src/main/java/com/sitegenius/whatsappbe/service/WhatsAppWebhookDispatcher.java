package com.sitegenius.whatsappbe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lets the webhook endpoint answer Meta right away and process the event
 * in the background.
 *
 * Meta waits for our HTTP 200. Before this class, the whole flow (several
 * calls to Meta, image uploads, DB writes) ran before we answered, so slow
 * replies made Meta retry and queue later messages.
 *
 * Ordering: events for the same customer (or the same business number for
 * status-only events) always go to the same single-thread lane, so one
 * customer's messages are handled in the order they arrive. Different
 * customers and different organizations run in parallel.
 *
 * Overload: each lane queues up to QUEUE_PER_LANE events. If a lane is full,
 * the event is processed on the request thread (the old behaviour), so
 * nothing is dropped.
 */
@Component
public class WhatsAppWebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppWebhookDispatcher.class);

    private static final int LANES = 8;
    private static final int QUEUE_PER_LANE = 500;

    private final WhatsAppWebhookService webhookService;
    private final ObjectMapper objectMapper;
    private final ThreadPoolExecutor[] lanes = new ThreadPoolExecutor[LANES];

    public WhatsAppWebhookDispatcher(WhatsAppWebhookService webhookService,
                                     ObjectMapper objectMapper) {
        this.webhookService = webhookService;
        this.objectMapper = objectMapper;

        for (int i = 0; i < LANES; i++) {
            final int laneNo = i;
            AtomicInteger threadNo = new AtomicInteger();
            lanes[i] = new ThreadPoolExecutor(
                    1, 1, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(QUEUE_PER_LANE),
                    runnable -> {
                        Thread t = new Thread(runnable,
                                "wa-webhook-" + laneNo + "-" + threadNo.incrementAndGet());
                        t.setDaemon(false);
                        return t;
                    },
                    new ThreadPoolExecutor.CallerRunsPolicy());
        }
    }

    public void dispatch(String payload) {
        int lane = Math.floorMod(routingKey(payload).hashCode(), LANES);
        lanes[lane].execute(() -> {
            try {
                webhookService.processWebhook(payload);
            } catch (Exception e) {
                log.error("WhatsApp webhook processing failed: {}", e.getMessage(), e);
            }
        });
    }

    /** Customer number if present, else the business phone_number_id. */
    private String routingKey(String payload) {
        try {
            JsonNode value = objectMapper.readTree(payload)
                    .path("entry").path(0).path("changes").path(0).path("value");

            String from = value.path("messages").path(0).path("from").asText("");
            if (!from.isBlank()) {
                return from;
            }
            String recipient = value.path("statuses").path(0).path("recipient_id").asText("");
            if (!recipient.isBlank()) {
                return recipient;
            }
            return value.path("metadata").path("phone_number_id").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    /** On restart, finish what is already queued (up to 20 seconds). */
    @PreDestroy
    public void shutdown() {
        for (ThreadPoolExecutor lane : lanes) {
            lane.shutdown();
        }
        for (ThreadPoolExecutor lane : lanes) {
            try {
                if (!lane.awaitTermination(20, TimeUnit.SECONDS)) {
                    log.warn("Webhook lane still busy at shutdown; {} event(s) not processed",
                            lane.getQueue().size());
                    lane.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                lane.shutdownNow();
            }
        }
    }
}
