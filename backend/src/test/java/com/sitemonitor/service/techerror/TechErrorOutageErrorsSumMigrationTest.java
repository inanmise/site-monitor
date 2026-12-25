package com.sitemonitor.service.techerror;

import com.sitemonitor.model.Team;
import com.sitemonitor.model.TechErrorChannel;
import com.sitemonitor.model.TechErrorReport;
import com.sitemonitor.model.TechErrorTeamTemplate;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.repository.TechErrorChannelRepository;
import com.sitemonitor.repository.TechErrorReportEventRepository;
import com.sitemonitor.repository.TechErrorReportRepository;
import com.sitemonitor.repository.TechErrorTeamTemplateRepository;
import com.sitemonitor.repository.TechErrorTemplateVersionRepository;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.techerror.TechErrorTemplate.Calc;
import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Section;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Values;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kesinti adedi toplamı göçü (2026-12-25; kullanıcı isteği: "kesinti kaynaklı teknik hata adedi anormal artış gösteren
 * hatalar üzerinden otomatik olarak beslenmeli"): {@code outage-errors} alanı hâlâ birebir varsayılansa ve şablon kesinti
 * sorusunu soruyorsa alana {@code issue_sum} hesabı eklenir — kanal şablonları ve takım şablon kütüphanesi; ekibin değiştirdiği
 * alan ve kesinti sorusu sormayan şablon dokunulmaz; tekrar uygulanmaz; iş kesinti cümlesi göçünü bekler.
 */
class TechErrorOutageErrorsSumMigrationTest {

    static Template oldDefault(String lang) {
        return TechErrorTestTemplates.beforeOutageErrorsSum(lang);
    }

    static Template mapFields(Template t, java.util.function.UnaryOperator<Field> fn) {
        return TechErrorOutageSentenceMigrationTest.mapFields(t, fn);
    }

    static Template withIssueOptions(Template t, TechErrorTemplate.IssueOptions o) {
        List<Section> secs = new ArrayList<>();
        for (Section s : t.sections()) secs.add("issues".equals(s.kind()) ? s.withOptions(o) : s);
        return new Template(t.lang(), t.title(), List.copyOf(secs));
    }

    static Field outageErrors(Template t) {
        for (Field f : t.allFields()) if ("outage-errors".equals(f.id())) return f;
        return null;
    }

    @Test
    @DisplayName("kehanet: göçün eski alanı = bugünkü varsayılanın hesapsız hâli (TR / EN etiket birebir, sayı, had-outage'a bağlı)")
    void oldFieldPinned() {
        for (String lang : List.of("tr", "en")) {
            Field old = outageErrors(oldDefault(lang));
            assertThat(TechErrorOutageErrorsSumMigration.isOldDefault(old)).as(lang).isTrue();
            assertThat(old.label()).isEqualTo("en".equals(lang) ? TechErrorOutageErrorsSumMigration.OLD_LABEL_EN
                    : TechErrorOutageErrorsSumMigration.OLD_LABEL_TR);
            Field today = outageErrors(TechErrorTemplate.defaults(lang));
            assertThat(today.calc()).isNotNull();
            assertThat(today.calc().kind()).isEqualTo(TechErrorTemplate.ISSUE_SUM);
            assertThat(today.withCalc(null)).isEqualTo(old);
        }
    }

    @Test
    @DisplayName("eski varsayılan (TR / EN) bugünkü varsayılanın BAYT BAYT aynısına döner; katı doğrulamadan geçer; tekrar uygulanmaz; bugünkü varsayılanda iş yok")
    void oldDefaultBecomesToday() {
        for (String lang : List.of("tr", "en")) {
            Template m = TechErrorOutageErrorsSumMigration.migrate(oldDefault(lang)).orElseThrow();
            assertThat(TechErrorTemplate.toJson(m)).as(lang).isEqualTo(TechErrorTemplate.toJson(TechErrorTemplate.defaults(lang)));
            TechErrorTemplate.normalize(TechErrorTemplate.toMap(m));
            assertThat(TechErrorOutageErrorsSumMigration.migrate(m)).as(lang + " ikinci kez").isEmpty();
            assertThat(TechErrorOutageErrorsSumMigration.migrate(TechErrorTemplate.defaults(lang))).as(lang + " bugünkü").isEmpty();
        }
    }

    @Test
    @DisplayName("zincir: 2026-10-17 düzeni → anomali soruları → kesinti cümlesi → kesinti adedi toplamı = bugünkü varsayılan (TR / EN, bayt bayt); son halka yalnız hesabı ekler")
    void fullChainEndsAtToday() {
        for (String lang : List.of("tr", "en")) {
            Template start = TechErrorTestTemplates.withoutOutageLine(TechErrorTestTemplates.beforeAnomaly(lang));
            assertThat(outageErrors(start).calc()).isNull();
            Template anomaly = TechErrorAnomalyFieldsMigration.migrate(start).orElseThrow();
            Template outaged = TechErrorOutageSentenceMigration.migrate(anomaly).orElseThrow();
            assertThat(outageErrors(outaged).calc()).as(lang + " önceki halkalar hesap eklemez").isNull();
            Template summed = TechErrorOutageErrorsSumMigration.migrate(outaged).orElseThrow();
            assertThat(TechErrorTemplate.toJson(summed)).as(lang).isEqualTo(TechErrorTemplate.toJson(TechErrorTemplate.defaults(lang)));
            assertThat(TechErrorTemplate.toJson(TechErrorTestTemplates.withoutOutageErrorsSum(summed)))
                    .isEqualTo(TechErrorTemplate.toJson(outaged));
        }
    }

    @Test
    @DisplayName("dokunulmaz: etiket / açıklama / tür / bağlı soru / hedef değişmiş alan, alanı zaten hesaplanan, kesinti sorusu sormayan (soru kapalı, eski düzen, anomali bölümü yok), alanı olmayan şablon")
    void changedTemplatesAreLeftAlone() {
        Template old = oldDefault("tr");
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old,
                f -> "outage-errors".equals(f.id()) ? new Field(f.id(), "Bizim adet", f.type(), null, f.skipIfNo(), null) : f))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old,
                f -> "outage-errors".equals(f.id()) ? f.withHint("Kesinti raporundan") : f))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old,
                f -> "outage-errors".equals(f.id()) ? new Field(f.id(), f.label(), "text", null, f.skipIfNo(), null) : f))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old,
                f -> "outage-errors".equals(f.id()) ? new Field(f.id(), f.label(), f.type(), null, null, null) : f))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old,
                f -> "outage-errors".equals(f.id()) ? new Field(f.id(), f.label(), f.type(), null, f.skipIfNo(), null, null, "lower") : f))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old,
                f -> "outage-errors".equals(f.id()) ? f.withCalc(Calc.increase("total-tx")) : f))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(mapFields(old, f -> "outage-errors".equals(f.id()) ? null : f))).isEmpty();
        // Kesinti sorusu kapalı / anomali soruları hiç ayarlanmamış (eski düzen) / anomali bölümü yok
        TechErrorTemplate.IssueOptions on = old.sections().stream().filter(s -> "issues".equals(s.kind())).findFirst()
                .orElseThrow().opts();
        TechErrorTemplate.IssueOptions noOutage = new TechErrorTemplate.IssueOptions(on.askTime(), on.timeLabel(), false, null, null,
                on.askImpact(), on.impactLabel(), on.noImpactDisplay(), on.allowImages(), on.ratioOf());
        assertThat(TechErrorOutageErrorsSumMigration.migrate(withIssueOptions(old, noOutage))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(withIssueOptions(old, null))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(new Template(old.lang(), old.title(),
                old.sections().stream().filter(s -> !"issues".equals(s.kind())).toList()))).isEmpty();
        assertThat(TechErrorOutageErrorsSumMigration.migrate(null)).isEmpty();
    }

    @Test
    @DisplayName("göçen şablonda değer konulardan gelir: eski raporun elle girilen adedi taşınan şablonla kesinti kaynaklı konuların toplamına döner")
    void migratedTemplateSumsTopics() {
        Template m = TechErrorOutageErrorsSumMigration.migrate(oldDefault("tr")).orElseThrow();
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("fields", Map.of("total-tx", 1_000_000, "error-count", 10_000, "had-outage", true, "outage-errors", 999));
        raw.put("issues", Map.of("issues", List.of(
                Map.of("id", "k1", "topic", "Giriş", "errors", 1_200, "outage", true, "outage_id", "INC-1"),
                Map.of("id", "k2", "topic", "Ödeme", "errors", 300, "outage", true, "outage_id", "INC-2"),
                Map.of("id", "k3", "topic", "Kart", "errors", 5_000, "outage", false))));
        Values v = TechErrorCalc.apply(m, TechErrorValues.fromStored(json(raw), m), null);
        assertThat(v.fields().get("outage-errors")).isEqualTo(1_500L);
        assertThat(v.fields().get("outage-share")).isEqualTo(15L);
    }

    private static String json(Object o) {
        try {
            return TechErrorTemplate.JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("iş: zincir — kesinti cümlesi göçünün nişanı yokken (önceki nişanlar olsa da) koşmaz; varsa kendi kilidi altında koşar")
    void waitsForOutageSentenceMigration() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(inv -> 0);
        SchedulerService scheduler = mock(SchedulerService.class);
        @SuppressWarnings("unchecked") ObjectProvider<SchedulerService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(scheduler);
        TechErrorOutageErrorsSumMigration job = new TechErrorOutageErrorsSumMigration(mock(TechErrorChannelRepository.class),
                mock(TechErrorReportService.class), mock(TechErrorTeamTemplateRepository.class), jdbc, provider);
        job.run();
        verify(scheduler, never()).callWithSchedulerLock(anyString(), any(Supplier.class));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class)))
                .thenAnswer(inv -> TechErrorAnomalyFieldsMigration.KEY.equals(inv.getArgument(2)) ? 1 : 0);
        job.run();
        verify(scheduler, never()).callWithSchedulerLock(anyString(), any(Supplier.class));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class)))
                .thenAnswer(inv -> TechErrorAnomalyFieldsMigration.KEY.equals(inv.getArgument(2))
                        || TechErrorOutageSentenceMigration.KEY.equals(inv.getArgument(2)) ? 1 : 0);
        when(scheduler.callWithSchedulerLock(anyString(), any(Supplier.class))).thenReturn(Optional.of(0));
        job.run();
        verify(scheduler).callWithSchedulerLock(eq(TechErrorOutageErrorsSumMigration.LOCK), any(Supplier.class));
    }

    @Test
    @DisplayName("iş: 24 başarısız denemeden sonra bu pod bırakır (nişan yazılmaz)")
    void givesUpAfterMaxAttempts() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class)))
                .thenAnswer(inv -> TechErrorOutageSentenceMigration.KEY.equals(inv.getArgument(2)) ? 1 : 0);
        SchedulerService scheduler = mock(SchedulerService.class);
        when(scheduler.callWithSchedulerLock(anyString(), any(Supplier.class))).thenThrow(new IllegalStateException("db"));
        @SuppressWarnings("unchecked") ObjectProvider<SchedulerService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(scheduler);
        TechErrorOutageErrorsSumMigration job = new TechErrorOutageErrorsSumMigration(mock(TechErrorChannelRepository.class),
                mock(TechErrorReportService.class), mock(TechErrorTeamTemplateRepository.class), jdbc, provider);
        for (int i = 0; i < TechErrorOutageErrorsSumMigration.MAX_ATTEMPTS + 5; i++) job.run();
        verify(scheduler, org.mockito.Mockito.times(TechErrorOutageErrorsSumMigration.MAX_ATTEMPTS))
                .callWithSchedulerLock(anyString(), any(Supplier.class));
    }

    /** H2'de gerçek SQL: kanallar + kütüphane, nişan, sürüm geçmişi, açılmış rapor. */
    @Nested
    @DataJpaTest
    @Import({TechErrorReportService.class, TechErrorHistoryService.class, TechErrorTeamTemplateService.class,
            TechErrorOutageErrorsSumMigration.class})
    @TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    class Job {
        @Autowired TechErrorReportService service;
        @Autowired TechErrorOutageErrorsSumMigration migration;
        @Autowired TechErrorTeamTemplateService library;
        @Autowired TechErrorTeamTemplateRepository libraryRepo;
        @Autowired TechErrorChannelRepository channels;
        @Autowired TechErrorReportRepository reports;
        @Autowired TechErrorReportEventRepository events;
        @Autowired TechErrorTemplateVersionRepository versions;
        @Autowired TeamRepository teams;
        @Autowired JdbcTemplate jdbc;

        Long teamA;

        @BeforeEach
        void clean() {
            libraryRepo.deleteAll();
            events.deleteAll();
            versions.deleteAll();
            reports.deleteAll();
            channels.deleteAll();
            teams.deleteAll();
            Team t = new Team();
            t.setName("Dijital Kanallar");
            t.setActive(true);
            teamA = teams.save(t).getId();
            jdbc.execute(com.sitemonitor.service.StandaloneMonitorDeletionBackfill.MARKERS_DDL);
            jdbc.update("DELETE FROM schema_patch_markers WHERE patch_key = ?", TechErrorOutageErrorsSumMigration.KEY);
            service.useClock(Clock.fixed(Instant.parse("2026-12-25T09:00:00Z"), ZoneOffset.UTC));
        }

        @Test
        @DisplayName("iş: eski varsayılanlı kanallar (TR / EN) ve kütüphane kaydı güncellenir (sürüm +1, 'SiteMonitor'), değiştirilmiş / bugünkü şablon dokunulmaz; açılmış rapor kopyasını korur, 'son hâli uygula' elle girilen adedi yeniden hesaplanan sayar; nişan sonrası koşmaz")
        void migratesOnce() {
            TechErrorChannel a = service.createChannel(teamA, "Mobil", null, oldDefault("tr"), 7L);
            TechErrorChannel b = service.createChannel(teamA, "POS", null, oldDefault("en"), 7L);
            TechErrorChannel fresh = service.createChannel(teamA, "ATM", null, TechErrorTemplate.defaults("tr"), 7L);
            Template custom = TechErrorTemplate.normalize(TechErrorTemplate.toMap(mapFields(oldDefault("tr"),
                    f -> "outage-errors".equals(f.id()) ? f.withHint("Kesinti raporundan elle") : f)));
            TechErrorChannel mine = service.createChannel(teamA, "Kurumsal", null, custom, 7L);
            TechErrorReport opened = service.createReport(a, 2026, 11, 7L);
            String openedTemplate = opened.getTemplateJson();
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("fields", Map.of("total-tx", 1_000_000, "error-count", 10_000, "had-outage", true, "outage-errors", 999));
            raw.put("issues", Map.of("issues", List.of(
                    Map.of("id", "k1", "topic", "Giriş", "errors", 1_200, "outage", true, "outage_id", "INC-1"))));
            service.saveValues(opened.getId(), opened.getVersion(), raw, 7L);
            TechErrorTeamTemplate libOld = library.create(teamA, "Eski varsayılan", oldDefault("en"), true, 7L);
            TechErrorTeamTemplate libMine = library.create(teamA, "Kendi şablonumuz", custom, false, 7L);
            assertThat(migration.marker(TechErrorOutageErrorsSumMigration.KEY)).isFalse();

            assertThat(migration.migrateLocked()).isEqualTo(3);         // 2 kanal + 1 kütüphane kaydı
            TechErrorChannel afterA = channels.findById(a.getId()).orElseThrow();
            assertThat(afterA.getTemplateVersion()).isEqualTo(2);
            assertThat(afterA.getTemplateJson()).isEqualTo(TechErrorTemplate.toJson(TechErrorTemplate.defaults("tr")));
            assertThat(channels.findById(b.getId()).orElseThrow().getTemplateJson()).isEqualTo(TechErrorTemplate.toJson(TechErrorTemplate.defaults("en")));
            assertThat(channels.findById(fresh.getId()).orElseThrow().getTemplateVersion()).isEqualTo(1);
            assertThat(channels.findById(mine.getId()).orElseThrow().getTemplateVersion()).isEqualTo(1);
            assertThat(versions.findAll()).anySatisfy(v -> {
                assertThat(v.getChannelId()).isEqualTo(a.getId());
                assertThat(v.getVersion()).isEqualTo(2);
                assertThat(v.getSavedByName()).isEqualTo(TechErrorOutageErrorsSumMigration.ACTOR);
            });
            TechErrorTeamTemplate libAfter = libraryRepo.findById(libOld.getId()).orElseThrow();
            assertThat(libAfter.getTemplateJson()).isEqualTo(TechErrorTemplate.toJson(TechErrorTemplate.defaults("en")));
            assertThat(libAfter.getVersion()).isGreaterThan(libOld.getVersion());
            assertThat(libAfter.getUpdatedByName()).isEqualTo(TechErrorOutageErrorsSumMigration.ACTOR);
            assertThat(libraryRepo.findById(libMine.getId()).orElseThrow().getVersion()).isEqualTo(libMine.getVersion());
            // Açılmış rapor kopyasını korur; son hâli uygula: değer kaybı yok, elle girilen 999 yerine konu toplamı 1200
            TechErrorReport r = reports.findById(opened.getId()).orElseThrow();
            assertThat(r.getTemplateJson()).isEqualTo(openedTemplate);
            Map<String, Object> preview = service.refreshPreview(r, afterA);
            assertThat(preview).containsEntry("differs", true).containsEntry("lost_values", 0);
            assertThat((Integer) preview.get("recalculated")).isGreaterThanOrEqualTo(1);
            // Nişan yazıldı: ikinci koşu hiçbir şey yapmaz
            assertThat(migration.done()).isTrue();
            assertThat(migration.migrateLocked()).isZero();
            assertThat(channels.findById(a.getId()).orElseThrow().getTemplateVersion()).isEqualTo(2);
        }

        @Test
        @DisplayName("kütüphane göçü koşullu (eski sürümle yazım 0 satır), okunamayan kayıt dokunulmaz, ikinci koşu değiştirmez")
        void libraryUpdateIsConditional() {
            TechErrorTeamTemplate e = library.create(teamA, "Eski", oldDefault("tr"), false, 7L);
            String json = TechErrorTemplate.toJson(TechErrorOutageErrorsSumMigration.migrate(oldDefault("tr")).orElseThrow());
            assertThat(libraryRepo.migrateTemplate(e.getId(), e.getVersion() + 5, json, Instant.now(), "SiteMonitor")).isZero();
            TechErrorTeamTemplate broken = library.create(teamA, "Bozuk", oldDefault("tr"), false, 7L);
            jdbc.update("UPDATE tech_error_team_templates SET template_json = ? WHERE id = ?", "{bozuk", broken.getId());
            assertThat(migration.migrateLibrary()).isEqualTo(1);
            TechErrorTeamTemplate after = libraryRepo.findById(e.getId()).orElseThrow();
            assertThat(after.getTemplateJson()).isEqualTo(json);
            assertThat(after.getVersion()).isEqualTo(e.getVersion() + 1);
            assertThat(libraryRepo.findById(broken.getId()).orElseThrow().getTemplateJson()).isEqualTo("{bozuk");
            assertThat(migration.migrateLibrary()).isZero();
        }
    }
}
