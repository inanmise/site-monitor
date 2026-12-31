package com.sitemonitor.service;

import com.sitemonitor.util.Msg;
import com.sitemonitor.model.AppSetting;
import com.sitemonitor.repository.AppSettingRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Çalışma anında düzenlenebilir config deposu. DB'deki override'ları (app_settings)
 * application.properties/@Value varsayılanlarının ÜSTÜNE bindirir ve bellek cache'inde
 * tutar. Tüketici kodlar getX(key, fallback) ile OKUMA ANINDA çağırır → kaydedince
 * (cache anında tazelenir) değişiklik restart'sız yansır.
 *
 * Yalnız {@link AppSettingsCatalog} key'leri kaydedilebilir (tipli doğrulama).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppSettingsService {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final String LOG_LEVEL_KEY = "logging.level.com.sitemonitor";
    private static final String MAIL_LOG_LEVEL_KEY = "logging.level.com.sitemonitor.mail";

    private final AppSettingRepository repo;
    private final Environment environment;
    // Durum taşıyan tüketiciler (executor havuzu) için değişiklik olayı — okuma-anı getter'lar
    // olaysız da canlı; olay yalnız "kendine uygulaması gerekenler" içindir.
    private final org.springframework.context.ApplicationEventPublisher publisher;

    /** key → override değeri (yalnız set edilmişler). Immutable snapshot; save'de yenisiyle değişir. */
    private volatile Map<String, String> overrides = Map.of();

    @PostConstruct
    void load() {
        try {
            Map<String, String> m = new HashMap<>();
            for (AppSetting s : repo.findAll()) {
                if (s.getValue() != null) m.put(s.getSettingKey(), s.getValue());
            }
            this.overrides = Map.copyOf(m);
            log.info("AppSettings loaded: {} override(s)", m.size());
            applyLogLevel(); // boot'ta saklı log seviyesi override'ını uygula
        } catch (Exception e) {
            log.warn("AppSettings load skipped (table not ready?): {}", e.getMessage());
        }
    }

    /** Çok-pod tutarlılığı: başka bir instance app_settings'i değiştirdiyse override haritasını DB'den tazele. */
    @Scheduled(fixedDelayString = "${site.monitor.settings.refresh-ms:10000}", initialDelayString = "15000")
    void refreshFromDb() {
        try {
            Map<String, String> m = new HashMap<>();
            for (AppSetting s : repo.findAll()) {
                if (s.getValue() != null) m.put(s.getSettingKey(), s.getValue());
            }
            Map<String, String> next = Map.copyOf(m);
            if (!next.equals(overrides)) {
                Map<String, String> prev = overrides;
                this.overrides = next;
                applyLogLevel();
                log.info("AppSettings cache refreshed from DB (updated by another instance): {} override(s)", next.size());
                publish(diffKeys(prev, next), "refresh");
            }
        } catch (Exception e) {
            log.debug("AppSettings refresh skipped: {}", e.getMessage());
        }
    }

    // ── Çalışma anı tipli getter'lar (tüketiciler bunları çağırır) ─────────────

    public String getString(String key, String fallback) {
        String v = resolve(key);
        return v != null ? v : fallback;
    }

    /**
     * Çalışma anı OKUMA sınırları (2026-11-15, prod kapısı incelemesi): kayıtta aralık dışı değer zaten 400 alır, ama ortam
     * değişkeni (application.properties eşlemesi) ya da kural gelmeden önce yazılmış bir kayıt aralık dışında olabilir —
     * okuyan her yer (anahtarı doğrudan okuyan uçlar dahil) sınır içinde görür. Anahtar → {en az, en çok}.
     */
    private static final Map<String, int[]> INT_READ_CLAMPS = Map.of(
            ScriptedCheckerService.MANUAL_WAIT_KEY,
            new int[]{ScriptedCheckerService.MANUAL_WAIT_MIN_SEC, ScriptedCheckerService.MANUAL_WAIT_MAX_SEC},
            // Haftalık rapor iade süresi (2026-11-26, P4): 0–60 gün.
            WeeklyReportEditRule.KEY, new int[]{WeeklyReportEditRule.MIN_DAYS, WeeklyReportEditRule.MAX_DAYS});

    public int getInt(String key, int fallback) {
        String v = resolve(key);
        if (v == null) return fallback;
        int n;
        try { n = Integer.parseInt(v.trim()); } catch (Exception e) { return fallback; }
        int[] bounds = INT_READ_CLAMPS.get(key);
        return bounds == null ? n : Math.max(bounds[0], Math.min(bounds[1], n));
    }

    public boolean getBoolean(String key, boolean fallback) {
        String v = resolve(key);
        return v != null ? Boolean.parseBoolean(v.trim()) : fallback;
    }

    public double getDouble(String key, double fallback) {
        String v = resolve(key);
        if (v == null) return fallback;
        try { return Double.parseDouble(v.trim()); } catch (Exception e) { return fallback; }
    }

    public List<String> getCsv(String key, String fallbackCsv) {
        String v = resolve(key);
        String raw = v != null ? v : fallbackCsv;
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : raw.split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Yalnız DB override'ı (ekrandan kaydedilmiş değer); yoksa null — env/property'ye düşmez. */
    public String getOverride(String key) {
        return overrides.get(key);
    }

    /**
     * Etkin ortam adı + kaynağı (Ayarlar → Genel Ayarlar → Ortam adı, 2026-09-29). Öncelik ve biçim kuralı
     * {@link BuildInfo#resolveEnvironment} içinde TEK yerde; bu servis yalnız override'ı ve property'yi verir.
     */
    public BuildInfo.EnvName environmentName() {
        return BuildInfo.resolveEnvironment(overrides.get(BuildInfo.ENV_KEY), environment);
    }

    /** Override varsa onu, yoksa Environment'taki property (varsayılan) değerini döner. */
    private String resolve(String key) {
        String o = overrides.get(key);
        if (o != null) return o;
        return environment.getProperty(key);
    }

    /** Gelen değer anahtarın ŞU ANKİ etkin değeriyle aynı mı (boş = yok; birebir metin karşılaştırması). */
    private boolean sameAsEffective(String key, String val) {
        String cur = resolve(key);
        String a = (val == null || val.isEmpty()) ? null : val;
        String b = (cur == null || cur.trim().isEmpty()) ? null : cur.trim();
        return java.util.Objects.equals(a, b);
    }

    // ── Page beslemesi: katalog + efektif değerler ─────────────────────────────

    public List<Map<String, Object>> getCatalogForClient() {
        List<Map<String, Object>> out = new ArrayList<>();
        // Kapsamlı müdür (AD ADMIN) için GLOBAL_ONLY kalemler salt-okunur işaretlenir; UI kilitler,
        // save() yine de sunucu tarafında reddeder (UI'ya güvenilmez).
        boolean scoped = com.sitemonitor.controller.SessionScope.isScopedAdminInRequest();
        for (AppSettingsCatalog.Setting s : AppSettingsCatalog.ALL) {
            String def = environment.getProperty(s.key());
            boolean globalOnly = AppSettingsCatalog.isGlobalOnly(s.key());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", s.key());
            m.put("group", s.group());
            m.put("type", s.type().name());
            m.put("value", overrides.getOrDefault(s.key(), def));
            m.put("default", def);
            m.put("overridden", overrides.containsKey(s.key()));
            m.put("global_only", globalOnly);
            m.put("read_only", globalOnly && scoped);
            if (!s.enumOptions().isEmpty()) m.put("options", s.enumOptions());
            // Ortam adı: boşken otomatik değer (local/unknown) katalogdan görünmez — ekran "geçerli değer +
            // kaynağı" rozetini kaydeden pod'un gerçeğinden çizsin (sürüm penceresiyle aynı çözüm).
            if (BuildInfo.ENV_KEY.equals(s.key())) {
                BuildInfo.EnvName env = environmentName();
                m.put("effective", env.name());
                m.put("effective_source", env.source().wire());
            }
            out.add(m);
        }
        return out;
    }

    /** body: { "values": { key: value, ... } } (boş değer = override'ı kaldır). */
    @Transactional
    public void save(Map<String, Object> body, String actor) {
        Object raw = body.get("values");
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (raw instanceof Map) ? (Map<String, Object>) raw : body;

        // 1) Önce HEPSİNİ doğrula (tip + alanlar-arası kural), sonra yaz: yarım kayıt yok.
        Map<String, String> next = new HashMap<>(overrides);
        Map<String, String> normalized = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Object> e : values.entrySet()) {
            String key = e.getKey();
            AppSettingsCatalog.Setting s = AppSettingsCatalog.byKey(key);
            if (s == null) throw new IllegalArgumentException(Msg.t("Bilinmeyen ayar: ", "Unknown setting: ") + key);
            String val = e.getValue() == null ? null : e.getValue().toString().trim();
            validate(s, val);
            // GLOBAL_ONLY anahtarını YALNIZ global yönetici yazar — hangi denetleyiciden gelirse
            // gelsin tek kapı. Şart eskiden isScopedAdminInRequest() idi; o yalnız "systemRole=ADMIN
            // ama takım-kapsamlı" durumunu yakalıyor, TEAM_ADMIN ve USER için FALSE dönüyordu.
            // İzin matrisinden settings.general/edit verilen bir role (matris UI bunu normal bir
            // tık olarak sunuyor) monitoring.allow-loopback-targets (SsrfGuard'ın loopback kapısı),
            // trust.ca-bundle-pem (giden TLS güvenine kendi CA'sı) ve userpush.url + headers
            // (çözülmüş sırlarla push trafiğini kendi sunucusuna çevirme) yazma yolu açılıyordu.
            // Anahtar kümesinin adı ve AppSettingsCatalog yorumu zaten "yalnız global yönetici"
            // diyordu; kontrol bunu uygulamıyordu.
            if (AppSettingsCatalog.isGlobalOnly(key)
                    && !com.sitemonitor.controller.SessionScope.isGlobalAdminInRequest()) {
                // DEĞİŞMEYEN değer yazma değildir (2026-09-28): formun TAMAMINI gönderen, müdüre açık operasyonel
                // yüzeyler GLOBAL_ONLY bir anahtarı aynı değerle geri yollar (Giriş Anomalisi → failed-login.retention-days
                // her kayıtta). Bunu 403'e çevirmek o yüzeyin kaydını müdür için tümden kilitlerdi. Anahtar yok sayılır
                // (satır yazılmaz, olay yayınlanmaz); gerçek bir değişiklik yine reddedilir.
                if (sameAsEffective(key, val)) continue;
                throw new SecurityException(com.sitemonitor.util.Msg.t(
                        "Bu ayar yalnız global yönetici tarafından değiştirilebilir: ",
                        "Only a global administrator can change this setting: ") + key);
            }
            normalized.put(key, val);
            if (val == null || val.isEmpty()) next.remove(key);
            else next.put(key, val);
        }
        validateCrossField(next);
        // Tema politikası (2026-10-05): YALNIZ tema anahtarlarına dokunan kayıtta — depoda kalmış eski bir değer ilgisiz
        // ayarların kaydını kilitlemesin. Hangi denetleyiciden gelirse gelsin aynı kural (ThemeCatalog.validate).
        if (normalized.containsKey(ThemeCatalog.KEY_ENABLED) || normalized.containsKey(ThemeCatalog.KEY_DEFAULT)) {
            validateThemes(next);
        }
        // Teknik hata raporu posta sınırları (2026-10-17, E21): gövde görsel bütçesi < posta sınırı — YALNIZ bu anahtarlara
        // dokunan kayıtta (yeni override → Environment); depoda kalmış eski bir değer ilgisiz ayarların kaydını kilitlemesin.
        if (normalized.containsKey(com.sitemonitor.service.techerror.TechErrorReportSettings.KEY_MAX_MAIL_MB)
                || normalized.containsKey(com.sitemonitor.service.techerror.TechErrorReportSettings.KEY_MAIL_INLINE_MB)) {
            String problem = com.sitemonitor.service.techerror.TechErrorReportSettings.mailLimitsProblem(
                    effectiveInt(next, com.sitemonitor.service.techerror.TechErrorReportSettings.KEY_MAX_MAIL_MB),
                    effectiveInt(next, com.sitemonitor.service.techerror.TechErrorReportSettings.KEY_MAIL_INLINE_MB));
            if (problem != null) throw new IllegalArgumentException(problem);
        }
        // Kullanıcı adı ön eki kuralı (2026-10-21): YALNIZ bu anahtarlara dokunan kayıtta — açıkken liste boş olamaz ve
        // kaydeden yöneticinin KENDİ hesabı kurala uymalı (LOCKOUT_SELF). Hangi denetleyiciden gelirse gelsin aynı kural.
        if (normalized.keySet().stream().anyMatch(com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEYS::contains)) {
            validateUsernamePrefix(next);
        }

        for (Map.Entry<String, String> e : normalized.entrySet()) {
            String key = e.getKey();
            String val = e.getValue();
            AppSetting row = repo.findBySettingKey(key).orElseGet(() -> new AppSetting(key, null, null, null));
            row.setSettingKey(key);
            row.setValue((val == null || val.isEmpty()) ? null : val);
            row.setUpdatedAt(now());
            row.setUpdatedBy(actor);
            repo.save(row);
        }
        this.overrides = Map.copyOf(next); // cache ANINDA tazelenir → tüketiciler yeni değeri okur
        applyLogLevel();
        publish(normalized.keySet(), "save");
    }

    /**
     * Sistem işi için DAR yazım yolu (2026-10-30, k6 ayar normalleştirmesi — {@code K6SettingsNormalizer}): anahtarın
     * KAYITLI değeri {@code expected} kümesindeyse geçersiz kılmayı siler (varsayılana döner). Koşulludur: arada bir
     * yönetici başka bir değer kaydettiyse satıra dokunmaz. Oturum / GLOBAL_ONLY kapısı YOKTUR — çağıran sabit bir anahtar
     * ve sabit bir değer kümesiyle gelir; kullanıcı girdisi buraya ulaşmaz. Önbellek anında tazelenir, değişiklik olayı
     * yayınlanır (öbür pod'lar 10 sn'lik yenilemede görür).
     *
     * @return geçersiz kılma silindi mi
     */
    @Transactional
    public boolean systemClearOverrideIf(String key, java.util.Set<String> expected, String actor) {
        if (key == null || expected == null || expected.isEmpty()) return false;
        AppSetting row = repo.findBySettingKey(key).orElse(null);
        if (row == null || row.getValue() == null || !expected.contains(row.getValue().trim())) return false;
        String seenAt = row.getUpdatedAt() == null ? "" : row.getUpdatedAt();
        if (repo.clearIfUnchanged(key, seenAt, now(), actor) != 1) return false;
        Map<String, String> next = new HashMap<>(overrides);
        next.remove(key);
        this.overrides = Map.copyOf(next);
        publish(java.util.Set.of(key), "system");
        return true;
    }

    /**
     * Tek anahtar tipi doğru olsa da BİRLİKTE geçersiz olabilen ayarlar (executor core &gt; max).
     * Efektif değer = yeni override haritası, yoksa Environment varsayılanı.
     */
    private void validateCrossField(Map<String, String> next) {
        Integer core  = effectiveInt(next, ExecutorTuningService.CORE_KEY);
        Integer max   = effectiveInt(next, ExecutorTuningService.MAX_KEY);
        Integer queue = effectiveInt(next, ExecutorTuningService.QUEUE_KEY);
        // Üçü de çözülemiyorsa (properties yüklenmeyen slice bağlamı) kural uygulanamaz; atla.
        if (core == null || max == null || queue == null) return;
        String problem = ExecutorTuningService.validate(core, max, queue);
        if (problem != null) throw new IllegalArgumentException(Msg.t("Görev havuzu: ", "Task pool: ") + problem);
    }

    /** Tema politikası: etkin liste + varsayılan birlikte geçerli olmalı (yeni override → Environment → katalog varsayılanı). */
    private void validateThemes(Map<String, String> next) {
        String enabledCsv = next.get(ThemeCatalog.KEY_ENABLED);
        if (enabledCsv == null) enabledCsv = environment.getProperty(ThemeCatalog.KEY_ENABLED, ThemeCatalog.DEFAULT_ENABLED_CSV);
        String def = next.get(ThemeCatalog.KEY_DEFAULT);
        if (def == null) def = environment.getProperty(ThemeCatalog.KEY_DEFAULT, ThemeCatalog.SYSTEM);
        ThemeCatalog.Problem p = ThemeCatalog.validate(ThemeCatalog.parseCsv(enabledCsv), def);
        if (p != null) throw new IllegalArgumentException(Msg.t("Temalar: " + p.tr(), "Themes: " + p.en()));
    }

    /**
     * Kullanıcı adı ön eki kuralının alanlar-arası denetimi (etkin değerler: yeni override → Environment → kapalı / boş).
     * Hata alan adıyla döner ({@code username_prefix_allowed}); kendi hesabını kilitleme kodu {@code LOCKOUT_SELF}.
     */
    private void validateUsernamePrefix(Map<String, String> next) {
        String en = effectiveString(next, com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEY_ENABLED, "false");
        String allowed = effectiveString(next, com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEY_ALLOWED, "");
        String exempt = effectiveString(next, com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEY_EXEMPT, "");
        String bootstrap = environment.getProperty("site.monitor.username");
        var p = com.sitemonitor.service.loginpolicy.UsernamePrefixRule.validateSave(Boolean.parseBoolean(en.trim()), allowed, exempt,
                com.sitemonitor.controller.SessionScope.usernameInRequest(), bootstrap == null ? "user" : bootstrap);
        if (p != null) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(
                    "VALIDATION_FAILED".equals(p.code()) ? null : p.code(), p.field(), p.message());
        }
    }

    /** Override → Environment → varsayılan sırasıyla metin (Environment taklit edilmiş testte null dönebilir). */
    private String effectiveString(Map<String, String> next, String key, String def) {
        String v = next.get(key);
        if (v == null) v = environment.getProperty(key);
        return v == null ? def : v;
    }

    /** Override → Environment sırasıyla tam sayı; hiçbiri yoksa ya da sayı değilse null. */
    private Integer effectiveInt(Map<String, String> next, String key) {
        String v = next.get(key);
        if (v == null) v = environment.getProperty(key);
        if (v == null) return null;
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return null; }
    }

    private static java.util.Set<String> diffKeys(Map<String, String> a, Map<String, String> b) {
        java.util.Set<String> keys = new java.util.HashSet<>(a.keySet());
        keys.addAll(b.keySet());
        keys.removeIf(k -> java.util.Objects.equals(a.get(k), b.get(k)));
        return keys;
    }

    private void publish(java.util.Set<String> keys, String source) {
        if (publisher == null) return;
        try {
            publisher.publishEvent(new AppSettingsChangedEvent(java.util.Set.copyOf(keys), source));
        } catch (Exception e) {
            // Dinleyici hatası kaydı GERİ ALMAMALI: değer DB'de ve cache'te; uygulanamayan tüketici loglar.
            log.warn("AppSettingsChangedEvent listener failed ({}): {}", source, e.toString());
        }
    }

    private void validate(AppSettingsCatalog.Setting s, String val) {
        if (val == null || val.isEmpty()) return; // boş = override kaldır (varsayılana dön)
        // Ortam adı dağıtım geçmişinin anahtarı, metrik etiketi ve rozet metni: serbest metin değil.
        // Sessizce küçültülmez — kaydedilen değer denetimdeki değerle birebir aynı kalsın.
        if (BuildInfo.ENV_KEY.equals(s.key()) && !BuildInfo.ENV_NAME.matcher(val).matches()) {
            throw new IllegalArgumentException(Msg.t(
                    "Ortam adı geçersiz: yalnız küçük harf, rakam ve '-' kullanılabilir (en fazla 40 karakter)",
                    "Invalid environment name: use lower-case letters, digits and '-' only (40 characters at most)"));
        }
        // Tür bazlı yeniden uyarı sıklığı (2026-10-01): 0 (genel aralık) ya da 15–10080 dakika.
        if (ReAlertIntervals.isKey(s.key())) ReAlertIntervals.validate(s.key(), val);
        // Aylık yönetici özeti (2026-10-10): cron / alıcı / hedef aralıkları — hangi uçtan yazılırsa yazılsın aynı kural.
        if (com.sitemonitor.service.report.executive.ExecutiveSummarySettings.isKey(s.key())) {
            com.sitemonitor.service.report.executive.ExecutiveSummarySettings.validate(s.key(), val);
        }
        // Kanal teknik hata raporu görünürlüğü (2026-10-17): takım kimlikleri CSV.
        if (com.sitemonitor.service.techerror.TechErrorReportSettings.isKey(s.key())) {
            com.sitemonitor.service.techerror.TechErrorReportSettings.validate(s.key(), val);
        }
        // Kişi yaşam döngüsü (Y2, 2026-12-03): AD eşitlemesi cron biçimi ve eşik aralıkları.
        if (com.sitemonitor.service.adsync.UserLifecycleSettings.isKey(s.key())) {
            com.sitemonitor.service.adsync.UserLifecycleSettings.validate(s.key(), val);
        }
        // Hatırlatmalar (2026-12-11): gönderim saati HH:mm.
        if (com.sitemonitor.service.reminder.ReminderService.KEY_SEND_TIME.equals(s.key()) && val != null && !val.isBlank()
                && !com.sitemonitor.service.reminder.ReminderRules.validTime(val)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("reminders_send_time",
                    com.sitemonitor.util.Msg.t("Gönderim saati SS:dd biçiminde olmalı (ör. 09:00).",
                            "The send time must be HH:mm (e.g. 09:00)."));
        }
        // Nöbet rutinleri görünürlüğü (2026-11-26): takım kimlikleri CSV.
        if (com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility.isTeamIdsKey(s.key())) {
            com.sitemonitor.service.oncallroutine.OnCallRoutineVisibility.validate(s.key(), val);
        }
        // Grafana panosu + ölçüm aktarıcısı (2026-10-18): kimlik / adres / etiket eşleyicisi / aralıklar — aynı kural her uçta.
        if (com.sitemonitor.service.grafana.GrafanaDashboardSettings.isKey(s.key())) {
            com.sitemonitor.service.grafana.GrafanaDashboardSettings.validate(s.key(), val);
        }
        if (com.sitemonitor.service.metrics.MetricsExportSettings.isKey(s.key())) {
            com.sitemonitor.service.metrics.MetricsExportSettings.validate(s.key(), val);
        }
        // k6 motoru (2026-10-29): GODEBUG izin listesi, User-Agent, ikili yolları, tarama dışı izleme kimlikleri.
        if (K6EngineSettings.isKey(s.key())) K6EngineSettings.validate(s.key(), val);
        // k6 Go tavanları (2026-10-31, k6 inceleme A5): GOMEMLIMIT biçimi / GOMAXPROCS tam sayı — bozuk değer k6'yı
        // açılışta düşürürdü (her koşum ERROR → kurum geneli sahte alarm).
        if (ScriptedResourceLimits.isKey(s.key())) ScriptedResourceLimits.validate(s.key(), val);
        // Dağıtık kontrol türleri (2026-10-29, çok pod Sürüm 3-3): yalnız bilinen sekiz ad — alan hatası distributed_types.
        if (com.sitemonitor.service.checks.DistributedChecks.KEY_TYPES.equals(s.key())) {
            com.sitemonitor.service.checks.CheckJobTypes.validateSetting(val);
        }
        // Veritabanı sorgu izlemesi yerel dilimi (r177 ikinci tur, O-1): IANA dilim adı — alan hatası dbquery_local_timezone.
        if (com.sitemonitor.service.dbquery.DbQueryCheckerService.KEY_LOCAL_TIMEZONE.equals(s.key())
                && !com.sitemonitor.service.dbquery.DbQueryRules.validTimezone(val)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("dbquery_local_timezone", Msg.t(
                    "Saat dilimi tanınmadı — Europe/Istanbul ya da UTC gibi bir IANA dilim adı yazın.",
                    "Unknown time zone — enter an IANA zone name such as Europe/Istanbul or UTC."));
        }
        // Veritabanı bağlantı kimlik devresi (V-A, 2026-12-24): eşik 1–20, bekleme 0–1440 dk — alan hatası TAM anahtar.
        com.sitemonitor.service.dbquery.DbConnectionGuard.validateSetting(s.key(), val);
        // Nabız izleme (2026-11-26): tam sayı ayarlarının kayıt aralığı — alan hatası TAM anahtar (okumada ayrıca sıkıştırılır).
        validateHeartbeatRange(s.key(), val);
        // Kendi kendini izleme (2026-10-11): aralıklar ve alıcı biçimleri — hangi uçtan yazılırsa yazılsın aynı kural.
        if (com.sitemonitor.service.watchdog.WatchdogSettings.isKey(s.key())) {
            com.sitemonitor.service.watchdog.WatchdogSettings.validate(s.key(), val);
        }
        // Kullanıcı adı ön eki (2026-10-21): izinli ön ek / muaf ad biçimi — hangi uçtan yazılırsa yazılsın aynı kural.
        if (com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEY_ALLOWED.equals(s.key())
                || com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEY_EXEMPT.equals(s.key())) {
            try {
                if (com.sitemonitor.service.loginpolicy.UsernamePrefixRule.KEY_ALLOWED.equals(s.key())) {
                    com.sitemonitor.service.loginpolicy.UsernamePrefixRule.normalizePrefixes(val);
                } else {
                    com.sitemonitor.service.loginpolicy.UsernamePrefixRule.normalizeExempt(val);
                }
            } catch (com.sitemonitor.service.loginpolicy.UsernamePrefixRule.InvalidValue iv) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(
                        iv.problem().field(), iv.getMessage());
            }
        }
        // Açık temalar (2026-10-05): CSV'deki her kimlik katalogda olmalı (boş liste = varsayılana dön, yukarıda döndü).
        if (ThemeCatalog.KEY_ENABLED.equals(s.key())) {
            for (String id : ThemeCatalog.parseCsv(val)) {
                if (!ThemeCatalog.isKnown(id)) {
                    throw new IllegalArgumentException(Msg.t("Temalar: bilinmeyen tema: ", "Themes: unknown theme: ") + id);
                }
            }
        }
        // Elle k6 kontrolünün sonuç bekleme süresi (2026-11-15, prod kapısı incelemesi): 1–90 sn — uç istemcinin 120 sn'lik
        // yazma sınırından ÖNCE yanıt vermeli (aksi hâlde kullanıcı "sonuç bilinmiyor" görür, koşum yine olur).
        if (ScriptedCheckerService.MANUAL_WAIT_KEY.equals(s.key())) {
            Integer v = null;
            try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException ignore) { /* aşağıdaki INT kuralı söyler */ }
            if (v != null && (v < ScriptedCheckerService.MANUAL_WAIT_MIN_SEC || v > ScriptedCheckerService.MANUAL_WAIT_MAX_SEC)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("scripted_manual_wait_seconds", Msg.t(
                        "Elle k6 kontrolünün sonuç bekleme süresi 1–90 saniye olmalı: tarayıcı isteği 120 saniyede keser, sunucu ondan önce yanıt vermeli.",
                        "The manual k6 check result wait must be 1–90 seconds: the browser stops waiting at 120 seconds, so the server must answer before that."));
            }
        }
        // Haftalık rapor iade süresi (2026-11-26, P4): 0 (yalnız hafta penceresi) – 60 gün.
        if (WeeklyReportEditRule.KEY.equals(s.key())) {
            Integer v = null;
            try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException ignore) { /* aşağıdaki INT kuralı söyler */ }
            if (v != null && (v < WeeklyReportEditRule.MIN_DAYS || v > WeeklyReportEditRule.MAX_DAYS)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("weekly_rejected_edit_days", Msg.t(
                        "İade edilen raporun düzeltme süresi 0–60 gün olmalı (0 = yalnız içinde bulunulan ve önceki hafta).",
                        "The correction period for a returned report must be 0–60 days (0 = only the current and the previous week)."));
            }
        }
        // Alarm gürültüsü ve ulaşma (İ2, 2026-12-03): titreşim / yükseltme / ağ aralıkları — alan hatası TAM anahtar.
        if (com.sitemonitor.service.noise.AlertNoiseSettings.isKey(s.key())) {
            com.sitemonitor.service.noise.AlertNoiseSettings.validate(s.key(), val);
        }
        // Kuantum geçişi geri sayım eşikleri (2026-12-12, paket E): virgüllü 1–365 gün, en az bir, en çok 12.
        if (com.sitemonitor.service.crypto.PqcNoticeService.KEY_COUNTDOWN_DAYS.equals(s.key())
                && com.sitemonitor.service.crypto.PqcNoticeRules.parseStrict(val) == null) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("pqc_countdown_days", Msg.t(
                    "Geri sayım eşikleri virgülle ayrılmış 1–365 arası tam sayılar olmalı (en az bir, en çok 12; ör. 90,60,30,14,7).",
                    "Countdown thresholds must be comma-separated whole numbers between 1 and 365 (at least one, at most 12; e.g. 90,60,30,14,7)."));
        }
        // Kuantum geçişi takım hazırlık hedefi (2026-12-12, paket F2): 0–100 tam sayı.
        if (com.sitemonitor.service.crypto.PqcTeamScore.KEY_TARGET.equals(s.key())) {
            Integer v = null;
            try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException ignore) { /* aşağıda alan hatası */ }
            if (v == null || v < com.sitemonitor.service.crypto.PqcTeamScore.MIN_TARGET
                    || v > com.sitemonitor.service.crypto.PqcTeamScore.MAX_TARGET) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("pqc_team_target", Msg.t(
                        "Takım hazırlık hedefi 0–100 arası bir tam sayı olmalı.",
                        "The team readiness target must be a whole number between 0 and 100."));
            }
        }
        // Kuantum geçişi iç hedef tarihi (2026-12-24, paket K-D): gerçek gün, bugünden en çok 1 yıl geride, Chrome gününden sonra değil.
        if (com.sitemonitor.service.crypto.PqcTarget.KEY.equals(s.key())) {
            String why = com.sitemonitor.service.crypto.PqcTarget.problem(val,
                    java.time.LocalDate.now(java.time.ZoneId.of("Europe/Istanbul")));
            if (why != null) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("pqc_internal_target_date", Msg.t(
                        "İç hedef tarihi YYYY-AA-GG biçiminde gerçek bir gün olmalı; bugünden en çok bir yıl önce ve "
                                + "15 Mart 2027'den (Chrome kuralı) sonra olamaz. Boş bırakırsanız Chrome günü kullanılır.",
                        "The internal target date must be a real day in YYYY-MM-DD format, at most one year in the past "
                                + "and not after 15 March 2027 (the Chrome rule). Leave it blank to use the Chrome date."));
            }
        }
        // Ara sertifika bitiş bildirimi eşiği (2026-12-03, S1 madde 12): 1–365 gün.
        if (com.sitemonitor.service.certexpiry.IntermediateExpiryNotifier.KEY_DAYS.equals(s.key())) {
            Integer v = null;
            try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException ignore) { /* aşağıdaki INT kuralı söyler */ }
            if (v != null && (v < 1 || v > 365)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("cert_intermediate_notice_days", Msg.t(
                        "Ara sertifika bildirim eşiği 1–365 gün olmalı.",
                        "The intermediate certificate notice threshold must be 1–365 days."));
            }
        }
        // Alan adı aktif kurtarma aralığı (2026-11-15): 0 (pasif) ya da 10 sn – 1 sa.
        if (MonitoringOutageService.DOMAIN_RECOVERY_INTERVAL_KEY.equals(s.key())) {
            Integer v = null;
            try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException ignore) { /* aşağıdaki INT kuralı söyler */ }
            if (v != null && v != 0 && (v < MonitoringOutageService.DOMAIN_RECOVERY_INTERVAL_MIN_MS
                    || v > MonitoringOutageService.DOMAIN_RECOVERY_INTERVAL_MAX_MS)) {
                throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("domain_recovery_interval_ms", Msg.t(
                        "Alan adı kurtarma aralığı 0 (pasif) ya da 10000–3600000 ms olmalı.",
                        "Domain recovery interval must be 0 (passive) or 10000–3600000 ms."));
            }
        }
        switch (s.type()) {
            case INT -> {
                try { Integer.parseInt(val); }
                catch (Exception e) { throw new IllegalArgumentException(s.key() + Msg.t(": tam sayı olmalı", ": must be a whole number")); }
            }
            case DOUBLE -> {
                try { Double.parseDouble(val); }
                catch (Exception e) { throw new IllegalArgumentException(s.key() + Msg.t(": sayı olmalı", ": must be a number")); }
            }
            case BOOL -> {
                if (!val.equalsIgnoreCase("true") && !val.equalsIgnoreCase("false"))
                    throw new IllegalArgumentException(s.key() + Msg.t(": true/false olmalı", ": must be true/false"));
            }
            case ENUM -> {
                if (!s.enumOptions().contains(val))
                    throw new IllegalArgumentException(s.key() + Msg.t(": geçersiz değer (", ": invalid value (") + s.enumOptions() + ")");
            }
            default -> { /* STRING, CSV — serbest */ }
        }
    }

    /**
     * Nabız izleme tam sayı ayarlarının kayıt aralığı (2026-11-26) — {@code HeartbeatSettings} sabitleri tek kaynak. Aralık
     * dışı değer kaydedilmez (okuyan kod ayrıca sıkıştırır: bozuk bir değer alımı durdurmaz). Sayı olmayan değeri aşağıdaki
     * INT kuralı söyler. Anahtar → {alt, üst, TR etiket, EN etiket}.
     */
    static final Map<String, Object[]> HEARTBEAT_RANGES = Map.of(
            com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_IP_PER_MINUTE, new Object[]{
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_IP_PER_MINUTE,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MAX_IP_PER_MINUTE,
                    "IP başına dakikalık sinyal sınırı", "per-IP signals per minute"},
            com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MONITOR_PER_MINUTE, new Object[]{
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_MONITOR_PER_MINUTE,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MAX_MONITOR_PER_MINUTE,
                    "izleme başına dakikalık sinyal sınırı", "per-monitor signals per minute"},
            com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_AUTH_FAIL, new Object[]{
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_AUTH_FAIL,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MAX_AUTH_FAIL,
                    "IP başına 10 dakikadaki geçersiz anahtar sınırı", "per-IP invalid keys per 10 minutes"},
            com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MAX_MESSAGE, new Object[]{
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_MAX_MESSAGE,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MAX_MAX_MESSAGE,
                    "saklanan ileti uzunluğu (0 = ileti saklanmaz)", "stored message length (0 = no message is stored)"},
            com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_SILENCE_MINUTES, new Object[]{
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_SILENCE_MINUTES,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MAX_SILENCE_MINUTES,
                    "alım sessizliği koruması dakikası (0 = kapalı)", "ingestion silence guard minutes (0 = off)"},
            com.sitemonitor.service.heartbeat.HeartbeatSettings.KEY_MAX_KEY_OVERLAP_HOURS, new Object[]{
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MIN_MAX_KEY_OVERLAP_HOURS,
                    com.sitemonitor.service.heartbeat.HeartbeatSettings.MAX_MAX_KEY_OVERLAP_HOURS,
                    "anahtar yenilemede eski anahtarın en uzun geçerlilik süresi (saat)",
                    "longest validity of the previous key after rotation (hours)"});

    private static void validateHeartbeatRange(String key, String val) {
        Object[] r = HEARTBEAT_RANGES.get(key);
        if (r == null) return;
        int v;
        try { v = Integer.parseInt(val.trim()); } catch (NumberFormatException e) { return; }   // INT kuralı söyler
        int min = (Integer) r[0], max = (Integer) r[1];
        if (v < min || v > max) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(key, Msg.t(
                    "Nabız izleme: " + r[2] + " " + min + "–" + max + " arasında olmalı (girilen: " + v + ").",
                    "Heartbeat monitoring: " + r[3] + " must be between " + min + " and " + max + " (entered: " + v + ")."));
        }
    }

    /** logging.level.* override'larını Logback'e canlı uygular (com.sitemonitor + .mail). */
    private void applyLogLevel() {
        try {
            String lvl = resolve(LOG_LEVEL_KEY);
            if (lvl != null && !lvl.isBlank()) {
                ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("com.sitemonitor"))
                        .setLevel(ch.qos.logback.classic.Level.valueOf(lvl.trim().toUpperCase()));
            }
            // Mail logger: override varsa uygula, yoksa null → parent'tan (com.sitemonitor) miras al.
            // Böylece ekrandan mail TRACE'i aç/kapat uygulama-geneli TRACE'e geçmeden canlı yapılır.
            String mailLvl = resolve(MAIL_LOG_LEVEL_KEY);
            ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("com.sitemonitor.mail"))
                    .setLevel((mailLvl == null || mailLvl.isBlank())
                            ? null
                            : ch.qos.logback.classic.Level.valueOf(mailLvl.trim().toUpperCase()));
        } catch (Exception e) {
            log.debug("applyLogLevel skipped: {}", e.getMessage());
        }
    }

    private String now() { return ISO.format(Instant.now()); }
}
