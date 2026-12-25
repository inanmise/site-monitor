package com.sitemonitor.controller;

import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.service.AlertKeyOwnershipService;
import com.sitemonitor.service.AuditDiff;
import com.sitemonitor.service.AuditDetail;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.MaintenanceService;
import com.sitemonitor.service.MonitorHistoryService;
import com.sitemonitor.service.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Bakım penceresi yönetimi (CRUD + pause/resume + ad-hoc "start now" + /active). Occurrence/bastırma mantığı
 * {@link MaintenanceService}'te. Yetki: view=maintenance.view, yaz=maintenance.manage, sil=maintenance.delete.
 * Sahiplik ({@code requireManageable}) + kapsam ({@code requireWindowScope}: tüm-izlemeler yalnız global yönetici,
 * hedefler yönetilen takımlardan, süre tavanı) ayrı ayrı doğrulanır.
 * Her yazım {@code maintenanceService.refresh()} çağırır → aktif-hedef cache'i anında güncellenir.
 */
@Slf4j
@RestController
@RequestMapping("/api/monitoring/maintenance")
@RequiredArgsConstructor
public class MaintenanceController {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> RECURRENCE = Set.of("NONE", "DAILY", "WEEKLY", "MONTHLY");

    private final MaintenanceWindowRepository repo;
    private final MaintenanceService maintenanceService;
    private final PermissionService permissionService;
    private final AuditService auditService;
    private final MonitorHistoryService monitorHistory;
    /** Hedef anahtarı → sahip takımlar (takım kapsamı kapısı + /active süzgeci). */
    private final AlertKeyOwnershipService targetOwnership;
    /** Bakım sonu doğrulaması okuması (İ2 §10) — dilim testlerinde yok (alan yazılmaz). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.MaintenanceEndCheckRepository endChecks;

    /**
     * Bakım süresi TAVANI (dk, 2026-09-28). Eskiden sınır yoktu: {@code minutes:100000} ≈ 70 gün sessizlik tek
     * istekle açılıyordu. Global yönetici 30 gün, diğer yazarlar (takım yöneticisi / kapsamlı müdür) 7 gün.
     * Daha uzun "bakım" artık bakım değil izlemenin kapatılmasıdır — onun yolu izlemeyi duraklatmaktır.
     * Tekrarlayan pencerede tavan HER OLUŞUMUN süresidir.
     */
    static final int MAX_MINUTES_GLOBAL = 30 * 24 * 60;
    static final int MAX_MINUTES_SCOPED = 7 * 24 * 60;

    /** Kapsam reddinde iletide adı geçen hedef sayısı (gerisi "…"). */
    private static final int DENIED_HEAD = 5;

    /** Bakım penceresinin geçmişte tutulan alanları. */
    private static final String[] MAINTENANCE_FIELDS = {
        "name", "description", "targetsJson", "startAt", "durationMinutes",
        "daysOfWeek", "dayOfMonth", "active", "teamId", "verifyAtEnd"
    };

    /** Denetimde gösterilecek hedef anahtarı sayısı — tamamı ürün geçmişinde zaten duruyor. */
    private static final int AUDIT_TARGET_HEAD = 10;

    /**
     * Denetim için pencere anlık görüntüsü.
     *
     * <p>Bakım penceresi ALARMLARI BASTIRIR; "hangi pencere, hangi izlemeler, ne kadar süre"
     * sorusu bir olay incelemesinin ilk sorusudur ("neden alarm gelmedi?"). Denetim buraya
     * yalnız <code>{}</code> yazıyordu — kodun kendi yorumu bunu itiraf ediyordu.
     *
     * <p>Ham {@code targetsJson} YAZILMAZ: yüzlerce izleme anahtarı içerebilir ve tam hâli
     * {@code monitor_change_log}'da zaten duruyor. Yerine kapsamın ÖZETİ yazılır: tümü mü,
     * kaç hedef, ilk {@value #AUDIT_TARGET_HEAD} tanesi.
     */
    private static Map<String, Object> auditFields(MaintenanceWindow w) {
        Map<String, Object> m = AuditDiff.snapshot(w, MAINTENANCE_FIELDS);
        Object targets = m.remove("targetsJson");
        List<String> keys = targetKeys(targets);
        m.put("all_monitors", w.getAllMonitors());
        m.put("target_count", keys.size());
        m.put("targets_head", keys.size() > AUDIT_TARGET_HEAD ? keys.subList(0, AUDIT_TARGET_HEAD) : keys);
        m.put("recurrence", w.getRecurrence());
        return m;
    }

    /** Aynısı, ürün geçmişi için alınmış HAM snapshot haritasından (before) türetilir. */
    private static Map<String, Object> auditFieldsOf(Map<String, Object> snapshot) {
        Map<String, Object> m = new LinkedHashMap<>(snapshot == null ? Map.of() : snapshot);
        List<String> keys = targetKeys(m.remove("targetsJson"));
        m.put("target_count", keys.size());
        m.put("targets_head", keys.size() > AUDIT_TARGET_HEAD ? keys.subList(0, AUDIT_TARGET_HEAD) : keys);
        return m;
    }

    private static String auditDetailOf(MaintenanceWindow w) {
        return AuditDiff.snapshotJson(auditFields(w));
    }

    /** {@code targetsJson} → anahtar listesi; bozuk/boş JSON'da BOŞ liste (denetim yazımı asla patlamaz). */
    private static List<String> targetKeys(Object targetsJson) {
        if (targetsJson == null) return List.of();
        String raw = String.valueOf(targetsJson).trim();
        if (raw.isEmpty() || "null".equals(raw)) return List.of();
        try {
            List<String> out = new java.util.ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode n : MAPPER.readTree(raw)) {
                out.add(n.isTextual() ? n.asText() : n.toString());
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    // ── Liste ──────────────────────────────────────────────────────────────────
    @GetMapping
    public ResponseEntity<Map<String, Object>> list(HttpSession session) {
        permissionService.require(session, "maintenance.view", "view");
        Instant now = Instant.now();
        // Kapsam: kendi takımının pencereleri + HERKESİ etkileyenler. "allMonitors" penceresi senin
        // izlemelerini de bastırdığı için gizlenmesi zarar verir (alarm neden gelmiyor sorusu cevapsız
        // kalır); takımsız legacy kayıtlar da aynı nedenle görünür bırakılıyor. Global admin/AUDIT hepsini görür.
        List<MaintenanceWindow> visible = repo.findAllByOrderByStartAtDesc().stream()
                .filter(w -> canSeeWindow(session, w.getTeamId(), w.getAllMonitors())).toList();
        Map<Long, Map<String, Object>> verifies = lastVerifies(visible);
        // Satır başına düğme bayrakları: yazma uçlarının KENDİ kapısı (izin + pencerenin sahibini yönetme). Görünürlük
        // daha geniştir ("tüm izlemeler", takımsız, 7/24 operatörü) — bayraksız arayüz bu pencerelerde 403 alan
        // Düzenle / Duraklat / Şimdi bitir / Sil gösteriyordu. Kapsam denetimi (requireWindowScope) kayıtta ayrıca koşar.
        boolean mayEdit = permissionService.allows(session, "maintenance.manage", "edit");
        boolean mayDelete = permissionService.allows(session, "maintenance.delete", "execute");
        List<Map<String, Object>> data = visible.stream().map(w -> {
            Map<String, Object> m = dto(w, now);
            boolean owns = SessionScope.canManage(session, w.getTeamId());
            m.put("can_edit", mayEdit && owns);
            m.put("can_delete", mayDelete && owns);
            if (verifies != null && Boolean.TRUE.equals(w.getVerifyAtEnd())) m.put("last_verify", verifies.get(w.getId()));
            if (verifies == null && Boolean.TRUE.equals(w.getVerifyAtEnd())) m.put("last_verify_error", true);
            return m;
        }).toList();
        return ok(Map.of("data", data));
    }

    /**
     * Doğrulama açık pencerelerin SON bakım sonu doğrulaması (İ2 §10) — tek sorgu. {@code null} = okunamadı (satır
     * {@code last_verify_error: true} taşır; arayüz "doğrulama yok" demez). Kayıt {@code {state, occurrence_end, counts,
     * finished_at}}; doğrulama açık hiçbir pencere yoksa sorgu yok.
     */
    private Map<Long, Map<String, Object>> lastVerifies(List<MaintenanceWindow> windows) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        List<Long> ids = windows.stream().filter(w -> Boolean.TRUE.equals(w.getVerifyAtEnd())).map(MaintenanceWindow::getId).toList();
        if (ids.isEmpty() || endChecks == null) return out;
        try {
            for (com.sitemonitor.model.MaintenanceEndCheck c : endChecks.findForWindows(ids)) {
                if (out.containsKey(c.getWindowId())) continue;
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("state", c.getState());
                v.put("occurrence_end", c.getOccurrenceEnd());
                v.put("summary_due_at", c.getSummaryDueAt());
                v.put("counts", com.sitemonitor.service.noise.MaintenanceEndVerifier.parseCounts(c.getCounts()));
                v.put("finished_at", c.getFinishedAt());
                out.put(c.getWindowId(), v);
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("Bakım sonu doğrulamaları okunamadı: {}", e.toString());
            return null;
        }
    }

    /**
     * Pencere görünürlük kuralı — TEK kaynak (liste ucu ve Durum Sayfası, 2026-10-01): kendi (görüş kapsamındaki)
     * takımının penceresi, "tüm izlemeler" penceresi ve takımsız (legacy) pencere. {@code maintenance.view} izni
     * ayrıca çağıranda aranır.
     */
    public static boolean canSeeWindow(HttpSession session, Long teamId, Boolean allMonitors) {
        // İzleme OKUMA kapsamı: 7/24 operatörü (2026-10-04) her takımın penceresini görür; yazma kapıları
        // (requireManageable / requireWindowScope) operatörü tanımaz.
        return SessionScope.canViewMonitoring(session, teamId) || Boolean.TRUE.equals(allMonitors) || teamId == null;
    }

    /**
     * Aktif bakım hedefleri (badge overlay için). Global görüntüleyici (admin/AUDIT) hepsini görür; diğerleri
     * yalnız görüş kapsamındaki takımların hedeflerini — eskiden {@code maintenance.view} taşıyan HERKES her
     * takımın susturulan host/URL listesini okuyordu. {@code all} bayrağı süzülmez: "tüm izlemeler" penceresi
     * çağıranın izlemelerini de susturur (liste ucundaki görünürlük kuralıyla aynı gerekçe).
     */
    @GetMapping("/active")
    public ResponseEntity<Map<String, Object>> active(HttpSession session) {
        permissionService.require(session, "maintenance.view", "view");
        Map<String, Object> info = maintenanceService.activeInfo();
        if (SessionScope.seesAllMonitoring(session)) return ok(Map.of("data", info));   // + 7/24 operatörü (2026-10-04)
        List<String> targets = new ArrayList<>();
        if (info.get("targets") instanceof Collection<?> c) for (Object o : c) if (o != null) targets.add(o.toString());
        Map<String, Set<Long>> viewers = targets.isEmpty() ? Map.of() : targetOwnership.viewerTeams(targets);
        Map<String, Object> scoped = new LinkedHashMap<>(info);
        scoped.put("targets", targets.stream()
                .filter(k -> viewers.getOrDefault(k, Set.of()).stream().anyMatch(t -> SessionScope.canViewMonitoring(session, t)))
                .toList());
        return ok(Map.of("data", scoped));
    }

    // ── Oluştur / Güncelle / Sil ─────────────────────────────────────────────────
    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody Map<String, Object> body,
                                                       HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "maintenance.manage", "edit");
        if (blank(body.get("name")))    throw new IllegalArgumentException("İsim zorunlu");
        if (blank(body.get("startAt"))) throw new IllegalArgumentException("Başlangıç zamanı zorunlu");
        MaintenanceWindow w = new MaintenanceWindow();
        applyFields(w, body);
        validateWindow(w);
        Map<String, Set<Long>> owners = requireWindowScope(w, session);
        w.setActive(true);
        w.setCreatedAt(now());
        w.setUpdatedAt(now());
        w.setCreatedBy(actor(session));
        w.setTeamId(ownerTeamFor(w, session, owners));
        MaintenanceWindow saved = repo.save(w);
        maintenanceService.refresh();
        auditService.recordAction("MAINTENANCE_CREATE", session, request, "MAINTENANCE_WINDOW",
                String.valueOf(saved.getId()), auditDetailOf(saved));
        // Ürün geçmişi HAM alanları (targetsJson dâhil) taşır; denetim özetlenmiş hâlini.
        monitorHistory.record(MonitorHistoryService.MAINTENANCE, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MAINTENANCE_FIELDS), null, session);
        return ok(Map.of("data", dto(saved, Instant.now()), "message", "Maintenance window created"));
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                                      HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "maintenance.manage", "edit");
        MaintenanceWindow w = requireManageable(id, session);
        Map<String, Object> _before = AuditDiff.snapshot(w, MAINTENANCE_FIELDS);
        List<String> keysBefore = sortedKeys(w);
        Boolean allBefore = w.getAllMonitors();
        applyFields(w, body);
        validateWindow(w);
        // SONUÇ durumu doğrulanır: "tüm izlemeler"e çevirme, yabancı hedef ekleme ve süre uzatma aynı kapıdan geçer.
        Map<String, Set<Long>> owners = requireWindowScope(w, session);
        // Kapsam değiştiyse sahip yeniden hedeflerden türetilir (ADMIN-5); kapsamı değişmeyen pencerenin sahibi korunur.
        if (!keysBefore.equals(sortedKeys(w)) || !Objects.equals(Boolean.TRUE.equals(allBefore), Boolean.TRUE.equals(w.getAllMonitors()))) {
            w.setTeamId(ownerTeamFor(w, session, owners));
        }
        w.setUpdatedAt(now());
        MaintenanceWindow saved = repo.save(w);
        maintenanceService.refresh();
        auditService.recordAction("MAINTENANCE_UPDATE", session, request, "MAINTENANCE_WINDOW",
                String.valueOf(id), auditDetailOf(saved),
                AuditDiff.diff(auditFieldsOf(_before), auditFields(saved)));
        monitorHistory.record(MonitorHistoryService.MAINTENANCE, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.UPDATE, _before, AuditDiff.snapshot(saved, MAINTENANCE_FIELDS), null, session);
        return ok(Map.of("data", dto(saved, Instant.now()), "message", "Maintenance window updated"));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable Long id,
                                                      HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "maintenance.delete", "execute");
        MaintenanceWindow doomed = requireManageable(id, session);
        // HARD delete: satır gittikten sonra snapshot alınamaz.
        Map<String, Object> _before = AuditDiff.snapshot(doomed, MAINTENANCE_FIELDS);
        String name = doomed.getName();
        Long teamId = doomed.getTeamId();
        repo.deleteById(id);
        maintenanceService.refresh();
        auditService.recordAction("MAINTENANCE_DELETE", session, request, "MAINTENANCE_WINDOW",
                String.valueOf(id), AuditDiff.snapshotJson(auditFieldsOf(_before)));
        monitorHistory.record(MonitorHistoryService.MAINTENANCE, id, name, teamId,
                MonitorHistoryService.DELETE, _before, null, null, session);
        return ok(Map.of("message", "Maintenance window deleted"));
    }

    @PostMapping("/{id}/pause")
    public ResponseEntity<Map<String, Object>> pause(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        return toggle(id, false, session, request);
    }

    @PostMapping("/{id}/resume")
    public ResponseEntity<Map<String, Object>> resume(@PathVariable Long id, HttpSession session, HttpServletRequest request) {
        return toggle(id, true, session, request);
    }

    /**
     * Duraklat / sürdür (H paketi 2026-11-26, izleme 2): yalnız {@code active} + {@code updated_at} kolonları HEDEFLİ koşullu
     * UPDATE ile yazılır — eskiden okunan varlık BÜTÜNÜYLE kaydediliyordu; arada başka sekmede yapılan düzenleme (ad, hedefler,
     * süre) geri yazılıyordu. Durum zaten istenen değerdeyse (0 satır) hiçbir şey yazılmaz, denetlenmez; değiştiyse denetim +
     * DEĞİŞİKLİK GEÇMİŞİ satırı (eskiden geçmişe hiç yazılmıyordu — "kim duraklattı?" sorusu cevapsızdı).
     */
    private ResponseEntity<Map<String, Object>> toggle(Long id, boolean active, HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "maintenance.manage", "edit");
        MaintenanceWindow w = requireManageable(id, session);
        // Sürdürme bastırmayı YENİDEN açar → oluşturmayla aynı kapı (eski/yabancı kapsamlı pencere geri açılamasın).
        // Duraklatma yalnız bastırmayı kaldırır; kapıya takılmaz.
        if (active) requireWindowScope(w, session);
        Map<String, Object> before = AuditDiff.snapshot(w, MAINTENANCE_FIELDS);
        int changed = repo.setActiveIfChanged(id, active, now());
        MaintenanceWindow saved = repo.findById(id).orElse(null);
        if (saved == null) throw new NoSuchElementException("Bakım penceresi bulunamadı");   // arada silindi → 404
        maintenanceService.refresh();
        if (changed > 0) {
            auditService.recordAction(active ? "MAINTENANCE_RESUME" : "MAINTENANCE_PAUSE", session, request,
                    "MAINTENANCE_WINDOW", String.valueOf(id),
                    AuditDetail.of("name", saved.getName(), "active", active, "team_id", saved.getTeamId()));
            // Koşullu UPDATE 1 satır değiştirdiyse önceki durum KESİNLİKLE !active'tir (bağımsız inceleme, H paketi): okunan
            // varlık eski olabilir (arada başka sekme durumu çevirdi) — "önce" değeri ondan alınırsa geçmiş "true → true" yazardı.
            before.put("active", !active);
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.put("active", active);   // geçmiş satırı YALNIZ bu isteğin değiştirdiğini gösterir
            monitorHistory.record(MonitorHistoryService.MAINTENANCE, id, saved.getName(), saved.getTeamId(),
                    MonitorHistoryService.UPDATE, before, after, active ? "Sürdürüldü" : "Duraklatıldı", session);
        }
        return ok(Map.of("data", dto(saved, Instant.now()), "message", active ? "Resumed" : "Paused"));
    }

    // ── Ad-hoc "start now" ───────────────────────────────────────────────────────
    @PostMapping("/quick")
    public ResponseEntity<Map<String, Object>> quick(@RequestBody Map<String, Object> body,
                                                     HttpSession session, HttpServletRequest request) {
        permissionService.require(session, "maintenance.manage", "edit");
        int minutes = body.get("minutes") instanceof Number n ? Math.max(1, n.intValue()) : 60;
        MaintenanceWindow w = new MaintenanceWindow();
        w.setName(blank(body.get("name")) ? "Ad-hoc bakım" : body.get("name").toString().trim());
        // İ1 madde 1 (2026-12-03): tek tıkla bakımın isteğe bağlı notu — eski istemci göndermez (null kalır, bugünkü gibi)
        if (!blank(body.get("description"))) {
            String d = body.get("description").toString().strip();
            if (d.length() > QUICK_DESCRIPTION_MAX)
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("description",
                        com.sitemonitor.util.Msg.t("Not en fazla " + QUICK_DESCRIPTION_MAX + " karakter olabilir",
                                "The note can be at most " + QUICK_DESCRIPTION_MAX + " characters"));
            w.setDescription(d);
        }
        boolean all = body.get("allMonitors") instanceof Boolean b && b;
        w.setAllMonitors(all);
        if (!all) w.setTargetsJson(serializeTargets(body.get("targets")));
        w.setTimezone(blank(body.get("timezone")) ? "Europe/Istanbul" : body.get("timezone").toString().trim());
        w.setStartAt(now());               // şimdi
        w.setDurationMinutes(minutes);
        w.setRecurrence("NONE");
        w.setActive(true);
        w.setCreatedAt(now());
        w.setUpdatedAt(now());
        w.setCreatedBy(actor(session));
        Map<String, Set<Long>> owners = requireWindowScope(w, session);
        w.setTeamId(ownerTeamFor(w, session, owners));
        MaintenanceWindow saved = repo.save(w);
        maintenanceService.refresh();
        auditService.recordAction("MAINTENANCE_QUICK", session, request, "MAINTENANCE_WINDOW",
                String.valueOf(saved.getId()), auditDetailOf(saved));
        // H paketi (2026-11-26, izleme 2): "hemen başlat" de bir oluşturmadır — değişiklik geçmişine yazılır (create ile aynı).
        monitorHistory.record(MonitorHistoryService.MAINTENANCE, saved.getId(), saved.getName(), saved.getTeamId(),
                MonitorHistoryService.CREATE, null, AuditDiff.snapshot(saved, MAINTENANCE_FIELDS), "Hemen başlatıldı", session);
        return ok(Map.of("data", dto(saved, Instant.now()), "message", "Maintenance started"));
    }

    /** Tek tıkla bakım notunun üst sınırı. */
    static final int QUICK_DESCRIPTION_MAX = 500;
    /** Önizleme: bir istekteki en çok hedef anahtarı ve listelenen etkilenen izleme sayısı. */
    static final int PREVIEW_MAX_KEYS = 20, PREVIEW_MAX_AFFECTED = 50, PREVIEW_SCAN_MAX = 500;

    /**
     * Tek tıkla bakım ÖNİZLEMESİ (İ1 madde 1, 2026-12-03) — salt okunur, hiçbir şey yazmaz (denetlenmez). İzleme kartı / ayrıntı
     * penceresi / alarm penceresinin "Bakıma al" düğmesi bunu sorar:
     * <ul>
     *   <li>{@code can_start}: {@code POST /quick} bu hedefleri KABUL EDER mi — aynı kapı ({@code maintenance.manage/edit} +
     *       {@link #requireWindowScope}, süre kontrolü dışında); değilse {@code reason} = {@code permission} | {@code scope}
     *       ve sunucunun metni. Yeni bir ayrıcalıklı yol yoktur: başlatma yine {@code /quick}'ten geçer.</li>
     *   <li>{@code max_minutes}: rol tavanı (kapsamlı 7 gün, global 30 gün).</li>
     *   <li>{@code affected}: bakım ANAHTAR bazlı olduğundan bu hedefteki HER izleme de susar — okuyucunun görebildikleri
     *       ({@link SessionScope#canViewMonitoring}), en çok {@value #PREVIEW_MAX_AFFECTED}; görülemeyenler yalnız
     *       {@code hidden_count} olarak (adı sızmaz). Okunamazsa {@code affected: null} + {@code affected_error}.</li>
     *   <li>{@code active}: bu anahtarları şu an susturan görünür pencereler ({@code can_end}: "bitir"in göndereceği istek
     *       gerçekten geçer mi — {@link #canEndNow}).</li>
     * </ul>
     * Kapı: {@code maintenance.view/view}. Hedef yok → 400 {@code targets}.
     */
    @PostMapping("/quick/preview")
    public ResponseEntity<Map<String, Object>> quickPreview(@RequestBody Map<String, Object> body, HttpSession session) {
        permissionService.require(session, "maintenance.view", "view");
        String targetsJson = serializeTargets(body == null ? null : body.get("targets"));
        List<String> keys = MaintenanceService.targetKeys(targetsJson).stream()
                .filter(k -> k != null && !k.isBlank()).distinct().toList();
        if (keys.isEmpty() || keys.size() > PREVIEW_MAX_KEYS)
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("targets",
                    com.sitemonitor.util.Msg.t("En az bir, en çok " + PREVIEW_MAX_KEYS + " hedef seçin",
                            "Choose at least one and at most " + PREVIEW_MAX_KEYS + " targets"));
        boolean global = SessionScope.isGlobalAdmin(session);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("keys", keys);
        out.put("max_minutes", global ? MAX_MINUTES_GLOBAL : MAX_MINUTES_SCOPED);
        boolean canManagePerm = permissionService.allows(session, "maintenance.manage", "edit");
        if (!canManagePerm) {
            out.put("can_start", false);
            out.put("reason", "permission");
        } else {
            MaintenanceWindow probe = new MaintenanceWindow();
            probe.setAllMonitors(false);
            probe.setTargetsJson(targetsJson);
            probe.setDurationMinutes(1);
            try {
                requireWindowScope(probe, session);
                out.put("can_start", true);
            } catch (SecurityException e) {
                out.put("can_start", false);
                out.put("reason", "scope");
                out.put("message", e.getMessage());
            }
        }
        try {
            List<com.sitemonitor.service.AlertKeyOwnershipService.KeyMonitor> rows = targetOwnership.monitorsOn(keys, PREVIEW_SCAN_MAX);
            List<Map<String, Object>> affected = new ArrayList<>();
            int hidden = 0;
            for (var m : rows) {
                if (!SessionScope.canViewMonitoring(session, m.teamId())) { hidden++; continue; }
                if (affected.size() >= PREVIEW_MAX_AFFECTED) continue;
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("type", m.type());
                a.put("id", m.id());
                a.put("name", m.name());
                a.put("target", m.key());
                affected.add(a);
            }
            out.put("affected", affected);
            out.put("affected_total", rows.size() - hidden);
            out.put("hidden_count", hidden);
            out.put("affected_capped", rows.size() >= PREVIEW_SCAN_MAX);
        } catch (RuntimeException e) {
            log.warn("Bakım önizlemesi etkilenen izlemeleri okuyamadı: {}", e.getClass().getSimpleName());
            out.put("affected", null);
            out.put("affected_error", true);
        }
        Instant nowI = Instant.now();
        Set<String> keySet = new HashSet<>(keys);
        List<Map<String, Object>> active = new ArrayList<>();
        for (MaintenanceWindow w : repo.findByActiveTrue()) {
            if (!canSeeWindow(session, w.getTeamId(), w.getAllMonitors())) continue;
            Instant end = maintenanceService.activeEndAt(w, nowI);
            if (end == null) continue;
            boolean covers = Boolean.TRUE.equals(w.getAllMonitors())
                    || MaintenanceService.targetKeys(w.getTargetsJson()).stream().anyMatch(keySet::contains);
            if (!covers) continue;
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("id", w.getId());
            a.put("name", w.getName());
            a.put("start_at", w.getStartAt());
            a.put("end_at", ISO.format(end));
            a.put("recurrence", w.getRecurrence() == null ? "NONE" : w.getRecurrence());
            a.put("all_monitors", Boolean.TRUE.equals(w.getAllMonitors()));
            a.put("can_end", canEndNow(w, session, canManagePerm, nowI));
            active.add(a);
            if (active.size() >= 20) break;
        }
        out.put("active", active);
        return ok(Map.of("data", out));
    }

    /**
     * "Bakımı şimdi bitir" bu okuyucu için GERÇEKTEN geçer mi (İ1 inceleme L2, 2026-12-03) — istemcinin göndereceği isteğin
     * kapısının aynısı ({@code quickMaintenanceModel.endNowPlan}): tekrarlayan pencere DURAKLATILIR ({@code PUT /{id}/toggle}
     * → {@link #requireManageable} yeter); tek seferlik pencere KISALTILIR ({@code PUT /{id}} ile süre = geçen dakika, en az 1)
     * → {@link #requireManageable} + sonucun {@link #requireWindowScope}'u (tüm izlemeler, başka takımın da sahip olduğu hedef,
     * kapsamlı süre tavanı). Hiçbir şey yazılmaz; okuma hatası "bitiremez" sayılır (düğme 403 alacak bir isteği önermez).
     */
    private boolean canEndNow(MaintenanceWindow w, HttpSession session, boolean canManagePerm, Instant now) {
        if (!canManagePerm || !SessionScope.canManage(session, w.getTeamId())) return false;
        String rec = w.getRecurrence();
        if (rec != null && !rec.isBlank() && !"NONE".equalsIgnoreCase(rec.trim())) return true;
        Instant start = MaintenanceService.startInstant(w.getStartAt());
        long elapsed = start == null ? 1 : Math.max(1, Duration.between(start, now).toMinutes());
        MaintenanceWindow probe = new MaintenanceWindow();
        probe.setAllMonitors(w.getAllMonitors());
        probe.setTargetsJson(w.getTargetsJson());
        probe.setDurationMinutes((int) Math.min(Integer.MAX_VALUE, elapsed));
        try {
            requireWindowScope(probe, session);
            return true;
        } catch (SecurityException | IllegalArgumentException e) {
            return false;
        } catch (RuntimeException e) {
            return false;   // kapsam okunamadı (ör. sahip sorgusu düştü) → istek 403/503 alabilir, önerme
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────
    private void applyFields(MaintenanceWindow w, Map<String, Object> body) {
        if (body.containsKey("name") && !blank(body.get("name"))) w.setName(body.get("name").toString().trim());
        if (body.containsKey("description")) w.setDescription(blank(body.get("description")) ? null : body.get("description").toString());
        if (body.get("allMonitors") instanceof Boolean b) w.setAllMonitors(b);
        if (body.containsKey("targets")) w.setTargetsJson(serializeTargets(body.get("targets")));
        if (!blank(body.get("timezone"))) w.setTimezone(body.get("timezone").toString().trim());
        if (!blank(body.get("startAt"))) w.setStartAt(body.get("startAt").toString().trim());
        // Tavan burada KIRPILMAZ: rol tavanı (7 gün kapsamlı / 30 gün global) aşağıdaki doğrulama 400 ile reddeder;
        // kırpma o kapıyı deliyordu (2026-09-30). Motor tarafı (MaintenanceService.MAX_DURATION_MINUTES = 30 gün) yalnız
        // eski/elle yazılmış aşırı değere karşı savunmadır.
        if (body.get("durationMinutes") instanceof Number n) w.setDurationMinutes(Math.max(1, n.intValue()));
        if (!blank(body.get("recurrence"))) {
            String r = body.get("recurrence").toString().trim().toUpperCase();
            w.setRecurrence(RECURRENCE.contains(r) ? r : "NONE");
        }
        if (body.containsKey("daysOfWeek")) w.setDaysOfWeek(csvDays(body.get("daysOfWeek")));
        if (body.get("dayOfMonth") instanceof Number n) w.setDayOfMonth(n.intValue());
        // İ2 §10: bitişte doğrulama + özet (varsayılan KAPALI; anahtar yoksa dokunulmaz)
        if (body.containsKey("verifyAtEnd")) w.setVerifyAtEnd(Boolean.TRUE.equals(body.get("verifyAtEnd")) ? Boolean.TRUE : null);
    }

    /**
     * Sunucu-tarafı doğrulama (M9) — sessizce inert (hiç tetiklenmeyen) bir bakım penceresini önler:
     * ayrıştırılamayan startAt (occurrence engine null döner → hiç aktif olmaz) ve gün seçilmemiş WEEKLY
     * (hiçbir güne uymaz → hiç tetiklenmez). Geçersizse IllegalArgumentException → 400.
     */
    static void validateWindow(MaintenanceWindow w) {
        if (parseIso(w.getStartAt()) == null)
            throw new IllegalArgumentException("Geçersiz başlangıç zamanı (örn. 2026-01-01T23:00:00)");
        String rec = w.getRecurrence() == null ? "NONE" : w.getRecurrence();
        if ("WEEKLY".equals(rec) && !hasAnyDayOfWeek(w.getDaysOfWeek()))
            throw new IllegalArgumentException("Haftalık bakım için en az bir gün seçin");
        // Aylık: ayın günü 1–31 (boş = 1). 0 / negatif gün sunucu motorunda hiçbir güne uymaz (sessizce inert pencere)
        // ama istemci takvimi onu 1'i gibi gösteriyordu — iki taraf ayrışmasın diye kayıtta reddedilir.
        if ("MONTHLY".equals(rec) && w.getDayOfMonth() != null && (w.getDayOfMonth() < 1 || w.getDayOfMonth() > 31)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("dayOfMonth",
                    com.sitemonitor.util.Msg.t("Aylık bakım için ayın günü 1 ile 31 arasında olmalı.",
                            "For a monthly window the day of the month must be between 1 and 31."));
        }
        // "Tüm izlemeler" penceresinin bitişte doğrulanması kurumun her izlemesini bir anda yokladığı için reddedilir (İ2 §10)
        if (Boolean.TRUE.equals(w.getVerifyAtEnd()) && Boolean.TRUE.equals(w.getAllMonitors())) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("verifyAtEnd",
                    com.sitemonitor.util.Msg.t(
                            "Bitişte doğrulama \"tüm izlemeler\" penceresinde kullanılamaz — hedefleri seçin ya da seçeneği kapatın.",
                            "End verification cannot be used on an \"all monitors\" window — pick the targets or turn the option off."));
        }
    }

    private static boolean hasAnyDayOfWeek(String csv) {
        if (csv == null || csv.isBlank()) return false;
        for (String p : csv.split(",")) {
            try { int d = Integer.parseInt(p.trim()); if (d >= 1 && d <= 7) return true; }
            catch (NumberFormatException ignore) { /* atla */ }
        }
        return false;
    }

    /** MaintenanceService.parse ile AYNI kabul: "yyyy-MM-ddTHH:mm:ss" veya Z/offset'li ISO; aksi halde null. */
    private static java.time.Instant parseIso(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            String s = iso.trim();
            if (s.endsWith("Z") || s.matches(".*[+-]\\d\\d:?\\d\\d$")) return java.time.Instant.parse(s);
            return java.time.LocalDateTime.parse(s).toInstant(java.time.ZoneOffset.UTC);
        } catch (Exception e) { return null; }
    }

    private Map<String, Object> dto(MaintenanceWindow w, Instant now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id",               w.getId());
        m.put("name",             w.getName());
        m.put("description",      w.getDescription());
        m.put("all_monitors",     w.getAllMonitors());
        m.put("targets",          parseTargets(w.getTargetsJson()));
        m.put("target_count",     maintenanceService.targetCount(w));
        m.put("timezone",         w.getTimezone());
        m.put("start_at",         w.getStartAt());
        m.put("duration_minutes", w.getDurationMinutes());
        m.put("recurrence",       w.getRecurrence());
        m.put("days_of_week",     w.getDaysOfWeek());
        m.put("day_of_month",     w.getDayOfMonth());
        m.put("active",           w.getActive());
        m.put("status",           maintenanceService.computeStatus(w, now));
        m.put("next_occurrence",  maintenanceService.nextOccurrence(w, now));
        m.put("team_id",          w.getTeamId());
        m.put("created_at",       w.getCreatedAt());
        m.put("created_by",       w.getCreatedBy());
        m.put("verify_at_end",    Boolean.TRUE.equals(w.getVerifyAtEnd()));
        return m;
    }

    private MaintenanceWindow require(Long id) {
        return repo.findById(id).orElseThrow(() -> new NoSuchElementException("Bakım penceresi bulunamadı: " + id));
    }

    /**
     * Yazma yolları için TAKIM KAPSAMI. Eskiden yalnız izin anahtarı kontrol ediliyordu; kayıt id ile
     * yüklendiği için A takımının yöneticisi B takımının penceresini düzenleyebiliyor/silebiliyordu (IDOR).
     * Bakım pencereleri ALARM BASTIRDIĞI için etkisi yüksek: yanlış pencere silinince bastırılması gereken
     * alarmlar patlar, yanlış pencere açılınca gerçek kesinti sessizce yutulur.
     * Kural diğer izleme türleriyle aynı: global admin her pencereyi, takım yöneticisi yalnız kendi takımını.
     * Takımsız (legacy) pencereler yalnız global admin'e açık — sahibi belirlenemeyeni kimse devralmasın.
     */
    private MaintenanceWindow requireManageable(Long id, HttpSession session) {
        MaintenanceWindow w = require(id);
        if (!SessionScope.canManage(session, w.getTeamId()))
            throw new SecurityException("Bu bakım penceresini yönetme yetkiniz yok");
        return w;
    }

    /**
     * Pencerenin KAPSAMI — neyi susturduğu (2026-09-28, yayın öncesi regresyon taraması, A1).
     *
     * <p>{@link #requireManageable} yalnız pencerenin SAHİBİNE bakıyordu; kapsam ({@code allMonitors} /
     * {@code targets}) doğrudan istek gövdesinden geliyordu. {@code maintenance.manage} TEAM_ADMIN ve kapsamlı
     * müdürde varsayılan açık olduğundan tek bir {@code POST /quick {"allMonitors":true,"minutes":100000}}
     * kurumun TÜM alarmlarını (e-posta, push, 7/24) aylarca susturuyordu; {@code targets:["b.example.com"]}
     * de başka takımın host'unu.
     *
     * <p>Kural (global yönetici dışındaki her yazar):
     * <ul>
     *   <li>{@code allMonitors=true} → 403 (kurum geneli susturma yalnız global yöneticide);</li>
     *   <li>her hedef anahtarı en az bir izleme/envanter satırına çözülmeli ve anahtarı taşıyan TÜM satırların
     *       sahip takımı çağıranın yönetim kapsamında olmalı ({@link SessionScope#canManage}). Motor anahtarı
     *       türden bağımsız susturur; aynı host'u başka takım da izliyorsa onun alarmı da susar → reddedilir.
     *       Takımsız ya da hiçbir satıra çözülmeyen anahtar da reddedilir;</li>
     *   <li>süre ≤ {@link #MAX_MINUTES_SCOPED} (global: {@link #MAX_MINUTES_GLOBAL}) → aşan 400.</li>
     * </ul>
     * Anahtar listesi motorun OKUDUĞU ayrıştırmayla çıkarılır ({@link MaintenanceService#targetKeys}).
     */
    private Map<String, Set<Long>> requireWindowScope(MaintenanceWindow w, HttpSession session) {
        boolean global = SessionScope.isGlobalAdmin(session);
        Map<String, Set<Long>> resolved = null;   // sahip türetmesi aynı sorguyu tekrarlamasın (ADMIN-5)
        if (!global) {
            if (Boolean.TRUE.equals(w.getAllMonitors()))
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Tüm izlemeleri kapsayan bakım penceresini yalnız global yönetici açabilir; hedefleri tek tek seçin",
                        "Only a global administrator can open a maintenance window covering all monitors; choose the targets individually"));
            List<String> keys = MaintenanceService.targetKeys(w.getTargetsJson()).stream().distinct().toList();
            if (!keys.isEmpty()) {
                Map<String, Set<Long>> owners = targetOwnership.ownerTeams(keys);
                resolved = owners;
                List<String> denied = keys.stream().filter(k -> {
                    Set<Long> o = owners.get(k);
                    return o == null || o.isEmpty() || !o.stream().allMatch(t -> SessionScope.canManage(session, t));
                }).toList();
                if (!denied.isEmpty()) {
                    String head = String.join(", ", denied.subList(0, Math.min(DENIED_HEAD, denied.size())))
                            + (denied.size() > DENIED_HEAD ? " …" : "");
                    throw new SecurityException(com.sitemonitor.util.Msg.t(
                            "Yönetim kapsamınız dışındaki hedefler bakım penceresine eklenemez: " + head,
                            "Targets outside your management scope can't be added to a maintenance window: " + head));
                }
            }
        }
        int cap = global ? MAX_MINUTES_GLOBAL : MAX_MINUTES_SCOPED;
        if (w.getDurationMinutes() != null && w.getDurationMinutes() > cap)
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Bakım süresi en fazla " + (cap / (24 * 60)) + " gün olabilir; daha uzun süre için izlemeyi duraklatın",
                    "A maintenance window can last at most " + (cap / (24 * 60)) + " days; pause the monitor for anything longer"));
        return resolved;
    }

    private static String csvDays(Object v) {
        if (v == null) return null;
        if (v instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object o : list) if (o != null) parts.add(o.toString().trim());
            return parts.isEmpty() ? null : String.join(",", parts);
        }
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String serializeTargets(Object v) {
        if (v == null) return null;
        try { return MAPPER.writeValueAsString(v); } catch (Exception e) { return null; }
    }

    private static Object parseTargets(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return MAPPER.readValue(json, List.class); } catch (Exception e) { return List.of(); }
    }

    private static boolean blank(Object o) { return o == null || o.toString().isBlank(); }
    private static String now() { return ISO.format(Instant.now()); }
    private String actor(HttpSession session) {
        Object u = session.getAttribute("username");
        return u != null ? u.toString() : "anonymous";
    }
    /**
     * Pencerenin SAHİP takımı (2026-10-22, ADMIN-5): eskiden yaratanın BİRİNCİL takımıydı. Başka bir takımı da yöneten
     * TEAM_ADMIN'in açtığı pencere o takımın üyelerine görünmüyor, yöneticileri düzenleyemiyordu; birincil takımı olmayan
     * kapsamlı müdür kendi açtığı pencereyi düzenleyemiyor (sahip null → 403) ve takımsız pencere herkese görünüyordu.
     * Kural: hedeflerin TEK sahip takımı varsa o; birden çok takım → yaratanın yönetim kapsamındaki ilk sahip takım (global
     * yöneticide birincil takımı sahiplerdeyse o, değilse en küçük kimlik); "tüm izlemeler" penceresi global yöneticide
     * sahipsiz (null) kalır; hedefi olmayan / hiçbir satıra çözülmeyen pencerede eski kural (birincil takım).
     */
    Long ownerTeamFor(MaintenanceWindow w, HttpSession session, Map<String, Set<Long>> knownOwners) {
        boolean global = SessionScope.isGlobalAdmin(session);
        Long primary = sessionTeamId(session);
        if (Boolean.TRUE.equals(w.getAllMonitors())) return global ? null : primary;
        List<String> keys = MaintenanceService.targetKeys(w.getTargetsJson()).stream().distinct().toList();
        if (keys.isEmpty()) return primary;
        Map<String, Set<Long>> owners = knownOwners;
        try {
            if (owners == null) owners = targetOwnership.ownerTeams(keys);
        } catch (Exception e) {
            log.warn("Bakım penceresi sahip takımı çözülemedi, birincil takım kullanılıyor: {}", e.toString());
            return primary;
        }
        TreeSet<Long> all = new TreeSet<>();
        if (owners != null) for (Set<Long> o : owners.values()) if (o != null) for (Long t : o) if (t != null) all.add(t);
        if (all.isEmpty()) return primary;
        if (all.size() == 1) return all.first();
        List<Long> manage = SessionScope.manageTeamIds(session);
        if (!global && manage != null) {
            for (Long t : manage) if (t != null && all.contains(t)) return t;
        }
        if (primary != null && all.contains(primary)) return primary;
        return all.first();
    }

    private static List<String> sortedKeys(MaintenanceWindow w) {
        return MaintenanceService.targetKeys(w.getTargetsJson()).stream().distinct().sorted().toList();
    }

    private Long sessionTeamId(HttpSession session) {
        Object v = session.getAttribute("teamId");
        return v instanceof Number num ? num.longValue() : null;
    }

    private ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        Map<String, Object> r = new LinkedHashMap<>(body);
        r.put("success", true);
        r.put("timestamp", Instant.now().toString());
        return ResponseEntity.ok(r);
    }
}
