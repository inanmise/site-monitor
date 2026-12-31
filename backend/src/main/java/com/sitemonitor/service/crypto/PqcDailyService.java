package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Kuantum geçişi hazırlığının günlük serisi (2026-12-11, paket D2 — eğilim / burn-down): {@code pqc_daily}'yi yazar ve okur.
 *
 * <p>Yazım ({@link PqcSnapshotJob}, saatlik tık; günün kurum satırı varsa iş yok): Tüm Sertifikalar'ın önbellekli listesi
 * ({@code getAllLatestForTeams(null)}, Kuantum Geçişi sayfasıyla aynı satırlar) seviyeye göre sayılır — kurum kovası
 * ({@code team_key = 0}) her sertifikayı bir kez, takım kovası SY takımında (takımsız {@code -1}). {@value #KEEP_DAYS}
 * günden eski satır her yazımda silinir.
 *
 * <p>Okuma: {@code teamIds == null} (tüm envanteri gören) → kurum kovası; aksi hâlde görünür takım kovalarının TOPLAMI
 * (SY ataması üst üste binmez — sayfadaki "Takımlarım" sayısıyla aynı küme). Veri dağıtımdan itibaren birikir.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PqcDailyService {

    public static final int KEEP_DAYS = 400;
    public static final int MAX_DAYS = 365;
    public static final int MIN_DAYS = 7;
    public static final long ORG_KEY = 0L;
    public static final long TEAMLESS_KEY = -1L;
    /** IN listesi parça boyu (kapsamlı kullanıcının takım sayısı küçüktür; yine de sınırlı). */
    static final int CHUNK = 500;
    static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    static final String SQL_EXISTS = "SELECT COUNT(*) FROM pqc_daily WHERE snap_day = ? AND team_key = 0";
    static final String SQL_INSERT = "INSERT INTO pqc_daily(snap_day, team_key, critical_count, risk_count, partial_count, "
            + "ready_count, unknown_count, na_count, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
    static final String SQL_PRUNE = "DELETE FROM pqc_daily WHERE snap_day < ?";
    static final String SQL_SERIES_PREFIX = "SELECT snap_day, critical_count, risk_count, partial_count, ready_count, "
            + "unknown_count, na_count FROM pqc_daily WHERE snap_day >= ? AND team_key IN (";
    /** Görüntü yazılmış günler (kurum kovası her gün yazılır) — kapsamlı seride satırı olmayan gün 0 sayılır, atlanmaz. */
    static final String SQL_ORG_DAYS = "SELECT snap_day FROM pqc_daily WHERE snap_day >= ? AND team_key = 0";
    static final String SQL_FIRST_ORG = "SELECT MIN(snap_day) FROM pqc_daily WHERE team_key = 0";
    /**
     * Takım karşılaştırması (paket G3): {@code ?} gününe EŞİT ya da ÖNCEKİ, ama {@link #BASELINE_WINDOW_DAYS} günden eski
     * olmayan en yakın görüntü günü (kurum satırı her gün yazılır).
     */
    static final String SQL_BASELINE_DAY = "SELECT MAX(snap_day) FROM pqc_daily WHERE team_key = 0 AND snap_day <= ? AND snap_day >= ?";
    static final String SQL_BASELINE_ROWS = "SELECT team_key, critical_count, risk_count, partial_count, ready_count, "
            + "unknown_count, na_count FROM pqc_daily WHERE snap_day = ? AND team_key <> 0";
    /** Takım karşılaştırmasının hedef geriliği (gün) ve aranan pencere (hedef gün ile 7 gün öncesi arası). */
    public static final int BASELINE_DAYS = 30;
    public static final int BASELINE_WINDOW_DAYS = 7;
    /** Karşılaştırma sonucu en çok bu kadar tutulur (gün değişene ya da 10 dk dolana dek). */
    static final long BASELINE_CACHE_MS = 600_000L;
    private volatile Object[] baselineMemo;   // {String today, Long atMs, Map<String,Object>}

    private final JdbcTemplate jdbc;
    private final CertificateService certService;

    /** Bugünün kurum satırı yazılmış mı (tek küçük sorgu). */
    public boolean snapshotWritten(Instant now) {
        Integer n = jdbc.queryForObject(SQL_EXISTS, Integer.class, LocalDate.ofInstant(now, IST).toString());
        return n != null && n > 0;
    }

    /** Bugünün görüntüsü (gün × kova tek satır; ikinci yazım no-op) + eski satır silme. Dönüş: yazılmaya çalışılan satır. */
    public int writeDailySnapshot(Instant now) {
        String day = LocalDate.ofInstant(now, IST).toString();
        Map<Long, int[]> buckets = counts(certService.getAllLatestForTeams(null));
        String created = ISO.format(now);
        List<Object[]> rows = new ArrayList<>();
        for (Map.Entry<Long, int[]> e : buckets.entrySet()) {
            int[] c = e.getValue();
            rows.add(new Object[]{day, e.getKey(), c[0], c[1], c[2], c[3], c[4], c[5], created});
        }
        jdbc.batchUpdate(SQL_INSERT, rows);
        int pruned = jdbc.update(SQL_PRUNE, LocalDate.ofInstant(now, IST).minusDays(KEEP_DAYS).toString());
        log.info("Kuantum geçişi günlük görüntüsü: {} kova yazıldı ({}), {} eski satır silindi", rows.size(), day, pruned);
        return rows.size();
    }

    /**
     * Takım hazırlık puanlarının {@value #BASELINE_DAYS} gün önceki değeri (paket G3, takım sıralaması): {@code status}
     * {@code ok} (bulundu) | {@code none} (o tarihte görüntü yok — veri yeni birikiyor). {@code scores} = takım anahtarı
     * ({@code "<id>"}, takımsız {@code "none"}) → puan ({@code null} = o gün kararlı sertifikası yoktu). Okuma hatası
     * FIRLAR (çağıran "bilinmiyor" der, asla 0). Sonuç {@value #BASELINE_CACHE_MS} ms bellekte (başarısız okuma saklanmaz).
     */
    public Map<String, Object> teamScoresAgo() {
        LocalDate today = LocalDate.now(IST);
        Object[] memo = baselineMemo;
        long now = System.currentTimeMillis();
        if (memo != null && today.toString().equals(memo[0]) && now - (Long) memo[1] < BASELINE_CACHE_MS) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) memo[2];
            return m;
        }
        LocalDate target = today.minusDays(BASELINE_DAYS);
        String day = jdbc.queryForObject(SQL_BASELINE_DAY, String.class, target.toString(),
                target.minusDays(BASELINE_WINDOW_DAYS).toString());
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Integer> scores = new LinkedHashMap<>();
        if (day != null) {
            jdbc.query(SQL_BASELINE_ROWS, rs -> {
                long key = rs.getLong(1);
                scores.put(key == TEAMLESS_KEY ? "none" : String.valueOf(key), PqcTeamScore.of(rs.getInt(2), rs.getInt(3),
                        rs.getInt(4), rs.getInt(5), rs.getInt(6)).score());
            }, day);
        }
        out.put("status", day == null ? "none" : "ok");
        out.put("day", day);
        out.put("days_ago", day == null ? null : java.time.temporal.ChronoUnit.DAYS.between(LocalDate.parse(day), today));
        out.put("scores", scores);
        Map<String, Object> frozen = java.util.Collections.unmodifiableMap(out);
        baselineMemo = new Object[]{today.toString(), now, frozen};
        return frozen;
    }

    /** Takım puanı eğilimi (paket H): en çok bu kadar takım (sayfanın takım kartındaki ilk sıradakiler). */
    public static final int TEAM_SCORE_LIMIT = 8;
    /** Takım puanı eğiliminin izinli gün sayıları. */
    public static final List<Integer> TEAM_SCORE_DAYS = List.of(30, 90);
    static final String SQL_TEAM_SCORES_PREFIX = "SELECT snap_day, team_key, critical_count, risk_count, partial_count, "
            + "ready_count, unknown_count FROM pqc_daily WHERE snap_day >= ? AND team_key IN (";

    /**
     * Takım hazırlık puanı eğilimi (2026-12-24, paket H): seçilen takım kovalarının ({@code keys} ≤
     * {@value #TEAM_SCORE_LIMIT}; takımsız {@link #TEAMLESS_KEY}) son {@code days} günü — SABİT 3 sorgu (takım satırları,
     * görüntü günleri, ilk görüntü günü). Dönüş: {@code series} = kova → [{day, score}]; görüntünün yazıldığı ama takım
     * satırı olmayan gün o takımın o gün sertifikası yoktu → {@code score: null} (grafikte boşluk, asla 0); görüntü hiç
     * yazılmamış gün listede yok. Okuma hatası FIRLAR (çağıran "okunamadı" der).
     */
    public Map<String, Object> teamScoreSeries(List<Long> keys, int days) {
        int d = TEAM_SCORE_DAYS.contains(days) ? days : TEAM_SCORE_DAYS.get(0);
        String from = LocalDate.now(IST).minusDays(d - 1L).toString();
        List<Long> ks = keys == null ? List.of() : keys.stream().filter(java.util.Objects::nonNull).distinct()
                .limit(TEAM_SCORE_LIMIT).toList();
        Map<Long, Map<String, Integer>> byKey = new LinkedHashMap<>();
        for (Long k : ks) byKey.put(k, new TreeMap<>());
        if (!ks.isEmpty()) {
            String sql = SQL_TEAM_SCORES_PREFIX + String.join(", ", java.util.Collections.nCopies(ks.size(), "?")) + ")";
            Object[] args = new Object[ks.size() + 1];
            args[0] = from;
            for (int i = 0; i < ks.size(); i++) args[i + 1] = ks.get(i);
            jdbc.query(sql, rs -> {
                Map<String, Integer> m = byKey.get(rs.getLong(2));
                if (m != null) m.put(rs.getString(1), PqcTeamScore.of(rs.getInt(3), rs.getInt(4), rs.getInt(5),
                        rs.getInt(6), rs.getInt(7)).score());
            }, args);
        }
        java.util.TreeSet<String> snapDays = new java.util.TreeSet<>();
        jdbc.query(SQL_ORG_DAYS, rs -> { snapDays.add(rs.getString(1)); }, from);
        Map<Long, List<Map<String, Object>>> series = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<String, Integer>> e : byKey.entrySet()) {
            java.util.TreeSet<String> all = new java.util.TreeSet<>(snapDays);
            all.addAll(e.getValue().keySet());
            List<Map<String, Object>> pts = new ArrayList<>();
            for (String day : all) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("day", day);
                p.put("score", e.getValue().get(day));
                pts.add(p);
            }
            series.put(e.getKey(), pts);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", d);
        out.put("today", LocalDate.now(IST).toString());
        out.put("series", series);
        out.put("collecting_since", jdbc.queryForObject(SQL_FIRST_ORG, String.class));
        return out;
    }

    /** Takım hızı (paket K-D): okunan geçmiş (gün) — hız penceresi {@value PqcTeamPace#WINDOW_DAYS} + payı. */
    public static final int PACE_READ_DAYS = 42;
    static final String SQL_TEAM_CRITICAL = "SELECT snap_day, team_key, critical_count FROM pqc_daily "
            + "WHERE snap_day >= ? AND team_key <> 0";
    static final long PACE_CACHE_MS = 600_000L;
    private volatile Object[] paceMemo;   // {String today, Long atMs, TeamHistory}

    /**
     * Takım kovalarının son {@value #PACE_READ_DAYS} günlük KRİTİK sayıları (paket K-D, takım hızı). Kurum geneli okunur
     * (SABİT 2 sorgu: takım satırları + görüntü günleri), kapsam süzgecini çağıran uygular; sonuç gün değişene ya da
     * {@value #PACE_CACHE_MS} ms dolana dek bellekte (başarısız okuma saklanmaz). Okuma hatası FIRLAR.
     */
    public TeamHistory teamCriticalHistory() {
        LocalDate today = LocalDate.now(IST);
        Object[] memo = paceMemo;
        long now = System.currentTimeMillis();
        if (memo != null && today.toString().equals(memo[0]) && now - (Long) memo[1] < PACE_CACHE_MS) {
            return (TeamHistory) memo[2];
        }
        String from = today.minusDays(PACE_READ_DAYS - 1L).toString();
        Map<Long, TreeMap<String, Integer>> byTeam = new LinkedHashMap<>();
        jdbc.query(SQL_TEAM_CRITICAL, rs -> {
            byTeam.computeIfAbsent(rs.getLong(2), k -> new TreeMap<>()).put(rs.getString(1), rs.getInt(3));
        }, from);
        java.util.TreeSet<String> days = new java.util.TreeSet<>();
        jdbc.query(SQL_ORG_DAYS, rs -> { days.add(rs.getString(1)); }, from);
        TeamHistory h = new TeamHistory(today, java.util.Collections.unmodifiableMap(byTeam),
                java.util.Collections.unmodifiableSortedSet(days));
        paceMemo = new Object[]{today.toString(), now, h};
        return h;
    }

    /**
     * Takım hızının girdisi: {@code teams} = kova → gün → kritik sayısı; {@code snapshotDays} = kurum görüntüsünün
     * yazıldığı günler (takım satırı olmayan bir görüntü günü o takımın o gün sertifikası yoktu → 0; takımın İLK satırından
     * önceki günler sayılmaz — yeni takım "artış" gibi okunmasın).
     */
    public record TeamHistory(LocalDate today, Map<Long, TreeMap<String, Integer>> teams,
                              java.util.SortedSet<String> snapshotDays) {
        /** Bir kovanın gün sıralı noktaları (gün, kritik). */
        public List<PqcTeamPace.Point> pointsOf(long key) {
            TreeMap<String, Integer> rows = teams.get(key);
            if (rows == null || rows.isEmpty()) return List.of();
            String first = rows.firstKey();
            java.util.TreeSet<String> all = new java.util.TreeSet<>(snapshotDays.tailSet(first));
            all.addAll(rows.keySet());
            List<PqcTeamPace.Point> out = new ArrayList<>();
            for (String d : all) {
                LocalDate day;
                try {
                    day = LocalDate.parse(d);
                } catch (RuntimeException e) {
                    continue;
                }
                out.add(new PqcTeamPace.Point(day, rows.getOrDefault(d, 0)));
            }
            return out;
        }
    }

    /** Kova → seviye sayaçları ({@code PqcReadiness.LEVELS} sırası). Seviyesiz satır UNKNOWN sayılır (sayfanın kuralı). */
    static Map<Long, int[]> counts(Collection<CertificateDto> rows) {
        Map<Long, int[]> out = new LinkedHashMap<>();
        int[] org = new int[PqcReadiness.LEVELS.size()];
        out.put(ORG_KEY, org);
        if (rows == null) return out;
        for (CertificateDto c : rows) {
            if (c == null) continue;
            String raw = c.getPqcLevel();
            int i = raw == null ? -1 : PqcReadiness.LEVELS.indexOf(raw);
            if (i < 0) i = PqcReadiness.LEVELS.indexOf(PqcReadiness.UNKNOWN);
            org[i]++;
            long key = c.getTeamId() == null ? TEAMLESS_KEY : c.getTeamId();
            out.computeIfAbsent(key, k -> new int[PqcReadiness.LEVELS.size()])[i]++;
        }
        return out;
    }

    /**
     * Seri: {@code teamIds == null} → kurum kovası; boş liste → nokta yok; aksi hâlde kovaların gün başına toplamı.
     * Okuma hatası fırlar (arayüz "okunamadı" der, asla boş seri).
     */
    public Map<String, Object> series(List<Long> teamIds, int days) {
        int d = Math.max(MIN_DAYS, Math.min(MAX_DAYS, days));
        String from = LocalDate.now(IST).minusDays(d - 1L).toString();
        Map<String, int[]> perDay = new TreeMap<>();
        List<Long> keys = teamIds == null ? List.of(ORG_KEY) : teamIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        for (int off = 0; off < keys.size(); off += CHUNK) {
            List<Long> part = keys.subList(off, Math.min(keys.size(), off + CHUNK));
            String sql = SQL_SERIES_PREFIX + String.join(", ", java.util.Collections.nCopies(part.size(), "?")) + ")";
            Object[] args = new Object[part.size() + 1];
            args[0] = from;
            for (int i = 0; i < part.size(); i++) args[i + 1] = part.get(i);
            jdbc.query(sql, rs -> {
                int[] acc = perDay.computeIfAbsent(rs.getString(1), k -> new int[PqcReadiness.LEVELS.size()]);
                for (int i = 0; i < acc.length; i++) acc[i] += rs.getInt(i + 2);
            }, args);
        }
        if (teamIds != null && !keys.isEmpty()) {
            // Takım kovası yalnız o gün takımın sertifikası varsa yazılır: görüntünün yazıldığı (kurum satırı olan) ama
            // takım satırı olmayan gün o takım için 0'dır — grafikten düşmemeli. Görüntü hiç yazılmamış gün boş kalır.
            jdbc.query(SQL_ORG_DAYS, rs -> {
                perDay.computeIfAbsent(rs.getString(1), k -> new int[PqcReadiness.LEVELS.size()]);
            }, from);
        }
        List<Map<String, Object>> points = new ArrayList<>();
        for (Map.Entry<String, int[]> e : perDay.entrySet()) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("day", e.getKey());
            for (int i = 0; i < PqcReadiness.LEVELS.size(); i++) p.put(PqcReadiness.LEVELS.get(i), e.getValue()[i]);
            // Hazırlık puanı (paket F2): gün başına aynı tanım (PqcTeamScore); kararlı sertifika yoksa null.
            int[] v = e.getValue();
            p.put("score", PqcTeamScore.of(v[0], v[1], v[2], v[3], v[4]).score());
            points.add(p);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", d);
        out.put("today", LocalDate.now(IST).toString());
        out.put("deadline", PqcOverviewService.DEADLINE.toString());
        out.put("points", points);
        // görüntüler hiç yazılmadıysa (yeni dağıtım) arayüz "toplanıyor" der
        out.put("collecting_since", jdbc.queryForObject(SQL_FIRST_ORG, String.class));
        return out;
    }
}
