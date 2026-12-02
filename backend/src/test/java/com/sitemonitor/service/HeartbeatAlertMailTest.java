package com.sitemonitor.service;

import com.sitemonitor.service.heartbeat.HeartbeatAlarmText;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Nabız izlemesi (12. tür, 2026-11-26) alarm / çözüm postası: alt sistem "Nabız İzleme" (aile dalı olmadan {@code isCert}
 * doğru çıkar ve posta "Sertifika İzleme" der), türe göre ayrıntı satırları, HTML ↔ düz metin aynı bilgi, işin iletisi
 * yalnız FAIL'de; anahtar ve anahtar ipucu ASLA (bağlamda başıboş bir anahtar olsa da okunmaz).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HeartbeatAlertMailTest {

    @Mock AppSettingsService appSettings;
    EmailTemplateBuilder b;

    /** Bağlama sızmış varsayımsal anahtar / ipucu — şablon bunları OKUMAMALI. */
    private static final String STRAY_KEY = "hbk_Q2xhdWRlU2VjcmV0S2V5VmFsdWVfMTIzNDU2Nzg5MA";
    private static final String STRAY_HINT = "hbk_Q2xh";
    /** Bağlama sızmış varsayımsal kimlik izi (eski bir yapı ya da gelecekteki bir hata) — HİÇBİR posta okumamalı (2026-12-03). */
    private static final String STRAY_IP = "10.20.30.40";
    private static final String STRAY_SIGNAL_IP = "198.51.100.88";
    private static final String STRAY_UA = "GateCron/7.3 (yedek-sunucusu)";
    /** İzleme satırındaki son kaynak IP (canlı değer yolu bunu okuyabilirdi) — postada YOK. */
    private static final String ROW_IP = "203.0.113.45";

    @BeforeEach
    void setUp() {
        when(appSettings.getString(eq("site.monitor.app.base-url"), any())).thenAnswer(i -> i.getArgument(1));
        b = new EmailTemplateBuilder(appSettings);
        ReflectionTestUtils.setField(b, "appBaseUrl", "http://cm.local");
    }

    private static Map<String, Object> baseCtx() {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("monitor_id", 17L);
        c.put("monitor_name", "Gece yedeği");
        c.put("team_id", 14L);
        c.put(HeartbeatAlarmText.CTX_PURPOSE, "Muhasebe veritabanı gece yedeği alınıyor mu");
        c.put(HeartbeatAlarmText.CTX_SCHEDULE_TEXT, "Cron 0 2 * * * · tatillerde beklenmez (İstanbul saati)");
        c.put(HeartbeatAlarmText.CTX_LAST_SUCCESS_AT, "2026-11-25T23:04:10");   // 26.11 02:04 İstanbul
        c.put(HeartbeatAlarmText.CTX_LAST_SIGNAL, "SUCCESS");
        // Başıboş kimlik izi — hiçbir posta satırı bunları okumaz (2026-12-03)
        c.put("last_source_ip", STRAY_IP);
        c.put("source_ip", STRAY_SIGNAL_IP);
        c.put("user_agent", STRAY_UA);
        // Başıboş anahtar / ipucu — hiçbir satır bunları okumaz
        c.put("key_hint", STRAY_HINT);
        c.put("heartbeat_key", STRAY_KEY);
        c.put("ping_url", "https://sm.example/api/public/heartbeat/hb_abcdefghijkl?key=" + STRAY_KEY);
        return c;
    }

    private static Map<String, Object> lateCtx() {
        Map<String, Object> c = baseCtx();
        c.put("detail", HeartbeatAlarmText.DETAIL);
        c.put("last_error", HeartbeatAlarmText.itemError(HeartbeatAlarmText.CODE_LATE,
                "Beklenen sinyal gelmedi (beklenen 05:00, en geç 05:15)"));
        c.put(HeartbeatAlarmText.CTX_STATE, "LATE");
        c.put(HeartbeatAlarmText.CTX_EXPECTED_AT, "2026-11-26T02:00:00");   // 05:00 İstanbul
        c.put(HeartbeatAlarmText.CTX_DEADLINE_AT, "2026-11-26T02:15:00");   // 05:15 İstanbul
        c.put(HeartbeatAlarmText.CTX_LATE_BY, 1800L);
        c.put(HeartbeatAlarmText.CTX_MISSED, 2);
        return c;
    }

    private static Map<String, Object> failCtx() {
        Map<String, Object> c = baseCtx();
        c.put("detail", HeartbeatAlarmText.DETAIL);
        c.put("last_error", HeartbeatAlarmText.itemError(HeartbeatAlarmText.CODE_FAIL, HeartbeatAlarmText.failSentence(2)));
        c.put(HeartbeatAlarmText.CTX_STATE, "FAIL");
        c.put(HeartbeatAlarmText.CTX_EXIT_CODE, 2);
        c.put(HeartbeatAlarmText.CTX_MESSAGE, "yedek dosyasi yazilamadi: disk dolu");
        c.put(HeartbeatAlarmText.CTX_RUN_ID, "run-20261126-0200");
        c.put(HeartbeatAlarmText.CTX_DURATION_MS, 754_000L);   // 12 dk
        c.put(HeartbeatAlarmText.CTX_LAST_SIGNAL, "FAIL");
        return c;
    }

    private static Map<String, Object> overrunCtx() {
        Map<String, Object> c = baseCtx();
        c.put("detail", HeartbeatAlarmText.DETAIL);
        c.put("last_error", HeartbeatAlarmText.itemError(HeartbeatAlarmText.CODE_OVERRUN,
                "Çalışma azami süreyi aştı (başlangıç 05:00, azami 30 dk)"));
        c.put(HeartbeatAlarmText.CTX_STATE, "RUNNING");
        c.put(HeartbeatAlarmText.CTX_RUN_STARTED_AT, "2026-11-26T02:00:00");   // 05:00 İstanbul
        c.put(HeartbeatAlarmText.CTX_MAX_RUNTIME, 1800);
        c.put(HeartbeatAlarmText.CTX_DURATION_MS, 2_700_000L);   // 45 dk geçti
        c.put(HeartbeatAlarmText.CTX_RUN_ID, "run-20261126-0200");
        c.put(HeartbeatAlarmText.CTX_LAST_SIGNAL, "START");
        return c;
    }

    private EmailTemplateBuilder.AlertMail mail(String type, Map<String, Object> ctx) {
        String msg = EscalationService.heartbeatMessage("Gece yedeği", type, ctx);
        return new EmailTemplateBuilder.AlertMail(type, "HIGH", "Gece yedeği", msg, null, ctx, "SY-Takım A");
    }

    /** Kimlik izi (kaynak IP, tarayıcı) postanın HİÇBİR yerinde — etiket de değer de yok (2026-12-03). */
    private static void noIdentityTrace(String out) {
        assertThat(out).doesNotContain(STRAY_IP).doesNotContain(STRAY_SIGNAL_IP).doesNotContain(STRAY_UA)
                .doesNotContain(ROW_IP).doesNotContain("Kaynak IP").doesNotContain("Source IP").doesNotContain("GateCron");
    }

    private static void noKeyAnywhere(String out) {
        assertThat(out).doesNotContain("hbk_").doesNotContain(STRAY_KEY).doesNotContain(STRAY_HINT)
                .doesNotContain("X-Heartbeat-Key").doesNotContain("/api/public/heartbeat");
    }

    /** HTML ve düz metinde AYNI bilgi — hem etiket hem değer iki çıktıda da. */
    private static void bothContain(String html, String text, String... values) {
        for (String v : values) {
            assertThat(html).as("HTML: " + v).contains(v);
            assertThat(text).as("metin: " + v).contains(v);
        }
    }

    @Test
    @DisplayName("LATE: Nabız İzleme alt sistemi, sorun cümlesi kodsuz, beklenen / en geç an, gecikme, kaçırılan dönem — HTML = metin")
    void lateMail() {
        var m = mail(EscalationService.TYPE_HEARTBEAT_LATE, lateCtx());
        String html = b.buildHtml(m);
        String text = b.buildText(m);
        bothContain(html, text,
                "İzleme", "Gece yedeği", "Alarm Amacı", "Muhasebe veritabanı gece yedeği alınıyor mu",
                "Zamanlama", "Cron 0 2 * * *",
                "Sorun", "Beklenen sinyal gelmedi (beklenen 05:00, en geç 05:15)",
                "Beklenen An", "En Geç", "05:15", "Gecikme", "30 dk", "Kaçırılan Dönem",
                "Son Başarılı Sinyal", "Son Sinyal", "Başarılı (iş tamamlandı)",
                "Zamanlanmış işin çalışıp çalışmadığını kontrol edin");
        assertThat(html).contains("Nabız İzleme").contains("Zamanlanmış İş Sinyali Gecikti")
                .doesNotContain("Sertifika İzleme").doesNotContain("CA/PKI").doesNotContain("[HB_");
        assertThat(text).doesNotContain("[HB_").doesNotContain("CA/PKI");
        // Bağlantı nabız sekmesini ve izlemeyi açar
        assertThat(html).contains("tab=heartbeat&amp;monitor=17");
        assertThat(text).contains("tab=heartbeat&monitor=17");
        noKeyAnywhere(html);
        noKeyAnywhere(text);
        noIdentityTrace(html);
        noIdentityTrace(text);
    }

    @Test
    @DisplayName("FAIL: çıkış kodu, süre, çalışma kimliği ve işin maskeli iletisi (yalnız FAIL) — HTML = metin, anahtar yok")
    void failMail() {
        var m = mail(EscalationService.TYPE_HEARTBEAT_FAIL, failCtx());
        String html = b.buildHtml(m);
        String text = b.buildText(m);
        bothContain(html, text,
                "Sorun", "İş başarısız bildirdi (çıkış kodu 2)",
                "Çıkış Kodu", "Çalışma Süresi", "12 dk", "Çalışma Kimliği", "run-20261126-0200",
                "İşin İletisi (maskeli)", "yedek dosyasi yazilamadi: disk dolu",
                "Son Sinyal", "Başarısız (iş hata bildirdi)",
                "Yukarıdaki çıkış kodu ve işin iletisinden hatanın nedenini inceleyin");
        assertThat(html).contains("Nabız İzleme").contains("Zamanlanmış İş Başarısız Bildirdi")
                .doesNotContain("Sertifika İzleme").doesNotContain("[HB_");
        // Alarm iletisi (akış / push / webhook gövdesi) işin metnini TAŞIMAZ — yalnız sistem cümlesi
        assertThat(m.message()).doesNotContain("disk dolu").startsWith("YÜKSEK: ");
        noKeyAnywhere(html);
        noKeyAnywhere(text);
    }

    @Test
    @DisplayName("OVERRUN: başlangıç, geçen süre, azami süre, çalışma kimliği — HTML = metin; işin iletisi yazılmaz")
    void overrunMail() {
        var m = mail(EscalationService.TYPE_HEARTBEAT_OVERRUN, overrunCtx());
        String html = b.buildHtml(m);
        String text = b.buildText(m);
        bothContain(html, text,
                "Sorun", "Çalışma azami süreyi aştı (başlangıç 05:00, azami 30 dk)",
                "Çalışma Başlangıcı", "Geçen Süre", "45 dk", "Azami Süre", "30 dk", "Çalışma Kimliği",
                "Son Sinyal", "Başlangıç (iş çalışmaya başladı)",
                "Çalışmanın neden uzadığını inceleyin");
        assertThat(html).contains("Nabız İzleme").contains("Zamanlanmış İş Süresini Aştı")
                .doesNotContain("Sertifika İzleme").doesNotContain("İşin İletisi");
        assertThat(text).doesNotContain("İşin İletisi");
        noKeyAnywhere(html);
        noKeyAnywhere(text);
    }

    @Test
    @DisplayName("Her nabız türünde alt sistem Nabız İzleme, sekme heartbeat; hiçbiri sertifika ailesine düşmez")
    void familyIsHeartbeatForEveryType() {
        for (String t : EscalationService.HEARTBEAT_ALERT_TYPES) {
            assertThat(EmailTemplateBuilder.isHeartbeat(t)).as(t).isTrue();
            assertThat(EmailTemplateBuilder.isCert(t)).as(t).isFalse();
            assertThat(EmailTemplateBuilder.alertQuery(t, "Gece yedeği")).as(t).startsWith("/?tab=heartbeat");
            String html = b.buildHtml(new EmailTemplateBuilder.AlertMail(t, "WARNING", "Gece yedeği", null, null,
                    new LinkedHashMap<>(), "SY"));
            assertThat(html).as(t).contains("Nabız İzleme").doesNotContain("Sertifika İzleme");
        }
    }

    // ── Çözüm postası ─────────────────────────────────────────────────────────

    private static Map<String, Object> resolvedLateCtx() {
        Map<String, Object> c = lateCtx();
        c.put("resolved_hb_signal", "SUCCESS");
        c.put("resolved_hb_arrival_at", "2026-11-26T02:47:00");   // 05:47 İstanbul
        c.put("resolved_hb_late_by_seconds", 2820L);               // 47 dk
        return c;
    }

    @Test
    @DisplayName("LATE çözümü: kapanışı getiren sinyal + varış anı + gecikme, amaç ve zamanlama — HTML = metin, başlık nabız cümlesi")
    void resolvedLate() {
        Map<String, Object> ctx = resolvedLateCtx();
        String html = b.buildResolvedHtml("Gece yedeği", EscalationService.TYPE_HEARTBEAT_LATE, "Sistem (otomatik)",
                "2026-11-26T02:47:30", "2026-11-26T02:15:20", ctx, "SY-Takım A");
        String text = b.buildResolvedText("Gece yedeği", EscalationService.TYPE_HEARTBEAT_LATE, "Sistem (otomatik)",
                "2026-11-26T02:47:30", "2026-11-26T02:15:20", ctx);
        // "İzleme: <ad>" satırı yalnız HTML ayrıntı tablosunda (her türde düz metin çözüm postası adı başlık satırında taşır).
        assertThat(html).contains("İzleme");
        bothContain(html, text,
                "Gece yedeği", "Çözülen Alarm", "Zamanlanmış İş Gecikmesi",
                "Alarm Amacı", "Muhasebe veritabanı gece yedeği alınıyor mu", "Zamanlama",
                "Sorun (alarm anı)", "Beklenen sinyal gelmedi",
                "Kapanışı Getiren Sinyal", "Başarılı (iş tamamlandı)", "05:47",
                "Gecikme", "Sinyal beklenen andan 47 dk sonra geldi",
                "Nabız gecikmesi sona erdi");
        assertThat(html).contains("Nabız İzleme").doesNotContain("Sertifika İzleme").doesNotContain("[HB_");
        assertThat(text).doesNotContain("[HB_");
        noKeyAnywhere(html);
        noKeyAnywhere(text);
    }

    @Test
    @DisplayName("FAIL / OVERRUN çözümü: türün kendi başlığı; sinyal bilgisi yoksa (duraklatma) satır çizilmez")
    void resolvedFailAndOverrun() {
        Map<String, Object> fail = failCtx();
        fail.put("resolved_hb_signal", "SUCCESS");
        fail.put("resolved_hb_arrival_at", "2026-11-26T03:10:00");
        String fHtml = b.buildResolvedHtml("Gece yedeği", EscalationService.TYPE_HEARTBEAT_FAIL, "Sistem (otomatik)",
                "2026-11-26T03:10:30", "2026-11-26T02:12:00", fail, "SY");
        String fText = b.buildResolvedText("Gece yedeği", EscalationService.TYPE_HEARTBEAT_FAIL, "Sistem (otomatik)",
                "2026-11-26T03:10:30", "2026-11-26T02:12:00", fail);
        bothContain(fHtml, fText, "Zamanlanmış İş Hatası", "İş yeniden başarılı bildirdi", "Kapanışı Getiren Sinyal");
        noKeyAnywhere(fHtml);

        // Duraklatmayla kapanış: resolved_hb_* yok → "Kapanışı Getiren Sinyal" / "Gecikme" satırı yok
        String oHtml = b.buildResolvedHtml("Gece yedeği", EscalationService.TYPE_HEARTBEAT_OVERRUN, "Sistem (izleme duraklatıldı)",
                "2026-11-26T03:00:00", "2026-11-26T02:31:00", overrunCtx(), "SY");
        String oText = b.buildResolvedText("Gece yedeği", EscalationService.TYPE_HEARTBEAT_OVERRUN, "Sistem (izleme duraklatıldı)",
                "2026-11-26T03:00:00", "2026-11-26T02:31:00", overrunCtx());
        bothContain(oHtml, oText, "Zamanlanmış İş Süre Aşımı");
        assertThat(oHtml).doesNotContain("Kapanışı Getiren Sinyal");
        assertThat(oText).doesNotContain("Kapanışı Getiren Sinyal");
        // Doğrulanmış iyileşme değil → türün "sona erdi" başlığı yerine genel kapanış
        assertThat(oText).contains("Alarm otomatik olarak kapandı.");
        noKeyAnywhere(oHtml);
        noKeyAnywhere(oText);
    }

    @Test
    @DisplayName("Çözüm başlığı: doğrulanmış iyileşmede türün cümlesi; elle kapanışta 'elle kapatıldı'")
    void resolvedHeadlines() {
        assertThat(EmailTemplateBuilder.resolvedHeadline(EscalationService.TYPE_HEARTBEAT_LATE, false, "Sistem (otomatik)"))
                .startsWith("Nabız gecikmesi sona erdi");
        assertThat(EmailTemplateBuilder.resolvedHeadline(EscalationService.TYPE_HEARTBEAT_FAIL, false, null))
                .startsWith("İş yeniden başarılı bildirdi");
        assertThat(EmailTemplateBuilder.resolvedHeadline(EscalationService.TYPE_HEARTBEAT_OVERRUN, false, "system"))
                .startsWith("Uzun süren çalışma sona erdi");
        assertThat(EmailTemplateBuilder.resolvedHeadline(EscalationService.TYPE_HEARTBEAT_FAIL, false, "Ayşe Yılmaz"))
                .isEqualTo("Alarm elle kapatıldı.");
    }

    @Test
    @DisplayName("Saklanan alarm anı bağlamı (snapshot) anahtar / ipucu / ping adresi taşımaz; nabız anahtarlarının hepsi saklanır")
    void snapshotWhitelistHasNoKeyMaterial() {
        for (String k : EscalationService.RESOLVED_CONTEXT_KEYS) {
            String low = k.toLowerCase(Locale.ROOT);
            assertThat(low).as(k).doesNotContain("key_hint").doesNotContain("heartbeat_key").doesNotContain("ping_url")
                    .doesNotContain("public_id").doesNotContain("key_hash");
        }
        List<String> missing = HeartbeatAlarmText.CTX_KEYS.stream()
                .filter(k -> !EscalationService.RESOLVED_CONTEXT_KEYS.contains(k)).toList();
        assertThat(missing).as("snapshot'ta saklanmayan nabız bağlam anahtarları").isEmpty();
        // Kimlik izi (2026-12-03): nabız bağlam anahtarlarında da, saklanan alarm bağlamında (context_json — alarm uçlarında
        // maskesiz döner) da kimlik izi alanı YOK
        for (String f : com.sitemonitor.controller.IdentityMask.FIELDS) {
            assertThat(HeartbeatAlarmText.CTX_KEYS).as("kimlik izi alanı nabız bağlamında: %s", f).doesNotContain(f);
        }
        for (String f : com.sitemonitor.controller.IdentityMask.FIELDS) {
            assertThat(EscalationService.RESOLVED_CONTEXT_KEYS).as("kimlik izi alanı snapshot'ta: %s", f).doesNotContain(f);
        }
    }

    // ── Kimlik izi hiçbir posta yolunda yok (koordinatör kararı 2026-12-03) ────────────────────────────────────

    /** Türün alarm anı bağlamı (başıboş kimlik izi dahil) — her çağrıda taze kopya. */
    private static Map<String, Object> ctxOf(String type) {
        if (EscalationService.TYPE_HEARTBEAT_FAIL.equals(type)) return failCtx();
        if (EscalationService.TYPE_HEARTBEAT_OVERRUN.equals(type)) return overrunCtx();
        return lateCtx();
    }

    /** Gönderim anında okunan izleme satırı: son kaynak IP'si DOLU — canlı değer yolu onu postaya taşımamalı. */
    private static EscalationService liveService() {
        com.sitemonitor.model.HeartbeatMonitor row = new com.sitemonitor.model.HeartbeatMonitor();
        row.setId(17L);
        row.setName("Gece yedeği");
        row.setPurpose("CANLI-AMAC gece yedeği");
        row.setLastSignal("SUCCESS");
        long t = Instant.parse("2026-11-26T02:47:00Z").toEpochMilli();
        row.setLastSuccessMs(t);
        row.setLastTerminalMs(t);
        row.setLastSourceIp(ROW_IP);
        com.sitemonitor.repository.HeartbeatMonitorRepository repo =
                org.mockito.Mockito.mock(com.sitemonitor.repository.HeartbeatMonitorRepository.class);
        when(repo.findById(17L)).thenReturn(Optional.of(row));
        EscalationService es = org.mockito.Mockito.mock(EscalationService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(es, "heartbeatMonitorRepo", repo);
        return es;
    }

    @Test
    @DisplayName("kimlik izi (kaynak IP, tarayıcı) HİÇBİR nabız posta yolunda yok — açılış, eskalasyon, yeniden hatırlatma, elle "
            + "yeniden gönderim, zamanlı eskalasyon adımı ve çözüm; üç tür, HTML ve düz metin")
    void noIdentityTraceOnAnyMailPath() {
        // Bu tetikleyicilerin hepsi postayı aynı yoldan kurar: canlı değerler (sendCombinedAlert ve zamanlı adım
        // withHeartbeatLiveValues'u çağırır) → EmailTemplateBuilder.buildHtml / buildText; çözüm ise
        // withHeartbeatResolvedValues → buildResolvedHtml / buildResolvedText.
        List<String> triggers = List.of("INITIAL", "ESCALATION", "DAILY_REALERT", "MANUAL", "ESCALATION_STEP", "RESOLUTION");
        EscalationService es = liveService();
        for (String type : EscalationService.HEARTBEAT_ALERT_TYPES) {
            for (String trigger : triggers) {
                String html;
                String text;
                if ("RESOLUTION".equals(trigger)) {
                    Map<String, Object> ctx = es.withHeartbeatResolvedValues(ctxOf(type), type);
                    for (String f : com.sitemonitor.controller.IdentityMask.FIELDS) {
                        assertThat(ctx).as("%s/%s çözüm bağlamında %s", type, trigger, f).doesNotContainKey(f);
                    }
                    assertThat(ctx).as("%s pozitif kontrol: canlı çözüm değeri okundu", type)
                            .containsKey("resolved_hb_arrival_at");
                    html = b.buildResolvedHtml("Gece yedeği", type, "Sistem (otomatik)", "2026-11-26T02:47:30",
                            "2026-11-26T02:15:20", ctx, "SY-Takım A");
                    text = b.buildResolvedText("Gece yedeği", type, "Sistem (otomatik)", "2026-11-26T02:47:30",
                            "2026-11-26T02:15:20", ctx);
                } else {
                    Map<String, Object> ctx = ctxOf(type);
                    es.withHeartbeatLiveValues(ctx);
                    for (String f : com.sitemonitor.controller.IdentityMask.FIELDS) {
                        assertThat(ctx).as("%s/%s posta bağlamında %s", type, trigger, f).doesNotContainKey(f);
                    }
                    var m = mail(type, ctx);
                    html = b.buildHtml(m);
                    text = b.buildText(m);
                    // Pozitif kontrol: canlı değer yolu GERÇEKTEN izleme satırını okudu (amaç oradan geldi)
                    assertThat(html).as("%s/%s canlı amaç", type, trigger).contains("CANLI-AMAC gece yedeği");
                    assertThat(m.message()).as("%s/%s ileti", type, trigger).doesNotContain(ROW_IP)
                            .doesNotContain(STRAY_IP).doesNotContain(STRAY_UA);
                }
                noIdentityTrace(html);
                noIdentityTrace(text);
                noKeyAnywhere(html);
            }
        }
    }

    @Test
    @DisplayName("çözüm bağlamı kopya üzerinde temizlenir — saklanan / paylaşılan alarm bağlamı haritası değişmez")
    void resolvedValuesNeverMutateTheSharedContext() {
        EscalationService es = liveService();
        Map<String, Object> shared = lateCtx();
        Map<String, Object> before = new LinkedHashMap<>(shared);
        Map<String, Object> out = es.withHeartbeatResolvedValues(shared, EscalationService.TYPE_HEARTBEAT_LATE);
        assertThat(shared).isEqualTo(before);
        assertThat(out).isNotSameAs(shared).doesNotContainKey("last_source_ip").doesNotContainKey("user_agent");
        // İzleme deposu yoksa (elle kurulan servis) da iz atılır
        EscalationService bare = org.mockito.Mockito.mock(EscalationService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        Map<String, Object> live = lateCtx();
        bare.withHeartbeatLiveValues(live);
        assertThat(live).doesNotContainKey("last_source_ip").doesNotContainKey("source_ip").doesNotContainKey("user_agent");
        assertThat(bare.withHeartbeatResolvedValues(lateCtx(), EscalationService.TYPE_HEARTBEAT_FAIL))
                .doesNotContainKey("last_source_ip");
    }
}
