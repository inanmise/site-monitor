package com.sitemonitor.service.dbquery;

import com.sitemonitor.controller.DbQueryApiException;
import com.sitemonitor.controller.SessionScope;
import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.model.DbQueryMonitor;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.repository.DbQueryMonitorRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.SecretCipher;
import com.sitemonitor.service.SsrfGuard;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Kayıtlı veritabanı bağlantıları (2026-10-31, veritabanı sorgu izlemesi) — doğrulama, kalıcılık ve API biçimi.
 *
 * <p><b>Takım belgesi.</b> Okuma: kendi takım kapsamı ({@link SessionScope#canView} — üyelik / yönetim / görüş, global
 * görüntüleyici) ya da takımı işletebilme; erişim paylaşımı ve 7/24 operatörlüğü bağlantıyı AÇMAZ (bir takımın bağlantısını
 * başka takım göremez). Yazma: takımı KENDİ kapsamıyla işletebilmek ({@link SessionScope#canOperateTeamOwn}; kullanıcı
 * kararı — izleme düzenleyebilen takım üyesi yönetir); izin ({@code monitoring.crud/edit}) denetleyicide sorulur.
 *
 * <p><b>Parola.</b> Yalnız değişince yazılır ({@code SecretCipher}, {@code enc:v1:}); boş / gelmeyen parola mevcut değeri
 * korur, {@code password_clear: true} siler. API'den asla dönmez ({@code password_set}); denetim ayrıntısına girmez.
 *
 * <p><b>Bağlantı adresi.</b> JDBC URL kullanıcıdan alınmaz; alanlar biçimce doğrulanır (ad / IP — şema, yol, boşluk, ';'
 * yok) ve {@link SsrfGuard} ile çözülüp politika denetiminden geçer (meta veri / döngü / iç ağ kuralları ayardan).
 *
 * <p><b>Kullanılan bağlantı.</b> Silinemez (409 {@code DBQUERY_CONNECTION_IN_USE} + izlemeler); takımı değiştirilemez
 * (izleme ve bağlantı aynı takımda kalmalı); türü değişirse onu kullanan her izlemenin sorgusu yeni türle yeniden denetlenir.
 */
@Slf4j
@Service
public class DbConnectionProfileService {

    public static final int MAX_NAME = 120, MAX_HOST = 253, MAX_DATABASE = 128, MAX_USERNAME = 128,
            MAX_PASSWORD = 512, MAX_DESCRIPTION = 500, MAX_INSTANCE = 64;
    public static final int MIN_CONNECT_MS = 1_000, MAX_CONNECT_MS = 30_000, DEFAULT_CONNECT_MS = 10_000;
    public static final List<String> PG_SSL_MODES = List.of("disable", "prefer", "require", "verify-full");
    /** V-B: MySQL / MariaDB TLS kipleri, zayıftan güçlüye (MariaDB Connector/J {@code sslMode}). */
    public static final List<String> MYSQL_SSL_MODES = DbJdbcUrls.MYSQL_SSL_MODES;
    /** "Kullanılan tablolar" listesinin tavanı (izlemelerin sorgularından birleşik). */
    static final int MAX_TABLES_USED = 100;

    private static final Pattern HOSTNAME = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private static final Pattern DATABASE = Pattern.compile("[A-Za-z0-9_.$#-]{1,128}");
    private static final Pattern MYSQL_DATABASE = Pattern.compile("[A-Za-z0-9_$-]{1," + DbJdbcUrls.MYSQL_MAX_DB + "}");
    private static final Pattern INSTANCE = Pattern.compile("[A-Za-z0-9_$#-]{1,64}");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final DbConnectionProfileRepository repo;
    private final DbQueryMonitorRepository monitorRepo;
    private final TeamRepository teamRepo;
    private final SecretCipher secretCipher;
    private final SsrfGuard ssrfGuard;

    /** Takım satırı kilidi (ad tekilliği yarışı) — yokken (elle kurulan testler) kilitsiz. */
    @Autowired(required = false)
    private JdbcTemplate jdbc;

    public DbConnectionProfileService(DbConnectionProfileRepository repo, DbQueryMonitorRepository monitorRepo,
                                      TeamRepository teamRepo, SecretCipher secretCipher, SsrfGuard ssrfGuard) {
        this.repo = repo;
        this.monitorRepo = monitorRepo;
        this.teamRepo = teamRepo;
        this.secretCipher = secretCipher;
        this.ssrfGuard = ssrfGuard;
    }

    void setJdbc(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** V-A: kimlik devresi + günlük sınır + parola süresi (yokken — elle kurulan testler — atlanır). */
    @Autowired(required = false)
    private DbConnectionGuard connGuard;

    void setConnectionGuard(DbConnectionGuard guard) { this.connGuard = guard; }

    // ── Kapsam ───────────────────────────────────────────────────────────────

    /** Bağlantıyı GÖREBİLİR mi — kendi kapsamı ya da takımı işletebilme; paylaşım ve 7/24 AÇMAZ. */
    public static boolean canRead(HttpSession session, Long teamId) {
        return teamId != null && (SessionScope.canView(session, teamId) || SessionScope.canOperateTeamOwn(session, teamId));
    }

    /** Bağlantıyı YAZABİLİR / KULLANABİLİR mi — takımı kendi kapsamıyla işletebilmek. */
    public static boolean canWrite(HttpSession session, Long teamId) {
        return teamId != null && SessionScope.canOperateTeamOwn(session, teamId);
    }

    /** Oturumun görebildiği bağlantılar; {@code teamId} verilirse yalnız o takım (görülemiyorsa boş — çağıran 403 der). */
    public List<DbConnectionProfile> visible(HttpSession session, Long teamId) {
        if (teamId != null) return canRead(session, teamId) ? repo.findByTeamIdOrderByNameAsc(teamId) : List.of();
        if (SessionScope.isGlobalViewer(session)) return repo.findAllByOrderByNameAsc();
        Set<Long> teams = new LinkedHashSet<>();
        if (SessionScope.viewTeamIds(session) != null) teams.addAll(SessionScope.viewTeamIds(session));
        if (SessionScope.manageTeamIds(session) != null) teams.addAll(SessionScope.manageTeamIds(session));
        teams.addAll(SessionScope.memberTeamIds(session));
        Long primary = SessionScope.primaryTeamId(session);
        if (primary != null) teams.add(primary);
        teams.removeIf(Objects::isNull);
        return teams.isEmpty() ? List.of() : repo.findByTeamIdInOrderByNameAsc(teams);
    }

    // ── Yazma ────────────────────────────────────────────────────────────────

    /** Oluşturur; yetki (takım) burada, izin denetleyicide. */
    @Transactional
    public DbConnectionProfile create(Map<String, Object> body, HttpSession session, String actor, String actorName) {
        Long teamId = longOf(body.get("team_id"));
        if (teamId == null) throw DbQueryApiException.field(null, "team_id",
                Msg.t("Takım seçin — bağlantı bir takımın belgesidir.", "Choose a team — a connection belongs to a team."));
        if (!canWrite(session, teamId)) throw new SecurityException(Msg.t(
                "Bu takıma bağlantı ekleme yetkiniz yok.", "You can't add a connection to this team."));
        if (!teamRepo.existsById(teamId)) throw DbQueryApiException.field(null, "team_id",
                Msg.t("Seçilen takım bulunamadı — geçerli bir takım seçin.", "The selected team doesn't exist — choose a valid team."));
        DbConnectionProfile p = new DbConnectionProfile();
        p.setTeamId(teamId);
        apply(p, body, true);
        validate(p, body, true, null);
        lockTeam(teamId);
        if (repo.existsDuplicate(p.getName(), teamId, null)) throw duplicateName();
        String now = ISO.format(Instant.now());
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        p.setCreatedBy(actor);
        p.setCreatedByName(actorName);
        p.setUpdatedBy(actor);
        p.setUpdatedByName(actorName);
        return repo.save(p);
    }

    /**
     * Gövdede GELEN alanları uygular (kısmi PUT). Değişmeyen alan yeniden doğrulanmaz değil — birleşik kayıt BÜTÜN olarak
     * doğrulanır (tür / adres / kimlik birlikte anlamlı); yalnız host değişince ağ politikası (SSRF) yeniden sorulur.
     */
    @Transactional
    public Updated update(Long id, Map<String, Object> body, HttpSession session, String actor, String actorName) {
        DbConnectionProfile p = repo.findById(id).orElseThrow(() -> new java.util.NoSuchElementException(
                Msg.t("Bağlantı bulunamadı; silinmiş olabilir. Listeyi yenileyin.", "The connection wasn't found; it may have been deleted. Refresh the list.")));
        if (!canWrite(session, p.getTeamId())) {
            if (!canRead(session, p.getTeamId())) throw new java.util.NoSuchElementException(
                    Msg.t("Bağlantı bulunamadı; silinmiş olabilir. Listeyi yenileyin.", "The connection wasn't found; it may have been deleted. Refresh the list."));
            throw new SecurityException(Msg.t("Bu takımın bağlantısını düzenleme yetkiniz yok.", "You can't edit this team's connection."));
        }
        DbConnectionProfile before = copyOf(p);
        DbConnectionProfile next = copyOf(p);
        Long newTeam = body.containsKey("team_id") ? longOf(body.get("team_id")) : p.getTeamId();
        if (newTeam == null) newTeam = p.getTeamId();
        List<DbQueryMonitor> users = monitorRepo.findByProfileId(id);
        if (!newTeam.equals(p.getTeamId())) {
            if (!users.isEmpty()) throw inUse(users, Msg.t(
                    "Bu bağlantıyı kullanan izlemeler var; takımı değiştirilemez (izleme ve bağlantı aynı takımda kalmalı). Önce izlemeleri başka bağlantıya geçirin.",
                    "Monitors use this connection, so its team can't change (the monitor and its connection must stay in the same team). Move the monitors to another connection first."));
            if (!canWrite(session, newTeam)) throw new SecurityException(Msg.t(
                    "Bağlantıyı bu takıma taşıma yetkiniz yok.", "You can't move the connection to this team."));
            if (!teamRepo.existsById(newTeam)) throw DbQueryApiException.field(null, "team_id",
                    Msg.t("Seçilen takım bulunamadı — geçerli bir takım seçin.", "The selected team doesn't exist — choose a valid team."));
            next.setTeamId(newTeam);
        }
        apply(next, body, false);
        validate(next, body, false, before);
        requirePasswordForNewTarget(before, next, body);
        if (!Objects.equals(before.getDbType(), next.getDbType()) && !users.isEmpty()) {
            requireMonitorsStillValid(users, DbType.parse(next.getDbType()));
        }
        lockTeam(next.getTeamId());
        if ((!next.getName().equalsIgnoreCase(before.getName()) || !newTeam.equals(before.getTeamId()))
                && repo.existsDuplicate(next.getName(), next.getTeamId(), id)) throw duplicateName();
        copyEditable(next, p);
        p.setUpdatedAt(ISO.format(Instant.now()));
        p.setUpdatedBy(actor);
        p.setUpdatedByName(actorName);
        DbConnectionProfile saved = repo.save(p);
        // Parola varlık kaydıyla YAZILMAZ (updatable = false, inceleme 2026-10-31 D4) — yalnız gerçekten değiştiyse (yeni değer ya
        // da temizleme) hedefli UPDATE; değişmediyse araya giren yeniden şifreleme (anahtar döndürme) korunur.
        boolean passwordChanged = !Objects.equals(before.getPasswordEnc(), next.getPasswordEnc());
        if (passwordChanged) repo.updatePasswordEnc(id, next.getPasswordEnc());
        // V-A: parola değişti — kimlik devresi kapanır, sayaç sıfırlanır, parola süresi yeniden okunur
        if (passwordChanged && connGuard != null) connGuard.onPasswordChanged(id);
        else if (accountChanged(before, next) && before.getPasswordExpiryState() != null) {
            // Hesap / hedef değişti (parolasız bağlantı): eski hesabın parola süresi bu bağlantıyı tanımlamaz
            repo.recordPasswordExpiry(id, null, null, null);
            saved.setPasswordExpiryState(null);
            saved.setPasswordExpiresAt(null);
            saved.setPasswordExpiryCheckedAt(null);
        }
        // r177 (Ö-1): hesap / hedef değişti — eski hesabın yetki özeti bu bağlantıyı TANIMLAMAZ (yazabilen hesap kipi onu okur);
        // bir sonraki "Bağlantıyı dene" yeniden yazar
        if (accountChanged(before, next) && before.getLastPrivilegesJson() != null) {
            repo.recordPrivileges(id, null);
            saved.setLastPrivilegesJson(null);
        }
        return new Updated(before, saved);
    }

    /** Güncelleme sonucu: önceki hâl (denetim farkı) + kaydedilen. */
    public record Updated(DbConnectionProfile before, DbConnectionProfile saved) {}

    /** Kalıcı siler; kullanan izleme varsa 409. Dönüş: silinen kayıt (denetim için). */
    @Transactional
    public DbConnectionProfile delete(Long id, HttpSession session) {
        DbConnectionProfile p = repo.findById(id).orElseThrow(() -> new java.util.NoSuchElementException(
                Msg.t("Bağlantı bulunamadı; silinmiş olabilir. Listeyi yenileyin.", "The connection wasn't found; it may have been deleted. Refresh the list.")));
        if (!canWrite(session, p.getTeamId())) {
            if (!canRead(session, p.getTeamId())) throw new java.util.NoSuchElementException(
                    Msg.t("Bağlantı bulunamadı; silinmiş olabilir. Listeyi yenileyin.", "The connection wasn't found; it may have been deleted. Refresh the list."));
            throw new SecurityException(Msg.t("Bu takımın bağlantısını silme yetkiniz yok.", "You can't delete this team's connection."));
        }
        List<DbQueryMonitor> users = monitorRepo.findByProfileId(id);
        if (!users.isEmpty()) throw inUse(users, Msg.t(
                "Bu bağlantıyı kullanan " + users.size() + " izleme var; önce izlemeleri başka bağlantıya geçirin ya da silin.",
                users.size() + " monitor(s) use this connection; move them to another connection or delete them first."));
        repo.delete(p);
        return p;
    }

    /** Kaydedilmiş bağlantıyı okur (kapsam kontrolüyle); görülemiyorsa 404. */
    public DbConnectionProfile requireReadable(Long id, HttpSession session) {
        DbConnectionProfile p = id == null ? null : repo.findById(id).orElse(null);
        if (p == null || !canRead(session, p.getTeamId())) throw new java.util.NoSuchElementException(
                Msg.t("Bağlantı bulunamadı; silinmiş olabilir ya da görme yetkiniz yok. Listeyi yenileyin.",
                        "The connection wasn't found; it may have been deleted or you can't see it. Refresh the list."));
        return p;
    }

    /** Kaydedilmiş bağlantıyı KULLANMAK (denemek) için okur — yazma kapsamı; görülemiyorsa 404, görülüp kullanılamıyorsa 403. */
    public DbConnectionProfile requireUsable(Long id, HttpSession session) {
        DbConnectionProfile p = requireReadable(id, session);
        if (!canWrite(session, p.getTeamId())) throw new SecurityException(Msg.t(
                "Bu bağlantıyı kullanma yetkiniz yok — yalnız bağlantının takımı kullanabilir.",
                "You can't use this connection — only the connection's team can."));
        return p;
    }

    /**
     * Kaydetmeden deneme taslağı. {@code id} gelirse kayıtlı bağlantı (yazma kapsamı) temel alınır ve gövde üstüne yazılır;
     * parola yalnız gövdede doluysa geçersiz kılınır (yoksa kayıtlı parola). Dönen kopyanın kimliği YOK — deneme sağlık
     * kolonlarına yazmaz (taslağın adresi kayıtlıdan farklı olabilir).
     */
    public Draft draft(Map<String, Object> body, HttpSession session) {
        Long id = longOf(body.get("id"));
        DbConnectionProfile base;
        if (id != null) {
            base = copyOf(requireUsable(id, session));
        } else {
            Long teamId = longOf(body.get("team_id"));
            if (teamId == null) throw DbQueryApiException.field(null, "team_id",
                    Msg.t("Takım seçin — bağlantı bir takımın belgesidir.", "Choose a team — a connection belongs to a team."));
            if (!canWrite(session, teamId)) throw new SecurityException(Msg.t(
                    "Bu takımın adına bağlantı deneme yetkiniz yok.", "You can't test a connection for this team."));
            base = new DbConnectionProfile();
            base.setTeamId(teamId);
        }
        DbConnectionProfile before = id != null ? copyOf(base) : null;
        apply(base, body, id == null);
        if (base.getName() == null || base.getName().isBlank()) base.setName("draft");
        validate(base, body, id == null, before);
        if (before != null) requirePasswordForNewTarget(before, base, body);
        String override = null;
        Object pw = body.get("password");
        if (pw != null && !pw.toString().isEmpty()) override = pw.toString();
        else if (Boolean.TRUE.equals(body.get("password_clear"))) override = "";
        base.setId(null);
        return new Draft(base, override);
    }

    /** Deneme taslağı: kimliksiz bağlantı + (varsa) geçersiz kılan parola. {@code toString} parolayı yazmaz. */
    public record Draft(DbConnectionProfile profile, String passwordOverride) {
        @Override public String toString() { return "Draft[" + (profile == null ? null : profile.getName()) + "]"; }
    }

    // ── API biçimi ───────────────────────────────────────────────────────────

    /** Profile satırı (dbquery-api.md §2) — parola YOK, yalnız {@code password_set}. */
    public static Map<String, Object> toApi(DbConnectionProfile p, String teamName, boolean canEdit,
                                            List<DbQueryMonitor> usedBy, Collection<String> tablesUsed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("team_id", p.getTeamId());
        m.put("team_name", teamName);
        m.put("name", p.getName());
        m.put("db_type", p.getDbType());
        m.put("host", p.getHost());
        m.put("port", p.getPort());
        m.put("database_name", p.getDatabaseName());
        m.put("oracle_mode", p.getOracleMode());
        m.put("mssql_instance", p.getMssqlInstance());
        m.put("username", p.getUsername());
        m.put("password_set", p.getPasswordEnc() != null && !p.getPasswordEnc().isBlank());
        m.put("ssl_mode", p.getSslMode());
        m.put("mssql_encrypt", p.getMssqlEncrypt());
        m.put("mssql_trust_server_certificate", p.getMssqlTrustServerCertificate());
        m.put("oracle_tcps", DbType.ORACLE.name().equals(p.getDbType()) ? Boolean.TRUE.equals(p.getOracleTcps()) : null);
        m.put("connect_timeout_ms", p.getConnectTimeoutMs());
        m.put("description", p.getDescription());
        // V-A: okuma kopyası / yüksek erişilebilirlik + günlük çalıştırma sınırı
        DbType apiType = DbType.parse(p.getDbType());
        m.put("extra_hosts", apiType == DbType.POSTGRESQL || apiType == DbType.ORACLE ? p.getExtraHosts() : null);
        m.put("pg_target_server_type", apiType == DbType.POSTGRESQL ? p.getPgTargetServerType() : null);
        m.put("mssql_read_only_intent", apiType == DbType.MSSQL ? !Boolean.FALSE.equals(p.getMssqlReadOnlyIntent()) : null);
        m.put("mssql_multi_subnet_failover", apiType == DbType.MSSQL ? Boolean.TRUE.equals(p.getMssqlMultiSubnetFailover()) : null);
        m.put("max_runs_per_day", DbConnectionGuard.limitOf(p));
        // r177: bağlantı güvenliği uyarıları (kod listesi kalıcı — ön yüz dbq.conn.sec.<KOD>)
        m.put("security_warnings", securityWarnings(p));
        m.put("created_at", p.getCreatedAt());
        m.put("created_by_name", p.getCreatedByName());
        m.put("updated_at", p.getUpdatedAt());
        m.put("updated_by_name", p.getUpdatedByName());
        m.put("can_edit", canEdit);
        List<DbQueryMonitor> users = usedBy == null ? List.of() : usedBy;
        m.put("health", health(p, !users.isEmpty()));
        List<Map<String, Object>> refs = new ArrayList<>();
        for (DbQueryMonitor u : users) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", u.getId());
            r.put("name", u.getName());
            r.put("active", !Boolean.FALSE.equals(u.getActive()));
            refs.add(r);
        }
        m.put("used_by", refs);
        m.put("tables_used", tablesUsed == null ? List.of() : List.copyOf(tablesUsed));
        return m;
    }

    /**
     * Sağlık özeti. {@code state}: en yeni sinyal (izleme kullanımı ya da elle deneme) başarısızsa {@code failing}; başarılıysa
     * izleme bağı varsa {@code ok}, yoksa {@code unused}; hiç sinyal yoksa {@code untested}. "Bilinmiyor" asla "ok" değildir.
     */
    public static Map<String, Object> health(DbConnectionProfile p, boolean used) {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("last_test_at", p.getLastTestAt());
        h.put("last_test_ok", p.getLastTestOk());
        h.put("last_test_ms", p.getLastTestMs());
        h.put("last_test_error", p.getLastTestError());
        h.put("server_version", p.getServerVersion());
        h.put("last_used_at", p.getLastUsedAt());
        h.put("last_ok_at", p.getLastOkAt());
        h.put("last_error_at", p.getLastErrorAt());
        h.put("last_error", p.getLastError());
        h.put("last_duration_ms", p.getLastDurationMs());
        h.put("state", healthState(p, used));
        // r177 (Ö-1): son bağlantı denemesinin hesap yetkisi özeti — {checked, read_only, findings, checked_at}; yoksa null
        h.put("privileges", DbAccountPrivileges.fromJson(p.getLastPrivilegesJson()));
        // V-A: kimlik doğrulama devresi, hesabın parola süresi, bugünkü çalıştırma sayısı
        h.put("auth_breaker", authBreaker(p));
        h.put("password_expiry", passwordExpiry(p, Instant.now()));
        h.put("runs", runsView(p, Instant.now()));
        return h;
    }

    /** Kimlik devresi özeti: {@code open} (devre açık mı), {@code fail_count}, {@code open_at}, {@code probe_at}. */
    static Map<String, Object> authBreaker(DbConnectionProfile p) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("open", DbConnectionGuard.breakerOpen(p));
        b.put("fail_count", p.getAuthFailCount() == null ? 0 : p.getAuthFailCount());
        b.put("open_at", p.getAuthBreakerOpenAt());
        b.put("probe_at", p.getAuthBreakerProbeAt());
        return b;
    }

    /**
     * Parola süresi özeti: {@code state} EXPIRES | NEVER | UNKNOWN (hiç okunmadı / okunamadı = UNKNOWN — "süresiz" değil),
     * {@code expires_at}, {@code days_left} (İstanbul takvim günü; geçmişse negatif), {@code checked_at}.
     */
    static Map<String, Object> passwordExpiry(DbConnectionProfile p, Instant now) {
        Map<String, Object> e = new LinkedHashMap<>();
        String state = p.getPasswordExpiryState();
        if (!DbPasswordExpiry.EXPIRES.equals(state) && !DbPasswordExpiry.NEVER.equals(state)) state = DbPasswordExpiry.UNKNOWN;
        Instant exp = DbPasswordExpiry.EXPIRES.equals(state) ? DbConnectionGuard.parse(p.getPasswordExpiresAt()) : null;
        if (DbPasswordExpiry.EXPIRES.equals(state) && exp == null) state = DbPasswordExpiry.UNKNOWN;
        e.put("state", state);
        e.put("expires_at", exp == null ? null : p.getPasswordExpiresAt());
        e.put("days_left", exp == null ? null : DbPasswordExpiry.daysLeft(exp, now));
        e.put("checked_at", p.getPasswordExpiryCheckedAt());
        return e;
    }

    /**
     * Bugünkü (İstanbul) çalıştırma sayısı ve sınır — sayaç başka güne aitse 0. Sınır yoksa {@code limit} VE {@code today}
     * null: sayaç yalnız sınır tanımlıyken yazılır, kalan değer bayattır (inceleme 2026-12-24 — asla gösterilmez).
     */
    static Map<String, Object> runsView(DbConnectionProfile p, Instant now) {
        Map<String, Object> r = new LinkedHashMap<>();
        String today = java.time.LocalDate.ofInstant(now, DbPasswordExpiry.ORG_ZONE).toString();
        Integer limit = DbConnectionGuard.limitOf(p);
        int count = today.equals(p.getRunsDay()) && p.getRunsToday() != null ? p.getRunsToday() : 0;
        r.put("day", today);
        // Sınır yokken sayaç yazılmaz — bugünkü sayı bilinmez (null; asla 0 ya da bayat değer değil)
        r.put("today", limit == null ? null : count);
        r.put("limit", limit);
        r.put("reached", limit != null && count >= limit);
        return r;
    }

    /** Bağlantı güvenliği uyarı kodları (r177, H-3) — kalıcı. */
    public static final String SEC_SSL_PREFER = "SSL_PREFER_DOWNGRADE", SEC_SSL_DISABLED = "SSL_DISABLED",
            SEC_SSL_NOT_VERIFIED = "SSL_NOT_VERIFIED", SEC_MSSQL_UNENCRYPTED = "MSSQL_UNENCRYPTED",
            SEC_MSSQL_TRUST_SERVER_CERT = "MSSQL_TRUST_SERVER_CERT";
    public static final List<String> SECURITY_WARNING_CODES = List.of(SEC_SSL_PREFER, SEC_SSL_DISABLED, SEC_SSL_NOT_VERIFIED,
            SEC_MSSQL_UNENCRYPTED, SEC_MSSQL_TRUST_SERVER_CERT);

    /**
     * Bağlantının TLS zayıflıkları (r177): PostgreSQL {@code prefer} / {@code allow} (ya da boş — eski kayıtların varsayılanı)
     * şifresiz bağlantıya DÜŞEBİLİR; {@code disable} hiç şifrelemez; {@code require} şifreler ama sunucuyu doğrulamaz.
     * MSSQL şifreleme kapalı / sunucu sertifikasına körü körüne güven. Oracle yerel ağ şifrelemesi sunucuda ayarlanır —
     * uyarı üretilmez.
     */
    public static List<String> securityWarnings(DbConnectionProfile p) {
        List<String> out = new ArrayList<>();
        DbType t = DbType.parse(p.getDbType());
        if (t == DbType.POSTGRESQL) {
            String ssl = p.getSslMode() == null ? "prefer" : p.getSslMode().toLowerCase(Locale.ROOT);
            switch (ssl) {
                case "prefer", "allow" -> out.add(SEC_SSL_PREFER);
                case "disable" -> out.add(SEC_SSL_DISABLED);
                case "require" -> out.add(SEC_SSL_NOT_VERIFIED);
                default -> { }
            }
        } else if (t == DbType.MYSQL) {
            String ssl = p.getSslMode() == null ? DbJdbcUrls.MYSQL_DEFAULT_SSL : p.getSslMode().toLowerCase(Locale.ROOT);
            switch (ssl) {
                case "disable" -> out.add(SEC_SSL_DISABLED);
                case "trust" -> out.add(SEC_SSL_NOT_VERIFIED);
                default -> { }
            }
        } else if (t == DbType.MSSQL) {
            if (Boolean.FALSE.equals(p.getMssqlEncrypt())) out.add(SEC_MSSQL_UNENCRYPTED);
            else if (Boolean.TRUE.equals(p.getMssqlTrustServerCertificate())) out.add(SEC_MSSQL_TRUST_SERVER_CERT);
        }
        return out;
    }

    static String healthState(DbConnectionProfile p, boolean used) {
        String okAt = p.getLastOkAt();
        String errAt = p.getLastErrorAt();
        String testAt = p.getLastTestAt();
        // En yeni sinyal: [zaman, başarılı mı]
        String latest = null;
        Boolean latestOk = null;
        if (okAt != null) { latest = okAt; latestOk = true; }
        if (errAt != null && (latest == null || errAt.compareTo(latest) > 0)) { latest = errAt; latestOk = false; }
        if (testAt != null && p.getLastTestOk() != null && (latest == null || testAt.compareTo(latest) > 0)) {
            latest = testAt;
            latestOk = p.getLastTestOk();
        }
        if (latest == null) return "untested";
        if (!latestOk) return "failing";
        return used ? "ok" : "unused";
    }

    /** İzlemelerin sorgularından okunan tablolar (guard AST'si) — birleşik, sıralı, ≤ 100; çözülemeyen sorgu atlanır. */
    public static List<String> tablesUsed(DbConnectionProfile p, List<DbQueryMonitor> users) {
        DbType type = DbType.parse(p.getDbType());
        Set<String> out = new TreeSet<>();
        if (type == null || users == null) return List.of();
        for (DbQueryMonitor m : users) {
            if (m.getSqlText() == null || m.getSqlText().isBlank()) continue;
            try {
                DbQuerySqlGuard.Result r = DbQuerySqlGuard.check(m.getSqlText(), type);
                if (r != null && r.tables() != null) {
                    for (String t : r.tables()) {
                        if (t != null && !t.isBlank()) out.add(t);
                        if (out.size() >= MAX_TABLES_USED) break;
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Bağlantı tablo özeti: izleme {} sorgusu çözümlenemedi: {}", m.getId(), e.getClass().getSimpleName());
            }
            if (out.size() >= MAX_TABLES_USED) break;
        }
        return List.copyOf(out);
    }

    // ── Bağlantı sağlık kartı (2026-11-05, dbq2 A4) ────────────────────────────

    /**
     * Bağlantı sağlığını gösteren hata kodları (dbq2 inceleme D4): ulaşılamadı, DNS, zaman aşımı, kimlik, sürücü / protokol,
     * hedef engellendi. SQL hatası, güvenlik reddi (yazabilen hesap), parola çözülemedi bağlantı başarısızlığı SAYILMAZ.
     */
    public static final java.util.Set<String> CONNECTION_CODES = java.util.Set.of(DbQueryErrors.DB_UNREACHABLE,
            DbQueryErrors.DB_DNS, DbQueryErrors.DB_TIMEOUT, DbQueryErrors.DB_AUTH, DbQueryErrors.DB_DRIVER,
            DbQueryErrors.DB_BLOCKED);

    /** Sağlık kartında listelenen en çok izleme (toplam {@code monitor_count}'ta). */
    public static final int HEALTH_MAX_MONITORS = 100;
    /** Sağlık kartının sayım penceresi. */
    public static final long HEALTH_WINDOW_SECONDS = 24 * 3600L;

    /**
     * Bağlantının sağlık kartı ({@code GET …/connections/{id}/health}): onu kullanan izlemeler (≤ {@value #HEALTH_MAX_MONITORS},
     * ada göre, son çalıştırma durumuyla), son 24 saatin çalıştırma sayısı / başarısızlığı / ortalama süresi, son başarı ve
     * son hata ("son durum" yalnız zamanlanmış çalıştırmalardan; başarısızlık yalnız bağlantı sınıfı kodlar —
     * {@link #CONNECTION_CODES}, diğerleri {@code other_failed_24h}). SABİT sorgu sayısı (izleme sayısından bağımsız): son durumlar (tek LATERAL), 24 sa toplamı (tek gruplama), son
     * hatanın kodu (sağlık kolonundaki zamanla EŞİT satır — dizinli eşitlik). İzleme yoksa sorgu yok. Okunamayan parça
     * {@code null} yazılır — "bilinmiyor" asla "sorun yok" değildir. Satır VERİSİ yok; hata metinleri yazılırken maskelidir.
     *
     * @param users bağlantıyı kullanan izlemeler (çağıran tek sorguyla okur)
     */
    public static Map<String, Object> healthReport(DbConnectionProfile p, List<DbQueryMonitor> users,
                                                   com.sitemonitor.repository.DbQueryCheckRepository checks, Instant now) {
        List<DbQueryMonitor> sorted = new ArrayList<>(users == null ? List.of() : users);
        sorted.sort(java.util.Comparator.comparing((DbQueryMonitor m) -> m.getName() == null ? "" : m.getName(),
                String.CASE_INSENSITIVE_ORDER).thenComparing(m -> m.getId() == null ? 0L : m.getId()));
        List<Long> ids = new ArrayList<>();
        for (DbQueryMonitor m : sorted) if (m.getId() != null) ids.add(m.getId());
        Map<Long, String> status = new java.util.HashMap<>();
        boolean statusRead = true;
        Long runs = 0L, failed = 0L, avgMs = null, otherFailed = 0L;
        boolean statsRead = true;
        String runErrorCode = null;
        if (!ids.isEmpty()) {
            List<Long> shown = ids.size() > HEALTH_MAX_MONITORS ? ids.subList(0, HEALTH_MAX_MONITORS) : ids;
            try {
                for (Object[] r : checks.latestStatusFor(shown)) {
                    if (r != null && r.length >= 2 && r[0] instanceof Number n) status.put(n.longValue(), r[1] == null ? null : r[1].toString());
                }
            } catch (RuntimeException e) {
                statusRead = false;
                log.warn("Bağlantı sağlığı: izlemelerin son durumu okunamadı (#{}): {}", p.getId(), e.getClass().getSimpleName());
            }
            try {
                String since = ISO.format(now.minusSeconds(HEALTH_WINDOW_SECONDS));
                List<Object[]> agg = checks.connectionRunStats(ids, since, CONNECTION_CODES);
                Object[] row = agg == null || agg.isEmpty() ? null : agg.get(0);
                runs = row != null && row[0] instanceof Number n ? n.longValue() : 0L;
                failed = row != null && row.length > 1 && row[1] instanceof Number n ? n.longValue() : 0L;
                avgMs = row != null && row.length > 2 && row[2] instanceof Number n ? Math.round(n.doubleValue()) : null;
                otherFailed = row != null && row.length > 3 && row[3] instanceof Number n ? n.longValue() : 0L;
            } catch (RuntimeException e) {
                statsRead = false;
                log.warn("Bağlantı sağlığı: 24 saatlik çalıştırma özeti okunamadı (#{}): {}", p.getId(), e.getClass().getSimpleName());
            }
            if (p.getLastErrorAt() != null) {
                try {
                    List<String> codes = checks.failureReasonsAt(ids, p.getLastErrorAt());
                    if (codes != null) for (String c : codes) if (c != null && !c.isBlank()) { runErrorCode = c; break; }
                } catch (RuntimeException e) {
                    log.debug("Bağlantı sağlığı: son hatanın kodu okunamadı (#{}): {}", p.getId(), e.getClass().getSimpleName());
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (DbQueryMonitor m : sorted) {
            if (rows.size() >= HEALTH_MAX_MONITORS) break;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", m.getId());
            r.put("name", m.getName());
            r.put("active", !Boolean.FALSE.equals(m.getActive()));
            r.put("status", statusRead ? status.get(m.getId()) : null);
            rows.add(r);
        }
        out.put("monitors", rows);
        out.put("monitor_count", sorted.size());
        out.put("status_read", statusRead);
        out.put("runs_24h", statsRead ? runs : null);
        out.put("failed_24h", statsRead ? failed : null);
        // Bağlantı sağlamken biten hatalar (SQL hatası, güvenlik reddi, parola çözülemedi …) — bağlantı başarısızlığı değil
        out.put("other_failed_24h", statsRead ? otherFailed : null);
        Double pct = null;
        // Bağlantı hatası varken ASLA 100 (AvailabilityMath; kapı incelemesi 2026-11-15)
        if (statsRead && runs != null && runs > 0) pct = successPct(runs, failed == null ? 0L : failed);
        out.put("success_pct", pct);
        out.put("avg_duration_ms", statsRead && runs != null && runs > 0 ? avgMs : null);
        // Son başarı: izleme kullanımı ya da başarılı deneme — hangisi yeniyse
        String lastOk = p.getLastOkAt();
        if (Boolean.TRUE.equals(p.getLastTestOk()) && p.getLastTestAt() != null
                && (lastOk == null || p.getLastTestAt().compareTo(lastOk) > 0)) lastOk = p.getLastTestAt();
        out.put("last_ok_at", lastOk);
        // Son hata: izleme çalıştırması (kod = kontrol satırının failure_reason'ı) ya da başarısız deneme (kod yok)
        Map<String, Object> lastError = null;
        if (p.getLastErrorAt() != null) {
            lastError = new LinkedHashMap<>();
            lastError.put("at", p.getLastErrorAt());
            lastError.put("code", runErrorCode);
            lastError.put("message", p.getLastError());
            // Kod biliniyorsa: bağlantı sınıfı mı (false = sorgu / güvenlik hatası, bağlantı sağlam); bilinmiyorsa null
            lastError.put("connection_class", runErrorCode == null ? null : CONNECTION_CODES.contains(runErrorCode));
        }
        if (Boolean.FALSE.equals(p.getLastTestOk()) && p.getLastTestAt() != null
                && (lastError == null || p.getLastTestAt().compareTo(String.valueOf(lastError.get("at"))) > 0)) {
            lastError = new LinkedHashMap<>();
            lastError.put("at", p.getLastTestAt());
            lastError.put("code", null);
            lastError.put("message", p.getLastTestError());
        }
        out.put("last_error", lastError);
        out.put("unused", sorted.isEmpty());
        return out;
    }

    /** Bağlantı başarı yüzdesi (tek ondalık) — bağlantı hatası varken ASLA 100 ({@code AvailabilityMath}). */
    static Double successPct(long runs, long failed) {
        return com.sitemonitor.util.AvailabilityMath.pct(runs, Math.max(0L, runs - failed), 1);
    }

    // ── İç ───────────────────────────────────────────────────────────────────

    /** Gövdeyi kayda yazar (yalnız GELEN anahtarlar; oluşturmada varsayılanlar). Doğrulama {@link #validate}'te. */
    void apply(DbConnectionProfile p, Map<String, Object> body, boolean create) {
        if (body.containsKey("name")) p.setName(trimOrNull(body.get("name")));
        if (body.containsKey("db_type")) {
            DbType t = DbType.parse(str(body.get("db_type")));
            p.setDbType(t == null ? str(body.get("db_type")) : t.name());
        }
        if (body.containsKey("host")) p.setHost(hostOf(body.get("host")));
        if (body.containsKey("port")) {
            Object v = body.get("port");
            p.setPort(v == null || v.toString().isBlank() ? null : intOf(v));
        }
        if (body.containsKey("database_name")) p.setDatabaseName(trimOrNull(body.get("database_name")));
        if (body.containsKey("oracle_mode")) p.setOracleMode(upperOrNull(body.get("oracle_mode")));
        if (body.containsKey("mssql_instance")) p.setMssqlInstance(trimOrNull(body.get("mssql_instance")));
        if (body.containsKey("username")) p.setUsername(trimOrNull(body.get("username")));
        if (body.containsKey("ssl_mode")) {
            String s = trimOrNull(body.get("ssl_mode"));
            p.setSslMode(s == null ? null : s.toLowerCase(Locale.ROOT));
        }
        if (body.get("mssql_encrypt") instanceof Boolean b) p.setMssqlEncrypt(b);
        if (body.get("mssql_trust_server_certificate") instanceof Boolean b) p.setMssqlTrustServerCertificate(b);
        boolean tcpsSent = body.get("oracle_tcps") instanceof Boolean;
        if (body.get("oracle_tcps") instanceof Boolean b) p.setOracleTcps(b);
        if (body.containsKey("connect_timeout_ms")) {
            Object v = body.get("connect_timeout_ms");
            p.setConnectTimeoutMs(v == null || v.toString().isBlank() ? null : intOf(v));
        }
        if (body.containsKey("description")) p.setDescription(trimOrNull(body.get("description")));
        // V-A: okuma kopyası / yüksek erişilebilirlik + günlük sınır (doğrulama validate'te)
        if (body.containsKey("extra_hosts")) p.setExtraHosts(extraHostsRaw(body.get("extra_hosts")));
        if (body.containsKey("pg_target_server_type")) p.setPgTargetServerType(trimOrNull(body.get("pg_target_server_type")));
        if (body.get("mssql_read_only_intent") instanceof Boolean b) p.setMssqlReadOnlyIntent(b);
        if (body.get("mssql_multi_subnet_failover") instanceof Boolean b) p.setMssqlMultiSubnetFailover(b);
        if (body.containsKey("max_runs_per_day")) {
            Object v = body.get("max_runs_per_day");
            p.setMaxRunsPerDay(v == null || v.toString().isBlank() ? null : intOf(v));
        }

        DbType type = DbType.parse(p.getDbType());
        if (type != null) {
            // Oracle TCPS (r177): varsayılan port 2484 — port gönderilmediyse / boşsa ve TCPS açıldıysa
            boolean tcps = type == DbType.ORACLE && Boolean.TRUE.equals(p.getOracleTcps());
            if (p.getPort() == null && (create || body.containsKey("port")))
                p.setPort(tcps ? DbJdbcUrls.ORACLE_TCPS_PORT : type.defaultPort());
            else if (tcps && tcpsSent && !body.containsKey("port") && Integer.valueOf(type.defaultPort()).equals(p.getPort()))
                p.setPort(DbJdbcUrls.ORACLE_TCPS_PORT);
            if (p.getConnectTimeoutMs() == null) p.setConnectTimeoutMs(DEFAULT_CONNECT_MS);
            // Türe ait olmayan alanlar temizlenir: başka türün ayarı bağlantıya sızmasın (ör. Oracle kipi PG kaydında).
            if (type != DbType.ORACLE) p.setOracleMode(null);
            else if (p.getOracleMode() == null) p.setOracleMode(DbConnectionProfile.ORACLE_SERVICE);
            if (type != DbType.MSSQL) {
                p.setMssqlInstance(null);
                p.setMssqlEncrypt(null);
                p.setMssqlTrustServerCertificate(null);
            } else {
                if (p.getMssqlEncrypt() == null) p.setMssqlEncrypt(true);
                if (p.getMssqlTrustServerCertificate() == null) p.setMssqlTrustServerCertificate(false);
            }
            if (type != DbType.ORACLE) p.setOracleTcps(null);
            else if (p.getOracleTcps() == null) p.setOracleTcps(false);
            if (type != DbType.POSTGRESQL && type != DbType.ORACLE) p.setExtraHosts(null);
            if (type != DbType.POSTGRESQL) p.setPgTargetServerType(null);
            if (type != DbType.MSSQL) {
                p.setMssqlReadOnlyIntent(null);
                p.setMssqlMultiSubnetFailover(null);
            }
            if (type == DbType.MYSQL) {
                // V-B: MySQL / MariaDB TLS kipi — yeni bağlantının (ve boş değerin) varsayılanı doğrulayan "verify-full"
                if (p.getSslMode() == null) p.setSslMode(DbJdbcUrls.MYSQL_DEFAULT_SSL);
            } else if (type != DbType.POSTGRESQL) p.setSslMode(null);
            // r177 (H-3): YENİ bağlantının varsayılanı "require" (şifresiz olmaz); var olan "prefer" kayıtları korunur
            // (sağlık panelinde "şifresiz bağlantıya düşebilir" uyarısı — securityWarnings)
            else if (p.getSslMode() == null) p.setSslMode(create ? "require" : "prefer");
        }
        // Parola — yalnız değişince (boş / gelmeyen = korunur); temizleme açıkça istenir.
        Object pw = body.get("password");
        if (pw != null && !pw.toString().isEmpty()) {
            String plain = pw.toString();
            if (plain.length() > MAX_PASSWORD || plain.indexOf('\0') >= 0) {
                throw DbQueryApiException.field(null, "password", Msg.t(
                        "Parola en çok " + MAX_PASSWORD + " karakter olabilir ve görünmez denetim karakteri içeremez.",
                        "The password can be at most " + MAX_PASSWORD + " characters and can't contain control characters."));
            }
            p.setPasswordEnc(secretCipher.encrypt(plain));
        } else if (Boolean.TRUE.equals(body.get("password_clear"))) {
            p.setPasswordEnc(null);
        }
    }

    /** Birleşik kaydı BÜTÜN olarak doğrular; hatalar alan alan toplanır. {@code before} null = oluşturma (SSRF hep sorulur). */
    void validate(DbConnectionProfile p, Map<String, Object> body, boolean create, DbConnectionProfile before) {
        Map<String, String> errs = new LinkedHashMap<>();
        if (p.getName() == null || p.getName().isBlank()) {
            errs.put("name", Msg.t("Bağlantıya bir ad verin.", "Give the connection a name."));
        } else if (p.getName().length() > MAX_NAME || hasControl(p.getName())) {
            errs.put("name", Msg.t("Ad en çok " + MAX_NAME + " karakter olabilir ve denetim karakteri içeremez.",
                    "The name can be at most " + MAX_NAME + " characters and can't contain control characters."));
        }
        DbType type = DbType.parse(p.getDbType());
        if (type == null) {
            errs.put("db_type", Msg.t("Veritabanı türü seçin: Oracle, Microsoft SQL Server, PostgreSQL ya da MySQL / MariaDB.",
                    "Choose a database type: Oracle, Microsoft SQL Server, PostgreSQL or MySQL / MariaDB."));
        }
        String host = p.getHost();
        if (host == null || host.isBlank()) {
            errs.put("host", Msg.t("Sunucu adını ya da IP adresini girin.", "Enter the server name or IP address."));
        } else if (!validHostSyntax(host)) {
            errs.put("host", Msg.t("Sunucu yalnız ad (ör. db01.sirket.local) ya da IP adresi olabilir — şema, yol, port, boşluk ya da ';' olmadan.",
                    "The server can only be a name (e.g. db01.company.local) or an IP address — without a scheme, path, port, spaces or ';'."));
        } else if (before == null || !host.equalsIgnoreCase(before.getHost())) {
            String blocked = ssrfBlock(host);
            if (blocked != null) errs.put("host", blocked);
        }
        if (p.getPort() == null || p.getPort() < 1 || p.getPort() > 65535) {
            errs.put("port", Msg.t("Port 1–65535 arasında bir sayı olmalı.", "The port must be a number between 1 and 65535."));
        }
        String db = p.getDatabaseName();
        if (db == null || db.isBlank()) {
            if (type == DbType.ORACLE) errs.put("database_name", Msg.t("Oracle servis adını ya da SID'yi girin.", "Enter the Oracle service name or SID."));
            else if (type == DbType.POSTGRESQL) errs.put("database_name", Msg.t("Veritabanı adını girin.", "Enter the database name."));
        } else if (type == DbType.MYSQL) {
            // V-B: MySQL veritabanı adı JDBC adresinin yol kısmına girer — dar küme (nokta, '#', '/' yok), en çok 64 karakter
            if (!MYSQL_DATABASE.matcher(db).matches()) errs.put("database_name", Msg.t(
                    "MySQL / MariaDB veritabanı adı yalnız harf, rakam ve _ $ - içerebilir (en çok 64 karakter); boş bırakılabilir.",
                    "The MySQL / MariaDB database name can only contain letters, digits and _ $ - (at most 64 characters); it may be left empty."));
            else if (DbJdbcUrls.isMysqlSystemDatabase(db)) errs.put("database_name", Msg.t(
                    "mysql ve sys sistem şemaları varsayılan veritabanı olamaz · Bu şemalar kullanıcı, yetki ve sunucu ayarı bilgisi taşır · Uygulamanın veritabanını yazın ya da boş bırakın.",
                    "The mysql and sys system schemas cannot be the default database · They hold user, privilege and server setting data · Enter the application database or leave it empty."));
        } else if (!DATABASE.matcher(db).matches()) {
            errs.put("database_name", Msg.t("Veritabanı adı yalnız harf, rakam ve _ . $ # - içerebilir (en çok 128 karakter).",
                    "The database name can only contain letters, digits and _ . $ # - (at most 128 characters)."));
        }
        if (type == DbType.ORACLE && p.getOracleMode() != null
                && !DbConnectionProfile.ORACLE_SERVICE.equals(p.getOracleMode()) && !DbConnectionProfile.ORACLE_SID.equals(p.getOracleMode())) {
            errs.put("oracle_mode", Msg.t("Oracle bağlantı kipi SERVICE ya da SID olmalı.", "The Oracle connection mode must be SERVICE or SID."));
        }
        if (type == DbType.MSSQL && p.getMssqlInstance() != null && !INSTANCE.matcher(p.getMssqlInstance()).matches()) {
            errs.put("mssql_instance", Msg.t("Örnek adı yalnız harf, rakam ve _ $ # - içerebilir (en çok 64 karakter).",
                    "The instance name can only contain letters, digits and _ $ # - (at most 64 characters)."));
        }
        String user = p.getUsername();
        if (user == null || user.isBlank()) {
            errs.put("username", Msg.t("Kullanıcı adını girin (yalnız okuma yetkili bir hesap önerilir).",
                    "Enter the user name (an account with read-only rights is recommended)."));
        } else if (user.length() > MAX_USERNAME || hasControl(user) || user.indexOf(';') >= 0
                || user.indexOf('{') >= 0 || user.indexOf('}') >= 0) {
            errs.put("username", Msg.t("Kullanıcı adı en çok " + MAX_USERNAME + " karakter olabilir; ';', '{', '}' ve denetim karakteri içeremez.",
                    "The user name can be at most " + MAX_USERNAME + " characters and can't contain ';', '{', '}' or control characters."));
        }
        if (type == DbType.POSTGRESQL && p.getSslMode() != null && !PG_SSL_MODES.contains(p.getSslMode())) {
            errs.put("ssl_mode", Msg.t("SSL kipi disable, prefer, require ya da verify-full olmalı.",
                    "The SSL mode must be disable, prefer, require or verify-full."));
        }
        if (type == DbType.MYSQL && p.getSslMode() != null && !MYSQL_SSL_MODES.contains(p.getSslMode())) {
            errs.put("ssl_mode", Msg.t("SSL kipi disable, trust, verify-ca ya da verify-full olmalı.",
                    "The SSL mode must be disable, trust, verify-ca or verify-full."));
        }
        Integer ct = p.getConnectTimeoutMs();
        if (ct == null || ct < MIN_CONNECT_MS || ct > MAX_CONNECT_MS) {
            errs.put("connect_timeout_ms", Msg.t("Bağlanma zaman aşımı 1000–30000 ms arasında olmalı.",
                    "The connect timeout must be between 1000 and 30000 ms."));
        }
        if (p.getDescription() != null && p.getDescription().length() > MAX_DESCRIPTION) {
            errs.put("description", Msg.t("Açıklama en çok " + MAX_DESCRIPTION + " karakter olabilir.",
                    "The description can be at most " + MAX_DESCRIPTION + " characters."));
        }
        validateHa(p, type, before, errs);
        Integer runsLimit = p.getMaxRunsPerDay();
        if (runsLimit != null && (runsLimit < 1 || runsLimit > DbConnectionGuard.MAX_RUNS_PER_DAY)) {
            errs.put("max_runs_per_day", Msg.t("Günlük çalıştırma sınırı 1–" + DbConnectionGuard.MAX_RUNS_PER_DAY
                            + " arasında bir tam sayı olmalı; sınır istemiyorsanız alanı boş bırakın.",
                    "The daily run limit must be a whole number between 1 and " + DbConnectionGuard.MAX_RUNS_PER_DAY
                            + "; leave it empty for no limit."));
        }
        if (!errs.isEmpty()) {
            throw DbQueryApiException.validation(Msg.t("Bağlantı kaydedilemedi: işaretli alanları düzeltin.",
                    "The connection couldn't be saved: fix the marked fields."), errs);
        }
    }

    /** Saklama sınırı: ek sunucu listesi (kolon 600). */
    static final int MAX_EXTRA_HOSTS_CHARS = 600;

    /** Gövdedeki ek sunucular: metin (virgüllü) ya da metin listesi → kırpılmış ham metin (boş = null). */
    static String extraHostsRaw(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Collection<?> c) {
            List<String> parts = new ArrayList<>();
            int n = 0;
            for (Object o : c) {
                if (++n > DbConnectionHa.MAX_EXTRA_HOSTS * 4) break;
                String t = o == null ? "" : o.toString().trim();
                if (!t.isEmpty()) parts.add(t);
            }
            return parts.isEmpty() ? null : String.join(",", parts);
        }
        String s = raw.toString();
        if (s.length() > MAX_EXTRA_HOSTS_CHARS * 2) s = s.substring(0, MAX_EXTRA_HOSTS_CHARS * 2);
        s = s.replace('\n', ',').replace('\r', ',').trim();
        // ardışık / uçtaki virgüller (satır sonlarından) temizlenir
        StringBuilder b = new StringBuilder();
        for (String part : s.split(",", DbConnectionHa.MAX_EXTRA_HOSTS * 8 + 1)) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            if (b.length() > 0) b.append(',');
            b.append(t);
        }
        return b.length() == 0 ? null : b.toString();
    }

    /**
     * V-A ayarlarını doğrular ve ek sunucu listesini normal biçime çevirir: en çok {@value DbConnectionHa#MAX_EXTRA_HOSTS}
     * ek sunucu (ad ya da IP, isteğe bağlı port); Oracle'da yalnız servis adı kipi ve düz TCP; her YENİ ad ağ politikasından
     * (SSRF) geçer; PostgreSQL hedef sunucu türü listeden.
     */
    private void validateHa(DbConnectionProfile p, DbType type, DbConnectionProfile before, Map<String, String> errs) {
        String raw = p.getExtraHosts();
        if (raw != null && (type == DbType.POSTGRESQL || type == DbType.ORACLE)) {
            int defPort = p.getPort() != null && p.getPort() > 0 && p.getPort() <= 65535 ? p.getPort() : type.defaultPort();
            String err = null;
            List<DbConnectionHa.HostPort> hosts = List.of();
            try {
                hosts = DbConnectionHa.parseStrict(raw, defPort);
            } catch (IllegalArgumentException e) {
                String m = String.valueOf(e.getMessage());
                if ("too_many".equals(m)) err = Msg.t("En çok " + DbConnectionHa.MAX_EXTRA_HOSTS + " ek sunucu girebilirsiniz.",
                        "You can enter at most " + DbConnectionHa.MAX_EXTRA_HOSTS + " extra servers.");
                else err = Msg.t("Ek sunucular 'ad:port' biçiminde, virgülle ayrılmış olmalı (IPv6 köşeli parantezle: [::1]:5432). Hatalı parça: "
                                + (m.startsWith("invalid:") ? m.substring(8) : "boş"),
                        "Extra servers must be 'name:port', separated by commas (IPv6 in brackets: [::1]:5432). Invalid part: "
                                + (m.startsWith("invalid:") ? m.substring(8) : "empty"));
            }
            if (err == null && type == DbType.ORACLE) {
                if (Boolean.TRUE.equals(p.getOracleTcps())) err = Msg.t(
                        "Ek sunucu listesi Oracle TCPS ile kullanılamaz — düz TCP ile kullanın ya da listeyi boşaltın.",
                        "The extra server list can't be used with Oracle TCPS — use plain TCP or clear the list.");
                else if (DbConnectionProfile.ORACLE_SID.equals(p.getOracleMode())) err = Msg.t(
                        "Ek sunucu listesi yalnız Oracle servis adı kipinde kullanılabilir (SID kipinde yük devretme adresi kurulamaz).",
                        "The extra server list works only in Oracle service-name mode (SID mode can't build a failover address).");
            }
            Set<String> seen = new java.util.HashSet<>();
            if (p.getHost() != null && p.getPort() != null) seen.add(p.getHost().toLowerCase(Locale.ROOT) + ":" + p.getPort());
            Set<String> beforeHosts = new java.util.HashSet<>();
            if (before != null && before.getExtraHosts() != null) {
                for (DbConnectionHa.HostPort h : DbConnectionHa.parseLenient(before.getExtraHosts(), defPort)) beforeHosts.add(h.host());
            }
            for (DbConnectionHa.HostPort h : err == null ? hosts : List.<DbConnectionHa.HostPort>of()) {
                if (!validHostSyntax(h.host()) || h.port() < 1 || h.port() > 65535) {
                    err = Msg.t("Ek sunucu geçersiz: '" + h + "'. Ad ya da IP adresi ve 1–65535 arası port girin.",
                            "Invalid extra server: '" + h + "'. Enter a name or IP address and a port between 1 and 65535.");
                    break;
                }
                if (!seen.add(h.host() + ":" + h.port())) {
                    err = Msg.t("Ek sunucu listesinde tekrar var ya da ana sunucuyla aynı: '" + h + "'.",
                            "The extra server list repeats a server or the main server: '" + h + "'.");
                    break;
                }
                boolean sameAsMain = p.getHost() != null && h.host().equalsIgnoreCase(p.getHost());
                if (!sameAsMain && !beforeHosts.contains(h.host())) {
                    String blocked = ssrfBlock(h.host());
                    if (blocked != null) { err = blocked; break; }
                }
            }
            if (err == null) {
                String norm = DbConnectionHa.format(hosts);
                if (norm != null && norm.length() > MAX_EXTRA_HOSTS_CHARS) err = Msg.t(
                        "Ek sunucu listesi en çok " + MAX_EXTRA_HOSTS_CHARS + " karakter olabilir.",
                        "The extra server list can be at most " + MAX_EXTRA_HOSTS_CHARS + " characters.");
                else p.setExtraHosts(norm);
            }
            if (err != null) errs.put("extra_hosts", err);
        }
        if (type == DbType.POSTGRESQL && p.getPgTargetServerType() != null) {
            String t = new DbConnectionHa(List.of(), p.getPgTargetServerType(), null, false).effectiveTargetServerType();
            if (t == null) errs.put("pg_target_server_type", Msg.t(
                    "Hedef sunucu türü any, primary, preferSecondary ya da secondary olmalı.",
                    "The target server type must be any, primary, preferSecondary or secondary."));
            else p.setPgTargetServerType(t);
        }
    }

    /**
     * Kayıtlı parola YENİ bir hedefe gitmez (güvenlik incelemesi 2026-10-31, YÜKSEK): bağlantının hedefini belirleyen alanlardan
     * biri ({@link #targetChanges}) ya da güvenliği gevşeten bir ayar değiştiyse ve gövdede YENİ parola yoksa 400 (alan
     * {@code password}) — kayıt yapılmaz, deneme çalışmaz. Aksi hâlde düzenleme yetkili biri sunucu adını kendi makinesine
     * çevirip "Bağlantıyı dene" diyerek arayüzün hiç göstermediği kayıtlı parolayı o makineye gönderebilirdi. Takım değişimi de
     * aynı kuraldadır (kayıtlı parola yeni takımın üyelerine açılmaz). Parolasız bağlantıda, {@code password_clear: true} ile
     * parola silinirken ve yalnız ad / açıklama / zaman aşımı değişince kural tetiklenmez.
     */
    static void requirePasswordForNewTarget(DbConnectionProfile before, DbConnectionProfile next, Map<String, Object> body) {
        if (before == null || before.getPasswordEnc() == null || before.getPasswordEnc().isBlank()) return;
        Object pw = body.get("password");
        if (pw != null && !pw.toString().isEmpty()) return;          // yeni parola girildi — o kullanılır
        if (Boolean.TRUE.equals(body.get("password_clear"))) return; // parola siliniyor — kayıtlı parola gitmez
        List<String> changed = targetChanges(before, next);
        // Takım değişimi de yeni bir KİTLE (inceleme 2026-10-31, D3): iki takımın da üyesi olan biri A'nın kimliğini (parolasını
        // bilmeden) B'nin tüm üyelerinin kullanımına açabiliyordu — kayıtlı parola yeni takıma taşınmaz, yeniden girilir.
        boolean teamChanged = !Objects.equals(before.getTeamId(), next.getTeamId());
        if (changed.isEmpty() && !teamChanged) return;
        String msg = changed.isEmpty() ? Msg.t(
                "Bağlantı başka bir takıma taşınıyor — güvenlik için parolayı yeniden girin (kayıtlı parola yeni takımın kullanımına açılmaz).",
                "The connection is moving to another team — re-enter the password for security (the saved password isn't handed to the new team).")
                : Msg.t(
                "Bağlantının adresi / kimliği değişti — güvenlik için parolayı yeniden girin (kayıtlı parola yeni hedefe gönderilmez).",
                "The connection's address / identity changed — re-enter the password for security (the saved password isn't sent to a new target).");
        Map<String, String> f = new LinkedHashMap<>();
        f.put("password", msg);
        throw DbQueryApiException.validation(msg, f);
    }

    /**
     * Hesabın / hedefin kimliği değişti mi (r177): tür, sunucu (büyük-küçük harf duyarsız), port, veritabanı, kullanıcı adı ya
     * da parola. Saklı yetki özeti yalnız aynı hesap için geçerlidir.
     */
    static boolean accountChanged(DbConnectionProfile before, DbConnectionProfile next) {
        return !Objects.equals(before.getDbType(), next.getDbType())
                || !String.valueOf(before.getHost()).equalsIgnoreCase(String.valueOf(next.getHost()))
                || !Objects.equals(before.getPort(), next.getPort())
                || !Objects.equals(before.getDatabaseName(), next.getDatabaseName())
                || !Objects.equals(before.getUsername(), next.getUsername())
                || !Objects.equals(before.getPasswordEnc(), next.getPasswordEnc())
                || !Objects.equals(normHosts(before.getExtraHosts()), normHosts(next.getExtraHosts()));
    }

    /** Ek sunucu listesini karşılaştırma için normal biçime çevirir (büyük-küçük harf duyarsız; boş = ""). */
    static String normHosts(String csv) {
        return csv == null ? "" : csv.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Hedefi belirleyen ya da güvenliği gevşeten alanlardan kayıtlı değerden farklı olanlar (adları; boş = değişiklik yok).
     * Hedef: tür, sunucu (büyük-küçük harf duyarsız), port, veritabanı, Oracle kipi, MSSQL örneği, kullanıcı adı. Gevşetme:
     * PostgreSQL SSL kipinin daha zayıfa inmesi, MSSQL şifrelemenin kapanması, sunucu sertifikasına güvenin açılması.
     */
    public static List<String> targetChanges(DbConnectionProfile before, DbConnectionProfile next) {
        List<String> out = new ArrayList<>();
        if (!Objects.equals(before.getDbType(), next.getDbType())) out.add("db_type");
        if (!(before.getHost() == null ? next.getHost() == null : before.getHost().equalsIgnoreCase(next.getHost()))) out.add("host");
        if (!Objects.equals(before.getPort(), next.getPort())) out.add("port");
        if (!Objects.equals(before.getDatabaseName(), next.getDatabaseName())) out.add("database_name");
        if (!Objects.equals(before.getOracleMode(), next.getOracleMode())) out.add("oracle_mode");
        if (!Objects.equals(before.getMssqlInstance(), next.getMssqlInstance())) out.add("mssql_instance");
        if (!Objects.equals(before.getUsername(), next.getUsername())) out.add("username");
        if (Objects.equals(before.getDbType(), next.getDbType())
                && sslRank(next.getDbType(), next.getSslMode()) < sslRank(before.getDbType(), before.getSslMode())) out.add("ssl_mode");
        if (!Boolean.FALSE.equals(before.getMssqlEncrypt()) && Boolean.FALSE.equals(next.getMssqlEncrypt())) out.add("mssql_encrypt");
        if (!Boolean.TRUE.equals(before.getMssqlTrustServerCertificate()) && Boolean.TRUE.equals(next.getMssqlTrustServerCertificate())) {
            out.add("mssql_trust_server_certificate");
        }
        // Oracle TCPS kapatıldı (r177): şifreli bağlantı düz TCP'ye iniyor — kayıtlı parola düz metin hatta gönderilmez
        if (Boolean.TRUE.equals(before.getOracleTcps()) && !Boolean.TRUE.equals(next.getOracleTcps())) out.add("oracle_tcps");
        // V-A: hedef kümesini değiştiren yüksek erişilebilirlik ayarları — bağlantı başka bir sunucuya gidebilir
        if (!Objects.equals(normHosts(before.getExtraHosts()), normHosts(next.getExtraHosts()))) out.add("extra_hosts");
        if (!Objects.equals(before.getPgTargetServerType(), next.getPgTargetServerType())) out.add("pg_target_server_type");
        if (!Boolean.FALSE.equals(before.getMssqlReadOnlyIntent()) != !Boolean.FALSE.equals(next.getMssqlReadOnlyIntent())
                && DbType.MSSQL.name().equals(next.getDbType())) out.add("mssql_read_only_intent");
        if (Boolean.TRUE.equals(before.getMssqlMultiSubnetFailover()) != Boolean.TRUE.equals(next.getMssqlMultiSubnetFailover())) {
            out.add("mssql_multi_subnet_failover");
        }
        return out;
    }

    /** PostgreSQL SSL kipinin gücü (disable 0 < prefer 1 < require 2 < verify-full 3); boş / bilinmeyen = prefer (varsayılan). */
    static int sslRank(String mode) {
        if (mode == null) return 1;
        int i = PG_SSL_MODES.indexOf(mode.toLowerCase(Locale.ROOT));
        return i < 0 ? 1 : i;
    }

    /**
     * Türe göre SSL kipinin gücü (V-B): MySQL / MariaDB disable 0 < trust 1 < verify-ca 2 < verify-full 3 (boş = verify-full,
     * sürücünün bu kayıtta kullandığı değer; bilinmeyen = 0 — en zayıf sayılır, gevşetme sayılır). Diğer türler PostgreSQL
     * sırası ({@link #sslRank(String)}; MSSQL / Oracle'da kip saklanmaz — iki taraf da null, değişiklik görünmez).
     */
    static int sslRank(String dbType, String mode) {
        if (DbType.MYSQL.name().equals(dbType)) {
            if (mode == null || mode.isBlank()) return MYSQL_SSL_MODES.indexOf(DbJdbcUrls.MYSQL_DEFAULT_SSL);
            int i = MYSQL_SSL_MODES.indexOf(mode.toLowerCase(Locale.ROOT));
            return Math.max(i, 0);
        }
        return sslRank(mode);
    }

    /** Tür değişince kullanan her izlemenin sorgusu yeni türle geçerli olmalı (ör. MSSQL'de NOLOCK zorunlu). */
    private void requireMonitorsStillValid(List<DbQueryMonitor> users, DbType type) {
        List<String> broken = new ArrayList<>();
        for (DbQueryMonitor m : users) {
            DbQuerySqlGuard.Result r = DbQuerySqlGuard.check(m.getSqlText(), type);
            if (r == null || !r.ok()) broken.add(m.getName());
        }
        if (!broken.isEmpty()) {
            String head = String.join(", ", broken.subList(0, Math.min(5, broken.size()))) + (broken.size() > 5 ? " …" : "");
            throw DbQueryApiException.field(null, "db_type", Msg.t(
                    "Veritabanı türü değiştirilemez: şu izlemelerin sorgusu yeni türün güvenlik kurallarından geçmiyor: " + head
                            + ". Önce sorguları düzeltin ya da izlemeleri başka bağlantıya geçirin.",
                    "The database type can't change: these monitors' queries don't pass the new type's safety rules: " + head
                            + ". Fix the queries or move the monitors to another connection first."));
        }
    }

    /** Ağ politikası reddi metni (null = izinli). Çözülemeyen ad da reddedilir: bağlantı bu pod'dan kurulamaz. */
    private String ssrfBlock(String host) {
        try {
            ssrfGuard.validate(host);
            return null;
        } catch (SsrfGuard.UnresolvableHostException e) {
            return Msg.t("Sunucu adı çözümlenemedi (DNS): '" + host + "'. Adı denetleyin ya da IP adresi girin.",
                    "The server name couldn't be resolved (DNS): '" + host + "'. Check the name or enter an IP address.");
        } catch (SsrfGuard.BlockedException e) {
            return Msg.t("Bu sunucuya bağlanmaya izin verilmiyor (ağ politikası: bulut meta veri, döngü ya da yasak ağ). Başka bir sunucu girin ya da bir global yöneticiye başvurun.",
                    "Connecting to this server isn't allowed (network policy: cloud metadata, loopback or a blocked network). Enter another server or ask a global administrator.");
        }
    }

    static boolean validHostSyntax(String host) {
        if (host == null || host.isEmpty() || host.length() > MAX_HOST) return false;
        if (host.indexOf(':') >= 0) return IPV6.matcher(host).matches();
        return HOSTNAME.matcher(host).matches() && !host.contains("..");
    }

    /** Köşeli parantezli IPv6 girdisi düz yazılır; boşluk kırpılır. */
    private static String hostOf(Object raw) {
        String s = trimOrNull(raw);
        if (s == null) return null;
        if (s.length() > 2 && s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        return s;
    }

    private void lockTeam(Long teamId) {
        if (jdbc == null || teamId == null) return;
        try {
            jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, teamId);
        } catch (RuntimeException e) {
            log.debug("Bağlantı yazımı: takım satırı kilitlenemedi: {}", e.getClass().getSimpleName());
        }
    }

    private static DbQueryApiException duplicateName() {
        return DbQueryApiException.conflict("DUPLICATE_RECORD", "name", Msg.t(
                "Bu takımda aynı adlı bir bağlantı zaten var; başka bir ad seçin.",
                "This team already has a connection with that name; choose another name."), null);
    }

    private static DbQueryApiException inUse(List<DbQueryMonitor> users, String message) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (DbQueryMonitor u : users) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", u.getId());
            r.put("name", u.getName());
            refs.add(r);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("monitors", refs);
        return DbQueryApiException.conflict("DBQUERY_CONNECTION_IN_USE", null, message, extra);
    }

    static DbConnectionProfile copyOf(DbConnectionProfile p) {
        DbConnectionProfile c = new DbConnectionProfile();
        BeanUtils.copyProperties(p, c);
        return c;
    }

    /**
     * Düzenlenebilir kolonları yönetilen kayda aktarır (sağlık ve künye kolonlarına dokunulmaz). Parola da aktarılır (yanıt
     * {@code password_set} doğru olsun) ama varlık kaydıyla YAZILMAZ ({@code updatable = false}); değişimi {@link #update} hedefli
     * yazar.
     */
    private static void copyEditable(DbConnectionProfile from, DbConnectionProfile to) {
        to.setTeamId(from.getTeamId());
        to.setName(from.getName());
        to.setDbType(from.getDbType());
        to.setHost(from.getHost());
        to.setPort(from.getPort());
        to.setDatabaseName(from.getDatabaseName());
        to.setOracleMode(from.getOracleMode());
        to.setMssqlInstance(from.getMssqlInstance());
        to.setUsername(from.getUsername());
        to.setPasswordEnc(from.getPasswordEnc());
        to.setSslMode(from.getSslMode());
        to.setMssqlEncrypt(from.getMssqlEncrypt());
        to.setMssqlTrustServerCertificate(from.getMssqlTrustServerCertificate());
        to.setOracleTcps(from.getOracleTcps());
        to.setConnectTimeoutMs(from.getConnectTimeoutMs());
        to.setDescription(from.getDescription());
        to.setExtraHosts(from.getExtraHosts());
        to.setPgTargetServerType(from.getPgTargetServerType());
        to.setMssqlReadOnlyIntent(from.getMssqlReadOnlyIntent());
        to.setMssqlMultiSubnetFailover(from.getMssqlMultiSubnetFailover());
        to.setMaxRunsPerDay(from.getMaxRunsPerDay());
    }

    /** Denetim ayrıntısı için parolasız özet (parola ASLA — yalnız "değişti" bilgisi). */
    public static Map<String, Object> auditView(DbConnectionProfile p) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (p == null) return m;
        m.put("name", p.getName());
        m.put("team_id", p.getTeamId());
        m.put("db_type", p.getDbType());
        m.put("host", p.getHost());
        m.put("port", p.getPort());
        m.put("database_name", p.getDatabaseName());
        m.put("oracle_mode", p.getOracleMode());
        m.put("mssql_instance", p.getMssqlInstance());
        m.put("username", p.getUsername());
        m.put("ssl_mode", p.getSslMode());
        m.put("mssql_encrypt", p.getMssqlEncrypt());
        m.put("mssql_trust_server_certificate", p.getMssqlTrustServerCertificate());
        m.put("oracle_tcps", p.getOracleTcps());
        m.put("connect_timeout_ms", p.getConnectTimeoutMs());
        m.put("description", p.getDescription());
        m.put("extra_hosts", p.getExtraHosts());
        m.put("pg_target_server_type", p.getPgTargetServerType());
        m.put("mssql_read_only_intent", p.getMssqlReadOnlyIntent());
        m.put("mssql_multi_subnet_failover", p.getMssqlMultiSubnetFailover());
        m.put("max_runs_per_day", p.getMaxRunsPerDay());
        return m;
    }

    private static boolean hasControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) return true;
        }
        return false;
    }

    private static String str(Object o) { return o == null ? null : o.toString(); }

    private static String trimOrNull(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String upperOrNull(Object o) {
        String s = trimOrNull(o);
        return s == null ? null : s.toUpperCase(Locale.ROOT);
    }

    static Long longOf(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return null;
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer intOf(Object o) {
        if (o instanceof Number n) return n.intValue();
        try {
            return Integer.valueOf(o.toString().trim());
        } catch (NumberFormatException e) {
            return -1;   // aralık denetimi yakalar
        }
    }
}
