package com.sitemonitor.service;

import com.sitemonitor.config.GlobalExceptionHandler;
import com.sitemonitor.model.TeamDashboard;
import com.sitemonitor.repository.TeamDashboardRepository;
import com.sitemonitor.util.Msg;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Takım panosu (Kişisel Panom P-A, 2026-12-25): takımı yöneten kişi kendi panolarından birini takıma yayınlar; üyeler onu
 * salt okunur ek sekme olarak görür. Takım başına tek satır ({@code team_dashboards}, birincil anahtar = takım).
 *
 * <p>Yerleşim, kişisel pano belgesinin KUTU kurallarıyla doğrulanır ({@link UserPreferencesService#normalizeTeamLayout});
 * en çok {@value #MAX_LAYOUT_BYTES} bayt. Eşzamanlı yayın {@code version} ile ayrılır (istemciye {@code @Version + 1},
 * 0 = yayın yok): istemcinin okuduğu sürüm güncel değilse {@link Kind#CONFLICT} — üzerine yazılmaz.
 *
 * <p>Takım silinince satır, silmenin işlemi onaylandıktan SONRA kendi işleminde silinir ({@link #deleteForTeam}; yetim
 * saklama kuralı {@code team-dashboards-orphan} yedek). Takım taşımada satır hedefe geçer ({@code TeamAdminService.moveAll}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamDashboardService {

    /** Yayındaki yerleşimin JSON üst sınırı (kişisel tercih belgesiyle aynı). */
    public static final int MAX_LAYOUT_BYTES = UserPreferencesService.MAX_BYTES;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final TeamDashboardRepository repo;

    @Autowired(required = false)
    private PlatformTransactionManager txm;

    /**
     * Takım satırı kilidi için (inceleme 2026-12-25): yayın / kaldırma önce {@code teams} satırını kilitler — takım taşıma
     * ({@code TeamAdminService.moveAll}) iki takımın satırını işlemin başında aynı yolla kilitler. Böylece taşıma "hedefte pano
     * var mı?" sayımı ile UPDATE arasında eşzamanlı ilk yayın hedefe satır ekleyemez (birincil anahtar çakışması tüm taşımayı
     * düşürürdü); yayın taşıma bitene dek bekler ve taşınan panoyu görür (sürüm uyuşmazlığı → CONFLICT). Yoksa (birim testi)
     * kilit alınmaz.
     */
    @Autowired(required = false)
    private JdbcTemplate jdbc;

    /** Testler için: takım satırı kilidinin kullanacağı şablon. */
    public void setJdbc(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    private void lockTeamRow(Long teamId) {
        if (jdbc == null || teamId == null) return;
        jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, teamId);
    }

    public enum Kind { SAVED, UNCHANGED, CONFLICT, NOT_FOUND, DELETED }

    /** Yayın / kaldırma sonucu: {@code row} kaydedilen satır ya da (çakışmada) güncel satır, {@code created} ilk yayın mı. */
    public record Outcome(Kind kind, TeamDashboard row, boolean created) {}

    public List<TeamDashboard> forTeams(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        return repo.findByTeamIdIn(teamIds);
    }

    public Optional<TeamDashboard> find(Long teamId) {
        return teamId == null ? Optional.empty() : repo.findById(teamId);
    }

    /** Saklı yerleşim (bozuksa boş pano — salt okunur sekme yine çizilir, kutusuz). */
    public static Map<String, Object> layoutOf(TeamDashboard row) {
        Map<String, Object> m = row == null ? null : UserPreferencesService.fromJson(row.getLayoutJson());
        return m == null ? Map.of("v", 1, "widgets", List.of()) : m;
    }

    /** İstemciye giden sürüm: satır yoksa 0, varsa {@code @Version + 1}. */
    public static long wireVersion(TeamDashboard row) {
        if (row == null) return 0L;
        return row.getVersion() == null ? 1L : row.getVersion() + 1;
    }

    /**
     * Yayınlar ya da günceller. Doğrulama hatası {@link GlobalExceptionHandler.FieldValidationException} (400 + alan),
     * sürüm uyuşmazlığı {@link Kind#CONFLICT} (satır değişmez). Ad ve yerleşim aynıysa yazmaz ({@link Kind#UNCHANGED}).
     */
    @Transactional
    public Outcome publish(Long teamId, Object rawName, Object rawLayout, long expectedVersion, String actor) {
        String name = UserPreferencesService.normalizeDashboardName(rawName);
        if (name == null) {
            throw new GlobalExceptionHandler.FieldValidationException("name", Msg.t(
                    "Pano adı 1–" + UserPreferencesService.MAX_DASHBOARD_NAME + " karakter olmalı ve denetim karakteri içermemeli",
                    "The dashboard name must be 1–" + UserPreferencesService.MAX_DASHBOARD_NAME
                            + " characters without control characters"));
        }
        Map<String, Object> layout;
        try {
            layout = UserPreferencesService.normalizeTeamLayout(rawLayout);
        } catch (GlobalExceptionHandler.FieldValidationException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new GlobalExceptionHandler.FieldValidationException("layout", e.getMessage());
        }
        Object widgets = layout.get("widgets");
        if (!(widgets instanceof List<?> wl) || wl.isEmpty()) {
            throw new GlobalExceptionHandler.FieldValidationException("layout", Msg.t(
                    "Boş pano yayınlanamaz — önce panoya kutu ekleyin",
                    "An empty dashboard can't be published — add widgets to it first"));
        }
        String json = UserPreferencesService.toJson(layout);
        if (UserPreferencesService.jsonBytes(layout) > MAX_LAYOUT_BYTES) {
            throw new GlobalExceptionHandler.FieldValidationException("layout", Msg.t(
                    "Pano çok büyük (en çok " + (MAX_LAYOUT_BYTES / 1024) + " KB)",
                    "The dashboard is too large (max " + (MAX_LAYOUT_BYTES / 1024) + " KB)"));
        }
        lockTeamRow(teamId);
        TeamDashboard cur = repo.findById(teamId).orElse(null);
        if (expectedVersion != wireVersion(cur)) return new Outcome(Kind.CONFLICT, cur, false);
        if (cur != null && json.equals(cur.getLayoutJson()) && name.equals(cur.getName())) {
            return new Outcome(Kind.UNCHANGED, cur, false);
        }
        TeamDashboard row = cur != null ? cur : new TeamDashboard();
        row.setTeamId(teamId);
        row.setName(name);
        row.setLayoutJson(json);
        row.setPublishedByName(clip(actor));
        row.setPublishedAt(ISO.format(Instant.now()));
        TeamDashboard saved = repo.saveAndFlush(row);
        return new Outcome(Kind.SAVED, saved, cur == null);
    }

    /** Yayından kaldırır. {@code expectedVersion} null = sürüm sorulmaz; verilmiş ve uyuşmuyorsa {@link Kind#CONFLICT}. */
    @Transactional
    public Outcome unpublish(Long teamId, Long expectedVersion) {
        lockTeamRow(teamId);
        TeamDashboard cur = repo.findById(teamId).orElse(null);
        if (cur == null) return new Outcome(Kind.NOT_FOUND, null, false);
        if (expectedVersion != null && expectedVersion != wireVersion(cur)) return new Outcome(Kind.CONFLICT, cur, false);
        repo.delete(cur);
        repo.flush();
        return new Outcome(Kind.DELETED, cur, false);
    }

    /**
     * Takım silindiğinde: çağıranın işlemi onaylandıktan SONRA kendi işleminde ({@code REQUIRES_NEW}); işlem yoksa hemen.
     * Hata yalnız WARN — takım silmesini geri aldırmaz (yetim saklama kuralı temizler).
     */
    public void deleteForTeam(Long teamId) {
        if (teamId == null) return;
        Runnable run = () -> {
            try {
                if (txm == null) {
                    repo.deleteForTeam(teamId);
                } else {
                    TransactionTemplate own = new TransactionTemplate(txm);
                    own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    own.executeWithoutResult(st -> repo.deleteForTeam(teamId));
                }
            } catch (RuntimeException e) {
                log.warn("Takım panosu takımla silinemedi (takım {}) — yetim saklama kuralı temizler: {}",
                        teamId, e.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    run.run();
                }
            });
        } else {
            run.run();
        }
    }

    private static String clip(String s) {
        if (s == null || s.isBlank()) return null;
        String v = s.trim();
        return v.length() <= 200 ? v : v.substring(0, 200);
    }
}
