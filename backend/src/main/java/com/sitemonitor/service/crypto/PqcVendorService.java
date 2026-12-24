package com.sitemonitor.service.crypto;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.util.Msg;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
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
 * Tedarikçi / dış taraf takibi (2026-12-12, kuantum geçişi paket G2).
 *
 * <p><b>Ne listelenir.</b> Envanterde {@code external_vendor = true} ve etkin olan kayıtlardan kuantum seviyesi CRITICAL ya
 * da RISK olanlar (aday) + zaten bir talep satırı olanlar (seviyesi iyileşse de talep görünür kalır; {@code active_issue
 * = false} yalnız seviye HAZIR / KISMİ iken; BİLİNMİYOR / UYGULANMAZ → {@code null}, "çözüldü" sayılmaz). Seviye Tüm Sertifikalar listesinin ÖNBELLEKLİ satırlarından okunur ({@link CertificateService#getAllLatestForTeams});
 * kapsam aynı kural (SY takımı, {@code null} = tümü). Sabit sorgu sayısı: dış kayıtlar (takım adıyla) + talep satırları
 * (500'lük parçalar).
 *
 * <p><b>Yazma.</b> Yalnız GÖNDERİLEN ve DEĞİŞEN alanlar yazılır; değişmeyen değer yeniden doğrulanmaz. Sürüm koşullu
 * güncelleme: istemci okuduğu {@code version}'ı gönderir, farklıysa 409 {@code CONCURRENT_MODIFICATION} + güncel sürüm /
 * güncelleyen. İlk kayıt ekleme; tekil kısıt yarışını kaybeden 409 alır. Kapı (kapsam / yazma yetkisi) ÇAĞIRANDA.
 */
@Slf4j
@Service
public class PqcVendorService {

    public static final String NOT_CONTACTED = "NOT_CONTACTED";
    public static final String CONTACTED = "CONTACTED";
    public static final String RESPONDED = "RESPONDED";
    public static final String PLANNED = "PLANNED";
    public static final String DONE = "DONE";
    public static final String NO_RESPONSE = "NO_RESPONSE";
    /** Talep durumları (adlar KALICI; sıra = iş akışı; arayüz {@code pqv.status.<kod>}). */
    public static final List<String> STATUSES = List.of(NOT_CONTACTED, CONTACTED, RESPONDED, PLANNED, DONE, NO_RESPONSE);
    /** Aday seviyeleri: bu seviyedeki dış kayıt listelenir. */
    public static final List<String> CANDIDATE_LEVELS = List.of(PqcReadiness.CRITICAL, PqcReadiness.RISK);

    public static final int VENDOR_NAME_MAX = 200;
    public static final int CONTACT_MAX = 300;
    public static final int NOTE_MAX = 1000;
    /** Liste en çok bu kadar kayıt döner (fazlası {@code truncated}). */
    public static final int LIST_MAX = 1000;
    /** Gövdede tanınan alanlar (yalnız bunlar yazılır). */
    public static final List<String> FIELDS = List.of("status", "vendor_name", "vendor_contact", "last_contact_date",
            "expected_date", "note");
    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");

    /** Envanter kaydının kapı için gereken kısmı. */
    public record InventoryRef(long id, String domain, Long teamId, boolean external, boolean active) {}

    /** Kayıt sonucu: talep satırı (DTO) + değişti mi + değişen alan adları. */
    public record Saved(Map<String, Object> request, boolean changed, List<String> changedFields) {}

    final JdbcTemplate jdbc;
    private final CertificateService certificateService;
    private TransactionTemplate tx;
    LongSupplier clock = System::currentTimeMillis;

    /** Her deyim için sorgu zaman aşımı (sn) — kilit beklemesi isteği havuzun soket süresince asılı tutmaz. */
    static final int QUERY_TIMEOUT_SECONDS = 10;

    public PqcVendorService(JdbcTemplate jdbc, CertificateService certificateService) {
        this.jdbc = withQueryTimeout(jdbc);
        this.certificateService = certificateService;
    }

    /** Aynı veri kaynağında, sorgu zaman aşımlı ayrı şablon (paylaşılan şablona dokunulmaz; işlemlere katılır). */
    static JdbcTemplate withQueryTimeout(JdbcTemplate shared) {
        if (shared == null || shared.getDataSource() == null) return shared;
        JdbcTemplate own = new JdbcTemplate(shared.getDataSource());
        own.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return own;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(PlatformTransactionManager tm) {
        this.tx = tm == null ? null : new TransactionTemplate(tm);
    }

    // ── Liste ────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Kapsamdaki dış kayıtların takip listesi. {@code teamIds} null = tüm takımlar; boş = hiçbiri (sorgu yok).
     */
    public Map<String, Object> list(Collection<Long> teamIds) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("statuses", STATUSES);
        out.put("candidate_levels", CANDIDATE_LEVELS);
        out.put("deadline", PqcOverviewService.DEADLINE.toString());
        out.put("today", today().toString());
        if (teamIds != null && teamIds.isEmpty()) {
            out.put("items", List.of());
            out.put("external_total", 0);
            out.put("truncated", false);
            out.put("counts", counts(List.of(), today().toString()));
            return out;
        }
        List<Map<String, Object>> external = externalInventory(teamIds);
        Map<String, CertificateDto> byDomain = new HashMap<>();
        for (CertificateDto c : certificateService.getAllLatestForTeams(teamIds)) {
            if (c != null && c.getDomain() != null) byDomain.put(c.getDomain().toLowerCase(Locale.ROOT), c);
        }
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> e : external) ids.add((Long) e.get("inventory_id"));
        Map<Long, Map<String, Object>> requests = requestsByInventory(ids);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> e : external) {
            String domain = (String) e.get("domain");
            CertificateDto c = domain == null ? null : byDomain.get(domain.toLowerCase(Locale.ROOT));
            String raw = c == null ? null : c.getPqcLevel();
            String level = raw != null && PqcReadiness.LEVELS.contains(raw) ? raw : PqcReadiness.UNKNOWN;
            boolean candidate = CANDIDATE_LEVELS.contains(level);
            Map<String, Object> req = requests.get((Long) e.get("inventory_id"));
            if (!candidate && req == null) continue;
            Map<String, Object> m = new LinkedHashMap<>(e);
            m.put("level", level);
            m.put("reasons", c == null || c.getPqcReasons() == null ? List.of() : c.getPqcReasons());
            m.put("active_issue", activeIssue(level));
            if (c != null) {
                if (m.get("team_name") == null && c.getTeamName() != null) m.put("team_name", c.getTeamName());
                m.put("issuer_cn", c.getIssuerCn());
                m.put("not_after", c.getNotAfter());
                m.put("days_remaining", c.getDaysRemaining());
                m.put("tls13_supported", c.pqcTls13Value());
                m.put("pq_kex_group", c.pqcKexGroupValue());
                m.put("chrome_p256_ca_link", c.pqcCaLinkValue());
                m.put("pq_hello_compat", c.getPqHelloCompat());
            }
            m.put("request", req);
            items.add(m);
        }
        items.sort(Comparator
                .comparingInt((Map<String, Object> m) -> issueRank(m.get("active_issue")))
                .thenComparingInt(m -> PqcReadiness.LEVELS.indexOf((String) m.get("level")))
                .thenComparingInt(m -> STATUSES.indexOf(statusOf(m)))
                .thenComparing(m -> String.valueOf(m.get("domain"))));
        boolean truncated = items.size() > LIST_MAX;
        out.put("counts", counts(items, today().toString()));
        if (truncated) items = new ArrayList<>(items.subList(0, LIST_MAX));
        out.put("items", items);
        out.put("external_total", external.size());
        out.put("truncated", truncated);
        return out;
    }

    /**
     * Etkin sorun mu (2026-12-24, paket H): aday seviye (KRİTİK / RİSK) → true; ölçümün sorunu GÖRMEDİĞİ kanıtlanmış seviye
     * (HAZIR / KISMİ) → false; ölçülemeyen ya da uygulanmayan (BİLİNMİYOR / UYGULANMAZ) → null. Bilinmeyen asla "çözüldü"
     * sayılmaz (ön yüz yalnız {@code false}'u çözülmüş sayar).
     */
    static Boolean activeIssue(String level) {
        if (CANDIDATE_LEVELS.contains(level)) return Boolean.TRUE;
        if (PqcReadiness.READY.equals(level) || PqcReadiness.PARTIAL.equals(level)) return Boolean.FALSE;
        return null;
    }

    /** Sıra: etkin sorun → bilinmeyen → çözülmüş. */
    private static int issueRank(Object v) {
        return Boolean.TRUE.equals(v) ? 0 : Boolean.FALSE.equals(v) ? 2 : 1;
    }

    /** Talebi olmayan satırın durumu NOT_CONTACTED sayılır. */
    static String statusOf(Map<String, Object> item) {
        Object r = item.get("request");
        if (r instanceof Map<?, ?> m && m.get("status") instanceof String s && STATUSES.contains(s)) return s;
        return NOT_CONTACTED;
    }

    /** Durum sayıları (sıfırlar dâhil) + etkin sorun / çözülmüş ayrımı — kesilmeden ÖNCEKİ tüm satırlar. */
    static Map<String, Object> counts(List<Map<String, Object>> items, String today) {
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : STATUSES) byStatus.put(s, 0);
        int active = 0, resolved = 0, unknown = 0, overdue = 0;
        for (Map<String, Object> m : items) {
            byStatus.merge(statusOf(m), 1, Integer::sum);
            Object ai = m.get("active_issue");
            if (Boolean.TRUE.equals(ai)) active++;
            else if (Boolean.FALSE.equals(ai)) resolved++;
            else unknown++;
            Object r = m.get("request");
            if (r instanceof Map<?, ?> rm && rm.get("expected_date") instanceof String d && d.compareTo(today) < 0
                    && !DONE.equals(rm.get("status")) && Boolean.TRUE.equals(m.get("active_issue"))) {
                overdue++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", items.size());
        out.put("by_status", byStatus);
        out.put("active", active);
        out.put("resolved", resolved);
        out.put("unknown", unknown);
        out.put("overdue", overdue);
        return out;
    }

    private List<Map<String, Object>> externalInventory(Collection<Long> teamIds) {
        StringBuilder sql = new StringBuilder("SELECT i.id, i.domain, i.port, i.team_id, i.tier, t.name AS team_name "
                + "FROM certificate_inventory i LEFT JOIN teams t ON t.id = i.team_id "
                + "WHERE i.external_vendor = TRUE AND (i.active IS NULL OR i.active = TRUE) AND i.deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        if (teamIds != null) {
            List<Long> clean = teamIds.stream().filter(Objects::nonNull).distinct().toList();
            if (clean.isEmpty()) return List.of();
            sql.append(" AND i.team_id IN (").append(String.join(", ", Collections.nCopies(clean.size(), "?"))).append(")");
            args.addAll(clean);
        }
        sql.append(" ORDER BY i.id");
        return jdbc.query(sql.toString(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("inventory_id", rs.getLong("id"));
            m.put("domain", rs.getString("domain"));
            int port = rs.getInt("port");
            m.put("port", rs.wasNull() ? 443 : port);
            long team = rs.getLong("team_id");
            m.put("team_id", rs.wasNull() ? null : team);
            m.put("team_name", rs.getString("team_name"));
            int tier = rs.getInt("tier");
            m.put("tier", rs.wasNull() ? null : tier);
            return m;
        }, args.toArray());
    }

    private Map<Long, Map<String, Object>> requestsByInventory(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new HashMap<>();
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            jdbc.query(SELECT_REQUEST + " WHERE inventory_id IN ("
                    + String.join(", ", Collections.nCopies(chunk.size(), "?")) + ")", rs -> {
                Map<String, Object> m = mapRequest(rs);
                out.put((Long) m.get("inventory_id"), m);
            }, chunk.toArray());
        }
        return out;
    }

    static final String SELECT_REQUEST = "SELECT id, inventory_id, team_id, domain, status, vendor_name, vendor_contact, "
            + "last_contact_date, expected_date, note, created_at, created_by_name, updated_at, updated_by_name, version "
            + "FROM pqc_vendor_requests";

    private static Map<String, Object> mapRequest(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("inventory_id", rs.getLong("inventory_id"));
        m.put("status", rs.getString("status"));
        m.put("vendor_name", rs.getString("vendor_name"));
        m.put("vendor_contact", rs.getString("vendor_contact"));
        m.put("last_contact_date", rs.getString("last_contact_date"));
        m.put("expected_date", rs.getString("expected_date"));
        m.put("note", rs.getString("note"));
        m.put("created_at", rs.getString("created_at"));
        m.put("created_by_name", rs.getString("created_by_name"));
        m.put("updated_at", rs.getString("updated_at"));
        m.put("updated_by_name", rs.getString("updated_by_name"));
        m.put("version", rs.getLong("version"));
        return m;
    }

    /** Tek talep satırı (envanter kimliğiyle) — yoksa null. */
    public Map<String, Object> request(long inventoryId) {
        List<Map<String, Object>> rows = jdbc.query(SELECT_REQUEST + " WHERE inventory_id = ?", (rs, i) -> mapRequest(rs), inventoryId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Envanter kaydının kapı bilgisi — yoksa null. */
    public InventoryRef ref(long inventoryId) {
        List<InventoryRef> rows = jdbc.query("SELECT id, domain, team_id, external_vendor, active, deleted_at "
                + "FROM certificate_inventory WHERE id = ?", (rs, i) -> {
                    long team = rs.getLong("team_id");
                    Long teamId = rs.wasNull() ? null : team;
                    boolean ext = rs.getBoolean("external_vendor") && !rs.wasNull();
                    boolean act = rs.getBoolean("active");
                    boolean actNull = rs.wasNull();
                    boolean deleted = rs.getString("deleted_at") != null;
                    return new InventoryRef(rs.getLong("id"), rs.getString("domain"), teamId, ext, (actNull || act) && !deleted);
                }, inventoryId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ── Yazma ────────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Talebi kaydeder (yoksa oluşturur). {@code body} yalnız gönderilen alanları taşır; {@code version} istemcinin okuduğu
     * sürüm (talep yokken null / 0). Kayıt dış taraf değilse 409 {@code PQC_VENDOR_NOT_EXTERNAL}.
     */
    public Saved save(InventoryRef ref, Map<String, Object> body, String actorName) {
        if (!ref.external() || !ref.active()) {
            throw new CodedConflictException("PQC_VENDOR_NOT_EXTERNAL", Msg.t(
                    "Bu kayıt artık etkin bir dış taraf (tedarikçi) kaydı değil; listeyi yenileyin.",
                    "This record is no longer an active external-vendor record; reload the list."));
        }
        Map<String, Object> b = body == null ? Map.of() : body;
        Long version = versionOf(b.get("version"));
        if (tx == null) return saveTx(ref, b, version, actorName);
        return tx.execute(st -> saveTx(ref, b, version, actorName));
    }

    private Saved saveTx(InventoryRef ref, Map<String, Object> b, Long version, String actorName) {
        Map<String, Object> cur = request(ref.id());
        long curVersion = cur == null ? 0L : (Long) cur.get("version");
        long sent = version == null ? 0L : version;
        if (sent != curVersion) throw conflict(cur);
        Map<String, String> next = new LinkedHashMap<>();
        next.put("status", cur == null ? NOT_CONTACTED : (String) cur.get("status"));
        for (String f : FIELDS.subList(1, FIELDS.size())) next.put(f, cur == null ? null : (String) cur.get(f));
        List<String> changed = new ArrayList<>();
        for (String f : FIELDS) {
            if (!b.containsKey(f)) continue;
            String v = clean(f, b.get(f));
            if (Objects.equals(v, next.get(f))) continue;   // değişmeyen değer yeniden doğrulanmaz
            validate(f, v);
            next.put(f, v);
            changed.add(f);
        }
        if (changed.isEmpty()) return new Saved(cur, false, List.of());
        String now = Instant.ofEpochMilli(clock.getAsLong()).toString();
        String name = actorName == null ? null : (actorName.length() > 200 ? actorName.substring(0, 200) : actorName);
        String domain = ref.domain() == null ? null : (ref.domain().length() > 255 ? ref.domain().substring(0, 255) : ref.domain());
        try {
            if (cur == null) {
                jdbc.update("INSERT INTO pqc_vendor_requests(inventory_id, team_id, domain, status, vendor_name, vendor_contact, "
                        + "last_contact_date, expected_date, note, created_at, created_by_name, updated_at, updated_by_name, version) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)", ref.id(), ref.teamId(), domain, next.get("status"),
                        next.get("vendor_name"), next.get("vendor_contact"), next.get("last_contact_date"),
                        next.get("expected_date"), next.get("note"), now, name, now, name);
            } else {
                int n = jdbc.update("UPDATE pqc_vendor_requests SET team_id = ?, domain = ?, status = ?, vendor_name = ?, "
                        + "vendor_contact = ?, last_contact_date = ?, expected_date = ?, note = ?, updated_at = ?, "
                        + "updated_by_name = ?, version = version + 1 WHERE id = ? AND version = ?",
                        ref.teamId(), domain, next.get("status"), next.get("vendor_name"), next.get("vendor_contact"),
                        next.get("last_contact_date"), next.get("expected_date"), next.get("note"), now, name,
                        cur.get("id"), curVersion);
                if (n == 0) throw conflict(request(ref.id()));
            }
        } catch (DataIntegrityViolationException | org.springframework.dao.ConcurrencyFailureException race) {
            throw conflict(null);
        }
        return new Saved(request(ref.id()), true, List.copyOf(changed));
    }

    private static CodedConflictException conflict(Map<String, Object> cur) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("current_version", cur == null ? 0L : cur.get("version"));
        if (cur != null) {
            extra.put("updated_by", cur.get("updated_by_name"));
            extra.put("updated_at", cur.get("updated_at"));
        }
        return new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                "Bu talep siz açtıktan sonra başka biri tarafından değiştirildi; son hâlini yükleyip yeniden deneyin.",
                "This request was changed by someone else after you opened it; load the latest version and try again."), extra);
    }

    static Long versionOf(Object v) {
        if (v == null) return null;
        if (v instanceof Integer || v instanceof Long) {
            long n = ((Number) v).longValue();
            if (n >= 0) return n;
        }
        throw new FieldValidationException("version", Msg.t("Sürüm geçersiz.", "The version is not valid."));
    }

    /** Gövde değerini metne çevirir (tür hatası → alan hatası); boş metin = null (alanı temizle). */
    static String clean(String field, Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) {
            throw new FieldValidationException(field, Msg.t("Değer metin olmalı.", "The value must be text."));
        }
        boolean multiline = "note".equals(field);
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            if (multiline && (cp == '\n' || cp == '\t')) sb.appendCodePoint(cp);
            else if (cp == '\r') { /* CR atılır, LF kalır */ }
            else if (Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 || cp == 0x85) sb.append(' ');
            else sb.appendCodePoint(cp);
        });
        String v = sb.toString().strip();
        if ("status".equals(field)) v = v.toUpperCase(Locale.ROOT);
        return v.isEmpty() ? null : v;
    }

    void validate(String field, String v) {
        switch (field) {
            case "status" -> {
                if (v == null || !STATUSES.contains(v)) {
                    throw new FieldValidationException("status", Msg.t("Geçerli bir durum seçin.", "Choose a valid status."));
                }
            }
            case "vendor_name" -> max(field, v, VENDOR_NAME_MAX);
            case "vendor_contact" -> max(field, v, CONTACT_MAX);
            case "note" -> max(field, v, NOTE_MAX);
            case "last_contact_date" -> {
                LocalDate d = date(field, v);
                if (d != null && d.isAfter(today())) {
                    throw new FieldValidationException(field, Msg.t("Son temas günü gelecekte olamaz.",
                            "The last contact day cannot be in the future."));
                }
            }
            case "expected_date" -> date(field, v);
            default -> { }
        }
    }

    private static void max(String field, String v, int max) {
        if (v != null && v.codePointCount(0, v.length()) > max) {
            throw new FieldValidationException(field, Msg.t("En çok " + max + " karakter olabilir.",
                    "At most " + max + " characters."));
        }
    }

    private static LocalDate date(String field, String v) {
        if (v == null) return null;
        if (v.length() != 10) throw badDate(field);
        try {
            LocalDate d = LocalDate.parse(v);
            if (d.getYear() < 2000 || d.getYear() > 2100) throw badDate(field);
            return d;
        } catch (DateTimeParseException e) {
            throw badDate(field);
        }
    }

    private static FieldValidationException badDate(String field) {
        return new FieldValidationException(field, Msg.t("Geçerli bir gün girin (yıl-ay-gün).", "Enter a valid day (year-month-day)."));
    }

    LocalDate today() {
        return Instant.ofEpochMilli(clock.getAsLong()).atZone(ZONE).toLocalDate();
    }

    // ── Yaşam döngüsü ────────────────────────────────────────────────────────────────────────────────────────────

    /** Envanter kaydı kalıcı silinirken (çağıranın işleminde). */
    public int deleteForInventory(Long inventoryId) {
        if (inventoryId == null) return 0;
        return jdbc.update("DELETE FROM pqc_vendor_requests WHERE inventory_id = ?", inventoryId);
    }

    /**
     * Takım silinirken (çağıranın işleminde): önce kopya takım kimliği envanterin güncel takımıyla eşitlenir (kayıt başka
     * takıma geçtiyse satırı korunur), sonra hâlâ bu takımda kalanlar silinir. Silinen satır sayısı.
     */
    public int deleteForTeam(Long teamId) {
        if (teamId == null) return 0;
        jdbc.update("UPDATE pqc_vendor_requests SET team_id = (SELECT i.team_id FROM certificate_inventory i "
                + "WHERE i.id = pqc_vendor_requests.inventory_id) WHERE team_id = ? AND EXISTS (SELECT 1 FROM "
                + "certificate_inventory i WHERE i.id = pqc_vendor_requests.inventory_id AND i.team_id IS NOT NULL "
                + "AND i.team_id <> ?)", teamId, teamId);
        return jdbc.update("DELETE FROM pqc_vendor_requests WHERE team_id = ?", teamId);
    }

    /** Takım taşıma ("Taşı"): kopya takım kimliği hedefe geçer (envanter de aynı işlemde taşınır). */
    public int moveTeam(Long from, Long to) {
        if (from == null || to == null) return 0;
        return jdbc.update("UPDATE pqc_vendor_requests SET team_id = ? WHERE team_id = ?", to, from);
    }

    /** Takım etkisi (bilgi): takımın talep sayısı. */
    public long countForTeam(Long teamId) {
        if (teamId == null) return 0;
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM pqc_vendor_requests WHERE team_id = ?", Long.class, teamId);
        return n == null ? 0 : n;
    }
}
