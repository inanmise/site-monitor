package com.sitemonitor.service.crypto;

import com.sitemonitor.service.NetworkResolver;
import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SsrfGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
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
 * <p>Hedef {@link SsrfGuard} ile doğrulanır; DOĞRULANAN adresler sırayla denenir ({@link NetworkResolver#connectFirstReachable}
 * kuralı: en çok {@value NetworkResolver#MAX_A_ATTEMPTS} adres, birden çok adreste deneme başına en çok
 * {@value NetworkResolver#CONNECT_CAP_MS} ms; toplam süre sondanın {@code 2 × zaman aşımı} bekçisini aşmaz). SSH asla HTTP
 * vekili üzerinden gönderilmez: kayıt vekil istiyorsa ölçülmez, {@link PqcProtocols#F_PROXY} döner. Liste yolları
 * (toplu tarama, tedarikçi listesi) kaydın {@code use_proxy} bayrağıyla {@link ProxySettings#useFor} kuralını; port
 * izlemesi kendi vekil kararını ({@code PortCheckerService.proxyDecision}) ve IP sürümünü (v4 / v6 / auto) verir.
 *
 * <p>Elle denetim (port izlemesi düğmesi) sınırları — yük sınırı, pod belleği: kişi başına dakikada
 * {@value #MANUAL_PER_MINUTE}, pod başına aynı anda {@value #MANUAL_POD_SLOTS}; istek iş parçacığı ölçümü kendi küçük
 * havuzunda en çok {@code 2 × zaman aşımı + 10 sn} bekler (DNS çözümlemesi dahil). Pod yuvası ölçüm iş parçacığı GERÇEKTEN
 * bitince bırakılır (zaman aşımında istek döner ama kesilemeyen DNS sürerken yuva dolu kalır); havuz reddederse
 * {@link BusyException}.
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
    /** Havuz tavanı yuvanın iki katı: yuvayı bırakıp henüz boşa çıkmamış iş parçacığı yeni işi reddettirmesin. */
    private final ThreadPoolExecutor manualPool = new ThreadPoolExecutor(0, 2 * MANUAL_POD_SLOTS, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "pqc-ssh-manual-" + threads.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
    volatile boolean closing;
    /** İstek iş parçacığının sonda bekçisinin ötesinde beklediği pay (testler kısaltır). */
    long manualGraceMs = 10_000L;
    /** Bağlantı kurucu (testler sahte verir); her soket {@code onSocket} ile bekçiye verilir. */
    Connector connector = SshPqService::connectSocket;

    /** Tek adrese TCP bağlantısı. */
    @FunctionalInterface
    interface Connector {
        Socket connect(InetAddress addr, int port, int timeoutMs, java.util.function.Consumer<Socket> onSocket) throws IOException;
    }

    /** Havuz elle ölçümü kabul etmedi (yuva dolu) — denetleyici 429 {@code PQC_SSH_BUSY} döner. */
    public static final class BusyException extends RuntimeException {
        public BusyException() {
            super("pqc ssh manual pool busy", null, false, false);
        }
    }

    public SshPqService(SsrfGuard ssrf, ProxySettings proxy) {
        this.ssrf = ssrf;
        this.proxy = proxy;
    }

    int timeoutMs() {
        return Math.max(1, Math.min(timeoutSeconds, 60)) * 1000;
    }

    /** Ölçüm (çağıran iş parçacığında; toplu tarama / günlük iş koşucusu tavanı keser). Vekil kararı kaydın bayrağından. */
    public Map<String, Object> probe(String host, int port, boolean useProxy) {
        return measure(host, port, proxy != null && proxy.useFor(host, useProxy), null);
    }

    /**
     * Ölçüm; vekil kararını çağıran verir ({@code viaProxy} → bağlanmadan {@link PqcProtocols#F_PROXY}), adresler IP
     * sürümüne göre süzülür ({@link #familyFilter}).
     */
    Map<String, Object> measure(String host, int port, boolean viaProxy, String ipVersion) {
        long started = clock.getAsLong();
        if (viaProxy) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_PROXY);
        }
        List<InetAddress> addrs;
        try {
            addrs = ssrf.validate(host);
            if (addrs == null || addrs.isEmpty()) return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_DNS);
        } catch (SsrfGuard.UnresolvableHostException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_DNS);
        } catch (SsrfGuard.BlockedException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_BLOCKED);
        }
        List<InetAddress> family = familyFilter(addrs, ipVersion);
        if (family.isEmpty()) return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_DNS);
        SshKexProbe.Result r;
        try {
            int to = timeoutMs();
            r = SshKexProbe.probe(opener(family, port, connector, 2L * Math.max(250, to)), to);
        } catch (RuntimeException e) {
            log.debug("SSH kuantum denetimi beklenmeyen hata ({}:{}): {}", SecretMask.logUrl(host), port, e.getClass().getSimpleName());
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        }
        return toMap(host, port, r, clock.getAsLong() - started);
    }

    /**
     * SAF: IP ailesi süzgeci (port denetiminin kuralı): {@code v4} → yalnız IPv4, {@code v6} → yalnız IPv6;
     * {@code auto} / boş / bilinmeyen → hepsi. Doğrulanan sıra korunur.
     */
    static List<InetAddress> familyFilter(List<InetAddress> addrs, String ipVersion) {
        if (addrs == null) return List.of();
        if (ipVersion == null || ipVersion.isBlank()
                || !("v4".equalsIgnoreCase(ipVersion.trim()) || "v6".equalsIgnoreCase(ipVersion.trim()))) {
            return addrs;
        }
        boolean wantV6 = "v6".equalsIgnoreCase(ipVersion.trim());
        List<InetAddress> out = new ArrayList<>();
        for (InetAddress a : addrs) {
            if (wantV6 ? a instanceof Inet6Address : a instanceof Inet4Address) out.add(a);
        }
        return out;
    }

    /**
     * Doğrulanan adresleri sırayla dener ({@link NetworkResolver#connectFirstReachable} kuralı): en çok
     * {@value NetworkResolver#MAX_A_ATTEMPTS} adres, birden çok adreste deneme başına en çok
     * {@value NetworkResolver#CONNECT_CAP_MS} ms; her deneme kalan süreyle ({@code budgetMs}) sınırlı, süre bitince
     * yeni adres denenmez. Her soket {@code onSocket} ile bekçiye verilir.
     */
    static PqKeyExchangeProbe.Opener opener(List<InetAddress> addrs, int port, Connector connector, long budgetMs) {
        return (to, onSocket) -> {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, budgetMs));
            boolean multi = addrs.size() > 1;
            int limit = multi ? Math.min(addrs.size(), NetworkResolver.MAX_A_ATTEMPTS) : 1;
            int perAttempt = multi ? Math.min(to, NetworkResolver.CONNECT_CAP_MS) : to;
            IOException last = null;
            for (int i = 0; i < limit; i++) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) break;
                try {
                    return connector.connect(addrs.get(i), port, (int) Math.max(1, Math.min(perAttempt, remaining)), onSocket);
                } catch (IOException e) {
                    last = e;
                }
            }
            throw last != null ? last : new ConnectException("ssh: no validated address reachable");
        };
    }

    private static Socket connectSocket(InetAddress addr, int port, int timeoutMs,
                                        java.util.function.Consumer<Socket> onSocket) throws IOException {
        Socket s = new Socket();
        onSocket.accept(s);
        try {
            s.connect(new InetSocketAddress(addr, port), timeoutMs);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { /* zaten kapandı */ }
            throw e;
        }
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

    /**
     * Elle ölçüm (port izlemesi): kendi havuzunda, en çok {@code 2 × zaman aşımı + 10 sn}; süre dolarsa
     * {@link PqcProtocols#F_TIMEOUT}. Vekil kararı ve IP sürümü port izlemesinin kendisinden gelir.
     *
     * <p>Pod yuvasını ({@link #acquire}) BU METOT bırakır: ölçüm iş parçacığı gerçekten bittiğinde (zaman aşımında da
     * iş parçacığı kesilemeyen DNS'te sürerken yuva dolu kalır, sonraki istek {@link Gate#BUSY} alır); havuz işi hiç
     * almazsa hemen. Havuz reddederse {@link BusyException} (kapanıştaysa {@link PqcProtocols#F_ERROR}).
     */
    public Map<String, Object> probeManual(String host, int port, boolean viaProxy, String ipVersion) {
        // execute (iptal edilemez Runnable): kabul edilen iş MUTLAKA koşar, yuva finally'de bırakılır — iptal edilen bir
        // FutureTask hiç koşmazsa yuva sızardı. Ölçüm kesilmez: sonda kendi 2 × zaman aşımı bekçisiyle biter.
        java.util.concurrent.CompletableFuture<Map<String, Object>> f = new java.util.concurrent.CompletableFuture<>();
        try {
            manualPool.execute(() -> {
                try {
                    f.complete(measure(host, port, viaProxy, ipVersion));
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                } finally {
                    release();
                }
            });
        } catch (RejectedExecutionException e) {
            release();
            if (closing || manualPool.isShutdown()) {
                return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
            }
            throw new BusyException();
        }
        try {
            return f.get(2L * timeoutMs() + Math.max(0L, manualGraceMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        } catch (java.util.concurrent.ExecutionException e) {
            return PqcProtocols.failed(PqcHostList.KIND_SSH, host, port, PqcProtocols.F_ERROR);
        }
    }

    /** Elle denetim yuvası şu an kullanımda olan iş sayısı (testler). */
    int inFlight() {
        return inFlight.get();
    }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
        manualPool.shutdownNow();
    }
}
