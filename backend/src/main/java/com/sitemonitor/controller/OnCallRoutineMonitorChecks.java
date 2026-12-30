package com.sitemonitor.controller;

import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import com.sitemonitor.service.oncallroutine.OnCallRoutineMonitorEvidence;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;

/**
 * Nöbet rutini görevinden "Şimdi kontrol et" (N-B, 2026-12-25): izlemenin KENDİ elle tetik ucunu çağırır — aynı izin, kapsam,
 * bekleme / saatlik kota ve "elle kontrol alarm açmaz" kuralı ({@code MonitoringController.trigger*},
 * {@code CertificateController.checkDomain}); sonra son sonucu kanıt olarak okur. Nabızın tetik ucu yoktur: saklanan durum
 * okunur. Tetik ucu 2xx dışı dönerse yanıt AYNEN geri verilir (429 bekleme, 403, 404). İstisnalar (yetki, bulunamadı)
 * çağırana olduğu gibi yayılır ve genel hata işleyicisi aynı biçimde yanıtlar.
 */
@Component
public class OnCallRoutineMonitorChecks {

    private final ObjectProvider<MonitoringController> monitoring;
    private final ObjectProvider<CertificateController> certificates;
    private final ObjectProvider<OnCallRoutineMonitorEvidence> evidence;

    public OnCallRoutineMonitorChecks(ObjectProvider<MonitoringController> monitoring,
                                      ObjectProvider<CertificateController> certificates,
                                      ObjectProvider<OnCallRoutineMonitorEvidence> evidence) {
        this.monitoring = monitoring;
        this.certificates = certificates;
        this.evidence = evidence;
    }

    /**
     * Sonuç: {@code refusal} doluysa tetik ucunun 2xx dışı yanıtı (aynen döner); değilse {@code evidence} (yazılacak kanıt) ya
     * da {@code pending} (taze sonuç yok: {@code queued} / {@code skipped} / {@code no_result}).
     */
    public record Outcome(ResponseEntity<Map<String, Object>> refusal, Map<String, Object> evidence, String pending) {
        static Outcome refused(ResponseEntity<Map<String, Object>> r) {
            return new Outcome(r, null, null);
        }

        static Outcome of(Map<String, Object> ev) {
            return new Outcome(null, ev, null);
        }

        static Outcome pending(String reason) {
            return new Outcome(null, null, reason);
        }
    }

    public Outcome run(NocMonitorDirectory.Row row, HttpSession session) {
        OnCallRoutineMonitorEvidence ev = evidence.getIfAvailable();
        if (ev == null) return Outcome.pending("unavailable");
        if (row.type() == NocType.HEARTBEAT) return Outcome.of(ev.heartbeat(row));
        Instant startedAt = Instant.now();
        if (row.type() == NocType.SSL) {
            CertificateController cc = certificates.getIfAvailable();
            if (cc == null) return Outcome.pending("unavailable");
            ResponseEntity<Map<String, Object>> r = cc.checkDomain(row.name(), session);
            if (!r.getStatusCode().is2xxSuccessful()) return Outcome.refused(r);
            Object data = r.getBody() == null ? null : r.getBody().get("data");
            return Outcome.of(OnCallRoutineMonitorEvidence.certificate(row, data instanceof Map<?, ?> m ? m : null));
        }
        MonitoringController mc = monitoring.getIfAvailable();
        if (mc == null) return Outcome.pending("unavailable");
        ResponseEntity<Map<String, Object>> r = switch (row.type()) {
            case HTTP -> mc.triggerHttp(row.id(), session);
            case KEYWORD -> mc.triggerKeyword(row.id(), session);
            case PING -> mc.triggerPing(row.id(), session);
            case PORT -> mc.triggerPort(row.id(), session);
            case DNS -> mc.triggerDns(row.id(), session);
            case PAGE -> mc.triggerPage(row.id(), session);
            case PAGESPEED -> mc.triggerPageSpeed(row.id(), session);
            case SCRIPTED -> mc.triggerScripted(row.id(), session);
            case DBQUERY -> mc.triggerDbQuery(row.id(), session);
            case DOMAIN -> mc.triggerDomain(row.id(), session);
            default -> null;
        };
        if (r == null) return Outcome.pending("unavailable");
        if (!r.getStatusCode().is2xxSuccessful()) return Outcome.refused(r);
        if (row.type() == NocType.SCRIPTED && r.getBody() != null && r.getBody().get("data") instanceof Map<?, ?> d) {
            if (Boolean.TRUE.equals(d.get("queued"))) return Outcome.pending("queued");
            if (Boolean.TRUE.equals(d.get("skipped"))) return Outcome.pending("skipped");
        }
        OnCallRoutineMonitorEvidence.Read read = ev.afterTrigger(row, startedAt);
        return read.evidence() != null ? Outcome.of(read.evidence()) : Outcome.pending(read.pending());
    }
}
