package com.team.orchestrator.stub;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Profile("stub")
@RestController
@RequestMapping("/mock/{provider}")
public class StubMockController {

    private final Map<String, String> modes = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> bookings = new ConcurrentHashMap<>();

    @PostMapping("/admin/mode")
    public Map<String, String> setMode(@PathVariable String provider, @RequestBody Map<String, String> body) {
        String mode = body.getOrDefault("mode", "ok");
        modes.put(provider, mode);
        return Map.of("provider", provider, "mode", mode);
    }

    @PostMapping("/book")
    public ResponseEntity<Map<String, Object>> book(@PathVariable String provider,
                                                    @RequestHeader("Idempotency-Key") String key,
                                                    @RequestBody Map<String, Object> body) throws InterruptedException {
        String mode = modes.getOrDefault(provider, "ok");
        int option = (body.get("option") instanceof Number n) ? n.intValue() : 0;

        if (mode.equals("fail") || (mode.equals("fail-first") && option == 0)) {
            return ResponseEntity.status(409).body(Map.of("error", "Нет доступности"));
        }
        if (mode.equals("error")) {
            return ResponseEntity.status(500).body(Map.of("error", "Внутренняя ошибка"));
        }
        Map<String, Object> booking = bookings.computeIfAbsent(provider + "|" + key,
                k -> Map.of("status", "CONFIRMED", "ref", "REF-" + UUID.randomUUID().toString().substring(0, 8)));
        if (mode.equals("timeout")) {
            Thread.sleep(6000);
        }
        return ResponseEntity.ok(booking);
    }

    @GetMapping("/bookings/{key}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String provider, @PathVariable String key) {
        Map<String, Object> b = bookings.get(provider + "|" + key);
        if (b == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(b);
    }

    @DeleteMapping("/bookings/{key}")
    public ResponseEntity<Void> cancel(@PathVariable String provider, @PathVariable String key) {
        if ("cancel-fail".equals(modes.get(provider))) {
            return ResponseEntity.status(500).build();
        }
        bookings.remove(provider + "|" + key);
        return ResponseEntity.noContent().build();
    }
}
