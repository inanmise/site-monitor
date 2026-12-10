package com.sitemonitor.controller;

import com.sitemonitor.model.MonitorGuide;
import com.sitemonitor.model.MonitorNote;
import com.sitemonitor.repository.MonitorGuideRepository;
import com.sitemonitor.repository.MonitorNoteRepository;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.MonitorTypeCatalog;
import com.sitemonitor.service.PermissionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Hedef-bazlı (ping=host, keyword=url) "Rehber & Notlar": alarm gelince ne yapılacağını anlatan tek REHBER
 * bloğu + her sorunda elle eklenen yapılandırılmış NOT günlüğü (Sorun / Yapılan işlem / Kök neden / Bakılacak
 * yerler). Yetki: görüntüleme monitoring.read, yazma monitoring.crud; düzenle/sil yalnız yazar veya TEAM_ADMIN/ADMIN.
 */
@Slf4j
@RestController
@RequestMapping("/api/monitoring/notes")
@RequiredArgsConstructor
public class MonitorNotesController {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    /**
     * Notlar sekmesinin desteklediği izleme tipleri — {@link MonitorTypeCatalog#ORDER}'dan TÜRETİLİR.
     *
     * <p>Eskiden dokuz tip ELLE yazılıydı ve hiçbir kapı ona bakmıyordu: yeni bir izleme türü
     * eklendiğinde o türün Notlar sekmesi sessizce "Geçersiz izleme tipi" (400) döndürüyordu.
     * Bu gerçekten yaşandı — PAGE eksikti ve Sayfa Bütünlüğü modalında notlar açılmıyordu
     * (2026-08-03). Liste artık katalogla birlikte büyür.
     *
     * <p>{@code cert} BİLEREK dışarıda: sertifikaların kendi not yüzeyi var (sertifika modalı
     * ayrı uçları kullanır), buradaki hedef anahtarı monitör kimliği/host'udur.
     */
    static final Set<String> NOTE_EXCLUDED_TYPES = Set.of("cert");

    static final Set<String> TYPES = MonitorTypeCatalog.ORDER.stream()
            .filter(t -> !NOTE_EXCLUDED_TYPES.contains(t))
            .map(t -> t.toUpperCase(java.util.Locale.ROOT))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    private static final int MAX = 5000;

    private final MonitorGuideRepository guideRepo;
    private final MonitorNoteRepository noteRepo;
    private final PermissionService permissionService;
    private final AuditService auditService;
    /** Rehber hedef yetkisi (2026-09-28): rehber takım kolonu taşımaz → hedefi izleyen izlemelerin takımından türetilir. */
    private final com.sitemonitor.service.MonitorTargetTeams targetTeams;

    /** Takım × aile kılavuzu (İ3 §13) — yoksa (dilim testleri) devralma etiketi çıkmaz. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.TeamGuideRepository teamGuideRepo;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.TeamRepository teamRepo;

    /** Not satırını uygulamanın JSON adlandırmasıyla haritaya çevirmek için (yoksa satırlar bayraksız döner — bugünkü hâl). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private tools.jackson.databind.ObjectMapper objectMapper;

    /** Rehber + notlar (hedefe göre). */
    @GetMapping
    public ResponseEntity<Map<String, Object>> get(
            @RequestParam String type, @RequestParam String target,
            @RequestParam(name = "team_id", required = false) Long teamId, HttpSession session) {
        requireAuth(session);
        permissionService.require(session, "monitoring.read", "view");
        String t = normType(type);
        String tg = reqTarget(target);
        // Hedef görünürlüğü (2026-09-28 regresyon taraması): rehber (tip, hedef) başına TEK satırdır ve takımsızdır —
        // eskiden hedef adını bilen HERKES başka takımın rehberini okuyabiliyordu. Artık hedefi izleyen izlemelerden
        // birini görebilmek şart (DNS/Port envanter-türevi satırda envanterin SY/UG takımı).
        if (!targetTeams.canView(session, t, tg)) {
            throw new SecurityException(com.sitemonitor.util.Msg.t("Bu izlemenin rehber ve notlarını görme yetkiniz yok",
                    "You don't have permission to see this monitor's guide and notes"));
        }
        MonitorGuide guide = guideRepo.findByMonitorTypeAndTarget(t, tg).orElse(null);
        // TAKIM İZOLASYONU: not içeriği operasyoneldir ("Sorun / Yapılan işlem / Kök neden /
        // Bakılacak yerler") — başka bir takımın iç altyapı bilgisi. Kayıt oluşturulurken takım
        // ZATEN damgalanıyordu ({@code n.setTeamId}) ama hiçbir okuma/yazma yolunda kullanılmıyordu.
        List<MonitorNote> notes =
                noteRepo.findByMonitorTypeAndTargetAndDeletedAtIsNullOrderByCreatedAtDesc(t, tg)
                        .stream().filter(n -> noteVisible(session, n)).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("guide", guide);
        // İ3 §13 (2026-12-03): izlemenin kendi rehberi yoksa bildirime sahip takımın aile kılavuzu eklenir — pencere bunu
        // "takım kılavuzundan devralındı" diye gösterir (yalnız okunur; düzenleme Takımlar sayfasında).
        if (guide == null || guide.getGuide() == null || guide.getGuide().isBlank()) {
            Map<String, Object> inherited = inheritedTeamGuide(session, t, tg, teamId);
            if (inherited != null) data.put("team_guide", inherited);
        }
        data.put("notes", withModifyFlags(session, notes));
        // K5 (2026-10-22): rehberi düzenleme / not ekleme kapısı da yanıtta — arayüz sunucunun reddedeceği düğmeyi göstermesin
        data.put("can_edit_guide", canWrite(session) && targetTeams.canOperate(session, t, tg));
        return ok(Map.of("data", data));
    }

    /**
     * Açılan izlemenin KENDİ etkin takımının (envanter-türevi DNS / Port'ta envanterin SY'si, sonra UG'si) bu ailedeki
     * kılavuzu — alarm postasının ({@code RunbookNoteService.teamGuide}: SY önce, sonra UG) okuduğu metinle aynı kural.
     *
     * <p>Takım izolasyonu (İ3 bağımsız inceleme, 2026-12-03): hedef (aynı URL / host) birden çok takımın izlemesi olabilir;
     * eskiden hepsi dolaşılıyor, oturumun GÖREMEDİĞİ takımın kılavuz metni, adı ve son düzenleyeni dönüyordu. Artık
     * {@code teamId} (pencerenin izlemesinin takımı) verildiyse yalnız o takımın sahip kaydı kullanılır (hedefi izlemiyorsa
     * hiçbir şey — istemciye güvenilmez); verilmediyse (eski istemci) hedefin sahiplerinden yalnız TEK bir sahip kaydı varsa
     * o. Her durumda oturumun izleme okuma kapsamında OLMAYAN takım listeden çıkarılır. Okunamazsa null (etiket çıkmaz).
     */
    private Map<String, Object> inheritedTeamGuide(HttpSession session, String type, String target, Long teamId) {
        if (teamGuideRepo == null) return null;
        String family = type.toLowerCase(java.util.Locale.ROOT);
        if (!com.sitemonitor.service.TeamGuides.known(family)) return null;
        try {
            List<com.sitemonitor.service.MonitorTargetTeams.Owner> owners = targetTeams.owners(type, target);
            com.sitemonitor.service.MonitorTargetTeams.Owner owner = null;
            if (teamId != null) {
                for (com.sitemonitor.service.MonitorTargetTeams.Owner o : owners) {
                    if (teamId.equals(o.teamId())) { owner = o; break; }
                }
            } else if (owners.stream().distinct().count() == 1) {
                owner = owners.get(0);
            }
            if (owner == null) return null;
            java.util.LinkedHashSet<Long> teams = new java.util.LinkedHashSet<>();
            if (owner.teamId() != null && SessionScope.canViewMonitoring(session, owner.teamId())) teams.add(owner.teamId());
            if (owner.ugTeamId() != null && SessionScope.canViewMonitoring(session, owner.ugTeamId())) teams.add(owner.ugTeamId());
            if (teams.isEmpty()) return null;
            List<com.sitemonitor.model.TeamGuide> rows = teamGuideRepo.findByTeamIdInAndFamily(teams, family);
            for (Long team : teams) {
                for (com.sitemonitor.model.TeamGuide g : rows) {
                    if (!team.equals(g.getTeamId()) || g.getGuide() == null || g.getGuide().isBlank()) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("team_id", team);
                    m.put("team_name", teamName(team));
                    m.put("family", family);
                    m.put("guide", g.getGuide());
                    m.put("updated_at", g.getUpdatedAt() == null ? null : g.getUpdatedAt() + "Z");
                    m.put("updated_by", g.getUpdatedBy());
                    return m;
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("Takım kılavuzu okunamadı ({} {}): {}", type, com.sitemonitor.service.SecretMask.logUrl(target), e.toString());
            return null;
        }
    }

    private String teamName(Long teamId) {
        if (teamRepo == null) return null;
        try {
            return teamRepo.findById(teamId).map(com.sitemonitor.model.Team::getName).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** Rehberi kaydet (hedef başına tek satır — upsert). */
    @PutMapping("/guide")
    public ResponseEntity<Map<String, Object>> saveGuide(
            @RequestBody Map<String, String> body, HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        permissionService.require(session, "monitoring.crud", "edit");
        String t = normType(body.get("type"));
        String tg = reqTarget(body.get("target"));
        // Hedef yazma yetkisi (2026-09-28 regresyon taraması): monitoring.crud tek başına yetiyordu → bir takımın
        // kullanıcısı başka takımın rehberinin (alarmda ne yapılacağı) ÜZERİNE yazabiliyordu. Artık hedefi izleyen
        // izlemelerden birini çalıştırabilmek şart — izleme güncelleme kapısıyla aynı kural (canOperateTeam).
        if (!targetTeams.canOperate(session, t, tg)) {
            throw new SecurityException(com.sitemonitor.util.Msg.t("Bu izlemenin rehberini düzenleme yetkiniz yok",
                    "You don't have permission to edit this monitor's guide"));
        }
        String text = body.getOrDefault("guide", "");
        if (text != null && text.length() > MAX * 4)
            throw new IllegalArgumentException("Rehber çok uzun");
        MonitorGuide g = guideRepo.findByMonitorTypeAndTarget(t, tg).orElseGet(MonitorGuide::new);
        g.setMonitorType(t);
        g.setTarget(tg);
        g.setGuide(text);
        g.setUpdatedAt(now());
        g.setUpdatedBy(actor(session));
        MonitorGuide saved = guideRepo.save(g);
        auditService.recordAction("MONITOR_GUIDE_SAVE", session, request, "MONITOR_GUIDE",
                String.valueOf(saved.getId()), detail(t, tg));
        return ok(Map.of("data", saved, "message", "Guide saved"));
    }

    /** Yeni not ekle. */
    @PostMapping
    public ResponseEntity<Map<String, Object>> addNote(
            @RequestBody Map<String, Object> body, HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        permissionService.require(session, "monitoring.crud", "edit");
        String t = normType(str(body.get("type")));
        String tg = reqTarget(str(body.get("target")));
        String problem = str(body.get("problem"));
        if (problem == null || problem.isBlank())
            throw new IllegalArgumentException("Sorun alanı zorunlu");
        checkLen(problem);
        String action = str(body.get("action_taken")); checkLen(action);
        String root   = str(body.get("root_cause"));   checkLen(root);
        String refs   = str(body.get("refs"));          checkLen(refs);

        String user = (String) session.getAttribute("username");
        String name = (String) session.getAttribute("displayName");
        if (name == null || name.isBlank()) name = user;

        // Takım erişim paylaşımı (2026-10-12): hedefi YALNIZ paylaşımla gören kişi not eklemek için DÜZENLEME düzeyi ister
        // ve not PAYLAŞAN takımın damgasıyla yazılır — kendi takımıyla damgalanırsa paylaşan takım notu hiç görmezdi.
        // Kendi kapsamıyla gören kullanıcıda kural aynı (oturum takımı damgası).
        Long stamp = sessionTeamId(session);
        if (targetTeams.viewedOnlyByGrant(session, t, tg)) {
            stamp = targetTeams.operableOwnerTeam(session, t, tg);
            if (stamp == null) {
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu izlemeye takım erişim paylaşımıyla yalnız bakabiliyorsunuz; not eklemek için paylaşımda en az Düzenleme düzeyi gerekir.",
                        "You can only view this monitor through team access sharing; adding a note needs at least the Edit level in the share."));
            }
        }
        MonitorNote n = new MonitorNote();
        n.setMonitorType(t);
        n.setTarget(tg);
        n.setProblem(problem.trim());
        n.setActionTaken(trimOrNull(action));
        n.setRootCause(trimOrNull(root));
        n.setRefs(trimOrNull(refs));
        n.setTeamId(stamp);
        n.setAuthorUsername(user);
        n.setAuthorName(name);
        n.setCreatedAt(now());
        MonitorNote saved = noteRepo.save(n);
        auditService.recordAction("MONITOR_NOTE_ADD", session, request, "MONITOR_NOTE",
                String.valueOf(saved.getId()), detail(t, tg));
        return ok(Map.of("data", saved, "message", "Note added"));
    }

    /** Notu düzenle (yalnız yazar veya TEAM_ADMIN/ADMIN). */
    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updateNote(
            @PathVariable Long id, @RequestBody Map<String, Object> body,
            HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        permissionService.require(session, "monitoring.crud", "edit");
        MonitorNote n = noteRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Not bulunamadı: " + id));
        if (n.getDeletedAt() != null) throw new NoSuchElementException("Not silinmiş");
        requireModify(session, n);
        String problem = str(body.get("problem"));
        if (problem == null || problem.isBlank())
            throw new IllegalArgumentException("Sorun alanı zorunlu");
        checkLen(problem);
        String action = str(body.get("action_taken")); checkLen(action);
        String root   = str(body.get("root_cause"));   checkLen(root);
        String refs   = str(body.get("refs"));          checkLen(refs);
        n.setProblem(problem.trim());
        n.setActionTaken(trimOrNull(action));
        n.setRootCause(trimOrNull(root));
        n.setRefs(trimOrNull(refs));
        n.setUpdatedAt(now());
        n.setUpdatedBy(actor(session));
        MonitorNote saved = noteRepo.save(n);
        auditService.recordAction("MONITOR_NOTE_EDIT", session, request, "MONITOR_NOTE",
                String.valueOf(id), detail(n.getMonitorType(), n.getTarget()));
        return ok(Map.of("data", saved, "message", "Note updated"));
    }

    /** Notu soft-delete et (yalnız yazar veya TEAM_ADMIN/ADMIN). */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteNote(
            @PathVariable Long id, HttpSession session, HttpServletRequest request) {
        requireAuth(session);
        permissionService.require(session, "monitoring.crud", "edit");
        MonitorNote n = noteRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Not bulunamadı: " + id));
        if (n.getDeletedAt() != null) return ok(Map.of("message", "Zaten silinmiş"));
        requireModify(session, n);
        n.setDeletedAt(now());
        n.setDeletedBy(actor(session));
        noteRepo.save(n);
        auditService.recordAction("MONITOR_NOTE_DELETE", session, request, "MONITOR_NOTE",
                String.valueOf(id), detail(n.getMonitorType(), n.getTarget()));
        return ok(Map.of("message", "Note deleted"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────
    /**
     * Düzenleme/silme yetkisi — <b>hangi takımın</b> yöneticisi olduğuna bakar.
     *
     * <p>Eski hâl yalnızca ROL DİZESİNE bakıyordu ({@code "TEAM_ADMIN".equals(role)}): A takımının
     * yöneticisi, B takımının notunu düzenleyip silebiliyordu (silme yumuşak, geri alma arayüzü
     * de yok). Kapı artık notun kendi takım damgasına bağlı.
     */
    private void requireModify(HttpSession session, MonitorNote n) {
        ModifyDenial d = modifyDenial(session, n);
        if (d == ModifyDenial.TEAMLESS)
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu notu yalnız ekleyen ya da yönetici değiştirebilir",
                    "Only the person who added this note or an administrator can change it"));
        if (d == ModifyDenial.OTHER_TEAM)
            throw new SecurityException(com.sitemonitor.util.Msg.t(
                    "Bu not sizin takımınıza ait değil; yalnız ekleyen ya da takımın yöneticisi değiştirebilir",
                    "This note doesn't belong to your team; only the person who added it or the team's manager can change it"));
    }

    private enum ModifyDenial { NONE, TEAMLESS, OTHER_TEAM }

    /** {@link #requireModify} kuralının TEK kaynağı — GET satır bayrağı {@code can_modify} de bunu kullanır (K5). */
    private ModifyDenial modifyDenial(HttpSession session, MonitorNote n) {
        String user = (String) session.getAttribute("username");
        // Kendi notu — ama takımın kaydına hâlâ YAZABİLİYORSA (inceleme 5): paylaşımla not yazan kişinin paylaşımı
        // kaldırılınca notu (sahip takım damgalı) düzenlemesi / silmesi sürmesin. Takımsız eski not: yazarı değiştirebilir.
        if (user != null && user.equals(n.getAuthorUsername())
                && (n.getTeamId() == null || SessionScope.canOperateTeam(session, n.getTeamId()))) return ModifyDenial.NONE;
        if (SessionScope.isGlobalAdmin(session)) return ModifyDenial.NONE;
        // Takımsız (eski) kayıt: kime ait olduğu bilinmediği için yalnız global admin ya da yazarı
        // değiştirebilir — rol dizesine geri düşmek kapıyı yeniden açardı.
        if (n.getTeamId() == null) return ModifyDenial.TEAMLESS;
        if (!SessionScope.canManage(session, n.getTeamId())) return ModifyDenial.OTHER_TEAM;
        return ModifyDenial.NONE;
    }

    /** Yazma izni (monitoring.crud/edit) — düzenle / sil / ekle uçlarının ilk kapısı; okuma bayrakları için atmadan sorulur. */
    private boolean canWrite(HttpSession session) {
        return permissionService.allows(session, "monitoring.crud", "edit");
    }

    /**
     * Not satırları + {@code can_modify} (K5, UIM-13, 2026-10-22): düzenle / sil uçlarının kapısıyla AYNI yüklem
     * (yazma izni ∧ {@link #modifyDenial} = yok). Eskiden arayüz her okuyana Düzenle / Sil gösteriyordu; AUDIT, 7/24
     * operatörü ya da meslektaşının notuna bakan USER tıklayınca 403 + ACCESS_DENIED güvenlik olayı alıyordu.
     */
    private List<Object> withModifyFlags(HttpSession session, List<MonitorNote> notes) {
        if (objectMapper == null) return new java.util.ArrayList<>(notes);
        boolean write = canWrite(session);
        List<Object> out = new java.util.ArrayList<>(notes.size());
        for (MonitorNote n : notes) {
            Map<String, Object> row;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = objectMapper.convertValue(n, Map.class);
                row = new LinkedHashMap<>(m);
            } catch (RuntimeException e) {
                out.add(n);
                continue;
            }
            row.put("can_modify", write && modifyDenial(session, n) == ModifyDenial.NONE);
            out.add(row);
        }
        return out;
    }

    /**
     * Not bu oturumda GÖRÜNMELİ mi.
     *
     * <p>Takımsız (eski ya da global admin tarafından yazılmış) notlar görünür kalır: kime ait
     * oldukları bilinmiyor ve gizlemek mevcut içeriği sessizce yok ederdi. Yeni notların hepsi
     * takım damgası taşıyor, dolayısıyla kapı ileriye dönük tam.
     */
    private boolean noteVisible(HttpSession session, MonitorNote n) {
        if (n.getTeamId() == null) return true;
        return SessionScope.canViewMonitoring(session, n.getTeamId());   // + 7/24 operatörü (2026-10-04, salt okuma)
    }

    private static String normType(String type) {
        String t = type != null ? type.trim().toUpperCase() : "";
        if (!TYPES.contains(t)) throw new IllegalArgumentException("Geçersiz izleme tipi: " + type);
        return t;
    }

    private static String reqTarget(String target) {
        String tg = target != null ? target.trim() : "";
        if (tg.isEmpty()) throw new IllegalArgumentException("target zorunlu");
        if (tg.length() > 500) throw new IllegalArgumentException("target çok uzun");
        return tg;
    }

    private static void checkLen(String s) {
        if (s != null && s.length() > MAX)
            throw new IllegalArgumentException("Alan " + MAX + " karakteri aşamaz");
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }
    private static String trimOrNull(String s) { return (s == null || s.trim().isEmpty()) ? null : s.trim(); }

    private static String detail(String type, String target) {
        return "{\"type\":\"" + type + "\",\"target\":\"" + target.replace("\"", "\\\"") + "\"}";
    }

    private Long sessionTeamId(HttpSession session) {
        Object v = session.getAttribute("teamId");
        return v instanceof Number num ? num.longValue() : null;
    }

    private static String now() { return ISO.format(Instant.now()); }

    private void requireAuth(HttpSession session) {
        if (session.getAttribute("username") == null)
            throw new SecurityException("Authentication required");
    }

    private String actor(HttpSession session) {
        Object u = session.getAttribute("username");
        return u != null ? u.toString() : "anonymous";
    }

    private ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        Map<String, Object> r = new LinkedHashMap<>(body);
        r.put("success", true);
        r.put("timestamp", Instant.now().toString());
        return ResponseEntity.ok(r);
    }
}
