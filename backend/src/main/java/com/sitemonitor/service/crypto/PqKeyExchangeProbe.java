package com.sitemonitor.service.crypto;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Kuantum sonrası (PQ) hibrit anahtar değişimi sondası — sunucu TLS 1.3'te {@code X25519MLKEM768}
 * (IANA named group 0x11EC, draft-ietf-tls-ecdhe-mlkem) seçiyor mu?
 *
 * <p><b>Neden ayrı bir sonda:</b> sertifikanın imza/anahtar algoritması ({@link CryptoClassifier}) "bugün kaydedilip
 * yarın çözülür" (harvest-now-decrypt-later) riskine cevap vermez; o risk oturum anahtarının nasıl kurulduğuna
 * bağlıdır. JDK 25'in JSSE yığını bu grubu henüz sunamadığı için ana el sıkışmasında gözlenemez. Bu sınıf yalnız
 * ClientHello gönderir ve ilk ServerHello'yu okur; el sıkışmasını TAMAMLAMAZ (anahtar türetilmez, sertifika okunmaz).
 *
 * <p><b>Yöntem:</b> ClientHello {@code supported_groups = [X25519MLKEM768, x25519, secp256r1, secp384r1]} ilan eder ama
 * {@code key_share}'i YALNIZ X25519MLKEM768 için gönderir (ML-KEM-768 kapsülleme anahtarı 1184 B + X25519 32 B).
 * <ul>
 *   <li>ServerHello key_share grubu 0x11EC → {@link Result#SUPPORTED}.</li>
 *   <li>HelloRetryRequest başka bir grup istiyor, ya da sunucu TLS 1.3 seçmiyor → {@link Result#NOT_SUPPORTED}.</li>
 *   <li>Alert, zaman aşımı, bağlantı/ayrıştırma hatası → {@link Result#UNKNOWN} (hüküm UYDURULMAZ; ör. büyük
 *       ClientHello'yu düşüren bir ara cihaz ile "desteklemiyor" ayırt edilemez).</li>
 * </ul>
 *
 * <p>ClientHello TLS 1.2 ECDHE takımlarını da sunar: yalnız TLS 1.2 konuşan sunucu alert yerine ServerHello döner ve
 * {@link Detail#tls13()} = false kesin bilgi olur. Vekil yolunda sonda aynı ClientHello'yu {@code CONNECT} tünelinden
 * gönderir ({@link #probeDetailed(Opener, String, int)}); toplam süre {@code 2 × timeoutMs} ile sınırlıdır.
 *
 * <p>ML-KEM ve X25519 anahtarları JDK'nın kendi sağlayıcısından (JEP 496) bir kez üretilip yeniden kullanılır:
 * el sıkışması hiç tamamlanmadığı için paylaşılan sır üretilmez, yeniden kullanım güvenlik riski taşımaz.
 */
public final class PqKeyExchangeProbe {

    /** Sonda hükmü (DB'de {@code pq_key_exchange} kolonu olarak saklanır). */
    public enum Result { SUPPORTED, NOT_SUPPORTED, UNKNOWN }

    /** IANA TLS Supported Groups: X25519MLKEM768. */
    static final int GROUP_X25519MLKEM768 = 0x11EC;
    static final int GROUP_X25519 = 0x001D;
    static final int GROUP_SECP256R1 = 0x0017;
    static final int GROUP_SECP384R1 = 0x0018;

    /*
     * Paket K-A (2026-12-24) grup matrisi kodları — IANA "TLS Supported Groups" kaydından doğrulandı
     * (https://www.iana.org/assignments/tls-parameters, grup tablosu):
     *   0x11EB SecP256r1MLKEM768, 0x11EC X25519MLKEM768, 0x11ED SecP384r1MLKEM1024 — RFC 10024
     *          (yayımlanmış draft-ietf-tls-ecdhe-mlkem); anahtar payı sırası: P-256 noktası (65 B) ‖ ML-KEM-768 ek (1184 B),
     *          ML-KEM-768 ek ‖ X25519 (32 B), P-384 noktası (97 B) ‖ ML-KEM-1024 ek (1568 B).
     *   0x0202 MLKEM1024 (saf ML-KEM) — draft-ietf-tls-mlkem; anahtar payı = ML-KEM-1024 ek (1568 B).
     *   0x6399 X25519Kyber768Draft00 (IANA'da OBSOLETE) — draft-tls-westerbaan-xyber768d00-02; anahtar payı sırası
     *          X25519 (32 B) ‖ Kyber768 açık anahtarı (1184 B; ML-KEM-768 ek ile aynı yapı ve uzunluk).
     */
    static final int GROUP_SECP256R1MLKEM768 = 0x11EB;
    static final int GROUP_SECP384R1MLKEM1024 = 0x11ED;
    static final int GROUP_MLKEM1024 = 0x0202;
    static final int GROUP_X25519KYBER768DRAFT00 = 0x6399;

    static final int MLKEM768_EK_LEN = 1184;
    static final int X25519_PUB_LEN = 32;

    /** RFC 8446 §4.1.3: HelloRetryRequest'in sabit random değeri. */
    static final byte[] HRR_RANDOM = hex("CF21AD74E59A6111BE1D8C021E65B891C2A211167ABB8C5E079E09E2C8A8339C");

    private static final int MAX_HANDSHAKE_BYTES = 64 * 1024;
    private static final Pattern IP_LITERAL = Pattern.compile("^[0-9.]+$|.*:.*");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile byte[] keyShare;

    private PqKeyExchangeProbe() {}

    /**
     * Sonda ayrıntısı (2026-12-11, kuantum geçişi paket A): {@code tls13} = sunucu TLS 1.3 seçti mi (null = cevap
     * okunamadı), {@code group} = sunucunun seçtiği / HelloRetryRequest'te istediği anahtar değişimi grubu
     * ({@link #groupName}; TLS 1.2'de ServerHello grubu söylemez → null).
     */
    public record Detail(Result result, Boolean tls13, String group, String failure, String helloCompat) {
        static final Detail UNKNOWN_DETAIL = new Detail(Result.UNKNOWN, null, null);

        /** Paket A biçimi (başarısızlık nedeni ve büyük ClientHello uyumu yok). */
        public Detail(Result result, Boolean tls13, String group) {
            this(result, tls13, group, null, null);
        }

        static Detail failed(String failure) {
            return new Detail(Result.UNKNOWN, null, null, failure, null);
        }

        Detail withCompat(String compat) {
            return new Detail(result, tls13, group, failure, compat);
        }
    }

    // ── Başarısızlık nedenleri (yalnız bellekte; DB'ye yazılmaz) ─────────────
    /** Soket açılamadı (TCP / vekil tüneli). */
    static final String F_CONNECT = "CONNECT";
    /** STARTTLS ön konuşması başarısız ({@link StartTlsPreamble}). */
    static final String F_STARTTLS = "STARTTLS";
    /** ClientHello gönderildi ama cevap yok: zaman aşımı, sıfırlama (RST), bağlantı kapandı, bekçi kesti. */
    static final String F_NO_ANSWER = "NO_ANSWER";
    /** Sunucu TLS alert ile cevap verdi (büyük ClientHello DÜŞÜRÜLMEDİ). */
    static final String F_ALERT = "ALERT";
    /** Cevap geldi ama okunamadı (TLS değil / bozuk). */
    static final String F_BAD_REPLY = "BAD_REPLY";
    /** Anahtar üretilemedi (sağlayıcı yok). */
    static final String F_NO_KEYS = "NO_KEYS";

    // ── Büyük ClientHello uyumu (2026-12-12, paket F4; DB {@code pq_hello_compat}, değerler kalıcı) ──
    /** Hibrit ClientHello (~1.3 KB, birden çok TCP parçası) bir TLS cevabı aldı. */
    public static final String COMPAT_OK = "ok";
    /** Hibrit ClientHello cevapsız kaldı, küçük klasik ClientHello cevap aldı, hibrit yeniden denemesi yine cevapsız. */
    public static final String COMPAT_FAILED = "failed";
    /** Hibrit cevapsız ama klasik de cevapsız / ikinci deneme bağlanamadı — karar verilemedi. */
    public static final String COMPAT_UNKNOWN = "unknown";

    /** Ham soketi açan çağıran (doğrudan bağlantı ya da vekil CONNECT tüneli). {@code onSocket}: bekçiye kayıt. */
    @FunctionalInterface
    public interface Opener {
        Socket open(int timeoutMs, java.util.function.Consumer<Socket> onSocket) throws IOException;
    }

    /**
     * Toplam süre bekçisi: yavaş damlatan bir sunucu / vekil her okumada timeoutMs'i yenileyemesin. İptal edilen görev
     * kuyruktan HEMEN silinir (2026-12-24 prod kapısı): her sertifika kontrolü sonda başına bir bekçi kurup bitince iptal
     * ediyor; silinmeyen iptal görevleri 2 × zaman aşımı boyunca kuyrukta kapanmış soketleri tutuyordu (saatlik taramada
     * envanter × deneme kadar birikim).
     */
    static final java.util.concurrent.ScheduledThreadPoolExecutor DEADLINE = deadlinePool();

    private static java.util.concurrent.ScheduledThreadPoolExecutor deadlinePool() {
        java.util.concurrent.ScheduledThreadPoolExecutor ex = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "pq-probe-deadline");
            t.setDaemon(true);
            return t;
        });
        ex.setRemoveOnCancelPolicy(true);
        return ex;
    }

    /**
     * Sondayı çalıştırır. Hata fırlatmaz: her başarısızlık {@link Result#UNKNOWN}.
     *
     * @param connectHost bağlanılacak adres (ana kontrolün ulaştığı IP; boşsa {@code sni})
     * @param sni         SNI adı (IP literal ise SNI gönderilmez)
     */
    public static Result probe(String connectHost, String sni, int port, int timeoutMs) {
        return probeDetailed(connectHost, sni, port, timeoutMs).result();
    }

    /** Doğrudan bağlantıyla ayrıntılı sonda. */
    public static Detail probeDetailed(String connectHost, String sni, int port, int timeoutMs) {
        String host = connectHost == null || connectHost.isBlank() ? sni : connectHost;
        if (host == null || host.isBlank()) return Detail.UNKNOWN_DETAIL;
        return probeDetailed(directOpener(host, port), sni, timeoutMs);
    }

    /**
     * Verilen açıcıyla ayrıntılı sonda. Toplam süre {@code 2 × timeoutMs} ile sınırlıdır: süre dolunca soket kapatılır
     * (bağlantı, tünel yanıtı ya da ServerHello okunurken bile) ve sonuç {@link Result#UNKNOWN} olur.
     */
    public static Detail probeDetailed(Opener opener, String sni, int timeoutMs) {
        return probeDetailed(opener, sni, timeoutMs, null, true);
    }

    /**
     * Tek deneme. {@code starttls} null değilse ClientHello'dan önce {@link StartTlsPreamble} ön konuşması yapılır;
     * {@code hybrid} false ise küçük klasik ClientHello (yalnız X25519 anahtar payı, ~250 B) gönderilir. Toplam süre
     * {@code 2 × timeoutMs} (ön konuşma dâhil). Hata fırlatmaz; başarısızlık {@link Detail#failure()}'da.
     */
    static Detail probeDetailed(Opener opener, String sni, int timeoutMs, StartTlsPreamble.Protocol starttls,
                                boolean hybrid) {
        if (opener == null) return Detail.failed(F_CONNECT);
        int to = Math.max(250, timeoutMs);
        java.util.concurrent.atomic.AtomicReference<Socket> held = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.ScheduledFuture<?> guard = DEADLINE.schedule(() -> closeQuietly(held.get()),
                2L * to, java.util.concurrent.TimeUnit.MILLISECONDS);
        int phase = 0;                                   // 0 bağlanıyor, 1 ön konuşma, 2 ClientHello gönderildi
        Socket s = null;
        try {
            s = opener.open(to, held::set);
            held.set(s);
            s.setSoTimeout(to);
            phase = 1;
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            StartTlsPreamble.negotiate(in, out, starttls);
            byte[] share = keyShare();
            if (share == null) return Detail.failed(F_NO_KEYS);
            byte[] hello = hybrid ? clientHello(sni, share) : classicClientHello(sni, share);
            phase = 2;
            out.write(hello);
            out.flush();
            Reply reply = readReply(new DataInputStream(in));
            if (reply.failure() != null) return Detail.failed(reply.failure());
            Detail d = classifyDetailed(reply.body());
            return d.result() == Result.UNKNOWN && d.tls13() == null ? Detail.failed(F_BAD_REPLY) : d;
        } catch (IOException e) {
            return Detail.failed(phase == 0 ? F_CONNECT : phase == 1 ? F_STARTTLS : F_NO_ANSWER);
        } catch (Exception e) {
            return Detail.failed(phase == 2 ? F_BAD_REPLY : phase == 1 ? F_STARTTLS : F_CONNECT);
        } finally {
            guard.cancel(false);
            closeQuietly(held.get());
            closeQuietly(s);
        }
    }

    /**
     * Büyük (hibrit) ClientHello uyumu dâhil sonda (2026-12-12, paket F4). Hibrit ClientHello ML-KEM-768 anahtar payıyla
     * ~1.3 KB'tır ve tek TCP parçasına sığmaz; bazı ara cihazlar (güvenlik duvarı, yük dengeleyici, IPS) böyle ClientHello'yu
     * sessizce düşürür. Yol:
     * <ol>
     *   <li>Hibrit deneme cevap aldı (ServerHello ya da alert) → {@link #COMPAT_OK}.</li>
     *   <li>Cevapsız ({@link #F_NO_ANSWER}) → küçük klasik ClientHello. O da cevapsızsa {@link #COMPAT_UNKNOWN}
     *       (uç genel olarak cevap vermiyor).</li>
     *   <li>Klasik cevap aldıysa hibrit BİR KEZ daha denenir (anlık yavaşlık yanlış alarm olmasın): cevap gelirse onun
     *       hükmü + {@link #COMPAT_OK}; yine cevapsızsa {@link #COMPAT_FAILED} — TLS 1.3 bilgisi klasik cevaptan.</li>
     * </ol>
     * Sağlıklı uçta TEK bağlantı (trafik ikiye katlanmaz); bağlanılamayan / ön konuşması başarısız uçta uyum null
     * (ölçülmedi). En kötü süre üç deneme × {@code 2 × timeoutMs}.
     */
    public static Detail probeWithCompat(Opener opener, String sni, int timeoutMs, StartTlsPreamble.Protocol starttls) {
        Detail big = probeDetailed(opener, sni, timeoutMs, starttls, true);
        if (big.failure() == null || F_ALERT.equals(big.failure())) return big.withCompat(COMPAT_OK);
        if (!F_NO_ANSWER.equals(big.failure())) return big;            // bağlantı / ön konuşma / bozuk cevap: ölçülmedi
        Detail small = probeDetailed(opener, sni, timeoutMs, starttls, false);
        boolean smallAnswered = small.failure() == null || F_ALERT.equals(small.failure());
        if (!smallAnswered) return big.withCompat(COMPAT_UNKNOWN);
        Detail again = probeDetailed(opener, sni, timeoutMs, starttls, true);
        if (again.failure() == null || F_ALERT.equals(again.failure())) return again.withCompat(COMPAT_OK);
        if (!F_NO_ANSWER.equals(again.failure())) return big.withCompat(COMPAT_UNKNOWN);
        return new Detail(Result.UNKNOWN, small.tls13(), null, F_NO_ANSWER, COMPAT_FAILED);
    }

    /** Doğrudan bağlantıyla uyum dâhil sonda. */
    public static Detail probeWithCompat(String connectHost, String sni, int port, int timeoutMs,
                                         StartTlsPreamble.Protocol starttls) {
        String host = connectHost == null || connectHost.isBlank() ? sni : connectHost;
        if (host == null || host.isBlank()) return Detail.failed(F_CONNECT);
        return probeWithCompat(directOpener(host, port), sni, timeoutMs, starttls);
    }

    private static Opener directOpener(String host, int port) {
        return (to, onSocket) -> {
            Socket s = new Socket();
            onSocket.accept(s);
            s.connect(new InetSocketAddress(host, port), to);
            return s;
        };
    }

    static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
            // kapanırken hata — önemsiz
        }
    }

    /** Akış üzerinden ClientHello gönderir, ilk sunucu cevabını sınıflar (test edilebilir çekirdek). */
    static Result exchange(InputStream in, OutputStream out, String sni) throws IOException {
        return exchangeDetailed(in, out, sni).result();
    }

    static Detail exchangeDetailed(InputStream in, OutputStream out, String sni) throws IOException {
        byte[] share = keyShare();
        if (share == null) return Detail.UNKNOWN_DETAIL;
        out.write(clientHello(sni, share));
        out.flush();
        return classifyDetailed(readFirstServerMessage(new DataInputStream(in)));
    }

    /** İlk el sıkışma mesajı (ServerHello / HRR) gövdesi; alert ya da beklenmeyen kayıt → null. */
    static byte[] readFirstServerMessage(DataInputStream in) throws IOException {
        return readReply(in).body();
    }

    /** Sunucunun ilk cevabı: gövde ya da başarısızlık nedeni ({@link #F_NO_ANSWER} / {@link #F_ALERT} / {@link #F_BAD_REPLY}). */
    record Reply(byte[] body, String failure, int alert) {
        /** Alert açıklaması olmadan (−1). */
        Reply(byte[] body, String failure) {
            this(body, failure, -1);
        }
    }

    static Reply readReply(DataInputStream in) throws IOException {
        ByteArrayOutputStream hs = new ByteArrayOutputStream();
        boolean any = false;
        for (int rec = 0; rec < 64; rec++) {             // ≤ 64 kayıt (≤ 64 KB el sıkışma) — sonsuz döngü yok
            int type;
            try {
                type = in.readUnsignedByte();
            } catch (EOFException e) {
                return new Reply(null, F_NO_ANSWER);
            }
            any = true;
            in.readUnsignedShort();                      // legacy record version
            int len = in.readUnsignedShort();
            if (len <= 0 || len > 18_432) return new Reply(null, F_BAD_REPLY);
            byte[] frag = new byte[len];
            in.readFully(frag);
            // Paket K-A: alert açıklaması (ikinci bayt) grup matrisi için saklanır (40 / 70 / 71 = "desteklemiyor")
            if (type == 0x15) return new Reply(null, F_ALERT, frag.length >= 2 ? frag[1] & 0xFF : -1);
            if (type != 0x16) return new Reply(null, F_BAD_REPLY);
            hs.write(frag);
            byte[] buf = hs.toByteArray();
            if (buf.length >= 4) {
                int msgLen = ((buf[1] & 0xFF) << 16) | ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                if (msgLen > MAX_HANDSHAKE_BYTES) return new Reply(null, F_BAD_REPLY);
                if (buf.length >= 4 + msgLen) {
                    if ((buf[0] & 0xFF) != 0x02) return new Reply(null, F_BAD_REPLY);   // ServerHello değil
                    return new Reply(Arrays.copyOfRange(buf, 4, 4 + msgLen), null);
                }
            }
        }
        return new Reply(null, any ? F_BAD_REPLY : F_NO_ANSWER);
    }

    /** SAF: ServerHello / HRR gövdesinden hüküm. */
    static Result classify(byte[] sh) {
        return classifyDetailed(sh).result();
    }

    /** SAF: ServerHello / HRR gövdesinden ayrıntılı hüküm. */
    static Detail classifyDetailed(byte[] sh) {
        if (sh == null) return Detail.UNKNOWN_DETAIL;
        try {
            int p = 2;                                   // legacy_version
            byte[] random = Arrays.copyOfRange(sh, p, p + 32);
            p += 32;
            boolean hrr = Arrays.equals(random, HRR_RANDOM);
            int sidLen = sh[p] & 0xFF;
            p += 1 + sidLen + 2 + 1;                     // session_id, cipher_suite, compression
            if (p > sh.length) return Detail.UNKNOWN_DETAIL;
            if (p + 2 > sh.length) return new Detail(Result.NOT_SUPPORTED, false, null);   // eklentisiz = TLS 1.2
            int extEnd = p + 2 + u16(sh, p);
            p += 2;
            boolean tls13 = false;
            Integer group = null;
            int guard = 0;
            while (p + 4 <= extEnd && p + 4 <= sh.length && guard++ < 128) {
                int type = u16(sh, p);
                int len = u16(sh, p + 2);
                int body = p + 4;
                if (type == 0x002B && len >= 2) tls13 = u16(sh, body) == 0x0304;
                if (type == 0x0033 && len >= 2) group = u16(sh, body);
                p = body + len;
            }
            if (!tls13) return new Detail(Result.NOT_SUPPORTED, false, null);
            if (group == null) return new Detail(Result.UNKNOWN, true, null);
            String name = groupName(group);
            if (group == GROUP_X25519MLKEM768 && !hrr) return new Detail(Result.SUPPORTED, true, name);
            return new Detail(Result.NOT_SUPPORTED, true, name);   // HRR başka grup istedi ya da klasik grup seçildi
        } catch (RuntimeException e) {
            return Detail.UNKNOWN_DETAIL;
        }
    }

    /** IANA grup kodu → okunur ad (bilinmeyen: {@code 0x%04X}). */
    public static String groupName(int group) {
        return switch (group) {
            case GROUP_X25519MLKEM768 -> "X25519MLKEM768";
            case GROUP_X25519 -> "X25519";
            case GROUP_SECP256R1 -> "P-256";
            case GROUP_SECP384R1 -> "P-384";
            case 0x0019 -> "P-521";
            case 0x0200 -> "MLKEM512";
            case 0x0201 -> "MLKEM768";
            case 0x0202 -> "MLKEM1024";
            case 0x11EB -> "SecP256r1MLKEM768";
            case 0x11ED -> "SecP384r1MLKEM1024";
            case 0x6399 -> "X25519Kyber768Draft00";
            default -> String.format(Locale.ROOT, "0x%04X", group & 0xFFFF);
        };
    }

    /** TLS 1.3 ClientHello kaydı (yalnız sondaya yeterli eklentiler) — hibrit anahtar paylı (~1.3 KB). */
    static byte[] clientHello(String sni, byte[] share) {
        return clientHello(sni, u16s(GROUP_X25519MLKEM768, GROUP_X25519, GROUP_SECP256R1, GROUP_SECP384R1),
                GROUP_X25519MLKEM768, share);
    }

    /**
     * Küçük klasik ClientHello (paket F4): yalnız klasik gruplar ve X25519 anahtar payı (~250 B, tek TCP parçası). Hibrit
     * ClientHello'nun düşürülüp düşürülmediğini ayırt etmek için. X25519 açık anahtarı hibrit payın son 32 baytıdır.
     */
    static byte[] classicClientHello(String sni, byte[] hybridShare) {
        byte[] x25519 = Arrays.copyOfRange(hybridShare, hybridShare.length - X25519_PUB_LEN, hybridShare.length);
        return clientHello(sni, u16s(GROUP_X25519, GROUP_SECP256R1, GROUP_SECP384R1), GROUP_X25519, x25519);
    }

    static byte[] clientHello(String sni, byte[] groups, int shareGroup, byte[] share) {
        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        if (sni != null && !sni.isBlank() && !IP_LITERAL.matcher(sni).matches()) {
            byte[] name = sni.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream e = new ByteArrayOutputStream();
            put16(e, name.length + 3);
            e.write(0);
            put16(e, name.length);
            e.writeBytes(name);
            extension(ext, 0x0000, e.toByteArray());
        }
        extension(ext, 0x000A, vec16(groups));
        extension(ext, 0x000B, new byte[] {1, 0});       // ec_point_formats: uncompressed (TLS 1.2 ECDHE)
        extension(ext, 0xFF01, new byte[] {0});          // renegotiation_info (boş)
        extension(ext, 0x000D, vec16(u16s(0x0403, 0x0503, 0x0603, 0x0804, 0x0805, 0x0806, 0x0807, 0x0401, 0x0501, 0x0601)));
        extension(ext, 0x002B, new byte[] {2, 0x03, 0x04});
        extension(ext, 0x002D, new byte[] {1, 1});       // psk_key_exchange_modes: psk_dhe_ke
        ByteArrayOutputStream ks = new ByteArrayOutputStream();
        put16(ks, shareGroup);
        put16(ks, share.length);
        ks.writeBytes(share);
        extension(ext, 0x0033, vec16(ks.toByteArray()));

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03);
        body.write(0x03);
        body.writeBytes(randomBytes(32));
        body.write(32);
        body.writeBytes(randomBytes(32));                // middlebox uyumluluğu için legacy_session_id
        // TLS 1.3 takımları + TLS 1.2 ECDHE takımları: yalnız TLS 1.2 konuşan sunucu da ServerHello döner
        // (alert yerine) → "TLS 1.3 yok" kesin hükmü verilebilir.
        body.writeBytes(vec16(u16s(0x1301, 0x1302, 0x1303,
                0xC02B, 0xC02F, 0xC02C, 0xC030, 0xCCA9, 0xCCA8)));
        body.write(1);
        body.write(0);
        body.writeBytes(vec16(ext.toByteArray()));

        byte[] b = body.toByteArray();
        ByteArrayOutputStream hs = new ByteArrayOutputStream();
        hs.write(0x01);
        hs.write((b.length >>> 16) & 0xFF);
        put16(hs, b.length & 0xFFFF);
        hs.writeBytes(b);

        byte[] h = hs.toByteArray();
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        rec.write(0x16);
        rec.write(0x03);
        rec.write(0x01);
        put16(rec, h.length);
        rec.writeBytes(h);
        return rec.toByteArray();
    }

    /** ML-KEM-768 kapsülleme anahtarı ‖ X25519 açık anahtarı (draft-ietf-tls-ecdhe-mlkem sırası). */
    static byte[] keyShare() {
        byte[] k = keyShare;
        if (k != null) return k;
        synchronized (PqKeyExchangeProbe.class) {
            if (keyShare != null) return keyShare;
            try {
                byte[] mlkem = KeyPairGenerator.getInstance("ML-KEM-768").generateKeyPair().getPublic().getEncoded();
                byte[] x25519 = KeyPairGenerator.getInstance("X25519").generateKeyPair().getPublic().getEncoded();
                if (mlkem.length < MLKEM768_EK_LEN || x25519.length < X25519_PUB_LEN) return null;
                byte[] out = new byte[MLKEM768_EK_LEN + X25519_PUB_LEN];
                // SubjectPublicKeyInfo'nun son baytları ham anahtardır.
                System.arraycopy(mlkem, mlkem.length - MLKEM768_EK_LEN, out, 0, MLKEM768_EK_LEN);
                System.arraycopy(x25519, x25519.length - X25519_PUB_LEN, out, MLKEM768_EK_LEN, X25519_PUB_LEN);
                keyShare = out;
                return out;
            } catch (Exception e) {
                return null;                             // sağlayıcı yok → sonda UNKNOWN
            }
        }
    }

    // ── küçük yardımcılar ──────────────────────────────────────────────

    private static void extension(ByteArrayOutputStream out, int type, byte[] data) {
        put16(out, type);
        put16(out, data.length);
        out.writeBytes(data);
    }

    private static byte[] vec16(byte[] data) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        put16(o, data.length);
        o.writeBytes(data);
        return o.toByteArray();
    }

    static byte[] u16s(int... v) {
        byte[] b = new byte[v.length * 2];
        for (int i = 0; i < v.length; i++) {
            b[2 * i] = (byte) (v[i] >>> 8);
            b[2 * i + 1] = (byte) v[i];
        }
        return b;
    }

    private static void put16(ByteArrayOutputStream o, int v) {
        o.write((v >>> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    static int u16(byte[] b, int p) {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
}
