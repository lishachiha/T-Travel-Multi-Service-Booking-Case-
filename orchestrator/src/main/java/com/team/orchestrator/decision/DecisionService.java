package com.team.orchestrator.decision;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.team.orchestrator.catalog.CatalogService;
import com.team.orchestrator.model.*;
import com.team.orchestrator.repo.WorkerRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Service
public class DecisionService {

    public enum Action { REPLACE, EXCLUDE, CANCEL }

    public record Request(Action action, StepType stepType, Integer option) {}

    public record AlternativeView(int option, String title, int price, int newTotal) {}

    private final WorkerRepository repo;
    private final CatalogService catalog;
    private final ObjectMapper mapper;

    public DecisionService(WorkerRepository repo, CatalogService catalog, ObjectMapper mapper) {
        this.repo = repo;
        this.catalog = catalog;
        this.mapper = mapper;
    }

    /** Варианты замены для недоступной услуги с новым итогом заказа. */
    public List<AlternativeView> alternatives(UUID orderId, UUID stepId) {
        OrderRow order = loadOrder(orderId);
        if (order.status() != OrderStatus.AWAITING_DECISION) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Решение сейчас не требуется");
        }
        List<StepRow> steps = repo.findSteps(orderId);
        StepRow failed = failedStep(steps);
        if (!failed.id().equals(stepId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Эта услуга сейчас не требует замены");
        }
        int total = catalog.total(parse(order.payload()), steps);
        int currentPrice = catalog.price(failed.type(), failed.optionIndex());
        return catalog.available(failed.type(), failed.refusedOptions()).stream()
                .map(o -> new AlternativeView(o.index(), o.title(), o.price(), total - currentPrice + o.price()))
                .toList();
    }

    @Transactional
    public void decide(UUID orderId, Request req) {
        if (req == null || req.action() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Не указано действие");
        }
        if (req.action() == Action.CANCEL) {
            cancel(orderId);
            return;
        }

        OrderRow order = loadOrder(orderId);
        if (order.status() != OrderStatus.AWAITING_DECISION) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Решение сейчас не требуется");
        }
        List<StepRow> steps = repo.findSteps(orderId);
        StepRow failed = failedStep(steps);
        if (req.stepType() != null && req.stepType() != failed.type()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Недоступна другая услуга: " + failed.type());
        }

        int total = catalog.total(parse(order.payload()), steps);
        int currentPrice = catalog.price(failed.type(), failed.optionIndex());

        if (req.action() == Action.REPLACE) {
            if (req.option() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Не указан вариант замены (option)");
            }
            CatalogService.Option chosen = catalog.available(failed.type(), failed.refusedOptions()).stream()
                    .filter(o -> o.index() == req.option()).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "Такого варианта нет или он уже недоступен"));

            gate(orderId);
            String newKey = orderId + "-" + failed.type() + "-" + chosen.index() + "-"
                    + UUID.randomUUID().toString().substring(0, 6);
            repo.replaceOption(failed.id(), chosen.index(), newKey);
            repo.addEvent(orderId, "Вы выбрали замену: " + chosen.title() + " (" + chosen.price()
                    + " ₽). Новый итог: " + (total - currentPrice + chosen.price()) + " ₽", null);
        } else { // EXCLUDE
            if (!failed.type().optional()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Услугу «" + failed.type().title() + "» исключить нельзя");
            }
            gate(orderId);
            repo.setStep(failed.id(), StepStatus.EXCLUDED, null, null, 0);
            repo.addEvent(orderId, "Вы решили продолжить без услуги «" + failed.type().title()
                    + "». Новый итог: " + (total - currentPrice) + " ₽", null);
        }
    }

    /** Кнопка «Отменить оформление». */
    @Transactional
    public void cancel(UUID orderId) {
        loadOrder(orderId);
        if (repo.requestCancel(orderId, "Оформление отменено пользователем") == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Заказ уже нельзя отменить");
        }
        repo.resetAttempts(orderId);
        repo.addEvent(orderId, "Отменяем бронирования: вы отменили оформление", null);
    }

    private void gate(UUID orderId) {
        if (repo.resumeAfterDecision(orderId) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Время ожидания решения истекло");
        }
    }

    private OrderRow loadOrder(UUID orderId) {
        return repo.findOrder(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Заказ не найден"));
    }

    private StepRow failedStep(List<StepRow> steps) {
        return steps.stream().filter(s -> s.status() == StepStatus.FAILED).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Нет недоступной услуги"));
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return mapper.createObjectNode();
        }
    }
}
