package com.sitemonitor.service.crypto;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SSH ve e-posta (MX) kuantum denetimlerinin ORTAK sözlüğü (2026-12-24, kuantum geçişi paket K-B) — SAF. Kodlar kalıcıdır;
 * ön yüz ikizi {@code components/pqc/bulk/pqcProtocolModel.js} aynı listeleri tutar (test Java kaynağını okur).
 *
 * <p>Bu denetimler PQC SERTİFİKA seviyesini ({@link PqcReadiness}) asla değiştirmez: kendi kararları ({@link #VERDICTS})
 * vardır. Veritabanının {@code level} sütununda TLS seviyesiyle karışmasın diye önekle saklanır ({@code S:} / {@code M:},
 * {@link #levelColumn}); okuma tarafı {@link #verdictOfColumn} ile çözer — eski kod bu satırları seviye saymaz.
 */
public final class PqcProtocols {

    /** Sunucu hibrit kuantum anahtar değişimi sunuyor (SSH) / bütün ölçülen MX sunucuları sunuyor (e-posta). */
    public static final String PQ_HYBRID = "PQ_HYBRID";
    /** Yalnız e-posta: bazı MX sunucuları hibrit sunuyor, bazıları sunmuyor ya da ölçülemedi. */
    public static final String PARTIAL = "PARTIAL";
    /** Yalnız klasik anahtar değişimi. */
    public static final String CLASSIC_ONLY = "CLASSIC_ONLY";
    /** Ölçülemedi — asla "hazır" sayılmaz. */
    public static final String UNKNOWN = "UNKNOWN";

    /** Karar kodları (kalıcı, sıra = kötüden iyiye değil gösterim sırası; arayüz {@code pqp.proto.v.<KOD>}). */
    public static final List<String> VERDICTS = List.of(PQ_HYBRID, PARTIAL, CLASSIC_ONLY, UNKNOWN);

    // SSH sondası
    public static final String F_CONNECT = "CONNECT";
    public static final String F_NO_ANSWER = "NO_ANSWER";
    public static final String F_NOT_SSH = "NOT_SSH";
    public static final String F_OLD_PROTOCOL = "OLD_PROTOCOL";
    public static final String F_BAD_PACKET = "BAD_PACKET";
    public static final String F_TOO_LARGE = "TOO_LARGE";
    public static final String F_NO_KEXINIT = "NO_KEXINIT";
    // SMTP STARTTLS sondası (PqKeyExchangeProbe ile aynı adlar)
    public static final String F_STARTTLS = "STARTTLS";
    public static final String F_ALERT = "ALERT";
    public static final String F_BAD_REPLY = "BAD_REPLY";
    public static final String F_NO_KEYS = "NO_KEYS";
    // hizmet düzeyi
    public static final String F_PROXY = "PROXY";
    public static final String F_BLOCKED = "BLOCKED";
    public static final String F_DNS = "DNS";
    public static final String F_TIMEOUT = "TIMEOUT";
    public static final String F_ERROR = "ERROR";
    // MX araması
    public static final String F_NO_MX = "NO_MX";
    public static final String F_NULL_MX = "NULL_MX";
    public static final String F_NO_DOMAIN = "NO_DOMAIN";
    public static final String F_MX_LOOKUP_FAILED = "MX_LOOKUP_FAILED";
    public static final String F_MX_UNMEASURED = "MX_UNMEASURED";
    // MX sunucusu ölçülmedi (sınır)
    public static final String F_TIME = "TIME";
    public static final String F_HOST_LIMIT = "HOST_LIMIT";

    /** Başarısızlık / ölçülmeme nedenleri (kalıcı; arayüz {@code pqp.proto.f.<KOD>}). */
    public static final List<String> FAILURES = List.of(F_CONNECT, F_NO_ANSWER, F_NOT_SSH, F_OLD_PROTOCOL, F_BAD_PACKET,
            F_TOO_LARGE, F_NO_KEXINIT, F_STARTTLS, F_ALERT, F_BAD_REPLY, F_NO_KEYS, F_PROXY, F_BLOCKED, F_DNS, F_TIMEOUT,
            F_ERROR, F_NO_MX, F_NULL_MX, F_NO_DOMAIN, F_MX_LOOKUP_FAILED, F_MX_UNMEASURED, F_TIME, F_HOST_LIMIT);

    static final String SSH_PREFIX = "S:";
    static final String MAIL_PREFIX = "M:";

    private PqcProtocols() {}

    /** SAF: TLS dışı bir tür mü. */
    public static boolean isProtocol(String kind) {
        return PqcHostList.KIND_SSH.equals(kind) || PqcHostList.KIND_MAIL.equals(kind);
    }

    /** SAF: sonucun karar kodu (tanınmayan / yok = {@link #UNKNOWN}). */
    public static String verdictOf(Map<String, Object> res) {
        if (res == null) return UNKNOWN;
        Object v = res.get(PqcHostList.KIND_MAIL.equals(res.get("kind")) ? "mail_verdict" : "ssh_verdict");
        return v instanceof String s && VERDICTS.contains(s) ? s : UNKNOWN;
    }

    /** SAF: {@code level} sütununa yazılacak değer (≤ 16 karakter). */
    public static String levelColumn(String kind, String verdict) {
        String v = verdict != null && VERDICTS.contains(verdict) ? verdict : UNKNOWN;
        return (PqcHostList.KIND_MAIL.equals(kind) ? MAIL_PREFIX : SSH_PREFIX) + v;
    }

    /** SAF: {@code level} sütunu bir protokol kararıysa karar kodu, değilse null. */
    public static String verdictOfColumn(String col) {
        if (col == null) return null;
        if (col.startsWith(SSH_PREFIX) || col.startsWith(MAIL_PREFIX)) {
            String v = col.substring(2);
            return VERDICTS.contains(v) ? v : UNKNOWN;
        }
        return null;
    }

    /** SAF: sütun hangi türün (protokol değilse null). */
    public static String kindOfColumn(String col) {
        if (col == null) return null;
        if (col.startsWith(SSH_PREFIX)) return PqcHostList.KIND_SSH;
        if (col.startsWith(MAIL_PREFIX)) return PqcHostList.KIND_MAIL;
        return null;
    }

    /** Karar sırası (küçük = kötü); bilinmeyen karşılaştırılmaz. */
    public static int rank(String verdict) {
        if (verdict == null) return 9;
        return switch (verdict) {
            case CLASSIC_ONLY -> 0;
            case PARTIAL -> 1;
            case PQ_HYBRID -> 2;
            default -> 9;
        };
    }

    /** Ölçülemeyen / sınıra takılan protokol girdisi (karar UNKNOWN — asla yeşil değil). */
    public static Map<String, Object> unmeasured(String kind, String host, int port, String status, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", PqcHostList.KIND_MAIL.equals(kind) ? PqcHostList.KIND_MAIL : PqcHostList.KIND_SSH);
        m.put("host", host);
        m.put("port", port);
        m.put("status", status);
        if (PqcHostList.KIND_MAIL.equals(kind)) {
            m.put("mail_verdict", UNKNOWN);
            m.put("mail_failure", null);
            m.put("mx_hosts", new ArrayList<>());
            m.put("mx_total", null);
            m.put("mx_truncated", false);
            m.put("mx_measured", 0);
        } else {
            m.put("ssh_verdict", UNKNOWN);
            m.put("ssh_failure", null);
            m.put("software", null);
            m.put("proto_version", null);
            m.put("kex", new ArrayList<>());
            m.put("pq_kex", new ArrayList<>());
            m.put("host_keys", new ArrayList<>());
            m.put("weak", new ArrayList<>());
            m.put("via", null);
        }
        m.put("elapsed_ms", null);
        m.put("error", null);
        m.put("reason", reason);
        return m;
    }

    /** SAF: hata (ölçülemedi) sonucu — {@code failure} kodlu. */
    public static Map<String, Object> failed(String kind, String host, int port, String failure) {
        Map<String, Object> m = unmeasured(kind, host, port, "error", null);
        m.remove("reason");
        m.put(PqcHostList.KIND_MAIL.equals(kind) ? "mail_failure" : "ssh_failure",
                failure != null && FAILURES.contains(failure) ? failure : F_ERROR);
        return m;
    }
}
