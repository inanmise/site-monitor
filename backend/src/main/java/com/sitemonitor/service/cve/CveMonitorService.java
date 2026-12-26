package com.sitemonitor.service.cve;

import com.sitemonitor.model.CveAlert;
import com.sitemonitor.model.CveProduct;
import com.sitemonitor.model.CveSyncState;
import com.sitemonitor.repository.CveAlertRepository;
import com.sitemonitor.repository.CveProductRepository;
import com.sitemonitor.repository.CveSyncStateRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SchedulerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/** NVD'yi düzenli tarar, izlenen ürünlerle eşleştirir, e-posta gönderir. Kümede tek pod çalıştırır. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CveMonitorService {

    private static final int MAX_ATTEMPTS = 3;
    private static final Duration OVERLAP = Duration.ofMinutes(5);
    private static final Duration MAX_WINDOW = Duration.ofDays(119);

    private final NvdClient nvd;
    private final CveProductRepository products;
    private final CveAlertRepository alerts;
    private final CveSyncStateRepository states;
    private final EmailNotificationService mail;
    private final SchedulerService scheduler;

    @Value("${site.monitor.cve.enabled:true}")
    private boolean enabled;

    @Scheduled(fixedDelayString = "${site.monitor.cve.interval-ms:900000}", initialDelayString = "120000")
    public void scheduledPoll() {
        if (enabled) scheduler.runWithSchedulerLock("cve-poll", () -> poll(Instant.now()));
    }

    void poll(Instant now) {
        List<CveProduct> watched = products.findAll();
        if (watched.isEmpty()) return; // ürün yoksa dışarı istek atılmaz
        CveSyncState state = states.findById(1L).orElseGet(CveSyncState::new);
        state.setLastAttemptAt(now);
        try {
            Instant from = state.getSyncedUntil() != null
                    ? state.getSyncedUntil().minus(OVERLAP)
                    : watched.stream().map(CveProduct::getCreatedAt).min(Instant::compareTo).orElse(now);
            if (from.isBefore(now.minus(MAX_WINDOW))) from = now.minus(MAX_WINDOW);
            // NVD aralık sınırı: 119 günden uzun kesintide daha eski değişiklikler okunmaz.
            for (NvdClient.Cve cve : nvd.changedBetween(from, now)) record(cve, watched, now);
            state.setSyncedUntil(now);
            state.setLastError(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception e) {
            log.warn("CVE taraması başarısız: {}", e.toString());
            String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
            state.setLastError(msg.length() > 300 ? msg.substring(0, 300) : msg);
        }
        states.save(state);
        sendPending(watched);
    }

    private void record(NvdClient.Cve cve, List<CveProduct> watched, Instant now) {
        if (cve.score() < CveMatcher.MIN_SCORE) return;
        for (CveProduct p : watched) {
            if (cve.publishedAt().isBefore(p.getCreatedAt())) continue;
            if (!CveMatcher.matches(p.getName(), p.getCpe(), cve.criteria(), cve.description())) continue;
            CveAlert a = alerts.findByCveIdAndProductId(cve.id(), p.getId()).orElse(null);
            if (a == null) {
                a = new CveAlert();
                a.setCveId(cve.id());
                a.setProductId(p.getId());
                a.setPublishedAt(cve.publishedAt());
                a.setDetectedAt(now);
                a.setEmailStatus(p.getRecipients() == null || p.getRecipients().isBlank() ? "NONE" : "PENDING");
            }
            a.setScore(cve.score());
            a.setDescription(cve.description());
            alerts.save(a);
        }
    }

    /** claim → gönder → son durum. Yarıda kalan SENDING tekrar gönderilmez (çift posta olmasın). */
    private void sendPending(List<CveProduct> watched) {
        for (CveAlert stale : alerts.findByEmailStatus("SENDING")) {
            stale.setEmailStatus("UNKNOWN"); // kilit bizde: bu kayıt ölen bir turdan kaldı
            alerts.save(stale);
        }
        for (CveAlert a : alerts.findTop50ByEmailStatusInAndEmailAttemptsLessThanOrderByIdAsc(
                List.of("PENDING", "FAILED"), MAX_ATTEMPTS)) {
            CveProduct p = watched.stream().filter(x -> x.getId().equals(a.getProductId())).findFirst().orElse(null);
            if (p == null || p.getRecipients() == null || p.getRecipients().isBlank()) continue;
            a.setEmailStatus("SENDING");
            a.setEmailAttempts(a.getEmailAttempts() + 1);
            alerts.save(a);
            String[] to = Arrays.stream(p.getRecipients().split(",")).map(String::trim).toArray(String[]::new);
            String result = mail.sendAlert(to,
                    "[CVE] " + a.getCveId() + " · " + p.getName() + " · CVSS " + a.getScore(),
                    a.getDescription() + "\n\nhttps://nvd.nist.gov/vuln/detail/" + a.getCveId(),
                    null, a.getScore() >= 9.0 ? "CRITICAL" : "HIGH", null, null, null);
            a.setEmailStatus(result == null ? "UNKNOWN"
                    : result.equals("SENT") ? "SENT"
                    : result.startsWith("FAILED") ? "FAILED"
                    : result.startsWith("SKIPPED") ? "SKIPPED"
                    : result.startsWith("QUEUED") ? "QUEUED" : "UNKNOWN");
            alerts.save(a);
        }
    }
}
