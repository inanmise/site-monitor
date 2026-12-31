package com.sitemonitor.service;

import com.sitemonitor.model.SmtpSettings;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.mail.MailKit;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Site Monitor'ün gönderdiği HER e-posta türünün örnek çıktısı (e-posta yeniden tasarımı 2026-09-26).
 * Galeri ({@link EmailGalleryTest}) ve sözleşme testi ({@link EmailResponsiveContractTest}) aynı
 * listeyi kullanır — yeni bir e-posta türü eklendiğinde BURAYA da eklenmezse iki kapı da onu görmez.
 *
 * <p>Veri yer tutucudur ({@code example.com}, {@code Takım A}); zorlayıcı örnekler bilinçlidir:
 * 80 karakterlik host adları, uzun URL/tarayıcı imzaları, Türkçe karakterler, 8+ DNS değeri,
 * tam haftalık erişilebilirlik, bulgulu envanter.
 */
final class EmailSamples {

    /** Tek örnek: {@code family} sözleşme gruplaması, {@code logo} marka logosu varyantı (ok/warning/critical). */
    record Sample(String slug, String family, String title, String html, String text, String logo) { }

    static final String BASE = "https://sitemonitor.example.com";
    static final String LONG_HOST = "very-long-subdomain-name-for-stress-testing.internal-services.region-a.example.com";
    static final String LONG_URL = "https://portal.example.com/app/very/long/path/segment/that/keeps/going/and/going/index.html?query=parametre&ikinci=değer";
    static final String LONG_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36 Edg/129.0.0.0";
    static final String TR = "Ödeme Ağ Geçidi — İşlem Şüphesi (ğüşıöç İĞÜŞÖÇ)";

    final EmailNotificationService svc;
    final EmailTemplateBuilder tb;
    final SmtpMailService smtp;
    private final SmtpSettings smtpSettings;

    EmailSamples() {
        AppSettingsService appSettings = mock(AppSettingsService.class);
        lenient().when(appSettings.getString(any(), any())).thenAnswer(inv -> BASE);
        SmtpSettingsService settingsService = mock(SmtpSettingsService.class);
        smtpSettings = new SmtpSettings();
        smtpSettings.setEnabled(true);
        smtpSettings.setHost("smtp.example.com");
        smtpSettings.setPort(587);
        smtpSettings.setStartTlsEnable(true);
        lenient().when(settingsService.getOrDefaults()).thenReturn(smtpSettings);
        tb = new EmailTemplateBuilder(appSettings);
        ReflectionTestUtils.setField(tb, "appBaseUrl", BASE);
        smtp = new SmtpMailService(settingsService);
        svc = new EmailNotificationService(settingsService, smtp, mock(NotificationLogRepository.class), appSettings, tb);
        ReflectionTestUtils.setField(svc, "appBaseUrl", BASE);
    }

    private final List<Sample> out = new ArrayList<>();

    private void add(String slug, String family, String title, String html, String text, String logo) {
        out.add(new Sample(slug, family, title, html, text, logo));
    }

    /** Yalnız HTML dönen kurucular: metin MailDoc'un kaydından (gönderim hunisinin kullandığı yol). */
    private void addHtml(String slug, String family, String title, String html, String logo) {
        add(slug, family, title, html, MailKit.plainTextFor(html), logo);
    }

    private void alert(String slug, String title, String message, String domain, String level, String type, Integer days,
                       Map<String, Object> ctx) {
        add(slug, "alert", title, svc.buildAlertEmailHtml(title, message, domain, level, type, days, ctx),
                svc.buildAlertEmailText(title, message, domain, level, type, days, ctx), BrandMailAssets.variantForLevel(level));
    }

    private void resolved(String slug, String title, String domain, String type, String level, String by, String at, String created,
                          Map<String, Object> ctx, String team, EmailNotificationService.UptimeSummary up) {
        add(slug, "resolved", title, svc.buildResolutionEmailHtml(domain, type, level, null, by, at, created, ctx, team, up),
                svc.buildResolutionEmailText(domain, type, by, at, created, ctx), "ok");
    }

    /** Sayfa Hızı alarm bağlamı (2026-11-14): eşik tablosu TSV'si, faz süreleri, kısmi ölçüm, en ağır kaynaklar. */
    private static Map<String, Object> pageSpeedCtx() {
        return map("monitor_name", "Ödeme portalı", "url", LONG_URL, "monitor_id", 61L, "response_ms", 6200, "ttfb_ms", 410,
                "total_bytes", 3_480_000L, "request_count", 142, "breached_metrics", List.of("LOAD", "JS"),
                "ps_thresholds", "LOAD\t3000\t6200\t1\t0\nTTFB\t800\t410\t0\t0\nSIZE\t4000\t3398\t0\t1\n"
                        + "JS\t800\t1450\t1\t1\nTHIRD\t500\t\t0\t0",
                "ps_phases", "dns\t12\nconnect\t28\ntls\t46\nserver\t310\ndownload\t180",
                "ps_partial", true,
                "heavy_rows", "JS\thttps://cdn.example.com/bundle/main.9f3a.js?v=*****\t820\nIMG\t" + LONG_URL + "/hero.jpg\t610\n"
                        + "FONT\thttps://fonts.example.com/inter.woff2\t96",
                "heavy_total", 142, "checked_at", "2026-09-26T07:00:00", "team_name", "Takım A", "alert_event_id", 97L);
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    private static List<Map<String, Object>> attempts(int n, String err) {
        List<Map<String, Object>> l = new ArrayList<>();
        for (int i = 1; i <= n; i++) l.add(map("attempt", i, "checked_at", "2026-09-26T07:0" + i + ":30", "status", "down", "error", err));
        return l;
    }

    List<Sample> all() {
        out.clear();
        alerts();
        resolutions();
        storms();
        admin();
        issues();
        reminders();
        incidents();
        weekly();
        reports();
        noc();
        systemMaintenance();
        loginCode();
        alertForward();
        oncallWeekly();
        oncallStartReminder();
        mydashSummary();
        oncallRoutine();
        reminderModule();
        intermediateExpiry();
        dbPasswordExpiry();
        pqcNotices();
        userLifecycle();
        alertNoise();
        addHtml("smtp-test", "smtp", "[Site Monitor] SMTP test e-postası", smtp.buildTestHtml(smtpSettings), "ok");
        return List.copyOf(out);
    }

    // ── Kodla giriş e-postası (2026-10-02) ──────────────────────────────────

    /** Örnek kod sabit ("004219" — baştaki sıfırlar korunur); uzun ad + uzun tarayıcı imzası + IPv6. */
    static final String LOGIN_SAMPLE_CODE = "004219";

    private void loginCode() {
        var info = new com.sitemonitor.service.mail.LoginCodeMail.Info("Kişi A (" + TR + ")", LOGIN_SAMPLE_CODE, 45,
                "02.10.2026 14:05:09", "2001:db8:85a3::8a2e:370:7334",
                UserAgentSummary.labelOf(LONG_UA));
        var m = com.sitemonitor.service.mail.LoginCodeMail.build(info);
        add("login-code", "admin", com.sitemonitor.service.mail.LoginCodeMail.subject(), m.html(), m.text(), "ok");
    }

    // ── Ara sertifika bitiş bildirimi (2026-12-03, S1 madde 12) ─────────────

    /** Bugün dolan + 12 gün sonra dolan iki ara sertifika; uzun host, uzun X.500 konusu, uzun takım adı. */
    // ── Kişi yaşam döngüsü (Y2, 2026-12-03) ────────────────────────────────

    /**
     * AD eşitlemesi: pasife alınan hesaplar (global görünüm + takım yöneticisi görünümü, gerçek uzunlukta AD adları,
     * kritik etki, bağlama hesabı uyarısı) ve eşikte durdurulan tur. Erişim paylaşımı süresi: sahip takım yöneticisi
     * ve paylaşım alan kişi görünümü.
     */
    private void userLifecycle() {
        String longName = "Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)";
        var people = List.of(
                new com.sitemonitor.service.mail.AdAccountSyncMail.Person("N60146", longName, "DISABLED",
                        "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")",
                        List.of("7/24 arama listesinde tek kişi (Ödeme Sistemleri)", "Eskalasyon kişisi · KRİTİK (Kart)",
                                "Nöbet çizelgesinde (Ödeme Sistemleri)"), 1),
                new com.sitemonitor.service.mail.AdAccountSyncMail.Person("N70211", "Mehmet Demir", "NOT_FOUND", "Kart",
                        List.of(), 0),
                new com.sitemonitor.service.mail.AdAccountSyncMail.Person("N80999", "Zeynep Kaya", "EXPIRED", null,
                        List.of("Bildirim grubunun tek etkin adresi (Ödeme Duyuruları)"), 0));
        var global = com.sitemonitor.service.mail.AdAccountSyncMail.deactivated("Sistem Yöneticisi", people, true,
                "Bağlama hesabının parolası 5 gün içinde doluyor — süresi dolarsa AD girişleri ve eşitleme durur.", BASE);
        add("admin-ad-sync-deactivated", "admin", com.sitemonitor.service.mail.AdAccountSyncMail.subjectDeactivated(people.size()),
                global.html(), global.text(), "warn");
        var manager = com.sitemonitor.service.mail.AdAccountSyncMail.deactivated(longName, people.subList(0, 1), false, null, BASE);
        add("admin-ad-sync-deactivated-manager", "admin", com.sitemonitor.service.mail.AdAccountSyncMail.subjectDeactivated(1),
                manager.html(), manager.text(), "warn");
        var aborted = com.sitemonitor.service.mail.AdAccountSyncMail.aborted("Sistem Yöneticisi", 42, 180, 10, 5, people, BASE);
        add("admin-ad-sync-aborted", "admin", com.sitemonitor.service.mail.AdAccountSyncMail.subjectAborted(),
                aborted.html(), aborted.text(), "warn");

        var rows = List.of(
                new com.sitemonitor.service.mail.TeamAccessExpiryMail.Row("Dijital Kanallar Mobil Bankacılık (" + TR + ")",
                        "Takım: Kart Operasyonları ve Müşteri Deneyimi Uygulama Destek", "EDIT", "2026-12-04", 1),
                new com.sitemonitor.service.mail.TeamAccessExpiryMail.Row("Ödeme Sistemleri", "Kişi: " + longName, "VIEW",
                        "2026-12-09", 6));
        var owner = com.sitemonitor.service.mail.TeamAccessExpiryMail.build("Takım Lideri", rows, false, BASE);
        add("reminder-team-access-expiry", "reminder", com.sitemonitor.service.mail.TeamAccessExpiryMail.subject(rows),
                owner.html(), owner.text(), "ok");
        var grantee = com.sitemonitor.service.mail.TeamAccessExpiryMail.build(longName, rows.subList(1, 2), true, BASE);
        add("reminder-team-access-expiry-grantee", "reminder", com.sitemonitor.service.mail.TeamAccessExpiryMail.subject(rows.subList(1, 2)),
                grantee.html(), grantee.text(), "ok");
    }

    /** V-A — veritabanı hesabının parolası 3 gün sonra doluyor (uzun bağlantı / takım adı). */
    private void dbPasswordExpiry() {
        var info = new com.sitemonitor.service.mail.DbPasswordExpiryMail.Info(
                "Sipariş ve Ödeme Veritabanı — Salt Okunur İzleme Hesabı (Üretim)", "ORACLE", LONG_HOST, 1521, "ORCLPDB1",
                "2026-12-27T09:00:00", 3);
        var m = com.sitemonitor.service.mail.DbPasswordExpiryMail.build(
                "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")", info, "https://sitemonitor.example.com");
        add("dbquery-password-expiry", "reminder", com.sitemonitor.service.mail.DbPasswordExpiryMail.subject(info.connectionName(), 3),
                m.html(), m.text(), "warn");
    }

    private void intermediateExpiry() {
        var rows = List.of(
                new com.sitemonitor.service.mail.IntermediateExpiryMail.Row(LONG_HOST,
                        "CN=Kurumsal Ara Sertifika Otoritesi G3 (Uzun Bölüm Adı / Birim),O=Örnek Banka A.Ş.,C=TR",
                        "2026-12-03T20:00:00", 0),
                new com.sitemonitor.service.mail.IntermediateExpiryMail.Row("odeme.example.com.tr",
                        "CN=Örnek Ara CA,O=Örnek", "2026-12-15T09:00:00", 12));
        var m = com.sitemonitor.service.mail.IntermediateExpiryMail.build(TR, rows, "https://sitemonitor.example.com");
        add("cert-intermediate-expiry", "reminder", com.sitemonitor.service.mail.IntermediateExpiryMail.subject(TR, rows),
                m.html(), m.text(), "warn");
    }

    // ── Kuantum geçişi paket E (2026-12-12) ─────────────────────────────────

    /** Geri sayım (TR + EN; uzun takım adı, 32 satır → "N tane daha") ve gerileme (Hazır → Kritik, Kısmi → Risk). */
    private void pqcNotices() {
        String team = "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")";
        var rows = new java.util.ArrayList<com.sitemonitor.service.mail.PqcNoticeMail.Row>();
        rows.add(new com.sitemonitor.service.mail.PqcNoticeMail.Row(LONG_HOST, 443, 1, null, "CRITICAL",
                "CN=Örnek Genel Sunucu CA ECC P-256 G2 (Uzun Bölüm Adı),O=Örnek Güven Hizmetleri A.Ş.,C=TR"));
        for (int i = 0; i < 31; i++) {
            rows.add(new com.sitemonitor.service.mail.PqcNoticeMail.Row("uc" + i + ".example.com.tr", 8443, 2, null, "CRITICAL",
                    "CN=Örnek ECC CA"));
        }
        var cd = com.sitemonitor.service.mail.PqcNoticeMail.countdown(team, 90, 90, rows, rows.size(), BASE, false);
        add("pqc-countdown", "reminder", com.sitemonitor.service.mail.PqcNoticeMail.countdownSubject(team, 90, rows.size(), false),
                cd.html(), cd.text(), "warn");
        var cdEn = com.sitemonitor.service.mail.PqcNoticeMail.countdown(team, 14, 14, rows.subList(0, 3), 3, BASE, true);
        add("pqc-countdown-en", "reminder", com.sitemonitor.service.mail.PqcNoticeMail.countdownSubject(team, 14, 3, true),
                cdEn.html(), cdEn.text(), "critical");
        var reg = List.of(
                new com.sitemonitor.service.mail.PqcNoticeMail.Row(LONG_HOST, 443, 1, "READY", "CRITICAL",
                        "CN=Örnek Genel Sunucu CA ECC P-256 G2,O=Örnek Güven Hizmetleri A.Ş.,C=TR"),
                new com.sitemonitor.service.mail.PqcNoticeMail.Row("odeme.example.com.tr", 443, 2, "PARTIAL", "RISK", null));
        var rm = com.sitemonitor.service.mail.PqcNoticeMail.regression(team, reg, BASE, false);
        add("pqc-regression", "alert", com.sitemonitor.service.mail.PqcNoticeMail.regressionSubject(team, reg, false),
                rm.html(), rm.text(), "critical");
        // Paket G1 (2026-12-12): düzelme bildirimi (Kritik / Risk → Hazır) ve haftalık takım özeti (TR + EN)
        var rec = List.of(
                new com.sitemonitor.service.mail.PqcNoticeMail.Row(LONG_HOST, 443, 1, "CRITICAL", "READY",
                        "CN=Örnek Genel Sunucu CA RSA 4096 G3,O=Örnek Güven Hizmetleri A.Ş.,C=TR"),
                new com.sitemonitor.service.mail.PqcNoticeMail.Row("odeme.example.com.tr", 443, 2, "RISK", "READY", null));
        var rcm = com.sitemonitor.service.mail.PqcNoticeMail.recovery(team, rec, BASE, false);
        add("pqc-recovery", "resolved", com.sitemonitor.service.mail.PqcNoticeMail.recoverySubject(team, rec, false),
                rcm.html(), rcm.text(), "ok");
        var levels = new java.util.LinkedHashMap<String, Integer>();
        levels.put("CRITICAL", 4); levels.put("RISK", 2); levels.put("PARTIAL", 6); levels.put("READY", 31); levels.put("UNKNOWN", 3);
        var top = new java.util.ArrayList<com.sitemonitor.service.mail.PqcWeeklyMail.Row>();
        top.add(new com.sitemonitor.service.mail.PqcWeeklyMail.Row(LONG_HOST, 443, 1,
                "CN=Örnek Genel Sunucu CA ECC P-256 G2 (Uzun Bölüm Adı),O=Örnek Güven Hizmetleri A.Ş.,C=TR"));
        for (int i = 0; i < 4; i++) {
            top.add(new com.sitemonitor.service.mail.PqcWeeklyMail.Row("kritik" + i + ".example.com.tr", 8443, 2, "CN=Örnek ECC CA"));
        }
        var wk = new com.sitemonitor.service.mail.PqcWeeklyMail.Summary(levels, 46, 93,
                new com.sitemonitor.service.mail.PqcWeeklyMail.Delta("ok", 4, 6, 31, 28), 3, 1, top);
        var wm = com.sitemonitor.service.mail.PqcWeeklyMail.build(team, wk, BASE, false);
        add("pqc-weekly", "report", com.sitemonitor.service.mail.PqcWeeklyMail.subject(team, wk, false), wm.html(), wm.text(), "warn");
        var wkEn = new com.sitemonitor.service.mail.PqcWeeklyMail.Summary(levels, 46, 93,
                com.sitemonitor.service.mail.PqcWeeklyMail.Delta.unreadable(), null, null, top.subList(0, 2));
        var wmEn = com.sitemonitor.service.mail.PqcWeeklyMail.build(team, wkEn, BASE, true);
        add("pqc-weekly-en", "report", com.sitemonitor.service.mail.PqcWeeklyMail.subject(team, wkEn, true), wmEn.html(), wmEn.text(), "warn");
    }

    // ── Gürültü ve ulaşma (İ2, 2026-12-03) ──────────────────────────────────

    /**
     * Titreşim özeti (uzun takım adı, açık + kapanmış alarmlar), kimseye ulaşmayan alarm (lider + nöbetçi ve global
     * yönetici kitleleri) ve bakım sonu doğrulaması (sağlıklı / sorunlu / denetlenemeyen, açık alarm).
     */
    private void alertNoise() {
        String team = "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")";
        var rows = List.of(
                new com.sitemonitor.service.mail.AlertNoiseMails.FlapRow(4211L, "https://odeme.example.com.tr/saglik", "HTTP_DOWN",
                        "HIGH", "2026-12-03T07:05:00", true),
                new com.sitemonitor.service.mail.AlertNoiseMails.FlapRow(4215L, "10.20.30.40:1521", "PORT_DOWN",
                        "CRITICAL", "2026-12-03T07:22:00", false));
        String hour = "03.12.2026 10:00";
        var flap = com.sitemonitor.service.mail.AlertNoiseMails.flapDigest(team, hour, rows, 3, BASE);
        add("alert-flap-digest", "alert", com.sitemonitor.service.mail.AlertNoiseMails.flapSubject(team, hour, 7),
                flap.html(), flap.text(), "warn");
        var un = com.sitemonitor.service.mail.AlertNoiseMails.unreached(4300L, "odeme.example.com.tr", "HTTP_DOWN", "CRITICAL",
                "2026-12-03T06:40:00", List.of(team), List.of("SKIPPED: e-posta kanalı kapalı", "Push gönderilmedi"),
                "LEADER_ONCALL", BASE);
        add("alert-unreached", "alert", com.sitemonitor.service.mail.AlertNoiseMails.unreachedSubject("odeme.example.com.tr", 4300L),
                un.html(), un.text(), "critical");
        var unAdmins = com.sitemonitor.service.mail.AlertNoiseMails.unreached(4301L, "10.20.30.40:1521", "PORT_DOWN", "HIGH",
                "2026-12-03T06:45:00", List.of(team), List.of(), "GLOBAL_ADMINS", BASE);
        add("alert-unreached-admins", "alert", com.sitemonitor.service.mail.AlertNoiseMails.unreachedSubject("10.20.30.40:1521", 4301L),
                unAdmins.html(), unAdmins.text(), "critical");
        var vrows = List.of(
                new com.sitemonitor.service.mail.AlertNoiseMails.VerifyRow("Ödeme Ağ Geçidi Sağlık Kontrolü (Canlı Ortam)", "HTTP",
                        "healthy", "2026-12-03T08:02:00"),
                new com.sitemonitor.service.mail.AlertNoiseMails.VerifyRow("Kart Doğrulama Veritabanı Portu", "Port", "failing",
                        "2026-12-03T08:03:00"),
                new com.sitemonitor.service.mail.AlertNoiseMails.VerifyRow("Gece Raporu Sentetik Senaryosu", "Sentetik", "unchecked", null));
        String window = "Kart altyapısı sürüm geçişi — " + TR;
        var verify = com.sitemonitor.service.mail.AlertNoiseMails.verifySummary(window, "2026-12-03T08:00:00", vrows, 2, 0, BASE);
        add("maintenance-verify-summary", "reminder", com.sitemonitor.service.mail.AlertNoiseMails.verifySubject(window, 1, 1),
                verify.html(), verify.text(), "warn");
    }

    // ── Haftalık nöbet bildirimi (2026-11-15) ───────────────────────────────

    /**
     * Haftanın üç parçası: uzun adlı nöbetçi (telefon + e-posta), hafta ortasında PASİF kişiye yer değiştirme (iletişim
     * yazılmaz) ve rotasyonla dönüş; uzun takım adı. TR (takım posta kutusu dili) ve EN (önizleme).
     */
    private void oncallWeekly() {
        java.time.Instant from = java.time.Instant.parse("2026-11-16T05:30:00Z");
        var a = new com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.Person(
                "Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)", "+90 532 000 00 11",
                "aysegul.karaosmanoglu@example.com", true, false);
        var b = new com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.Person("Mehmet Demir", "+90 533 000 00 22",
                "mehmet.demir@example.com", false, false);
        var segs = List.of(
                new com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.Segment(from, java.time.Instant.parse("2026-11-18T06:00:00Z"), a, false),
                new com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.Segment(java.time.Instant.parse("2026-11-18T06:00:00Z"),
                        java.time.Instant.parse("2026-11-19T06:00:00Z"), b, true),
                new com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.Segment(java.time.Instant.parse("2026-11-19T06:00:00Z"),
                        java.time.Instant.parse("2026-11-23T05:30:00Z"), a, false));
        var info = new com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.Info(
                "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")", from,
                java.time.Instant.parse("2026-11-23T05:30:00Z"), segs, BASE);
        var tr = com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.build(info, false);
        add("reminder-oncall-weekly", "reminder", com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.subject(info.teamName(), from, false),
                tr.html(), tr.text(), "ok");
        var en = com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.build(info, true);
        add("reminder-oncall-weekly-en", "reminder", com.sitemonitor.service.mail.OnCallWeeklyNoticeMail.subject(info.teamName(), from, true),
                en.html(), en.text(), "ok");
    }

    /** Kişisel nöbet başlangıç hatırlatması (İ3 §12, 2026-12-03): uzun takım adı, açık alarm sayısı; TR + EN. */
    private void oncallStartReminder() {
        var info = new com.sitemonitor.service.mail.OnCallStartReminderMail.Info(
                "Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)",
                "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")",
                java.time.Instant.parse("2026-12-07T06:00:00Z"), java.time.Instant.parse("2026-12-14T06:00:00Z"), 60, 3L, BASE);
        var tr = com.sitemonitor.service.mail.OnCallStartReminderMail.build(info, false);
        add("reminder-oncall-start", "reminder", com.sitemonitor.service.mail.OnCallStartReminderMail.subject(info, false),
                tr.html(), tr.text(), "ok");
        var en = com.sitemonitor.service.mail.OnCallStartReminderMail.build(info, true);
        add("reminder-oncall-start-en", "reminder", com.sitemonitor.service.mail.OnCallStartReminderMail.subject(info, true),
                en.html(), en.text(), "ok");
    }

    // ── Kişisel Panom sabah özeti (P-D, 2026-12-25) ─────────────────────────

    /** Alarm + izleme + sertifika blokları, kısmi izleme okuması, kayıtlı görünüm + eksik görünüm (TR + EN). */
    private void mydashSummary() {
        String team = "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")";
        var alerts = com.sitemonitor.service.mydash.MydashSummary.Block.ok(new com.sitemonitor.service.mydash.MydashSummary.AlertsData(
                7, 1, 2, 4, 5, List.of(
                new com.sitemonitor.service.mydash.MydashSummary.AlertRow("http", "odeme-gecidi.bankacilik-hizmetleri.example.com.tr",
                        "CRITICAL", "2026-12-25T03:10:00", false),
                new com.sitemonitor.service.mydash.MydashSummary.AlertRow("ping", "10.20.30.40", "HIGH", "2026-12-24T21:45:00", true))));
        var monitors = com.sitemonitor.service.mydash.MydashSummary.Block.ok(new com.sitemonitor.service.mydash.MydashSummary.MonitorsData(
                184, 2, 1, 3, 99.4, List.of(
                new com.sitemonitor.service.mydash.MydashSummary.MonitorRow("http", "Mobil şube giriş sayfası (" + TR + ")", "down", team),
                new com.sitemonitor.service.mydash.MydashSummary.MonitorRow("dns", "musteri-portali.example.com", "stale", team)), true));
        var certs = com.sitemonitor.service.mydash.MydashSummary.Block.ok(new com.sitemonitor.service.mydash.MydashSummary.CertsData(
                96, 1, 2, 5, 0, List.of(
                new com.sitemonitor.service.mydash.MydashSummary.CertRow("eski-portal.example.com", -2, team),
                new com.sitemonitor.service.mydash.MydashSummary.CertRow("odeme.example.com", 6, team))));
        var summary = new com.sitemonitor.service.mydash.MydashSummary("Sabah panosu", false, alerts, monitors, certs, 2,
                List.of(new com.sitemonitor.service.mydash.MydashSummary.ViewLink("http", "Kritik ödeme siteleri",
                        BASE + "/?tab=http&stat=down")), 1);
        var info = new com.sitemonitor.service.mail.MydashSummaryMail.Info(summary,
                "Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)",
                java.time.LocalDate.of(2026, 12, 25), BASE);
        var tr = com.sitemonitor.service.mail.MydashSummaryMail.build(info, false);
        add("mydash-summary", "reminder", com.sitemonitor.service.mail.MydashSummaryMail.subject(info.day(), false),
                tr.html(), tr.text(), "ok");
        var en = com.sitemonitor.service.mail.MydashSummaryMail.build(info, true);
        add("mydash-summary-en", "reminder", com.sitemonitor.service.mail.MydashSummaryMail.subject(info.day(), true),
                en.html(), en.text(), "ok");
    }

    // ── Hatırlatmalar (2026-12-11) ──────────────────────────────────────────

    /** Gecikmiş + acil + notlu + bağlantılı takım hatırlatması (TR + EN), yöneticiye yükseltme ve geçerlilik sorusu. */
    private void reminderModule() {
        String team = "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")";
        var over = new com.sitemonitor.service.mail.ReminderMail.Info("OVERDUE", 42L,
                "Ödeme ağ geçidi SSL sertifikasını ve ara sertifika zincirini yenile", "Satır 1: CSR hazır.\nSatır 2: <b>kaçış</b> denemesi & onay",
                "https://wiki.example.com/sertifika?adim=2", "Sözleşmeler", "HIGH", true, "02.03.2027 14:30", -3, team, false, 5, 3, BASE);
        var tr = com.sitemonitor.service.mail.ReminderMail.build(over, false);
        add("reminder-overdue-tr", "reminder", com.sitemonitor.service.mail.ReminderMail.subject(over, false), tr.html(), tr.text(), "warn");
        var en = com.sitemonitor.service.mail.ReminderMail.build(over, true);
        add("reminder-overdue-en", "reminder", com.sitemonitor.service.mail.ReminderMail.subject(over, true), en.html(), en.text(), "warn");
        var esc = new com.sitemonitor.service.mail.ReminderMail.Info("ESCALATE", 42L, "Lisans yenileme", null, null, null, "NONE",
                false, "01.03.2027 09:00", -3, team, false, 0, 0, BASE);
        var e = com.sitemonitor.service.mail.ReminderMail.build(esc, false);
        add("reminder-escalate-tr", "reminder", com.sitemonitor.service.mail.ReminderMail.subject(esc, false), e.html(), e.text(), "warn");
        var val = new com.sitemonitor.service.mail.ReminderMail.Info("VALIDITY", 43L, "Yıllık sözleşme gözden geçirme", null, null,
                null, "LOW", false, null, 0, null, true, 0, 0, BASE);
        var v = com.sitemonitor.service.mail.ReminderMail.build(val, false);
        add("reminder-validity-tr", "reminder", com.sitemonitor.service.mail.ReminderMail.subject(val, false), v.html(), v.text(), "ok");
    }

    // ── Nöbet rutini (2026-11-26) ───────────────────────────────────────────

    /**
     * Tamamlama (TR + EN): uzun takım / kişi adları, atlanan görev, bugün ve önceki günlerden sorun, gün notu, hafta
     * özeti, geç + güncellendi bayrakları. Devir (TR): gün tablosu, haftalık / aylık görevler, açık sorunlar, devir notu.
     */
    private void oncallRoutine() {
        String team = "Dijital Kanallar Mobil Bankacılık Uygulama Geliştirme (" + TR + ")";
        String person = "Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)";
        java.time.LocalDate day = java.time.LocalDate.parse("2026-11-26");
        var skipped = List.of(new com.sitemonitor.service.mail.OnCallRoutineMail.Skipped("Sabah kontrolleri",
                "Toplu işlem kuyruklarının ve gece sonu raporlarının kontrolü", "Rapor sunucusu bakımda — 14:00'te tekrar bakılacak"));
        var today = List.of(new com.sitemonitor.service.mail.OnCallRoutineMail.Problem("HIGH",
                "Ödeme ağ geçidi sağlık ekranı", "2026-11-26", "Kart işlemlerinde zaman aşımı oranı %3 — ilgili ekip arandı"));
        var older = List.of(new com.sitemonitor.service.mail.OnCallRoutineMail.Problem("LOW",
                "Disk doluluk kontrolü", "2026-11-24", "Log diski %81 — temizlik talebi açıldı"));
        var done = new com.sitemonitor.service.mail.OnCallRoutineMail.Completion(team, 7L, day, person,
                java.time.Instant.parse("2026-11-26T07:42:00Z"), "Mehmet Demir", 12, 11, 1, 1, 2, 2, true, true, skipped,
                today, older, "Gün sakin geçti; ödeme ağ geçidi takip ediliyor.", 3, 5, BASE);
        var tr = com.sitemonitor.service.mail.OnCallRoutineMail.completion(done, false);
        add("oncall-routine-done-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineMail.completionSubject(done, false),
                tr.html(), tr.text(), "ok");
        var en = com.sitemonitor.service.mail.OnCallRoutineMail.completion(done, true);
        add("oncall-routine-done-en", "reminder", com.sitemonitor.service.mail.OnCallRoutineMail.completionSubject(done, true),
                en.html(), en.text(), "ok");

        java.time.LocalDate from = java.time.LocalDate.parse("2026-11-16");
        java.time.LocalDate to = java.time.LocalDate.parse("2026-11-22");
        var days = List.of(
                new com.sitemonitor.service.mail.OnCallRoutineMail.HandoverDay(from, "COMPLETED", 12, 12, 0, 0, person),
                new com.sitemonitor.service.mail.OnCallRoutineMail.HandoverDay(from.plusDays(1), "COMPLETED_PARTIAL", 11, 12, 1, 1, "Mehmet Demir"),
                new com.sitemonitor.service.mail.OnCallRoutineMail.HandoverDay(from.plusDays(2), "MISSED", null, null, null, null, null),
                new com.sitemonitor.service.mail.OnCallRoutineMail.HandoverDay(from.plusDays(5), "NOT_WORKDAY", null, null, null, null, null));
        var items = List.of(new com.sitemonitor.service.mail.OnCallRoutineMail.PeriodItem("Haftalık yedek geri yükleme denemesi", "DONE"),
                new com.sitemonitor.service.mail.OnCallRoutineMail.PeriodItem("Aylık erişim gözden geçirmesi", "MISSED"));
        var ho = new com.sitemonitor.service.mail.OnCallRoutineMail.Handover(team, 7L, from, to, List.of(person, "Mehmet Demir"),
                "Zeynep Kaya", 5, 3, 1, 4, 2, days, items, List.of(today.get(0), older.get(0)),
                "Ödeme ağ geçidi zaman aşımı takibi sürüyor; Pazartesi sabahı ilgili ekiple görüşülecek.",
                List.<String[]>of(new String[] {"2026-11-17", "Rapor sunucusu bakımda kaldı.", "Mehmet Demir"}), BASE);
        var hoTr = com.sitemonitor.service.mail.OnCallRoutineMail.handover(ho, false);
        add("oncall-routine-handover-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineMail.handoverSubject(team, from, to, false),
                hoTr.html(), hoTr.text(), "ok");
        oncallRoutineShare(team, person);
        oncallRoutineSla(team, person);
    }

    /** Sorun çözüm süresinin iki katı aşıldı (2026-12-11, paket B): yöneticiye e-posta (TR + EN), uzun adlar ve not. */
    private void oncallRoutineSla(String team, String person) {
        var info = new com.sitemonitor.service.mail.OnCallRoutineSlaMail.Info(team, 7L, 901L, "HIGH",
                "Ödeme ağ geçidi sağlık ekranı ve kart işlemleri zaman aşımı oranı kontrolü (gün içinde iki kez)",
                "Kart işlemlerinde zaman aşımı oranı %3 — ilgili ekip arandı, 14:00'te tekrar bakılacak. " + TR,
                java.time.Instant.parse("2026-11-26T06:30:00Z"), 4, java.time.Instant.parse("2026-11-26T15:10:00Z"), person, BASE);
        var tr = com.sitemonitor.service.mail.OnCallRoutineSlaMail.managerMail(info, false);
        add("oncall-routine-sla-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineSlaMail.managerSubject(info, false),
                tr.html(), tr.text(), "warn");
        var en = com.sitemonitor.service.mail.OnCallRoutineSlaMail.managerMail(info, true);
        add("oncall-routine-sla-en", "reminder", com.sitemonitor.service.mail.OnCallRoutineSlaMail.managerSubject(info, true),
                en.html(), en.text(), "warn");
    }

    /**
     * "Kişiye bildir" (2026-12-02): elle bildirim (TR, takım içi — düğmeli), takım dışı kişiye görev notu (EN — düğmesiz),
     * atama, çözüldü ve birleşik yanıt özeti (12 yanıt, son 10 listelenir).
     */
    private void oncallRoutineShare(String team, String person) {
        var share = new com.sitemonitor.service.mail.OnCallRoutineShareMail.Share("SHARE", "PROBLEM", team, 7L, "2026-11-26",
                "Ödeme ağ geçidi sağlık ekranı ve kart işlemleri zaman aşımı oranı kontrolü (gün içinde iki kez)", "HIGH",
                "Kart işlemlerinde zaman aşımı oranı %3 — ilgili ekip arandı, 14:00'te tekrar bakılacak. " + TR,
                "Bu konuya bugün bakabilir misin? Uygulama ekibiyle konuştum, log'lar ekte. " + TR, person, false, 41L, 901L,
                List.of(), 0, BASE);
        var tr = com.sitemonitor.service.mail.OnCallRoutineShareMail.mail(share, false);
        add("oncall-routine-share-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineShareMail.subject(share, false),
                tr.html(), tr.text(), "ok");
        var ext = new com.sitemonitor.service.mail.OnCallRoutineShareMail.Share("SHARE", "ITEM_NOTE", team, 7L, "2026-11-26",
                "Toplu işlem kuyruklarının ve gece sonu raporlarının kontrolü", null,
                "Gece sonu raporu 06:10'da tamamlandı; kuyrukta 3 iş bekliyor.", null, person, true, null, 902L, List.of(), 0, BASE);
        var en = com.sitemonitor.service.mail.OnCallRoutineShareMail.mail(ext, true);
        add("oncall-routine-share-external-en", "reminder", com.sitemonitor.service.mail.OnCallRoutineShareMail.subject(ext, true),
                en.html(), en.text(), "ok");
        var assign = new com.sitemonitor.service.mail.OnCallRoutineShareMail.Share("ASSIGN", "PROBLEM", team, 7L, "2026-11-26",
                "Disk doluluk kontrolü", "MEDIUM", "Log diski %81 — temizlik talebi açıldı.", null, person, false, 42L, 903L,
                List.of(), 0, BASE);
        var as = com.sitemonitor.service.mail.OnCallRoutineShareMail.mail(assign, false);
        add("oncall-routine-assigned-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineShareMail.subject(assign, false),
                as.html(), as.text(), "ok");
        var resolved = new com.sitemonitor.service.mail.OnCallRoutineShareMail.Share("RESOLVED", "PROBLEM", team, 7L, "2026-11-26",
                "Disk doluluk kontrolü", "MEDIUM", "Log diski %81 — temizlik talebi açıldı.",
                "Eski log'lar arşivlendi, disk %42'ye indi.", "Mehmet Demir", false, 42L, 904L, List.of(), 0, BASE);
        var rs = com.sitemonitor.service.mail.OnCallRoutineShareMail.mail(resolved, false);
        add("oncall-routine-resolved-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineShareMail.subject(resolved, false),
                rs.html(), rs.text(), "ok");
        List<com.sitemonitor.service.mail.OnCallRoutineShareMail.Reply> replies = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            replies.add(new com.sitemonitor.service.mail.OnCallRoutineShareMail.Reply(i % 2 == 0 ? person : "Mehmet Demir",
                    "2026-11-26T0" + (i % 10) + ":1" + (i % 6) + ":00", "Yanıt " + i + ": kontrol edildi, durum aynı. " + TR));
        }
        var reply = new com.sitemonitor.service.mail.OnCallRoutineShareMail.Share("REPLY", "PROBLEM", team, 7L, "2026-11-26",
                "Ödeme ağ geçidi sağlık ekranı", "HIGH", null, null, null, false, 41L, 905L, replies, replies.size(), BASE);
        var rp = com.sitemonitor.service.mail.OnCallRoutineShareMail.mail(reply, false);
        add("oncall-routine-replies-tr", "reminder", com.sitemonitor.service.mail.OnCallRoutineShareMail.subject(reply, false),
                rp.html(), rp.text(), "ok");
    }

    // ── Alarm iletimi bilgi postası (2026-11-05) ────────────────────────────

    /** Seçilen üyelere, çok sayıda izleme (+N), uzun takım / kişi adları ve not. */
    private void alertForward() {
        List<String> monitors = new ArrayList<>();
        for (int i = 1; i <= 24; i++) monitors.add("HTTP/Website: " + (i == 1 ? LONG_HOST : "servis-" + i + ".example.com"));
        var info = new com.sitemonitor.service.mail.AlertForwardInfoMail.Info(
                "Sipariş Sistemleri (Dijital Kanallar Uygulama Geliştirme Müdürlüğü)", "Ağ Operasyon (" + TR + ")", false,
                List.of("Ayşe Yılmaz (Ağ Operasyon / Kıdemli Sistem Uzmanı)", "Mehmet Kaya"), "MONITORS", monitors,
                "Kişi A (Sipariş / Takım Yöneticisi)", "Gece nöbetinde ağ ekibi de haberdar olsun — " + TR, "2026-12-31", BASE);
        var m = com.sitemonitor.service.mail.AlertForwardInfoMail.build(info);
        add("alert-forward-added", "admin", com.sitemonitor.service.mail.AlertForwardInfoMail.subject(info.ownerTeam()),
                m.html(), m.text(), "ok");
        var whole = new com.sitemonitor.service.mail.AlertForwardInfoMail.Info("Ödeme", "Güvenlik", true, List.of(), "ALL",
                List.of(), null, null, null, "");
        var w = com.sitemonitor.service.mail.AlertForwardInfoMail.build(whole);
        add("alert-forward-added-team", "admin", com.sitemonitor.service.mail.AlertForwardInfoMail.subject("Ödeme"),
                w.html(), w.text(), "ok");
    }

    // ── Sistem Bakım Modu duyuruları (2026-10-02) ───────────────────────────

    private void systemMaintenance() {
        for (var kind : com.sitemonitor.service.mail.SystemMaintenanceMail.Kind.values()) {
            // ENDED ("bakım tamamlandı", 2026-10-02): plan ≠ gerçekleşen (uzatılmış) — en uzun satır düzeni
            boolean ended = kind == com.sitemonitor.service.mail.SystemMaintenanceMail.Kind.ENDED;
            var info = new com.sitemonitor.service.mail.SystemMaintenanceMail.Info(kind, "02.10.2026 22:00 – 03.10.2026 01:30",
                    "3 sa 30 dk", "Veritabanı sunucusu sürüm yükseltmesi ve " + TR, null,
                    "BT Destek Masası · dahili 1234 · destek@example.com", BASE,
                    ended ? "02.10.2026 22:00 – 03.10.2026 01:00" : null,
                    ended ? com.sitemonitor.service.mail.SystemMaintenanceMail.EndShift.EXTENDED : null);
            var m = com.sitemonitor.service.mail.SystemMaintenanceMail.build(info);
            add("system-maintenance-" + kind.name().toLowerCase(java.util.Locale.ROOT), "admin",
                    com.sitemonitor.service.mail.SystemMaintenanceMail.subject(info), m.html(), m.text(), "ok");
        }
    }

    // ── 7/24 İzleme Ekibi (NOC) ailesi (2026-09-27) ─────────────────────────

    private void noc(String slug, com.sitemonitor.service.mail.MailDoc.Mail m, String title, String logo) {
        add(slug, "noc", title, m.html(), m.text(), logo);
    }

    private void noc() {
        var person = (java.util.function.BiFunction<String, String, com.sitemonitor.service.noc.NocMailComposer.Person>)
                (name, phone) -> new com.sitemonitor.service.noc.NocMailComposer.Person(name, "Kıdemli Sistem Uzmanı", phone);
        var team = new com.sitemonitor.service.noc.NocMailComposer.TeamBlock("Takım A",
                List.of(person.apply("Kişi A", "+90 555 000 00 00"), person.apply("Kişi B", "0555 000 00 01"),
                        person.apply("Kişi C (" + TR + ")", null)),
                true, new com.sitemonitor.service.noc.NocMailComposer.Person("Kişi M", "Müdür", "+90 555 000 00 09"),
                List.of(new com.sitemonitor.service.noc.NocMailComposer.Contact("Kişi M", "Müdür", "kisi.m@example.com"),
                        new com.sitemonitor.service.noc.NocMailComposer.Contact("Kişi T", "Teknik Sorumlu", "kisi.t@example.com")));
        String instructions = "Önce listedeki ilk kişiyi arayın; 10 dakikada ulaşılamazsa sıradakine geçin.\n"
                + "Gece 00:00–07:00 arası yalnız KRİTİK için arayın. <b>kalın değil</b> & \"tırnak\"";
        noc("noc-open", com.sitemonitor.service.noc.NocMailComposer.open(new com.sitemonitor.service.noc.NocMailComposer.AlarmInfo(
                "CRITICAL", "HTTP / Web", "HTTP/Web erişilemez", LONG_URL, "Ödeme portalı", "2026-09-26T21:05:00",
                "java.net.http.HttpConnectTimeoutException: HTTP connect timed out after 10000 ms", team, instructions,
                BASE + "/?tab=http&monitor=42", BASE + "/?tab=incidents&incident=4242",
                BASE + "/?tab=alerthistory&alert=4242&n_call=1", List.of("NOC Ana", "NOC Yedek"))),
                "[Site Monitor] [7/24] KRİTİK", "critical");
        var noList = new com.sitemonitor.service.noc.NocMailComposer.TeamBlock("Takım B", List.of(), false,
                new com.sitemonitor.service.noc.NocMailComposer.Person("Kişi M", "Müdür", null), List.of());
        noc("noc-open-no-call-list", com.sitemonitor.service.noc.NocMailComposer.open(new com.sitemonitor.service.noc.NocMailComposer.AlarmInfo(
                "HIGH", "DNS", "DNS kaydı değişti", "example.com (A)", "example.com", "2026-09-26T21:05:00", null,
                noList, null, BASE + "/?tab=dns&monitor=7", BASE + "/?tab=incidents&incident=4243",
                BASE + "/?tab=alerthistory&alert=4243&n_call=1", List.of("NOC Ana"))),
                "[Site Monitor] [7/24] YÜKSEK", "warning");
        noc("noc-resolved", com.sitemonitor.service.noc.NocMailComposer.resolved(new com.sitemonitor.service.noc.NocMailComposer.ResolvedInfo(
                "Port", "Port yanıt vermiyor", "db.example.com:5432", "Veritabanı", "2026-09-26T21:05:00",
                "2026-09-26T21:40:00", "Sistem (otomatik)", team, BASE + "/?tab=port&monitor=12", BASE + "/?tab=incidents&incident=4244")),
                "[Site Monitor] [7/24] ÇÖZÜLDÜ", "ok");
        List<com.sitemonitor.service.noc.NocMailComposer.Member> members = new ArrayList<>();
        for (int i = 1; i <= 14; i++)
            members.add(new com.sitemonitor.service.noc.NocMailComposer.Member("srv" + i + ".example.com:443", "Port",
                    i % 2 == 0 ? "Takım A" : "Takım B", BASE + "/?tab=port&monitor=" + i,
                    BASE + "/?tab=alerthistory&alert=" + (5000 + i) + "&n_call=1"));
        noc("noc-storm", com.sitemonitor.service.noc.NocMailComposer.storm(23, "Tüm izlemeler", "Port Kesintisi",
                "2026-09-26T21:05:00", members, List.of(team, noList), instructions, BASE + "/?tab=noc", List.of("NOC Ana")),
                "[Site Monitor] [7/24] ALARM FIRTINASI", "critical");
        noc("noc-storm-resolved", com.sitemonitor.service.noc.NocMailComposer.stormResolved(members.subList(0, 10),
                members.subList(10, 14), "2026-09-26T21:05:00", "2026-09-26T21:50:00"),
                "[Site Monitor] [7/24] ÇÖZÜLDÜ — fırtına", "ok");
        noc("noc-test", com.sitemonitor.service.noc.NocMailComposer.test("NOC Ana", instructions),
                "[Site Monitor] [7/24] Test", "ok");
    }

    // ── #1–6 Alarm ailesi ────────────────────────────────────────────────────

    private void alerts() {
        Map<String, Object> inv = map(
                "not_after", "2026-09-28T02:59:00Z", "issuer_cn", "DigiCert EV RSA CA G2", "subject", "CN=" + LONG_HOST,
                "fingerprint", "EB0B59B1AA31C0F5C2D8E4A76B93F1D0C4A85E2739BD61FA0C8E7B4D53B8DD8C3",
                "first_alert_at", "2026-09-10T06:00:00Z", "realert_count", 3, "checked_at", "2026-09-26T07:00:00Z",
                "team_name", "Takım A", "alert_event_id", 4242L,
                "inv_ops", List.of("Netscaler", "WAF'ta Var", "Kullanım Durumu", "OpenShift Route", "Sunucuda Değişecek"),
                "inv_contacts", new LinkedHashMap<>(Map.of("Servis Yönetimi", "Ad Soyad - ad.soyad@example.com",
                        "IISAdmin Ekibi", "iisadmin@example.com")),
                "inv_change_desc", "1. Sertifika alım süreci IISAdmins tarafından yapılır; PFX güvenlik ekibiyle paylaşılır.\n"
                        + "2. Değişiklik planlaması Servis Yönetimi tarafından ilgili ekiplerle koordineli yapılır.\n"
                        + "3. Sertifika Netscaler ve WAF'ta güncellenir.");
        alert("alert-cert-expiry-critical", "[Site Monitor] ACİL 2 GÜN KALDI · " + LONG_HOST,
                LONG_HOST + " adresindeki sertifikanın süresi 2 gün içinde doluyor.", LONG_HOST, "CRITICAL", "EXPIRY", 2, inv);
        alert("alert-cert-expiry-warning", "[Site Monitor] 25 GÜN KALDI · www.example.com",
                "www.example.com adresindeki sertifikanın süresi 25 gün içinde doluyor.", "www.example.com", "MEDIUM", "EXPIRY", 25,
                map("not_after", "2026-10-21T00:00:00Z", "issuer_cn", "Example Internal CA", "team_name", "Takım A"));
        alert("alert-cert-revoked", "[Site Monitor] KRİTİK · api.example.com — sertifika iptal edildi",
                "Sertifika yayıncı tarafından iptal edildi (OCSP: revoked).", "api.example.com", "CRITICAL", "REVOKED", null,
                map("issuer_cn", "Example Internal CA", "team_name", "Takım A"));
        alert("alert-domain-expiry", "[Site Monitor] YÜKSEK · example.com — alan adı 12 gün içinde doluyor",
                "example.com alan adının kaydı 12 gün içinde doluyor.", "example.com", "HIGH", "DOMAINMON_EXPIRY", 12,
                map("expiry_date", "2026-10-08T12:37:46Z", "registrar", "Örnek Registrar Ltd. Şti.", "source", "RDAP",
                        "status_codes", "client transfer prohibited, client delete prohibited, redemptionPeriod",
                        "nameservers", "ns1.example.com, ns2.example.com", "team_name", "Takım A"));
        // Süresi GEÇMİŞ (2026-11-15): "-5 gün kaldı" değil "5 gün önce doldu" — alan adı ve sertifika aynı kural.
        alert("alert-domain-expired", "[Site Monitor] 5 GÜN ÖNCE DOLDU · example.com · Alan adı 5 gün önce doldu",
                "KRİTİK: example.com alan adının kaydı 5 gün önce doldu (bitiş: 2026-09-21T12:37:46Z). Önerilen aksiyon: registrar üzerinden yenileyin.",
                "example.com", "CRITICAL", "DOMAINMON_EXPIRY", -5,
                map("expiry_date", "2026-09-21T12:37:46Z", "registrar", "Örnek Registrar Ltd. Şti.", "source", "RDAP",
                        "team_name", "Takım A"));
        alert("alert-cert-expired", "[Site Monitor] 3 GÜN ÖNCE DOLDU · www.example.com · Sertifika 3 gün önce doldu",
                "KRİTİK: www.example.com adresindeki sertifikanın süresi 3 gün önce doldu.", "www.example.com", "CRITICAL", "EXPIRY", -3,
                map("not_after", "2026-09-23T00:00:00Z", "issuer_cn", "Example Internal CA", "team_name", "Takım A"));
        alert("alert-domain-status", "[Site Monitor] UYARI · example.org — alan adı durum kodu",
                "Alan adında kısıtlayıcı bir EPP durum kodu tespit edildi.", "example.org", "WARNING", "DOMAINMON_STATUS", null,
                map("status_codes", "clientHold", "registrar", "Örnek Registrar", "team_name", "Takım A"));
        StringBuilder rows = new StringBuilder();
        for (int i = 1; i <= 10; i++) rows.append(i % 3 == 0 ? "TIMEOUT" : "BROKEN").append('\t').append(LONG_URL).append("&n=").append(i).append("\t404\n");
        alert("alert-page-integrity", "[Site Monitor] YÜKSEK · www.example.com — sayfa bütünlüğü",
                "Sayfada 12 kırık kaynak ve 1 zaman aşımı tespit edildi.", "https://www.example.com/", "HIGH", "PAGE_INTEGRITY", null,
                map("page_status", "DEGRADED", "page_mode", "SITE_CRAWL", "broken_resources", 12, "mixed_content_count", 0,
                        "alert_third_party", false, "alert_mixed_content", true, "alert_timeout", true,
                        "monitor_confirm_attempts", 3, "monitor_confirm_interval_ms", 30000L,
                        "problem_rows", rows.toString().trim(), "problem_total", 13, "team_name", "Takım A"));
        alert("alert-scripted-fail", "[Site Monitor] KRİTİK · Ödeme akışı — sentetik test başarısız",
                "Sentetik senaryo 3 doğrulamadan 2'sinde başarısız oldu.", TR, "CRITICAL", "SCRIPTED_FAIL", null,
                map("scripted_status", "1 ✓ / 2 ✗", "error", "status is 200 — beklenen 200, gelen 503",
                        "failed_checks", "login yanıtı 200 döner\ntoken claim 'aud' doğru",
                        "output_tail", "running (00m03.2s), 0/1 VUs, 1 complete\n✗ login yanıtı 200 döner\n  ↳  0% — ✓ 0 / ✗ 1\n"
                                + "http_req_duration..: avg=812ms min=120ms med=640ms max=2.1s p(90)=1.9s p(95)=2s",
                        "team_name", "Takım A", "alert_event_id", 77L));
        alert("alert-scripted-disabled", "[Site Monitor] Sentetik izleme devre dışı bırakıldı: " + TR,
                "Senaryo art arda 20 kez zaman aşımına uğradı; izleme otomatik olarak DEVRE DIŞI bırakıldı.\n\nİzleme: " + TR
                        + "\nDurum: DEVRE DIŞI (otomatik)", TR, "CRITICAL", "SCRIPTED_FAIL", null, Map.of());
        alert("alert-weak-algorithm", "[Site Monitor] Zayıf algoritma — legacy.example.com",
                "Sertifika güvenlik standardını karşılamıyor: SHA-1 imza, RSA 1024. Sorumlu takımla koordineli yenileme planı gerekiyor.",
                "legacy.example.com", "WARNING", "WEAK_ALGORITHM", 140, null);
        alert("alert-ping-slow", "[Site Monitor] YÜKSEK · gw.example.com — yanıt süresi yükseldi",
                "gw.example.com yanıt süresi taban çizgisinin üstüne çıktı (p95 340 ms, taban 40 ms).", "gw.example.com", "HIGH", "PING_SLOW", null,
                map("detail", "p95 340 ms / taban 40 ms", "checked_at", "2026-09-26T07:00:00Z", "team_name", "Takım A"));
        // 2026-11-13 (dinamik taban hata taraması #9): öğrenen bant alarmı — ölçülen değer + olağan bant + karar satırı
        alert("alert-ping-slow-baseline", "[Site Monitor] YÜKSEK · gw.example.com · Ping Yavaş Yanıt",
                "YÜKSEK: gw.example.com ping yanıt süresi dinamik tabanın (öğrenilen olağan aralığın) dışında — 340 ms; olağan bant "
                        + "35 – 45 ms (ortalama 40 ms). Bu bir kesinti değildir; süre olağan banda döndüğünde alarm otomatik kapanır.",
                "gw.example.com", "HIGH", "PING_SLOW", null,
                map("host", "gw.example.com", "response_ms", 340, "baseline", true, "baseline_mean", 40.2, "baseline_low", 35.1,
                        "baseline_high", 45.3, "baseline_level", "warning", "baseline_deviation", 42.7, "monitor_id", 12,
                        "checked_at", "2026-09-26T07:00:00", "team_name", "Takım A"));
        alert("alert-accessibility", "[Site Monitor KRİTİK] " + LONG_HOST + " — Erişim Kesintisi",
                "KRİTİK: " + LONG_HOST + " adresine erişilemiyor.", LONG_HOST, "CRITICAL", "ACCESSIBILITY", null,
                map("port", 443, "first_failure_at", "2026-09-26T07:00:00", "last_error",
                        "java.net.http.HttpConnectTimeoutException: HTTP connect timed out after 10000 ms (proxy: none)",
                        "confirm_attempt_count", 3, "confirm_delay_ms", 30000L, "confirm_attempts", attempts(3, "connect timed out"),
                        "team_name", "Takım A", "alert_event_id", 4242L));
        alert("alert-port-down", "[Site Monitor KRİTİK] db.example.com — Port Kesintisi", "KRİTİK: db.example.com:5432 yanıt vermiyor.",
                "db.example.com", "CRITICAL", "PORT_DOWN", null,
                map("port", 5432, "protocol", "TCP", "first_failure_at", "2026-09-26T07:00:00", "confirm_attempt_count", 3,
                        "confirm_delay_ms", 30000L, "confirm_attempts", attempts(3, "Connection refused"), "monitor_id", 12, "team_name", "Takım A"));
        // O-b1 (2026-09-29): UYARI seviyeli izleme alarmı — rozet ve "Seviye" satırı olayın seviyesini yazar (eskiden sabit "KRİTİK").
        alert("alert-port-down-warning", "[Site Monitor] UYARI · db.example.com — Port Kesintisi", "UYARI: db.example.com:5432 yanıt vermiyor.",
                "db.example.com", "WARNING", "PORT_DOWN", null,
                map("port", 5432, "protocol", "TCP", "first_failure_at", "2026-09-26T07:00:00", "confirm_attempt_count", 3,
                        "confirm_delay_ms", 30000L, "confirm_attempts", attempts(3, "Connection refused"), "monitor_id", 12, "team_name", "Takım A"));
        alert("alert-dns-failure", "[Site Monitor KRİTİK] mail.example.com — DNS Çözümleme Hatası", "KRİTİK: MX kaydı çözülemiyor.",
                "mail.example.com", "CRITICAL", "DNS_FAILURE", null,
                map("record_type", "MX", "first_failure_at", "2026-09-26T07:00:00", "last_error", "SERVFAIL", "monitor_id", 7));
        alert("alert-keyword-absent", "[Site Monitor KRİTİK] keyword", "KRİTİK: sayfada istenmeyen ifade bulundu.", LONG_URL, "CRITICAL", "KEYWORD", null,
                map("keyword", "Bakım çalışması", "operator", "EQ", "match_count", 0, "occurrences", 2, "http_status", 200, "response_ms", 412,
                        "snippet", "…Sayın müşterimiz, sistemlerimizde planlı bakım çalışması nedeniyle 02:00–04:00 arası…",
                        "first_failure_at", "2026-09-26T07:00:00", "monitor_id", 42, "confirm_attempt_count", 2,
                        "confirm_attempts", attempts(2, "koşul sağlanmadı"), "team_name", "Takım A", "alert_event_id", 91L));
        alert("alert-keyword", "[Site Monitor KRİTİK] keyword", "KRİTİK: kelime bulunamıyor.", "https://www.example.com/", "CRITICAL", "KEYWORD", null,
                map("keyword", "Giriş Yap", "operator", "GTE", "match_count", 1, "occurrences", 0, "http_status", 200,
                        "first_failure_at", "2026-09-26T07:00:00", "monitor_id", 42));
        alert("alert-ping-down", "[Site Monitor KRİTİK] 10.0.0.7 — Ping", "KRİTİK: host yanıt vermiyor.", "10.0.0.7", "CRITICAL", "PING_DOWN", null,
                map("ip_version", "v4", "packet_loss", 100, "first_failure_at", "2026-09-26T07:00:00", "monitor_id", 5,
                        "confirm_attempts", attempts(3, "100% packet loss"), "team_name", "Takım A"));
        List<String> many = new ArrayList<>();
        for (int i = 1; i <= 9; i++) many.add("10.20.30." + (40 + i));
        alert("alert-dns-changed", "[Site Monitor YÜKSEK] example.com — DNS değişikliği", "YÜKSEK: A kaydı değişti.", "example.com", "HIGH", "DNS_CHANGED", null,
                map("record_type", "A", "changed_at", "2026-09-26T07:00:00", "old_values", many,
                        "new_values", List.of("10.20.40.1", "v=DKIM1; k=rsa; p=" + "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA".repeat(4)),
                        "alert_event_id", 4243L, "team_name", "Takım A"));
        alert("alert-dns-changed-empty-old", "[Site Monitor YÜKSEK] new.example.com — DNS değişikliği", "YÜKSEK: yeni kayıt eklendi.",
                "new.example.com", "HIGH", "DNS_CHANGED", null, map("record_type", "CNAME", "old_values", List.of(), "new_values", List.of("edge.example.net")));
        // İçerik değişimi (KEYWORD_CHANGED, 2026-11-05): kaldırılan / eklenen satır bloğu, uzun satır, temel + bölge + maske satırları.
        alert("alert-keyword-changed", "[Site Monitor YÜKSEK] keyword — içerik değişikliği",
                "YÜKSEK: " + LONG_URL + " sayfasının içeriği temel alınan sürümden farklı (3 satır değişti).", LONG_URL, "HIGH",
                "KEYWORD_CHANGED", null,
                map("url", LONG_URL, "monitor_id", 43, "alert_event_id", 93L, "team_name", "Takım A",
                        "change_summary", map("lines_before", 12, "lines_after", 13,
                                "removed", List.of("Kampanya #.#.# tarihine kadar geçerlidir", TR),
                                "added", List.of("Kampanya sona erdi", "Yeni koşullar yakında duyurulacak", "Sorularınız için: " + LONG_URL),
                                "removed_total", 2, "added_total", 3, "truncated", false),
                        "baseline_taken_at", "2026-11-01T06:00:00", "baseline_source", "MANUAL",
                        "change_selector", "main #kampanya-kosullari", "change_mask", "DIGITS,DATES",
                        "checked_at", "2026-11-05T09:00:00"));
        alert("alert-simple", "[Site Monitor] KRİTİK — Sistem bildirimi",
                "Genel bildirim metni.\nİkinci satır: ayrıntılar burada.\n\n" + TR, null, "CRITICAL", null, null, null);
        // Runbook notu (2026-10-01): izlemenin "Rehber & Notlar" rehberi varsa gövde sonunda "Ne yapılmalı" kartı —
        // tür-özel MailDoc belgesi (içerik doğrulama) ve EmailTemplateBuilder ailesi (HTTP) birer örnek; uzun metin
        // tavana (1000) kırpılmış hâliyle sözleşme/galeri kapılarından geçer.
        String runbook = com.sitemonitor.service.mail.RunbookNote.truncate(
                com.sitemonitor.service.mail.RunbookNote.toPlainText("## Alarm gelince\n1. **Ödeme servisini** kontrol et: `systemctl status odeme`\n"
                        + "2. Yanıt yoksa [runbook sayfası](https://wiki.example.com/odeme) adımlarını uygula <b>(eşik < 5 dk)</b>\n"
                        + "3. Çözülmezse nöbetçi DBA'yı ara — " + TR + "\n\n" + "Ayrıntı: bağlantı havuzu, kuyruk derinliği, son dağıtım. ".repeat(30)),
                com.sitemonitor.service.mail.RunbookNote.EMAIL_MAX);
        alert("alert-keyword-runbook", "[Site Monitor KRİTİK] keyword", "KRİTİK: kelime bulunamıyor.", "https://www.example.com/", "CRITICAL", "KEYWORD", null,
                map("keyword", "Giriş Yap", "operator", "GTE", "match_count", 1, "occurrences", 0, "http_status", 200,
                        "first_failure_at", "2026-09-26T07:00:00", "monitor_id", 42, "team_name", "Takım A", "alert_event_id", 92L,
                        com.sitemonitor.service.mail.RunbookNote.CTX_KEY, runbook));
        alert("alert-http-runbook", "[Site Monitor] KRİTİK · Ödeme portalı · HTTP/Website erişilemez", "KRİTİK: " + LONG_URL + " erişilemiyor (HTTP 503).",
                LONG_URL, "CRITICAL", "HTTP_DOWN", null,
                map("monitor_name", "Ödeme portalı", "http_status", 503, "first_failure_at", "2026-09-26T07:00:00", "monitor_id", 43,
                        "team_name", "Takım A", "alert_event_id", 93L, com.sitemonitor.service.mail.RunbookNote.CTX_KEY, runbook));
        // 2026-10-22 (ALERTS-13): HTTP yavaş yanıt — HTTP şablonu (sertifika başlığı / adımları değil), yanıt süresi + eşik satırı
        alert("alert-http-slow", "[Site Monitor] YÜKSEK · Ödeme portalı · HTTP Yavaş Yanıt",
                "YÜKSEK: " + LONG_URL + " HTTP izlemesinde yanıt süresi eşiği aşıldı — 4200 ms (eşik 2000 ms).",
                LONG_URL, "HIGH", "HTTP_SLOW", null,
                map("url", LONG_URL, "http_status", 200, "response_ms", 4200, "threshold_ms", 2000, "monitor_id", 44,
                        "checked_at", "2026-09-26T07:00:00", "team_name", "Takım A", "alert_event_id", 94L));
        // 2026-11-14 (Sayfa Hızı 1. sürüm): eşik tablosu (her ihlal), kısmi ölçüm notu, süre kırılımı ve en ağır kaynaklar
        alert("alert-pagespeed-slow", "[Site Monitor] YÜKSEK · Ödeme portalı · Sayfa Hızı Eşik Aşımı",
                "YÜKSEK: " + LONG_URL + " sayfa hızı eşiği aştı — yükleme 6200 ms (eşik 3000 ms), JavaScript 1450 KB (bütçe 800 KB).",
                LONG_URL, "HIGH", "PAGESPEED_SLOW", null, pageSpeedCtx());
        // 2026-11-05: alarm iletimi — sahip takımın postasının AYNISI, gövdenin başında iletim bandı (uzun AD takım adlarıyla)
        alert("alert-forwarded", "[Site Monitor] YÜKSEK · Ödeme portalı · HTTP Yavaş Yanıt",
                "YÜKSEK: " + LONG_URL + " HTTP izlemesinde yanıt süresi eşiği aşıldı — 4200 ms (eşik 2000 ms).",
                LONG_URL, "HIGH", "HTTP_SLOW", null,
                map("url", LONG_URL, "http_status", 200, "response_ms", 4200, "threshold_ms", 2000, "monitor_id", 44,
                        "checked_at", "2026-09-26T07:00:00", "team_name", "Takım A", "alert_event_id", 95L,
                        EmailTemplateBuilder.CTX_FORWARD_NOTE, EmailTemplateBuilder.forwardNote(
                                List.of("Dijital Kanallar Uygulama Geliştirme ve Operasyon Takımı (" + TR + ")"),
                                "Ağ Operasyon Merkezi — 7/24 İzleme ve Olay Yönetimi Takımı", false)));
        // 2026-10-31: veritabanı sorgu izlemesi — kurallar tablosu, çalıştırılan sorgu ve alarm anındaki satırlar (maskeli kolon)
        alert("alert-dbquery-threshold", "[Site Monitor] KRİTİK · Bekleyen Siparişler · Veritabanı Sorgu Eşiği",
                "KRİTİK: Bekleyen Siparişler sorgusunda kural ihlali — Bekleyen sipariş: gelen 25 · beklenen ≤ 10 (kritik eşik).",
                "Bekleyen Siparişler", "CRITICAL", "DBQUERY_THRESHOLD", null, dbQueryCtx());
        Map<String, Object> dbFail = map("monitor_id", 51L, "monitor_name", "Bekleyen Siparişler",
                "purpose", "Ödeme bekleyen siparişler on adedi geçmesin", "profile_name", "ERP Üretim", "db_type", "ORACLE",
                "dbquery_target", "erpdb.corp.local:1521/ERP", "checked_at", "2026-09-26T07:00:00", "duration_ms", 30012L,
                "dbquery_status", "FAIL", "failure_reason", "DB_TIMEOUT",
                "error", "Sorgu 30 sn içinde tamamlanmadı (ORA-01013: user requested cancel of current operation)",
                "dbquery_sql", "SELECT COUNT(*) FROM siparis WHERE durum = 'BEKLIYOR'",
                "team_name", "Takım A", "alert_event_id", 96L);
        alert("alert-dbquery-fail", "[Site Monitor] YÜKSEK · Bekleyen Siparişler · Veritabanı Sorgu Hatası",
                "YÜKSEK: Bekleyen Siparişler sorgusu çalıştırılamadı — Zaman aşımı.", "Bekleyen Siparişler", "HIGH",
                "DBQUERY_FAIL", null, dbFail);
        // 2026-11-26: nabız izlemesi (12. tür) — zamanlanmış işin sinyali gecikti; amaç, zamanlama, beklenen / en geç an,
        // gecikme, son başarı, son kaynak IP. Anahtar / anahtar ipucu ASLA (bağlamda da yok).
        Map<String, Object> hbLate = heartbeatLateCtx();
        alert("alert-heartbeat-late", "[Site Monitor] YÜKSEK · " + HB_NAME + " · Zamanlanmış İş Gecikti",
                com.sitemonitor.service.EscalationService.heartbeatMessage(HB_NAME,
                        com.sitemonitor.service.EscalationService.TYPE_HEARTBEAT_LATE, hbLate),
                HB_NAME, "HIGH", com.sitemonitor.service.EscalationService.TYPE_HEARTBEAT_LATE, null, hbLate);
    }

    /** Nabız örneği: gerçek uzunlukta izleme adı (alarm anahtarı = ad). */
    private static final String HB_NAME = "Muhasebe ERP gece yedeği ve mutabakat aktarımı (Kurumsal Finans Operasyon)";

    private static Map<String, Object> heartbeatLateCtx() {
        return map("monitor_id", 61L, "monitor_name", HB_NAME, "team_id", 14L,
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_PURPOSE,
                "Muhasebe veritabanının gece yedeği alınıp mutabakat dosyası finans paylaşımına aktarılıyor mu",
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_SCHEDULE_TEXT,
                "Cron 0 2 * * 1-5 · tatillerde beklenmez (İstanbul saati)",
                "detail", com.sitemonitor.service.heartbeat.HeartbeatAlarmText.DETAIL,
                "last_error", com.sitemonitor.service.heartbeat.HeartbeatAlarmText.itemError(
                        com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CODE_LATE,
                        "Beklenen sinyal gelmedi (beklenen 05:00, en geç 05:15) · 2 dönem kaçırıldı"),
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_STATE, "LATE",
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_EXPECTED_AT, "2026-09-26T02:00:00",
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_DEADLINE_AT, "2026-09-26T02:15:00",
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_LATE_BY, 2700L,
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_MISSED, 2,
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_LAST_SUCCESS_AT, "2026-09-24T23:06:40",
                com.sitemonitor.service.heartbeat.HeartbeatAlarmText.CTX_LAST_SIGNAL, "SUCCESS",
                "monitor_confirm_attempts", 1, "team_name", "Takım A", "alert_event_id", 97L);
    }

    private static Map<String, Object> dbQueryCtx() {
        var rules = com.sitemonitor.service.dbquery.DbQueryAlarmText.toApi(List.of(
                new com.sitemonitor.service.dbquery.DbQueryEvaluator.RuleResult("r1", "Bekleyen sipariş", "ROW_COUNT", "25",
                        "≤ 10", "CRITICAL", false, true, null, 25.0, 25.0),
                new com.sitemonitor.service.dbquery.DbQueryEvaluator.RuleResult("r2", "En eski sipariş (dk)", "COLUMN_VALUE",
                        "42", "≤ 60", "WARNING", true, true, null, 42.0, 42.0)));
        List<List<String>> rows = new ArrayList<>();
        String[] names = {"Ayşe Yılmaz (Kurumsal Müşteriler / Ankara Bölge)", "Mehmet Demir", "Zeynep Kaya", "Ali Çelik", "Elif Şahin"};
        for (int i = 0; i < names.length; i++) {
            rows.add(java.util.Arrays.asList(String.valueOf(10_400 + i), names[i], (1250 + i * 75) + ",00",
                    com.sitemonitor.service.dbquery.DbQueryAlertRowsService.MASK, i == 2 ? null : "2026-09-26 06:" + (10 + i * 7)));
        }
        var captured = new com.sitemonitor.service.dbquery.DbQueryAlertRowsService.Rows("2026-09-26T07:00:00",
                List.of("siparis_no", "musteri", "tutar", "kart_no", "olusturma"), rows, List.of("kart_no"), 25, false, false);
        Map<String, Object> c = map("monitor_id", 51L, "monitor_name", "Bekleyen Siparişler",
                "purpose", "Ödeme bekleyen siparişler on adedi geçmesin — biriken siparişler müşteri şikâyetine dönüşür",
                "profile_name", "ERP Üretim", "db_type", "ORACLE", "dbquery_target", "erpdb.corp.local:1521/ERP",
                "checked_at", "2026-09-26T07:00:00", "duration_ms", 840L, "row_count", 25, "metric_value", 25.0,
                "dbquery_status", "BREACH", "rule_results", rules,
                "rule_summary", com.sitemonitor.service.dbquery.DbQueryAlarmText.breachSummary(rules),
                "dbquery_sql", "SELECT s.siparis_no, m.ad AS musteri, s.tutar, s.kart_no, s.olusturma\n"
                        + "  FROM siparis s JOIN musteri m ON m.id = s.musteri_id\n WHERE s.durum = 'BEKLIYOR'\n ORDER BY s.olusturma",
                com.sitemonitor.service.dbquery.DbQueryAlertRowsService.CTX_ROWS, captured,
                "team_name", "Takım A", "alert_event_id", 95L);
        // dbq2 C4: "İlk İhlal", "Kaç Çalıştırmadır" ve "Son Değerler" (son zamanlanmış çalıştırmalar — yalnız ölçülen değer)
        List<Object[]> recent = new ArrayList<>();
        double[] values = {25, 22, 19, 14, 9, 7, 8, 6};
        String[] times = {"07:00", "06:55", "06:50", "06:45", "06:40", "06:35", "06:30", "06:25"};
        for (int i = 0; i < values.length; i++) {
            boolean breach = values[i] > 10;
            recent.add(new Object[] {"2026-09-26T" + times[i] + ":00", breach ? "BREACH" : "OK", values[i], true,
                    values[i] > 20 ? "CRITICAL" : breach ? "WARNING" : "NONE", null, false});
        }
        recent.add(new Object[] {"2026-09-26T06:20:00", "FAIL", null, false, "NONE", "DB_TIMEOUT", false});
        EscalationService.putDbQueryHistory(c, recent, EscalationService.TYPE_DBQUERY_THRESHOLD, null);
        return c;
    }

    // ── #7–10 Çözüm ailesi ───────────────────────────────────────────────────

    private void resolutions() {
        resolved("resolved-cert", "[Site Monitor ✅ ÇÖZÜLDÜ] www.example.com", "www.example.com", "EXPIRY", "CRITICAL", "admin",
                "2026-09-26T07:15:00", "2026-09-20T22:00:00",
                map("not_after", "2027-09-26T00:00:00", "days_remaining", 365, "issuer_cn", "DigiCert EV RSA CA G2", "alert_event_id", 4242L),
                "Takım A", null);
        resolved("resolved-domain", "[Site Monitor ✅ ÇÖZÜLDÜ] example.com", "example.com", "DOMAINMON_EXPIRY", "INFO", "Sistem (otomatik)",
                "2026-09-26T07:15:00", "2026-09-20T09:00:00",
                map("expiry_date", "2027-10-08T00:00:00", "days_remaining", 377, "registrar", "Örnek Registrar Ltd. Şti.", "source", "RDAP",
                        "status_codes", "clientTransferProhibited, clientDeleteProhibited", "nameservers", "ns1.example.com, ns2.example.com"),
                "Takım A", null);
        // 2026-10-22 (ALERTS-15): kara listeden çıkış — "alan adı yenilendi" / "Yeni Bitiş Tarihi" DEMEZ
        resolved("resolved-domain-blacklist", "[Site Monitor ✅ ÇÖZÜLDÜ] example.com", "example.com", "DOMAINMON_BLACKLIST", "HIGH",
                "Sistem (otomatik)", "2026-09-26T07:15:00", "2026-09-24T09:00:00",
                map("expiry_date", "2027-10-08T00:00:00", "days_remaining", 377, "registrar", "Örnek Registrar Ltd. Şti.", "source", "RDAP"),
                "Takım A", null);
        resolved("resolved-page", "[Site Monitor ✅ ÇÖZÜLDÜ] www.example.com", "https://www.example.com/", "PAGE_INTEGRITY", "HIGH",
                "Sistem (otomatik)", "2026-09-26T06:42:00", "2026-09-25T16:35:00",
                map("detail", "1 kırık, 1 zaman aşımı, 0 mixed content", "problem_rows",
                        "BROKEN\t" + LONG_URL + "\t404\nTIMEOUT\thttps://cdn.example.com/app.js\t", "problem_total", 2,
                        "resolved_page_status", "OK", "resolved_total_resources", 135, "resolved_checked_at", "2026-09-26T06:42:00"),
                "Takım A", null);
        resolved("resolved-scripted-slow", "[Site Monitor ✅ ÇÖZÜLDÜ] Ödeme akışı", TR, "SCRIPTED_SLOW", "HIGH", "Sistem (otomatik)",
                "2026-09-26T06:42:00", "2026-09-26T05:00:00", map("duration_ms", 8120, "threshold_ms", 5000), "Takım A", null);
        resolved("resolved-scripted-slow-baseline", "[Site Monitor ✅ ÇÖZÜLDÜ] Ödeme akışı", TR, "SCRIPTED_SLOW", "HIGH",
                "Sistem (otomatik)", "2026-09-26T06:42:00", "2026-09-26T05:00:00",
                map("response_ms", 8120, "baseline", true, "baseline_mean", 3900.0, "baseline_low", 3100.0, "baseline_high", 4700.0),
                "Takım A", null);
        // 2026-11-14 (Sayfa Hızı 1. sürüm): çözüm postası — alarm anının eşik tablosu, süre kırılımı, en ağır kaynakları
        resolved("resolved-pagespeed", "[Site Monitor ✅ ÇÖZÜLDÜ] Ödeme portalı", LONG_URL, "PAGESPEED_SLOW", "HIGH",
                "Sistem (otomatik)", "2026-09-26T06:42:00", "2026-09-26T05:00:00", pageSpeedCtx(), "Takım A", null);
        // 2026-10-31: veritabanı sorgu izlemesi çözümü — alarm anındaki ihlal + çözüm anındaki son çalıştırma
        Map<String, Object> dbRes = dbQueryCtx();
        dbRes.remove(com.sitemonitor.service.dbquery.DbQueryAlertRowsService.CTX_ROWS);
        dbRes.put("resolved_dbquery_status", "OK");
        dbRes.put("resolved_row_count", 4);
        dbRes.put("resolved_metric_value", 4.0);
        dbRes.put("resolved_duration_ms", 610);
        dbRes.put("resolved_checked_at", "2026-09-26T08:30:00");
        resolved("resolved-dbquery", "[Site Monitor ✅ ÇÖZÜLDÜ] Bekleyen Siparişler", "Bekleyen Siparişler", "DBQUERY_THRESHOLD",
                "CRITICAL", "Sistem (otomatik)", "2026-09-26T08:30:00", "2026-09-26T07:00:00", dbRes, "Takım A", null);
        // 2026-11-26: nabız çözümü — alarm anındaki sorun + kapanışı getiren sinyal, varış anı ve gecikme (çözüm anı)
        Map<String, Object> hbRes = heartbeatLateCtx();
        hbRes.put("resolved_hb_signal", "SUCCESS");
        hbRes.put("resolved_hb_arrival_at", "2026-09-26T02:47:00");
        hbRes.put("resolved_hb_late_by_seconds", 2820L);
        resolved("resolved-heartbeat", "[Site Monitor ✅ ÇÖZÜLDÜ] " + HB_NAME, HB_NAME,
                com.sitemonitor.service.EscalationService.TYPE_HEARTBEAT_LATE, "HIGH", "Sistem (otomatik)",
                "2026-09-26T02:47:30", "2026-09-26T02:15:20", hbRes, "Takım A", null);
        resolved("resolved-accessibility", "[Site Monitor ✅ ÇÖZÜLDÜ] " + LONG_HOST, LONG_HOST, "ACCESSIBILITY", "CRITICAL",
                "Sistem (otomatik)", "2026-09-26T09:14:25", "2026-09-26T07:00:00", map("alert_event_id", 4242L), "Takım A",
                new EmailNotificationService.UptimeSummary(99.95, 1, 99.80, 3));
        resolved("resolved-port", "[Site Monitor ✅ ÇÖZÜLDÜ] db.example.com", "db.example.com", "PORT_DOWN", "CRITICAL", "admin",
                "2026-09-26T07:40:00", "2026-09-26T07:00:00", null, null, null);
        resolved("resolved-dns-changed", "[Site Monitor ✅ ÇÖZÜLDÜ] example.com", "example.com", "DNS_CHANGED", "HIGH", "admin",
                "2026-09-26T09:00:00", "2026-09-26T07:00:00", null, "Takım A", null);
        resolved("resolved-keyword", "[Site Monitor ✅ ÇÖZÜLDÜ] keyword", LONG_URL, "KEYWORD", "CRITICAL", "Sistem (otomatik)",
                "2026-09-26T08:00:00", "2026-09-26T07:00:00",
                map("keyword", "Giriş Yap", "operator", "GTE", "match_count", 1, "occurrences", 0, "monitor_id", 42, "alert_event_id", 91L),
                "Takım A", new EmailNotificationService.UptimeSummary(98.40, 2, 99.61, 2));
        resolved("resolved-ping", "[Site Monitor ✅ ÇÖZÜLDÜ] 10.0.0.7", "10.0.0.7", "PING_DOWN", "CRITICAL", "Sistem (otomatik)",
                "2026-09-26T08:00:00", "2026-09-26T07:59:20", map("ip_version", "v6", "monitor_id", 5), null, null);
        resolved("resolved-keyword-changed", "[Site Monitor ✅ ÇÖZÜLDÜ] keyword — içerik", LONG_URL, "KEYWORD_CHANGED", "HIGH",
                "Sistem (otomatik)", "2026-11-05T10:00:00", "2026-11-05T09:00:00",
                map("url", LONG_URL, "monitor_id", 43, "alert_event_id", 93L, "baseline_taken_at", "2026-11-01T06:00:00",
                        "change_summary", "{\"removed_total\":2,\"added_total\":3}"), "Takım A", null);
    }

    // ── #11–12 Alarm fırtınası ───────────────────────────────────────────────

    private void storms() {
        List<String> targets = new ArrayList<>();
        for (int i = 1; i <= 12; i++) targets.add(i == 1 ? LONG_HOST : "host" + i + ".example.com");
        String html = svc.buildStormAlertHtml(40, "Takım A · Erişilebilirlik", "Ortak alt ağ 10.20.30.0/24 (ağ geçidi yanıt vermiyor)",
                "2026-09-26T07:00:00", targets, 28);
        add("storm-alert", "storm", "[Site Monitor 🌩 ALARM FIRTINASI] 40 monitör", html,
                svc.buildStormAlertText(40, "Takım A · Erişilebilirlik", "Ortak alt ağ", "2026-09-26T07:00:00", targets, 28), "critical");
        // D-c7 (2026-09-29): UYARI seviyeli üyelerin fırtınası — rozet, kutu ve "Seviye" satırı üyelerin en yüksek seviyesi.
        add("storm-alert-warning", "storm", "[Site Monitor 🌩 ALARM FIRTINASI] 5 monitör",
                svc.buildStormAlertHtml(5, "Takım A · Sentetik", "Sentetik Test Başarısız", "2026-09-26T07:00:00",
                        targets.subList(0, 5), 0, "WARNING"),
                svc.buildStormAlertText(5, "Takım A · Sentetik", "Sentetik Test Başarısız", "2026-09-26T07:00:00",
                        targets.subList(0, 5), 0, "WARNING"), "warning");
        List<String> still = List.of("host3.example.com", "host7.example.com");
        String rec = svc.buildStormRecoveryHtml(38, 2, "Takım A · Erişilebilirlik", "2026-09-26T07:00:00", "2026-09-26T07:48:00",
                targets, 26, still);
        add("storm-recovery", "storm", "[Site Monitor ✅ ÇÖZÜLDÜ] Alarm fırtınası sona erdi", rec,
                svc.buildStormRecoveryText(38, 2, "Takım A", "2026-09-26T07:00:00", "2026-09-26T07:48:00", targets, 26, still), "ok");
        String clean = svc.buildStormRecoveryHtml(6, 0, "Takım A", "2026-09-26T07:00:00", "2026-09-26T07:05:00",
                List.of("a.example.com", "b.example.com", "c.example.com", "d.example.com", "e.example.com", "f.example.com"), 0);
        addHtml("storm-recovery-clean", "storm", "[Site Monitor ✅ ÇÖZÜLDÜ] Alarm fırtınası sona erdi", clean, "ok");
    }

    // ── #13–19 Yönetici / güvenlik ───────────────────────────────────────────

    private void admin() {
        addHtml("admin-password-reset", "admin", "[Site Monitor] Şifreniz sıfırlandı",
                svc.buildPasswordResetHtml("kullanici.a", "Kullanıcı Ağaoğlu", "Xk7#pQ2!mZ9w"), "ok");
        addHtml("admin-new-device", "admin", "[Site Monitor] Yeni cihazdan giriş",
                svc.buildNewDeviceHtml("Kullanıcı Ağaoğlu", LONG_UA, "10.20.30.40", "İstanbul, Türkiye", "26.09.2026 10:00"), "ok");
        addHtml("admin-deploy-upgrade", "admin", "[Site Monitor] 🚀 Yükseltme", svc.buildDeploymentNoticeHtml(
                new EmailNotificationService.DeploymentNotice("UPGRADE", "prod", "20.86.0", "20.87.0", "0123abcd", "2026-09-26T06:30:00Z",
                        List.of("feat(mail): tüm e-postalar mobil uyumlu ve yeni tasarımda",
                                "fix(page): zaman aşımı yeniden deneme davranışı düzeltildi", "docs: Grafana anotasyon rehberi"), false)), "ok");
        addHtml("admin-deploy-rollback", "admin", "[Site Monitor] ⏪ Geri alma", svc.buildDeploymentNoticeHtml(
                new EmailNotificationService.DeploymentNotice("ROLLBACK", "prod", "20.87.0", "20.86.0", "fedc4321", "2026-09-26T07:10:00Z",
                        List.of(), true)), "critical");
        addHtml("admin-network-alert", "admin", "[Site Monitor] ⚠ Ağ Erişim Sorunu",
                svc.buildAdminNetworkAlertHtml("2026-09-26T07:00:00", 184, 212, 0.868, 0.5), "critical");
        addHtml("admin-network-resolved", "admin", "[Site Monitor] ✅ Ağ Erişim Sorunu Çözüldü",
                svc.buildAdminNetworkResolvedHtml("2026-09-26T07:00:00", "2026-09-26T07:24:10", 1_450_000L, 184, 212, 0.868), "ok");
        FailedLoginAnomalyService.AnomalyReport report = new FailedLoginAnomalyService.AnomalyReport(
                "2026-09-26T07:00:00", "2026-09-26T07:10:00", 10, 147, 3.4,
                List.of(new FailedLoginAnomalyService.RuleHit("GLOBAL_VOLUME", 147, 20, "147 başarısız login / 10 dk"),
                        new FailedLoginAnomalyService.RuleHit("ACCOUNT_TARGETED", 42, 5, "'kullanici.a' hesabına 42 deneme"),
                        new FailedLoginAnomalyService.RuleHit("IP_CREDENTIAL_STUFFING", 31, 10, "10.20.30.40 → 31 farklı kullanıcı")),
                List.of(new FailedLoginAnomalyService.KV("kullanici.a", 42), new FailedLoginAnomalyService.KV("kullanici.b", 17)),
                List.of(new FailedLoginAnomalyService.KV("10.20.30.40", 96), new FailedLoginAnomalyService.KV("2001:db8:85a3::8a2e:370:7334", 22)),
                List.of(new FailedLoginAnomalyService.KV("10.20.30.40", 31)), List.of(),
                new LinkedHashMap<>(Map.of("BAD_PASSWORD", 110L, "UNKNOWN_USER", 37L)));
        addHtml("admin-login-anomaly", "admin", "[Site Monitor] ⚠ Anomali", svc.buildLoginAnomalyHtml(report, "ESCALATION"), "critical");
        addHtml("admin-login-anomaly-resolved", "admin", "[Site Monitor] ✅ Login anomalisi normale döndü",
                svc.buildLoginAnomalyResolvedHtml("2026-09-26T07:00:00", "2026-09-26T07:40:00", 147), "ok");
    }

    // ── #20–25 Sorun bildirimleri ────────────────────────────────────────────

    private void issues() {
        List<EmailNotificationService.InlineImage> shots = List.of(
                new EmailNotificationService.InlineImage("shot0", new byte[]{1}, "image/png"),
                new EmailNotificationService.InlineImage("shot1", new byte[]{1}, "image/png"));
        addHtml("issue-login-report", "issue", "[Site Monitor] 🛟 Giriş Sorunu Bildirimi",
                svc.buildLoginIssueHtml("LIR-2026-000042", "kullanici.a", "kullanici.a@example.com",
                        "HTTP 423 Locked — hesap geçici olarak kilitlendi (5 başarısız deneme)", "Şifremi doğru girdiğim hâlde giriş yapamıyorum.\nDün akşamdan beri böyle.",
                        shots, "10.20.30.40", LONG_UA, "2026-09-26T07:00:00", false), "ok");
        addHtml("issue-login-ack", "issue", "[Site Monitor] Sorun bildiriminiz alındı",
                svc.buildLoginIssueHtml("LIR-2026-000042", "kullanici.a", "kullanici.a@example.com", "HTTP 423 Locked",
                        "Şifremi doğru girdiğim hâlde giriş yapamıyorum.", shots, null, null, "2026-09-26T07:00:00", true), "ok");
        // Kimliksiz login "sorun bildir" onayı — NÖTR (2026-10-08): kullanıcı girdisi/görsel yok.
        addHtml("issue-login-ack-neutral", "issue", "[Site Monitor] Sorun bildiriminiz alındı",
                svc.buildLoginIssueAckNeutralHtml("LIR-2026-000042", "2026-09-26T07:00:00"), "ok");
        addHtml("issue-client-error", "issue", "[Site Monitor] 🐞 Uygulama Hatası",
                svc.buildClientErrorHtml("CER-2026-000007", "kullanici.a",
                        "TypeError: Cannot read properties of undefined (reading 'map')\n    at CertificateTable (https://sitemonitor.example.com/assets/index-8f3a9c2d.js:1:48213)\n"
                        + "    at renderWithHooks (https://sitemonitor.example.com/assets/vendor-react-1a2b3c.js:12:2211)",
                        "Sekme: Sertifika Envanteri · Tema: açık · Dil: tr", "10.20.30.40", LONG_UA, "2026-09-26T07:00:00"), "ok");
        addHtml("issue-user-report", "issue", "[Site Monitor] 📝 Sorun Bildirimi",
                svc.buildUserIssueHtml("USR-2026-000015", "kullanici.a", "kullanici.a@example.com", "BLOCKER",
                        "Rapor dışa aktarımı PDF'te Türkçe karakterleri (ğüşıöç) bozuk gösteriyor.\nEk ekran görüntülerine bakabilirsiniz.",
                        "Error: export failed (500)", "CER-2026-000007", "reports", "20.87.0", shots, "10.20.30.40", LONG_UA,
                        "2026-09-26T07:00:00"), "ok");
        List<Map<String, String>> items = new ArrayList<>();
        for (int i = 1; i <= 5; i++) items.add(Map.of("refCode", "USR-2026-00001" + i, "username", "kullanici." + (char) ('a' + i),
                "summary", i == 3 ? "Çok uzun bir özet: " + TR + " — rapor ekranında filtreler sıfırlanıyor ve sayfa yeniden yükleniyor" : "Kısa özet " + i));
        addHtml("issue-digest", "issue", "[Site Monitor] 📝 Sorun Bildirimleri Özeti", svc.buildIssueDigestHtml(items, "25.09.2026 10:00 – 26.09.2026 10:00"), "ok");
        addHtml("issue-login-resolved", "issue", "[Site Monitor] ✅ Giriş sorunu çözümlendi",
                svc.buildLoginIssueResolvedHtml("LIR-2026-000042", "kullanici.a", "kullanici.a@example.com", "HTTP 423 Locked",
                        "Şifremi doğru girdiğim hâlde giriş yapamıyorum.", "2026-09-26T07:00:00",
                        "Hesap kilidi kaldırıldı; parola politikası gereği yeni parola belirlemeniz gerekiyor.", "2026-09-26T09:30:00", shots), "ok");
        // Konuşma dizisi (2026-09-26): yönetici yanıtı + durum geçişi — kısa mailler, "Bildirimi aç" derin bağlantısıyla.
        addHtml("issue-admin-reply", "issue", "[Site Monitor] Bildiriminize yanıt verildi",
                svc.buildIssueReplyHtml(42L, "LIR-2026-000042", "kullanici.a", "IN_PROGRESS",
                        "Merhaba, kaydınızı inceledik. Hesabınızın kilidi kaldırıldı; lütfen bir kez daha deneyip sonucu buradan yazar mısınız?\n\nTeşekkürler.",
                        "2026-09-26T08:15:00", "Şifremi doğru girdiğim hâlde giriş yapamıyorum.\nDün akşamdan beri böyle."), "ok");
        addHtml("issue-status-in-progress", "issue", "[Site Monitor] Bildiriminizin durumu güncellendi",
                svc.buildIssueStatusHtml(42L, "LIR-2026-000042", "kullanici.a", "IN_PROGRESS",
                        "Kullanıcıyla iletişime geçildi; AD tarafında kilit kaydı inceleniyor.",
                        "2026-09-26T08:10:00", TR + " — " + LONG_URL), "ok");
    }

    // ── #29–30 Hatırlatmalar ─────────────────────────────────────────────────

    private void reminders() {
        addHtml("reminder-weekly", "reminder", "[Site Monitor] Takım A — Haftalık rapor hatırlatması",
                svc.buildWeeklyReportReminderHtml("Takım A", "2026-W39 (22–26 Eylül 2026)", BASE + "/?tab=weeklyreports", "bugün saat 15:00"), "ok");
        addHtml("reminder-domain", "reminder", "[Site Monitor] example.com — alan adı bitişine 12 gün",
                svc.buildDomainExpiryReminderHtml("Kurumsal Web Sitesi", "example.com", 12, "2026-10-08T00:00:00Z", 14,
                        "Örnek Registrar Ltd. Şti.", "WARNING", 17L), "ok");
        addHtml("reminder-domain-expired", "reminder", "[Site Monitor] " + LONG_HOST + " — alan adı kaydı doldu",
                svc.buildDomainExpiryReminderHtml(TR, LONG_HOST, -3, "2026-09-23T00:00:00Z", 0, null, "CRITICAL", 18L), "critical");
        // Sessiz saat özeti (2026-10-01, onaylı öneri 15): açık + pencerede çözülmüş karışık; uzun ad/hedef ve tümü çözülmüş.
        List<EmailNotificationService.QuietDigestRow> mixed = List.of(
                new EmailNotificationService.QuietDigestRow(41L, "WARNING", "Kurumsal Web Sitesi", "Erişim Kesintisi",
                        "2026-09-30T20:12:00", null, false),
                new EmailNotificationService.QuietDigestRow(42L, "HIGH", LONG_HOST, "Port Kesintisi",
                        "2026-09-30T22:40:00", null, false),
                new EmailNotificationService.QuietDigestRow(43L, "WARNING", "ödeme-api.example.com/health", "HTTP Yavaş Yanıt",
                        "2026-09-30T23:05:00", "2026-09-30T23:41:00", true));
        addHtml("reminder-quiet-digest", "reminder", EmailNotificationService.quietDigestSubject("Takım A", mixed),
                svc.buildQuietDigestHtml("Takım A", "30.09.2026 22:00–07:00", mixed), "ok");
        List<EmailNotificationService.QuietDigestRow> allResolved = List.of(
                new EmailNotificationService.QuietDigestRow(44L, "WARNING", TR, "Sertifika Süre Bitişi",
                        "2026-09-30T19:30:00", "2026-09-30T21:10:00", true));
        addHtml("reminder-quiet-digest-resolved", "reminder", EmailNotificationService.quietDigestSubject(TR, allResolved),
                svc.buildQuietDigestHtml(TR, "30.09.2026 22:00–07:00", allResolved), "ok");
    }

    // ── #33 Olay & Hata bildirimi ────────────────────────────────────────────

    private void incidents() {
        // Yönetici özeti düzeni (2026-12-03): YENİ = kısmi veri (yüksek önem, inceleniyor, müşteri adedi var, teknik hata / süre
        // yok, SLA henüz belli değil → 3 kutucuk), ÇÖZÜLDÜ = 4 kutucuk dolu (kritik, SLA ihlali, kesinti kimliği, runbook, kodlar),
        // GÜNCELLENDİ = asgari kayıt (kutucuk satırı hiç çizilmez), ÇÖZÜLDÜ (ihlal yok) = orta önem, 1 günü aşan süre, aynı
        // dakikada tespit, nötr "İhlal yok" SLA kutucuğu (yeşil değil), teknik hata girilmemiş → 3 kutucuk.
        String team = "Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi";
        Map<String, Object> inc = map("title", "Ödeme servisi kesintisi — kart işlemleri reddediliyor (" + TR + ")", "team_name", team,
                "severity", "HIGH", "status", "INVESTIGATING", "channel", "Mobil · İnternet Şubesi", "service", LONG_HOST,
                "category", "INFRASTRUCTURE", "occurred_at", "2026-09-26T06:40:00", "detected_at", "2026-09-26T06:45:00",
                "sla_breached", false, "affected_customers", 3_400,
                "rca_summary", "Yük dengeleyicideki **sertifika zinciri** eksik dağıtıldı.\n\n| Bileşen | Durum |\n| --- | --- |\n| LB-1 | Hatalı |\n| LB-2 | Sağlıklı |",
                "description", "- İstemci TLS el sıkışması `unknown_ca` ile düştü\n- [ ] Ara sertifika eklenecek\n- [x] Trafik LB-2'ye alındı\n\n![Grafik](/api/incidents/images/9)",
                "business_impact", "Kart ile ödeme adımında işlemlerin yaklaşık %35'i reddedildi.");
        addHtml("incident-new", "incident", "[Site Monitor] Yeni Olay",
                svc.buildIncidentNotificationHtml(inc, "Ayşe Yılmaz (Dijital Kanallar / Grup Müdürü)", "NEW",
                        BASE + "/?tab=incident-history&incident=12", true, null,
                        new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(true, false, true)), "ok");
        Map<String, Object> res = new LinkedHashMap<>(inc);
        res.put("severity", "CRITICAL");
        res.put("status", "RESOLVED");
        res.put("resolved_at", "2026-09-26T08:10:00");
        res.put("duration_minutes", 90);
        res.put("affected_customers", 1_250);
        res.put("affected_transactions", 18_200);
        res.put("sla_breached", true);
        res.put("error_budget_burn_pct", 38.5);
        res.put("problem_types", "Konfigürasyon,Plansız Değişiklik");
        res.put("error_code", "E-TLS-0042");
        res.put("tags", "ödeme, tls,sertifika");
        res.put("runbook_url", "https://confluence.example.com/display/SRE/Odeme+Servisi+TLS+Zinciri+Runbook+Uzun+Bir+Sayfa+Adi");
        res.put("resolution_steps", "1. Trafik sağlıklı düğüme yönlendirildi.\n2. Zincir yeniden dağıtıldı.\n3. İzleme 30 dk boyunca temiz.");
        // Teknik hata adedi + kesinti kaynaklı (2026-11-20): yalnız bu örnek taşır — diğerleri "girilmemiş" hâli gösterir.
        res.put("tech_error_count", 12_450L);
        res.put("outage_related", Boolean.TRUE);
        res.put("outage_id", "INC-2026-0926-ODEME-KART-ISLEMLERI");
        addHtml("incident-resolved", "incident", "[Site Monitor] Olay Çözüldü",
                svc.buildIncidentNotificationHtml(res, "Müdür Bey", "RESOLVED", BASE + "/?tab=incident-history&incident=12", true, null,
                        new com.sitemonitor.service.mail.IncidentRecordMail.Recipients(false, true, true)), "ok");
        Map<String, Object> upd = map("title", "Raporlama gecikmesi", "team_name", "Takım A", "severity", "LOW", "status", "MITIGATED",
                "occurred_at", "2026-09-26T06:40:00");
        addHtml("incident-updated", "incident", "[Site Monitor] Olay Güncellendi",
                svc.buildIncidentNotificationHtml(upd, null, "UPDATED", BASE + "/?tab=incident-history&incident=13"), "ok");
        Map<String, Object> met = map("title", "Mobil uygulamada giriş yavaşlığı", "team_name", "Takım B", "severity", "MEDIUM",
                "status", "RESOLVED", "category", "APPLICATION", "occurred_at", "2026-09-27T11:05:00",
                "detected_at", "2026-09-27T11:05:00", "resolved_at", "2026-09-28T13:20:00", "duration_minutes", 1_575,
                "sla_breached", false, "outage_related", Boolean.FALSE,
                "rca_summary", "Oturum servisinin bağlantı havuzu tükendi.",
                "business_impact", "Girişler ortalama 8 sn sürdü; işlem kaybı yok.",
                "resolution_steps", "Havuz boyutu 40'tan 80'e çıkarıldı.");
        addHtml("incident-resolved-no-breach", "incident", "[Site Monitor] Olay Çözüldü",
                svc.buildIncidentNotificationHtml(met, "Müdür Bey", "RESOLVED", BASE + "/?tab=incident-history&incident=14"), "ok");
    }

    // ── #26–28 Haftalık rapor (PO onayı / müdür / iade) + onaya sunuldu ──────

    static final String WR_CONTENT = """
        {"version":1,
         "item1":{"total":12,"urgent":2,"high":3,"medium":4,"low":3,"status_counts":{"working":7,"planned":2,"on_hold":1,"done":2},"tracking_url":"https://jira.example.com/x",
                  "notes_md":"| Kayıt | Durum |\\n| --- | --- |\\n| SSL yenileme | Tamamlandı |\\n| DNS temizliği | Devam ediyor |"},
         "item2":{"open_incidents":0,"problem_records":0,"postmortems":0,"incidents_url":"https://jira.example.com/inc","notes_md":""},
         "item3":{"notes_md":"- Çalışma A — tamamlandı\\n- [x] Çalışma B\\n- [ ] Çalışma C — devam ediyor\\n\\n```\\nkubectl rollout status deploy/site-monitor\\n```"},
         "item4":{"channels":[{"id":"c-1","name":"İnternet Şubesi","notes_md":"![Grafik](/api/weekly-reports/images/5)"},
                              {"id":"c-2","name":"Mobil","notes_md":"Kritik iş yok."}]}}
        """;

    private void weekly() {
        Map<String, Object> kpi = map("score", 82, "score_band", "amber",
                "manager_text", "Bu hafta 2 sertifika 7 gün içinde doluyor; kesinti süresi geçen haftaya göre %40 azaldı.",
                "actions", List.of(map("name", LONG_HOST, "type", "cert", "tier", 1, "days_left", 5),
                        map("name", "example.com", "type", "domain", "tier", 2, "days_left", 12)),
                "lookahead", List.of(map("name", "api.example.com", "type", "cert", "tier", 3, "days_left", 24)),
                "total_certs", 212, "expiring", 3, "alarms", 14, "critical", 2, "uptime_pct", 99.87,
                "monitoring", List.of(map("type", "http", "active", 40, "success_pct", 99.9, "alarms", 2),
                        map("type", "scripted", "active", 6, "success_pct", 97.5, "alarms", 3), map("type", "ping", "active", 0)),
                "domain_protection", map("total", 18, "listed", 0, "unlocked", 2, "lock_unverified", 1));
        addHtml("weekly-report-po", "weekly", "[Site Monitor] Takım A — raporu onayınızı bekliyor",
                svc.buildWeeklyReportHtml("Takım A", "2026-W39 (22–26 Eylül 2026)", "PO Kişi", WR_CONTENT, true,
                        Map.of(5L, 1600), null, null, null, BASE + "/api/weekly-reports/approve-link?token=ABC123", kpi), "ok");
        addHtml("weekly-report-manager", "weekly", "[Site Monitor] [Takım A] Haftalık Rapor",
                svc.buildWeeklyReportHtml("Takım A", "2026-W39 (22–26 Eylül 2026)", "Müdür Bey", WR_CONTENT, true, Map.of(5L, 480),
                        "PO Kişi", "2026-09-26T09:00:00", "2026-09-26T09:05:00", null, kpi), "ok");
        addHtml("weekly-report-rejected", "weekly", "[Site Monitor] Takım A — raporu iade edildi",
                svc.buildWeeklyReportRejectedHtml("Takım A", "2026-W39", "Madde 2 eksik.\nPostmortem bağlantısını ekleyiniz.\n- Olay A\n- Olay B", "PO Kişi"), "ok");
        addHtml("weekly-report-submitted", "weekly", "[Site Monitor] Takım A — raporu onayınızı bekliyor",
                svc.buildWeeklyReportSubmittedHtml("Takım A", "2026-W39", "Ekip Üyesi", BASE + "/api/weekly-reports/approve-link?token=ABC123"), "ok");
    }

    // ── #31–32 Raporlar ──────────────────────────────────────────────────────

    private void reports() {
        // Haftalık Erişilebilirlik (2026-09-28 yeniden tasarım): olağan / %100 / kötü / büyük takım / veri yok —
        // alarm tarafı GERÇEK eşleyiciden geçer (WeeklyAvailabilitySamples).
        for (WeeklyAvailabilitySamples.Case c : WeeklyAvailabilitySamples.all()) {
            addHtml(c.slug(), "report", "[Site Monitor] Takım A — Haftalık Erişilebilirlik", c.html(svc), "ok");
        }
        // Aylık envanter (2026-09-28 yeniden tasarım): veri GERÇEK özetleyiciden geçer (CertInventorySamples).
        addHtml("report-inventory", "report", "[Site Monitor] Aylık Sertifika Envanteri",
                svc.buildCertInventoryReportHtml(com.sitemonitor.service.report.CertInventorySamples.large()), "ok");
        addHtml("report-inventory-mid", "report", "[Site Monitor] Aylık Sertifika Envanteri",
                svc.buildCertInventoryReportHtml(com.sitemonitor.service.report.CertInventorySamples.medium()), "ok");
        addHtml("report-inventory-clean", "report", "[Site Monitor] Aylık Sertifika Envanteri",
                svc.buildCertInventoryReportHtml(com.sitemonitor.service.report.CertInventorySamples.quiet()), "ok");
        addHtml("report-inventory-empty", "report", "[Site Monitor] Aylık Sertifika Envanteri",
                svc.buildCertInventoryReportHtml(com.sitemonitor.service.report.CertInventorySamples.empty()), "ok");
        // Aylık yönetici özeti (2026-10-10): veri GERÇEK bölüm hesaplarından geçer (ExecutiveSummarySamples).
        for (var e : java.util.Map.of(
                "report-executive", com.sitemonitor.service.report.executive.ExecutiveSummarySamples.full(),
                "report-executive-quiet", com.sitemonitor.service.report.executive.ExecutiveSummarySamples.quiet()).entrySet()) {
            com.sitemonitor.service.mail.MailDoc.Mail m = com.sitemonitor.service.mail.ExecutiveSummaryMail.build(
                    e.getValue(), BASE, "10.10.2026 12:00", "site-monitor-yonetici-ozeti-2026-09.pdf");
            add(e.getKey(), "report", com.sitemonitor.service.mail.ExecutiveSummaryMail.subject(e.getValue()), m.html(), m.text(), "ok");
        }
        // R2 (2026-12-10): yöneticinin notu postanın en üstünde; gönderim öncesi "hazır, gözden geçir" postası.
        {
            var noted = com.sitemonitor.service.report.executive.ExecutiveSummarySamples.full().withNote(
                    new com.sitemonitor.service.report.executive.ExecutiveSummary.Note(
                            "Eylülde **iki** planlı bakım dışı kesinti yaşandı.\n- Ödeme API: 3 saatlik DNS sorunu\n- Kampanya sayfası: sertifika yenileme gecikmesi",
                            "Ayşe Yılmaz (Dijital Kanallar / Uygulama Yöneticisi)", "2026-10-01T07:00:00"));
            com.sitemonitor.service.mail.MailDoc.Mail m = com.sitemonitor.service.mail.ExecutiveSummaryMail.build(
                    noted, BASE, "10.10.2026 12:00", "site-monitor-yonetici-ozeti-2026-09.pdf");
            add("report-executive-note", "report", com.sitemonitor.service.mail.ExecutiveSummaryMail.subject(noted), m.html(), m.text(), "ok");
            var full = com.sitemonitor.service.report.executive.ExecutiveSummarySamples.full();
            com.sitemonitor.service.mail.MailDoc.Mail r = com.sitemonitor.service.mail.ExecutiveSummaryReviewMail.build(
                    full, BASE, "04.10.2026 09:00", 3);
            add("report-executive-review", "report", com.sitemonitor.service.mail.ExecutiveSummaryReviewMail.subject(full),
                    r.html(), r.text(), "ok");
        }
        // Yıl Özeti (2026-12-31): sahte veriyle TR + EN; kişi listesi postada yer almaz.
        for (String lang : java.util.List.of("tr", "en")) {
            var data = com.sitemonitor.service.yearreview.YearReviewSamples.payload(2026, false, lang);
            com.sitemonitor.service.mail.MailDoc.Mail m = com.sitemonitor.service.mail.YearReviewMail.build(data, lang, BASE);
            add("report-year-review-" + lang, "report", com.sitemonitor.service.mail.YearReviewMail.subject(2026, lang),
                    m.html(), m.text(), "ok");
        }
        // R2 (2026-12-10): haftalık erişilebilirlik postasının "İzlemeler" bölümü (ayar açıkken) ve envanteri olmayan takım.
        {
            var c = WeeklyAvailabilitySamples.typical();
            addHtml("weekly-availability-monitors", "report", "[Site Monitor] Takım A — Haftalık erişilebilirlik özeti",
                    svc.buildWeeklyAvailabilityHtml("Takım A", WeeklyAvailabilitySamples.WEEK, c.rows(), c.summary(), c.att(), c.ps(),
                            c.dep(), c.weak(), c.dom(), c.insights(), WeeklyMonitorsMailTest.sample()), "ok");
            addHtml("weekly-availability-monitors-only", "report", "[Site Monitor] Takım B — Haftalık erişilebilirlik özeti",
                    svc.buildWeeklyAvailabilityHtml("Takım B", WeeklyAvailabilitySamples.WEEK, java.util.List.of(), WeeklyAvailabilitySamples.summary(java.util.List.of()), null,
                            null, null, null, null, null, WeeklyMonitorsMailTest.sample()), "ok");
        }
        // Kanal teknik hata raporu (2026-10-13): TR (dolu) ve EN (boş değerler) — gövde kısa, asıl içerik PDF ekinde.
        for (String lang : java.util.List.of("tr", "en")) {
            var t = com.sitemonitor.service.techerror.TechErrorTemplate.defaults(lang);
            java.util.Map<String, Object> tf = new java.util.LinkedHashMap<>(java.util.Map.of(
                    "error-rate", 0.42, "total-tx", 12500000, "tx-increase", true,
                    "tx-increase-pct", 3.2, "sla-rate", 99.97, "sla-above", true, "error-count", 52500));
            // 2026-10-17: map yapılmamış hatalar özet kartında; açıklaması ilgili cümlenin altına düşer
            tf.put("unmapped-count", 1250);
            tf.put("unmapped-rate", 2.38);
            tf.put("unmapped-note", "Yeni hata kodları eşlenmedi.\n- **E-1042** kart limiti\n- E-2210 zaman aşımı");
            // 2026-10-18: kısaltmayla girilmiş toplam işlem ("12,5M") ve sıfır kota hatası (yeşil tik — CID görsel)
            tf.put("quota-count", 0);
            tf.put("quota-rate", 0);
            // 2026-10-18 (veri tekrarı yok): kesinti yok → kesinti alanları muaf, cevap özetin kesinti cümlesinde. Özette yazılan
            // her değer Verileri / Oranları bölümünde tekrar basılmaz: bu örnekte iki bölüm de hiç basılmaz (kullanıcı kararı
            // "Verileri'ni kaldıralım"), map açıklaması özetin sonunda alanın adıyla
            tf.put("had-outage", false);
            // 2026-10-18: anomali konusu — cevaplardan kurulan giriş metni + konunun görseli (kartın içinde, cid)
            java.util.Map<String, Object> topic = new java.util.LinkedHashMap<>();
            topic.put("id", "k1");
            topic.put("topic", "Kart Limiti Sorgusu");
            topic.put("title_auto", true);
            topic.put("description", "Limit sorgusu servisinde yanıt süresi uzadı.\n- Etki: mobil uygulama\n- Çözüm: **önbellek** yenilendi");
            topic.put("date", "2026-09-12");
            topic.put("start", "14:00");
            topic.put("end", "15:30");
            topic.put("errors", 1250);
            // Dönemde kesinti yok (yukarıda had-outage = Hayır) → konu da kesinti kaynaklı değil (tutarlı örnek)
            topic.put("outage", false);
            topic.put("impact", true);
            topic.put("customers", 320);
            topic.put("captions", java.util.Map.of("1", "Saatlik hata adedi"));
            var v = "tr".equals(lang)
                    ? com.sitemonitor.service.techerror.TechErrorCalc.apply(t, com.sitemonitor.service.techerror.TechErrorValues.normalize(
                            java.util.Map.of("fields", tf, "issues", java.util.Map.of("issues", java.util.List.of(topic)),
                                    "units", java.util.Map.of("total-tx", 6)), t,
                            java.time.YearMonth.of(2026, 9)), null)
                    : com.sitemonitor.service.techerror.TechErrorValues.Values.empty();
            // 2026-10-17 (S5): görseller gövdede de — bir yarım ve bir tam yuva (sözleşme: cid görsel, MSO dışı sabit genişlik yok)
            java.util.Map<String, com.sitemonitor.service.techerror.TechErrorPdfInput.Image> timgs = "tr".equals(lang)
                    ? java.util.Map.of("annual-summary", samplePng(1400, 700, 0x2563eb), "annual-tech-rate", samplePng(1600, 500, 0x16a34a),
                            "iss:issues:k1:1", samplePng(1200, 400, 0xdc2626))
                    : java.util.Map.of();
            var in = new com.sitemonitor.service.techerror.TechErrorPdfInput(t, v, "Bireysel İnternet Şubesi",
                    "Dijital Kanallar Uygulama Geliştirme (Bireysel / Mobil)", 2026, 9, "Ayşe Yılmaz",
                    java.time.Instant.parse("2026-10-02T06:30:00Z"), timgs);
            com.sitemonitor.service.mail.MailDoc.Mail m = com.sitemonitor.service.mail.TechErrorReportMail.build(in, BASE,
                    "bireysel-internet-subesi-teknik-hata-2026-09.pdf");
            add("report-tech-error-" + lang, "report", com.sitemonitor.service.mail.TechErrorReportMail.subject(in), m.html(), m.text(), "ok");
        }
        // PO onayı (2026-10-17, S6): istek postası (onay kartı + tam gövde, 1000 px) ve isteyene karar postaları (600 px)
        {
            var t = com.sitemonitor.service.techerror.TechErrorTemplate.defaults("tr");
            var v = com.sitemonitor.service.techerror.TechErrorValues.normalize(java.util.Map.of("fields",
                    java.util.Map.of("total-tx", 12500000, "error-count", 52500, "sla-rate", 99.97)), t);
            var in = new com.sitemonitor.service.techerror.TechErrorPdfInput(t, v, "Mobil", "Dijital Kanallar", 2026, 9, "Ayşe Yılmaz",
                    java.time.Instant.parse("2026-10-02T06:30:00Z"), java.util.Map.of());
            var req = com.sitemonitor.service.mail.TechErrorApprovalMail.request(in, com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(),
                    BASE, "mobil-teknik-hata-2026-09.pdf", 100L, 10L, "Ayşe Yılmaz", "Mehmet Kaya", 2,
                    BASE + "/api/tech-error-reports/approve-link?token=ornek-belirtec", 14);
            add("report-tech-error-approval-tr", "report", com.sitemonitor.service.mail.TechErrorApprovalMail.requestSubject(in),
                    req.mail().html(), req.mail().text(), "ok");
            String title = "Mobil Kanalı Teknik Hata Mesajları - Eylül 2026";
            var ok = com.sitemonitor.service.mail.TechErrorApprovalMail.decision(title, false, true, "Uygun, teşekkürler.", "Mehmet Kaya", "SENT",
                    java.util.List.of("ceo@example.com", "cto@example.com"), BASE, 100L, 10L);
            add("report-tech-approval-approved-tr", "report", com.sitemonitor.service.mail.TechErrorApprovalMail.decisionSubject(title, false, true),
                    ok.html(), ok.text(), "ok");
            var rej = com.sitemonitor.service.mail.TechErrorApprovalMail.decision(title, false, false,
                    "Kota hatalarının açıklaması eksik; grafikler güncellenmeli.", "Mehmet Kaya", null, java.util.List.of(), BASE, 100L, 10L);
            add("report-tech-approval-rejected-tr", "report", com.sitemonitor.service.mail.TechErrorApprovalMail.decisionSubject(title, false, false),
                    rej.html(), rej.text(), "warn");
            // 12. sürüm (2026-10-17, C9 / C10): dönem hatırlatması (takıma; TR + EN), onay hatırlatması (PO'ya), diğer PO'lara bilgi.
            // Slug "report-tech-error" ile BAŞLAMAZ: o önek 1000 px rapor gövdesine ayrılmış; bunlar 640 px kısa postalar.
            var items = java.util.List.of(
                    new com.sitemonitor.service.mail.TechErrorReminderMail.Item("Bireysel İnternet Şubesi ve Mobil Bankacılık Ortak Kanalı (Dijital Kanallar)",
                            com.sitemonitor.service.mail.TechErrorReminderMail.State.MISSING, false),
                    new com.sitemonitor.service.mail.TechErrorReminderMail.Item("Mobil", com.sitemonitor.service.mail.TechErrorReminderMail.State.PENDING, true),
                    new com.sitemonitor.service.mail.TechErrorReminderMail.Item("POS", com.sitemonitor.service.mail.TechErrorReminderMail.State.DRAFT, true));
            for (boolean en : new boolean[] { false, true }) {
                var rem = com.sitemonitor.service.mail.TechErrorReminderMail.team("Dijital Kanallar Uygulama Geliştirme", 3L, 2026, 9, items, en,
                        BASE, 5, 3);
                add("report-tech-reminder-" + (en ? "en" : "tr"), "report",
                        com.sitemonitor.service.mail.TechErrorReminderMail.teamSubject(2026, 9, en, "Dijital Kanallar Uygulama Geliştirme"),
                        rem.html(), rem.text(), "warn");
            }
            var apr = com.sitemonitor.service.mail.TechErrorReminderMail.approval(title, false, "Mehmet Kaya", "Ayşe Yılmaz",
                    java.time.Instant.parse("2026-10-02T06:30:00Z"), 3, java.time.Instant.parse("2026-10-16T06:30:00Z"),
                    com.sitemonitor.service.mail.TechErrorApprovalMail.reportUrl(BASE, 10L, 100L), "Dijital Kanallar", 3);
            add("report-tech-approval-reminder-tr", "report", com.sitemonitor.service.mail.TechErrorReminderMail.approvalSubject(title, false),
                    apr.html(), apr.text(), "warn");
            var info = com.sitemonitor.service.mail.TechErrorReminderMail.approverInfo(title, false, true, "Mehmet Kaya",
                    java.time.Instant.parse("2026-10-05T07:00:00Z"), "Uygun, teşekkürler.", com.sitemonitor.service.mail.TechErrorApprovalMail.reportUrl(BASE, 10L, 100L));
            add("report-tech-approval-info-tr", "report", com.sitemonitor.service.mail.TechErrorReminderMail.infoSubject(title, false, true),
                    info.html(), info.text(), "ok");
        }
    }

    /** Düz renkli PNG (örnek rapor görseli). */
    static com.sitemonitor.service.techerror.TechErrorPdfInput.Image samplePng(int w, int h, int rgb) {
        java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = bi.createGraphics();
        try {
            g.setColor(new java.awt.Color(rgb));
            g.fillRect(0, 0, w, h);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(w / 10, h / 4, w / 3, h / 2);
        } finally {
            g.dispose();
        }
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(bi, "png", bo);
            return new com.sitemonitor.service.techerror.TechErrorPdfInput.Image(bo.toByteArray(), w, h);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
