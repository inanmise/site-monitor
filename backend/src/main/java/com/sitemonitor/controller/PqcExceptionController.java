package com.sitemonitor.controller;

import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.InventoryVisibility;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqcExceptionService;
import com.sitemonitor.service.crypto.PqcOverviewService;
import com.sitemonitor.service.userref.UserPublicIds;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi paket K-D (2026-12-24): kabul edilmiş risk / istisna kaydı — {@code /api/pqc/exceptions}.
 *
 * <p><b>Okuma</b> {@code inventory.list/view}; kapsam Kuantum Geçişi sayfası ile AYNI ({@code scope=all} yalnız org geneli
 * görünürlük açık ve izinliyken). <b>Yazma</b> {@code inventory.crud/edit} + kaydın KENDİ yazma kapısı
 * ({@link SessionScope#canWriteInventoryOwn} — üyelik ya da yönetim): erişim paylaşımı ve 7/24 operatörlüğü yazmayı AÇMAZ.
 * Görünmeyen kayıt 404, görünür ama yazılamaz 403. Denetim {@code PQC_EXCEPTION_CREATE|UPDATE|DELETE}: alan adı, takım,
 * bitiş günü ve değişen ALAN ADLARI (gerekçe metni denetime yazılmaz). Her yazmadan sonra bu pod'un özet önbelleği
 * temizlenir (diğer pod'lar en çok özet önbelleği kadar — 30 sn — eski sayıyı gösterebilir).
 */
@RestController
@RequestMapping("/api/pqc/exceptions")
public class PqcExceptionController {

    private final PqcExceptionService exceptions;
    private final PermissionService permissionService;

    @Autowired(required = false)
    private InventoryVisibility inventoryVisibility;

    @Autowired(required = false)
    private AuditService auditService;

    @Autowired(required = false)
    private PqcOverviewService overviewService;

    @Autowired(required = false)
    UserPublicIds publicIds;

    public PqcExceptionController(PqcExceptionService exceptions, PermissionService permissionService) {
        this.exceptions = exceptions;
        this.permissionService = permissionService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(defaultValue = "mine") String scope, HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> data = new LinkedHashMap<>(exceptions.list(teams));
        boolean canEdit = permissionService.allows(session, "inventory.crud", "edit");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        for (Map<String, Object> it : items) {
            Long team = (Long) it.get("team_id");
            it.put("can_edit", canEdit && SessionScope.canWriteInventoryOwn(session, team));
            if (!SessionScope.canView(session, team)) hidePeople(it);
        }
        data.put("can_edit", canEdit);
        data.put("scope", all ? "all" : "mine");
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /** Yeni istisna: {@code domain} (ya da {@code inventory_id}) + gerekçe + sorumlu + bitiş günü. */
    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody(required = false) Map<String, Object> body,
                                                      HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        Map<String, Object> b = body == null ? Map.of() : body;
        PqcExceptionService.InventoryRef ref = null;
        Object inv = b.get("inventory_id");
        if (inv instanceof Number n && n.longValue() > 0) ref = exceptions.ref(n.longValue());
        else if (b.get("domain") instanceof String d) ref = exceptions.refByDomain(d);
        if (ref == null || !visible(session, ref.teamId())) return notFound();
        requireWrite(session, ref);
        if (exceptions.get(ref.id()) != null) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("success", false);
            e.put("code", "PQC_EXCEPTION_EXISTS");
            e.put("error", Msg.t("Bu sertifika için zaten bir istisna var; onu düzenleyin.",
                    "This certificate already has an exception; edit that one."));
            e.put("inventory_id", ref.id());
            return ResponseEntity.status(409).body(e);
        }
        Map<String, Object> fields = fieldsOf(b);
        fields.put("version", 0);
        return saved(session, ref, exceptions.save(ref, fields, owner(b, session), displayName(session)));
    }

    @PutMapping("/{inventoryId}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable long inventoryId,
                                                      @RequestBody(required = false) Map<String, Object> body,
                                                      HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        PqcExceptionService.InventoryRef ref = exceptions.ref(inventoryId);
        if (ref == null || !visible(session, ref.teamId())) return notFound();
        requireWrite(session, ref);
        if (exceptions.get(ref.id()) == null) return notFound();
        Map<String, Object> b = body == null ? Map.of() : body;
        Map<String, Object> fields = fieldsOf(b);
        fields.put("version", b.get("version"));
        if (fields.get("version") == null) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("version",
                    Msg.t("Sürüm eksik; sayfayı yenileyin.", "The version is missing; reload the page."));
        }
        return saved(session, ref, exceptions.save(ref, fields, owner(b, session), displayName(session)));
    }

    @DeleteMapping("/{inventoryId}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable long inventoryId,
                                                      @RequestParam(required = false) Long version,
                                                      HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        PqcExceptionService.InventoryRef ref = exceptions.ref(inventoryId);
        if (ref == null || !visible(session, ref.teamId())) return notFound();
        requireWrite(session, ref);
        if (version == null || version < 0) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("version",
                    Msg.t("Sürüm eksik; sayfayı yenileyin.", "The version is missing; reload the page."));
        }
        Map<String, Object> gone = exceptions.delete(ref, version);
        if (gone == null) return notFound();
        invalidate();
        audit("PQC_EXCEPTION_DELETE", session, ref, (String) gone.get("end_date"), List.of());
        return ResponseEntity.ok(Map.of("success", true, "data", Map.of("deleted", true, "inventory_id", ref.id())));
    }

    private ResponseEntity<Map<String, Object>> saved(HttpSession session, PqcExceptionService.InventoryRef ref,
                                                      PqcExceptionService.Saved s) {
        if (s.changed()) {
            invalidate();
            audit(s.created() ? "PQC_EXCEPTION_CREATE" : "PQC_EXCEPTION_UPDATE", session, ref,
                    s.exception() == null ? null : (String) s.exception().get("end_date"), s.changedFields());
        }
        Map<String, Object> ex = s.exception() == null ? null : new LinkedHashMap<>(s.exception());
        if (ex != null) ex.put("can_edit", true);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("exception", ex);
        data.put("changed", s.changed());
        data.put("fields", s.changedFields());
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    /**
     * Kişi verisi yalnız KENDİ kapsamına (üyelik / yönetim / genel görüntüleyici) gösterilir (2026-12-31, K-D inceleme #8):
     * erişim paylaşımı, 7/24 operatörlüğü ya da org geneli envanter görünürlüğüyle okuyan kişi istisnanın sorumlusunu,
     * gerekçe metnini ve yazan / güncelleyen adını görmez — "People never shown through a grant" kuralı. Satır
     * {@code people_hidden: true} taşır; arayüz "görme yetkiniz yok" der (ad okunamadı DEMEZ).
     */
    static void hidePeople(Map<String, Object> it) {
        it.put("owner_user_id", null);
        it.put("owner_name", null);
        it.put("owner_active", null);
        it.put("owner_deleted", null);
        it.put("owner_assigned", null);
        it.put("reason", null);
        it.put("created_by_name", null);
        it.put("updated_by_name", null);
        it.put("people_hidden", true);
    }

    /** Gövdeden yalnız tanınan alanlar (gönderilmeyen anahtar = değişmez). */
    private static Map<String, Object> fieldsOf(Map<String, Object> b) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String f : PqcExceptionService.FIELDS) if (b.containsKey(f)) out.put(f, b.get(f));
        return out;
    }

    /** Opak (ya da genel yönetici için sayısal) kişi referansı → kimlik; geçersiz → null. */
    private Long owner(Map<String, Object> b, HttpSession session) {
        if (!b.containsKey("owner_user_id")) return null;
        Object raw = b.get("owner_user_id");
        if (raw == null || (raw instanceof String s && s.isBlank())) return null;
        try {
            return UserPublicIds.resolve(publicIds, raw, session);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void requireWrite(HttpSession session, PqcExceptionService.InventoryRef ref) {
        if (!SessionScope.canWriteInventoryOwn(session, ref.teamId())) {
            throw new SecurityException(Msg.t("Bu kaydın risk istisnasını değiştiremezsiniz.",
                    "You cannot change the risk exception of this record."));
        }
    }

    private void invalidate() {
        if (overviewService != null) {
            try {
                overviewService.invalidate();
            } catch (RuntimeException ignored) {
                // önbellek en geç kendi süresinde yenilenir
            }
        }
    }

    private void audit(String event, HttpSession session, PqcExceptionService.InventoryRef ref, String endDate,
                       List<String> fields) {
        if (auditService == null) return;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("inventory_id", ref.id());
        d.put("domain", ref.domain());
        d.put("team_id", ref.teamId());
        d.put("end_date", endDate);
        if (!fields.isEmpty()) d.put("fields", fields);
        try {
            auditService.recordAction(event, session, "PQC_EXCEPTION", String.valueOf(ref.id()),
                    new tools.jackson.databind.ObjectMapper().writeValueAsString(d), null);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(PqcExceptionController.class).debug("{} denetimi yazılamadı: {}", event, e.toString());
        }
    }

    /** Kaydın takımı oturumun okuma kapsamında mı (org geneli görünürlük açıksa her kayıt görünür). */
    private boolean visible(HttpSession session, Long teamId) {
        if (inventoryVisibility != null && inventoryVisibility.enabledFor(session)) return true;
        if (SessionScope.isGlobalViewer(session)) return true;
        List<Long> teams = SessionScope.monitoringViewTeamIds(session);
        return teams == null || (teamId != null && teams.contains(teamId));
    }

    private static String displayName(HttpSession session) {
        Object dn = session == null ? null : session.getAttribute("displayName");
        Object un = session == null ? null : session.getAttribute("username");
        return dn instanceof String s && !s.isBlank() ? s : (un == null ? null : String.valueOf(un));
    }

    private static ResponseEntity<Map<String, Object>> notFound() {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("success", false);
        b.put("code", "PQC_NOT_FOUND");
        b.put("error", Msg.t("Kayıt bulunamadı ya da görme yetkiniz yok.", "Not found, or you may not see it."));
        return ResponseEntity.status(404).body(b);
    }
}
