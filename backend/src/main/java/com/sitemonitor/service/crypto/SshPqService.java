package com.sitemonitor.service.crypto;

import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SsrfGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * SSH kuantum anahtar değişimi denetimi (2026-12-24, kuantum geçişi paket K-B) — toplu tarama, tedarikçi listesi ve
 * port izlemesinin "SSH kuantum denetimi" düğmesi aynı yolu kullanır. Hiçbir şey YAZMAZ; PQC sertifika seviyesini
 * değiştirmez; alarm üretmez.
 *
 * <p>Hedef {@link SsrfGuard} ile doğrulanır ve DOĞRULANAN ilk adrese bağlanılır. SSH asla HTTP vekili üzerinden gönderilmez:
 * kayıt vekil istiyorsa (vekil açık ve hedef NO_PROXY dışında) ölçülmez, {@link PqcProtocols#F_PROXY} döner.
 *
 * <p>Elle denetim (port izlemesi düğmesi) sınırları — yük sınırı, pod belleği: kişi başına dakikada
 * {@value #MANUAL_PER_MINUTE}, pod başına aynı anda {@value #MANUAL_POD_SLOTS}; istek iş parçacığı ölçümü kendi küçük
 * havuzunda en çok {@code 2 × zaman aşımı + 10 sn} bekler (DNS çözümlemesi dahil).
 */
@Slf4j
@Service
public class SshPqService {

    public static final int MANUAL_PER_MINUTE = 6;
    public static final int MANUAL_POD_SLOTS = 4;
    static final int MAX_LIMITER_KEYS = 1_000;
    static final long MINUTE_MS = 60_000L;

    /** Deneme başına zaman aşımı (sn) — toplu taramayla aynı anahtar. */
    @Value("${site.monitor.pqc.scan.timeout-seconds:8}")
    int timeoutSeconds = 8;

    private final SsrfGuard ssrf;
    private final ProxySettings proxy;
    LongSupplier clock = System::currentTimeMillis;
    private final Map<String, Deque<Long>> perUser = new LinkedHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger threads = new AtomicInteger();
    private final ThreadPoolExecutor manualPool = new ThreadPoolExecutor(0, MANUAL_POD_SLOTS, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "pqc-ssh-manual-" + threads.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
    volatile boolean closing;

    public SshPqService(SsrfGuard ssrf, ProxySettings proxy) {
        this.ssrf = ssrf;
        this.proxy = proxy;
    }

    int timeoutMs() {
        return Math.max(1, Math.min(timeoutSeconds, 60)) * 1000;
    }

    /** Ölçüm (çağıran iş parçacığında; toplu tarama / günlük iş koşucusu tavanı keser). */
    public Map<String, Object> probe(String host, int port, boolean useProxy) {
        long started = clock.getAsLong();
        if (proxy != null && proxy.useFor(host, useProxy)) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_PROXY);
        }
        InetAddress addr;
        try {
            List<InetAddress> addrs = ssrf.validate(host);
            if (addrs == null || addrs.isEmpty()) return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_DNS);
            addr = addrs.get(0);
        } catch (SsrfGuard.UnresolvableHostException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_DNS);
        } catch (SsrfGuard.BlockedException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_BLOCKED);
        }
        InetAddress target = addr;
        SshKexProbe.Result r;
        try {
            r = SshKexProbe.probe((to, onSocket) -> {
                Socket s = new Socket();
                onSocket.accept(s);
                s.connect(new InetSocketAddress(target, port), to);
                return s;
            }, timeoutMs());
        } catch (RuntimeException e) {
            log.debug("SSH kuantum denetimi beklenmeyen hata ({}:{}): {}", SecretMask.logUrl(host), port, e.getClass().getSimpleName());
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        }
        return toMap(host, port, r, clock.getAsLong() - started);
    }

    /** SAF: sondanın sonucu → sabit alanlı harita. */
    static Map<String, Object> toMap(String host, int port, SshKexProbe.Result r, long elapsedMs) {
        Map<String, Object> m = PqcProtocols.unmeasured(PqcHostList.KIND_SSH, host, port, r.failure() == null ? "ok" : "error", null);
        m.remove("reason");
        m.put("ssh_verdict", r.verdict());
        m.put("ssh_failure", r.failure());
        m.put("software", r.software());
        m.put("proto_version", r.protoVersion());
        m.put("kex", cap(r.kex(), 30));
        m.put("pq_kex", cap(r.pqKex(), 10));
        m.put("host_keys", cap(r.hostKeys(), 20));
        m.put("weak", cap(r.weak(), 20));
        m.put("via", "direct");
        m.put("elapsed_ms", Math.max(0, elapsedMs));
        return m;
    }

    private static List<String> cap(List<String> l, int max) {
        if (l == null) return List.of();
        return l.size() <= max ? l : List.copyOf(l.subList(0, max));
    }

    // ── Elle denetim (port izlemesi) ─────────────────────────────────────────────────────────────────────────────

    public enum Gate { OK, RATE_LIMITED, BUSY, CLOSING }

    /** Kişi sınırı + pod yuvası. {@link Gate#OK} dönerse çağıran {@link #release()} ETMELİ. */
    public Gate acquire(String user) {
        if (closing) return Gate.CLOSING;
        String key = user == null ? "?" : user;
        long now = clock.getAsLong();
        synchronized (perUser) {
            Deque<Long> d = perUser.get(key);
            if (d != null) while (!d.isEmpty() && now - d.peekFirst() >= MINUTE_MS) d.pollFirst();
            if (d != null && d.size() >= MANUAL_PER_MINUTE) return Gate.RATE_LIMITED;
            if (inFlight.incrementAndGet() > MANUAL_POD_SLOTS) {
                inFlight.decrementAndGet();
                return Gate.BUSY;
            }
            if (d == null) {
                if (perUser.size() >= MAX_LIMITER_KEYS) prune(now);
                if (perUser.size() >= MAX_LIMITER_KEYS) {
                    inFlight.decrementAndGet();
                    return Gate.BUSY;
                }
                d = new ArrayDeque<>();
                perUser.put(key, d);
            }
            d.addLast(now);
            return Gate.OK;
        }
    }

    public void release() {
        inFlight.updateAndGet(v -> Math.max(0, v - 1));
    }

    /** Kişinin bir sonraki denemeye kalan saniyesi (en az 1). */
    public long retryAfterSeconds(String user) {
        long now = clock.getAsLong();
        synchronized (perUser) {
            Deque<Long> d = perUser.get(user == null ? "?" : user);
            if (d == null || d.isEmpty()) return 1;
            return Math.max(1, (MINUTE_MS - (now - d.peekFirst()) + 999) / 1000);
        }
    }

    private void prune(long now) {
        perUser.values().removeIf(d -> {
            while (!d.isEmpty() && now - d.peekFirst() >= MINUTE_MS) d.pollFirst();
            return d.isEmpty();
        });
    }

    /** Elle ölçüm: kendi havuzunda, en çok {@code 2 × zaman aşımı + 10 sn}; süre dolarsa {@link PqcProtocols#F_TIMEOUT}. */
    public Map<String, Object> probeManual(String host, int port, boolean useProxy) {
        Future<Map<String, Object>> f;
        try {
            f = manualPool.submit(() -> probe(host, port, useProxy));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        }
        try {
            return f.get(2L * timeoutMs() + 10_000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_TIMEOUT);
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        } catch (java.util.concurrent.ExecutionException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
        manualPool.shutdownNow();
    }
}
