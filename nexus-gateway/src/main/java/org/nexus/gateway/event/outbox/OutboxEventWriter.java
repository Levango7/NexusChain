package org.nexus.gateway.event.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.nexus.gateway.event.sourcing.EventStore;
import org.nexus.gateway.event.sourcing.PaymentEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * outbox 写入器：把发布失败的事件落成一条 {@link OutboxEventStatus#PENDING} 记录。
 *
 * <p>独立事务（{@code REQUIRES_NEW}）是核心语义：调用方业务事务若因事件发布失败而回滚，
 * 补偿记录仍已独立提交，不会随之丢失。
 */
@Component
public class OutboxEventWriter {

    private static final Logger log = LoggerFactory.getLogger(OutboxEventWriter.class);

    private static final String AGGREGATE_TYPE = "PAYMENT";


    private final OutboxEventRepository repository;
    private final OutboxMetrics metrics;
    private final ObjectMapper objectMapper;

    public OutboxEventWriter(OutboxEventRepository repository, OutboxMetrics metrics) {
        this.repository = repository;
        this.metrics = metrics;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
    }

    /**
     * 幂等写入 outbox。
     *
     * @param event 发布失败的事件
     * @throws EventStore.EventStoreException 序列化或落库失败（此时调用方应把失败上抛）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void write(PaymentEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        String payload = serialize(event);
        LocalDateTime now = LocalDateTime.now();

        int inserted = repository.insertIgnore(
                event.getAggregateId(),
                AGGREGATE_TYPE,
                event.getEventType(),
                event.getVersion(),
                payload,
                OutboxEventStatus.PENDING.name(),
                0,
                now,
                null,
                now,
                null,
                0L);

        if (inserted > 0) {
            metrics.enqueued(event.getEventType());
        } else {
            log.debug("Outbox 幂等丢弃重复事件: aggregateId={}, version={}, eventType={}",
                    event.getAggregateId(), event.getVersion(), event.getEventType());
        }
    }

    private String serialize(PaymentEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new EventStore.EventStoreException("Failed to serialize event for outbox: " + event, e);
        }
    }

}