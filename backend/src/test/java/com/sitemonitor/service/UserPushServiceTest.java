package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.UserPushDelivery;
import com.sitemonitor.model.UserPushScope;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.UserPushDeliveryRepository;
import com.sitemonitor.repository.UserPushScopeRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kişi-webhook gönderim servisi — karar matrisi, anti-loop, gövde sözleşmesi ve yanıt işleme.
 *
 * <p>HTTP tarafı GERÇEK yerel sunucuyla sınanır (JDK HttpServer): gövdenin alan adları ve sırası
 * API sözleşmesinin kendisidir; mock'lanmış bir istemciyle "gönderdik" demek sözleşmeyi sınamaz.
 * Fixture kimlikleri Kural 0'a uygun SAHTE sicillerdir (N00001…).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class UserPushServiceTest {

    @Mock AppSettingsService appSettings;
    @Mock UserPushDeliveryRepository deliveryRepo;
    @Mock UserPushScopeRepository scopeRepo;
    @Mock UserPushRecipientResolver resolver;
    @Mock AlertEventRepository alertEventRepo;
    @Mock SecretCipher secretCipher;
    @Mock TrustEvaluator trustEvaluator;
    @Mock CaAutoPinService caAutoPinService;

    private UserPushService service;
    private HttpServer server;
    private final List<String> receivedBodies = new CopyOnWriteArrayList<>();
    private final List<UserPushDelivery> store = new CopyOnWriteArrayList<>();
    private final AtomicInteger respStatus = new AtomicInteger(200);
    private volatile String respBody = "{\"notificationId\": 1897198}";

    @BeforeEach
    void setUp() {
        service = new UserPushService(appSettings, deliveryRepo, scopeRepo, resolver,
                alertEventRepo, secretCipher, trustEvaluator, caAutoPinService);
        // Kurumsal güven zinciri: mock null döner → istemci VARSAYILAN güvene düşer, yerel
        // test sunucusu (düz HTTP) etkilenmez. Null dalı ayrıca aşağıda ayrı testle pinli.
        when(trustEvaluator.pinAwareOutboundSslContext(any(), any())).thenReturn(null);

        // Varsayılan ayar seti: kanal AÇIK, tavanlar bol — testler daraltmak istediğini kendisi daraltır.
        when(appSettings.getBoolean(anyString(), any(Boolean.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(appSettings.getBoolean(eq("site.monitor.userpush.enabled"), any(Boolean.class))).thenReturn(true);
        when(appSettings.getString(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(appSettings.getInt(anyString(), any(Integer.class))).thenAnswer(inv -> inv.getArgument(1));
        when(appSettings.getCsv(anyString(), anyString())).thenReturn(List.of("1"));   // hızlı backoff

        when(scopeRepo.findByScopeTypeAndScopeKey(anyString(), anyString())).thenReturn(Optional.empty());
        when(deliveryRepo.existsByAlertEventIdAndDedupeKeyAndUsername(anyLong(), anyString(), anyString()))
                .thenReturn(false);
        when(deliveryRepo.countRecentForUser(anyString(), anyString())).thenReturn(0L);
        // Kayıt deposu taklidi: worker PENDING satırları findDuePending ile okur — save edilenler
        // oradan dönmezse outbox hiç boşalmaz ve HTTP testleri sonsuza dek bekler.
        when(deliveryRepo.save(any())).thenAnswer(inv -> {
            UserPushDelivery d = inv.getArgument(0);
            store.add(d);
            return d;
        });
        when(deliveryRepo.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        // findDuePending'in JPQL'inin aynası (sorgunun kendisi UserPushDeliveryRepositoryTest'te H2 üstünde):
        // PENDING + (damga yok ya da zamanı gelmiş).
        when(deliveryRepo.findDuePending(anyString(), any())).thenAnswer(inv -> {
            String now = inv.getArgument(0);
            return store.stream().filter(d -> "PENDING".equals(d.getStatus())
                    && (d.getNextAttemptAt() == null || d.getNextAttemptAt().compareTo(now) <= 0)).toList();
        });
        when(deliveryRepo.existsByAlertEventIdAndStatus(anyLong(), anyString())).thenReturn(true);
        // claimDue / kiralananları okuma — JPQL'in aynası (sorgu UserPushDeliveryRepositoryTest'te H2 üstünde).
        // Kimliksiz satırlarda servis eski yola düşer (okunan satırlar); bu taklit kimlikli satırlar içindir.
        when(deliveryRepo.claimDue(any(), anyString(), anyString())).thenAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            String now = inv.getArgument(1);
            String lease = inv.getArgument(2);
            int n = 0;
            for (UserPushDelivery d : store) {
                if (d.getId() != null && ids.contains(d.getId()) && "PENDING".equals(d.getStatus())
                        && (d.getNextAttemptAt() == null || d.getNextAttemptAt().compareTo(now) <= 0)) {
                    d.setNextAttemptAt(lease);
                    n++;
                }
            }
            return n;
        });
        when(deliveryRepo.findByIdInAndNextAttemptAtOrderByIdAsc(any(), anyString())).thenAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            String lease = inv.getArgument(1);
            return store.stream().filter(d -> d.getId() != null && ids.contains(d.getId())
                    && lease.equals(d.getNextAttemptAt())).toList();
        });
        // Batch başına kira tazeleme (2026-10-21, çok pod — MP-05) — JPQL'in aynası: hâlâ PENDING ve kira bu turunsa.
        when(deliveryRepo.renewLease(any(), anyString(), anyString())).thenAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            String mine = inv.getArgument(1);
            String lease = inv.getArgument(2);
            int n = 0;
            for (UserPushDelivery d : store) {
                if (d.getId() != null && ids.contains(d.getId()) && "PENDING".equals(d.getStatus())
                        && mine.equals(d.getNextAttemptAt())) {
                    d.setNextAttemptAt(lease);
                    n++;
                }
            }
            return n;
        });
    }

    @Test
    @DisplayName("Öneri 3 (2026-10-01): iki pod aynı zamanı gelmiş satırları okusa da YALNIZ biri kiralar ve gönderir")
    void claim_twoPods_onlyOneGetsTheRows() {
        for (long id = 1; id <= 3; id++) {
            UserPushDelivery d = new UserPushDelivery();
            d.setId(id);
            d.setStatus("PENDING");
            d.setUsername("N0000" + id);
            store.add(d);
        }
        UserPushService pod2 = new UserPushService(appSettings, deliveryRepo, scopeRepo, resolver,
                alertEventRepo, secretCipher, trustEvaluator, caAutoPinService);
        String now = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now());
        List<UserPushDelivery> due = deliveryRepo.findDuePending(now, null);   // iki pod da aynı listeyi okudu
        assertThat(due).hasSize(3);

        List<UserPushDelivery> first = service.claim(due);
        List<UserPushDelivery> second = pod2.claim(due);

        assertThat(first).extracting(UserPushDelivery::getId).containsExactly(1L, 2L, 3L);
        assertThat(second).isEmpty();
        // kira damgası "şimdi"den ileride → tarama kira bitene dek satırları vermez
        assertThat(deliveryRepo.findDuePending(now, null)).isEmpty();
        assertThat(first.get(0).getNextAttemptAt()).startsWith("20").contains(".").hasSize(29);
    }

    @Test
    @DisplayName("Çok pod (2026-10-21, MP-05 — öneri 3'ün eski yolu GERİ ALINDI): sahiplenme sorgusu düşerse HİÇBİR satır gönderilmez — okunan (kiralanmamış) satırı başka pod kiralayıp gönderebilirdi; push en çok bir tur gecikir, iki kez gitmez")
    void claim_queryFailure_sendsNothing() {
        UserPushDelivery d = new UserPushDelivery();
        d.setId(9L);
        d.setStatus("PENDING");
        when(deliveryRepo.claimDue(any(), anyString(), anyString())).thenThrow(new RuntimeException("db kapalı"));
        assertThat(service.claim(List.of(d))).isEmpty();
    }

    @AfterEach
    void tearDown() { if (server != null) server.stop(0); }

    // ── Yardımcılar ────────────────────────────────────────────────────────────────────────

    private void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/notify", ex -> {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            ex.getRequestBody().transferTo(buf);
            receivedBodies.add(buf.toString(StandardCharsets.UTF_8));
            byte[] resp = respBody.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(respStatus.get(), resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();
        when(appSettings.getString(eq("site.monitor.userpush.url"), any()))
                .thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/notify");
    }

    private AlertEvent event(Long id, String level, String type) {
        AlertEvent e = new AlertEvent();
        e.setId(id);
        e.setDomain("example.com");
        e.setAlertLevel(level);
        e.setAlertType(type);
        e.setMessage("test mesajı");
        e.setTeamId(5L);
        e.setCreatedAt("2026-08-27T10:00:00");
        return e;
    }

    private void recipients(String... usernames) {
        when(resolver.resolve(anyLong(), anyString())).thenReturn(
                java.util.Arrays.stream(usernames)
                        .map(u -> new UserPushRecipientResolver.Recipient(u, u, null))
                        .toList());
    }

    private List<UserPushDelivery> savedRows() {
        ArgumentCaptor<UserPushDelivery> cap = ArgumentCaptor.forClass(UserPushDelivery.class);
        verify(deliveryRepo, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
        return cap.getAllValues();
    }

    // ── Karar matrisi (K5) ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Global anahtar KAPALI → hiçbir şey olmaz, satır bile yazılmaz (bugünün davranışı)")
    void globalOff_noRows() {
        when(appSettings.getBoolean(eq("site.monitor.userpush.enabled"), any(Boolean.class))).thenReturn(false);

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        verify(alertEventRepo, never()).findById(anyLong());
        verify(deliveryRepo, never()).save(any());
    }

    @Test
    @DisplayName("TİP kapalı → SKIPPED_TYPE_OFF karar satırı, alıcı çözümü hiç koşmaz")
    void typeOff_writesDecisionRow() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        UserPushScope off = new UserPushScope();
        off.setEnabled(false);
        when(scopeRepo.findByScopeTypeAndScopeKey("TYPE", "http")).thenReturn(Optional.of(off));

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        verify(resolver, never()).resolve(any(), any());
        assertThat(savedRows()).singleElement().satisfies(d -> {
            assertThat(d.getStatus()).isEqualTo("SKIPPED_TYPE_OFF");
            assertThat(d.getUsername()).isEqualTo("-");
        });
    }

    @Test
    @DisplayName("TAKIM kapalı → SKIPPED_TEAM_OFF")
    void teamOff_writesDecisionRow() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        UserPushScope off = new UserPushScope();
        off.setEnabled(false);
        when(scopeRepo.findByScopeTypeAndScopeKey("TEAM", "5")).thenReturn(Optional.of(off));

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_TEAM_OFF");
    }

    @Test
    @DisplayName("İzleme bayrağı kapalı (ctx push_disabled) → SKIPPED_MONITOR_OFF")
    void monitorOff_writesDecisionRow() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of("push_disabled", true));

        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_MONITOR_OFF");
    }

    @Test
    @DisplayName("Re-alert AYARLA kapatılabilir → SKIPPED_REALERT_OFF (K8 varsayılanı AÇIK)")
    void realertOff_writesDecisionRow() {
        when(appSettings.getBoolean(eq("site.monitor.userpush.realert-enabled"), any(Boolean.class)))
                .thenReturn(false);
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));

        service.enqueueAlert(1L, "DAILY_REALERT", 5L, Map.of());

        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_REALERT_OFF");
    }

    @Test
    @DisplayName("Saat tavanı aşan kullanıcı RATE_LIMITED yazılır, diğerleri gönderilir")
    void hourlyCap_marksRateLimited() {
        // Bu test KUYRUĞA YAZILAN durumu sınar; worker'ın sonradan değiştirmesi konu dışı —
        // outbox okuması kapatılır ki PENDING satır elde kalsın (yarış değil, kasıtlı izolasyon).
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(java.util.List.of());
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001", "N00002");
        when(deliveryRepo.countRecentForUser(eq("N00001"), anyString())).thenReturn(999L);

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        List<UserPushDelivery> rows = savedRows();
        assertThat(rows).extracting(UserPushDelivery::getUsername, UserPushDelivery::getStatus)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("N00001", "RATE_LIMITED"),
                        org.assertj.core.groups.Tuple.tuple("N00002", "PENDING"));
    }

    @Test
    @DisplayName("Aynı olay+faz+kişi zaten kayıtlıysa İKİNCİ satır yazılmaz (anti-loop)")
    void dedupe_existingRowShortCircuits() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");
        when(deliveryRepo.existsByAlertEventIdAndDedupeKeyAndUsername(eq(1L), eq("OPEN"), eq("N00001")))
                .thenReturn(true);

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        verify(deliveryRepo, never()).save(any());
    }

    @Test
    @DisplayName("Sessiz saat penceresinde seviye eşiğin altındaysa SKIPPED_QUIET_HOURS (E2)")
    void quietHours_blocksBelowMinLevel() {
        when(appSettings.getString(eq("site.monitor.userpush.quiet-start"), any())).thenReturn("00:00");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-end"), any())).thenReturn("23:59");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-min-level"), any())).thenReturn("CRITICAL");
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_QUIET_HOURS");
    }

    @Test
    @DisplayName("Sessiz saatte KRİTİK yine geçer — pencere yalnız eşiğin altını susturur")
    void quietHours_criticalPasses() {
        when(appSettings.getString(eq("site.monitor.userpush.quiet-start"), any())).thenReturn("00:00");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-end"), any())).thenReturn("23:59");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-min-level"), any())).thenReturn("CRITICAL");
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "CRITICAL", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        // Satır KUYRUĞA girdi mi ona bakılır (worker durumu sonra değiştirebilir) —
        // pencere onu SUSTURMADIYSA kazanılmıştır.
        assertThat(store).extracting(UserPushDelivery::getUsername).contains("N00001");
        assertThat(store).extracting(UserPushDelivery::getStatus)
                .doesNotContain("SKIPPED_QUIET_HOURS");
    }

    /**
     * İzleme bayrağı kararı KALICI: OPEN'da SKIPPED_MONITOR_OFF yazıldıysa RESEND/RE_ALERT de
     * gitmez — manuel "yeniden gönder" yolu ctx'i taşımaz (izleme tiplerinde certContext=null),
     * satır olmasaydı kapalı izlemeye push sızardı.
     */
    @Test
    @DisplayName("MONITOR_OFF kararı sonraki fazları da bağlar — RESEND ctx'siz gelse bile gitmez")
    void monitorOffDecision_persistsAcrossPhases() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(true);

        service.enqueueAlert(1L, "MANUAL", 5L, Map.of());   // ctx'te push_disabled YOK

        verify(resolver, never()).resolve(any(), any());
        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_MONITOR_OFF");
    }

    @Test
    @DisplayName("Çözüm SİMETRİSİ: açılışı kimseye gitmemiş olayın çözümü de gitmez")
    void resolve_withoutPriorSent_isSkipped() {
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(false);

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        verify(resolver, never()).resolve(any(), any());
        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_NO_PRIOR");
    }

    @Test
    @DisplayName("Çözüm: hâlâ PENDING açılış push'u iptal edilir (SKIPPED_RESOLVED_BEFORE_SEND); SENT yoksa çözüm kararı AYNEN SKIPPED_NO_PRIOR")
    void resolve_cancelsPendingOpen_beforeSymmetryDecision() {
        when(deliveryRepo.cancelPendingForResolved(1L, UserPushService.STATUS_SKIPPED_RESOLVED_BEFORE_SEND)).thenReturn(1);
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(false);

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(deliveryRepo);
        order.verify(deliveryRepo).cancelPendingForResolved(1L, "SKIPPED_RESOLVED_BEFORE_SEND");
        order.verify(deliveryRepo).existsByAlertEventIdAndStatus(1L, "SENT");
        verify(resolver, never()).resolvePrior(any());
        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_NO_PRIOR");
    }

    @Test
    @DisplayName("Çözüm: açılış SENT ise bekleyen eskalasyon iptal edilir VE \"DÜZELDİ\" her zamanki gibi gider")
    void resolve_withPriorSent_cancelsPendingAndStillResolves() {
        when(deliveryRepo.cancelPendingForResolved(1L, UserPushService.STATUS_SKIPPED_RESOLVED_BEFORE_SEND)).thenReturn(1);
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(true);
        when(deliveryRepo.findByAlertEventIdOrderByIdAsc(1L)).thenReturn(List.of(sentRow(1L, "N00001")));
        when(resolver.resolvePrior(List.of("N00001"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00001", "Bir", null)));

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        verify(deliveryRepo).cancelPendingForResolved(1L, "SKIPPED_RESOLVED_BEFORE_SEND");
        assertThat(store).extracting(UserPushDelivery::getTrigger).contains("RESOLVE");
        assertThat(store).extracting(UserPushDelivery::getUsername).contains("N00001");
    }

    @Test
    @DisplayName("Çözüm: bekleyen satır iptali arızalanırsa çözüm kararı yine verilir (push katmanı çözümü düşürmez)")
    void resolve_cancelFailure_doesNotBlockDecision() {
        when(deliveryRepo.cancelPendingForResolved(any(), anyString())).thenThrow(new RuntimeException("db yok"));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(false);

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        assertThat(savedRows()).singleElement()
                .extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_NO_PRIOR");
    }

    @Test
    @DisplayName("Yeni durum kodu push_status sütununa (40) sığar")
    void resolvedBeforeSendStatus_fitsColumn() {
        assertThat(UserPushService.STATUS_SKIPPED_RESOLVED_BEFORE_SEND.length()).isLessThanOrEqualTo(40);
    }

    // ── Gövde sözleşmesi + yanıt işleme (gerçek HTTP) ──────────────────────────────────────

    @Test
    @DisplayName("Gövde SÖZLEŞMEYE birebir: {title, message, pipeline, userIds} — tek toplu istek")
    void bodyContract_singleBatchRequest() throws Exception {
        startServer();
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001", "N00002");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !receivedBodies.isEmpty());

        assertThat(receivedBodies).hasSize(1);   // K9: tek toplu istek, kişi başına DEĞİL
        String body = receivedBodies.get(0);
        // Alan adları VE sırası — API sözleşmesinin kendisi.
        assertThat(body).matches("\\{\"title\":.*\"message\":.*\"pipeline\":.*\"userIds\":.*}");
        assertThat(body).contains("\"title\":\"Site Monitor\"");
        assertThat(body).contains("\"userIds\":[\"N00001\",\"N00002\"]");
    }

    @Test
    @DisplayName("L-P3 (2026-10-22): alarm hattının BAŞLIĞI da kanala süzülür (PushText.pushSafe) — '—' telefonda '?' olmaz")
    void alarmTitleIsPushSafe() throws Exception {
        startServer();
        when(appSettings.getString(eq("site.monitor.userpush.title"), any())).thenReturn("Site Monitor — Alarm ✓");
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !receivedBodies.isEmpty());

        String body = receivedBodies.get(0);
        String title = body.substring(body.indexOf("\"title\":\"") + 9, body.indexOf("\",\"message\""));
        assertThat(title).isEqualTo(PushText.pushSafe("Site Monitor — Alarm ✓")).doesNotContain("—").doesNotContain("✓");
    }

    @Test
    @DisplayName("2xx yanıttaki notificationId TÜM alt satırlara yazılır (kanıt zinciri)")
    void notificationId_parsedIntoAllRows() throws Exception {
        startServer();
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001", "N00002");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> store.stream().allMatch(d -> "SENT".equals(d.getStatus())));

        assertThat(store).hasSize(2);
        assertThat(store).allSatisfy(d -> {
            assertThat(d.getNotificationId()).isEqualTo("1897198");
            assertThat(d.getHttpStatus()).isEqualTo(200);
        });
    }

    @Test
    @DisplayName("Yanıt gövdesi BOZUKSA gönderim yine SENT — notificationId null kalır, FAILED yazılmaz")
    void malformedResponse_stillSent() throws Exception {
        respBody = "tesekkurler";   // JSON değil
        startServer();
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> !store.isEmpty()
                        && store.stream().allMatch(d -> "SENT".equals(d.getStatus())));

        // BOSLUK KAPISI: bos stream'de allMatch/allSatisfy TRUE doner. Bu iddialar tek
        // basinaykan test SIFIR teslimatla da yesildi — enqueueAlert her istisnayi yuttugu
        // icin alici cozumu ya da kuyruk kirilsa kimse gormezdi.
        assertThat(store).hasSize(1);
        assertThat(store).allSatisfy(d -> {
            assertThat(d.getNotificationId()).isNull();
            assertThat(d.getRawResponse()).contains("tesekkurler");
        });
    }

    @Test
    @DisplayName("N2: devre kesici AÇIKKEN doğan push PENDING yazılır ve kesici kapanınca TESLİM edilir (eskiden CIRCUIT_OPEN = kalıcı kayıp)")
    void enqueueWhileCircuitOpen_isDeliveredAfterCooldown() throws Exception {
        startServer();
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");
        // Kesici ~1,5 sn açık (5 ardışık hatanın bıraktığı durum; cooldown kısaltıldı).
        org.springframework.test.util.ReflectionTestUtils.setField(service, "circuitOpenUntil",
                System.currentTimeMillis() + 1_500L);

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        // Yazılan satır: tek satır, PENDING (boş listede geçen allMatch DEĞİL — hasSize ile).
        List<UserPushDelivery> written = savedRows();
        assertThat(written).hasSize(1);
        assertThat(written.get(0).getStatus()).isIn("PENDING", "SENT");   // SENT: kesici kapandıktan sonra gönderildi
        assertThat(written.get(0).getStatus()).isNotEqualTo("CIRCUIT_OPEN");
        // Kesici açıkken GÖNDERİLMEZ (drain bekletir)…
        assertThat(receivedBodies).isEmpty();
        // …kapanınca drain kendi planlı turunda gönderir.
        await().atMost(java.time.Duration.ofSeconds(8))
                .until(() -> store.size() == 1 && "SENT".equals(store.get(0).getStatus()));
        assertThat(receivedBodies).hasSize(1);
    }

    @Test
    @DisplayName("N2: kesici açıkken takım bildirimi / doğrudan bildirim / test gönderimi de PENDING yazar")
    void otherEnqueuePaths_writePendingWhileCircuitOpen() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(java.util.List.of());   // yalnız yazılanı sına
        org.springframework.test.util.ReflectionTestUtils.setField(service, "circuitOpenUntil",
                System.currentTimeMillis() + 60_000L);
        recipients("N00001");

        service.enqueueTeamNotice(5L, "WEAK_ALGO", "HIGH", "a.example.com", "mesaj", "k1");
        service.enqueueDirect(List.of(new UserPushService.DirectRecipient("N00002", "N00002", false)),
                5L, "WEEKLY", "INFO", "WEEKLY_REPORT", "rapor", "mesaj", "k2");
        service.sendTest(List.of("N00003"), null, "not");

        List<UserPushDelivery> rows = savedRows();
        assertThat(rows).hasSize(3);
        assertThat(rows).extracting(UserPushDelivery::getStatus).containsOnly("PENDING");
    }

    @Test
    @DisplayName("5xx yanıt → FAILED yolu (retry tavanı ve hata mesajı satırda)")
    void serverError_marksFailed() throws Exception {
        respStatus.set(503);
        respBody = "unavailable";
        startServer();
        when(appSettings.getInt(eq("site.monitor.userpush.retry-max"), any(Integer.class))).thenReturn(0);
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> !store.isEmpty()
                        && store.stream().allMatch(d -> "FAILED".equals(d.getStatus())));

        // BOSLUK KAPISI: bos stream'de allMatch/allSatisfy TRUE doner. Bu iddialar tek
        // basinaykan test SIFIR teslimatla da yesildi — enqueueAlert her istisnayi yuttugu
        // icin alici cozumu ya da kuyruk kirilsa kimse gormezdi.
        assertThat(store).hasSize(1);
        assertThat(store).allSatisfy(d -> assertThat(d.getError()).contains("503"));
    }

    // ── Kurumsal TLS güveni (2026-08-28 prod hatası) ───────────────────────────────────────

    /**
     * PROD HATASI: düz HttpClient yalnız JVM cacerts'e bakıyordu; bildirim API'si kurumsal CA
     * ile imzalı olduğundan HER gönderim "PKIX path building failed" ile düştü. İstemci artık
     * projenin ortak güven zincirini (cacerts → kurumsal CA paketi → TOFU auto-pin) kullanmalı.
     */
    @Test
    @DisplayName("TLS: giden istemci kurumsal güven zincirini KULLANIR (PKIX prod hatası)")
    void outboundClientUsesCorporateTrustChain() throws Exception {
        startServer();
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !receivedBodies.isEmpty());

        // Güven zinciri auto-pin geri çağrılarıyla birlikte istenmiş olmalı (RDAP/.tr-whois deseni).
        verify(trustEvaluator, org.mockito.Mockito.atLeastOnce())
                .pinAwareOutboundSslContext(any(), any());
    }

    @Test
    @DisplayName("TLS: bağlam kurulamazsa (null) gönderim yine yapılır — varsayılan güvene düşer")
    void nullSslContext_stillSends() throws Exception {
        startServer();
        when(trustEvaluator.pinAwareOutboundSslContext(any(), any())).thenReturn(null);
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> !store.isEmpty()
                        && store.stream().allMatch(d -> "SENT".equals(d.getStatus())));

        // BOSLUK KAPISI: bos stream'de allMatch/allSatisfy TRUE doner. Bu iddialar tek
        // basinaykan test SIFIR teslimatla da yesildi — enqueueAlert her istisnayi yuttugu
        // icin alici cozumu ya da kuyruk kirilsa kimse gormezdi.
        // Adi "gonderim YINE yapilir" diyen testin bunu gercekten olcmesi gerekir:
        // tam bir satir SENT ve sunucuya gercekten bir istek ulasmis olmali.
        assertThat(store).hasSize(1);
        assertThat(receivedBodies).isNotEmpty();
    }

    /**
     * Ham istisna operatöre ne yapacağını söylemiyordu: teslimat günlüğünde yalnız
     * "SSLHandshakeException ... PKIX path building failed" görünüyordu. Tanıdık arızalarda
     * satır artık YÖN veriyor; ham istisna da korunuyor (teşhis kaybolmasın).
     */
    @Test
    @DisplayName("Hata metni tanıdık arızada YÖN verir, ham istisnayı da korur")
    void errorMessagesAreActionable() {
        String pkix = UserPushService.explain(new javax.net.ssl.SSLHandshakeException(
                "PKIX path building failed: unable to find valid certification path"));
        assertThat(pkix).contains("kurumsal CA paketine");
        assertThat(pkix).contains("PKIX path building failed");   // ham teşhis korunur

        assertThat(UserPushService.explain(new java.net.ConnectException("conn refused")))
                .contains("Bağlantı kurulamadı");
        assertThat(UserPushService.explain(new java.net.http.HttpTimeoutException("timeout")))
                .contains("zaman aşımına");

        // Tanınmayan arızada metin DEĞİŞMEZ — uydurma yön verilmez.
        String odd = UserPushService.explain(new IllegalStateException("beklenmedik"));
        assertThat(odd).isEqualTo("java.lang.IllegalStateException: beklenmedik");
    }

    // ── Bağımsızlık sözleşmesi (kural 1) ───────────────────────────────────────────────────

    @Test
    @DisplayName("Servis içi HER istisna yutulur — çağıran (mail yolu) asla etkilenmez")
    void enqueueSwallowsAllExceptions() {
        when(alertEventRepo.findById(anyLong())).thenThrow(new RuntimeException("db down"));

        // İstisna yayılırsa test patlar — yayılMAMASI sözleşmenin kendisi.
        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());
        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());
    }

    // ── Şablonlar (K6) ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Şablon ailesi olay tipinden seçilir; mesaj 200 karakterde kırpılır")
    void templates_familyAndTruncation() {
        assertThat(UserPushService.templateKeyFor("HTTP_DOWN", "OPEN")).isEqualTo("down");
        assertThat(UserPushService.templateKeyFor("PORT_SLOW", "OPEN")).isEqualTo("slow");
        assertThat(UserPushService.templateKeyFor("EXPIRY", "OPEN")).isEqualTo("expiry");
        assertThat(UserPushService.templateKeyFor("DOMAINMON_EXPIRY", "OPEN")).isEqualTo("expiry");
        assertThat(UserPushService.templateKeyFor("DNS_CHANGED", "OPEN")).isEqualTo("changed");
        assertThat(UserPushService.templateKeyFor("HTTP_DOWN", "RESOLVE")).isEqualTo("resolved");

        AlertEvent e = event(1L, "CRITICAL", "HTTP_DOWN");
        // {neden} kendi tavanında kırpılır; 200 tavanını AD/HEDEF uzunluğuyla zorla.
        e.setDomain("cok-uzun-alt-alan-adi-".repeat(8) + "example.com");
        e.setMessage("x".repeat(500));
        String msg = service.buildMessage(e, "OPEN", Map.of());
        assertThat(msg).hasSizeLessThanOrEqualTo(200);
        // Kirpma isareti ARTIK "..." — tek karakterli "…" alici kanalda (ISO-8859-9) soru
        // isaretine donuyordu; kullanicinin telefonunda gordugu "?" dizisinin bir parcasiydi.
        assertThat(msg).endsWith("...");
        assertThat(msg).startsWith("KRİTİK");
    }

    @Test
    @DisplayName("Şablon değişikliği ANINDA etkir — ayar canlı okunur, önbellek yok")
    void templates_readLive() {
        when(appSettings.getString(eq("site.monitor.userpush.template.down"), any()))
                .thenReturn("YENİ ŞABLON {ad}");
        AlertEvent e = event(1L, "HIGH", "HTTP_DOWN");

        assertThat(service.buildMessage(e, "OPEN", Map.of())).isEqualTo("YENİ ŞABLON example.com");
    }

    // -- Giden istemci omru (O14) --------------------------------------------

    @Test
    @DisplayName("Istemci gonderim basina DEGIL bir kez kurulur - selector-thread/FD sizintisi kapisi")
    void client_isReusedAcrossCalls() {
        // Onceden her sendBatch yeni bir HttpClient kuruyor ve HIC kapatmiyordu: her JDK istemcisi
        // kendi selector-thread'ini, baglanti havuzunu ve FD'lerini tutar.
        Object a = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "client");
        Object b = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "client");
        assertThat(a).isNotNull();
        assertThat(a).isSameAs(b);
        // Guven baglami da her cagrida yeniden kurulmaz
        verify(trustEvaluator, org.mockito.Mockito.times(1)).pinAwareOutboundSslContext(any(), any());
    }

    @Test
    @DisplayName("connectTimeout ayari DEGISIRSE istemci yeniden kurulur (ayar canli okunur)")
    void client_rebuiltWhenConnectTimeoutChanges() {
        Object a = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "client");
        when(appSettings.getInt(eq("site.monitor.userpush.timeout-connect-seconds"), any(Integer.class)))
                .thenReturn(9);
        Object b = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "client");
        assertThat(b).isNotSameAs(a);
    }

    // -- A2: onay pop-up'i (kanal kanal haric tutma + onizleme) ---------------

    @Test
    @DisplayName("A2: onay ekraninda CIKARILAN sicile satir YAZILMAZ, digerleri gider")
    void excludeUsernames_noRowForExcluded() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        recipients("N00001", "N00002", "N00003");

        service.enqueueAlert(1L, "MANUAL", 5L, null, java.util.Set.of("N00002"));

        var users = savedRows().stream().map(UserPushDelivery::getUsername).toList();
        assertThat(users).contains("N00001", "N00003");
        assertThat(users).doesNotContain("N00002");
    }

    @Test
    @DisplayName("A2: TUM sicilller cikarilirsa alici kalmaz -> SKIPPED_NO_RECIPIENTS karar satiri")
    void excludeUsernames_allExcluded_writesDecisionRow() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        recipients("N00001", "N00002");

        service.enqueueAlert(1L, "MANUAL", 5L, null, java.util.Set.of("N00001", "N00002"));

        // "karar satiri YAZILIR" iddiasi, satir hic yazilmasa da geciyordu.
        assertThat(savedRows()).isNotEmpty();
        assertThat(savedRows()).allSatisfy(r ->
                assertThat(r.getStatus()).isEqualTo("SKIPPED_NO_RECIPIENTS"));
    }

    @Test
    @DisplayName("A2: haric tutma VERILMEYEN eski imza davranisi DEGISMEZ (geriye uyum)")
    void enqueueAlert_legacySignature_unchanged() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        recipients("N00001", "N00002");

        service.enqueueAlert(1L, "MANUAL", 5L, null);

        assertThat(savedRows().stream().map(UserPushDelivery::getUsername).toList())
                .contains("N00001", "N00002");
    }

    @Test
    @DisplayName("A2: onizleme alicilari ve durumlarini doner, HICBIR satir YAZMAZ")
    void preview_listsRecipients_writesNothing() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        recipients("N00001", "N00002");

        var p = service.preview(1L, 5L);

        assertThat(p.channelEnabled()).isTrue();
        assertThat(p.blockReason()).isNull();
        assertThat(p.recipients()).extracting(UserPushService.PushPreviewRow::username)
                .containsExactly("N00001", "N00002");
        assertThat(p.recipients()).allSatisfy(r -> assertThat(r.status()).isEqualTo("PENDING"));
        verify(deliveryRepo, never()).save(any());
    }

    @Test
    @DisplayName("A2: onizleme kanal KAPALI oldugunu SEBEBIYLE soyler (sessiz 'gitmedi' yok)")
    void preview_reportsBlockReason() {
        when(appSettings.getBoolean(eq("site.monitor.userpush.enabled"), any(Boolean.class))).thenReturn(false);

        var p = service.preview(1L, 5L);

        assertThat(p.channelEnabled()).isFalse();
        assertThat(p.blockReason()).isEqualTo("CHANNEL_DISABLED");
        assertThat(p.recipients()).isEmpty();
    }

    @Test
    @DisplayName("A2: alici hic yoksa onizleme SKIPPED_NO_RECIPIENTS sebebini doner")
    void preview_noRecipients_reportsReason() {
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        recipients();   // bos

        var p = service.preview(1L, 5L);

        assertThat(p.blockReason()).isEqualTo("SKIPPED_NO_RECIPIENTS");
        verify(deliveryRepo, never()).save(any());
    }

    @Test
    @DisplayName("A2: onizleme KANAL duzeyi reddi de bildirir (TAKIM kapali) - alici cozumune hic gitmez")
    void preview_channelLevelBlock_reported() {
        // Mutasyon turunda cikan bosluk: onceki testler yalnizca CHANNEL_DISABLED (erken donus) ve
        // SKIPPED_NO_RECIPIENTS (gec donus) dallarini tutuyordu; ARADAKI katman matrisi kararini
        // (tip/takim/izleme/sessiz saat) hicbir test pinlemiyordu. channelBlockReason cagrisi
        // silinse bile suit yesil kaliyordu.
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        UserPushScope off = new UserPushScope();
        off.setEnabled(false);
        when(scopeRepo.findByScopeTypeAndScopeKey("TEAM", "5")).thenReturn(Optional.of(off));

        var p = service.preview(1L, 5L);

        assertThat(p.blockReason()).isEqualTo("SKIPPED_TEAM_OFF");
        assertThat(p.recipients()).isEmpty();
        verify(resolver, never()).resolve(any(), any());
        verify(deliveryRepo, never()).save(any());
    }
    // ── Ayar kırpması: arayüz aralığı dayatıyor, sunucu da dayatmalı ────────────────────────
    //
    // AppSettingsService.validate yalnız TİP doğruluyor, ARALIK doğrulamıyor. API'den 0
    // gönderilirse her push mesajı "..." olurdu. Aynı sınıf bulgu DNS/Domain teyit-kurtarma
    // alanlarında da çıkmış ve orada da sunucu tarafı kırpmayla çözülmüştü.

    private AlertEvent longEvent() {
        AlertEvent e = event(1L, "CRITICAL", "HTTP_DOWN");
        e.setDomain("a.example.com");
        e.setMessage("KRİTİK: a.example.com " + "uzun sebep metni ".repeat(40));
        return e;
    }

    @Test
    @DisplayName("Ayar kırpması: max-message-chars=0 mesajı '...' yapmaz, tabana çekilir")
    void maxMessageChars_zero_isClampedToFloor() {
        when(appSettings.getInt(eq("site.monitor.userpush.max-message-chars"), any(Integer.class)))
                .thenReturn(0);

        String msg = service.buildMessage(longEvent(), "OPEN", Map.of());

        assertThat(msg).isNotEqualTo("...");
        assertThat(msg.length()).isGreaterThanOrEqualTo(40).isLessThanOrEqualTo(80);
    }

    @Test
    @DisplayName("Ayar kırpması: max-message-chars çok büyükse tavana çekilir (kanal sözleşmesi)")
    void maxMessageChars_huge_isClampedToCeiling() {
        when(appSettings.getInt(eq("site.monitor.userpush.max-message-chars"), any(Integer.class)))
                .thenReturn(99999);

        String msg = service.buildMessage(longEvent(), "OPEN", Map.of());

        assertThat(msg.length()).isLessThanOrEqualTo(320);
    }

    @Test
    @DisplayName("Ayar kırpması: reason-max-chars=0 bilinçli 'tavan yok' — dış tavan yine korur")
    void reasonMaxChars_zero_meansNoReasonCap() {
        when(appSettings.getInt(eq("site.monitor.userpush.reason-max-chars"), any(Integer.class)))
                .thenReturn(0);

        String msg = service.buildMessage(longEvent(), "OPEN", Map.of());

        assertThat(msg.length()).isLessThanOrEqualTo(200);   // dış tavan devrede
    }

    @Test
    @DisplayName("Ayar kırpması: reason-max-chars aralık dışı değerler tabana/tavana çekilir")
    void reasonMaxChars_outOfRange_isClamped() {
        // Çok küçük: sebep tamamen yok olmamalı, tabana (40) çekilmeli.
        when(appSettings.getInt(eq("site.monitor.userpush.reason-max-chars"), any(Integer.class)))
                .thenReturn(5);
        String kucuk = service.buildMessage(longEvent(), "OPEN", Map.of());

        // Çok büyük: sebep tavanı 280'i aşmamalı.
        when(appSettings.getInt(eq("site.monitor.userpush.reason-max-chars"), any(Integer.class)))
                .thenReturn(99999);
        String buyuk = service.buildMessage(longEvent(), "OPEN", Map.of());

        assertThat(kucuk).as("5 tabana çekilmeli — sebep okunur kalmalı").contains("uzun sebep");
        assertThat(kucuk.length()).isLessThan(buyuk.length());
        assertThat(buyuk.length()).isLessThanOrEqualTo(200);
    }


    // ── Süre-bitişi metni: gün ve tarih ────────────────────────────────────

    /**
     * KULLANICI BULGUSU: aynı olay, aynı saniye — push "15 gün", e-posta "14 gün" dedi.
     *
     * <p>Kök neden: push {@code {gun}} yer tutucusunu YALNIZ {@code event.getDaysRemaining()}
     * ile dolduruyordu. O değer alarm açılırken/tırmanırken yazılır; e-posta ise gönderim anında
     * {@code latest_check}'ten TAZE değeri kullanır. Bir alarm ürününde iki kanalın aynı olay
     * için farklı sayı söylemesi, operatörün hangisine inanacağını belirsizleştirir.
     *
     * <p>Kural artık dosyanın geri kalanıyla aynı: ÖNCE ctx, sonra event (bkz. metrik/deger/esik).
     */
    @Test
    @DisplayName("gun: ctx TAZE degeri kazanir, event'teki bayat deger degil")
    void expiryDays_prefersFreshCtxOverStaleEvent() {
        AlertEvent e = event(1L, "HIGH", "EXPIRY");
        e.setDaysRemaining(15);                       // alarm açılırken yazılmış BAYAT değer

        String text = service.buildMessage(e, "DAILY_REALERT",
                java.util.Map.of("days_remaining", 14));

        assertThat(text).as("bayat gun sayisi push'a sizdi").contains("14");
        assertThat(text).doesNotContain("15 gün");
    }

    @Test
    @DisplayName("gun: ctx yoksa event degeri yedek kalir (davranis kaybolmaz)")
    void expiryDays_fallsBackToEventWhenCtxMissing() {
        AlertEvent e = event(2L, "HIGH", "EXPIRY");
        e.setDaysRemaining(9);

        assertThat(service.buildMessage(e, "DAILY_REALERT", java.util.Map.of())).contains("9");
    }

    /**
     * Sertifika bağlamı {@code not_after} taşır, {@code expiry_date} TAŞIMAZ — o anahtar yalnız
     * domain/whois tarafında var. Şablon yalnız {@code expiry_date} aradığı için sertifika
     * süre-bitişi push'larında tarih HER ZAMAN "-" çıkıyordu: "… 14 gün içinde doluyor (-)".
     */
    @Test
    @DisplayName("tarih: sertifika baglaminda not_after'a duser, '-' kalmaz")
    void expiryDate_fallsBackToNotAfterForCertificates() {
        AlertEvent e = event(3L, "HIGH", "EXPIRY");

        String text = service.buildMessage(e, "DAILY_REALERT",
                java.util.Map.of("days_remaining", 14, "not_after", "2026-09-22T23:59:59"));

        assertThat(text).as("sertifika tarihi hala bos").doesNotContain("(-)");
        assertThat(text).contains("23.09.2026");   // UTC damga → İstanbul takvimi
    }

    /**
     * {ne} sabit "süre" idi: telefonda "x.com - süre 18 gün içinde doluyor" NEYİN dolduğunu söylemiyordu
     * (2026-09-18 kullanıcı bildirimi). Artık tipten türer: sertifika ↔ alan adı kaydı.
     */
    @Test
    @DisplayName("{ne}: sertifika tiplerinde 'SSL sertifikası', alan adı tiplerinde 'alan adı kaydı' — 'süre' kalmaz")
    void expiryMessage_saysWhatExpires() {
        String cert = service.buildMessage(event(5L, "HIGH", "EXPIRY"), "DAILY_REALERT",
                java.util.Map.of("days_remaining", 18, "not_after", "2026-10-06T23:59:59"));
        assertThat(cert).contains("SSL sertifikası 18 gün içinde doluyor").doesNotContain("süre 18");
        String dom = service.buildMessage(event(7L, "HIGH", "DOMAINMON_EXPIRY"), "DAILY_REALERT",
                java.util.Map.of("days", 30, "expiry_date", "2026-10-18"));
        assertThat(dom).contains("alan adı kaydı 30 gün içinde doluyor");
        String kw = service.buildMessage(event(8L, "HIGH", "KEYWORD_DOMAIN_EXPIRY"), "DAILY_REALERT",
                java.util.Map.of("domain_days_remaining", 12, "expiry_date", "2026-09-30"));
        assertThat(kw).contains("alan adı kaydı 12 gün içinde doluyor");
        assertThat(UserPushService.expiringWhat(null)).isEqualTo("SSL sertifikası");
    }

    @Test
    @DisplayName("tarih: domain baglaminda expiry_date ONCELIKLI kalir")
    void expiryDate_keepsExplicitExpiryDate() {
        AlertEvent e = event(4L, "HIGH", "DOMAINMON_EXPIRY");

        String text = service.buildMessage(e, "DAILY_REALERT",
                java.util.Map.of("days_remaining", 30, "expiry_date", "2027-01-01",
                                 "not_after", "2026-09-22T23:59:59"));

        assertThat(text).contains("2027-01-01");
    }

    // ── Kod incelemesi 2026-09-09: sıfır uzunluklu sessiz saat penceresi ──────

    @Test
    @DisplayName("Sessiz saat başlangıç == bitiş (\"22:00\"-\"22:00\") → pencere YOK, bildirim susturulmaz")
    void quietHours_zeroLengthWindow_doesNotBlock() {
        when(appSettings.getString(eq("site.monitor.userpush.quiet-start"), any())).thenReturn("22:00");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-end"), any())).thenReturn("22:00");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-min-level"), any())).thenReturn("CRITICAL");
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(event(1L, "HIGH", "HTTP_DOWN")));
        recipients("N00001");

        service.enqueueAlert(1L, "INITIAL", 5L, Map.of());

        assertThat(store).extracting(UserPushDelivery::getUsername).contains("N00001");
        assertThat(store).extracting(UserPushDelivery::getStatus).doesNotContain("SKIPPED_QUIET_HOURS");
    }

    // ── 2026-09-10: RESOLVE = açılışta push ALANLARA, kapılardan bağımsız ────────────────────

    private UserPushDelivery sentRow(long eventId, String username) {
        UserPushDelivery d = new UserPushDelivery();
        d.setAlertEventId(eventId); d.setUsername(username); d.setDisplayName(username);
        d.setStatus("SENT"); d.setTrigger("OPEN"); d.setDedupeKey("OPEN");
        return d;
    }

    @Test
    @DisplayName("Çözüm: takım damgası OLMAYAN olayda bile açılışı alanlara gider (takım çözümlemesi yapılmaz, yedek takım satıra yazılır)")
    void resolve_nullTeam_goesToPriorRecipients() {
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(true);
        when(deliveryRepo.findByAlertEventIdOrderByIdAsc(1L)).thenReturn(List.of(sentRow(1L, "N00001"), sentRow(1L, "N00002")));
        when(resolver.resolvePrior(List.of("N00001", "N00002"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00001", "Bir", null),
                new UserPushRecipientResolver.Recipient("N00002", "İki", null)));
        AlertEvent e = event(1L, "WARNING", "EXPIRY");
        e.setTeamId(null);

        service.enqueueResolve(e, Map.of(), 42L);

        verify(resolver, never()).resolve(any(), any());
        assertThat(store).extracting(UserPushDelivery::getUsername).containsExactlyInAnyOrder("N00001", "N00002");
        assertThat(store).extracting(UserPushDelivery::getTeamId).containsOnly(42L);
        assertThat(store).extracting(UserPushDelivery::getStatus).doesNotContain("SKIPPED_NO_RECIPIENTS");
    }

    @Test
    @DisplayName("Çözüm sessiz saatte de gider — açılış push'u gitmişse telefondaki alarm gece de kapanmalı")
    void resolve_ignoresQuietHours() {
        when(appSettings.getString(eq("site.monitor.userpush.quiet-start"), any())).thenReturn("00:00");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-end"), any())).thenReturn("23:59");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-min-level"), any())).thenReturn("CRITICAL");
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(true);
        when(deliveryRepo.findByAlertEventIdOrderByIdAsc(1L)).thenReturn(List.of(sentRow(1L, "N00001")));
        when(resolver.resolvePrior(List.of("N00001"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00001", "Bir", null)));

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        assertThat(store).extracting(UserPushDelivery::getUsername).contains("N00001");
        assertThat(store).extracting(UserPushDelivery::getStatus).doesNotContain("SKIPPED_QUIET_HOURS");
    }

    @Test
    @DisplayName("O-3: çözüm push'u saat tavanından MUAF — kullanıcı tavandayken bile PENDING (telefondaki alarm kapanmalı)")
    void resolve_notRateLimited() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(true);
        when(deliveryRepo.findByAlertEventIdOrderByIdAsc(1L)).thenReturn(List.of(sentRow(1L, "N00001")));
        when(resolver.resolvePrior(List.of("N00001"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00001", "Bir", null)));
        when(deliveryRepo.countRecentForUser(eq("N00001"), anyString())).thenReturn(999L);   // tavanın çok üstü

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        assertThat(store).singleElement().extracting(UserPushDelivery::getStatus).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("Çözüm: opt-out yapmış eski alıcıya satır SKIPPED_USER_OPT_OUT ile yazılır (resolver kararı)")
    void resolve_respectsCurrentOptOut() {
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SENT")).thenReturn(true);
        when(deliveryRepo.findByAlertEventIdOrderByIdAsc(1L)).thenReturn(List.of(sentRow(1L, "N00001")));
        when(resolver.resolvePrior(List.of("N00001"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00001", "Bir", "SKIPPED_USER_OPT_OUT")));

        service.enqueueResolve(event(1L, "HIGH", "HTTP_DOWN"), Map.of());

        assertThat(store).singleElement().extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_USER_OPT_OUT");
    }
    // ── Olaysız takım bildirimi (2026-09-12, Zayıf Algoritma Raporu "takıma bildir") ─────────

    @Test
    @DisplayName("2026-09-12: enqueueTeamNotice — takım+seviye alıcıları, WEAK_ALGO tetiği, dedupe anahtarı; aynı gün ikinci tıklama yazmaz; global kapalı → SKIPPED_DISABLED")
    void enqueueTeamNotice_writesRowsWithDedupe() {
        // Outbox worker'ı SUSTUR: enqueue* kuyruğa satır koyunca worker ipliği hemen koşuyor ve AYNI
        // varlık nesnesini FAILED yapıyordu — assert ile yarışıyor (yerelde yeşil, CI'da kırmızı,
        // 2026-09-16). Bu test satır YAZIMINI sınıyor, teslimatı değil.
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());
        recipients("N00001", "N00002");
        when(deliveryRepo.existsByDedupeKeyAndUsername("WEAK_ALGO:a.example.com:2026-09-12", "N00002")).thenReturn(true);

        Map<String, Object> out = service.enqueueTeamNotice(5L, "WEAK_ALGO", "CRITICAL", "a.example.com",
                "[Zayıf algoritma] a.example.com — Weak hash: SHA1withRSA", "WEAK_ALGO:a.example.com:2026-09-12");

        assertThat(out.get("queued")).isEqualTo(1);
        assertThat(out.get("skipped")).isEqualTo(1);
        List<UserPushDelivery> rows = savedRows();
        assertThat(rows).hasSize(1);
        UserPushDelivery d = rows.get(0);
        assertThat(d.getUsername()).isEqualTo("N00001");
        assertThat(d.getTrigger()).isEqualTo("WEAK_ALGO");
        assertThat(d.getAlertEventId()).isNull();
        assertThat(d.getTeamId()).isEqualTo(5L);
        assertThat(d.getAlertLevel()).isEqualTo("CRITICAL");
        assertThat(d.getMonitorType()).isEqualTo("CERTIFICATE");
        assertThat(d.getMonitorName()).isEqualTo("a.example.com");
        assertThat(d.getDedupeKey()).isEqualTo("WEAK_ALGO:a.example.com:2026-09-12");
        assertThat(d.getStatus()).isEqualTo("PENDING");
        assertThat(d.getMessage()).contains("a.example.com");
        verify(resolver).resolve(5L, "CRITICAL");
    }

    // AYRI test (2026-09-12, CI kırmızısı): kuyruğa satır girince outbox worker İPLİĞİ hemen koşar ve
    // appSettings mock'unu çağırır; test iş parçacığı o sırada `when(...)` ile yeniden stub'larsa Mockito
    // stubbing'i iş parçacığı güvenli olmadığından yeni stub kaybolur (yerelde yeşil, yavaş runner'da null).
    // Kapalı dalı worker hiç başlamadan tek başına doğrula.
    @Test
    @DisplayName("2026-09-12: enqueueTeamNotice — kanal KAPALI → satır yok, sebep SKIPPED_DISABLED")
    void enqueueTeamNotice_disabled() {
        when(appSettings.getBoolean(eq("site.monitor.userpush.enabled"), any(Boolean.class))).thenReturn(false);
        Map<String, Object> off = service.enqueueTeamNotice(5L, "WEAK_ALGO", "CRITICAL", "a.example.com", "m", "k");
        assertThat(off.get("reason")).isEqualTo("SKIPPED_DISABLED");
        assertThat(off.get("queued")).isEqualTo(0);
        verify(deliveryRepo, never()).save(any());
    }

    @Test
    @DisplayName("2026-09-12: enqueueTeamNotice — takımsız ya da alıcısız → satır yok, sebep döner")
    void enqueueTeamNotice_noTeamOrRecipients() {
        assertThat(service.enqueueTeamNotice(null, "WEAK_ALGO", "CRITICAL", "a.example.com", "m", "k").get("reason")).isEqualTo("SKIPPED_NO_TEAM");
        when(resolver.resolve(anyLong(), anyString())).thenReturn(List.of());
        assertThat(service.enqueueTeamNotice(5L, "WEAK_ALGO", "CRITICAL", "a.example.com", "m", "k").get("reason")).isEqualTo("SKIPPED_NO_RECIPIENTS");
        verify(deliveryRepo, never()).save(any());
    }
    @Test
    @DisplayName("2026-09-13: enqueueTeamNotice monitorType aşırı yüklemesi — WEEKLY_REPORT teslimat günlüğüne yazılır; 6-arg çağrı CERTIFICATE kalır")
    void enqueueTeamNotice_monitorTypeOverload() {
        recipients("N00001");
        Map<String, Object> out = service.enqueueTeamNotice(5L, "WEEKLY_REPORT", "WARNING", "WEEKLY_REPORT",
                "Takım A 2026-W37", "[Haftalık rapor] Takım A 2026-W37 onaylandı ve müdüre gönderildi.", "WR_APPROVED:1:3");
        assertThat(out.get("queued")).isEqualTo(1);
        List<UserPushDelivery> rows = savedRows();
        assertThat(rows).hasSize(1);
        UserPushDelivery d = rows.get(0);
        verify(resolver).resolve(5L, "WARNING");
        assertThat(d.getMonitorType()).isEqualTo("WEEKLY_REPORT");
        assertThat(d.getTrigger()).isEqualTo("WEEKLY_REPORT");
        assertThat(d.getMonitorName()).isEqualTo("Takım A 2026-W37");
        assertThat(d.getDedupeKey()).isEqualTo("WR_APPROVED:1:3");
    }
    @Test
    @DisplayName("2026-09-13: enqueueDirect — rol grubu çözümü yok, opt-out satırı SKIPPED, tekrar eden kullanıcı bir kez, dedupe, global kapalı")
    void enqueueDirect_writesRows() {
        // Outbox worker'ı SUSTUR: enqueue* kuyruğa satır koyunca worker ipliği hemen koşuyor ve AYNI
        // varlık nesnesini FAILED yapıyordu — assert ile yarışıyor (yerelde yeşil, CI'da kırmızı,
        // 2026-09-16). Bu test satır YAZIMINI sınıyor, teslimatı değil.
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());
        // Dedupe cevabı ORTADA yeniden stub'lanMAZ: ilk enqueueDirect'in worker ipliği hâlâ
        // koşarken when(...) çağırmak Mockito'nun stubbing bağlamını o ipliğin çağrısıyla
        // karıştırıyor (WrongTypeOfReturnValue). Tek stub + bayrak: yarış penceresi yok.
        java.util.concurrent.atomic.AtomicBoolean dedupeHit = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(deliveryRepo.existsByDedupeKeyAndUsername("WR_APPROVED:1:3:MGR", "M00001"))
                .thenAnswer(i -> dedupeHit.get());
        var a = new UserPushService.DirectRecipient("M00001", "Müdür Bir", false);
        var b = new UserPushService.DirectRecipient("M00002", "Müdür İki", true);
        var dup = new UserPushService.DirectRecipient(" M00001 ", "Müdür Bir", false);
        Map<String, Object> out = service.enqueueDirect(List.of(a, b, dup), 5L, "WEEKLY_REPORT", "WARNING", "WEEKLY_REPORT",
                "Takım A 2026-W37", "[Haftalık rapor] Takım A 2026-W37 onaylandı; rapor e-postanıza gönderildi.", "WR_APPROVED:1:3:MGR");
        assertThat(out.get("queued")).isEqualTo(1);
        assertThat(out.get("skipped")).isEqualTo(2);
        List<UserPushDelivery> rows = savedRows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getUsername()).isEqualTo("M00001");
        assertThat(rows.get(0).getStatus()).isEqualTo("PENDING");
        assertThat(rows.get(0).getMonitorType()).isEqualTo("WEEKLY_REPORT");
        assertThat(rows.get(0).getTeamId()).isEqualTo(5L);
        assertThat(rows.get(1).getUsername()).isEqualTo("M00002");
        assertThat(rows.get(1).getStatus()).isEqualTo("SKIPPED_USER_OPT_OUT");
        verify(resolver, never()).resolve(any(), any());

        dedupeHit.set(true);
        assertThat(service.enqueueDirect(List.of(a), 5L, "WEEKLY_REPORT", "WARNING", "WEEKLY_REPORT", "x", "y", "WR_APPROVED:1:3:MGR").get("queued")).isEqualTo(0);
        assertThat(service.enqueueDirect(List.of(), 5L, "WEEKLY_REPORT", "WARNING", "WEEKLY_REPORT", "x", "y", null).get("reason")).isEqualTo("SKIPPED_NO_RECIPIENTS");
    }

    @Test
    @DisplayName("2026-10-18: doğrudan alıcının kişisel tercih kararı (skipReason) satıra NEDENİYLE yazılır, kuyruğa girmez; opt-out önce gelir; eski biçimler null")
    void enqueueDirect_skipReasonIsARow() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());
        var level = new UserPushService.DirectRecipient("P00001", "PO Bir", false, "tr", "SKIPPED_USER_LEVEL");
        var snoozedOptOut = new UserPushService.DirectRecipient("P00002", "PO İki", true, "en", "SKIPPED_USER_SNOOZE");
        var plain = new UserPushService.DirectRecipient("P00003", "PO Üç", false, "tr");
        assertThat(plain.skipReason()).isNull();
        assertThat(new UserPushService.DirectRecipient("P00004", "x", false, "tr", " ").skipReason()).isNull();
        Map<String, Object> out = service.enqueueDirectLocalized(List.of(level, snoozedOptOut, plain), 5L, "TECH_ERROR_APPROVAL", "WARNING",
                "TECH_ERROR_REPORT", "Mobil Eylül 2026", new UserPushService.LocalizedText("tr metin", "en text"), "te-appr:1:2");
        assertThat(out.get("queued")).isEqualTo(1);
        // Kuyruğa GİREN kişiler (inceleme 2026-10-18: onay hatırlatması PO başına karar verir) — satırı atlanan yok
        assertThat(out.get("queued_usernames")).isEqualTo(List.of("P00003"));
        assertThat(out.get("usernames")).isEqualTo(List.of("P00001", "P00002", "P00003"));
        assertThat(service.enqueueDirect(List.of(), 5L, "X", "WARNING", "X", "x", "y", null).get("queued_usernames")).isEqualTo(List.of());
        List<UserPushDelivery> rows = savedRows();
        assertThat(rows).extracting(UserPushDelivery::getStatus)
                .containsExactly("SKIPPED_USER_LEVEL", "SKIPPED_USER_OPT_OUT", "PENDING");
        assertThat(rows.get(1).getMessage()).isEqualTo("en text");
        assertThat(rows).allMatch(r -> "TECH_ERROR_REPORT".equals(r.getMonitorType()) && "te-appr:1:2".equals(r.getDedupeKey()));
    }

    // ── 2026-09-28: outbox backoff satırda (P4) + zehirli satır (P5) ─────────────────────────
    //
    // Bu testler drainOutbox'ı TEST İPLİĞİNDE doğrudan çağırır (süpürme/enqueue/açılış turlarının çağırdığı AYNI
    // metot): enqueue* worker ipliğini başlatmaz, yeniden stub yarışı yok. fail()'in planladığı tur 30 sn sonra
    // koşacağından her test worker'ı kapatır — başka testin sunucusuna sızmasın.

    private static final java.time.format.DateTimeFormatter UTC_ISO =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(java.time.ZoneOffset.UTC);

    private static String isoIn(long seconds) { return UTC_ISO.format(java.time.Instant.now().plusSeconds(seconds)); }

    private UserPushDelivery pendingRow(long id) {
        UserPushDelivery d = new UserPushDelivery();
        d.setId(id);
        d.setAlertEventId(id);
        d.setTrigger("OPEN");
        d.setDedupeKey("OPEN");
        d.setUsername("N00001");
        d.setDisplayName("N00001");
        d.setTitle("Site Monitor");
        d.setMessage("mesaj");
        d.setStatus("PENDING");
        d.setAttempts(0);
        d.setCreatedAt(isoIn(0));
        d.setBatchId("b" + id);
        store.add(d);
        return d;
    }

    @Test
    @DisplayName("P4: retry backoff SATIRA yazılır — süpürme/enqueue turu bekleyen satırı erken yeniden göndermez")
    void retryBackoff_persistedOnRow_andHonouredByNextDrain() throws Exception {
        respStatus.set(503);
        respBody = "unavailable";
        startServer();
        when(appSettings.getCsv(anyString(), anyString())).thenReturn(List.of("30", "120"));
        UserPushDelivery row = pendingRow(31L);
        try {
            String before = isoIn(30);
            service.drainOutbox();                 // 1. deneme — 503
            String after = isoIn(30);

            assertThat(receivedBodies).hasSize(1);
            assertThat(row.getStatus()).isEqualTo("PENDING");
            assertThat(row.getAttempts()).isEqualTo(1);
            assertThat(row.getNextAttemptAt()).as("backoff satıra yazılmadı").isNotNull();
            assertThat(row.getNextAttemptAt().compareTo(before)).isGreaterThanOrEqualTo(0);
            assertThat(row.getNextAttemptAt().compareTo(after)).isLessThanOrEqualTo(0);

            // 60 sn süpürmesi / yeni bir enqueue / açılış turu = aynı drainOutbox. Eskiden satırı hemen yeniden
            // gönderiyordu: 2. ve 3. deneme milisaniyeler içinde tükenip ~2 dk'lık kesinti push'u kalıcı düşürüyordu.
            service.drainOutbox();
            assertThat(receivedBodies).as("backoff dolmadan ikinci deneme gitti").hasSize(1);
            assertThat(row.getAttempts()).isEqualTo(1);
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("P5: API 60 karakterden uzun notificationId dönerse kolon sınırına kırpılır — satır kaydı düşmez")
    void longNotificationId_isTruncatedToColumnLength() throws Exception {
        respBody = "{\"notificationId\": \"" + "n".repeat(80) + "\"}";
        startServer();
        UserPushDelivery row = pendingRow(32L);
        try {
            service.drainOutbox();

            assertThat(row.getStatus()).isEqualTo("SENT");
            assertThat(row.getNotificationId()).hasSize(60);
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("P5: gönderim BAŞARILI ama sonuç kaydı düştü → yeniden gönderilmez; SENT dar güncellemeyle yazılır")
    void sentButSaveFails_isNotRetried_statusWrittenNarrowly() throws Exception {
        startServer();
        when(deliveryRepo.saveAll(any())).thenThrow(new RuntimeException("value too long for type character varying(60)"));
        UserPushDelivery row = pendingRow(33L);
        try {
            service.drainOutbox();

            assertThat(receivedBodies).hasSize(1);
            // Eskiden kayıt istisnası dış catch'e düşüp fail(retryable) çağrılıyordu: teslim edilmiş push PENDING'e
            // dönüyor ve her süpürmede (dakikada bir) kullanıcıya yeniden gidiyordu.
            assertThat(row.getStatus()).isEqualTo("SENT");
            verify(deliveryRepo).updateOutcome(eq(33L), eq("SENT"), eq(1), eq(200), any(), anyString(),
                    org.mockito.ArgumentMatchers.isNull());
            verify(deliveryRepo, never()).updateOutcome(anyLong(), eq("PENDING"), any(), any(), any(), any(), any());
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("P5: hata yolunda tam kayıt düşse de deneme sayacı ilerler (dar güncelleme) — satır retry tavanına ulaşır")
    void failPath_saveFails_attemptsStillPersisted() throws Exception {
        respStatus.set(503);
        respBody = "unavailable";
        startServer();
        when(appSettings.getCsv(anyString(), anyString())).thenReturn(List.of("30"));
        when(deliveryRepo.saveAll(any())).thenThrow(new RuntimeException("db"));
        pendingRow(34L);
        try {
            service.drainOutbox();

            // Sayaç yazılmasaydı satır PENDING + attempts=0 kalır, retry tavanı hiç dolmadan sonsuza dek giderdi.
            verify(deliveryRepo).updateOutcome(eq(34L), eq("PENDING"), eq(1), eq(503),
                    org.mockito.ArgumentMatchers.contains("503"), org.mockito.ArgumentMatchers.isNull(), anyString());
        } finally {
            service.shutdown();
        }
    }

    // ── 2026-10-09: salt-okunur veritabanında outbox sonsuz yeniden gönderim döngüsü ───────────────────────

    private static RuntimeException readOnlyDb() {
        return new org.springframework.dao.DataAccessResourceFailureException("could not execute statement",
                new java.sql.SQLException("ERROR: cannot execute UPDATE in a read-only transaction", "25006"));
    }

    @Test
    @DisplayName("DÖNGÜ KAPISI (2026-10-09): sahiplenme yazma reddiyle düşerse (salt-okunur DB, 25006) tur GÖNDERMEZ — eski yol okunan satırı gönderip sonucu yazamıyor, dakikada bir yeniden gönderiyordu")
    void readOnlyDb_claimRejected_doesNotSend() throws Exception {
        startServer();
        when(deliveryRepo.claimDue(any(), anyString(), anyString())).thenThrow(readOnlyDb());
        when(deliveryRepo.saveAll(any())).thenThrow(readOnlyDb());
        when(deliveryRepo.updateOutcome(anyLong(), anyString(), any(), any(), any(), any(), any())).thenThrow(readOnlyDb());
        UserPushDelivery row = pendingRow(35L);
        try {
            for (int i = 0; i < 5; i++) service.drainOutbox();   // 5 süpürme (5 dk)

            assertThat(receivedBodies).as("salt-okunur DB'de hiçbir push gitmez").isEmpty();
            assertThat(row.getStatus()).isEqualTo("PENDING");
            assertThat(row.getAttempts()).isZero();
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("DÖNGÜ KAPISI (2026-10-09): push gitti ama sonucu (tam + dar) yazılamadı → satır PENDING kalsa da sonraki tur YENİDEN GÖNDERMEZ, yalnız SENT'i yazar")
    void sentButOutcomeUnwritable_isNotResent() throws Exception {
        startServer();
        // 2026-10-21 (MP-05): sahiplenme artık düşmez (eski yol kaldırıldı) — sahiplenilen satır gönderilir, sonucu yazılamaz
        when(deliveryRepo.saveAll(any())).thenThrow(readOnlyDb());
        UserPushDelivery row = pendingRow(36L);
        when(deliveryRepo.updateOutcome(anyLong(), anyString(), any(), any(), any(), any(), any()))
                .thenThrow(readOnlyDb())    // gönderimden hemen sonra: yazılamadı
                .thenAnswer(inv -> {        // sonraki tur: veritabanı yeniden yazılabilir — durum kalıcılaşır
                    row.setStatus(inv.getArgument(1));
                    row.setNextAttemptAt(inv.getArgument(6));
                    return 1;
                });
        try {
            service.drainOutbox();
            assertThat(receivedBodies).hasSize(1);
            assertThat(service.sentUnrecorded).containsKey(36L);
            // Veritabanı satırı hâlâ PENDING (sonuç yazılamadı) — bellekteki varlık değil, kalıcı durum taklit edilir.
            row.setStatus("PENDING");
            row.setNextAttemptAt(null);

            service.drainOutbox();
            service.drainOutbox();

            assertThat(receivedBodies).as("aynı push ikinci kez gitmez").hasSize(1);
            verify(deliveryRepo, org.mockito.Mockito.times(2)).updateOutcome(eq(36L), eq("SENT"), eq(1), eq(200), any(), anyString(),
                    org.mockito.ArgumentMatchers.isNull());
            assertThat(service.sentUnrecorded).isEmpty();
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("2026-10-09: yazma reddi sınıflaması — SQLSTATE 25xxx / H2 90097 / salt-okunur iletisi evet; bağlantı ya da genel hata hayır (eski yol korunur)")
    void writeRejected_classification() {
        assertThat(UserPushService.writeRejected(readOnlyDb())).isTrue();
        assertThat(UserPushService.writeRejected(new java.sql.SQLException("x", "25P02"))).isTrue();
        assertThat(UserPushService.writeRejected(new RuntimeException(new java.sql.SQLException("The database is read only", "90097")))).isTrue();
        assertThat(UserPushService.writeRejected(new RuntimeException("cannot execute UPDATE in a read-only transaction"))).isTrue();
        assertThat(UserPushService.writeRejected(new RuntimeException("db kapalı"))).isFalse();
        assertThat(UserPushService.writeRejected(new java.sql.SQLException("Connection refused", "08001"))).isFalse();
        assertThat(UserPushService.writeRejected(null)).isFalse();
    }

    // ── 2026-09-28: fırtına push'u — bireysel push'un kanal kapıları (P12) + yaşam döngüsü (P13) ─────────

    private AlertEvent stormMember(long id, String type, String ctxJson) {
        AlertEvent e = event(id, "CRITICAL", type);
        e.setContextJson(ctxJson);
        return e;
    }

    private void scopeOff(String type, String key) {
        UserPushScope off = new UserPushScope();
        off.setEnabled(false);
        when(scopeRepo.findByScopeTypeAndScopeKey(type, key)).thenReturn(Optional.of(off));
    }

    private void quietAllDay() {
        when(appSettings.getString(eq("site.monitor.userpush.quiet-start"), any())).thenReturn("00:00");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-end"), any())).thenReturn("23:59:59");
        when(appSettings.getString(eq("site.monitor.userpush.quiet-min-level"), any())).thenReturn("CRITICAL");
    }

    @Test
    @DisplayName("P12: fırtına push'u TAKIM kapalıysa gitmez — SKIPPED_TEAM_OFF karar satırı, alıcı çözümü koşmaz")
    void stormNotice_teamOff_writesDecisionRow() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        recipients("N00001");
        scopeOff("TEAM", "5");

        Map<String, Object> out = service.enqueueStormNotice(9L, 5L, "INITIAL", "CRITICAL",
                List.of(stormMember(1L, "HTTP_DOWN", null)), "12 monitör birden erişilemez");

        assertThat(out.get("reason")).isEqualTo("SKIPPED_TEAM_OFF");
        verify(resolver, never()).resolve(any(), any());
        assertThat(savedRows()).singleElement().satisfies(d -> {
            assertThat(d.getStatus()).isEqualTo("SKIPPED_TEAM_OFF");
            assertThat(d.getUsername()).isEqualTo("-");
            assertThat(d.getTeamId()).isEqualTo(5L);
            assertThat(d.getMonitorType()).isEqualTo("STORM");
            assertThat(d.getTrigger()).isEqualTo("STORM");
            assertThat(d.getDedupeKey()).isEqualTo("storm:9:INITIAL");
        });
    }

    @Test
    @DisplayName("P12: fırtına push'u TÜR kapısı üye ailesinden — hepsi kapalıysa SKIPPED_TYPE_OFF, biri açıksa gider")
    void stormNotice_typeScope_perMemberFamily() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        recipients("N00001");
        scopeOff("TYPE", "http");

        Map<String, Object> allOff = service.enqueueStormNotice(9L, 5L, "INITIAL", "CRITICAL",
                List.of(stormMember(1L, "HTTP_DOWN", null), stormMember(2L, "HTTP_DOWN", null)), "m");
        Map<String, Object> mixed = service.enqueueStormNotice(10L, 5L, "INITIAL", "CRITICAL",
                List.of(stormMember(3L, "HTTP_DOWN", null), stormMember(4L, "PING_DOWN", null)), "m");

        assertThat(allOff.get("reason")).isEqualTo("SKIPPED_TYPE_OFF");
        assertThat(mixed.get("reason")).isNull();
        assertThat(mixed.get("queued")).isEqualTo(1);
    }

    @Test
    @DisplayName("P12: izleme bayrağı (push_disabled) — TÜM üyeler kapalıysa SKIPPED_MONITOR_OFF, biri açıksa gider")
    void stormNotice_monitorFlag_perMember() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        recipients("N00001");
        String off = "{\"push_disabled\":true}";

        Map<String, Object> allOff = service.enqueueStormNotice(9L, 5L, "INITIAL", "CRITICAL",
                List.of(stormMember(1L, "HTTP_DOWN", off), stormMember(2L, "PING_DOWN", off)), "m");
        Map<String, Object> oneOn = service.enqueueStormNotice(10L, 5L, "INITIAL", "CRITICAL",
                List.of(stormMember(3L, "HTTP_DOWN", off), stormMember(4L, "PING_DOWN", null)), "m");

        assertThat(allOff.get("reason")).isEqualTo("SKIPPED_MONITOR_OFF");
        assertThat(oneOn.get("queued")).isEqualTo(1);
    }

    @Test
    @DisplayName("P12: sessiz saat fırtınada da geçerli — eşiğin altı SKIPPED_QUIET_HOURS, KRİTİK geçer (aynı muafiyet)")
    void stormNotice_quietHours_sameLevelExemption() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        recipients("N00001");
        quietAllDay();
        List<AlertEvent> members = List.of(stormMember(1L, "HTTP_DOWN", null));

        Map<String, Object> high = service.enqueueStormNotice(9L, 5L, "INITIAL", "HIGH", members, "m");
        Map<String, Object> critical = service.enqueueStormNotice(10L, 5L, "INITIAL", "CRITICAL", members, "m");

        assertThat(high.get("reason")).isEqualTo("SKIPPED_QUIET_HOURS");
        assertThat(critical.get("queued")).isEqualTo(1);
    }

    @Test
    @DisplayName("P12: günlük tekrar ayarı KAPALIYSA fırtınanın günlük tekrarı da gitmez — SKIPPED_REALERT_OFF; açılış etkilenmez")
    void stormNotice_realertSetting() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        when(appSettings.getBoolean(eq("site.monitor.userpush.realert-enabled"), any(Boolean.class))).thenReturn(false);
        recipients("N00001");
        List<AlertEvent> members = List.of(stormMember(1L, "HTTP_DOWN", null));

        Map<String, Object> realert = service.enqueueStormNotice(9L, 5L, "DAILY_REALERT", "CRITICAL", members, "m");
        Map<String, Object> open = service.enqueueStormNotice(10L, 5L, "INITIAL", "CRITICAL", members, "m");

        assertThat(realert.get("reason")).isEqualTo("SKIPPED_REALERT_OFF");
        assertThat(open.get("queued")).isEqualTo(1);
    }

    @Test
    @DisplayName("P13c: günlük tekrar anahtarı GÜN taşır (kurum saati) — dünkü tekrar bugünküni 'zaten kayıtlı' diye yutmaz")
    void stormNotice_dailyRealertKey_carriesDate() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        recipients("N00001");
        java.time.ZoneId ist = java.time.ZoneId.of("Europe/Istanbul");
        java.time.LocalDate d0 = java.time.LocalDate.now(ist);
        // Bugünden BAŞKA her günlük tekrar anahtarı zaten kayıtlı (dünkü tekrar) — eski günsüz anahtar da.
        when(deliveryRepo.existsByDedupeKeyAndUsername(
                org.mockito.ArgumentMatchers.argThat(k -> k != null && k.startsWith("storm:9:DAILY_REALERT")
                        && !k.endsWith(":" + d0)), anyString())).thenReturn(true);

        Map<String, Object> out = service.enqueueStormNotice(9L, 5L, "DAILY_REALERT", "CRITICAL",
                List.of(stormMember(1L, "HTTP_DOWN", null)), "m");
        java.time.LocalDate d1 = java.time.LocalDate.now(ist);

        assertThat(out.get("queued")).as("günlük tekrar dünkü anahtara takıldı").isEqualTo(1);
        String key = savedRows().get(0).getDedupeKey();
        assertThat(key).isIn("storm:9:DAILY_REALERT:" + d0, "storm:9:DAILY_REALERT:" + d1);
        assertThat(key.length()).as("dedupe_key kolonu 60").isLessThanOrEqualTo(60);
        assertThat(UserPushService.stormDedupeKey(9L, "INITIAL")).isEqualTo("storm:9:INITIAL");
        assertThat(UserPushService.stormDedupeKey(9L, "RESOLVE")).isEqualTo("storm-resolved:9");
    }

    private UserPushDelivery stormSent(String username) {
        UserPushDelivery d = new UserPushDelivery();
        d.setUsername(username); d.setDisplayName(username); d.setStatus("SENT");
        d.setTrigger("STORM"); d.setDedupeKey("storm:9:INITIAL"); d.setTeamId(5L);
        return d;
    }

    @Test
    @DisplayName("P13: fırtına ÇÖZÜMÜ açılışı ALANLARA gider (seviye çözümlemesi yok), saat tavanı ve sessiz saatten muaf")
    void stormResolve_goesToOpenRecipients_capAndQuietExempt() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        quietAllDay();
        when(deliveryRepo.findByDedupeKeyStartingWithAndTeamIdAndStatusOrderByIdAsc("storm:9:", 5L, "SENT"))
                .thenReturn(List.of(stormSent("N00007"), stormSent("N00007"), stormSent("-")));
        when(resolver.resolvePrior(List.of("N00007"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00007", "Yönetici", null)));
        when(deliveryRepo.countRecentForUser(eq("N00007"), anyString())).thenReturn(999L);   // tavanın çok üstü

        Map<String, Object> out = service.enqueueStormNotice(9L, 5L, "RESOLVE", "HIGH",
                List.of(stormMember(1L, "HTTP_DOWN", null)), "3 monitör kurtarıldı");

        assertThat(out.get("queued")).isEqualTo(1);
        verify(resolver, never()).resolve(any(), any());
        assertThat(savedRows()).singleElement().satisfies(d -> {
            assertThat(d.getUsername()).isEqualTo("N00007");
            assertThat(d.getStatus()).isEqualTo("PENDING");
            assertThat(d.getTrigger()).isEqualTo("STORM_RESOLVED");
            assertThat(d.getDedupeKey()).isEqualTo("storm-resolved:9");
        });
    }

    @Test
    @DisplayName("O-3 (D-b6): eski fırtınadan taşınan takım fırtınasının çözümü, açılışı ESKİ fırtınayla alanlara gider — SKIPPED_NO_PRIOR değil")
    void stormResolve_countsLegacyStormOpenRecipients() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        when(deliveryRepo.findByDedupeKeyStartingWithAndTeamIdAndStatusOrderByIdAsc("storm:12:", 5L, "SENT"))
                .thenReturn(List.of());                                                // yeni fırtınanın kendi açılışı YOK (sessiz taşıma)
        when(deliveryRepo.findByDedupeKeyStartingWithAndTeamIdAndStatusOrderByIdAsc("storm:9:", 5L, "SENT"))
                .thenReturn(List.of(stormSent("N00007")));                             // açılış eski fırtınayla gitti
        when(resolver.resolvePrior(List.of("N00007"))).thenReturn(List.of(
                new UserPushRecipientResolver.Recipient("N00007", "Yönetici", null)));

        Map<String, Object> out = service.enqueueStormNotice(12L, 9L, 5L, "RESOLVE", "HIGH",
                List.of(stormMember(1L, "HTTP_DOWN", null)), "3 monitör kurtarıldı");

        assertThat(out.get("queued")).isEqualTo(1);
        assertThat(savedRows()).singleElement().satisfies(d -> {
            assertThat(d.getUsername()).isEqualTo("N00007");
            assertThat(d.getDedupeKey()).isEqualTo("storm-resolved:12");
        });
    }

    @Test
    @DisplayName("P13: açılışı kimseye gitmemiş fırtınanın çözümü de gitmez — SKIPPED_NO_PRIOR (simetri kuralı)")
    void stormResolve_withoutPriorSent_isSkipped() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());   // yalnız yazılanı sına
        recipients("N00001");

        Map<String, Object> out = service.enqueueStormNotice(9L, 5L, "RESOLVE", "CRITICAL",
                List.of(stormMember(1L, "HTTP_DOWN", null)), "m");

        assertThat(out.get("reason")).isEqualTo("SKIPPED_NO_PRIOR");
        verify(resolver, never()).resolve(any(), any());
        assertThat(savedRows()).singleElement().extracting(UserPushDelivery::getStatus).isEqualTo("SKIPPED_NO_PRIOR");
    }

    /**
     * 2026-09-30 (prod olayı): fırtınaya devredilen alarmın açılış kararı — bireysel hat hiç koşmaz, çağıran
     * SKIPPED_STORM satırını yazdırır. Satır OPEN fazı sistem satırıdır (olay başına 1x); ikinci çağrı tekrar yazmaz;
     * kanal global kapalıyken hiç yazılmaz (hattın kalanıyla aynı kural).
     */
    @Test
    @DisplayName("recordSuppressed: OPEN fazında SKIPPED_STORM sistem satırı, olay başına bir kez; kanal kapalıysa satır yok")
    void recordSuppressed_writesOneSystemRow() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());
        AlertEvent e = stormMember(414L, "SCRIPTED_FAIL", null);

        service.recordSuppressed(e, "SKIPPED_STORM");
        assertThat(savedRows()).singleElement().satisfies(d -> {
            assertThat(d.getStatus()).isEqualTo("SKIPPED_STORM");
            assertThat(d.getTrigger()).isEqualTo("OPEN");
            assertThat(d.getDedupeKey()).isEqualTo("OPEN");
            assertThat(d.getUsername()).isEqualTo("-");
            assertThat(d.getAlertEventId()).isEqualTo(414L);
        });

        when(deliveryRepo.existsByAlertEventIdAndDedupeKeyAndUsername(414L, "OPEN", "-")).thenReturn(true);
        service.recordSuppressed(e, "SKIPPED_STORM");
        assertThat(savedRows()).hasSize(1);

        when(appSettings.getBoolean(eq("site.monitor.userpush.enabled"), any(Boolean.class))).thenReturn(false);
        service.recordSuppressed(stormMember(415L, "SCRIPTED_FAIL", null), "SKIPPED_STORM");
        assertThat(savedRows()).hasSize(1);
    }

    // ── Çok pod (2026-10-21): batch başına kira tazeleme (MP-05), olaysız satırın tekil eklemesi (MP-17) ──────────

    private UserPushDelivery leased(long id, String lease) {
        UserPushDelivery d = new UserPushDelivery();
        d.setId(id);
        d.setStatus("PENDING");
        d.setUsername("N" + id);
        d.setNextAttemptAt(lease);
        store.add(d);
        return d;
    }

    @Test
    @DisplayName("MP-05: kira tazeleme — başka pod'un kiraladığı satır gönderilmez, yalnız hâlâ bu turun kirasındaki satırlar tazelenip döner")
    void renewForSend_keepsOnlyRowsStillMine() {
        UserPushDelivery mine = leased(71L, "2026-10-21T06:02:00.000000001");
        UserPushDelivery taken = leased(72L, "2026-10-21T06:02:00.000000001");
        taken.setNextAttemptAt("2026-10-21T06:03:00.999999999");   // kira dolunca başka pod aldı (kendi kirası)
        UserPushDelivery batchView = new UserPushDelivery();       // bu pod'un bellekteki (bayat) kopyası
        batchView.setId(72L);
        batchView.setStatus("PENDING");
        batchView.setNextAttemptAt("2026-10-21T06:02:00.000000001");

        List<UserPushDelivery> out = service.renewForSend(List.of(mine, batchView));

        assertThat(out).extracting(UserPushDelivery::getId).containsExactly(71L);
        assertThat(mine.getNextAttemptAt()).as("yeni kira").isNotEqualTo("2026-10-21T06:02:00.000000001").contains(".");
        assertThat(taken.getNextAttemptAt()).as("başka pod'un kirasına dokunulmaz").isEqualTo("2026-10-21T06:03:00.999999999");
        // 2026-10-23 (çok pod R2b): sitemonitor_push_lease_renew_failed{reason="lost"} sayacı
        assertThat(service.leaseRenewFailures()).containsEntry("lost", 1L).containsEntry("error", 0L);
    }

    @Test
    @DisplayName("MP-05: kira tazeleme sorgusu düşerse batch GÖNDERİLMEZ; kimliksiz (kiralanmamış) satır olduğu gibi geçer")
    void renewForSend_failureSendsNothing_idlessPassesThrough() {
        UserPushDelivery mine = leased(73L, "2026-10-21T06:02:00.000000001");
        UserPushDelivery idless = new UserPushDelivery();
        idless.setStatus("PENDING");
        doThrow(new RuntimeException("db kapalı")).when(deliveryRepo).renewLease(any(), anyString(), anyString());

        assertThat(service.renewForSend(List.of(mine, idless))).containsExactly(idless);
        assertThat(service.leaseRenewFailures()).containsEntry("error", 1L).containsEntry("lost", 0L);
    }

    @Test
    @DisplayName("MP-05: kira başka pod'a geçmiş satır — drainOutbox o satırı POST ETMEZ")
    void drain_skipsRowWhoseLeaseWasTaken() throws Exception {
        startServer();
        UserPushDelivery row = pendingRow(74L);
        // Tur kiralar; gönderimden hemen önce başka pod kira dolup satırı kendi kirasıyla almış olsun
        doAnswer(inv -> {
            row.setNextAttemptAt("9999-12-31T23:59:59.000000000");   // diğer pod'un kirası
            return 0;
        }).when(deliveryRepo).renewLease(any(), anyString(), anyString());
        try {
            service.drainOutbox();
            assertThat(receivedBodies).as("kirası elinden alınan satır gönderilmez").isEmpty();
            assertThat(row.getStatus()).isEqualTo("PENDING");
        } finally {
            service.shutdown();
        }
    }

    @Test
    @DisplayName("MP-17: olaysız satır tekil ihlale çarparsa (iki pod aynı anda yazdı) 'zaten var' sayılır — sayılır, kuyruğa ikinci kez girmez, istisna sızmaz")
    void eventlessDuplicate_isSkipped() {
        when(deliveryRepo.findDuePending(anyString(), any())).thenReturn(List.of());
        recipients("N00001", "N00002");
        doAnswer(inv -> {
            UserPushDelivery d = inv.getArgument(0);
            if ("N00002".equals(d.getUsername())) {
                throw new org.springframework.dao.DataIntegrityViolationException("ux_push_eventless_key_user");
            }
            store.add(d);
            return d;
        }).when(deliveryRepo).save(any());

        Map<String, Object> out = service.enqueueTeamNotice(5L, "WEAK_ALGO", "CRITICAL", "a.example.com", "m", "k-dup");

        assertThat(out.get("queued")).isEqualTo(1);
        assertThat(out.get("skipped")).isEqualTo(1);
        assertThat(service.insertEventless(new UserPushDelivery() {{ setUsername("N00002"); setDedupeKey("k"); }})).isFalse();
    }

    @Test
    @DisplayName("iletim önizlemesi: hiç etkin iletim yokken (anyLive=false, yalnız bellek) olay / envanter YENİDEN okunmaz — bugünkü gibi")
    void preview_noLiveForwards_noExtraQuery() {
        AlertEvent e = event(1L, "HIGH", "EXPIRY");
        when(alertEventRepo.findById(1L)).thenReturn(Optional.of(e));
        when(deliveryRepo.existsByAlertEventIdAndStatus(1L, "SKIPPED_MONITOR_OFF")).thenReturn(false);
        recipients("N00001");
        var baseline = service.preview(1L, 5L, List.of());
        int reads = org.mockito.Mockito.mockingDetails(alertEventRepo).getInvocations().size();

        com.sitemonitor.repository.CertificateInventoryRepository inv = org.mockito.Mockito.mock(
                com.sitemonitor.repository.CertificateInventoryRepository.class);
        service.setForwardInventoryRepo(inv);
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        service.setForwardRouting(new com.sitemonitor.service.forward.AlertForwardRouting() {
            @Override public boolean anyLive() { return false; }
            @Override public boolean anyFor(java.util.Collection<Long> owners) { asked.incrementAndGet(); return false; }
            @Override public List<com.sitemonitor.service.forward.ForwardTarget> targetsFor(AlertRef ref) {
                throw new AssertionError("çağrılmamalı");
            }
        });
        var p = service.preview(1L, 5L, List.of());
        assertThat(p).isEqualTo(baseline);
        assertThat(org.mockito.Mockito.mockingDetails(alertEventRepo).getInvocations().size() - reads)
                .as("önizleme yalnız takım satırları için okudu (iletim için ek okuma yok)").isEqualTo(reads);
        org.mockito.Mockito.verifyNoInteractions(inv);
        assertThat(asked.get()).isZero();
    }

    // ── Zaman aşımı ayarı sunucuda sınırlı (2026-12-25 inceleme) ─────────────────────────────

    @Test
    @DisplayName("2026-12-25: zaman aşımı ayarı 0 / eksi kaydedilse de push GİDER (varsayılana döner) — "
            + "Duration.ofSeconds(0) HttpRequest.timeout'ta istisna atıp kurumun tüm push'larını durduruyordu")
    void zeroOrNegativeTimeout_pushStillGoes() throws Exception {
        startServer();
        when(appSettings.getInt(eq("site.monitor.userpush.timeout-connect-seconds"), any(Integer.class))).thenReturn(0);
        when(appSettings.getInt(eq("site.monitor.userpush.timeout-total-seconds"), any(Integer.class))).thenReturn(-5);

        UserPushService.DirectResult r = service.sendDirect("N00001", "Başlık", "mesaj");

        assertThat(r.ok()).as("hata: %s", r.error()).isTrue();
        assertThat(receivedBodies).hasSize(1);
    }

    @Test
    @DisplayName("2026-12-25: zaman aşımı sınırı — geçersiz → varsayılan, üst sınırın üstü → üst sınır (formla aynı 30 / 60)")
    void timeoutClampRule() {
        assertThat(UserPushService.clampTimeout(0, 3, UserPushService.MAX_CONNECT_TIMEOUT_SEC)).isEqualTo(3);
        assertThat(UserPushService.clampTimeout(-1, 5, UserPushService.MAX_TOTAL_TIMEOUT_SEC)).isEqualTo(5);
        assertThat(UserPushService.clampTimeout(7, 3, UserPushService.MAX_CONNECT_TIMEOUT_SEC)).isEqualTo(7);
        assertThat(UserPushService.clampTimeout(86_400, 3, UserPushService.MAX_CONNECT_TIMEOUT_SEC)).isEqualTo(30);
        assertThat(UserPushService.clampTimeout(86_400, 5, UserPushService.MAX_TOTAL_TIMEOUT_SEC)).isEqualTo(60);
    }
}
