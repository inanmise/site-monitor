package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.keyword.KeywordFold;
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

        /**
         * Türe göre izleme okuma (2026-12-11, inceleme B8): SSL bağı sertifika envanteridir — denetleyici bunu
         * {@code inventory.list/view} ile ezer. Varsayılan = {@link #monitor(Long, Long)}.
         */
        default boolean monitor(NocType type, Long teamId, Long ugTeamId) { return monitor(teamId, ugTeamId); }

        /**
         * Arama SQL ön süzgeci (inceleme B4): bu türün kayıtlarını okuyanın göreceği takımlar — ÜST küme, karar yine
         * {@link #monitor(NocType, Long, Long)}'da. {@code null} = süzme yok (tümü), boş = izin yok, sorgu gitmez.
         */
        default Collection<Long> monitorScope(NocType type) { return null; }

        /** Alarm araması için aynı ön süzgeç (damgalı takım ya da envanter SY / UG). {@code null} = tümü, boş = hiç. */
        default Collection<Long> alertScope() { return null; }

        /**
         * Bu tür kayıtları okuma İZNİ var mı (kapsamdan bağımsız) — "kayıt silinmiş" yalnız izni olana söylenir, izni
         * olmayana bağ yalnız "görme yetkin yok" (tür yok) olarak gider (inceleme B7).
         */
        default boolean canReadKind(String kind, NocType type) { return true; }

        /**
         * Görevden "Şimdi kontrol et" (2026-12-25, N-B): izlemenin MEVCUT elle tetik ucunun kapısı — izin ({@code
         * monitoring.trigger/execute}, k6 {@code monitoring.scripted/execute}) + etkin takımda çalıştırma kapsamı; SSL için
         * envanter görüş kapsamı (ya da EXECUTE paylaşımı). Varsayılan = hayır.
         */
        default boolean canTrigger(NocType type, Long teamId, Long ugTeamId) { return false; }

        /** İzin denetimi (görev işaretlenirken sinyal anlık görüntüsü — okuyanın göremediği sayaç gizli kalır). */
        default boolean allows(String resource, String action) { return false; }

        /** Hiçbir şeyi göremeyen (testler / eski çağıranlar). */
        Viewer NONE = new Viewer() {
            @Override public boolean monitor(Long teamId, Long ugTeamId) { return false; }
            @Override public boolean alert(Set<Long> ownerTeamIds) { return false; }
            @Override public Collection<Long> monitorScope(NocType type) { return List.of(); }
            @Override public Collection<Long> alertScope() { return List.of(); }
            @Override public boolean canReadKind(String kind, NocType type) { return false; }
        };
    }

    /** Arama yanıtı: görünür kayıtlar + {@code truncated} = sınır doldu, eşleşen daha fazla kayıt olabilir. */
    public record SearchResult(List<Map<String, Object>> items, boolean truncated) { }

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
        Set<NocType> failedTypes = java.util.EnumSet.noneOf(NocType.class);
        if (!wantMon.isEmpty()) {
            try {
                mons = new HashMap<>();
                for (NocMonitorDirectory.Row r : directory.byIds(wantMon, failedTypes)) mons.put(r.key(), r);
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
            // Tür yalnız kayıt görünürken ya da okuyanın o türü okuma izni varken gider; izni olmayana "silinmiş" de
            // söylenmez, yalnız "görme yetkin yok" (inceleme B7). Okunamayan tür "bilinmiyor"dur, "silinmiş" değil (B2).
            if (OnCallRoutineCodes.LINK_MONITOR.equals(pr.linkKind())) {
                NocType t = NocType.parse(pr.linkType());
                boolean mayRead = t != null && v.canReadKind(OnCallRoutineCodes.LINK_MONITOR, t);
                m.put("type", mayRead ? t.name().toLowerCase(Locale.ROOT) : null);
                if (t == null) {
                    m.put("missing", true);
                } else if (monFail || failedTypes.contains(t)) {
                    m.put("unavailable", true);
                } else {
                    NocMonitorDirectory.Row r = mons.get(t.name() + ":" + pr.linkRefId());
                    if (r != null && v.monitor(t, r.teamId(), r.ugTeamId())) {
                        monitorFields(m, r);
                    } else if (r == null && mayRead) {
                        m.put("missing", true);
                    } else {
                        m.put("type", null);
                        m.put("hidden", true);
                    }
                }
            } else {
                m.put("type", null);
                boolean mayRead = v.canReadKind(OnCallRoutineCodes.LINK_ALERT, null);
                if (alertFail) {
                    m.put("unavailable", true);
                } else {
                    AlertRow a = alerts.get(pr.linkRefId());
                    if (a != null && v.alert(owners(a, inv))) alertFields(m, a);
                    else if (a == null && mayRead) m.put("missing", true);
                    else m.put("hidden", true);
                }
            }
            out.put(pr.id(), m);
        }
        return out;
    }

    /**
     * Görev izleme bağlarının satırları (N-B, 2026-12-25) — gün sayfası başına TEK okuma (zaman aşımlı şablon). Okunamayan
     * tür {@code failedTypes}'a eklenir ("bilinmiyor", "silinmiş" değil).
     */
    public List<NocMonitorDirectory.Row> monitorRows(Map<NocType, ? extends Collection<Long>> wanted, Set<NocType> failedTypes) {
        return directory.byIds(wanted, failedTypes);
    }

    /** Tek görev izleme bağı satırı (yoksa null) — şablon kaydı ve "Şimdi kontrol et" doğrulaması. */
    public NocMonitorDirectory.Row monitorRow(NocType type, long id) {
        return type == null ? null : directory.find(type, id);
    }

    /** Yazma doğrulaması: bağlanacak kayıt var mı ve okuyan görebiliyor mu. Görünmeyen / yok → null. */
    public Map<String, Object> resolveVisible(String kind, NocType type, long id, Viewer viewer) {
        Viewer v = viewer == null ? Viewer.NONE : viewer;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        if (OnCallRoutineCodes.LINK_MONITOR.equals(kind)) {
            if (type == null) return null;
            NocMonitorDirectory.Row r = directory.find(type, id);
            if (r == null || !v.monitor(type, r.teamId(), r.ugTeamId())) return null;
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
     * hedef içinde geçen (tür başına en çok {@link #SEARCH_PER_TYPE} aday, en yeni önce), türler sonuç yerlerini SIRAYLA
     * paylaşır (bir tür 20 yeri tek başına doldurmaz). Alarm: {@code #id} / sayı → o alarm; değilse hedef içinde geçen —
     * açıklar önce, kapalılar son {@link #ALERT_SEARCH_DAYS} gün. Okuyanın kapsamı SQL'e ön süzgeç olarak iner (inceleme
     * B4); bir aday sınırı dolduysa ya da görünür kayıt sonuç sınırını aştıysa {@code truncated} — ekran "eşleşen yok"
     * demez, "aramayı daraltın" der. Türkçe harfler (İ / ı / I / i ve ASCII dışı) SQL'de {@code %} joker olur, kesin
     * eşleşme Java'da {@link KeywordFold} ile (inceleme B12; PostgreSQL C yerel ayarında {@code LOWER('İ')} değişmez).
     */
    public SearchResult search(String kind, String rawQuery, Viewer viewer, Instant now) {
        return search(kind, rawQuery, viewer, now, null);
    }

    /**
     * {@code ownerTeam} verildiyse (N-B şablon görev izleme seçicisi) yalnız o takımın (SY ya da UG) izlemeleri döner —
     * alarm aramasını etkilemez. Süzgeç aday okumasından SONRA uygulanır; aday sınırı dolduysa {@code truncated}.
     */
    public SearchResult search(String kind, String rawQuery, Viewer viewer, Instant now, Long ownerTeam) {
        Viewer v = viewer == null ? Viewer.NONE : viewer;
        String q = rawQuery == null ? "" : rawQuery.trim();
        if (q.length() > SEARCH_MAX_CHARS) q = q.substring(0, SEARCH_MAX_CHARS);
        int max = OnCallRoutineCodes.LINK_SEARCH_MAX;
        if (OnCallRoutineCodes.LINK_MONITOR.equals(kind)) {
            if (q.length() < 2) return new SearchResult(List.of(), false);
            String like = "%" + likePattern(q) + "%";
            String folded = KeywordFold.fold(q);
            boolean truncated = false;
            List<List<Map<String, Object>>> perType = new ArrayList<>();
            for (NocType t : NocType.values()) {
                Collection<Long> scope = v.monitorScope(t);
                if (scope != null && scope.isEmpty()) continue;
                NocMonitorDirectory.SearchResult found = directory.search(t, like, SEARCH_PER_TYPE, scope);
                if (found.more()) truncated = true;
                List<Map<String, Object>> visible = new ArrayList<>();
                for (NocMonitorDirectory.Row r : found.rows()) {
                    if (!matches(folded, r.name()) && !matches(folded, r.target())) continue;
                    if (!v.monitor(t, r.teamId(), r.ugTeamId())) continue;
                    if (ownerTeam != null && !ownerTeam.equals(r.teamId()) && !ownerTeam.equals(r.ugTeamId())) continue;
                    if (visible.size() > max) { truncated = true; break; }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("kind", OnCallRoutineCodes.LINK_MONITOR);
                    m.put("type", t.name().toLowerCase(Locale.ROOT));
                    monitorFields(m, r);
                    visible.add(m);
                }
                if (!visible.isEmpty()) perType.add(visible);
            }
            List<Map<String, Object>> out = roundRobin(perType, max);
            int total = 0;
            for (List<Map<String, Object>> l : perType) total += l.size();
            return new SearchResult(out, truncated || total > out.size());
        }
        String digits = q.startsWith("#") ? q.substring(1).trim() : q;
        List<AlertRow> rows = new ArrayList<>();
        boolean truncated = false;
        Collection<Long> scope = v.alertScope();
        if (scope != null && scope.isEmpty()) return new SearchResult(List.of(), false);
        String folded = null;
        if (!digits.isEmpty() && digits.length() <= 18 && digits.chars().allMatch(Character::isDigit)) {
            rows.addAll(alertsByIds(List.of(Long.parseLong(digits))).values());
        } else {
            if (q.length() < 2) return new SearchResult(List.of(), false);
            folded = KeywordFold.fold(q);
            String like = "%" + likePattern(q) + "%";
            List<Object> args = new ArrayList<>();
            args.add(like);
            String scopeSql = alertScopeSql(scope, args);
            args.add(SEARCH_PER_TYPE);
            List<AlertRow> open = jdbc.query("SELECT id, domain, alert_type, alert_level, resolved, team_id, created_at FROM alert_events "
                    + "WHERE resolved = FALSE AND LOWER(domain) LIKE ? ESCAPE '!'" + scopeSql + " ORDER BY id DESC LIMIT ?",
                    this::alertRow, args.toArray());
            if (open.size() >= SEARCH_PER_TYPE) truncated = true;
            rows.addAll(open);
            // Kapalılar: created_at dizinine göre en yeniden geriye (idx_ae_created_at) — kimlik sırasıyla PK'yi geriye
            // taramak 30 günden eski bütün kapalı alarmları gezebilirdi (inceleme P3).
            List<Object> cargs = new ArrayList<>();
            cargs.add(OnCallRoutineStore.ts(now.minus(ALERT_SEARCH_DAYS, ChronoUnit.DAYS)));
            cargs.add(like);
            String cScope = alertScopeSql(scope, cargs);
            cargs.add(SEARCH_PER_TYPE);
            List<AlertRow> closed = jdbc.query("SELECT id, domain, alert_type, alert_level, resolved, team_id, created_at FROM alert_events "
                    + "WHERE resolved = TRUE AND created_at >= ? AND LOWER(domain) LIKE ? ESCAPE '!'" + cScope
                    + " ORDER BY created_at DESC, id DESC LIMIT ?", this::alertRow, cargs.toArray());
            if (closed.size() >= SEARCH_PER_TYPE) truncated = true;
            rows.addAll(closed);
        }
        Set<String> domains = new LinkedHashSet<>();
        for (AlertRow a : rows) if (a.domain() != null) domains.add(a.domain());
        Map<String, Long[]> inv = inventoryOwners(domains);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AlertRow a : rows) {
            if (folded != null && !matches(folded, a.domain())) continue;
            if (!v.alert(owners(a, inv))) continue;
            if (out.size() >= max) { truncated = true; break; }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", OnCallRoutineCodes.LINK_ALERT);
            m.put("type", null);
            alertFields(m, a);
            out.add(m);
        }
        return new SearchResult(out, truncated);
    }

    /** Türler sonuç yerlerini sırayla paylaşır: her turda her türden bir kayıt, en çok {@code max}. */
    static List<Map<String, Object>> roundRobin(List<List<Map<String, Object>>> perType, int max) {
        List<Map<String, Object>> out = new ArrayList<>();
        int depth = 0;
        boolean any = true;
        while (out.size() < max && any) {
            any = false;
            for (List<Map<String, Object>> l : perType) {
                if (depth < l.size()) {
                    any = true;
                    if (out.size() < max) out.add(l.get(depth));
                }
            }
            depth++;
        }
        return out;
    }

    /** Alarm kapsamı (üst küme): damgalı takım ya da alan adının envanter SY / UG takımı; {@code null} = süzme yok. */
    private static String alertScopeSql(Collection<Long> scope, List<Object> args) {
        if (scope == null) return "";
        String marks = String.join(",", Collections.nCopies(scope.size(), "?"));
        args.addAll(scope);
        args.addAll(scope);
        args.addAll(scope);
        return " AND (team_id IN (" + marks + ") OR domain IN (SELECT ci.domain FROM certificate_inventory ci "
                + "WHERE ci.team_id IN (" + marks + ") OR ci.ug_team_id IN (" + marks + ")))";
    }

    /**
     * Aramanın LIKE kalıbı (baştaki / sondaki {@code %} çağıranın): ASCII küçük harf; İ / I / ı / i ve ASCII dışı her karakter
     * {@code %} olur (art arda olanlar tek {@code %}) — veritabanının {@code LOWER}'ı onları yerel ayara göre hiç katlamayabilir
     * (PostgreSQL C) ya da iki karaktere açabilir (H2 / Java: {@code İ} → {@code i̇}); kalıp her durumda ÜST kümedir. {@code %} /
     * {@code _} / {@code !} kaçışlıdır. Kesin eşleşme {@link #matches} ile Java'da.
     */
    static String likePattern(String q) {
        StringBuilder b = new StringBuilder(q.length() + 4);
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c == 'I' || c == 'i' || c == 'İ' || c == 'ı' || c > 127) {
                if (b.length() == 0 || b.charAt(b.length() - 1) != '%' || endsEscaped(b)) b.append('%');
            } else {
                if (c == '!' || c == '%' || c == '_') b.append('!');
                b.append(Character.toLowerCase(c));
            }
        }
        return b.toString();
    }

    /** Son karakter kaçışlı bir {@code %} mü (o zaman joker değildir). */
    private static boolean endsEscaped(StringBuilder b) {
        return b.length() >= 2 && b.charAt(b.length() - 2) == '!' && b.charAt(b.length() - 1) == '%';
    }

    /** Katlanmış aramanın metin içinde geçip geçmediği (İ / ı / I / i eşit). */
    static boolean matches(String foldedQuery, String text) {
        return text != null && KeywordFold.fold(text).contains(foldedQuery);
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
