package com.sitemonitor.service.crypto;

import com.sitemonitor.service.crypto.PqGroupMatrix.Exchange;
import com.sitemonitor.service.crypto.PqGroupMatrix.Facts;
import com.sitemonitor.service.crypto.PqGroupMatrix.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Paket K-A (2026-12-24): grup matrisi, eski Kyber taslağı ve HRR tespiti. Sahte TLS sunucusu her ClientHello'nun
 * key_share grubunu okuyup politikaya göre ServerHello / HRR / alert döner.
 */
@DisplayName("PqGroupMatrix — grup matrisi, taslak ve HRR")
class PqGroupMatrixTest {

    private static final int X25519MLKEM768 = 0x11EC;
    private static final int SECP256R1MLKEM768 = 0x11EB;
    private static final int SECP384R1MLKEM1024 = 0x11ED;
    private static final int MLKEM1024 = 0x0202;
    private static final int DRAFT = 0x6399;
    private static final int X25519 = 0x001D;

    // ── ağ üstünden ölçüm ────────────────────────────────────────────

    @Test
    @DisplayName("Bütün son grupları destekleyen ve PQ'yu tercih eden sunucu: hepsi evet, taslak hayır, HRR evet")
    void fullSupportPrefersPq() throws Exception {
        Policy p = new Policy(Set.of(X25519MLKEM768, SECP256R1MLKEM768, SECP384R1MLKEM1024, MLKEM1024, X25519), true,
                false, 40);
        Run run = run(p);
        Result r = run.result;
        assertEquals(PqGroupMatrix.ST_OK, r.status());
        for (String g : PqGroupMatrix.GROUPS) assertEquals(PqGroupMatrix.YES, r.groups().get(g), g);
        assertEquals(PqGroupMatrix.NO, r.draft());
        assertEquals(Boolean.TRUE, r.hrr(), "PQ grubunu isteyen HRR");
        assertFalse(r.draftOnly());
        assertTrue(r.anyFinalYes());
        assertEquals(6, run.conns.get(), "4 grup + taslak + HRR = 6 bağlantı (MAX_PROBES)");
        assertTrue(run.conns.get() <= PqGroupMatrix.MAX_PROBES);
        // Her denemede doğru grup ve doğru pay uzunluğu gönderildi
        assertEquals(List.of(X25519MLKEM768, SECP256R1MLKEM768, SECP384R1MLKEM1024, MLKEM1024, DRAFT, X25519),
                run.shareGroups);
        assertEquals(1216, run.shareLens.get(0));
        assertEquals(65 + 1184, run.shareLens.get(1));
        assertEquals(97 + 1568, run.shareLens.get(2));
        assertEquals(1568, run.shareLens.get(3));
        assertEquals(32 + 1184, run.shareLens.get(4), "taslak: X25519 ‖ Kyber768");
        assertEquals(32, run.shareLens.get(5), "HRR denemesi yalnız X25519 payı gönderir");
        assertEquals(List.of(X25519MLKEM768, X25519), run.lastOffered, "HRR denemesi iki grup önerir");
    }

    @Test
    @DisplayName("Yalnız eski Kyber taslağı: X25519MLKEM768 hayır, taslak evet → yalnız taslak; HRR denenmez")
    void draftOnly() throws Exception {
        Run run = run(new Policy(Set.of(DRAFT, X25519), false, false, 40));
        Result r = run.result;
        assertEquals(PqGroupMatrix.NO, r.groups().get(PqGroupMatrix.G_X25519MLKEM768));
        assertEquals(PqGroupMatrix.YES, r.draft());
        assertTrue(r.draftOnly());
        assertNull(r.hrr(), "X25519MLKEM768 'hayır' iken HRR denemesi yapılmaz");
        assertEquals(5, run.conns.get());
    }

    @Test
    @DisplayName("PQ destekli ama klasik payla yetinen sunucu: HRR hayır (asla 'PQ yok' değil)")
    void pqButNoHrr() throws Exception {
        Run run = run(new Policy(Set.of(X25519MLKEM768, X25519), false, false, 40));
        Result r = run.result;
        assertEquals(PqGroupMatrix.YES, r.groups().get(PqGroupMatrix.G_X25519MLKEM768));
        assertEquals(PqGroupMatrix.NO, r.groups().get(PqGroupMatrix.G_MLKEM1024));
        assertEquals(Boolean.FALSE, r.hrr());
        assertFalse(r.draftOnly());
    }

    @Test
    @DisplayName("Yalnız TLS 1.2 konuşan sunucu: her grup hayır")
    void tls12Only() throws Exception {
        Run run = run(new Policy(Set.of(), false, true, 40));
        Result r = run.result;
        assertEquals(PqGroupMatrix.ST_OK, r.status());
        for (String g : PqGroupMatrix.GROUPS) assertEquals(PqGroupMatrix.NO, r.groups().get(g));
        assertEquals(PqGroupMatrix.NO, r.draft());
        assertNull(r.hrr());
    }

    @Test
    @DisplayName("Başka bir alert (internal_error): hüküm yok → bilinmiyor, durum failed")
    void unknownAlertIsUnknown() throws Exception {
        Run run = run(new Policy(Set.of(), false, false, 80));
        Result r = run.result;
        assertEquals(PqGroupMatrix.ST_FAILED, r.status());
        for (String g : PqGroupMatrix.GROUPS) assertEquals(PqGroupMatrix.UNKNOWN, r.groups().get(g));
        assertEquals(PqGroupMatrix.UNKNOWN, r.draft());
    }

    @Test
    @DisplayName("protocol_version (70) ve insufficient_security (71) alert'leri 'hayır' sayılır")
    void otherRefusalAlertsAreNo() throws Exception {
        for (int alert : new int[] {70, 71}) {
            Result r = run(new Policy(Set.of(), false, false, alert)).result;
            assertEquals(PqGroupMatrix.NO, r.groups().get(PqGroupMatrix.G_X25519MLKEM768), "alert " + alert);
            assertEquals(PqGroupMatrix.ST_OK, r.status());
        }
    }

    @Test
    @DisplayName("TLS 1.3 yok (önceki kontrol): hiç bağlanmaz")
    void noTls13NeverConnects() {
        AtomicInteger opened = new AtomicInteger();
        Result r = PqGroupMatrix.measure((to, onSocket) -> {
            opened.incrementAndGet();
            throw new java.io.IOException("açılmamalı");
        }, "example.test", 1000, 30_000, Boolean.FALSE);
        assertEquals(PqGroupMatrix.ST_NO_TLS13, r.status());
        assertEquals(0, opened.get());
    }

    @Test
    @DisplayName("Dinleyen sunucu yok: hepsi bilinmiyor, durum failed (asla 'hayır' değil)")
    void nothingListening() throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        int closedPort = port;
        Result r = PqGroupMatrix.measure((to, onSocket) -> {
            Socket s = new Socket();
            onSocket.accept(s);
            s.connect(new InetSocketAddress("127.0.0.1", closedPort), to);
            return s;
        }, "example.test", 500, 30_000, null);
        assertEquals(PqGroupMatrix.ST_FAILED, r.status());
        for (String g : PqGroupMatrix.GROUPS) assertEquals(PqGroupMatrix.UNKNOWN, r.groups().get(g));
        assertEquals(PqGroupMatrix.UNKNOWN, r.draft());
        assertNull(r.hrr());
    }

    @Test
    @DisplayName("Bütçe dolunca kalan denemeler yapılmaz: durum partial, bağlantı açılmaz")
    void budgetExhaustedIsPartial() {
        AtomicInteger opened = new AtomicInteger();
        AtomicLong now = new AtomicLong();
        // Her saat okuması 500 ms ilerler: ilk denemede kalan 1000 − 500 = 500 < 600 ms → hiç deneme başlamaz.
        Result r = PqGroupMatrix.measure((to, onSocket) -> {
            opened.incrementAndGet();
            throw new java.io.IOException("açılmamalı");
        }, "example.test", 1000, 1000, null, () -> now.getAndAdd(500));
        assertEquals(PqGroupMatrix.ST_PARTIAL, r.status());
        assertEquals(0, opened.get());
        for (String g : PqGroupMatrix.GROUPS) assertEquals(PqGroupMatrix.UNKNOWN, r.groups().get(g));
    }

    @Test
    @DisplayName("Yavaş sunucu: her deneme 2 × zaman aşımı bekçisiyle kesilir, toplam süre bütçeyle sınırlı")
    void silentServerIsBounded() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            AtomicInteger conns = new AtomicInteger();
            CompletableFuture<Void> srv = serve(ss, conns, (in, out) -> {
                drain(in);
                Thread.sleep(10_000);                     // hiç cevap vermez
            });
            long t0 = System.nanoTime();
            Result r = PqGroupMatrix.measure(opener(ss.getLocalPort()), "example.test", 300, 4_000, null);
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(ms < 6_000, "bütçe (4 sn) + pay içinde bitmeli: " + ms);
            assertTrue(PqGroupMatrix.ST_FAILED.equals(r.status()) || PqGroupMatrix.ST_PARTIAL.equals(r.status()));
            for (String g : PqGroupMatrix.GROUPS) assertEquals(PqGroupMatrix.UNKNOWN, r.groups().get(g));
            ss.close();
            srv.get(15, TimeUnit.SECONDS);
        }
    }

    // ── saf parçalar ────────────────────────────────────────────────

    @Test
    @DisplayName("slice: kalan bütçenin yarısı, en çok zaman aşımı, 600 ms altı 0")
    void sliceRule() {
        assertEquals(0, PqGroupMatrix.slice(5000, 599));
        assertEquals(300, PqGroupMatrix.slice(5000, 600));
        assertEquals(1000, PqGroupMatrix.slice(5000, 2000));
        assertEquals(5000, PqGroupMatrix.slice(5000, 60_000));
        assertEquals(250, PqGroupMatrix.slice(100, 60_000), "alt sınır 250 ms");
    }

    @Test
    @DisplayName("verdictOf doğruluk tablosu")
    void verdictTable() {
        assertEquals(PqGroupMatrix.UNKNOWN, PqGroupMatrix.verdictOf(null, X25519MLKEM768));
        assertEquals(PqGroupMatrix.NO, PqGroupMatrix.verdictOf(new Exchange(null, 40), X25519MLKEM768));
        assertEquals(PqGroupMatrix.NO, PqGroupMatrix.verdictOf(new Exchange(null, 70), X25519MLKEM768));
        assertEquals(PqGroupMatrix.NO, PqGroupMatrix.verdictOf(new Exchange(null, 71), X25519MLKEM768));
        assertEquals(PqGroupMatrix.UNKNOWN, PqGroupMatrix.verdictOf(new Exchange(null, 80), X25519MLKEM768));
        assertEquals(PqGroupMatrix.UNKNOWN, PqGroupMatrix.verdictOf(new Exchange(null, -1), X25519MLKEM768));
        assertEquals(PqGroupMatrix.NO,
                PqGroupMatrix.verdictOf(new Exchange(new Facts(false, -1, false), -1), X25519MLKEM768));
        assertEquals(PqGroupMatrix.YES,
                PqGroupMatrix.verdictOf(new Exchange(new Facts(true, X25519MLKEM768, false), -1), X25519MLKEM768));
        assertEquals(PqGroupMatrix.YES,
                PqGroupMatrix.verdictOf(new Exchange(new Facts(true, MLKEM1024, true), -1), MLKEM1024),
                "grubu isteyen HRR de 'destekliyor' demektir");
        assertEquals(PqGroupMatrix.UNKNOWN,
                PqGroupMatrix.verdictOf(new Exchange(new Facts(true, X25519, false), -1), X25519MLKEM768),
                "önerilmeyen grup = protokol dışı cevap");
    }

    @Test
    @DisplayName("hrrOf doğruluk tablosu: HRR asla 'PQ yok' anlamına gelmez")
    void hrrTable() {
        assertNull(PqGroupMatrix.hrrOf(null));
        assertNull(PqGroupMatrix.hrrOf(new Exchange(null, 40)));
        assertNull(PqGroupMatrix.hrrOf(new Exchange(new Facts(false, -1, false), -1)));
        assertEquals(Boolean.TRUE, PqGroupMatrix.hrrOf(new Exchange(new Facts(true, X25519MLKEM768, true), -1)));
        assertEquals(Boolean.FALSE, PqGroupMatrix.hrrOf(new Exchange(new Facts(true, X25519, false), -1)));
        assertNull(PqGroupMatrix.hrrOf(new Exchange(new Facts(true, X25519, true), -1)));
        assertNull(PqGroupMatrix.hrrOf(new Exchange(new Facts(true, X25519MLKEM768, false), -1)));
    }

    @Test
    @DisplayName("facts: ServerHello / HRR / TLS 1.2 gövdesi okunur, kısa gövde null")
    void factsParse() {
        Facts sh = PqGroupMatrix.facts(body(serverHello(false, 0x0304, X25519MLKEM768)));
        assertNotNull(sh);
        assertTrue(sh.tls13());
        assertEquals(X25519MLKEM768, sh.group());
        assertFalse(sh.hrr());
        Facts hrr = PqGroupMatrix.facts(body(serverHello(true, 0x0304, MLKEM1024)));
        assertNotNull(hrr);
        assertTrue(hrr.hrr());
        assertEquals(MLKEM1024, hrr.group());
        Facts tls12 = PqGroupMatrix.facts(body(serverHello(false, -1, -1)));
        assertNotNull(tls12);
        assertFalse(tls12.tls13());
        assertNull(PqGroupMatrix.facts(new byte[10]));
        assertNull(PqGroupMatrix.facts(null));
    }

    @Test
    @DisplayName("Pay uzunlukları: grup başına doğru kapsülleme anahtarı + EC noktası")
    void shareLengths() {
        assertEquals(1216, PqGroupMatrix.shareFor(X25519MLKEM768).length);
        assertEquals(65 + 1184, PqGroupMatrix.shareFor(SECP256R1MLKEM768).length);
        assertEquals(97 + PqGroupMatrix.MLKEM1024_EK_LEN, PqGroupMatrix.shareFor(SECP384R1MLKEM1024).length);
        assertEquals(PqGroupMatrix.MLKEM1024_EK_LEN, PqGroupMatrix.shareFor(MLKEM1024).length);
        assertEquals(32 + 1184, PqGroupMatrix.shareFor(DRAFT).length);
        assertNull(PqGroupMatrix.shareFor(0x0017), "bilinmeyen grup için pay yok");
    }

    @Test
    @DisplayName("Kısa JSON gidiş-dönüş; bozuk / tanınmayan / fazla uzun JSON null")
    void jsonRoundTrip() {
        Map<String, String> g = new LinkedHashMap<>();
        g.put(PqGroupMatrix.G_X25519MLKEM768, "yes");
        g.put(PqGroupMatrix.G_SECP256R1MLKEM768, "no");
        g.put(PqGroupMatrix.G_MLKEM1024, "garbage");
        Result r = new Result(PqGroupMatrix.ST_PARTIAL, g, "no", true);
        String json = r.json();
        assertTrue(json.length() <= PqGroupMatrix.MAX_JSON_CHARS, json);
        Result back = Result.parse(json);
        assertEquals(r, back);
        assertEquals(PqGroupMatrix.UNKNOWN, back.groups().get(PqGroupMatrix.G_MLKEM1024), "tanınmayan hüküm bilinmiyor");
        assertEquals(PqGroupMatrix.UNKNOWN, back.groups().get(PqGroupMatrix.G_SECP384R1MLKEM1024), "eksik grup bilinmiyor");
        assertEquals(List.copyOf(PqGroupMatrix.GROUPS), List.copyOf(back.groups().keySet()), "sıra sabit");

        Result noHrr = new Result(PqGroupMatrix.ST_OK, Map.of(), "unknown", null);
        assertFalse(noHrr.json().contains("hrr"));
        assertNull(Result.parse(noHrr.json()).hrr());

        assertNull(Result.parse(null));
        assertNull(Result.parse(" "));
        assertNull(Result.parse("{}"));
        assertNull(Result.parse("{\"v\":2,\"st\":\"ok\"}"));
        assertNull(Result.parse("{\"v\":1,\"st\":\"weird\"}"));
        assertNull(Result.parse("not json"));
        assertNull(Result.parse("{\"v\":1,\"st\":\"ok\",\"x\":\"" + "a".repeat(4000) + "\"}"));
        assertEquals(PqGroupMatrix.ST_FAILED, new Result("nonsense", Map.of(), null, null).status());
    }

    @Test
    @DisplayName("draftOnly: taslak evet ∧ X25519MLKEM768 hayır ∧ hiçbir son grup evet değil")
    void draftOnlyRule() {
        assertTrue(result(Map.of(PqGroupMatrix.G_X25519MLKEM768, "no"), "yes").draftOnly());
        assertFalse(result(Map.of(), "yes").draftOnly(), "X25519MLKEM768 bilinmiyor → yalnız taslak denemez");
        assertFalse(result(Map.of(PqGroupMatrix.G_X25519MLKEM768, "no", PqGroupMatrix.G_SECP256R1MLKEM768, "yes"), "yes")
                .draftOnly());
        assertFalse(result(Map.of(PqGroupMatrix.G_X25519MLKEM768, "no"), "no").draftOnly());
        assertFalse(result(Map.of(PqGroupMatrix.G_X25519MLKEM768, "no"), "unknown").draftOnly());
    }

    // ── yardımcılar ──────────────────────────────────────────────────

    private static Result result(Map<String, String> g, String draft) {
        return new Result(PqGroupMatrix.ST_OK, g, draft, null);
    }

    /** Sahte sunucu politikası. */
    record Policy(Set<Integer> supported, boolean preferPq, boolean tls12Only, int refuseAlert) {}

    record Run(Result result, AtomicInteger conns, List<Integer> shareGroups, List<Integer> shareLens,
               List<Integer> lastOffered) {}

    private static final Set<Integer> PQ = Set.of(X25519MLKEM768, SECP256R1MLKEM768, SECP384R1MLKEM1024, MLKEM1024,
            DRAFT);

    private static Run run(Policy p) throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            AtomicInteger conns = new AtomicInteger();
            List<Integer> shareGroups = java.util.Collections.synchronizedList(new ArrayList<>());
            List<Integer> shareLens = java.util.Collections.synchronizedList(new ArrayList<>());
            List<List<Integer>> offered = java.util.Collections.synchronizedList(new ArrayList<>());
            CompletableFuture<Void> srv = serve(ss, conns, (in, out) -> {
                Ch ch = parseClientHello(readRecord(in));
                if (ch == null) return;
                shareGroups.add(ch.shareGroup);
                shareLens.add(ch.shareLen);
                offered.add(ch.offered);
                out.write(answer(p, ch));
                out.flush();
            });
            Result r = PqGroupMatrix.measure(opener(ss.getLocalPort()), "example.test", 2_000, 30_000, null);
            ss.close();
            srv.get(15, TimeUnit.SECONDS);
            List<Integer> last = offered.isEmpty() ? List.of() : offered.get(offered.size() - 1);
            return new Run(r, conns, List.copyOf(shareGroups), List.copyOf(shareLens), last);
        }
    }

    private static byte[] answer(Policy p, Ch ch) {
        if (p.tls12Only()) return record(0x16, serverHello(false, -1, -1));
        if (p.preferPq()) {
            for (int g : ch.offered) {
                if (PQ.contains(g) && p.supported().contains(g) && g != ch.shareGroup) {
                    return record(0x16, serverHello(true, 0x0304, g));
                }
            }
        }
        if (p.supported().contains(ch.shareGroup)) return record(0x16, serverHello(false, 0x0304, ch.shareGroup));
        for (int g : ch.offered) {
            if (p.supported().contains(g)) return record(0x16, serverHello(true, 0x0304, g));
        }
        return record(0x15, new byte[] {2, (byte) p.refuseAlert()});
    }

    record Ch(int shareGroup, int shareLen, List<Integer> offered) {}

    /** ClientHello kaydından key_share grubu, pay uzunluğu ve önerilen gruplar. */
    private static Ch parseClientHello(byte[] rec) {
        if (rec == null || rec.length < 9) return null;
        int p = 5 + 4;                                  // kayıt başlığı + el sıkışma başlığı
        p += 2 + 32;                                    // sürüm + random
        p += 1 + (rec[p] & 0xFF);                       // session_id
        p += 2 + u16(rec, p);                           // şifre takımları
        p += 1 + (rec[p] & 0xFF);                       // sıkıştırma
        int end = p + 2 + u16(rec, p);
        p += 2;
        int shareGroup = -1;
        int shareLen = -1;
        List<Integer> offered = new ArrayList<>();
        while (p + 4 <= end) {
            int type = u16(rec, p);
            int len = u16(rec, p + 2);
            int body = p + 4;
            if (type == 0x000A) {
                int n = u16(rec, body);
                for (int i = 0; i < n; i += 2) offered.add(u16(rec, body + 2 + i));
            }
            if (type == 0x0033) {
                shareGroup = u16(rec, body + 2);
                shareLen = u16(rec, body + 4);
            }
            p = body + len;
        }
        return new Ch(shareGroup, shareLen, offered);
    }

    private static int u16(byte[] b, int i) {
        return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF);
    }

    private static byte[] readRecord(InputStream in) throws java.io.IOException {
        byte[] h = in.readNBytes(5);
        if (h.length != 5) return null;
        int len = ((h[3] & 0xFF) << 8) | (h[4] & 0xFF);
        byte[] b = in.readNBytes(len);
        byte[] out = new byte[5 + b.length];
        System.arraycopy(h, 0, out, 0, 5);
        System.arraycopy(b, 0, out, 5, b.length);
        return out;
    }

    private static void drain(InputStream in) throws java.io.IOException {
        readRecord(in);
    }

    private static PqKeyExchangeProbe.Opener opener(int port) {
        return (to, onSocket) -> {
            Socket s = new Socket();
            onSocket.accept(s);
            s.connect(new InetSocketAddress("127.0.0.1", port), to);
            return s;
        };
    }

    interface Handler {
        void handle(InputStream in, OutputStream out) throws Exception;
    }

    private static CompletableFuture<Void> serve(ServerSocket ss, AtomicInteger conns, Handler h) {
        return CompletableFuture.runAsync(() -> {
            while (!ss.isClosed()) {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(5_000);
                    conns.incrementAndGet();
                    h.handle(s.getInputStream(), s.getOutputStream());
                } catch (Exception ignored) {
                    // bir sonraki bağlantı ya da kapanış
                }
            }
        });
    }

    private static byte[] body(byte[] hs) {
        return java.util.Arrays.copyOfRange(hs, 4, hs.length);
    }

    /** ServerHello el sıkışma mesajı; version &lt; 0 → eklentisiz (TLS 1.2), group &lt; 0 → key_share yok. */
    static byte[] serverHello(boolean hrr, int version, int group) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(3);
        b.write(3);
        b.writeBytes(hrr ? PqKeyExchangeProbe.HRR_RANDOM : new byte[32]);
        b.write(0);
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

    static byte[] record(int type, byte[] data) {
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        r.write(type);
        r.write(3);
        r.write(3);
        r.write(data.length >> 8);
        r.write(data.length);
        r.writeBytes(data);
        return r.toByteArray();
    }
}
