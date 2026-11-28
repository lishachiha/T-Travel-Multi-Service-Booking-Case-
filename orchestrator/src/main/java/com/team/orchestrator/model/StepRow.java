package com.team.orchestrator.model;

import java.util.UUID;

public record StepRow(UUID id, UUID orderId, StepType type, int seq, StepStatus status,
                      String idempotencyKey, String providerRef, int attempts, int optionIndex,
                      String refusedOptions, String lastError) {}
