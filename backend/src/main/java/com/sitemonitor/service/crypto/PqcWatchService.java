package com.sitemonitor.service.crypto;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Tedarikçi izleme listesi (2026-12-11, kuantum geçişi paket B): TAKIMA ait dış ana bilgisayarlar her gün bir kez
 * ölçülür; günlük seviye geçmişi ve değişiklikler Kuantum Geçişi sayfasında gösterilir. Bildirim / alarm ÜRETMEZ.
 *
 * <p><b>Kapsam.</b> Takım belgesi: okuma = takım kişinin KENDİ görüş kapsamında ({@code SessionScope.canView}; global
 * görüntüleyici hepsi), yazma = kendi yazma kapsamı ({@code canWriteInventoryOwn}). Erişim paylaşımı ve 7/24
 * operatörlüğü açmaz (çağıran denetler — bu sınıf takım kimliklerini alır).
 *
 * <p><b>Günlük iş ({@link #runDue}).</b> Ana bilgisayar × İstanbul günü TEK satır: satır ölçümden ÖNCE {@code SCANNING}
 * eklenir (INSERT … ON CONFLICT DO NOTHING — yalnız ekleyen ölçer); sonra {@code OK | ERROR | TIMEOUT} koşullu UPDATE
 * (kendi talep anı). 30 dk'dan eski {@code SCANNING} (pod öldü) {@code INTERRUPTED} kapanır ve sonraki saatlik turda
 * koşullu UPDATE ile yeniden talep edilir (günde en çok saat sayısı kadar). Tur başına ≤ {@value #MAX_PER_RUN} ana
 * bilgisayar, ≤ {@value #RUN_DEADLINE_MS} ms, {@value #CONCURRENCY} paralel ölçüm.
 *
 * <p><b>Türler (paket K-B, 2026-12-24).</b> Girdi TLS (sertifika + anahtar değişimi), SSH ({@code ssh://} ya da port 22 —
 * yalnız tanıtım satırı + KEXINIT, kimlik doğrulama YOK) ya da e-posta ({@code mx:alanadı} — MX sunucularında port 25
 * STARTTLS) olabilir. Protokol kararları {@code level} sütunlarına {@code S:} / {@code M:} önekiyle yazılır (TLS
 * seviye sayımlarına karışmaz); API'de {@code last_verdict} / günlük {@code verdict} olarak çözülür.
 */
@Slf4j
@Service
public class PqcWatchService {

    public static final int MAX_PER_TEAM = 200;
    public static final int MAX_PER_RUN = 500;
    public static final int CONCURRENCY = 4;
    public static final long RUN_DEADLINE_MS = 20 * 60_000L;
    public static final long HOST_CAP_MS = 90_000L;
    public static final long STALE_MS = 30 * 60_000L;
    public static final int HISTORY_DAYS = 30;
    public static final int KEEP_DAYS = 400;
    public static final int NOTE_MAX = 200;
    static final int PRUNE_BATCH = 2_000;
    /** Liste okuması en çok bu kadar ana bilgisayar döner (global görüntüleyici; fazlası {@code truncated}). */
    public static final int LIST_MAX = 1_000;
    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");

    public static final String SCANNING = "SCANNING";
    public static final String OK = "OK";
    public static final String ERROR = "ERROR";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String INTERRUPTED = "INTERRUPTED";
    /** Günlük satır durumları (kalıcı; arayüz {@code pqw.st.<kod>}). */
    public static final List<String> STATUSES = List.of(SCANNING, OK, ERROR, TIMEOUT, INTERRUPTED);

    /** Ekleme / güncelleme sonucu. */
    public record Saved(Map<String, Object> host, boolean changed) {}

    private final JdbcTemplate jdbc;
    private final PqcHostProbe probe;
    private SshPqService ssh;
    private PqcMailProbe mail;
    volatile boolean closing;
    LongSupplier clock = System::currentTimeMillis;

    private org.springframework.transaction.support.TransactionTemplate tx;

    public PqcWatchService(JdbcTemplate jdbc, PqcHostProbe probe) {
        this.jdbc = jdbc;
        this.probe = probe;
    }

    /** Talep / bayatlık zamanları VERİTABANI saatiyle (pod saat kayması bir pod'un talebini "bayat" saydırmasın). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDbClock(com.sitemonitor.service.checks.DbClock dbClock) {
        if (dbClock != null) this.clock = dbClock::nowMs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSsh(SshPqService ssh) {
        this.ssh = ssh;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMail(PqcMailProbe mail) {
        this.mail = mail;
    }

    /** SAF (paket K-B): saklanan tür + port → ölçüm türü (NULL = port 22 ise SSH, değilse TLS). */
    static String effectiveKind(String stored, int port) {
        if (stored != null && PqcHostList.KINDS.contains(stored)) return stored;
        return port == PqcHostList.SSH_PORT ? PqcHostList.KIND_SSH : PqcHostList.KIND_TLS;
    }

    /** SAF: eklemede saklanacak tür — SSH / e-posta açıkça, TLS yalnız port 22'de (port kuralını ezmek için), yoksa NULL. */
    static String storedKind(String kind, int port) {
        if (PqcHostList.KIND_SSH.equals(kind) || PqcHostList.KIND_MAIL.equals(kind)) return kind;
        return port == PqcHostList.SSH_PORT ? PqcHostList.KIND_TLS : null;
    }

    /** Satıra tür + seviye / karar alanlarını yazar ({@code level} sütunu protokol kararıysa {@code last_level} null). */
    private static void putKindFields(Map<String, Object> m, String storedKind, int port, String levelCol) {
        String kind = effectiveKind(storedKind, port);
        m.put("kind", kind);
        String verdict = PqcProtocols.verdictOfColumn(levelCol);
        if (verdict != null || PqcProtocols.isProtocol(kind)) {
            m.put("last_level", null);
            m.put("last_verdict", verdict);
        } else {
            m.put("last_level", levelCol);
            m.put("last_verdict", null);
        }
    }

    /** Ekleme: takım satırı kilidi + sayım + ekleme tek işlemde (yoksa — elle kurulan testler — işlemsiz). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager tm) {
        this.tx = tm == null ? null : new org.springframework.transaction.support.TransactionTemplate(tm);
    }

    /** Takım silinirken (çağıranın işleminde): takımın listesi ve günlük kayıtları silinir; silinen ana bilgisayar sayısı. */
    public int deleteForTeam(Long teamId) {
        if (teamId == null) return 0;
        jdbc.update("DELETE FROM pqc_watch_daily WHERE team_id = ?", teamId);
        return jdbc.update("DELETE FROM pqc_watch_hosts WHERE team_id = ?", teamId);
    }

    /** İşin "şimdi"si (veritabanı saati, yoksa pod saati). */
    public long now() {
        return clock.getAsLong();
    }

    static String day(long ms) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(ms), ZONE).toString();
    }

    // ── Liste ────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Görünür takımların listesi + son {@value #HISTORY_DAYS} günlük seviye geçmişi. {@code teamIds} null = tüm takımlar
     * (global görüntüleyici); boş = hiçbiri (sorgu yok). Sabit sorgu sayısı: ana bilgisayarlar + günlükler + takım adları.
     */
    public Map<String, Object> list(Collection<Long> teamIds, Long teamFilter, long now) {
        Map<String, Object> out = new LinkedHashMap<>();
        String today = day(now);
        out.put("today", today);
        out.put("history_days", HISTORY_DAYS);
        out.put("max_per_team", MAX_PER_TEAM);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (teamIds != null) {
            if (teamIds.isEmpty()) {
                out.put("hosts", List.of());
                out.put("teams", List.of());
                return out;
            }
            where.append(" AND h.team_id IN (").append(String.join(", ", Collections.nCopies(teamIds.size(), "?"))).append(")");
            args.addAll(teamIds);
        }
        if (teamFilter != null) {
            where.append(" AND h.team_id = ?");
            args.add(teamFilter);
        }
        List<Map<String, Object>> hosts = jdbc.query("SELECT h.id, h.team_id, h.host, h.port, h.scan_kind, h.use_proxy, h.note, "
                + "h.created_ms, h.created_by_name, h.updated_ms, h.last_scan_ms, h.last_status, h.last_level, "
                + "h.last_result_json, t.name AS team_name FROM pqc_watch_hosts h LEFT JOIN teams t ON t.id = h.team_id"
                + where + " ORDER BY t.name, h.host, h.port, h.id LIMIT " + (LIST_MAX + 1), (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("team_id", rs.getLong("team_id"));
                    m.put("team_name", rs.getString("team_name"));
                    m.put("host", rs.getString("host"));
                    m.put("port", rs.getInt("port"));
                    m.put("use_proxy", rs.getBoolean("use_proxy"));
                    m.put("note", rs.getString("note"));
                    m.put("created_at", iso(rs.getLong("created_ms"), false));
                    m.put("created_by_name", rs.getString("created_by_name"));
                    long last = rs.getLong("last_scan_ms");
                    boolean hasLast = !rs.wasNull();
                    m.put("last_scan_at", hasLast ? iso(last, false) : null);
                    m.put("last_status", rs.getString("last_status"));
                    putKindFields(m, rs.getString("scan_kind"), rs.getInt("port"), rs.getString("last_level"));
                    m.put("last", hasLast ? PqcBulkScanService.readMap(rs.getString("last_result_json")) : null);
                    return m;
                }, args.toArray());
        boolean truncated = hosts.size() > LIST_MAX;
        if (truncated) hosts = new ArrayList<>(hosts.subList(0, LIST_MAX));
        out.put("truncated", truncated);
        if (!hosts.isEmpty()) {
            Map<Long, List<Map<String, Object>>> hist = history(hosts, now);
            for (Map<String, Object> h : hosts) {
                List<Map<String, Object>> days = hist.getOrDefault((Long) h.get("id"), List.of());
                h.put("history", days);
                h.put("change", change(days));
            }
        }
        out.put("hosts", hosts);
        Map<Long, String> names = new LinkedHashMap<>();
        for (Map<String, Object> h : hosts) names.putIfAbsent((Long) h.get("team_id"), (String) h.get("team_name"));
        List<Map<String, Object>> teams = new ArrayList<>();
        names.forEach((id, name) -> teams.add(new LinkedHashMap<>(Map.of("id", id, "name", name == null ? "" : name))));
        out.put("teams", teams);
        return out;
    }

    private Map<Long, List<Map<String, Object>>> history(List<Map<String, Object>> hosts, long now) {
        String from = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZONE).minusDays(HISTORY_DAYS - 1L).toString();
        Map<Long, List<Map<String, Object>>> out = new HashMap<>();
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> h : hosts) ids.add((Long) h.get("id"));
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            List<Object> args = new ArrayList<>(chunk);
            args.add(from);
            jdbc.query("SELECT host_id, scan_day, status, level FROM pqc_watch_daily WHERE host_id IN ("
                    + String.join(", ", Collections.nCopies(chunk.size(), "?")) + ") AND scan_day >= ? ORDER BY scan_day",
                    rs -> {
                        Map<String, Object> d = new LinkedHashMap<>();
                        d.put("day", rs.getString("scan_day"));
                        d.put("status", rs.getString("status"));
                        String col = rs.getString("level");
                        String verdict = PqcProtocols.verdictOfColumn(col);
                        d.put("level", verdict == null ? col : null);
                        if (verdict != null) {
                            d.put("verdict", verdict);
                            d.put("kind", PqcProtocols.kindOfColumn(col));
                        }
                        out.computeIfAbsent(rs.getLong("host_id"), k -> new ArrayList<>()).add(d);
                    }, args.toArray());
        }
        return out;
    }

    /**
     * Son iki ÖLÇÜLMÜŞ (OK) günün seviyesi farklıysa değişiklik; bilinmeyen / ölçülemeyen gün karşılaştırılmaz
     * (ölçülemeyen günden "düzeldi" ya da "kötüleşti" denmez).
     */
    static Map<String, Object> change(List<Map<String, Object>> days) {
        Map<String, Object> newer = null;
        for (int i = days.size() - 1; i >= 0; i--) {
            Map<String, Object> d = days.get(i);
            if (!OK.equals(d.get("status")) || valueOf(d) == null) continue;
            if (newer == null) { newer = d; continue; }
            // paket K-B: tür değişmişse (eski TLS günü ↔ yeni SSH günü) karşılaştırılmaz
            if (!java.util.Objects.equals(d.get("kind"), newer.get("kind"))) return null;
            String from = valueOf(d);
            String to = valueOf(newer);
            if (!from.equals(to)) {
                boolean proto = newer.get("kind") != null;
                if (proto && (PqcProtocols.rank(from) == 9 || PqcProtocols.rank(to) == 9)) return null;
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("day", newer.get("day"));
                c.put("from", from);
                c.put("to", to);
                if (proto) c.put("kind", newer.get("kind"));
                boolean worse = proto ? PqcProtocols.rank(to) < PqcProtocols.rank(from) : rank(to) < rank(from);
                c.put("direction", worse ? "worse" : "better");
                return c;
            }
            return null;
        }
        return null;
    }

    /** Günün karşılaştırılan değeri: protokol günü kararı, TLS günü seviyesi. */
    private static String valueOf(Map<String, Object> d) {
        Object v = d.get("kind") != null ? d.get("verdict") : d.get("level");
        return v instanceof String s ? s : null;
    }

    /** Seviye sırası (küçük = kötü); bilinmeyen en sonda. */
    static int rank(String level) {
        if (level == null) return 9;
        return switch (level) {
            case "CRITICAL" -> 0;
            case "RISK" -> 1;
            case "PARTIAL" -> 2;
            case "READY" -> 3;
            default -> 8;
        };
    }

    // ── Yazma ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Ekleme: geçersiz satır → {@code FieldValidationException} (alan {@code host}), aynı takımda var → 409. */
    public Saved add(long teamId, String rawHost, Boolean useProxy, String note, String actorName) {
        PqcHostList.One one = PqcHostList.parseLine(rawHost == null ? "" : rawHost);
        if (one.host() == null) {
            String code = one.error() == null ? PqcHostList.E_INVALID_HOST : one.error();
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("host", hostMessage(code));
        }
        String cleanNote = cleanNote(note);
        if (tx == null) return insertLocked(teamId, one, useProxy, cleanNote, actorName);
        return tx.execute(st -> insertLocked(teamId, one, useProxy, cleanNote, actorName));
    }

    /**
     * Takım satırı ÖNCE kilitlenir (aynı takıma iki eşzamanlı ekleme sırayla sayılır — 200 sınırı aşılamaz); takım yoksa
     * (silinmiş / yanlış kimlik, global yönetici) satır yazılmaz.
     */
    private Saved insertLocked(long teamId, PqcHostList.One one, Boolean useProxy, String cleanNote, String actorName) {
        List<Long> team = jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, teamId);
        if (team.isEmpty()) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("team_id",
                    Msg.t("Takım bulunamadı; listeyi yenileyip başka bir takım seçin.",
                            "The team was not found; reload the list and choose another team."));
        }
        long now = clock.getAsLong();
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM pqc_watch_hosts WHERE team_id = ?", Integer.class, teamId);
        if (count != null && count >= MAX_PER_TEAM) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException("PQC_WATCH_LIMIT",
                    Msg.t("Bu takımın tedarikçi sunucuları listesi dolu (en çok " + MAX_PER_TEAM + " ana bilgisayar).",
                            "This team's supplier server list is full (at most " + MAX_PER_TEAM + " hosts)."));
        }
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        String name = actorName == null ? null : (actorName.length() > 200 ? actorName.substring(0, 200) : actorName);
        try {
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO pqc_watch_hosts(team_id, host, port, use_proxy, note, "
                        + "created_ms, created_by_name, updated_ms, scan_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", new String[] {"id"});
                ps.setLong(1, teamId);
                ps.setString(2, one.host());
                ps.setInt(3, one.port());
                ps.setBoolean(4, Boolean.TRUE.equals(useProxy));
                ps.setString(5, cleanNote);
                ps.setLong(6, now);
                ps.setString(7, name);
                ps.setLong(8, now);
                ps.setString(9, storedKind(one.kind(), one.port()));
                return ps;
            }, kh);
        } catch (DataIntegrityViolationException dup) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException("PQC_WATCH_EXISTS",
                    Msg.t("Bu ana bilgisayar takımın listesinde zaten var: ", "This host is already on the team's list: ")
                            + (PqcHostList.KIND_MAIL.equals(one.kind()) ? "mx:" + one.host() + " (" + one.host() + ":"
                            + one.port() + ")" : one.host() + ":" + one.port()));
        }
        Number key = kh.getKey();
        return new Saved(key == null ? null : row(key.longValue()), true);
    }

    /** Güncelleme: yalnız gönderilen alanlar (proxy, not). Kayıt yoksa null. */
    public Saved update(long id, Boolean useProxy, boolean noteSent, String note) {
        Map<String, Object> cur = row(id);
        if (cur == null) return null;
        boolean changed = false;
        if (useProxy != null && !useProxy.equals(cur.get("use_proxy"))) changed = true;
        String cleanNote = noteSent ? cleanNote(note) : null;
        if (noteSent && !java.util.Objects.equals(cleanNote, cur.get("note"))) changed = true;
        if (!changed) return new Saved(cur, false);
        // yalnız DEĞİŞEN sütun yazılır — eşzamanlı başka bir düzenlemenin diğer sütunu eski okumayla ezilmez
        long at = clock.getAsLong();
        if (useProxy != null && !useProxy.equals(cur.get("use_proxy"))) {
            jdbc.update("UPDATE pqc_watch_hosts SET use_proxy = ?, updated_ms = ? WHERE id = ?", useProxy, at, id);
        }
        if (noteSent && !java.util.Objects.equals(cleanNote, cur.get("note"))) {
            jdbc.update("UPDATE pqc_watch_hosts SET note = ?, updated_ms = ? WHERE id = ?", cleanNote, at, id);
        }
        return new Saved(row(id), true);
    }

    /** Silme (günlükleriyle). false = yoktu. */
    public boolean delete(long id) {
        jdbc.update("DELETE FROM pqc_watch_daily WHERE host_id = ?", id);
        return jdbc.update("DELETE FROM pqc_watch_hosts WHERE id = ?", id) > 0;
    }

    /** Tek kayıt (takım kimliği dahil) — yoksa null. */
    public Map<String, Object> row(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT id, team_id, host, port, use_proxy, note, scan_kind "
                + "FROM pqc_watch_hosts WHERE id = ?", (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong(1));
                    m.put("team_id", rs.getLong(2));
                    m.put("host", rs.getString(3));
                    m.put("port", rs.getInt(4));
                    m.put("use_proxy", rs.getBoolean(5));
                    m.put("note", rs.getString(6));
                    m.put("kind", effectiveKind(rs.getString(7), rs.getInt(4)));
                    return m;
                }, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    static String cleanNote(String note) {
        if (note == null) return null;
        StringBuilder sb = new StringBuilder();
        note.codePoints().forEach(cp -> sb.appendCodePoint(Character.isISOControl(cp) ? ' ' : cp));
        String s = sb.toString().trim();
        if (s.isEmpty()) return null;
        if (s.length() > NOTE_MAX) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("note",
                    Msg.t("Not en çok " + NOTE_MAX + " karakter olabilir.", "The note may be at most " + NOTE_MAX + " characters."));
        }
        return s;
    }

    static String hostMessage(String code) {
        return switch (code) {
            case PqcHostList.E_INVALID_PORT -> Msg.t("Port 1–65535 arasında bir sayı olmalı.", "The port must be a number between 1 and 65535.");
            case PqcHostList.E_IPV6 -> Msg.t("IPv6 adresleri desteklenmiyor; ana bilgisayar adı yazın.",
                    "IPv6 addresses are not supported; enter a host name.");
            case PqcHostList.E_WILDCARD -> Msg.t("Joker (*) ad ölçülemez; gerçek bir ana bilgisayar adı yazın.",
                    "A wildcard (*) name cannot be measured; enter a real host name.");
            case PqcHostList.E_LINE_TOO_LONG -> Msg.t("Satır çok uzun.", "The line is too long.");
            default -> Msg.t("Geçerli bir ana bilgisayar adı yazın (örnek: api.ornek.com, api.ornek.com:8443, "
                            + "ssh://sunucu.ornek.com ya da mx:ornek.com).",
                    "Enter a valid host name (example: api.example.com, api.example.com:8443, ssh://server.example.com "
                            + "or mx:example.com).");
        };
    }

    // ── Günlük iş ────────────────────────────────────────────────────────────────────────────────────────────────

    static final String SQL_DUE = "SELECT h.id, h.team_id, h.host, h.port, h.use_proxy, h.scan_kind FROM pqc_watch_hosts h "
            + "LEFT JOIN pqc_watch_daily d ON d.host_id = h.id AND d.scan_day = ? "
            + "WHERE d.id IS NULL OR d.status = 'INTERRUPTED' ORDER BY h.id LIMIT " + MAX_PER_RUN;
    static final String SQL_ANY_DUE = "SELECT h.id FROM pqc_watch_hosts h "
            + "LEFT JOIN pqc_watch_daily d ON d.host_id = h.id AND d.scan_day = ? "
            + "WHERE d.id IS NULL OR d.status = 'INTERRUPTED' OR (d.status = 'SCANNING' AND d.claimed_ms < ?) LIMIT 1";
    static final String SQL_CLAIM_NEW = "INSERT INTO pqc_watch_daily(host_id, team_id, scan_day, status, claimed_ms, claimed_by) "
            + "VALUES (?, ?, ?, 'SCANNING', ?, ?) ON CONFLICT DO NOTHING";
    static final String SQL_CLAIM_AGAIN = "UPDATE pqc_watch_daily SET status = 'SCANNING', claimed_ms = ?, claimed_by = ?, "
            + "finished_ms = NULL WHERE host_id = ? AND scan_day = ? AND status = 'INTERRUPTED'";
    static final String SQL_FINISH = "UPDATE pqc_watch_daily SET status = ?, level = ?, reasons = ?, finished_ms = ? "
            + "WHERE host_id = ? AND scan_day = ? AND status = 'SCANNING' AND claimed_ms = ?";
    static final String SQL_SETTLE = "UPDATE pqc_watch_daily SET status = 'INTERRUPTED', finished_ms = ? "
            + "WHERE status = 'SCANNING' AND claimed_ms < ?";
    static final String SQL_ABANDON = "UPDATE pqc_watch_daily SET status = 'INTERRUPTED', finished_ms = ? "
            + "WHERE host_id = ? AND scan_day = ? AND status = 'SCANNING' AND claimed_ms = ?";

    /** Bugün ölçülmesi gereken (ya da yarıda kalmış) ana bilgisayar var mı — tek küçük sorgu (iş ön kapısı). */
    public boolean anyDue(long now) {
        return !jdbc.queryForList(SQL_ANY_DUE, Long.class, day(now), now - STALE_MS).isEmpty();
    }

    /** Tur sonucu (gözlem / test). */
    public record RunReport(int due, int scanned, int skipped, PqcScanRunner.End end) {}

    /**
     * Bugünün turunu koşar (kilit ÇAĞIRANDA — {@code PqcWatchScanJob}). {@code stop} her ölçüm diliminde sorulur
     * (kapanış / yan iş durdurma).
     */
    public RunReport runDue(long now, BooleanSupplier stop) {
        jdbc.update(SQL_SETTLE, now, now - STALE_MS);
        String today = day(now);
        List<Object[]> due = jdbc.query(SQL_DUE, (rs, i) -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getString(3),
                rs.getInt(4), rs.getBoolean(5), effectiveKind(rs.getString(6), rs.getInt(4))}, today);
        if (due.isEmpty()) {
            pruneOld(now);
            return new RunReport(0, 0, 0, PqcScanRunner.End.COMPLETE);
        }
        List<PqcScanRunner.Target> targets = new ArrayList<>();
        Map<Integer, Object[]> byIndex = new HashMap<>();
        for (int i = 0; i < due.size(); i++) {
            Object[] d = due.get(i);
            targets.add(new PqcScanRunner.Target(i, (String) d[2], (Integer) d[3], (Boolean) d[4], (String) d[5]));
            byIndex.put(i, d);
        }
        String pod = SchedulerService.instanceId();
        String claimedBy = pod == null ? null : (pod.length() > 120 ? pod.substring(0, 120) : pod);
        Map<Integer, Long> claims = new ConcurrentHashMap<>();
        Set<Integer> finished = Collections.synchronizedSet(new HashSet<>());
        int[] skipped = {0};
        // MX genişlemesi tur sınırından düşer (paket K-B): ek MX sunucuları için ortak havuz
        java.util.concurrent.atomic.AtomicInteger mxPool =
                new java.util.concurrent.atomic.AtomicInteger(Math.max(0, MAX_PER_RUN - due.size()));
        BooleanSupplier halted = () -> closing || (stop != null && stop.getAsBoolean());
        long runDeadline = now + RUN_DEADLINE_MS;
        PqcScanRunner.End end = PqcScanRunner.run(targets, CONCURRENCY, runDeadline, HOST_CAP_MS, halted,
                t -> {
                    Object[] d = byIndex.get(t.index());
                    long claimAt = clock.getAsLong();
                    if (!claim((Long) d[0], (Long) d[1], today, claimAt, claimedBy)) return null;
                    claims.put(t.index(), claimAt);
                    return probeTarget(t, runDeadline, mxPool, halted);
                },
                (t, res) -> {
                    Long claimAt = claims.get(t.index());
                    if (res == null || claimAt == null) { skipped[0]++; return; }
                    finished.add(t.index());
                    finish((Long) byIndex.get(t.index())[0], today, claimAt, res);
                }, clock);
        // kesilen / başlamış ama bitmemiş talepler hemen INTERRUPTED (bir sonraki saatlik turda yeniden talep edilir)
        long at = clock.getAsLong();
        for (Map.Entry<Integer, Long> e : claims.entrySet()) {
            if (finished.contains(e.getKey())) continue;
            try {
                jdbc.update(SQL_ABANDON, at, byIndex.get(e.getKey())[0], today, e.getValue());
            } catch (RuntimeException ex) {
                log.debug("Tedarikçi taraması bırakılamadı: {}", ex.getClass().getSimpleName());
            }
        }
        pruneOld(now);
        int scanned = finished.size();
        log.info("Kuantum tedarikçi listesi günlük turu: {} ana bilgisayar sırada, {} ölçüldü, {} atlandı ({})",
                due.size(), scanned, skipped[0], end);
        return new RunReport(due.size(), scanned, skipped[0], end);
    }

    /** Türüne göre ölçüm (paket K-B); sonda yoksa (elle kurulan testler) "ölçülemedi". */
    Map<String, Object> probeTarget(PqcScanRunner.Target t, long runDeadline, java.util.concurrent.atomic.AtomicInteger mxPool,
                                    BooleanSupplier halted) {
        String k = t.kind();
        if (PqcHostList.KIND_SSH.equals(k)) {
            return ssh == null ? PqcProtocols.unmeasured(k, t.host(), t.port(), "error", "probe_failed")
                    : ssh.probe(t.host(), t.port(), t.useProxy());
        }
        if (PqcHostList.KIND_MAIL.equals(k)) {
            if (mail == null) return PqcProtocols.unmeasured(k, t.host(), t.port(), "error", "probe_failed");
            long budget = Math.min(HOST_CAP_MS - 5_000L, runDeadline - clock.getAsLong());
            return mail.probe(t.host(), t.useProxy(), budget, () -> PqcBulkScanService.takeSlot(mxPool), halted);
        }
        // Paket K-A: IP başına düğümler yönetici ayarıyla (site.monitor.pqc.deep.nodes, varsayılan kapalı)
        return probe.nodesSetting() ? probe.probe(t.host(), t.port(), t.useProxy(), true)
                : probe.probe(t.host(), t.port(), t.useProxy());
    }

    /** Talep: yeni gün satırı ekle, ya da yarıda kalmış (INTERRUPTED) satırı koşullu olarak yeniden al. */
    boolean claim(long hostId, long teamId, String today, long claimAt, String by) {
        try {
            if (jdbc.update(SQL_CLAIM_NEW, hostId, teamId, today, claimAt, by) == 1) return true;
            return jdbc.update(SQL_CLAIM_AGAIN, claimAt, by, hostId, today) == 1;
        } catch (RuntimeException e) {
            log.debug("Tedarikçi taraması talep edilemedi: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    void finish(long hostId, String today, long claimAt, Map<String, Object> res) {
        String status = statusOf(res);
        Object kind = res.get("kind");
        boolean proto = kind instanceof String ks && PqcProtocols.isProtocol(ks);
        String level = proto ? PqcProtocols.levelColumn((String) kind, PqcProtocols.verdictOf(res))
                : res.get("level") instanceof String s ? s : PqcReadiness.UNKNOWN;
        String reasons = proto ? null
                : res.get("reasons") instanceof List<?> l ? String.join(",", l.stream().map(String::valueOf).toList()) : null;
        if (reasons != null && reasons.length() > 200) reasons = reasons.substring(0, 200);
        long at = clock.getAsLong();
        try {
            if (jdbc.update(SQL_FINISH, status, level, reasons, at, hostId, today, claimAt) == 1) {
                jdbc.update("UPDATE pqc_watch_hosts SET last_scan_ms = ?, last_status = ?, last_level = ?, last_result_json = ? "
                        + "WHERE id = ?", at, status, level, PqcBulkScanService.JSON.writeValueAsString(res), hostId);
            }
        } catch (RuntimeException e) {
            log.warn("Tedarikçi taraması sonucu yazılamadı (ana bilgisayar #{}): {}", hostId, e.getClass().getSimpleName());
        }
    }

    static String statusOf(Map<String, Object> res) {
        Object s = res.get("status");
        if ("ok".equals(s)) return OK;
        if ("timeout".equals(s)) return TIMEOUT;
        return ERROR;
    }

    /** {@value #KEEP_DAYS} günden eski günlük satırlar (≤ {@value #PRUNE_BATCH} / tur). */
    int pruneOld(long now) {
        try {
            String cut = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZONE).minusDays(KEEP_DAYS).toString();
            List<Long> ids = jdbc.queryForList("SELECT id FROM pqc_watch_daily WHERE scan_day < ? ORDER BY id LIMIT "
                    + PRUNE_BATCH, Long.class, cut);
            if (ids.isEmpty()) return 0;
            return jdbc.update("DELETE FROM pqc_watch_daily WHERE id IN ("
                    + String.join(", ", Collections.nCopies(ids.size(), "?")) + ")", ids.toArray());
        } catch (RuntimeException e) {
            log.debug("Tedarikçi günlük budaması: {}", e.getMessage());
            return 0;
        }
    }

    private static String iso(long ms, boolean nullIfZero) {
        if (nullIfZero && ms == 0) return null;
        return Instant.ofEpochMilli(ms).toString();
    }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }
}
