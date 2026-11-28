package com.team.orchestrator.repo;

import com.team.orchestrator.model.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class WorkerRepository {

    private final JdbcTemplate jdbc;

    public WorkerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<OrderRow> ORDER_MAPPER = (rs, i) -> new OrderRow(
            rs.getObject("id", UUID.class),
            OrderStatus.valueOf(rs.getString("status")),
            rs.getString("payload"),
            rs.getObject("decision_deadline", OffsetDateTime.class),
            rs.getString("cancel_reason"));

    private static final RowMapper<StepRow> STEP_MAPPER = (rs, i) -> new StepRow(
            rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class),
            StepType.valueOf(rs.getString("type")),
            rs.getInt("seq"),
            StepStatus.valueOf(rs.getString("status")),
            rs.getString("idempotency_key"),
            rs.getString("provider_ref"),
            rs.getInt("attempts"),
            rs.getInt("option_index"),
            rs.getString("refused_options"),
            rs.getString("last_error"));

    // ---------- заказы ----------

    /** При старте снимаем блокировки: прошлый процесс мог упасть посреди работы. */
    public void releaseAllLocks() {
        jdbc.update("UPDATE orders SET locked_until = NULL");
    }

    /** Атомарно берём один заказ в работу (аренда на N секунд). */
    public Optional<UUID> claimNext(int leaseSeconds) {
        List<UUID> ids = jdbc.query("""
                UPDATE orders
                SET locked_until = now() + ? * interval '1 second'
                WHERE id = (
                    SELECT id FROM orders
                    WHERE status IN ('NEW', 'IN_PROGRESS', 'AWAITING_DECISION', 'COMPENSATING')
                      AND next_run_at <= now()
                      AND (locked_until IS NULL OR locked_until < now())
                    ORDER BY next_run_at
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING id
                """, (rs, i) -> rs.getObject("id", UUID.class), leaseSeconds);
        return ids.stream().findFirst();
    }

    public Optional<OrderRow> findOrder(UUID id) {
        return jdbc.query("""
                SELECT id, status, payload::text AS payload, decision_deadline, cancel_reason
                FROM orders WHERE id = ?
                """, ORDER_MAPPER, id).stream().findFirst();
    }

    public void updateOrderStatus(UUID orderId, OrderStatus status) {
        jdbc.update("UPDATE orders SET status = ?, updated_at = now() WHERE id = ?", status.name(), orderId);
    }

    /** Подтверждаем заказ, только если его не успели отменить. */
    public int confirmOrder(UUID orderId) {
        return jdbc.update("""
                UPDATE orders SET status = 'CONFIRMED', updated_at = now()
                WHERE id = ? AND status = 'IN_PROGRESS'
                """, orderId);
    }

    /** Заказ ждёт решения пользователя, дедлайн через N секунд. */
    public int awaitDecision(UUID orderId, int seconds) {
        return jdbc.update("""
                UPDATE orders
                SET status = 'AWAITING_DECISION',
                    decision_deadline = now() + ? * interval '1 second',
                    updated_at = now()
                WHERE id = ? AND status = 'IN_PROGRESS'
                """, seconds, orderId);
    }

    /** Время ожидания вышло -> отмена. Срабатывает, только если решение так и не пришло. */
    public int expireDecision(UUID orderId, String reason) {
        return jdbc.update("""
                UPDATE orders
                SET status = 'COMPENSATING', cancel_reason = COALESCE(cancel_reason, ?),
                    decision_deadline = NULL, updated_at = now()
                WHERE id = ? AND status = 'AWAITING_DECISION'
                """, reason, orderId);
    }

    public void startCompensation(UUID orderId, String reason) {
        jdbc.update("""
                UPDATE orders
                SET status = 'COMPENSATING', cancel_reason = COALESCE(cancel_reason, ?),
                    decision_deadline = NULL, updated_at = now()
                WHERE id = ?
                """, reason, orderId);
    }

    /** Решение пользователя принято: возвращаем заказ в работу. */
    public int resumeAfterDecision(UUID orderId) {
        return jdbc.update("""
                UPDATE orders
                SET status = 'IN_PROGRESS', decision_deadline = NULL, next_run_at = now(), updated_at = now()
                WHERE id = ? AND status = 'AWAITING_DECISION'
                """, orderId);
    }

    /** Отмена по кнопке пользователя. */
    public int requestCancel(UUID orderId, String reason) {
        return jdbc.update("""
                UPDATE orders
                SET status = 'COMPENSATING', cancel_reason = ?, decision_deadline = NULL,
                    next_run_at = now(), updated_at = now()
                WHERE id = ? AND status IN ('NEW', 'IN_PROGRESS', 'AWAITING_DECISION')
                """, reason, orderId);
    }

    /** Отпускаем заказ и назначаем, когда к нему вернуться. */
    public void releaseOrder(UUID orderId, int delaySeconds) {
        jdbc.update("""
                UPDATE orders
                SET locked_until = NULL,
                    next_run_at = now() + ? * interval '1 second',
                    updated_at = now()
                WHERE id = ?
                """, delaySeconds, orderId);
    }

    // ---------- шаги ----------

    public List<StepRow> findSteps(UUID orderId) {
        return jdbc.query("SELECT * FROM order_steps WHERE order_id = ? ORDER BY seq", STEP_MAPPER, orderId);
    }

    public void markStepInProgress(UUID stepId) {
        jdbc.update("""
                UPDATE order_steps
                SET status = 'IN_PROGRESS', attempts = attempts + 1, last_error = NULL, updated_at = now()
                WHERE id = ?
                """, stepId);
    }

    public void incAttempts(UUID stepId) {
        jdbc.update("UPDATE order_steps SET attempts = attempts + 1, updated_at = now() WHERE id = ?", stepId);
    }

    public void resetAttempts(UUID orderId) {
        jdbc.update("UPDATE order_steps SET attempts = 0 WHERE order_id = ?", orderId);
    }

    public void setStep(UUID stepId, StepStatus status, String providerRef, String lastError, int retryInSeconds) {
        jdbc.update("""
                UPDATE order_steps
                SET status = ?,
                    provider_ref = COALESCE(?, provider_ref),
                    last_error = ?,
                    next_retry_at = CASE WHEN ? > 0 THEN now() + ? * interval '1 second' ELSE NULL END,
                    updated_at = now()
                WHERE id = ?
                """, status.name(), providerRef, lastError, retryInSeconds, retryInSeconds, stepId);
    }

    /** Поставщик явно отказал: шаг FAILED, вариант запоминаем как отказавший. */
    public void markRefused(UUID stepId, int option, String error) {
        String opt = String.valueOf(option);
        jdbc.update("""
                UPDATE order_steps
                SET status = 'FAILED', last_error = ?, next_retry_at = NULL,
                    refused_options = CASE WHEN refused_options = '' THEN ?::text
                                           ELSE refused_options || ',' || ?::text END,
                    updated_at = now()
                WHERE id = ?
                """, error, opt, opt, stepId);
    }

    /** Замена варианта: новый ключ идемпотентности, шаг снова PENDING. */
    public void replaceOption(UUID stepId, int newOption, String newKey) {
        jdbc.update("""
                UPDATE order_steps
                SET status = 'PENDING', option_index = ?, idempotency_key = ?,
                    attempts = 0, provider_ref = NULL, last_error = NULL, next_retry_at = NULL,
                    updated_at = now()
                WHERE id = ?
                """, newOption, newKey, stepId);
    }

    // ---------- события ----------

    public void addEvent(UUID orderId, String event, String data) {
        jdbc.update("INSERT INTO order_events (order_id, event, data) VALUES (?, ?, ?)", orderId, event, data);
    }
}
