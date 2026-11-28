package com.team.orchestrator.catalog;

import com.team.orchestrator.model.StepType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class CatalogController {

    private final CatalogService catalog;

    public CatalogController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/catalog/flights")
    public List<CatalogService.Option> flights() { return catalog.options(StepType.FLIGHT); }

    @GetMapping("/catalog/hotels")
    public List<CatalogService.Option> hotels() { return catalog.options(StepType.HOTEL); }

    @GetMapping("/catalog/insurance")
    public List<CatalogService.Option> insurance() { return catalog.options(StepType.INSURANCE); }

    @GetMapping("/catalog/transfers")
    public List<CatalogService.Option> transfers() { return catalog.options(StepType.TRANSFER); }
}
