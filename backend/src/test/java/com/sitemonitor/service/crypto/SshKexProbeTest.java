package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SshKexProbe — SSH anahtar değişimi (kimlik doğrulamasız) — paket K-B")
class SshKexProbeTest {

    static final String OPENSSH = "SSH-2.0-OpenSSH_9.9p1 Debian-3\r\n";

    // ---- paket yardımcıları -------------------------------------------------------------------------

    static byte[] nameList(String csv) {
        byte[] b = csv.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[]{(byte) (b.length >>> 24), (byte) (b.length >>> 16), (byte) (b.length >>> 8), (byte) b.length});
        o.writeBytes(b);
        return o.toByteArray();
    }

    /** KEXINIT yükü: ileti 20 + 16 bayt çerez + 10 ad listesi + ilk paket bayrağı + ayrılmış uint32. */
    static byte[] kexinitPayload(String kex, String hostKeys, String cipher, String mac) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(20);
        o.writeBytes(new byte[16]);
        o.writeBytes(nameList(kex));
        o.writeBytes(nameList(hostKeys));
        o.writeBytes(nameList(cipher));
        o.writeBytes(nameList(cipher));
        o.writeBytes(nameList(mac));
        o.writeBytes(nameList(mac));
        o.writeBytes(nameList("none"));
        o.writeBytes(nameList("none"));
        o.writeBytes(nameList(""));
        o.writeBytes(nameList(""));
        o.write(0);
        o.writeBytes(new byte[4]);
        return o.toByteArray();
    }

    /** İkili paket: uint32 uzunluk, dolgu uzunluğu, yük, dolgu (≥ 4, blok 8). */
    static byte[] packet(byte[] payload) {
        int pad = 8 - ((payload.length + 5) % 8);
        if (pad < 4) pad += 8;
        int len = 1 + payload.length + pad;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[]{(byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len});
        o.write(pad);
        o.writeBytes(payload);
        o.writeBytes(new byte[pad]);
        return o.toByteArray();
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.writeBytes(p);
        return o.toByteArray();
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    static SshKexProbe.Result read(byte[] stream) throws Exception {
        return SshKexProbe.read(new ByteArrayInputStream(stream));
    }

    // ---- akış üzerinde ------------------------------------------------------------------------------

    @Test
    @DisplayName("OpenSSH 9.9: mlkem768x25519 + sntrup761 → PQ_HYBRID, yazılım + sürüm, sözde adlar gizli, zayıflar bilgi")
    void hybridServer() throws Exception {
        byte[] kexinit = packet(kexinitPayload(
                "mlkem768x25519-sha256,sntrup761x25519-sha512@openssh.com,curve25519-sha256,diffie-hellman-group14-sha1,ext-info-s,kex-strict-s-v00@openssh.com",
                "rsa-sha2-512,ssh-ed25519,ssh-rsa", "chacha20-poly1305@openssh.com,aes128-cbc", "hmac-sha2-256,hmac-md5"));
        SshKexProbe.Result r = read(concat(ascii(OPENSSH), kexinit));
        assertThat(r.verdict()).isEqualTo(PqcProtocols.PQ_HYBRID);
        assertThat(r.failure()).isNull();
        assertThat(r.software()).isEqualTo("OpenSSH_9.9p1 Debian-3");
        assertThat(r.protoVersion()).isEqualTo("2.0");
        assertThat(r.kex()).containsExactly("mlkem768x25519-sha256", "sntrup761x25519-sha512@openssh.com",
                "curve25519-sha256", "diffie-hellman-group14-sha1");
        assertThat(r.pqKex()).containsExactly("mlkem768x25519-sha256", "sntrup761x25519-sha512@openssh.com");
        assertThat(r.hostKeys()).containsExactly("rsa-sha2-512", "ssh-ed25519", "ssh-rsa");
        assertThat(r.weak()).containsExactly("diffie-hellman-group14-sha1", "ssh-rsa", "aes128-cbc", "hmac-md5");
    }

    @Test
    @DisplayName("Klasik sunucu → CLASSIC_ONLY; ilk pakette IGNORE / DEBUG atlanır")
    void classicServerWithIgnorePackets() throws Exception {
        byte[] ignore = packet(new byte[]{2, 0, 0, 0, 0});
        byte[] debug = packet(new byte[]{4, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        byte[] kexinit = packet(kexinitPayload("curve25519-sha256,ecdh-sha2-nistp256", "ssh-ed25519", "aes256-gcm@openssh.com", "hmac-sha2-512"));
        SshKexProbe.Result r = read(concat(ascii(OPENSSH), ignore, debug, kexinit));
        assertThat(r.verdict()).isEqualTo(PqcProtocols.CLASSIC_ONLY);
        assertThat(r.pqKex()).isEmpty();
        assertThat(r.weak()).isEmpty();
    }

    @Test
    @DisplayName("Kimlikten önce başka satırlar (RFC 4253 §4.2) atlanır; 1.99 sürümü kabul")
    void preBannerLinesSkipped() throws Exception {
        byte[] kexinit = packet(kexinitPayload("mlkem768x25519-sha256", "ssh-ed25519", "aes128-ctr", "hmac-sha2-256"));
        SshKexProbe.Result r = read(concat(ascii("Yetkisiz erisim yasaktir\r\nIzlenir\n"), ascii("SSH-1.99-Cisco-1.25\r\n"), kexinit));
        assertThat(r.verdict()).isEqualTo(PqcProtocols.PQ_HYBRID);
        assertThat(r.protoVersion()).isEqualTo("1.99");
        assertThat(r.software()).isEqualTo("Cisco-1.25");
    }

    @Test
    @DisplayName("Eski protokol (SSH-1.5) → OLD_PROTOCOL, karar UNKNOWN")
    void oldProtocol() throws Exception {
        SshKexProbe.Result r = read(ascii("SSH-1.5-OldServer\r\n"));
        assertThat(r.verdict()).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(r.failure()).isEqualTo(PqcProtocols.F_OLD_PROTOCOL);
        assertThat(r.software()).isEqualTo("OldServer");
    }

    @Test
    @DisplayName("SSH olmayan sunucu (HTTP yanıtı, sınır üstü satırlar, uzun satır) → NOT_SSH")
    void notSsh() throws Exception {
        assertThat(read(ascii("HTTP/1.1 400 Bad Request\r\n\r\n")).failure()).isEqualTo(PqcProtocols.F_NOT_SSH);
        assertThat(read(ascii("x\n".repeat(SshKexProbe.MAX_BANNER_LINES + 5))).failure()).isEqualTo(PqcProtocols.F_NOT_SSH);
        assertThat(read(ascii("a".repeat(SshKexProbe.MAX_LINE_BYTES + 10) + "\n")).failure()).isEqualTo(PqcProtocols.F_NOT_SSH);
        // Kimlik bölümü bayt sınırı: kısa satırlar ama toplam > 8 KB
        String lines = ("b".repeat(200) + "\n").repeat(50);
        assertThat(read(ascii(lines)).failure()).isEqualTo(PqcProtocols.F_NOT_SSH);
        assertThat(read(new byte[0]).failure()).isEqualTo(PqcProtocols.F_NO_ANSWER);
    }

    @Test
    @DisplayName("Sınır üstü paket uzunluğu ayırmadan ÖNCE reddedilir → TOO_LARGE")
    void oversizedPacketRefusedBeforeAllocation() throws Exception {
        byte[] huge = new byte[]{0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};   // 2 GiB iddiası
        SshKexProbe.Result r = read(concat(ascii(OPENSSH), huge));
        assertThat(r.failure()).isEqualTo(PqcProtocols.F_TOO_LARGE);
        assertThat(r.verdict()).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(r.software()).isEqualTo("OpenSSH_9.9p1 Debian-3");
        int over = SshKexProbe.MAX_PACKET + 1;
        byte[] justOver = new byte[]{(byte) (over >>> 24), (byte) (over >>> 16), (byte) (over >>> 8), (byte) over};
        assertThat(read(concat(ascii(OPENSSH), justOver)).failure()).isEqualTo(PqcProtocols.F_TOO_LARGE);
    }

    @Test
    @DisplayName("Bozuk paketler: kısa, yanlış dolgu, kesik, bozuk ad listesi, boş kex → BAD_PACKET; başka ileti → NO_KEXINIT")
    void garbagePackets() throws Exception {
        assertThat(read(concat(ascii(OPENSSH), new byte[]{0, 0, 0, 3, 4, 20, 0})).failure()).isEqualTo(PqcProtocols.F_BAD_PACKET);
        // dolgu uzunluğu > paket
        assertThat(read(concat(ascii(OPENSSH), new byte[]{0, 0, 0, 8, 100, 20, 0, 0, 0, 0, 0, 0})).failure())
                .isEqualTo(PqcProtocols.F_BAD_PACKET);
        // uzunluk 100 ama 10 bayt gelir
        assertThat(read(concat(ascii(OPENSSH), new byte[]{0, 0, 0, 100, 4, 20, 0, 0, 0, 0, 0, 0, 0, 0})).failure())
                .isEqualTo(PqcProtocols.F_BAD_PACKET);
        // ad listesi uzunluğu paketin dışına taşar
        byte[] payload = kexinitPayload("curve25519-sha256", "ssh-ed25519", "aes128-ctr", "hmac-sha2-256");
        payload[17] = 0x7F;
        assertThat(read(concat(ascii(OPENSSH), packet(payload))).failure()).isEqualTo(PqcProtocols.F_BAD_PACKET);
        // yazdırılamaz bayt içeren ad
        assertThat(read(concat(ascii(OPENSSH), packet(kexinitPayload("curve 25519", "a", "b", "c")))).failure())
                .isEqualTo(PqcProtocols.F_BAD_PACKET);
        // boş kex listesi
        SshKexProbe.Result empty = read(concat(ascii(OPENSSH), packet(kexinitPayload("", "ssh-ed25519", "aes128-ctr", "hmac-sha2-256"))));
        assertThat(empty.verdict()).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(empty.failure()).isEqualTo(PqcProtocols.F_BAD_PACKET);
        // KEXINIT yerine başka ileti (ör. 21 NEWKEYS)
        assertThat(read(concat(ascii(OPENSSH), packet(new byte[]{21, 0, 0, 0})))
                .failure()).isEqualTo(PqcProtocols.F_NO_KEXINIT);
        // kimlikten sonra kapanan sunucu
        assertThat(read(ascii(OPENSSH)).failure()).isEqualTo(PqcProtocols.F_NO_KEXINIT);
        // çok sayıda IGNORE → NO_KEXINIT (sınırlı atlama)
        byte[] ignore = packet(new byte[]{2, 0, 0, 0, 0});
        byte[][] parts = new byte[SshKexProbe.MAX_SKIPPED_PACKETS + 2][];
        parts[0] = ascii(OPENSSH);
        for (int i = 1; i < parts.length; i++) parts[i] = ignore;
        assertThat(read(concat(parts)).failure()).isEqualTo(PqcProtocols.F_NO_KEXINIT);
    }

    @Test
    @DisplayName("Yazılım adı: yazdırılamaz karakter '?', belirteç maskelenir, ≤ 100 karakter")
    void softwareIsCleaned() {
        assertThat(SshKexProbe.cleanSoftware("OpenSSH_9.6\u0001x")).isEqualTo("OpenSSH_9.6?x");
        String longSw = "S".repeat(150);
        assertThat(SshKexProbe.cleanSoftware(longSw)).hasSize(SshKexProbe.MAX_SOFTWARE + 1).endsWith("…");
        assertThat(SshKexProbe.cleanSoftware("   ")).isNull();
        assertThat(SshKexProbe.cleanSoftware("srv token=abcdef0123456789abcdef")).doesNotContain("abcdef0123456789abcdef");
    }

    @Test
    @DisplayName("Ad listesi en çok 64 ad tutar; fazlası okunur ama tutulmaz")
    void nameListCapped() {
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < 100; i++) csv.append(i == 0 ? "" : ",").append("alg").append(i);
        byte[] b = ascii(csv.toString());
        List<String> names = SshKexProbe.names(b, 0, b.length);
        assertThat(names).hasSize(SshKexProbe.MAX_NAMES);
        assertThat(SshKexProbe.names(ascii("a,,b"), 0, 4)).isNull();
    }

    @Test
    @DisplayName("Kuantum adı 64. addan sonra (70. sırada) olsa da bulunur → PQ_HYBRID; tutulan kex listesi yine 64")
    void pqNameBeyondStoredNames() throws Exception {
        StringBuilder csv = new StringBuilder();
        for (int i = 1; i <= 69; i++) csv.append(i == 1 ? "" : ",").append("alg").append(i);
        csv.append(",mlkem768x25519-sha256,curve25519-sha256,mlkem768x25519-sha256");
        byte[] kexinit = packet(kexinitPayload(csv.toString(), "ssh-ed25519", "aes128-ctr", "hmac-sha2-256"));
        SshKexProbe.Result r = read(concat(ascii(OPENSSH), kexinit));
        assertThat(r.verdict()).isEqualTo(PqcProtocols.PQ_HYBRID);
        assertThat(r.pqKex()).containsExactly("mlkem768x25519-sha256");
        assertThat(r.kex()).hasSize(SshKexProbe.MAX_NAMES).doesNotContain("mlkem768x25519-sha256");

        List<String> pq = new java.util.ArrayList<>();
        byte[] b = ascii(csv.toString());
        assertThat(SshKexProbe.names(b, 0, b.length, pq)).hasSize(SshKexProbe.MAX_NAMES);
        assertThat(pq).containsExactly("mlkem768x25519-sha256");
        // ikinci liste (anahtar türleri) kuantum adı aranmaz: oradaki ad karar değiştirmez
        byte[] hostOnly = packet(kexinitPayload("curve25519-sha256", "mlkem768x25519-sha256", "aes128-ctr", "hmac-sha2-256"));
        assertThat(read(concat(ascii(OPENSSH), hostOnly)).verdict()).isEqualTo(PqcProtocols.CLASSIC_ONLY);
    }

    // ---- gerçek soket -------------------------------------------------------------------------------

    private static SshKexProbe.Result probeLocal(ServerSocket ss, int timeoutMs) {
        int port = ss.getLocalPort();
        return SshKexProbe.probe((to, onSocket) -> {
            Socket s = new Socket();
            onSocket.accept(s);
            s.connect(new InetSocketAddress("127.0.0.1", port), to);
            return s;
        }, timeoutMs);
    }

    private static CompletableFuture<String> serve(ServerSocket ss, Consumer<Socket> body) {
        return CompletableFuture.supplyAsync(() -> {
            try (Socket s = ss.accept()) {
                // Bizim kimlik satırımızı oku (ilk satır)
                InputStream in = s.getInputStream();
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                for (int i = 0; i < 200; i++) {
                    int b = in.read();
                    if (b < 0 || b == '\n') break;
                    line.write(b);
                }
                body.accept(s);
                return line.toString(StandardCharsets.US_ASCII).trim();
            } catch (Exception e) {
                return "ERR " + e;
            }
        });
    }

    @Test
    @DisplayName("Gerçek soket: önce bizim kimliğimiz gider, sunucu KEXINIT gönderir → PQ_HYBRID; kimlik doğrulama yok")
    void realSocketHandshakeStopsAtKexinit() throws Exception {
        byte[] reply = concat(ascii(OPENSSH), packet(kexinitPayload("mlkem768x25519-sha256,curve25519-sha256",
                "ssh-ed25519", "aes128-ctr", "hmac-sha2-256")));
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<String> server = serve(ss, s -> {
                try {
                    s.getOutputStream().write(reply);
                    s.getOutputStream().flush();
                    // Bizden başka bayt gelmemeli: istemci KEXINIT göndermeden kapatır
                    s.setSoTimeout(3000);
                    int next = s.getInputStream().read();
                    if (next != -1) throw new IllegalStateException("istemci kimlikten sonra bayt gönderdi: " + next);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            SshKexProbe.Result r = probeLocal(ss, 3000);
            assertThat(r.verdict()).isEqualTo(PqcProtocols.PQ_HYBRID);
            assertThat(server.get(10, TimeUnit.SECONDS)).isEqualTo(SshKexProbe.CLIENT_ID);
        }
    }

    @Test
    @DisplayName("Sessiz sunucu: okuma zaman aşımı → NO_ANSWER, 2 × zaman aşımı içinde biter")
    void silentServerIsCut() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<String> server = serve(ss, s -> {
                try { Thread.sleep(4000); } catch (InterruptedException ignored) { }
            });
            long t0 = System.nanoTime();
            SshKexProbe.Result r = probeLocal(ss, 500);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(r.failure()).isEqualTo(PqcProtocols.F_NO_ANSWER);
            assertThat(ms).isLessThan(2500);
            server.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("Damlatan sunucu: her bayt zaman aşımından önce gelse de bekçi 2 × zaman aşımında soketi kapatır")
    void drippingServerCutByWatchdog() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<String> server = serve(ss, s -> {
                try {
                    for (int i = 0; i < 40; i++) {
                        s.getOutputStream().write('x');
                        s.getOutputStream().flush();
                        Thread.sleep(150);
                    }
                } catch (Exception ignored) { }
            });
            long t0 = System.nanoTime();
            SshKexProbe.Result r = probeLocal(ss, 400);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(r.verdict()).isEqualTo(PqcProtocols.UNKNOWN);
            assertThat(r.failure()).isIn(PqcProtocols.F_NOT_SSH, PqcProtocols.F_NO_ANSWER);
            assertThat(ms).isLessThan(2000);
            server.get(15, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("Bağlanamayan hedef → CONNECT; açıcı null → CONNECT")
    void connectFailure() {
        SshKexProbe.Result r = SshKexProbe.probe((to, onSocket) -> { throw new java.io.IOException("reddedildi"); }, 500);
        assertThat(r.failure()).isEqualTo(PqcProtocols.F_CONNECT);
        assertThat(SshKexProbe.probe(null, 500).failure()).isEqualTo(PqcProtocols.F_CONNECT);
    }

    @Test
    @DisplayName("PQ_KEX ve WEAK listeleri kalıcı (sıra + içerik)")
    void permanentLists() {
        assertThat(SshKexProbe.PQ_KEX).startsWith("mlkem768x25519-sha256", "sntrup761x25519-sha512",
                "sntrup761x25519-sha512@openssh.com");
        assertThat(SshKexProbe.CLIENT_ID).isEqualTo("SSH-2.0-SiteMonitorPQProbe");
    }
}
