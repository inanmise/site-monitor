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
 * <p><b>Yöntem:</b> ClientHello {@code supported_groups = [X25519MLKEM768, x25519, secp256r1]} ilan eder ama
 * {@code key_share}'i YALNIZ X25519MLKEM768 için gönderir (ML-KEM-768 kapsülleme anahtarı 1184 B + X25519 32 B).
 * <ul>
 *   <li>ServerHello key_share grubu 0x11EC → {@link Result#SUPPORTED}.</li>
 *   <li>HelloRetryRequest başka bir grup istiyor, ya da sunucu TLS 1.3 seçmiyor → {@link Result#NOT_SUPPORTED}.</li>
 *   <li>Alert, zaman aşımı, bağlantı/ayrıştırma hatası → {@link Result#UNKNOWN} (hüküm UYDURULMAZ; ör. büyük
 *       ClientHello'yu düşüren bir ara cihaz ile "desteklemiyor" ayırt edilemez).</li>
 * </ul>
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
     * Sondayı çalıştırır. Hata fırlatmaz: her başarısızlık {@link Result#UNKNOWN}.
     *
     * @param connectHost bağlanılacak adres (ana kontrolün ulaştığı IP; boşsa {@code sni})
     * @param sni         SNI adı (IP literal ise SNI gönderilmez)
     */
    public static Result probe(String connectHost, String sni, int port, int timeoutMs) {
        String host = connectHost == null || connectHost.isBlank() ? sni : connectHost;
        if (host == null || host.isBlank()) return Result.UNKNOWN;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            return exchange(s.getInputStream(), s.getOutputStream(), sni);
        } catch (Exception e) {
            return Result.UNKNOWN;
        }
    }

    /** Akış üzerinden ClientHello gönderir, ilk sunucu cevabını sınıflar (test edilebilir çekirdek). */
    static Result exchange(InputStream in, OutputStream out, String sni) throws IOException {
        byte[] share = keyShare();
        if (share == null) return Result.UNKNOWN;
        out.write(clientHello(sni, share));
        out.flush();
        return classify(readFirstServerMessage(new DataInputStream(in)));
    }

    /** İlk el sıkışma mesajı (ServerHello / HRR) gövdesi; alert ya da beklenmeyen kayıt → null. */
    static byte[] readFirstServerMessage(DataInputStream in) throws IOException {
        ByteArrayOutputStream hs = new ByteArrayOutputStream();
        while (true) {
            int type;
            try {
                type = in.readUnsignedByte();
            } catch (EOFException e) {
                return null;
            }
            in.readUnsignedShort();                      // legacy record version
            int len = in.readUnsignedShort();
            if (len <= 0 || len > 18_432) return null;
            byte[] frag = new byte[len];
            in.readFully(frag);
            if (type != 0x16) return null;               // 0x15 alert, diğerleri beklenmez
            hs.write(frag);
            byte[] buf = hs.toByteArray();
            if (buf.length >= 4) {
                int msgLen = ((buf[1] & 0xFF) << 16) | ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                if (msgLen > MAX_HANDSHAKE_BYTES) return null;
                if (buf.length >= 4 + msgLen) {
                    if ((buf[0] & 0xFF) != 0x02) return null;   // ServerHello değil
                    return Arrays.copyOfRange(buf, 4, 4 + msgLen);
                }
            }
        }
    }

    /** SAF: ServerHello / HRR gövdesinden hüküm. */
    static Result classify(byte[] sh) {
        if (sh == null) return Result.UNKNOWN;
        try {
            int p = 2;                                   // legacy_version
            byte[] random = Arrays.copyOfRange(sh, p, p + 32);
            p += 32;
            boolean hrr = Arrays.equals(random, HRR_RANDOM);
            int sidLen = sh[p] & 0xFF;
            p += 1 + sidLen + 2 + 1;                     // session_id, cipher_suite, compression
            if (p + 2 > sh.length) return Result.NOT_SUPPORTED;   // eklentisiz ServerHello = TLS 1.2
            int extEnd = p + 2 + u16(sh, p);
            p += 2;
            boolean tls13 = false;
            Integer group = null;
            while (p + 4 <= extEnd && p + 4 <= sh.length) {
                int type = u16(sh, p);
                int len = u16(sh, p + 2);
                int body = p + 4;
                if (type == 0x002B && len >= 2) tls13 = u16(sh, body) == 0x0304;
                if (type == 0x0033 && len >= 2) group = u16(sh, body);
                p = body + len;
            }
            if (!tls13) return Result.NOT_SUPPORTED;
            if (group == null) return Result.UNKNOWN;
            if (group == GROUP_X25519MLKEM768 && !hrr) return Result.SUPPORTED;
            return Result.NOT_SUPPORTED;                 // HRR başka grup istedi ya da klasik grup seçildi
        } catch (RuntimeException e) {
            return Result.UNKNOWN;
        }
    }

    /** TLS 1.3 ClientHello kaydı (yalnız sondaya yeterli eklentiler). */
    static byte[] clientHello(String sni, byte[] share) {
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
        extension(ext, 0x000A, vec16(u16s(GROUP_X25519MLKEM768, GROUP_X25519, GROUP_SECP256R1)));
        extension(ext, 0x000D, vec16(u16s(0x0403, 0x0503, 0x0603, 0x0804, 0x0805, 0x0806, 0x0807, 0x0401, 0x0501, 0x0601)));
        extension(ext, 0x002B, new byte[] {2, 0x03, 0x04});
        extension(ext, 0x002D, new byte[] {1, 1});       // psk_key_exchange_modes: psk_dhe_ke
        ByteArrayOutputStream ks = new ByteArrayOutputStream();
        put16(ks, GROUP_X25519MLKEM768);
        put16(ks, share.length);
        ks.writeBytes(share);
        extension(ext, 0x0033, vec16(ks.toByteArray()));

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03);
        body.write(0x03);
        body.writeBytes(randomBytes(32));
        body.write(32);
        body.writeBytes(randomBytes(32));                // middlebox uyumluluğu için legacy_session_id
        body.writeBytes(vec16(u16s(0x1301, 0x1302, 0x1303)));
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

    private static byte[] u16s(int... v) {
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

    private static int u16(byte[] b, int p) {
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
