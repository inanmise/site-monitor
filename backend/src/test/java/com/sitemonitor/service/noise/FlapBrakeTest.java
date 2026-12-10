package com.sitemonitor.service.noise;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EscalationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Titreşim freni (İ2 §14): karar veritabanındaki açılış sayımından; kapalıyken sorgu yok; kapanış bekletmesi koşullu damgayla. */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class FlapBrakeTest {

    @Autowired AlertEventRepository alerts;
    @Autowired JdbcTemplate jdbc;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private final AppSettingsService settings = mock(AppSettingsService.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-03T10:00:00Z"));
    private boolean on = true;
    private int stable = 15;

    /** Paylaşılan test bağlamı (aynı @DataJpaTest yapılandırması): sonraki sınıflara satır bırakılmaz. */
    @AfterEach
    void cleanUp() {
        alerts.deleteAll();
    }

    @BeforeEach
    void setUp() {
        alerts.deleteAll();
        on = true;
        stable = 15;
        now.set(Instant.parse("2026-12-03T10:00:00Z"));
        when(settings.getBoolean(anyString(), anyBoolean())).thenAnswer(i ->
                AlertNoiseSettings.KEY_FLAP_ENABLED.equals(i.getArgument(0)) ? on : (Object) i.getArgument(1));
        when(settings.getInt(anyString(), anyInt())).thenAnswer(i ->
                AlertNoiseSettings.KEY_FLAP_STABLE_MIN.equals(i.getArgument(0)) ? stable : (Object) i.getArgument(1));
        when(settings.getString(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
    }

    private FlapBrake brake() {
        FlapBrake b = new FlapBrake(alerts, settings);
        b.setClock(now::get);
        return b;
    }

    private AlertEvent open(String type, int minutesAgo, String brakeMark) {
        AlertEvent e = new AlertEvent();
        e.setDomain("db.example.com:5432");
        e.setAlertType(type);
        e.setAlertLevel("HIGH");
        e.setMessage("down");
        e.setCreatedAt(ISO.format(now.get().minusSeconds(minutesAgo * 60L)));
        e.setResolved(minutesAgo > 0);
        e = alerts.save(e);
        if (brakeMark != null) alerts.setFlapBrake(e.getId(), brakeMark);
        return alerts.findById(e.getId()).orElseThrow();
    }

    @Test
    @DisplayName("kapalı: karar NONE ve depoya HİÇ dokunulmaz")
    void offNoQuery() {
        on = false;
        AlertEventRepository repo = mock(AlertEventRepository.class);
        FlapBrake b = new FlapBrake(repo, settings);
        AlertEvent e = new AlertEvent();
        e.setId(1L);
        e.setDomain("x");
        e.setAlertType("PORT_DOWN");
        e.setFlapBrake("SUPPRESSED");
        assertThat(b.decide(e).decision()).isEqualTo(FlapBrake.Decision.NONE);
        assertThat(b.holdClose(e)).isFalse();
        verifyNoInteractions(repo);
    }

    @Test
    @DisplayName("eşik: 4. açılış NOTICE (pencerede frenli yok), sonraki SUPPRESSED; pencere dışı açılış sayılmaz")
    void thresholdNoticeThenSuppressed() {
        open("PORT_DOWN", 300, null);                 // pencere (2 sa) DIŞI
        open("PORT_DOWN", 100, null);
        open("PORT_DOWN", 60, null);
        AlertEvent third = open("PORT_DOWN", 0, null);
        assertThat(brake().decide(third).decision()).isEqualTo(FlapBrake.Decision.NONE);   // 3 açılış < 4

        open("PORT_DOWN", 30, null);
        AlertEvent fourth = open("PORT_DOWN", 0, null);
        FlapBrake.Verdict v = brake().decide(fourth);
        assertThat(v.decision()).isEqualTo(FlapBrake.Decision.NOTICE);
        assertThat(v.openings()).isGreaterThanOrEqualTo(4);
        brake().record(fourth, v.decision());
        assertThat(alerts.findById(fourth.getId()).orElseThrow().getFlapBrake()).isEqualTo("NOTICE");

        AlertEvent fifth = open("PORT_DOWN", 0, null);
        assertThat(brake().decide(fifth).decision()).isEqualTo(FlapBrake.Decision.SUPPRESSED);
        assertThat(FlapBrake.suppressedStatus(brake().decide(fifth))).startsWith("SKIPPED: titreşim freni");
    }

    @Test
    @DisplayName("başka tür / başka alan adı sayılmaz; değişiklik alarmları hiç frenlenmez")
    void keyIsolationAndExempt() {
        for (int i = 1; i <= 5; i++) open("PING_DOWN", i * 5, null);
        AlertEvent port = open("PORT_DOWN", 0, null);
        assertThat(brake().decide(port).decision()).isEqualTo(FlapBrake.Decision.NONE);
        for (int i = 1; i <= 5; i++) open(EscalationService.TYPE_DNS_CHANGED, i * 5, "SUPPRESSED");
        AlertEvent dns = open(EscalationService.TYPE_DNS_CHANGED, 0, null);
        assertThat(brake().decide(dns).decision()).isEqualTo(FlapBrake.Decision.NONE);
    }

    @Test
    @DisplayName("kapanış bekletmesi: ilk sağlıklı damga, süre dolana dek bekler, DOWN damgayı sıfırlar, frensiz alarm beklemez")
    void holdClose() {
        AlertEvent e = open("PORT_DOWN", 0, "SUPPRESSED");
        e.setResolved(false);
        FlapBrake b = brake();
        assertThat(b.holdClose(e)).isTrue();                          // damga yazıldı, bekler
        String since = alerts.findById(e.getId()).orElseThrow().getFlapHealthySince();
        assertThat(since).isNotNull();
        now.set(now.get().plusSeconds(10 * 60));
        assertThat(b.holdClose(e)).isTrue();                          // 10 dk < 15 dk
        b.noteDown(e);                                                // kesinti → baştan
        assertThat(alerts.findById(e.getId()).orElseThrow().getFlapHealthySince()).isNull();
        assertThat(b.holdClose(e)).isTrue();                          // yeni damga
        now.set(now.get().plusSeconds(16 * 60));
        assertThat(b.holdClose(e)).isFalse();                         // süre doldu → kapanır

        AlertEvent plain = open("PORT_DOWN", 0, null);
        assertThat(b.holdClose(plain)).isFalse();
        stable = 0;
        AlertEvent again = open("PORT_DOWN", 0, "SUPPRESSED");
        assertThat(b.holdClose(again)).isFalse();                     // 0 = beklemesiz
    }

    @Test
    @DisplayName("kapanış damgası koşullu: iki pod aynı anda yazarsa ilk kazanır")
    void markIsConditional() {
        AlertEvent e = open("PORT_DOWN", 0, "SUPPRESSED");
        assertThat(alerts.markFlapHealthySince(e.getId(), "2026-12-03T10:00:00")).isEqualTo(1);
        assertThat(alerts.markFlapHealthySince(e.getId(), "2026-12-03T10:05:00")).isZero();
        assertThat(jdbc.queryForObject("SELECT flap_healthy_since FROM alert_events WHERE id = ?", String.class, e.getId()))
                .isEqualTo("2026-12-03T10:00:00");
    }
}
