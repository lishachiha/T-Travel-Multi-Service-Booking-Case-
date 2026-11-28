package com.team.orchestrator.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.team.orchestrator.model.StepType;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

@Component
public class ProviderClient {

    public enum Outcome { CONFIRMED, REFUSED, UNKNOWN }
    public record BookResult(Outcome outcome, String ref, String error) {}

    public enum Lookup { FOUND, NOT_FOUND, ERROR }
    public record LookupResult(Lookup lookup, String ref, String error) {}

    private final RestClient http;

    public ProviderClient(RestClient providerRestClient) {
        this.http = providerRestClient;
    }

    public BookResult book(StepType type, String key, Map<String, Object> body) {
        try {
            JsonNode resp = http.post()
                    .uri("/mock/{p}/book", type.path())
                    .header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
            if (resp != null && "CONFIRMED".equalsIgnoreCase(resp.path("status").asText())) {
                return new BookResult(Outcome.CONFIRMED, resp.path("ref").asText(key), null);
            }
            return new BookResult(Outcome.UNKNOWN, null, "Неоднозначный ответ: " + resp);
        } catch (HttpClientErrorException e) {
            int code = e.getStatusCode().value();
            if (code == 409 || code == 422) {
                return new BookResult(Outcome.REFUSED, null, "Отказ поставщика: HTTP " + code);
            }
            return new BookResult(Outcome.UNKNOWN, null, "Неожиданный ответ: HTTP " + code);
        } catch (RestClientException e) {
            return new BookResult(Outcome.UNKNOWN, null, "Нет ответа / ошибка: " + e.getMessage());
        }
    }

    public LookupResult lookup(StepType type, String key) {
        try {
            JsonNode resp = http.get()
                    .uri("/mock/{p}/bookings/{k}", type.path(), key)
                    .retrieve()
                    .body(JsonNode.class);
            if (resp != null && "CONFIRMED".equalsIgnoreCase(resp.path("status").asText())) {
                return new LookupResult(Lookup.FOUND, resp.path("ref").asText(key), null);
            }
            return new LookupResult(Lookup.NOT_FOUND, null, null);
        } catch (HttpClientErrorException.NotFound e) {
            return new LookupResult(Lookup.NOT_FOUND, null, null);
        } catch (RestClientException e) {
            return new LookupResult(Lookup.ERROR, null, e.getMessage());
        }
    }

    /** true = бронь отменена или её уже нет (отмена идемпотентна). */
    public boolean cancel(StepType type, String key) {
        try {
            http.delete().uri("/mock/{p}/bookings/{k}", type.path(), key).retrieve().toBodilessEntity();
            return true;
        } catch (HttpClientErrorException.NotFound e) {
            return true;
        } catch (RestClientException e) {
            return false;
        }
    }
}
