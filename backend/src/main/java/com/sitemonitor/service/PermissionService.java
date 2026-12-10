package com.sitemonitor.service;

import com.sitemonitor.model.PermissionGrant;
import com.sitemonitor.repository.PermissionGrantRepository;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Yetki kontrolü için tek nokta. DB'den okunan grants'i memory cache'te tutar.
 * Permission değişikliğinde {@link #rebuildCache()} çağrılmalı.
 *
 * Fail-closed: cache'te kayıp bir grant varsa default false döner.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PermissionService {

    private final PermissionGrantRepository repo;

    /** role → resource_key → action → allowed */
    private volatile Map<String, Map<String, Map<String, Boolean>>> cache = Map.of();

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    @PostConstruct
    void load() {
        rebuildCache();
    }

    private Map<String, Map<String, Map<String, Boolean>>> buildCache() {
        Map<String, Map<String, Map<String, Boolean>>> next = new HashMap<>();
        for (PermissionGrant g : repo.findAll()) {
            next.computeIfAbsent(g.getRole(), r -> new HashMap<>())
                .computeIfAbsent(g.getResourceKey(), rk -> new HashMap<>())
                .put(g.getAction(), Boolean.TRUE.equals(g.getAllowed()));
        }
        return next;
    }

    public synchronized void rebuildCache() {
        this.cache = buildCache();
        log.info("Permission cache rebuilt: {} roles", cache.size());
    }

    /** Çok-pod tutarlılığı: başka bir instance grant değiştirdiyse yetki matrisini DB'den tazele.
     *  Aynı pod değişikliğinde no-op (rebuildCache zaten güncelledi). */
    @Scheduled(fixedDelayString = "${site.monitor.settings.refresh-ms:10000}", initialDelayString = "15000")
    synchronized void refreshFromDb() {
        try {
            Map<String, Map<String, Map<String, Boolean>>> next = buildCache();
            if (!next.equals(cache)) {
                this.cache = next;
                log.info("Permission cache refreshed from DB (updated by another instance): {} roles", next.size());
            }
        } catch (Exception e) {
            log.debug("Permission refresh skipped: {}", e.getMessage());
        }
    }

    public boolean allows(String role, String resourceKey, String action) {
        if (role == null) return false;
        Map<String, Map<String, Boolean>> roleMap = cache.get(role);
        if (roleMap == null) return false;
        Map<String, Boolean> resMap = roleMap.get(resourceKey);
        if (resMap == null) return false;
        return Boolean.TRUE.equals(resMap.get(action));
    }

    public boolean allows(HttpSession session, String resourceKey, String action) {
        if (session == null) return false;
        if (allows((String) session.getAttribute("systemRole"), resourceKey, action)) return true;
        // İç sistem yolu (İ2 §7 otomatik devam): yalnız sınırlı izinler, matristen bağımsız; kullanıcı isteği bu türü kuramaz.
        if (session instanceof com.sitemonitor.service.noise.SystemHttpSession sys && sys.grants(resourceKey, action)) return true;
        return nocOperatorGrant(session, resourceKey, action);
    }

    /**
     * 7/24 izleme ekibi takımı üyeliğinden gelen dinamik izin (2026-10-04): oturum operatörse
     * {@link PermissionCatalog#NOC_OPERATOR_GRANTS} rol satırına EK olarak açılır. Yalnız okuma izinleri + arama kaydı.
     */
    public static boolean nocOperatorGrant(HttpSession session, String resourceKey, String action) {
        return com.sitemonitor.controller.SessionScope.isNocOperator(session)
                && PermissionCatalog.NOC_OPERATOR_GRANTS.contains(resourceKey + ":" + action);
    }

    /** Yetki kapısı: rolün bu (resource, action) iznine sahip olmaması 403 (SecurityException) üretir.
     *  Takım-scope kontrolleri AYRI yapılır; bu yalnız "rol bu işlemi yapabilir mi" sorusudur.
     *  7/24 operatörünün dinamik okuma izinleri ({@link #nocOperatorGrant}) burada da geçerlidir. */
    public void require(HttpSession session, String resourceKey, String action) {
        if (!allows(session, resourceKey, action)) {
            throw new SecurityException("Bu işlem için yetkiniz yok: " + resourceKey + "/" + action);
        }
    }

    /** Oturum bazlı snapshot — rol satırı + (7/24 operatöründe) dinamik izinler. {@code /api/me/permissions} kullanır. */
    public Map<String, Map<String, Boolean>> snapshotForSession(HttpSession session) {
        String role = session == null ? null : (String) session.getAttribute("systemRole");
        Map<String, Map<String, Boolean>> snap = snapshotForRole(role);
        if (com.sitemonitor.controller.SessionScope.isNocOperator(session)) {
            for (String grant : PermissionCatalog.NOC_OPERATOR_GRANTS) {
                int i = grant.indexOf(':');
                snap.computeIfAbsent(grant.substring(0, i), k -> new LinkedHashMap<>()).put(grant.substring(i + 1), Boolean.TRUE);
            }
        }
        return snap;
    }

    public void require(String role, String resourceKey, String action) {
        if (!allows(role, resourceKey, action)) {
            throw new SecurityException("Bu işlem için yetkiniz yok: " + resourceKey + "/" + action);
        }
    }

    /** Role bazlı snapshot — frontend için ön-derlenmiş map. */
    public Map<String, Map<String, Boolean>> snapshotForRole(String role) {
        Map<String, Map<String, Boolean>> src = cache.getOrDefault(role, Map.of());
        Map<String, Map<String, Boolean>> copy = new LinkedHashMap<>();
        src.forEach((k, v) -> copy.put(k, new LinkedHashMap<>(v)));
        return copy;
    }

    /**
     * Bootstrap: ilk başlangıçta tablo boşsa default seed'i uygula.
     * Idempotent — sonradan DB'de değişiklik olursa yeniden seed olmaz.
     */
    @Transactional
    public void seedDefaultsIfEmpty() {
        if (repo.count() > 0) return;
        seedDefaults();
        log.info("Permission table seeded with defaults.");
    }

    /** "Reset to defaults" endpoint'i tarafından çağrılır. */
    @Transactional
    public void seedDefaults() {
        repo.deleteAll();
        // 2026-10-09: silmeler INSERT'lerden ÖNCE veritabanına yazılsın. deleteAll() yalnız kaldırmayı kuyruğa alır; IDENTITY
        // kimlikli save() ise INSERT'i ANINDA atar → eski (role, resource_key, action) satırı hâlâ duruyorken
        // uk_perm_role_resource_action ihlali ("Varsayılana dön" her seferinde 409 veriyordu).
        repo.flush();
        String now = ISO.format(Instant.now());
        for (String role : new String[] {"ADMIN", "TEAM_ADMIN", "USER", "AUDIT"}) {
            Map<String, Map<String, Boolean>> defaults = PermissionCatalog.defaultsFor(role);
            defaults.forEach((resourceKey, actions) -> actions.forEach((action, allowed) -> {
                PermissionGrant g = new PermissionGrant();
                g.setRole(role);
                g.setResourceKey(resourceKey);
                g.setAction(action);
                g.setAllowed(allowed);
                g.setUpdatedAt(now);
                g.setUpdatedBy("system");
                repo.save(g);
            }));
        }
        rebuildCache();
    }

    /**
     * Katalogda yeni eklenen (role, resourceKey, action) default'larını DB'ye EKLER —
     * mevcut satırlara DOKUNMAZ (admin özelleştirmeleri korunur). Dolu tablolarda
     * {@link #seedDefaultsIfEmpty()} çalışmadığından yeni modüller (örn. weekly_reports,
     * diagnostics) için gereklidir. Idempotent: eksik yoksa hiçbir şey yapmaz.
     */
    @Transactional
    public void seedMissingDefaults() {
        String now = ISO.format(Instant.now());
        int added = 0;
        for (String role : new String[] {"ADMIN", "TEAM_ADMIN", "USER", "AUDIT"}) {
            Map<String, Map<String, Boolean>> defaults = PermissionCatalog.defaultsFor(role);
            for (Map.Entry<String, Map<String, Boolean>> res : defaults.entrySet()) {
                for (Map.Entry<String, Boolean> act : res.getValue().entrySet()) {
                    if (repo.findByRoleAndResourceKeyAndAction(role, res.getKey(), act.getKey()).isEmpty()) {
                        PermissionGrant g = new PermissionGrant();
                        g.setRole(role);
                        g.setResourceKey(res.getKey());
                        g.setAction(act.getKey());
                        g.setAllowed(act.getValue());
                        g.setUpdatedAt(now);
                        g.setUpdatedBy("system");
                        repo.save(g);
                        added++;
                    }
                }
            }
        }
        if (added > 0) {
            log.info("Permission backfill: {} eksik default grant eklendi (yeni modüller).", added);
            rebuildCache();
        }
    }

    /**
     * Politika yükseltmesi: katalog varsayılanı SONRADAN açılan bir yetkiyi, mevcut kurulumlarda da
     * açar. {@link #seedMissingDefaults()} yetmez — o yalnız EKSİK satırı ekler, var olan
     * {@code allowed=false} satırını çevirmez; dolayısıyla katalog değişikliği yalnız SIFIRDAN
     * kurulumları etkilerdi.
     *
     * <p><b>Yalnız insan eli değmemiş satırlar çevrilir</b> ({@code updated_by = 'system'}).
     * Bunun üç sonucu var ve üçü de bilinçli:
     * <ul>
     *   <li>Bir yönetici bu yetkiyi BİLİNÇLİ kapattıysa ({@code updated_by} = kullanıcı adı)
     *       satıra DOKUNULMAZ — kararı ezilmez.</li>
     *   <li>Doğal olarak idempotenttir: değer zaten true ise yazma yapılmaz.</li>
     *   <li>Kendini sınırlar: yükseltmeden sonra yönetici kapatırsa {@code updated_by} artık
     *       o yönetici olur ve bir daha ASLA geri açılmaz. Aksi halde her açılışta yöneticiyle
     *       kavga eden bir migration olurdu.</li>
     * </ul>
     */
    @Transactional
    public void applyPolicyUpgrades() {
        int flipped = 0;
        for (PolicyUpgrade up : POLICY_UPGRADES) {
            for (String action : up.actions()) {
                var existing = repo.findByRoleAndResourceKeyAndAction(up.role(), up.resourceKey(), action);
                if (existing.isEmpty()) continue;                       // seedMissingDefaults ekler
                PermissionGrant g = existing.get();
                if (Boolean.TRUE.equals(g.getAllowed())) continue;      // zaten açık
                if (!"system".equals(g.getUpdatedBy())) continue;       // İNSAN kararı — dokunma
                g.setAllowed(true);
                g.setUpdatedAt(ISO.format(Instant.now()));
                repo.save(g);
                flipped++;
                log.warn("Yetki politikası yükseltmesi: {} → {}/{} AÇILDI ({})",
                        up.role(), up.resourceKey(), action, up.reason());
            }
        }
        if (flipped > 0) rebuildCache();
    }

    private record PolicyUpgrade(String role, String resourceKey, List<String> actions, String reason) {}

    /**
     * Uygulanacak politika yükseltmeleri. Buraya satır EKLEMEK geri alınamaz bir güvenlik kararıdır:
     * yalnız varsayılanı gerçekten gevşettiğimizde ve gerekçesi yazılıyken eklenir.
     */
    private static final List<PolicyUpgrade> POLICY_UPGRADES = List.of(
            new PolicyUpgrade("USER", "monitoring.scripted", List.of("edit", "execute"),
                    "USER kendi takımının sentetik monitörünü yazamıyordu (2026-08-24); "
                  + "takım izolasyonu canOperateTeam ile ayrıca korunuyor, silme TEAM_ADMIN'de kalıyor"),
            new PolicyUpgrade("TEAM_ADMIN", "diagnostics.run", List.of("execute"),
                    "Takım yöneticisi kendi takımının izlediği alan adları için tanılama koşturabilmeli (2026-09-11); "
                  + "uç requireAdminOrMonitoredDomain ile takım kapsamına bağlı"),
            new PolicyUpgrade("USER", "diagnostics.run", List.of("execute"),
                    "USER kendi takımının izlediği alan adları için tanılama koşturabilmeli (2026-09-11); "
                  + "uç takım kapsamını doğrular, proxy-ca-chain admin'de kalır"),
            new PolicyUpgrade("USER", "inventory.crud", List.of("edit"),
                    "\"Domain Ekle\" her kullanıcı seviyesinde (2026-09-18); uç üyelik doğrular (requireInventoryWriter), "
                  + "düzenleme/silme/aktarma yönetici kapılarında kalır"),
            new PolicyUpgrade("USER", "release_history.read", List.of("view"),
                    "Sistem Sağlığı'ndaki her bölüm her kademeye açık (2026-09-19): Sürüm & Dağıtım okunur, "
                  + "yazma release_history.edit'te kalır"),
            new PolicyUpgrade("TEAM_ADMIN", "release_history.read", List.of("view"),
                    "Sistem Sağlığı'ndaki her bölüm her kademeye açık (2026-09-19): Sürüm & Dağıtım okunur, "
                  + "yazma release_history.edit'te kalır"),
            // v20.87.0 bu satırı AUDIT için allowed=false (updated_by='system') tohumladı; katalog varsayılanı artık true
            // (PermissionCatalog.AUDIT_WRITE_GRANTS). Yönetici satırı elle değiştirdiyse (açıp kapattıysa bile) dokunulmaz.
            new PolicyUpgrade("AUDIT", "noc_calls.write", List.of("edit"),
                    "7/24 izleme ekibi üyeleri AUDIT rolünde ve arama kaydı girebilmeli (2026-09-28); onay/çözüm "
                  + "alerts.actions'ta kalır (AUDIT'te kapalı), NocCallLogService.canWrite kapsamlı müdürü yine dışlar")
    );

    /** Update single grant. ADMIN row'ları her zaman true; bypass yok. */
    @Transactional
    public PermissionGrant upsertGrant(String role, String resourceKey, String action, boolean allowed, String updatedBy) {
        if ("ADMIN".equals(role) && !allowed) {
            throw new SecurityException("ADMIN permissions cannot be revoked");
        }
        PermissionGrant g = repo.findByRoleAndResourceKeyAndAction(role, resourceKey, action)
                                .orElseGet(PermissionGrant::new);
        g.setRole(role);
        g.setResourceKey(resourceKey);
        g.setAction(action);
        g.setAllowed(allowed);
        g.setUpdatedAt(ISO.format(Instant.now()));
        g.setUpdatedBy(updatedBy);
        PermissionGrant saved = repo.save(g);
        rebuildCache();
        return saved;
    }

    public Optional<PermissionGrant> find(String role, String resourceKey, String action) {
        return repo.findByRoleAndResourceKeyAndAction(role, resourceKey, action);
    }
}
