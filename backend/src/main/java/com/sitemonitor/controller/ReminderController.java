package com.sitemonitor.controller;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility;
import com.sitemonitor.service.reminder.ReminderRules;
import com.sitemonitor.service.reminder.ReminderService;
import com.sitemonitor.service.reminder.ReminderService.Completion;
import com.sitemonitor.service.reminder.ReminderService.ImageHead;
import com.sitemonitor.service.reminder.ReminderService.Viewer;
import com.sitemonitor.service.techerror.TechErrorImageValidator;
import com.sitemonitor.service.userref.UserPublicIds;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Hatırlatmalar ({@code ?tab=reminders}). İzin gerekli ama yeterli değil: takım hatırlatması = takımın KENDİ kapsamı
 * (görüş / yönetim / üyelik; paylaşım ve 7/24 genişletmez), kişisel hatırlatma = yalnız sahibi. Görünmeyen kayıt 404.
 */
@RestController
@RequestMapping("/api/reminders")
public class ReminderController {

    static final String R_READ = "reminders.read";
    static final String R_MANAGE = "reminders.manage";
    static final int UPLOADS_PER_MINUTE = 30;
    static final long WINDOW_MS = 60_000L;
    static final String RESOURCE = "REMINDER";
    static final String RESOURCE_LIST = "REMINDER_LIST";

    private final ReminderService svc;
    private final PermissionService permissionService;
    private final AuditService auditService;

    @Autowired(required = false)
    UserPublicIds publicIds;

    final OnCallRoutineController.SlidingLimiter uploads =
            new OnCallRoutineController.SlidingLimiter(UPLOADS_PER_MINUTE, WINDOW_MS);
    LongSupplier clock = System::currentTimeMillis;

    public ReminderController(ReminderService svc, PermissionService permissionService, AuditService auditService) {
        this.svc = svc;
        this.permissionService = permissionService;
        this.auditService = auditService;
    }

    // ── Görüntüleyici ───────────────────────────────────────────────────────────────────────────

    /** Okuma izni yoksa 403; varsa oturumun hatırlatma görüntüleyicisi. */
    Viewer viewer(HttpSession session) {
        if (!permissionService.allows(session, R_READ, "view")) {
            throw new SecurityException(Msg.t("Hatırlatmaları görme yetkiniz yok.", "You don't have permission to see reminders."));
        }
        return buildViewer(session, permissionService.allows(session, R_MANAGE, "edit"), publicIds);
    }

    static Viewer buildViewer(HttpSession session, boolean canManage, UserPublicIds ids) {
        Set<Long> read = SessionScope.isGlobalViewer(session) ? null : OnCallRoutineVisibility.ownTeamIds(session);
        Set<Long> write = null;
        if (!SessionScope.isGlobalAdmin(session)) {
            write = new HashSet<>();
            List<Long> m = SessionScope.manageTeamIds(session);
            if (m != null) write.addAll(m);
            write.addAll(SessionScope.memberTeamIds(session));
            write.remove(null);
        }
        Long uid = OnCallRoutineController.userId(session);
        Object dn = session == null ? null : session.getAttribute("displayName");
        Object un = session == null ? null : session.getAttribute("username");
        String name = dn instanceof String s && !s.isBlank() ? s : (un == null ? null : String.valueOf(un));
        return new Viewer(uid, name, read, write, canManage, raw -> {
            if (raw == null) return null;
            if (raw instanceof String s && s.isBlank()) return null;
            try {
                return UserPublicIds.resolve(ids, raw, session);
            } catch (RuntimeException e) {
                return null;
            }
        });
    }

    // ── Okuma ───────────────────────────────────────────────────────────────────────────────────

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(HttpSession session) {
        return OnCallRoutineController.ok(svc.list(viewer(session)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable Long id, HttpSession session) {
        return OnCallRoutineController.ok(svc.get(viewer(session), id));
    }

    @GetMapping("/team-members")
    public ResponseEntity<Map<String, Object>> teamMembers(@RequestParam("team") Long team, HttpSession session) {
        List<Map<String, Object>> rows = svc.teamMembers(viewer(session), team);
        return OnCallRoutineController.okList(rows);
    }

    // ── Yazma ───────────────────────────────────────────────────────────────────────────────────

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> body, HttpSession session) {
        Map<String, Object> r = svc.create(viewer(session), body == null ? Map.of() : body);
        auditService.recordAction("REMINDER_CREATE", session, RESOURCE, String.valueOf(r.get("id")),
                AuditDetail.of("title", personalSafe(r, "title"), "owner_type", r.get("owner_type"), "team_id", r.get("team_id")), null);
        return OnCallRoutineController.ok(r);
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                      HttpSession session) {
        Map<String, Object> b = body == null ? Map.of() : body;
        Map<String, Object> r = svc.update(viewer(session), id, b);
        List<String> keys = b.keySet().stream().filter(k -> !"version".equals(k)).sorted().toList();
        auditService.recordAction("REMINDER_UPDATE", session, RESOURCE, String.valueOf(id),
                AuditDetail.of("title", personalSafe(r, "title"), "fields", String.join(",", keys)), null);
        return OnCallRoutineController.ok(r);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id, HttpSession session) {
        svc.delete(viewer(session), id);
        auditService.recordAction("REMINDER_DELETE", session, RESOURCE, String.valueOf(id), AuditDetail.of("id", id), null);
        return OnCallRoutineController.ok(new LinkedHashMap<>(Map.of("deleted", true)));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<Map<String, Object>> complete(@PathVariable Long id,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        HttpSession session) {
        Completion c = svc.complete(viewer(session), id, body == null ? Map.of() : body);
        auditService.recordAction("REMINDER_COMPLETE", session, RESOURCE, String.valueOf(id),
                AuditDetail.of("title", personalSafe(c.reminder(), "title"), "target", c.previousDue(), "advanced", c.advanced(),
                        "next_due_date", c.nextDueDate()), null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reminder", c.reminder());
        data.put("advanced", c.advanced());
        data.put("next_due_date", c.nextDueDate());
        return OnCallRoutineController.ok(data);
    }

    @PostMapping("/{id}/reopen")
    public ResponseEntity<Map<String, Object>> reopen(@PathVariable Long id,
                                                      @RequestBody(required = false) Map<String, Object> body,
                                                      HttpSession session) {
        Map<String, Object> r = svc.reopen(viewer(session), id, body == null ? Map.of() : body);
        auditService.recordAction("REMINDER_REOPEN", session, RESOURCE, String.valueOf(id),
                AuditDetail.of("title", personalSafe(r, "title")), null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reminder", r);
        return OnCallRoutineController.ok(data);
    }

    @PostMapping("/{id}/validity")
    public ResponseEntity<Map<String, Object>> validity(@PathVariable Long id,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        HttpSession session) {
        Object action = body == null ? null : body.get("action");
        Map<String, Object> r = svc.validity(viewer(session), id, action);
        auditService.recordAction("REMINDER_VALIDITY", session, RESOURCE, String.valueOf(id),
                AuditDetail.of("action", String.valueOf(action)), null);
        Map<String, Object> data = new LinkedHashMap<>();
        if (r == null) data.put("deleted", true);
        else data.put("reminder", r);
        return OnCallRoutineController.ok(data);
    }

    /** Alt görev işaretleme içerik düzenlemesidir — denetim kaydı yazılmaz (rutin tikleri gibi). */
    @PostMapping("/{id}/subtasks/{sid}/toggle")
    public ResponseEntity<Map<String, Object>> toggleSubtask(@PathVariable Long id, @PathVariable Long sid,
                                                             @RequestBody(required = false) Map<String, Object> body,
                                                             HttpSession session) {
        Map<String, Object> r = svc.toggleSubtask(viewer(session), id, sid, body == null ? null : body.get("done"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reminder", r);
        return OnCallRoutineController.ok(data);
    }

    // ── Görseller ───────────────────────────────────────────────────────────────────────────────

    @PostMapping("/{id}/images")
    public ResponseEntity<Map<String, Object>> uploadImage(@PathVariable Long id, @RequestParam("file") MultipartFile file,
                                                           HttpSession session) throws IOException {
        Viewer v = viewer(session);
        if (file == null || file.isEmpty()) {
            throw new FieldValidationException("file", Msg.t("Dosya seçilmedi ya da boş.", "No file was chosen, or it's empty."));
        }
        if (file.getSize() > TechErrorImageValidator.MAX_BYTES) {
            throw new FieldValidationException("file", Msg.t(
                    "Görsel en çok 5 MB olabilir. Ekran görüntüsünü küçültüp ya da JPEG olarak kaydedip yeniden yükleyin.",
                    "An image can be at most 5 MB. Make the screenshot smaller or save it as JPEG, then upload it again."));
        }
        long now = clock.getAsLong();
        String key = OnCallRoutineController.userKey(session);
        Long retry = uploads.reserve(key, now);
        if (retry != null) {
            return OnCallRoutineController.tooMany("RATE_LIMITED", Msg.t(
                    "Görsel yükleme sınırına ulaşıldı: kişi başına dakikada en çok " + UPLOADS_PER_MINUTE + " görsel. "
                            + retry + " saniye sonra yeniden deneyin; bu deneme sayılmadı.",
                    "Image upload limit reached: at most " + UPLOADS_PER_MINUTE + " images per person per minute. Try again in "
                            + retry + " seconds; this attempt wasn't counted."), retry);
        }
        Map<String, Object> image;
        try {
            image = svc.uploadImage(v, id, file.getBytes(), file.getOriginalFilename());
        } catch (RuntimeException | IOException e) {
            uploads.refund(key, now);
            throw e;
        }
        auditService.recordAction("REMINDER_IMAGE_ADD", session, RESOURCE, String.valueOf(id),
                AuditDetail.of("image_id", image.get("id"), "size_bytes", image.get("size_bytes")), null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("image", image);
        return OnCallRoutineController.ok(data);
    }

    @DeleteMapping("/{id}/images/{imageId}")
    public ResponseEntity<Map<String, Object>> deleteImage(@PathVariable Long id, @PathVariable Long imageId,
                                                           HttpSession session) {
        svc.deleteImage(viewer(session), id, imageId);
        auditService.recordAction("REMINDER_IMAGE_DELETE", session, RESOURCE, String.valueOf(id),
                AuditDetail.of("image_id", imageId), null);
        return OnCallRoutineController.ok(new LinkedHashMap<>(Map.of("deleted", true)));
    }

    /** Görsel baytları: erişim = hatırlatmanınki; ETag kimlik + boyut + oluşturma anı (yeniden kullanılan kimlik eski bayt vermez). */
    @GetMapping("/images/{imageId}")
    public ResponseEntity<byte[]> image(@PathVariable Long imageId,
                                        @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch,
                                        HttpSession session) {
        ImageHead h = svc.imageHead(viewer(session), imageId);
        String etag = imageEtag(imageId, h.sizeBytes(), h.createdAt());
        if (OnCallRoutineController.etagMatches(ifNoneMatch, etag)) {
            return ResponseEntity.status(304).eTag(etag).header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600").build();
        }
        byte[] data = svc.imageData(imageId);
        if (data == null) throw new java.util.NoSuchElementException(Msg.t("Görsel bulunamadı.", "The image wasn't found."));
        MediaType type = OnCallRoutineController.servedType(h.contentType());
        return ResponseEntity.ok().contentType(type).eTag(etag)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                .header("X-Content-Type-Options", "nosniff")
                .body(data);
    }

    static String imageEtag(Long id, long size, String createdAt) {
        long ms = 0L;
        try {
            if (createdAt != null) ms = Instant.parse(createdAt.endsWith("Z") ? createdAt : createdAt + "Z").toEpochMilli();
        } catch (RuntimeException ignored) {
            ms = createdAt == null ? 0L : createdAt.hashCode();
        }
        return "\"rm-img-" + id + "-" + size + "-" + ms + "\"";
    }

    // ── Listeler ────────────────────────────────────────────────────────────────────────────────

    @PostMapping("/lists")
    public ResponseEntity<Map<String, Object>> createList(@RequestBody Map<String, Object> body, HttpSession session) {
        Map<String, Object> l = svc.createList(viewer(session), body == null ? Map.of() : body);
        auditService.recordAction("REMINDER_LIST_CREATE", session, RESOURCE_LIST, String.valueOf(l.get("id")),
                AuditDetail.of("name", personalSafe(l, "name"), "owner_type", l.get("owner_type"), "team_id", l.get("team_id")), null);
        return OnCallRoutineController.ok(l);
    }

    @PutMapping("/lists/{id}")
    public ResponseEntity<Map<String, Object>> updateList(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                          HttpSession session) {
        Map<String, Object> l = svc.updateList(viewer(session), id, body == null ? Map.of() : body);
        auditService.recordAction("REMINDER_LIST_UPDATE", session, RESOURCE_LIST, String.valueOf(id),
                AuditDetail.of("name", personalSafe(l, "name"), "color", l.get("color")), null);
        return OnCallRoutineController.ok(l);
    }

    @DeleteMapping("/lists/{id}")
    public ResponseEntity<Map<String, Object>> deleteList(@PathVariable Long id, HttpSession session) {
        int moved = svc.deleteList(viewer(session), id);
        auditService.recordAction("REMINDER_LIST_DELETE", session, RESOURCE_LIST, String.valueOf(id),
                AuditDetail.of("moved", moved), null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("moved", moved);
        return OnCallRoutineController.ok(data);
    }

    /**
     * Kişisel hatırlatma / liste içeriği yalnız sahibine aittir: denetim kaydına başlık ya da ad YAZILMAZ (denetçi ve genel
     * yönetici denetim kaydını okur) — yalnız kimlik ve "(kişisel)" işareti.
     */
    static Object personalSafe(Map<String, Object> m, String key) {
        if (m == null) return null;
        return ReminderRules.OWNER_USER.equals(m.get("owner_type")) ? "(kişisel)" : m.get(key);
    }
}
