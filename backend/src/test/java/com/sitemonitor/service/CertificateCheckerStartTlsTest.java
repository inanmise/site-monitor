package com.sitemonitor.service;

import com.sitemonitor.service.crypto.StartTlsPreamble;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kuantum geçişi paket F4: STARTTLS portlarında sertifika kontrolü düz TLS el sıkışmasıyla hata satırı üretir (bu boru
 * hattı STARTTLS konuşmaz); PQ anahtar değişimi sondası ise port lehçesinin ön konuşmasından sonra ölçer ve sonucu hata
 * satırına ekler. Vekil üzerinden ön konuşma GÖNDERİLMEZ ({@code pq_starttls=PROXY}, ölçülmedi).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CertificateCheckerStartTlsTest {

    private static CertificateCheckerService checker(StartTlsPreamble.Protocol forAnyPort) {
        AppSettingsService settings = mock(AppSettingsService.class);
        when(settings.getBoolean(eq("site.monitor.monitoring.allow-internal-targets"), anyBoolean())).thenReturn(true);
        when(settings.getBoolean(eq("site.monitor.monitoring.allow-loopback-targets"), anyBoolean())).thenReturn(true);
        ChainValidationService chain = mock(ChainValidationService.class);
        Map<String, Object> chainInfo = new LinkedHashMap<>();
        chainInfo.put("chain_status", "VALID");
        chainInfo.put("chain", List.of());
        when(chain.analyzeChain(any())).thenReturn(chainInfo);
        CertificateCheckerService s = new CertificateCheckerService(chain, mock(DnsCheckerService.class), new ObjectMapper(),
                mock(TrustEvaluator.class), new SsrfGuard(settings), new ProxySettings()) {
            @Override
            StartTlsPreamble.Protocol startTlsFor(int port) {
                return forAnyPort;
            }
        };
        ReflectionTestUtils.setField(s, "timeoutSeconds", 3);
        ReflectionTestUtils.setField(s, "tlsMode", "default");
        ReflectionTestUtils.setField(s, "warningDays", 30);
        return s;
    }

    @Test
    @DisplayName("SMTP STARTTLS ucu: kontrol hata satırı, PQ sondası ön konuşmayla ölçer (SUPPORTED, uyum ok)")
    void smtpEndpointGetsPqMeasurement() throws Exception {
        byte[] serverHello = record(0x16, serverHello(0x11EC));
        try (ServerSocket ss = new ServerSocket(0)) {
            AtomicInteger smtpDialogs = new AtomicInteger();
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                while (!ss.isClosed()) {
                    try (Socket s = ss.accept()) {
                        s.setSoTimeout(4_000);
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();
                        say(out, "220 mx.example.test ESMTP\r\n");
                        String l = StartTlsPreamble.readLine(in);
                        if (!l.startsWith("EHLO")) continue;     // JSSE el sıkışması: SMTP konuşmaz
                        smtpDialogs.incrementAndGet();
                        say(out, "250-mx\r\n250 STARTTLS\r\n");
                        if (!StartTlsPreamble.readLine(in).equals("STARTTLS")) continue;
                        say(out, "220 go ahead\r\n");
                        byte[] h = in.readNBytes(5);
                        in.readNBytes(((h[3] & 0xFF) << 8) | (h[4] & 0xFF));
                        out.write(serverHello);
                        out.flush();
                    } catch (Exception ignored) {
                        // bir sonraki bağlantı
                    }
                }
            });
            Map<String, Object> r = checker(StartTlsPreamble.Protocol.SMTP).check("localhost", ss.getLocalPort());
            assertThat(r.get("status")).isEqualTo("error");
            assertThat(r.get("pq_starttls")).isEqualTo("SMTP");
            assertThat(r.get("pq_key_exchange")).isEqualTo("SUPPORTED");
            assertThat(r.get("tls13_supported")).isEqualTo(true);
            assertThat(r.get("pq_kex_group")).isEqualTo("X25519MLKEM768");
            assertThat(r.get("pq_hello_compat")).isEqualTo("ok");
            assertThat(smtpDialogs.get()).isEqualTo(1);
            server.cancel(true);
        }
    }

    @Test
    @DisplayName("Ön konuşmasız port (lehçe null) → hata satırına PQ alanı eklenmez")
    void noDialectNoProbe() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                while (!ss.isClosed()) {
                    try (Socket s = ss.accept()) {
                        say(s.getOutputStream(), "220 not tls\r\n");
                    } catch (Exception ignored) {
                        // sonraki
                    }
                }
            });
            Map<String, Object> r = checker(null).check("localhost", ss.getLocalPort());
            assertThat(r.get("status")).isEqualTo("error");
            assertThat(r).doesNotContainKeys("pq_starttls", "pq_key_exchange", "pq_hello_compat");
            server.cancel(true);
        }
    }

    @Test
    @DisplayName("Vekil üzerinden kontrol edilen satır: ön konuşma vekile gönderilmez → pq_starttls=PROXY, ölçüm yok")
    void viaProxyIsNotMeasured() {
        CertificateCheckerService s = checker(StartTlsPreamble.Protocol.SMTP);
        Map<String, Object> row = new LinkedHashMap<>(Map.of("status", "error", "via", "proxy", "peer_ip", "203.0.113.9"));
        s.withStartTlsPq("mail.example.test", 25, row, 3, StartTlsPreamble.Protocol.SMTP);
        assertThat(row.get("pq_starttls")).isEqualTo("PROXY");
        assertThat(row).doesNotContainKeys("pq_key_exchange", "pq_hello_compat");
    }

    @Test
    @DisplayName("Başarılı satır, zaten ölçülmüş satır, adressiz satır ve kapalı sonda → dokunulmaz")
    void guards() {
        CertificateCheckerService s = checker(StartTlsPreamble.Protocol.SMTP);
        Map<String, Object> ok = new LinkedHashMap<>(Map.of("status", "valid", "peer_ip", "127.0.0.1"));
        s.withStartTlsPq("x", 25, ok, 3, StartTlsPreamble.Protocol.SMTP);
        assertThat(ok).doesNotContainKey("pq_starttls");
        Map<String, Object> measured = new LinkedHashMap<>(Map.of("status", "error", "pq_key_exchange", "UNKNOWN"));
        s.withStartTlsPq("x", 25, measured, 3, StartTlsPreamble.Protocol.SMTP);
        assertThat(measured).doesNotContainKey("pq_starttls");
        Map<String, Object> noPeer = new LinkedHashMap<>(Map.of("status", "error"));
        s.withStartTlsPq("x", 25, noPeer, 3, StartTlsPreamble.Protocol.SMTP);
        assertThat(noPeer).doesNotContainKey("pq_starttls");
        ReflectionTestUtils.setField(s, "pqProbeEnabled", false);
        Map<String, Object> off = new LinkedHashMap<>(Map.of("status", "error", "via", "proxy"));
        s.withStartTlsPq("x", 25, off, 3, StartTlsPreamble.Protocol.SMTP);
        assertThat(off).doesNotContainKey("pq_starttls");
        assertThat(s.withStartTlsPq("x", 25, null, 3, StartTlsPreamble.Protocol.SMTP)).isNull();
    }

    @Test
    @DisplayName("Gerçek port eşlemesi: 25/587/143/110/389 lehçeli, 443/636/993 ön konuşmasız (doğrudan TLS)")
    void realPortMapping() {
        CertificateCheckerService plain = new CertificateCheckerService(mock(ChainValidationService.class),
                mock(DnsCheckerService.class), new ObjectMapper(), mock(TrustEvaluator.class),
                mock(SsrfGuard.class), new ProxySettings());
        assertThat(plain.startTlsFor(587)).isEqualTo(StartTlsPreamble.Protocol.SMTP);
        assertThat(plain.startTlsFor(389)).isEqualTo(StartTlsPreamble.Protocol.LDAP);
        assertThat(plain.startTlsFor(636)).isNull();
        assertThat(plain.startTlsFor(443)).isNull();
    }

    private static void say(OutputStream out, String s) throws java.io.IOException {
        out.write(s.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** TLS 1.3 ServerHello (supported_versions 0x0304 + key_share grubu). */
    private static byte[] serverHello(int group) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(3);
        b.write(3);
        b.writeBytes(new byte[32]);
        b.write(0);
        b.write(0x13);
        b.write(0x01);
        b.write(0);
        byte[] ext = {0x00, 0x2B, 0, 2, 3, 4, 0x00, 0x33, 0, 8, (byte) (group >> 8), (byte) group, 0, 4, 1, 2, 3, 4};
        b.write(0);
        b.write(ext.length);
        b.writeBytes(ext);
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
}
