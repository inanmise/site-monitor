package com.sitemonitor.service.crypto;

import com.sitemonitor.service.CertificateCheckerService;
import com.sitemonitor.service.SecretMask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tek bir ana bilgisayarın kuantum geçişi ölçümü (2026-12-11, kuantum geçişi paket B — toplu tarama ve tedarikçi listesi).
 * Paket A'nın AYNI motoru: {@link CertificateCheckerService#check} (SSRF koruması, proxy kararı {@code use_proxy ∧ proxy
 * ayarı ∧ ¬NO_PROXY}, ağ sınıfı geçici hatada yeniden deneme, tam zincir, {@link ChromeP256CaRule}, ayrı TLS 1.3 / hibrit
 * anahtar değişimi sondası) + {@link PqcReadiness}. Hiçbir şey YAZMAZ (envanter, alarm, önbellek yok).
 *
 * <p>Yanıt küçük ve sabit alanlı bir haritadır ({@link #compact}); bilinmeyen değer {@code null} kalır — arayüz asla "hazır"
 * saymaz. TLS kipi {@code default} (herkese açık {@code /check} denetleyicisiyle aynı: TLS 1.3 dâhil en iyisini anlaşır).
 */
@Service
public class PqcHostProbe {

    /** Deneme başına zaman aşımı (sn) — {@code CertificateCheckerService} tavanı 60. */
    @Value("${site.monitor.pqc.scan.timeout-seconds:8}")
    int timeoutSeconds = 8;

    /**
     * Grup matrisinin ana bilgisayar başına süre bütçesi (ms; paket K-A). Toplu tarama / tedarikçi ana bilgisayar tavanı
     * 90 sn; ana kontrol + matris + düğümler bu tavanın altında kalır.
     */
    static final long GROUPS_BUDGET_MS = 15_000L;
    /** IP başına düğüm ölçümünün bütçesi (ms; yalnız istendiğinde). */
    static final long NODES_BUDGET_MS = 20_000L;
    /** Ana kontrol + derin ölçüm toplam tavanı (ms) — taramanın 90 sn ana bilgisayar sınırının altında. */
    static final long HOST_TOTAL_MS = 80_000L;
    /** Bu bütçenin altında yeni derin ölçüm başlatılmaz. */
    static final long MIN_DEEP_BUDGET_MS = 1_500L;

    private static final Logger log = LoggerFactory.getLogger(PqcHostProbe.class);
    private final CertificateCheckerService checker;
    private PqDeepProbe deepProbe;
    private com.sitemonitor.service.AppSettingsService appSettings;
    java.util.function.LongSupplier clock = System::currentTimeMillis;

    public PqcHostProbe(CertificateCheckerService checker) {
        this.checker = checker;
    }

    /** İsteğe bağlı: yoksa (dar test dilimleri) derin ölçüm yapılmaz — paket K-A öncesi çıktı. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDeepProbe(PqDeepProbe deepProbe) {
        this.deepProbe = deepProbe;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAppSettings(com.sitemonitor.service.AppSettingsService appSettings) {
        this.appSettings = appSettings;
    }

    /** Yönetici ayarı {@code site.monitor.pqc.deep.nodes} (varsayılan kapalı; okunamaz → kapalı). */
    public boolean nodesSetting() {
        if (appSettings == null) return false;
        try {
            return appSettings.getBoolean(PqDeepMeasureJob.KEY_NODES, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Map<String, Object> probe(String host, int port, boolean useProxy) {
        return probe(host, port, useProxy, false);
    }

    /**
     * Ana kontrol + (paket K-A) grup matrisi ve istenirse IP başına düğümler. Hata, STARTTLS ya da derin sonda bileşeni
     * yoksa derin ölçüm yapılmaz (alanlar {@code null}).
     */
    public Map<String, Object> probe(String host, int port, boolean useProxy, boolean nodes) {
        long started = clock.getAsLong();
        Map<String, Object> raw;
        try {
            raw = checker.check(host, port, useProxy, "default", Math.max(1, Math.min(timeoutSeconds, 60)));
        } catch (RuntimeException e) {
            // Sınıf adı ekrana gitmez: neden kodu (UI çevirir) + yalnız sunucu günlüğünde ayrıntı
            log.debug("PQC toplu ölçüm beklenmeyen hata ({}:{}): {}", SecretMask.logUrl(host), port, e.getClass().getSimpleName());
            return unmeasured(host, port, "error", "probe_failed");
        }
        PqGroupMatrix.Result groups = null;
        PqDeepFacts.Nodes nodeResult = null;
        if (deepProbe != null && raw != null && !"error".equals(raw.get("status")) && raw.get("pq_starttls") == null) {
            int timeoutMs = Math.max(1, Math.min(timeoutSeconds, 60)) * 1000;
            Boolean tls13 = raw.get("tls13_supported") instanceof Boolean b ? b : null;
            long left = HOST_TOTAL_MS - (clock.getAsLong() - started);
            long gBudget = Math.min(GROUPS_BUDGET_MS, nodes ? left / 2 : left);
            if (gBudget >= MIN_DEEP_BUDGET_MS) {
                try {
                    groups = deepProbe.measureGroups(host, port, "proxy".equals(raw.get("via")), str(raw.get("peer_ip")),
                            timeoutMs, gBudget, tls13);
                } catch (RuntimeException e) {
                    log.debug("PQ grup matrisi atlandı ({}:{}): {}", SecretMask.logUrl(host), port, e.getClass().getSimpleName());
                }
            }
            if (nodes) {
                long nBudget = Math.min(NODES_BUDGET_MS, HOST_TOTAL_MS - (clock.getAsLong() - started));
                if (nBudget >= MIN_DEEP_BUDGET_MS) {
                    try {
                        nodeResult = deepProbe.measureNodes(host, port, useProxy, timeoutMs, nBudget);
                    } catch (RuntimeException e) {
                        log.debug("PQ düğüm ölçümü atlandı ({}:{}): {}", SecretMask.logUrl(host), port, e.getClass().getSimpleName());
                    }
                }
            }
        }
        return compact(host, port, raw, groups, nodeResult);
    }

    /** SAF: denetleyici haritası → sabit alanlı özet (+ seviye / nedenler). */
    static Map<String, Object> compact(String host, int port, Map<String, Object> raw) {
        return compact(host, port, raw, null, null);
    }

    /** SAF: + paket K-A derin ölçümü (matris / düğümler; {@code null} = ölçülmedi). */
    static Map<String, Object> compact(String host, int port, Map<String, Object> raw, PqGroupMatrix.Result groups,
                                       PqDeepFacts.Nodes nodes) {
        Map<String, Object> r = raw == null ? Map.of() : raw;
        boolean error = "error".equals(r.get("status"));
        PqcReadiness.Result p = PqcReadiness.evaluate(
                str(r.get("chrome_p256_ca")), str(r.get("pq_key_exchange")),
                r.get("tls13_supported") instanceof Boolean b ? b : null,
                str(r.get("public_key_algorithm")),
                r.get("public_key_size") instanceof Number n ? Integer.valueOf(n.intValue()) : null, false,
                str(r.get("pq_hello_compat")), error ? PqcReadiness.Deep.NONE : PqDeepFacts.deepOf(groups, nodes));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", host);
        m.put("port", port);
        m.put("status", error ? "error" : "ok");
        m.put("level", p.level());
        m.put("reasons", p.reasons());
        m.put("tls13", r.get("tls13_supported") instanceof Boolean b ? b : null);
        m.put("pq_kex", str(r.get("pq_key_exchange")));
        m.put("pq_group", clip(str(r.get("pq_kex_group")), 60));
        // Paket F4: büyük ClientHello uyumu (yalnız ok / failed) + STARTTLS lehçesi (ya da PROXY = vekilden ölçülmedi)
        m.put("hello_compat", com.sitemonitor.dto.CertificateDto.knownHelloCompat(str(r.get("pq_hello_compat"))));
        m.put("starttls", clip(str(r.get("pq_starttls")), 8));
        m.put("chrome_p256", str(r.get("chrome_p256_ca")));
        m.put("chrome_link", str(r.get("chrome_p256_ca_link")));
        m.put("ca_subjects", subjects(r.get("chrome_p256_ca_subjects")));
        m.put("cert_status", error ? null : str(r.get("status")));
        m.put("issuer_cn", clip(str(r.get("issuer_cn")), 200));
        m.put("not_after", str(r.get("not_after")));
        m.put("days_remaining", r.get("days_remaining") instanceof Number n ? n.intValue() : null);
        m.put("key_alg", str(r.get("public_key_algorithm")));
        m.put("key_size", r.get("public_key_size") instanceof Number n ? n.intValue() : null);
        m.put("trust", str(r.get("trust_status")));
        m.put("tls_version", str(r.get("tls_version")));
        m.put("via", str(r.get("via")));
        m.put("elapsed_ms", r.get("elapsed_ms") instanceof Number n ? n.longValue() : null);
        m.put("error", error ? clip(str(r.get("error")), 200) : null);
        m.put("error_class", error ? str(r.get("error_class")) : null);
        // Paket K-A: grup matrisi (+ HRR) ve IP başına düğümler; ölçülmediyse null (arayüz "ölçülmedi" der)
        m.put("pq_groups", groups == null || error ? null : groups.asMap());
        m.put("pq_hrr", groups == null || error ? null : groups.hrr());
        m.put("pq_nodes", nodes == null || error ? null : nodes.asMap());
        return m;
    }

    /** Ölçülemeyen / zamanında bitmeyen ana bilgisayar: seviye UNKNOWN (asla hazır değil). */
    static Map<String, Object> unmeasured(String host, int port, String status, String reason) {
        Map<String, Object> m = compact(host, port, Map.of("status", "error"));
        m.put("status", status);
        m.put("error", null);
        m.put("reason", reason);
        return m;
    }

    private static List<String> subjects(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) {
                if (x instanceof String s && !s.isBlank()) out.add(clip(s, 200));
                if (out.size() == 3) break;
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o instanceof String s && !s.isBlank() ? s : null;
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
