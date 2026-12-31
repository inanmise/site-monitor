package com.sitemonitor.service.crypto;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Kabul edilmiş risk / istisna kaydı (2026-12-24, kuantum geçişi paket K-D).
 *
 * <p>Envanteri yazabilen kişi bir sertifika için "bu riski şu tarihe kadar kabul ediyoruz" kaydı tutar: gerekçe (≤ 500),
 * sorumlu (kaydın takımının etkin üyesi), bitiş günü (bugünden en çok 2 yıl). Kayıt başına EN ÇOK BİR istisna
 * ({@code uq_pqce_inventory}), {@code @Version} ile sürüm koşullu yazma. Kapsam envanter gibi takım bazlı: kapı (görme /
 * yazma) ÇAĞIRANDA — erişim paylaşımı ve 7/24 operatörlüğü asla yazmaz.
 *
 * <p><b>Sayım.</b> Bitmemiş istisna (bitiş günü dâhil, Europe/Istanbul) özetin eylem listesinden, yol haritası
 * sayılarından ve "açık kritik" sayısından AYRILIR ("kabul edilmiş risk", nötr — asla HAZIR, asla yeşil). Ölçülen seviye
 * sayıları değişmez (Tüm Sertifikalar tablosuyla eşit kalır). Bitmiş istisna normal sayıma döner ve "istisna süresi
 * doldu" diye gösterilir. {@link #snapshot()} TEK sorgudur; okunamazsa özet {@code exceptions_unavailable} der.
 */
@Slf4j
@Service
public class PqcExceptionService {

    public static final int REASON_MAX = 500;
    /** Bitiş günü bugünden en çok bu kadar yıl ileride olabilir. */
    public static final int MAX_YEARS = 2;
    /** Liste en çok bu kadar kayıt döner (fazlası {@code truncated}). */
    public static final int LIST_MAX = 1000;
    /** "Yakında bitiyor" eşiği (gün). */
    public static final int EXPIRING_SOON_DAYS = 30;
    /** Gövdede tanınan alanlar (yalnız bunlar yazılır). */
    public static final List<String> FIELDS = List.of("reason", "owner_user_id", "end_date");
    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    /** Her deyim için sorgu zaman aşımı (sn). */
    static final int QUERY_TIMEOUT_SECONDS = 10;

    /** Envanter kaydının kapı için gereken kısmı. */
    public record InventoryRef(long id, String domain, Long teamId, boolean active) {}

    /** Kayıt sonucu: istisna satırı + değişti mi + değişen alan adları + yeni mi. */
    public record Saved(Map<String, Object> exception, boolean changed, List<String> changedFields, boolean created) {}

    /** Özetin satır başına okuduğu istisna (bellekte). {@code ownerActive} null = sorumlu atanmamış (ad da null). */
    public record Info(long inventoryId, String endDate, boolean expired, String ownerName, Boolean ownerActive) {}

    /** Özet görüntüsü: alan adı (küçük harf) → istisna. {@code ok=false} = okunamadı. */
    public record Snapshot(boolean ok, Map<String, Info> byDomain) {
        public static Snapshot unavailable() { return new Snapshot(false, Map.of()); }

        public Info of(String domain) {
            return domain == null ? null : byDomain.get(domain.toLowerCase(Locale.ROOT));
        }

        /** Bitmemiş istisnası olan satır mı. */
        public boolean accepted(String domain) {
            Info i = of(domain);
            return i != null && !i.expired();
        }
    }

    final JdbcTemplate jdbc;
    private final CertificateService certificateService;
    private TransactionTemplate tx;
    LongSupplier clock = System::currentTimeMillis;

    public PqcExceptionService(JdbcTemplate jdbc, CertificateService certificateService) {
        this.jdbc = PqcVendorService.withQueryTimeout(jdbc);
        this.certificateService = certificateService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager tm) {
        this.tx = tm == null ? null : new TransactionTemplate(tm);
    }

    LocalDate today() {
        return Instant.ofEpochMilli(clock.getAsLong()).atZone(ZONE).toLocalDate();
    }

    // ── Özet görüntüsü ───────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Tüm istisnalar tek sorguda (silinmemiş envanter kaydına bağlı olanlar), alan adına göre. Okuma hatası → {@link
     * Snapshot#unavailable()} (özet kabul edilmiş riski "bilinmiyor" der, asla 0).
     */
    public Snapshot snapshot() {
        String today = today().toString();
        try {
            Map<String, Info> out = new HashMap<>();
            jdbc.query("SELECT e.inventory_id, e.end_date, e.owner_user_id, i.domain, u.display_name, u.username, u.active "
                    + "FROM pqc_exceptions e JOIN certificate_inventory i ON i.id = e.inventory_id "
                    + "LEFT JOIN app_users u ON u.id = e.owner_user_id WHERE i.deleted_at IS NULL", rs -> {
                String domain = rs.getString("domain");
                if (domain == null) return;
                String end = rs.getString("end_date");
                String name = rs.getString("display_name");
                if (name == null || name.isBlank()) name = rs.getString("username");
                boolean act = rs.getBoolean("active");
                Boolean ownerActive = rs.wasNull() ? (name == null ? Boolean.FALSE : Boolean.TRUE) : Boolean.valueOf(act);
                if (name == null) ownerActive = Boolean.FALSE;
                // K-D inceleme: sorumlu atanmamış (takım taşımasında temizlendi) → ad ve durum null; "okunamayan / pasif kişi" değil
                rs.getLong("owner_user_id");
                if (rs.wasNull()) { name = null; ownerActive = null; }
                out.put(domain.toLowerCase(Locale.ROOT), new Info(rs.getLong("inventory_id"), end,
                        end == null || end.compareTo(today) < 0, name, ownerActive));
            });
            return new Snapshot(true, out);
        } catch (RuntimeException e) {
            log.warn("Kuantum istisna kaydı okunamadı: {}", e.getClass().getSimpleName());
            return Snapshot.unavailable();
        }
    }

    // ── Liste ────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Kapsamdaki istisnaların kaydı (envanter kaydının GÜNCEL takımına göre). {@code teamIds} null = tüm takımlar; boş =
     * hiçbiri (sorgu yok). Seviye Tüm Sertifikalar listesinin önbellekli satırlarından.
     */
    public Map<String, Object> list(Collection<Long> teamIds) {
        LocalDate today = today();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("today", today.toString());
        out.put("max_years", MAX_YEARS);
        out.put("reason_max", REASON_MAX);
        out.put("expiring_soon_days", EXPIRING_SOON_DAYS);
        if (teamIds != null && teamIds.isEmpty()) {
            out.put("items", List.of());
            out.put("truncated", false);
            out.put("counts", counts(List.of()));
            return out;
        }
        StringBuilder sql = new StringBuilder(SELECT_ROW + " WHERE i.deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        if (teamIds != null) {
            List<Long> clean = teamIds.stream().filter(Objects::nonNull).distinct().toList();
            if (clean.isEmpty()) {
                out.put("items", List.of());
                out.put("truncated", false);
                out.put("counts", counts(List.of()));
                return out;
            }
            sql.append(" AND i.team_id IN (").append(String.join(", ", Collections.nCopies(clean.size(), "?"))).append(")");
            args.addAll(clean);
        }
        sql.append(" ORDER BY e.end_date ASC, e.id DESC");
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, i) -> mapRow(rs, today), args.toArray());
        Map<String, CertificateDto> byDomain = new HashMap<>();
        for (CertificateDto c : certificateService.getAllLatestForTeams(teamIds)) {
            if (c != null && c.getDomain() != null) byDomain.put(c.getDomain().toLowerCase(Locale.ROOT), c);
        }
        for (Map<String, Object> m : rows) {
            String d = (String) m.get("domain");
            CertificateDto c = d == null ? null : byDomain.get(d.toLowerCase(Locale.ROOT));
            String raw = c == null ? null : c.getPqcLevel();
            m.put("level", raw != null && PqcReadiness.LEVELS.contains(raw) ? raw : PqcReadiness.UNKNOWN);
            m.put("reasons", c == null || c.getPqcReasons() == null ? List.of() : c.getPqcReasons());
            if (c != null) {
                m.put("port", c.getPort());
                m.put("not_after", c.getNotAfter());
            }
        }
        out.put("counts", counts(rows));
        boolean truncated = rows.size() > LIST_MAX;
        if (truncated) rows = new ArrayList<>(rows.subList(0, LIST_MAX));
        out.put("items", rows);
        out.put("truncated", truncated);
        return out;
    }

    static Map<String, Object> counts(List<Map<String, Object>> rows) {
        int active = 0, expired = 0, soon = 0;
        for (Map<String, Object> m : rows) {
            if (Boolean.TRUE.equals(m.get("expired"))) expired++;
            else {
                active++;
                if (m.get("days_left") instanceof Number n && n.longValue() <= EXPIRING_SOON_DAYS) soon++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size());
        out.put("active", active);
        out.put("expired", expired);
        out.put("expiring_soon", soon);
        return out;
    }

    static final String SELECT_ROW = "SELECT e.id, e.inventory_id, e.reason, e.owner_user_id, e.end_date, e.created_at, "
            + "e.created_by_name, e.updated_at, e.updated_by_name, e.version, i.domain, i.team_id, i.tier, t.name AS team_name, "
            + "u.display_name, u.username, u.active AS owner_active "
            + "FROM pqc_exceptions e JOIN certificate_inventory i ON i.id = e.inventory_id "
            + "LEFT JOIN teams t ON t.id = i.team_id LEFT JOIN app_users u ON u.id = e.owner_user_id";

    private static Map<String, Object> mapRow(java.sql.ResultSet rs, LocalDate today) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("inventory_id", rs.getLong("inventory_id"));
        m.put("domain", rs.getString("domain"));
        long team = rs.getLong("team_id");
        m.put("team_id", rs.wasNull() ? null : team);
        m.put("team_name", rs.getString("team_name"));
        int tier = rs.getInt("tier");
        m.put("tier", rs.wasNull() ? null : tier);
        m.put("reason", rs.getString("reason"));
        long owner = rs.getLong("owner_user_id");
        boolean ownerNull = rs.wasNull();
        m.put("owner_user_id", ownerNull ? null : owner);
        String name = rs.getString("display_name");
        if (name == null || name.isBlank()) name = rs.getString("username");
        m.put("owner_name", name);
        boolean act = rs.getBoolean("owner_active");
        boolean actNull = rs.wasNull();
        // Silinmiş kişi (satır yok) → etkin değil; active NULL (eski satır) → etkin sayılır
        m.put("owner_active", ownerNull || name == null ? Boolean.FALSE : (actNull || act));
        m.put("owner_deleted", !ownerNull && name == null);
        // K-D inceleme: sorumlu atanmamış (takım taşımasında temizlendi). owner_user_id kapsam dışı okuyana UserRefWire ile
        // null döner (silinmiş kişi de null olur) — arayüz "atanmamış" kararını yalnız bu alandan verir.
        m.put("owner_assigned", !ownerNull);
        String end = rs.getString("end_date");
        m.put("end_date", end);
        LocalDate d = parseDay(end);
        m.put("expired", d == null || d.isBefore(today));
        m.put("days_left", d == null ? null : ChronoUnit.DAYS.between(today, d));
        m.put("created_at", rs.getString("created_at"));
        m.put("created_by_name", rs.getString("created_by_name"));
        m.put("updated_at", rs.getString("updated_at"));
        m.put("updated_by_name", rs.getString("updated_by_name"));
        m.put("version", rs.getLong("version"));
        return m;
    }

    private static LocalDate parseDay(String s) {
        if (s == null || s.length() != 10) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Tek istisna satırı (envanter kimliğiyle) — yoksa null. */
    public Map<String, Object> get(long inventoryId) {
        LocalDate today = today();
        List<Map<String, Object>> rows = jdbc.query(SELECT_ROW + " WHERE e.inventory_id = ?",
                (rs, i) -> mapRow(rs, today), inventoryId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Envanter kaydının kapı bilgisi — yoksa ya da silinmişse null. */
    public InventoryRef ref(long inventoryId) {
        List<InventoryRef> rows = jdbc.query("SELECT id, domain, team_id, active, deleted_at FROM certificate_inventory "
                + "WHERE id = ?", (rs, i) -> refOf(rs), inventoryId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Alan adından envanter kaydı (büyük/küçük harf duyarsız) — yoksa null. */
    public InventoryRef refByDomain(String domain) {
        if (domain == null || domain.isBlank() || domain.length() > 255) return null;
        List<InventoryRef> rows = jdbc.query("SELECT id, domain, team_id, active, deleted_at FROM certificate_inventory "
                + "WHERE LOWER(domain) = ? AND deleted_at IS NULL ORDER BY id DESC",
                (rs, i) -> refOf(rs), domain.trim().toLowerCase(Locale.ROOT));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static InventoryRef refOf(java.sql.ResultSet rs) throws java.sql.SQLException {
        long team = rs.getLong("team_id");
        Long teamId = rs.wasNull() ? null : team;
        boolean act = rs.getBoolean("active");
        boolean actNull = rs.wasNull();
        boolean deleted = rs.getString("deleted_at") != null;
        return new InventoryRef(rs.getLong("id"), rs.getString("domain"), teamId, (actNull || act) && !deleted);
    }

    // ── Yazma ────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * İstisnayı oluşturur ya da günceller. {@code body} yalnız gönderilen alanları taşır; {@code version} istemcinin
     * okuduğu sürüm (istisna yokken null / 0). Oluştururken üç alan da zorunlu. {@code ownerUserId} = çağıranın çözdüğü
     * kişi kimliği ({@code owner_user_id} gönderilmediyse null).
     */
    public Saved save(InventoryRef ref, Map<String, Object> body, Long ownerUserId, String actorName) {
        if (!ref.active()) throw inactive();
        Map<String, Object> b = body == null ? Map.of() : body;
        Long version = PqcVendorService.versionOf(b.get("version"));
        if (tx == null) return saveTx(ref, b, version, ownerUserId, actorName);
        return tx.execute(st -> saveTx(ref, b, version, ownerUserId, actorName));
    }

    private Saved saveTx(InventoryRef ref, Map<String, Object> b, Long version, Long ownerUserId, String actorName) {
        InventoryRef locked = lockRecord(ref);
        if (locked == null || !locked.active()) throw inactive();
        Map<String, Object> cur = get(ref.id());
        long curVersion = cur == null ? 0L : (Long) cur.get("version");
        long sent = version == null ? 0L : version;
        if (sent != curVersion) throw conflict(cur);
        String reason = cur == null ? null : (String) cur.get("reason");
        Long owner = cur == null ? null : (Long) cur.get("owner_user_id");
        String end = cur == null ? null : (String) cur.get("end_date");
        List<String> changed = new ArrayList<>();
        if (b.containsKey("reason")) {
            String v = PqcVendorService.clean("note", b.get("reason"));
            if (!Objects.equals(v, reason)) {
                if (v == null) throw new FieldValidationException("reason", Msg.t("Gerekçe zorunlu.", "A reason is required."));
                if (v.codePointCount(0, v.length()) > REASON_MAX) {
                    throw new FieldValidationException("reason", Msg.t("Gerekçe en çok " + REASON_MAX + " karakter olabilir.",
                            "The reason can be at most " + REASON_MAX + " characters."));
                }
                reason = v;
                changed.add("reason");
            }
        }
        if (b.containsKey("owner_user_id")) {
            if (ownerUserId == null) throw ownerNotFound();
            if (!Objects.equals(ownerUserId, owner)) {
                requireOwnerMember(ownerUserId, ref.teamId());
                owner = ownerUserId;
                changed.add("owner_user_id");
            }
        }
        if (b.containsKey("end_date")) {
            Object raw = b.get("end_date");
            if (raw != null && !(raw instanceof String)) {
                throw new FieldValidationException("end_date", Msg.t("Bitiş günü metin olmalı.", "The end day must be text."));
            }
            String v = raw == null ? null : ((String) raw).trim();
            if (v != null && v.isEmpty()) v = null;
            if (!Objects.equals(v, end)) {
                validateEnd(v);
                end = v;
                changed.add("end_date");
            }
        }
        if (cur == null) {
            if (reason == null) throw new FieldValidationException("reason", Msg.t("Gerekçe zorunlu.", "A reason is required."));
            if (owner == null) throw new FieldValidationException("owner_user_id",
                    Msg.t("Riskin sorumlusunu seçin.", "Choose who owns this risk."));
            if (end == null) throw new FieldValidationException("end_date",
                    Msg.t("Bitiş gününü girin.", "Enter the end day."));
        }
        if (changed.isEmpty()) return new Saved(cur, false, List.of(), false);
        String now = Instant.ofEpochMilli(clock.getAsLong()).toString();
        String name = actorName == null ? null : (actorName.length() > 200 ? actorName.substring(0, 200) : actorName);
        String domain = ref.domain() == null ? null : (ref.domain().length() > 255 ? ref.domain().substring(0, 255) : ref.domain());
        if (cur == null) {
            // Aynı kayda eşzamanlı ikinci oluşturma (kilit yoksa — işlem yöneticisiz çağrı): benzersizlik ihlali = "zaten
            // var" (409 PQC_EXCEPTION_EXISTS + inventory_id). Kilit / kilitlenme hatası (PessimisticLockingFailure) YUTULMAZ
            // — GlobalExceptionHandler'da 503 LOCK_CONFLICT olur (inceleme 2026-12-31).
            try {
                jdbc.update("INSERT INTO pqc_exceptions(inventory_id, team_id, domain, reason, owner_user_id, end_date, "
                        + "created_at, created_by_name, updated_at, updated_by_name, version) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)", ref.id(), ref.teamId(), domain, reason, owner, end,
                        now, name, now, name);
            } catch (DuplicateKeyException dup) {
                throw exists(ref.id());
            }
        } else {
            int n = jdbc.update("UPDATE pqc_exceptions SET team_id = ?, domain = ?, reason = ?, owner_user_id = ?, "
                    + "end_date = ?, updated_at = ?, updated_by_name = ?, version = version + 1 "
                    + "WHERE id = ? AND version = ?", ref.teamId(), domain, reason, owner, end, now, name,
                    cur.get("id"), curVersion);
            if (n == 0) throw conflict(get(ref.id()));
        }
        return new Saved(get(ref.id()), true, List.copyOf(changed), cur == null);
    }

    /**
     * Satır kilidi (inceleme 2026-12-31): ÖNCE kaydın takım satırı, SONRA envanter satırı {@code FOR UPDATE} — takım
     * taşıma (TeamAdminService.moveAll takım satırlarını kilitleyip envanteri taşır) ve kalıcı silme (envanter satırını
     * çocuk satırlardan önce kilitler) ile aynı sıra. Kilit altında yeniden okunan kayıt döner (silinmişse null); takımı
     * çağıranın okuduğundan farklıysa 409 PQC_EXCEPTION_TEAM_CHANGED (yazma kapısı eski takıma göre verildi). İşlem
     * yöneticisi yoksa (el yapımı test) kilit deyimin sonunda bırakılır — davranış bugünkü gibi.
     */
    private InventoryRef lockRecord(InventoryRef ref) {
        if (ref.teamId() != null) {
            jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", Long.class, ref.teamId());
        }
        List<InventoryRef> rows = jdbc.query("SELECT id, domain, team_id, active, deleted_at FROM certificate_inventory "
                + "WHERE id = ? FOR UPDATE", (rs, i) -> refOf(rs), ref.id());
        InventoryRef now = rows.isEmpty() ? null : rows.get(0);
        if (now != null && !Objects.equals(now.teamId(), ref.teamId())) {
            throw new CodedConflictException("PQC_EXCEPTION_TEAM_CHANGED", Msg.t(
                    "Bu kaydın takımı siz açtıktan sonra değişti; listeyi yenileyip yeniden deneyin.",
                    "This record's team changed after you opened it; reload the list and try again."),
                    Map.of("inventory_id", ref.id()));
        }
        return now;
    }

    private static CodedConflictException inactive() {
        return new CodedConflictException("PQC_EXCEPTION_INACTIVE", Msg.t(
                "Bu envanter kaydı etkin değil ya da silinmiş; listeyi yenileyin.",
                "This inventory record is not active or was deleted; reload the list."));
    }

    static CodedConflictException exists(long inventoryId) {
        return new CodedConflictException("PQC_EXCEPTION_EXISTS", Msg.t(
                "Bu sertifika için zaten bir istisna var; onu düzenleyin.",
                "This certificate already has an exception; edit that one."), Map.of("inventory_id", inventoryId));
    }

    /**
     * İstisnayı siler (istemcinin okuduğu sürümle). Yoksa 404 benzeri {@code null}; sürüm farklıysa 409. Silinen satır.
     */
    public Map<String, Object> delete(InventoryRef ref, Long version) {
        if (tx == null) return deleteTx(ref, version);
        return tx.execute(st -> deleteTx(ref, version));
    }

    private Map<String, Object> deleteTx(InventoryRef ref, Long version) {
        lockRecord(ref);   // silinmiş kayıt: istisnası da silindi → aşağıda null
        Map<String, Object> cur = get(ref.id());
        if (cur == null) return null;
        long curVersion = (Long) cur.get("version");
        if (version == null || version != curVersion) throw conflict(cur);
        int n = jdbc.update("DELETE FROM pqc_exceptions WHERE inventory_id = ? AND version = ?", ref.id(), curVersion);
        if (n == 0) {
            Map<String, Object> now = get(ref.id());
            if (now == null) return null;
            throw conflict(now);
        }
        return cur;
    }

    /** Bitiş günü: gerçek gün, bugünden önce değil, bugünden en çok {@value #MAX_YEARS} yıl sonra. */
    void validateEnd(String v) {
        if (v == null) throw new FieldValidationException("end_date", Msg.t("Bitiş gününü girin.", "Enter the end day."));
        LocalDate d = parseDay(v);
        if (d == null) {
            throw new FieldValidationException("end_date", Msg.t("Geçerli bir gün girin (yıl-ay-gün).",
                    "Enter a valid day (year-month-day)."));
        }
        LocalDate today = today();
        if (d.isBefore(today)) {
            throw new FieldValidationException("end_date", Msg.t("Bitiş günü geçmişte olamaz.",
                    "The end day cannot be in the past."));
        }
        if (d.isAfter(today.plusYears(MAX_YEARS))) {
            throw new FieldValidationException("end_date", Msg.t("Bitiş günü bugünden en çok " + MAX_YEARS + " yıl sonra olabilir.",
                    "The end day can be at most " + MAX_YEARS + " years from today."));
        }
    }

    /**
     * Sorumlu kaydın takımının ETKİN üyesi olmalı (birincil ya da ek üyelik); takımsız kayıtta etkin herhangi bir kişi.
     */
    void requireOwnerMember(long userId, Long teamId) {
        List<Boolean> rows = teamId == null
                ? jdbc.query("SELECT u.active FROM app_users u WHERE u.id = ?", (rs, i) -> activeOf(rs), userId)
                : jdbc.query("SELECT u.active FROM app_users u WHERE u.id = ? AND (u.team_id = ? OR EXISTS "
                        + "(SELECT 1 FROM app_user_teams t WHERE t.user_id = u.id AND t.team_id = ?))",
                        (rs, i) -> activeOf(rs), userId, teamId, teamId);
        if (rows.isEmpty()) {
            throw new FieldValidationException("owner_user_id", teamId == null ? Msg.t(
                    "Seçilen kişi bulunamadı. Listeden yeniden seçin.",
                    "The selected person was not found. Pick them again from the list.") : Msg.t(
                    "Sorumlu, kaydın takımının bir üyesi olmalı.",
                    "The owner must be a member of the record's team."));
        }
        if (!Boolean.TRUE.equals(rows.get(0))) {
            throw new FieldValidationException("owner_user_id", Msg.t("Seçilen kişinin hesabı pasif; etkin bir üye seçin.",
                    "The selected person's account is inactive; choose an active member."));
        }
    }

    private static Boolean activeOf(java.sql.ResultSet rs) throws java.sql.SQLException {
        boolean a = rs.getBoolean("active");
        return rs.wasNull() || a;
    }

    static FieldValidationException ownerNotFound() {
        return new FieldValidationException("owner_user_id", Msg.t(
                "Seçilen kişi bulunamadı. Listeden yeniden seçin.",
                "The selected person was not found. Pick them again from the list."));
    }

    private static CodedConflictException conflict(Map<String, Object> cur) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("current_version", cur == null ? 0L : cur.get("version"));
        if (cur != null) {
            extra.put("updated_by", cur.get("updated_by_name"));
            extra.put("updated_at", cur.get("updated_at"));
        }
        return new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                "Bu istisna siz açtıktan sonra başka biri tarafından değiştirildi; son hâlini yükleyip yeniden deneyin.",
                "This exception was changed by someone else after you opened it; load the latest version and try again."), extra);
    }

    // ── Yaşam döngüsü ────────────────────────────────────────────────────────────────────────────────────────────

    /** Envanter kaydı kalıcı silinirken (çağıranın işleminde). */
    public int deleteForInventory(Long inventoryId) {
        if (inventoryId == null) return 0;
        return jdbc.update("DELETE FROM pqc_exceptions WHERE inventory_id = ?", inventoryId);
    }

    /**
     * Takım silinirken (çağıranın işleminde): kopya takım kimliği envanterin güncel takımıyla eşitlenir (kayıt başka takıma
     * geçtiyse ya da takımsız kaldıysa satırı korunur — takımsız kayıtta kopya NULL olur), sonra hâlâ bu takımın kaydına
     * (ya da artık var olmayan bir kayda) bağlı kalanlar silinir. Silinen satır sayısı (inceleme 2026-12-31: takımsız
     * kalan kaydın istisnası da siliniyordu).
     */
    public int deleteForTeam(Long teamId) {
        if (teamId == null) return 0;
        jdbc.update("UPDATE pqc_exceptions SET team_id = (SELECT i.team_id FROM certificate_inventory i "
                + "WHERE i.id = pqc_exceptions.inventory_id) WHERE team_id = ? AND EXISTS (SELECT 1 FROM "
                + "certificate_inventory i WHERE i.id = pqc_exceptions.inventory_id AND (i.team_id IS NULL "
                + "OR i.team_id <> ?))", teamId, teamId);
        return jdbc.update("DELETE FROM pqc_exceptions WHERE team_id = ?", teamId);
    }

    /** Takım taşıma sonucu: taşınan istisna sayısı ve sorumlusu temizlenen istisna sayısı. */
    public record Moved(int moved, int ownerCleared) {}

    /**
     * Takım taşıma ("Taşı"): kopya takım kimliği hedefe geçer (envanter de aynı işlemde taşınır). Sorumlusu artık ne
     * kaynak ne hedef takımın üyesi olan istisnalarda sorumlu TEMİZLENİR (sürüm artar; açık bir düzenleme formu 409 alır)
     * ve sayısı sonuçta döner — hatırlatmaların {@code responsible_cleared} kuralı (inceleme 2026-12-31). Üyelik iki
     * takıma birden bakılarak ölçülür: {@code TeamAdminService.moveAll} kullanıcı üyeliklerini aynı işlemde JPA ile
     * taşır ve henüz yazmamış olabilir.
     */
    public Moved moveTeam(Long from, Long to) {
        if (from == null || to == null) return new Moved(0, 0);
        int cleared = jdbc.update("UPDATE pqc_exceptions SET owner_user_id = NULL, version = version + 1 "
                + "WHERE team_id = ? AND owner_user_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM app_users u "
                + "WHERE u.id = pqc_exceptions.owner_user_id AND (u.team_id IN (?, ?) OR EXISTS (SELECT 1 FROM "
                + "app_user_teams t WHERE t.user_id = u.id AND t.team_id IN (?, ?))))", from, from, to, from, to);
        int moved = jdbc.update("UPDATE pqc_exceptions SET team_id = ? WHERE team_id = ?", to, from);
        return new Moved(moved, cleared);
    }

    /** Takım etkisi (bilgi): takımın istisna sayısı. */
    public long countForTeam(Long teamId) {
        if (teamId == null) return 0;
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM pqc_exceptions WHERE team_id = ?", Long.class, teamId);
        return n == null ? 0 : n;
    }

    /** Sıralama yardımcısı (test). */
    static Comparator<Map<String, Object>> byEnd() {
        return Comparator.comparing(m -> String.valueOf(m.get("end_date")));
    }
}
