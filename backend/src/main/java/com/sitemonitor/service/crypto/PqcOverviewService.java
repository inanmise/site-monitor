package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.util.TtlMemo;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi analiz sayfası (paket D, 2026-12-11): {@code GET /api/pqc/overview}.
 *
 * <p>Kaynak, Tüm Sertifikalar tablosunun KENDİ listesidir ({@link CertificateService#getAllLatestForTeams}, önbellekli
 * DTO'lar — ek sorgu yok); kapsam da aynı ({@code scope=mine|all}), böylece sayfadaki her sayı tablonun
 * {@code c_pq=<SEVİYE>} süzgecinin satır sayısına eşittir. Seviye / neden satırın kendi {@code pqc_level} /
 * {@code pqc_reasons} alanıdır ({@link PqcReadiness}, okuma anında) — sayfa yeniden hesaplamaz.
 *
 * <p>Bilinmeyen asla "hazır" sayılmaz: ölçülmemiş uç {@code UNKNOWN}, yüklenen sertifika {@code NOT_APPLICABLE};
 * {@code tls13.unknown} / {@code kex_unknown} ayrı sayılır. Sonuç kapsam anahtarı başına
 * {@code site.monitor.pqc.overview-cache-ms} (30 sn) saklanır; {@code fresh} belleği en fazla 5 sn'de bir atlar.
 */
@Service
@RequiredArgsConstructor
public class PqcOverviewService {

    static final long FRESH_MIN_MS = 5_000L;
    /** Eylem listesi tavanı (en kötüden). */
    public static final int TOP_LIMIT = 50;
    /** CA ve anahtar değişimi grubu listelerinin tavanı. */
    public static final int LIST_LIMIT = 20;
    /** Yenileme takviminde en çok kaç ay (ileriye dönük ~3 yıl; fazlası {@code months_truncated}). */
    public static final int MONTHS_LIMIT = 36;
    /** Chrome kuralının yürürlüğe girdiği gün (İstanbul takvimi). */
    public static final LocalDate DEADLINE = LocalDate.of(2027, 3, 15);
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final CertificateService certService;

    @Value("${site.monitor.pqc.overview-cache-ms:30000}")
    long cacheMs = 30_000L;
    private final TtlMemo<Map<String, Object>> memo = new TtlMemo<>(500);

    /**
     * @param teamIds {@code null} → tüm aktif envanter; liste → yalnız o takımların (SY) kayıtları; boş → hiçbiri
     * @param fresh   belleği atla (en fazla {@link #FRESH_MIN_MS}'de bir yeniden hesaplanır)
     */
    public Map<String, Object> overview(List<Long> teamIds, boolean fresh) {
        long ttl = fresh && cacheMs > 0 ? Math.min(cacheMs, FRESH_MIN_MS) : cacheMs;
        Map<String, Object> m = memo.get(TtlMemo.scopeKey(teamIds == null, teamIds), ttl, false,
                () -> build(certService.getAllLatestForTeams(teamIds), Instant.now()));
        return m == null ? null : new LinkedHashMap<>(m);
    }

    /**
     * Sayfanın satırları (paket F3, CBOM): {@link #overview} ile AYNI liste ve kapsam (önbellekli DTO'lar, ek sorgu yok).
     */
    public List<CertificateDto> rows(List<Long> teamIds) {
        return certService.getAllLatestForTeams(teamIds);
    }

    /** Saf hesap (testler doğrudan çağırır). */
    public static Map<String, Object> build(List<CertificateDto> rows, Instant now) {
        List<CertificateDto> list = rows == null ? List.of() : rows;
        LocalDate today = now.atZone(ORG_ZONE).toLocalDate();

        Map<String, Integer> levels = zeroMap(PqcReadiness.LEVELS);
        Map<String, Integer> reasons = zeroMap(PqcReadiness.REASONS);
        Map<String, Integer> tls13 = new LinkedHashMap<>();
        tls13.put("yes", 0); tls13.put("no", 0); tls13.put("unknown", 0);
        Map<String, Integer> kex = new HashMap<>();
        int kexUnknown = 0;
        Map<String, Integer> chain = new LinkedHashMap<>();
        for (String k : List.of("affected", "private", "ok", "unknown")) chain.put(k, 0);
        Map<String, Integer> caCounts = new HashMap<>();
        Map<String, Map<String, Object>> teams = new LinkedHashMap<>();
        Map<String, Map<String, Object>> tiers = new LinkedHashMap<>();
        List<CertificateDto> actionable = new ArrayList<>();
        int network = 0;
        // Yenileme takvimi (paket D2): kritik sertifikalar NE ZAMAN bitiyor — kural tarihinden önce bitenler doğal yenilemede
        // P-256 olmayan CA'ya geçebilir; sonra bitenler erken yenileme ister. Ay = İstanbul takvim ayı.
        Instant deadlineAt = DEADLINE.atStartOfDay(ORG_ZONE).toInstant();
        Map<String, Integer> critMonths = new java.util.TreeMap<>();
        // ay başına kural tarihinden ÖNCE bitenler (kural ayının çubuğu ikiye bölünür — ayın 15'inden önce / sonra)
        Map<String, Integer> critMonthsBefore = new java.util.HashMap<>();
        int critBefore = 0, critAfter = 0, critUnknown = 0, critExpired = 0;
        // Süresi zaten dolmuş kritikler ayrı sayılır ve BU AYIN çubuğuna katılır: eski aylar 36 aylık pencereyi doldurup
        // gerçek yaklaşan ayları dışarı itmesin.
        java.time.YearMonth thisMonth = java.time.YearMonth.from(now.atZone(ORG_ZONE));

        for (CertificateDto c : list) {
            if (c == null) continue;
            String raw = c.getPqcLevel();   // List.of#contains(null) NPE atar
            String level = raw != null && PqcReadiness.LEVELS.contains(raw) ? raw : PqcReadiness.UNKNOWN;
            levels.merge(level, 1, Integer::sum);
            if (c.getPqcReasons() != null) {
                for (String r : c.getPqcReasons()) if (r != null && reasons.containsKey(r)) reasons.merge(r, 1, Integer::sum);
            }
            boolean manual = PqcReadiness.NOT_APPLICABLE.equals(level);
            if (!manual) {
                network++;
                Boolean t13 = c.getTls13Supported();
                tls13.merge(t13 == null ? "unknown" : (t13 ? "yes" : "no"), 1, Integer::sum);
                String g = c.getPqKexGroup();
                if (g == null || g.isBlank()) kexUnknown++;
                else kex.merge(g.trim(), 1, Integer::sum);
            }
            String cp = c.getChromeP256Ca();
            String chainKey = ChromeP256CaRule.AFFECTED.equals(cp) ? "affected"
                    : ChromeP256CaRule.PRIVATE.equals(cp) ? "private"
                    : ChromeP256CaRule.OK.equals(cp) ? "ok" : "unknown";
            chain.merge(chainKey, 1, Integer::sum);
            if ("affected".equals(chainKey) && c.getChromeP256CaSubjects() != null) {
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (String s : c.getChromeP256CaSubjects()) {
                    if (s == null || s.isBlank()) continue;
                    String name = s.trim();
                    if (seen.add(name)) caCounts.merge(name, 1, Integer::sum);
                }
            }
            String teamKey = c.getTeamId() == null ? "-" : String.valueOf(c.getTeamId());
            Map<String, Object> tr = teams.computeIfAbsent(teamKey, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("team_id", c.getTeamId());
                m.put("team_name", c.getTeamName());
                m.put("total", 0);
                m.put("levels", zeroMap(PqcReadiness.LEVELS));
                return m;
            });
            if (tr.get("team_name") == null && c.getTeamName() != null) tr.put("team_name", c.getTeamName());
            bump(tr, level);
            String tierKey = c.getTier() == null ? "-" : String.valueOf(c.getTier());
            Map<String, Object> tierRow = tiers.computeIfAbsent(tierKey, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("tier", c.getTier());
                m.put("total", 0);
                m.put("levels", zeroMap(PqcReadiness.LEVELS));
                return m;
            });
            bump(tierRow, level);
            if (PqcReadiness.CRITICAL.equals(level) || PqcReadiness.RISK.equals(level)
                    || PqcReadiness.PARTIAL.equals(level)) {
                actionable.add(c);
            }
            if (PqcReadiness.CRITICAL.equals(level)) {
                Instant na = parseInstant(c.getNotAfter());
                if (na == null) critUnknown++;
                else {
                    if (na.isBefore(deadlineAt)) critBefore++; else critAfter++;
                    if (na.isBefore(now)) critExpired++;
                    java.time.YearMonth ym = java.time.YearMonth.from(na.atZone(ORG_ZONE));
                    String monthKey = (ym.isBefore(thisMonth) ? thisMonth : ym).toString();
                    critMonths.merge(monthKey, 1, Integer::sum);
                    if (na.isBefore(deadlineAt)) critMonthsBefore.merge(monthKey, 1, Integer::sum);
                }
            }
        }

        actionable.sort(Comparator
                .comparingInt((CertificateDto c) -> PqcReadiness.LEVELS.indexOf(c.getPqcLevel()))
                .thenComparingInt(c -> c.getTier() == null ? 99 : c.getTier())
                .thenComparing(c -> c.getDomain() == null ? "" : c.getDomain()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (CertificateDto c : actionable) {
            if (top.size() >= TOP_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("domain", c.getDomain());
            m.put("port", c.getPort());
            m.put("level", c.getPqcLevel());
            m.put("reasons", c.getPqcReasons() == null ? List.of() : c.getPqcReasons());
            m.put("team_id", c.getTeamId());
            m.put("team_name", c.getTeamName());
            m.put("tier", c.getTier());
            m.put("issuer_cn", c.getIssuerCn());
            m.put("chrome_p256_ca_link", c.getChromeP256CaLink());
            m.put("tls13_supported", c.getTls13Supported());
            m.put("pq_kex_group", c.getPqKexGroup());
            m.put("days_remaining", c.getDaysRemaining());
            m.put("not_after", c.getNotAfter());
            top.add(m);
        }

        List<Map<String, Object>> byTeam = new ArrayList<>(teams.values());
        byTeam.sort(Comparator
                .comparingInt((Map<String, Object> m) -> -lv(m, PqcReadiness.CRITICAL))
                .thenComparingInt(m -> -lv(m, PqcReadiness.RISK))
                .thenComparingInt(m -> -lv(m, PqcReadiness.PARTIAL))
                .thenComparing(m -> m.get("team_id") == null ? 1 : 0)
                .thenComparing(m -> m.get("team_name") == null ? "" : String.valueOf(m.get("team_name"))));
        List<Map<String, Object>> byTier = new ArrayList<>(tiers.values());
        byTier.sort(Comparator.comparingInt(m -> m.get("tier") == null ? 99 : (Integer) m.get("tier")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deadline", DEADLINE.toString());
        out.put("days_left", ChronoUnit.DAYS.between(today, DEADLINE));
        out.put("generated_at", ISO.format(now));
        out.put("total", levels.values().stream().mapToInt(Integer::intValue).sum());
        out.put("network_total", network);
        out.put("levels", levels);
        out.put("reasons", reasons);
        out.put("tls13", tls13);
        out.put("kex_groups", ranked(kex, "group"));
        out.put("kex_unknown", kexUnknown);
        out.put("chain", chain);
        out.put("by_ca", ranked(caCounts, "name"));
        out.put("by_ca_total", caCounts.size());
        out.put("by_team", byTeam);
        out.put("by_tier", byTier);
        out.put("top", top);
        out.put("top_total", actionable.size());
        out.put("top_truncated", actionable.size() > top.size());
        Map<String, Object> expiry = new LinkedHashMap<>();
        expiry.put("before_deadline", critBefore);
        expiry.put("after_deadline", critAfter);
        expiry.put("unknown", critUnknown);
        expiry.put("expired", critExpired);
        List<Map<String, Object>> months = new ArrayList<>();
        for (Map.Entry<String, Integer> e : critMonths.entrySet()) {
            if (months.size() >= MONTHS_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", e.getKey());
            m.put("count", e.getValue());
            m.put("before", critMonthsBefore.getOrDefault(e.getKey(), 0));
            months.add(m);
        }
        expiry.put("months", months);
        expiry.put("months_truncated", critMonths.size() > months.size());
        out.put("critical_expiry", expiry);
        return out;
    }

    /** Bitiş anı: bölgeli ISO ({@code …Z}) ya da bölgesiz (UTC sayılır); okunamazsa null (bilinmiyor). */
    static Instant parseInstant(String v) {
        if (v == null || v.isBlank() || v.length() > 40) return null;
        String t = v.trim();
        try { return Instant.parse(t); } catch (java.time.format.DateTimeParseException ignored) { /* bölgesiz dene */ }
        try { return java.time.OffsetDateTime.parse(t).toInstant(); } catch (java.time.format.DateTimeParseException ignored) { /* bölgesiz dene */ }
        try { return java.time.LocalDateTime.parse(t).toInstant(ZoneOffset.UTC); } catch (java.time.format.DateTimeParseException ignored) { /* gün dene */ }
        try { return LocalDate.parse(t).atStartOfDay(ZoneOffset.UTC).toInstant(); } catch (java.time.format.DateTimeParseException e) { return null; }
    }

    private static Map<String, Integer> zeroMap(List<String> keys) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String k : keys) m.put(k, 0);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static void bump(Map<String, Object> row, String level) {
        row.put("total", (Integer) row.get("total") + 1);
        ((Map<String, Integer>) row.get("levels")).merge(level, 1, Integer::sum);
    }

    @SuppressWarnings("unchecked")
    private static int lv(Map<String, Object> row, String level) {
        Integer n = ((Map<String, Integer>) row.get("levels")).get(level);
        return n == null ? 0 : n;
    }

    private static List<Map<String, Object>> ranked(Map<String, Integer> counts, String nameKey) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(counts.entrySet());
        es.sort(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : es) {
            if (out.size() >= LIST_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put(nameKey, e.getKey());
            m.put("count", e.getValue());
            out.add(m);
        }
        return out;
    }
}
