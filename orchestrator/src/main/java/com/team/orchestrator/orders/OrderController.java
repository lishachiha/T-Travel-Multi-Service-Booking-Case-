package com.team.orchestrator.orders;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/orders")
public class OrderController {

    private final OrderService service;

    public OrderController(OrderService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<OrderService.OrderView> create(@RequestBody OrderService.CreateRequest request) {
        OrderService.Created result = service.create(request);
        return ResponseEntity.status(result.created() ? 201 : 200).body(result.order());
    }

    @GetMapping
    public List<OrderService.OrderView> list() {
        return service.list();
    }

    @GetMapping("/{id}")
    public OrderService.OrderView get(@PathVariable UUID id) {
        return service.getView(id);
    }
}
