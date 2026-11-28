package com.team.orchestrator.decision;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/orders/{id}")
public class DecisionController {

    private final DecisionService service;

    public DecisionController(DecisionService service) {
        this.service = service;
    }

    @GetMapping("/alternatives")
    public List<DecisionService.AlternativeView> alternatives(
            @PathVariable UUID id, @RequestParam("order_step_id") UUID orderStepId) {
        return service.alternatives(id, orderStepId);
    }

    @PostMapping("/decision")
    public Map<String, String> decide(@PathVariable UUID id, @RequestBody DecisionService.Request request) {
        service.decide(id, request);
        return Map.of("status", "accepted");
    }

    @PostMapping("/cancel")
    public Map<String, String> cancel(@PathVariable UUID id) {
        service.cancel(id);
        return Map.of("status", "accepted");
    }
}
