package com.team.tests;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Автотесты на работающую систему. Перед запуском поднимите стек: docker compose up --build
 * (db, mocks, orchestrator). Тесты ходят на оркестратор (8080) и на моки (8081).
 */
@Timeout(240)
class OrderFlowTest {

    static final String API = System.getProperty("api.url", "http://localhost:8080");
    static final String MOCK = System.getProperty("mock.url", "http://localhost:8081");
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> TYPES = List.of("FLIGHT", "HOTEL", "INSURANCE", "TRANSFER");

    @BeforeEach
    void resetMocks() {
        given().post(MOCK + "/mock/admin/reset").then().statusCode(200);
    }

    // ================= Сценарии =================

    @Test
    void happyPath_allConfirmed_noDuplicates() throws Exception {
        String id = create(true, true);
        JsonPath o = awaitStatus(id, "CONFIRMED", 30);

        for (String type : TYPES) {
            assertEquals("CONFIRMED", stepStatus(o, type), "Шаг " + type);
            assertEquals(1, count(type.toLowerCase(), key(id, type)), "Броней у поставщика " + type);
        }
    }

    @Test
    void providerTimeout_noDuplicateBooking() throws Exception {
        mode("flight", "timeout");
        String id = create(true, true);

        JsonPath o = awaitStatus(id, "CONFIRMED", 60);

        assertEquals(1, count("flight", key(id, "FLIGHT")), "У поставщика должна быть одна бронь");
        List<String> events = o.getList("events.event");
        assertTrue(events.stream().anyMatch(e -> e.contains("дубль не создаём")),
                "В ленте должна быть строка про найденную бронь. События: " + events);
    }

    @Test
    void sameClientRequestId_secondOrderNotCreated() {
        String clientId = UUID.randomUUID().toString();
        Response first = post(body(clientId, true, true));
        Response second = post(body(clientId, true, true));

        assertEquals(201, first.statusCode());
        assertEquals(200, second.statusCode());
        assertEquals(first.jsonPath().getString("id"), second.jsonPath().getString("id"));
    }

    @Test
    void tenParallelRequests_oneOrder() throws Exception {
        String clientId = UUID.randomUUID().toString();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Response>> futures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit((Callable<Response>) () -> {
                start.await();
                return post(body(clientId, true, true));
            }));
        }
        start.countDown();

        int created = 0;
        Set<String> ids = new HashSet<>();
        for (Future<Response> f : futures) {
            Response r = f.get(30, TimeUnit.SECONDS);
            if (r.statusCode() == 201) created++;
            else assertEquals(200, r.statusCode());
            ids.add(r.jsonPath().getString("id"));
        }
        pool.shutdown();

        assertEquals(1, created, "Создан должен быть ровно один заказ (201)");
        assertEquals(1, ids.size(), "Все ответы должны указывать на один и тот же заказ");
    }

    @Test
    void hotelRefused_userReplaces_orderConfirmed() throws Exception {
        mode("hotel", "fail-first");
        String id = create(true, true);

        JsonPath o = awaitStatus(id, "AWAITING_DECISION", 30);
        assertEquals("HOTEL", o.getString("pendingDecision.stepType"));
        List<String> actions = o.getList("pendingDecision.actions");
        assertTrue(actions.contains("REPLACE"));
        assertEquals("CONFIRMED", stepStatus(o, "FLIGHT"));

        String stepId = o.getString("pendingDecision.orderStepId");
        List<Integer> options = given().get(API + "/orders/" + id + "/alternatives?order_step_id=" + stepId)
                .jsonPath().getList("option", Integer.class);
        assertFalse(options.isEmpty(), "Должны быть варианты замены");
        assertFalse(options.contains(0), "Отказавший вариант не предлагается");

        decide(id, Map.of("action", "REPLACE", "stepType", "HOTEL", "option", 1)).then().statusCode(200);

        JsonPath done = awaitStatus(id, "CONFIRMED", 30);
        assertEquals(1, done.getInt("steps.find { it.type == 'HOTEL' }.optionIndex"));
    }

    @Test
    void optionalServiceRefused_userExcludes_orderConfirmed() throws Exception {
        mode("transfer", "fail");
        String id = create(true, true);

        JsonPath o = awaitStatus(id, "AWAITING_DECISION", 30);
        assertEquals("TRANSFER", o.getString("pendingDecision.stepType"));
        List<String> actions = o.getList("pendingDecision.actions");
        assertTrue(actions.contains("EXCLUDE"));

        decide(id, Map.of("action", "EXCLUDE", "stepType", "TRANSFER")).then().statusCode(200);

        JsonPath done = awaitStatus(id, "CONFIRMED", 30);
        assertEquals("EXCLUDED", stepStatus(done, "TRANSFER"));
    }

    @Test
    void mandatoryServiceCannotBeExcluded() throws Exception {
        mode("hotel", "fail");
        String id = create(true, true);
        awaitStatus(id, "AWAITING_DECISION", 30);

        decide(id, Map.of("action", "EXCLUDE", "stepType", "HOTEL")).then().statusCode(409);

        given().post(API + "/orders/" + id + "/cancel").then().statusCode(200);
        awaitStatus(id, "CANCELLED", 30);
    }

    @Test
    void cancel_compensatesInReverseOrder() throws Exception {
        mode("transfer", "fail");
        String id = create(true, true);
        awaitStatus(id, "AWAITING_DECISION", 30);

        given().post(API + "/orders/" + id + "/cancel").then().statusCode(200);
        JsonPath o = awaitStatus(id, "CANCELLED", 30);

        List<String> events = o.getList("events.event");
        int insurance = indexOf(events, "Страховка: бронь отменена");
        int hotel = indexOf(events, "Гостиница: бронь отменена");
        int flight = indexOf(events, "Авиабилет: бронь отменена");
        assertTrue(insurance >= 0 && hotel >= 0 && flight >= 0, "Все три брони должны быть отменены. События: " + events);
        assertTrue(insurance < hotel && hotel < flight, "Порядок отмены должен быть обратным. События: " + events);

        for (String type : List.of("FLIGHT", "HOTEL", "INSURANCE")) {
            assertEquals(0, count(type.toLowerCase(), key(id, type)), "У поставщика не должно остаться брони " + type);
        }
    }

    @Test
    void cancelFails_orderNeedsManualHelp() throws Exception {
        mode("flight", "cancel-fail");
        mode("hotel", "fail");
        String id = create(true, true);
        awaitStatus(id, "AWAITING_DECISION", 30);

        given().post(API + "/orders/" + id + "/cancel").then().statusCode(200);
        JsonPath o = awaitStatus(id, "NEEDS_MANUAL", 120);

        List<String> events = o.getList("events.event");
        assertTrue(events.stream().anyMatch(e -> e.contains("осталась активной")),
                "В ленте должно быть про активную бронь. События: " + events);
        assertEquals("CANCEL_FAILED", stepStatus(o, "FLIGHT"));
    }

    @Test
    void invalidRequest_returns400() {
        Map<String, Object> bad = body(UUID.randomUUID().toString(), true, true);
        bad.put("dateFrom", "2026-12-10");
        bad.put("dateTo", "2026-12-01");
        assertEquals(400, post(bad).statusCode());
    }

    @Test
    void orchestratorRestart_orderStillCompletes() throws Exception {
        String ps = sh("docker", "compose", "ps", "--services", "--status", "running");
        Assumptions.assumeTrue(ps != null && ps.contains("orchestrator"),
                "Пропущено: оркестратор не запущен через docker compose (папка " + composeDir() + ")");

        mode("flight", "error");
        String id = create(true, true);
        Thread.sleep(2500);

        assertNotNull(sh("docker", "compose", "restart", "orchestrator"), "Не удалось перезапустить оркестратор");
        awaitApi(90);
        mode("flight", "ok");

        awaitStatus(id, "CONFIRMED", 90);
    }

    // ================= Вспомогательное =================

    static Map<String, Object> body(String clientId, boolean insurance, boolean transfer) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("clientRequestId", clientId);
        b.put("city", "Paris");
        b.put("dateFrom", "2026-12-01");
        b.put("dateTo", "2026-12-07");
        b.put("flightOption", 0);
        b.put("hotelOption", 0);
        b.put("insurance", insurance);
        b.put("transfer", transfer);
        return b;
    }

    static Response post(Map<String, Object> b) {
        return given().contentType(ContentType.JSON).body(b).post(API + "/orders");
    }

    static String create(boolean insurance, boolean transfer) {
        Response r = post(body(UUID.randomUUID().toString(), insurance, transfer));
        assertEquals(201, r.statusCode(), r.asString());
        return r.jsonPath().getString("id");
    }

    static Response decide(String id, Map<String, Object> decision) {
        return given().contentType(ContentType.JSON).body(decision).post(API + "/orders/" + id + "/decision");
    }

    static JsonPath order(String id) {
        return given().get(API + "/orders/" + id).jsonPath();
    }

    static JsonPath awaitStatus(String id, String expected, int seconds) throws InterruptedException {
        long end = System.currentTimeMillis() + seconds * 1000L;
        JsonPath o = null;
        while (System.currentTimeMillis() < end) {
            o = order(id);
            if (expected.equals(o.getString("status"))) return o;
            Thread.sleep(300);
        }
        return fail("Ожидали статус " + expected + ", а заказ " + (o == null ? "не ответил"
                : o.getString("status") + ". События: " + o.getList("events.event")));
    }

    static void awaitApi(int seconds) throws InterruptedException {
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            try {
                if (given().get(API + "/catalog/hotels").statusCode() == 200) return;
            } catch (Exception ignored) {
                // оркестратор ещё запускается
            }
            Thread.sleep(1000);
        }
        fail("Оркестратор не поднялся за " + seconds + " секунд");
    }

    static void mode(String provider, String mode) {
        given().contentType(ContentType.JSON).body(Map.of("mode", mode))
                .post(MOCK + "/mock/" + provider + "/admin/mode").then().statusCode(200);
    }

    static Map<String, Integer> bookings(String provider) throws Exception {
        String json = given().get(MOCK + "/mock/" + provider + "/bookings").asString();
        return JSON.readValue(json, new TypeReference<Map<String, Integer>>() {});
    }

    static int count(String provider, String key) throws Exception {
        return bookings(provider).getOrDefault(key, 0);
    }

    static String key(String orderId, String type) {
        return orderId + "-" + type + "-0";
    }

    static String stepStatus(JsonPath o, String type) {
        return o.getString("steps.find { it.type == '" + type + "' }.status");
    }

    static int indexOf(List<String> events, String text) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).contains(text)) return i;
        }
        return -1;
    }

    static String composeDir() {
        return System.getProperty("compose.dir", "..");
    }

    /** Выполняет команду в папке репозитория. Возвращает вывод или null, если команда не удалась. */
    static String sh(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(new File(composeDir()));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor(60, TimeUnit.SECONDS);
            return p.exitValue() == 0 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }
}
