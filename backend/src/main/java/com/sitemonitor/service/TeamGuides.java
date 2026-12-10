package com.sitemonitor.service;

import java.util.List;

/**
 * Takım × aile kılavuzu sabitleri (İ3 §13). Aile adları {@link MonitorRefResolver#family} ile AYNIDIR ve KALICIDIR
 * (veritabanında saklanır); ön yüz listesi {@code teamGuidesModel.FAMILIES} bunun aynasıdır (kapı testi okur).
 */
public final class TeamGuides {

    private TeamGuides() { }

    /** Sıra = Takımlar sayfasındaki sıra. "cert" = sertifika ailesi + erişilebilirlik. */
    public static final List<String> FAMILIES = List.of(
            "http", "keyword", "page", "pagespeed", "ping", "port", "dns", "domain",
            "scripted", "dbquery", "heartbeat", "cert");

    /** Metin üst sınırı (markdown karakteri) — izleme rehberiyle aynı ölçek. */
    public static final int MAX_CHARS = 20_000;

    public static boolean known(String family) {
        return family != null && FAMILIES.contains(family);
    }
}
