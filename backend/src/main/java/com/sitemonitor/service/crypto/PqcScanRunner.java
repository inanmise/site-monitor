package com.sitemonitor.service.crypto;

import lombok.extern.slf4j.Slf4j;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Sınırlı paralel ana bilgisayar ölçümü (2026-12-11, kuantum geçişi paket B) — toplu tarama ve tedarikçi listesinin günlük
 * işi aynı koşucuyu kullanır. Her çağrı KENDİ küçük havuzunu açar (daemon {@code pqc-scan-N}, en çok
 * {@code concurrency} iş parçacığı) ve sonunda {@code shutdownNow} ile kapatır — paylaşılan {@code certCheckExecutor}
 * (izleme taramaları) hiç kullanılmaz.
 *
 * <p>Sınırlar (sonsuz bekleme yok): bütün iş için {@code deadlineMs} (mutlak, saat ölçüsünde), ana bilgisayar başına
 * {@code hostCapMs} (aşan ölçüm kesilir, {@code timeout} yazılır), bekleme 250 ms dilimlerle. {@code stop} her dilimde
 * sorulur (iptal / kapanış / nabız kaybı); döndüğü an koşan ölçümler kesilir, başlamamışlar başlatılmaz. Sonuçlar
 * ÇAĞIRANIN iş parçacığında {@code sink}'e verilir (veritabanı yazımı tek iş parçacığında).
 */
@Slf4j
public final class PqcScanRunner {

    /**
     * @param kind {@link PqcHostList#KIND_TLS} / {@link PqcHostList#KIND_SSH} / {@link PqcHostList#KIND_MAIL} (paket K-B);
     *             null = TLS (eski çağıranlar)
     */
    public record Target(int index, String host, int port, boolean useProxy, String kind) {
        public Target(int index, String host, int port, boolean useProxy) {
            this(index, host, port, useProxy, PqcHostList.KIND_TLS);
        }
    }

    /** Ölçülemeyen hedefin türüne uygun boş sonucu (TLS → seviye alanları, SSH / e-posta → protokol alanları). */
    static Map<String, Object> unmeasured(Target t, String status, String reason) {
        return PqcProtocols.isProtocol(t.kind())
                ? PqcProtocols.unmeasured(t.kind(), t.host(), t.port(), status, reason)
                : PqcHostProbe.unmeasured(t.host(), t.port(), status, reason);
    }

    @FunctionalInterface
    public interface Probe { Map<String, Object> run(Target t); }

    @FunctionalInterface
    public interface Sink { void accept(Target t, Map<String, Object> result); }

    /** Koşunun bitiş nedeni: hepsi ölçüldü / süre doldu / durduruldu. */
    public enum End { COMPLETE, DEADLINE, STOPPED }

    static final long POLL_MS = 250L;
    private static final AtomicInteger THREADS = new AtomicInteger();

    private PqcScanRunner() {}

    public static End run(List<Target> targets, int concurrency, long deadlineMs, long hostCapMs,
                          BooleanSupplier stop, Probe probe, Sink sink, LongSupplier clock) {
        if (targets == null || targets.isEmpty()) return End.COMPLETE;
        int par = Math.max(1, Math.min(concurrency, 16));
        ThreadFactory tf = r -> {
            Thread th = new Thread(r, "pqc-scan-" + THREADS.incrementAndGet());
            th.setDaemon(true);
            return th;
        };
        ExecutorService exec = Executors.newFixedThreadPool(par, tf);
        ExecutorCompletionService<Map<String, Object>> cs = new ExecutorCompletionService<>(exec);
        Map<Future<Map<String, Object>>, Target> running = new IdentityHashMap<>();
        // Ölçümün GERÇEKTEN başladığı an (kuyrukta bekleme tavana sayılmaz); iş parçacığı yazar, koordinatör okur
        Map<Integer, Long> started = new ConcurrentHashMap<>();
        // İş parçacığı tutan ölçümler (kesilmiş ama soket işlemi henüz dönmemiş olanlar DAHİL) + kuyrukta bekleyenler:
        // toplam `par`'ı aşarsa yeni ana bilgisayar başlatılmaz (inceleme 2026-12-12 — cancel(true) soketi hemen kapatmaz)
        AtomicInteger active = new AtomicInteger();
        Set<Integer> queued = ConcurrentHashMap.newKeySet();
        int next = 0;
        End end = End.COMPLETE;
        try {
            while (next < targets.size() || !running.isEmpty()) {
                if (stop != null && stop.getAsBoolean()) { end = End.STOPPED; break; }
                long now = clock.getAsLong();
                if (now >= deadlineMs) { end = End.DEADLINE; break; }
                while (active.get() + queued.size() < par && next < targets.size()) {
                    Target t = targets.get(next++);
                    queued.add(t.index());
                    try {
                        Future<Map<String, Object>> f = cs.submit(() -> {
                            active.incrementAndGet();
                            queued.remove(t.index());
                            started.put(t.index(), clock.getAsLong());
                            try {
                                return probe.run(t);
                            } finally {
                                active.decrementAndGet();
                            }
                        });
                        running.put(f, t);
                    } catch (RejectedExecutionException e) {
                        queued.remove(t.index());
                        sink.accept(t, unmeasured(t, "not_scanned", "rejected"));
                    }
                }
                Future<Map<String, Object>> done;
                try {
                    done = cs.poll(POLL_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    end = End.STOPPED;
                    break;
                }
                if (done != null) {
                    Target t = running.remove(done);
                    if (t != null) started.remove(t.index());
                    if (t != null && !done.isCancelled()) {
                        Map<String, Object> res;
                        try {
                            res = done.get();
                        } catch (ExecutionException | InterruptedException e) {
                            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                            res = unmeasured(t, "error", "probe_failed");
                        }
                        sink.accept(t, res);
                    }
                }
                // ana bilgisayar başına tavan: aşan ölçüm kesilir
                long after = clock.getAsLong();
                // IdentityHashMap girdisi it.remove() sonrası okunamaz — anahtar / değer ÖNCE alınır
                for (var it = running.entrySet().iterator(); it.hasNext(); ) {
                    var e = it.next();
                    Future<Map<String, Object>> f = e.getKey();
                    Target t = e.getValue();
                    Long st = started.get(t.index());
                    if (st != null && after - st >= hostCapMs) {
                        f.cancel(true);
                        started.remove(t.index());
                        it.remove();
                        sink.accept(t, unmeasured(t, "timeout", "host_cap"));
                    }
                }
            }
        } finally {
            for (Future<Map<String, Object>> f : running.keySet()) f.cancel(true);
            exec.shutdownNow();
        }
        return end;
    }
}
