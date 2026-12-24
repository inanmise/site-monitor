package com.sitemonitor.service;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Herkese açık (oturumsuz) /check kipi — 2026-12-24 güvenlik incelemesi. Ana TLS soketi doğrulanmış IP'ye sabitliydi ama
 * yan istekler uygulama geneli kuralla gidiyordu (HSTS yönlendirmeleri başka hostlara, OCSP/CRL sertifikanın yazdığı
 * adreslere, proxy yolunda sunucunun proxy kimliği). Bu testler public kipin bu çağrıları yapmadığını gösterir;
 * oturumlu yol değişmez.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class CertificateCheckerPublicModeTest {

    private ExecutorService pool;
    private HttpsServer server;
    private ChainValidationService chain;
    private DnsCheckerService dns;
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    /** Yol → yanıt: {durum, Location ya da null, STS başlığı var mı}. */
    private final Map<String, Object[]> routes = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        pool = Executors.newCachedThreadPool();
        server = httpsServer();
        chain = mock(ChainValidationService.class);
        Map<String, Object> chainInfo = new LinkedHashMap<>();
        chainInfo.put("chain_status", "VALID");
        chainInfo.put("chain", List.of());
        when(chain.analyzeChain(any())).thenReturn(chainInfo);
        when(chain.checkRevocationDetailed(any()))
                .thenReturn(new ChainValidationService.RevocationCheck("VALID", RevocationReason.OCSP, null));
        dns = mock(DnsCheckerService.class);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
        if (pool != null) pool.shutdownNow();
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private CertificateCheckerService checker(boolean pq) {
        return checker(pq, new ProxySettings());
    }

    private CertificateCheckerService checker(boolean pq, ProxySettings serverProxy) {
        SsrfGuard guard = mock(SsrfGuard.class);
        when(guard.validate(anyString())).thenReturn(List.of());
        CertificateCheckerService s = new CertificateCheckerService(chain, dns, new ObjectMapper(),
                mock(TrustEvaluator.class), guard, serverProxy);
        ReflectionTestUtils.setField(s, "timeoutSeconds", 5);
        ReflectionTestUtils.setField(s, "tlsMode", "default");
        ReflectionTestUtils.setField(s, "warningDays", 30);
        ReflectionTestUtils.setField(s, "pqProbeEnabled", pq);
        return s;
    }

    private void route(String path, int status, String location, boolean sts) {
        routes.put(path, new Object[] { status, location, sts });
    }

    private int hitCount(String path) {
        AtomicInteger n = hits.get(path);
        return n == null ? 0 : n.get();
    }

    @Test
    @DisplayName("başka hosta yönlendirme (iç adrese çözülen ad dâhil) İZLENMEZ → hsts bilinmiyor (null), hedefe istek gitmez")
    void redirectToOtherHostNotFollowed() {
        // "127.0.0.1" aynı sunucuya çıkar ama denetlenen ad ("localhost") değil — oturumlu yol bunu izlerdi.
        route("/", 302, "https://127.0.0.1:" + port() + "/next", false);
        route("/next", 200, null, true);

        Map<String, Object> r = checker(false).checkPinned("localhost", port(), List.of("127.0.0.1"), "default", 5);

        assertThat(r.get("status")).as("error=%s", r.get("error")).isNotEqualTo("error");
        assertThat(r.get("hsts")).as("başka hostun HSTS'i bu adı bağlamaz; karar verilemedi").isNull();
        assertThat(hitCount("/")).isGreaterThanOrEqualTo(1);
        assertThat(hitCount("/next")).as("başka hosta istek gitmemeli").isZero();
    }

    @Test
    @DisplayName("aynı ad + aynı port yönlendirmesi doğrulanmış IP üzerinden izlenir; STS son yanıtta → true")
    void sameHostRedirectFollowed() {
        route("/", 301, "/home?x=1", false);
        route("/home", 200, null, true);

        Map<String, Object> r = checker(false).checkPinned("localhost", port(), List.of("127.0.0.1"), "default", 5);

        assertThat(r.get("hsts")).isEqualTo(true);
        assertThat(hitCount("/home")).isEqualTo(1);
    }

    @Test
    @DisplayName("STS yönlendirme yanıtının kendisindeyse true; yönlendirmesiz yanıtta yoksa false")
    void stsOnRedirectAndMissingOnFinal() {
        route("/", 302, "https://other.example.test/", true);
        assertThat(checker(false).checkPinned("localhost", port(), List.of("127.0.0.1"), "default", 5).get("hsts"))
                .isEqualTo(true);

        route("/", 200, null, false);
        assertThat(checker(false).checkPinned("localhost", port(), List.of("127.0.0.1"), "default", 5).get("hsts"))
                .isEqualTo(false);
    }

    @Test
    @DisplayName("public kipte OCSP/CRL'e çıkılmaz (iptal NOT_CHECKED) ve DNS zenginleştirmesi yapılmaz; oturumlu yol değişmez")
    void noRevocationNetworkOnPublicPath() {
        route("/", 200, null, true);
        CertificateCheckerService c = checker(false);

        Map<String, Object> pub = c.checkPinned("localhost", port(), List.of("127.0.0.1"), "default", 5);
        assertThat(pub.get("revocation_status")).isEqualTo("UNKNOWN");
        assertThat(pub.get("revocation_reason")).isEqualTo(RevocationReason.NOT_CHECKED);
        assertThat(pub.get("resolved_ip")).isEqualTo("127.0.0.1");
        verify(chain, never()).checkRevocationDetailed(any());
        verify(dns, never()).check(anyString(), anyString());

        Map<String, Object> signedIn = c.check("localhost", port());
        assertThat(signedIn.get("revocation_status")).isEqualTo("VALID");
        verify(chain, atLeastOnce()).checkRevocationDetailed(any());
    }

    @Test
    @DisplayName("toplam süre tavanı: el sıkışmayı hiç yanıtlamayan sunucu okuma zaman aşımını (5 sn) değil tavanı bekler")
    void totalTimeCapCutsSilentHandshake() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            pool.submit(() -> {
                try (Socket s = silent.accept()) {
                    Thread.sleep(20_000);
                } catch (Exception ignore) { /* test bitti */ }
                return null;
            });
            CertificateCheckerService c = checker(false);
            ReflectionTestUtils.setField(c, "publicTotalMs", 1_500L);
            long t0 = System.currentTimeMillis();
            Map<String, Object> r = c.checkPinned("localhost", silent.getLocalPort(), List.of("127.0.0.1"), "default", 5);
            long took = System.currentTimeMillis() - t0;

            assertThat(r.get("status")).isEqualTo("error");
            assertThat(String.valueOf(r.get("error"))).contains("total time limit");
            assertThat(took).isLessThan(4_500L);
        }
    }

    @Test
    @DisplayName("proxy yolu: ana kontrol, HSTS ve PQ sondası statik proxy'ye KİMLİK BİLGİSİZ gider; sunucunun proxy kimliği kullanılmaz")
    void proxyPathNeverSendsServerCredentials() throws Exception {
        route("/", 200, null, true);
        try (FakeProxy proxy = new FakeProxy(pool)) {
            // Sunucunun kendi proxy ayarı da AYNI vekile kimlikli işaret eder: yanlışlıkla kullanılırsa başlık görünür.
            ProxySettings serverProxy = new ProxySettings();
            ReflectionTestUtils.setField(serverProxy, "host", "127.0.0.1");
            ReflectionTestUtils.setField(serverProxy, "port", proxy.port());
            ReflectionTestUtils.setField(serverProxy, "user", "srv-user");
            ReflectionTestUtils.setField(serverProxy, "pass", "srv-secret");
            CertificateCheckerService c = checker(true, serverProxy);
            ReflectionTestUtils.setField(c, "proxyHost", "127.0.0.1");
            ReflectionTestUtils.setField(c, "proxyPort", proxy.port());
            ReflectionTestUtils.setField(c, "proxyUser", "srv-user");
            ReflectionTestUtils.setField(c, "proxyPass", "srv-secret");

            Map<String, Object> r = c.checkViaProxy("localhost", port(),
                    new CertificateCheckerService.ProxyEndpoint("127.0.0.1", proxy.port(), null, null), "default", 5);

            assertThat(r.get("status")).as("error=%s", r.get("error")).isNotEqualTo("error");
            assertThat(r.get("hsts")).isEqualTo(true);
            assertThat(proxy.requests).as("ana kontrol + HSTS en az iki CONNECT").hasSizeGreaterThanOrEqualTo(2);
            assertThat(proxy.requests).allSatisfy(req -> {
                assertThat(req).startsWith("CONNECT localhost:" + port() + " ");
                assertThat(req.toLowerCase()).doesNotContain("proxy-authorization");
            });
            verify(chain, never()).checkRevocationDetailed(any());
        }
    }

    @Test
    @DisplayName("readRawHead: 1xx ara yanıt atlanır, STS ve Location okunur; aşırı büyük başlık ve yarım yanıt hata")
    void readRawHeadBounds() throws Exception {
        CertificateCheckerService.RawHead h = CertificateCheckerService.readRawHead(in(
                "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 301 Moved\r\nLocation: /a\r\nstrict-transport-security: max-age=1\r\n\r\n"));
        assertThat(h.status()).isEqualTo(301);
        assertThat(h.location()).isEqualTo("/a");
        assertThat(h.sts()).isTrue();

        String big = "HTTP/1.1 200 OK\r\n" + ("X-Pad: " + "a".repeat(4000) + "\r\n").repeat(5) + "\r\n";
        assertThatThrownBy(() -> CertificateCheckerService.readRawHead(in(big))).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> CertificateCheckerService.readRawHead(in("HTTP/1.1 200 OK\r\nX-A: 1\r\n")))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> CertificateCheckerService.readRawHead(in("garbage\r\n\r\n")))
                .isInstanceOf(IOException.class);
    }

    private static InputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    // ── yerel sunucular ─────────────────────────────────────────────────────────────────────────

    private HttpsServer httpsServer() throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        X509Certificate cert = selfSigned(kp);
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("s", kp.getPrivate(), new char[0], new X509Certificate[] { cert });
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
        HttpsServer s = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.setHttpsConfigurator(new HttpsConfigurator(ctx));
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            Object[] spec = routes.getOrDefault(path, new Object[] { 404, null, false });
            if (spec[1] != null) ex.getResponseHeaders().set("Location", (String) spec[1]);
            if ((Boolean) spec[2]) ex.getResponseHeaders().set("Strict-Transport-Security", "max-age=31536000");
            ex.getResponseHeaders().set("Connection", "close");
            ex.sendResponseHeaders((Integer) spec[0], -1);
            ex.close();
        });
        s.setExecutor(pool);
        s.start();
        return s;
    }

    private static X509Certificate selfSigned(KeyPair kp) throws Exception {
        X500Name name = new X500Name("CN=localhost");
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(System.nanoTime()),
                Date.from(now.minus(1, ChronoUnit.HOURS)), Date.from(now.plus(40, ChronoUnit.DAYS)), name, kp.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        b.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName(GeneralName.dNSName, "localhost")));
        return new JcaX509CertificateConverter().setProvider("BC")
                .getCertificate(b.build(new JcaContentSignerBuilder("SHA256withRSA").setProvider("BC").build(kp.getPrivate())));
    }

    /** CONNECT vekili: her isteğin başlıklarını kaydeder, hedefe (her zaman loopback) tünel açar. */
    static final class FakeProxy implements AutoCloseable {
        final ServerSocket ss;
        final List<String> requests = new CopyOnWriteArrayList<>();
        private final ExecutorService pool;

        FakeProxy(ExecutorService pool) throws IOException {
            this.ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.pool = pool;
            pool.submit(this::loop);
        }

        int port() {
            return ss.getLocalPort();
        }

        private void loop() {
            while (!ss.isClosed()) {
                try {
                    Socket c = ss.accept();
                    pool.submit(() -> handle(c));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void handle(Socket c) {
            try (c) {
                c.setSoTimeout(15_000);
                InputStream in = c.getInputStream();
                StringBuilder head = new StringBuilder();
                int b;
                while ((b = in.read()) != -1) {
                    head.append((char) b);
                    if (head.length() > 8192) return;
                    if (head.length() >= 4 && head.substring(head.length() - 4).equals("\r\n\r\n")) break;
                }
                requests.add(head.toString());
                String first = head.substring(0, Math.max(0, head.indexOf("\r\n")));
                String target = first.split(" ")[1];
                int targetPort = Integer.parseInt(target.substring(target.lastIndexOf(':') + 1));
                try (Socket t = new Socket(InetAddress.getLoopbackAddress(), targetPort)) {
                    OutputStream out = c.getOutputStream();
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    pool.submit(() -> pipe(in, t));
                    pipe(t.getInputStream(), c);
                }
            } catch (Exception ignore) {
                // test vekili — kapanışta beklenen hatalar
            }
        }

        private static void pipe(InputStream from, Socket to) {
            byte[] buf = new byte[8192];
            int n;
            try {
                OutputStream out = to.getOutputStream();
                while ((n = from.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException ignore) {
                // bağlantı kapandı
            } finally {
                try { to.shutdownOutput(); } catch (IOException ignore) { /* zaten kapalı */ }
            }
        }

        @Override
        public void close() throws IOException {
            ss.close();
        }
    }
}
