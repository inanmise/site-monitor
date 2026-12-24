package com.sitemonitor.config;

import com.sitemonitor.controller.AuthController;
import com.sitemonitor.model.AppUser;
import com.sitemonitor.service.AuditService;
import com.sitemonitor.service.RememberMeService;
import com.sitemonitor.service.UserService;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    private static final Set<String> PUBLIC = Set.of(
            "/api/login", "/api/logout",
            // Haftalık rapor e-posta onayı — PO login'siz, token ile onaylar/iade eder (token = yetki).
            "/api/weekly-reports/approve-link",
            "/api/weekly-reports/approve-link/confirm",
            "/api/weekly-reports/approve-link/reject",
            // Teknik hata raporu PO onayı — e-posta bağlantısı (2026-10-17, S6): belirteç = yetki, aynı desen.
            "/api/tech-error-reports/approve-link",
            "/api/tech-error-reports/approve-link/confirm",
            "/api/tech-error-reports/approve-link/reject",
            // Branding (beyaz etiket) — login sayfası auth ÖNCESİ logo/başlık/renk okur; hassas veri yok.
            "/api/branding",
            // Giriş sayfası istatistikleri — yalnız kuruluş geneli TOPLAM sayılar (izleme, 24 sa koşum/alarm, takım,
            // aktif/çevrimiçi kullanıcı, erişilebilirlik %); ad/alan adı/takım adı/ayrıntı yok (2026-10-04, PublicStatsController).
            "/api/public-stats",
            // Login "sorun bildir" — kullanıcı giremediği için auth'suz; IP rate-limit + uzunluk sınırı içeride.
            "/api/login-help",
            // ErrorBoundary otomatik çökme bildirimi — çökme login öncesi de olabilir; oturum varsa
            // kullanıcı adı içeride okunur. IP rate-limit + uzunluk sınırı içeride.
            "/api/client-error-report",
            // Sistem Bakım Modu (2026-10-02): giriş sayfası bakım kartını oturumsuz okur — yalnız durum, pencere saatleri,
            // TR/EN mesaj ve iletişim; kimlik/IP/sayaç YOK (SystemMaintenanceService.publicStatus).
            "/api/public/system-maintenance",
            // Giriş Yöntemleri / kodla giriş (2026-10-02): giriş sayfası hangi yöntemlerin açık olduğunu oturumsuz okur
            // (yalnız yapılandırma — kişi bilgisi yok); kod isteği ve doğrulaması oturum KURMADAN önce çağrılır. Oran
            // sınırları ve tek kullanımlık kod kuralları LoginOtpService'te; gövdeler RequestLoggingFilter'da loglanmaz.
            "/api/public/login-methods",
            "/api/login/otp/request",
            "/api/login/otp/verify",
            // Veritabanı sağlık kontrolü (2026-10-08): dış izleyici oturumsuz çağırır — yalnız durum / süre / sayı; sunucu
            // adı, veritabanı adı, hata metni YOK. Sonuç 5 sn önbellekli, kontrol 4 sn sınırlı (DatabaseHealthService).
            "/api/public/health/db",
            // Kendi kendini izleme (2026-10-11): dış izleyici oturumsuz okur — yalnız genel durum + kontrol anahtarları ve
            // anları (sayı, ad, adres, hata metni YOK); durum tablosundan okunur, istek başına yoklama koşmaz.
            "/api/public/health/watchdog",
            // Merkezi izleme alarm akışı (2026-10-30, kullanıcı kararı: belirteç YOK): kurum içi izleme ekibi her dakika
            // oturumsuz çeker. Kapalıyken 404; IP izin listesi, kümede ortak oran sınırı ve her çağrının günlüğü
            // AlarmFeedController'da (çağrı günlüğü + denetim).
            "/api/public/alarm-feed",
            // Herkese açık SSL / TLS / PQC denetleyicisi (/check sayfası): yalnız public adlar, port 443, doğrulanan IP'ye
            // sabit bağlantı, IP başına oran sınırı ve pod başına eşzamanlılık tavanı PublicTlsCheckController'da;
            // hiçbir şey yazılmaz. Kapalıyken 404.
            "/api/public/tls-check",
            "/api/public/tls-check/config",
            // /check sayfasının kurum geneli kuantum geçişi özeti (2026-12-12): YALNIZ sayılar (seviye sayımları, son tarih);
            // alan adı / takım / CA yok. Bellekli, istek başına sorgu ve dış bağlantı yok; kapalıyken 404
            // (PublicPqcSummaryController, ayar site.monitor.public-check.pqc-summary).
            "/api/public/pqc-summary");

    /**
     * Nabız sinyali (2026-11-26): zamanlanmış işler oturumsuz {@code POST /api/public/heartbeat/<genel kimlik>[/start|/fail|/success]}
     * gönderir — yetki = {@code X-Heartbeat-Key} başlığı (HeartbeatIngestService: sabit zamanlı doğrulama, küme çapında oran
     * sınırları, gövde ≤ 8 KiB). Karar NORMALİZE yolla verilir (BK1): kalan kısım tam olarak bu desene uymalı — {@code ;x}
     * matris içeriği yönlendiricinin kırptığı yoldan önce zaten atılmıştır; HAM adreste kodlanmış ayraç ({@code %2F},
     * {@code %5C}) varsa yol açık sayılmaz (normalize yolda {@code hb_x%2Fy} → {@code hb_x/y} harf soneki gibi görünür;
     * korumalı kalır, 401 — {@link #isHeartbeatPath(String, String)}). Sinyal soneki HARF DİZİSİDİR (en çok 16): soneki tanıyan tek yer denetleyicidir — büyük /
     * küçük harf duyarsız (/FAIL = /fail), bilinmeyen sonek 404 {@code HEARTBEAT_UNKNOWN_SIGNAL}. Eskiden yalnız küçük harfli
     * üç sonek açıktı; /FAIL ya da yazım hatası oturum hatasıyla (401) dönüyor, iş anahtarı yanlış sanıyordu (inceleme
     * 2026-12-03). Bu önekte başka uç yoktur (HeartbeatPingController yalnız POST eşler, öteki yöntemler 405).
     */
    static final String HEARTBEAT_PREFIX = "/api/public/heartbeat/";
    private static final java.util.regex.Pattern HEARTBEAT_REST =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_]{3,40}(/[A-Za-z]{1,16})?$");

    /** Normalize yol genel nabız ucu mu (ön ek + tam desen; uzunluk desenden önce sınırlı). */
    static boolean isHeartbeatPath(String path) {
        if (path == null || !path.startsWith(HEARTBEAT_PREFIX)) return false;
        String rest = path.substring(HEARTBEAT_PREFIX.length());
        return rest.length() <= 57 && HEARTBEAT_REST.matcher(rest).matches();
    }

    /**
     * {@link #isHeartbeatPath(String)} + ham adreste kodlanmış ayraç yok. Ham adres yalnız yüzde dizisi için taranır
     * (doğrusal, uzunluk sınırlı — normalize yol 57 karakteri zaten geçemez).
     */
    static boolean isHeartbeatPath(String path, String rawUri) {
        return isHeartbeatPath(path) && !encodedSeparator(rawUri);
    }

    private static boolean encodedSeparator(String raw) {
        if (raw == null) return false;
        int n = Math.min(raw.length(), 512);
        for (int i = 0; i + 2 < n; i++) {
            if (raw.charAt(i) != '%') continue;
            char a = raw.charAt(i + 1), b = Character.toLowerCase(raw.charAt(i + 2));
            if ((a == '2' && b == 'f') || (a == '5' && b == 'c')) return true;
        }
        // 512 karakterden uzun ham adres nabız yolu olamaz (normalize kalan ≤ 57) — yine de açık sayma
        return raw.length() > 512;
    }

    /** Endpoints a user with mustChangePassword=true is still allowed to call. */
    private static final Set<String> FORCED_CHANGE_WHITELIST = Set.of(
            "/api/me",
            "/api/me/change-password",
            "/api/logout",
            "/api/login"
    );

    private final ObjectMapper mapper = new ObjectMapper();

    private final RememberMeService rememberMeService;
    private final UserService userService;
    private final AuthController authController;
    // IP çözümü AuditService üzerinden yapılır (ClientIpResolver'ı AYRICA enjekte ETME):
    // interceptor bir @Component olduğu için her @WebMvcTest diliminde kuruluyor ve dilimler
    // yalnız UserService/AuthController/AuditService'i mock'luyor — yeni bir bean eklemek
    // ~30 controller testinin bağlamını "No qualifying bean" ile düşürüyordu.
    private final AuditService auditService;

    /** Sessiz reauth için audit ikizlenme kalkanı: username → son yazma anı (ms). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> reauthAuditAtMs =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long REAUTH_AUDIT_DEBOUNCE_MS = 30_000;
    private static final int REAUTH_MAP_MAX = 10_000;   // sert üst sınır (UserService.SESSION_MAP_MAX deseni)

    /**
     * Pasif hesap "mezar taşı" (2026-10-02, kullanıcı kararı). Pasife alınan kullanıcının canlı oturumu KİMLİKSİZLEŞTİRİLİR:
     * tüm öznitelikleri (authenticated, username, userId, rol, kapsam…) silinir, yerine yalnız bu iki öznitelik konur ve
     * oturum ömrü {@link #INACTIVE_TOMBSTONE_TTL_SECONDS}'e iner. Oturum artık hiçbir işe yetkili değildir.
     *
     * <p>Neden {@code invalidate()} değil: SPA aynı anda birkaç istek atar ve birden çok sekme aynı çerezi paylaşır. Oturum
     * yok edilseydi ilk istek "hesabınız pasif" alır, aynı anda uçuştaki diğer istekler ve öteki sekmeler OTURUMSUZ genel
     * 401'e düşüp "oturum süresi doldu" sayfasına yönlenirdi. Mezar taşı oturum deposunda (prod: JDBC → tüm pod'lar)
     * durduğu için aynı çerezle gelen HER istek aynı sinyali alır. Giriş ({@code /api/login}) ve çıkış eski oturumu yok eder.
     */
    public static final String ATTR_INACTIVE = "accountInactive";
    public static final String ATTR_INACTIVE_USER = "accountInactiveUser";
    /** Hatırlanan girişle kurulan oturumun, kurulduğu çerez belirtecinin özeti (SHA-256, ham değer değil). Eşzamanlı
     *  istek yarışında aynı çerezin kurduğu kardeş oturumu tanımak için ({@link #adoptRememberedSession}). */
    public static final String ATTR_REMEMBER_HASH = "rememberHash";
    /** Sürgülü hatırlama (2026-12-11): bu oturumda hatırlama süresinin en son uzatıldığı an (epoch ms, JDK Long). */
    public static final String ATTR_REMEMBER_SLID_AT = "rememberSlidAt";
    /** Canlı oturumda hatırlama süresi en çok bu aralıkla uzatılır (istek başına veritabanı yazımı olmasın). */
    public static final long REMEMBER_SLIDE_INTERVAL_MS = 3_600_000L;

    @org.springframework.beans.factory.annotation.Value("${server.servlet.session.cookie.secure:false}")
    private boolean rememberCookieSecure;
    static final int INACTIVE_TOMBSTONE_TTL_SECONDS = 15 * 60;

    /** Pasif kesim denetim ikizlenme kalkanı (eşzamanlı istekler aynı oturumu birlikte keser): anahtar → son yazma (ms). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> inactiveAuditAtMs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Sistem Bakım Modu "mezar taşı" (2026-10-02, kullanıcı kararı) — pasif hesap deseninin AYNISI: bakım başlayınca global
     * yönetici olmayan kullanıcının canlı oturumu kimliksizleştirilir, yerine yalnız bu iki öznitelik kalır. Aynı çerezle
     * gelen her istek (öteki sekmeler, uçuştaki istekler, öteki pod'lar — JDBC deposu) aynı {@code MAINTENANCE} sinyalini
     * alır; bakım bitince mezar taşı kapatılır ve istek oturumsuz sayılır (yeniden giriş).
     */
    public static final String ATTR_MAINTENANCE = "systemMaintenance";
    public static final String ATTR_MAINTENANCE_USER = "systemMaintenanceUser";

    /**
     * Kullanıcı adı ön eki "mezar taşı" (2026-10-21, kullanıcı isteği: "yalnız N ile başlayan kullanıcıya login izni") —
     * pasif hesap deseninin AYNISI: kural açılınca (ya da ön ek listesi değişince) kurala uymayan kullanıcının canlı oturumu
     * kimliksizleştirilir, yerine yalnız bu iki öznitelik kalır; aynı çerezle gelen her istek (öteki sekmeler, uçuştaki
     * istekler, öteki pod'lar — JDBC deposu) aynı {@code USERNAME_PREFIX_NOT_ALLOWED} sinyalini alır. {@code invalidate()}
     * DEĞİL (bkz. {@link #ATTR_INACTIVE}). Mezar taşı VAR OLDUĞU SÜRECE sinyal tekrarlanır — pod'un (≤ 10 sn bayat) kural
     * durumuna bakılmaz (inceleme 2026-10-21); yeniden giriş oturumu yeniler. Kullanıcı adı özniteliği yalnız iz içindir.
     */
    public static final String ATTR_USERNAME_PREFIX = "usernamePrefixDenied";
    public static final String ATTR_USERNAME_PREFIX_USER = "usernamePrefixDeniedUser";

    /**
     * Kullanıcı adı ön eki politikası — İSTEĞE BAĞLI (bakım servisiyle aynı gerekçe: dilim testlerinin bağlamı büyümesin).
     * Yoksa kapı hiç çalışmaz. Karar bellek içi ayarlardan (veritabanı yok); okuma hatası kapıyı AÇIK bırakır.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy usernamePrefix;

    /** Test kancası. */
    void setUsernamePrefix(com.sitemonitor.service.loginpolicy.UsernamePrefixPolicy p) { this.usernamePrefix = p; }

    /** Bu ad kurala UYMUYOR mu (servis yok / okunamaz → hayır). */
    private boolean prefixDenied(String username) {
        try {
            return usernamePrefix != null && !usernamePrefix.allows(username);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Bakım durumu — İSTEĞE BAĞLI bağımlılık (yapıcıya EKLENMEZ): interceptor her {@code @WebMvcTest} diliminde kuruluyor ve
     * dilimler servisleri yüklemiyor; zorunlu bağımlılık ~30 controller testinin bağlamını düşürürdü (IP çözümü notuyla aynı
     * gerekçe). Yoksa (dilim/birim test) kapı hiç çalışmaz → davranış bugünküyle birebir.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.SystemMaintenanceService systemMaintenance;

    /** Test kancası. */
    void setSystemMaintenance(com.sitemonitor.service.SystemMaintenanceService s) { this.systemMaintenance = s; }

    /**
     * 7/24 izleme ekibi operatör bayrağı (2026-10-04) — İSTEĞE BAĞLI (bakım servisiyle aynı gerekçe: dilim testlerinin
     * bağlamı büyümesin). Her geçerli istekte oturum öznitelikleri ≤ 30 sn'lik önbellekle eşitlenir: takım listeden
     * çıkarılınca ya da kullanıcı takımdan ayrılınca operatörlük yeniden giriş BEKLEMEDEN kalkar. Yoksa hiçbir şey olmaz.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.noc.NocOperatorService nocOperators;

    /** Test kancası. */
    void setNocOperators(com.sitemonitor.service.noc.NocOperatorService s) { this.nocOperators = s; }

    /**
     * AD hesap durumu (H paketi B4, 2026-11-26) — İSTEĞE BAĞLI (dilim testleri). Yalnız beni-hatırla çereziyle oturum KURULURKEN
     * sorulur (her istekte değil); yerel hesaplar sorulmaz. Yoksa bugünkü davranış birebir.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.AdAccountStatusService adAccountStatus;

    /** Test kancası. */
    void setAdAccountStatus(com.sitemonitor.service.AdAccountStatusService s) { this.adAccountStatus = s; }

    private void syncNocOperator(HttpSession session) {
        try {
            if (nocOperators != null) nocOperators.sync(session);
        } catch (Exception e) {
            // Kapalı düşer: bayrak yazılamadıysa önceki değer kalır; okuma hatası bir isteği asla düşürmez.
        }
        syncTeamGrants(session);
    }

    /**
     * Takım erişim paylaşımı (2026-10-12) — 7/24 bayrağıyla AYNI yerde ve AYNI kuralla: her geçerli istekte ≤ 30 sn'lik
     * önbellekten oturuma yazılır (yalnız değiştiyse); paylaşım kaldırılınca yeniden giriş beklemeden düşer. İsteğe bağlı.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.service.access.TeamAccessGrantService teamGrants;

    /** Test kancası. */
    void setTeamGrants(com.sitemonitor.service.access.TeamAccessGrantService s) { this.teamGrants = s; }

    private void syncTeamGrants(HttpSession session) {
        try {
            if (teamGrants != null) teamGrants.sync(session);
        } catch (Exception e) {
            // Kapalı düşer: önceki değer kalır; okuma hatası isteği düşürmez.
        }
    }

    private boolean maintenanceActive() {
        try {
            return systemMaintenance != null && systemMaintenance.isActive();
        } catch (Exception e) {
            return false;   // fail-open: bakım durumu okunamıyorsa kimse dışarıda kalmaz
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        // BK1 (2026-09-27): karar HAM getRequestURI() ile DEĞİL, yönlendiricinin gördüğü NORMALİZE yolla
        // verilir. Ham yolda "/api;x/certificates" "/api/" ile başlamıyordu → kapı erken true dönüyordu,
        // DispatcherServlet ise matris içeriğini kırpıp isteği korumalı uca yönlendiriyordu (oturumsuz 200).
        // Yol çözülemezse (null) istek KORUMALI sayılır — PUBLIC'e ya da "API değil" dalına düşmez.
        String path = RequestPathFirewallFilter.lookupPath(req);
        if (path != null && (!path.startsWith("/api/") || PUBLIC.contains(path)
                || isHeartbeatPath(path, req.getRequestURI()))) return true;
        if (path == null) path = "";

        // 1. Valid session check
        HttpSession session = req.getSession(false);
        if (session != null) {
            try {
                if (Boolean.TRUE.equals(session.getAttribute("authenticated"))) {
                    String username = (String) session.getAttribute("username");
                    // PASİF HESAP KAPISI (2026-10-02, kullanıcı kararı) — süpersede kontrolünden ÖNCE: pasifleştirme
                    // tek-oturum kaydına TERMINATED sentinel'i de yazar; sıra ters olsaydı istemci "oturum düştü"
                    // (/?session=expired) görürdü, "hesabınız pasif" penceresini değil. Merkezî kapı budur — tek tek
                    // uçlara pasif kontrolü serpiştirilmez. Tek-kolon okuma + kısa TTL önbellek (UserService).
                    if (userService.isAccountInactive(username)) {
                        endInactiveSession(session, username, req, res);
                        return writeAccountInactive(res);
                    }
                    // SİLİNMİŞ HESAP KAPISI (2026-10-22, hata avı AUTH-1) — pasif kapısının hemen ardından: kullanıcı satırı
                    // yoksa oturum kapatılır, hatırlanan girişleri silinir ve istemci "oturum düştü" (/?session=expired) alır.
                    // Eskiden silinen kullanıcı oturum özniteliklerindeki rol / kapsamla (global yönetici dâhil) çalışmaya
                    // devam ediyordu. Veritabanı okunamazsa bu kapıya gelinmez: pasif kapısı aynı okumayı yapar ve hata orada
                    // isteği 5xx ile düşürür — oturum kapanmaz, kimse dışarı atılmaz (UserService.isAccountGone).
                    if (userService.isAccountGone(username)) {
                        try { session.invalidate(); } catch (IllegalStateException ignored) { /* zaten kapalı */ }
                        try { rememberMeService.invalidateAllForUser(username); } catch (Exception ignored) { /* best-effort */ }
                        clearRememberMeCookie(res);
                        return writeUnauthorized(res, "Session superseded");
                    }
                    // KULLANICI ADI ÖN EKİ KAPISI (2026-10-21) — pasif kontrolünden SONRA, bakımdan ÖNCE: kural açıldıysa ya da
                    // ön ek listesi değiştiyse kurala uymayan kullanıcının oturumu aynı mezar taşı deseniyle kesilir. Global
                    // yönetici OTOMATİK muaf değil (kural hangi hesapla girileceğidir) — yalnız bootstrap yönetici ve muaf liste.
                    // Karar bellek içi (ayar önbelleği) — istek başına veritabanı okuması yok.
                    if (prefixDenied(username)) {
                        endUsernamePrefixSession(session, username, req, res);
                        return writeUsernamePrefixDenied(res);
                    }
                    // SİSTEM BAKIM KAPISI (2026-10-02, kullanıcı kararı) — pasif kontrolünden SONRA, süpersede kontrolünden
                    // ÖNCE: bakım AKTİFKEN yalnız global yönetici içeride kalır. Kesim pasif hesapla aynı mezar taşı
                    // desenidir (invalidate değil); sıra ters olsaydı kesilen oturumun öteki sekmesi "oturum düştü"
                    // (/?session=expired) görürdü. Bakım yoksa tek bellek-içi okuma (≤ 5 sn önbellek) — DB yok.
                    if (maintenanceActive() && !com.sitemonitor.controller.SessionScope.isGlobalAdmin(session)) {
                        endMaintenanceSession(session, username, req, res);
                        return writeMaintenance(res);
                    }
                    // Tek aktif oturum: bu oturum kullanıcının kayıtlı (daha yeni) oturumu tarafından
                    // geçersiz kılındıysa (başka yerden login ya da admin "Sonlandır"), oturumu kapat ve
                    // temiz 401 dön → frontend otomatik logout (/?session=expired). remember-me cookie'si
                    // de silinir ki kullanıcı sessizce geri dönmesin.
                    if (userService.isSessionSuperseded(username, session.getId())) {
                        // HATIRLANAN GİRİŞ YARIŞI (2026-12-11): oturum düşmüşken tarayıcı aynı anda birkaç istek atar; her biri
                        // aşağıdaki çerez yolundan AYRI bir oturum kurar ve aktif oturum kaydına SON yazanın kimliği kalır.
                        // Tarayıcıda ise en son gelen yanıtın çerezi kalır — ikisi farklıysa sonraki istek burada "başka yerde
                        // açıldı" sayılıp atılıyor ve hatırlama çerezi de siliniyordu. Aynı geçerli çerezle kurulmuş oturum
                        // sahiplenilir: kullanıcının tek geçerli hatırlama belirteci bu çerezdeyse oturum zaten onun.
                        if (adoptRememberedSession(session, username, req)) {
                            syncNocOperator(session);
                            return enforceForcedPasswordChange(session, path, res);
                        }
                        try { session.invalidate(); } catch (IllegalStateException ignored) { /* zaten kapalı */ }
                        clearRememberMeCookie(res);
                        return writeUnauthorized(res, "Session superseded");
                    }
                    syncNocOperator(session);   // 7/24 operatörlüğü (2026-10-04) — oturum geçerli sayıldıktan SONRA
                    maybeSlideRememberMe(session, username, req, res);
                    return enforceForcedPasswordChange(session, path, res);
                } else if (Boolean.TRUE.equals(session.getAttribute(ATTR_INACTIVE))) {
                    // Pasif hesabın mezar taşı oturumu: hesap hâlâ pasifse aynı sinyal (çok sekme / eşzamanlı istek).
                    // Yeniden aktifleştirildiyse mezar taşı kapatılır ve istek oturumsuz sayılır (yeniden giriş ister).
                    String tombUser = (String) session.getAttribute(ATTR_INACTIVE_USER);
                    if (userService.isAccountInactive(tombUser)) {
                        clearRememberMeCookie(res);
                        return writeAccountInactive(res);
                    }
                    try { session.invalidate(); } catch (IllegalStateException ignored) { /* zaten kapalı */ }
                } else if (Boolean.TRUE.equals(session.getAttribute(ATTR_USERNAME_PREFIX))) {
                    // Ön ek mezar taşı: VAR OLDUĞU SÜRECE aynı sinyal (çok sekme / eşzamanlı istek) — bu pod'un kural
                    // durumuna BAKILMAZ (2026-10-21 inceleme): ayar önbelleği ≤ 10 sn geride kalan bir pod kuralı hâlâ
                    // kapalı görürse eskiden mezar taşını kapatıp "oturum düştü"ye (/?session=expired) çeviriyordu.
                    // Mezar taşı kimliksizdir (authenticated yok) ve yeniden giriş oturumu zaten yeniler (establishSession
                    // eski oturumu kapatır) → sinyali tekrarlamak güvenli; kural sonradan kapatılsa da kullanıcı yeniden
                    // giriş yapar. (Ayar önbelleği farkı yalnız YENİ girişi etkiler: kuralın açıldığı ilk ≤ 10 sn içinde
                    // eski önbellekli bir pod bir girişi kabul edebilir; sonraki istek kesimi yapar.)
                    clearRememberMeCookie(res);
                    return writeUsernamePrefixDenied(res);
                } else if (Boolean.TRUE.equals(session.getAttribute(ATTR_MAINTENANCE))) {
                    // Bakım mezar taşı: bakım sürüyorsa aynı sinyal (çok sekme / eşzamanlı istek); bittiyse mezar taşı
                    // kapatılır, istek oturumsuz sayılır (giriş yeniden açıldı — kullanıcı yeniden giriş yapar).
                    if (maintenanceActive()) {
                        clearRememberMeCookie(res);
                        return writeMaintenance(res);
                    }
                    try { session.invalidate(); } catch (IllegalStateException ignored) { /* zaten kapalı */ }
                }
            } catch (IllegalStateException alreadyInvalidated) {
                // Oturum, eşzamanlı (paralel) bir istek tarafından zaten geçersiz kılınmış. Tarayıcılar
                // aynı anda birden fazla istek atar; biri süpersede ile oturumu kapatınca diğeri kapalı
                // oturumda getAttribute çağırıp HTTP 500'e yol açabiliyordu. Artık 500 yerine temiz 401
                // (oto-logout) dönüyoruz.
                clearRememberMeCookie(res);
                return writeUnauthorized(res, "Session superseded");
            }
        }

        // 2. Remember-me cookie — if valid, restore full user session.
        //    The cookie must NOT outrank account state: a disabled (active=false)
        //    or locked (temporary/permanent lockout) account is rejected here, same
        //    as the password-login path, otherwise an admin lock could be bypassed
        //    by an outstanding remember-me cookie until its 7-day TTL expires.
        // IP geçirilir: doğrulama başarılıysa token'ın "son kullanım" izi güncellenir (Cihaz
        // Geçmişi ekranı "bu cihaz en son ne zaman otomatik girdi" diye soruyor).
        String rememberIp = auditService.resolveIp(req);
        Optional<String> usernameOpt = findRememberMeCookie(req)
                .flatMap(t -> rememberMeService.validate(t, rememberIp));

        if (usernameOpt.isPresent()) {
            String username = usernameOpt.get();
            Optional<AppUser> userOpt = userService.findByUsername(username);
            if (userOpt.isEmpty()) {
                // SİLİNMİŞ hesabın çerezi (2026-10-22, hata avı AUTH-16): token'lar kullanıcı ADIYLA tutulur — aynı ad geri
                // gelirse (LDAP yeniden provizyonu, elle yeniden oluşturma) ≤ 7 günlük eski çerez YENİ satıra girerdi. Oturum
                // kurulmaz; o adın tüm token'ları silinir, çerez düşürülür.
                rememberMeService.invalidateAllForUser(username);
                clearRememberMeCookie(res);
                return writeUnauthorized(res, "Unauthorized");
            }
            if (userOpt.isPresent() && !Boolean.TRUE.equals(userOpt.get().getActive())) {
                // PASİF hesabın geçerli çerezi (2026-10-02): oturum KURULMAZ; kullanıcının tüm token'ları silinir, çerez
                // düşürülür ve istemci "hesabınız pasif" sinyalini alır (açılışta giriş sayfası pasif bildirimiyle açılır).
                AppUser u = userOpt.get();
                rememberMeService.invalidateAllForUser(u.getUsername());
                clearRememberMeCookie(res);
                if (shouldAuditInactive("RM|" + u.getUsername())) {
                    auditService.recordInactiveLogin(u.getUsername(), u.getId(), u.getTeamId(), u.getSystemRole(),
                            rememberIp, req.getHeader("User-Agent"), "REMEMBER_ME");
                }
                return writeAccountInactive(res);
            }
            if (userOpt.isPresent() && prefixDenied(userOpt.get().getUsername())) {
                // KULLANICI ADI ÖN EKİ (2026-10-21): çerez kurala uymayan hesaba ait → oturum KURULMAZ; kullanıcının tüm
                // token'ları silinir, çerez düşürülür, istemci ön ek sinyalini alır (giriş sayfası bildirimiyle açılır).
                AppUser u = userOpt.get();
                rememberMeService.invalidateAllForUser(u.getUsername());
                clearRememberMeCookie(res);
                if (shouldAuditInactive("RMP|" + u.getUsername())) {
                    auditService.recordUsernamePrefixLogin(u.getUsername(), u.getId(), u.getTeamId(), u.getSystemRole(),
                            rememberIp, req.getHeader("User-Agent"), "REMEMBER_ME");
                }
                return writeUsernamePrefixDenied(res);
            }
            if (userOpt.isPresent() && Boolean.TRUE.equals(userOpt.get().getActive()) && maintenanceActive()
                    && !systemMaintenance.isGlobalAdminAccount(userOpt.get())) {
                // SİSTEM BAKIMI (2026-10-02): çerez global yönetici olmayan hesaba ait → oturum KURULMAZ; token'lar silinir,
                // çerez düşürülür, istemci bakım sinyalini alır (giriş sayfası bakım kartıyla açılır). Engellenen giriş sayılır.
                AppUser u = userOpt.get();
                rememberMeService.invalidateAllForUser(u.getUsername());
                clearRememberMeCookie(res);
                if (shouldAuditInactive("RMM|" + u.getUsername())) {
                    auditService.recordMaintenanceLogin(u.getUsername(), u.getId(), u.getTeamId(), u.getSystemRole(),
                            rememberIp, req.getHeader("User-Agent"), "REMEMBER_ME");
                    systemMaintenance.recordBlockedLogin();
                }
                return writeMaintenance(res);
            }
            if (userOpt.isPresent()
                    && Boolean.TRUE.equals(userOpt.get().getActive())
                    && !userService.checkLockout(username).isBlocked()) {
                AppUser user = userOpt.get();
                // AD HESAP DURUMU (H paketi B4, 2026-11-26): AD hesabının çerezi oturum kurmadan önce AD'ye sorulur (≤ 5 sn,
                // ≤ 5 dk bellek; yerel hesap sorulmaz). Devre dışı / dizinde yok → belirteçler silinir + 401; AD'ye ulaşılamıyor
                // ve son 24 saatte AD doğrulaması yok → 401 (giriş formu; belirteç kalır, AD dönünce çerez yine çalışır).
                if (adAccountStatus != null) {
                    com.sitemonitor.service.AdAccountStatusService.Decision ad = adAccountStatus.checkForLogin(user);
                    if (ad != null && !ad.allowed()) return refuseRememberMeForAd(user, ad.code(), rememberIp, req, res);
                }
                // OTURUM SABİTLEME (2026-12-24 prod kapısı): istekte kimliksiz bir oturum varsa (saldırganın yerleştirdiği
                // çerez, eski anonim oturum) kimliği DEĞİŞTİRİLİR — yeni kimlik kaydedilir, eski kimlik kimlik doğrulanmış
                // oturuma asla dönüşmez. Parola / kod girişi (establishSession) eski oturumu zaten kapatır.
                HttpSession existing = req.getSession(false);
                if (existing != null) {
                    try { req.changeSessionId(); } catch (IllegalStateException ignored) { /* eşzamanlı istek kapattı */ }
                }
                HttpSession newSession = req.getSession(true);
                authController.populateSession(newSession, user);
                findRememberMeCookie(req).map(rememberMeService::hashOf)
                        .ifPresent(h -> newSession.setAttribute(ATTR_REMEMBER_HASH, h));
                // Tek aktif oturum: remember-me ile kurulan oturum da kullanıcının "aktif" oturumu olsun.
                // Bu yol bir GİRİŞTİR: damgası basılır ve — bugüne kadar hiç yazılmayan — denetim
                // kaydı da bırakılır, yoksa çerezle dönen kullanıcı "Etkinliklerim"de kendi girişini
                // göremez. CANONICAL username: yazılan/cookie'deki case DB'dekinden farklı olabilir.
                String clientIp = rememberIp;   // yukarıda bir kez çözüldü
                userService.recordSuccessfulLogin(user.getUsername(), newSession.getId(),
                        clientIp, UserService.LoginMethod.REMEMBER_ME);
                slideRememberMe(newSession, user.getUsername(), req, res);
                if (shouldAuditReauth(user.getUsername())) {
                    // 2026-10-03: ayrıntıda giriş kanalı REMEMBER_ME (Giriş Yöntemleri → İstatistikler parola girişinden ayırır)
                    auditService.recordLogin(user.getUsername(), user.getId(), user.getTeamId(),
                            user.getSystemRole(), clientIp, req.getHeader("User-Agent"),
                            newSession.getId(), true, null, null, 5, "REMEMBER_ME");
                }
                syncNocOperator(newSession);   // 7/24 operatörlüğü (populateSession de yazar; dilim testinde o mock'tur)
                // Apply the forced-password-change gate to the restored session too,
                // so the cookie path can't sidestep the modal for one request.
                return enforceForcedPasswordChange(newSession, path, res);
            }
        }

        return writeUnauthorized(res, "Unauthorized");
    }

    /**
     * Sessiz reauth dendiğinde denetim kaydı yazılsın mı?
     *
     * <p>Oturum düştükten sonra tarayıcı remember-me çereziyle AYNI ANDA birkaç istek gönderir;
     * her biri buraya girer. Kalkan olmasaydı tek bir dönüş için "Etkinliklerim"de arka arkaya
     * 5-10 LOGIN satırı belirir ve kullanıcının kendi geçmişi okunamaz hâle gelirdi.
     * (Damganın kendi koruması ayrıca {@code UserService.stampDedupeSeconds}'tadır.)
     */
    private boolean shouldAuditReauth(String username) {
        long now = System.currentTimeMillis();
        Long last = reauthAuditAtMs.get(username);
        if (last != null && now - last < REAUTH_AUDIT_DEBOUNCE_MS) return false;
        if (reauthAuditAtMs.size() > REAUTH_MAP_MAX) reauthAuditAtMs.clear();
        reauthAuditAtMs.put(username, now);
        return true;
    }

    /**
     * Pasife alınan kullanıcının canlı oturumunu keser (2026-10-02): oturum kimliksizleştirilir (mezar taşı, bkz.
     * {@link #ATTR_INACTIVE}), kullanıcının TÜM remember-me token'ları silinir, çerez düşürülür ve
     * {@code SESSION_ENDED_INACTIVE} denetim kaydı yazılır (eşzamanlı istekler için 30 sn ikizlenme kalkanı).
     */
    private void endInactiveSession(HttpSession session, String username, HttpServletRequest req, HttpServletResponse res) {
        String sid = session.getId();
        Long userId = longAttr(session.getAttribute("userId"));
        Long teamId = longAttr(session.getAttribute("teamId"));
        Object role = session.getAttribute("systemRole");
        for (String name : java.util.Collections.list(session.getAttributeNames())) session.removeAttribute(name);
        session.setAttribute(ATTR_INACTIVE, Boolean.TRUE);
        session.setAttribute(ATTR_INACTIVE_USER, username);
        session.setMaxInactiveInterval(INACTIVE_TOMBSTONE_TTL_SECONDS);
        rememberMeService.invalidateAllForUser(username);   // oturumdaki ad CANONICAL (populateSession)
        clearRememberMeCookie(res);
        if (shouldAuditInactive("S|" + username + "|" + sid)) {
            auditService.recordAction("SESSION_ENDED_INACTIVE", username, userId, teamId,
                    role == null ? null : role.toString(), "USER", username,
                    "Hesap pasife alındığı için canlı oturum sonlandırıldı (hatırlanan girişler silindi)",
                    auditService.resolveIp(req), req.getHeader("User-Agent"), sid);
        }
    }

    /**
     * Bakım başlayınca global yönetici olmayan kullanıcının canlı oturumunu keser (2026-10-02) — pasif hesap kesiminin
     * aynası: oturum kimliksizleştirilir (mezar taşı, bkz. {@link #ATTR_MAINTENANCE}), kullanıcının remember-me token'ları
     * silinir, çerez düşürülür, tek-oturum kaydı temizlenir (bakım sonrası girişte yanlış "başka yerde oturum" onayı çıkmasın),
     * {@code SESSION_ENDED_MAINTENANCE} denetimi yazılır ve kapatılan oturum bakım kaydına sayılır (eşzamanlı istekler için
     * 30 sn ikizlenme kalkanı — sayaç da kalkanın içinde, aynı oturum iki kez sayılmaz).
     */
    private void endMaintenanceSession(HttpSession session, String username, HttpServletRequest req, HttpServletResponse res) {
        String sid = session.getId();
        Long userId = longAttr(session.getAttribute("userId"));
        Long teamId = longAttr(session.getAttribute("teamId"));
        Object role = session.getAttribute("systemRole");
        for (String name : java.util.Collections.list(session.getAttributeNames())) session.removeAttribute(name);
        session.setAttribute(ATTR_MAINTENANCE, Boolean.TRUE);
        session.setAttribute(ATTR_MAINTENANCE_USER, username);
        session.setMaxInactiveInterval(INACTIVE_TOMBSTONE_TTL_SECONDS);
        if (username != null) {
            rememberMeService.invalidateAllForUser(username);
            try { userService.clearActiveSession(username, sid); } catch (Exception ignored) { /* kayıt best-effort */ }
        }
        clearRememberMeCookie(res);
        if (shouldAuditInactive("M|" + username + "|" + sid)) {
            auditService.recordAction("SESSION_ENDED_MAINTENANCE", username, userId, teamId,
                    role == null ? null : role.toString(), "USER", username,
                    "Sistem bakımı başladığı için canlı oturum sonlandırıldı (hatırlanan girişler silindi)",
                    auditService.resolveIp(req), req.getHeader("User-Agent"), sid);
            try { systemMaintenance.recordSessionEnded(); } catch (Exception ignored) { /* sayaç best-effort */ }
        }
    }

    /**
     * Kurala uymayan kullanıcının canlı oturumunu keser (2026-10-21) — bakım / pasif kesiminin aynası: oturum
     * kimliksizleştirilir (mezar taşı, bkz. {@link #ATTR_USERNAME_PREFIX}), kullanıcının remember-me token'ları silinir,
     * çerez düşürülür, tek-oturum kaydı temizlenir ve {@code SESSION_ENDED_USERNAME_PREFIX} denetimi yazılır (eşzamanlı
     * istekler için 30 sn ikizlenme kalkanı).
     */
    private void endUsernamePrefixSession(HttpSession session, String username, HttpServletRequest req, HttpServletResponse res) {
        String sid = session.getId();
        Long userId = longAttr(session.getAttribute("userId"));
        Long teamId = longAttr(session.getAttribute("teamId"));
        Object role = session.getAttribute("systemRole");
        for (String name : java.util.Collections.list(session.getAttributeNames())) session.removeAttribute(name);
        session.setAttribute(ATTR_USERNAME_PREFIX, Boolean.TRUE);
        session.setAttribute(ATTR_USERNAME_PREFIX_USER, username);
        session.setMaxInactiveInterval(INACTIVE_TOMBSTONE_TTL_SECONDS);
        if (username != null) {
            rememberMeService.invalidateAllForUser(username);
            try { userService.clearActiveSession(username, sid); } catch (Exception ignored) { /* kayıt best-effort */ }
        }
        clearRememberMeCookie(res);
        if (shouldAuditInactive("P|" + username + "|" + sid)) {
            auditService.recordAction("SESSION_ENDED_USERNAME_PREFIX", username, userId, teamId,
                    role == null ? null : role.toString(), "USER", username,
                    "Kullanıcı adı izinli bir ön ekle başlamadığı için canlı oturum sonlandırıldı (hatırlanan girişler silindi)",
                    auditService.resolveIp(req), req.getHeader("User-Agent"), sid);
        }
    }

    /** 401 + {@code USERNAME_PREFIX_NOT_ALLOWED} gövdesi (izinli ön eklerle) — istemci geri sayım penceresini açar. */
    private boolean writeUsernamePrefixDenied(HttpServletResponse res) throws Exception {
        res.setStatus(401);
        res.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body;
        try {
            body = usernamePrefix != null ? usernamePrefix.deniedBody()
                    : com.sitemonitor.service.loginpolicy.UsernamePrefixRule.deniedBody(java.util.List.of());
        } catch (Exception e) {
            body = com.sitemonitor.service.loginpolicy.UsernamePrefixRule.deniedBody(java.util.List.of());
        }
        mapper.writeValue(res.getWriter(), body);
        return false;
    }

    /** 401 + {@code MAINTENANCE} gövdesi (pencere bilgisiyle) — istemci geri sayım penceresini açar, sonra giriş sayfası. */
    private boolean writeMaintenance(HttpServletResponse res) throws Exception {
        res.setStatus(401);
        res.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body;
        try {
            body = systemMaintenance != null ? systemMaintenance.signalBody()
                    : com.sitemonitor.util.SystemMaintenanceSignal.body("Maintenance", null);
        } catch (Exception e) {
            body = com.sitemonitor.util.SystemMaintenanceSignal.body("Maintenance", null);
        }
        mapper.writeValue(res.getWriter(), body);
        return false;
    }

    private static Long longAttr(Object v) {
        if (v instanceof Long l) return l;
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? null : Long.parseLong(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    /** Pasif kesim / pasif çerez denetimi yazılsın mı (aynı anahtar için 30 sn'de bir)? */
    private boolean shouldAuditInactive(String key) {
        long now = System.currentTimeMillis();
        Long last = inactiveAuditAtMs.get(key);
        if (last != null && now - last < REAUTH_AUDIT_DEBOUNCE_MS) return false;
        if (inactiveAuditAtMs.size() > REAUTH_MAP_MAX) inactiveAuditAtMs.clear();
        inactiveAuditAtMs.put(key, now);
        return true;
    }

    /**
     * Beni-hatırla çerezi AD hesap durumu yüzünden reddedildi (H paketi B4): {@code AD_ACCOUNT_DISABLED} → kullanıcının tüm
     * belirteçleri silinir + çerez düşer; {@code AD_UNVERIFIED} (AD'ye ulaşılamadı, son 24 saatte doğrulama yok) → belirteç KALIR
     * (AD dönünce çerez yine çalışır). İkisinde de oturum kurulmaz, 401 + kararlı kod (istemci giriş formunu açar). Denetim
     * {@code LOGIN_FAILED} BLOCKED (kilit sayacına girmez), aynı kişi için 30 sn'de bir.
     */
    private boolean refuseRememberMeForAd(AppUser u, String code, String ip, HttpServletRequest req,
                                          HttpServletResponse res) throws Exception {
        if (com.sitemonitor.service.AdAccountStatusService.CODE_DISABLED.equals(code)) {
            try { rememberMeService.invalidateAllForUser(u.getUsername()); } catch (Exception ignored) { /* best-effort */ }
            clearRememberMeCookie(res);
        }
        if (shouldAuditInactive("RMAD|" + u.getUsername())) {
            auditService.recordAdAccountRefused(u.getUsername(), u.getId(), u.getTeamId(), u.getSystemRole(),
                    ip, req.getHeader("User-Agent"), "REMEMBER_ME", code);
        }
        res.setStatus(401);
        res.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(res.getWriter(), com.sitemonitor.service.AdAccountStatusService.refusalBody(code));
        return false;
    }

    /** 401 + {@code ACCOUNT_INACTIVE} gövdesi — istemci "Hesabınız pasife alındı" penceresini açar (yönlendirme değil). */
    private boolean writeAccountInactive(HttpServletResponse res) throws Exception {
        res.setStatus(401);
        res.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(res.getWriter(), com.sitemonitor.util.AccountInactive.body());
        return false;
    }

    /** Temiz 401 JSON yanıtı (frontend bunu yakalayıp otomatik logout eder). */
    private boolean writeUnauthorized(HttpServletResponse res, String error) throws Exception {
        res.setStatus(401);
        res.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(res.getWriter(), Map.of("success", false, "error", error));
        return false;
    }

    /** Süpersede edilen tarafta remember-me cookie'sini sil — redirect sonrası sessiz reauth olmasın.
     *  Eski (rename öncesi) cookie adı da silinir. */
    private void clearRememberMeCookie(HttpServletResponse res) {
        for (String name : new String[]{RememberMeService.COOKIE_NAME, RememberMeService.LEGACY_COOKIE_NAME}) {
            Cookie del = new Cookie(name, "");
            del.setMaxAge(0);
            del.setHttpOnly(true);
            del.setPath("/");
            res.addCookie(del);
        }
    }

    /**
     * Forced password change: while the flag is set, only the whitelisted
     * endpoints are reachable so the user cannot sidestep the modal by hitting
     * another API directly. Returns true when the request may proceed.
     */
    private boolean enforceForcedPasswordChange(HttpSession session, String path, HttpServletResponse res)
            throws Exception {
        if (Boolean.TRUE.equals(session.getAttribute("mustChangePassword"))
                && !FORCED_CHANGE_WHITELIST.contains(path)) {
            res.setStatus(403);
            res.setContentType("application/json;charset=UTF-8");
            // 2026-10-08: istek dilinde + ne yapılacağı + kararlı kod (eskiden yalnız İngilizce "Password change required").
            mapper.writeValue(res.getWriter(), Map.of("success", false, "code", "PASSWORD_CHANGE_REQUIRED",
                    "error", com.sitemonitor.util.Msg.t(
                            "Devam etmeden önce parolanızı değiştirmeniz gerekiyor. Açılan pencereden yeni parolanızı belirleyin; pencere görünmüyorsa sayfayı yenileyin.",
                            "You need to change your password before continuing. Set a new password in the dialog; if you don’t see it, reload the page.")));
            return false;
        }
        return true;
    }

    /**
     * Süpersede edilmiş görünen oturum, isteğin taşıdığı GEÇERLİ hatırlama çereziyle kurulduysa sahiplenilir.
     * Koşullar: oturum çerez yolundan kuruldu ({@link #ATTR_REMEMBER_HASH}), istek aynı çerezi taşıyor, çerez veritabanında
     * hâlâ geçerli ve bu kullanıcıya ait, kayıtlı aktif oturum bir kesim işareti (TERMINATED) değil. Her parola / kod girişi
     * kullanıcının tüm hatırlama belirteçlerini siler; çıkış, yönetici sonlandırması, pasifleştirme de siler — bu yüzden
     * geçerli belirteç yalnız bu tarayıcıdadır ve başka cihazdaki yeni girişin oturumu asla sahiplenilmez.
     */
    private boolean adoptRememberedSession(HttpSession session, String username, HttpServletRequest req) {
        try {
            Object stored = session.getAttribute(ATTR_REMEMBER_HASH);
            if (!(stored instanceof String hash) || hash.isBlank()) return false;
            Optional<String> token = findRememberMeCookie(req);
            if (token.isEmpty() || !hash.equals(rememberMeService.hashOf(token.get()))) return false;
            if (!rememberMeService.isValidFor(token.get(), username)) return false;
            return userService.adoptRememberedSession(username, session.getId());
        } catch (IllegalStateException e) {
            return false;   // oturum eşzamanlı bir istekte kapatıldı
        } catch (Exception e) {
            // DEBUG yok: sınıfta günlükçü yok; kuşkuda bugünkü davranış
            return false;   // kuşkuda bugünkü davranış: süpersede
        }
    }

    /**
     * SÜRGÜLÜ HATIRLAMA (2026-12-11, kullanıcı kararı): canlı oturumla çalışan kullanıcının hatırlama belirteci de uzar —
     * yoksa her gün kullanan biri, oturumu tarayıcı kapanınca düştüğünde girişten 7 gün sonra yine parola girerdi. Oturum
     * başına en çok {@link #REMEMBER_SLIDE_INTERVAL_MS} aralıkla, yalnız istek hatırlama çerezi taşıyorsa. Hata yutulur.
     */
    private void maybeSlideRememberMe(HttpSession session, String username, HttpServletRequest req, HttpServletResponse res) {
        try {
            Object last = session.getAttribute(ATTR_REMEMBER_SLID_AT);
            if (last instanceof Long at && System.currentTimeMillis() - at < REMEMBER_SLIDE_INTERVAL_MS) return;
            if (findRememberMeCookie(req).isEmpty()) return;
            slideRememberMe(session, username, req, res);
        } catch (IllegalStateException e) {
            // oturum eşzamanlı bir istekte kapatıldı — uzatma yok
        } catch (Exception e) {
            // uzatma isteği asla engellemez
        }
    }

    /** Belirtecin bitişini ilerletir; ilerlediyse çerez yeni Max-Age ile yeniden yazılır. Oturuma deneme anı yazılır. */
    private void slideRememberMe(HttpSession session, String username, HttpServletRequest req, HttpServletResponse res) {
        try {
            Optional<String> token = findRememberMeCookie(req);
            if (token.isEmpty()) return;
            java.util.OptionalLong maxAge = rememberMeService.slide(token.get(), username);
            if (maxAge != null && maxAge.isPresent()) {
                res.addHeader(org.springframework.http.HttpHeaders.SET_COOKIE,
                        RememberMeService.cookie(token.get(), maxAge.getAsLong(), rememberCookieSecure).toString());
            }
            session.setAttribute(ATTR_REMEMBER_SLID_AT, Long.valueOf(System.currentTimeMillis()));
        } catch (IllegalStateException e) {
            // oturum kapatıldı
        } catch (Exception e) {
            // uzatma girişi asla engellemez
        }
    }

    private Optional<String> findRememberMeCookie(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) return Optional.empty();
        // Önce yeni ad; yoksa rename öncesi verilmiş eski cookie (geriye-uyum) — token DB'de aynı.
        return Arrays.stream(cookies)
                .filter(c -> RememberMeService.COOKIE_NAME.equals(c.getName())
                        || RememberMeService.LEGACY_COOKIE_NAME.equals(c.getName()))
                .sorted((a, b) -> Boolean.compare(
                        RememberMeService.LEGACY_COOKIE_NAME.equals(a.getName()),
                        RememberMeService.LEGACY_COOKIE_NAME.equals(b.getName())))
                .map(Cookie::getValue)
                .findFirst();
    }
}
