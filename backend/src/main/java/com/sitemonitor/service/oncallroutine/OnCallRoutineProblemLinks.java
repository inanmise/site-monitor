package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Sorun ↔ izleme / alarm bağı (2026-12-11, paket B). Bağlı kaydın adı yalnız okuyan onu GÖREBİLİYORSA döner; göremiyorsa
 * kart yalnız "görme yetkin yok" der (ad / kimlik YOK). Okuma kuralları:
 * <ul>
 *   <li><b>İzleme</b>: {@code monitoring.read/view} + {@code SessionScope.canViewMonitoring} (izlemenin etkin takımı ya da
 *       envanter UG takımı) — izleme listelerinin kuralı.</li>
 *   <li><b>Alarm</b>: {@code alerts.read/view} + (global görüntüleyici / 7/24 operatörü, ya da damgalı takım ya da alan adının
 *       envanter SY/UG takımı görüş + paylaşım kapsamında) — Alarm Geçmişi okuma kuralı.</li>
 * </ul>
 * Kararı çağıranın {@link Viewer}'ı verir (oturuma bağlı, bu sınıf oturum bilmez). Sorgu sayısı sabit: türü bulunan izleme
 * tabloları (tür başına bir okuma), en çok bir alarm okuması ve bir envanter okuması — kart başına sorgu YOK. Her ifade 5 sn
 * sorgu zaman aşımlı kendi şablonunda koşar.
 */
@Slf4j
@Component
public class OnCallRoutineProblemLinks {

    /** Sorgu zaman aşımı (sn). */
    static final int QUERY_TIMEOUT_SECONDS = 5;
    /** Arama: tür başına okunan en çok aday (görünürlük süzmesinden önce). */
    static final int SEARCH_PER_TYPE = 200;
    /** Arama: kapalı alarmlar en çok bu kadar gün geriye. */
    static final int ALERT_SEARCH_DAYS = 30;
    /** Arama metni sınırı. */
    public static final int SEARCH_MAX_CHARS = 100;

    /** Okuyanın görünürlük kuralı (oturumdan kurulur). */
    public interface Viewer {
        /** İzleme okunabilir mi (izin + kapsam). */
        boolean monitor(Long teamId, Long ugTeamId);

        /** Alarm okunabilir mi — sahip takımlar (damga + envanter SY/UG). */
        boolean alert(Set<Long> ownerTeamIds);

        /** Hiçbir şeyi göremeyen (testler / eski çağıranlar). */
        Viewer NONE = new Viewer() {
            @Override public boolean monitor(Long teamId, Long ugTeamId) { return false; }
            @Override public boolean alert(Set<Long> ownerTeamIds) { return false; }
        };
    }

    private final JdbcTemplate jdbc;
    private final NocMonitorDirectory directory;

    @Autowired
    public OnCallRoutineProblemLinks(DataSource dataSource) {
        this(timed(dataSource));
    }

    OnCallRoutineProblemLinks(JdbcTemplate timed) {
        this.jdbc = timed;
        this.directory = new NocMonitorDirectory(timed);
    }

    private static JdbcTemplate timed(DataSource ds) {
        JdbcTemplate t = new JdbcTemplate(ds);
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return t;
    }

    /** Bağlı bir alarmın okunan satırı. */
    record AlertRow(long id, String domain, String type, String level, boolean resolved, Long teamId, String createdAt) { }

    /**
     * Kartların {@code link} alanı: problem kimliği → tel. Bağ yoksa anahtar YOK. Kayıt silinmişse {@code missing:true};
     * okunamıyorsa {@code hidden:true} (ad / kimlik yok); okuma hatasında {@code unavailable:true} (bilinmiyor).
     */
    public Map<Long, Map<String, Object>> wire(List<ProblemRow> list, Viewer viewer) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        if (list == null || list.isEmpty()) return out;
        Viewer v = viewer == null ? Viewer.NONE : viewer;
        Map<NocType, Set<Long>> wantMon = new EnumMap<>(NocType.class);
        Set<Long> wantAlert = new LinkedHashSet<>();
        for (ProblemRow pr : list) {
            if (pr.linkKind() == null || pr.linkRefId() == null) continue;
            if (OnCallRoutineCodes.LINK_MONITOR.equals(pr.linkKind())) {
                NocType t = NocType.parse(pr.linkType());
                if (t != null) wantMon.computeIfAbsent(t, k -> new LinkedHashSet<>()).add(pr.linkRefId());
            } else if (OnCallRoutineCodes.LINK_ALERT.equals(pr.linkKind())) {
                wantAlert.add(pr.linkRefId());
            }
        }
        if (wantMon.isEmpty() && wantAlert.isEmpty()) return out;
        Map<String, NocMonitorDirectory.Row> mons = null;
        Map<Long, AlertRow> alerts = null;
        Map<String, Long[]> inv = null;
        boolean monFail = false;
        boolean alertFail = false;
        if (!wantMon.isEmpty()) {
            try {
                mons = new HashMap<>();
                for (NocMonitorDirectory.Row r : directory.byIds(wantMon)) mons.put(r.key(), r);
            } catch (RuntimeException e) {
                monFail = true;
                log.warn("Nöbet rutini sorun bağları: izlemeler okunamadı ({})", e.getClass().getSimpleName());
            }
        }
        if (!wantAlert.isEmpty()) {
            try {
                alerts = alertsByIds(wantAlert);
                Set<String> domains = new LinkedHashSet<>();
                for (AlertRow a : alerts.values()) if (a.domain() != null) domains.add(a.domain());
                inv = inventoryOwners(domains);
            } catch (RuntimeException e) {
                alertFail = true;
                log.warn("Nöbet rutini sorun bağları: alarmlar okunamadı ({})", e.getClass().getSimpleName());
            }
        }
        for (ProblemRow pr : list) {
            if (pr.linkKind() == null || pr.linkRefId() == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", pr.linkKind());
            if (OnCallRoutineCodes.LINK_MONITOR.equals(pr.linkKind())) {
                NocType t = NocType.parse(pr.linkType());
                m.put("type", t == null ? null : t.name().toLowerCase(Locale.ROOT));
                if (t == null) {
                    m.put("missing", true);
                } else if (monFail) {
                    m.put("unavailable", true);
                } else {
                    NocMonitorDirectory.Row r = mons.get(t.name() + ":" + pr.linkRefId());
                    if (r == null) m.put("missing", true);
                    else if (!v.monitor(r.teamId(), r.ugTeamId())) m.put("hidden", true);
                    else monitorFields(m, r);
                }
            } else {
                m.put("type", null);
                if (alertFail) {
                    m.put("unavailable", true);
                } else {
                    AlertRow a = alerts.get(pr.linkRefId());
                    if (a == null) m.put("missing", true);
                    else if (!v.alert(owners(a, inv))) m.put("hidden", true);
                    else alertFields(m, a);
                }
            }
            out.put(pr.id(), m);
        }
        return out;
    }

    /** Yazma doğrulaması: bağlanacak kayıt var mı ve okuyan görebiliyor mu. Görünmeyen / yok → null. */
    public Map<String, Object> resolveVisible(String kind, NocType type, long id, Viewer viewer) {
        Viewer v = viewer == null ? Viewer.NONE : viewer;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        if (OnCallRoutineCodes.LINK_MONITOR.equals(kind)) {
            if (type == null) return null;
            NocMonitorDirectory.Row r = directory.find(type, id);
            if (r == null || !v.monitor(r.teamId(), r.ugTeamId())) return null;
            m.put("type", type.name().toLowerCase(Locale.ROOT));
            monitorFields(m, r);
            return m;
        }
        Map<Long, AlertRow> a = alertsByIds(List.of(id));
        AlertRow row = a.get(id);
        if (row == null) return null;
        Map<String, Long[]> inv = inventoryOwners(row.domain() == null ? Set.of() : Set.of(row.domain()));
        if (!v.alert(owners(row, inv))) return null;
        m.put("type", null);
        alertFields(m, row);
        return m;
    }

    /**
     * Seçici araması: yalnız okuyanın görebildiği kayıtlar, en çok {@link OnCallRoutineCodes#LINK_SEARCH_MAX}. İzleme: ad ya da
     * hedef içinde geçen (tür başına en çok {@link #SEARCH_PER_TYPE} aday, en yeni önce). Alarm: {@code #id} / sayı → o alarm;
     * değilse hedef içinde geçen — açıklar önce, kapalılar son {@link #ALERT_SEARCH_DAYS} gün.
     */
    public List<Map<String, Object>> search(String kind, String rawQuery, Viewer viewer, Instant now) {
        Viewer v = viewer == null ? Viewer.NONE : viewer;
        String q = rawQuery == null ? "" : rawQuery.trim();
        if (q.length() > SEARCH_MAX_CHARS) q = q.substring(0, SEARCH_MAX_CHARS);
        List<Map<String, Object>> out = new ArrayList<>();
        if (OnCallRoutineCodes.LINK_MONITOR.equals(kind)) {
            if (q.length() < 2) return out;
            String like = "%" + escapeLike(q.toLowerCase(Locale.ROOT)) + "%";
            for (NocType t : NocType.values()) {
                if (out.size() >= OnCallRoutineCodes.LINK_SEARCH_MAX) break;
                for (NocMonitorDirectory.Row r : directory.search(t, like, SEARCH_PER_TYPE)) {
                    if (out.size() >= OnCallRoutineCodes.LINK_SEARCH_MAX) break;
                    if (!v.monitor(r.teamId(), r.ugTeamId())) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("kind", OnCallRoutineCodes.LINK_MONITOR);
                    m.put("type", t.name().toLowerCase(Locale.ROOT));
                    monitorFields(m, r);
                    out.add(m);
                }
            }
            return out;
        }
        String digits = q.startsWith("#") ? q.substring(1).trim() : q;
        List<AlertRow> rows = new ArrayList<>();
        if (!digits.isEmpty() && digits.length() <= 18 && digits.chars().allMatch(Character::isDigit)) {
            rows.addAll(alertsByIds(List.of(Long.parseLong(digits))).values());
        } else {
            if (q.length() < 2) return out;
            String like = "%" + escapeLike(q.toLowerCase(Locale.ROOT)) + "%";
            rows.addAll(jdbc.query("SELECT id, domain, alert_type, alert_level, resolved, team_id, created_at FROM alert_events "
                    + "WHERE resolved = FALSE AND LOWER(domain) LIKE ? ESCAPE '!' ORDER BY id DESC LIMIT ?", this::alertRow,
                    like, SEARCH_PER_TYPE));
            String since = OnCallRoutineStore.ts(now.minus(ALERT_SEARCH_DAYS, ChronoUnit.DAYS));
            rows.addAll(jdbc.query("SELECT id, domain, alert_type, alert_level, resolved, team_id, created_at FROM alert_events "
                    + "WHERE resolved = TRUE AND created_at >= ? AND LOWER(domain) LIKE ? ESCAPE '!' ORDER BY id DESC LIMIT ?",
                    this::alertRow, since, like, SEARCH_PER_TYPE));
        }
        Set<String> domains = new LinkedHashSet<>();
        for (AlertRow a : rows) if (a.domain() != null) domains.add(a.domain());
        Map<String, Long[]> inv = inventoryOwners(domains);
        for (AlertRow a : rows) {
            if (out.size() >= OnCallRoutineCodes.LINK_SEARCH_MAX) break;
            if (!v.alert(owners(a, inv))) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", OnCallRoutineCodes.LINK_ALERT);
            m.put("type", null);
            alertFields(m, a);
            out.add(m);
        }
        return out;
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────

    private static void monitorFields(Map<String, Object> m, NocMonitorDirectory.Row r) {
        m.put("id", r.id());
        m.put("name", r.name());
        m.put("target", r.target());
        m.put("active", r.active());
    }

    private static void alertFields(Map<String, Object> m, AlertRow a) {
        m.put("id", a.id());
        m.put("name", a.domain());
        m.put("alert_type", a.type());
        m.put("level", a.level());
        m.put("resolved", a.resolved());
        m.put("opened_at", OnCallRoutineWire.z(a.createdAt()));
    }

    static Set<Long> owners(AlertRow a, Map<String, Long[]> inv) {
        Set<Long> ids = new LinkedHashSet<>();
        if (a.teamId() != null) ids.add(a.teamId());
        Long[] o = inv == null || a.domain() == null ? null : inv.get(a.domain());
        if (o != null) {
            if (o[0] != null) ids.add(o[0]);
            if (o[1] != null) ids.add(o[1]);
        }
        return ids;
    }

    private AlertRow alertRow(ResultSet rs, int n) throws SQLException {
        long team = rs.getLong("team_id");
        Long teamId = rs.wasNull() ? null : team;
        return new AlertRow(rs.getLong("id"), rs.getString("domain"), rs.getString("alert_type"), rs.getString("alert_level"),
                rs.getBoolean("resolved"), teamId, rs.getString("created_at"));
    }

    Map<Long, AlertRow> alertsByIds(Collection<Long> ids) {
        Map<Long, AlertRow> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        List<Long> list = new ArrayList<>(ids);
        String marks = String.join(",", Collections.nCopies(list.size(), "?"));
        for (AlertRow a : jdbc.query("SELECT id, domain, alert_type, alert_level, resolved, team_id, created_at FROM alert_events "
                + "WHERE id IN (" + marks + ")", this::alertRow, list.toArray())) {
            out.put(a.id(), a);
        }
        return out;
    }

    /** Alan adı → [SY, UG] (Alarm Geçmişi okuma kuralı: alan adının envanter kaydı). */
    Map<String, Long[]> inventoryOwners(Collection<String> domains) {
        Map<String, Long[]> out = new HashMap<>();
        if (domains == null || domains.isEmpty()) return out;
        List<String> list = new ArrayList<>(domains);
        String marks = String.join(",", Collections.nCopies(list.size(), "?"));
        jdbc.query("SELECT domain, team_id, ug_team_id FROM certificate_inventory WHERE domain IN (" + marks + ")",
                (ResultSet rs) -> {
                    long t = rs.getLong(2);
                    Long sy = rs.wasNull() ? null : t;
                    long u = rs.getLong(3);
                    Long ug = rs.wasNull() ? null : u;
                    out.putIfAbsent(rs.getString(1), new Long[] {sy, ug});
                }, list.toArray());
        return out;
    }

    /** LIKE kaçışı ({@code !} kaçış karakteri). */
    static String escapeLike(String s) {
        StringBuilder b = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '!' || c == '%' || c == '_') b.append('!');
            b.append(c);
        }
        return b.toString();
    }
}
