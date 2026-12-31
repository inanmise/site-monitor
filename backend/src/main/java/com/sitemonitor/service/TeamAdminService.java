package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.MonitorSchedule;
import com.sitemonitor.model.NotificationGroup;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.HttpMonitorRepository;
import com.sitemonitor.repository.KeywordMonitorRepository;
import com.sitemonitor.repository.NotificationGroupRepository;
import com.sitemonitor.repository.PageMonitorRepository;
import com.sitemonitor.repository.PageSpeedMonitorRepository;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.repository.PortMonitorRepository;
import com.sitemonitor.repository.ScriptedMonitorRepository;
import com.sitemonitor.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Takım yönetimi zenginleştirmeleri (2026-09-20): satır sayaçları, silme/pasifleştirme ETKİ önizlemesi ve
 * varlıkları hedef takıma taşıma.
 *
 * <p>{@code deleteTeam} üç engeli metinle söylüyordu ("önce sertifikaları taşıyın…"); yönetici hangi
 * sertifikaların, kaç izlemenin, kimlerin bağlı olduğunu görmeden bir bir arıyordu. Önizleme listeyi verir,
 * {@link #moveAll} bildirim grubundaki "409 → taşı" desenini takıma uygular: envanter, dokuz izleme türü,
 * üyelikler, eskalasyon kişileri ve bildirim grupları hedef takıma geçer; sonra silme engelsiz düşer.
 */
@Service
@RequiredArgsConstructor
public class TeamAdminService {

    static final int SAMPLE = 20;

    private final TeamRepository teamRepo;
    private final AppUserRepository userRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final EscalationContactRepository contactRepo;
    private final NotificationGroupRepository groupRepo;
    private final AlertEventRepository alertEventRepo;
    private final HttpMonitorRepository httpRepo;
    private final PortMonitorRepository portRepo;
    private final PingMonitorRepository pingRepo;
    private final DnsMonitorRepository dnsRepo;
    private final KeywordMonitorRepository keywordRepo;
    private final PageMonitorRepository pageRepo;
    private final PageSpeedMonitorRepository pageSpeedRepo;
    private final ScriptedMonitorRepository scriptedRepo;
    private final DomainMonitorRepository domainRepo;

    /** Üyelik kaynak izi (2026-09-26): taşınan üyelik TEAM_MOVE olarak işaretlenir. Null-güvenli alan
     *  enjeksiyonu — yapıcıyla kurulan birim testleri iz tutmadan çalışır. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TeamMembershipSourceService teamSources;

    void setTeamSources(TeamMembershipSourceService teamSources) {
        this.teamSources = teamSources;
    }

    /**
     * Takım belgeleri (2026-10-22, ADMIN-1): kanal teknik hata raporu kanalları + raporları, takım şablon kütüphanesi ve
     * bakım pencereleri. Takım silinince yetim kuralları ({@code RetentionCatalog} tech-error-*-orphan) kanalları, raporları,
     * görselleri ve geçmişi KALICI siliyordu; etki önizlemesi bunları hiç saymıyor, "Taşı" taşımıyordu. Artık etki onları
     * sayar (silmeyi engeller), {@link #moveAll} taşır. Alan enjeksiyonu (kurucu ve {@code @InjectMocks} testleri
     * değişmesin); yokken (dilimli test) bölüm atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.MaintenanceWindowRepository maintenanceRepo;

    void setJdbc(org.springframework.jdbc.core.JdbcTemplate jdbc) { this.jdbc = jdbc; }
    void setMaintenanceRepo(com.sitemonitor.repository.MaintenanceWindowRepository repo) { this.maintenanceRepo = repo; }

    /** Açık alarmların takım damgası taşıması hedefli (R2b · F) — isteğe bağlı; yokken eski yol. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.AlertEventFieldWriter alertFieldWriter;

    void setAlertFieldWriter(com.sitemonitor.service.AlertEventFieldWriter w) { this.alertFieldWriter = w; }

    /**
     * Veritabanı sorgu izlemesi (11. tür, 2026-10-31): izlemeler, takımın kayıtlı bağlantıları ve sorgu şablonları. Bağlantı ve
     * şablon TAKIM BELGESİDİR — etki önizlemesi onları sayar (silmeyi engeller, "önce taşı"), {@link #moveAll} izlemelerle
     * BİRLİKTE taşır (izleme ve bağlantısı aynı takımda kalmalı). Alan enjeksiyonu: kurucu ve elle kurulan testler değişmesin;
     * yokken bölüm atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbQueryMonitorRepository dbQueryRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbConnectionProfileRepository dbConnectionRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbQueryTemplateRepository dbQueryTemplateRepo;

    void setDbQueryRepos(com.sitemonitor.repository.DbQueryMonitorRepository monitors,
                         com.sitemonitor.repository.DbConnectionProfileRepository connections,
                         com.sitemonitor.repository.DbQueryTemplateRepository templates) {
        this.dbQueryRepo = monitors;
        this.dbConnectionRepo = connections;
        this.dbQueryTemplateRepo = templates;
    }

    /**
     * Nabız izlemesi (12. tür, 2026-11-26): etki önizlemesi sayar, {@link #moveAll} izlemelerle birlikte taşır. Ad TÜM
     * takımlarda tekildir (alarm anahtarı, {@code ux_hbm_name_lower}) — taşımada ad çakışması olamaz, plan adımı yok.
     * Takım belgesi (bağlantı / şablon) yoktur. Alan enjeksiyonu: kurucu ve elle kurulan testler değişmesin; yokken atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatRepo;

    void setHeartbeatRepo(com.sitemonitor.repository.HeartbeatMonitorRepository r) { this.heartbeatRepo = r; }

    /**
     * Takım × izleme ailesi çalışma kılavuzları (İ3 §13, inceleme #11): etki önizlemesi BİLGİ olarak listeler (silmeyi
     * ENGELLEMEZ — takım silinirse kılavuzları da silinir, {@code AdminController.deleteTeam}); {@link #moveAll} hedefe
     * taşır. Hedefte aynı ailenin kılavuzu varsa HEDEFİNKİ KALIR (yazılmış metin ezilmez, iki metin birleştirilmez); kaynağın
     * o ailedeki kılavuzu taşınmaz ve {@code team_guides_kept} olarak sayılır. Alan enjeksiyonu; yokken bölüm atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.TeamGuideRepository teamGuideRepo;

    void setTeamGuideRepo(com.sitemonitor.repository.TeamGuideRepository r) { this.teamGuideRepo = r; }

    /**
     * Alarm iletimi (2026-11-05): etki önizlemesi takımın sahibi olduğu ve ona gelen iletimleri BİLGİ olarak sayar (silmeyi
     * ENGELLEMEZ — takımla birlikte silinir); {@link #moveAll} sahibi olduğu iletimleri hedefe taşır, gelenleri siler. Alan
     * enjeksiyonu: kurucu ve elle kurulan testler değişmesin; yokken bölüm atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.forward.AlertForwardService alertForwards;

    void setAlertForwards(com.sitemonitor.service.forward.AlertForwardService s) { this.alertForwards = s; }

    /**
     * Nöbet rutinleri (2026-11-26): etki önizlemesinde BİLGİ (engel değil) — rutin takımla birlikte silinir, taşınmaz
     * (takıma özgü kontrol listesi). Alan enjeksiyonu: yokken bölüm atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.oncallroutine.OnCallRoutineService oncallRoutines;

    void setOncallRoutines(com.sitemonitor.service.oncallroutine.OnCallRoutineService s) { this.oncallRoutines = s; }

    /**
     * Hatırlatmalar (2026-12-11): etki önizlemesinde BİLGİ (engel değil); "Taşı" takım hatırlatmalarını + listelerini hedefe
     * taşır, takım silinirse birlikte silinir. Alan enjeksiyonu: yokken bölüm atlanır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.reminder.ReminderService reminderService;

    void setReminderService(com.sitemonitor.service.reminder.ReminderService s) { this.reminderService = s; }

    /** Kuantum tedarikçi takibi (2026-12-12, paket G2): etki önizlemesinde BİLGİ; "Taşı" taleplerin takımını hedefe geçirir. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.sitemonitor.service.crypto.PqcVendorService pqcVendors;

    void setPqcVendors(com.sitemonitor.service.crypto.PqcVendorService s) { this.pqcVendors = s; }

    /** Kuantum risk istisnaları (2026-12-24, paket K-D): etki önizlemesinde BİLGİ; "Taşı" istisnaların takımını hedefe geçirir. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.sitemonitor.service.crypto.PqcExceptionService pqcExceptions;

    void setPqcExceptions(com.sitemonitor.service.crypto.PqcExceptionService s) { this.pqcExceptions = s; }

    /**
     * Takım adresi yalnız pasif hesaplara mı ait (2026-11-13 hata taraması, kapsam panosu): gönderim süzgeci böyle adresi
     * düşürür — takım adresi "var" diye ulaşım yeşil görünmesin. Alan enjeksiyonu: yokken alan {@code null} (bilinmiyor).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InactiveRecipientGuard inactiveGuard;

    void setInactiveGuard(InactiveRecipientGuard g) { this.inactiveGuard = g; }

    /** Taşıma çakışması: hedef takımda aynı adlı kanal / şablon ya da hedefin sınırı dolu → 409, HİÇBİR şey taşınmaz. */
    public static class MoveConflictException extends com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException {
        public MoveConflictException(String code, String message) { super(code, message, null); }
    }

    /** İzleme türü → repo; tür adı UI etiketi anahtarıdır (todayMonitorRows ile aynı sözlük). */
    private Map<String, JpaRepository<? extends MonitorSchedule, Long>> monitorRepos() {
        Map<String, JpaRepository<? extends MonitorSchedule, Long>> m = new LinkedHashMap<>();
        m.put("HTTP", httpRepo); m.put("PORT", portRepo); m.put("PING", pingRepo); m.put("DNS", dnsRepo);
        m.put("KEYWORD", keywordRepo); m.put("PAGE", pageRepo); m.put("PAGESPEED", pageSpeedRepo);
        m.put("SCRIPTED", scriptedRepo); m.put("DOMAIN", domainRepo);
        if (dbQueryRepo != null) m.put("DBQUERY", dbQueryRepo);
        if (heartbeatRepo != null) m.put("HEARTBEAT", heartbeatRepo);
        return m;
    }

    /**
     * Takım id → {members, domains, ug_domains, monitors, open_alerts, contacts, groups, members_inactive, email_inactive_only}.
     * Tek geçiş, takım başına sorgu yok. {@code ug_domains} (2026-11-13 hata taraması): takımın UG olarak bağlı olduğu aktif
     * envanter kaydı (UG = SY olan kayıt sayılmaz) — sertifika alarmı UG takımına KENDİ kişileriyle de gider; yalnız-UG takımı
     * "varlık yok" sayılmasın. {@code email_inactive_only}: takım adresinin TÜM parçaları yalnız pasif hesaplara ait mi
     * (adres yoksa {@code false}; pasif listesi okunamazsa / süzgeç yoksa {@code null} = bilinmiyor).
     */
    public Map<Long, Map<String, Object>> stats() {
        // [members, domains, monitors, open_alerts, contacts, groups, members_inactive, ug_domains]
        // 2026-11-17 perf: Takımlar sayfası ve yönetim özeti yoklar — tam varlıklar (kullanıcı fotoğrafı, izleme / alarm
        // TEXT kolonları) yerine dar izdüşümler ve takım başına gruplu sayımlar; anlam birebir aynı (aktif = TRUE, grup
        // için NULL da etkin, takımsız satır sayılmaz).
        Map<Long, int[]> c = new LinkedHashMap<>();
        Map<Long, String> teamEmails = new HashMap<>();
        for (var t : teamRepo.findAll()) { c.put(t.getId(), new int[8]); teamEmails.put(t.getId(), t.getEmail()); }
        // Üyelik: birincil takım + ek takımlar (aynı takım bir kez) — eski {teamId} ∪ teamIds kümesi.
        Map<Long, LinkedHashSet<Long>> memberships = new LinkedHashMap<>();
        Map<Long, Boolean> inactiveById = new HashMap<>();
        for (Object[] r : userRepo.findCounterRows()) {
            if (r == null || !(r[0] instanceof Number id)) continue;
            LinkedHashSet<Long> ids = memberships.computeIfAbsent(id.longValue(), k -> new LinkedHashSet<>());
            if (r[1] instanceof Number t) ids.add(t.longValue());
            inactiveById.put(id.longValue(), !Boolean.TRUE.equals(r[2]));
        }
        for (Object[] r : userRepo.findAllTeamMembershipPairs()) {
            if (r == null || r.length < 2 || !(r[0] instanceof Number id) || !(r[1] instanceof Number t)) continue;
            LinkedHashSet<Long> ids = memberships.get(id.longValue());
            if (ids != null) ids.add(t.longValue());
        }
        for (var e : memberships.entrySet()) {
            boolean inactive = Boolean.TRUE.equals(inactiveById.get(e.getKey()));
            for (Long id : e.getValue()) { bump(c, id, 0); if (inactive) bump(c, id, 6); }
        }
        for (Object[] r : inventoryRepo.findActiveDomainTeams()) {
            if (r == null || r.length < 2) continue;
            Long team = r[1] instanceof Number n ? n.longValue() : null;
            Long ug = r.length > 2 && r[2] instanceof Number n ? n.longValue() : null;
            bump(c, team, 1);
            if (ug != null && !ug.equals(team)) bump(c, ug, 7);
        }
        for (java.util.function.Supplier<List<Object[]>> counts : monitorCounters()) addCounts(c, counts.get(), 2);
        addCounts(c, alertEventRepo.countOpenByTeam(), 3);
        addCounts(c, contactRepo.countActiveByTeam(), 4);
        addCounts(c, groupRepo.countActiveByTeam(), 5);
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        for (var e : c.entrySet()) {
            int[] v = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("members", v[0]); m.put("domains", v[1]); m.put("monitors", v[2]);
            m.put("open_alerts", v[3]); m.put("contacts", v[4]); m.put("groups", v[5]);
            // 2026-10-02: üye sayısının pasif kısmı (members = toplam, pasifler dâhil) — arayüz "N aktif · M pasif" yazar.
            m.put("members_inactive", v[6]);
            m.put("ug_domains", v[7]);
            m.put("email_inactive_only", emailInactiveOnly(teamEmails.get(e.getKey())));
            out.put(e.getKey(), m);
        }
        return out;
    }

    /** Takım adresi (virgül / noktalı virgülle çoklu olabilir) yalnız pasif hesaplara mı ait; adres yok → false; bilinmiyor → null. */
    private Boolean emailInactiveOnly(String email) {
        if (email == null || email.isBlank()) return false;
        if (inactiveGuard == null) return null;
        List<String> parts = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String p : email.split("[,;]")) {
            if (!p.isBlank() && seen.add(p.trim().toLowerCase(java.util.Locale.ROOT))) parts.add(p.trim());
        }
        if (parts.isEmpty()) return false;
        try {
            List<String> passive = inactiveGuard.inactiveOnlyEmailsOf(parts);
            return passive == null ? null : passive.size() >= parts.size();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Takım başına aktif izleme sayımları — {@link #monitorRepos()} ile aynı türler (sorgu tam varlık okumaz). */
    private List<java.util.function.Supplier<List<Object[]>>> monitorCounters() {
        List<java.util.function.Supplier<List<Object[]>>> out = new ArrayList<>(List.of(
                httpRepo::countActiveByTeam, portRepo::countActiveByTeam, pingRepo::countActiveByTeam,
                dnsRepo::countActiveByTeam, keywordRepo::countActiveByTeam, pageRepo::countActiveByTeam,
                pageSpeedRepo::countActiveByTeam, scriptedRepo::countActiveByTeam, domainRepo::countActiveByTeam));
        if (dbQueryRepo != null) out.add(dbQueryRepo::countActiveByTeam);
        if (heartbeatRepo != null) out.add(heartbeatRepo::countActiveByTeam);
        return out;
    }

    /** Gruplu sayım satırları {@code [teamId, count]} → sayaç; bilinmeyen takım (silinmiş) yok sayılır ({@link #bump} kuralı). */
    private static void addCounts(Map<Long, int[]> c, List<Object[]> rows, int idx) {
        if (rows == null) return;
        for (Object[] r : rows) {
            if (r == null || r.length < 2 || !(r[0] instanceof Number t) || !(r[1] instanceof Number n)) continue;
            int[] v = c.get(t.longValue());
            if (v != null) v[idx] += (int) n.longValue();
        }
    }

    private static void bump(Map<Long, int[]> c, Long teamId, int idx) {
        if (teamId == null) return;
        int[] v = c.get(teamId);
        if (v != null) v[idx]++;
    }

    /** Silme/pasifleştirme etki önizlemesi: bağlı varlıklar ad örnekleriyle (kalıcı yazma yok). */
    public Map<String, Object> impact(Long teamId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<CertificateInventory> inv = inventoryRepo.findByTeamIdOrderByDomainAsc(teamId);
        out.put("domains", sample(inv.stream().map(CertificateInventory::getDomain).toList()));
        // UG olarak bağlı kayıtlar da etkidir (2026-09-28): sayılmazsa takım silinir, kaydın UG'si silinmiş takımı gösterir
        // ve UG yolu (adres + kendi kişileri) sessizce kaybolur; yalnız UG'li kayıt sahipsiz kalır.
        List<CertificateInventory> ugInv = inventoryRepo.findByUgTeamIdOrderByDomainAsc(teamId);
        out.put("ug_domains", sample(ugInv.stream().map(CertificateInventory::getDomain).toList()));
        Map<String, Integer> byType = new LinkedHashMap<>();
        List<String> monitorNames = new ArrayList<>();
        for (var e : monitorRepos().entrySet()) {
            int n = 0;
            for (MonitorSchedule m : e.getValue().findAll()) {
                if (Objects.equals(m.getTeamId(), teamId)) { n++; monitorNames.add(e.getKey() + ": " + m.getName()); }
            }
            if (n > 0) byType.put(e.getKey(), n);
        }
        out.put("monitors", sample(monitorNames));
        out.put("monitors_by_type", byType);
        List<String> users = new ArrayList<>();
        for (AppUser u : userRepo.findAll()) {
            boolean member = Objects.equals(u.getTeamId(), teamId) || (u.getTeamIds() != null && u.getTeamIds().contains(teamId));
            if (member) users.add(u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() + " (" + u.getUsername() + ")" : u.getUsername());
        }
        out.put("users", sample(users));
        out.put("contacts", sample(contactRepo.findByTeamIdOrderByRoleAsc(teamId).stream().map(EscalationContact::getName).toList()));
        out.put("groups", sample(groupRepo.findByTeamIdOrderByNameAsc(teamId).stream().map(NotificationGroup::getName).toList()));
        long open = alertEventRepo.findAllOpenOrderBySeverity().stream().filter(a -> Objects.equals(a.getTeamId(), teamId)).count();
        out.put("open_alerts", open);
        // Takım belgeleri (2026-10-22, ADMIN-1): kanallar (raporlarıyla), şablon kütüphanesi, süren / yaklaşan / duraklatılmış
        // bakım pencereleri silmeyi ENGELLER ("Taşı" hepsini taşır). Bitmiş bakım penceresi engel değildir (taşımayla gider).
        List<String> channels = names("SELECT name FROM tech_error_channels WHERE team_id = ? ORDER BY name", teamId);
        Map<String, Object> channelSample = sample(channels);
        channelSample.put("reports", count("SELECT COUNT(*) FROM tech_error_reports WHERE team_id = ?", teamId));
        out.put("te_channels", channelSample);
        List<String> templates = names("SELECT name FROM tech_error_team_templates WHERE team_id = ? ORDER BY name", teamId);
        out.put("te_templates", sample(templates));
        List<String> windows = liveWindowNames(teamId, java.time.Instant.now());
        out.put("maintenance_windows", sample(windows));
        // Veritabanı sorgu izlemesi (2026-10-31): kayıtlı bağlantılar ve sorgu şablonları da takım belgesidir — silmeyi engeller.
        List<String> dbConnections = dbConnectionRepo == null ? List.of()
                : dbConnectionRepo.findByTeamIdOrderByNameAsc(teamId).stream().map(com.sitemonitor.model.DbConnectionProfile::getName).toList();
        out.put("dbq_connections", sample(dbConnections));
        List<String> dbTemplates = dbQueryTemplateRepo == null ? List.of()
                : dbQueryTemplateRepo.findByTeamIdOrderByNameAsc(teamId).stream().map(com.sitemonitor.model.DbQueryTemplate::getName).toList();
        out.put("dbq_templates", sample(dbTemplates));
        // Yönetici özeti takım ayarı / geçmişi: BİLGİ (engel değil) — takımla birlikte silinir (yetim kuralı), taşınmaz.
        Map<String, Object> exec = new LinkedHashMap<>();
        exec.put("settings", count("SELECT COUNT(*) FROM executive_summary_team_settings WHERE team_id = ?", teamId) > 0);
        exec.put("reports", count("SELECT COUNT(*) FROM executive_summary_team_reports WHERE team_id = ?", teamId));
        out.put("executive_summary", exec);
        // Nöbet rutini (2026-11-26): BİLGİ (engel değil) — takımla birlikte silinir.
        if (oncallRoutines != null) {
            try {
                out.put("oncall_routine", oncallRoutines.impact(teamId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takımın nöbet rutini sayılamadı: {}", e.toString());
            }
        }
        // Hatırlatmalar (2026-12-11): BİLGİ (engel değil) — taşınır ya da takımla silinir.
        if (reminderService != null) {
            try {
                out.put("reminders", reminderService.impact(teamId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takımın hatırlatmaları sayılamadı: {}", e.toString());
            }
        }
        // Takım kılavuzları (İ3 inceleme #11): BİLGİ (engel değil) — "Taşı" hedefe taşır, takım silinirse silinir. Aile
        // anahtarları gider (ön yüz çevirir); okunamazsa anahtar yok = bilinmiyor (sessiz "kılavuz yok" değil, WARN).
        if (teamGuideRepo != null) {
            try {
                out.put("team_guides", sample(teamGuideRepo.findByTeamIdOrderByFamilyAsc(teamId).stream()
                        .map(com.sitemonitor.model.TeamGuide::getFamily).toList()));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takımın kılavuzları sayılamadı: {}", e.toString());
            }
        }
        // Alarm iletimi (2026-11-05): BİLGİ (engel değil) — takımla birlikte silinir (sahibi olduğu + ona gelen).
        if (alertForwards != null) {
            try {
                out.put("alert_forwards", alertForwards.impactOf(teamId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takımın alarm iletimleri sayılamadı: {}", e.toString());
            }
        }
        // Kuantum tedarikçi izleme listesi (2026-12-11, paket B): BİLGİ (engel değil) — "Taşı" hedefe taşır, takım silinirse
        // satırlar yetim saklama kuralıyla silinir. Okunamazsa 0 (bilgi satırı; engel değil).
        out.put("pqc_watch", count("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = ?", teamId));
        // Takım panosu (Kişisel Panom P-A, 2026-12-25): BİLGİ (engel değil) — "Taşı" hedefe geçirir (hedefte yayındaki pano
        // varsa HEDEFİNKİ kalır), takım silinirse onaydan sonra silinir. Okunamazsa 0 (bilgi satırı).
        out.put("team_dashboard", count("SELECT COUNT(*) FROM team_dashboards WHERE team_id = ?", teamId));
        // Kuantum tedarikçi takibi talepleri (2026-12-12, paket G2): BİLGİ — envanter kaydına bağlıdır; "Taşı" taşır, silme siler.
        if (pqcVendors != null) {
            try {
                out.put("pqc_vendor_requests", pqcVendors.countForTeam(teamId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takımın tedarikçi talepleri sayılamadı: {}", e.toString());
            }
        }
        // Kuantum risk istisnaları (2026-12-24, paket K-D): BİLGİ — envanter kaydına bağlıdır; "Taşı" taşır, silme siler.
        if (pqcExceptions != null) {
            try {
                out.put("pqc_exceptions", pqcExceptions.countForTeam(teamId));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takımın risk istisnaları sayılamadı: {}", e.toString());
            }
        }
        // AÇIK alarm da bağlı kayıttır (2026-09-28, Y1): damgası bu takımda kalan açık alarmın yeniden uyarısı,
        // eskalasyonu ve çözümü takım silinince hiçbir adrese/kişiye gitmezdi (sessiz susma). "Taşı" açık alarmları da
        // taşır; taşımadan silme 409 alır.
        boolean empty = inv.isEmpty() && ugInv.isEmpty() && monitorNames.isEmpty() && users.isEmpty() && open == 0
                && contactRepo.findByTeamIdOrderByRoleAsc(teamId).isEmpty() && groupRepo.findByTeamIdOrderByNameAsc(teamId).isEmpty()
                && channels.isEmpty() && templates.isEmpty() && windows.isEmpty()
                && dbConnections.isEmpty() && dbTemplates.isEmpty();
        out.put("empty", empty);
        return out;
    }

    /** Tek sütunlu ad listesi; JDBC yoksa (dilimli test) ya da tablo okunamazsa boş liste — eski davranış. */
    private List<String> names(String sql, Long teamId) {
        if (jdbc == null) return List.of();
        try {
            List<String> out = new ArrayList<>();
            for (String n : jdbc.queryForList(sql, String.class, teamId)) out.add(n == null ? "—" : n);
            return out;
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).warn("Takım etkisi okunamadı ({}): {}", sql, e.toString());
            throw new IllegalStateException(com.sitemonitor.util.Msg.t(
                    "Takıma bağlı belgeler okunamadı; takım silinmedi. Birkaç saniye sonra yeniden deneyin.",
                    "The team's linked documents could not be read; the team was not deleted. Try again in a few seconds."));
        }
    }

    private long count(String sql, Long teamId) {
        if (jdbc == null) return 0;
        try {
            Long n = jdbc.queryForObject(sql, Long.class, teamId);
            return n == null ? 0 : n;
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).debug("Takım etkisi sayılamadı ({}): {}", sql, e.toString());
            return 0;
        }
    }

    /** Takımın bitmemiş bakım pencereleri (süren, yaklaşan, duraklatılmış, tekrarlayan) — ad listesi. */
    private List<String> liveWindowNames(Long teamId, java.time.Instant now) {
        if (maintenanceRepo == null) return List.of();
        List<String> out = new ArrayList<>();
        for (com.sitemonitor.model.MaintenanceWindow w : maintenanceRepo.findAll()) {
            if (!Objects.equals(w.getTeamId(), teamId) || windowFinished(w, now)) continue;
            out.add(w.getName() == null ? "—" : w.getName());
        }
        return out;
    }

    /** Tek seferlik pencere bitti mi ({@code MaintenanceService.computeStatus} "completed" ile aynı kural). Tekrarlayan asla bitmez. */
    static boolean windowFinished(com.sitemonitor.model.MaintenanceWindow w, java.time.Instant now) {
        String rec = w.getRecurrence() == null ? "NONE" : w.getRecurrence();
        if (!"NONE".equals(rec)) return false;
        java.time.Instant start = parseIso(w.getStartAt());
        if (start == null) return false;
        int dur = w.getDurationMinutes() == null ? 60 : Math.max(1, w.getDurationMinutes());
        return now.isAfter(start.plus(java.time.Duration.ofMinutes(dur)));
    }

    private static java.time.Instant parseIso(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            String v = iso.trim();
            if (v.endsWith("Z") || v.matches(".*[+-]\\d\\d:?\\d\\d$")) return java.time.Instant.parse(v);
            return java.time.LocalDateTime.parse(v).toInstant(java.time.ZoneOffset.UTC);
        } catch (Exception e) { return null; }
    }

    private static Map<String, Object> sample(List<String> all) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", all.size());
        m.put("items", all.size() > SAMPLE ? new ArrayList<>(all.subList(0, SAMPLE)) : all);
        return m;
    }

    /**
     * Tüm bağlı varlıkları {@code from} takımından {@code to} takımına taşır. Kullanıcı üyeliğinde {@code from}
     * yerine {@code to} yazılır (zaten üyeyse yalnız {@code from} düşer); birincil takım {@code from} ise {@code to}
     * olur. Üyelik admin tarafından değiştiği için LDAP'a karşı kilitlenir (updateUser sözleşmesi).
     */
    @Transactional
    public Map<String, Integer> moveAll(Long from, Long to) {
        if (from == null || to == null || from.equals(to)) throw new IllegalArgumentException("Kaynak ve hedef takım farklı olmalı");
        if (teamRepo.findById(to).isEmpty()) throw new IllegalArgumentException("Hedef takım bulunamadı: " + to);
        // Takım belgeleri ÖNCE denetlenir (2026-10-22, ADMIN-1): hedefte aynı adlı kanal / şablon ya da dolu sınır → 409,
        // hiçbir şey taşınmaz (işlem geri alınır). Kanal adı takım içinde tekildir (uk_tech_error_channel_team_name).
        DocumentMove docs = planDocumentMove(from, to);
        planDbQueryMove(from, to);   // veritabanı sorgu izlemesi: ad çakışması / şablon sınırı → 409, hiçbir şey taşınmaz
        planForwardMove(from, to);   // alarm iletimi: hedefin takım başına iletim sınırı aşılırsa → 409, hiçbir şey taşınmaz
        planPqcWatchMove(from, to);  // kuantum tedarikçi listesi: aynı ana bilgisayar / takım sınırı → 409, hiçbir şey taşınmaz
        Map<String, Integer> moved = new LinkedHashMap<>();
        int n = 0;
        for (CertificateInventory i : inventoryRepo.findByTeamIdOrderByDomainAsc(from)) {
            i.setTeamId(to);
            if (from.equals(i.getUgTeamId())) i.setUgTeamId(null);   // SY = UG idi: taşınınca hedef ikisi → UG gereksiz
            inventoryRepo.save(i); n++;
        }
        moved.put("domains", n);
        // UG bağı da taşınır (2026-09-28): eskiden yalnız SY taşınıyordu; takım silinince UG silinmiş takımı gösterip
        // kaydın UG alıcıları (adres + kendi kişileri) sessizce kayboluyordu. Hedef zaten SY ise UG boşa düşer
        // (aynı takım iki rolde anlamsız — SY yeter).
        n = 0;
        for (CertificateInventory i : inventoryRepo.findByUgTeamIdOrderByDomainAsc(from)) {
            if (!from.equals(i.getUgTeamId())) continue;   // yukarıda zaten taşındı
            i.setUgTeamId(to.equals(i.getTeamId()) ? null : to);
            inventoryRepo.save(i); n++;
        }
        moved.put("ug_domains", n);
        n = 0;
        n += moveMonitors(httpRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(portRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(pingRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(dnsRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(keywordRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(pageRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(pageSpeedRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(scriptedRepo, from, to, (m, t) -> m.setTeamId(t));
        n += moveMonitors(domainRepo, from, to, (m, t) -> m.setTeamId(t));
        if (dbQueryRepo != null) n += moveMonitors(dbQueryRepo, from, to, (m, t) -> m.setTeamId(t));
        // Nabız: canlı durum / anahtar kolonları varlıkta updatable = false — kayıt yalnız yapılandırma kolonlarını yazar
        if (heartbeatRepo != null) n += moveMonitors(heartbeatRepo, from, to, (m, t) -> m.setTeamId(t));
        moved.put("monitors", n);
        // Bağlantılar ve şablonlar izlemelerle AYNI işlemde taşınır (izleme başka takımın bağlantısına bağlı kalmasın).
        moved.put("dbq_connections", dbConnectionRepo == null ? 0 : dbConnectionRepo.moveTeam(from, to));
        moved.put("dbq_templates", dbQueryTemplateRepo == null ? 0 : dbQueryTemplateRepo.moveTeam(from, to));
        n = 0;
        for (AppUser u : userRepo.findAll()) {
            boolean primary = Objects.equals(u.getTeamId(), from);
            boolean member = u.getTeamIds() != null && u.getTeamIds().contains(from);
            if (!primary && !member) continue;
            LinkedHashSet<Long> ids = new LinkedHashSet<>(u.getTeamIds() == null ? List.of() : u.getTeamIds());
            boolean alreadyInTarget = ids.contains(to) || Objects.equals(u.getTeamId(), to);
            ids.remove(from);
            ids.add(to);
            u.setTeamIds(ids);
            if (primary || u.getTeamId() == null) u.setTeamId(to);
            u.setTeamLocked(true);
            userRepo.save(u);
            if (teamSources != null) {
                teamSources.forget(u.getId(), List.of(from));
                // Hedefe zaten üyeyse (ör. AD grubundan) mevcut izi EZME — üyelik taşımadan gelmedi.
                if (!alreadyInTarget) teamSources.record(u.getId(), to, com.sitemonitor.model.UserTeamSource.TEAM_MOVE,
                        "#" + from, TeamMembershipSourceService.currentActor());
            }
            n++;
        }
        moved.put("users", n);
        n = 0;
        for (EscalationContact c : contactRepo.findByTeamIdOrderByRoleAsc(from)) { c.setTeamId(to); contactRepo.save(c); n++; }
        moved.put("contacts", n);
        n = 0;
        for (NotificationGroup g : groupRepo.findByTeamIdOrderByNameAsc(from)) {
            // Hedefte aynı adlı grup varsa çakışmasın; varsayılan bayrağı hedefte ikinci varsayılan üretmesin.
            g.setTeamId(to);
            if (Boolean.TRUE.equals(g.getIsDefault())) g.setIsDefault(false);
            groupRepo.save(g); n++;
        }
        moved.put("groups", n);
        // AÇIK alarmların takım damgası da hedefe geçer (2026-09-28, Y1). Damga, yeniden uyarı / eskalasyon / çözüm /
        // tekrar bildir / fırtınada envanterden ÖNCE okunur; taşınmazsa açık alarm eski (ya da silinmiş) takıma
        // gitmeye devam ederdi — adresi ve kişileri artık hedefte. KAPANMIŞ olayların damgası tarih kaydıdır, dokunulmaz.
        // Bildirim grubu damgası taşınan gruba işaret ettiği için tutarlı kalır.
        // R2b · F (2026-10-23): TEK hedefli UPDATE (yalnız team_id, yalnız AÇIK alarm) — okunan alarmların bütünüyle kaydı,
        // okuma ile işlem sonu arasında kapanan alarmı (resolved = false geri yazılarak) yeniden açıyor, arada yazılmış onayı /
        // damgayı geri alıyordu; işlem içindeki yönetilen varlık da hiç okunmaz / kirlenmez. Yazıcı yokken (birim testi) eski yol.
        n = 0;
        if (alertFieldWriter != null) {
            n = alertFieldWriter.moveOpenAlertsToTeam(from, to);
        } else {
            for (AlertEvent a : alertEventRepo.findAllOpenOrderBySeverity()) {
                if (!Objects.equals(a.getTeamId(), from) || Boolean.TRUE.equals(a.getResolved())) continue;
                a.setTeamId(to);
                alertEventRepo.save(a);
                n++;
            }
        }
        moved.put("open_alerts", n);
        applyDocumentMove(docs, from, to, moved);
        // Bakım pencereleri de takımla gider (2026-10-22, ADMIN-5): sahibi silinmiş pencere kimsenin listesinde görünmüyor,
        // kimse düzenleyemiyor ama hedeflerini susturmaya devam ediyordu. Susturma hedeflere bağlıdır — takım değişimi
        // yalnız görünürlüğü / yönetimi değiştirir.
        n = 0;
        if (maintenanceRepo != null) {
            String at = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                    .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now());
            for (com.sitemonitor.model.MaintenanceWindow w : maintenanceRepo.findAll()) {
                if (!Objects.equals(w.getTeamId(), from)) continue;
                w.setTeamId(to);
                w.setUpdatedAt(at);
                maintenanceRepo.save(w);
                n++;
            }
        }
        moved.put("maintenance_windows", n);
        // Takım kılavuzları (İ3 inceleme #11): hedefte aynı ailenin kılavuzu yoksa taşınır; varsa hedefinki kalır, kaynağınki
        // taşınmaz (sayılır — takım sonra silinirse onunla silinir; ekran bunu söyler).
        if (teamGuideRepo != null) {
            Set<String> targetFamilies = new HashSet<>();
            for (com.sitemonitor.model.TeamGuide g : teamGuideRepo.findByTeamIdOrderByFamilyAsc(to)) targetFamilies.add(g.getFamily());
            int guides = 0, kept = 0;
            for (com.sitemonitor.model.TeamGuide g : teamGuideRepo.findByTeamIdOrderByFamilyAsc(from)) {
                if (targetFamilies.contains(g.getFamily())) { kept++; continue; }
                g.setTeamId(to);
                teamGuideRepo.save(g);
                guides++;
            }
            moved.put("team_guides", guides);
            moved.put("team_guides_kept", kept);
        }
        // Alarm iletimi (2026-11-05): sahibi olduğu iletimler hedefe geçer; GELEN iletimler, hedefe giden (taşınınca kendi
        // kendine iletim olurdu) ve hedefte zaten olan iletimler silinir — aynı işlemde. 2026-11-06: kapsamı tüm izlemeler /
        // seçilen türler olan etkin iletimler duraklatılarak taşınır (kapsam hedef takımın izlemelerine genişlerdi).
        // Hatırlatmalar (2026-12-11): takım hatırlatmaları + listeleri aynı işlemde hedefe geçer (aynı adlı liste yeniden adlanır).
        if (reminderService != null) {
            Map<String, Object> rm = reminderService.moveTeam(from, to);
            moved.put("reminders", ((Number) rm.get("reminders")).intValue());
            moved.put("reminder_lists", ((Number) rm.get("lists")).intValue());
        }
        if (jdbc != null) {
            moved.put("pqc_watch", jdbc.update("UPDATE pqc_watch_hosts SET team_id = ? WHERE team_id = ?", to, from));
            jdbc.update("UPDATE pqc_watch_daily SET team_id = ? WHERE team_id = ?", to, from);
            // Takım panosu (P-A, 2026-12-25): hedefte yayındaki pano yoksa kaynağınki hedefe geçer; varsa HEDEFİNKİ kalır,
            // kaynağınki silinir ve team_dashboard_kept olarak sayılır (takım başına tek pano — birincil anahtar takım).
            // Sayım ile UPDATE arası yarışsız: iki takımın satırı işlemin başında kilitli (planDocumentMove) ve yayın /
            // kaldırma da önce takım satırını kilitler (TeamDashboardService.lockTeamRow) — hedefe eşzamanlı ilk yayın
            // taşıma bitene dek bekler, birincil anahtar çakışması taşımayı düşürmez (inceleme 2026-12-25).
            if (count("SELECT COUNT(*) FROM team_dashboards WHERE team_id = ?", from) > 0) {
                if (count("SELECT COUNT(*) FROM team_dashboards WHERE team_id = ?", to) > 0) {
                    jdbc.update("DELETE FROM team_dashboards WHERE team_id = ?", from);
                    moved.put("team_dashboard_kept", 1);
                } else {
                    moved.put("team_dashboard", jdbc.update("UPDATE team_dashboards SET team_id = ? WHERE team_id = ?", to, from));
                }
            }
        }
        if (pqcVendors != null) moved.put("pqc_vendor_requests", pqcVendors.moveTeam(from, to));
        if (pqcExceptions != null) {
            com.sitemonitor.service.crypto.PqcExceptionService.Moved px = pqcExceptions.moveTeam(from, to);
            moved.put("pqc_exceptions", px.moved());
            if (px.ownerCleared() > 0) moved.put("pqc_exceptions_owner_cleared", px.ownerCleared());
        }
        if (alertForwards != null) {
            com.sitemonitor.service.forward.AlertForwardService.Moved fw = alertForwards.moveTeam(from, to);
            moved.put("alert_forwards", fw.moved());
            moved.put("alert_forwards_removed", fw.removed());
            moved.put("alert_forwards_paused", fw.paused());
        }
        return moved;
    }

    /** Taşınacak takım belgeleri (kanallar sıralı, şablonlar) — denetimden geçmiş plan. */
    private record DocumentMove(List<Long> channelIds, boolean appendOrder, int nextOrder,
                                int templates, boolean dropSourceDefault) { }

    private static final int CLASH_HEAD = 5;

    /**
     * Kanal ve şablon kütüphanesi taşımasının ön denetimi. İki takımın satırı kilitlenir (kütüphane yazımlarıyla aynı
     * {@code teams FOR UPDATE} sırası, küçük kimlik önce) — eşzamanlı "yeni kanal / şablon" aynı adı ya da sınırı
     * kaçıramaz. Çakışma → {@link MoveConflictException} (409).
     */
    private DocumentMove planDocumentMove(Long from, Long to) {
        if (jdbc == null) return null;
        try {
            jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, Math.min(from, to));
            jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, Math.max(from, to));
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(TeamAdminService.class).debug("Takım satırı kilitlenemedi: {}", e.toString());
        }
        List<Map<String, Object>> src = jdbc.queryForList(
                "SELECT id, name, name_key, sort_order FROM tech_error_channels WHERE team_id = ? "
                        + "ORDER BY CASE WHEN sort_order IS NULL THEN 1 ELSE 0 END, sort_order, name, id", from);
        java.util.Set<String> targetKeys = new java.util.HashSet<>(
                jdbc.queryForList("SELECT name_key FROM tech_error_channels WHERE team_id = ?", String.class, to));
        List<String> clash = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        boolean srcUnordered = false;
        for (Map<String, Object> row : src) {
            ids.add(((Number) row.get("id")).longValue());
            if (row.get("sort_order") == null) srcUnordered = true;
            if (targetKeys.contains(String.valueOf(row.get("name_key")))) clash.add(String.valueOf(row.get("name")));
        }
        if (!clash.isEmpty()) {
            String head = head(clash);
            throw new MoveConflictException("TEAM_MOVE_CHANNEL_CLASH", com.sitemonitor.util.Msg.t(
                    "Hedef takımda aynı adlı teknik hata raporu kanalı var: " + head + ". Hiçbir şey taşınmadı; kanallardan birini yeniden adlandırıp tekrar deneyin.",
                    "The target team already has a technical error report channel with the same name: " + head + ". Nothing was moved; rename one of the channels and try again."));
        }
        int maxChannels = com.sitemonitor.service.techerror.TechErrorReportService.MAX_CHANNELS_PER_TEAM;
        if (!ids.isEmpty() && targetKeys.size() + ids.size() > maxChannels) {
            throw new MoveConflictException("TEAM_MOVE_CHANNEL_LIMIT", com.sitemonitor.util.Msg.t(
                    "Taşıma hedef takımı kanal sınırının (" + maxChannels + ") üstüne çıkarır; hiçbir şey taşınmadı. Kullanılmayan kanalları silip tekrar deneyin.",
                    "Moving would put the target team over its channel limit (" + maxChannels + "); nothing was moved. Delete unused channels and try again."));
        }
        Long targetUnordered = jdbc.queryForObject(
                "SELECT COUNT(*) FROM tech_error_channels WHERE team_id = ? AND sort_order IS NULL", Long.class, to);
        Integer targetMax = jdbc.queryForObject("SELECT MAX(sort_order) FROM tech_error_channels WHERE team_id = ?", Integer.class, to);
        boolean append = !srcUnordered && (targetUnordered == null || targetUnordered == 0);

        List<Map<String, Object>> tpl = jdbc.queryForList(
                "SELECT name, name_key, is_default FROM tech_error_team_templates WHERE team_id = ?", from);
        List<Map<String, Object>> tplTarget = jdbc.queryForList(
                "SELECT name_key, is_default FROM tech_error_team_templates WHERE team_id = ?", to);
        java.util.Set<String> tplKeys = new java.util.HashSet<>();
        boolean targetHasDefault = false;
        for (Map<String, Object> row : tplTarget) {
            tplKeys.add(String.valueOf(row.get("name_key")));
            if (Boolean.TRUE.equals(row.get("is_default"))) targetHasDefault = true;
        }
        List<String> tplClash = new ArrayList<>();
        boolean sourceHasDefault = false;
        for (Map<String, Object> row : tpl) {
            if (tplKeys.contains(String.valueOf(row.get("name_key")))) tplClash.add(String.valueOf(row.get("name")));
            if (Boolean.TRUE.equals(row.get("is_default"))) sourceHasDefault = true;
        }
        if (!tplClash.isEmpty()) {
            String head = head(tplClash);
            throw new MoveConflictException("TEAM_MOVE_TEMPLATE_CLASH", com.sitemonitor.util.Msg.t(
                    "Hedef takımın şablon kütüphanesinde aynı adlı şablon var: " + head + ". Hiçbir şey taşınmadı; şablonlardan birini yeniden adlandırıp tekrar deneyin.",
                    "The target team's template library already has a template with the same name: " + head + ". Nothing was moved; rename one of the templates and try again."));
        }
        int maxTemplates = com.sitemonitor.service.techerror.TechErrorTeamTemplateService.MAX_PER_TEAM;
        if (!tpl.isEmpty() && tplTarget.size() + tpl.size() > maxTemplates) {
            throw new MoveConflictException("TEAM_MOVE_TEMPLATE_LIMIT", com.sitemonitor.util.Msg.t(
                    "Taşıma hedef takımın şablon kütüphanesini sınırın (" + maxTemplates + ") üstüne çıkarır; hiçbir şey taşınmadı. Kullanılmayan şablonları silip tekrar deneyin.",
                    "Moving would put the target team's template library over its limit (" + maxTemplates + "); nothing was moved. Delete unused templates and try again."));
        }
        return new DocumentMove(ids, append, (targetMax == null ? 0 : targetMax) + 1, tpl.size(),
                sourceHasDefault && targetHasDefault);
    }

    /** Planı uygular: kanallar (+ rapor / görsel / geçmiş / şablon sürümü satırlarındaki takım kopyası) ve şablonlar. */
    private void applyDocumentMove(DocumentMove docs, Long from, Long to, Map<String, Integer> moved) {
        if (docs == null || jdbc == null) return;
        // KİLİT SIRASI (son inceleme 2026-10-22, CLAUDE.md "LOCK ORDER"): önce taşınan RAPOR satırları kimlik sırasıyla, sonra
        // KANAL satırları kimlik sırasıyla — kanal silme (raporlar → kanal) ve kanal sırası (kanallar kimlik sırasıyla) ile
        // aynı yön. Eskiden kanallar önce güncelleniyordu: kanal silme raporları tutup kanalı beklerken burada kanal tutulup
        // raporlar bekleniyordu (PostgreSQL 40P01 → 503 LOCK_CONFLICT).
        jdbc.queryForList("SELECT id FROM tech_error_reports WHERE team_id = ? ORDER BY id FOR UPDATE", Long.class, from);
        jdbc.queryForList("SELECT id FROM tech_error_channels WHERE team_id = ? ORDER BY id FOR UPDATE", Long.class, from);
        int order = docs.nextOrder();
        for (Long id : docs.channelIds()) {
            jdbc.update("UPDATE tech_error_channels SET team_id = ?, sort_order = ? WHERE id = ? AND team_id = ?",
                    to, docs.appendOrder() ? Integer.valueOf(order++) : null, id, from);
        }
        moved.put("te_channels", docs.channelIds().size());
        int reports = jdbc.update("UPDATE tech_error_reports SET team_id = ? WHERE team_id = ?", to, from);
        jdbc.update("UPDATE tech_error_report_images SET team_id = ? WHERE team_id = ?", to, from);
        jdbc.update("UPDATE tech_error_report_events SET team_id = ? WHERE team_id = ?", to, from);
        jdbc.update("UPDATE tech_error_template_versions SET team_id = ? WHERE team_id = ?", to, from);
        moved.put("te_reports", reports);
        // Hedefte zaten varsayılan şablon varsa taşınan varsayılan düşer — takım başına en çok bir varsayılan (uq_tett_one_default).
        if (docs.dropSourceDefault()) {
            jdbc.update("UPDATE tech_error_team_templates SET is_default = FALSE, version = version + 1 "
                    + "WHERE team_id = ? AND is_default = TRUE", from);
        }
        jdbc.update("UPDATE tech_error_team_templates SET team_id = ?, version = version + 1 WHERE team_id = ?", to, from);
        moved.put("te_templates", docs.templates());
    }

    /**
     * Veritabanı sorgu izlemesi taşımasının ön denetimi (2026-10-31): hedef takımda aynı adlı izleme (ad alarm anahtarıdır),
     * bağlantı ya da şablon varsa, ya da şablon kitaplığı sınırı aşılırsa 409 — hiçbir şey taşınmaz (işlem geri alınır).
     * İzleme adı inceleme 2026-10-31'den (K1) beri TÜM takımlarda tekil: taşıma adı değiştirmediği için yeni çift üretemez; bu
     * denetim yalnız kural öncesinden kalan çift adlarda (PostgreSQL'de {@code ux_dbqm_name_lower} kurulamamışken) taşımayı keser.
     */
    private void planDbQueryMove(Long from, Long to) {
        if (dbQueryRepo != null) {
            java.util.Set<String> target = new java.util.HashSet<>();
            for (var m : dbQueryRepo.findByTeamId(to)) if (m.getName() != null) target.add(m.getName().toLowerCase(java.util.Locale.ROOT));
            List<String> clash = new ArrayList<>();
            for (var m : dbQueryRepo.findByTeamId(from))
                if (m.getName() != null && target.contains(m.getName().toLowerCase(java.util.Locale.ROOT))) clash.add(m.getName());
            if (!clash.isEmpty()) {
                String head = head(clash);
                throw new MoveConflictException("TEAM_MOVE_DBQUERY_NAME_CLASH", com.sitemonitor.util.Msg.t(
                        "Hedef takımda aynı adlı veritabanı sorgu izlemesi var (ad alarm anahtarıdır): " + head + ". Hiçbir şey taşınmadı; izlemelerden birini yeniden adlandırıp tekrar deneyin.",
                        "The target team already has a database query monitor with the same name (the name is the alarm key): " + head + ". Nothing was moved; rename one of the monitors and try again."));
            }
        }
        if (dbConnectionRepo != null) {
            java.util.Set<String> target = new java.util.HashSet<>();
            for (var p : dbConnectionRepo.findByTeamIdOrderByNameAsc(to)) target.add(p.getName().toLowerCase(java.util.Locale.ROOT));
            List<String> clash = new ArrayList<>();
            for (var p : dbConnectionRepo.findByTeamIdOrderByNameAsc(from))
                if (target.contains(p.getName().toLowerCase(java.util.Locale.ROOT))) clash.add(p.getName());
            if (!clash.isEmpty()) {
                String head = head(clash);
                throw new MoveConflictException("TEAM_MOVE_DBQ_CONNECTION_CLASH", com.sitemonitor.util.Msg.t(
                        "Hedef takımda aynı adlı veritabanı bağlantısı var: " + head + ". Hiçbir şey taşınmadı; bağlantılardan birini yeniden adlandırıp tekrar deneyin.",
                        "The target team already has a database connection with the same name: " + head + ". Nothing was moved; rename one of the connections and try again."));
            }
        }
        if (dbQueryTemplateRepo != null) {
            List<com.sitemonitor.model.DbQueryTemplate> src = dbQueryTemplateRepo.findByTeamIdOrderByNameAsc(from);
            List<com.sitemonitor.model.DbQueryTemplate> dst = dbQueryTemplateRepo.findByTeamIdOrderByNameAsc(to);
            java.util.Set<String> target = new java.util.HashSet<>();
            for (var t : dst) target.add(t.getName().toLowerCase(java.util.Locale.ROOT));
            List<String> clash = new ArrayList<>();
            for (var t : src) if (target.contains(t.getName().toLowerCase(java.util.Locale.ROOT))) clash.add(t.getName());
            if (!clash.isEmpty()) {
                String head = head(clash);
                throw new MoveConflictException("TEAM_MOVE_DBQ_TEMPLATE_CLASH", com.sitemonitor.util.Msg.t(
                        "Hedef takımda aynı adlı sorgu şablonu var: " + head + ". Hiçbir şey taşınmadı; şablonlardan birini yeniden adlandırıp tekrar deneyin.",
                        "The target team already has a query template with the same name: " + head + ". Nothing was moved; rename one of the templates and try again."));
            }
            int max = com.sitemonitor.service.dbquery.DbQueryTemplateService.MAX_PER_TEAM;
            if (!src.isEmpty() && dst.size() + src.size() > max) {
                throw new MoveConflictException("TEAM_MOVE_DBQ_TEMPLATE_LIMIT", com.sitemonitor.util.Msg.t(
                        "Taşıma hedef takımın sorgu şablonu sınırını (" + max + ") aşar; hiçbir şey taşınmadı. Kullanılmayan şablonları silip tekrar deneyin.",
                        "Moving would put the target team over its query template limit (" + max + "); nothing was moved. Delete unused templates and try again."));
            }
        }
    }

    /**
     * Alarm iletimi taşımasının ön denetimi (2026-11-06, hata avı H2#4): taşınacak iletimler (hedefe gidenler ve hedefte aynısı
     * olanlar düşülerek) hedefin kendi iletimleriyle birlikte takım başına sınırı ({@link
     * com.sitemonitor.service.forward.AlertForwardService#MAX_PER_TEAM}) aşarsa 409 {@code TEAM_MOVE_FORWARD_LIMIT} — hiçbir şey
     * taşınmaz (kanal / şablon sınırıyla aynı desen). Eskiden taşıma sınırın üstüne çıkarıyor, hedef takım bir sonraki "yeni
     * iletim"de neden reddedildiğini anlayamıyordu. Taşınacak iletim yoksa denetim yok.
     */
    private void planForwardMove(Long from, Long to) {
        if (alertForwards == null) return;
        int max = com.sitemonitor.service.forward.AlertForwardService.MAX_PER_TEAM;
        int after = alertForwards.countAfterMove(from, to);
        if (after > max) {
            throw new MoveConflictException("TEAM_MOVE_FORWARD_LIMIT", com.sitemonitor.util.Msg.t(
                    "Taşıma hedef takımı alarm iletimi sınırının (" + max + ") üstüne çıkarır (taşıma sonrası " + after
                            + "); hiçbir şey taşınmadı. Kullanılmayan iletimleri kaldırıp tekrar deneyin.",
                    "Moving would put the target team over its alarm forwarding limit (" + max + "; " + after
                            + " after the move); nothing was moved. Remove forwards you no longer need and try again."));
        }
    }

    /**
     * Kuantum tedarikçi izleme listesi taşımasının ön denetimi (2026-12-11, paket B inceleme): hedefte aynı ana bilgisayar +
     * port varsa ({@code uq_pqcwh_team_host}) ya da taşıma hedefi takım başına sınırın
     * ({@link com.sitemonitor.service.crypto.PqcWatchService#MAX_PER_TEAM}) üstüne çıkarırsa 409 — hiçbir şey taşınmaz.
     * Taşınacak satır yoksa denetim yok. Takım satırları {@code planDocumentMove} tarafından zaten kilitlidir.
     */
    private void planPqcWatchMove(Long from, Long to) {
        if (jdbc == null) return;
        long src = count("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = ?", from);
        if (src == 0) return;
        List<String> clash = jdbc.queryForList("SELECT a.host || ':' || a.port FROM pqc_watch_hosts a "
                + "JOIN pqc_watch_hosts b ON b.team_id = ? AND b.host = a.host AND b.port = a.port "
                + "WHERE a.team_id = ? ORDER BY a.host, a.port", String.class, to, from);
        if (!clash.isEmpty()) {
            String head = head(clash);
            throw new MoveConflictException("TEAM_MOVE_PQC_WATCH_CLASH", com.sitemonitor.util.Msg.t(
                    "Hedef takımın tedarikçi izleme listesinde aynı ana bilgisayar var: " + head + ". Hiçbir şey taşınmadı; listelerden birinden kaldırıp tekrar deneyin.",
                    "The target team's supplier watch list already has the same host: " + head + ". Nothing was moved; remove it from one of the lists and try again."));
        }
        int max = com.sitemonitor.service.crypto.PqcWatchService.MAX_PER_TEAM;
        long after = src + count("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = ?", to);
        if (after > max) {
            throw new MoveConflictException("TEAM_MOVE_PQC_WATCH_LIMIT", com.sitemonitor.util.Msg.t(
                    "Taşıma hedef takımın tedarikçi izleme listesi sınırını (" + max + ") aşar (taşıma sonrası " + after
                            + "); hiçbir şey taşınmadı. Gereksiz ana bilgisayarları listeden kaldırıp tekrar deneyin.",
                    "Moving would put the target team over its supplier watch list limit (" + max + "; " + after
                            + " after the move); nothing was moved. Remove hosts you no longer need and try again."));
        }
    }

    private static String head(List<String> names) {
        return String.join(", ", names.subList(0, Math.min(CLASH_HEAD, names.size()))) + (names.size() > CLASH_HEAD ? " …" : "");
    }

    private static <M extends MonitorSchedule> int moveMonitors(JpaRepository<M, Long> repo, Long from, Long to, BiConsumer<M, Long> set) {
        int n = 0;
        for (M m : repo.findAll()) {
            if (Objects.equals(m.getTeamId(), from)) { set.accept(m, to); repo.save(m); n++; }
        }
        return n;
    }
}
