package com.sitemonitor.service;

import com.sitemonitor.model.SmtpSettings;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.mail.MailKit;
import com.sitemonitor.service.mail.MailTokens;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Daha önce HTML testi OLMAYAN e-posta türlerinin içerik testleri + e-posta yeniden tasarımında
 * (2026-09-26) düzeltilen kusurların kilitleri: açık ton (konu metninden tahmin yok), iade notunun
 * satır sonları, SMTP test e-postasında tırnak kaçışı, sendHtml hunisinin multipart/alternative gönderimi.
 */
class EmailTypeContentTest {

    private static final String BASE = "https://sitemonitor.example.com";
    private EmailNotificationService svc;
    private SmtpSettingsService settingsService;
    private SmtpMailService smtpMailService;
    private JavaMailSenderImpl sender;

    @BeforeEach
    void setUp() {
        AppSettingsService appSettings = mock(AppSettingsService.class);
        lenient().when(appSettings.getString(any(), any())).thenAnswer(inv -> BASE);
        settingsService = mock(SmtpSettingsService.class);
        SmtpSettings s = new SmtpSettings();
        s.setEnabled(true);
        s.setFromAddress("noreply@example.com");
        lenient().when(settingsService.getOrDefaults()).thenReturn(s);
        smtpMailService = mock(SmtpMailService.class);
        sender = mock(JavaMailSenderImpl.class);
        lenient().when(smtpMailService.currentSender()).thenReturn(sender);
        lenient().when(sender.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
        EmailTemplateBuilder tb = new EmailTemplateBuilder(appSettings);
        ReflectionTestUtils.setField(tb, "appBaseUrl", BASE);
        svc = new EmailNotificationService(settingsService, smtpMailService, mock(NotificationLogRepository.class), appSettings, tb);
    }

    // ── Aylık sertifika envanteri ────────────────────────────────────────────

    @Test
    @DisplayName("envanter (2026-09-28): KPI kutuları, ≤7 gün kırmızı hap, bulgu grubu sayısı (+N daha), ek adları AYRI kaçırılır, CTA ?tab=domains")
    void inventoryReport() {
        var cert = new com.sitemonitor.service.mail.CertInventoryMail.Cert("a.example.com", "Takım A", 1, 5, "01.10.2026", "DigiCert Inc", "geçerli");
        var findings = new java.util.ArrayList<com.sitemonitor.service.mail.CertInventoryMail.Finding>();
        for (int i = 0; i < 13; i++) findings.add(new com.sitemonitor.service.mail.CertInventoryMail.Finding("b" + i + ".example.com", "Takım yok"));
        var report = new com.sitemonitor.service.mail.CertInventoryMail.Report("Eylül 2026", "Tüm kurum envanteri", 2, 12, 3, 15,
                new com.sitemonitor.service.mail.CertInventoryMail.Buckets(0, 1, 0, 0, 0, 10, 1), 0, List.of(cert), List.of(),
                List.of(new com.sitemonitor.service.mail.CertInventoryMail.FindingGroup("missing", "Sahipsiz kayıtlar", 13, findings)), 13,
                List.of(), List.of(),
                List.of(new com.sitemonitor.service.mail.CertInventoryMail.Attachment("env<1>.csv", "CSV"),
                        new com.sitemonitor.service.mail.CertInventoryMail.Attachment("env.pdf", "PDF")), null, null);
        String html = svc.buildCertInventoryReportHtml(report);
        assertThat(html).contains(">Toplam kayıt</p>").contains(">15</p>").contains("12 aktif · 3 pasif")
                .contains("a.example.com").contains(">5 gün</span>").contains("color:" + MailTokens.DESTRUCTIVE)   // ≤7 gün kırmızı
                .contains(">Veri yok</p>").doesNotContain("null gün")
                .contains(">Sahipsiz kayıtlar</td>").contains(">13 kayıt</td>").contains("+3 kayıt daha")
                .contains("env&lt;1&gt;.csv").doesNotContain("env<1>.csv").contains(">env.pdf</span>")          // her ad AYRI kaçırılır
                .contains(BASE + "/?tab=domains");
        var clean = new com.sitemonitor.service.mail.CertInventoryMail.Report("Eylül 2026", "Tüm kurum envanteri", 1, 1, 0, 1,
                new com.sitemonitor.service.mail.CertInventoryMail.Buckets(0, 0, 0, 0, 0, 1, 0), 0, List.of(),
                List.of(new com.sitemonitor.service.mail.CertInventoryMail.Cert("a.example.com", "Takım A", 1, 200, "13.04.2027", "DigiCert Inc", "geçerli")),
                List.of(), 0, List.of(), List.of(), List.of(), null, null);
        assertThat(svc.buildCertInventoryReportHtml(clean))
                .contains("Envanterde eksik, hatalı veya güncel olmayan kayıt bulunmadı").doesNotContain("ektedir");
    }

    // ── Alan adı süre bitişi hatırlatması ────────────────────────────────────

    @Test
    @DisplayName("alan adı hatırlatması: kalan gün metriği + eşik; dolmuş kayıt 'gün önce doldu' + KRİTİK; monitör yoksa buton yok")
    void domainReminder() {
        String html = svc.buildDomainExpiryReminderHtml("Kurumsal Site", "example.com", 12, "2026-10-08T00:00:00Z", 14,
                "Örnek Registrar", "WARNING", 17L);
        assertThat(html).contains("example.com").contains(">12<").contains("gün kaldı").contains("08.10.2026")
                .contains("14 gün").contains("Örnek Registrar").contains("UYARI")
                .contains(BASE + "/?tab=domain&amp;monitor=17");
        String expired = svc.buildDomainExpiryReminderHtml("Eski", "old.example.com", -3, "2026-09-23T00:00:00Z", 0, null, "CRITICAL", null);
        assertThat(expired).contains("3 gün önce doldu").contains("KRİTİK").contains("gün önce doldu")
                .doesNotContain("tab=domain&amp;monitor=");
    }

    // ── Alarm fırtınası (HTML) ───────────────────────────────────────────────

    @Test
    @DisplayName("fırtına: sayı + kapsam + hedef listesi + kırpma satırı + olaylar CTA; çözümde hâlâ erişilemeyenler ayrı uyarıyla")
    void stormHtml() {
        List<String> t = new ArrayList<>();
        for (int i = 1; i <= 12; i++) t.add("h" + i + ".example.com");
        String alert = svc.buildStormAlertHtml(40, "Takım A", "Ortak alt ağ", "2026-09-26T07:00:00", t, 28);
        assertThat(alert).contains("40 monitör birden erişilemez").contains("Takım A").contains("Ortak alt ağ")
                .contains("26.09.2026 10:00").contains("h12.example.com").contains("+ 28 monitör daha")
                .contains(BASE + "/?tab=incidents").contains("KRİTİK");
        String rec = svc.buildStormRecoveryHtml(38, 2, "Takım A", "2026-09-26T07:00:00", "2026-09-26T07:48:00", t, 26,
                List.of("h3.example.com", "h7.example.com"));
        assertThat(rec).contains("38 monitör kurtarıldı").contains("48 dakika").contains("Hâlâ erişilemeyen (2)")
                .contains("h7.example.com").contains("ÇÖZÜLDÜ");
        assertThat(svc.buildStormRecoveryHtml(3, 0, "Takım A", "2026-09-26T07:00:00", "2026-09-26T07:05:00", t, 0))
                .doesNotContain("Hâlâ erişilemeyen");
    }

    // ── Sistem bakımı tamamlandı (2026-10-02, kullanıcı isteği) ─────────────────

    @Test
    @DisplayName("bakım tamamlandı: plan + gerçekleşen pencere, uzatma notu (TR + EN), yeşil TAMAMLANDI rozeti; boş neden yazılmaz")
    void systemMaintenanceEnded() {
        var info = new com.sitemonitor.service.mail.SystemMaintenanceMail.Info(
                com.sitemonitor.service.mail.SystemMaintenanceMail.Kind.ENDED, "02.10.2026 22:00 – 23:30", "1 sa 30 dk", null, null,
                "BT Destek · 1234", BASE, "02.10.2026 22:00 – 23:00",
                com.sitemonitor.service.mail.SystemMaintenanceMail.EndShift.EXTENDED);
        var m = com.sitemonitor.service.mail.SystemMaintenanceMail.build(info);
        assertThat(com.sitemonitor.service.mail.SystemMaintenanceMail.subject(info))
                .isEqualTo("[Site Monitor] Planlı bakım tamamlandı · 02.10.2026 22:00 – 23:30");
        assertThat(m.html()).contains("TAMAMLANDI").contains(">Planlanan<").contains("02.10.2026 22:00 – 23:00 (İstanbul saati)")
                .contains(">Gerçekleşen<").contains("02.10.2026 22:00 – 23:30 (İstanbul saati)")
                .contains("uzatıldı, planlanandan geç bitti").contains("It was extended and ended later than planned")
                .contains("Site Monitor yeniden kullanılabilir").contains("BT Destek · 1234").contains(BASE)
                .doesNotContain("Bakım nedeni").doesNotContain("Reason:")
                .contains("color:" + MailTokens.Tone.SUCCESS.strong);
        assertThat(m.text()).contains("Planlı bakım tamamlandı").contains("Gerçekleşen");
    }

    // ── Kodla giriş e-postası (2026-10-02) ───────────────────────────────────

    @Test
    @DisplayName("giriş kodu: büyük kod + geçerlilik + istek zamanı/IP/cihaz + 'siz değilseniz'; KOD konuda ve ön başlıkta YOK; ad kaçışlı")
    void loginCodeMail() {
        var info = new com.sitemonitor.service.mail.LoginCodeMail.Info("<b>Kişi</b> A", "004219", 45,
                "02.10.2026 14:05:09", "192.0.2.10", "Chrome · Windows");
        var m = com.sitemonitor.service.mail.LoginCodeMail.build(info);
        String subject = com.sitemonitor.service.mail.LoginCodeMail.subject();
        assertThat(subject).isEqualTo("[Site Monitor] Giriş kodunuz").doesNotContain("004219");
        assertThat(m.html()).contains(">004219<").contains("45 saniye geçerli").contains("02.10.2026 14:05:09 (İstanbul saati)")
                .contains("192.0.2.10").contains("Chrome · Windows").contains("Bu isteği siz yapmadıysanız")
                .contains("Your one-time Site Monitor sign-in code is 004219")
                .contains("&lt;b&gt;Kişi&lt;/b&gt; A").doesNotContain("<b>Kişi</b>");
        // Ön başlık (posta listesi / kilit ekranı önizlemesi) kodu taşımaz
        java.util.regex.Matcher pre = java.util.regex.Pattern.compile("(?s)<div class=\"preheader\"[^>]*>(.*?)</div>").matcher(m.html());
        assertThat(pre.find()).as("ön başlık çizilmeli").isTrue();
        assertThat(pre.group(1)).contains("45 saniye geçerli").doesNotContain("004219");
        assertThat(m.text()).contains("004219").contains("45 saniye geçerli").doesNotContain("<table");
        assertThat(EmailResponsiveContractTest.violations(m.html(), m.text())).isEmpty();
    }

    @Test
    @DisplayName("giriş kodu gönderimi TEK huniden: mail susturulmuş olsa da (force) multipart/alternative gider; konu kodsuz")
    void loginCodeSend_usesFunnel_force() throws Exception {
        settingsService.getOrDefaults().setEnabled(false);   // alarm e-postası susturulmuş
        String st = svc.sendLoginCode("a@example.com", new com.sitemonitor.service.mail.LoginCodeMail.Info(
                "Kişi A", "731905", 60, "02.10.2026 14:05:09", "192.0.2.10", "Firefox · Linux"));
        assertThat(st).isEqualTo("SENT");
        ArgumentCaptor<MimeMessage> cap = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(cap.capture());
        MimeMessage msg = cap.getValue();
        msg.saveChanges();
        assertThat(msg.getSubject()).isEqualTo("[Site Monitor] Giriş kodunuz");
        List<String> types = new ArrayList<>();
        StringBuilder plain = new StringBuilder();
        collect(msg, types, plain);
        assertThat(types).anyMatch(t -> t.startsWith("multipart/alternative")).anyMatch(t -> t.startsWith("text/html"))
                .anyMatch(t -> t.startsWith("image/png"));   // marka logosu CID
        assertThat(plain.toString()).contains("731905");
        assertThat(svc.sendLoginCode(" ", null)).startsWith("SKIPPED");
    }

    // ── SMTP test ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("SMTP test: sunucu adı TIRNAKLAR dahil kaçırılır (eski esc yalnız & < > kaçırıyordu); düz metin parçası dolu")
    void smtpTestMail() {
        SmtpSettings s = new SmtpSettings();
        s.setHost("smtp\"x'<b>.example.com");
        s.setPort(2525);
        s.setStartTlsEnable(true);
        SmtpMailService smtp = new SmtpMailService(settingsService);
        String html = smtp.buildTestHtml(s);
        assertThat(html).contains("smtp&quot;x&#39;&lt;b&gt;.example.com:2525").doesNotContain("smtp\"x'")
                .contains("STARTTLS").contains("Açık").contains("SMTP ayarlarınız çalışıyor");
        assertThat(MailKit.plainTextFor(html)).contains("Sunucu: smtp\"x'<b>.example.com:2525").contains("STARTTLS: Açık");
    }

    // ── Olay & Hata bildirimi ────────────────────────────────────────────────

    @Test
    @DisplayName("olay: NEW'de çözüldü cümlesi yok; SLA ihlali kırmızı kutucuk; markdown tablo + CID görsel (556px); önizlemede /api URL korunur")
    void incident() {
        Map<String, Object> inc = new LinkedHashMap<>();
        inc.put("title", "Ödeme <kesinti>");
        inc.put("team_name", "Takım A");
        inc.put("severity", "HIGH");
        inc.put("status", "OPEN");
        inc.put("sla_breached", true);
        inc.put("rca_summary", "| A | B |\n| --- | --- |\n| 1 | 2 |");
        inc.put("description", "![g](/api/incidents/images/9)");
        String html = svc.buildIncidentNotificationHtml(inc, "Müdür", "NEW", BASE + "/?tab=incident-history");
        assertThat(html).contains("Yeni Olay Bildirimi").contains("Ödeme &lt;kesinti&gt;").doesNotContain("Ödeme <kesinti>")
                .contains("YENİ OLAY").contains("YÜKSEK").contains("Yüksek önemde yeni olay — Açık").contains("SLA ihlal edildi")
                .contains("data-tile=\"sla\" data-state=\"breach\"").doesNotContain("çözüldü</td>")
                .contains("<th").contains("cid:incimg9").contains("width=\"556\"")
                .contains("Olay kaydını aç");
        // Önizleme (forEmail=false) gerçek bağlantıyı verir (IncidentNotificationService.previewHtml): düğme VAR, görsel /api URL'siyle
        String preview = svc.buildIncidentNotificationHtml(inc, "Müdür", "NEW", BASE + "/?tab=incident-history", false);
        assertThat(preview).contains("/api/incidents/images/9").doesNotContain("cid:incimg9")
                .contains("Olay kaydını aç").contains("href=\"" + BASE + "/?tab=incident-history\"");
        // bağlantı verilmezse (null) düğme ve kapanış bağlantısı çizilmez
        assertThat(svc.buildIncidentNotificationHtml(inc, "Müdür", "NEW", null, false))
                .doesNotContain("Olay kaydını aç").doesNotContain("olay kaydını açın");
    }

    /** Alt bilgideki "Oluşturuldu: gg.aa.yyyy ss:dd" damgası dakikaya göre değişir — gövde karşılaştırmasında sabitlenir. */
    private static String withoutStamp(String s) {
        return s.replaceAll("Oluşturuldu: \\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}", "Oluşturuldu: -");
    }

    private static Map<String, Object> incidentBase() {
        Map<String, Object> inc = new LinkedHashMap<>();
        inc.put("title", "Ödeme kesintisi");
        inc.put("team_name", "Takım A");
        inc.put("severity", "HIGH");
        inc.put("status", "OPEN");
        inc.put("occurred_at", "2026-11-20T06:40:00");
        return inc;
    }

    @Test
    @DisplayName("olay (2026-11-20): alanlar girilmemişse e-posta AYNI — anahtar yok ≡ null ≡ cevapsız kimlik; iki satır da yok (HTML + düz metin)")
    void incidentOutageRows_unsetIsIdentical() {
        String cta = BASE + "/?tab=incident-history";
        Map<String, Object> base = incidentBase();
        String absent = svc.buildIncidentNotificationHtml(base, "Müdür", "NEW", cta);
        String absentText = MailKit.plainTextFor(absent);

        Map<String, Object> nulls = new LinkedHashMap<>(base);
        nulls.put("tech_error_count", null);
        nulls.put("outage_related", null);
        nulls.put("outage_id", null);
        String withNulls = svc.buildIncidentNotificationHtml(nulls, "Müdür", "NEW", cta);
        String withNullsText = MailKit.plainTextFor(withNulls);

        // Cevap verilmemiş (null) + başıboş kimlik + okunamayan adetler: bilinmeyen "Hayır" YAZILMAZ, satır hiç çizilmez
        Map<String, Object> stray = new LinkedHashMap<>(base);
        stray.put("outage_id", "INC-1");
        stray.put("tech_error_count", "abc");
        String withStray = svc.buildIncidentNotificationHtml(stray, "Müdür", "NEW", cta);
        String withStrayText = MailKit.plainTextFor(withStray);

        assertThat(withoutStamp(withNulls)).isEqualTo(withoutStamp(absent));
        assertThat(withoutStamp(withStray)).isEqualTo(withoutStamp(absent));
        assertThat(withoutStamp(withNullsText)).isEqualTo(withoutStamp(absentText));
        assertThat(withoutStamp(withStrayText)).isEqualTo(withoutStamp(absentText));
        assertThat(absent).doesNotContain("data-tile=\"tech_errors\"").doesNotContain("Teknik hata")
                .doesNotContain("Kesinti kaynaklı").doesNotContain("Kesinti ID");
        assertThat(absentText).doesNotContain("Teknik hata").doesNotContain("Kesinti kaynaklı").doesNotContain("Kesinti ID");

        // Kutucuk satırı başka bir değer için ÇİZİLDİĞİNDE de girilmeyen teknik hata adedinin kutucuğu yok (ne "—" ne 0)
        Map<String, Object> customers = new LinkedHashMap<>(base);
        customers.put("affected_customers", 40);
        customers.put("tech_error_count", null);
        String withTiles = svc.buildIncidentNotificationHtml(customers, "Müdür", "NEW", cta);
        assertThat(withTiles).contains("data-slot=\"inc-mail-tiles\"").contains("data-tile=\"customers\" data-state=\"value\"")
                .doesNotContain("data-tile=\"tech_errors\"").doesNotContain("Teknik hata");
        assertThat(MailKit.plainTextFor(withTiles)).contains("Etkilenen müşteri: 40\n").doesNotContain("Teknik hata");

        // Tam sayı olarak okunamayan adet satır çizmez (önizleme yolu formun gövdesini doğrulanmadan verir)
        for (Object bad : new Object[]{-5, -1L, 12.7d, "12.7", "1.250", "", "  ", Double.NaN, 1.0e16d, "99999999999999999", Boolean.TRUE}) {
            Map<String, Object> m = new LinkedHashMap<>(base);
            m.put("tech_error_count", bad);
            assertThat(withoutStamp(svc.buildIncidentNotificationHtml(m, "Müdür", "NEW", cta)))
                    .as("adet %s", bad).isEqualTo(withoutStamp(absent));
        }
        // Boolean olmayan cevap (önizlemede bozuk gövde) "Evet" / "Hayır" sayılmaz
        for (Object bad : new Object[]{"true", "false", "evet", 1, 0}) {
            Map<String, Object> m = new LinkedHashMap<>(base);
            m.put("outage_related", bad);
            assertThat(withoutStamp(svc.buildIncidentNotificationHtml(m, "Müdür", "NEW", cta)))
                    .as("cevap %s", bad).isEqualTo(withoutStamp(absent));
        }
    }

    @Test
    @DisplayName("olay (2026-11-20 → yönetici özeti 2026-12-03): teknik hata adedi kutucukta (binlik ayraçlı) + kesinti kaynaklı Evet · Kesinti ID (kaçışlı) / Evet / Hayır künyede — HTML = düz metin")
    void incidentOutageRows_whenSet() {
        String cta = BASE + "/?tab=incident-history";

        // Evet + kimlik + adet
        Map<String, Object> yes = incidentBase();
        yes.put("tech_error_count", 1250L);
        yes.put("outage_related", Boolean.TRUE);
        yes.put("outage_id", "INC-<2026>&0915");
        String html = svc.buildIncidentNotificationHtml(yes, "Müdür", "NEW", cta);
        assertThat(html).contains("data-tile=\"tech_errors\" data-state=\"value\"").contains(">1.250</p>")
                .contains("Kesinti kaynaklı</td>").contains(">Evet · Kesinti ID: INC-&lt;2026&gt;&amp;0915</td>")
                .doesNotContain("INC-<2026>").doesNotContain(">Hayır</td>");
        assertThat(MailKit.plainTextFor(html)).contains("Teknik hata: 1.250\n")
                .contains("Kesinti kaynaklı: Evet · Kesinti ID: INC-<2026>&0915\n");
        // sıra: kutucuklar → zaman çizelgesi → bölümler → künye (kesinti satırı künyede)
        assertThat(html.indexOf("data-tile=\"tech_errors\"")).isLessThan(html.indexOf("data-slot=\"inc-mail-timeline\""));
        assertThat(html.indexOf("Kesinti kaynaklı</td>")).isGreaterThan(html.indexOf("Henüz girilmeyen bölümler"))
                .isGreaterThan(html.indexOf("Olay künyesi"));

        // Evet, kimlik yok (boş / yalnız boşluk dâhil) → yalnız "Evet"; adet yok → kutucuk satırı hiç çizilmez
        for (Object id : new Object[]{null, "", "   "}) {
            Map<String, Object> m = incidentBase();
            m.put("outage_related", Boolean.TRUE);
            m.put("outage_id", id);
            String h = svc.buildIncidentNotificationHtml(m, "Müdür", "NEW", cta);
            assertThat(h).as("kimlik '%s'", id).contains("Kesinti kaynaklı</td>").contains(">Evet</td>")
                    .doesNotContain("Kesinti ID").doesNotContain("data-slot=\"inc-mail-tiles\"");
            assertThat(MailKit.plainTextFor(h)).contains("Kesinti kaynaklı: Evet\n").doesNotContain("Kesinti ID");
        }

        // Hayır: satır "Hayır"; başıboş kimlik YAZILMAZ
        Map<String, Object> no = incidentBase();
        no.put("outage_related", Boolean.FALSE);
        no.put("outage_id", "INC-ESKI");
        String noHtml = svc.buildIncidentNotificationHtml(no, "Müdür", "UPDATED", cta);
        assertThat(noHtml).contains("Kesinti kaynaklı</td>").contains(">Hayır</td>")
                .doesNotContain("INC-ESKI").doesNotContain("Kesinti ID").doesNotContain("data-slot=\"inc-mail-tiles\"");
        assertThat(MailKit.plainTextFor(noHtml)).contains("Kesinti kaynaklı: Hayır\n").doesNotContain("INC-ESKI");

        // 0 "girilmiş" bir değerdir (bilinmiyor değil) → kutucuk değeri 0; üst sınır ve rakam metni (önizleme) de okunur
        Map<String, Object> zero = incidentBase();
        zero.put("tech_error_count", 0);
        String zeroHtml = svc.buildIncidentNotificationHtml(zero, "Müdür", "RESOLVED", cta);
        assertThat(zeroHtml).contains("data-tile=\"tech_errors\" data-state=\"value\"").contains(">0</p>")
                .doesNotContain("Kesinti kaynaklı");
        assertThat(MailKit.plainTextFor(zeroHtml)).contains("Teknik hata: 0\n");

        Map<String, Object> max = incidentBase();
        max.put("tech_error_count", 1_000_000_000_000_000L);
        assertThat(svc.buildIncidentNotificationHtml(max, "Müdür", "NEW", cta)).contains(">1.000.000.000.000.000</p>");

        for (Object preview : new Object[]{"1250", " 1250 ", 1250, 1250.0d, new java.math.BigDecimal("1250")}) {
            Map<String, Object> m = incidentBase();
            m.put("tech_error_count", preview);
            assertThat(svc.buildIncidentNotificationHtml(m, "Müdür", "NEW", null, false))
                    .as("önizleme değeri %s (%s)", preview, preview.getClass().getSimpleName())
                    .contains("data-tile=\"tech_errors\" data-state=\"value\"").contains(">1.250</p>");
        }
    }

    @Test
    @DisplayName("olay (2026-11-20, Hızlı Giriş): runbook satırı YALNIZ değer varsa; boşken e-posta eskisiyle aynı (HTML + düz metin)")
    void incidentRunbookRow() {
        String cta = BASE + "/?tab=incident-history";
        Map<String, Object> base = incidentBase();
        String absent = svc.buildIncidentNotificationHtml(base, "Müdür", "NEW", cta);
        for (Object empty : new Object[]{null, "", "   "}) {
            Map<String, Object> m = incidentBase();
            m.put("runbook_url", empty);
            assertThat(withoutStamp(svc.buildIncidentNotificationHtml(m, "Müdür", "NEW", cta))).isEqualTo(withoutStamp(absent));
        }
        Map<String, Object> set = incidentBase();
        set.put("runbook_url", "https://wiki.example.com/rb?a=1&b=<x>");
        String html = svc.buildIncidentNotificationHtml(set, "Müdür", "NEW", cta);
        assertThat(html).contains("Runbook</td>").contains("https://wiki.example.com/rb?a=1&amp;b=&lt;x&gt;")
                .doesNotContain("b=<x>");
        assertThat(MailKit.plainTextFor(html)).contains("Runbook: https://wiki.example.com/rb?a=1&b=<x>\n");
    }

    @Test
    @DisplayName("olay görsel planı (2026-11-20): gömülen görsel CID olur; gömülmeyen (bütçe / başka olay) kısa nota döner; önizleme aynı notu gösterir")
    void incidentImageNotes() {
        Map<String, Object> inc = incidentBase();
        inc.put("description", "Önce\n\n![ekran 1](/api/incidents/images/9)\n\n![**dev** [görsel]](/api/incidents/images/10)\n\nSonra");
        String mail = svc.buildIncidentNotificationHtml(inc, "Müdür", "NEW", BASE, true, java.util.Set.of(9L));
        assertThat(mail).contains("cid:incimg9").doesNotContain("cid:incimg10")
                .contains("<em>(dev [görsel] — Görsel e-postaya eklenmedi — olay kaydında görüntüleyin)</em>");
        String preview = svc.buildIncidentNotificationHtml(inc, "Müdür", "NEW", null, false, java.util.Set.of(9L));
        assertThat(preview).contains("/api/incidents/images/9").doesNotContain("/api/incidents/images/10")
                .contains("Görsel e-postaya eklenmedi");
        // Küme null = eski davranış (her referans CID)
        assertThat(svc.buildIncidentNotificationHtml(inc, "Müdür", "NEW", BASE)).contains("cid:incimg9").contains("cid:incimg10");
        // Saf kural (işlenmiş HTML üstünde): adsız görsel yalnız notu taşır; kümedeki ve olay görseli olmayan dokunulmaz;
        // uzun ad bir HTML varlığının ortasından kesilmeden kısaltılır
        assertThat(EmailNotificationService.withImageNotes("<p><img src=\"cid:incimg3\" alt=\"\" /></p>", java.util.Set.of()))
                .isEqualTo("<p><em>(Görsel e-postaya eklenmedi — olay kaydında görüntüleyin)</em></p>");
        assertThat(EmailNotificationService.withImageNotes("<img src=\"cid:incimg3\" alt=\"a\" />", java.util.Set.of(3L)))
                .isEqualTo("<img src=\"cid:incimg3\" alt=\"a\" />");
        assertThat(EmailNotificationService.withImageNotes("<img src=\"https://x/y.png\" alt=\"dış\" />", java.util.Set.of()))
                .isEqualTo("<img src=\"https://x/y.png\" alt=\"dış\" />");
        String longAlt = "<img src=\"/api/incidents/images/4\" alt=\"" + "a".repeat(118) + "&amp;b" + "\" />";
        assertThat(EmailNotificationService.withImageNotes(longAlt, java.util.Set.of()))
                .startsWith("<em>(" + "a".repeat(118) + "… — ").doesNotContain("&am…");
    }

    // ── Sorun bildirimleri: uygulama hatası / kullanıcı bildirimi / günlük özet ──

    @Test
    @DisplayName("uygulama hatası: referans, kullanıcı (kaçışlı), stack satır sonları korunur, IP/UA görünür")
    void clientErrorReport() {
        String html = svc.buildClientErrorHtml("CER-1", "k<script>", "TypeError: x\n    at A (a.js:1)", "Sekme: X",
                "10.0.0.1", "Mozilla/5.0", "2026-09-26T07:00:00");
        assertThat(html).contains("CER-1").contains("k&lt;script&gt;").doesNotContain("k<script>")
                .contains("TypeError: x<br>    at A (a.js:1)").contains("10.0.0.1").contains("Mozilla/5.0")
                .contains("26.09.2026 10:00");
    }

    @Test
    @DisplayName("kullanıcı sorun bildirimi: önem rozeti (Engelliyor), bağlı çökme kaydı, ekran görüntüsü CID, açıklama satır sonları")
    void userIssueReport() {
        String html = svc.buildUserIssueHtml("USR-1", "kullanici.a", "a@example.com", "BLOCKER", "satır 1\nsatır 2", "HTTP 500",
                "CER-9", "reports", "20.87.0",
                List.of(new EmailNotificationService.InlineImage("shot0", new byte[]{1}, "image/png")),
                "10.0.0.1", "Mozilla/5.0", "2026-09-26T07:00:00");
        assertThat(html).contains("ENGELLİYOR").contains("Engelliyor").contains("CER-9").contains("20.87.0")
                .contains("satır 1<br>satır 2").contains("cid:shot0").contains("Ekran Görüntüleri (1)");
    }

    @Test
    @DisplayName("alan adı aktarım talebi (2026-09-28): rozet ve satır 'Alan adı aktarımı' (ham kod DOMAIN_TRANSFER görünmez), satır adı 'Talep Türü'")
    void userIssueReport_domainTransfer() {
        String html = svc.buildUserIssueHtml("USR-2", "kullanici.a", "a@example.com", "DOMAIN_TRANSFER",
                "Alan adı aktarım talebi" + System.lineSeparator() + "Alan adı: shop.example.com", null, null, "inventory", "20.87.0",
                List.of(), "10.0.0.1", "Mozilla/5.0", "2026-09-28T07:00:00");
        assertThat(html).contains("Alan adı aktarımı").contains("Talep Türü").doesNotContain("DOMAIN_TRANSFER");
    }

    @Test
    @DisplayName("çoklu etki (2026-09-28): 'Yaşanan Sorunlar' satırı Türkçe etiketlerle, kanonik sırada; 'Diğer' metni KAÇIŞLI; etkisiz raporda satır yok")
    void userIssueReport_impacts() {
        String html = svc.buildUserIssueHtml("USR-3", "kullanici.a", "a@example.com", "ANNOYANCE", "Pano yavaş", null,
                null, "dashboard", "20.87.0", List.of(), "10.0.0.1", "Mozilla/5.0", "2026-09-28T07:00:00",
                "LOGIN,SLOW,OTHER", "<b>VPN</b> açıkken");
        assertThat(html).contains("Yaşanan Sorunlar").contains("Giriş yapamıyor / oturumu düşüyor").contains("Uygulama yavaş")
                .contains("Diğer: &lt;b&gt;VPN&lt;/b&gt; açıkken").doesNotContain("<b>VPN</b>").doesNotContain("LOGIN,SLOW");
        assertThat(html.indexOf("Giriş yapamıyor")).isLessThan(html.indexOf("Uygulama yavaş"));
        String plain = svc.buildUserIssueHtml("USR-4", "kullanici.a", "a@example.com", "BLOCKER", "m", null,
                null, null, null, List.of(), "10.0.0.1", "UA", "2026-09-28T07:00:00");
        assertThat(plain).doesNotContain("Yaşanan Sorunlar");
    }

    @Test
    @DisplayName("günlük özet: dönem + sayı + her bildirim satırı (referans / kullanıcı / özet)")
    void issueDigest() {
        String html = svc.buildIssueDigestHtml(List.of(
                Map.of("refCode", "USR-1", "username", "a", "summary", "özet <1>"),
                Map.of("refCode", "USR-2", "username", "b", "summary", "özet 2")), "25.09 – 26.09");
        assertThat(html).contains("25.09 – 26.09 döneminde 2 bildirim alındı").contains("USR-1").contains("USR-2")
                .contains("özet &lt;1&gt;");
    }

    // ── Kusur kilitleri ──────────────────────────────────────────────────────

    @Test
    @DisplayName("sade bildirim tonu SEVİYEDEN gelir: konuda 'KRİTİK' geçse de seviye INFO ise kırmızı değil (eski tahmin yolu)")
    void simpleAlertToneIsExplicit() {
        String info = svc.buildAlertEmailHtml("[Site Monitor] KRİTİK kelimesi geçen bilgi", "mesaj", null, "INFO", null, null, null);
        assertThat(info).doesNotContain(MailTokens.DESTRUCTIVE).contains("BİLGİ");
        String crit = svc.buildAlertEmailHtml("[Site Monitor] sıradan konu", "mesaj", null, "CRITICAL", null, null, null);
        assertThat(crit).contains(MailTokens.DESTRUCTIVE).contains("KRİTİK");
    }

    @Test
    @DisplayName("iade maili: çok satırlı düzeltme notu satır sonlarıyla korunur (eskiden tek paragrafa eziliyordu)")
    void rejectedKeepsLineBreaks() {
        String html = svc.buildWeeklyReportRejectedHtml("Takım A", "2026-W39", "Madde 2 eksik.\n- Olay A\n- Olay B", "PO");
        assertThat(html).contains("Madde 2 eksik.<br>- Olay A<br>- Olay B").contains("Düzeltme notu").contains("PO");
    }

    @Test
    @DisplayName("sendHtml hunisi: çağıran metin vermese de multipart/alternative (text/plain + text/html) gider")
    void sendHtmlIsMultipartAlternative() throws Exception {
        String html = svc.buildWeeklyReportReminderHtml("Takım A", "2026-W39", BASE + "/?tab=weeklyreports");
        svc.sendHtml(new String[]{"a@example.com"}, null, "[Site Monitor] hatırlatma", html, null);
        ArgumentCaptor<MimeMessage> cap = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(cap.capture());
        MimeMessage msg = cap.getValue();
        msg.saveChanges();
        List<String> types = new ArrayList<>();
        StringBuilder plain = new StringBuilder();
        collect(msg, types, plain);
        assertThat(types).anyMatch(t -> t.startsWith("multipart/alternative"))
                .anyMatch(t -> t.startsWith("text/plain")).anyMatch(t -> t.startsWith("text/html"));
        assertThat(plain.toString()).contains("Takım A").contains("Son giriş").contains(BASE + "/?tab=weeklyreports")
                .doesNotContain("<table");
    }

    private static void collect(Part p, List<String> types, StringBuilder plain) throws Exception {
        types.add(p.getContentType().toLowerCase());
        Object c = p.getContent();
        if (c instanceof Multipart mp) {
            for (int i = 0; i < mp.getCount(); i++) collect(mp.getBodyPart(i), types, plain);
        } else if (p.isMimeType("text/plain") && c instanceof String s) {
            plain.append(s);
        }
    }

    @Test
    @DisplayName("MailKit.esc: beş karakterin hepsi (tek kaçış kaynağı)")
    void escapesAllFive() {
        assertThat(MailKit.esc("<a href='x' title=\"y\">&</a>"))
                .isEqualTo("&lt;a href=&#39;x&#39; title=&quot;y&quot;&gt;&amp;&lt;/a&gt;");
    }

    @Test
    @DisplayName("kayıtlı/yabancı HTML'den türetilen düz metin: mobil kopya, MSO/VML ve önizleme dolgusu metne sızmaz")
    void derivedTextSkipsDuplicates() {
        // Haftalık e-posta 2026-09-28'de yeniden tasarlandı: telefon kopyası (.m-only) ÜRETMEYEN sıralı listeye geçti ve
        // alan adı artık hüküm/KPI/liste/bağlantılarda da geçiyor → eski "≤ 4" sayacı yerine düzenden bağımsız, AYNI
        // derecede sıkı ölçüt (kopya metne HİÇBİR ŞEY eklemez) ve kopyayı GERÇEKTEN üreten aile parçaları: veri tablosu
        // (istif kart kopyası) + VML düğme + önizleme dolgusu.
        String weekly = new EmailSamples().svc.buildWeeklyAvailabilityHtml("Takım A", "W39",
                List.of(new EmailNotificationService.AvailabilityRow("x.example.com", 99.0, 1, 5, 5, 100L, 200L, 30)),
                new EmailNotificationService.AvailabilitySummary(1, 1, 99.0, "x.example.com", 99.0, "x.example.com", 99.0, 1, 30));
        assertThat(MailKit.htmlToText(new String(weekly.toCharArray()))).contains("Takım A").contains("x.example.com")
                .doesNotContain("v:roundrect").doesNotContain("@media");
        String html = com.sitemonitor.service.mail.MailDoc.create("Takım A").preheader("Önizleme satırı").title("Takım A", null)
                .table(List.of(MailKit.Col.of("Alan adı"), MailKit.Col.num("Kalan"), MailKit.Col.opt("Registrar")),
                        List.of(List.of(MailKit.Cell.of("x.example.com"), MailKit.Cell.of("5 gün"), MailKit.Cell.of("Reg X"))))
                .button(BASE + "/?tab=domains", "Aç").html();
        assertThat(html).contains("<!--[if !mso]><!--><div class=\"m-only\"");   // kapı boşa geçmesin: kopya VAR
        String copy = new String(html.toCharArray());   // kayıt dışı (farklı nesne) → türetme yolu
        String derived = MailKit.htmlToText(copy);
        assertThat(derived).contains("Takım A").contains("x.example.com").doesNotContain("v:roundrect").doesNotContain("@media")
                .doesNotContain("Önizleme satırı");
        // Kopyalar elle sökülmüş HTML'in türetilmiş metniyle AYNI sayıda geçer → kopya metne ikinci kez girmedi.
        StringBuilder noMobile = new StringBuilder(html);
        for (int i; (i = noMobile.indexOf("<!--[if !mso]><!--><div class=\"m-only\"")) >= 0; ) {
            int end = noMobile.indexOf("</div><!--<![endif]-->", i);
            noMobile.delete(i, end + "</div><!--<![endif]-->".length());
        }
        int n = derived.split("x\\.example\\.com", -1).length - 1;
        int expected = MailKit.htmlToText(noMobile.toString()).split("x\\.example\\.com", -1).length - 1;
        assertThat(n).isPositive().isEqualTo(expected);
    }
}
