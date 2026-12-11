package com.sitemonitor.service.crypto;

import com.sitemonitor.service.crypto.PqKeyExchangeProbe.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PqKeyExchangeProbe — X25519MLKEM768 sondası")
class PqKeyExchangeProbeTest {

    @Test
    @DisplayName("ClientHello: TLS 1.3, X25519MLKEM768 key_share 1216 bayt, SNI")
    void clientHelloShape() {
        byte[] share = PqKeyExchangeProbe.keyShare();
        assertNotNull(share, "JDK 25 ML-KEM-768 + X25519 üretebilmeli");
        assertEquals(1216, share.length);
        byte[] ch = PqKeyExchangeProbe.clientHello("example.test", share);
        assertEquals(0x16, ch[0] & 0xFF);
        assertEquals(0x01, ch[5] & 0xFF);                       // ClientHello
        assertEquals(ch.length - 5, ((ch[3] & 0xFF) << 8) | (ch[4] & 0xFF));
        String hex = hex(ch);
        assertTrue(hex.contains("002b0003020304"), "supported_versions = TLS 1.3");
        assertTrue(hex.contains("11ec04c0"), "key_share: grup 0x11EC, uzunluk 1216");
        assertTrue(hex.contains(hex("example.test".getBytes())), "SNI");
    }

    @Test
    @DisplayName("IP literal hedefte SNI gönderilmez")
    void noSniForIpLiteral() {
        byte[] share = PqKeyExchangeProbe.keyShare();
        byte[] ch = PqKeyExchangeProbe.clientHello("192.0.2.10", share);
        assertTrue(!hex(ch).contains(hex("192.0.2.10".getBytes())));
    }

    @Test
    @DisplayName("ServerHello X25519MLKEM768 seçti → SUPPORTED")
    void supported() throws Exception {
        assertEquals(Result.SUPPORTED, run(record(0x16, serverHello(false, 0x0304, 0x11EC))));
    }

    @Test
    @DisplayName("HelloRetryRequest x25519 istedi → NOT_SUPPORTED")
    void helloRetryRequest() throws Exception {
        assertEquals(Result.NOT_SUPPORTED, run(record(0x16, serverHello(true, 0x0304, 0x001D))));
    }

    @Test
    @DisplayName("TLS 1.2 ServerHello (supported_versions yok) → NOT_SUPPORTED")
    void tls12() throws Exception {
        assertEquals(Result.NOT_SUPPORTED, run(record(0x16, serverHello(false, -1, -1))));
    }

    @Test
    @DisplayName("Alert, boş akış, bozuk mesaj → UNKNOWN (hüküm uydurulmaz)")
    void unknownCases() throws Exception {
        assertEquals(Result.UNKNOWN, run(record(0x15, new byte[] {2, 40})));
        assertEquals(Result.UNKNOWN, run(new byte[0]));
        assertEquals(Result.UNKNOWN, run(record(0x16, new byte[] {0x02, 0, 0, 3, 3, 3, 0})));
    }

    @Test
    @DisplayName("ServerHello iki kayda bölünmüşse birleştirilir")
    void fragmentedServerHello() throws Exception {
        byte[] sh = serverHello(false, 0x0304, 0x11EC);
        int half = sh.length / 2;
        byte[] a = record(0x16, java.util.Arrays.copyOfRange(sh, 0, half));
        byte[] b = record(0x16, java.util.Arrays.copyOfRange(sh, half, sh.length));
        ByteArrayOutputStream both = new ByteArrayOutputStream();
        both.writeBytes(a);
        both.writeBytes(b);
        assertEquals(Result.SUPPORTED, run(both.toByteArray()));
    }

    @Test
    @DisplayName("Gerçek soket: yerel sahte sunucu → SUPPORTED; kapalı port → UNKNOWN")
    void overSocket() throws Exception {
        byte[] reply = record(0x16, serverHello(false, 0x0304, 0x11EC));
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    drainClientHello(in);                        // okunmamış veriyle kapatmak RST'ye yol açar
                    OutputStream out = s.getOutputStream();
                    out.write(reply);
                    out.flush();
                } catch (Exception ignored) {
                }
            });
            assertEquals(Result.SUPPORTED, PqKeyExchangeProbe.probe("127.0.0.1", "example.test", ss.getLocalPort(), 3000));
            server.get(5, TimeUnit.SECONDS);
        }
        int closed;
        try (ServerSocket ss = new ServerSocket(0)) {
            closed = ss.getLocalPort();
        }
        assertEquals(Result.UNKNOWN, PqKeyExchangeProbe.probe("127.0.0.1", "example.test", closed, 1000));
    }

    @Test
    @DisplayName("Ayrıntı: SUPPORTED → tls13 + X25519MLKEM768; HRR P-384 → NOT_SUPPORTED + P-384; TLS 1.2 → tls13 false")
    void detail() {
        PqKeyExchangeProbe.Detail ok = PqKeyExchangeProbe.classifyDetailed(body(serverHello(false, 0x0304, 0x11EC)));
        assertEquals(Result.SUPPORTED, ok.result());
        assertEquals(Boolean.TRUE, ok.tls13());
        assertEquals("X25519MLKEM768", ok.group());
        PqKeyExchangeProbe.Detail hrr = PqKeyExchangeProbe.classifyDetailed(body(serverHello(true, 0x0304, 0x0018)));
        assertEquals(Result.NOT_SUPPORTED, hrr.result());
        assertEquals("P-384", hrr.group());
        PqKeyExchangeProbe.Detail t12 = PqKeyExchangeProbe.classifyDetailed(body(serverHello(false, -1, -1)));
        assertEquals(Boolean.FALSE, t12.tls13());
        assertEquals(null, t12.group());
        PqKeyExchangeProbe.Detail none = PqKeyExchangeProbe.classifyDetailed(null);
        assertEquals(Result.UNKNOWN, none.result());
        assertEquals(null, none.tls13());
        assertEquals("0x1234", PqKeyExchangeProbe.groupName(0x1234));
    }

    @Test
    @DisplayName("ClientHello TLS 1.2 ECDHE takımları, secp384r1 ve ec_point_formats taşır")
    void clientHelloOffersTls12() {
        String hex = hex(PqKeyExchangeProbe.clientHello("example.test", PqKeyExchangeProbe.keyShare()));
        assertTrue(hex.contains("c02b"), "ECDHE-ECDSA-AES128-GCM");
        assertTrue(hex.contains("c02f"), "ECDHE-RSA-AES128-GCM");
        assertTrue(hex.contains("11ec001d00170018"), "supported_groups sırası");
        assertTrue(hex.contains("000b00020100"), "ec_point_formats");
    }

    @Test
    @DisplayName("Açıcı ile (vekil tüneli yerine): sahte sunucu → ayrıntılı SUPPORTED")
    void viaOpener() throws Exception {
        byte[] reply = record(0x16, serverHello(false, 0x0304, 0x11EC));
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Socket s = ss.accept()) {
                    drainClientHello(s.getInputStream());
                    s.getOutputStream().write(reply);
                    s.getOutputStream().flush();
                } catch (Exception ignored) {
                }
            });
            int port = ss.getLocalPort();
            PqKeyExchangeProbe.Detail d = PqKeyExchangeProbe.probeDetailed((to, onSocket) -> {
                Socket s = new Socket();
                onSocket.accept(s);
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), to);
                return s;
            }, "example.test", 3000);
            assertEquals(Result.SUPPORTED, d.result());
            assertEquals(Boolean.TRUE, d.tls13());
            server.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("Damlatan sunucu toplam süre bekçisiyle kesilir (≤ 2 × timeout) → UNKNOWN")
    void dripServerIsCut() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Socket s = ss.accept()) {
                    s.getInputStream().readNBytes(5);
                    OutputStream out = s.getOutputStream();
                    // geçerli kayıt başlığı, sonra her 150 ms'de 1 bayt (her okuma soTimeout'u yeniler)
                    out.write(new byte[] {0x16, 3, 3, 0x40, 0x00});
                    out.flush();
                    for (int i = 0; i < 200; i++) {
                        Thread.sleep(150);
                        out.write(0);
                        out.flush();
                    }
                } catch (Exception ignored) {
                }
            });
            long t0 = System.nanoTime();
            assertEquals(Result.UNKNOWN, PqKeyExchangeProbe.probe("127.0.0.1", "example.test", ss.getLocalPort(), 500));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms < 3_000, "bekçi keser: " + ms + " ms");
            server.cancel(true);
        }
    }

    // ── yardımcılar ──────────────────────────────────────────────────

    /** El sıkışma başlığı (tür + 3 bayt uzunluk) olmadan gövde. */
    private static byte[] body(byte[] hs) {
        return java.util.Arrays.copyOfRange(hs, 4, hs.length);
    }

    private static void drainClientHello(InputStream in) throws java.io.IOException {
        byte[] h = in.readNBytes(5);
        if (h.length == 5) in.readNBytes(((h[3] & 0xFF) << 8) | (h[4] & 0xFF));
    }

    private static Result run(byte[] serverBytes) throws Exception {
        return PqKeyExchangeProbe.exchange(new ByteArrayInputStream(serverBytes), new ByteArrayOutputStream(), "example.test");
    }

    /** ServerHello el sıkışma mesajı; version &lt; 0 → eklentisiz (TLS 1.2), group &lt; 0 → key_share yok. */
    private static byte[] serverHello(boolean hrr, int version, int group) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(3);
        b.write(3);
        b.writeBytes(hrr ? PqKeyExchangeProbe.HRR_RANDOM : new byte[32]);
        b.write(0);                                              // session_id boş
        b.write(0x13);
        b.write(0x01);
        b.write(0);
        if (version >= 0) {
            ByteArrayOutputStream ext = new ByteArrayOutputStream();
            ext.writeBytes(new byte[] {0x00, 0x2B, 0, 2, (byte) (version >> 8), (byte) version});
            if (group >= 0) {
                byte[] g = {(byte) (group >> 8), (byte) group};
                if (hrr) {
                    ext.writeBytes(new byte[] {0x00, 0x33, 0, 2});
                    ext.writeBytes(g);
                } else {
                    ext.writeBytes(new byte[] {0x00, 0x33, 0, 8});
                    ext.writeBytes(g);
                    ext.writeBytes(new byte[] {0, 4, 1, 2, 3, 4});
                }
            }
            byte[] e = ext.toByteArray();
            b.write(e.length >> 8);
            b.write(e.length);
            b.writeBytes(e);
        }
        byte[] body = b.toByteArray();
        ByteArrayOutputStream hs = new ByteArrayOutputStream();
        hs.write(0x02);
        hs.write(0);
        hs.write(body.length >> 8);
        hs.write(body.length);
        hs.writeBytes(body);
        return hs.toByteArray();
    }

    private static byte[] record(int type, byte[] data) {
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        r.write(type);
        r.write(3);
        r.write(3);
        r.write(data.length >> 8);
        r.write(data.length);
        r.writeBytes(data);
        return r.toByteArray();
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
