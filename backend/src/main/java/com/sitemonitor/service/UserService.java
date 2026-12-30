package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.EscalationContact;
import com.sitemonitor.model.LdapFieldLocks;
import com.sitemonitor.model.PasswordHistory;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.EscalationContactRepository;
import com.sitemonitor.repository.PasswordHistoryRepository;
import com.sitemonitor.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private final AppUserRepository userRepo;
    private final TeamRepository teamRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final EscalationContactRepository contactRepo;
    private final PasswordHistoryRepository passwordHistoryRepo;

    /** Admin "Sonlandır" sonrası activeSessionId'ye yazılan sentinel öneki — gerçek oturum ID'sine
     *  asla eşleşmez; AppUserRepository.findAllWithActiveSession bunu hariç tutar. */
    public static final String SESSION_TERMINATED_PREFIX = "TERMINATED:";

    private static final BCryptPasswordEncoder PASSWORD_ENCODER = new BCryptPasswordEncoder();
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Lockout durations (seconds) per offense level — injected from config. */
    @Value("${site.monitor.lockout.durations-seconds:30,120,600,1800}")
    private List<Long> lockoutDurationsSecs;

    /** Fresh failures required to trigger each lockout level — injected from config. */
    @Value("${site.monitor.lockout.failures-needed:5,3,2,1}")
    private List<Integer> lockoutFailuresNeeded;

    /**
     * Alt sınır. Gerçek değer {@code application.properties}'ten gelir; buradaki 6 yalnız
     * özellik dosyası hiç yüklenmediğinde (birim testi, gömülü bağlam) geçerli olan yedektir.
     * İkisi AYNI olmalı — ayrışırsa aynı kural iki farklı ortamda iki farklı şey söyler;
     * {@code PasswordPolicyDefaultTest} bunu pinliyor.
     */
    @Value("${site.monitor.password.min-length:6}")
    private int passwordMinLength;

    @Value("${site.monitor.password.max-length:64}")
    private int passwordMaxLength;

    @Value("${site.monitor.password.history-count:5}")
    private int passwordHistoryCount;

    /** "Aktif oturum" tazelik penceresi (sn): son ping bu süre içindeyse oturum canlı sayılır.
     *  Frontend ping aralığı ~15 sn; arka-plan sekmesi kısıtlamasına (≈1/dk) tolerans için 120 sn. */
    @Value("${site.monitor.session.active-window-seconds:120}")
    private long activeWindowSeconds;

    /** Supersede kontrolü her /api isteğinde koşar (AuthInterceptor) — istek başına DB SELECT'i
     *  bu kadar kısa TTL'le debounce edilir (F2, CPU denetimi). Tek pod'da force-login/kick anında
     *  evict edildiğinden gecikme yalnız TTL kadardır. */
    @Value("${site.monitor.session.supersede-cache-ms:5000}")
    private long supersedeCacheMs;

    /**
     * Pasif hesap kapısı (2026-10-02, kullanıcı kararı: "pasif kullanıcı hiçbir şekilde giriş yapamamalı / işlem
     * yapamamalı"). {@code AuthInterceptor} her /api isteğinde hesabın pasif olup olmadığını sorar — supersede kontrolüyle
     * AYNI desen: tek-kolon projeksiyon ({@code findActiveFlagByUsername}) + kısa TTL'li bellek önbelleği. Pasifleştirmenin
     * yapıldığı pod'da önbellek ANINDA boşaltılır; diğer pod'lar en geç bu süre sonra görür (doğruluk kaynağı DB).
     */
    @Value("${site.monitor.session.inactive-cache-ms:5000}")
    private long inactiveCacheMs;

    /** Ping başına lastSeenAt UPDATE'i debounce penceresi (F3). 60+15 sn < 120 sn tazelik penceresi →
     *  login-onayı/aktif sayım etkilenmez. */
    @Value("${site.monitor.session.touch-debounce-ms:60000}")
    private long touchDebounceMs;

    /**
     * Giriş damgası "kaydırma" (shift) korumasının penceresi (sn).
     *
     * <p>Oturum düştükten sonra tarayıcı remember-me çereziyle AYNI ANDA birkaç istek gönderir ve
     * her biri sessiz yeniden kimlikleme tetikleyebilir. Kaydırma her seferinde çalışsaydı
     * {@code prevLoginAt} "birkaç saniye önce"ye düşerdi — yani kullanıcıya gösterilecek "önceki
     * girişiniz" değeri sessizce yok olurdu. Bu pencere içinde ikinci bir başarılı giriş kaydı
     * yalnız oturum alanlarını tazeler, kaydırmayı ATLAR.
     */
    @Value("${site.monitor.login.stamp-dedupe-seconds:30}")
    private long stampDedupeSeconds;

    /**
     * Üyelik kaynak izi (2026-09-26) — elle değişen üyelik {@code MANUAL} olarak işaretlenir ki LDAP
     * budaması ona dokunmasın ve yönetici "bu kişi bu takıma neden üye?" sorusunu ekrandan cevaplayabilsin.
     * Alan enjeksiyonu + null-güvenli: yapıcıyla kurulan birim testleri (iz tutmadan) aynen çalışır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TeamMembershipSourceService teamSources;

    /** Test kancası (yapıcıyla kurulan servislerde iz yazarını bağlamak için). */
    void setTeamSources(TeamMembershipSourceService teamSources) {
        this.teamSources = teamSources;
    }

    /**
     * Alarm iletimi (2026-11-05): takım silinince sahibi / alıcısı olduğu iletimler, kullanıcı silinince seçilen üye listeleri
     * AYNI işlemde temizlenir. Alan enjeksiyonu + null-güvenli: yapıcıyla kurulan birim testleri aynen çalışır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.forward.AlertForwardService alertForwards;

    void setAlertForwards(com.sitemonitor.service.forward.AlertForwardService s) {
        this.alertForwards = s;
    }

    /**
     * Kuantum tedarikçi izleme listesi (2026-12-11, paket B inceleme): takım silinince listesi ve günlük kayıtları AYNI işlemde
     * silinir (yetim saklama kuralı yalnız yedek). Alan enjeksiyonu + null-güvenli.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.sitemonitor.service.crypto.PqcWatchService pqcWatch;

    void setPqcWatch(com.sitemonitor.service.crypto.PqcWatchService s) {
        this.pqcWatch = s;
    }

    /** Kuantum tedarikçi takibi (2026-12-12, paket G2): takım silinince talepler AYNI işlemde silinir (kayıt başka takıma geçtiyse korunur). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.sitemonitor.service.crypto.PqcVendorService pqcVendors;

    void setPqcVendors(com.sitemonitor.service.crypto.PqcVendorService s) {
        this.pqcVendors = s;
    }

    /** Kuantum risk istisnaları (2026-12-24, paket K-D): takım silinince AYNI işlemde silinir (kayıt başka takıma geçtiyse korunur). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.sitemonitor.service.crypto.PqcExceptionService pqcExceptions;

    void setPqcExceptions(com.sitemonitor.service.crypto.PqcExceptionService s) {
        this.pqcExceptions = s;
    }

    /**
     * Nöbet rutinleri (2026-11-26): kullanıcı silinince devralma satırları silinir (ad anlık görüntüleri kalır). Silme bu
     * işlem ONAYLANDIKTAN sonra kendi işleminde koşar — hatası kullanıcı silmesini geri aldırmaz. Alan enjeksiyonu +
     * null-güvenli: yapıcıyla kurulan birim testleri aynen çalışır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.oncallroutine.OnCallRoutineService onCallRoutines;

    void setOnCallRoutines(com.sitemonitor.service.oncallroutine.OnCallRoutineService s) {
        this.onCallRoutines = s;
    }

    /** Hatırlatmalar (2026-12-11): kişisel hatırlatmalar silinir, sorumluluklar boşalır — silme onaylandıktan sonra. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.reminder.ReminderService reminderService;

    void setReminderService(com.sitemonitor.service.reminder.ReminderService s) {
        this.reminderService = s;
    }

    /**
     * Pasifleştirme anında kullanıcının TÜM hatırlanan girişleri silinir (2026-10-02, kullanıcı kararı). Alan enjeksiyonu
     * + isteğe bağlı: yapıcıyla kurulan birim testleri aynen çalışır (yokken yalnız bu silme atlanır — interceptor pasif
     * hesabın çerezini zaten reddeder).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RememberMeService rememberMeService;

    /** Bildirim süzgecinin pasif kullanıcı önbelleği — aktiflik değişince bu pod'da hemen tazelensin (isteğe bağlı). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private InactiveRecipientGuard inactiveRecipientGuard;

    /**
     * Pod'lar arası boşaltma (2026-10-22, çok pod R2a): pasif / silinmiş hesap kapısı ve süpersede önbelleği bir hesapta
     * değişince öteki pod'lar kendi belleklerini ~2 sn içinde düşürür (eskiden ≤ 5 sn TTL). Yoksa (birim testi) yalnız bu pod.
     */
    private volatile com.sitemonitor.service.cache.CacheBus cacheBus;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCacheBus(com.sitemonitor.service.cache.CacheBus bus) {
        this.cacheBus = bus;
        if (bus != null) {
            bus.register(com.sitemonitor.service.cache.CacheBusNames.USER_GATE, () -> {
                gateGeneration.incrementAndGet();
                inactiveCache.clear();
                activeSessionCache.clear();
            });
        }
    }

    /**
     * Kullanıcı kapısı önbelleklerinin kuşağı (son inceleme 2026-10-23, C-3): her boşaltma (yerel ya da öteki pod'dan) artırır;
     * DB okumasından ÖNCE alınan kuşak değiştiyse okunan değer önbelleğe YAZILMAZ — boşaltmayla yarışan bir okuma eski pasiflik
     * bayrağını / eski sid'i 5 sn geri getiremez (pasif kapısı + zorla oturum kapatma bir güvenlik kapısıdır).
     */
    private final java.util.concurrent.atomic.AtomicLong gateGeneration = new java.util.concurrent.atomic.AtomicLong();

    /** Bu pod'da kapı önbelleğinden bir kullanıcıyı düşürür: hemen, kuşak artar, açık işlem varsa COMMIT sonrası bir kez daha. */
    private void evictGateEntry(String key, boolean inactiveToo) {
        Runnable evict = () -> {
            gateGeneration.incrementAndGet();
            if (inactiveToo) inactiveCache.remove(key);
            activeSessionCache.remove(key);
        };
        evict.run();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            evict.run();
                        }
                    });
        }
    }

    /** Öteki pod'lara "kullanıcı kapısı değişti" — commit sonrası yayınlanır ({@code CacheBus.bump}), asla fırlatmaz. */
    private void publishUserGate() {
        com.sitemonitor.service.cache.CacheBus b = cacheBus;
        if (b != null) b.bump(com.sitemonitor.service.cache.CacheBusNames.USER_GATE);
    }

    /** Test kancası. */
    void setRememberMeService(RememberMeService rememberMeService) {
        this.rememberMeService = rememberMeService;
    }

    /** Test kancası. */
    void setInactiveRecipientGuard(InactiveRecipientGuard guard) {
        this.inactiveRecipientGuard = guard;
    }

    private record ActiveSidEntry(String sid, long atMs) {}
    private record InactiveEntry(boolean inactive, boolean gone, long atMs) {}
    /** username (normalize) → pasif mi — {@link #isAccountInactive} önbelleği (sert üst sınır SESSION_MAP_MAX). */
    private final java.util.concurrent.ConcurrentHashMap<String, InactiveEntry> inactiveCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int SESSION_MAP_MAX = 10_000;   // sert üst sınır (CaAutoPinService cap deseni)
    private final java.util.concurrent.ConcurrentHashMap<String, ActiveSidEntry> activeSessionCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastTouchAtMs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * İlerleyici kilidin saati — yalnız kilit hesabı (kilit anı / bitişi / kalan süre) bunu okur. Varsayılan sistem UTC
     * saati; kilit eşdeğerlik testi (mevcut hesap ↔ bilinmeyen ad) ortak sahte saat verir.
     */
    private java.time.Clock lockoutClock = java.time.Clock.systemUTC();

    /**
     * İlerleyici kilidin merdiveni (2026-10-09) — bilinmeyen kullanıcı adının kilidi ({@code UnknownUserLockoutService})
     * AYNI yapılandırmayı buradan alır; kademe / süre / gereken hata hesabı tek yerde ({@link com.sitemonitor.service.lockout.LockoutLadder}).
     */
    public com.sitemonitor.service.lockout.LockoutLadder lockoutLadder() {
        return new com.sitemonitor.service.lockout.LockoutLadder(lockoutDurationsSecs, lockoutFailuresNeeded);
    }

    /** Returns how many failures are needed to trigger the next lockout for this account. */
    public int failuresNeededForLevel(Integer failedBlockCount) {
        return lockoutLadder().failuresNeeded(failedBlockCount);
    }

    public record LockoutStatus(boolean permanent, long secondsRemaining) {
        public boolean isBlocked() { return permanent || secondsRemaining > 0; }
    }

    // ── Authentication ────────────────────────────────────────────────────────

    public Optional<AppUser> authenticate(String username, String rawPassword) {
        return userRepo.findByUsernameAndActiveTrue(username)
                // LDAP users have no stored password (hash is null) → never match local auth.
                .filter(u -> u.getPasswordHash() != null
                        && PASSWORD_ENCODER.matches(rawPassword, u.getPasswordHash()));
    }

    /**
     * PASİF hesap + DOĞRU parola (2026-10-02, kullanıcı kararı). {@link #authenticate} pasif hesabı hiç bulmaz; giriş ucu
     * o boş döndüğünde bunu sorar. "Hesabınız pasif" bilgisi YALNIZ kimlik bilgisi doğrulandıktan sonra açığa çıkar —
     * yanlış parolada boş döner ve giriş bugünkü genel 401'i verir (kullanıcı adı numaralandırması yok).
     */
    public Optional<AppUser> findInactiveWithValidPassword(String username, String rawPassword) {
        if (username == null || username.isBlank() || rawPassword == null) return Optional.empty();
        return userRepo.findByUsername(username)
                .filter(u -> !Boolean.TRUE.equals(u.getActive()))
                .filter(u -> u.getPasswordHash() != null
                        && PASSWORD_ENCODER.matches(rawPassword, u.getPasswordHash()));
    }

    /**
     * Hesap PASİF mi (2026-10-02)? Kullanıcı yoksa false (silinmiş kullanıcının kapısı ayrı). Her /api isteğinde
     * {@code AuthInterceptor} çağırır — süpersede kontrolünden ÖNCE, ki istemci "oturum düştü" değil "hesabınız pasif"
     * sinyalini alsın. Tek-kolon okuma + {@code site.monitor.session.inactive-cache-ms} TTL (varsayılan 5 sn).
     */
    public boolean isAccountInactive(String username) {
        if (username == null || username.isBlank()) return false;
        return accountState(username).inactive();
    }

    /**
     * Hesap SİLİNMİŞ mi (2026-10-22, hata avı AUTH-1)? Kullanıcı satırı yoksa true. Silinen kullanıcının oturumu eskiden
     * tam yetkiyle (giriş anındaki rol / kapsam oturum özniteliklerinden okunur) çalışmaya devam ediyordu — SPA her 15 sn
     * yokladığı için 24 saatlik boşta kalma süresi de hiç dolmuyordu. Pasif kapısıyla AYNI önbellek kaydını kullanır (ek
     * sorgu yalnız aktiflik okunamadığında, yani satır yokken / kolon NULL iken).
     *
     * <p><b>Veritabanı okunamazsa (gerçek davranış, son inceleme 2026-10-22).</b> {@code AuthInterceptor} bu kapıdan ÖNCE
     * {@link #isAccountInactive} sorar ve AYNI okuma ({@code accountState}) orada fırlar: istek 5xx / {@code DB_UNAVAILABLE}
     * ile düşer, oturum kapatılmaz, hatırlanan girişler silinmez — kimse dışarı atılmaz (bir sonraki istek yeniden dener).
     * Aşağıdaki yakalama yalnız bu metodu doğrudan çağıranlar için bir güvenlik ağıdır (okuma hatası = silinmemiş).
     */
    public boolean isAccountGone(String username) {
        if (username == null || username.isBlank()) return false;
        try {
            return accountState(username).gone();
        } catch (RuntimeException e) {
            log.debug("Hesap varlığı okunamadı (açık düşer): user={} err={}", username, e.toString());
            return false;
        }
    }

    /** Pasif + silinmiş kapısının tek okuması — {@code site.monitor.session.inactive-cache-ms} TTL'li. */
    private InactiveEntry accountState(String username) {
        String key = normalizeUsername(username);
        long now = System.currentTimeMillis();
        InactiveEntry e = inactiveCache.get(key);
        if (e != null && now - e.atMs() < inactiveCacheMs) return e;
        long gen = gateGeneration.get();
        Optional<Boolean> flag = userRepo.findActiveFlagByUsername(username);
        boolean inactive = flag.map(a -> !Boolean.TRUE.equals(a)).orElse(false);
        // Boş projeksiyon iki şey olabilir: satır yok ya da aktiflik kolonu NULL (eski satır) — yalnız ilkinde "silinmiş".
        boolean gone = flag.isEmpty() && !userRepo.existsByUsername(username);
        InactiveEntry fresh = new InactiveEntry(inactive, gone, now);
        if (inactiveCache.size() > SESSION_MAP_MAX) inactiveCache.clear();
        if (gateGeneration.get() == gen) inactiveCache.put(key, fresh);   // boşaltmayla yarıştıysa saklanmaz (C-3)
        return fresh;
    }

    /**
     * Kullanıcının bu pod'daki pasif / silinmiş / süpersede önbellek kayıtlarını düşürür (2026-10-22) — silme anında
     * kapı bir sonraki istekte DB'yi okusun. Diğer pod'lar en geç önbellek süresi (≤ 5 sn) sonra görür.
     */
    public void forgetUserCaches(String username) {
        String key = normalizeUsername(username);
        if (key == null) return;
        evictGateEntry(key, true);
        publishUserGate();
        if (inactiveRecipientGuard != null) {
            try { inactiveRecipientGuard.evict(); } catch (Exception ignored) { /* bildirim süzgeci best-effort */ }
        }
    }

    /** True when an admin-issued temp password's 24-hour window has elapsed.
     *  Returns false (= still valid / no temp) when the field is null. */
    public boolean isTempPasswordExpired(AppUser user) {
        String exp = user.getTempPasswordExpiresAt();
        if (exp == null) return false;
        try {
            Instant expiresAt = LocalDateTime.parse(exp).toInstant(ZoneOffset.UTC);
            return expiresAt.isBefore(Instant.now());
        } catch (Exception e) {
            log.warn("Could not parse temp_password_expires_at '{}' for user {}", exp, user.getUsername());
            return false;  // fail-open: don't lock the user out on a parse bug
        }
    }

    // ── Kişinin kendi tercihleri — HEDEFLİ yazım (2026-10-23, çok pod Sürüm 2a — MP-51) ────────────────────────────
    //
    // Çağıran uç kullanıcıyı işlem DIŞINDA okur (findByUsername → ayrık nesne). Eskiden burada save(user) = merge:
    // satırın TÜM alanları o okumadaki değerlerle yeniden yazılıyordu — tercih kaydı ile başka bir istekteki (başka pod)
    // pasifleştirme / kilit / rol değişikliği / yeni giriş çakışınca ikincisi geri alınıyor, pasif hesap aktifleşiyordu.
    // Artık yalnız ilgili sütunlar yazılır (AppUserRepository#updatePush*); dönen nesne bellekte güncellenmiş çağıran
    // nesnesidir (yanıtlar onu okur). Satır yoksa (arada silindi) hiçbir şey yazılmaz.

    /** E1 opt-out kalıcılığı — tek alanlık bilinçli dar yüzey (genel save açmıyoruz). Değer {@code user.pushOptOut}. */
    @Transactional
    public void savePushOptOut(AppUser user) {
        if (user == null || user.getId() == null) return;
        userRepo.updatePushOptOut(user.getId(), Boolean.TRUE.equals(user.getPushOptOut()));
    }

    /**
     * Kişisel push sessiz saati (2026-10-01, onaylı öneri 15) — kullanıcı YALNIZ kendi satırını yazar (çağıran uç oturumdan
     * okur). {@code cfg} {@link QuietHours#normalize} çıktısıdır; {@link QuietHours.Config#NONE} = kaldır.
     */
    @Transactional
    public AppUser savePushQuietHours(AppUser user, QuietHours.Config cfg) {
        QuietHours.Config c = cfg == null ? QuietHours.Config.NONE : cfg;
        user.setPushQuietStart(c.start());
        user.setPushQuietEnd(c.end());
        user.setPushQuietDays(c.days());
        user.setPushQuietMinLevel(c.minLevel());
        if (user.getId() != null) userRepo.updatePushQuietHours(user.getId(), c.start(), c.end(), c.days(), c.minLevel());
        return user;
    }

    /**
     * Kişisel bildirim tercihleri (2026-10-04, onaylı öneri 4/5) — kullanıcı YALNIZ kendi satırını yazar (çağıran uç oturumdan
     * okur). Değerler {@code PushPreferences.normalize} çıktısıdır (null = tercih yok).
     */
    @Transactional
    public AppUser savePushPreferences(AppUser user, String minLevel, String families, String lang) {
        user.setPushMinLevel(minLevel);
        user.setPushFamilies(families);
        user.setPushLang(lang);
        if (user.getId() != null) userRepo.updatePushPreferences(user.getId(), minLevel, families, lang);
        return user;
    }

    /** Push susturma (2026-10-04): {@code until} UTC damga (null = kaldır), {@code critical} kritikler yine gelsin mi. */
    @Transactional
    public AppUser savePushSnooze(AppUser user, String until, Boolean critical) {
        user.setPushSnoozeUntil(until);
        if (critical != null) user.setPushSnoozeCritical(critical);
        if (user.getId() != null) {
            if (critical != null) userRepo.updatePushSnooze(user.getId(), until, critical);
            else userRepo.updatePushSnoozeUntil(user.getId(), until);
        }
        return user;
    }

    /** Takım sessiz saati (2026-10-01) — {@code cfg} doğrulanmış/normalize ({@link QuietHours#normalize}); NONE = kaldır. */
    @Transactional
    public Team updateTeamQuietHours(Long id, QuietHours.Config cfg) {
        Team team = teamRepo.findById(id).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        QuietHours.Config c = cfg == null ? QuietHours.Config.NONE : cfg;
        team.setQuietStart(c.start());
        team.setQuietEnd(c.end());
        team.setQuietDays(c.days());
        team.setQuietMinLevel(c.minLevel());
        team.setUpdatedAt(now());
        return teamRepo.save(team);
    }

    public Optional<AppUser> findByUsername(String username) {
        return userRepo.findByUsername(username);
    }

    // ── Tek aktif oturum (single active session per user) — store-agnostik ──────
    /** Username normalizasyonu: trim + BÜYÜK harf (Locale.ROOT — Türkçe locale'de 'i'→'İ' OLMASIN; ASCII).
     *  Tek kaynak: tüm oluşturma noktalari (bootstrap / LDAP provision / admin create) bunu kullanir →
     *  app_users.username HER ZAMAN büyük harf. Aramalar AppUserRepository'de case-insensitive (DB UPPER). */
    public static String normalizeUsername(String username) {
        return username == null ? null : username.strip().toUpperCase(Locale.ROOT);
    }

    /** Kullanıcının en güncel oturum ID'sini kaydeder (yeni login / remember-me reauth → newest wins). */
    @Transactional
    public void recordActiveSession(String username, String sessionId) {
        recordSuccessfulLogin(username, sessionId, null, LoginMethod.PASSWORD);
    }

    // ── Giriş damgaları ────────────────────────────────────────────────────────

    /** Girişin yapılış biçimi — kullanıcı "beni hatırla ile sessizce dönmüşüm" ile "parola girmişim"i ayırabilsin.
     *  OTP_PUSH / OTP_EMAIL (2026-10-02, kullanıcı isteği): push ya da e-posta ile gelen tek kullanımlık kodla giriş. */
    public enum LoginMethod { PASSWORD, REMEMBER_ME, OTP_PUSH, OTP_EMAIL }

    /** Zamanlama dengesi için sabit sahte özet (2026-10-02) — hiçbir parolaya eşleşmesi beklenmez. */
    private static final String TIMING_DUMMY_HASH = PASSWORD_ENCODER.encode("site-monitor-timing-dummy");

    /**
     * Parola DOĞRULAMASI YAPILMAYAN bir giriş dalında BCrypt maliyetini yine öder (2026-10-02, LDAP girişi kapalıyken):
     * yerel hesabın yanlış parolası BCrypt süresi kadar sürerken yerel olmayan ad anında dönerse yanıt süresi "bu ad yerel
     * hesap mı" sorusunu sızdırırdı. Sonuç her zaman yok sayılır.
     */
    public void burnPasswordCheck(String rawPassword) {
        try { PASSWORD_ENCODER.matches(rawPassword == null ? "" : rawPassword, TIMING_DUMMY_HASH); } catch (Exception ignored) { /* yalnız süre */ }
    }

    /**
     * Kaydırma ÖNCESİ değerler: çağıran, ikinci bir DB okuması yapmadan giriş yanıtını kurabilsin.
     * Kullanıcıya gösterilen "önceki girişiniz" tam olarak budur.
     */
    public record LoginStamp(String prevLoginAt, String prevLoginIp, String prevLoginMethod,
                             int failedBeforeLogin,
                             String lastFailedAt, String lastFailedIp, String lastFailedReason,
                             String currentLoginAt, String currentLoginMethod, boolean firstLogin) {

        /** Kullanıcı bulunamadığında / damga yazılamadığında dönen boş kayıt (hep "ilk giriş" gibi görünür). */
        public static LoginStamp empty() {
            return new LoginStamp(null, null, null, 0, null, null, null, null, null, true);
        }
    }

    /**
     * Başarılı giriş: giriş bilgisi kaydırması + tek-aktif-oturum kaydı — <b>TEK</b> {@code save()}.
     *
     * <p>Kaydırma: {@code prev_* ← last_*}, {@code last_* ← şimdi}, sayaç anlık görüntüsü alınıp
     * ({@code failedBeforeLogin}) sıfırlanır. Kullanıcıya gösterilen değer daima {@code prev_*}'dir;
     * içinde bulunduğu oturumun kendi zamanını "son giriş" diye göstermek "bu ben miydim?" sorusunu
     * cevaplamaz.
     *
     * <p>ÇAĞRI YERİ ÖNEMLİ: bu metot yalnız oturum GERÇEKTEN kurulduğunda çağrılmalıdır.
     * {@code AuthController} akışında 409 (başka yerde aktif oturum) dalı oturum kurmadan döner —
     * damga oraya bağlanırsa kullanıcı hiç giremeden "giriş oldu" yazılır.
     *
     * @return kaydırma öncesi değerler (kullanıcıya gösterilecek olan)
     */
    @Transactional
    public LoginStamp recordSuccessfulLogin(String username, String sessionId,
                                            String clientIp, LoginMethod method) {
        if (username == null || sessionId == null) return LoginStamp.empty();
        String methodName = method == null ? null : method.name();
        LoginStamp stamp = userRepo.findByUsername(username).map(u -> {
            String now = ISO.format(Instant.now());

            if (shouldShiftStamp(u.getLastLoginAt(), now)) {
                u.setPrevLoginAt(u.getLastLoginAt());
                u.setPrevLoginIp(u.getLastLoginIp());
                u.setPrevLoginMethod(u.getLastLoginMethod());
                u.setFailedBeforeLogin(u.getFailedSinceLogin() == null ? 0 : u.getFailedSinceLogin());
                u.setFailedSinceLogin(0);
                u.setLastLoginAt(now);
                u.setLastLoginIp(clientIp);
                u.setLastLoginMethod(methodName);
            }
            // Kaydırma atlandıysa (dedupe penceresi) alanlara DOKUNULMAZ: az önceki gerçek girişin
            // damgası korunur. Her iki durumda da okunan değerler kaydırma SONRASI hâldir — yani
            // /api/me'nin döndüreceğiyle birebir aynı. (Kullanıcıya gösterilen "önceki girişiniz",
            // kaydırmadan sonra prev_* alanında duran eski last_* değeridir.)
            u.setActiveSessionId(sessionId);
            u.setLastSeenAt(now);                          // login = taze etkinlik
            userRepo.save(u);                              // ← TEK yazma (oturum + damga birlikte)

            return new LoginStamp(u.getPrevLoginAt(), u.getPrevLoginIp(), u.getPrevLoginMethod(),
                    u.getFailedBeforeLogin() == null ? 0 : u.getFailedBeforeLogin(),
                    u.getLastFailedLoginAt(), u.getLastFailedLoginIp(), u.getLastFailedLoginReason(),
                    u.getLastLoginAt(), u.getLastLoginMethod(), u.getPrevLoginAt() == null);
        }).orElse(LoginStamp.empty());

        evictActiveSessionCache(username);   // yeni login anında etkisin (F2 evict; commit sonrası da)
        return stamp;
    }

    /** {@link LoginStamp}'i mevcut kullanıcı satırından okur (giriş anı DIŞI — {@code /api/me}). */
    public static LoginStamp stampOf(AppUser u) {
        if (u == null) return LoginStamp.empty();
        return new LoginStamp(u.getPrevLoginAt(), u.getPrevLoginIp(), u.getPrevLoginMethod(),
                u.getFailedBeforeLogin() == null ? 0 : u.getFailedBeforeLogin(),
                u.getLastFailedLoginAt(), u.getLastFailedLoginIp(), u.getLastFailedLoginReason(),
                u.getLastLoginAt(), u.getLastLoginMethod(), u.getPrevLoginAt() == null);
    }

    /** Kaydırma yapılmalı mı? İlk giriş → evet; son giriş dedupe penceresinden eskiyse → evet. */
    private boolean shouldShiftStamp(String lastLoginAt, String now) {
        if (lastLoginAt == null || lastLoginAt.isBlank()) return true;
        String threshold = ISO.format(Instant.now().minusSeconds(stampDedupeSeconds));
        return lastLoginAt.compareTo(threshold) < 0;   // ISO-UTC sabit genişlikte → leksikografik karşılaştırma güvenli
    }

    /**
     * Başarısız giriş damgası — yalnız kullanıcı satırı VARSA.
     *
     * <p>Bilinmeyen kullanıcı adında çağrılmaz: güncellenecek satır yoktur ve "yazıldı mı"
     * gözlemlenebilir olsaydı kullanıcı enumeration yüzeyi açardı.
     */
    @Transactional
    public void recordFailedLogin(String username, String clientIp, String reasonCode) {
        if (username == null || username.isBlank()) return;
        userRepo.bumpFailedLogin(username, ISO.format(Instant.now()), clientIp, reasonCode);
    }

    /**
     * "Ayrıldım" sinyali (2026-10-02, kullanıcı isteği: çevrimiçi sayımı "son 2 dk" değil, o an açık olanları göstersin):
     * kullanıcının SON açık sekmesi kapanınca istemci {@code navigator.sendBeacon} ile bildirir. Bu oturumun lastSeenAt'i
     * silinir ve ping debounce kaydı düşürülür — sayfa yenilenip geri gelen ya da başka sekmesi açık kalan kullanıcının
     * sıradaki ping'i bekletilmeden yazılır (aksi hâlde 60 sn çevrimdışı görünürdü). Oturum kaydı silinmez.
     */
    public void markLeft(String username, String sessionId) {
        if (username == null || sessionId == null) return;
        lastTouchAtMs.remove(normalizeUsername(username) + ":" + sessionId);
        userRepo.clearLastSeen(username, sessionId);
    }

    /** Ön yüzün oturum ping aralığı (~15 sn) — SQL debounce eşiği bir aralık erken başlar ki yazım ≈ debounce'da bir olsun. */
    static final long PING_INTERVAL_MS = 15_000L;

    /** Oturum ping'i (frontend ~15 sn): kullanıcının güncel oturumunun lastSeenAt'ini tazeler.
     *  Süpersede oturum (sid eşleşmez) güncellenmez — interceptor zaten 401 verir.
     *
     *  <p><b>Debounce SQL'de</b> (2026-10-23, çok pod Sürüm 2a — MP-51; F3'ün yerine): damga yalnız SAKLI değer
     *  {@code touch-debounce-ms − ping aralığı} (varsayılan 45 sn) eskiyse yazılır → yazım ≈ dakikada bir, tüm pod'lar aynı
     *  satıra bakarak karar verir. Eskiden debounce pod belleğindeydi: son sekme kapanınca pod A {@link #markLeft} ile
     *  damgayı siliyor, yeniden açılan sayfanın yoklamaları pod B'ye düşüyor, B'nin taze yerel kaydı yazımı atlıyordu →
     *  kişi ≤ 60 sn çevrimdışı görünüyor ve başka yerden giriş 409 "başka yerde oturum" onayı almadan eski oturumu
     *  düşürüyordu. Bellek kaydı ({@code lastTouchAtMs}) artık yalnız yeniden sahiplenme denemesini seyreltir. */
    @Transactional
    public void touchActiveSession(String username, String sessionId) {
        if (username == null || sessionId == null) return;
        String key = normalizeUsername(username) + ":" + sessionId;
        long nowMs = System.currentTimeMillis();
        Instant now = Instant.ofEpochMilli(nowMs);
        String ts = ISO.format(now);
        String stale = ISO.format(now.minusMillis(Math.max(0L, touchDebounceMs - PING_INTERVAL_MS)));
        int touched = userRepo.touchLastSeenIfStale(username, sessionId, ts, stale);
        if (lastTouchAtMs.size() > SESSION_MAP_MAX) lastTouchAtMs.clear();
        if (touched > 0) {
            lastTouchAtMs.put(key, nowMs);
            return;
        }
        // 0 satır: ya damga taze (SQL debounce — bu ya da başka bir pod yazdı) ya da işaret bu oturum değil. Bu pod işareti
        // yakın zamanda EŞLEŞİR gördüyse sahiplenme denenmez (ping başına ikinci UPDATE olmasın); aksi hâlde bir kez dener.
        Long last = lastTouchAtMs.get(key);
        if (last != null && nowMs - last < touchDebounceMs) return;
        lastTouchAtMs.put(key, nowMs);
        // QA ISSUE-002 (2026-09-13): açılış temizliği (clearAllActiveSessions) işareti NULL yaptı ama JDBC oturum
        // restart'ı yaşadı → kullanıcı içeride, ping'i var, "Aktif Oturum" 0 ve tek-oturum koruması devre dışı.
        // İşaret NULL ise bu oturumu yeniden sahiplen; başka işaret varsa (süpersede/kick) dokunma.
        int adopted = userRepo.adoptSessionIfNone(username, sessionId, ts);
        if (adopted > 0) {
            activeSessionCache.remove(normalizeUsername(username));   // F2 evict: süpersede sorgusu yeni sid'i görsün
            log.info("Re-adopted surviving session for {} after restart", username);
        }
    }

    /** Kullanıcının CANLI bir aktif oturumu var mı? activeSessionId set (TERMINATED sentinel değil) VE
     *  lastSeenAt tazelik penceresi içinde (son ping). Aktif sayım + login-onayı bunu kullanır;
     *  böylece logout'suz kapatılan/ölen oturumlar otomatik düşer. */
    public boolean hasLiveSession(AppUser u) {
        if (u == null) return false;
        String sid = u.getActiveSessionId();
        if (sid == null || sid.isBlank() || sid.startsWith(SESSION_TERMINATED_PREFIX)) return false;
        String last = u.getLastSeenAt();
        if (last == null || last.isBlank()) return false;
        String threshold = ISO.format(Instant.now().minusSeconds(activeWindowSeconds));
        return last.compareTo(threshold) >= 0;
    }

    /** Bu oturum, kullanıcının kayıtlı (daha yeni) oturumu tarafından geçersiz kılındı mı?
     *  Yalnız kayıtlı activeSessionId VARSA ve verilenden FARKLIYSA true → başka yerden login olmuş, bu eski
     *  oturum kapatılmalı. Kayıt yoksa (null, deploy öncesi eski oturumlar) veya eşleşiyorsa false → zorlama yok. */
    public boolean isSessionSuperseded(String username, String sessionId) {
        if (username == null || sessionId == null) return false;
        String key = normalizeUsername(username);
        long now = System.currentTimeMillis();
        ActiveSidEntry e = activeSessionCache.get(key);
        if (e != null && now - e.atMs() < supersedeCacheMs) {
            // Taze cache yalnız "geçersiz KILINMADI" cevabında güvenilir (eşleşme / null = grandfather) — canlı oturumun
            // her isteği buradan döner, DB'ye gitmez (istek başına SELECT debounce'u, F2).
            String cached = e.sid();
            if (cached == null || cached.equals(sessionId)) return false;
            // FARKLI sid önbellekte (2026-10-09, çok pod): pod B'de zorla girişle kurulan YENİ oturum, pod A'nın ≤ 5 sn'lik
            // bayat kaydı (eski sid) yüzünden 401 alıp öldürülüyordu. Oturumu kapatmadan önce DB'den yeniden okunur.
        }
        // Sıcak yol: tam entity + EAGER teamIds join yerine tek-kolon projeksiyon (bkz. repo).
        long gen = gateGeneration.get();
        String active = userRepo.findActiveSessionIdByUsername(username).orElse(null);
        if (activeSessionCache.size() > SESSION_MAP_MAX) activeSessionCache.clear();
        if (gateGeneration.get() == gen) {
            activeSessionCache.put(key, new ActiveSidEntry(active, now));   // null sid de cache'lenir; yarış → saklanmaz (C-3)
        }
        return active != null && !active.equals(sessionId);
    }

    /**
     * Supersede önbelleği boşaltma: hemen (bugünkü davranış) VE açık işlem varsa COMMIT'ten sonra bir kez daha. Yalnız
     * hemen boşaltılsaydı, commit'ten önce gelen eşzamanlı bir istek DB'deki ESKİ değeri okuyup önbelleğe geri yazabilir
     * ve yeni değer o pod'da ≤ TTL boyunca görünmezdi.
     */
    private void evictActiveSessionCache(String username) {
        String key = normalizeUsername(username);
        evictGateEntry(key, false);   // hemen + COMMIT sonrası; kuşak artar (yarışan okuma eski sid'i saklamaz)
        publishUserGate();   // öteki pod'ların süpersede belleği (zorla oturum kapatma, rol değişikliği, çıkış)
    }

    /**
     * Çıkışta (ve bakım / ön ek kesiminde) aktif oturum kaydını KAPATIR — yalnız eşleşiyorsa (yarıştaki yeni oturumu
     * silmesin). NULL DEĞİL, eşleşmeyen bir {@code TERMINATED:} nöbetçisi yazılır (2026-10-22, hata avı AUTH-2): NULL
     * "eski (grandfathered) oturum" demektir — {@link #isSessionSuperseded} false döner ve {@code adoptSessionIfNone} ilk
     * yoklamada oturumu yeniden sahiplenir. Çıkış böylece aynı kullanıcının daha önce süpersede edilmiş ya da yöneticinin
     * sonlandırdığı oturumunu (çalınmış çerez) yeniden canlandırıyordu. Nöbetçi canlı sayılmaz ({@link #hasLiveSession}),
     * açılış temizliği korur; bir sonraki giriş kendi oturumunu yazar. NULL artık yalnız eski satırlarda kalır.
     */
    @Transactional
    public void clearActiveSession(String username, String sessionId) {
        if (username == null || sessionId == null) return;
        userRepo.findByUsername(username).ifPresent(u -> {
            if (sessionId.equals(u.getActiveSessionId())) {
                u.setActiveSessionId(SESSION_TERMINATED_PREFIX + UUID.randomUUID());
                userRepo.save(u);
            }
        });
        evictActiveSessionCache(username);   // F2 evict (commit sonrası da)
    }

    /**
     * Tek kullanıcının süpersede önbelleği — tek-oturum işareti bu servisin DIŞINDA bir varlık kaydıyla değiştiğinde
     * (A2, 2026-10-22: AD'den gelen rol değişikliği {@code LdapProvisioningService}). Hemen ve commit sonrası.
     */
    public boolean adoptRememberedSession(String username, String sessionId) {
        if (username == null || sessionId == null) return false;
        int n = userRepo.adoptRememberedSession(username, sessionId);
        evictActiveSessionCache(username);
        if (n > 0) log.debug("Hatırlanan girişin kardeş oturumu sahiplenildi: {}", username);
        return n > 0;
    }

    public void evictActiveSessionCacheFor(String username) {
        if (username != null) evictActiveSessionCache(username);
    }

    /** Süpersede önbelleğini boşaltır — tek-oturum işaretleri bu servisin DIŞINDA (SQL ile) değiştiğinde
     *  (JDBC açılış temizliği, {@code SessionStoreService}). */
    public void evictActiveSessionCaches() {
        activeSessionCache.clear();
    }

    /** Açılışta: tüm stale activeSessionId kayıtlarını temizler (in-memory oturumlar restart'ı yaşamaz).
     *  Temizlenen satır sayısını döner. */
    @Transactional
    public int clearAllActiveSessions() {
        activeSessionCache.clear();   // F2 evict (açılış temizliği)
        return userRepo.clearAllActiveSessions();
    }

    /** Admin tarafından uzaktan oturum sonlandırma (kick). activeSessionId'yi kullanıcının GERÇEK
     *  oturumuna asla eşleşmeyecek bir sentinel'e çeker → kullanıcının sonraki isteğinde
     *  isSessionSuperseded=true olur, oturum kapanır. (null yapmak grandfather yüzünden ATMAZ.)
     *  remember-me iptali çağıran tarafça yapılır (sessiz reauth olmasın). */
    @Transactional
    public void terminateActiveSession(String username) {
        if (username == null) return;
        userRepo.findByUsername(username).ifPresent(u -> {
            u.setActiveSessionId(SESSION_TERMINATED_PREFIX + UUID.randomUUID());
            userRepo.save(u);
        });
        evictActiveSessionCache(username);   // kick anında etkisin (F2 evict; commit sonrası da)
    }

    public Optional<Team> findTeamById(Long id) {
        return teamRepo.findById(id);
    }

    // ── Team scoping (Faz 3b) ───────────────────────────────────────────────
    // null  = unrestricted (global admin / AUDIT read)
    // list  = restricted to those team ids (empty = nothing)

    /** Read scope: which teams' objects this user may SEE. */
    public List<Long> computeViewTeamIds(AppUser u) {
        if (u == null) return List.of();
        String role = u.getSystemRole();
        if ("AUDIT".equals(role)) return null;                  // system-wide read
        boolean ldap = "LDAP".equalsIgnoreCase(u.getAuthSource());
        if ("ADMIN".equals(role)) {
            // Yerel/bootstrap ADMIN → global (null). AD ADMIN (müdür) → KENDİ takımları + astların
            // takımları.
            //
            // Kendi takımları eskiden DAHİL DEĞİLDİ ve bu sessiz bir kilitlenmeydi: astı OLMAYAN bir
            // kullanıcı (ör. bir takımın PO'su) ADMIN yapıldığında liste BOŞ kalıyor, yani rolü
            // yükseltilen kişi kendi takımının izlemelerini bile göremiyordu — yetki artışının
            // görünürlüğü AZALTMASI. Müdür kavramı korunuyor: liste dolu kaldığı için
            // SessionScope.isGlobalAdmin (viewTeamIds == null) YİNE false, kimse fazladan takım görmez.
            return ldap ? ownPlusSubordinateTeamIds(u) : null;
        }
        if ("TEAM_ADMIN".equals(role)) return ledPlusOwnTeamIds(u);
        // USER — üye olduğu TÜM takımlar (birincil dahil)
        return ownTeamIds(u);
    }

    /**
     * ÜYELİK kapsamı: kullanıcının gerçekten üyesi OLDUĞU takımlar — her rol için aynı anlam.
     *
     * <p>Mevcut iki kapsamdan da AYRIDIR ve bu ayrım kasıtlıdır:
     * <ul>
     *   <li>{@link #computeViewTeamIds} müdürde ASTLARIN takımlarını içerir — üyelik değil, görüş alanı.</li>
     *   <li>{@link #computeManageTeamIds} USER için {@code List.of()} döner — yönetim yetkisi, üyelik değil.</li>
     * </ul>
     * Şablon kütüphanesi "takımın her üyesi kendi takımının şablonunu düzenler" kuralını
     * ({@code monitoring.scripted_templates}) ancak bu kapsamla yazabilir; diğer ikisiyle
     * yazmak ya çok geniş (müdür) ya çok dar (USER) olurdu.
     *
     * <p>ASLA {@code null} dönmez — "kısıtsız" diye bir üyelik yoktur; global admin bile
     * yalnız kendi takımlarının ÜYESİDİR (yetkisi ayrı kapıdan gelir).
     */
    public List<Long> computeMemberTeamIds(AppUser u) {
        return u == null ? List.of() : ownTeamIds(u);
    }

    /** Kullanıcının üye olduğu tüm takımlar (birincil {@code teamId} dahil), sıralı + tekil. */
    private List<Long> ownTeamIds(AppUser u) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (u.getTeamIds() != null) for (Long t : u.getTeamIds()) if (t != null) ids.add(t);
        if (u.getTeamId() != null) ids.add(u.getTeamId());
        return new ArrayList<>(ids);
    }

    /** Write scope: which teams' objects this user may MANAGE. */
    public List<Long> computeManageTeamIds(AppUser u) {
        if (u == null) return List.of();
        String role = u.getSystemRole();
        boolean ldap = "LDAP".equalsIgnoreCase(u.getAuthSource());
        if ("ADMIN".equals(role)) {
            // Yerel ADMIN → global. AD ADMIN artık KENDİ takımlarını (+ astlarınkini) YÖNETİR:
            // eskiden List.of() düşüyordu, yani ADMIN rolü verilen kişi kendi takımının izlemesini
            // düzenleyemiyordu bile. Görüş kapsamıyla aynı küme — "gördüğünü yönetir" tutarlılığı.
            return ldap ? ownPlusSubordinateTeamIds(u) : null;
        }
        if ("TEAM_ADMIN".equals(role)) return ledPlusOwnTeamIds(u);
        // USER, AUDIT → no team management
        return List.of();
    }

    private List<Long> subordinateTeamIds(Long managerId) {
        if (managerId == null) return new ArrayList<>();
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (AppUser sub : userRepo.findByManagerId(managerId)) {
            if (sub.getTeamIds() != null) for (Long t : sub.getTeamIds()) if (t != null) ids.add(t);
            if (sub.getTeamId() != null) ids.add(sub.getTeamId());
        }
        return new ArrayList<>(ids);
    }

    /** AD ADMIN (müdür) kapsamı: kendi üye olduğu takımlar + astlarının takımları. Sıralı + tekil. */
    private List<Long> ownPlusSubordinateTeamIds(AppUser u) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(ownTeamIds(u));
        ids.addAll(subordinateTeamIds(u.getId()));
        return new ArrayList<>(ids);
    }

    private List<Long> ledPlusOwnTeamIds(AppUser u) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Team t : teamRepo.findByLeaderId(u.getId())) ids.add(t.getId());
        if (u.getTeamIds() != null) for (Long t : u.getTeamIds()) if (t != null) ids.add(t);
        if (u.getTeamId() != null) ids.add(u.getTeamId());
        return new ArrayList<>(ids);
    }

    /** Verilen takım id'leri → ad, TEK sorgu (bulunamayan yok) — /me erişim paylaşımı listesi (2026-10-12). */
    public Map<Long, String> teamNameMap(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<Long, String> byId = new HashMap<>();
        teamRepo.findAllById(ids).forEach(t -> byId.put(t.getId(), t.getName()));
        return byId;
    }

    /** Verilen takım id'lerini ada çevirir (sıra korunur, bulunamayanlar atlanır) — /me için. */
    public List<String> teamNamesFor(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        Map<Long, String> byId = new HashMap<>();
        teamRepo.findAllById(ids).forEach(t -> byId.put(t.getId(), t.getName()));
        List<String> names = new ArrayList<>();
        for (Long id : ids) { String n = byId.get(id); if (n != null) names.add(n); }
        return names;
    }

    /**
     * Finds an existing user by username, or provisions a new LDAP-authenticated one.
     * AD users get a sentinel password hash (random UUID → never matches local auth),
     * systemRole=USER, no team (team/attribute mapping is a later phase),
     * authSource="LDAP". On re-login, refreshes displayName/email from AD.
     */
    @Transactional
    public AppUser provisionLdapUser(String username, String displayName, String email) {
        String uname = normalizeUsername(username);
        String now = now();
        Optional<AppUser> existing = userRepo.findByUsername(uname);
        if (existing.isPresent()) {
            AppUser u = existing.get();
            boolean changed = false;
            if (displayName != null && !displayName.isBlank() && !displayName.equals(u.getDisplayName())) {
                u.setDisplayName(displayName);
                changed = true;
            }
            if (email != null && !email.isBlank() && !email.equals(u.getEmail())) {
                u.setEmail(email);
                changed = true;
            }
            if (changed) {
                u.setUpdatedAt(now);
                userRepo.save(u);
            }
            return u;
        }
        AppUser u = new AppUser();
        u.setUsername(uname);
        // LDAP users authenticate against AD — no password is stored in the app (null hash).
        u.setPasswordHash(null);
        u.setDisplayName((displayName != null && !displayName.isBlank()) ? displayName : uname);
        u.setEmail(email);
        u.setSystemRole("USER");
        u.setTeamId(null);
        u.setAuthSource("LDAP");
        u.setActive(true);
        u.setCreatedAt(now);
        u.setUpdatedAt(now);
        AppUser saved = userRepo.save(u);
        log.info("Provisioned LDAP user '{}' (USER, no team)", uname);
        return saved;
    }

    // ── Bootstrap ─────────────────────────────────────────────────────────────

    /**
     * Creates the default "General" team and admin user from config if the
     * users table is empty. Safe to call multiple times (idempotent).
     */
    @Transactional
    public void ensureBootstrapped(String adminUsername, String rawPassword) {
        if (userRepo.count() > 0) return;

        String now = now();

        // Ensure default team exists
        Team team = teamRepo.findByName("General").orElseGet(() -> {
            Team t = new Team();
            t.setName("General");
            t.setDescription("Default team");
            t.setActive(true);
            t.setCreatedAt(now);
            t.setUpdatedAt(now);
            return teamRepo.save(t);
        });

        // Create admin user
        AppUser admin = new AppUser();
        admin.setUsername(normalizeUsername(adminUsername));
        admin.setPasswordHash(PASSWORD_ENCODER.encode(rawPassword));
        admin.setDisplayName(adminUsername);
        admin.setSystemRole("ADMIN");
        admin.setTeamId(team.getId());
        admin.setActive(true);
        admin.setCreatedAt(now);
        admin.setUpdatedAt(now);
        // H paketi B3 (2026-11-26): Helm yer tutucusu (REPLACE_ME vb.) ya da boş parola ile kurulan yönetici ilk girişte
        // parolasını değiştirmek zorunda — yer tutucu parolayla tam yetkili hesap açık kalmasın.
        boolean placeholder = isPlaceholderPassword(rawPassword);
        if (placeholder) admin.setMustChangePassword(true);
        AppUser savedAdmin = userRepo.save(admin);

        // Set admin as the leader of the General team
        team.setLeaderId(savedAdmin.getId());
        teamRepo.save(team);

        log.info("Bootstrap: created team '{}' (id={}) and admin user '{}'",
                team.getName(), team.getId(), adminUsername);
        if (placeholder) {
            log.warn("Bootstrap: yönetici '{}' yer tutucu / boş parolayla kuruldu — ilk girişte parola değişikliği zorunlu",
                    adminUsername);
        }
    }

    /**
     * Önyükleme yöneticisi için "yer tutucu" parolalar (H paketi B3): boş, Helm {@code values.yaml} / k8s örnek Secret /
     * {@code .env.example} değerleri. Karşılaştırma kırpılmış, harf duyarsız, {@code -} = {@code _}. Yerel geliştirme
     * varsayılanı {@code password} BİLEREK dışarıda (yerel kurulum ve testler ilk girişte kilitlenmesin).
     */
    static final java.util.Set<String> PLACEHOLDER_PASSWORDS = java.util.Set.of(
            "REPLACE_ME", "REPLACEME", "REPLACE_WITH_STRONG_PASSWORD", "CHANGE_ME", "CHANGEME",
            "CHANGE_ME_STRONG_PASSWORD");

    public static boolean isPlaceholderPassword(String raw) {
        if (raw == null) return true;
        String k = raw.strip().toUpperCase(java.util.Locale.ROOT).replace('-', '_');
        return k.isEmpty() || PLACEHOLDER_PASSWORDS.contains(k);
    }

    /**
     * Yer tutucu parola listesi (tek seferlik açılış denetimi BCrypt ile karşılaştırır). 2026-12-24 prod kapısı:
     * {@link #PLACEHOLDER_PASSWORDS}'tan TÜRETİLİR (elle yazılmış ayrı liste {@code REPLACEME} / küçük harf
     * {@code replace_me} / {@code change-me} gibi {@link #isPlaceholderPassword}'ün kabul ettiği biçimleri kaçırıyordu):
     * her anahtarın büyük ve küçük harf hâli × {@code _} ve {@code -} yazımı, + boş parola; sıra sabit, tekrar yok.
     * Karışık harf ({@code Change_Me}) BCrypt ile sayılamaz — bilinçli sınır.
     */
    static java.util.List<String> placeholderPasswordsForCheck() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String key : new java.util.TreeSet<>(PLACEHOLDER_PASSWORDS)) {
            for (String c : java.util.List.of(key, key.toLowerCase(java.util.Locale.ROOT))) {
                out.add(c);
                out.add(c.replace('_', '-'));
            }
        }
        out.add("change-me-strong-password");   // Helm values.yaml örneği (türetilen listede de var — açıkça kilitli)
        out.add("");
        return java.util.List.copyOf(out);
    }

    /** BCrypt eşleşmesi (tek seferlik açılış denetimi için); hash boş / bozuksa {@code false}. */
    static boolean passwordMatches(String raw, String hash) {
        if (hash == null || hash.isBlank()) return false;
        try {
            return PASSWORD_ENCODER.matches(raw == null ? "" : raw, hash);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Team CRUD ─────────────────────────────────────────────────────────────

    public List<Team> listTeams() {
        // Sıralamayı DB'ye bırak (LOWER(name)) — Java tarafında findAll()+sort yerine.
        return teamRepo.findAll(org.springframework.data.domain.Sort.by(
                org.springframework.data.domain.Sort.Order.asc("name").ignoreCase()));
    }

    @Transactional
    public Team createTeam(String name, String email, String description, Long leaderId) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Team name cannot be blank");
        if (email == null || email.isBlank()) throw new IllegalArgumentException("Team email is required");
        requireEmailFormat(email);   // 2026-10-08: yeni değer tek, biçimce geçerli adres olmalı
        // Harf duyarsız (2026-10-22, hata avı ADMIN-12): yeniden adlandırma yolu zaten duyarsızdı; oluşturmada "Ops" ve "ops"
        // yan yana açılabiliyor, CSV içe aktarma takım adını hangisi sonra geldiyse ona eşliyordu.
        if (teamRepo.existsByNameIgnoreCase(name.trim())) throw new IllegalArgumentException("Team already exists: " + name.trim());
        // Leader (PO) is OPTIONAL — a team may be created before its PO has logged in.
        if (leaderId != null && !userRepo.existsById(leaderId))
            throw new IllegalArgumentException("Leader user not found: " + leaderId);
        String now = now();
        Team team = new Team();
        team.setName(name.trim());
        team.setEmail(email.trim());
        team.setDescription(description);
        team.setLeaderId(leaderId);
        team.setActive(true);
        // Haftalık e-postalar opt-in: yeni takım İKİSİ DE KAPALI doğar, takım kendi üyeleri
        // üzerinden açar. Entity başlatıcısı da false; niyet burada da açıkça dursun.
        team.setWeeklyReminderEnabled(false);
        team.setWeeklyAvailabilityEnabled(false);
        team.setCreatedAt(now);
        team.setUpdatedAt(now);
        return teamRepo.save(team);
    }

    @Transactional
    public Team updateTeam(Long id, String name, String email, String description, Boolean active, Long leaderId,
                           Boolean weeklyReminderEnabled, Boolean weeklyAvailabilityEnabled) {
        Team team = teamRepo.findById(id).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        // E-posta biçimi (2026-10-08) — alan yazılmadan ÖNCE; yalnız DEĞİŞEN değer denetlenir (saklı eski değer muaf).
        if (email != null && !email.isBlank() && !email.trim().equals(bodyStr(team.getEmail()))) requireEmailFormat(email);
        if (weeklyReminderEnabled != null) team.setWeeklyReminderEnabled(weeklyReminderEnabled);
        if (weeklyAvailabilityEnabled != null) team.setWeeklyAvailabilityEnabled(weeklyAvailabilityEnabled);
        if (name != null && !name.isBlank()) {
            // createTeam'deki ad benzersizliği burada yoktu: mevcut ada rename DB UNIQUE'e çarpıp 500
            // üretiyordu (oluşturma yolu 400 verir); harf farkıyla ("Ops"/"ops") iki takım oluşabiliyordu.
            String trimmed = name.trim();
            if (!trimmed.equalsIgnoreCase(team.getName()) && teamRepo.existsByNameIgnoreCase(trimmed)) {
                throw new IllegalArgumentException("Team already exists: " + trimmed);
            }
            team.setName(trimmed);
        }
        if (email != null && !email.isBlank()) team.setEmail(email.trim());
        else if (team.getEmail() == null || team.getEmail().isBlank())
            throw new IllegalArgumentException("Team email is required");
        if (description != null) team.setDescription(description);
        if (active != null) team.setActive(active);
        if (leaderId != null) {   // optional; only validated when provided
            if (!userRepo.existsById(leaderId)) throw new IllegalArgumentException("Leader user not found: " + leaderId);
            team.setLeaderId(leaderId);
        }
        team.setUpdatedAt(now());
        return teamRepo.save(team);
    }

    /**
     * Takım liderini (PO) TEMİZLER (2026-10-22, hata avı ADMIN-11): {@link #updateTeam}'de {@code leaderId = null}
     * "dokunma" demektir (toplu işlem, eski istemci) — formdaki "— Lider Seçin —" seçimi başarı iletisiyle kaydediliyor ama
     * lider yeniden yüklemede geri geliyordu. Çağıran (controller) gövdede {@code leader_id} anahtarı BOŞ geldiğinde bunu
     * çağırır. Zaten lidersizse yazma yok.
     */
    @Transactional
    public Team clearTeamLeader(Long id) {
        Team team = teamRepo.findById(id).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        if (team.getLeaderId() == null) return team;
        team.setLeaderId(null);
        team.setUpdatedAt(now());
        return teamRepo.save(team);
    }

    /** Takım müdürünü elle atar/temizler (null = temizle → ekran AD zincirinden türetir). Var olmayan kullanıcı → 400. */
    @Transactional
    public Team updateTeamManager(Long id, Long managerId) {
        Team team = teamRepo.findById(id).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        if (managerId != null && !userRepo.existsById(managerId))
            throw new IllegalArgumentException("Manager user not found: " + managerId);
        team.setManagerId(managerId);
        team.setUpdatedAt(now());
        return teamRepo.save(team);
    }

    /** DAR yol: yalnız iki haftalık e-posta anahtarını çevirir (takım üyelerine açık olan uç bunu çağırır).
     *  Ad/e-posta/aktiflik gibi yönetici alanlarına buradan DOKUNULAMAZ; null = "bu anahtara dokunma". */
    @Transactional
    public Team updateTeamWeeklyNotifications(Long id, Boolean weeklyReminderEnabled, Boolean weeklyAvailabilityEnabled) {
        return updateTeamWeeklyNotifications(id, weeklyReminderEnabled, weeklyAvailabilityEnabled, null);
    }

    /** @param weeklyChannels null = dokunma; JSON dizi metni (temizlenmiş) ya da boş dize = şablonu kaldır (2026-09-13). */
    public Team updateTeamWeeklyNotifications(Long id, Boolean weeklyReminderEnabled, Boolean weeklyAvailabilityEnabled, String weeklyChannels) {
        Team team = teamRepo.findById(id).orElseThrow(() -> new NoSuchElementException("Team not found: " + id));
        if (weeklyReminderEnabled != null) team.setWeeklyReminderEnabled(weeklyReminderEnabled);
        if (weeklyAvailabilityEnabled != null) team.setWeeklyAvailabilityEnabled(weeklyAvailabilityEnabled);
        if (weeklyChannels != null) team.setWeeklyChannels(weeklyChannels.isBlank() ? null : weeklyChannels);
        team.setUpdatedAt(now());
        return teamRepo.save(team);
    }

    @Transactional
    public void deleteTeam(Long id) {
        if (inventoryRepo.existsByTeamIdAndActiveTrueAndDeletedAtIsNull(id))
            throw new IllegalStateException("Bu takım aktif sertifikalara atanmış — önce sertifikaları başka bir takıma taşıyın.");
        if (userRepo.existsByTeamId(id) || userRepo.existsByMembershipTeamId(id))
            throw new IllegalStateException("Bu takımda hâlâ kullanıcılar var — önce kullanıcıları başka bir takıma taşıyın.");
        if (contactRepo.existsByTeamIdAndActiveTrue(id))
            throw new IllegalStateException("Bu takıma atanmış aktif escalation contact'lar var — önce onları kaldırın veya devre dışı bırakın.");
        if (alertForwards != null) alertForwards.deleteForTeam(id);   // sahibi ya da alıcısı bu takım olan alarm iletimleri
        if (pqcWatch != null) pqcWatch.deleteForTeam(id);   // takımın tedarikçi izleme listesi
        if (pqcVendors != null) pqcVendors.deleteForTeam(id);   // takımın kuantum tedarikçi takibi talepleri
        if (pqcExceptions != null) pqcExceptions.deleteForTeam(id);   // takımın kuantum risk istisnaları
        teamRepo.deleteById(id);
    }

    // ── User CRUD ─────────────────────────────────────────────────────────────

    public List<AppUser> listUsers() {
        return userRepo.findAllByOrderByUsernameAsc();
    }

    @Transactional
    public AppUser createUser(String username, String rawPassword, String displayName,
                               String email, String employeeId, String systemRole,
                               Collection<Long> teamIds, String orgRole) {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("Username cannot be blank");
        if (rawPassword == null || rawPassword.length() < passwordMinLength) throw new IllegalArgumentException("Password too short (min " + passwordMinLength + " chars)");
        requireNoEdgeWhitespace(rawPassword);   // 2026-10-22, hata avı AUTH-7: giriş parolayı kırpar
        if (email == null || email.isBlank()) throw new IllegalArgumentException("Email is required");
        requireEmailFormat(email);   // 2026-10-08
        LinkedHashSet<Long> teams = normalizeTeams(teamIds);
        // Takım, ADMIN dışındaki roller için zorunlu (global admin bir takıma bağlı olmak zorunda değil).
        if (teams.isEmpty() && !"ADMIN".equals(systemRole)) throw new IllegalArgumentException("Team is required");
        String uname = normalizeUsername(username);
        if (userRepo.existsByUsername(uname)) throw new IllegalArgumentException("Username already exists: " + uname);

        String now = now();
        AppUser user = new AppUser();
        user.setUsername(uname);
        user.setPasswordHash(PASSWORD_ENCODER.encode(rawPassword));
        user.setDisplayName(displayName);
        user.setEmail(email.trim());
        user.setEmployeeId(employeeId);
        user.setSystemRole(systemRole != null ? systemRole : "USER");
        user.setRoleLocked(true);       // admin tarafından oluşturuldu → rol manuel; LDAP ezmesin
        user.setOrgRole(orgRole != null && !orgRole.isBlank() ? orgRole : null);
        user.setOrgRoleLocked(true);    // admin oluşturdu → org rol manuel; LDAP provisyonu ezmesin
        applyTeams(user, teams);
        user.setTeamLocked(true);       // admin oluşturdu → takımlar manuel; LDAP provisyonu ezmesin (2026-09-18)
        user.setActive(true);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        AppUser saved = userRepo.save(user);
        if (teamSources != null) {
            teamSources.recordAll(saved.getId(), teams, com.sitemonitor.model.UserTeamSource.MANUAL,
                    "create", TeamMembershipSourceService.currentActor());
        }
        syncPoLeadership(saved);
        return saved;
    }

    /**
     * AD'den kullanıcı çekme (2026-11-11, ürün isteği): kişi GİRİŞ YAPMADAN, yöneticinin "Kullanıcı Ekle →
     * AD'den ara" eylemiyle sisteme çekilir — tam giriş yolundaki gibi LDAP hesabı (parolasız,
     * {@code authSource=LDAP}, {@code active=true}), AD profil alanları (e-posta, sicil, ad, soyad, görünen ad)
     * AD özniteliklerinden doldurulur. ROL / ORG ROLÜ / TAKIMLAR yöneticinin SEÇİMİDİR (kullanıcı kararı:
     * "yönetici eklemeden önce seçer") ve KİLİTLENİR ({@code roleLocked/orgRoleLocked/teamLocked},
     * takım kaynağı {@link UserTeamSource#MANUAL}) → kişi sonradan giriş yapınca LDAP provizyonu bunları EZMEZ.
     * İstisna (2026-11-13): org rolü SEÇİLMEDİYSE kilitlenmez — ilk girişte AD'den türetilir.
     * Çağıran (controller) yalnız global admin'e açar, var olanı 409 ile reddeder ve denetimi yazar.
     */
    @Transactional
    public AppUser provisionAdUser(String username, Map<String, Object> adAttrs, String systemRole,
                                   String orgRole, Collection<Long> teamIds, Long primaryTeamId) {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("Username cannot be blank");
        String uname = normalizeUsername(username);
        if (userRepo.existsByUsername(uname)) throw new IllegalArgumentException("Username already exists: " + uname);
        LinkedHashSet<Long> teams = normalizeTeams(teamIds);
        if (teams.isEmpty() && !"ADMIN".equals(systemRole)) throw new IllegalArgumentException("Team is required");
        String email = adStr(adAttrs, "mail");
        if (email != null && !email.isBlank()) requireEmailFormat(email);

        String now = now();
        AppUser user = new AppUser();
        user.setUsername(uname);
        user.setPasswordHash(null);        // AD kullanıcısı yerel parola tutmaz
        user.setAuthSource("LDAP");
        // ── AD profil alanları (giriş provizyonuyla aynı eşleme) ──
        user.setEmail(email);
        user.setEmployeeId(adStr(adAttrs, "cn"));          // Sicil No
        user.setFirstName(adStr(adAttrs, "givenName"));
        user.setLastName(adStr(adAttrs, "sn"));
        String disp = adStr(adAttrs, "displayName");
        user.setDisplayName(disp != null && !disp.isBlank() ? disp : uname);
        // ── Rol / org / takım — yönetici seçimi, KİLİTLİ (LDAP provizyonu ezmesin) ──
        user.setSystemRole(systemRole != null ? systemRole : "USER");
        user.setRoleLocked(true);
        boolean orgRoleChosen = orgRole != null && !orgRole.isBlank();
        user.setOrgRole(orgRoleChosen ? orgRole : null);
        // Org rolü yalnız yönetici SEÇTİYSE kilitlenir (2026-11-13 hata taraması): seçilmediyse kilitsiz kalır ve ilk girişte
        // AD'den türetilir (PO / MANAGER / BOLUM_BASKANI / TECH — LdapProvisioningService.applyOrgRole). Eskiden "rol yok"
        // da kilitleniyordu; AD'de PO olan kişi ilk girişte de PO olmuyor, PO onayı / org rolüne bağlı push grupları onu atlıyordu.
        user.setOrgRoleLocked(orgRoleChosen);
        applyTeams(user, teams);
        if (primaryTeamId != null && teams.contains(primaryTeamId)) user.setTeamId(primaryTeamId);
        user.setTeamLocked(true);
        user.setActive(true);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        AppUser saved = userRepo.save(user);
        if (teamSources != null) {
            teamSources.recordAll(saved.getId(), teams, com.sitemonitor.model.UserTeamSource.MANUAL,
                    "provision-ad", TeamMembershipSourceService.currentActor());
        }
        syncPoLeadership(saved);
        return saved;
    }

    /** AD öznitelik değerini (String ya da çok-değerli liste) ilk-değer String olarak okur. */
    private static String adStr(Map<String, Object> attrs, String key) {
        Object v = attrs == null ? null : attrs.get(key);
        if (v instanceof List<?> list) v = list.isEmpty() ? null : list.get(0);
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    /** Çoklu takımı YENİ kullanıcıya uygular: üyelik kümesini yazar, birincil = ilk eleman (form sırası). */
    private void applyTeams(AppUser user, LinkedHashSet<Long> teams) {
        user.setTeamIds(teams);
        user.setTeamId(teams.isEmpty() ? null : teams.iterator().next());
    }

    /**
     * Birincil takım seçimi (2026-09-29, A1-Y2): mevcut birincil küme içinde kaldıkça KORUNUR; yalnız kümeden
     * çıkarsa (ya da istemci açıkça {@code primaryTeamId} verirse) değişir. Eskiden "kümenin ilk elemanı" yazılıyordu
     * ve JSON'daki {@code team_ids} sırası Hibernate'in {@code HashSet} sırasıydı → yönetici yalnız görünen adı
     * düzeltse bile birincil takım kayabiliyordu (nav, kapsam kapısı, eskalasyon kontağı, denetim actorTeamId).
     * Açık birincil kümede değilse 400.
     */
    private static Long choosePrimary(Long current, Long requested, LinkedHashSet<Long> next) {
        if (next.isEmpty()) return null;
        if (requested != null) {
            if (!next.contains(requested)) {
                throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                        "Birincil takım seçili takımlardan biri olmalı.", "The primary team must be one of the selected teams."));
            }
            return requested;
        }
        if (current != null && next.contains(current)) return current;
        return next.iterator().next();
    }

    /** Gelen id koleksiyonunu sırayı koruyarak tekilleştirir (null'ları atar). */
    private LinkedHashSet<Long> normalizeTeams(Collection<Long> teamIds) {
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        if (teamIds != null) for (Long t : teamIds) if (t != null) set.add(t);
        return set;
    }

    /**
     * A PO (orgRole=PO) assigned to a team automatically becomes that team's leader,
     * but ONLY when the team has no (valid) leader yet — an existing, real leader is never
     * overwritten. A dangling leaderId (silinmiş kullanıcıya işaret eden) lidersiz sayılır,
     * böylece silinen PO yerine yeni eklenen PO otomatik lider atanır.
     * No-op when the user isn't a PO or has no team.
     */
    private void syncPoLeadership(AppUser user) {
        if (user == null || !"PO".equals(user.getOrgRole()) || user.getTeamId() == null) return;
        teamRepo.findById(user.getTeamId()).ifPresent(team -> {
            Long leaderId = team.getLeaderId();
            boolean leaderless = leaderId == null || !userRepo.existsById(leaderId);
            if (leaderless) {                        // gerçek (mevcut) lideri ezme
                team.setLeaderId(user.getId());
                team.setUpdatedAt(now());
                teamRepo.save(team);
            }
        });
    }

    /** Geriye uyum: birincil takım istenmedi → mevcut birincil korunur (bkz. {@link #choosePrimary}). */
    @Transactional
    public AppUser updateUser(Long id, String displayName, String email, String employeeId,
                               String systemRole, Collection<Long> teamIds, Boolean active, String orgRole) {
        return updateUser(id, displayName, email, employeeId, systemRole, teamIds, null, active, orgRole);
    }

    /**
     * Yönetici güncellemesi — {@code null} parametre = "dokunma" (kısmi güncelleme), her alan için.
     *
     * <ul>
     *   <li>{@code orgRole}: {@code null} → dokunma; BOŞ dize → temizle (2026-09-29, A1-Y1). Eskiden null "temizle"
     *       demekti; üye ekle/çıkar ve toplu aktif/pasif null geçtiği için kullanıcının org rolü SİLİNİP
     *       kilitleniyordu (push alıcısı NO_ORG_ROLE, PO süzgeci bozuk, LDAP düzeltemiyor).</li>
     *   <li>{@code teamIds}: {@code null} → dokunma; verilirse (boş dâhil) üyelik kümesi. Birincil takım
     *       {@link #choosePrimary} — kümede kaldıkça korunur, {@code primaryTeamId} açık istek.</li>
     *   <li>LDAP hesabında AD kaynaklı bir alan (görünen ad, e-posta, sicil) GERÇEKTEN değişirse alan kilitlenir
     *       ({@link LdapFieldLocks}; ürün kararı 2026-09-29) — LDAP girişi/eşitleme artık o alanı ezmez.</li>
     * </ul>
     */
    @Transactional
    public AppUser updateUser(Long id, String displayName, String email, String employeeId,
                               String systemRole, Collection<Long> teamIds, Long primaryTeamId,
                               Boolean active, String orgRole) {
        AppUser user = userRepo.findById(id).orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        // E-posta biçimi (2026-10-08) — hiçbir alan yazılmadan ÖNCE; yalnız DEĞİŞEN değer denetlenir (AD'den gelen ya
        // da saklı eski adres muaf, boş bugünkü gibi "dokunma").
        if (email != null && !email.isBlank() && !Objects.equals(email.trim(), bodyStr(user.getEmail()))) requireEmailFormat(email);
        boolean ldap = LdapFieldLocks.isLdapUser(user);
        // Boş/boşluk değer null'a indirgenir (bodyStr ile aynı sözleşme, 2026-09-30): düzenleme formu her kayıtta
        // display_name/employee_id'yi '' olarak yollar; '' ile null'ı "değişti" saymak LDAP kullanıcısında
        // dokunulmamış alanı kazara KİLİTLİYORDU (AD eşitlemesi o alanı bir daha yazmıyordu).
        if (displayName != null) {
            String next = bodyStr(displayName);
            if (!Objects.equals(next, bodyStr(user.getDisplayName()))) {
                user.setDisplayName(next);
                if (ldap) LdapFieldLocks.lock(user, LdapFieldLocks.DISPLAY_NAME);
            }
        }
        if (email != null && !email.isBlank() && !Objects.equals(email.trim(), bodyStr(user.getEmail()))) {
            user.setEmail(email.trim());
            if (ldap) LdapFieldLocks.lock(user, LdapFieldLocks.EMAIL);
        }
        if (employeeId != null) {
            String next = bodyStr(employeeId);
            if (!Objects.equals(next, bodyStr(user.getEmployeeId()))) {
                user.setEmployeeId(next);
                if (ldap) LdapFieldLocks.lock(user, LdapFieldLocks.EMPLOYEE_ID);
            }
        }
        boolean roleChanged = systemRole != null && !systemRole.equals(user.getSystemRole());
        if (roleChanged) {
            user.setSystemRole(systemRole);
            user.setRoleLocked(true);   // admin manuel değiştirdi → LDAP provisyonu bu rolü ezmesin
            // Rol değişikliği CANLI oturuma ulaşır (2026-10-22, hata avı AUTH-4; varsayılan karar): rol ve kapsam yalnız
            // girişte oturuma yazılır — ADMIN'den USER'a düşürülen global yönetici, çıkış yapana dek global yönetici
            // kalıyordu (SPA yoklaması oturumu hiç bitirmiyordu). Pasifleştirmeyle AYNI nöbetçi: sonraki istekte 401
            // "oturum düştü", yeni rolle yeniden giriş. Takım üyeliği değişikliği bunu yapmaz (/me kapsam tazelemesi).
            // Pasif hesapta yazılmaz: oturumu pasif kapısı zaten kesti; toplu pasifleştirmenin geri alma işareti korunur.
            if (Boolean.TRUE.equals(user.getActive())) user.setActiveSessionId(SESSION_TERMINATED_PREFIX + UUID.randomUUID());
        }
        // teamIds == null → takımlara dokunma (kısmi güncelleme); verilirse (boş dahil) üyeliği set et.
        if (teamIds != null) {
            LinkedHashSet<Long> next = normalizeTeams(teamIds);
            LinkedHashSet<Long> before = new LinkedHashSet<>(user.getTeamIds() == null ? java.util.Set.of() : user.getTeamIds());
            if (user.getTeamId() != null) before.add(user.getTeamId());
            // Üyelik GERÇEKTEN değiştiyse kilitle (role/orgRole ile aynı sözleşme): düzenleme formu her
            // kayıtta team_ids gönderir; aynı kümeyi yeniden yazmak manuel atama sayılmaz (2026-09-18).
            // Karşılaştırma birincili de içeren `before` ile (2026-09-29, A1-D6): üyelik satırı olmayan eski
            // birincil ("legacy_primary_only") aynı takımı içeren kayıtta yanlış "değişti" sayılıp kilit koyuyordu.
            boolean changed = !next.equals(before);
            Long primary = choosePrimary(user.getTeamId(), primaryTeamId, next);
            user.setTeamIds(next);
            user.setTeamId(primary);
            if (changed) user.setTeamLocked(true);   // admin manuel değiştirdi → LDAP takımları ezmesin
            if (changed && teamSources != null) {
                // Yeni eklenen üyelik MANUAL; çıkarılanın izi silinir. Değişmeyenlerin (ör. AD grubu) izi korunur.
                List<Long> added = next.stream().filter(t -> !before.contains(t)).toList();
                List<Long> removed = before.stream().filter(t -> !next.contains(t)).toList();
                teamSources.recordAll(id, added, com.sitemonitor.model.UserTeamSource.MANUAL,
                        "admin", TeamMembershipSourceService.currentActor());
                teamSources.forget(id, removed);
            }
        }
        boolean wasActive = Boolean.TRUE.equals(user.getActive());
        if (active != null) user.setActive(active);
        // Pasifleştirme (2026-10-02, kullanıcı kararı): kullanıcının her şeyi SUNUCU tarafında hemen biter. Tek-oturum
        // kaydına "Sonlandır" ile aynı TERMINATED sentinel'i yazılır — yeniden aktifleştirme ERİŞİMİ geri verir, oturumu
        // DEĞİL (canlı oturum her durumda yeniden giriş ister). İstemcinin aldığı sinyal yine "hesabınız pasif"tir:
        // AuthInterceptor pasif kapısını süpersede kontrolünden ÖNCE uygular.
        boolean deactivated = wasActive && Boolean.FALSE.equals(active);
        if (deactivated) user.setActiveSessionId(SESSION_TERMINATED_PREFIX + UUID.randomUUID());
        if (orgRole != null) {
            String newOrg = orgRole.isBlank() ? null : orgRole;
            if (!Objects.equals(newOrg, user.getOrgRole())) {
                user.setOrgRole(newOrg);
                user.setOrgRoleLocked(true);   // admin manuel değiştirdi → LDAP org rolünü ezmesin
            }
        }
        user.setUpdatedAt(now());
        AppUser saved = userRepo.save(user);
        UserContactSync.sync(contactRepo, saved);
        syncPoLeadership(saved);
        if (roleChanged) {
            evictActiveSessionCache(saved.getUsername());   // nöbetçi bu pod'da hemen etkisin (commit sonrası da)
            log.info("Kullanıcının sistem rolü değişti — canlı oturum sonlandırıldı (yeni rolle yeniden giriş): user={} role={}",
                    saved.getUsername(), saved.getSystemRole());
        }
        if (wasActive != Boolean.TRUE.equals(saved.getActive())) onActiveChanged(saved, deactivated);
        return saved;
    }

    /**
     * Aktiflik değişti (2026-10-02): bu pod'un önbellekleri hemen boşaltılır (pasif kapısı, süpersede, bildirim süzgeci).
     * Pasifleştirmede kullanıcının TÜM remember-me token'ları silinir — çerezle sessiz geri dönüş kalmaz. Canlı oturum bir
     * sonraki isteğinde (SPA ~15 sn'de bir yoklar) {@code AuthInterceptor} pasif kapısında kapanır.
     */
    private void onActiveChanged(AppUser u, boolean deactivated) {
        String key = normalizeUsername(u.getUsername());
        if (key != null) evictGateEntry(key, true);   // hemen + COMMIT sonrası (commit öncesi okuma eski bayrağı geri yazamaz)
        publishUserGate();
        if (inactiveRecipientGuard != null) inactiveRecipientGuard.evict();
        if (deactivated) {
            if (rememberMeService != null) rememberMeService.invalidateAllForUser(u.getUsername());
            log.info("Kullanıcı pasife alındı — tek-oturum kaydı sonlandırıldı, hatırlanan girişler silindi: user={}",
                    u.getUsername());
        } else {
            log.info("Kullanıcı yeniden aktifleştirildi — giriş açıldı (eski oturumlar geri gelmez): user={}", u.getUsername());
        }
    }

    /**
     * LDAP alan kilidini kaldırır (2026-09-29): alan bir sonraki LDAP girişinde / yeniden eşitlemede AD değerine
     * döner. Yalnız global yönetici çağırır (controller kapısı); geçersiz alan adı 400. Kilit yoksa no-op.
     * @return kilit VARDIYSA true
     */
    @Transactional
    public boolean unlockField(Long id, String field) {
        if (!LdapFieldLocks.isValid(field)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "Bilinmeyen AD alanı: ", "Unknown AD field: ") + field);
        }
        AppUser user = userRepo.findById(id).orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        boolean had = LdapFieldLocks.unlock(user, field);
        if (had) {
            user.setUpdatedAt(now());
            userRepo.save(user);
        }
        return had;
    }

    /** Admin kullanıcının rol-kilidini kaldırır → systemRole tekrar AD (LDAP) yönetimine döner
     *  (sonraki LDAP girişinde rol AD'den yeniden türetilir). */
    @Transactional
    public void unlockRole(Long id) {
        AppUser user = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        user.setRoleLocked(false);
        user.setUpdatedAt(now());
        userRepo.save(user);
    }

    /** Admin kullanıcının takım kilidini kaldırır → takım üyelikleri tekrar AD (LDAP) yönetimine döner
     *  (sonraki LDAP girişinde ScrumGroups/company'den yeniden çözülür). 2026-09-18. */
    @Transactional
    public void unlockTeams(Long id) {
        AppUser user = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        user.setTeamLocked(false);
        user.setUpdatedAt(now());
        userRepo.save(user);
    }

    /** Admin kullanıcının org-rol kilidini kaldırır → org_role tekrar AD (LDAP) yönetimine döner
     *  (sonraki LDAP girişinde seviyeden yeniden türetilir). */
    @Transactional
    public void unlockOrgRole(Long id) {
        AppUser user = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        user.setOrgRoleLocked(false);
        user.setUpdatedAt(now());
        userRepo.save(user);
    }

    /**
     * Applies the AD-mirrored profile fields (ad/soyad/ünvan/telefon/departman/seviye/
     * müdürlük/müdür sicili) from an admin create/update request body onto {@code u}.
     * Only keys actually present in the body are touched; blank values clear the field.
     * For LDAP users these are refreshed from AD on next login (same as displayName/email).
     */
    public void applyProfileFields(AppUser u, Map<String, Object> body) {
        applyProfileFields(u, body, true);
    }

    /**
     * @param sensitiveAllowed telefon yazılabilir mi — yalnız global yönetici telefonu GÖREBİLDİĞİ için (A2-D6 beyaz
     *                         listesi) onu yalnız o değiştirebilir; kapsamlı yazarın gövdesindeki {@code phone}
     *                         sessizce yok sayılır (görmediği alanı boşa çekmesin). Yeni kullanıcı oluşturmada true.
     * <p>LDAP hesabında GERÇEKTEN değişen her AD alanı kilitlenir ({@link LdapFieldLocks}); aynı değeri yeniden
     * göndermek (form her kayıtta tüm alanları yollar) kilit koymaz.
     */
    public void applyProfileFields(AppUser u, Map<String, Object> body, boolean sensitiveAllowed) {
        if (body == null) return;
        boolean ldap = LdapFieldLocks.isLdapUser(u);
        if (body.containsKey("first_name"))    set(u, ldap, LdapFieldLocks.FIRST_NAME, u.getFirstName(), bodyStr(body.get("first_name")), u::setFirstName);
        if (body.containsKey("last_name"))     set(u, ldap, LdapFieldLocks.LAST_NAME, u.getLastName(), bodyStr(body.get("last_name")), u::setLastName);
        if (body.containsKey("title"))         set(u, ldap, LdapFieldLocks.TITLE, u.getTitle(), bodyStr(body.get("title")), u::setTitle);
        if (body.containsKey("phone") && sensitiveAllowed)
                                               set(u, ldap, LdapFieldLocks.PHONE, u.getPhone(), bodyStr(body.get("phone")), u::setPhone);
        if (body.containsKey("department"))    set(u, ldap, LdapFieldLocks.DEPARTMENT, u.getDepartment(), bodyStr(body.get("department")), u::setDepartment);
        if (body.containsKey("company_level")) set(u, ldap, LdapFieldLocks.COMPANY_LEVEL, u.getCompanyLevel(), bodyStr(body.get("company_level")), u::setCompanyLevel);
        if (body.containsKey("mudurluk_name")) set(u, ldap, LdapFieldLocks.MUDURLUK, u.getMudurlukName(), bodyStr(body.get("mudurluk_name")), u::setMudurlukName);
        // manager_sicil YETKİLENDİRME girdisidir, sıradan bir profil alanı değil: computeViewTeamIds
        // ve computeManageTeamIds, LDAP kaynaklı ADMIN için ownPlusSubordinateTeamIds döndürüyor ve
        // subordinateTeamIds findByManagerId sonucundaki her astın TÜM teamIds'ini kapsama ekliyor.
        // Kapısız bırakıldığında kapsamlı müdür, yönetim kapsamındaki ÇOK TAKIMLI bir kullanıcıyı
        // {"manager_sicil":"<kendi sicili>"} ile kendine ast yapıp o kullanıcının DİĞER takımlarını
        // da görüş/yönetim kapsamına alabiliyordu (requireTeamScopedAdmin yalnız hedefin BİRİNCİL
        // takımına bakıyor). Yazma yalnız global yöneticide; değilse alan sessizce yok sayılır —
        // MonitoringController.customHeaders deseninin aynısı. LDAP senkronu bu yoldan geçmez,
        // kendi kaydını setManagerSicil/setManagerId ile doğrudan yazar.
        if (body.containsKey("manager_sicil")
                && com.sitemonitor.controller.SessionScope.isGlobalAdminInRequest()) {
            String sicil = bodyStr(body.get("manager_sicil"));
            if (!Objects.equals(sicil, u.getManagerSicil())) {
                u.setManagerSicil(sicil);
                // Elle girilen sicil DB'de bir kullanıcıya denk geliyorsa bağı da kur (Takım Müdürü sütunu ve
                // müdür-zinciri managerId'den yürür; eskiden yalnız metin yazılıyor, bağ LDAP girişine kalıyordu).
                // ManagerLookup: aynı sicilli iki kullanıcıda istisna (500) yerine BAĞLAMAZ; boşluk/harf duyarsız.
                u.setManagerId(sicil == null ? null
                        : ManagerLookup.resolve(userRepo, sicil, u.getId()).map(AppUser::getId).orElse(null));
                if (ldap) LdapFieldLocks.lock(u, LdapFieldLocks.MANAGER);
            }
        }
    }

    /**
     * Yönetici oluşturma / güncellemesinin AD-yansıtma profil alanları — KENDİ işleminde, satır TAZE okunarak (2026-10-23,
     * çok pod Sürüm 2a — MP-51). Eskiden {@code AdminController} {@code updateUser}'ın döndürdüğü (işlemi bitmiş, ayrık)
     * nesneye {@link #applyProfileFields} uygulayıp {@code userRepo.save} ile birleştiriyordu: arada başka bir istekte
     * (başka pod) yazılan yeni oturum kimliği, pasifleştirme ya da kilit o eski değerlerle geri yazılıyordu — kullanıcı
     * profil düzenlemesiyle yarışan girişte {@code /?session=expired}'e düşüyordu. Yönetilen varlık + {@code @DynamicUpdate}
     * → yalnız gerçekten değişen profil sütunları yazılır.
     *
     * @return güncel kullanıcı; kimlik boş → {@code null} (çağıran elindekini kullanır)
     * @throws NoSuchElementException kullanıcı arada silindiyse
     */
    @Transactional
    public AppUser applyProfileFieldsAndSave(Long id, Map<String, Object> body, boolean sensitiveAllowed) {
        if (id == null) return null;
        AppUser u = userRepo.findById(id).orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        applyProfileFields(u, body, sensitiveAllowed);
        return userRepo.save(u);   // yönetilen varlık: değişen sütun yoksa UPDATE de yok
    }

    /** Değer GERÇEKTEN değişiyorsa yazar; LDAP hesabında alanı kilitler. */
    private static void set(AppUser u, boolean ldap, String field, String current, String next,
                            java.util.function.Consumer<String> setter) {
        if (Objects.equals(current, next)) return;
        setter.accept(next);
        if (ldap) LdapFieldLocks.lock(u, field);
    }

    /** Parola işlemi yalnız YEREL hesapta (2026-09-29, A1-Y3): AD hesabının parolası uygulamada yönetilmez. */
    private static void requireLocalForPassword(AppUser user) {
        if (LdapFieldLocks.isLdapUser(user)) {
            throw new IllegalArgumentException(com.sitemonitor.util.Msg.t(
                    "AD hesabının parolası uygulamada yönetilmez; parola Active Directory'de değiştirilir.",
                    "This account signs in through Active Directory; its password is managed there, not in this application."));
        }
    }

    private static String bodyStr(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Yeni e-posta değeri (kullanıcı / takım) tek ve biçimce geçerli bir adres olmalı (2026-10-08, "doğrulanmadan alınan
     * veri"). Eskiden "ali@" ya da "a@b.com; c@d.com" kaydediliyor, alarm maili o alıcıda sessizce düşüyordu. Kural
     * {@link com.sitemonitor.util.EmailFormat} (bildirim gruplarıyla aynı gevşek desen). Çağıran yalnız YENİ/DEĞİŞEN değer
     * için çağırır; LDAP/AD'den gelen adresler denetlenmez.
     */
    private static void requireEmailFormat(String email) {
        if (!com.sitemonitor.util.EmailFormat.isValid(email)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("email", com.sitemonitor.util.Msg.t(
                    "E-posta adresi geçersiz. Tek bir adres girin (ör. ad.soyad@ornek.com); birden çok adres ya da boşluk kabul edilmez.",
                    "The e-mail address is invalid. Enter a single address (e.g. name.surname@example.com); multiple addresses or spaces aren’t accepted."));
        }
    }

    /**
     * Başında / sonunda boşluk olan parola REDDEDİLİR (2026-10-22, hata avı AUTH-7 — "kaydederken reddet" varyantı): giriş
     * ucu parolayı kırpar ({@code strip}), yani "gizli1 " olarak kaydedilen parola hiçbir zaman eşleşmez ve kullanıcı
     * kilit merdivenine düşerdi. Girişteki kırpma değişmez (klavyesi sona boşluk ekleyen kullanıcılar dışarıda kalmasın).
     */
    private static void requireNoEdgeWhitespace(String rawPassword) {
        if (rawPassword != null && !rawPassword.equals(rawPassword.strip())) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("password", com.sitemonitor.util.Msg.t(
                    "Parola boşlukla başlayamaz ya da bitemez: giriş ekranı baştaki ve sondaki boşlukları siler, böyle bir parolayla giriş yapılamaz. Boşlukları kaldırıp tekrar deneyin.",
                    "The password can't start or end with a space: the sign-in page removes leading and trailing spaces, so such a password could never be used. Remove the spaces and try again."));
        }
    }

    @Transactional
    public void changePassword(Long id, String rawPassword) {
        if (rawPassword == null || rawPassword.length() < passwordMinLength) {
            throw new IllegalArgumentException("Password too short (min " + passwordMinLength + " chars)");
        }
        if (rawPassword.length() > passwordMaxLength) {
            throw new IllegalArgumentException("Password too long (max " + passwordMaxLength + " chars)");
        }
        requireNoEdgeWhitespace(rawPassword);   // 2026-10-22, hata avı AUTH-7: giriş parolayı kırpar
        AppUser user = userRepo.findById(id)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        // LDAP satırına yerel hash yazılmaz: eskiden geçici parola "mevcut parola" diye girilip yerel parola
        // konabiliyor, LDAP kapatıldığında AD dışı bir kimlik yolu açılıyordu (A1-Y3).
        requireLocalForPassword(user);

        // History check: the new raw password must not collide with the current
        // hash or any of the most recent (historyCount - 1) archived hashes.
        List<String> recentHashes = new ArrayList<>();
        if (user.getPasswordHash() != null) recentHashes.add(user.getPasswordHash());
        passwordHistoryRepo.findByUserIdOrderByCreatedAtDesc(id).stream()
                .limit(Math.max(0, passwordHistoryCount - 1))
                .map(PasswordHistory::getPasswordHash)
                .forEach(recentHashes::add);
        for (String oldHash : recentHashes) {
            if (oldHash != null && PASSWORD_ENCODER.matches(rawPassword, oldHash)) {
                throw new IllegalArgumentException("Password recently used");
            }
        }

        // Archive the outgoing hash before overwriting it so the next change
        // can compare against it.
        if (user.getPasswordHash() != null) {
            PasswordHistory hist = new PasswordHistory();
            hist.setUserId(id);
            hist.setPasswordHash(user.getPasswordHash());
            passwordHistoryRepo.save(hist);
        }

        user.setPasswordHash(PASSWORD_ENCODER.encode(rawPassword));
        user.setUpdatedAt(now());
        if (Boolean.TRUE.equals(user.getMustChangePassword())) {
            user.setMustChangePassword(false);   // any successful change clears the forced flag
        }
        if (user.getTempPasswordExpiresAt() != null) {
            user.setTempPasswordExpiresAt(null); // the new password is permanent
        }
        userRepo.save(user);

        // Prune anything older than (historyCount - 1) since the current
        // password on the AppUser row already counts as the Nth entry.
        int keep = Math.max(0, passwordHistoryCount - 1);
        List<PasswordHistory> all = passwordHistoryRepo.findByUserIdOrderByCreatedAtDesc(id);
        if (all.size() > keep) {
            passwordHistoryRepo.deleteAll(all.subList(keep, all.size()));
        }
    }

    /**
     * Step-up password change: requires the calling admin to re-prove they know
     * their own password before the target user's password is rewritten.
     * Prevents a stolen admin session from being weaponised into account
     * takeover of other accounts.
     */
    @Transactional
    public void changePassword(Long targetUserId, String newPassword,
                               String adminUsername, String adminCurrentPassword) {
        if (adminUsername == null || adminCurrentPassword == null || adminCurrentPassword.isBlank()) {
            throw new SecurityException("Invalid admin password");
        }
        boolean adminVerified = userRepo.findByUsernameAndActiveTrue(adminUsername)
                .filter(u -> PASSWORD_ENCODER.matches(adminCurrentPassword, u.getPasswordHash()))
                .isPresent();
        if (!adminVerified) {
            throw new SecurityException("Invalid admin password");
        }
        changePassword(targetUserId, newPassword);
    }

    /**
     * Admin auto-reset: verifies the admin's own password, generates a
     * temporary password for the target user, sets mustChangePassword=true,
     * and returns the plaintext temp password so the controller can email
     * it. The plaintext is NEVER persisted or logged here.
     */
    @Transactional
    public String adminAutoResetPassword(Long targetUserId, String adminUsername, String adminCurrentPassword) {
        if (adminUsername == null || adminCurrentPassword == null || adminCurrentPassword.isBlank()) {
            throw new SecurityException("Invalid admin password");
        }
        boolean adminVerified = userRepo.findByUsernameAndActiveTrue(adminUsername)
                .filter(u -> PASSWORD_ENCODER.matches(adminCurrentPassword, u.getPasswordHash()))
                .isPresent();
        if (!adminVerified) {
            throw new SecurityException("Invalid admin password");
        }

        AppUser target = userRepo.findById(targetUserId)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + targetUserId));
        // AD hesabına geçici parola yazılmaz (A1-Y3): 24 saat sonra AD girişi TEMP_PASSWORD_EXPIRED ile
        // reddediliyor, o arada must_change_password tüm /api/** isteklerini 403'e düşürüyordu.
        requireLocalForPassword(target);
        if (target.getEmail() == null || target.getEmail().isBlank()) {
            throw new IllegalArgumentException("User has no email address");
        }

        // Archive the outgoing hash so the user cannot pick it again later.
        if (target.getPasswordHash() != null) {
            PasswordHistory hist = new PasswordHistory();
            hist.setUserId(targetUserId);
            hist.setPasswordHash(target.getPasswordHash());
            passwordHistoryRepo.save(hist);
        }

        String tempPwd = com.sitemonitor.util.PasswordGenerator.generate();
        target.setPasswordHash(PASSWORD_ENCODER.encode(tempPwd));
        target.setMustChangePassword(true);
        target.setTempPasswordExpiresAt(ISO.format(Instant.now().plus(Duration.ofHours(24))));
        target.setUpdatedAt(now());
        userRepo.save(target);

        // Prune archived hashes beyond the policy keep window.
        int keep = Math.max(0, passwordHistoryCount - 1);
        List<PasswordHistory> all = passwordHistoryRepo.findByUserIdOrderByCreatedAtDesc(targetUserId);
        if (all.size() > keep) {
            passwordHistoryRepo.deleteAll(all.subList(keep, all.size()));
        }

        return tempPwd;
    }

    /**
     * Silme sırasında temizlenen bağlar — {@code USER_DELETE} denetim kaydının ayrıntısına yazılır (2026-09-29, A1-D3;
     * 2026-11-26 H paketi B5: eskiden denetime hiç yazılmıyordu). {@code deactivatedContacts} = kullanıcıya bağlı olduğu için
     * pasife alınan eskalasyon kişileri (H paketi B1).
     */
    public record DeleteImpact(int leaderOfTeams, int managerOfTeams, int subordinates,
                               List<DeactivatedContact> deactivatedContacts) {
        public DeleteImpact(int leaderOfTeams, int managerOfTeams, int subordinates) {
            this(leaderOfTeams, managerOfTeams, subordinates, List.of());
        }
        public DeleteImpact {
            deactivatedContacts = deactivatedContacts == null ? List.of() : List.copyOf(deactivatedContacts);
        }
    }

    /** Silinen kullanıcı yüzünden pasife alınan kişi — denetim için (ad, takım, önceki etkinlik). */
    public record DeactivatedContact(Long id, String name, Long teamId, boolean wasActive) {}

    @Transactional
    public DeleteImpact deleteUser(Long id) {
        // Eskalasyon kişileri (H paketi B1, 2026-11-26): kullanıcıya bağlı kişiler AYNI işlemde pasife alınır ve nedeni
        // ('USER_DELETED') yazılır. Eskiden kişi etkin kalıyor, kullanıcının eski adresine alarm gitmeye devam ediyordu
        // (pasif kullanıcı süzgeci yalnız VAR OLAN pasif kullanıcıyı tanır). Önce okunur (denetim adları), sonra kişi başına
        // hedefli KOŞULLU UPDATE: bu arada başka kullanıcıya bağlanan kişiye yazılmaz. Kullanıcı satırı silinmeden ÖNCE —
        // kişi listesi bağı (user_id) korur, arayüz "Kullanıcı silindi" rozetini oradan gösterir.
        List<DeactivatedContact> deactivated = new ArrayList<>();
        if (id != null) {
            List<EscalationContact> linked = contactRepo.findByUserId(id);
            if (linked != null) {
                for (EscalationContact c : linked) {
                    if (c == null || c.getId() == null) continue;
                    int n = contactRepo.deactivateForDeletedUser(c.getId(), id, EscalationContact.DEACTIVATED_USER_DELETED);
                    if (n > 0) deactivated.add(new DeactivatedContact(c.getId(), c.getName(), c.getTeamId(),
                            !Boolean.FALSE.equals(c.getActive())));
                }
            }
        }
        // Bu kullanıcı bir takımın lideriyse, silmeden önce o takım(lar)ın liderliğini boşalt.
        // Aksi halde leaderId dangling (silinmiş id) kalır → UI "lider atanmadı" gösterir ama
        // yeni eklenen PO otomatik lider atanmaz (syncPoLeadership null kontrolü geçemez).
        int leaders = 0;
        for (Team t : teamRepo.findByLeaderId(id)) {
            t.setLeaderId(null);
            t.setUpdatedAt(now());
            teamRepo.save(t);
            leaders++;
        }
        // Elle atanmış takım müdürüyse kolon boşalır (A1-D3): dangling manager_id ile Takım Yönetimi sessizce
        // türetilene düşüyor, "(elle)" kayboluyor ama kolon dolu kalıyordu.
        int managed = 0;
        for (Team t : teamRepo.findByManagerId(id)) {
            t.setManagerId(null);
            t.setUpdatedAt(now());
            teamRepo.save(t);
            managed++;
        }
        // Astların bağı: manager_id her zaman sicille tutarlı YA DA null (LDAP sözleşmesi). Sicil metni kalır —
        // AD'deki müdürü hâlâ tarif eder; LDAP astı bir sonraki girişte yeniden bağlanır, yerel astta bilgi olarak durur.
        int subs = 0;
        for (AppUser s : userRepo.findByManagerId(id)) {
            s.setManagerId(null);
            s.setUpdatedAt(now());
            userRepo.save(s);
            subs++;
        }
        userRepo.deleteById(id);
        if (teamSources != null) teamSources.forgetUser(id);   // üyelik kaynak izleri öksüz kalmasın
        if (alertForwards != null) alertForwards.removeUser(id);   // alarm iletimlerinin seçilen üye listelerinden çıkar
        if (onCallRoutines != null) onCallRoutines.deleteUser(id);   // nöbet rutini devralmaları (işlem sonrası, kendi işleminde)
        if (reminderService != null) reminderService.deleteUser(id);   // kişisel hatırlatmalar + sorumluluk (işlem sonrası)
        // Alıcı süzgeci işlem SONRASI boşaltılır: AdminController.deleteUser → forgetUserCaches (commit'ten sonra; işlem
        // içinde boşaltılsa yarışan bir yükleme commit öncesi durumu saklayabilirdi).
        return new DeleteImpact(leaders, managed, subs, deactivated);
    }

    // ── Progressive lockout ───────────────────────────────────────────────────

    /** Returns current lockout state without modifying anything. */
    public LockoutStatus checkLockout(String username) {
        return userRepo.findByUsername(username).map(u -> {
            if (Boolean.TRUE.equals(u.getPermanentLock()))
                return new LockoutStatus(true, 0);
            if (u.getLockoutUntil() != null) {
                // Kalan süre bilinmeyen adın kilidiyle AYNI hesaptan (LockoutLadder); bozuk damga = dolmuş.
                long remaining = com.sitemonitor.service.lockout.LockoutLadder.remainingSeconds(
                        u.getLockoutUntil(), lockoutClock.instant());
                if (remaining > 0) return new LockoutStatus(false, remaining);
                // Lockout expired — clear it. HEDEFLİ, koşullu UPDATE (2026-10-23, çok pod Sürüm 2a — MP-51): bu yol işlem
                // dışında okunan satırı save() ile birleştiriyordu (giriş yolunda, kilit dolduğu an) — araya giren
                // pasifleştirme / yönetici kilidi / tercih kaydı geri alınıyordu. Yalnız lockout_until, yalnız okunan değer
                // hâlâ duruyorsa (araya yeni kilit girdiyse dokunulmaz).
                String seen = u.getLockoutUntil();
                u.setLockoutUntil(null);
                if (u.getId() != null) userRepo.clearExpiredLockout(u.getId(), seen);
            }
            return new LockoutStatus(false, 0);
        }).orElse(new LockoutStatus(false, 0));
    }

    /**
     * Called when BRUTE_FORCE is detected for this username.
     * Escalates the lockout level and persists it.
     * Level 1→30s, 2→2min, 3→10min, 4→30min, 5+→30min again (last level REPEATS).
     *
     * <p><b>Kalıcı kilit YOK</b> (kullanıcı kararı 2026-09-26, prod kapısı O-2): eskiden 5. ihlal hesabı kalıcı
     * kilitliyordu ve yalnız yönetici açabiliyordu. Parola gerektirmediği için kimliksiz bir saldırgan tahmin
     * edilebilir kullanıcı adlarını (açılış yöneticisi dâhil) ~12 istekle kalıcı kilitleyip hizmet dışı
     * bırakabiliyordu. Artık son kademenin süresi her yeni ihlalde yinelenir: kaba kuvvet yine 30 dakikada
     * bir denemeye iner, hesap kendiliğinden açılır. Yöneticinin elle kilidi ({@code permanentLock}) aynen kalır.
     */
    @Transactional
    public LockoutStatus applyProgressiveLockout(String username) {
        return userRepo.findByUsername(username).map(u -> {
            // Son kademeden sonra son süre yinelenir (kalıcı kilide yükseltme yok). Hesap bilinmeyen adın kilidiyle
            // AYNI merdivenden (LockoutLadder) — iki yol ayrışırsa kilit yanıtı hesabın varlığını ele verir.
            var ladder = lockoutLadder();
            var step = ladder.escalate(u.getFailedBlockCount(), lockoutClock.instant());
            u.setFailedBlockCount(step.level());
            u.setUpdatedAt(now());
            u.setLastLockoutAt(step.lockedAt());
            u.setLockoutUntil(step.lockoutUntil());
            userRepo.save(u);
            log.warn("Account locked level={}/{} for {}s: user='{}'", step.level(), ladder.levels(), step.seconds(), username);
            return new LockoutStatus(false, step.seconds());
        }).orElse(new LockoutStatus(false, 0));
    }

    /** Admin action: remove all locks and reset escalation counter. */
    @Transactional
    public void unlockUser(Long id) {
        AppUser u = userRepo.findById(id).orElseThrow(() -> new NoSuchElementException("User not found: " + id));
        u.setPermanentLock(false);
        u.setLockoutUntil(null);
        u.setFailedBlockCount(0);
        u.setLastLockoutAt(null);
        u.setUpdatedAt(now());
        userRepo.save(u);
        log.info("Account unlocked by admin: user='{}'", u.getUsername());
    }

    /** Called on successful login to reset the escalation state. */
    @Transactional
    public void clearLockoutOnSuccess(String username) {
        userRepo.findByUsername(username).ifPresent(u -> {
            boolean changed = u.getLockoutUntil() != null
                    || (u.getFailedBlockCount() != null && u.getFailedBlockCount() > 0)
                    || u.getLastLockoutAt() != null;
            u.setLockoutUntil(null);
            u.setFailedBlockCount(0);
            u.setLastLockoutAt(null);
            if (changed) { u.setUpdatedAt(now()); userRepo.save(u); }
        });
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String now() {
        return ISO.format(Instant.now());
    }
}
