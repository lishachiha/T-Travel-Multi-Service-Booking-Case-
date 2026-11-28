package com.team.orchestrator.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.team.orchestrator.model.StepRow;
import com.team.orchestrator.model.StepStatus;
import com.team.orchestrator.model.StepType;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class CatalogService {

    public record Option(int index, String title, int price) {}

    private final Map<StepType, List<Option>> catalog = new EnumMap<>(StepType.class);

    public CatalogService() {
        catalog.put(StepType.FLIGHT, List.of(
                new Option(0, "Прямой рейс", 18900),
                new Option(1, "Рейс с пересадкой", 12400),
                new Option(2, "Ночной рейс", 15200)));
        catalog.put(StepType.HOTEL, List.of(
                new Option(0, "Отель Central 4★", 42000),
                new Option(1, "Отель Park 3★", 31000),
                new Option(2, "Апарт-отель Loft", 36500)));
        catalog.put(StepType.INSURANCE, List.of(
                new Option(0, "Страховка Стандарт", 1900),
                new Option(1, "Страховка Расширенная", 3400)));
        catalog.put(StepType.TRANSFER, List.of(
                new Option(0, "Трансфер Комфорт", 3500),
                new Option(1, "Трансфер Эконом", 2200),
                new Option(2, "Групповой трансфер", 1200)));
    }

    public Map<StepType, List<Option>> all() { return catalog; }

    public List<Option> options(StepType type) { return catalog.get(type); }

    public Option option(StepType type, int index) {
        return options(type).stream().filter(o -> o.index() == index).findFirst().orElse(null);
    }

    public int price(StepType type, int index) {
        Option o = option(type, index);
        return o == null ? 0 : o.price();
    }

    /** Варианты, по которым поставщик ещё не отказывал. refusedCsv = "0,2". */
    public List<Option> available(StepType type, String refusedCsv) {
        Set<Integer> refused = new HashSet<>();
        if (refusedCsv != null && !refusedCsv.isBlank()) {
            for (String p : refusedCsv.split(",")) refused.add(Integer.parseInt(p.trim()));
        }
        return options(type).stream().filter(o -> !refused.contains(o.index())).toList();
    }

    /** Стоимость актуального состава: без исключённых и не выбранных услуг. */
    public int total(JsonNode payload, List<StepRow> steps) {
        int sum = 0;
        for (StepRow s : steps) {
            if (s.status() == StepStatus.EXCLUDED) continue;
            if (s.type() == StepType.INSURANCE && !payload.path("insurance").asBoolean(true)) continue;
            if (s.type() == StepType.TRANSFER && !payload.path("transfer").asBoolean(true)) continue;
            sum += price(s.type(), s.optionIndex());
        }
        return sum;
    }
}
