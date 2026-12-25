package com.sitemonitor.service.crypto;

import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SsrfGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("PqcMailProbe — MX genişletme + STARTTLS SMTP PQ sondası — paket K-B")
class PqcMailProbeTest {

    SsrfGuard ssrf;
    ProxySettings proxy;
    PqcMailProbe probe;
    AtomicLong now;
    List<String> probed;

    static PqKeyExchangeProbe.Detail detail(PqKeyExchangeProbe.Result r, String failure) {
        return new PqKeyExchangeProbe.Detail(r, r == PqKeyExchangeProbe.Result.UNKNOWN ? null : Boolean.TRUE,
                r == PqKeyExchangeProbe.Result.SUPPORTED ? "X25519MLKEM768" : null, failure, null);
    }

    @BeforeEach
    void setUp() throws Exception {
        ssrf = mock(SsrfGuard.class);
        proxy = mock(ProxySettings.class);
        when(ssrf.validate(anyString())).thenReturn(List.of(InetAddress.getByName("192.0.2.10")));
        when(proxy.useFor(anyString(), anyBoolean())).thenReturn(false);
        probe = new PqcMailProbe(ssrf, proxy);
        probe.timeoutSeconds = 1;
        now = new AtomicLong(1_000_000L);
        probe.clock = now::get;
        probed = new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Map<String, Object> m) {
        return (List<Map<String, Object>>) m.get("mx_hosts");
    }

    @Test
    @DisplayName("İki MX de hibrit → PQ_HYBRID; satır başına karar, MX sırası korunur")
    void allHybrid() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("mx1.example.com", "mx2.example.com"), 2);
        probe.smtp = (a, sni, to) -> { probed.add(sni); return detail(PqKeyExchangeProbe.Result.SUPPORTED, null); };
        Map<String, Object> m = probe.probe("example.com", false, 60_000, null, null);
        assertThat(m.get("kind")).isEqualTo("mail");
        assertThat(m.get("host")).isEqualTo("example.com");
        assertThat(m.get("port")).isEqualTo(25);
        assertThat(m.get("status")).isEqualTo("ok");
        assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.PQ_HYBRID);
        assertThat(m.get("mail_failure")).isNull();
        assertThat(m.get("mx_measured")).isEqualTo(2);
        assertThat(m.get("mx_truncated")).isEqualTo(false);
        assertThat(rows(m)).extracting(r -> r.get("host")).containsExactly("mx1.example.com", "mx2.example.com");
        assertThat(rows(m).get(0).get("group")).isEqualTo("X25519MLKEM768");
        assertThat(probed).containsExactly("mx1.example.com", "mx2.example.com");
    }

    @Test
    @DisplayName("Biri hibrit biri klasik → PARTIAL; biri hibrit biri ölçülemedi → PARTIAL; hiç hibrit yok → CLASSIC_ONLY")
    void mixedVerdicts() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("a.example.com", "b.example.com"), 2);
        probe.smtp = (a, sni, to) -> sni.startsWith("a")
                ? detail(PqKeyExchangeProbe.Result.SUPPORTED, null) : detail(PqKeyExchangeProbe.Result.NOT_SUPPORTED, null);
        assertThat(probe.probe("example.com", false, 60_000, null, null).get("mail_verdict")).isEqualTo(PqcProtocols.PARTIAL);

        probe.smtp = (a, sni, to) -> sni.startsWith("a")
                ? detail(PqKeyExchangeProbe.Result.SUPPORTED, null) : detail(PqKeyExchangeProbe.Result.UNKNOWN, "STARTTLS");
        Map<String, Object> m = probe.probe("example.com", false, 60_000, null, null);
        assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.PARTIAL);
        assertThat(rows(m).get(1).get("failure")).isEqualTo("STARTTLS");

        probe.smtp = (a, sni, to) -> detail(PqKeyExchangeProbe.Result.NOT_SUPPORTED, null);
        assertThat(probe.probe("example.com", false, 60_000, null, null).get("mail_verdict")).isEqualTo(PqcProtocols.CLASSIC_ONLY);
    }

    @Test
    @DisplayName("Hiçbir MX ölçülemedi → UNKNOWN + MX_UNMEASURED (asla yeşil değil); bilinmeyen hata kodu ERROR olur")
    void nothingMeasured() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("a.example.com"), 1);
        probe.smtp = (a, sni, to) -> detail(PqKeyExchangeProbe.Result.UNKNOWN, "SOMETHING_NEW");
        Map<String, Object> m = probe.probe("example.com", false, 60_000, null, null);
        assertThat(m.get("status")).isEqualTo("error");
        assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(m.get("mail_failure")).isEqualTo(PqcProtocols.F_MX_UNMEASURED);
        assertThat(rows(m).get(0).get("failure")).isEqualTo(PqcProtocols.F_ERROR);
        // Sonda istisnası da ERROR
        probe.smtp = (a, sni, to) -> { throw new IllegalStateException("iç"); };
        assertThat(rows(probe.probe("example.com", false, 60_000, null, null)).get(0).get("failure")).isEqualTo(PqcProtocols.F_ERROR);
    }

    @Test
    @DisplayName("MX araması hataları: MX yok, null MX, alan adı yok, arama başarısız, istisna → satırsız UNKNOWN + kod")
    void lookupFailures() {
        probe.smtp = (a, sni, to) -> { throw new AssertionError("ölçülmemeli"); };
        for (String code : List.of(PqcProtocols.F_NO_MX, PqcProtocols.F_NULL_MX, PqcProtocols.F_NO_DOMAIN,
                PqcProtocols.F_MX_LOOKUP_FAILED)) {
            probe.resolver = (d, to) -> new PqcMailProbe.MxLookup(code, List.of(), 0);
            Map<String, Object> m = probe.probe("example.com", false, 60_000, null, null);
            assertThat(m.get("mail_verdict")).as(code).isEqualTo(PqcProtocols.UNKNOWN);
            assertThat(m.get("mail_failure")).as(code).isEqualTo(code);
            assertThat(rows(m)).as(code).isEmpty();
        }
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of(), 0);
        assertThat(probe.probe("example.com", false, 60_000, null, null).get("mail_failure")).isEqualTo(PqcProtocols.F_NO_MX);
        probe.resolver = (d, to) -> { throw new IllegalStateException("x"); };
        assertThat(probe.probe("example.com", false, 60_000, null, null).get("mail_failure")).isEqualTo(PqcProtocols.F_MX_LOOKUP_FAILED);
        probe.resolver = (d, to) -> null;
        assertThat(probe.probe("example.com", false, 60_000, null, null).get("mail_failure")).isEqualTo(PqcProtocols.F_MX_LOOKUP_FAILED);
    }

    @Test
    @DisplayName("Ek MX sunucusu ana bilgisayar sınırından düşülür: yuva kalmazsa HOST_LIMIT, ilk MX daima ölçülür")
    void extraMxUseTheHostCap() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("a.example.com", "b.example.com", "c.example.com"), 3);
        probe.smtp = (a, sni, to) -> { probed.add(sni); return detail(PqKeyExchangeProbe.Result.SUPPORTED, null); };
        AtomicInteger pool = new AtomicInteger(1);
        Map<String, Object> m = probe.probe("example.com", false, 60_000, () -> PqcBulkScanService.takeSlot(pool), null);
        assertThat(probed).containsExactly("a.example.com", "b.example.com");
        assertThat(rows(m).get(2).get("not_scanned")).isEqualTo(PqcProtocols.F_HOST_LIMIT);
        assertThat(rows(m).get(2).get("verdict")).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.PARTIAL);
        assertThat(pool.get()).isZero();
    }

    @Test
    @DisplayName("Süre: kalan bütçe 2 × zaman aşımı + 0,5 sn'yi karşılamıyorsa MX başlamaz (TIME); durdurma sinyali de TIME")
    void timeBudgetAndStop() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("a.example.com", "b.example.com"), 2);
        probe.smtp = (a, sni, to) -> { probed.add(sni); now.addAndGet(2_000); return detail(PqKeyExchangeProbe.Result.SUPPORTED, null); };
        // zaman aşımı 1 sn → her MX ≥ 2,5 sn ister; 4 sn bütçe: ilki başlar, ikincisi başlamaz
        Map<String, Object> m = probe.probe("example.com", false, 4_000, null, null);
        assertThat(probed).containsExactly("a.example.com");
        assertThat(rows(m).get(1).get("not_scanned")).isEqualTo(PqcProtocols.F_TIME);
        probed.clear();
        Map<String, Object> stopped = probe.probe("example.com", false, 60_000, null, () -> true);
        assertThat(probed).isEmpty();
        assertThat(stopped.get("mail_verdict")).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(rows(stopped)).allSatisfy(r -> assertThat(r.get("not_scanned")).isEqualTo(PqcProtocols.F_TIME));
    }

    @Test
    @DisplayName("Her MX ayrı SSRF denetimi: engelli → BLOCKED, çözülemeyen → DNS; vekil isteyen kayıt → PROXY (SMTP vekilden gitmez)")
    void ssrfAndProxyPerHost() throws Exception {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("blocked.example.com", "gone.example.com", "ok.example.com"), 3);
        when(ssrf.validate(eq("blocked.example.com"))).thenThrow(new SsrfGuard.BlockedException("iç ağ"));
        when(ssrf.validate(eq("gone.example.com"))).thenThrow(new SsrfGuard.UnresolvableHostException("yok"));
        probe.smtp = (a, sni, to) -> { probed.add(sni); return detail(PqKeyExchangeProbe.Result.NOT_SUPPORTED, null); };
        Map<String, Object> m = probe.probe("example.com", false, 60_000, null, null);
        assertThat(rows(m)).extracting(r -> r.get("failure")).containsExactly(PqcProtocols.F_BLOCKED, PqcProtocols.F_DNS, null);
        assertThat(probed).containsExactly("ok.example.com");
        assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.CLASSIC_ONLY);

        when(proxy.useFor(anyString(), anyBoolean())).thenReturn(true);
        probed.clear();
        Map<String, Object> viaProxy = probe.probe("example.com", true, 60_000, null, null);
        assertThat(probed).isEmpty();
        assertThat(rows(viaProxy)).extracting(r -> r.get("failure")).containsOnly(PqcProtocols.F_PROXY);
    }

    @Test
    @DisplayName("MX adları: null MX, geçersiz adlar atlanır, tekrar bir kez, ≤ 10 tutulur ama toplam sayılır, IDN ASCII'ye")
    void fromNames() {
        assertThat(PqcMailProbe.fromNames(List.of()).status()).isEqualTo(PqcProtocols.F_NO_MX);
        assertThat(PqcMailProbe.fromNames(List.of(".")).status()).isEqualTo(PqcProtocols.F_NULL_MX);
        assertThat(PqcMailProbe.fromNames(List.of("-bad-.example.com")).status()).isEqualTo(PqcProtocols.F_NO_MX);
        PqcMailProbe.MxLookup idn = PqcMailProbe.fromNames(List.of("posta.münchen.de.", "MX1.Example.com", "mx1.example.com"));
        assertThat(idn.hosts()).containsExactly("posta.xn--mnchen-3ya.de", "mx1.example.com");
        assertThat(idn.total()).isEqualTo(2);
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 15; i++) many.add("mx" + i + ".example.com");
        many.add("mx0.example.com");
        PqcMailProbe.MxLookup capped = PqcMailProbe.fromNames(many);
        assertThat(capped.hosts()).hasSize(PqcMailProbe.MAX_MX);
        assertThat(capped.total()).isEqualTo(15);
    }

    @Test
    @DisplayName("Kesilen MX listesi mx_truncated ile söylenir")
    void truncatedFlag() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("a.example.com"), 12);
        probe.smtp = (a, sni, to) -> detail(PqKeyExchangeProbe.Result.SUPPORTED, null);
        Map<String, Object> m = probe.probe("example.com", false, 60_000, null, null);
        assertThat(m.get("mx_truncated")).isEqualTo(true);
        assertThat(m.get("mx_total")).isEqualTo(12);
    }

    @Test
    @DisplayName("Toplu karar tablosu")
    void aggregate() {
        assertThat(PqcMailProbe.aggregate(2, 0, 0)).isEqualTo(PqcProtocols.PQ_HYBRID);
        assertThat(PqcMailProbe.aggregate(1, 1, 0)).isEqualTo(PqcProtocols.PARTIAL);
        assertThat(PqcMailProbe.aggregate(1, 0, 1)).isEqualTo(PqcProtocols.PARTIAL);
        assertThat(PqcMailProbe.aggregate(0, 2, 1)).isEqualTo(PqcProtocols.CLASSIC_ONLY);
        assertThat(PqcMailProbe.aggregate(0, 0, 3)).isEqualTo(PqcProtocols.UNKNOWN);
        assertThat(PqcMailProbe.aggregate(0, 0, 0)).isEqualTo(PqcProtocols.UNKNOWN);
    }

    @Test
    @DisplayName("10'dan çok MX: ölçülmeyen MX'ler bilinmeyen sayılır — 11 MX'in ilk 10'u hibrit → PARTIAL (asla PQ_HYBRID)")
    void unlistedMxCountAsUnknown() {
        List<String> ten = new ArrayList<>();
        for (int i = 1; i <= 10; i++) ten.add("mx" + i + ".example.com");
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", ten, 11);
        probe.smtp = (a, sni, to) -> { probed.add(sni); return detail(PqKeyExchangeProbe.Result.SUPPORTED, null); };
        Map<String, Object> m = probe.probe("example.com", false, 600_000, null, null);
        assertThat(probed).hasSize(10);
        assertThat(m.get("mail_verdict")).isEqualTo(PqcProtocols.PARTIAL);
        assertThat(m.get("mx_measured")).isEqualTo(10);
        assertThat(m.get("mx_truncated")).isEqualTo(true);
        assertThat(m.get("status")).isEqualTo("ok");
        // tam 10 MX (kesilmemiş) hepsi hibrit → PQ_HYBRID kalır
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", ten, 10);
        assertThat(probe.probe("example.com", false, 600_000, null, null).get("mail_verdict")).isEqualTo(PqcProtocols.PQ_HYBRID);
    }

    @Test
    @DisplayName("Atlanan ilk MX yuva harcamaz: ilk MX durdurulursa ikincisi girdinin kendi yuvasıyla, ancak üçüncüsü yuva ister")
    void skippedFirstMxDoesNotConsumeTheOwnSlot() {
        probe.resolver = (d, to) -> new PqcMailProbe.MxLookup("OK", List.of("a.example.com", "b.example.com", "c.example.com"), 3);
        probe.smtp = (a, sni, to) -> { probed.add(sni); return detail(PqKeyExchangeProbe.Result.SUPPORTED, null); };
        AtomicInteger stops = new AtomicInteger();
        AtomicInteger grants = new AtomicInteger();
        Map<String, Object> m = probe.probe("example.com", false, 60_000,
                () -> { grants.incrementAndGet(); return true; }, () -> stops.getAndIncrement() == 0);
        assertThat(rows(m).get(0).get("not_scanned")).isEqualTo(PqcProtocols.F_TIME);
        assertThat(probed).containsExactly("b.example.com", "c.example.com");
        assertThat(grants.get()).isEqualTo(1);
    }

    static org.xbill.DNS.Message mxAnswer(String... targets) throws Exception {
        org.xbill.DNS.Message resp = new org.xbill.DNS.Message();
        resp.getHeader().setRcode(org.xbill.DNS.Rcode.NOERROR);
        int pri = 10;
        for (String t : targets) {
            resp.addRecord(new org.xbill.DNS.MXRecord(org.xbill.DNS.Name.fromString("example.com."), org.xbill.DNS.DClass.IN,
                    300, pri, org.xbill.DNS.Name.fromString(t)), org.xbill.DNS.Section.ANSWER);
            pri += 10;
        }
        return resp;
    }

    @Test
    @DisplayName("MX araması her çağrıda KENDİ çözümleyicisini kurar; sunucu başı süre uygulama ayarından, çağrı sınırının yarısını aşmaz")
    void resolverIsPerCallWithAppTimeout() throws Exception {
        List<org.xbill.DNS.Resolver> made = new ArrayList<>();
        List<java.time.Duration> timeouts = new ArrayList<>();
        org.xbill.DNS.Message answer = mxAnswer("mx2.example.com.", "mx1.example.com.");
        probe.resolverFactory = t -> {
            org.xbill.DNS.Resolver r = mock(org.xbill.DNS.Resolver.class);
            when(r.sendAsync(org.mockito.ArgumentMatchers.any(org.xbill.DNS.Message.class)))
                    .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(answer));
            made.add(r);
            timeouts.add(t);
            return r;
        };
        // ayar yok → 2 sn (8 sn sınırın yarısını aşmaz)
        PqcMailProbe.MxLookup a = probe.dnsLookup("example.com", 8_000);
        assertThat(a.status()).isEqualTo("OK");
        assertThat(a.hosts()).containsExactly("mx2.example.com", "mx1.example.com");
        com.sitemonitor.service.AppSettingsService settings = mock(com.sitemonitor.service.AppSettingsService.class);
        when(settings.getInt(eq("site.monitor.dns.query-timeout-ms"), org.mockito.ArgumentMatchers.anyInt())).thenReturn(3_000);
        probe.setAppSettings(settings);
        probe.dnsLookup("example.com", 8_000);
        probe.dnsLookup("example.com", 2_000);
        assertThat(made).hasSize(3);
        assertThat(made.get(0)).isNotSameAs(made.get(1));
        assertThat(made.get(1)).isNotSameAs(made.get(2));
        assertThat(timeouts).containsExactly(java.time.Duration.ofMillis(2_000), java.time.Duration.ofMillis(3_000),
                java.time.Duration.ofMillis(1_000));
        // hiç yanıt vermeyen çözümleyici: bekleme çağrının sınırıyla kesilir
        probe.resolverFactory = t -> {
            org.xbill.DNS.Resolver r = mock(org.xbill.DNS.Resolver.class);
            when(r.sendAsync(org.mockito.ArgumentMatchers.any(org.xbill.DNS.Message.class)))
                    .thenReturn(new java.util.concurrent.CompletableFuture<>());
            return r;
        };
        long t0 = System.nanoTime();
        assertThat(probe.dnsLookup("example.com", 500).status()).isEqualTo(PqcProtocols.F_MX_LOOKUP_FAILED);
        assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(5_000);
        // kurulamayan çözümleyici → arama başarısız (istisna sızmaz)
        probe.resolverFactory = t -> { throw new java.net.UnknownHostException("yapılandırma yok"); };
        assertThat(probe.dnsLookup("example.com", 500).status()).isEqualTo(PqcProtocols.F_MX_LOOKUP_FAILED);
    }

    @Test
    @DisplayName("Sunucu başı süre: ayar, en az 500 ms, çağrı sınırının yarısını aşmaz")
    void perServerTimeoutRule() {
        assertThat(PqcMailProbe.perServerTimeoutMs(2_000, 8_000)).isEqualTo(2_000);
        assertThat(PqcMailProbe.perServerTimeoutMs(6_000, 8_000)).isEqualTo(4_000);
        assertThat(PqcMailProbe.perServerTimeoutMs(100, 8_000)).isEqualTo(500);
        assertThat(PqcMailProbe.perServerTimeoutMs(2_000, 600)).isEqualTo(500);
        assertThat(PqcMailProbe.perServerTimeoutMs(-5, 500)).isEqualTo(500);
    }
}
