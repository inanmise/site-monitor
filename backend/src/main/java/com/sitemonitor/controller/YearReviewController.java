package com.sitemonitor.controller;

import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.yearreview.YearReviewMailService;
import com.sitemonitor.service.yearreview.YearReviewService;
import com.sitemonitor.service.yearreview.YearReviewTexts;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Yıl Özeti ({@code ?tab=yearreview}, 2026-12-31). Okuma: YALNIZ yönetici rolü (genel yönetici + takım-kapsamlı
 * müdür) ve {@code year_review.read} — kurum geneli rakamlar gösterilir; USER / TEAM_ADMIN / AUDIT 403. Metin
 * düzenleme, yeniden hesaplama, {@code .eml} ve test postası yalnız GENEL yönetici.
 */
@RestController
@RequestMapping("/api/year-review")
public class YearReviewController {

    static final String PERM = "year_review.read";
    static final String RESOURCE = "YEAR_REVIEW";

    private final YearReviewService reviews;
    private final YearReviewTexts texts;
    private final YearReviewMailService mails;
    private final PermissionService permissionService;
    private final AuditService auditService;

    public YearReviewController(YearReviewService reviews, YearReviewTexts texts, YearReviewMailService mails,
                                PermissionService permissionService, AuditService auditService) {
        this.reviews = reviews;
        this.texts = texts;
        this.mails = mails;
        this.permissionService = permissionService;
        this.auditService = auditService;
    }

    // ── Yetki ───────────────────────────────────────────────────────────────────────────────

    /** Yönetici rolü + izin; değilse 403 (SecurityException). */
    void requireRead(HttpSession session) {
        Object role = session == null ? null : session.getAttribute("systemRole");
        if (!"ADMIN".equals(role)) {
            throw new SecurityException(Msg.t("Yıl Özeti'ni yalnız yöneticiler görebilir.",
                    "Only administrators can see the Year in Review."));
        }
        permissionService.require(session, PERM, "view");
    }

    /** Okuma + genel yönetici; değilse 403. */
    void requireGlobalAdmin(HttpSession session) {
        requireRead(session);
        if (!SessionScope.isGlobalAdmin(session)) {
            throw new SecurityException(Msg.t("Bu işlemi yalnız genel yöneticiler yapabilir.",
                    "Only global administrators can do this."));
        }
    }

    /**
     * Kaydı yapanın gösterim adı. Kullanıcı adı (sicil olabilir) ASLA kullanılmaz: gösterim adı yoksa nötr etiket
     * {@link #NEUTRAL_ACTOR} yazılır.
     */
    static String actor(HttpSession session) {
        Object dn = session == null ? null : session.getAttribute("displayName");
        if (dn instanceof String s && !s.isBlank()) return s.strip();
        return NEUTRAL_ACTOR;
    }

    /** Gösterim adı olmayan genel yönetici için saklanan nötr etiket (sicil yerine). */
    static final String NEUTRAL_ACTOR = "Genel yönetici";

    /**
     * Kişi adları (dondurma / yeniden hesap ve metin kaydı yapan genel yöneticinin gösterim adı) yalnız genel
     * yöneticiye gider; takım kapsamlı müdür yalnız tarihleri görür.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withoutNames(Map<String, Object> data) {
        data.remove("frozen_by_name");
        data.remove("updated_by_name");
        if (data.get("texts") instanceof Map<?, ?> t) {
            Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) t);
            copy.remove("updated_by_name");
            data.put("texts", copy);
        }
        return data;
    }

    private static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }

    private static ResponseEntity<Map<String, Object>> busy() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", "YEAR_REVIEW_BUSY");
        body.put("error", Msg.t("Yıl özeti şu anda hesaplanıyor; birkaç saniye sonra yeniden deneyin.",
                "The Year in Review is being calculated right now; try again in a few seconds."));
        body.put("retry_after_seconds", 5);
        return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "5").body(body);
    }

    // ── Okuma ───────────────────────────────────────────────────────────────────────────────

    @GetMapping("/years")
    public ResponseEntity<Map<String, Object>> years(HttpSession session) {
        requireRead(session);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("years", reviews.years());
        m.put("current_year", reviews.currentYear());
        m.put("first_year", YearReviewService.FIRST_YEAR);
        m.put("can_edit", SessionScope.isGlobalAdmin(session));
        return ok(m);
    }

    @GetMapping("/{year}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable int year,
                                                   @RequestParam(value = "fresh", required = false) String fresh,
                                                   @RequestParam(value = "lang", required = false) String lang,
                                                   HttpSession session) {
        requireRead(session);
        boolean f = "1".equals(fresh) || "true".equalsIgnoreCase(fresh);
        try {
            Map<String, Object> data = new LinkedHashMap<>(reviews.get(year, f, YearReviewTexts.normLang(lang)));
            boolean global = SessionScope.isGlobalAdmin(session);
            if (!global) withoutNames(data);
            data.put("can_edit", global);
            data.put("can_recompute", global);
            return ok(data);
        } catch (YearReviewService.BusyException e) {
            return busy();
        }
    }

    @GetMapping("/{year}/texts")
    public ResponseEntity<Map<String, Object>> getTexts(@PathVariable int year,
                                                        @RequestParam(value = "lang", required = false) String lang,
                                                        HttpSession session) {
        requireRead(session);
        requireYear(year);
        Map<String, Object> m = new LinkedHashMap<>(texts.read(year, YearReviewTexts.normLang(lang)).toMap());
        if (!SessionScope.isGlobalAdmin(session)) withoutNames(m);
        return ok(m);
    }

    // ── Yazma (genel yönetici) ──────────────────────────────────────────────────────────────

    @PutMapping("/{year}/texts")
    public ResponseEntity<Map<String, Object>> saveTexts(@PathVariable int year,
                                                         @RequestParam(value = "lang", required = false) String lang,
                                                         @RequestBody Map<String, Object> body, HttpSession session) {
        requireGlobalAdmin(session);
        requireYear(year);
        String l = YearReviewTexts.normLang(lang);
        YearReviewTexts.SaveResult r = texts.save(year, l, body == null ? Map.of() : body, actor(session));
        if (!r.changed().isEmpty()) {
            auditService.recordAction("YEAR_REVIEW_TEXT_SAVE", session, RESOURCE, String.valueOf(year),
                    AuditDetail.of("year", year, "lang", l, "fields", String.join(",", r.changed())), null);
        }
        Map<String, Object> m = new LinkedHashMap<>(r.texts().toMap());
        m.put("changed", r.changed());
        return ok(m);
    }

    @PostMapping("/{year}/recompute")
    public ResponseEntity<Map<String, Object>> recompute(@PathVariable int year,
                                                         @RequestParam(value = "lang", required = false) String lang,
                                                         HttpSession session) {
        requireGlobalAdmin(session);
        try {
            Map<String, Object> result = reviews.recompute(year, actor(session));
            Object refreshed = result == null ? null : result.get("refreshed_sections");
            auditService.recordAction("YEAR_REVIEW_RECOMPUTE", session, RESOURCE, String.valueOf(year),
                    refreshed instanceof java.util.Collection<?> c
                            ? AuditDetail.of("year", year, "refreshed", c.size())
                            : AuditDetail.of("year", year), null);
            Map<String, Object> data = new LinkedHashMap<>(reviews.get(year, false, YearReviewTexts.normLang(lang)));
            if (refreshed != null) data.put("refreshed_sections", refreshed);
            data.put("can_edit", true);
            data.put("can_recompute", true);
            return ok(data);
        } catch (YearReviewService.BusyException e) {
            return busy();
        }
    }

    @GetMapping("/{year}/eml")
    public ResponseEntity<?> eml(@PathVariable int year,
                                 @RequestParam(value = "lang", required = false) String lang,
                                 HttpSession session) {
        requireGlobalAdmin(session);
        String l = YearReviewTexts.normLang(lang);
        byte[] bytes;
        try {
            bytes = mails.eml(year, l);
        } catch (YearReviewService.BusyException e) {
            return busy();
        }
        auditService.recordAction("YEAR_REVIEW_EML_EXPORT", session, RESOURCE, String.valueOf(year),
                AuditDetail.of("year", year, "lang", l, "bytes", bytes.length), null);
        String name = YearReviewMailService.emlFileName(year, l);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.parseMediaType("message/rfc822"))
                .body(bytes);
    }

    @PostMapping("/{year}/test-mail")
    public ResponseEntity<Map<String, Object>> testMail(@PathVariable int year,
                                                        @RequestParam(value = "lang", required = false) String lang,
                                                        HttpSession session) {
        requireGlobalAdmin(session);
        requireYear(year);
        String l = YearReviewTexts.normLang(lang);
        Object un = session.getAttribute("username");
        YearReviewMailService.TestResult r;
        try {
            r = mails.sendTest(year, l, un == null ? null : String.valueOf(un), actor(session));
        } catch (YearReviewMailService.RateLimitedException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("code", "RATE_LIMITED");
            body.put("error", Msg.t("Dakikada en çok " + YearReviewMailService.TEST_PER_MINUTE
                            + " test postası gönderilebilir; " + e.retryAfterSeconds() + " sn sonra yeniden deneyin.",
                    "At most " + YearReviewMailService.TEST_PER_MINUTE + " test e-mails per minute; try again in "
                            + e.retryAfterSeconds() + " s."));
            body.put("retry_after_seconds", e.retryAfterSeconds());
            return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()))
                    .body(body);
        } catch (YearReviewService.BusyException e) {
            return busy();
        }
        Map<String, Object> res = YearReviewMailService.resultMap(r);
        auditService.recordAction("YEAR_REVIEW_TEST_MAIL", session, RESOURCE, String.valueOf(year),
                AuditDetail.of("year", year, "lang", l, "result", res.get("result")), null);
        return ok(res);
    }

    private void requireYear(int year) {
        if (!reviews.validYear(year)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.CodedNotFoundException("YEAR_REVIEW_NOT_FOUND",
                    Msg.t("Bu yıl için özet yok.", "There is no summary for this year."));
        }
    }
}
