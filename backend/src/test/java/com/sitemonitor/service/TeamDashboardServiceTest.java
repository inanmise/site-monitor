package com.sitemonitor.service;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.Team;
import com.sitemonitor.model.TeamDashboard;
import com.sitemonitor.repository.TeamDashboardRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Takım panosu servisi (Kişisel Panom P-A, 2026-12-25) — H2'de GERÇEK SQL: ilk yayın (sürüm 0 → 1), değişmeyen yayın
 * yazılmaz, eski sürümle yayın üzerine yazmaz (CONFLICT), doğrulama (ad, kutu kuralı, boş pano, 64 KB), kaldırma ve takım
 * silinince temizlik.
 *
 * <p>{@code NOT_SUPPORTED}: {@code @DataJpaTest} her testi bir işleme sarar; {@code @Modifying} silmenin kendi işlemi
 * eksik olsa bile yeşil görünürdü (CLAUDE.md "derived deleteBy…" tuzağı). Burada çağıran işlemsiz koşar.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TeamDashboardServiceTest {

    @Autowired TeamDashboardRepository repo;
    @Autowired TeamRepository teamRepo;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txm;
    TeamDashboardService service;

    @BeforeEach
    void setUp() {
        repo.deleteAll();
        service = new TeamDashboardService(repo);
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static Map<String, Object> layout(String... types) {
        List<Object> ws = new ArrayList<>();
        for (int i = 0; i < types.length; i++) ws.add(map("id", "w" + i, "type", types[i], "size", "sm"));
        return map("widgets", ws);
    }

    @Test
    @DisplayName("ilk yayın sürüm 0 ile; ikinci yayın güncel sürümle; aynı içerik yazılmaz; ad / ek alanlar taşınmaz")
    void publishCreateUpdateUnchanged() {
        var first = service.publish(7L, "  Vardiya panosu  ", map("widgets", layout("alerts_open").get("widgets"),
                "name", "x", "dashboards", List.of(), "active", "main"), 0L, "Ayşe Yılmaz");
        assertThat(first.kind()).isEqualTo(TeamDashboardService.Kind.SAVED);
        assertThat(first.created()).isTrue();
        assertThat(first.row().getName()).isEqualTo("Vardiya panosu");
        assertThat(first.row().getPublishedByName()).isEqualTo("Ayşe Yılmaz");
        assertThat(first.row().getPublishedAt()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}");
        assertThat(TeamDashboardService.wireVersion(first.row())).isEqualTo(1L);
        assertThat(TeamDashboardService.layoutOf(first.row())).doesNotContainKeys("name", "dashboards", "active");

        var same = service.publish(7L, "Vardiya panosu", layout("alerts_open"), 1L, "Mehmet Kaya");
        assertThat(same.kind()).isEqualTo(TeamDashboardService.Kind.UNCHANGED);
        assertThat(repo.findById(7L).orElseThrow().getPublishedByName()).isEqualTo("Ayşe Yılmaz");

        var second = service.publish(7L, "Vardiya panosu", layout("alerts_open", "oncall"), 1L, "Mehmet Kaya");
        assertThat(second.kind()).isEqualTo(TeamDashboardService.Kind.SAVED);
        assertThat(second.created()).isFalse();
        assertThat(TeamDashboardService.wireVersion(second.row())).isEqualTo(2L);
        assertThat((List<?>) TeamDashboardService.layoutOf(repo.findById(7L).orElseThrow()).get("widgets")).hasSize(2);
    }

    @Test
    @DisplayName("eski sürümle yayın / kaldırma üzerine yazmaz: CONFLICT + güncel satır; ilk yayın yarışında 0 dışı sürüm de çakışma")
    void staleVersionConflicts() {
        service.publish(7L, "Pano", layout("alerts_open"), 0L, "A");
        service.publish(7L, "Pano 2", layout("storms"), 1L, "B");
        var stale = service.publish(7L, "Eski", layout("oncall"), 1L, "C");
        assertThat(stale.kind()).isEqualTo(TeamDashboardService.Kind.CONFLICT);
        assertThat(stale.row().getName()).isEqualTo("Pano 2");
        assertThat(repo.findById(7L).orElseThrow().getName()).isEqualTo("Pano 2");
        // satır yokken 0 dışı sürüm
        assertThat(service.publish(8L, "Yeni", layout("oncall"), 3L, "A").kind()).isEqualTo(TeamDashboardService.Kind.CONFLICT);
        assertThat(repo.findById(8L)).isEmpty();
        // eski sürümle kaldırma
        assertThat(service.unpublish(7L, 1L).kind()).isEqualTo(TeamDashboardService.Kind.CONFLICT);
        assertThat(repo.findById(7L)).isPresent();
    }

    @Test
    @DisplayName("doğrulama: geçersiz ad, kötü kutu, boş pano, 64 KB üstü → 400 alan hatası; hiçbir şey yazılmaz")
    void validation() {
        assertThatThrownBy(() -> service.publish(7L, "  ", layout("oncall"), 0L, "A"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        assertThatThrownBy(() -> service.publish(7L, "x".repeat(41), layout("oncall"), 0L, "A"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        assertThatThrownBy(() -> service.publish(7L, "Ad", map("widgets", List.of(map("id", "W 1", "type", "x", "size", "md"))), 0L, "A"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        assertThatThrownBy(() -> service.publish(7L, "Ad", "metin", 0L, "A"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class);
        assertThatThrownBy(() -> service.publish(7L, "Ad", map("widgets", List.of()), 0L, "A"))
                .isInstanceOf(GlobalExceptionHandler.FieldValidationException.class).hasMessageContaining("Boş");
        assertThat(repo.count()).isZero();
    }

    @Test
    @DisplayName("kaldırma: yoksa NOT_FOUND; sürümsüz kaldırma çalışır; takım silinince işlemsiz çağıranda hemen silinir")
    void unpublishAndDeleteForTeam() {
        assertThat(service.unpublish(7L, null).kind()).isEqualTo(TeamDashboardService.Kind.NOT_FOUND);
        service.publish(7L, "Pano", layout("alerts_open"), 0L, "A");
        assertThat(service.unpublish(7L, 1L).kind()).isEqualTo(TeamDashboardService.Kind.DELETED);
        assertThat(repo.findById(7L)).isEmpty();

        service.publish(7L, "Pano", layout("alerts_open"), 0L, "A");
        service.publish(9L, "Başka", layout("storms"), 0L, "A");
        service.deleteForTeam(7L);
        assertThat(repo.findById(7L)).isEmpty();
        assertThat(repo.findById(9L)).isPresent();
        assertThat(service.forTeams(List.of(7L, 9L))).extracting(TeamDashboard::getTeamId).containsExactly(9L);
        assertThat(service.forTeams(List.of())).isEmpty();
    }

    @Test
    @DisplayName("bozuk saklı JSON boş pano olarak okunur (sekme kutusuz çizilir); sürüm: satır yok 0, @Version + 1")
    void storedLayoutFallback() {
        TeamDashboard row = new TeamDashboard();
        row.setTeamId(5L);
        row.setName("Bozuk");
        row.setLayoutJson("{bozuk");
        assertThat(TeamDashboardService.layoutOf(row)).containsEntry("v", 1);
        assertThat((List<?>) TeamDashboardService.layoutOf(row).get("widgets")).isEmpty();
        assertThat(TeamDashboardService.wireVersion(null)).isZero();
        row.setVersion(4L);
        assertThat(TeamDashboardService.wireVersion(row)).isEqualTo(5L);
    }

    @Test
    @DisplayName("inceleme: yayın önce TAKIM SATIRINI kilitler — taşıma (takım satırları kilitli) bitene dek bekler, taşınan panoyu görür → CONFLICT, PK çakışması yok")
    void publishWaitsForTeamRowLockHeldByMove() throws Exception {
        Team t = new Team();
        t.setName("Kilit ekibi " + System.nanoTime());
        t.setActive(true);
        Long teamId = teamRepo.saveAndFlush(t).getId();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        service.setJdbc(jdbc);
        TransactionTemplate tx = new TransactionTemplate(txm);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // "taşıma": hedef takım satırını kilitler, kaynağın panosunu hedefe geçirir (henüz onaylanmadı)
            Future<?> mover = pool.submit(() -> tx.executeWithoutResult(st -> {
                jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, teamId);
                jdbc.update("INSERT INTO team_dashboards (team_id, name, layout_json, published_by_name, published_at, version) "
                        + "VALUES (?, ?, ?, ?, ?, 0)", teamId, "Taşınan pano",
                        "{\"v\":1,\"widgets\":[{\"id\":\"w1\",\"type\":\"oncall\",\"size\":\"sm\"}]}", "Ayşe Yılmaz",
                        "2026-12-25T08:00:00");
                locked.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            Future<TeamDashboardService.Outcome> pub = pool.submit(() ->
                    tx.execute(st -> service.publish(teamId, "Yeni pano", layout("storms"), 0L, "Mehmet Kaya")));
            Thread.sleep(300);
            assertThat(pub.isDone()).as("yayın takım satırı kilidinde beklemeli").isFalse();
            release.countDown();
            mover.get(10, TimeUnit.SECONDS);
            TeamDashboardService.Outcome out = pub.get(10, TimeUnit.SECONDS);
            assertThat(out.kind()).isEqualTo(TeamDashboardService.Kind.CONFLICT);
            assertThat(repo.findById(teamId).orElseThrow().getName()).isEqualTo("Taşınan pano");
        } finally {
            release.countDown();
            pool.shutdownNow();
            repo.deleteAll();
            teamRepo.deleteById(teamId);
        }
    }
}
