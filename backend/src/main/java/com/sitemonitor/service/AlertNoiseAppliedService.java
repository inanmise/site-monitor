package com.sitemonitor.service;

import com.sitemonitor.repository.MonitorChangeLogRepository;
import com.sitemonitor.service.evalstate.EvalStateSql;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Gürültü önerisinin "uygulandı mı?" bilgisi (R3 Öneri 8 gürültü paneli parçası, 2026-12-10): hedefe bağlı bir öneride,
 * öneri penceresi İÇİNDE o hedefin (görülebilir) izlemesinde bir yapılandırma değişikliği (değişiklik geçmişinde UPDATE /
 * RESTORE) olduysa son değişiklikten ÖNCEKİ ve SONRAKİ eşit süredeki alarm sayıları karşılaştırılır.
 *
 * <p>Uydurma yüzde YOK: pencere {@value #MIN_WINDOW_HOURS} saatten kısaysa ya da değişiklik öncesi alarm sayısı
 * {@value #MIN_BEFORE}'ten azsa durum {@code early} ("henüz erken") ve {@code change_pct} null. Yalnız duraklatma / sürdürme
 * satırı ({@code active} açık ↔ kapalı) yapılandırma düzeltmesi sayılmaz — alarm sayısını yapay düşürür.
 *
 * <p><b>Maliyet:</b> sabit — bir {@code monitorsOn} çağrısı (hedef başına değil, toplu) + TEK toplu değişiklik geçmişi
 * okuması ({@code GROUP BY} ile en son değişiklik); sayımlar panelin zaten bellekte olan alarm listesinden. Okuma hatası
 * → öneriye {@code applied_unavailable: true} (asla "değişiklik yok").
 */
@Service
@Slf4j
public class AlertNoiseAppliedService {

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    public static final int MIN_WINDOW_HOURS = 24;
    public static final int MIN_BEFORE = 3;
    static final int MAX_MONITORS = 400;
    static final int QUERY_TIMEOUT_S = 10;
    /** Durum kodları (kalıcı; frontend {@code noise.applied.<state>}). */
    public static final String MEASURED = "measured", EARLY = "early";

    private final JdbcTemplate jdbc;
    private final AlertKeyOwnershipService ownership;

    public AlertNoiseAppliedService(JdbcTemplate jdbc, AlertKeyOwnershipService ownership) {
        this.jdbc = EvalStateSql.withQueryTimeout(jdbc, QUERY_TIMEOUT_S);
        this.ownership = ownership;
    }

    /** Değişiklik geçmişi türü — izleme yol adından (sertifika envanteri {@code INVENTORY}); bilinmeyen null. */
    static String kindOf(String monitorType) {
        if (monitorType == null) return null;
        if ("cert".equals(monitorType)) return MonitorHistoryService.INVENTORY;
        if ("inventory".equals(monitorType) || "group".equals(monitorType) || "maintenance".equals(monitorType)) return null;
        return MonitorHistoryService.KIND_BY_PATH.get(monitorType);
    }

    /**
     * Önerilere {@code applied} ekler (yerinde). {@code opened}: {@code hedef|alarm tipi} → açılış anları (panelin görülebilir
     * alarmları). {@code since}: öneri penceresinin başı.
     */
    public void annotate(List<Map<String, Object>> suggestions, Map<String, List<Instant>> opened, Instant since, Instant now,
                         Predicate<Long> canViewTeam) {
        if (suggestions == null || suggestions.isEmpty() || since == null || now == null) return;
        List<Map<String, Object>> targeted = new ArrayList<>();
        Set<String> targets = new LinkedHashSet<>();
        for (Map<String, Object> s : suggestions) {
            Object target = s.get("target"), mt = s.get("monitor_type"), type = s.get("type");
            if (!(target instanceof String t) || !(mt instanceof String m) || type == null || kindOf(m) == null) continue;
            targeted.add(s);
            targets.add(t);
        }
        if (targeted.isEmpty()) return;
        // Hedef → (tür → görülebilir izleme kimlikleri)
        Map<String, Map<String, List<Long>>> visible = new HashMap<>();
        Map<String, Set<Long>> idsByKind = new LinkedHashMap<>();
        Map<String, Instant> latest = new HashMap<>();   // "KIND#id" → en son yapılandırma değişikliği
        try {
            for (AlertKeyOwnershipService.KeyMonitor km : ownership.monitorsOn(targets, MAX_MONITORS)) {
                if (km.id() == null || km.teamId() == null || !canViewTeam.test(km.teamId())) continue;
                String kind = kindOf(km.type());
                if (kind == null) continue;
                visible.computeIfAbsent(km.key(), k -> new HashMap<>()).computeIfAbsent(km.type(), k -> new ArrayList<>()).add(km.id());
                idsByKind.computeIfAbsent(kind, k -> new LinkedHashSet<>()).add(km.id());
            }
            readLatestChanges(idsByKind, since, now, latest);
        } catch (Exception e) {
            log.debug("noise: öneri uygulanma bilgisi okunamadı: {}", e.toString());
            for (Map<String, Object> s : targeted) s.put("applied_unavailable", true);
            return;
        }
        for (Map<String, Object> s : targeted) {
            String target = (String) s.get("target"), mt = (String) s.get("monitor_type");
            String kind = kindOf(mt);
            List<Long> ids = visible.getOrDefault(target, Map.of()).getOrDefault(mt, List.of());
            Instant change = null;
            Long monitorId = null;
            for (Long id : ids) {
                Instant c = latest.get(kind + "#" + id);
                if (c != null && (change == null || c.isAfter(change))) { change = c; monitorId = id; }
            }
            if (change == null) continue;
            List<Instant> times = opened.getOrDefault(target + "|" + s.get("type"), List.of());
            s.put("applied", compare(change, monitorId, mt, times, since, now));
        }
    }

    /** Tek toplu okuma: türlere göre kimlikler, pencere içindeki UPDATE / RESTORE satırlarının en yenisi. */
    void readLatestChanges(Map<String, Set<Long>> idsByKind, Instant since, Instant now, Map<String, Instant> out) {
        if (idsByKind.isEmpty()) return;
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(ISO.format(since));
        args.add(ISO.format(now));
        args.add(MonitorChangeLogRepository.ACTIVE_PAUSED);
        args.add(MonitorChangeLogRepository.ACTIVE_RESUMED);
        for (Map.Entry<String, Set<Long>> e : idsByKind.entrySet()) {
            if (where.length() > 0) where.append(" OR ");
            where.append("(resource_kind = ? AND resource_id IN (")
                 .append(String.join(",", Collections.nCopies(e.getValue().size(), "?"))).append("))");
            args.add(e.getKey());
            args.addAll(e.getValue());
        }
        String sql = "SELECT resource_kind, resource_id, MAX(created_at) AS last_at FROM monitor_change_log"
                + " WHERE event_type IN ('UPDATE', 'RESTORE') AND created_at >= ? AND created_at <= ?"
                + " AND (changes IS NULL OR (changes NOT LIKE ? AND changes NOT LIKE ?))"
                + " AND (" + where + ") GROUP BY resource_kind, resource_id";
        jdbc.query(sql, rs -> {
            Instant at = parse(rs.getString("last_at"));
            if (at != null) out.put(rs.getString("resource_kind") + "#" + rs.getLong("resource_id"), at);
        }, args.toArray());
    }

    /**
     * Değişiklikten önceki ve sonraki EŞİT süre (değişiklikten şimdiye kadar geçen süre ile pencere başından değişikliğe kadar
     * geçen sürenin küçüğü) içindeki alarm sayısı.
     */
    static Map<String, Object> compare(Instant change, Long monitorId, String monitorType, List<Instant> times, Instant since, Instant now) {
        long afterSpan = Math.max(0, Duration.between(change, now).getSeconds());
        long beforeSpan = Math.max(0, Duration.between(since, change).getSeconds());
        long w = Math.min(afterSpan, beforeSpan);
        Instant from = change.minusSeconds(w), to = change.plusSeconds(w);
        int before = 0, after = 0;
        for (Instant t : times) {
            if (t == null) continue;
            if (!t.isBefore(from) && t.isBefore(change)) before++;
            else if (!t.isBefore(change) && t.isBefore(to)) after++;
        }
        boolean measured = w >= MIN_WINDOW_HOURS * 3600L && before >= MIN_BEFORE;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", ISO.format(change));
        m.put("monitor_id", monitorId);
        m.put("monitor_type", monitorType);
        m.put("window_hours", w / 3600);
        m.put("before", before);
        m.put("after", after);
        m.put("change_pct", measured ? Math.round((after - before) * 100.0 / before) : null);
        m.put("state", measured ? MEASURED : EARLY);
        return m;
    }

    private static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return Instant.parse(iso.endsWith("Z") ? iso : iso + "Z"); } catch (Exception e) { return null; }
    }
}
