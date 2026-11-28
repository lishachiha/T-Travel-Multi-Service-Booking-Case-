package com.team.orchestrator.orders;

import com.team.orchestrator.model.OrderStatus;
import com.team.orchestrator.model.StepType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrderRepository {

    public record OrderRecord(UUID id, String clientRequestId, OrderStatus status, String payload,
                              OffsetDateTime createdAt, OffsetDateTime decisionDeadline, String cancelReason) {}

    public record EventRecord(OffsetDateTime ts, String event) {}

    private static final String SELECT_ORDER = """
            SELECT id, client_request_id, status, payload::text AS payload, created_at,
                   decision_deadline, cancel_reason
            FROM orders
            """;

    private static final RowMapper<OrderRecord> ORDER_MAPPER = (rs, i) -> new OrderRecord(
            rs.getObject("id", UUID.class),
            rs.getString("client_request_id"),
            OrderStatus.valueOf(rs.getString("status")),
            rs.getString("payload"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("decision_deadline", OffsetDateTime.class),
            rs.getString("cancel_reason"));

    private final JdbcTemplate jdbc;

    public OrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Вставляет заказ. Если такой clientRequestId уже есть, ничего не делает и возвращает пусто. */
    public Optional<UUID> insertOrder(String clientRequestId, String payloadJson) {
        List<UUID> ids = jdbc.query("""
                INSERT INTO orders (client_request_id, payload)
                VALUES (?, ?::jsonb)
                ON CONFLICT (client_request_id) DO NOTHING
                RETURNING id
                """, (rs, i) -> rs.getObject("id", UUID.class), clientRequestId, payloadJson);
        return ids.stream().findFirst();
    }

    public void insertStep(UUID orderId, StepType type, int seq, int option, String key) {
        jdbc.update("""
                INSERT INTO order_steps (order_id, type, seq, option_index, idempotency_key)
                VALUES (?, ?, ?, ?, ?)
                """, orderId, type.name(), seq, option, key);
    }

    public Optional<UUID> findIdByClientRequestId(String clientRequestId) {
        return jdbc.query("SELECT id FROM orders WHERE client_request_id = ?",
                (rs, i) -> rs.getObject("id", UUID.class), clientRequestId).stream().findFirst();
    }

    public Optional<OrderRecord> find(UUID id) {
        return jdbc.query(SELECT_ORDER + " WHERE id = ?", ORDER_MAPPER, id).stream().findFirst();
    }

    public List<OrderRecord> list(int limit) {
        return jdbc.query(SELECT_ORDER + " ORDER BY created_at DESC LIMIT ?", ORDER_MAPPER, limit);
    }

    public List<EventRecord> events(UUID orderId) {
        return jdbc.query("SELECT ts, event FROM order_events WHERE order_id = ? ORDER BY id ASC",
                (rs, i) -> new EventRecord(rs.getObject("ts", OffsetDateTime.class), rs.getString("event")),
                orderId);
    }
}
