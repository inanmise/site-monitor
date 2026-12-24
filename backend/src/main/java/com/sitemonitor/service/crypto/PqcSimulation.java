package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateHealthRules;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * "Ne olursa" CA değişikliği simülasyonu (2026-12-12, kuantum geçişi paket F2). SAF ve SALT OKUMA — hiçbir şey yazmaz,
 * hiçbir ağ isteği yapmaz. Seçilen kayıtların (bir CA'nın, bir takımın ya da seçilen alan adlarının) sertifikası
 * P-256 OLMAYAN bir zincirden yeniden çıkarılsaydı (isteğe bağlı: + TLS 1.3 + PQ anahtar değişimi) seviyeleri ne olurdu?
 *
 * <p>Kural Java'nın KENDİ {@link PqcReadiness#evaluate}'idir (istemcide ikiz yok). Liste satırı seviye + nedenleri taşır;
 * kural girdileri bunlardan geri kurulur ({@link #reconstruct}) — geri kurulan girdinin yeniden değerlendirmesi satırın
 * KENDİ seviye ve nedenleriyle birebir aynı değilse satır simüle edilmez (önce = sonra, {@code unsimulated} sayılır).
 * Seviyesiz satır BİLİNMEYEN kalır. Bilinmeyen zincir bilinmeyen kalır (yeniden çıkarma bilinmeyeni çözmez).
 */
public final class PqcSimulation {

    /** Hedef: yalnız zincir (P-256 olmayan CA'dan yeniden çıkarma). */
    public static final String TARGET_CHAIN = "chain";
    /** Hedef: zincir + sunucuda TLS 1.3 + hibrit PQ anahtar değişimi. */
    public static final String TARGET_CHAIN_PQ = "chain_pq";
    public static final List<String> TARGETS = List.of(TARGET_CHAIN, TARGET_CHAIN_PQ);

    public static final String SEL_CA = "ca";
    public static final String SEL_TEAM = "team";
    public static final String SEL_DOMAINS = "domains";
    public static final List<String> SELECTORS = List.of(SEL_CA, SEL_TEAM, SEL_DOMAINS);

    /** Seçilen alan adı listesinin tavanı (eylem listesi 50 satırdır). */
    public static final int MAX_DOMAINS = 50;
    public static final int MAX_DOMAIN_CHARS = 253;
    public static final int MAX_CA_CHARS = 500;

    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    /** Kural girdileri ({@link PqcReadiness#evaluate} parametreleri). */
    public record Inputs(String chain, String pqKex, Boolean tls13, String leafAlg, Integer leafSize, boolean manual,
                         String helloCompat) {
        /** Büyük ClientHello bilgisi olmadan (2026-12-23 öncesi çağıranlar, testler). */
        public Inputs(String chain, String pqKex, Boolean tls13, String leafAlg, Integer leafSize, boolean manual) {
            this(chain, pqKex, tls13, leafAlg, leafSize, manual, null);
        }
    }

    /**
     * Seçim: {@code kind} = {@link #SEL_CA} (değer: CA adı, birebir), {@link #SEL_TEAM} ({@code teamId}; null = takımsız)
     * ya da {@link #SEL_DOMAINS} ({@code domains}, küçük harf).
     */
    public record Selector(String kind, String ca, Long teamId, Set<String> domains) {}

    private PqcSimulation() {}

    /**
     * Seviye + nedenlerden kural girdilerini geri kurar. Seviye bilinmiyorsa / listede yoksa null (simüle edilmez).
     *
     * @param manual yüklenen (elle) sertifika — anahtar değişimi ölçülmez
     */
    public static Inputs reconstruct(String level, List<String> reasons, boolean manual) {
        if (level == null || !PqcReadiness.LEVELS.contains(level)) return null;
        List<String> rs = reasons == null ? List.of() : reasons;
        String chain = rs.contains(PqcReadiness.R_CHROME_P256_CA) ? ChromeP256CaRule.AFFECTED
                : rs.contains(PqcReadiness.R_PRIVATE_PKI) ? ChromeP256CaRule.PRIVATE
                : rs.contains(PqcReadiness.R_CHAIN_UNKNOWN) ? null : ChromeP256CaRule.OK;
        Boolean tls13 = null;
        String kex = null;
        if (!manual) {
            if (rs.contains(PqcReadiness.R_NO_TLS13)) tls13 = Boolean.FALSE;
            else if (rs.contains(PqcReadiness.R_NO_PQ_KEX)) kex = PqKeyExchangeProbe.Result.NOT_SUPPORTED.name();
            else if (!rs.contains(PqcReadiness.R_KEX_UNMEASURED)) kex = PqKeyExchangeProbe.Result.SUPPORTED.name();
        }
        boolean leaf = rs.contains(PqcReadiness.R_LEAF_P256);
        // Büyük ClientHello düşürülüyor (F4): yol sorunudur, hedeflerin hiçbiri düzeltmez — simülasyondan sonra da kalır.
        String hello = !manual && rs.contains(PqcReadiness.R_LARGE_HELLO_DROPPED) ? PqKeyExchangeProbe.COMPAT_FAILED : null;
        return new Inputs(chain, kex, tls13, leaf ? "EC" : null, leaf ? 256 : null, manual, hello);
    }

    public static PqcReadiness.Result evaluate(Inputs in) {
        return PqcReadiness.evaluate(in.chain(), in.pqKex(), in.tls13(), in.leafAlg(), in.leafSize(), in.manual(), in.helloCompat());
    }

    /** Hedefe göre girdileri değiştirir: etkilenen zincir → temiz; {@code chain_pq} ağ ucunda TLS 1.3 + PQ var sayar. */
    public static Inputs transform(Inputs in, String target) {
        String chain = ChromeP256CaRule.AFFECTED.equals(in.chain()) ? ChromeP256CaRule.OK : in.chain();
        if (TARGET_CHAIN_PQ.equals(target) && !in.manual()) {
            return new Inputs(chain, PqKeyExchangeProbe.Result.SUPPORTED.name(), Boolean.TRUE, in.leafAlg(), in.leafSize(), false,
                    in.helloCompat());
        }
        return new Inputs(chain, in.pqKex(), in.tls13(), in.leafAlg(), in.leafSize(), in.manual(), in.helloCompat());
    }

    /** Satırın simülasyon sonrası seviyesi; simüle edilemezse null (önce = sonra). */
    static String simulatedLevel(CertificateDto c, String target) {
        String level = c.getPqcLevel();
        boolean manual = PqcReadiness.NOT_APPLICABLE.equals(level) || CertificateHealthRules.VIA_UPLOAD.equals(c.getVia());
        Inputs in = reconstruct(level, c.getPqcReasons(), manual);
        if (in == null) return null;
        PqcReadiness.Result back = evaluate(in);
        List<String> own = c.getPqcReasons() == null ? List.of() : c.getPqcReasons();
        if (!back.level().equals(level) || !back.reasons().equals(own)) return null;   // geri kurulamadı — dokunma
        return evaluate(transform(in, target)).level();
    }

    static boolean matches(CertificateDto c, Selector sel) {
        return switch (sel.kind()) {
            case SEL_CA -> {
                List<String> subs = c.pqcCaSubjectsValue();
                yield subs != null && sel.ca() != null && subs.stream().anyMatch(s -> s != null && s.trim().equals(sel.ca()));
            }
            case SEL_TEAM -> sel.teamId() == null ? c.getTeamId() == null : sel.teamId().equals(c.getTeamId());
            case SEL_DOMAINS -> c.getDomain() != null && sel.domains() != null
                    && sel.domains().contains(c.getDomain().toLowerCase(Locale.ROOT));
            default -> false;
        };
    }

    /**
     * Simülasyon. {@code rows} = sayfanın aynı (önbellekli, kapsamlı) listesi. Dönüş: seçilen kayıtların önce / sonra
     * seviye sayıları, tüm kapsamın önce / sonra sayıları ve hazırlık puanı ({@link PqcTeamScore}), seçilen kritik
     * kayıtların bitişinin kural gününe göre dağılımı ve kalan gün.
     */
    public static Map<String, Object> simulate(List<CertificateDto> rows, Selector sel, String target, Instant now) {
        Map<String, Integer> before = zero(), after = zero(), scopeBefore = zero(), scopeAfter = zero();
        int matched = 0, changed = 0, unsimulated = 0;
        int critBefore = 0, critAfter = 0, critUnknown = 0;
        Instant deadlineAt = PqcOverviewService.DEADLINE.atStartOfDay(ORG_ZONE).toInstant();
        Set<String> seen = new HashSet<>();
        if (rows != null) {
            for (CertificateDto c : rows) {
                if (c == null) continue;
                String key = (c.getDomain() == null ? "" : c.getDomain()) + ":" + (c.getPort() == null ? "" : c.getPort());
                if (!seen.add(key)) continue;
                String raw = c.getPqcLevel();
                String level = raw != null && PqcReadiness.LEVELS.contains(raw) ? raw : PqcReadiness.UNKNOWN;
                scopeBefore.merge(level, 1, Integer::sum);
                if (!matches(c, sel)) { scopeAfter.merge(level, 1, Integer::sum); continue; }
                matched++;
                before.merge(level, 1, Integer::sum);
                String next = simulatedLevel(c, target);
                if (next == null) { unsimulated++; next = level; }
                if (!next.equals(level)) changed++;
                after.merge(next, 1, Integer::sum);
                scopeAfter.merge(next, 1, Integer::sum);
                if (PqcReadiness.CRITICAL.equals(level)) {
                    Instant na = PqcOverviewService.parseInstant(c.getNotAfter());
                    if (na == null) critUnknown++;
                    else if (na.isBefore(deadlineAt)) critBefore++;
                    else critAfter++;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("simulation", true);
        out.put("target", target);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("kind", sel.kind());
        if (SEL_CA.equals(sel.kind())) s.put("ca", sel.ca());
        if (SEL_TEAM.equals(sel.kind())) s.put("team_id", sel.teamId());
        if (SEL_DOMAINS.equals(sel.kind())) s.put("domains", sel.domains() == null ? 0 : sel.domains().size());
        out.put("selector", s);
        out.put("matched", matched);
        out.put("changed", changed);
        out.put("unsimulated", unsimulated);
        out.put("before", before);
        out.put("after", after);
        out.put("scope_before", scopeBefore);
        out.put("scope_after", scopeAfter);
        out.put("score_before", PqcTeamScore.of(scopeBefore).score());
        out.put("score_after", PqcTeamScore.of(scopeAfter).score());
        Map<String, Object> exp = new LinkedHashMap<>();
        exp.put("before_deadline", critBefore);
        exp.put("after_deadline", critAfter);
        exp.put("unknown", critUnknown);
        out.put("critical_expiry", exp);
        out.put("deadline", PqcOverviewService.DEADLINE.toString());
        out.put("days_left", ChronoUnit.DAYS.between(now.atZone(ORG_ZONE).toLocalDate(), PqcOverviewService.DEADLINE));
        return out;
    }

    /**
     * Neden etkisi (2026-12-24, paket H — etki grafiği): yalnız TEK nedenin kaynağı giderilseydi kaç KRİTİK / RİSKLİ
     * sertifika daha iyi seviyeye geçerdi? Giderilebilir nedenler ({@link #FIXABLE_REASONS}) ve düzeltmeleri:
     * {@code CHROME_P256_CA} → zincir temiz; {@code NO_TLS13} → TLS 1.3 + hibrit PQ anahtar değişimi (PQ grubu TLS 1.3
     * olmadan sunulamaz); {@code NO_PQ_KEX} → PQ anahtar değişimi; {@code LEAF_P256} → yaprak P-256 değil;
     * {@code LARGE_HELLO_DROPPED} → yol büyük ClientHello'yu geçirir ve hibrit grup çalışır. Ölçüm / bilgi nedenleri
     * (ölçülmemiş anahtar değişimi, bilinmeyen zincir, özel PKI) giderilebilir bir neden değildir — listede yok.
     *
     * <p>Daha iyi = seviye sırası ({@code CRITICAL < RISK < PARTIAL < READY}; yüklenen sertifikada UYGULANMAZ = sorunsuz)
     * yükselir; BİLİNMEYEN'e geçiş iyileşme sayılmaz. {@code resolved} = sorun kalmayan (HAZIR / UYGULANMAZ). Satır, nedenlerinden geri kurulan girdi kendi seviye ve nedenlerini birebir vermiyorsa simüle edilmez
     * ({@code unsimulated}). Sayım sayfanın satır kuralıyla (tekrar ayıklamadan, seviye kutucuklarıyla aynı küme).
     */
    public static final List<String> FIXABLE_REASONS = List.of(PqcReadiness.R_CHROME_P256_CA, PqcReadiness.R_NO_TLS13,
            PqcReadiness.R_NO_PQ_KEX, PqcReadiness.R_LEAF_P256, PqcReadiness.R_LARGE_HELLO_DROPPED);

    public static Map<String, Object> reasonImpact(List<CertificateDto> rows) {
        Map<String, int[]> acc = new LinkedHashMap<>();   // {affected, improved, resolved, from_critical}
        for (String r : FIXABLE_REASONS) acc.put(r, new int[4]);
        int considered = 0, unsimulated = 0;
        if (rows != null) {
            for (CertificateDto c : rows) {
                if (c == null) continue;
                String level = c.getPqcLevel();
                if (!PqcReadiness.CRITICAL.equals(level) && !PqcReadiness.RISK.equals(level)) continue;
                considered++;
                boolean manual = CertificateHealthRules.VIA_UPLOAD.equals(c.getVia());
                List<String> own = c.getPqcReasons() == null ? List.of() : c.getPqcReasons();
                Inputs in = reconstruct(level, own, manual);
                PqcReadiness.Result back = in == null ? null : evaluate(in);
                if (back == null || !back.level().equals(level) || !back.reasons().equals(own)) {
                    unsimulated++;
                    continue;
                }
                for (String r : FIXABLE_REASONS) {
                    if (!own.contains(r)) continue;
                    int[] a = acc.get(r);
                    a[0]++;
                    String next = evaluate(fixOnly(in, r)).level();
                    if (rank(next) > rank(level)) {
                        a[1]++;
                        if (rank(next) == 3) a[2]++;
                        if (PqcReadiness.CRITICAL.equals(level)) a[3]++;
                    }
                }
            }
        }
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (Map.Entry<String, int[]> e : acc.entrySet()) {
            int[] a = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reason", e.getKey());
            m.put("affected", a[0]);
            m.put("improved", a[1]);
            m.put("resolved", a[2]);
            m.put("from_critical", a[3]);
            items.add(m);
        }
        items.sort(java.util.Comparator.comparingInt((Map<String, Object> m) -> -(Integer) m.get("improved"))
                .thenComparingInt(m -> FIXABLE_REASONS.indexOf((String) m.get("reason"))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("considered", considered);
        out.put("unsimulated", unsimulated);
        out.put("items", items);
        return out;
    }

    /** Yalnız {@code reason}'ın kaynağını giderir (bkz. {@link #reasonImpact}). */
    static Inputs fixOnly(Inputs in, String reason) {
        return switch (reason) {
            case PqcReadiness.R_CHROME_P256_CA -> new Inputs(ChromeP256CaRule.OK, in.pqKex(), in.tls13(), in.leafAlg(),
                    in.leafSize(), in.manual(), in.helloCompat());
            case PqcReadiness.R_NO_TLS13 -> new Inputs(in.chain(), PqKeyExchangeProbe.Result.SUPPORTED.name(), Boolean.TRUE,
                    in.leafAlg(), in.leafSize(), in.manual(), in.helloCompat());
            case PqcReadiness.R_NO_PQ_KEX -> new Inputs(in.chain(), PqKeyExchangeProbe.Result.SUPPORTED.name(), in.tls13(),
                    in.leafAlg(), in.leafSize(), in.manual(), in.helloCompat());
            case PqcReadiness.R_LEAF_P256 -> new Inputs(in.chain(), in.pqKex(), in.tls13(), null, null, in.manual(),
                    in.helloCompat());
            case PqcReadiness.R_LARGE_HELLO_DROPPED -> new Inputs(in.chain(), PqKeyExchangeProbe.Result.SUPPORTED.name(),
                    in.tls13(), in.leafAlg(), in.leafSize(), in.manual(), null);
            default -> in;
        };
    }

    /**
     * İyileşme sırası: kötüden iyiye 0..3; UYGULANMAZ (yüklenen sertifika — yalnız zincir ölçülür) sorunsuz sayılır (3);
     * BİLİNMEYEN -1 (iyileşme sayılmaz).
     */
    static int rank(String level) {
        if (PqcReadiness.CRITICAL.equals(level)) return 0;
        if (PqcReadiness.RISK.equals(level)) return 1;
        if (PqcReadiness.PARTIAL.equals(level)) return 2;
        if (PqcReadiness.READY.equals(level) || PqcReadiness.NOT_APPLICABLE.equals(level)) return 3;
        return -1;
    }

    private static Map<String, Integer> zero() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String l : PqcReadiness.LEVELS) m.put(l, 0);
        return m;
    }
}
