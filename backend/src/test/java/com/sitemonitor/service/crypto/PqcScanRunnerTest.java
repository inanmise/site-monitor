package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Sınırlı paralel ölçüm koşucusu (paket B): eşzamanlılık tavanı, ana bilgisayar başına tavan ({@code timeout} yazılır),
 * bütün iş süresi ve durdurma sorusu — hiçbiri sonsuz beklemez; sonuçlar çağıranın iş parçacığında.
 */
class PqcScanRunnerTest {

    private static List<PqcScanRunner.Target> targets(int n) {
        List<PqcScanRunner.Target> t = new ArrayList<>();
        for (int i = 0; i < n; i++) t.add(new PqcScanRunner.Target(i, "h" + i + ".example.com", 443, false));
        return t;
    }

    @Test
    @DisplayName("hepsi ölçülür; eşzamanlılık tavanı aşılmaz; sonuçlar çağıranın iş parçacığında")
    void completeWithinConcurrency() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<String> sinkThreads = Collections.synchronizedList(new ArrayList<>());
        Thread caller = Thread.currentThread();
        PqcScanRunner.End end = PqcScanRunner.run(targets(20), 3, System.currentTimeMillis() + 10_000, 5_000, () -> false,
                t -> {
                    peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    inFlight.decrementAndGet();
                    return Map.of("host", t.host(), "status", "ok");
                },
                (t, r) -> sinkThreads.add(Thread.currentThread() == caller ? "caller" : "other"),
                System::currentTimeMillis);
        assertThat(end).isEqualTo(PqcScanRunner.End.COMPLETE);
        assertThat(sinkThreads).hasSize(20).containsOnly("caller");
        assertThat(peak.get()).isLessThanOrEqualTo(3);
    }

    @Test
    @DisplayName("ana bilgisayar tavanı: takılan ölçüm kesilir, 'timeout' yazılır; diğerleri devam eder")
    void hostCap() {
        List<Map<String, Object>> got = Collections.synchronizedList(new ArrayList<>());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            PqcScanRunner.End end = PqcScanRunner.run(targets(3), 3, System.currentTimeMillis() + 10_000, 400, () -> false,
                    t -> {
                        if (t.index() == 1) {
                            try { Thread.sleep(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                        return Map.of("host", t.host(), "status", "ok");
                    }, (t, r) -> got.add(r), System::currentTimeMillis);
            assertThat(end).isEqualTo(PqcScanRunner.End.COMPLETE);
        });
        assertThat(got).hasSize(3);
        assertThat(got).filteredOn(r -> "timeout".equals(r.get("status"))).singleElement()
                .satisfies(r -> {
                    assertThat(r.get("host")).isEqualTo("h1.example.com");
                    assertThat(r.get("level")).isEqualTo("UNKNOWN");
                    assertThat(r.get("reason")).isEqualTo("host_cap");
                });
    }

    @Test
    @DisplayName("kesintiye kulak asmayan (soket) ölçüm kesildikten sonra dönene dek yeni ana bilgisayar başlamaz")
    void abandonedProbeHoldsItsSlot() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<Map<String, Object>> got = Collections.synchronizedList(new ArrayList<>());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            PqcScanRunner.End end = PqcScanRunner.run(targets(3), 1, System.currentTimeMillis() + 8_000, 300, () -> false,
                    t -> {
                        peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                        try {
                            if (t.index() == 0) {
                                // kesintiyi yutar: soket okuması gibi tavandan sonra 900 ms daha sürer
                                long until = System.currentTimeMillis() + 1_200;
                                while (System.currentTimeMillis() < until) {
                                    try { Thread.sleep(50); } catch (InterruptedException ignored) { /* yutulur */ }
                                }
                            }
                            return Map.of("host", t.host(), "status", "ok");
                        } finally {
                            inFlight.decrementAndGet();
                        }
                    }, (t, r) -> got.add(r), System::currentTimeMillis);
            assertThat(end).isEqualTo(PqcScanRunner.End.COMPLETE);
        });
        assertThat(peak.get()).isEqualTo(1);
        assertThat(got).hasSize(3);
        assertThat(got).filteredOn(r -> "timeout".equals(r.get("status"))).singleElement()
                .satisfies(r -> assertThat(r.get("host")).isEqualTo("h0.example.com"));
    }

    @Test
    @DisplayName("bütün iş süresi dolunca DEADLINE; durdurma sorusu true olunca STOPPED — ikisi de bekletmez")
    void deadlineAndStop() {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            PqcScanRunner.End end = PqcScanRunner.run(targets(5), 2, System.currentTimeMillis() + 300, 60_000, () -> false,
                    t -> {
                        try { Thread.sleep(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return Map.of();
                    }, (t, r) -> { }, System::currentTimeMillis);
            assertThat(end).isEqualTo(PqcScanRunner.End.DEADLINE);
            AtomicInteger asks = new AtomicInteger();
            end = PqcScanRunner.run(targets(5), 2, System.currentTimeMillis() + 60_000, 60_000, () -> asks.incrementAndGet() > 2,
                    t -> {
                        try { Thread.sleep(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return Map.of();
                    }, (t, r) -> { }, System::currentTimeMillis);
            assertThat(end).isEqualTo(PqcScanRunner.End.STOPPED);
        });
        assertThat(PqcScanRunner.run(List.of(), 2, 0, 0, () -> true, t -> Map.of(), (t, r) -> { }, System::currentTimeMillis))
                .isEqualTo(PqcScanRunner.End.COMPLETE);
    }

    @Test
    @DisplayName("ölçüm istisnası 'error / probe_failed' olur, koşu sürer")
    void probeExceptionIsAResult() {
        List<Map<String, Object>> got = new ArrayList<>();
        PqcScanRunner.run(targets(2), 2, System.currentTimeMillis() + 5_000, 5_000, () -> false,
                t -> { if (t.index() == 0) throw new IllegalStateException("x"); return Map.of("status", "ok"); },
                (t, r) -> got.add(r), System::currentTimeMillis);
        assertThat(got).hasSize(2).anySatisfy(r -> assertThat(r.get("reason")).isEqualTo("probe_failed"));
    }

    @Test
    @DisplayName("compact: denetleyici haritası → seviye + sabit alanlar; hata satırı UNKNOWN, bilinmeyen null kalır")
    void compactProbe() {
        Map<String, Object> ok = PqcHostProbe.compact("a.example.com", 443, Map.of("status", "valid", "tls13_supported", true,
                "pq_key_exchange", "SUPPORTED", "chrome_p256_ca", "AFFECTED", "chrome_p256_ca_subjects", List.of("CN=Root"),
                "public_key_algorithm", "EC", "public_key_size", 256, "days_remaining", 40));
        assertThat(ok).containsEntry("status", "ok").containsEntry("level", "CRITICAL").containsEntry("days_remaining", 40)
                .containsEntry("ca_subjects", List.of("CN=Root")).containsEntry("error", null);
        Map<String, Object> err = PqcHostProbe.compact("b.example.com", 443, Map.of("status", "error", "error", "Connection refused",
                "error_class", "NETWORK"));
        assertThat(err).containsEntry("status", "error").containsEntry("level", "UNKNOWN")
                .containsEntry("error_class", "NETWORK").containsEntry("cert_status", null).containsEntry("tls13", null);
    }
}
