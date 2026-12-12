package com.sitemonitor.service.grafana;

import java.util.List;

/**
 * Grafana panosu üretiminin girdileri (2026-10-18) — {@link GrafanaDashboardSettings#current} kayıtlı ayarlardan kurar,
 * testler elle kurar. Hepsi doğrulanmış değerdir ({@link GrafanaDashboardSettings#validateAll}).
 *
 * @param title        pano başlığı (boş → dile göre varsayılan)
 * @param uid          Grafana pano kimliği (içe aktarmada aynı uid = aynı pano, üzerine yazılır)
 * @param linkBaseUrl  SiteMonitor'e dönen bağlantıların kökü (sonunda {@code /} yok; boş → bağlantı göreli olmaz, dışarıda
 *                     kalır — üretici o zaman bağlantı yazmaz)
 * @param selector     her sorguya eklenen Prometheus etiket eşleyicisi ({@code namespace="site-monitor-prod"}); boş olabilir
 * @param timeFrom     varsayılan zaman aralığının başı ({@code now-24h})
 * @param refresh      otomatik yenileme ({@code 1m})
 * @param language     pano metinlerinin dili ({@code tr} | {@code en})
 * @param sections     açık bölümler ({@link GrafanaDashboardGenerator#SECTIONS} sırasıyla)
 * @param perMonitor   izleme / sertifika / alarm başına paneller (aktarıcının {@code per-monitor} serilerini okur)
 * @param defaultTeam  takım süzgecinin varsayılan değeri (takım adı; boş = Tümü)
 * @param topN         "en yavaş / en az kalan" panellerinin varsayılan satır sayısı
 * @param appVersion   SiteMonitor sürümü (açıklamaya yazılır; içerik özetine girmez)
 * @param slaTarget    kurum SLA hedefi (%) — erişilebilirlik / başarı panellerinin eşikleri (R1, rapor B4)
 * @param pqcTeamTarget takım kuantum hazırlık puanı hedefi 0–100 (paket G3; {@code site.monitor.pqc.team-target}) —
 *                     takım puanı panelinin eşiği
 */
public record GrafanaDashboardOptions(String title, String uid, String linkBaseUrl, String selector, String timeFrom,
                                      String refresh, String language, List<String> sections, boolean perMonitor,
                                      String defaultTeam, int topN, String appVersion, double slaTarget,
                                      int pqcTeamTarget) {

    /** Varsayılan kurum SLA hedefi (%) — {@code site.monitor.sla.target-pct} ile aynı. */
    public static final double DEFAULT_SLA_TARGET = 99.9;

    public GrafanaDashboardOptions {
        sections = sections == null ? List.of() : List.copyOf(sections);
        if (Double.isNaN(slaTarget) || Double.isInfinite(slaTarget)) slaTarget = DEFAULT_SLA_TARGET;
        slaTarget = Math.max(0d, Math.min(100d, slaTarget));
        pqcTeamTarget = com.sitemonitor.service.crypto.PqcTeamScore.targetOrDefault(pqcTeamTarget);
    }

    /** Paket G3 öncesi çağıranlar — varsayılan takım kuantum hedefi ({@code PqcTeamScore.DEFAULT_TARGET}). */
    public GrafanaDashboardOptions(String title, String uid, String linkBaseUrl, String selector, String timeFrom,
                                   String refresh, String language, List<String> sections, boolean perMonitor,
                                   String defaultTeam, int topN, String appVersion, double slaTarget) {
        this(title, uid, linkBaseUrl, selector, timeFrom, refresh, language, sections, perMonitor, defaultTeam, topN,
                appVersion, slaTarget, com.sitemonitor.service.crypto.PqcTeamScore.DEFAULT_TARGET);
    }

    /** R1 (2026-12-03): SLA hedefi verilmeyen eski çağıranlar — varsayılan hedef ({@value #DEFAULT_SLA_TARGET}). */
    public GrafanaDashboardOptions(String title, String uid, String linkBaseUrl, String selector, String timeFrom,
                                   String refresh, String language, List<String> sections, boolean perMonitor,
                                   String defaultTeam, int topN, String appVersion) {
        this(title, uid, linkBaseUrl, selector, timeFrom, refresh, language, sections, perMonitor, defaultTeam, topN,
                appVersion, DEFAULT_SLA_TARGET);
    }

    public boolean english() {
        return "en".equals(language);
    }

    public boolean has(String section) {
        return sections.contains(section);
    }
}
