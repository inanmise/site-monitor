package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.service.MaintenanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Nöbet rutini bakım koşulları — GERÇEK depo sorgusu (H2) ile pencere seçimi (inceleme 2026-12-24 #2): aralığa değebilecek
 * pencereler en yeni önce okunur, eski pencereler yenisini tavanın dışına itemez; pencere ya da oluşum tavanı aşılırsa karar
 * BİLİNMİYOR ({@code U}), asla kesin "hayır".
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnCallRoutineMaintenanceConditionH2Test {

    static final long TEAM = 7L;
    static final LocalDate MON = LocalDate.parse("2026-11-30");
    static final LocalDate TUE = LocalDate.parse("2026-12-01");
    static final LocalDate WED = LocalDate.parse("2026-12-02");

    @Autowired MaintenanceWindowRepository repo;

    @AfterEach
    void clean() {
        repo.deleteAll();
    }

    OnCallRoutineConditions.LazyFacts facts() {
        OnCallRoutineConditions c = new OnCallRoutineConditions();
        c.windows = repo;
        c.maintenance = new MaintenanceService(repo);
        c.cacheTtlMs = 0;
        return c.forTeam(TEAM, OnCallRoutineSettings.defaults(), Set.of());
    }

    static MaintenanceWindow window(Long team, String startUtc, int minutes, String recurrence) {
        MaintenanceWindow w = new MaintenanceWindow();
        w.setName("Bakım " + startUtc);
        w.setTeamId(team);
        w.setAllMonitors(team == null);
        w.setStartAt(startUtc);
        w.setDurationMinutes(minutes);
        w.setRecurrence(recurrence);
        w.setActive(true);
        return w;
    }

    @Test
    @DisplayName("çok sayıda eski tek seferlik pencere yeni bakımı gizlemez: aralığa değmeyenler okunmaz, yeni pencere bulunur")
    void oldOneOffWindowsDoNotHideTheNewOne() {
        List<MaintenanceWindow> old = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            old.add(window(TEAM, LocalDate.parse("2025-01-01").plusDays(i).toString() + "T07:00:00", 60, "NONE"));
        }
        repo.saveAll(old);
        repo.save(window(TEAM, "2026-12-01T07:00:00", 60, "NONE"));     // Salı 10:00 İstanbul
        OnCallRoutineConditions.LazyFacts f = facts();
        assertThat(f.state("MAINTENANCE_DAY", TUE)).isEqualTo("Y");
        assertThat(f.state("AFTER_MAINTENANCE", WED)).isEqualTo("Y");
        assertThat(f.state("MAINTENANCE_DAY", WED)).isEqualTo("N");
        // başka takımın ve duraklatılmış pencere sayılmaz; sahipsiz "tüm izlemeler" sayılır
        repo.deleteAll();
        repo.save(window(99L, "2026-12-01T07:00:00", 60, "NONE"));
        MaintenanceWindow paused = window(TEAM, "2026-12-01T08:00:00", 60, "NONE");
        paused.setActive(false);
        repo.save(paused);
        assertThat(facts().state("MAINTENANCE_DAY", TUE)).isEqualTo("N");
        repo.save(window(null, "2026-12-01T09:00:00", 60, "NONE"));
        assertThat(facts().state("MAINTENANCE_DAY", TUE)).isEqualTo("Y");
    }

    @Test
    @DisplayName("aralığa değen pencere tavanı aşılırsa karar bilinmiyor (U), asla N")
    void windowCapIsUnknown() {
        List<MaintenanceWindow> many = new ArrayList<>();
        for (int i = 0; i <= OnCallRoutineConditions.WINDOWS_MAX; i++) {
            many.add(window(TEAM, "2026-11-01T22:00:00", 30, "DAILY"));
        }
        repo.saveAll(many);
        OnCallRoutineConditions.LazyFacts f = facts();
        assertThat(f.state("MAINTENANCE_DAY", TUE)).isEqualTo("U");
        assertThat(f.state("AFTER_MAINTENANCE", TUE)).isEqualTo("U");
    }

    @Test
    @DisplayName("oluşum tavanı aşılırsa karar bilinmiyor (U); tavanın altındaki gün kesin karar verir")
    void occurrenceCapIsUnknown() {
        // 150 günlük pencere: Pazartesi için önceki iş günü Cuma → 3 günlük aralık ≈ 450 oluşum (> 200) → U;
        // Pazartesi'nin kendisi ≈ 150 oluşum (≤ 200) → Y
        List<MaintenanceWindow> daily = new ArrayList<>();
        for (int i = 0; i < 150; i++) daily.add(window(TEAM, "2026-11-01T10:00:00", 30, "DAILY"));
        repo.saveAll(daily);
        OnCallRoutineConditions.LazyFacts f = facts();
        assertThat(f.state("AFTER_MAINTENANCE", MON)).isEqualTo("U");
        assertThat(f.state("MAINTENANCE_DAY", MON)).isEqualTo("Y");
    }
}
