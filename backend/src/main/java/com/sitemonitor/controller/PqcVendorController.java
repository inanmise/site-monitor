package com.sitemonitor.controller;

import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.InventoryVisibility;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.crypto.PqcVendorService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kuantum geçişi paket G2 (2026-12-12): tedarikçi / dış taraf takibi — {@code /api/pqc/vendors}.
 *
 * <p><b>Okuma</b> {@code inventory.list/view}; kapsam Kuantum Geçişi sayfası / Tüm Sertifikalar ile AYNI
 * ({@code scope=all} yalnız org geneli görünürlük açık ve izinliyken; aksi hâlde oturumun izleme okuma kapsamı).
 * <b>Yazma</b> {@code inventory.crud/edit} + kaydın KENDİ yazma kapısı ({@link SessionScope#canWriteInventoryOwn} — üyelik
 * ya da yönetim kapsamı): erişim paylaşımı ve 7/24 operatörlüğü yazmayı AÇMAZ. Görünmeyen kayıt 404 (varlık sızmaz),
 * görünür ama yazılamaz 403. Denetim {@code PQC_VENDOR_UPDATE}: yalnız alan adı, durum ve değişen ALAN ADLARI (tedarikçi
 * adı / iletişim / not değerleri denetime yazılmaz).
 */
@RestController
@RequestMapping("/api/pqc/vendors")
public class PqcVendorController {

    private final PqcVendorService vendors;
    private final PermissionService permissionService;

    @Autowired(required = false)
    private InventoryVisibility inventoryVisibility;

    @Autowired(required = false)
    private AuditService auditService;

    public PqcVendorController(PqcVendorService vendors, PermissionService permissionService) {
        this.vendors = vendors;
        this.permissionService = permissionService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@RequestParam(defaultValue = "mine") String scope, HttpSession session) {
        permissionService.require(session, "inventory.list", "view");
        boolean all = inventoryVisibility != null && inventoryVisibility.wantsAll(session, scope);
        List<Long> teams = all ? null : SessionScope.monitoringViewTeamIds(session);
        Map<String, Object> data = new LinkedHashMap<>(vendors.list(teams));
        boolean canEdit = permissionService.allows(session, "inventory.crud", "edit");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        for (Map<String, Object> it : items) {
            it.put("can_edit", canEdit && SessionScope.canWriteInventoryOwn(session, (Long) it.get("team_id")));
        }
        data.put("can_edit", canEdit);
        data.put("scope", all ? "all" : "mine");
        data.put("visible_to_all", inventoryVisibility != null && inventoryVisibility.enabledFor(session));
        data.put("limits", Map.of("vendor_name", PqcVendorService.VENDOR_NAME_MAX, "vendor_contact", PqcVendorService.CONTACT_MAX,
                "note", PqcVendorService.NOTE_MAX, "list_max", PqcVendorService.LIST_MAX));
        return ResponseEntity.ok(Map.of("success", true, "data", data));
    }

    @PutMapping("/{inventoryId}")
    public ResponseEntity<Map<String, Object>> save(@PathVariable long inventoryId,
                                                    @RequestBody(required = false) Map<String, Object> body,
                                                    HttpSession session) {
        permissionService.require(session, "inventory.crud", "edit");
        PqcVendorService.InventoryRef ref = vendors.ref(inventoryId);
        if (ref == null || !visible(session, ref.teamId())) return notFound();
        if (!SessionScope.canWriteInventoryOwn(session, ref.teamId())) {
            throw new SecurityException(Msg.t("Bu kaydın tedarikçi takibini değiştiremezsiniz.",
                    "You cannot change the vendor follow-up of this record."));
        }
        PqcVendorService.Saved s = vendors.save(ref, body, displayName(session));
        if (s.changed() && auditService != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("inventory_id", ref.id());
            d.put("domain", ref.domain());
            d.put("team_id", ref.teamId());
            d.put("status", s.request() == null ? null : s.request().get("status"));
            d.put("fields", s.changedFields());
            try {
                auditService.recordAction("PQC_VENDOR_UPDATE", session, "PQC_VENDOR_REQUEST", String.valueOf(ref.id()),
                        new tools.jackson.databind.ObjectMapper().writeValueAsString(d), null);
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(PqcVendorController.class).debug("PQC_VENDOR_UPDATE denetimi yazılamadı: {}", e.toString());
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("request", s.request());
        data.put("changed", s.changed());
        data.put("fields", s.changedFields());
        return ResponseEntity.ok(Map.of("success", true, "data", data));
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
