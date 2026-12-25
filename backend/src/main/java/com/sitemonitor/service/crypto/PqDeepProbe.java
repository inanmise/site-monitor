package com.sitemonitor.service.crypto;

import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SsrfGuard;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Derin PQ ölçümü (2026-12-24, kuantum geçişi paket K-A): grup matrisi ({@link PqGroupMatrix}) ve yük dengeleyici
 * düğümleri (her A/AAAA adresine ayrı sonda). Ağ çağrıları burada; kurallar saf sınıflarda.
 *
 * <p>Güvenlik ve sınırlar:
 * <ul>
 *   <li>Doğrudan bağlantı yalnız {@link SsrfGuard#validate} ile doğrulanmış adreslere gider (ana kontrolün ulaştığı
 *       {@code peerIp} de o politikadan geçmiş adrestir).</li>
 *   <li>Vekilden geçen kayıt vekil {@code CONNECT} tüneliyle ölçülür (vekilin kendisi uca bağlanır); vekil tek bir uca
 *       bağlandığından IP başına sonda YAPILMAZ ({@link PqDeepFacts#N_PROXY}) — dürüstçe söylenir.</li>
 *   <li>Düğüm sondaları sınırlı havuzda (≤ {@link #NODE_THREADS} iş parçacığı, kuyruk {@link #NODE_QUEUE}); havuz doluysa
 *       o düğüm "bilinmiyor". Her sonda {@code 2 × zaman aşımı} bekçili, toplam bütçe dolunca kalanlar ölçülmez.</li>
 *   <li>Hata fırlatmaz.</li>
 * </ul>
 */
@Service
public class PqDeepProbe {

    private static final Logger log = LoggerFactory.getLogger(PqDeepProbe.class);

    /** Eşzamanlı düğüm sondası (pod başına). */
    static final int NODE_THREADS = 4;
    /** Bekleyen düğüm sondası tavanı; dolunca düğüm "bilinmiyor". */
    static final int NODE_QUEUE = 64;
    /** Bütçenin altında yeni düğüm sondası başlatılmaz. */
    static final long MIN_NODE_BUDGET_MS = 600;

    private final ProxySettings proxy;
    private final SsrfGuard ssrf;
    private final ThreadPoolExecutor pool;

    public PqDeepProbe(ProxySettings proxy, SsrfGuard ssrf) {
        this.proxy = proxy;
        this.ssrf = ssrf;
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(NODE_THREADS, NODE_THREADS, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(NODE_QUEUE), r -> {
                    Thread t = new Thread(r, "pq-node-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.pool.allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /**
     * Grup matrisi. {@code viaProxy} true ise vekil tüneli; değilse {@code peerIp} (yoksa doğrulanan ilk adres).
     * Adres doğrulanamaz / vekil tanımlı değilse {@link PqGroupMatrix#ST_FAILED}.
     */
    public PqGroupMatrix.Result measureGroups(String host, int port, boolean viaProxy, String peerIp, int timeoutMs,
                                              long budgetMs, Boolean tls13) {
        if (host == null || host.isBlank()) return failed();
        PqKeyExchangeProbe.Opener opener;
        if (viaProxy) {
            if (proxy == null || !proxy.enabled()) return failed();
            opener = (to, onSocket) -> proxy.openConnectTunnel(host, port, to, onSocket);
        } else {
            InetAddress target = directTarget(host, peerIp);
            if (target == null) return failed();
            opener = directOpener(target, port);
        }
        try {
            return PqGroupMatrix.measure(opener, host, timeoutMs, budgetMs, tls13);
        } catch (RuntimeException e) {
            log.debug("PQ grup matrisi ölçülemedi ({}:{}): {}", host, port, e.getClass().getSimpleName());
            return failed();
        }
    }

    private static PqGroupMatrix.Result failed() {
        return new PqGroupMatrix.Result(PqGroupMatrix.ST_FAILED, java.util.Map.of(), PqGroupMatrix.UNKNOWN, null);
    }

    /**
     * IP başına düğüm sondası. Vekilden geçen kayıt → {@link PqDeepFacts#N_PROXY}; çözülemeyen → N_UNRESOLVED; SSRF
     * engeli → N_BLOCKED; tek adres → N_SINGLE (adres de ölçülür, ama satır hükmüne girmez). Adresler doğrulanan
     * sırayla, en çok {@link PqDeepFacts#MAX_NODES}.
     */
    public PqDeepFacts.Nodes measureNodes(String host, int port, boolean useProxy, int timeoutMs, long budgetMs) {
        if (host == null || host.isBlank()) return PqDeepFacts.Nodes.of(PqDeepFacts.N_UNRESOLVED);
        if (useProxy && proxy != null && proxy.useFor(host, true)) return PqDeepFacts.Nodes.of(PqDeepFacts.N_PROXY);
        List<InetAddress> addrs;
        try {
            addrs = ssrf.validate(host);
        } catch (SsrfGuard.UnresolvableHostException e) {
            return PqDeepFacts.Nodes.of(PqDeepFacts.N_UNRESOLVED);
        } catch (SsrfGuard.BlockedException e) {
            return PqDeepFacts.Nodes.of(PqDeepFacts.N_BLOCKED);
        } catch (RuntimeException e) {
            return PqDeepFacts.Nodes.of(PqDeepFacts.N_UNRESOLVED);
        }
        List<InetAddress> unique = uniqueAddresses(addrs);
        if (unique.isEmpty()) return PqDeepFacts.Nodes.of(PqDeepFacts.N_UNRESOLVED);
        return measureAddresses(host, port, unique, timeoutMs, budgetMs, System::currentTimeMillis);
    }

    /** Aynı adresin tekrarı atılır, en çok {@link PqDeepFacts#MAX_NODES}. */
    static List<InetAddress> uniqueAddresses(List<InetAddress> addrs) {
        Set<String> seen = new LinkedHashSet<>();
        List<InetAddress> out = new ArrayList<>();
        if (addrs == null) return out;
        for (InetAddress a : addrs) {
            if (a == null || out.size() >= PqDeepFacts.MAX_NODES) continue;
            if (seen.add(a.getHostAddress())) out.add(a);
        }
        return out;
    }

    /** Verilen (doğrulanmış) adresleri ölçer — testlerde yerel sunucuyla da çağrılır. */
    PqDeepFacts.Nodes measureAddresses(String sni, int port, List<InetAddress> addrs, int timeoutMs, long budgetMs,
                                       java.util.function.LongSupplier clock) {
        int to = Math.max(250, timeoutMs);
        long deadline = clock.getAsLong() + Math.max(0, budgetMs);
        List<Future<PqKeyExchangeProbe.Detail>> futures = new ArrayList<>(addrs.size());
        boolean partial = false;
        for (InetAddress a : addrs) {
            // probeWithCompat en kötü 3 deneme × 2 × zaman aşımı sürer; kalan bütçe bir denemeye bile yetmiyorsa başlatma.
            if (deadline - clock.getAsLong() < Math.max(MIN_NODE_BUDGET_MS, 2L * to)) {
                futures.add(null);
                partial = true;
                continue;
            }
            try {
                futures.add(pool.submit(() -> PqKeyExchangeProbe.probeWithCompat(directOpener(a, port), sni, to, null)));
            } catch (RejectedExecutionException e) {
                futures.add(null);
                partial = true;
            }
        }
        List<PqDeepFacts.Node> nodes = new ArrayList<>(addrs.size());
        for (int i = 0; i < addrs.size(); i++) {
            String ip = addrs.get(i).getHostAddress();
            Future<PqKeyExchangeProbe.Detail> f = futures.get(i);
            if (f == null) {
                nodes.add(PqDeepFacts.node(ip, null));
                continue;
            }
            long wait = Math.max(0, deadline - clock.getAsLong());
            try {
                nodes.add(PqDeepFacts.node(ip, f.get(wait, TimeUnit.MILLISECONDS)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                f.cancel(true);
                nodes.add(PqDeepFacts.node(ip, null));
                partial = true;
            } catch (Exception e) {
                f.cancel(true);                 // bekçi soketi zaten 2 × zaman aşımında kapatır
                nodes.add(PqDeepFacts.node(ip, null));
                partial = true;
            }
        }
        String status = addrs.size() < 2 ? PqDeepFacts.N_SINGLE : partial ? PqDeepFacts.N_PARTIAL : PqDeepFacts.N_OK;
        return new PqDeepFacts.Nodes(status, addrs.size(), nodes);
    }

    /** {@code peerIp} geçerli bir adres ve SSRF politikasından geçiyorsa o; değilse adın doğrulanan ilk adresi. */
    private InetAddress directTarget(String host, String peerIp) {
        try {
            List<InetAddress> addrs = ssrf.validate(host);
            if (peerIp != null && !peerIp.isBlank()) {
                for (InetAddress a : addrs) if (peerIp.trim().equals(a.getHostAddress())) return a;
            }
            return addrs.isEmpty() ? null : addrs.get(0);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static PqKeyExchangeProbe.Opener directOpener(InetAddress addr, int port) {
        return (to, onSocket) -> {
            Socket s = new Socket();
            onSocket.accept(s);
            s.connect(new InetSocketAddress(addr, port), to);
            return s;
        };
    }
}
