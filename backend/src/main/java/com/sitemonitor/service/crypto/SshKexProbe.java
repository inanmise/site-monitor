package com.sitemonitor.service.crypto;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SSH sunucusunun kuantum hibrit anahtar değişimi sunup sunmadığını okur (2026-12-24, kuantum geçişi paket K-B).
 *
 * <p><b>Kimlik doğrulama ASLA yapılmaz.</b> Akış: TCP aç → kendi kimlik satırımızı gönder ({@value #CLIENT_ID}) → sunucunun
 * kimlik satırını oku (RFC 4253 §4.2: önünde başka satırlar olabilir) → sunucunun ilk ikili paketini (SSH_MSG_KEXINIT,
 * şifresiz) oku → {@code kex_algorithms} ad listesini ayrıştır → kapat. Hedef sunucu günlüğüne "kimlik doğrulamadan
 * kapandı" türünde bir satır düşer; arayüz bunu denetimin başlatıldığı yerde söyler.
 *
 * <p>Sınırlar (sonsuz bekleme / sınırsız bellek yok): kimlik bölümü ≤ {@value #MAX_BANNER_BYTES} bayt ve
 * ≤ {@value #MAX_BANNER_LINES} satır, satır ≤ {@value #MAX_LINE_BYTES} bayt; paket uzunluğu ayırmadan ÖNCE
 * ≤ {@value #MAX_PACKET} bayt denetlenir; KEXINIT öncesi en çok {@value #MAX_SKIPPED_PACKETS} IGNORE / DEBUG paketi;
 * soket okuma zaman aşımı + {@link PqKeyExchangeProbe#DEADLINE} üzerinde soketi kapatan bekçi ({@code 2 × timeout}).
 * Düzenli ifade yok; her döngü sayaçla sınırlı.
 */
public final class SshKexProbe {

    /** Gönderdiğimiz kimlik satırı (RFC 4253 biçimi; hedef günlükte bu adla görünür). */
    public static final String CLIENT_ID = "SSH-2.0-SiteMonitorPQProbe";

    /**
     * Hibrit kuantum anahtar değişimi adları (kalıcı; ön yüz ikizi aynı liste). Brief'teki üç ad + IETF taslağının
     * (draft-ietf-sshm-mlkem-hybrid-kex) NIST eğrili iki ML-KEM birleşimi.
     */
    public static final List<String> PQ_KEX = List.of("mlkem768x25519-sha256", "sntrup761x25519-sha512",
            "sntrup761x25519-sha512@openssh.com", "mlkem768nistp256-sha256", "mlkem1024nistp384-sha384");

    /** Bilgi amaçlı zayıf algoritmalar (karar değiştirmez; kalıcı). */
    public static final List<String> WEAK = List.of("diffie-hellman-group1-sha1", "diffie-hellman-group14-sha1",
            "diffie-hellman-group-exchange-sha1", "ssh-rsa", "ssh-dss", "3des-cbc", "arcfour", "arcfour128", "arcfour256",
            "blowfish-cbc", "cast128-cbc", "aes128-cbc", "aes192-cbc", "aes256-cbc", "rijndael-cbc@lysator.liu.se",
            "hmac-md5", "hmac-md5-96", "hmac-sha1-96", "hmac-md5-etm@openssh.com", "hmac-md5-96-etm@openssh.com",
            "hmac-sha1-96-etm@openssh.com");

    static final int MAX_BANNER_BYTES = 8 * 1024;
    static final int MAX_BANNER_LINES = 64;
    static final int MAX_LINE_BYTES = 1024;
    static final int MAX_PACKET = 256 * 1024;
    static final int MAX_SKIPPED_PACKETS = 4;
    /** Bir ad listesinde tutulan en çok ad (fazlası okunur, tutulmaz; kuantum adları yine de TÜM listede aranır). */
    static final int MAX_NAMES = 64;
    static final int MAX_NAME = 128;
    private static final int PQ_MIN_LEN = PQ_KEX.stream().mapToInt(String::length).min().orElse(1);
    private static final int PQ_MAX_LEN = PQ_KEX.stream().mapToInt(String::length).max().orElse(MAX_NAME);
    static final int MAX_SOFTWARE = 100;

    private static final int MSG_IGNORE = 2;
    private static final int MSG_DEBUG = 4;
    private static final int MSG_KEXINIT = 20;

    /** Anahtar değişimi yerine sözde adlar (RFC 8308 ext-info, OpenSSH strict-kex) — gösterilmez. */
    private static final Set<String> PSEUDO = Set.of("ext-info-s", "ext-info-c", "kex-strict-s-v00@openssh.com",
            "kex-strict-c-v00@openssh.com");

    /**
     * @param verdict      {@link PqcProtocols#PQ_HYBRID} / {@link PqcProtocols#CLASSIC_ONLY} / {@link PqcProtocols#UNKNOWN}
     * @param failure      ölçülemediyse neden kodu (yoksa null)
     * @param software     sunucu yazılımı (maskeli, ≤ {@value #MAX_SOFTWARE})
     * @param protoVersion kimlik satırındaki protokol sürümü
     */
    public record Result(String verdict, String failure, String software, String protoVersion, List<String> kex,
                         List<String> pqKex, List<String> hostKeys, List<String> weak) {
        static Result failed(String failure, String software, String protoVersion) {
            return new Result(PqcProtocols.UNKNOWN, failure, software, protoVersion, List.of(), List.of(), List.of(), List.of());
        }
    }

    private SshKexProbe() {}

    /** Ölçüm. {@code opener} soketi açar (SSRF doğrulanmış adres); bekçi {@code 2 × timeoutMs}'de soketi kapatır. */
    public static Result probe(PqKeyExchangeProbe.Opener opener, int timeoutMs) {
        if (opener == null) return Result.failed(PqcProtocols.F_CONNECT, null, null);
        int to = Math.max(250, timeoutMs);
        AtomicReference<Socket> held = new AtomicReference<>();
        ScheduledFuture<?> guard = PqKeyExchangeProbe.DEADLINE.schedule(() -> closeQuietly(held.get()), 2L * to,
                TimeUnit.MILLISECONDS);
        Socket s = null;
        boolean connected = false;
        try {
            s = opener.open(to, held::set);
            held.set(s);
            s.setSoTimeout(to);
            connected = true;
            OutputStream out = s.getOutputStream();
            out.write((CLIENT_ID + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return read(new BufferedInputStream(s.getInputStream(), 4096));
        } catch (IOException e) {
            return Result.failed(connected ? PqcProtocols.F_NO_ANSWER : PqcProtocols.F_CONNECT, null, null);
        } catch (RuntimeException e) {
            return Result.failed(connected ? PqcProtocols.F_BAD_PACKET : PqcProtocols.F_CONNECT, null, null);
        } finally {
            guard.cancel(false);
            closeQuietly(held.get());
            closeQuietly(s);
        }
    }

    /** SAF (akış üzerinde): kimlik + ilk paket. Soket kapanması / zaman aşımı çağırana {@link IOException} olarak döner. */
    static Result read(InputStream raw) throws IOException {
        Ident id = readIdent(raw);
        if (id.failure != null) return Result.failed(id.failure, id.software, id.protoVersion);
        DataInputStream in = new DataInputStream(raw);
        long consumed = 0;
        for (int n = 0; n <= MAX_SKIPPED_PACKETS; n++) {
            int len;
            try {
                len = in.readInt();
            } catch (IOException eofOrTimeout) {
                return Result.failed(PqcProtocols.F_NO_KEXINIT, id.software, id.protoVersion);
            }
            if (len < 0 || len > MAX_PACKET) return Result.failed(PqcProtocols.F_TOO_LARGE, id.software, id.protoVersion);
            if (len < 6) return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
            consumed += len;
            if (consumed > MAX_PACKET) return Result.failed(PqcProtocols.F_TOO_LARGE, id.software, id.protoVersion);
            byte[] packet = new byte[len];
            try {
                in.readFully(packet);
            } catch (IOException cut) {
                return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
            }
            int pad = packet[0] & 0xFF;
            if (pad < 4 || pad > len - 2) return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
            int payloadLen = len - 1 - pad;
            int msg = packet[1] & 0xFF;
            if (msg == MSG_IGNORE || msg == MSG_DEBUG) continue;
            if (msg != MSG_KEXINIT) return Result.failed(PqcProtocols.F_NO_KEXINIT, id.software, id.protoVersion);
            return parseKexinit(packet, 1, payloadLen, id);
        }
        return Result.failed(PqcProtocols.F_NO_KEXINIT, id.software, id.protoVersion);
    }

    record Ident(String failure, String software, String protoVersion) {}

    /** Kimlik satırı: "SSH-" ile başlayan ilk satır; öncesindeki satırlar (en çok sınırlar kadar) atlanır. */
    static Ident readIdent(InputStream in) throws IOException {
        int total = 0;
        boolean sawAny = false;
        for (int line = 0; line < MAX_BANNER_LINES; line++) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            boolean ended = false;
            while (true) {
                int b;
                try {
                    b = in.read();
                } catch (IOException timeout) {
                    return new Ident(sawAny ? PqcProtocols.F_NOT_SSH : PqcProtocols.F_NO_ANSWER, null, null);
                }
                if (b < 0) break;
                sawAny = true;
                if (++total > MAX_BANNER_BYTES) return new Ident(PqcProtocols.F_NOT_SSH, null, null);
                if (b == '\n') { ended = true; break; }
                if (buf.size() >= MAX_LINE_BYTES) return new Ident(PqcProtocols.F_NOT_SSH, null, null);
                buf.write(b);
            }
            byte[] bytes = buf.toByteArray();
            int n = bytes.length;
            if (n > 0 && bytes[n - 1] == '\r') n--;
            String text = new String(bytes, 0, n, StandardCharsets.ISO_8859_1);
            if (text.startsWith("SSH-")) {
                int dash = text.indexOf('-', 4);
                if (dash < 0) return new Ident(PqcProtocols.F_NOT_SSH, null, null);
                String proto = printable(text.substring(4, dash), 16);
                String software = cleanSoftware(text.substring(dash + 1));
                if (!"2.0".equals(proto) && !"1.99".equals(proto)) {
                    return new Ident(PqcProtocols.F_OLD_PROTOCOL, software, proto);
                }
                return new Ident(null, software, proto);
            }
            if (!ended) return new Ident(sawAny ? PqcProtocols.F_NOT_SSH : PqcProtocols.F_NO_ANSWER, null, null);
        }
        return new Ident(PqcProtocols.F_NOT_SSH, null, null);
    }

    /** KEXINIT: ileti kodu + 16 bayt çerez + 10 ad listesi (ilk altısı okunur). */
    static Result parseKexinit(byte[] buf, int off, int len, Ident id) {
        int end = off + len;
        int p = off + 1 + 16;
        if (p > end) return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
        List<List<String>> lists = new ArrayList<>();
        // kuantum adı listenin HERHANGİ bir yerinde olabilir: ilk listede (kex) tutulan 64 adın ötesi de taranır
        List<String> pq = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            if (p + 4 > end) return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
            long n = ((buf[p] & 0xFFL) << 24) | ((buf[p + 1] & 0xFFL) << 16) | ((buf[p + 2] & 0xFFL) << 8) | (buf[p + 3] & 0xFFL);
            p += 4;
            if (n > end - p) return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
            List<String> names = names(buf, p, (int) n, i == 0 ? pq : null);
            if (names == null) return Result.failed(PqcProtocols.F_BAD_PACKET, id.software, id.protoVersion);
            lists.add(names);
            p += (int) n;
        }
        List<String> kex = new ArrayList<>();
        for (String k : lists.get(0)) if (!PSEUDO.contains(k)) kex.add(k);
        Set<String> weak = new LinkedHashSet<>();
        for (List<String> l : lists) for (String a : l) if (WEAK.contains(a)) weak.add(a);
        String verdict = !pq.isEmpty() ? PqcProtocols.PQ_HYBRID : kex.isEmpty() ? PqcProtocols.UNKNOWN : PqcProtocols.CLASSIC_ONLY;
        String failure = kex.isEmpty() ? PqcProtocols.F_BAD_PACKET : null;
        return new Result(verdict, failure, id.software, id.protoVersion, List.copyOf(kex), List.copyOf(pq),
                List.copyOf(lists.get(1)), List.copyOf(weak));
    }

    /** Ad listesi: virgüllü US-ASCII adlar (0x21–0x7E); boş liste geçerli. Bozuk → null. */
    static List<String> names(byte[] buf, int off, int len) {
        return names(buf, off, len, null);
    }

    /**
     * Ad listesi; ilk {@value #MAX_NAMES} ad tutulur. {@code pqOut} verilirse listedeki HER ad (tutulmayanlar dahil)
     * {@link #PQ_KEX} ile karşılaştırılır, bulunanlar bir kez ve sırayla eklenir.
     */
    static List<String> names(byte[] buf, int off, int len, List<String> pqOut) {
        List<String> out = new ArrayList<>();
        if (len == 0) return out;
        int start = off;
        int end = off + len;
        for (int i = off; i <= end; i++) {
            if (i == end || buf[i] == ',') {
                int n = i - start;
                if (n < 1 || n > MAX_NAME) return null;
                for (int k = start; k < i; k++) {
                    int c = buf[k] & 0xFF;
                    if (c < 0x21 || c > 0x7E) return null;
                }
                String name = null;
                if (out.size() < MAX_NAMES) {
                    name = new String(buf, start, n, StandardCharsets.US_ASCII);
                    out.add(name);
                }
                if (pqOut != null && n >= PQ_MIN_LEN && n <= PQ_MAX_LEN) {
                    if (name == null) name = new String(buf, start, n, StandardCharsets.US_ASCII);
                    if (PQ_KEX.contains(name) && !pqOut.contains(name)) pqOut.add(name);
                }
                start = i + 1;
            }
        }
        return out;
    }

    /** SAF: yazılım adı — yazdırılabilir ASCII, belirteç maskesi, ≤ {@value #MAX_SOFTWARE} karakter. */
    static String cleanSoftware(String raw) {
        String s = printable(raw, 400).trim();
        if (s.isEmpty()) return null;
        s = com.sitemonitor.service.SecretMask.maskTokens(s);
        if (s == null || s.isBlank()) return null;
        return s.length() <= MAX_SOFTWARE ? s : s.substring(0, MAX_SOFTWARE) + "…";
    }

    private static String printable(String raw, int max) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < max; i++) {
            char c = raw.charAt(i);
            sb.append(c >= 0x20 && c <= 0x7E ? c : '?');
        }
        return sb.toString();
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try { s.close(); } catch (IOException ignored) { /* kapanış */ }
    }
}
