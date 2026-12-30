package com.sitemonitor.service.oncallroutine;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Nöbet rutinleri veri erişimi (2026-11-26) — TEK yer, düz SQL. Kurallar: yeni satır {@code INSERT … ON CONFLICT DO NOTHING}
 * (çakışma hedefi yok — PostgreSQL ve H2 PostgreSQL kipinde taşınabilir); var olan satırın her güncellemesi hedefli KOŞULLU
 * {@code UPDATE} (sürüm / durum CAS'ı); okunan nesne asla geri yazılmaz. Kilit sırası: takım → gün → görev (ORDER BY id).
 * İşlem sınırını çağıran ({@code OnCallRoutineService}) çizer; bu sınıf yalnız ifadeleri koşar.
 */
@Component
public class OnCallRoutineStore {

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Her ifade en çok bu kadar (sn) — yavaş disk / kilit beklemesi isteği ya da işi süresiz tutmaz (inceleme 2026-12-24). */
    static final int QUERY_TIMEOUT_SECONDS = 15;

    /**
     * Satır kilidi bekleme sınırı (ms): PostgreSQL'de her {@code FOR UPDATE} ifadesinden ÖNCE {@code lock_timeout} bu değere
     * çekilir, ifadeden SONRA önceki değere geri yüklenir — işlemin kalanı (INSERT … ON CONFLICT, UPDATE, JPA flush) eski
     * davranışta kalır. Sorgu sınırından KISA — aşılınca 55P03 → {@link OnCallRoutineLockTranslator} →
     * {@code CannotAcquireLockException} → 503 LOCK_CONFLICT (500 değil; Spring'in varsayılan çeviricisi 55 sınıfını tanımaz).
     */
    static final int LOCK_TIMEOUT_MS = 10_000;

    /** Önceki değeri okur ve sınırı koyar — TEK ifade; PostgreSQL hedef listesini soldan sağa değerlendirir. */
    static final String SQL_LOCK_TIMEOUT = "SELECT current_setting('lock_timeout'), set_config('lock_timeout', '"
            + LOCK_TIMEOUT_MS + "ms', true)";

    /** Kilit ifadesinden sonra önceki değeri bu işlem için geri yükler. */
    static final String SQL_RESTORE_LOCK_TIMEOUT = "SELECT set_config('lock_timeout', ?, true)";

    private final JdbcTemplate jdbc;

    /** Veritabanı türü (null = henüz okunmadı). */
    private volatile Boolean postgres;

    public OnCallRoutineStore(JdbcTemplate jdbc) {
        this.jdbc = OnCallRoutineLockTranslator.template(jdbc, QUERY_TIMEOUT_SECONDS);
    }

    /** Test: ifadelerin koştuğu şablon (sorgu sınırı doğrulaması). */
    JdbcTemplate jdbcForTest() {
        return jdbc;
    }

    /** Test: veritabanı türünü sabitler (null = okunur). */
    void postgresForTest(Boolean p) {
        postgres = p;
    }

    /**
     * {@code FOR UPDATE} adımı: PostgreSQL'de etkin işlem içinde, ifadeden önce {@code lock_timeout} {@link #LOCK_TIMEOUT_MS}'e
     * çekilir (önceki değer aynı ifadede okunur), ifade başarıyla bitince önceki değer geri yüklenir. H2 / bilinmeyen tür /
     * işlemsiz çağrı → yalnız ifade (taşınabilir; {@code set_config(…, true)} işlem dışında anlamsız). Sınır konamazsa hata
     * yükselir ve kilit ifadesi koşmaz (sessiz geçilmez — PostgreSQL'de hata işlemi zaten bozar). Kilit ifadesi hata verirse
     * geri yükleme YAPILMAZ: işlem bozulmuştur (çağıran geri alır) ve bozuk işlemde koşan geri yükleme asıl hatayı (55P03 →
     * 503) "işlem iptal edildi" hatasıyla örterdi.
     */
    private <T> T lockStep(java.util.function.Supplier<T> step) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || !Boolean.TRUE.equals(isPostgres())) {
            return step.get();
        }
        String prev = applyLockTimeout();
        T out = step.get();
        restoreLockTimeout(prev);
        return out;
    }

    /** Kilit bekleme sınırını koyar, önceki değeri döner (test kancası: sayım). */
    String applyLockTimeout() {
        return jdbc.queryForObject(SQL_LOCK_TIMEOUT, (rs, n) -> rs.getString(1));
    }

    /** Önceki değeri bu işlem için geri yükler (test kancası: sayım). */
    void restoreLockTimeout(String prev) {
        jdbc.queryForObject(SQL_RESTORE_LOCK_TIMEOUT, (rs, n) -> rs.getString(1), prev == null || prev.isBlank() ? "0" : prev);
    }

    private Boolean isPostgres() {
        Boolean p = postgres;
        if (p != null) return p;
        try {
            String product = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c ->
                    c.getMetaData().getDatabaseProductName());
            p = product != null && product.toLowerCase(java.util.Locale.ROOT).contains("postgres");
            postgres = p;
            return p;
        } catch (RuntimeException e) {
            return null;   // okunamadı: bu çağrıda sınır yok, sonraki çağrı yeniden dener
        }
    }

    public static String ts(Instant i) {
        return i == null ? null : ISO.format(i);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Takım satırı (şablon + ayarlar)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record TeamRow(Long id, Long teamId, String templateJson, int templateVersion, int tasksActive,
                          String templateUpdatedAt, String templateUpdatedByName, String settingsJson, int settingsVersion,
                          String settingsUpdatedAt, String settingsUpdatedByName, boolean enabled, String enabledSince,
                          String pausedSince, String deletedAt, String deletedByName, String restoredAt,
                          String restoredByName, String deletedRangesJson, List<OnCallRoutineDeletion.Range> deletedRanges) {
        /** Şablon kaydedilmiş VE en az bir etkin görev var. */
        public boolean configured() {
            return templateVersion > 0 && tasksActive > 0;
        }

        /** Rutin yumuşak silinmiş (2026-12-02). NULL = silinmemiş (eski satırlar dahil). */
        public boolean deleted() {
            return deletedAt != null && !deletedAt.isBlank();
        }

        /** Silinme anının İstanbul günü (silinmiş değilse null). */
        public java.time.LocalDate deletedDay() {
            return deleted() ? OnCallRoutineDeletion.istanbulDay(deletedAt) : null;
        }

        /** Gün silinmiş dönemde mi (kapanmış aralık ya da şu anki silinme). */
        public boolean inDeletedSpan(java.time.LocalDate d) {
            java.time.LocalDate dd = deletedDay();
            if (deleted() && dd == null) return true;   // okunamayan silinme anı → güvenli taraf: hepsi silinmiş say
            return OnCallRoutineDeletion.inSpan(deletedRanges, dd, d);
        }

        /** Son geri getirme / sıfırdan başlama anı (yoksa null). */
        public Instant restoredInstant() {
            return OnCallRoutineDeletion.stamp(restoredAt);
        }
    }

    private static final String TEAM_COLS = "id, team_id, template_json, template_version, tasks_active, template_updated_at, "
            + "template_updated_by_name, settings_json, settings_version, settings_updated_at, settings_updated_by_name, "
            + "enabled, enabled_since, paused_since, deleted_at, deleted_by_name, restored_at, restored_by_name, deleted_ranges";

    private static final RowMapper<TeamRow> TEAM = (rs, n) -> {
        String ranges = rs.getString("deleted_ranges");
        return new TeamRow(lng(rs, "id"), lng(rs, "team_id"),
                rs.getString("template_json"), num(rs, "template_version"), num(rs, "tasks_active"),
                rs.getString("template_updated_at"), rs.getString("template_updated_by_name"), rs.getString("settings_json"),
                num(rs, "settings_version"), rs.getString("settings_updated_at"), rs.getString("settings_updated_by_name"),
                rs.getBoolean("enabled"), rs.getString("enabled_since"), rs.getString("paused_since"),
                rs.getString("deleted_at"), rs.getString("deleted_by_name"), rs.getString("restored_at"),
                rs.getString("restored_by_name"), ranges, OnCallRoutineDeletion.parse(ranges));
    };

    public TeamRow team(Long teamId) {
        List<TeamRow> l = jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE team_id = ?", TEAM, teamId);
        return l.isEmpty() ? null : l.get(0);
    }

    public List<TeamRow> teams(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        return jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE team_id IN (" + marks(teamIds.size()) + ")",
                TEAM, teamIds.toArray());
    }

    /**
     * Verilen takımlardan şablonu olan, etkin ve silinmemiş olanların KİMLİKLERİ (inceleme 2026-12-24) — 60 sn'de bir sorulan
     * {@code /me} rozeti şablon ayrıştırmadan önce bununla süzer; ölçüt {@link TeamRow#configured()} ∧ etkin ∧ silinmemiş.
     */
    public List<Long> liveConfiguredTeamIdsAmong(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        return jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE template_version > 0 AND tasks_active > 0 "
                + "AND enabled = TRUE AND deleted_at IS NULL AND team_id IN (" + marks(teamIds.size()) + ")", Long.class,
                teamIds.toArray());
    }

    /** Şablonu olan takımlar (kurum geneli görüntüleyicinin listesi). */
    public List<TeamRow> configuredTeams(int limit) {
        return jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE template_version > 0 AND tasks_active > 0 "
                + "ORDER BY team_id LIMIT ?", TEAM, limit);
    }

    /**
     * İşin işlediği takımlar: etkin VE silinmemiş. {@code deleted_at IS NULL} ayrıca şart — silinmiş rutini sütunu bilmeyen
     * eski sürüm pod bir şablon / ayar kaydıyla yeniden {@code enabled = TRUE} yapabilir (yuvarlanan dağıtım).
     */
    public List<TeamRow> enabledTeams(int limit) {
        return jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE enabled = TRUE AND deleted_at IS NULL "
                        + "ORDER BY team_id LIMIT ?", TEAM, limit);
    }

    /**
     * Yalnız kimlikler (inceleme 2026-12-24): şablonu olan, etkin, silinmemiş takımlar — kimlik anahtarı sayfası
     * ({@code team_id > after}, artan). Yönetim paneli / yönetici özeti / genel bakış kimlik için tam satır okumaz;
     * {@code limit + 1} istenip kesilme bayrağı çıkarılır. {@code after} null = baştan.
     */
    public List<Long> liveConfiguredTeamIds(Long after, int limit) {
        return jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE template_version > 0 AND tasks_active > 0 "
                + "AND enabled = TRUE AND deleted_at IS NULL AND team_id > ? ORDER BY team_id LIMIT ?", Long.class,
                after == null ? Long.MIN_VALUE : after, Math.max(1, limit));
    }

    /** Yalnız kimlikler: şablonu olan takımlar (silinmiş / duraklatılmış dahil — çağıran süzer), kimlik sırası. */
    public List<Long> configuredTeamIds(int limit) {
        return jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE template_version > 0 AND tasks_active > 0 "
                + "ORDER BY team_id LIMIT ?", Long.class, Math.max(1, limit));
    }

    /**
     * Yalnız kimlikler: işin işlediği takımlar (etkin VE silinmemiş), kimlik anahtarı sayfası ({@code team_id > after}). İş her
     * 60 sn bunu sorar — tam satır yalnız sayfadaki takımlar için {@code teams(ids)} ile okunur.
     */
    public List<Long> enabledTeamIds(Long after, int limit) {
        return jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE enabled = TRUE AND deleted_at IS NULL "
                + "AND team_id > ? ORDER BY team_id LIMIT ?", Long.class, after == null ? Long.MIN_VALUE : after,
                Math.max(1, limit));
    }

    public boolean anyEnabled() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_teams WHERE enabled = TRUE "
                + "AND deleted_at IS NULL LIMIT 1) x", Integer.class);
        return n != null && n > 0;
    }

    /** Silinmiş rutinler (yönetici listesi), en yeni silinen önce. */
    public List<TeamRow> deletedTeams(int limit) {
        return jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE deleted_at IS NOT NULL "
                + "ORDER BY deleted_at DESC, team_id LIMIT ?", TEAM, limit);
    }

    /**
     * Silinmiş rutinler — KAPSAM SQL'de (2026-12-03): sınır kapsamdan SONRA uygulanır; kapsamlı müdürün kendi satırları
     * kurum genelindeki ilk {@code limit} satırın dışında kalsa da listelenir. {@code teamIds} null = hepsi; boş = hiçbiri.
     * Kimlikler 1000'lik parçalarda sorulur, sonuçlar aynı sırayla birleşip kesilir.
     */
    public List<TeamRow> deletedTeams(Collection<Long> teamIds, int limit) {
        if (teamIds == null) return deletedTeams(limit);
        if (teamIds.isEmpty() || limit <= 0) return List.of();
        List<Long> ids = new ArrayList<>(new java.util.LinkedHashSet<>(teamIds));
        ids.remove(null);
        List<TeamRow> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += 1000) {
            List<Long> part = ids.subList(i, Math.min(ids.size(), i + 1000));
            List<Object> args = new ArrayList<>(part);
            args.add(limit);
            out.addAll(jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE deleted_at IS NOT NULL AND team_id IN ("
                    + marks(part.size()) + ") ORDER BY deleted_at DESC, team_id LIMIT ?", TEAM, args.toArray()));
        }
        if (ids.size() > 1000) {
            out.sort(java.util.Comparator.comparing(TeamRow::deletedAt, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
                    .thenComparing(TeamRow::teamId));
        }
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    // ── Yumuşak silme (2026-12-02) — çağıran takım satırını kilitler, değerleri o satırdan hesaplar ──────────────

    /** Siler: yalnız silinmemiş satır (iki pod → tek değişiklik). 1 = silindi. {@code enabled = FALSE} da yazılır. */
    public int markDeleted(Long teamId, String at, Long byId, String byName) {
        return jdbc.update("UPDATE oncall_routine_teams SET deleted_at = ?, deleted_by_id = ?, deleted_by_name = ?, "
                + "enabled = FALSE WHERE team_id = ? AND deleted_at IS NULL", at, byId, fit(byName, 200), teamId);
    }

    /** Geri getirir: yalnız okunan silinme anı hâlâ yerindeyse. 1 = geri getirildi. */
    public int markRestored(Long teamId, String seenDeletedAt, String rangesJson, String at, String byName, boolean enabled,
                            String enabledSince) {
        return jdbc.update("UPDATE oncall_routine_teams SET deleted_at = NULL, deleted_by_id = NULL, deleted_by_name = NULL, "
                + "deleted_ranges = ?, restored_at = ?, restored_by_name = ?, enabled = ?, enabled_since = ? "
                + "WHERE team_id = ? AND deleted_at = ?", rangesJson, at, fit(byName, 200), enabled, enabledSince, teamId,
                seenDeletedAt);
    }

    /**
     * Sıfırdan başlar: silinme kalkar, şablon BOŞ yeni sürüm olur (sürüm geçmişi korunur), rutin etkin değil. Okunan silinme
     * anı ve şablon sürümü hâlâ yerindeyse. 1 = yazıldı.
     */
    public int startFresh(Long teamId, String seenDeletedAt, int expectedVersion, String emptyTemplateJson, String rangesJson,
                          String at, Long byId, String byName) {
        return jdbc.update("UPDATE oncall_routine_teams SET template_json = ?, template_version = template_version + 1, "
                + "tasks_active = 0, template_updated_at = ?, template_updated_by_id = ?, template_updated_by_name = ?, "
                + "enabled = FALSE, deleted_at = NULL, deleted_by_id = NULL, deleted_by_name = NULL, deleted_ranges = ?, "
                + "restored_at = ?, restored_by_name = ? WHERE team_id = ? AND deleted_at = ? AND template_version = ?",
                emptyTemplateJson, at, byId, fit(byName, 200), rangesJson, at, fit(byName, 200), teamId, seenDeletedAt,
                expectedVersion);
    }

    public void ensureTeamRow(Long teamId, Instant now) {
        jdbc.update("INSERT INTO oncall_routine_teams (team_id, template_version, tasks_active, settings_version, enabled, created_at) "
                + "VALUES (?, 0, 0, 0, FALSE, ?) ON CONFLICT DO NOTHING", teamId, ts(now));
    }

    public TeamRow lockTeam(Long teamId) {
        List<TeamRow> l = lockStep(() ->
                jdbc.query("SELECT " + TEAM_COLS + " FROM oncall_routine_teams WHERE team_id = ? FOR UPDATE", TEAM, teamId));
        return l.isEmpty() ? null : l.get(0);
    }

    /** Dar takım kilidi sonucu: satır var mı, silinmiş mi (şablon / ayar JSON'u okunmaz). */
    public record TeamLock(String deletedAt) {
        public boolean deleted() {
            return deletedAt != null && !deletedAt.isBlank();
        }
    }

    /**
     * Takım satırını yalnız {@code deleted_at} okuyarak kilitler (inceleme 2026-12-24): her tik / not / sorun yazımı şablon ve
     * ayar JSON'unu taşımaz. Satır yoksa null. Kilit sırası değişmez (takım → gün → görev).
     */
    public TeamLock lockTeamState(Long teamId) {
        List<TeamLock> l = lockStep(() -> jdbc.query("SELECT deleted_at FROM oncall_routine_teams WHERE team_id = ? FOR UPDATE",
                (rs, n) -> new TeamLock(rs.getString("deleted_at")), teamId));
        return l.isEmpty() ? null : l.get(0);
    }

    public int saveTemplate(Long teamId, int expectedVersion, String json, int tasksActive, String at, Long byId, String byName,
                            boolean enabled, String enabledSince, String pausedSince) {
        return jdbc.update("UPDATE oncall_routine_teams SET template_json = ?, template_version = template_version + 1, "
                + "tasks_active = ?, template_updated_at = ?, template_updated_by_id = ?, template_updated_by_name = ?, "
                + "enabled = ?, enabled_since = ?, paused_since = ? WHERE team_id = ? AND template_version = ?",
                json, tasksActive, at, byId, byName, enabled, enabledSince, pausedSince, teamId, expectedVersion);
    }

    public int saveSettings(Long teamId, int expectedVersion, String json, String at, String byName, boolean enabled,
                            String enabledSince, String pausedSince) {
        return jdbc.update("UPDATE oncall_routine_teams SET settings_json = ?, settings_version = settings_version + 1, "
                + "settings_updated_at = ?, settings_updated_by_name = ?, enabled = ?, enabled_since = ?, paused_since = ? "
                + "WHERE team_id = ? AND settings_version = ?",
                json, at, byName, enabled, enabledSince, pausedSince, teamId, expectedVersion);
    }

    // ── Dönem kapanış işareti (kalıcı) ───────────────────────────────────────────────────────────

    private static String closedThroughColumn(String kind) {
        return OnCallRoutineCodes.KIND_MONTH.equals(kind) ? "month_closed_through" : "week_closed_through";
    }

    /** Takımın kapatılmış son haftası / ayı (yoksa null). */
    public String periodClosedThrough(Long teamId, String kind) {
        List<String> l = jdbc.query("SELECT " + closedThroughColumn(kind) + " FROM oncall_routine_teams WHERE team_id = ?",
                (rs, n) -> rs.getString(1), teamId);
        return l.isEmpty() ? null : l.get(0);
    }

    /** İşareti ileri alır (tekdüze: yalnız daha büyük anahtar yazılır). 1 = yazıldı. */
    public int markPeriodClosed(Long teamId, String kind, String key) {
        String col = closedThroughColumn(kind);
        return jdbc.update("UPDATE oncall_routine_teams SET " + col + " = ? WHERE team_id = ? AND (" + col + " IS NULL OR "
                + col + " < ?)", key, teamId, key);
    }

    // ── Gün kapanışı işareti + borç kalan günler (2026-12-11) ───────────────────────────────────

    /** En çok saklanan borç aralığı (taşan en eski düşer; sütun VARCHAR(2000)). */
    public static final int MAX_OWED_RANGES = 40;

    /** Gün kapanışının kalıcı durumu: kapatılmış son gün (yoksa null) + borç kalan aralıklar. */
    public record DayCloseState(String closedThrough, String owedJson, List<OnCallRoutineDeletion.Range> owed) { }

    public DayCloseState dayCloseState(Long teamId) {
        List<DayCloseState> l = jdbc.query("SELECT day_closed_through, day_close_owed FROM oncall_routine_teams WHERE team_id = ?",
                (rs, n) -> {
                    String owed = rs.getString(2);
                    return new DayCloseState(rs.getString(1), owed, OnCallRoutineDeletion.parse(owed));
                }, teamId);
        return l.isEmpty() ? new DayCloseState(null, null, List.of()) : l.get(0);
    }

    /**
     * Birçok takımın gün kapanışı durumu TEK sorguda (inceleme 2026-12-24 — iş her dakika takım başına ayrı sorgu atıyordu).
     * Satırı olmayan takım haritada yoktur; çağıran {@link #dayCloseState} gibi boş durum varsayar.
     */
    public Map<Long, DayCloseState> dayCloseStates(Collection<Long> teamIds) {
        Map<Long, DayCloseState> out = new HashMap<>();
        if (teamIds == null || teamIds.isEmpty()) return out;
        List<Long> ids = new ArrayList<>(new java.util.LinkedHashSet<>(teamIds));
        ids.remove(null);
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> part = ids.subList(i, Math.min(ids.size(), i + 500));
            jdbc.query("SELECT team_id, day_closed_through, day_close_owed FROM oncall_routine_teams WHERE team_id IN ("
                    + marks(part.size()) + ")", rs -> {
                        String owed = rs.getString(3);
                        out.put(lng(rs, "team_id"), new DayCloseState(rs.getString(2), owed, OnCallRoutineDeletion.parse(owed)));
                    }, part.toArray());
        }
        return out;
    }

    /** Gün kapanışı işaretini ileri alır (tekdüze: yalnız daha büyük gün yazılır). 1 = yazıldı. */
    public int markDaysClosed(Long teamId, String day) {
        return jdbc.update("UPDATE oncall_routine_teams SET day_closed_through = ? WHERE team_id = ? AND "
                + "(day_closed_through IS NULL OR day_closed_through < ?)", day, teamId, day);
    }

    /**
     * Borç aralıklarını yazar — okunan değer hâlâ yerindeyse (başka pod / kayıt arada değiştirdiyse 0 satır: sonraki tur
     * yeniden okur). {@code json} null = borç kalmadı.
     */
    public int setDayCloseOwed(Long teamId, String seenJson, String json) {
        if (seenJson == null) {
            return jdbc.update("UPDATE oncall_routine_teams SET day_close_owed = ? WHERE team_id = ? AND day_close_owed IS NULL",
                    json, teamId);
        }
        return jdbc.update("UPDATE oncall_routine_teams SET day_close_owed = ? WHERE team_id = ? AND day_close_owed = ?",
                json, teamId, seenJson);
    }

    /** Aralık listesini sütuna sığacak biçimde yazar (en çok {@link #MAX_OWED_RANGES}, en eski düşer; boş = null). */
    public static String owedJson(List<OnCallRoutineDeletion.Range> ranges) {
        if (ranges == null || ranges.isEmpty()) return null;
        List<OnCallRoutineDeletion.Range> l = new ArrayList<>(ranges);
        while (l.size() > MAX_OWED_RANGES) l.remove(0);
        return OnCallRoutineDeletion.write(l);
    }

    /**
     * Etkin OLMAYAN (duraklatılmış / silinmiş) ama gün kapanışı borcu kalabilecek takımlar: şablonu var, bir kez etkinleşmiş
     * ve (borç aralığı var | işaret yok | işaret duraklatma / silinme gününün gerisinde). İşaret o güne ulaşınca takım
     * listeden düşer — uzun süre duraklatılmış takım her tur taranmaz.
     */
    public List<Long> dayCloseCandidates(int limit) {
        // Yalnız kimlik (perf 2026-12-11): tam satır (şablon JSON'u 512 KB'a kadar) çağıranın {@code ctxs} okumasıyla zaten
        // yeniden okunuyordu
        return jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE " + DAY_CLOSE_DEBT
                + "ORDER BY team_id LIMIT ?", Long.class, limit);
    }

    private static final String DAY_CLOSE_DEBT = "template_version > 0 "
            + "AND enabled_since IS NOT NULL AND NOT (enabled = TRUE AND deleted_at IS NULL) "
            + "AND (day_close_owed IS NOT NULL OR day_closed_through IS NULL "
            + "OR (paused_since IS NOT NULL AND day_closed_through < paused_since) "
            + "OR (deleted_at IS NOT NULL AND day_closed_through < SUBSTRING(deleted_at, 1, 10))) ";

    private static final String PERIOD_CLOSE_DEBT = "template_version > 0 AND period_close_owed IS NOT NULL "
            + "AND NOT (enabled = TRUE AND deleted_at IS NULL) ";

    /**
     * Etkin OLMAYAN ama dönem kapanışı borcu olan takımlar (inceleme 2026-12-11 #5; yalnız kimlik). Etkin takımlar zaten her
     * turda dönem kapanışına girer.
     */
    public List<Long> periodCloseCandidates(int limit) {
        return jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE " + PERIOD_CLOSE_DEBT
                + "ORDER BY team_id LIMIT ?", Long.class, limit);
    }

    /** Ucuz kapı (perf 2026-12-11): gün ya da dönem kapanışı borcu olan etkin olmayan takım VAR mı — tek satır, kimlik. */
    public boolean anyCloseCandidate() {
        List<Long> l = jdbc.queryForList("SELECT team_id FROM oncall_routine_teams WHERE (" + DAY_CLOSE_DEBT + ") OR ("
                + PERIOD_CLOSE_DEBT + ") LIMIT 1", Long.class);
        return !l.isEmpty();
    }

    // ── Dönem kapanışı borcu (inceleme 2026-12-11 #5) ─────────────────────────────────────────

    /** Dönem kapanışı borcu: saklanan JSON (koşullu yazım için) + aralıklar. */
    public record PeriodCloseOwed(String json, List<OnCallRoutineDeletion.Range> ranges) { }

    public PeriodCloseOwed periodCloseOwed(Long teamId) {
        List<PeriodCloseOwed> l = jdbc.query("SELECT period_close_owed FROM oncall_routine_teams WHERE team_id = ?",
                (rs, n) -> {
                    String j = rs.getString(1);
                    return new PeriodCloseOwed(j, OnCallRoutineDeletion.parse(j));
                }, teamId);
        return l.isEmpty() ? new PeriodCloseOwed(null, List.of()) : l.get(0);
    }

    /** Dönem borcunu yazar — okunan değer hâlâ yerindeyse (koşullu). {@code json} null = borç kalmadı. */
    public int setPeriodCloseOwed(Long teamId, String seenJson, String json) {
        if (seenJson == null) {
            return jdbc.update("UPDATE oncall_routine_teams SET period_close_owed = ? WHERE team_id = ? "
                    + "AND period_close_owed IS NULL", json, teamId);
        }
        return jdbc.update("UPDATE oncall_routine_teams SET period_close_owed = ? WHERE team_id = ? AND period_close_owed = ?",
                json, teamId, seenJson);
    }

    // ── Şablon sürümleri ─────────────────────────────────────────────────────────────────────────

    public record VersionRow(int version, String templateJson, String summaryJson, String source, String savedAt,
                             String savedByName) { }

    public void insertTemplateVersion(Long teamId, int version, String json, String summaryJson, String source, String at,
                                      String byName) {
        jdbc.update("INSERT INTO oncall_routine_template_versions (team_id, version, template_json, summary_json, source, saved_at, "
                + "saved_by_name) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                teamId, version, json, fit(summaryJson, 2000), source, at, fit(byName, 200));
    }

    /** En yeni {@code keep} sürüm dışındakileri siler (tek toplu DELETE). */
    public int pruneTemplateVersions(Long teamId, int keep) {
        Integer cut = jdbc.query("SELECT version FROM oncall_routine_template_versions WHERE team_id = ? "
                        + "ORDER BY version DESC LIMIT 1 OFFSET ?",
                rs -> rs.next() ? rs.getInt(1) : null, teamId, keep - 1);
        if (cut == null) return 0;
        return jdbc.update("DELETE FROM oncall_routine_template_versions WHERE team_id = ? AND version < ?", teamId, cut);
    }

    private static final RowMapper<VersionRow> VERSION = (rs, n) -> new VersionRow(num(rs, "version"),
            rs.getString("template_json"), rs.getString("summary_json"), rs.getString("source"), rs.getString("saved_at"),
            rs.getString("saved_by_name"));

    /** O anda geçerli sürüm: kayıt anı ≤ {@code atStamp} olan en yeni satır. */
    public VersionRow templateAt(Long teamId, String atStamp) {
        List<VersionRow> l = jdbc.query("SELECT version, template_json, summary_json, source, saved_at, saved_by_name "
                + "FROM oncall_routine_template_versions WHERE team_id = ? AND saved_at <= ? "
                + "ORDER BY saved_at DESC, version DESC LIMIT 1", VERSION, teamId, atStamp);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Şablon sürümünün yalnız numarası ve kayıt anı (JSON yok) — istatistiğin "o gün yürürlükteki şablon" kuralı için. */
    public record VersionStamp(int version, String savedAt) { }

    /** {@code atStamp} anına kadar kaydedilmiş sürümler (en yeni önce), JSON okunmaz; takım başına sürüm sayısı sınırlı. */
    public List<VersionStamp> versionStampsUpTo(Long teamId, String atStamp, int limit) {
        return jdbc.query("SELECT version, saved_at FROM oncall_routine_template_versions WHERE team_id = ? AND saved_at <= ? "
                        + "ORDER BY saved_at DESC, version DESC LIMIT ?",
                (rs, n) -> new VersionStamp(num(rs, "version"), rs.getString("saved_at")), teamId, atStamp, limit);
    }

    /** Verilen sürüm numaralarının şablon JSON'u (tek ifade; en çok 500 numara). */
    public Map<Integer, String> templateJsonByVersions(Long teamId, Collection<Integer> versions) {
        Map<Integer, String> out = new HashMap<>();
        if (versions == null || versions.isEmpty()) return out;
        List<Integer> ids = new ArrayList<>(new java.util.LinkedHashSet<>(versions));
        if (ids.size() > 500) ids = ids.subList(0, 500);
        String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(teamId);
        args.addAll(ids);
        jdbc.query("SELECT version, template_json FROM oncall_routine_template_versions WHERE team_id = ? AND version IN ("
                + in + ")", (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                out.put(num(rs, "version"), rs.getString("template_json")), args.toArray());
        return out;
    }

    public List<VersionRow> versions(Long teamId, int limit) {
        return jdbc.query("SELECT version, NULL AS template_json, summary_json, source, saved_at, saved_by_name "
                + "FROM oncall_routine_template_versions WHERE team_id = ? ORDER BY version DESC LIMIT ?", VERSION, teamId, limit);
    }

    public VersionRow version(Long teamId, int version) {
        List<VersionRow> l = jdbc.query("SELECT version, template_json, summary_json, source, saved_at, saved_by_name "
                + "FROM oncall_routine_template_versions WHERE team_id = ? AND version = ?", VERSION, teamId, version);
        return l.isEmpty() ? null : l.get(0);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Gün satırı
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record DayRow(Long id, Long teamId, String day, String weekKey, String handoverKey, String status,
                         Long responsibleUserId, String responsibleName, String responsibleSource, Integer requiredCount,
                         Integer doneCount, Integer skippedCount, Integer pendingCount, Integer problemsOpened,
                         Long completedById, String completedByName, String completedAt, boolean completedLate,
                         int completionSeq, int notifiedSeq, String note, int noteVersion, String noteByName, String noteAt,
                         Integer templateVersion, String closedAt, int version, String conditionsJson) {

        /** Koşul anlık görüntüsüz biçim (2026-12-24 N-A öncesi). */
        public DayRow(Long id, Long teamId, String day, String weekKey, String handoverKey, String status,
                      Long responsibleUserId, String responsibleName, String responsibleSource, Integer requiredCount,
                      Integer doneCount, Integer skippedCount, Integer pendingCount, Integer problemsOpened,
                      Long completedById, String completedByName, String completedAt, boolean completedLate,
                      int completionSeq, int notifiedSeq, String note, int noteVersion, String noteByName, String noteAt,
                      Integer templateVersion, String closedAt, int version) {
            this(id, teamId, day, weekKey, handoverKey, status, responsibleUserId, responsibleName, responsibleSource,
                    requiredCount, doneCount, skippedCount, pendingCount, problemsOpened, completedById, completedByName,
                    completedAt, completedLate, completionSeq, notifiedSeq, note, noteVersion, noteByName, noteAt,
                    templateVersion, closedAt, version, null);
        }
    }

    private static final String DAY_COLS = "id, team_id, routine_day, week_key, handover_key, status, responsible_user_id, "
            + "responsible_name, responsible_source, required_count, done_count, skipped_count, pending_count, problems_opened, "
            + "completed_by_id, completed_by_name, completed_at, completed_late, completion_seq, notified_seq, note, note_version, "
            + "note_by_name, note_at, template_version, closed_at, version, conditions_json";

    private static final RowMapper<DayRow> DAY = (rs, n) -> new DayRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("routine_day"), rs.getString("week_key"), rs.getString("handover_key"), rs.getString("status"),
            lng(rs, "responsible_user_id"), rs.getString("responsible_name"), rs.getString("responsible_source"),
            intOrNull(rs, "required_count"), intOrNull(rs, "done_count"), intOrNull(rs, "skipped_count"),
            intOrNull(rs, "pending_count"), intOrNull(rs, "problems_opened"), lng(rs, "completed_by_id"),
            rs.getString("completed_by_name"), rs.getString("completed_at"), rs.getBoolean("completed_late"),
            num(rs, "completion_seq"), num(rs, "notified_seq"), rs.getString("note"), num(rs, "note_version"),
            rs.getString("note_by_name"), rs.getString("note_at"), intOrNull(rs, "template_version"),
            rs.getString("closed_at"), num(rs, "version"), rs.getString("conditions_json"));

    /**
     * Günün koşul anlık görüntüsü (2026-12-24, N-A): {@code conditions_json} okunan değerden değişmediyse yazılır (iki yazar
     * birbirinin kararını ezmez; kaybeden çağıran yeniden okur). Sürüm / güncelleme zamanı ARTMAZ — gün içeriği değil, girdinin
     * kaydı. 0 = başkası değiştirdi.
     */
    public int updateDayConditions(Long teamId, String day, String expectedJson, String json) {
        if (expectedJson == null) {
            return jdbc.update("UPDATE oncall_routine_days SET conditions_json = ? WHERE team_id = ? AND routine_day = ? "
                    + "AND conditions_json IS NULL", json, teamId, day);
        }
        return jdbc.update("UPDATE oncall_routine_days SET conditions_json = ? WHERE team_id = ? AND routine_day = ? "
                + "AND conditions_json = ?", json, teamId, day, expectedJson);
    }

    public DayRow day(Long teamId, String day) {
        List<DayRow> l = jdbc.query("SELECT " + DAY_COLS + " FROM oncall_routine_days WHERE team_id = ? AND routine_day = ?",
                DAY, teamId, day);
        return l.isEmpty() ? null : l.get(0);
    }

    public List<DayRow> days(Long teamId, String from, String to) {
        return jdbc.query("SELECT " + DAY_COLS + " FROM oncall_routine_days WHERE team_id = ? AND routine_day >= ? "
                + "AND routine_day <= ? ORDER BY routine_day", DAY, teamId, from, to);
    }

    public List<DayRow> daysOfTeamsOn(Collection<Long> teamIds, String day) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(teamIds);
        args.add(day);
        return jdbc.query("SELECT " + DAY_COLS + " FROM oncall_routine_days WHERE team_id IN (" + marks(teamIds.size())
                + ") AND routine_day = ?", DAY, args.toArray());
    }

    public List<DayRow> daysOfTeamsBetween(Collection<Long> teamIds, String from, String to) {
        if (teamIds == null || teamIds.isEmpty()) return List.of();
        List<Long> ids = new ArrayList<>(new java.util.LinkedHashSet<>(teamIds));
        ids.remove(null);
        List<DayRow> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> part = ids.subList(i, Math.min(ids.size(), i + 500));
            List<Object> args = new ArrayList<>(part);
            args.add(from);
            args.add(to);
            out.addAll(jdbc.query("SELECT " + DAY_COLS + " FROM oncall_routine_days WHERE team_id IN (" + marks(part.size())
                    + ") AND routine_day >= ? AND routine_day <= ?", DAY, args.toArray()));
        }
        return out;
    }

    /** Gün satırı yoksa ekler (durum OPEN, sorumlu anlık görüntüsüyle). */
    public void ensureDay(Long teamId, String day, String weekKey, String handoverKey, Long respId, String respName,
                          String respSource, Instant now) {
        jdbc.update("INSERT INTO oncall_routine_days (team_id, routine_day, week_key, handover_key, status, responsible_user_id, "
                + "responsible_name, responsible_source, completion_seq, notified_seq, note_version, version, completed_late, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, 'OPEN', ?, ?, ?, 0, 0, 0, 0, FALSE, ?, ?) ON CONFLICT DO NOTHING",
                teamId, day, weekKey, handoverKey, respId, fit(respName, 200), respSource, ts(now), ts(now));
    }

    public DayRow lockDay(Long teamId, String day) {
        List<DayRow> l = lockStep(() -> jdbc.query(
                "SELECT " + DAY_COLS + " FROM oncall_routine_days WHERE team_id = ? AND routine_day = ? FOR UPDATE",
                DAY, teamId, day));
        return l.isEmpty() ? null : l.get(0);
    }

    public record Counts(int required, int done, int skipped, int pending, int problemsOpened) { }

    public int completeDay(Long id, int expectedVersion, String status, Counts c, Long respId, String respName, String respSource,
                           Long byId, String byName, String at, boolean late, Integer templateVersion) {
        return jdbc.update("UPDATE oncall_routine_days SET status = ?, required_count = ?, done_count = ?, skipped_count = ?, "
                + "pending_count = ?, problems_opened = ?, responsible_user_id = ?, responsible_name = ?, responsible_source = ?, "
                + "completed_by_id = ?, completed_by_name = ?, completed_at = ?, completed_late = ?, "
                + "completion_seq = completion_seq + 1, template_version = ?, version = version + 1, updated_at = ? "
                + "WHERE id = ? AND version = ? AND status NOT IN ('COMPLETED', 'COMPLETED_PARTIAL')",
                status, c.required(), c.done(), c.skipped(), c.pending(), c.problemsOpened(), respId, fit(respName, 200),
                respSource, byId, fit(byName, 200), at, late, templateVersion, at, id, expectedVersion);
    }

    public int reopenDay(Long id, int expectedVersion, String at) {
        return jdbc.update("UPDATE oncall_routine_days SET status = 'OPEN', version = version + 1, updated_at = ? "
                + "WHERE id = ? AND version = ? AND status IN ('COMPLETED', 'COMPLETED_PARTIAL')", at, id, expectedVersion);
    }

    /**
     * İşin kendiliğinden tamamlaması (zorunlular çözülmüş, gün tamamlanmamış): tamamlayan kimliksiz ({@code byName}), sıra
     * +1 ve bildirim sırası AYNI değere çekilir (tamamlama postası gitmez); yalnız hâlâ OPEN ve okunan sürümdeyse.
     */
    public int autoCompleteDay(Long id, int expectedVersion, String status, Counts c, Long respId, String respName,
                               String respSource, String byName, String at, boolean late, Integer templateVersion) {
        return jdbc.update("UPDATE oncall_routine_days SET status = ?, required_count = ?, done_count = ?, skipped_count = ?, "
                + "pending_count = ?, problems_opened = ?, responsible_user_id = ?, responsible_name = ?, responsible_source = ?, "
                + "completed_by_id = NULL, completed_by_name = ?, completed_at = ?, completed_late = ?, "
                + "completion_seq = completion_seq + 1, notified_seq = completion_seq + 1, template_version = ?, closed_at = ?, "
                + "version = version + 1, updated_at = ? WHERE id = ? AND version = ? AND status = 'OPEN'",
                status, c.required(), c.done(), c.skipped(), c.pending(), c.problemsOpened(), respId, fit(respName, 200),
                respSource, fit(byName, 200), at, late, templateVersion, at, at, id, expectedVersion);
    }

    /** Kapanış: yalnız hâlâ OPEN ve okunan sürümdeyse. */
    public int closeDay(Long id, int expectedVersion, String status, Counts c, Long respId, String respName, String respSource,
                        Integer templateVersion, String at) {
        return jdbc.update("UPDATE oncall_routine_days SET status = ?, required_count = ?, done_count = ?, skipped_count = ?, "
                + "pending_count = ?, problems_opened = ?, responsible_user_id = ?, responsible_name = ?, responsible_source = ?, "
                + "template_version = ?, closed_at = ?, version = version + 1, updated_at = ? "
                + "WHERE id = ? AND version = ? AND status = 'OPEN'",
                status, c.required(), c.done(), c.skipped(), c.pending(), c.problemsOpened(), respId, fit(respName, 200),
                respSource, templateVersion, at, at, id, expectedVersion);
    }

    public int saveDayNote(Long id, int expectedNoteVersion, String note, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_days SET note = ?, note_version = note_version + 1, note_by_name = ?, "
                + "note_at = ?, updated_at = ? WHERE id = ? AND note_version = ?", note, fit(byName, 200), at, at, id,
                expectedNoteVersion);
    }

    /** Tamamlama çağrısındaki not (sürümsüz — gün kilidi altında). */
    public int replaceDayNote(Long id, String note, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_days SET note = ?, note_version = note_version + 1, note_by_name = ?, "
                + "note_at = ? WHERE id = ?", note, fit(byName, 200), at, id);
    }

    public int markNotified(Long id, int seq) {
        return jdbc.update("UPDATE oncall_routine_days SET notified_seq = ? WHERE id = ? AND notified_seq < ?", seq, id, seq);
    }

    /** Bildirilmemiş tamamlamalar (son 24 saat; tamamlanma zamanı indeksli). */
    public List<DayRow> pendingCompletions(String since, int limit) {
        return jdbc.query("SELECT " + DAY_COLS + " FROM oncall_routine_days WHERE completed_at >= ? "
                + "AND completion_seq > notified_seq ORDER BY completed_at LIMIT ?", DAY, since, limit);
    }

    public boolean existsPendingNotice(String since) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_days WHERE completed_at >= ? "
                + "AND completion_seq > notified_seq LIMIT 1) x", Integer.class, since);
        return n != null && n > 0;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Görev satırları
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    private static final String ITEM_COLS = "id, team_id, task_id, section_id, period_kind, period_key, due_day, title, "
            + "section_title, description, links_json, signals, required, frequency, window_from, window_to, state, state_by_id, "
            + "state_by_name, state_at, skip_reason, note, note_version, note_by_name, note_at, template_version, version, "
            + "quality_json, measure_value, measure_alert, verified_signal, verified_value, approved_by_id, approved_by_name, "
            + "approved_at, steps_json, assignee_id, assignee_name, evidence_json, signals_json";

    private static final RowMapper<OnCallRoutinePlan.Row> ITEM = (rs, n) -> new OnCallRoutinePlan.Row(lng(rs, "id"),
            rs.getString("task_id"), rs.getString("section_id"), rs.getString("period_kind"), rs.getString("period_key"),
            rs.getString("due_day"), rs.getString("title"), rs.getString("section_title"), rs.getString("description"),
            rs.getString("links_json"), rs.getString("signals"), rs.getBoolean("required"), rs.getString("frequency"),
            rs.getString("window_from"), rs.getString("window_to"), rs.getString("state"), lng(rs, "state_by_id"),
            rs.getString("state_by_name"), rs.getString("state_at"), rs.getString("skip_reason"), rs.getString("note"),
            num(rs, "note_version"), rs.getString("note_by_name"), rs.getString("note_at"), intOrNull(rs, "template_version"),
            num(rs, "version"), extraOf(rs));

    /** Paket A alanları; hepsi boşsa null (eski satır biçimi). */
    private static OnCallRoutinePlan.RowExtra extraOf(ResultSet rs) throws java.sql.SQLException {
        String q = rs.getString("quality_json");
        String mv = rs.getString("measure_value");
        Object ma = rs.getObject("measure_alert");
        String vs = rs.getString("verified_signal");
        Long vv = lng(rs, "verified_value");
        Long ab = lng(rs, "approved_by_id");
        String an = rs.getString("approved_by_name");
        String aa = rs.getString("approved_at");
        String st = rs.getString("steps_json");
        Long asg = lng(rs, "assignee_id");
        String asgName = rs.getString("assignee_name");
        String ev = rs.getString("evidence_json");
        String sig = rs.getString("signals_json");
        if (q == null && mv == null && ma == null && vs == null && vv == null && ab == null && an == null && aa == null
                && st == null && asg == null && asgName == null && ev == null && sig == null) {
            return null;
        }
        Boolean alert = ma == null ? null : (ma instanceof Boolean b ? b : Boolean.valueOf(String.valueOf(ma)));
        return new OnCallRoutinePlan.RowExtra(q, mv, alert, vs, vv, ab, an, aa, st, asg, asgName, ev, sig);
    }

    /** Takımın verilen dönemlerdeki satırları. */
    public List<OnCallRoutinePlan.Row> items(Long teamId, List<String[]> periods) {
        Map<Long, List<OnCallRoutinePlan.Row>> m = itemsOfTeams(List.of(teamId), periods);
        return m.getOrDefault(teamId, List.of());
    }

    /** Takımların verilen dönemlerdeki satırları (tek sorgu). */
    public Map<Long, List<OnCallRoutinePlan.Row>> itemsOfTeams(Collection<Long> teamIds, List<String[]> periods) {
        Map<Long, List<OnCallRoutinePlan.Row>> out = new HashMap<>();
        if (teamIds == null || teamIds.isEmpty() || periods == null || periods.isEmpty()) return out;
        StringJoiner or = new StringJoiner(" OR ");
        List<Object> args = new ArrayList<>(teamIds);
        for (String[] p : periods) {
            or.add("(period_kind = ? AND period_key = ?)");
            args.add(p[0]);
            args.add(p[1]);
        }
        jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE team_id IN (" + marks(teamIds.size()) + ") AND ("
                + or + ") ORDER BY id", (ResultSet rs) -> {
                    Long team = lng(rs, "team_id");
                    out.computeIfAbsent(team, k -> new ArrayList<>()).add(ITEM.mapRow(rs, 0));
                }, args.toArray());
        return out;
    }

    /** Takımın tek türdeki dönem satırları (kapanış). */
    public List<OnCallRoutinePlan.Row> itemsOfPeriod(Long teamId, String kind, String key) {
        return jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE team_id = ? AND period_kind = ? "
                + "AND period_key = ? ORDER BY id", ITEM, teamId, kind, key);
    }

    /** Görev satırı yoksa ekler (anlık görüntü; durum verilen). 1 = eklendi. */
    public int insertItemIfAbsent(Long teamId, OnCallRoutinePlan.Item i, String state, String source, Integer templateVersion,
                                  Instant now) {
        return jdbc.update("INSERT INTO oncall_routine_items (team_id, task_id, section_id, period_kind, period_key, due_day, "
                        + "title, section_title, description, links_json, signals, required, frequency, window_from, window_to, "
                        + "state, note_version, source, template_version, version, created_at, updated_at, quality_json) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 0, ?, ?, ?) ON CONFLICT DO NOTHING",
                teamId, i.taskId(), i.sectionId(), i.periodKind(), i.periodKey(), i.dueDay().toString(), fit(i.title(), 200),
                fit(i.sectionTitle(), 200), i.description(), OnCallRoutineTemplate.linksJson(i.links()),
                OnCallRoutinePlan.csv(i.signals()), i.requiredFlag(), i.frequency(), i.windowFrom(), i.windowTo(), state, source,
                templateVersion, ts(now), ts(now), OnCallRoutineQuality.json(i.quality()));
    }

    /**
     * Koşullu görev satırının zorunluluğunu günün kesin koşul kararına çeker (2026-12-24, N-A; yalnız kapanışta): koşul
     * okunamadığı anda maddeleşen satır zorunsuz yazılmıştı, kapanışta koşul tuttuysa zorunlu olur (ya da tersi). Sürüm artmaz.
     */
    public int setItemRequired(Long teamId, String kind, String key, String taskId, boolean required) {
        return jdbc.update("UPDATE oncall_routine_items SET required = ? WHERE team_id = ? AND period_kind = ? AND period_key = ? "
                + "AND task_id = ? AND required <> ?", required, teamId, kind, key, taskId, required);
    }

    public OnCallRoutinePlan.Row lockItem(Long teamId, String kind, String key, String taskId) {
        List<OnCallRoutinePlan.Row> l = lockStep(() -> jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE team_id = ? "
                + "AND task_id = ? AND period_kind = ? AND period_key = ? FOR UPDATE", ITEM, teamId, taskId, kind, key));
        return l.isEmpty() ? null : l.get(0);
    }

    public OnCallRoutinePlan.Row item(Long teamId, String kind, String key, String taskId) {
        List<OnCallRoutinePlan.Row> l = jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE team_id = ? "
                + "AND task_id = ? AND period_kind = ? AND period_key = ?", ITEM, teamId, taskId, kind, key);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Satırları kimlik sırasıyla kilitler (gün tamamlama — kilitlenme yok: herkes aynı sırayla). */
    public List<OnCallRoutinePlan.Row> lockItemsById(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return lockStep(() -> jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE id IN (" + marks(ids.size())
                + ") ORDER BY id FOR UPDATE", ITEM, ids.toArray()));
    }

    public int setItemState(Long id, int expectedVersion, String state, Long byId, String byName, String at, String skipReason) {
        return setItemState(id, expectedVersion, state, byId, byName, at, skipReason, null);
    }

    /**
     * Durum değişimi. Paket A (2026-12-11): her durum değişimi tikin kalite alanlarını SIFIRLAR (ölçüm, doğrulama, dört göz
     * onayı — önceki tike aittir); {@code q} verilirse ("yapıldı" ile gelen ölçüm / doğrulama) onlar yazılır.
     */
    public int setItemState(Long id, int expectedVersion, String state, Long byId, String byName, String at, String skipReason,
                            TickQuality q) {
        TickQuality t = q == null ? TickQuality.NONE : q;
        return jdbc.update("UPDATE oncall_routine_items SET state = ?, state_by_id = ?, state_by_name = ?, state_at = ?, "
                + "skip_reason = ?, measure_value = ?, measure_alert = ?, verified_signal = ?, verified_value = ?, "
                + "signals_json = ?, approved_by_id = NULL, approved_by_name = NULL, approved_at = NULL, "
                + "version = version + 1, updated_at = ? WHERE id = ? AND version = ?",
                state, byId, fit(byName, 200), at, fit(skipReason, 300), fit(t.measureValue(), 500), t.measureAlert(),
                t.verifiedSignal(), t.verifiedValue(), t.signalsJson(), at, id, expectedVersion);
    }

    /**
     * "Yapıldı" tikinin kalite alanları (yoksa hepsi null). {@code signalsJson} (2026-12-25, N-B) = tik anındaki sinyal
     * değerleri; her durum değişiminde yeniden yazılır (yapıldı dışındaki durumlarda null).
     */
    public record TickQuality(String measureValue, Boolean measureAlert, String verifiedSignal, Long verifiedValue,
                              String signalsJson) {
        public static final TickQuality NONE = new TickQuality(null, null, null, null, null);

        /** N-B öncesi biçim (tik anı sinyalleri yok). */
        public TickQuality(String measureValue, Boolean measureAlert, String verifiedSignal, Long verifiedValue) {
            this(measureValue, measureAlert, verifiedSignal, verifiedValue, null);
        }
    }

    /**
     * Görevin izleme kanıtını yazar (2026-12-25, N-B): hedefli UPDATE, sürüm ARTMAZ (eşzamanlı tik bozulmaz); satır kilitliyken
     * çağrılır. 0 satır = satır yok.
     */
    public int setItemEvidence(Long id, String evidenceJson, String at) {
        return jdbc.update("UPDATE oncall_routine_items SET evidence_json = ?, updated_at = ? WHERE id = ?",
                evidenceJson, at, id);
    }

    /** Dört göz onayı / geri alma — sürüm CAS'ı ile (satır kilitliyken çağrılır). */
    public int setApproval(Long id, int expectedVersion, Long byId, String byName, String approvedAt, String at) {
        return jdbc.update("UPDATE oncall_routine_items SET approved_by_id = ?, approved_by_name = ?, approved_at = ?, "
                + "version = version + 1, updated_at = ? WHERE id = ? AND version = ?",
                byId, fit(byName, 200), approvedAt, at, id, expectedVersion);
    }

    /** Tiklenen alt adımlar (JSON) — sürüm CAS'ı ile. */
    public int setSteps(Long id, int expectedVersion, String stepsJson, String at) {
        return jdbc.update("UPDATE oncall_routine_items SET steps_json = ?, version = version + 1, updated_at = ? "
                + "WHERE id = ? AND version = ?", stepsJson, at, id, expectedVersion);
    }

    /**
     * Görevin o dönemki atananı (2026-12-24, N-C): {@code null} = şablon varsayılanına dön, {@link OnCallRoutineCodes#ASSIGNEE_NOBODY}
     * = kimse, &gt; 0 = kullanıcı. Tik sürümü ARTMAZ (atama eşzamanlı bir tiki {@code ITEM_CHANGED} ile bozmasın).
     */
    public int setItemAssignee(Long id, Long assigneeId, String assigneeName, String at) {
        return jdbc.update("UPDATE oncall_routine_items SET assignee_id = ?, assignee_name = ?, updated_at = ? WHERE id = ?",
                assigneeId, fit(assigneeName, 200), at, id);
    }

    public int setItemNote(Long id, int expectedNoteVersion, String note, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_items SET note = ?, note_version = note_version + 1, note_by_name = ?, "
                + "note_at = ?, version = version + 1, updated_at = ? WHERE id = ? AND note_version = ?",
                note, fit(byName, 200), at, at, id, expectedNoteVersion);
    }

    /** Dönemin hâlâ PENDING satırlarını MISSED yapar (kapanış). */
    public int missPending(Long teamId, String kind, String key, String at) {
        return missPending(teamId, kind, key, at, List.of());
    }

    /**
     * Dönemin hâlâ PENDING satırlarını MISSED yapar; hedef günü {@code exceptDueDays} içinde olanlar (rutinin silinmiş
     * olduğu günler, 2026-12-02) PENDING kalır. Liste dönem günleriyle sınırlı (≤ 31).
     */
    public int missPending(Long teamId, String kind, String key, String at, Collection<String> exceptDueDays) {
        return missPending(teamId, kind, key, at, exceptDueDays, List.of());
    }

    /**
     * {@link #missPending} + koşulu okunamayan görevler (2026-12-24, N-A) dışarıda: o görevlerin bekleyen satırları KAÇIRILMIŞ
     * sayılmaz, bekler kalır.
     */
    public int missPending(Long teamId, String kind, String key, String at, Collection<String> exceptDueDays,
                           Collection<String> exceptTaskIds) {
        if (exceptTaskIds != null && !exceptTaskIds.isEmpty()) {
            List<Object> args = new ArrayList<>(List.of(at, teamId, kind, key));
            StringBuilder sql = new StringBuilder("UPDATE oncall_routine_items SET state = 'MISSED', version = version + 1, "
                    + "updated_at = ? WHERE team_id = ? AND period_kind = ? AND period_key = ? AND state = 'PENDING'");
            if (exceptDueDays != null && !exceptDueDays.isEmpty()) {
                sql.append(" AND due_day NOT IN (").append(marks(exceptDueDays.size())).append(')');
                args.addAll(exceptDueDays);
            }
            sql.append(" AND task_id NOT IN (").append(marks(exceptTaskIds.size())).append(')');
            args.addAll(exceptTaskIds);
            return jdbc.update(sql.toString(), args.toArray());
        }
        if (exceptDueDays == null || exceptDueDays.isEmpty()) {
            return jdbc.update("UPDATE oncall_routine_items SET state = 'MISSED', version = version + 1, updated_at = ? "
                    + "WHERE team_id = ? AND period_kind = ? AND period_key = ? AND state = 'PENDING'", at, teamId, kind, key);
        }
        List<Object> args = new ArrayList<>(List.of(at, teamId, kind, key));
        args.addAll(exceptDueDays);
        return jdbc.update("UPDATE oncall_routine_items SET state = 'MISSED', version = version + 1, updated_at = ? "
                + "WHERE team_id = ? AND period_kind = ? AND period_key = ? AND state = 'PENDING' AND due_day NOT IN ("
                + marks(exceptDueDays.size()) + ")", args.toArray());
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Sorunlar + görseller
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record ProblemRow(Long id, Long teamId, String day, Long itemId, String taskId, String taskTitle, String sectionTitle,
                             String severity, String status, String note, String resolutionNote, Long incidentRecordId,
                             Long createdById, String createdByName, String createdAt, String updatedByName, String updatedAt,
                             Long resolvedById, String resolvedByName, String resolvedAt, String resolvedDay, int version,
                             Long assigneeId, String assigneeName, String reopenedAt, String linkKind, String linkType,
                             Long linkRefId) {
        /** Paket B sütunları olmadan (yeniden açılış + izleme / alarm bağı yok). */
        public ProblemRow(Long id, Long teamId, String day, Long itemId, String taskId, String taskTitle, String sectionTitle,
                          String severity, String status, String note, String resolutionNote, Long incidentRecordId,
                          Long createdById, String createdByName, String createdAt, String updatedByName, String updatedAt,
                          Long resolvedById, String resolvedByName, String resolvedAt, String resolvedDay, int version,
                          Long assigneeId, String assigneeName) {
            this(id, teamId, day, itemId, taskId, taskTitle, sectionTitle, severity, status, note, resolutionNote,
                    incidentRecordId, createdById, createdByName, createdAt, updatedByName, updatedAt, resolvedById,
                    resolvedByName, resolvedAt, resolvedDay, version, assigneeId, assigneeName, null, null, null, null);
        }

        /** Çözüm süresinin başladığı an: son yeniden açılış, yoksa açılış. */
        public String spellStart() {
            return reopenedAt != null && !reopenedAt.isBlank() ? reopenedAt : createdAt;
        }

        /** Sorumlu sütunları olmadan (eski çağıranlar / testler). */
        public ProblemRow(Long id, Long teamId, String day, Long itemId, String taskId, String taskTitle, String sectionTitle,
                          String severity, String status, String note, String resolutionNote, Long incidentRecordId,
                          Long createdById, String createdByName, String createdAt, String updatedByName, String updatedAt,
                          Long resolvedById, String resolvedByName, String resolvedAt, String resolvedDay, int version) {
            this(id, teamId, day, itemId, taskId, taskTitle, sectionTitle, severity, status, note, resolutionNote,
                    incidentRecordId, createdById, createdByName, createdAt, updatedByName, updatedAt, resolvedById,
                    resolvedByName, resolvedAt, resolvedDay, version, null, null, null, null, null, null);
        }
    }

    private static final String PROBLEM_COLS = "id, team_id, routine_day, item_id, task_id, task_title, section_title, severity, "
            + "status, note, resolution_note, incident_record_id, created_by_id, created_by_name, created_at, updated_by_name, "
            + "updated_at, resolved_by_id, resolved_by_name, resolved_at, resolved_day, version, assignee_id, assignee_name, "
            + "reopened_at, link_kind, link_type, link_ref_id";

    private static final RowMapper<ProblemRow> PROBLEM = (rs, n) -> new ProblemRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("routine_day"), lng(rs, "item_id"), rs.getString("task_id"), rs.getString("task_title"),
            rs.getString("section_title"), rs.getString("severity"), rs.getString("status"), rs.getString("note"),
            rs.getString("resolution_note"), lng(rs, "incident_record_id"), lng(rs, "created_by_id"),
            rs.getString("created_by_name"), rs.getString("created_at"), rs.getString("updated_by_name"),
            rs.getString("updated_at"), lng(rs, "resolved_by_id"), rs.getString("resolved_by_name"), rs.getString("resolved_at"),
            rs.getString("resolved_day"), num(rs, "version"), lng(rs, "assignee_id"), rs.getString("assignee_name"),
            rs.getString("reopened_at"), rs.getString("link_kind"), rs.getString("link_type"), lng(rs, "link_ref_id"));

    public Long insertProblem(Long teamId, String day, Long itemId, String taskId, String taskTitle, String sectionTitle,
                              String severity, String note, Long byId, String byName, String at) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO oncall_routine_problems (team_id, routine_day, item_id, task_id, "
                    + "task_title, section_title, severity, status, note, created_by_id, created_by_name, created_at, version) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, 0)", new String[] {"id"});
            ps.setLong(1, teamId);
            ps.setString(2, day);
            ps.setObject(3, itemId);
            ps.setString(4, taskId);
            ps.setString(5, fit(taskTitle, 200));
            ps.setString(6, fit(sectionTitle, 200));
            ps.setString(7, severity);
            ps.setString(8, note);
            ps.setObject(9, byId);
            ps.setString(10, fit(byName, 200));
            ps.setString(11, at);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    public ProblemRow problem(Long id) {
        List<ProblemRow> l = jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE id = ?", PROBLEM, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public ProblemRow lockProblem(Long id) {
        List<ProblemRow> l = lockStep(() ->
                jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE id = ? FOR UPDATE", PROBLEM, id));
        return l.isEmpty() ? null : l.get(0);
    }

    /** Açık sorunlar: önce YÜKSEK, sonra en yeni. */
    public List<ProblemRow> openProblems(Long teamId, int limit) {
        return jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE team_id = ? AND status = 'OPEN' "
                + "ORDER BY CASE severity WHEN 'HIGH' THEN 0 WHEN 'MEDIUM' THEN 1 ELSE 2 END, id DESC LIMIT ?",
                PROBLEM, teamId, limit);
    }

    public List<ProblemRow> problems(Long teamId, String status, int offset, int limit) {
        if (status == null) {
            return jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE team_id = ? "
                    + "ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?", PROBLEM, teamId, limit, offset);
        }
        return jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE team_id = ? AND status = ? "
                + "ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?", PROBLEM, teamId, status, limit, offset);
    }

    public int countProblems(Long teamId, String status) {
        Integer n = status == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problems WHERE team_id = ?", Integer.class, teamId)
                : jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problems WHERE team_id = ? AND status = ?",
                        Integer.class, teamId, status);
        return n == null ? 0 : n;
    }

    /** Takım → açık sorun sayısı (tek gruplu sorgu). */
    public Map<Long, Integer> openProblemCounts(Collection<Long> teamIds) {
        Map<Long, Integer> out = new HashMap<>();
        if (teamIds == null || teamIds.isEmpty()) return out;
        jdbc.query("SELECT team_id, COUNT(*) AS n FROM oncall_routine_problems WHERE status = 'OPEN' AND team_id IN ("
                + marks(teamIds.size()) + ") GROUP BY team_id", (ResultSet rs) -> {
                    out.put(lng(rs, "team_id"), rs.getInt("n"));
                }, teamIds.toArray());
        return out;
    }

    /** Görev satırı → açık sorun sayısı. */
    public Map<Long, Integer> openProblemsByItem(Long teamId) {
        Map<Long, Integer> out = new HashMap<>();
        jdbc.query("SELECT item_id, COUNT(*) AS n FROM oncall_routine_problems WHERE team_id = ? AND status = 'OPEN' "
                + "AND item_id IS NOT NULL GROUP BY item_id", (ResultSet rs) -> {
                    out.put(lng(rs, "item_id"), rs.getInt("n"));
                }, teamId);
        return out;
    }

    public List<ProblemRow> problemsOnDays(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE team_id = ? AND routine_day >= ? "
                + "AND routine_day <= ? ORDER BY id DESC LIMIT ?", PROBLEM, teamId, from, to, limit);
    }

    /**
     * Gün başına açılan sorun sayısı (inceleme 2026-12-24): gruplu {@code COUNT} — takvim / hafta / devir özeti için tam satır
     * (açıklama metinleri dahil, 5000'e kadar) okunmaz ve sınırın ötesi sessizce 0 sayılmaz.
     */
    public Map<String, Integer> problemCountsByDay(Long teamId, String from, String to) {
        Map<String, Integer> out = new HashMap<>();
        jdbc.query("SELECT routine_day, COUNT(*) AS n FROM oncall_routine_problems WHERE team_id = ? AND routine_day >= ? "
                + "AND routine_day <= ? GROUP BY routine_day", rs -> {
                    out.put(rs.getString(1), rs.getInt(2));
                }, teamId, from, to);
        return out;
    }

    /** Aralıkta açılan sorun sayısı (devir özeti) — tek {@code COUNT}. */
    public int countProblemsOnDays(Long teamId, String from, String to) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problems WHERE team_id = ? AND routine_day >= ? "
                + "AND routine_day <= ?", Integer.class, teamId, from, to);
        return n == null ? 0 : n;
    }

    public int countProblemsOnDay(Long teamId, String day) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problems WHERE team_id = ? AND routine_day = ?",
                Integer.class, teamId, day);
        return n == null ? 0 : n;
    }

    public int updateProblem(Long id, int expectedVersion, String severity, String note, String status, String resolutionNote,
                             String byName, String at, Long resolvedById, String resolvedByName, String resolvedAt,
                             String resolvedDay) {
        return jdbc.update("UPDATE oncall_routine_problems SET severity = ?, note = ?, status = ?, resolution_note = ?, "
                + "updated_by_name = ?, updated_at = ?, resolved_by_id = ?, resolved_by_name = ?, resolved_at = ?, resolved_day = ?, "
                + "version = version + 1 WHERE id = ? AND version = ?", severity, note, status, resolutionNote, fit(byName, 200),
                at, resolvedById, fit(resolvedByName, 200), resolvedAt, resolvedDay, id, expectedVersion);
    }

    /**
     * Durum güncellemesi + yeniden açılış damgası (2026-12-11, paket B): {@code reopenedAt} yalnız RESOLVED → OPEN geçişinde
     * verilir (null = sütun değişmez). Sürüm CAS'ı.
     */
    public int updateProblem(Long id, int expectedVersion, String severity, String note, String status, String resolutionNote,
                             String byName, String at, Long resolvedById, String resolvedByName, String resolvedAt,
                             String resolvedDay, String reopenedAt) {
        if (reopenedAt == null) {
            return updateProblem(id, expectedVersion, severity, note, status, resolutionNote, byName, at, resolvedById,
                    resolvedByName, resolvedAt, resolvedDay);
        }
        return jdbc.update("UPDATE oncall_routine_problems SET severity = ?, note = ?, status = ?, resolution_note = ?, "
                + "updated_by_name = ?, updated_at = ?, resolved_by_id = ?, resolved_by_name = ?, resolved_at = ?, resolved_day = ?, "
                + "reopened_at = ?, version = version + 1 WHERE id = ? AND version = ?", severity, note, status, resolutionNote,
                fit(byName, 200), at, resolvedById, fit(resolvedByName, 200), resolvedAt, resolvedDay, reopenedAt, id,
                expectedVersion);
    }

    /** İzleme / alarm bağı (2026-12-11, paket B): sürüm CAS'ı; {@code kind} null = bağı kaldır. */
    public int linkTarget(Long id, int expectedVersion, String kind, String type, Long refId, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_problems SET link_kind = ?, link_type = ?, link_ref_id = ?, updated_by_name = ?, "
                + "updated_at = ?, version = version + 1 WHERE id = ? AND version = ?", kind, type, refId, fit(byName, 200), at,
                id, expectedVersion);
    }

    /**
     * Çözüm süresi taraması (paket B): verilen takımların açık sorunları, en eski açılış önce, en çok {@code limit} satır
     * (sınırlı — tur başına tavan). {@code sinceByTeam} = takım → süre başlangıcının ALT sınırı (zone'suz UTC damga): bildirim
     * penceresi geçmiş eski açık sorunlar okunmaz (inceleme 2026-12-11 B1 — en eskiden başlayan okuma 1000 eski sorunla dolup
     * yeni ihlalleri hiç görmüyordu). Aynı sınırlı takımlar tek koşulda toplanır.
     */
    public List<ProblemRow> openProblemsOfTeams(Map<Long, String> sinceByTeam, int limit) {
        if (sinceByTeam == null || sinceByTeam.isEmpty()) return List.of();
        Map<String, List<Long>> bySince = new java.util.TreeMap<>();
        for (Map.Entry<Long, String> e : sinceByTeam.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            bySince.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
        }
        if (bySince.isEmpty()) return List.of();
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : bySince.entrySet()) {
            if (where.length() > 0) where.append(" OR ");
            where.append("(team_id IN (").append(marks(e.getValue().size()))
                    .append(") AND COALESCE(reopened_at, created_at) >= ?)");
            args.addAll(e.getValue());
            args.add(e.getKey());
        }
        args.add(limit);
        return jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE status = 'OPEN' AND (" + where
                + ") ORDER BY COALESCE(reopened_at, created_at), id LIMIT ?", PROBLEM, args.toArray());
    }

    /**
     * Tekrarlayan sorun (paket B): görev → {@code routine_day >= fromDay} olan sorun sayısı (açık + çözülmüş; tek gruplu
     * sorgu, kart başına sorgu yok).
     */
    public Map<String, Integer> problemCountsByTask(Long teamId, Collection<String> taskIds, String fromDay) {
        Map<String, Integer> out = new HashMap<>();
        if (teamId == null || taskIds == null || taskIds.isEmpty()) return out;
        List<Object> args = new ArrayList<>();
        args.add(teamId);
        args.add(fromDay);
        args.addAll(taskIds);
        jdbc.query("SELECT task_id, COUNT(*) AS n FROM oncall_routine_problems WHERE team_id = ? AND routine_day >= ? "
                + "AND task_id IN (" + marks(taskIds.size()) + ") GROUP BY task_id", (ResultSet rs) -> {
                    out.put(rs.getString("task_id"), rs.getInt("n"));
                }, args.toArray());
        return out;
    }

    public int linkIncident(Long id, int expectedVersion, Long incidentId, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_problems SET incident_record_id = ?, updated_by_name = ?, updated_at = ?, "
                + "version = version + 1 WHERE id = ? AND version = ?", incidentId, fit(byName, 200), at, id, expectedVersion);
    }

    /** Sorumlu ataması (2026-12-02, Z4): sürüm CAS'ı; {@code assigneeId} null = atamayı kaldır. */
    public int assignProblem(Long id, int expectedVersion, Long assigneeId, String assigneeName, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_problems SET assignee_id = ?, assignee_name = ?, updated_by_name = ?, "
                + "updated_at = ?, version = version + 1 WHERE id = ? AND version = ?", assigneeId, fit(assigneeName, 200),
                fit(byName, 200), at, id, expectedVersion);
    }

    /** Kullanıcı silinince sorumluluk kimliği düşer (ad anlık görüntüsü kalır — "silinmiş hesap"). */
    public int clearAssigneeOfUser(Long userId) {
        return jdbc.update("UPDATE oncall_routine_problems SET assignee_id = NULL WHERE assignee_id = ?", userId);
    }

    public int deleteProblem(Long id) {
        jdbc.update("DELETE FROM oncall_routine_problem_images WHERE problem_id = ?", id);
        // "Kişiye bildir" (2026-12-02): sorunun yanıtları ve bildirimleri onunla gider (bağlantısı kopar)
        jdbc.update("DELETE FROM oncall_routine_problem_comments WHERE problem_id = ?", id);
        jdbc.update("DELETE FROM oncall_routine_share_recipients WHERE problem_id = ?", id);
        jdbc.update("DELETE FROM oncall_routine_shares WHERE problem_id = ?", id);
        return jdbc.update("DELETE FROM oncall_routine_problems WHERE id = ?", id);
    }

    public record ImageMeta(Long id, Long problemId, Long teamId, String contentType, String fileName, long sizeBytes,
                            int width, int height, String createdAt) { }

    private static final RowMapper<ImageMeta> IMAGE = (rs, n) -> new ImageMeta(lng(rs, "id"), lng(rs, "problem_id"),
            lng(rs, "team_id"), rs.getString("content_type"), rs.getString("file_name"), rs.getLong("size_bytes"),
            rs.getInt("width"), rs.getInt("height"), rs.getString("created_at"));

    private static final String IMAGE_COLS = "id, problem_id, team_id, content_type, file_name, size_bytes, width, height, created_at";

    public Map<Long, List<ImageMeta>> imagesOf(Collection<Long> problemIds) {
        Map<Long, List<ImageMeta>> out = new LinkedHashMap<>();
        if (problemIds == null || problemIds.isEmpty()) return out;
        jdbc.query("SELECT " + IMAGE_COLS + " FROM oncall_routine_problem_images WHERE problem_id IN (" + marks(problemIds.size())
                + ") ORDER BY id", (ResultSet rs) -> {
                    ImageMeta m = IMAGE.mapRow(rs, 0);
                    out.computeIfAbsent(m.problemId(), k -> new ArrayList<>()).add(m);
                }, problemIds.toArray());
        return out;
    }

    public ImageMeta imageMeta(Long imageId) {
        List<ImageMeta> l = jdbc.query("SELECT " + IMAGE_COLS + " FROM oncall_routine_problem_images WHERE id = ?", IMAGE, imageId);
        return l.isEmpty() ? null : l.get(0);
    }

    public byte[] imageBytes(Long imageId) {
        List<byte[]> l = jdbc.query("SELECT data FROM oncall_routine_problem_images WHERE id = ?", (rs, n) -> rs.getBytes(1), imageId);
        return l.isEmpty() ? null : l.get(0);
    }

    public int countImages(Long problemId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_problem_images WHERE problem_id = ?", Integer.class,
                problemId);
        return n == null ? 0 : n;
    }

    public long teamImageBytes(Long teamId) {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(size_bytes), 0) FROM oncall_routine_problem_images WHERE team_id = ?",
                Long.class, teamId);
        return n == null ? 0 : n;
    }

    public Long insertImage(Long teamId, Long problemId, String contentType, String fileName, long size, int width, int height,
                            byte[] data, String byName, String at) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO oncall_routine_problem_images (team_id, problem_id, content_type, "
                    + "file_name, size_bytes, width, height, data, created_by_name, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new String[] {"id"});
            ps.setLong(1, teamId);
            ps.setLong(2, problemId);
            ps.setString(3, contentType);
            ps.setString(4, fit(fileName, 200));
            ps.setLong(5, size);
            ps.setInt(6, width);
            ps.setInt(7, height);
            ps.setBytes(8, data);
            ps.setString(9, fit(byName, 200));
            ps.setString(10, at);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    public int deleteImage(Long imageId, Long problemId) {
        return jdbc.update("DELETE FROM oncall_routine_problem_images WHERE id = ? AND problem_id = ?", imageId, problemId);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Görev kanıt görselleri (paket A, 2026-12-11)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record ItemImageMeta(Long id, Long itemId, Long teamId, String contentType, String fileName, long sizeBytes,
                                int width, int height, String createdByName, String createdAt) { }

    private static final RowMapper<ItemImageMeta> ITEM_IMAGE = (rs, n) -> new ItemImageMeta(lng(rs, "id"), lng(rs, "item_id"),
            lng(rs, "team_id"), rs.getString("content_type"), rs.getString("file_name"), rs.getLong("size_bytes"),
            rs.getInt("width"), rs.getInt("height"), rs.getString("created_by_name"), rs.getString("created_at"));

    private static final String ITEM_IMAGE_COLS = "id, item_id, team_id, content_type, file_name, size_bytes, width, height, "
            + "created_by_name, created_at";

    /** Görev satırlarının kanıt görselleri (TEK sorgu; satır başına kimlik sırasıyla). */
    public Map<Long, List<ItemImageMeta>> itemImagesOf(Collection<Long> itemIds) {
        Map<Long, List<ItemImageMeta>> out = new LinkedHashMap<>();
        if (itemIds == null || itemIds.isEmpty()) return out;
        jdbc.query("SELECT " + ITEM_IMAGE_COLS + " FROM oncall_routine_item_images WHERE item_id IN (" + marks(itemIds.size())
                + ") ORDER BY id", (ResultSet rs) -> {
                    ItemImageMeta m = ITEM_IMAGE.mapRow(rs, 0);
                    out.computeIfAbsent(m.itemId(), k -> new ArrayList<>()).add(m);
                }, itemIds.toArray());
        return out;
    }

    public ItemImageMeta itemImageMeta(Long imageId) {
        List<ItemImageMeta> l = jdbc.query("SELECT " + ITEM_IMAGE_COLS + " FROM oncall_routine_item_images WHERE id = ?",
                ITEM_IMAGE, imageId);
        return l.isEmpty() ? null : l.get(0);
    }

    public byte[] itemImageBytes(Long imageId) {
        List<byte[]> l = jdbc.query("SELECT data FROM oncall_routine_item_images WHERE id = ?", (rs, n) -> rs.getBytes(1), imageId);
        return l.isEmpty() ? null : l.get(0);
    }

    public int countItemImages(Long itemId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_item_images WHERE item_id = ?", Integer.class, itemId);
        return n == null ? 0 : n;
    }

    /** Takımın kanıt görsellerinin toplam baytı (sorun görselleriyle ORTAK 200 MB sınırı). */
    public long teamItemImageBytes(Long teamId) {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(size_bytes), 0) FROM oncall_routine_item_images WHERE team_id = ?",
                Long.class, teamId);
        return n == null ? 0 : n;
    }

    public Long insertItemImage(Long teamId, Long itemId, String contentType, String fileName, long size, int width, int height,
                                byte[] data, String byName, String at) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO oncall_routine_item_images (team_id, item_id, content_type, "
                    + "file_name, size_bytes, width, height, data, created_by_name, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new String[] {"id"});
            ps.setLong(1, teamId);
            ps.setLong(2, itemId);
            ps.setString(3, contentType);
            ps.setString(4, fit(fileName, 200));
            ps.setLong(5, size);
            ps.setInt(6, width);
            ps.setInt(7, height);
            ps.setBytes(8, data);
            ps.setString(9, fit(byName, 200));
            ps.setString(10, at);
            return ps;
        }, kh);
        Number key = kh.getKey();
        return key == null ? null : key.longValue();
    }

    public int deleteItemImage(Long imageId, Long itemId) {
        return jdbc.update("DELETE FROM oncall_routine_item_images WHERE id = ? AND item_id = ?", imageId, itemId);
    }

    /** Görev satırını kimliğiyle okur (görsel uçları — takım kapsamı satırdan). */
    public OnCallRoutinePlan.Row itemById(Long id) {
        List<OnCallRoutinePlan.Row> l = jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE id = ?", ITEM, id);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Görev satırının takımı (görsel uçları). */
    public Long itemTeam(Long id) {
        List<Long> l = jdbc.query("SELECT team_id FROM oncall_routine_items WHERE id = ?", (rs, n) -> lng(rs, "team_id"), id);
        return l.isEmpty() ? null : l.get(0);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Devralma
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record AssignmentRow(Long id, Long teamId, String scope, String scopeKey, Long userId, String userName, String note,
                                String createdByName, String createdAt) { }

    private static final RowMapper<AssignmentRow> ASSIGNMENT = (rs, n) -> new AssignmentRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("scope"), rs.getString("scope_key"), lng(rs, "user_id"), rs.getString("user_name"), rs.getString("note"),
            rs.getString("created_by_name"), rs.getString("created_at"));

    private static final String ASSIGN_COLS = "id, team_id, scope, scope_key, user_id, user_name, note, created_by_name, created_at";

    public AssignmentRow assignment(Long teamId, String scope, String key) {
        List<AssignmentRow> l = jdbc.query("SELECT " + ASSIGN_COLS + " FROM oncall_routine_assignments WHERE team_id = ? "
                + "AND scope = ? AND scope_key = ?", ASSIGNMENT, teamId, scope, key);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Takımların verilen anahtarlardaki devralmaları (tek sorgu). */
    public List<AssignmentRow> assignmentsOf(Collection<Long> teamIds, Collection<String> keys) {
        if (teamIds == null || teamIds.isEmpty() || keys == null || keys.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(teamIds);
        args.addAll(keys);
        return jdbc.query("SELECT " + ASSIGN_COLS + " FROM oncall_routine_assignments WHERE team_id IN (" + marks(teamIds.size())
                + ") AND scope_key IN (" + marks(keys.size()) + ")", ASSIGNMENT, args.toArray());
    }

    public List<AssignmentRow> assignmentsBetween(Long teamId, String from, String to) {
        return jdbc.query("SELECT " + ASSIGN_COLS + " FROM oncall_routine_assignments WHERE team_id = ? AND scope_key >= ? "
                + "AND scope_key <= ?", ASSIGNMENT, teamId, from, to);
    }

    /** Ekle; varsa yerine yaz (koşullu UPDATE). */
    public void upsertAssignment(Long teamId, String scope, String key, Long userId, String userName, String note, Long byId,
                                 String byName, String at) {
        int n = jdbc.update("INSERT INTO oncall_routine_assignments (team_id, scope, scope_key, user_id, user_name, note, "
                + "created_by_id, created_by_name, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                teamId, scope, key, userId, fit(userName, 200), fit(note, 200), byId, fit(byName, 200), at);
        if (n == 0) {
            jdbc.update("UPDATE oncall_routine_assignments SET user_id = ?, user_name = ?, note = ?, created_by_id = ?, "
                    + "created_by_name = ?, created_at = ? WHERE team_id = ? AND scope = ? AND scope_key = ?",
                    userId, fit(userName, 200), fit(note, 200), byId, fit(byName, 200), at, teamId, scope, key);
        }
    }

    public int deleteAssignment(Long teamId, String scope, String key) {
        return jdbc.update("DELETE FROM oncall_routine_assignments WHERE team_id = ? AND scope = ? AND scope_key = ?",
                teamId, scope, key);
    }

    public int deleteAssignmentsOfUser(Long userId) {
        return jdbc.update("DELETE FROM oncall_routine_assignments WHERE user_id = ?", userId);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Vardiya devir notu (2026-12-24, N-C)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record ShiftNoteRow(Long id, Long teamId, String day, String shiftId, String note, int noteVersion, String noteByName,
                               String noteAt) { }

    private static final RowMapper<ShiftNoteRow> SHIFT_NOTE = (rs, n) -> new ShiftNoteRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("routine_day"), rs.getString("shift_id"), rs.getString("note"), num(rs, "note_version"),
            rs.getString("note_by_name"), rs.getString("note_at"));

    private static final String SHIFT_NOTE_COLS = "id, team_id, routine_day, shift_id, note, note_version, note_by_name, note_at";

    /** Takımın verilen günlerdeki vardiya notları (tek sorgu). */
    public List<ShiftNoteRow> shiftNotes(Long teamId, Collection<String> days) {
        if (days == null || days.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>();
        args.add(teamId);
        args.addAll(days);
        return jdbc.query("SELECT " + SHIFT_NOTE_COLS + " FROM oncall_routine_shift_notes WHERE team_id = ? AND routine_day IN ("
                + marks(days.size()) + ") ORDER BY routine_day, shift_id", SHIFT_NOTE, args.toArray());
    }

    public void ensureShiftNote(Long teamId, String day, String shiftId, Instant now) {
        jdbc.update("INSERT INTO oncall_routine_shift_notes (team_id, routine_day, shift_id, note_version, created_at) "
                + "VALUES (?, ?, ?, 0, ?) ON CONFLICT DO NOTHING", teamId, day, shiftId, ts(now));
    }

    public ShiftNoteRow lockShiftNote(Long teamId, String day, String shiftId) {
        List<ShiftNoteRow> l = lockStep(() -> jdbc.query("SELECT " + SHIFT_NOTE_COLS + " FROM oncall_routine_shift_notes "
                + "WHERE team_id = ? AND routine_day = ? AND shift_id = ? FOR UPDATE", SHIFT_NOTE, teamId, day, shiftId));
        return l.isEmpty() ? null : l.get(0);
    }

    public int saveShiftNote(Long id, int expectedNoteVersion, String note, Long byId, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_shift_notes SET note = ?, note_version = note_version + 1, note_by_id = ?, "
                + "note_by_name = ?, note_at = ? WHERE id = ? AND note_version = ?", note, byId, fit(byName, 200), at, id,
                expectedNoteVersion);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Devir
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record HandoverRow(Long id, Long teamId, String periodKey, String periodStart, String periodEnd, String note,
                              int noteVersion, String noteByName, String noteAt, String summaryJson, String closedAt,
                              Long ackById, String ackByName, String ackAt) { }

    private static final RowMapper<HandoverRow> HANDOVER = (rs, n) -> new HandoverRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("period_key"), rs.getString("period_start"), rs.getString("period_end"), rs.getString("note"),
            num(rs, "note_version"), rs.getString("note_by_name"), rs.getString("note_at"), rs.getString("summary_json"),
            rs.getString("closed_at"), lng(rs, "ack_by_id"), rs.getString("ack_by_name"), rs.getString("ack_at"));

    private static final String HANDOVER_COLS = "id, team_id, period_key, period_start, period_end, note, note_version, "
            + "note_by_name, note_at, summary_json, closed_at, ack_by_id, ack_by_name, ack_at";

    public HandoverRow handover(Long teamId, String periodKey) {
        List<HandoverRow> l = jdbc.query("SELECT " + HANDOVER_COLS + " FROM oncall_routine_handovers WHERE team_id = ? "
                + "AND period_key = ?", HANDOVER, teamId, periodKey);
        return l.isEmpty() ? null : l.get(0);
    }

    public List<HandoverRow> handoversOf(Collection<Long> teamIds, Collection<String> keys) {
        if (teamIds == null || teamIds.isEmpty() || keys == null || keys.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(teamIds);
        args.addAll(keys);
        return jdbc.query("SELECT " + HANDOVER_COLS + " FROM oncall_routine_handovers WHERE team_id IN (" + marks(teamIds.size())
                + ") AND period_key IN (" + marks(keys.size()) + ")", HANDOVER, args.toArray());
    }

    public void ensureHandover(Long teamId, String key, String start, String end, Instant now) {
        jdbc.update("INSERT INTO oncall_routine_handovers (team_id, period_key, period_start, period_end, note_version, created_at, "
                + "updated_at) VALUES (?, ?, ?, ?, 0, ?, ?) ON CONFLICT DO NOTHING", teamId, key, start, end, ts(now), ts(now));
    }

    public int saveHandoverNote(Long teamId, String key, int expectedNoteVersion, String note, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_handovers SET note = ?, note_version = note_version + 1, note_by_name = ?, "
                + "note_at = ?, updated_at = ? WHERE team_id = ? AND period_key = ? AND note_version = ?",
                note, fit(byName, 200), at, at, teamId, key, expectedNoteVersion);
    }

    /** Özet bir kez yazılır (yarışta ikinci yazım 0 satır). */
    public int storeHandoverSummary(Long teamId, String key, String json, String at) {
        return jdbc.update("UPDATE oncall_routine_handovers SET summary_json = ?, closed_at = ?, updated_at = ? "
                + "WHERE team_id = ? AND period_key = ? AND summary_json IS NULL", json, at, at, teamId, key);
    }

    public int ackHandover(Long teamId, String key, Long byId, String byName, String at) {
        return jdbc.update("UPDATE oncall_routine_handovers SET ack_by_id = ?, ack_by_name = ?, ack_at = ?, updated_at = ? "
                + "WHERE team_id = ? AND period_key = ? AND ack_at IS NULL", byId, fit(byName, 200), at, at, teamId, key);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Alan geçmişi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record EventRow(Long id, String day, String kind, String taskId, Long problemId, String actorName, String at,
                           String detailJson) { }

    public void insertEvent(Long teamId, String day, String kind, String taskId, Long problemId, Long actorId, String actorName,
                            String at, String detailJson) {
        jdbc.update("INSERT INTO oncall_routine_events (team_id, routine_day, kind, task_id, problem_id, actor_id, actor_name, at, "
                + "detail_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", teamId, day, kind, taskId, problemId, actorId,
                fit(actorName, 200), at, fit(detailJson, 4000));
    }

    public List<EventRow> events(Long teamId, String day, Long beforeId, int limit) {
        RowMapper<EventRow> m = (rs, n) -> new EventRow(lng(rs, "id"), rs.getString("routine_day"), rs.getString("kind"),
                rs.getString("task_id"), lng(rs, "problem_id"), rs.getString("actor_name"), rs.getString("at"),
                rs.getString("detail_json"));
        String cols = "id, routine_day, kind, task_id, problem_id, actor_name, at, detail_json";
        if (day == null) {
            return beforeId == null
                    ? jdbc.query("SELECT " + cols + " FROM oncall_routine_events WHERE team_id = ? ORDER BY id DESC LIMIT ?",
                            m, teamId, limit)
                    : jdbc.query("SELECT " + cols + " FROM oncall_routine_events WHERE team_id = ? AND id < ? ORDER BY id DESC LIMIT ?",
                            m, teamId, beforeId, limit);
        }
        return beforeId == null
                ? jdbc.query("SELECT " + cols + " FROM oncall_routine_events WHERE team_id = ? AND routine_day = ? "
                        + "ORDER BY id DESC LIMIT ?", m, teamId, day, limit)
                : jdbc.query("SELECT " + cols + " FROM oncall_routine_events WHERE team_id = ? AND routine_day = ? AND id < ? "
                        + "ORDER BY id DESC LIMIT ?", m, teamId, day, beforeId, limit);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Bildirim sahiplenmesi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public record NoticeRow(Long id, Long teamId, String kind, String refKey, String status, String reason, Long recipientUserId,
                            String mailStatus, String pushStatus, Integer pushCount, int attempts, String claimedAt,
                            String claimedBy, String finishedAt, Long mailLogId, String createdAt) { }

    private static final RowMapper<NoticeRow> NOTICE = (rs, n) -> new NoticeRow(lng(rs, "id"), lng(rs, "team_id"),
            rs.getString("kind"), rs.getString("ref_key"), rs.getString("status"), rs.getString("reason"),
            lng(rs, "recipient_user_id"), rs.getString("mail_status"), rs.getString("push_status"), intOrNull(rs, "push_count"),
            num(rs, "attempts"), rs.getString("claimed_at"), rs.getString("claimed_by"), rs.getString("finished_at"),
            lng(rs, "mail_log_id"), rs.getString("created_at"));

    private static final String NOTICE_COLS = "id, team_id, kind, ref_key, status, reason, recipient_user_id, mail_status, "
            + "push_status, push_count, attempts, claimed_at, claimed_by, finished_at, mail_log_id, created_at";

    /**
     * Çözüm süresi taraması (2026-12-11, paket B): verilen anahtarlardan HANGİLERİNE karar verilmiş — {@code kind|ref} kümesi.
     * Tek sorgu (aday başına sorgu yok).
     */
    public java.util.Set<String> decidedNoticeKeys(Collection<Long> teamIds, Collection<String> kinds, Collection<String> refs) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (teamIds == null || teamIds.isEmpty() || kinds == null || kinds.isEmpty() || refs == null || refs.isEmpty()) return out;
        List<Object> args = new ArrayList<>(teamIds);
        args.addAll(kinds);
        args.addAll(refs);
        jdbc.query("SELECT kind, ref_key FROM oncall_routine_notices WHERE team_id IN (" + marks(teamIds.size()) + ") AND kind IN ("
                + marks(kinds.size()) + ") AND ref_key IN (" + marks(refs.size()) + ")", (ResultSet rs) -> {
                    out.add(rs.getString(1) + "|" + rs.getString(2));
                }, args.toArray());
        return out;
    }

    public NoticeRow notice(Long teamId, String kind, String ref) {
        List<NoticeRow> l = jdbc.query("SELECT " + NOTICE_COLS + " FROM oncall_routine_notices WHERE team_id = ? AND kind = ? "
                + "AND ref_key = ?", NOTICE, teamId, kind, ref);
        return l.isEmpty() ? null : l.get(0);
    }

    /**
     * Sahiplenme: satırı ekleyen kazanır (benzersiz takım × tür × anahtar). {@code status} SENDING (gönderilecek) ya da
     * doğrudan bir son durum (karar satırı). Kazanılırsa satır kimliği, kaybedilirse null.
     */
    public Long claim(Long teamId, String kind, String ref, String status, String reason, Long recipientUserId, String at,
                      String by) {
        int n;
        try {
            n = jdbc.update("INSERT INTO oncall_routine_notices (team_id, kind, ref_key, status, reason, recipient_user_id, "
                    + "attempts, claimed_at, claimed_by, finished_at, created_at) VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?) "
                    + "ON CONFLICT DO NOTHING", teamId, kind, fit(ref, 80), status, reason, recipientUserId, at, fit(by, 120),
                    OnCallRoutineCodes.N_SENDING.equals(status) ? null : at, at);
        } catch (DataIntegrityViolationException e) {
            return null;
        }
        if (n != 1) return null;
        NoticeRow r = notice(teamId, kind, fit(ref, 80));
        return r == null ? null : r.id();
    }

    public int finishNotice(Long id, String claimedAt, String status, String reason, String mailStatus, String pushStatus,
                            Integer pushCount, String errorClass, String finishedAt, Long mailLogId) {
        return jdbc.update("UPDATE oncall_routine_notices SET status = ?, reason = ?, mail_status = ?, push_status = ?, "
                + "push_count = ?, error_class = ?, finished_at = ?, mail_log_id = ? "
                + "WHERE id = ? AND status = 'SENDING' AND claimed_at = ?", status, reason, fit(mailStatus, 255), pushStatus,
                pushCount, fit(errorClass, 120), finishedAt, mailLogId, id, claimedAt);
    }

    public int markUnknown(Long id, String claimedAt, String at) {
        return jdbc.update("UPDATE oncall_routine_notices SET status = 'UNKNOWN', reason = 'INTERRUPTED', finished_at = ? "
                + "WHERE id = ? AND status = 'SENDING' AND claimed_at = ?", at, id, claimedAt);
    }

    public List<NoticeRow> staleSending(String before, int limit) {
        return jdbc.query("SELECT " + NOTICE_COLS + " FROM oncall_routine_notices WHERE status = 'SENDING' AND claimed_at < ? "
                + "ORDER BY id LIMIT ?", NOTICE, before, limit);
    }

    public boolean existsStaleSending(String before) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM oncall_routine_notices WHERE status = 'SENDING' "
                + "AND claimed_at < ? LIMIT 1) x", Integer.class, before);
        return n != null && n > 0;
    }

    /**
     * Yeniden denenebilir e-posta bildirimlerinin (FAILED ya da e-postası iletilemeyen PARTIAL) bir sayfası — deneme hakkı bitmemiş satırlar, {@code afterId}'den sonrası (anahtar
     * kümesi). Deneme hakkı SQL'de süzülür ve sayfa sayfa okunur: hakkı biten ya da yeniden denenmeyecek eski satırlar
     * yenilerinin önünü tıkamaz.
     */
    public List<NoticeRow> retryable(String createdSince, long afterId, int maxAttempts, int limit) {
        // PARTIAL yalnız e-postası ULAŞMAMIŞSA (Notifier.mailOutcomeOf FAILED: dolu ve SENT / QUEUED / SKIPPED değil)
        return jdbc.query("SELECT " + NOTICE_COLS + " FROM oncall_routine_notices WHERE kind IN ('COMPLETE', 'HANDOVER') "
                + "AND (status = 'FAILED' OR (status = 'PARTIAL' AND mail_status IS NOT NULL AND mail_status NOT LIKE 'SENT%' "
                + "AND mail_status NOT LIKE 'QUEUED%' AND mail_status NOT LIKE 'SKIPPED%')) "
                + "AND attempts < ? AND created_at >= ? AND id > ? ORDER BY id LIMIT ?",
                NOTICE, maxAttempts, createdSince, afterId, limit);
    }

    /**
     * Yeniden denemeden vazgeçer: deneme sayısı üst sınıra çekilir (durum ve sonuç aynen kalır). Koşullu — okunan durum ve
     * deneme sayısı hâlâ yerindeyse; 1 = bu pod vazgeçti (izi o yazar).
     */
    public int giveUpRetry(Long id, String seenStatus, int seenAttempts, int maxAttempts) {
        return jdbc.update("UPDATE oncall_routine_notices SET attempts = ? WHERE id = ? AND status = ? AND attempts = ? "
                + "AND attempts < ?", maxAttempts, id, seenStatus, seenAttempts, maxAttempts);
    }

    public int reclaim(Long id, String seenStatus, int seenAttempts, String at, String by) {
        return jdbc.update("UPDATE oncall_routine_notices SET status = 'SENDING', claimed_at = ?, claimed_by = ?, "
                + "attempts = attempts + 1, finished_at = NULL WHERE id = ? AND status = ? AND attempts = ?",
                at, fit(by, 120), id, seenStatus, seenAttempts);
    }

    /** Kuyruktaki (421) e-postanın sonucu — okunan durum + posta durumu hâlâ yerindeyse. */
    public int settleQueuedMail(Long id, String seenStatus, String seenMail, String status, String reason, String mailStatus) {
        return jdbc.update("UPDATE oncall_routine_notices SET status = ?, reason = ?, mail_status = ? "
                + "WHERE id = ? AND status = ? AND mail_status = ?", status, reason, fit(mailStatus, 255), id, seenStatus, seenMail);
    }

    /** Kuyruktaki (421) e-postalı bildirimler — yönetici çözüm süresi e-postası ({@code SLA_MGR}) dahil (inceleme 2026-12-11 B6). */
    public List<NoticeRow> queuedMails(String createdSince, int limit) {
        return jdbc.query("SELECT " + NOTICE_COLS + " FROM oncall_routine_notices WHERE kind IN ('COMPLETE', 'HANDOVER', 'SLA_MGR') "
                + "AND mail_status LIKE 'QUEUED%' AND mail_log_id IS NOT NULL AND created_at >= ? ORDER BY id LIMIT ?",
                NOTICE, createdSince, limit);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // İstatistik (gruplu SQL)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Aralıktaki DAY görevleri: görev × durum sayısı. Satır: [task_id, state, count]. */
    public List<Object[]> taskStateCounts(Long teamId, String from, String to) {
        return jdbc.query("SELECT task_id, state, COUNT(*) AS n FROM oncall_routine_items WHERE team_id = ? AND due_day >= ? "
                + "AND due_day <= ? GROUP BY task_id, state", (rs, n) -> new Object[] {rs.getString(1), rs.getString(2),
                rs.getInt(3)}, teamId, from, to);
    }

    /** Aralıktaki görevlerin son başlık / bölüm / sıklık anlık görüntüsü (görev başına en yeni satır). */
    public List<Object[]> taskTitles(Long teamId, String from, String to) {
        return jdbc.query("SELECT i.task_id, i.title, i.section_title, i.frequency FROM oncall_routine_items i "
                + "WHERE i.team_id = ? AND i.id IN (SELECT MAX(x.id) FROM oncall_routine_items x WHERE x.team_id = ? "
                + "AND x.due_day >= ? AND x.due_day <= ? GROUP BY x.task_id)",
                (rs, n) -> new Object[] {rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)},
                teamId, teamId, from, to);
    }

    /** DONE satırları: [task_id, state_at, state_by_id, state_by_name] — en çok {@code limit}, en yeni önce. */
    public List<Object[]> doneRows(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT task_id, state_at, state_by_id, state_by_name FROM oncall_routine_items WHERE team_id = ? "
                + "AND due_day >= ? AND due_day <= ? AND state = 'DONE' ORDER BY state_at DESC, id DESC LIMIT ?",
                (rs, n) -> new Object[] {rs.getString(1), rs.getString(2), lng(rs, "state_by_id"), rs.getString(4)},
                teamId, from, to, limit);
    }

    /** Kişi başına işaretlenen görev: [state_by_id, state_by_name, count]. */
    public List<Object[]> itemsDoneByPerson(Long teamId, String from, String to) {
        return jdbc.query("SELECT state_by_id, MAX(state_by_name) AS nm, COUNT(*) AS n FROM oncall_routine_items WHERE team_id = ? "
                + "AND due_day >= ? AND due_day <= ? AND state = 'DONE' AND state_by_id IS NOT NULL GROUP BY state_by_id",
                (rs, n) -> new Object[] {lng(rs, "state_by_id"), rs.getString("nm"), rs.getInt("n")}, teamId, from, to);
    }

    /** Görev başına sorun sayısı ve kişi başına açılan sorun. */
    public List<Object[]> problemCountsByTask(Long teamId, String from, String to) {
        return jdbc.query("SELECT task_id, COUNT(*) AS n FROM oncall_routine_problems WHERE team_id = ? AND routine_day >= ? "
                + "AND routine_day <= ? AND task_id IS NOT NULL GROUP BY task_id",
                (rs, n) -> new Object[] {rs.getString(1), rs.getInt(2)}, teamId, from, to);
    }

    public List<Object[]> problemsByCreator(Long teamId, String from, String to) {
        return jdbc.query("SELECT created_by_id, COUNT(*) AS n FROM oncall_routine_problems WHERE team_id = ? AND routine_day >= ? "
                + "AND routine_day <= ? AND created_by_id IS NOT NULL GROUP BY created_by_id",
                (rs, n) -> new Object[] {lng(rs, "created_by_id"), rs.getInt(2)}, teamId, from, to);
    }

    /** Dışa aktarım: aralıktaki görev satırları (en çok {@code limit}). */
    public List<Object[]> exportItems(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT due_day, period_kind, period_key, section_title, title, state, state_by_name, state_at, "
                + "skip_reason, note, measure_value, measure_alert, verified_signal, verified_value, approved_by_name, "
                + "approved_at, steps_json, evidence_json, signals_json FROM oncall_routine_items WHERE team_id = ? "
                + "AND due_day >= ? AND due_day <= ? "
                + "ORDER BY due_day, id LIMIT ?", (rs, n) -> new Object[] {rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), rs.getString(11), rs.getObject(12), rs.getString(13), lng(rs, "verified_value"),
                rs.getString(15), rs.getString(16), rs.getString(17), rs.getString(18), rs.getString(19)},
                teamId, from, to, limit);
    }

    /**
     * "Sorunlar ve notlar" paneli (2026-12-10): aralıkta notu ya da atlama gerekçesi olan görev satırları (son gün
     * {@code idx_ori_due} ile; en çok {@code limit}).
     */
    public List<OnCallRoutinePlan.Row> notedItems(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT " + ITEM_COLS + " FROM oncall_routine_items WHERE team_id = ? AND due_day >= ? AND due_day <= ? "
                + "AND (note IS NOT NULL OR skip_reason IS NOT NULL) ORDER BY due_day DESC, id LIMIT ?", ITEM, teamId, from, to, limit);
    }

    /** Panel: aralıkta açılan, aralıkta çözülen ya da hâlâ açık sorunlar (takım önekli dizinler; en çok {@code limit}). */
    public List<ProblemRow> problemsAround(Long teamId, String from, String to, int limit) {
        return jdbc.query("SELECT " + PROBLEM_COLS + " FROM oncall_routine_problems WHERE team_id = ? AND ("
                + "(routine_day >= ? AND routine_day <= ?) OR (resolved_day >= ? AND resolved_day <= ?) OR status = 'OPEN') "
                + "ORDER BY id DESC LIMIT ?", PROBLEM, teamId, from, to, from, to, limit);
    }

    /** Panel: aralıkla örtüşen devir dönemleri (en yenisi önce; en çok {@code limit}). */
    public List<HandoverRow> handoversOverlapping(Long teamId, String fromStamp, String toStamp, int limit) {
        return jdbc.query("SELECT " + HANDOVER_COLS + " FROM oncall_routine_handovers WHERE team_id = ? AND period_start < ? "
                + "AND period_end > ? ORDER BY period_start DESC LIMIT ?", HANDOVER, teamId, toStamp, fromStamp, limit);
    }

    public int countItems(Long teamId, String from, String to) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_items WHERE team_id = ? AND due_day >= ? "
                + "AND due_day <= ?", Integer.class, teamId, from, to);
        return n == null ? 0 : n;
    }

    /** Yönetici özeti: takım × durum sayısı (aralık). Satır: [team_id, status, count]. */
    public List<Object[]> dayStatusCounts(String from, String to) {
        return jdbc.query("SELECT team_id, status, COUNT(*) AS n FROM oncall_routine_days WHERE routine_day >= ? AND routine_day <= ? "
                + "GROUP BY team_id, status", (rs, n) -> new Object[] {lng(rs, "team_id"), rs.getString(2), rs.getInt(3)}, from, to);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yaşam döngüsü
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Takım rutininin tabloları, SİLME SIRASIYLA (görseller → sorunlar → … → takım satırı). Takım silme ve kalıcı silme
     * (2026-12-12) aynı listeyi kullanır — yeni bir rutin tablosu buraya eklenir.
     */
    public static final List<String> ROUTINE_TABLES = List.of(
            "oncall_routine_share_recipients", "oncall_routine_shares", "oncall_routine_problem_comments",
            "oncall_routine_problem_images", "oncall_routine_problems", "oncall_routine_item_images", "oncall_routine_items",
            "oncall_routine_events", "oncall_routine_notices", "oncall_routine_handovers", "oncall_routine_assignments",
            "oncall_routine_shift_notes", "oncall_routine_days", "oncall_routine_template_versions", "oncall_routine_teams");

    /**
     * Kalıcı silmede (2026-12-12) ek olarak silinenler: aylık uyum raporu ayarı ve gönderim kayıtları — rutinin kendi
     * verisi. Denetim izi PDF kayıt defteri ({@code oncall_routine_audit_reports}) KALIR: daha önce indirilmiş PDF'ler
     * doğrulanabilmeli (yalnız rapor no, aralık, özet; içerik yok — kendi saklama kuralı temizler).
     */
    public static final List<String> PURGE_EXTRA_TABLES = List.of(
            "oncall_routine_report_settings", "oncall_routine_monthly_reports");

    /** Takım silinince tüm rutin satırları (sıra: görseller → sorunlar → … → takım satırı). */
    public void deleteForTeam(Long teamId) {
        for (String t : ROUTINE_TABLES) jdbc.update("DELETE FROM " + t + " WHERE team_id = ?", teamId);
    }

    /**
     * Rutinin KALICI silinmesi (2026-12-12): {@link #ROUTINE_TABLES} + {@link #PURGE_EXTRA_TABLES}; takımın kendisine
     * dokunulmaz. Çağıranın işleminde (takım satırı önce kilitlenmiş olmalı) koşar. Dönüş: kısa tablo adı → silinen satır
     * sayısı (ekleme sırasıyla; denetim kaydı için — içerik değil).
     */
    public Map<String, Integer> purgeForTeam(Long teamId) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String t : PURGE_EXTRA_TABLES) counts.put(shortTable(t), jdbc.update("DELETE FROM " + t + " WHERE team_id = ?", teamId));
        for (String t : ROUTINE_TABLES) counts.put(shortTable(t), jdbc.update("DELETE FROM " + t + " WHERE team_id = ?", teamId));
        return counts;
    }

    static String shortTable(String table) {
        return table.startsWith("oncall_routine_") ? table.substring("oncall_routine_".length()) : table;
    }

    /** Takım silme etkisi: [configured, tasks_active, days, open_problems]. */
    public Map<String, Object> impact(Long teamId) {
        Map<String, Object> m = new LinkedHashMap<>();
        TeamRow t = team(teamId);
        m.put("configured", t != null && t.configured());
        m.put("tasks_active", t == null ? 0 : t.tasksActive());
        Integer days = jdbc.queryForObject("SELECT COUNT(*) FROM oncall_routine_days WHERE team_id = ?", Integer.class, teamId);
        m.put("days", days == null ? 0 : days);
        m.put("open_problems", countProblems(teamId, OnCallRoutineCodes.PROBLEM_OPEN));
        return m;
    }

    // ── yardımcılar ──────────────────────────────────────────────────────────────────────────────

    static String marks(int n) {
        StringJoiner j = new StringJoiner(", ");
        for (int i = 0; i < n; i++) j.add("?");
        return j.toString();
    }

    static String fit(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }

    static Long lng(ResultSet rs, String col) throws SQLException {
        Object o = rs.getObject(col);
        return o instanceof Number n ? Long.valueOf(n.longValue()) : null;
    }

    static int num(ResultSet rs, String col) throws SQLException {
        Object o = rs.getObject(col);
        return o instanceof Number n ? n.intValue() : 0;
    }

    static Integer intOrNull(ResultSet rs, String col) throws SQLException {
        Object o = rs.getObject(col);
        return o instanceof Number n ? Integer.valueOf(n.intValue()) : null;
    }
}
