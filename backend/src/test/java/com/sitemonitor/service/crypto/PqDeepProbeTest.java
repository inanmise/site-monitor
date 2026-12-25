package com.sitemonitor.service.crypto;

import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IP başına düğüm sondası (2026-12-24, kuantum geçişi paket K-A madde 3): her çözülen adres bir düğüm satırı alır,
 * ölçülemeyen düğüm UNKNOWN kalır (asla hazır değil), vekilden geçen kayıt IP başına sondalanmaz.
 */
class PqDeepProbeTest {

    private final ProxySettings proxy = mock(ProxySettings.class);
    private final SsrfGuard ssrf = mock(SsrfGuard.class);
    private final PqDeepProbe probe = new PqDeepProbe(proxy, ssrf);
    private final List<ServerSocket> servers = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (ServerSocket s : servers) s.close();
        probe.shutdown();
    }

    private static InetAddress loopback() throws Exception {
        return InetAddress.getByName("127.0.0.1");
    }

    /** Bağlantı sırasına göre cevap: ilk bağlantı PQ'lu TLS 1.3, sonrakiler TLS 1.2 (eklentisiz). */
    private int alternatingServer(AtomicInteger conns) throws Exception {
        ServerSocket ss = new ServerSocket(0, 50, loopback());
        servers.add(ss);
        CompletableFuture.runAsync(() -> {
            while (!ss.isClosed()) {
                try (Socket s = ss.accept()) {
                    s.setSoTimeout(5_000);
                    int n = conns.incrementAndGet();
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    byte[] h = in.readNBytes(5);
                    if (h.length == 5) in.readNBytes(((h[3] & 0xFF) << 8) | (h[4] & 0xFF));
                    byte[] sh = n == 1
                            ? PqGroupMatrixTest.serverHello(false, 0x0304, PqKeyExchangeProbe.GROUP_X25519MLKEM768)
                            : PqGroupMatrixTest.serverHello(false, -1, -1);
                    out.write(PqGroupMatrixTest.record(0x16, sh));
                    out.flush();
                } catch (Exception ignored) {
                    // bir sonraki bağlantı ya da kapanış
                }
            }
        });
        return ss.getLocalPort();
    }

    @Test
    @DisplayName("iki düğüm: biri PQ'lu, biri TLS 1.2 → durum ok, 1 hazır + 1 riskli; en kötü düğüm RISK")
    void twoNodesWorstWins() throws Exception {
        AtomicInteger conns = new AtomicInteger();
        int port = alternatingServer(conns);
        InetAddress a = loopback();
        PqDeepFacts.Nodes n = probe.measureAddresses("svc.example.test", port, List.of(a, a), 1500, 20_000,
                System::currentTimeMillis);
        assertEquals(PqDeepFacts.N_OK, n.status());
        assertEquals(2, n.total());
        assertEquals(2, n.nodes().size());
        assertEquals(1, n.count(PqcReadiness.READY));
        assertEquals(1, n.count(PqcReadiness.RISK));
        assertEquals(2, conns.get());
        PqcReadiness.Deep d = PqDeepFacts.deepOf(null, n);
        assertEquals(new PqcReadiness.Deep(false, 2, 1, 0), d);
        assertEquals(PqcReadiness.RISK,
                PqcReadiness.evaluate("OK", "SUPPORTED", true, "RSA", 2048, false, "ok", d).level());
    }

    @Test
    @DisplayName("kapalı bağlantı noktası: düğümler ölçülemedi → UNKNOWN, asla hazır değil")
    void unreachableNodesAreUnknown() throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0, 1, loopback())) {
            port = ss.getLocalPort();
        }
        InetAddress a = loopback();
        PqDeepFacts.Nodes n = probe.measureAddresses("svc.example.test", port, List.of(a, a), 500, 10_000,
                System::currentTimeMillis);
        assertEquals(2, n.nodes().size());
        assertEquals(0, n.count(PqcReadiness.READY));
        assertEquals(2, n.count(PqcReadiness.UNKNOWN));
        assertEquals(PqcReadiness.UNKNOWN, PqcReadiness.evaluate("OK", "SUPPORTED", true, "RSA", 2048, false, "ok",
                PqDeepFacts.deepOf(null, n)).level());
    }

    @Test
    @DisplayName("bütçe bitti: düğüme bağlanılmaz, satır UNKNOWN, durum partial")
    void budgetExhaustedIsPartial() throws Exception {
        AtomicInteger conns = new AtomicInteger();
        int port = alternatingServer(conns);
        InetAddress a = loopback();
        AtomicLong t = new AtomicLong(1_000);
        PqDeepFacts.Nodes n = probe.measureAddresses("svc.example.test", port, List.of(a, a, a), 1000, 1_500,
                t::get);
        assertEquals(PqDeepFacts.N_PARTIAL, n.status());
        assertEquals(3, n.nodes().size());
        assertEquals(3, n.count(PqcReadiness.UNKNOWN));
        assertEquals(0, conns.get());
    }

    @Test
    @DisplayName("tek adres: ölçülür ama satır hükmüne girmez (single)")
    void singleAddress() throws Exception {
        AtomicInteger conns = new AtomicInteger();
        int port = alternatingServer(conns);
        PqDeepFacts.Nodes n = probe.measureAddresses("svc.example.test", port, List.of(loopback()), 1500, 10_000,
                System::currentTimeMillis);
        assertEquals(PqDeepFacts.N_SINGLE, n.status());
        assertEquals(1, n.count(PqcReadiness.READY));
        assertEquals(false, n.counts());
    }

    @Test
    @DisplayName("vekilden geçen kayıt IP başına sondalanmaz; ad çözülmez")
    void proxiedRecordIsNotProbedPerIp() {
        when(proxy.useFor(anyString(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(true);
        PqDeepFacts.Nodes n = probe.measureNodes("svc.example.test", 443, true, 1000, 5_000);
        assertEquals(PqDeepFacts.N_PROXY, n.status());
        assertTrue(n.nodes().isEmpty());
        verify(ssrf, never()).validate(anyString());
    }

    @Test
    @DisplayName("SSRF: çözülemeyen ad → unresolved, engellenen → blocked; boş ad → unresolved")
    void ssrfOutcomes() {
        when(ssrf.validate("gone.example.test")).thenThrow(new SsrfGuard.UnresolvableHostException("x"));
        when(ssrf.validate("inner.example.test")).thenThrow(new SsrfGuard.BlockedException("x"));
        assertEquals(PqDeepFacts.N_UNRESOLVED, probe.measureNodes("gone.example.test", 443, false, 1000, 5_000).status());
        assertEquals(PqDeepFacts.N_BLOCKED, probe.measureNodes("inner.example.test", 443, false, 1000, 5_000).status());
        assertEquals(PqDeepFacts.N_UNRESOLVED, probe.measureNodes(" ", 443, false, 1000, 5_000).status());
        when(ssrf.validate("empty.example.test")).thenReturn(List.of());
        assertEquals(PqDeepFacts.N_UNRESOLVED, probe.measureNodes("empty.example.test", 443, false, 1000, 5_000).status());
    }

    @Test
    @DisplayName("adres listesi: tekrarlar atılır, en çok 8, sıra korunur")
    void uniqueAddresses() throws Exception {
        List<InetAddress> in = new ArrayList<>();
        for (int i = 1; i <= 12; i++) in.add(InetAddress.getByName("10.0.0." + i));
        in.add(1, InetAddress.getByName("10.0.0.1"));
        in.add(null);
        List<InetAddress> out = PqDeepProbe.uniqueAddresses(in);
        assertEquals(PqDeepFacts.MAX_NODES, out.size());
        assertEquals("10.0.0.1", out.get(0).getHostAddress());
        assertEquals("10.0.0.2", out.get(1).getHostAddress());
        assertEquals("10.0.0.8", out.get(7).getHostAddress());
        assertTrue(PqDeepProbe.uniqueAddresses(null).isEmpty());
    }

    @Test
    @DisplayName("grup matrisi: vekil tanımlı değilse ya da ad doğrulanamazsa failed")
    void measureGroupsFailures() {
        when(proxy.enabled()).thenReturn(false);
        assertEquals(PqGroupMatrix.ST_FAILED,
                probe.measureGroups("svc.example.test", 443, true, null, 1000, 5_000, true).status());
        when(ssrf.validate("gone.example.test")).thenThrow(new SsrfGuard.UnresolvableHostException("x"));
        assertEquals(PqGroupMatrix.ST_FAILED,
                probe.measureGroups("gone.example.test", 443, false, null, 1000, 5_000, true).status());
        assertEquals(PqGroupMatrix.ST_FAILED, probe.measureGroups(null, 443, false, null, 1000, 5_000, true).status());
    }
}
