package com.sitemonitor.service.crypto;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kuantum sonrası grup matrisi (2026-12-24, kuantum geçişi paket K-A). Sunucunun HANGİ PQ gruplarını kabul ettiğini
 * grup başına TEK ClientHello ile ölçer: her denemede {@code supported_groups} ve {@code key_share} yalnız o grubu
 * taşır; sunucu o grupla ServerHello (ya da o grubu isteyen HelloRetryRequest) dönerse "evet", el sıkışma hatası
 * (40 / 70 / 71) ya da TLS 1.2 ServerHello dönerse "hayır", başka her şey "bilinmiyor".
 *
 * <p>Grup kodları ve anahtar payı biçimleri {@link PqKeyExchangeProbe}'daki alıntılı açıklamadadır (IANA TLS Supported
 * Groups kaydı; RFC 10024; draft-ietf-tls-mlkem; draft-tls-westerbaan-xyber768d00-02). Saf ML-KEM-1024 payı
 * draft-ietf-tls-mlkem'e göre yalnız kapsülleme anahtarıdır (1568 B).
 *
 * <p>Ayrıca:
 * <ul>
 *   <li><b>Eski taslak</b>: X25519Kyber768Draft00 (0x6399) kabul ediliyor mu ({@link Result#draft()}).</li>
 *   <li><b>HelloRetryRequest</b>: PQ ve klasik grup birlikte önerilip yalnız X25519 payı gönderilince sunucu PQ grubunu
 *       isteyen HRR dönüyor mu ({@link Result#hrr()}). HRR bir HATA değildir; yalnız klasik pay gönderen istemcide bir
 *       tur fazla (gidiş-dönüş) maliyetidir. HRR asla "PQ yok" sayılmaz.</li>
 * </ul>
 *
 * <p>Sınırlar: uç başına en çok {@link #MAX_PROBES} deneme, sıralı; her deneme {@code 2 × zaman aşımı} bekçili
 * ({@link PqKeyExchangeProbe#DEADLINE}, iptal edilen görev kuyruktan hemen silinir); toplam bütçe dolunca kalan gruplar
 * "bilinmiyor" ve durum {@link #ST_PARTIAL}. Hata fırlatmaz. El sıkışma hiçbir zaman tamamlanmaz (yalnız ilk cevap okunur).
 */
public final class PqGroupMatrix {

    public static final String YES = "yes";
    public static final String NO = "no";
    public static final String UNKNOWN = "unknown";

    /** Bütün denemeler yapıldı. */
    public static final String ST_OK = "ok";
    /** Bütçe doldu, bazı gruplar denenmedi (bilinmiyor). */
    public static final String ST_PARTIAL = "partial";
    /** TLS 1.3 yok: PQ grubu sorulmadı (hepsi "hayır" değil, uygulanmaz). */
    public static final String ST_NO_TLS13 = "no_tls13";
    /** Hiçbir deneme karar veremedi (bağlantı yok / cevap yok). */
    public static final String ST_FAILED = "failed";

    public static final List<String> STATUSES = List.of(ST_OK, ST_PARTIAL, ST_NO_TLS13, ST_FAILED);

    public static final String G_X25519MLKEM768 = "X25519MLKEM768";
    public static final String G_SECP256R1MLKEM768 = "SecP256r1MLKEM768";
    public static final String G_SECP384R1MLKEM1024 = "SecP384r1MLKEM1024";
    public static final String G_MLKEM1024 = "MLKEM1024";
    public static final String G_DRAFT = "X25519Kyber768Draft00";

    /** Matristeki son (taslak olmayan) gruplar; sıra kalıcı (UI satırları bu sırada). */
    public static final List<String> GROUPS = List.of(G_X25519MLKEM768, G_SECP256R1MLKEM768, G_SECP384R1MLKEM1024,
            G_MLKEM1024);

    /** Hibrit (klasik + ML-KEM) son gruplar — "saf" ML-KEM ayrı sayılır. */
    public static final List<String> HYBRID = List.of(G_X25519MLKEM768, G_SECP256R1MLKEM768, G_SECP384R1MLKEM1024);

    /** 4 son grup + taslak + HRR. */
    public static final int MAX_PROBES = 6;
    /** Bir denemeye kalan bütçe bunun altındaysa deneme yapılmaz. */
    static final long MIN_PROBE_BUDGET_MS = 600;
    /** Saklanan JSON üst sınırı (sütun VARCHAR(500)). */
    public static final int MAX_JSON_CHARS = 480;

    private static final int ALERT_HANDSHAKE_FAILURE = 40;
    private static final int ALERT_PROTOCOL_VERSION = 70;
    private static final int ALERT_INSUFFICIENT_SECURITY = 71;

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private static final Map<String, Integer> CODES = Map.of(
            G_X25519MLKEM768, PqKeyExchangeProbe.GROUP_X25519MLKEM768,
            G_SECP256R1MLKEM768, PqKeyExchangeProbe.GROUP_SECP256R1MLKEM768,
            G_SECP384R1MLKEM1024, PqKeyExchangeProbe.GROUP_SECP384R1MLKEM1024,
            G_MLKEM1024, PqKeyExchangeProbe.GROUP_MLKEM1024,
            G_DRAFT, PqKeyExchangeProbe.GROUP_X25519KYBER768DRAFT00);

    private static volatile byte[] p256Point;
    private static volatile byte[] p384Point;
    private static volatile byte[] mlkem1024Ek;

    private PqGroupMatrix() {}

    /**
     * Ölçüm sonucu.
     *
     * @param status {@link #STATUSES} üyesi
     * @param groups {@link #GROUPS} sırasında grup → {@link #YES} / {@link #NO} / {@link #UNKNOWN}
     * @param draft  eski taslak grup sonucu
     * @param hrr    PQ grubunu isteyen HelloRetryRequest görüldü mü (null = ölçülmedi / uygulanmaz)
     */
    public record Result(String status, Map<String, String> groups, String draft, Boolean hrr) {

        public Result {
            status = STATUSES.contains(status) ? status : ST_FAILED;
            LinkedHashMap<String, String> g = new LinkedHashMap<>();
            for (String name : GROUPS) g.put(name, verdict(groups == null ? null : groups.get(name)));
            groups = Collections.unmodifiableMap(g);
            draft = verdict(draft);
        }

        /** TLS 1.3 yokken: denenmedi. */
        public static Result noTls13() {
            return new Result(ST_NO_TLS13, Map.of(), UNKNOWN, null);
        }

        /** Herhangi bir son grup "evet" mi. */
        public boolean anyFinalYes() {
            return groups.containsValue(YES);
        }

        /**
         * Yalnız taslak: taslak "evet", X25519MLKEM768 kesin "hayır" ve hiçbir son grup "evet" değil. Bilinmeyen bir son
         * grup varken bile X25519MLKEM768 "hayır" ise yeterli — tarayıcıların konuştuğu grup o.
         */
        public boolean draftOnly() {
            return YES.equals(draft) && NO.equals(groups.get(G_X25519MLKEM768)) && !anyFinalYes();
        }

        /** Kısa JSON (sütun {@code pq_groups}). */
        public String json() {
            StringBuilder b = new StringBuilder(160).append("{\"v\":1,\"st\":\"").append(status).append("\",\"g\":{");
            boolean first = true;
            for (Map.Entry<String, String> e : groups.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append('"').append(e.getKey()).append("\":\"").append(e.getValue()).append('"');
            }
            b.append("},\"draft\":\"").append(draft).append('"');
            if (hrr != null) b.append(",\"hrr\":").append(hrr);
            return b.append('}').toString();
        }

        /** API haritası (anahtarlar snake_case). */
        public Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status);
            m.put("groups", groups);
            m.put("draft", draft);
            m.put("hrr", hrr);
            return m;
        }

        /** Saklanan JSON'u okur; okunamayan / tanınmayan / fazla uzun → null (bilinmiyor, asla "hayır" değil). */
        public static Result parse(String json) {
            if (json == null || json.isBlank() || json.length() > 4000) return null;
            try {
                JsonNode n = JSON.readTree(json);
                if (n == null || !n.isObject() || n.path("v").asInt(0) != 1) return null;
                String st = n.path("st").asString("");
                if (!STATUSES.contains(st)) return null;
                Map<String, String> g = new LinkedHashMap<>();
                JsonNode gn = n.path("g");
                for (String name : GROUPS) g.put(name, gn.path(name).asString(UNKNOWN));
                JsonNode h = n.path("hrr");
                Boolean hrr = h.isBoolean() ? h.asBoolean() : null;
                return new Result(st, g, n.path("draft").asString(UNKNOWN), hrr);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    private static String verdict(String v) {
        if (v == null) return UNKNOWN;
        String s = v.trim().toLowerCase(Locale.ROOT);
        return YES.equals(s) || NO.equals(s) ? s : UNKNOWN;
    }

    /** {@link #measure(PqKeyExchangeProbe.Opener, String, int, long, Boolean, LongSupplier)} gerçek saatle. */
    public static Result measure(PqKeyExchangeProbe.Opener opener, String sni, int timeoutMs, long budgetMs,
                                 Boolean tls13) {
        return measure(opener, sni, timeoutMs, budgetMs, tls13, System::currentTimeMillis);
    }

    /**
     * Matrisi ölçer. {@code tls13} {@code false} ise hiç bağlanmaz ({@link #ST_NO_TLS13}). Denemeler sıralıdır; her
     * denemenin zaman aşımı min(timeoutMs, kalan / 2) — bekçi süresi {@code 2 × zaman aşımı} kalan bütçeyi aşmaz.
     * HRR denemesi yalnız X25519MLKEM768 "evet" ise yapılır (PQ'yu kabul etmeyen sunucu PQ isteyemez).
     */
    public static Result measure(PqKeyExchangeProbe.Opener opener, String sni, int timeoutMs, long budgetMs,
                                 Boolean tls13, LongSupplier clock) {
        if (Boolean.FALSE.equals(tls13)) return Result.noTls13();
        long deadline = clock.getAsLong() + Math.max(0, budgetMs);
        Map<String, String> g = new LinkedHashMap<>();
        boolean partial = false;
        int decided = 0;
        for (String name : GROUPS) {
            int to = slice(timeoutMs, deadline - clock.getAsLong());
            if (to <= 0) {
                partial = true;
                g.put(name, UNKNOWN);
                continue;
            }
            String v = probeGroup(opener, sni, to, CODES.get(name));
            if (!UNKNOWN.equals(v)) decided++;
            g.put(name, v);
        }
        String draft = UNKNOWN;
        int to = slice(timeoutMs, deadline - clock.getAsLong());
        if (to <= 0) partial = true;
        else {
            draft = probeGroup(opener, sni, to, CODES.get(G_DRAFT));
            if (!UNKNOWN.equals(draft)) decided++;
        }
        Boolean hrr = null;
        if (YES.equals(g.get(G_X25519MLKEM768))) {
            to = slice(timeoutMs, deadline - clock.getAsLong());
            if (to <= 0) partial = true;
            else hrr = probeHrr(opener, sni, to);
        }
        String status = partial ? ST_PARTIAL : decided == 0 ? ST_FAILED : ST_OK;
        return new Result(status, g, draft, hrr);
    }

    /** Bir denemenin zaman aşımı: kalan bütçenin yarısı (bekçi 2× sürer), en çok {@code timeoutMs}; yetmiyorsa 0. */
    static int slice(int timeoutMs, long remaining) {
        if (remaining < MIN_PROBE_BUDGET_MS) return 0;
        return (int) Math.max(250, Math.min(Math.max(250, timeoutMs), remaining / 2));
    }

    /** Tek grup denemesi: {@link #YES} / {@link #NO} / {@link #UNKNOWN}. Hata fırlatmaz. */
    static String probeGroup(PqKeyExchangeProbe.Opener opener, String sni, int timeoutMs, int group) {
        byte[] share = shareFor(group);
        if (share == null) return UNKNOWN;
        Exchange ex = exchange(opener, sni, timeoutMs, PqKeyExchangeProbe.u16s(group), group, share);
        return verdictOf(ex, group);
    }

    /** SAF: bir denemenin cevabından grup hükmü. */
    static String verdictOf(Exchange ex, int group) {
        if (ex == null) return UNKNOWN;
        if (ex.alert() >= 0) {
            int a = ex.alert();
            return a == ALERT_HANDSHAKE_FAILURE || a == ALERT_PROTOCOL_VERSION || a == ALERT_INSUFFICIENT_SECURITY
                    ? NO : UNKNOWN;
        }
        Facts f = ex.facts();
        if (f == null) return UNKNOWN;
        if (!f.tls13()) return NO;                       // TLS 1.2 ServerHello: bu grup TLS 1.3'te sunulmuyor
        if (f.group() == group) return YES;              // ServerHello ya da bu grubu isteyen HRR
        return UNKNOWN;                                  // önerilmeyen grup seçildi — protokol dışı cevap
    }

    /**
     * HRR denemesi: X25519MLKEM768 + X25519 önerilir, yalnız X25519 payı gönderilir. PQ grubunu isteyen HRR → true;
     * doğrudan X25519 ServerHello → false (sunucu klasik payla yetiniyor); başka her şey → null.
     */
    static Boolean probeHrr(PqKeyExchangeProbe.Opener opener, String sni, int timeoutMs) {
        byte[] hybrid = PqKeyExchangeProbe.keyShare();
        if (hybrid == null) return null;
        byte[] x25519 = Arrays.copyOfRange(hybrid, hybrid.length - PqKeyExchangeProbe.X25519_PUB_LEN, hybrid.length);
        Exchange ex = exchange(opener, sni, timeoutMs,
                PqKeyExchangeProbe.u16s(PqKeyExchangeProbe.GROUP_X25519MLKEM768, PqKeyExchangeProbe.GROUP_X25519),
                PqKeyExchangeProbe.GROUP_X25519, x25519);
        return hrrOf(ex);
    }

    /** SAF: HRR denemesinin hükmü. */
    static Boolean hrrOf(Exchange ex) {
        if (ex == null || ex.facts() == null || !ex.facts().tls13()) return null;
        Facts f = ex.facts();
        if (f.hrr() && f.group() == PqKeyExchangeProbe.GROUP_X25519MLKEM768) return true;
        if (!f.hrr() && f.group() == PqKeyExchangeProbe.GROUP_X25519) return false;
        return null;
    }

    /** Bir denemenin ham sonucu: ServerHello gerçekleri ya da alert açıklaması (−1 = alert yok). */
    record Exchange(Facts facts, int alert) {}

    /** ServerHello gerçekleri: TLS 1.3 mü, key_share grubu (−1 = yok), HRR mi. */
    record Facts(boolean tls13, int group, boolean hrr) {}

    /** Tek ClientHello gönderir, ilk cevabı okur (bekçili). Bağlantı / okuma hatası → null. */
    private static Exchange exchange(PqKeyExchangeProbe.Opener opener, String sni, int timeoutMs, byte[] groups,
                                     int shareGroup, byte[] share) {
        if (opener == null) return null;
        int to = Math.max(250, timeoutMs);
        AtomicReference<Socket> held = new AtomicReference<>();
        ScheduledFuture<?> guard = PqKeyExchangeProbe.DEADLINE.schedule(
                () -> PqKeyExchangeProbe.closeQuietly(held.get()), 2L * to, TimeUnit.MILLISECONDS);
        Socket s = null;
        try {
            s = opener.open(to, held::set);
            held.set(s);
            s.setSoTimeout(to);
            OutputStream out = s.getOutputStream();
            out.write(PqKeyExchangeProbe.clientHello(sni, groups, shareGroup, share));
            out.flush();
            PqKeyExchangeProbe.Reply reply = PqKeyExchangeProbe.readReply(new DataInputStream(s.getInputStream()));
            if (reply.alert() >= 0) return new Exchange(null, reply.alert());
            if (reply.body() == null) return null;
            Facts f = facts(reply.body());
            return f == null ? null : new Exchange(f, -1);
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            guard.cancel(false);
            PqKeyExchangeProbe.closeQuietly(held.get());
            PqKeyExchangeProbe.closeQuietly(s);
        }
    }

    /** SAF: ServerHello / HRR gövdesinden gerçekler; okunamazsa null. Eklenti döngüsü sınırlı (≤ 128). */
    static Facts facts(byte[] sh) {
        if (sh == null || sh.length < 38) return null;
        try {
            int p = 2;
            boolean hrr = Arrays.equals(Arrays.copyOfRange(sh, p, p + 32), PqKeyExchangeProbe.HRR_RANDOM);
            p += 32;
            int sidLen = sh[p] & 0xFF;
            p += 1 + sidLen + 2 + 1;
            if (p > sh.length) return null;
            if (p + 2 > sh.length) return new Facts(false, -1, false);
            int extEnd = p + 2 + PqKeyExchangeProbe.u16(sh, p);
            p += 2;
            boolean tls13 = false;
            int group = -1;
            int guard = 0;
            while (p + 4 <= extEnd && p + 4 <= sh.length && guard++ < 128) {
                int type = PqKeyExchangeProbe.u16(sh, p);
                int len = PqKeyExchangeProbe.u16(sh, p + 2);
                int body = p + 4;
                if (body + len > sh.length) break;
                if (type == 0x002B && len >= 2) tls13 = PqKeyExchangeProbe.u16(sh, body) == 0x0304;
                if (type == 0x0033 && len >= 2) group = PqKeyExchangeProbe.u16(sh, body);
                p = body + len;
            }
            return new Facts(tls13, group, hrr);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Grubun ClientHello anahtar payı; sağlayıcı yoksa null (o grup "bilinmiyor"). */
    static byte[] shareFor(int group) {
        byte[] hybrid = PqKeyExchangeProbe.keyShare();               // ML-KEM-768 ek (1184) ‖ X25519 (32)
        try {
            return switch (group) {
                case PqKeyExchangeProbe.GROUP_X25519MLKEM768 -> hybrid;
                case PqKeyExchangeProbe.GROUP_SECP256R1MLKEM768 -> {
                    byte[] pt = ecPoint(256);
                    yield hybrid == null || pt == null ? null : concat(pt, ek768(hybrid));
                }
                case PqKeyExchangeProbe.GROUP_SECP384R1MLKEM1024 -> {
                    byte[] pt = ecPoint(384);
                    byte[] ek = mlkem1024();
                    yield pt == null || ek == null ? null : concat(pt, ek);
                }
                case PqKeyExchangeProbe.GROUP_MLKEM1024 -> mlkem1024();
                case PqKeyExchangeProbe.GROUP_X25519KYBER768DRAFT00 -> hybrid == null ? null
                        : concat(Arrays.copyOfRange(hybrid, hybrid.length - PqKeyExchangeProbe.X25519_PUB_LEN,
                                hybrid.length), ek768(hybrid));
                default -> null;
            };
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static byte[] ek768(byte[] hybrid) {
        return Arrays.copyOfRange(hybrid, 0, PqKeyExchangeProbe.MLKEM768_EK_LEN);
    }

    static final int MLKEM1024_EK_LEN = 1568;

    private static byte[] mlkem1024() {
        byte[] k = mlkem1024Ek;
        if (k != null) return k;
        synchronized (PqGroupMatrix.class) {
            if (mlkem1024Ek != null) return mlkem1024Ek;
            try {
                byte[] spki = KeyPairGenerator.getInstance("ML-KEM-1024").generateKeyPair().getPublic().getEncoded();
                if (spki.length < MLKEM1024_EK_LEN) return null;
                mlkem1024Ek = Arrays.copyOfRange(spki, spki.length - MLKEM1024_EK_LEN, spki.length);
                return mlkem1024Ek;
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** Sıkıştırılmamış EC noktası (0x04 ‖ X ‖ Y), sabit uzunlukta. */
    private static byte[] ecPoint(int bits) {
        byte[] k = bits == 256 ? p256Point : p384Point;
        if (k != null) return k;
        synchronized (PqGroupMatrix.class) {
            k = bits == 256 ? p256Point : p384Point;
            if (k != null) return k;
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec(bits == 256 ? "secp256r1" : "secp384r1"));
                ECPublicKey pub = (ECPublicKey) g.generateKeyPair().getPublic();
                int n = bits / 8;
                byte[] out = new byte[1 + 2 * n];
                out[0] = 0x04;
                fixed(pub.getW().getAffineX(), out, 1, n);
                fixed(pub.getW().getAffineY(), out, 1 + n, n);
                if (bits == 256) p256Point = out;
                else p384Point = out;
                return out;
            } catch (Exception e) {
                return null;
            }
        }
    }

    private static void fixed(BigInteger v, byte[] out, int off, int len) {
        byte[] b = v.toByteArray();
        int start = Math.max(0, b.length - len);
        int n = b.length - start;
        System.arraycopy(b, start, out, off + len - n, n);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
