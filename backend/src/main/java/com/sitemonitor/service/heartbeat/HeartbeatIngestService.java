package com.sitemonitor.service.heartbeat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatEventRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.ActivityLogService;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.alarmfeed.IpAllowList;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import com.sitemonitor.service.lockout.RateLimitCounterService;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Genel nabız alımı (her pod, oturumsuz, 2026-11-26). Denetim sırası (§2.3 sözleşmesi): alım anahtarı → IP başına KÜME
 * sınırı → URL'de anahtar → başlık yok → tek dizinli SELECT → sabit zamanlı anahtar doğrulaması (başarısızlık sayacı;
 * geçerli anahtar ASLA engellenmez) → izinli kaynak → izleme başına sınır (kendi satırlarının sayısı, ek yazım yok) → gövde
 * doğrulaması ve temizlik → TEK işlem (5 sn): olay INSERT + koşullu canlı durum UPDATE (yalnız İLERİ).
 *
 * <p>Asla: oturum / çerez, anahtarın / iletinin / başlıkların günlüğe yazılması (INFO / WARN yalnız izleme kimliği, sinyal,
 * sonuç ve IP basar), her sinyalin denetim kaydına yazılması. Karar YOKTUR: alarm hesabını yalnız lider taraması yapar —
 * alım yalnız satır yazar (veritabanı saatiyle).
 */
@Slf4j
@Service
public class HeartbeatIngestService {

    public static final String SIGNAL_SUCCESS = HeartbeatEvent.SIGNAL_SUCCESS, SIGNAL_FAIL = HeartbeatEvent.SIGNAL_FAIL,
            SIGNAL_START = HeartbeatEvent.SIGNAL_START;

    /** Hata kodları — KALICI (ön yüz {@code hbm.err.*}, kapı {@code hbmServerContract.test.js}). */
    public static final String CODE_KEY_MISSING = "HEARTBEAT_KEY_MISSING", CODE_UNAUTHORIZED = "HEARTBEAT_UNAUTHORIZED",
            CODE_KEY_IN_URL = "HEARTBEAT_KEY_IN_URL", CODE_SOURCE_DENIED = "HEARTBEAT_SOURCE_DENIED",
            CODE_UNKNOWN_SIGNAL = "HEARTBEAT_UNKNOWN_SIGNAL", CODE_DISABLED = "HEARTBEAT_DISABLED",
            CODE_RATE_LIMITED = "RATE_LIMITED", CODE_VALIDATION = "VALIDATION_FAILED";
    public static final List<String> PUBLIC_ERROR_CODES = List.of(CODE_KEY_MISSING, CODE_UNAUTHORIZED, CODE_KEY_IN_URL,
            CODE_SOURCE_DENIED, CODE_UNKNOWN_SIGNAL, CODE_DISABLED);

    /** Ayar anahtarları (grup {@code heartbeat}, hepsi GLOBAL_ONLY). */
    public static final String KEY_INGEST_ENABLED = "site.monitor.heartbeat.ingest-enabled",
            KEY_IP_PER_MINUTE = "site.monitor.heartbeat.ip-per-minute",
            KEY_MONITOR_PER_MINUTE = "site.monitor.heartbeat.monitor-per-minute",
            KEY_AUTH_FAIL = "site.monitor.heartbeat.auth-fail-per-10min",
            KEY_MAX_MESSAGE = "site.monitor.heartbeat.max-message-chars";

    /** Oran sınırı kapsamları — KALICI. */
    public static final String SCOPE_IP = "heartbeat-ip", SCOPE_AUTH_FAIL = "heartbeat-authfail";

    /** Ölçüm sonuçları (POD; dışa aktarım {@code sitemonitor.heartbeat.ingest.outcomes{outcome}} — gauge adı _total ile bitemez). */
    public static final List<String> OUTCOMES = List.of("accepted", "duplicate", "unauthorized", "key_missing", "key_in_url",
            "source_denied", "rate_limited", "bad_request", "too_large", "disabled", "error");

    public static final int RUN_ID_MAX = 64;
    static final long TX_TIMEOUT_SECONDS = 5;
    /** Eşleşen START aranırken (run_id yoksa) başlangıç ile sonuç arası en çok bu kadar (ya da azami süre, büyüğü). */
    static final long PAIR_WINDOW_MS = 24L * 3600 * 1000;
    /** Sorgu dizgisinde anahtar taraması üst sınırı (karakter). */
    static final int QUERY_SCAN_MAX = 8192;

    private final HeartbeatMonitorRepository monitorRepo;
    private final HeartbeatEventRepository eventRepo;
    private final RateLimitCounterService rateLimits;
    private final HeartbeatClock clock;
    private final AppSettingsService settings;
    private final HolidayCalendarService holidays;
    private final TransactionTemplate tx;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();

    /** İsteğe bağlı — elle kurulan testlerde yok. */
    @Autowired(required = false)
    private ActivityLogService activity;

    /** İsteğe bağlı (2026-12-25) — reddedilen isteklerin izleme başına kaydı; yoksa (elle kurulan testler) hiçbir şey yazılmaz. */
    @Autowired(required = false)
    private HeartbeatRejectionRecorder rejections;

    public HeartbeatIngestService(HeartbeatMonitorRepository monitorRepo, HeartbeatEventRepository eventRepo,
                                  RateLimitCounterService rateLimits, HeartbeatClock clock, AppSettingsService settings,
                                  HolidayCalendarService holidays, PlatformTransactionManager txManager) {
        this.monitorRepo = monitorRepo;
        this.eventRepo = eventRepo;
        this.rateLimits = rateLimits;
        this.clock = clock;
        this.settings = settings;
        this.holidays = holidays;
        TransactionTemplate t = txManager == null ? null : new TransactionTemplate(txManager);
        if (t != null) t.setTimeout((int) TX_TIMEOUT_SECONDS);
        this.tx = t;
        for (String o : OUTCOMES) counters.put(o, new AtomicLong());
    }

    void setActivity(ActivityLogService activity) {
        this.activity = activity;
    }

    void setRejections(HeartbeatRejectionRecorder rejections) {
        this.rejections = rejections;
    }

    /** Var olan izlemenin reddi (izleme okunduktan sonra) — hata yutulur, ret yanıtı değişmez. */
    private void noteRejected(HeartbeatMonitor m, String reason, Request r, String ip) {
        if (rejections == null || m == null) return;
        rejections.rejectedKnown(m.getId(), reason, r.signal(), ip, r.userAgent(), r.key());
    }

    /** İzleme okunmadan önceki ret (anahtar yok / adreste): kimlik var olan bir izlemeyse kaydedilir. */
    private void noteRejectedByPublicId(String reason, Request r, String ip) {
        if (rejections == null) return;
        rejections.rejectedByPublicId(r.publicId(), reason, r.signal(), ip, r.userAgent(), r.key(), id -> {
            HeartbeatMonitor mm = monitorRepo.findByPublicId(id).orElse(null);
            return mm == null ? null : mm.getId();
        });
    }

    // ── İstek / yanıt ────────────────────────────────────────────────────────

    /**
     * Alım isteği. {@code signal}: SUCCESS | FAIL | START (denetleyici yol sonekini çevirir). {@code body} ≤ 8 KiB (genel
     * gövde sınırı filtresi); {@code queryString} ham sorgu dizgisi (asla {@code getParameter}).
     */
    public record Request(String publicId, String signal, String key, String runIdHeader, String exitCodeHeader,
                          String contentType, byte[] body, String queryString, String clientIp, String userAgent) {}

    /**
     * Kabul (200): tekrar mı, izleme duraklatılmış mı, alındığı an ve yeni beklenti (UTC ISO). {@code signal} işin GÖNDERDİĞİ
     * sinyaldir; sunucu sonucu başka türlü değerlendirdiyse (örn. "çok kısa bitti" → başarı FAIL sayıldı) bu
     * {@code evaluatedAs} alanındadır (inceleme 2026-12-31: yanıt eskiden {@code /success} çağrısına "FAIL" diyordu).
     */
    public record Accepted(String signal, boolean duplicate, boolean paused, String receivedAt, String nextExpectedAt,
                           String deadlineAt, String reason, String evaluatedAs) {
        /** Eski biçim (gerekçesiz) — 2026-12-25 öncesi çağıranlar. */
        public Accepted(String signal, boolean duplicate, boolean paused, String receivedAt, String nextExpectedAt,
                        String deadlineAt) {
            this(signal, duplicate, paused, receivedAt, nextExpectedAt, deadlineAt, null, null);
        }

        /** Değerlendirmesi gönderilen sinyalle aynı olan yanıt (2026-12-25 biçimi). */
        public Accepted(String signal, boolean duplicate, boolean paused, String receivedAt, String nextExpectedAt,
                        String deadlineAt, String reason) {
            this(signal, duplicate, paused, receivedAt, nextExpectedAt, deadlineAt, reason, null);
        }

        public Map<String, Object> body() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("success", true);
            m.put("signal", signal);
            m.put("duplicate", duplicate);
            m.put("paused", paused);
            m.put("received_at", receivedAt);
            m.put("next_expected_at", nextExpectedAt);
            m.put("deadline_at", deadlineAt);
            if (reason != null) m.put("reason", reason);   // yalnız bir gerekçe varsa (örn. SHORT_RUN) — eski yanıt aynı
            // Yalnız değerlendirme gönderilen sinyalden farklıysa (örn. SUCCESS → FAIL) — aksi hâlde anahtar YOK
            if (evaluatedAs != null && !evaluatedAs.equals(signal)) m.put("evaluated_as", evaluatedAs);
            return m;
        }
    }

    /** Ret: HTTP durumu, kod, (varsa) alan, kullanıcı metni ve bekleme süresi (429 / 503). */
    public static final class Refusal extends RuntimeException {
        public final int status;
        public final String code;
        public final String field;
        public final long retryAfterSeconds;
        public final String outcome;

        public Refusal(int status, String code, String field, String message, long retryAfterSeconds, String outcome) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.field = field;
            this.retryAfterSeconds = retryAfterSeconds;
            this.outcome = outcome;
        }
    }

    /** Sayaçların anlık kopyası (ölçüm dışa aktarıcısı, POD). */
    public Map<String, Long> counters() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String o : OUTCOMES) out.put(o, counters.get(o).get());
        return Collections.unmodifiableMap(out);
    }

    /** Denetleyicinin kendi reddettiği istekler (bilinmeyen sinyal, 405, gövde sınırı) de sayılır. */
    public void count(String outcome) {
        AtomicLong c = outcome == null ? null : counters.get(outcome);
        if (c != null) c.incrementAndGet();
    }

    // ── Alım ─────────────────────────────────────────────────────────────────

    public Accepted ingest(Request r) {
        try {
            Accepted a = doIngest(r);
            count(a.duplicate() ? "duplicate" : "accepted");
            return a;
        } catch (Refusal f) {
            count(f.outcome);
            throw f;
        } catch (RuntimeException e) {
            count("error");
            throw e;
        }
    }

    private Accepted doIngest(Request r) {
        String ip = r.clientIp() == null || r.clientIp().isBlank() ? "?" : r.clientIp().strip();
        // 1. Alım anahtarı (acil durdurma)
        if (!settings.getBoolean(KEY_INGEST_ENABLED, true))
            throw new Refusal(503, CODE_DISABLED, null, Msg.t(
                    "Nabız alımı şu an kapalı · Yönetici nabız sinyallerini geçici olarak durdurdu (Ayarlar → Nabız izleme) · "
                            + "Sinyal kaydedilmedi; iş bir dakika sonra yeniden denesin.",
                    "Heartbeat ingestion is switched off right now · An administrator paused heartbeat signals (Settings → "
                            + "Heartbeat monitoring) · The signal was not recorded; let the job retry in a minute."),
                    60, "disabled");
        // 2. IP başına küme sınırı
        int ipMax = clamp(settings.getInt(KEY_IP_PER_MINUTE, 600), 10, 10_000);
        RateLimitCounterService.Limit ipLimit = new RateLimitCounterService.Limit(60_000L, ipMax, 60_000L);
        RateLimitCounterService.State ipState = rateLimits.hit(RateLimitCounterService.key(SCOPE_IP, ip), ipLimit);
        long nowWall = System.currentTimeMillis();
        if (ipState.blockedUntil() > nowWall)
            throw rateLimited(ipState.blockedUntil() - nowWall, Msg.t(
                    "Bu adresten çok fazla nabız sinyali geliyor (dakikada en çok " + ipMax + ") · Aynı makinedeki işler sınırı "
                            + "paylaşır · Biraz bekleyip yeniden deneyin; sınır yöneticinin Ayarlar → Nabız izleme sayfasından değişir.",
                    "Too many heartbeat signals from this address (at most " + ipMax + " per minute) · Jobs on the same host "
                            + "share the limit · Wait a little and retry; an administrator can change it in Settings → Heartbeat monitoring."));
        // 3. URL'de anahtar
        if (keyInQuery(r.queryString())) {
            noteRejectedByPublicId(HeartbeatRejectionRecorder.REASON_KEY_IN_URL, r, ip);
            throw new Refusal(400, CODE_KEY_IN_URL, null, Msg.t(
                    "Anahtar adreste gönderildi · Anahtar yalnız X-Heartbeat-Key başlığında gönderilmeli; adresteki değer "
                            + "sunucu ve vekil günlüklerine yazılmış olabilir · Sinyal kaydedilmedi — anahtarı SiteMonitor'den "
                            + "yenileyin ve yalnız başlıkta gönderin.",
                    "The key was sent in the address · The key must be sent only in the X-Heartbeat-Key header; a value in "
                            + "the address may have been written to server and proxy logs · The signal was not recorded — rotate "
                            + "the key in SiteMonitor and send it only in the header."),
                    0, "key_in_url");
        }
        // 4. Başlık yok
        String key = r.key() == null ? "" : r.key().strip();
        if (key.isEmpty()) {
            noteRejectedByPublicId(HeartbeatRejectionRecorder.REASON_KEY_MISSING, r, ip);
            throw new Refusal(401, CODE_KEY_MISSING, null, Msg.t(
                    "Nabız anahtarı yok · İstek X-Heartbeat-Key başlığını taşımıyor · Anahtarı bu başlıkta gönderin "
                            + "(SiteMonitor'deki örnek komutlara bakın).",
                    "The heartbeat key is missing · The request carries no X-Heartbeat-Key header · Send the key in this "
                            + "header (see the example commands in SiteMonitor)."),
                    0, "key_missing");
        }
        // 5–6. Tek SELECT + sabit zamanlı doğrulama (bilinmeyen kimlik de bir karşılaştırma yapar)
        long now = clock.nowMs();
        HeartbeatMonitor m = HeartbeatKeys.validPublicId(r.publicId())
                ? monitorRepo.findByPublicId(r.publicId()).orElse(null) : null;
        boolean ok;
        if (m == null) {
            HeartbeatKeys.dummyCompare(key);
            ok = false;
        } else {
            ok = HeartbeatKeys.verify(key, m.getKeyHash(), m.getPrevKeyHash(), m.getPrevKeyExpiresMs(), now);
        }
        if (!ok) {
            noteRejected(m, HeartbeatRejectionRecorder.REASON_KEY_INVALID, r, ip);
            int failMax = clamp(settings.getInt(KEY_AUTH_FAIL, 30), 5, 1000);
            RateLimitCounterService.State fs = rateLimits.hit(RateLimitCounterService.key(SCOPE_AUTH_FAIL, ip),
                    new RateLimitCounterService.Limit(600_000L, failMax, 600_000L));
            long w = System.currentTimeMillis();
            if (fs.blockedUntil() > w)
                throw rateLimited(fs.blockedUntil() - w, Msg.t(
                        "Bu adresten çok fazla geçersiz nabız anahtarı denendi · Yanlış anahtarla art arda gelen istekler geçici "
                                + "olarak reddediliyor (doğru anahtar engellenmez) · İşteki anahtarı denetleyin; gerekirse "
                                + "SiteMonitor'den yenileyin.",
                        "Too many invalid heartbeat keys were tried from this address · Repeated requests with a wrong key are "
                                + "refused for a while (a correct key is never blocked) · Check the key in the job; rotate it in "
                                + "SiteMonitor if needed."));
            log.info("Nabız sinyali reddedildi: anahtar geçersiz (izleme={}, ip={})", m == null ? "-" : m.getId(), ip);
            throw new Refusal(401, CODE_UNAUTHORIZED, null, Msg.t(
                    "Nabız anahtarı geçersiz · Adres ya da anahtar yanlış, anahtar yenilenmiş ya da önceki anahtarın süresi "
                            + "dolmuş · İşteki adresi ve anahtarı SiteMonitor'deki izlemeyle karşılaştırın.",
                    "The heartbeat key is invalid · The address or the key is wrong, the key was rotated or the previous key "
                            + "expired · Compare the job's address and key with the monitor in SiteMonitor."),
                    0, "unauthorized");
        }
        // 7. İzinli kaynak
        List<String> sources = allowedSources(m.getAllowedSourcesJson());
        if (!sources.isEmpty() && !IpAllowList.allowed(sources, ip)) {
            log.info("Nabız sinyali reddedildi: kaynak izinli değil (izleme={}, ip={})", m.getId(), ip);
            noteRejected(m, HeartbeatRejectionRecorder.REASON_SOURCE_DENIED, r, ip);
            throw new Refusal(403, CODE_SOURCE_DENIED, null, Msg.t(
                    "Bu adresten nabız kabul edilmiyor · İzlemenin izinli kaynak listesinde bu IP yok · Listeyi SiteMonitor'deki "
                            + "izlemenin Güvenlik bölümünde güncelleyin ya da işi izinli makineden çalıştırın.",
                    "Heartbeats are not accepted from this address · This IP is not on the monitor's allowed sources list · "
                            + "Update the list in the monitor's Security section in SiteMonitor or run the job from an allowed host."),
                    0, "source_denied");
        }
        // 8. İzleme başına sınır (kendi satırlarının sayısı — ek yazım yok)
        int monMax = clamp(settings.getInt(KEY_MONITOR_PER_MINUTE, 30), 1, 600);
        long recent = eventRepo.countPingsSince(m.getId(), HeartbeatAlarmText.iso(now - 60_000L));
        if (recent >= monMax) {
            noteRejected(m, HeartbeatRejectionRecorder.REASON_RATE_LIMITED, r, ip);
            throw rateLimited(60_000L, Msg.t(
                    "Bu izlemeye çok sık nabız gönderiliyor (dakikada en çok " + monMax + ") · Fazlası kaydedilmez · İşin "
                            + "döngüde sinyal göndermediğini denetleyin.",
                    "Heartbeats are sent to this monitor too often (at most " + monMax + " per minute) · The excess is not "
                            + "recorded · Check that the job does not signal in a loop."));
        }
        // 9. Gövde
        Body b = parseBody(r, key);
        String signal = r.signal();
        if (SIGNAL_SUCCESS.equals(signal) && b.exitCode() != null && b.exitCode() != 0) signal = SIGNAL_FAIL;
        // 10. Yazım
        return write(m, signal, b, ip, HeartbeatMessage.cleanUserAgent(r.userAgent()), now);
    }

    private Refusal rateLimited(long waitMs, String message) {
        long s = Math.max(1L, (waitMs + 999) / 1000);
        return new Refusal(429, CODE_RATE_LIMITED, null, message, s, "rate_limited");
    }

    // ── Gövde ────────────────────────────────────────────────────────────────

    record Body(String runId, Integer exitCode, String message) {}

    Body parseBody(Request r, String presentedKey) {
        String runId = blankToNull(r.runIdHeader());
        Integer exit = null;
        if (r.exitCodeHeader() != null && !r.exitCodeHeader().isBlank()) exit = parseExit(r.exitCodeHeader().strip(), "exit_code");
        String raw = r.body() == null || r.body().length == 0 ? null : new String(r.body(), StandardCharsets.UTF_8);
        String message = null;
        String ct = r.contentType() == null ? "" : r.contentType().toLowerCase(Locale.ROOT);
        if (raw != null && ct.startsWith("application/json")) {
            JsonNode n;
            try {
                n = json.readTree(raw);
            } catch (Exception e) {
                throw bad("body", Msg.t("Gövde geçerli bir JSON değil · application/json gövdesi {message, run_id, exit_code} "
                                + "nesnesi olmalı · Gövdeyi düzeltin ya da düz metin gönderin.",
                        "The body is not valid JSON · An application/json body must be a {message, run_id, exit_code} object "
                                + "· Fix the body or send plain text."));
            }
            if (n == null || !n.isObject())
                throw bad("body", Msg.t("Gövde bir JSON nesnesi olmalı · Beklenen biçim {message, run_id, exit_code} · Gövdeyi düzeltin.",
                        "The body must be a JSON object · The expected form is {message, run_id, exit_code} · Fix the body."));
            JsonNode mm = n.get("message");
            if (mm != null && !mm.isNull()) {
                if (!mm.isTextual()) throw bad("message", Msg.t("message metin olmalı · Sayı ya da nesne kabul edilmez · Değeri metin olarak gönderin.",
                        "message must be text · Numbers or objects are not accepted · Send the value as text."));
                message = mm.asText();
            }
            JsonNode rn = n.get("run_id");
            if (rn != null && !rn.isNull()) {
                String bodyRun = rn.isTextual() ? rn.asText().strip() : rn.isNumber() ? rn.asText() : null;
                if (bodyRun == null) throw bad("run_id", runIdText());
                if (runId != null && !runId.equals(bodyRun)) throw bad("run_id", Msg.t(
                        "run_id başlıkta ve gövdede farklı · İki değer aynı olmalı · Yalnız birini gönderin.",
                        "run_id differs between the header and the body · The two values must match · Send only one."));
                runId = bodyRun.isEmpty() ? runId : bodyRun;
            }
            JsonNode en = n.get("exit_code");
            if (en != null && !en.isNull()) {
                Integer be;
                if (en.isIntegralNumber() && en.canConvertToInt()) be = en.intValue();
                else if (en.isTextual()) be = parseExit(en.asText().strip(), "exit_code");
                else throw bad("exit_code", exitText());
                if (exit != null && !exit.equals(be)) throw bad("exit_code", Msg.t(
                        "exit_code başlıkta ve gövdede farklı · İki değer aynı olmalı · Yalnız birini gönderin.",
                        "exit_code differs between the header and the body · The two values must match · Send only one."));
                exit = be;
            }
        } else if (raw != null) {
            message = raw;
        }
        if (runId != null && !validRunId(runId)) throw bad("run_id", runIdText());
        int maxChars = clamp(settings.getInt(KEY_MAX_MESSAGE, 500), 0, HeartbeatMessage.MAX_STORED_CHARS);
        return new Body(runId, exit, HeartbeatMessage.clean(message, presentedKey, maxChars));
    }

    static boolean validRunId(String s) {
        if (s == null || s.isEmpty() || s.length() > RUN_ID_MAX) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == ':' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private Integer parseExit(String s, String field) {
        try {
            if (s.length() > 11) throw new NumberFormatException();
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw bad(field, exitText());
        }
    }

    private static String exitText() {
        return Msg.t("Çıkış kodu bir tam sayı olmalı · Değer −2147483648 ile 2147483647 arasında olmalı · İşin çıkış kodunu ($?) olduğu gibi gönderin.",
                "The exit code must be an integer · The value must be between −2147483648 and 2147483647 · Send the job's exit code ($?) as it is.");
    }

    private static String runIdText() {
        return Msg.t("run_id geçersiz · En çok " + RUN_ID_MAX + " karakter; yalnız harf, rakam ve . _ : - · Daha kısa, düz bir çalışma kimliği gönderin.",
                "run_id is invalid · At most " + RUN_ID_MAX + " characters; letters, digits and . _ : - only · Send a shorter, plain run id.");
    }

    private static Refusal bad(String field, String message) {
        return new Refusal(400, CODE_VALIDATION, field, message, 0, "bad_request");
    }

    /**
     * Sorgu dizgisinde anahtar var mı (doğrusal, düzenli ifade yok): {@code hbk_} herhangi bir yerde ya da adı
     * {@code key} / {@code token} / {@code secret} / {@code api_key} / {@code api-key} / {@code apikey} ile başlayan parametre.
     */
    static boolean keyInQuery(String query) {
        if (query == null || query.isEmpty()) return false;
        String q = (query.length() > QUERY_SCAN_MAX ? query.substring(0, QUERY_SCAN_MAX) : query).toLowerCase(Locale.ROOT);
        if (q.contains("hbk_") || q.contains("hbk%5f")) return true;
        int i = 0;
        while (i <= q.length()) {
            int amp = q.indexOf('&', i);
            int end = amp < 0 ? q.length() : amp;
            int eq = q.indexOf('=', i);
            String name = (eq >= 0 && eq < end ? q.substring(i, eq) : q.substring(i, end)).strip();
            if (name.startsWith("key") || name.startsWith("token") || name.startsWith("secret") || name.startsWith("api_key")
                    || name.startsWith("api-key") || name.startsWith("apikey")) return true;
            if (amp < 0) break;
            i = amp + 1;
        }
        return false;
    }

    /** Kayıtlı izinli kaynak listesi (gevşek okuma; okunamayan değer = hiçbir şeyle eşleşmeyen liste — açık başarısızlık yok). */
    public static List<String> allowedSources(String json) {
        if (json == null || json.isBlank() || "[]".equals(json.strip())) return List.of();
        try {
            JsonNode n = new ObjectMapper().readTree(json);
            if (n == null || !n.isArray()) return List.of(IpAllowList.NONE);
            List<String> out = new ArrayList<>();
            for (JsonNode e : n) {
                String v = e == null || !e.isTextual() ? null : IpAllowList.normalizeEntry(e.asText());
                out.add(v == null ? IpAllowList.NONE : v);
            }
            return out;
        } catch (Exception e) {
            return List.of(IpAllowList.NONE);
        }
    }

    // ── Yazım ────────────────────────────────────────────────────────────────

    private Accepted write(HeartbeatMonitor m, String signal, Body b, String ip, String userAgent, long now) {
        boolean paused = !Boolean.TRUE.equals(m.getActive());
        Set<LocalDate> days = safeHolidays();
        HeartbeatEvaluator.Row before = HeartbeatEvaluator.of(m);
        boolean terminal = SIGNAL_SUCCESS.equals(signal) || SIGNAL_FAIL.equals(signal);
        // Aynı çalışmanın tekrar gönderimi (aynı run_id + sinyal, yarım periyot içinde, araya yeni çalışma girmemiş): satır
        // yazılmaz, durum değişmez — çift sayılmaz. Aynı run_id SONRAKİ çalışmada yeni satırdır (inceleme 2026-12-03).
        HeartbeatEvent retryOf = b.runId() == null ? null : retryOf(m, before, signal, b.runId(), paused, now);
        if (retryOf != null) {
            Long due = paused ? null : HeartbeatSchedule.dueMs(before.spec(),
                    HeartbeatSchedule.anchor(before.lastTerminalMs(), before.armedMs()), before.graceSeconds(), days);
            // Tekrar gönderim ilk gönderimle aynı yanıtı verir: "çok kısa bitti" satırı FAIL olarak saklıdır ama iş SUCCESS
            // göndermişti — yanıtta gönderilen sinyal + değerlendirme (evaluated_as) ayrı döner.
            String storedRetry = retryOf.getSignal() == null ? signal : retryOf.getSignal();
            boolean shortRunRetry = HeartbeatEvent.REASON_SHORT_RUN.equals(retryOf.getReason());
            return new Accepted(shortRunRetry ? signal : storedRetry, true, paused,
                    HeartbeatAlarmText.iso(now), HeartbeatAlarmText.iso(due),
                    HeartbeatAlarmText.iso(HeartbeatSchedule.deadlineMs(due, before.graceSeconds())), retryOf.getReason(),
                    shortRunRetry ? storedRetry : null);
        }
        Long runStart = terminal ? pairedStart(m, before, b.runId(), now) : null;
        // Duraklatılmış izleme: yalnız geçmiş — beklenti yok, sonuç SAYILMAZ (ok / late / beklenen an boş)
        HeartbeatEvaluator.Answer ans = terminal && !paused ? HeartbeatEvaluator.answer(before, now, runStart, days) : null;
        boolean late = ans != null && ans.late();
        Long durationMs = runStart == null ? null : Math.max(0L, now - runStart);
        // "Çok kısa bitti" (2026-12-25, varsayılan kapalı): yalnız eşik tanımlı VE süre biliniyorsa (eşleşen START) başarı
        // FAIL olarak yazılır — mevcut FAIL alarmı / sayımı / postaları kendiliğinden izler. Tekillik anahtarı ÖZGÜN sinyalle.
        String stored = signal;
        String reason = null;
        String message = b.message();
        if (SIGNAL_SUCCESS.equals(signal) && !paused
                && HeartbeatEvaluator.shortRun(m.getMinRuntimeSeconds(), durationMs)) {
            stored = SIGNAL_FAIL;
            reason = HeartbeatEvent.REASON_SHORT_RUN;
            message = shortRunMessage(durationMs, m.getMinRuntimeSeconds(), b.message());
        }
        final String storedSignal = stored;
        final String storedMessage = message;
        Long newDue = terminal ? HeartbeatSchedule.dueMs(before.spec(), HeartbeatSchedule.anchor(now, before.armedMs()),
                before.graceSeconds(), days) : null;

        HeartbeatEvent e = new HeartbeatEvent();
        e.setMonitorId(m.getId());
        e.setReceivedMs(now);
        e.setReceivedAt(HeartbeatAlarmText.iso(now));
        e.setSignal(storedSignal);
        e.setReason(reason);
        e.setOk(ans != null ? (SIGNAL_SUCCESS.equals(storedSignal) && !late) : null);
        e.setLate(ans != null ? late : null);
        e.setExpectedAt(ans == null ? null : HeartbeatAlarmText.iso(ans.expectedMs()));
        e.setDurationMs(durationMs);
        e.setRunId(b.runId());
        e.setExitCode(b.exitCode());
        e.setMessage(storedMessage);
        e.setSourceIp(fit(ip, 50));
        e.setUserAgent(userAgent);
        e.setDedupeKey(runKey(m.getId(), signal, b.runId(), before, paused, now));
        // Geç sonuç bir dönemi cevaplıyorsa o vadenin MISSED satırı artık sonuç sayılmaz — dönem bir kez sayılır
        String answeredMiss = ans != null && late && ans.expectedMs() != null
                ? HeartbeatSweep.missKey(m.getId(), ans.expectedMs()) : null;

        boolean duplicate;
        try {
            duplicate = Boolean.TRUE.equals(inTx(() -> {
                eventRepo.saveAndFlush(e);
                if (paused) return false;   // duraklatılmış izleme: yalnız geçmiş, canlı durum ve karar yok
                switch (storedSignal) {
                    case SIGNAL_SUCCESS -> monitorRepo.recordSuccess(m.getId(), now, late, b.runId(), durationMs, b.exitCode(),
                            storedMessage, fit(ip, 50), newDue);
                    case SIGNAL_FAIL -> monitorRepo.recordFail(m.getId(), now, b.runId(), durationMs, b.exitCode(), storedMessage,
                            fit(ip, 50), newDue);
                    default -> monitorRepo.recordStart(m.getId(), now, b.runId(), fit(ip, 50));
                }
                if (answeredMiss != null) eventRepo.clearMissedResult(answeredMiss);
                return false;
            }));
        } catch (DataIntegrityViolationException dup) {
            if (e.getDedupeKey() == null) throw dup;
            duplicate = true;   // aynı çalışmanın aynı sinyali zaten kayıtlı (yarışan iki kopya) — durum değişmez
        }
        if (!duplicate && terminal) recordActivity(m, e);
        Long due = paused ? null : (terminal ? newDue : m.getDueMs());
        // Yanıtın "signal"i işin gönderdiğidir; "çok kısa bitti"de saklanan sonuç evaluated_as = FAIL olarak ayrı döner
        return new Accepted(signal, duplicate, paused, HeartbeatAlarmText.iso(now), HeartbeatAlarmText.iso(due),
                HeartbeatAlarmText.iso(HeartbeatSchedule.deadlineMs(due, before.graceSeconds())), reason,
                storedSignal.equals(signal) ? null : storedSignal);
    }

    /** "Çok kısa bitti" iletisi: sistem cümlesi + (varsa) işin kendi iletisi; saklama sınırına sığdırılır. */
    static String shortRunMessage(long durationMs, int minSeconds, String jobMessage) {
        String head = "Çalıştırma çok kısa sürdü (" + (durationMs / 1000) + " sn < en az " + minSeconds + " sn)";
        String all = jobMessage == null || jobMessage.isBlank() ? head : head + " · " + jobMessage;
        return HeartbeatMessage.clip(all, HeartbeatMessage.MAX_STORED_CHARS);
    }

    private Object inTx(java.util.function.Supplier<Object> body) {
        if (tx == null) return body.get();
        return tx.execute(s -> body.get());
    }

    /**
     * run_id'li sinyalin tekillik anahtarı: {@code run:<izleme>:<SİNYAL>:<runId>#<dönem>}. Dönem = sinyalden ÖNCEKİ canlı durum
     * (sonuç sinyali: son sonuç anı; START: son başlangıç anı; yoksa 0) — aynı run_id bir sonraki çalışmada başka anahtar
     * üretir, aynı çalışmanın yarışan iki kopyası (iki pod, aynı önceki durum) AYNI anahtarı üretir ve tekil dizin birini
     * keser. Duraklatılmış izlemede durum ilerlemez: dönem {@code p<alınma anı>}. run_id yoksa null (tekillik yok).
     * {@code #} run_id'de geçemez — anahtar belirsiz değil; uzunluk en çok 4 + 19 + 1 + 7 + 1 + 64 + 2 + 19 &lt; 120.
     */
    static String runKey(Long monitorId, String signal, String runId, HeartbeatEvaluator.Row before, boolean paused, long now) {
        if (runId == null) return null;
        String epoch;
        if (paused) epoch = "p" + now;
        else if (SIGNAL_START.equals(signal)) epoch = String.valueOf(before.lastStartMs() == null ? 0L : before.lastStartMs());
        else epoch = String.valueOf(before.lastTerminalMs() == null ? 0L : before.lastTerminalMs());
        return "run:" + monitorId + ":" + signal + ":" + runId + "#" + epoch;
    }

    /**
     * Aynı çalışmanın tekrar gönderimi mi: aynı (run_id, sinyal) olayı {@link HeartbeatSchedule#retryWindowMs yarım periyot}
     * içinde kayıtlı VE araya yeni bir çalışma girmemiş (sonuç sinyali: o olaydan sonra START yok; START: çalışma hâlâ açık ve
     * o başlangıç). Duraklatılmış izlemede durum ilerlemediği için yalnız pencereye bakılır. Okuma hatası = tekrar değil (satır
     * yazılır; yarışan kopyayı tekil anahtar keser).
     */
    private HeartbeatEvent retryOf(HeartbeatMonitor m, HeartbeatEvaluator.Row before, String signal, String runId,
                                   boolean paused, long now) {
        long window = HeartbeatSchedule.retryWindowMs(before.spec());
        HeartbeatEvent prev;
        try {
            String since = HeartbeatAlarmText.iso(now - window - 1_000L);
            List<HeartbeatEvent> rows = eventRepo.latestRunSignal(m.getId(), signal, runId, since);
            prev = rows == null || rows.isEmpty() ? null : rows.get(0);
            // Gerçek bir /fail, "çok kısa bitti" diye FAIL yazılmış başarının tekrarı değildir (özgün sinyal başkaydı)
            if (prev != null && SIGNAL_FAIL.equals(signal) && HeartbeatEvent.REASON_SHORT_RUN.equals(prev.getReason())) prev = null;
            // "Çok kısa bitti" FAIL olarak yazılmış başarının tekrarı da tekrardır — yoksa ikinci kopya (süre artık
            // eşleşmediği için) başarı olarak yazılırdı. Yalnız eşik tanımlıysa okunur (ek sorgu yok).
            if (prev == null && SIGNAL_SUCCESS.equals(signal) && m.getMinRuntimeSeconds() != null) {
                List<HeartbeatEvent> fails = eventRepo.latestRunSignal(m.getId(), SIGNAL_FAIL, runId, since);
                HeartbeatEvent f = fails == null || fails.isEmpty() ? null : fails.get(0);
                if (f != null && HeartbeatEvent.REASON_SHORT_RUN.equals(f.getReason())) prev = f;
            }
        } catch (RuntimeException ex) {
            log.debug("nabız tekrar denetimi okunamadı (izleme={}): {}", m.getId(), ex.getClass().getSimpleName());
            return null;
        }
        if (prev == null || prev.getReceivedMs() == null || now - prev.getReceivedMs() > window) return null;
        long p = prev.getReceivedMs();
        if (paused) return prev;
        if (SIGNAL_START.equals(signal)) {
            return HeartbeatEvaluator.runOpen(before.lastStartMs(), before.lastTerminalMs()) && before.lastStartMs() <= p
                    ? prev : null;
        }
        return before.lastStartMs() == null || before.lastStartMs() <= p ? prev : null;
    }

    /**
     * Sonuç sinyalinin eşleştiği başlangıç: bu çalışmanın (önceki sonuçtan SONRA gelen) aynı {@code run_id}'li START'ı; yoksa
     * son sonuçtan sonraki en son START. Her ikisi de azami süre ile 24 sa'in büyüğü içinde. Bulunamazsa null (süre bilinmez).
     */
    private Long pairedStart(HeartbeatMonitor m, HeartbeatEvaluator.Row before, String runId, long now) {
        long window = Math.max(PAIR_WINDOW_MS, m.getMaxRuntimeSeconds() == null ? 0L : m.getMaxRuntimeSeconds() * 1000L);
        if (runId != null) {
            try {
                List<HeartbeatEvent> rows = eventRepo.latestRunSignal(m.getId(), SIGNAL_START, runId,
                        HeartbeatAlarmText.iso(now - window));
                HeartbeatEvent s = rows == null || rows.isEmpty() ? null : rows.get(0);
                if (s != null && s.getReceivedMs() != null && s.getReceivedMs() <= now
                        && (before.lastTerminalMs() == null || s.getReceivedMs() > before.lastTerminalMs())) {
                    return s.getReceivedMs();
                }
            } catch (RuntimeException ex) {
                log.debug("nabız başlangıç eşlemesi okunamadı (izleme={}): {}", m.getId(), ex.getClass().getSimpleName());
            }
        }
        Long start = m.getLastStartMs();
        if (!HeartbeatEvaluator.runOpen(start, m.getLastTerminalMs())) return null;
        return start <= now && now - start <= window ? start : null;
    }

    private void recordActivity(HeartbeatMonitor m, HeartbeatEvent e) {
        if (activity == null) return;
        try {
            activity.recordCheck(ActivityLogService.HEARTBEAT, m.getId(), m.getName(), m.getName(), m.getTeamId(), false,
                    "heartbeat", activityResult(e, null), ActivityLogService.refs(e));
        } catch (Exception ex) {
            log.debug("nabız etkinlik satırı atlandı (izleme={}): {}", m.getId(), ex.getClass().getSimpleName());
        }
    }

    /** Etkinlik satırının sonuç haritası (ileti GİRMEZ). */
    static Map<String, Object> activityResult(HeartbeatEvent e, String expectedClock) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("signal", e.getSignal());
        r.put("late", Boolean.TRUE.equals(e.getLate()));
        r.put("duration_ms", e.getDurationMs());
        r.put("exit_code", e.getExitCode());
        r.put("expected_clock", expectedClock);
        return r;
    }

    private Set<LocalDate> safeHolidays() {
        try {
            return holidays == null ? Set.of() : holidays.days();
        } catch (Exception e) {
            return Set.of();
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    static String fit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
