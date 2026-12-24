package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Kuantum geçişi paket K-C (2026-12-24): "yenilendi, hâlâ etkilenen" (yenileme tuzağı), sertifika ömrü hazırlığı
 * (200 / 100 / 47 gün) ve sabitlenmiş (pinning) ara sertifika uyarısı — {@code /api/pqc/overview}'ın EK blokları ve
 * sertifika penceresinin tek kayıt özeti. Saf hesap: girdi, sayfanın önbellekli satırları + Vade Takvimi'nin kurum geneli
 * parmak izi grupları ({@code RenewalForecastService.sharedRenewalGroups}); satır başına sorgu YOK.
 *
 * <p>Bilinmeyen asla iddia edilmez: geçmiş okunamazsa tuzak sayıları null ({@code status: "unavailable"}), geçerliliği
 * okunamayan sertifika ömür hesabında ayrı sayılır (iş yükü "en az" olur), elle yenileme yalnız TAHMİNDİR.
 */
public final class PqcRenewalInsights {

    private PqcRenewalInsights() {}

    static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    /** Kurumun takvimi (İstanbul) — rejim yürürlüğü ve kesim günü sayımı. */
    static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    /**
     * Yenileme geçmişi girdisi. {@code groups} alan adı → ham gruplar ({@code null} = okunamadı), {@code historyDays} =
     * geçmişin kapsadığı gün (sertifika kontrolleri saklama süresi ile grup penceresinin küçüğü).
     */
    public record History(Map<String, List<Object[]>> groups, boolean readable, int historyDays) {
        public static History unavailable(int historyDays) { return new History(null, false, historyDays); }

        List<Object[]> of(String domain) {
            return groups == null || domain == null ? null : groups.get(domain);
        }
    }

    // ── Sabitlenmiş ara sertifika ─────────────────────────────────────────────────────────────────────────────

    /** Envanterde "SSL pinning" işaretli VE zinciri Chrome'un P-256 kuralından etkilenen kayıt. */
    public static boolean pinnedAffected(CertificateDto c) {
        if (c == null || !Boolean.TRUE.equals(c.getSslPinning())) return false;
        if (ChromeP256CaRule.AFFECTED.equals(c.pqcChainValue())) return true;
        List<String> rs = c.getPqcReasons();
        return rs != null && rs.contains(PqcReadiness.R_CHROME_P256_CA);
    }

    /** {@code pinned_affected}: {count, top[≤ LIST_LIMIT], truncated} — alan adı sırasıyla. */
    static Map<String, Object> pinnedSummary(List<CertificateDto> list) {
        List<CertificateDto> rows = new ArrayList<>();
        for (CertificateDto c : list) if (pinnedAffected(c)) rows.add(c);
        rows.sort(Comparator.comparing((CertificateDto c) -> c.getDomain() == null ? "" : c.getDomain()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (CertificateDto c : rows) {
            if (top.size() >= PqcOverviewService.LIST_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("domain", c.getDomain());
            m.put("port", c.getPort());
            m.put("team_id", c.getTeamId());
            m.put("team_name", c.getTeamName());
            m.put("issuer_cn", PqcOverviewService.issuingCaName(c));
            m.put("chrome_p256_ca_link", c.pqcCaLinkValue());
            top.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("top", top);
        out.put("truncated", rows.size() > top.size());
        return out;
    }

    // ── Yenileme tuzağı ───────────────────────────────────────────────────────────────────────────────────────

    /** Her satırın tuzak hükmü (aday olmayanlar da {@code NOT_CANDIDATE} ile). */
    static Map<CertificateDto, PqcRenewalTrap.Verdict> verdicts(List<CertificateDto> list, History h) {
        Map<CertificateDto, PqcRenewalTrap.Verdict> out = new IdentityHashMap<>();
        if (h == null) return out;
        for (CertificateDto c : list) {
            if (c == null) continue;
            out.put(c, PqcRenewalTrap.evaluate(c, h.of(c.getDomain()), h.readable()));
        }
        return out;
    }

    /**
     * {@code renewal_trap} bloğu. Geçmiş okunamazsa sayılar null ve {@code status: "unavailable"} (aday sayısı ve veren CA
     * rehberi yine yazılır — ikisi geçmiş istemez).
     */
    static Map<String, Object> trapSummary(List<CertificateDto> list, Map<CertificateDto, PqcRenewalTrap.Verdict> v,
                                           History h, LocalDate today) {
        int candidates = 0, traps = 0, unknown = 0, notRenewed = 0, notLatest = 0;
        Map<String, int[]> byIssuer = new HashMap<>();          // [aday, tuzak]
        Map<String, String> issuerShown = new HashMap<>();
        List<CertificateDto> trapRows = new ArrayList<>();
        for (CertificateDto c : list) {
            if (c == null || !PqcRenewalTrap.candidate(c)) continue;
            candidates++;
            PqcRenewalTrap.Verdict vd = v.get(c);
            String state = vd == null ? PqcRenewalTrap.UNKNOWN : vd.state();
            switch (state) {
                case PqcRenewalTrap.TRAP -> { traps++; trapRows.add(c); }
                case PqcRenewalTrap.NOT_RENEWED -> notRenewed++;
                case PqcRenewalTrap.NOT_LATEST -> notLatest++;
                default -> unknown++;
            }
            String name = PqcOverviewService.issuingCaName(c);
            String key = name == null ? "" : name.toLowerCase(Locale.ROOT);
            issuerShown.putIfAbsent(key, name);
            int[] a = byIssuer.computeIfAbsent(key, k -> new int[2]);
            a[0]++;
            if (PqcRenewalTrap.TRAP.equals(state)) a[1]++;
        }
        boolean readable = h != null && h.readable();
        List<Map.Entry<String, int[]>> es = new ArrayList<>(byIssuer.entrySet());
        es.sort(Comparator.comparingInt((Map.Entry<String, int[]> e) -> -e.getValue()[0])
                .thenComparing(e -> e.getKey().isEmpty() ? 1 : 0)
                .thenComparing(Map.Entry::getKey));
        List<Map<String, Object>> issuers = new ArrayList<>();
        for (Map.Entry<String, int[]> e : es) {
            if (issuers.size() >= PqcOverviewService.LIST_LIMIT) break;
            String shown = issuerShown.get(e.getKey());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issuer", shown);
            m.put("candidates", e.getValue()[0]);
            m.put("traps", readable ? e.getValue()[1] : null);
            m.put("guidance", PqcIssuerGuidance.api(PqcIssuerGuidance.of(shown), today));
            issuers.add(m);
        }
        trapRows.sort(Comparator
                .comparingInt((CertificateDto c) -> c.getTier() == null ? 99 : c.getTier())
                .thenComparing(c -> c.getDomain() == null ? "" : c.getDomain()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (CertificateDto c : trapRows) {
            if (top.size() >= PqcOverviewService.TOP_LIMIT) break;
            top.add(trapRow(c, v.get(c), today));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", readable ? "ok" : "unavailable");
        out.put("history_days", h == null ? null : h.historyDays());
        out.put("candidates", candidates);
        out.put("count", readable ? traps : null);
        out.put("unknown", readable ? unknown : null);
        out.put("not_renewed", readable ? notRenewed : null);
        out.put("not_latest", readable ? notLatest : null);
        out.put("by_issuer", issuers);
        out.put("by_issuer_total", byIssuer.size());
        out.put("top", readable ? top : null);
        out.put("top_total", readable ? trapRows.size() : null);
        out.put("top_truncated", readable && trapRows.size() > top.size());
        return out;
    }

    private static Map<String, Object> trapRow(CertificateDto c, PqcRenewalTrap.Verdict vd, LocalDate today) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", c.getDomain());
        m.put("port", c.getPort());
        m.put("team_id", c.getTeamId());
        m.put("team_name", c.getTeamName());
        m.put("tier", c.getTier());
        String issuer = PqcOverviewService.issuingCaName(c);
        m.put("issuer_cn", issuer);
        m.put("renewed_at", vd == null || vd.renewedAt() == null ? null : ISO.format(vd.renewedAt()));
        m.put("previous_not_after", vd == null || vd.previousNotAfter() == null ? null : ISO.format(vd.previousNotAfter()));
        m.put("not_after", c.getNotAfter());
        m.put("guidance", PqcIssuerGuidance.api(PqcIssuerGuidance.of(issuer), today));
        m.put("ssl_pinned", pinnedAffected(c));
        return m;
    }

    // ── Sertifika ömrü (200 / 100 / 47 gün) ───────────────────────────────────────────────────────────────────

    /**
     * Ömür hesabına giren satır mı: ağdan ölçülen (yüklenen değil), kamuya açık (özel PKI değil) sertifika. CA/B Forum
     * SC-081 süreleri yalnız kamuya güvenilen TLS sertifikalarına uygulanır; zinciri ölçülmemiş satır (bilinmiyor) dahil.
     */
    static boolean lifetimeApplies(CertificateDto c) {
        return c != null && !PqcOverviewService.uploaded(c)
                && !PqcReadiness.NOT_APPLICABLE.equals(c.getPqcLevel())
                && !PqcOverviewService.isPrivatePki(c);
    }

    /** {@code lifetime} bloğu (ayrıntı paket K-C açıklamasında). */
    static Map<String, Object> lifetimeSummary(List<CertificateDto> list, History h, Instant now) {
        LocalDate today = now.atZone(ORG_ZONE).toLocalDate();
        boolean readable = h != null && h.readable();
        int historyDays = h == null ? 0 : h.historyDays();
        int considered = 0, unknown = 0, exPrivate = 0, exUploaded = 0;
        Map<String, Integer> buckets = new LinkedHashMap<>();
        for (String b : PqcLifetime.BUCKETS) buckets.put(b, 0);
        Map<String, Integer> fits = new LinkedHashMap<>();
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) fits.put(r.key(), 0);
        int manual = 0, mLong = 0, mIrr = 0, mNone = 0, cadHistory = 0, cadValidity = 0;
        double wCurrent = 0;
        Map<String, Double> wRegime = new LinkedHashMap<>();
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) wRegime.put(r.key(), 0.0);
        Map<String, Map<String, Object>> teams = new LinkedHashMap<>();
        List<Object[]> manualRows = new ArrayList<>();          // [dto, cert]

        for (CertificateDto c : list) {
            if (c == null) continue;
            if (PqcOverviewService.uploaded(c) || PqcReadiness.NOT_APPLICABLE.equals(c.getPqcLevel())) { exUploaded++; continue; }
            if (PqcOverviewService.isPrivatePki(c)) { exPrivate++; continue; }
            considered++;
            PqcLifetime.Cert lc = PqcLifetime.of(c.getNotBefore(), c.getNotAfter(),
                    h == null ? null : h.of(c.getDomain()), readable, now, historyDays);
            Map<String, Object> tr = teams.computeIfAbsent(c.getTeamId() == null ? "-" : String.valueOf(c.getTeamId()),
                    k -> newTeamRow(c));
            if (tr.get("team_name") == null && c.getTeamName() != null) tr.put("team_name", c.getTeamName());
            tr.put("total", (Integer) tr.get("total") + 1);
            if (!lc.known()) {
                unknown++;
                tr.put("unknown", (Integer) tr.get("unknown") + 1);
                continue;
            }
            buckets.merge(lc.bucket(), 1, Integer::sum);
            @SuppressWarnings("unchecked")
            Map<String, Integer> tFits = (Map<String, Integer>) tr.get("fits");
            for (PqcLifetime.Regime r : PqcLifetime.REGIMES) {
                if (Boolean.TRUE.equals(lc.fits().get(r.key()))) {
                    fits.merge(r.key(), 1, Integer::sum);
                    tFits.merge(r.key(), 1, Integer::sum);
                }
            }
            if (PqcLifetime.C_HISTORY.equals(lc.cadenceSource())) cadHistory++;
            else if (PqcLifetime.C_VALIDITY.equals(lc.cadenceSource())) cadValidity++;
            @SuppressWarnings("unchecked")
            Map<String, Double> tw = (Map<String, Double>) tr.get("w");
            if (lc.currentRate() != null) {
                wCurrent += lc.currentRate();
                tw.merge("current", lc.currentRate(), Double::sum);
            }
            for (PqcLifetime.Regime r : PqcLifetime.REGIMES) {
                Double rate = lc.rates().get(r.key());
                if (rate == null) continue;
                wRegime.merge(r.key(), rate, Double::sum);
                tw.merge(r.key(), rate, Double::sum);
            }
            if (lc.manualLikely()) {
                manual++;
                tr.put("manual_likely", (Integer) tr.get("manual_likely") + 1);
                if (lc.manualReasons().contains(PqcLifetime.M_LONG_VALIDITY)) mLong++;
                if (lc.manualReasons().contains(PqcLifetime.M_IRREGULAR)) mIrr++;
                if (lc.manualReasons().contains(PqcLifetime.M_NO_HISTORY)) mNone++;
                manualRows.add(new Object[]{c, lc});
            }
        }

        List<Map<String, Object>> regimes = new ArrayList<>();
        int known = considered - unknown;
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", r.key());
            m.put("days", r.days());
            m.put("from", r.from().toString());
            m.put("in_force", !today.isBefore(r.from()));
            m.put("fits", fits.get(r.key()));
            // "over" = bugünkü geçerliliği bu rejimin üst sınırını aşan bilinen sertifikalar: SONRAKİ yenilemede bu
            // süreyle düzenlenemez. Yürürlükteki rejimde rejimden önce düzenlenmiş (süresi dolana dek geçerli) sertifikalar
            // da sayılır; ekran etiketi bu yüzden "sonraki yenilemede sığmayacak"tır, "kurala aykırı" değil.
            m.put("over", known - fits.get(r.key()));
            regimes.add(m);
        }
        Map<String, Object> manualMap = new LinkedHashMap<>();
        manualMap.put("count", manual);
        manualMap.put("long_validity", mLong);
        manualMap.put("irregular", readable ? mIrr : null);
        manualMap.put("no_history", readable ? mNone : null);

        Map<String, Object> workload = new LinkedHashMap<>();
        workload.put("current", Math.round(wCurrent));
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) workload.put(r.key(), Math.round(wRegime.get(r.key())));
        workload.put("lower_bound", unknown > 0);

        List<Map<String, Object>> byTeam = new ArrayList<>();
        for (Map<String, Object> tr : teams.values()) byTeam.add(finishTeamRow(tr));
        byTeam.sort(Comparator
                .comparingLong((Map<String, Object> m) -> -workloadOf(m, "r47"))
                .thenComparing(m -> m.get("team_id") == null ? 1 : 0)
                .thenComparing(m -> m.get("team_name") == null ? "" : String.valueOf(m.get("team_name"))));

        manualRows.sort(Comparator
                .comparingLong((Object[] a) -> -((PqcLifetime.Cert) a[1]).validitySeconds())
                .thenComparing(a -> ((CertificateDto) a[0]).getDomain() == null ? "" : ((CertificateDto) a[0]).getDomain()));
        List<Map<String, Object>> top = new ArrayList<>();
        for (Object[] a : manualRows) {
            if (top.size() >= PqcOverviewService.TOP_LIMIT) break;
            top.add(lifetimeRow((CertificateDto) a[0], (PqcLifetime.Cert) a[1]));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", readable ? "ok" : "partial");
        out.put("history_days", h == null ? null : h.historyDays());
        out.put("history_readable", readable);
        out.put("considered", considered);
        out.put("unknown", unknown);
        out.put("excluded_private", exPrivate);
        out.put("excluded_uploaded", exUploaded);
        out.put("buckets", buckets);
        out.put("regimes", regimes);
        out.put("cadence", Map.of("history", cadHistory, "validity", cadValidity));
        out.put("manual_likely", manualMap);
        out.put("workload", workload);
        out.put("by_team", byTeam);
        out.put("top", top);
        out.put("top_total", manualRows.size());
        out.put("top_truncated", manualRows.size() > top.size());
        return out;
    }

    private static Map<String, Object> newTeamRow(CertificateDto c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", c.getTeamId());
        m.put("team_name", c.getTeamName());
        m.put("total", 0);
        m.put("unknown", 0);
        Map<String, Integer> f = new LinkedHashMap<>();
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) f.put(r.key(), 0);
        m.put("fits", f);
        m.put("manual_likely", 0);
        m.put("w", new LinkedHashMap<String, Double>());
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> finishTeamRow(Map<String, Object> tr) {
        Map<String, Double> w = (Map<String, Double>) tr.remove("w");
        Map<String, Object> wl = new LinkedHashMap<>();
        wl.put("current", Math.round(w.getOrDefault("current", 0.0)));
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) wl.put(r.key(), Math.round(w.getOrDefault(r.key(), 0.0)));
        tr.put("workload", wl);
        return tr;
    }

    @SuppressWarnings("unchecked")
    private static long workloadOf(Map<String, Object> tr, String key) {
        Object v = ((Map<String, Object>) tr.get("workload")).get(key);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static Map<String, Object> lifetimeRow(CertificateDto c, PqcLifetime.Cert lc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", c.getDomain());
        m.put("port", c.getPort());
        m.put("team_id", c.getTeamId());
        m.put("team_name", c.getTeamName());
        m.put("tier", c.getTier());
        m.put("validity_days", lc.validityDays());
        m.put("bucket", lc.bucket());
        m.put("cadence_days", PqcLifetime.round1(lc.cadenceDays()));
        m.put("cadence_source", lc.cadenceSource());
        m.put("manual_reasons", lc.manualReasons());
        m.put("renewals", renewals(lc));
        return m;
    }

    static Map<String, Object> renewals(PqcLifetime.Cert lc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("current", PqcLifetime.round1(lc.currentRate()));
        for (PqcLifetime.Regime r : PqcLifetime.REGIMES) m.put(r.key(), PqcLifetime.round1(lc.rates().get(r.key())));
        return m;
    }

    // ── Tek sertifika özeti (sertifika penceresi) ──────────────────────────────────────────────────────────────

    /** Sertifika penceresinin kuantum bölümü için tek kaydın tuzak / sabitleme / ömür özeti. */
    static Map<String, Object> certInsight(CertificateDto c, History h, Instant now) {
        LocalDate today = now.atZone(ORG_ZONE).toLocalDate();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domain", c.getDomain());
        out.put("port", c.getPort());
        out.put("uploaded", PqcOverviewService.uploaded(c));
        Map<String, Object> trap = new LinkedHashMap<>();
        boolean readable = h != null && h.readable();
        PqcRenewalTrap.Verdict vd = h == null ? null : PqcRenewalTrap.evaluate(c, h.of(c.getDomain()), readable);
        trap.put("state", vd == null
                ? (PqcRenewalTrap.candidate(c) ? PqcRenewalTrap.UNKNOWN : PqcRenewalTrap.NOT_CANDIDATE) : vd.state());
        trap.put("renewed_at", vd == null || vd.renewedAt() == null ? null : ISO.format(vd.renewedAt()));
        trap.put("previous_not_after", vd == null || vd.previousNotAfter() == null ? null : ISO.format(vd.previousNotAfter()));
        String issuer = PqcOverviewService.issuingCaName(c);
        trap.put("issuer_cn", issuer);
        trap.put("guidance", PqcRenewalTrap.candidate(c) ? PqcIssuerGuidance.api(PqcIssuerGuidance.of(issuer), today) : null);
        trap.put("history_days", h == null ? null : h.historyDays());
        trap.put("history_readable", readable);
        out.put("trap", trap);
        Map<String, Object> pin = new LinkedHashMap<>();
        pin.put("pinned", Boolean.TRUE.equals(c.getSslPinning()));
        pin.put("affected", pinnedAffected(c));
        out.put("pinning", pin);
        if (lifetimeApplies(c)) {
            PqcLifetime.Cert lc = PqcLifetime.of(c.getNotBefore(), c.getNotAfter(),
                    h == null ? null : h.of(c.getDomain()), readable, now, h == null ? 0 : h.historyDays());
            Map<String, Object> lt = new LinkedHashMap<>();
            lt.put("known", lc.known());
            lt.put("validity_days", lc.validityDays());
            lt.put("bucket", lc.bucket());
            lt.put("fits", lc.fits());
            lt.put("cadence_days", PqcLifetime.round1(lc.cadenceDays()));
            lt.put("cadence_source", lc.cadenceSource());
            lt.put("manual_reasons", lc.manualReasons());
            lt.put("renewals", renewals(lc));
            lt.put("history_days", h == null ? null : h.historyDays());
            lt.put("history_readable", readable);
            out.put("lifetime", lt);
        } else {
            out.put("lifetime", null);
        }
        return out;
    }
}
