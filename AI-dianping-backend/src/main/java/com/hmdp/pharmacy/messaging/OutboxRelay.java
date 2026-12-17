package com.hmdp.pharmacy.messaging;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@ConditionalOnProperty(name = "app.pharmacy.seckill.enabled", havingValue = "true")
public class OutboxRelay {
    private final OutboxStore store;
    private final KafkaTemplate<String, String> kafka;
    private final String owner = "outbox-" + UUID.randomUUID();
    private final String requestTopic;
    private final String orderTopic;
    private final int batchSize;
    private final int maxRoundsPerRun;

    public OutboxRelay(OutboxStore store, KafkaTemplate<String, String> kafka,
                      @Value("${app.pharmacy.seckill.requested-topic:pharmacy-seckill-requested}") String requestTopic,
                      @Value("${app.pharmacy.seckill.order-topic:pharmacy-order-events}") String orderTopic,
                      @Value("${app.pharmacy.seckill.outbox-relay-batch-size:200}") int batchSize,
                      @Value("${app.pharmacy.seckill.outbox-relay-max-rounds:50}") int maxRoundsPerRun) {
        this.store = store;
        this.kafka = kafka;
        this.requestTopic = requestTopic;
        this.orderTopic = orderTopic;
        this.batchSize = Math.max(1, batchSize);
        this.maxRoundsPerRun = Math.max(1, maxRoundsPerRun);
    }

    /**
     * Drain the outbox in batches. Each batch is published inside a single Kafka
     * transaction and marked SENT with one UPDATE after the transaction commits,
     * so delivery stays at-least-once: a crash between commit and markSent causes
     * redelivery, which the idempotent consumer absorbs. Previously this relay
     * claimed 20 events per second and opened one Kafka transaction plus one
     * MySQL transaction per event, capping order creation at roughly 20/s
     * regardless of entry throughput (see docs/PERFORMANCE_BENCHMARK.md).
     */
    @Scheduled(fixedDelayString = "${app.pharmacy.seckill.outbox-relay-delay-ms:200}")
    public void relay() {
        for (int round = 0; round < maxRoundsPerRun; round++) {
            final List<OutboxStore.OutboxEvent> events;
            try {
                events = store.claim(batchSize, owner);
            } catch (RuntimeException ex) {
                log.error("领取药房 Outbox 事件失败", ex);
                return;
            }
            if (events.isEmpty()) {
                return;
            }
            List<OutboxStore.OutboxEvent> publishable = new ArrayList<>(events.size());
            for (OutboxStore.OutboxEvent event : events) {
                if (topicFor(event) == null) {
                    store.markFailed(event, owner,
                            new IllegalArgumentException("Unsupported Outbox event type: " + event.eventType()));
                } else {
                    publishable.add(event);
                }
            }
            if (!publishable.isEmpty()) {
                publishBatch(publishable);
            }
            if (events.size() < batchSize) {
                return;
            }
        }
    }

    private void publishBatch(List<OutboxStore.OutboxEvent> events) {
        try {
            kafka.executeInTransaction(operations -> {
                List<Future<?>> futures = new ArrayList<>(events.size());
                for (OutboxStore.OutboxEvent event : events) {
                    futures.add(operations.send(topicFor(event), event.aggregateId(), event.payload()));
                }
                for (Future<?> future : futures) {
                    try {
                        future.get(10, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while publishing Outbox batch", interrupted);
                    } catch (Exception sendFailure) {
                        throw new IllegalStateException("Failed to publish Outbox batch", sendFailure);
                    }
                }
                return null;
            });
            store.markSentBatch(events.stream().map(OutboxStore.OutboxEvent::id).toList(), owner);
        } catch (Exception ex) {
            log.error("Outbox 批量发送失败 batchSize={}", events.size(), ex);
            for (OutboxStore.OutboxEvent event : events) {
                store.markFailed(event, owner, ex);
            }
        }
    }

    private String topicFor(OutboxStore.OutboxEvent event) {
        return switch (event.eventType()) {
            case "pharmacy.seckill.requested.v1" -> requestTopic;
            case "pharmacy.order.cancelled.v1" -> orderTopic;
            default -> null;
        };
    }
}
