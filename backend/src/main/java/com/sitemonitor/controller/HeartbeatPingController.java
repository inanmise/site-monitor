package com.sitemonitor.controller;

import com.sitemonitor.config.CorrelationIdFilter;
import com.sitemonitor.service.ClientIpResolver;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Genel nabız ucu (2026-11-26): zamanlanmış işler {@code POST /api/public/heartbeat/<genel kimlik>} (başarı),
 * {@code …/start}, {@code …/fail} ({@code …/success} eş anlamlı) gönderir; yetki {@code X-Heartbeat-Key} başlığıdır
 * (anahtar ASLA adreste değil). Oturum açılmaz, çerez yazılmaz ({@code getSession(true)} yok), her sinyal denetim kaydına
 * yazılmaz (makine sinyali — {@code heartbeat_events}'e yazılır; {@code AuditCoverageTest} muafiyeti). Gövde ≤ 8 KiB ham
 * akıştan okunur ({@code getParameter} asla — form gövdesini Spring parametrelerden yeniden kurmasın). Kod / anahtar /
 * ileti günlüğe yazılmaz.
 */
@Slf4j
@RestController
@RequestMapping(HeartbeatPingController.PATH)
public class HeartbeatPingController {

    public static final String PATH = "/api/public/heartbeat";
    public static final String HEADER_KEY = "X-Heartbeat-Key", HEADER_RUN_ID = "X-Heartbeat-Run-Id",
            HEADER_EXIT_CODE = "X-Heartbeat-Exit-Code";
    /** Gövde üst sınırı (bayt) — {@code PublicBodyLimitFilter} ile aynı. */
    static final int BODY_MAX = 8 * 1024;

    private final HeartbeatIngestService ingest;

    @Autowired(required = false)
    private ClientIpResolver ipResolver;

    public HeartbeatPingController(HeartbeatIngestService ingest) {
        this.ingest = ingest;
    }

    void setIpResolver(ClientIpResolver r) {
        this.ipResolver = r;
    }

    @RequestMapping(value = "/{publicId}", method = RequestMethod.POST)
    public ResponseEntity<Map<String, Object>> success(@PathVariable("publicId") String publicId, HttpServletRequest request) {
        return handle(publicId, HeartbeatIngestService.SIGNAL_SUCCESS, request);
    }

    @RequestMapping(value = "/{publicId}/{signal}", method = RequestMethod.POST)
    public ResponseEntity<Map<String, Object>> signal(@PathVariable("publicId") String publicId,
                                                      @PathVariable("signal") String signal, HttpServletRequest request) {
        String s = signal == null ? "" : signal.toLowerCase(Locale.ROOT);
        String code = switch (s) {
            case "start" -> HeartbeatIngestService.SIGNAL_START;
            case "fail" -> HeartbeatIngestService.SIGNAL_FAIL;
            case "success" -> HeartbeatIngestService.SIGNAL_SUCCESS;
            default -> null;
        };
        if (code == null) {
            ingest.count("bad_request");
            return error(404, HeartbeatIngestService.CODE_UNKNOWN_SIGNAL, null, Msg.t(
                    "Bilinmeyen nabız sinyali · Adresin sonu yalnız /start, /fail ya da /success olabilir (başarı için sonek "
                            + "gerekmez) · Adresi SiteMonitor'deki örnek komutla karşılaştırın.",
                    "Unknown heartbeat signal · The address may end only in /start, /fail or /success (success needs no "
                            + "suffix) · Compare the address with the example command in SiteMonitor."), 0);
        }
        return handle(publicId, code, request);
    }

    /** POST dışındaki yöntemler: 405 + {@code Allow: POST} (hata sözleşmesi: "POST kullanın"). */
    @RequestMapping(value = {"/{publicId}", "/{publicId}/{signal}"},
            method = {RequestMethod.GET, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> wrongMethod() {
        ingest.count("bad_request");
        ResponseEntity<Map<String, Object>> r = error(405, "METHOD_NOT_ALLOWED", null, Msg.t(
                "Nabız sinyali yalnız POST ile gönderilir · GET ve öteki yöntemler kabul edilmez · Komutu POST ile yeniden "
                        + "çalıştırın (curl -X POST, Invoke-RestMethod -Method Post).",
                "Heartbeat signals are sent with POST only · GET and other methods are not accepted · Run the command again "
                        + "with POST (curl -X POST, Invoke-RestMethod -Method Post)."), 0);
        return ResponseEntity.status(405).headers(r.getHeaders()).header(HttpHeaders.ALLOW, "POST").body(r.getBody());
    }

    private ResponseEntity<Map<String, Object>> handle(String publicId, String signal, HttpServletRequest request) {
        byte[] body;
        try {
            body = readBody(request);
        } catch (TooLarge | com.sitemonitor.config.PublicBodyLimitFilter.BodyLimitExceededException t) {
            // Bildirilen uzunluk ya da okurken aşım; parçalı (chunked) gövdeyi genel gövde sınırı filtresi sayar ve
            // BodyLimitExceededException (bir IOException) fırlatır — "okunamadı" (400) değil 413 (inceleme 2026-12-03)
            ingest.count("too_large");
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("max_kb", BODY_MAX / 1024);
            return error(413, "PAYLOAD_TOO_LARGE", null, Msg.t(
                    "Nabız gövdesi çok büyük (en çok " + (BODY_MAX / 1024) + " KB) · İleti yalnız kısa bir özet içindir · Günlüğün "
                            + "yalnız son satırlarını gönderin (ör. tail -c 400).",
                    "The heartbeat body is too large (at most " + (BODY_MAX / 1024) + " KB) · The message is only for a short "
                            + "summary · Send only the last lines of the log (e.g. tail -c 400)."), 0, extra);
        } catch (IOException e) {
            ingest.count("bad_request");
            return error(400, HeartbeatIngestService.CODE_VALIDATION, "body", Msg.t(
                    "Nabız gövdesi okunamadı · Bağlantı gövde gönderilirken kesildi · Komutu yeniden çalıştırın.",
                    "The heartbeat body could not be read · The connection was cut while the body was being sent · Run the "
                            + "command again."), 0);
        }
        HeartbeatIngestService.Request r = new HeartbeatIngestService.Request(publicId, signal,
                request.getHeader(HEADER_KEY), request.getHeader(HEADER_RUN_ID), request.getHeader(HEADER_EXIT_CODE),
                request.getContentType(), body, request.getQueryString(), clientIp(request), request.getHeader(HttpHeaders.USER_AGENT));
        try {
            HeartbeatIngestService.Accepted a = ingest.ingest(r);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(a.body());
        } catch (HeartbeatIngestService.Refusal f) {
            return error(f.status, f.code, f.field, f.getMessage(), f.retryAfterSeconds);
        } catch (PessimisticLockingFailureException e) {
            return error(503, "LOCK_CONFLICT", null, Msg.t(
                    "Sinyal şu an kaydedilemedi · Aynı izlemeye aynı anda başka bir sinyal yazılıyordu · Birkaç saniye sonra yeniden deneyin.",
                    "The signal could not be recorded right now · Another signal was being written to the same monitor at the "
                            + "same moment · Retry in a few seconds."), 2);
        } catch (DataAccessResourceFailureException | org.springframework.transaction.CannotCreateTransactionException e) {
            log.warn("Nabız sinyali kaydedilemedi: veritabanına ulaşılamıyor ({})", e.getClass().getSimpleName());
            return error(503, "DB_UNAVAILABLE", null, Msg.t(
                    "Sinyal şu an kaydedilemedi · SiteMonitor veritabanına ulaşamıyor · Bir dakika sonra yeniden deneyin.",
                    "The signal could not be recorded right now · SiteMonitor cannot reach its database · Retry in a minute."), 60);
        }
    }

    private static final class TooLarge extends Exception {
        TooLarge() {
            super(null, null, false, false);
        }
    }

    /** Ham gövde (≤ {@link #BODY_MAX}); aşılırsa {@link TooLarge}. Uzunluk bildirilmişse okumadan karar. */
    private static byte[] readBody(HttpServletRequest request) throws IOException, TooLarge {
        long declared = request.getContentLengthLong();
        if (declared > BODY_MAX) throw new TooLarge();
        if (declared == 0) return new byte[0];
        InputStream in = request.getInputStream();
        if (in == null) return new byte[0];
        byte[] buf = new byte[BODY_MAX + 1];
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) break;
            n += r;
        }
        if (n > BODY_MAX) throw new TooLarge();
        return java.util.Arrays.copyOf(buf, n);
    }

    private String clientIp(HttpServletRequest request) {
        try {
            String ip = ipResolver == null ? null : ipResolver.resolve(request);
            return ip == null || ip.isBlank() ? request.getRemoteAddr() : ip.strip();
        } catch (Exception e) {
            return request.getRemoteAddr();
        }
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String code, String field, String message, long retryAfter) {
        return error(status, code, field, message, retryAfter, null);
    }

    /** Projenin hata gövdesi: {@code {success:false, code, error, request_id}} (+ alan hatasında {@code field} / {@code fields}). */
    private static ResponseEntity<Map<String, Object>> error(int status, String code, String field, String message,
                                                             long retryAfter, Map<String, Object> extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("code", code);
        m.put("error", message);
        String rid = CorrelationIdFilter.current();
        if (rid != null) m.put("request_id", rid);
        if (field != null) {
            m.put("field", field);
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put(field, message);
            m.put("fields", fields);
        }
        if (retryAfter > 0) m.put("retry_after_seconds", retryAfter);
        if (extra != null) m.putAll(extra);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON);
        if (retryAfter > 0) b.header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
        return b.body(m);
    }
}
