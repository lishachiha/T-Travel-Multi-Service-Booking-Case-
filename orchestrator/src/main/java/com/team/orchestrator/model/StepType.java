package com.team.orchestrator.model;

public enum StepType {
    FLIGHT("flight", "Авиабилет", false),
    HOTEL("hotel", "Гостиница", false),
    INSURANCE("insurance", "Страховка", true),
    TRANSFER("transfer", "Трансфер", true);

    private final String path;
    private final String title;
    private final boolean optional;

    StepType(String path, String title, boolean optional) {
        this.path = path;
        this.title = title;
        this.optional = optional;
    }

    public String path() { return path; }
    public String title() { return title; }
    public boolean optional() { return optional; }
}
