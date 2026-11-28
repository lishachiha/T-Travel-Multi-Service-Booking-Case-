package com.team.orchestrator.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.team.orchestrator.catalog.CatalogService;
import com.team.orchestrator.model.OrderStatus;
import com.team.orchestrator.model.StepRow;
import com.team.orchestrator.model.StepStatus;
import com.team.orchestrator.model.StepType;
import com.team.orchestrator.orders.OrderRepository.OrderRecord;
import com.team.orchestrator.repo.WorkerRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {

    public record CreateRequest(String clientRequestId, String city, String dateFrom, String dateTo,
                                Integer flightOption, Integer hotelOption,
                                Boolean insurance, Boolean transfer) {}

    public record StepView(UUID id, StepType type, StepStatus status, int optionIndex, String optionTitle,
                           int price, String providerRef, String lastError) {}

    public record EventView(OffsetDateTime ts, String event) {}

    /** Что нужно показать пользователю, когда заказ ждёт решения. */
    public record PendingDecision(UUID orderStepId, StepType stepType, String message,
                                  boolean canExclude, List<String> actions) {}

    public record OrderView(UUID id, String clientRequestId, OrderStatus status, int total,
                            OffsetDateTime createdAt, String cancelReason, OffsetDateTime decisionDeadline,
                            PendingDecision pendingDecision, List<StepView> steps, List<EventView> events) {}

    public record Created(boolean created, OrderView order) {}

    private final OrderRepository orders;
    private final WorkerRepository workerRepo;
    private final CatalogService catalog;
    private final ObjectMapper mapper;

    public OrderService(OrderRepository orders, WorkerRepository workerRepo,
                        CatalogService catalog, ObjectMapper mapper) {
        this.orders = orders;
        this.workerRepo = workerRepo;
        this.catalog = catalog;
        this.mapper = mapper;
    }

    @Transactional
    public Created create(CreateRequest req) {
        if (req == null) throw bad("Пустое тело запроса");

        String clientId = req.clientRequestId() == null ? "" : req.clientRequestId().trim();
        if (clientId.isEmpty() || clientId.length() > 100) {
            throw bad("clientRequestId обязателен (до 100 символов)");
        }
        String city = req.city() == null ? "" : req.city().trim();
        if (city.isEmpty()) throw bad("Не указан город (city)");

        LocalDate from = parseDate(req.dateFrom(), "dateFrom");
        LocalDate to = parseDate(req.dateTo(), "dateTo");
        if (to.isBefore(from)) throw bad("dateTo раньше dateFrom");

        int flight = checkOption(StepType.FLIGHT, req.flightOption(), "flightOption");
        int hotel = checkOption(StepType.HOTEL, req.hotelOption(), "hotelOption");
        boolean insurance = req.insurance() == null || req.insurance();
        boolean transfer = req.transfer() == null || req.transfer();

        ObjectNode payload = mapper.createObjectNode();
        payload.put("city", city);
        payload.put("dateFrom", from.toString());
        payload.put("dateTo", to.toString());
        payload.put("flightOption", flight);
        payload.put("hotelOption", hotel);
        payload.put("insurance", insurance);
        payload.put("transfer", transfer);

        Optional<UUID> inserted = orders.insertOrder(clientId, payload.toString());
        if (inserted.isEmpty()) {
            // такой clientRequestId уже есть: возвращаем существующий заказ, дубль не создаём
            UUID existing = orders.findIdByClientRequestId(clientId).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.CONFLICT, "Заказ создаётся, повторите запрос"));
            return new Created(false, getView(existing));
        }

        UUID orderId = inserted.get();
        for (StepType type : StepType.values()) {
            int option = type == StepType.FLIGHT ? flight : type == StepType.HOTEL ? hotel : 0;
            orders.insertStep(orderId, type, type.ordinal() + 1, option,
                    orderId + "-" + type.name() + "-0");
        }
        return new Created(true, getView(orderId));
    }

    public OrderView getView(UUID id) {
        OrderRecord record = orders.find(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Заказ не найден"));
        return toView(record, true);
    }

    public List<OrderView> list() {
        return orders.list(50).stream().map(o -> toView(o, false)).toList();
    }

    // ---------- сборка ответа ----------

    private OrderView toView(OrderRecord o, boolean withEvents) {
        List<StepRow> steps = workerRepo.findSteps(o.id());
        int total = catalog.total(parse(o.payload()), steps);

        List<StepView> stepViews = steps.stream().map(s -> {
            CatalogService.Option opt = catalog.option(s.type(), s.optionIndex());
            return new StepView(s.id(), s.type(), s.status(), s.optionIndex(),
                    opt == null ? null : opt.title(),
                    opt == null ? 0 : opt.price(),
                    s.providerRef(), s.lastError());
        }).toList();

        List<EventView> events = withEvents
                ? orders.events(o.id()).stream().map(e -> new EventView(e.ts(), e.event())).toList()
                : List.of();

        return new OrderView(o.id(), o.clientRequestId(), o.status(), total, o.createdAt(),
                o.cancelReason(), o.decisionDeadline(), pending(o, steps), stepViews, events);
    }

    private PendingDecision pending(OrderRecord o, List<StepRow> steps) {
        if (o.status() != OrderStatus.AWAITING_DECISION) return null;
        StepRow failed = steps.stream().filter(s -> s.status() == StepStatus.FAILED).findFirst().orElse(null);
        if (failed == null) return null;

        List<String> actions = new ArrayList<>();
        if (!catalog.available(failed.type(), failed.refusedOptions()).isEmpty()) actions.add("REPLACE");
        if (failed.type().optional()) actions.add("EXCLUDE");
        actions.add("CANCEL");

        return new PendingDecision(failed.id(), failed.type(),
                "Услуга «" + failed.type().title() + "» недоступна",
                failed.type().optional(), actions);
    }

    // ---------- проверки ----------

    private LocalDate parseDate(String value, String field) {
        if (value == null || value.isBlank()) throw bad("Не указана дата (" + field + ")");
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw bad("Неверный формат даты (" + field + "), нужен ГГГГ-ММ-ДД");
        }
    }

    private int checkOption(StepType type, Integer option, String field) {
        int value = option == null ? 0 : option;
        if (catalog.option(type, value) == null) throw bad("Нет такого варианта (" + field + ")");
        return value;
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return mapper.createObjectNode();
        }
    }
}
