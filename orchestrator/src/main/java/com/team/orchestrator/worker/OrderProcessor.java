package com.team.orchestrator.worker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.team.orchestrator.catalog.CatalogService;
import com.team.orchestrator.model.*;
import com.team.orchestrator.provider.ProviderClient;
import com.team.orchestrator.provider.ProviderClient.BookResult;
import com.team.orchestrator.provider.ProviderClient.LookupResult;
import com.team.orchestrator.provider.ProviderClient.Outcome;
import com.team.orchestrator.repo.WorkerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderProcessor {

    private static final Logger log = LoggerFactory.getLogger(OrderProcessor.class);

    private final WorkerRepository repo;
    private final ProviderClient provider;
    private final CatalogService catalog;
    private final ObjectMapper mapper;
    private final int maxAttempts;
    private final int decisionTimeoutSeconds;

    public OrderProcessor(WorkerRepository repo, ProviderClient provider, CatalogService catalog,
                          ObjectMapper mapper,
                          @Value("${orchestrator.max-attempts}") int maxAttempts,
                          @Value("${orchestrator.decision-timeout-seconds}") int decisionTimeoutSeconds) {
        this.repo = repo;
        this.provider = provider;
        this.catalog = catalog;
        this.mapper = mapper;
        this.maxAttempts = maxAttempts;
        this.decisionTimeoutSeconds = decisionTimeoutSeconds;
    }

    public void process(UUID orderId) {
        int delay = 0; // через сколько секунд вернуться к заказу
        try {
            OrderRow order = repo.findOrder(orderId).orElse(null);
            if (order == null) return;

            if (order.status() == OrderStatus.NEW) {
                repo.updateOrderStatus(orderId, OrderStatus.IN_PROGRESS);
                repo.addEvent(orderId, "Оформляем поездку: заказ принят в работу", null);
                order = new OrderRow(order.id(), OrderStatus.IN_PROGRESS, order.payload(),
                        order.decisionDeadline(), order.cancelReason());
            }

            List<StepRow> steps = repo.findSteps(orderId);
            delay = switch (order.status()) {
                case AWAITING_DECISION -> waitForDecision(order);
                case COMPENSATING -> compensate(order, steps);
                default -> forward(order, steps);
            };
        } catch (Exception e) {
            log.error("Ошибка при обработке заказа {}", orderId, e);
            delay = 5;
        } finally {
            repo.releaseOrder(orderId, delay);
        }
    }

    // ================= Движение вперёд =================

    private int forward(OrderRow order, List<StepRow> steps) {
        StepRow step = steps.stream()
                .filter(s -> s.status() != StepStatus.CONFIRMED && s.status() != StepStatus.EXCLUDED)
                .findFirst().orElse(null);

        if (step == null) {
            if (repo.confirmOrder(order.id()) > 0) {
                repo.addEvent(order.id(), "Поездка подтверждена: все услуги забронированы", null);
            }
            return 0;
        }

        return switch (step.status()) {
            case PENDING -> bookStep(order, step);
            case IN_PROGRESS, UNKNOWN -> resolveUnknown(order, step);
            case FAILED -> askUser(order);
            default -> {
                log.warn("Неожиданный статус шага {} в заказе {}", step.status(), order.id());
                yield 5;
            }
        };
    }

    private int bookStep(OrderRow order, StepRow step) {
        StepType type = step.type();
        JsonNode payload = parse(order.payload());

        boolean notChosen = (type == StepType.INSURANCE && !payload.path("insurance").asBoolean(true))
                || (type == StepType.TRANSFER && !payload.path("transfer").asBoolean(true));
        if (notChosen) {
            repo.setStep(step.id(), StepStatus.EXCLUDED, null, null, 0);
            repo.addEvent(order.id(), type.title() + ": не выбрана, пропускаем", null);
            return 0;
        }

        // 1) фиксируем намерение В БД ДО вызова поставщика
        repo.markStepInProgress(step.id());
        int attempt = step.attempts() + 1;
        repo.addEvent(order.id(), type.title() + ": отправляем запрос поставщику (попытка " + attempt + ")",
                step.idempotencyKey());

        // 2) вызов поставщика (без открытых транзакций)
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderId", order.id().toString());
        body.put("type", type.name());
        body.put("option", step.optionIndex());
        body.put("details", payload);
        BookResult result = provider.book(type, step.idempotencyKey(), body);

        // 3) записываем результат
        if (result.outcome() == Outcome.CONFIRMED) {
            repo.setStep(step.id(), StepStatus.CONFIRMED, result.ref(), null, 0);
            repo.addEvent(order.id(), type.title() + ": подтверждено (" + result.ref() + ")", null);
            return 0;
        }
        if (result.outcome() == Outcome.REFUSED) {
            repo.markRefused(step.id(), step.optionIndex(), result.error());
            repo.addEvent(order.id(), type.title() + ": поставщик отказал", result.error());
            return askUser(order);
        }
        // UNKNOWN: таймаут, 5xx, странный ответ. Замену НЕ ищем, сначала выясняем статус
        int delay = backoff(attempt);
        repo.setStep(step.id(), StepStatus.UNKNOWN, null, result.error(), delay);
        repo.addEvent(order.id(), type.title() + ": ответ не получен, выясняем статус у поставщика", result.error());
        return delay;
    }

    /** Шаг в UNKNOWN (или IN_PROGRESS после падения): спрашиваем поставщика, а не бронируем вслепую. */
    private int resolveUnknown(OrderRow order, StepRow step) {
        StepType type = step.type();
        LookupResult l = provider.lookup(type, step.idempotencyKey());

        switch (l.lookup()) {
            case FOUND -> {
                repo.setStep(step.id(), StepStatus.CONFIRMED, l.ref(), null, 0);
                repo.addEvent(order.id(), type.title() + ": бронь найдена у поставщика, дубль не создаём (" + l.ref() + ")", null);
                return 0;
            }
            case NOT_FOUND -> {
                if (step.attempts() >= maxAttempts) {
                    return giveUp(order, type.title() + ": брони нет, попытки исчерпаны");
                }
                int delay = backoff(step.attempts());
                repo.setStep(step.id(), StepStatus.PENDING, null, "Брони у поставщика нет, повторяем", delay);
                repo.addEvent(order.id(), type.title() + ": брони у поставщика нет, повторяем запрос", null);
                return delay;
            }
            default -> {
                repo.incAttempts(step.id());
                if (step.attempts() + 1 >= maxAttempts) {
                    return giveUp(order, type.title() + ": поставщик недоступен, попытки исчерпаны");
                }
                int delay = backoff(step.attempts() + 1);
                repo.setStep(step.id(), StepStatus.UNKNOWN, null, l.error(), delay);
                repo.addEvent(order.id(), type.title() + ": поставщик не отвечает на проверку, ждём", l.error());
                return delay;
            }
        }
    }

    // ================= Отказ поставщика: решает пользователь =================

    private int askUser(OrderRow order) {
        List<StepRow> steps = repo.findSteps(order.id());
        StepRow failed = steps.stream().filter(s -> s.status() == StepStatus.FAILED).findFirst().orElse(null);
        if (failed == null) return 0;

        String title = failed.type().title();
        boolean hasAlternatives = !catalog.available(failed.type(), failed.refusedOptions()).isEmpty();
        boolean canExclude = failed.type().optional();

        if (!hasAlternatives && !canExclude) {
            repo.addEvent(order.id(), title + ": недоступна, замен нет, без неё поездку оформить нельзя", null);
            return startCompensation(order, "Услуга «" + title + "» недоступна, подходящей замены нет");
        }

        if (repo.awaitDecision(order.id(), decisionTimeoutSeconds) > 0) {
            String actions = "замена" + (canExclude ? " / продолжить без услуги" : "") + " / отмена";
            repo.addEvent(order.id(), title + ": недоступна. Нужно ваше решение (" + actions + ")", failed.lastError());
        }
        return 2;
    }

    private int waitForDecision(OrderRow order) {
        OffsetDateTime deadline = order.decisionDeadline();
        if (deadline != null && OffsetDateTime.now().isAfter(deadline)) {
            if (repo.expireDecision(order.id(), "Истёк срок ожидания решения") > 0) {
                repo.resetAttempts(order.id());
                repo.addEvent(order.id(), "Срок ожидания решения истёк. Отменяем оформление", null);
            }
            return 0;
        }
        return 2;
    }

    // ================= Отмена (компенсации) =================

    private int startCompensation(OrderRow order, String reason) {
        repo.resetAttempts(order.id());
        repo.startCompensation(order.id(), reason);
        repo.addEvent(order.id(), "Отменяем бронирования: " + reason, null);
        return 0;
    }

    private int compensate(OrderRow order, List<StepRow> steps) {
        // 1) шаги с неясным результатом: сначала выясняем, создана ли бронь
        StepRow unclear = steps.stream()
                .filter(s -> s.status() == StepStatus.IN_PROGRESS || s.status() == StepStatus.UNKNOWN)
                .findFirst().orElse(null);
        if (unclear != null) return resolveBeforeCancel(order, unclear);

        // 2) отменяем САМЫЙ ПОЗДНИЙ подтверждённый шаг (обратный порядок)
        StepRow target = steps.stream()
                .filter(s -> s.status() == StepStatus.CONFIRMED || s.status() == StepStatus.COMPENSATING)
                .max(Comparator.comparingInt(StepRow::seq))
                .orElse(null);

        if (target == null) {
            repo.updateOrderStatus(order.id(), OrderStatus.CANCELLED);
            String reason = order.cancelReason();
            repo.addEvent(order.id(), "Поездка отменена" + (reason != null ? ". Причина: " + reason : ""), null);
            return 0;
        }

        String title = target.type().title();
        repo.setStep(target.id(), StepStatus.COMPENSATING, null, null, 0);

        if (provider.cancel(target.type(), target.idempotencyKey())) {
            repo.setStep(target.id(), StepStatus.COMPENSATED, null, null, 0);
            repo.addEvent(order.id(), title + ": бронь отменена", null);
            return 0;
        }

        repo.incAttempts(target.id());
        if (target.attempts() + 1 >= maxAttempts) {
            repo.setStep(target.id(), StepStatus.CANCEL_FAILED, null, "Поставщик не подтвердил отмену", 0);
            repo.updateOrderStatus(order.id(), OrderStatus.NEEDS_MANUAL);
            repo.addEvent(order.id(), "Требуется помощь: бронь «" + title + "» осталась активной ("
                    + target.providerRef() + ")", null);
            return 0;
        }
        repo.addEvent(order.id(), title + ": отмена не прошла, повторим", null);
        return backoff(target.attempts() + 1);
    }

    private int resolveBeforeCancel(OrderRow order, StepRow step) {
        String title = step.type().title();
        LookupResult l = provider.lookup(step.type(), step.idempotencyKey());
        switch (l.lookup()) {
            case FOUND -> {
                repo.setStep(step.id(), StepStatus.CONFIRMED, l.ref(), null, 0);
                repo.addEvent(order.id(), title + ": бронь оказалась создана, отменим её", null);
                return 0;
            }
            case NOT_FOUND -> {
                repo.setStep(step.id(), StepStatus.COMPENSATED, null, "Бронь не создавалась", 0);
                repo.addEvent(order.id(), title + ": брони у поставщика нет, отменять нечего", null);
                return 0;
            }
            default -> {
                repo.incAttempts(step.id());
                if (step.attempts() + 1 >= maxAttempts) {
                    return giveUp(order, title + ": не удалось выяснить, создана ли бронь");
                }
                repo.addEvent(order.id(), title + ": поставщик не отвечает, проверим ещё раз", l.error());
                return backoff(step.attempts() + 1);
            }
        }
    }

    // ================= Вспомогательное =================

    private int giveUp(OrderRow order, String reason) {
        repo.updateOrderStatus(order.id(), OrderStatus.NEEDS_MANUAL);
        repo.addEvent(order.id(), "Требуется помощь. " + reason, null);
        return 0;
    }

    private int backoff(int attempt) {
        return Math.min(30, 2 * Math.max(1, attempt));
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return mapper.createObjectNode();
        }
    }
}
