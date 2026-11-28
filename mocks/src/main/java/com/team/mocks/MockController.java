package com.team.mocks;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Четыре поставщика (flight, hotel, insurance, transfer) в одном контроллере.
 * Режимы: ok, delay, timeout, duplicate, error, fail, fail-first, cancel-fail.
 */
@RestController
@RequestMapping("/mock")
public class MockController {

    private static final Set<String> PROVIDERS = new LinkedHashSet<>(List.of("flight", "hotel", "insurance", "transfer"));
    private static final Set<String> MODES = Set.of("ok", "delay", "timeout", "duplicate", "error", "fail", "fail-first", "cancel-fail");
    private static final long DELAY_MS = 2000;    // медленный, но успевает до таймаута 3 сек
    private static final long TIMEOUT_MS = 6000;  // дольше таймаута оркестратора (3 сек)

    private final Map<String, String> modes = new ConcurrentHashMap<>();
    private final Map<String, List<Map<String, Object>>> bookings = new ConcurrentHashMap<>();

    // ---------- управление (демо-панель и тесты) ----------

    @GetMapping("/admin/modes")
    public Map<String, String> allModes() {
        Map<String, String> result = new LinkedHashMap<>();
        for (String p : PROVIDERS) result.put(p, modes.getOrDefault(p, "ok"));
        return result;
    }

    @PostMapping("/admin/reset")
    public Map<String, String> reset() {
        modes.clear();
        bookings.clear();
        return Map.of("status", "reset");
    }

    @PostMapping("/{provider}/admin/mode")
    public Map<String, String> setMode(@PathVariable String provider, @RequestBody Map<String, String> body) {
        checkProvider(provider);
        String mode = body.getOrDefault("mode", "ok");
        if (!MODES.contains(mode)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неизвестный режим: " + mode);
        }
        modes.put(provider, mode);
        return Map.of("provider", provider, "mode", mode);
    }

    /** Для тестов: ключ брони -> сколько броней создано (больше 1 = дубль). */
    @GetMapping("/{provider}/bookings")
    public Map<String, Integer> list(@PathVariable String provider) {
        checkProvider(provider);
        String prefix = provider + "|";
        Map<String, Integer> result = new TreeMap<>();
        bookings.forEach((k, v) -> {
            if (k.startsWith(prefix)) result.put(k.substring(prefix.length()), v.size());
        });
        return result;
    }

    // ---------- API поставщика ----------

    @PostMapping("/{provider}/book")
    public ResponseEntity<Map<String, Object>> book(@PathVariable String provider,
                                                    @RequestHeader("Idempotency-Key") String key,
                                                    @RequestBody Map<String, Object> body) throws InterruptedException {
        checkProvider(provider);
        String mode = modes.getOrDefault(provider, "ok");
        int option = (body.get("option") instanceof Number n) ? n.intValue() : 0;

        if (mode.equals("fail") || (mode.equals("fail-first") && option == 0)) {
            return ResponseEntity.status(409).body(Map.of("error", "Нет доступности"));
        }
        if (mode.equals("error")) {
            return ResponseEntity.status(500).body(Map.of("error", "Внутренняя ошибка"));
        }
        if (mode.equals("delay")) {
            Thread.sleep(DELAY_MS);
        }

        List<Map<String, Object>> list = bookings.computeIfAbsent(provider + "|" + key, k -> new CopyOnWriteArrayList<>());
        Map<String, Object> booking;
        if (mode.equals("duplicate")) {
            // ломаный поставщик: игнорирует ключ идемпотентности и создаёт ещё одну бронь
            booking = newBooking();
            list.add(booking);
        } else {
            synchronized (list) {
                if (list.isEmpty()) list.add(newBooking());
                booking = list.get(0);
            }
        }

        if (mode.equals("timeout")) {
            Thread.sleep(TIMEOUT_MS); // бронь уже создана, а ответ приходит слишком поздно
        }
        return ResponseEntity.ok(booking);
    }

    @GetMapping("/{provider}/bookings/{key}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String provider, @PathVariable String key) {
        checkProvider(provider);
        List<Map<String, Object>> list = bookings.get(provider + "|" + key);
        if (list == null || list.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(list.get(0));
    }

    @DeleteMapping("/{provider}/bookings/{key}")
    public ResponseEntity<Void> cancel(@PathVariable String provider, @PathVariable String key) {
        checkProvider(provider);
        if ("cancel-fail".equals(modes.get(provider))) {
            return ResponseEntity.status(500).build();
        }
        List<Map<String, Object>> removed = bookings.remove(provider + "|" + key);
        if (removed == null || removed.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.noContent().build();
    }

    // ---------- вспомогательное ----------

    private Map<String, Object> newBooking() {
        Map<String, Object> booking = Map.of("status", "CONFIRMED",
                "ref", "REF-" + UUID.randomUUID().toString().substring(0, 8));
        return booking;
    }

    private void checkProvider(String provider) {
        if (!PROVIDERS.contains(provider)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Неизвестный поставщик: " + provider);
        }
    }
}
