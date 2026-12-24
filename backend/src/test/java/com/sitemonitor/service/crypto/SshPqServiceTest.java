package com.sitemonitor.service.crypto;

import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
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
        assertThat(svc.probeManual("internal.example.com", 22, false).get("ssh_failure")).isEqualTo(PqcProtocols.F_BLOCKED);
        svc.onContextClosed();
        assertThat(svc.probeManual("internal.example.com", 22, false).get("ssh_failure")).isEqualTo(PqcProtocols.F_ERROR);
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
