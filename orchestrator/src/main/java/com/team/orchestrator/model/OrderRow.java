package com.team.orchestrator.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public record OrderRow(UUID id, OrderStatus status, String payload,
                       OffsetDateTime decisionDeadline, String cancelReason) {}
