package com.sitemonitor.service.crypto;

import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("SshPqService — SSRF / vekil / elle denetim sınırları — paket K-B")
class SshPqServiceTest {

    SsrfGuard ssrf;
    ProxySettings proxy;
    SshPqService svc;
    AtomicLong now;

    @BeforeEach
    void setUp() throws Exception {
        ssrf = mock(SsrfGuard.class);
        proxy = mock(ProxySettings.class);
        when(ssrf.validate(anyString())).thenReturn(List.of(InetAddress.getLoopbackAddress()));
        when(proxy.useFor(anyString(), anyBoolean())).thenReturn(false);
        svc = new SshPqService(ssrf, proxy);
        svc.timeoutSeconds = 2;
        now = new AtomicLong(5_000_000L);
        svc.clock = now::get;
    }

    @Test
    @DisplayName("Vekil isteyen kayıt ölçülmez (PROXY) — SSH asla HTTP vekiliyle gönderilmez, DNS'e bile gidilmez")
    void proxyIsNeverUsed() {
        when(proxy.useFor(eq("git.example.com"), eq(true))).thenReturn(true);
        Map<String, Object> m = svc.probe("git.example.com", 22, true);
        assertThat(m.get("ssh_verdict")).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(m.get("ssh_failure")).isEqualTo(PqcProtocols.F_PROXY);
        assertThat(m.get("kind")).isEqualTo("ssh");
        verify(ssrf, never()).validate(anyString());
    }

    @Test
    @DisplayName("SSRF: engelli → BLOCKED, çözülemeyen → DNS, boş adres listesi → DNS")
    void ssrfOutcomes() {
        when(ssrf.validate(eq("internal.example.com"))).thenThrow(new SsrfGuard.BlockedException("iç ağ"));
        when(ssrf.validate(eq("nx.example.com"))).thenThrow(new SsrfGuard.UnresolvableHostException("yok"));
        when(ssrf.validate(eq("empty.example.com"))).thenReturn(List.of());
        assertThat(svc.probe("internal.example.com", 22, false).get("ssh_failure")).isEqualTo(PqcProtocols.F_BLOCKED);
        assertThat(svc.probe("nx.example.com", 22, false).get("ssh_failure")).isEqualTo(PqcProtocols.F_DNS);
        assertThat(svc.probe("empty.example.com", 22, false).get("ssh_failure")).isEqualTo(PqcProtocols.F_DNS);
    }

    @Test
    @DisplayName("Doğrulanan adrese bağlanır: yerel sahte SSH sunucusu → PQ_HYBRID haritası (yazılım, PQ adları, via direct)")
    void connectsToValidatedAddress() throws Exception {
        byte[] reply = SshKexProbeTest.concat(SshKexProbeTest.ascii("SSH-2.0-OpenSSH_10.0\r\n"),
                SshKexProbeTest.packet(SshKexProbeTest.kexinitPayload("mlkem768x25519-sha256,curve25519-sha256",
                        "ssh-ed25519", "aes128-ctr", "hmac-sha2-256")));
        try (ServerSocket ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    for (int i = 0; i < 200; i++) { int b = in.read(); if (b < 0 || b == '\n') break; }
                    s.getOutputStream().write(reply);
                    s.getOutputStream().flush();
                    s.setSoTimeout(3000);
                    in.read();
                } catch (Exception ignored) { }
            });
            Map<String, Object> m = svc.probe("ssh.example.com", ss.getLocalPort(), false);
            assertThat(m.get("status")).isEqualTo("ok");
            assertThat(m.get("ssh_verdict")).isEqualTo(PqcProtocols.PQ_HYBRID);
            assertThat(m.get("software")).isEqualTo("OpenSSH_10.0");
            assertThat(m.get("pq_kex")).isEqualTo(List.of("mlkem768x25519-sha256"));
            assertThat(m.get("via")).isEqualTo("direct");
            assertThat(m.get("host")).isEqualTo("ssh.example.com");
            assertThat(m.get("port")).isEqualTo(ss.getLocalPort());
            server.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("Elle denetim: kişi başına dakikada 6, ardından RATE_LIMITED + kalan saniye; dakika geçince yeniden açılır")
    void perUserMinuteLimit() {
        for (int i = 0; i < SshPqService.MANUAL_PER_MINUTE; i++) {
            assertThat(svc.acquire("ayse")).isEqualTo(SshPqService.Gate.OK);
            svc.release();
        }
        assertThat(svc.acquire("ayse")).isEqualTo(SshPqService.Gate.RATE_LIMITED);
        assertThat(svc.retryAfterSeconds("ayse")).isBetween(1L, 60L);
        assertThat(svc.acquire("mehmet")).isEqualTo(SshPqService.Gate.OK);
        svc.release();
        now.addAndGet(SshPqService.MINUTE_MS);
        assertThat(svc.acquire("ayse")).isEqualTo(SshPqService.Gate.OK);
        svc.release();
    }

    @Test
    @DisplayName("Elle denetim: pod başına aynı anda 4; reddedilen istek dakikayı harcamaz; kapanışta CLOSING")
    void podSlotsAndClosing() {
        List<String> users = new ArrayList<>();
        for (int i = 0; i < SshPqService.MANUAL_POD_SLOTS; i++) {
            users.add("u" + i);
            assertThat(svc.acquire("u" + i)).isEqualTo(SshPqService.Gate.OK);
        }
        assertThat(svc.acquire("extra")).isEqualTo(SshPqService.Gate.BUSY);
        svc.release();
        assertThat(svc.acquire("extra")).isEqualTo(SshPqService.Gate.OK);
        // "extra" yalnız bir kez sayıldı (BUSY sayılmadı): 5 deneme daha hakkı var
        for (int i = 0; i < SshPqService.MANUAL_POD_SLOTS; i++) svc.release();
        for (int i = 0; i < SshPqService.MANUAL_PER_MINUTE - 1; i++) {
            assertThat(svc.acquire("extra")).isEqualTo(SshPqService.Gate.OK);
            svc.release();
        }
        assertThat(svc.acquire("extra")).isEqualTo(SshPqService.Gate.RATE_LIMITED);
        svc.onContextClosed();
        assertThat(svc.acquire("yeni")).isEqualTo(SshPqService.Gate.CLOSING);
    }

    @Test
    @DisplayName("probeManual: sonuç kendi havuzunda döner; kapanmış havuz → ERROR (asla askıda kalmaz)")
    void probeManual() {
        when(ssrf.validate(eq("internal.example.com"))).thenThrow(new SsrfGuard.BlockedException("iç ağ"));
        assertThat(svc.probeManual("internal.example.com", 22, false, "auto").get("ssh_failure")).isEqualTo(PqcProtocols.F_BLOCKED);
        svc.onContextClosed();
        assertThat(svc.probeManual("internal.example.com", 22, false, "auto").get("ssh_failure")).isEqualTo(PqcProtocols.F_ERROR);
    }

    /** Sahte SSH sunucusu: kimliği okur, kimlik + KEXINIT yazar. */
    static CompletableFuture<Void> fakeSshServer(ServerSocket ss, String kex) {
        byte[] reply = SshKexProbeTest.concat(SshKexProbeTest.ascii("SSH-2.0-OpenSSH_10.0\r\n"),
                SshKexProbeTest.packet(SshKexProbeTest.kexinitPayload(kex, "ssh-ed25519", "aes128-ctr", "hmac-sha2-256")));
        return CompletableFuture.runAsync(() -> {
            try (Socket s = ss.accept()) {
                InputStream in = s.getInputStream();
                for (int i = 0; i < 200; i++) { int b = in.read(); if (b < 0 || b == '\n') break; }
                s.getOutputStream().write(reply);
                s.getOutputStream().flush();
                s.setSoTimeout(3000);
                in.read();
            } catch (Exception ignored) { }
        });
    }

    static Socket realConnect(InetAddress addr, int port, int to, java.util.function.Consumer<Socket> onSocket)
            throws java.io.IOException {
        Socket s = new Socket();
        onSocket.accept(s);
        s.connect(new InetSocketAddress(addr, port), to);
        return s;
    }

    @Test
    @DisplayName("Port izlemesi vekil istiyorsa (izlemenin kendi kararı) → PROXY; DNS'e ve sokete hiç gidilmez")
    void manualProxiedMonitorNeverConnects() {
        AtomicInteger connects = new AtomicInteger();
        svc.connector = (a, p, t, on) -> { connects.incrementAndGet(); throw new ConnectException("olmamalı"); };
        Map<String, Object> m = svc.probeManual("git.example.com", 22, true, "auto");
        assertThat(m.get("ssh_failure")).isEqualTo(PqcProtocols.F_PROXY);
        assertThat(m.get("ssh_verdict")).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(connects.get()).isZero();
        verify(ssrf, never()).validate(anyString());
    }

    @Test
    @DisplayName("IP sürümü: v4 izlemesi AAAA adresi asla seçmez, v6 izlemesi A adresi seçmez; aile yoksa DNS, bağlanılmaz")
    void ipVersionFiltersAddresses() throws Exception {
        InetAddress v6 = InetAddress.getByName("::1");
        InetAddress v4 = InetAddress.getByName("127.0.0.1");
        when(ssrf.validate(eq("dual.example.com"))).thenReturn(List.of(v6, v4));
        when(ssrf.validate(eq("only6.example.com"))).thenReturn(List.of(v6));
        List<InetAddress> tried = Collections.synchronizedList(new ArrayList<>());
        svc.connector = (a, p, t, on) -> { tried.add(a); throw new ConnectException("kapalı"); };

        Map<String, Object> m4 = svc.probeManual("dual.example.com", 22, false, "v4");
        assertThat(m4.get("ssh_failure")).isEqualTo(PqcProtocols.F_CONNECT);
        assertThat(tried).containsExactly(v4);
        assertThat(tried).noneMatch(a -> a instanceof Inet6Address);

        tried.clear();
        svc.probeManual("dual.example.com", 22, false, "v6");
        assertThat(tried).containsExactly(v6);
        assertThat(tried).noneMatch(a -> a instanceof Inet4Address);

        tried.clear();
        svc.probeManual("dual.example.com", 22, false, "auto");
        assertThat(tried).containsExactly(v6, v4);

        tried.clear();
        assertThat(svc.probeManual("only6.example.com", 22, false, "v4").get("ssh_failure")).isEqualTo(PqcProtocols.F_DNS);
        assertThat(tried).isEmpty();
    }

    @Test
    @DisplayName("familyFilter: v4 / v6 süzer, auto / boş / bilinmeyen hepsini sırayla bırakır")
    void familyFilterRule() throws Exception {
        InetAddress v6 = InetAddress.getByName("2001:db8::1");
        InetAddress v4a = InetAddress.getByName("192.0.2.1");
        InetAddress v4b = InetAddress.getByName("192.0.2.2");
        List<InetAddress> all = List.of(v4a, v6, v4b);
        assertThat(SshPqService.familyFilter(all, "v4")).containsExactly(v4a, v4b);
        assertThat(SshPqService.familyFilter(all, " V6 ")).containsExactly(v6);
        assertThat(SshPqService.familyFilter(all, "auto")).containsExactly(v4a, v6, v4b);
        assertThat(SshPqService.familyFilter(all, null)).containsExactly(v4a, v6, v4b);
        assertThat(SshPqService.familyFilter(all, "")).containsExactly(v4a, v6, v4b);
        assertThat(SshPqService.familyFilter(all, "v5")).containsExactly(v4a, v6, v4b);
        assertThat(SshPqService.familyFilter(null, "v4")).isEmpty();
    }

    @Test
    @DisplayName("İlk adres reddederse ikinci doğrulanan adres denenir → yerel sahte SSH sunucusu PQ_HYBRID")
    void secondAddressTriedWhenFirstRefuses() throws Exception {
        InetAddress first = InetAddress.getByName("192.0.2.1");
        InetAddress second = InetAddress.getLoopbackAddress();
        when(ssrf.validate(eq("ssh.example.com"))).thenReturn(List.of(first, second));
        List<InetAddress> tried = Collections.synchronizedList(new ArrayList<>());
        svc.connector = (a, p, t, on) -> {
            tried.add(a);
            if (a.equals(first)) throw new ConnectException("Connection refused");
            return realConnect(a, p, t, on);
        };
        try (ServerSocket ss = new ServerSocket(0, 50, second)) {
            CompletableFuture<Void> server = fakeSshServer(ss, "mlkem768x25519-sha256,curve25519-sha256");
            Map<String, Object> m = svc.probeManual("ssh.example.com", ss.getLocalPort(), false, "auto");
            assertThat(m.get("ssh_verdict")).isEqualTo(PqcProtocols.PQ_HYBRID);
            assertThat(tried).containsExactly(first, second);
            server.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("opener: en çok 6 adres denenir; süre bitince yeni adres denenmez; hepsi reddederse son hata")
    void openerIsBounded() throws Exception {
        List<InetAddress> eight = new ArrayList<>();
        for (int i = 1; i <= 8; i++) eight.add(InetAddress.getByName("192.0.2." + i));
        AtomicInteger calls = new AtomicInteger();
        SshPqService.Connector refuse = (a, p, t, on) -> { calls.incrementAndGet(); throw new ConnectException("ret " + a); };
        assertThatThrownBy(() -> SshPqService.opener(eight, 22, refuse, 10_000).open(1000, s -> { }))
                .isInstanceOf(ConnectException.class).hasMessageContaining("192.0.2.6");
        assertThat(calls.get()).isEqualTo(com.sitemonitor.service.NetworkResolver.MAX_A_ATTEMPTS);

        calls.set(0);
        List<Integer> timeouts = Collections.synchronizedList(new ArrayList<>());
        SshPqService.Connector slow = (a, p, t, on) -> {
            calls.incrementAndGet();
            timeouts.add(t);
            try { Thread.sleep(60); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            throw new ConnectException("yavaş");
        };
        assertThatThrownBy(() -> SshPqService.opener(eight, 22, slow, 100).open(5000, s -> { }))
                .isInstanceOf(ConnectException.class);
        assertThat(calls.get()).isBetween(1, 2);
        assertThat(timeouts).allMatch(t -> t <= 100);
    }

    @Test
    @DisplayName("Zaman aşımında istek döner ama pod yuvası ölçüm iş parçacığı gerçekten bitince bırakılır")
    void slotReleasedOnlyWhenThreadEnds() throws Exception {
        svc.timeoutSeconds = 1;
        svc.manualGraceMs = 0;
        CountDownLatch dnsHold = new CountDownLatch(1);
        when(ssrf.validate(eq("slow.example.com"))).thenAnswer(inv -> {
            dnsHold.await(20, TimeUnit.SECONDS);
            throw new SsrfGuard.UnresolvableHostException("yok");
        });
        assertThat(svc.acquire("ayse")).isEqualTo(SshPqService.Gate.OK);
        Map<String, Object> m = svc.probeManual("slow.example.com", 22, false, "auto");
        assertThat(m.get("ssh_failure")).isEqualTo(PqcProtocols.F_TIMEOUT);
        assertThat(svc.inFlight()).isEqualTo(1);
        dnsHold.countDown();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (svc.inFlight() != 0 && System.nanoTime() < until) Thread.sleep(20);
        assertThat(svc.inFlight()).isZero();
    }

    @Test
    @DisplayName("Havuz dolu (ölçümler kesilemeyen DNS'te) → BusyException (denetleyici 429 PQC_SSH_BUSY), yuva sızmaz")
    void rejectedPoolIsBusy() throws Exception {
        svc.timeoutSeconds = 1;
        svc.manualGraceMs = 0;
        int max = 2 * SshPqService.MANUAL_POD_SLOTS;
        CountDownLatch entered = new CountDownLatch(max);
        CountDownLatch dnsHold = new CountDownLatch(1);
        when(ssrf.validate(eq("stuck.example.com"))).thenAnswer(inv -> {
            entered.countDown();
            dnsHold.await(20, TimeUnit.SECONDS);
            throw new SsrfGuard.UnresolvableHostException("yok");
        });
        List<CompletableFuture<Map<String, Object>>> running = new ArrayList<>();
        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(max);
        try {
            for (int i = 0; i < max; i++) {
                running.add(CompletableFuture.supplyAsync(() -> svc.probeManual("stuck.example.com", 22, false, "auto"), callers));
            }
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(svc.acquire("u")).isEqualTo(SshPqService.Gate.OK);
            assertThatThrownBy(() -> svc.probeManual("stuck.example.com", 22, false, "auto"))
                    .isInstanceOf(SshPqService.BusyException.class);
            assertThat(svc.inFlight()).isZero();
        } finally {
            dnsHold.countDown();
            for (CompletableFuture<Map<String, Object>> f : running) f.get(20, TimeUnit.SECONDS);
            callers.shutdownNow();
        }
    }

    @Test
    @DisplayName("toMap: listeler kesilir (kex 30, pq 10, anahtar 20, zayıf 20); hata yoksa status ok")
    void toMapCaps() {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 50; i++) many.add("a" + i);
        SshKexProbe.Result r = new SshKexProbe.Result(PqcProtocols.CLASSIC_ONLY, null, "x", "2.0", many, List.of(), many, many);
        Map<String, Object> m = SshPqService.toMap("h.example.com", 22, r, 12);
        assertThat((List<?>) m.get("kex")).hasSize(30);
        assertThat((List<?>) m.get("host_keys")).hasSize(20);
        assertThat((List<?>) m.get("weak")).hasSize(20);
        assertThat(m.get("status")).isEqualTo("ok");
        assertThat(m.get("elapsed_ms")).isEqualTo(12L);
        assertThat(m).doesNotContainKey("reason");
    }
}
