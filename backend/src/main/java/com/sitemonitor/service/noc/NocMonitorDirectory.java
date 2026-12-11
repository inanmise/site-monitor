package com.sitemonitor.service.noc;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * On izleme türünün 7/24 okuma modeli — kapsam, grup kullanım sayısı ve alarm→izleme eşlemesi TEK sorgu
 * kümesinden beslenir (tür başına varlık yüklemek, sentetik script/sayfa hızı gövdelerini de çekerdi; tek pod).
 *
 * <p><b>DNS/Port çift kaynaklıdır</b> (proje tuzağı): envanterden TÜREYEN satırın {@code team_id}'si yalnız
 * oluşturulurken kopyalanır ve bir daha tazelenmez; takım ENVANTERDEN (alan adı → envanter) okunur.
 * {@code MonitoringController.effectiveTeam} ile aynı kural: standalone → kendi takımı; türev → envanterin
 * takımı (envanter kaydı yoksa saklanan değer). Türev satır yalnız envanter kaydı AKTİF ve silinmemişken
 * listelenir (Port/DNS listeleri de öyle gösterir); standalone satırda silinmiş ({@code deleted_at}) atlanır.
 * Envanter türevlerinin görünürlüğü UG takımını da kapsar ({@code inventoryViewable} ile aynı).
 *
 * <p><b>Maliyet</b> (yayın öncesi inceleme): envanter YALNIZ DNS/Port satırları için okunur; tekil aramalarda
 * ({@link #find}, kimliksiz {@link #forAlert}) tüm tablo değil yalnız ilgili alan adı sorgulanır. Fırtına gibi çok
 * üyeli değerlendirmeler {@link #snapshot()} ile TEK anlık görüntü kurar: tür başına bir tablo okuması + en çok bir
 * envanter okuması, bütün üyeler için yeniden kullanılır (fırtına iş parçacığında üye başına sorgu yok).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NocMonitorDirectory {

    private final JdbcTemplate jdbc;

    /**
     * Bir izleme satırı. {@code teamId} ETKİN takım; {@code ugTeamId} yalnız envanter kökenlilerde (görünürlük).
     * {@code active} = izleme çalışıyor mu (türevde envanter de canlı olmalı).
     */
    public record Row(NocType type, long id, String name, String target, Long teamId, Long ugTeamId,
                      boolean active, boolean nocNotify, String nocGroupIds, boolean derived) {
        public String key() { return type.name() + ":" + id; }
    }

    record Inv(Long teamId, Long ugTeamId, int port) {}

    static boolean needsInventory(NocType t) {
        return t == NocType.DNS || t == NocType.PORT;
    }

    /** Alarmın hedef anahtarına karşılık gelen kolon (kimliksiz eşleme). */
    static String keyColumn(NocType t) {
        return switch (t) {
            case SSL, DNS, DOMAIN -> "domain";
            case PING, PORT -> "host";
            case HTTP, KEYWORD, PAGE, PAGESPEED -> "url";
            case SCRIPTED, DBQUERY, HEARTBEAT -> "name";   // ad = alarm anahtarı (dbquery / nabız: küresel tekil)
        };
    }

    // ── Toplu okuma ──────────────────────────────────────────────────────────

    /** Tüm izlemeler (on tür) — envanter en çok BİR kez okunur. */
    public List<Row> all() {
        List<Row> out = new ArrayList<>();
        Map<String, Inv> inv = null;
        for (NocType t : NocType.values()) {
            try {
                if (needsInventory(t) && inv == null) inv = liveInventory();
                Map<String, Inv> invMap = inv;
                out.addAll(load(t, invMap == null ? d -> null : d -> invMap.get(d), "", new Object[0]));
            } catch (Exception e) {
                // Bir tablonun okunamaması (yükseltme sırasında eksik kolon) BÜTÜN kapsam ekranını düşürmesin;
                // o tür eksik görünür ve günlüğe yazılır.
                log.warn("7/24 kapsamı: {} izlemeleri okunamadı: {}", t, e.getMessage());
            }
        }
        return out;
    }

    /** {@link #byIds} IN listesi parça boyu. */
    static final int BY_IDS_CHUNK = 500;

    /**
     * Yalnız istenen (tür, kimlik) satırları (2026-11-17 perf, alarm iletimi listesi): {@link #all()} her istekte on türün BÜTÜN
     * izlemelerini okuyordu. Satır içeriği {@link #all()} ile birebir aynı (aynı {@code load}; DNS/Port için aynı canlı envanter
     * haritası, gerekirse EN ÇOK bir kez); bir türün okunamaması {@link #all()} gibi o türü atlar ve günlüğe yazar. Sıra: tür
     * sırası (NocType), tür içinde parça sırası. Var olmayan / türev-envanteri canlı olmayan kimlik sonuçta yer almaz.
     */
    public List<Row> byIds(Map<NocType, ? extends Collection<Long>> wanted) {
        return byIds(wanted, null);
    }

    /**
     * {@link #byIds(Map)} + okunamayan türler (2026-12-11, nöbet rutini sorun bağı — inceleme B2): bir türün okuması
     * düşerse o tür {@code failedTypes}'a eklenir (çağıran o türün kayıtlarını "bilinmiyor" sayar, "silinmiş" DEĞİL).
     * Türev DNS / Port için envanter yalnız İSTENEN satırların alan adlarıyla okunur (inceleme P1 — tüm
     * {@code certificate_inventory} her istekte okunmuyordu; satır içeriği {@link #all()} ile aynı).
     */
    public List<Row> byIds(Map<NocType, ? extends Collection<Long>> wanted, java.util.Set<NocType> failedTypes) {
        List<Row> out = new ArrayList<>();
        if (wanted == null || wanted.isEmpty()) return out;
        Map<NocType, List<Long>> idsByType = new EnumMap<>(NocType.class);
        for (NocType t : NocType.values()) {
            Collection<Long> raw = wanted.get(t);
            if (raw == null || raw.isEmpty()) continue;
            List<Long> ids = new ArrayList<>(new LinkedHashSet<>(raw));
            ids.removeIf(java.util.Objects::isNull);
            if (!ids.isEmpty()) idsByType.put(t, ids);
        }
        // Türev satırların envanteri: önce istenen DNS / Port satırlarının alan adları, sonra TEK envanter okuması
        Map<String, Inv> inv = null;
        boolean invFailed = false;
        if (idsByType.containsKey(NocType.DNS) || idsByType.containsKey(NocType.PORT)) {
            try {
                java.util.Set<String> domains = new LinkedHashSet<>();
                for (NocType t : List.of(NocType.DNS, NocType.PORT)) {
                    List<Long> ids = idsByType.get(t);
                    if (ids != null) domains.addAll(derivedDomains(t, ids));
                }
                inv = inventoryFor(domains);
            } catch (Exception e) {
                invFailed = true;
                log.warn("7/24 kapsamı: türev izlemelerin envanteri okunamadı: {}", e.getMessage());
            }
        }
        for (Map.Entry<NocType, List<Long>> e : idsByType.entrySet()) {
            NocType t = e.getKey();
            List<Long> ids = e.getValue();
            if (needsInventory(t) && invFailed) {
                if (failedTypes != null) failedTypes.add(t);
                continue;
            }
            try {
                Map<String, Inv> invMap = inv;
                Function<String, Inv> lookup = invMap == null ? d -> null : d -> invMap.get(d);
                List<Row> typeRows = new ArrayList<>();
                for (int i = 0; i < ids.size(); i += BY_IDS_CHUNK) {
                    List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + BY_IDS_CHUNK));
                    String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
                    typeRows.addAll(load(t, lookup, " AND id IN (" + marks + ")", chunk.toArray()));
                }
                out.addAll(typeRows);
            } catch (Exception ex) {
                if (failedTypes != null) failedTypes.add(t);
                log.warn("7/24 kapsamı: {} izlemeleri okunamadı: {}", t, ex.getMessage());
            }
        }
        return out;
    }

    /** Verilen DNS / Port satırlarından TÜREV olanların alan adları (küçük harf). */
    private List<String> derivedDomains(NocType t, List<Long> ids) {
        String table = t == NocType.DNS ? "dns_monitors" : "port_monitors";
        String col = t == NocType.DNS ? "domain" : "host";
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += BY_IDS_CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + BY_IDS_CHUNK));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            out.addAll(jdbc.queryForList("SELECT LOWER(" + col + ") FROM " + table + " WHERE deleted_at IS NULL "
                    + "AND (standalone IS NULL OR standalone = FALSE) AND " + col + " IS NOT NULL AND id IN (" + marks + ")",
                    String.class, chunk.toArray()));
        }
        return out;
    }

    /** Yalnız verilen alan adlarının (küçük harf) aktif, silinmemiş envanter kaydı — 500'lük parçalar; boş → sorgu yok. */
    Map<String, Inv> inventoryFor(Collection<String> lowerDomains) {
        Map<String, Inv> m = new HashMap<>();
        if (lowerDomains == null || lowerDomains.isEmpty()) return m;
        List<String> all = new ArrayList<>(new LinkedHashSet<>(lowerDomains));
        for (int i = 0; i < all.size(); i += BY_IDS_CHUNK) {
            List<String> chunk = all.subList(i, Math.min(all.size(), i + BY_IDS_CHUNK));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            jdbc.query("SELECT domain, team_id, ug_team_id, port FROM certificate_inventory WHERE LOWER(domain) IN (" + marks
                            + ") AND deleted_at IS NULL AND active = TRUE",
                    rs -> {
                        String d = rs.getString(1);
                        if (d != null) m.put(d.toLowerCase(Locale.ROOT),
                                new Inv(longOrNull(rs, 2), longOrNull(rs, 3), rs.getObject(4) == null ? 443 : rs.getInt(4)));
                    }, chunk.toArray());
        }
        return m;
    }

    /** Tek türün izlemeleri (envanter yalnız DNS/Port için). */
    public List<Row> ofType(NocType t) {
        Map<String, Inv> inv = needsInventory(t) ? liveInventory() : Map.of();
        return load(t, inv::get, "", new Object[0]);
    }

    /** Arama sonucu: satırlar + {@code more} = sınır doldu (daha fazla aday olabilir). */
    public record SearchResult(List<Row> rows, boolean more) { }

    /**
     * Ad ya da hedef içinde geçen izlemeler (2026-12-11, nöbet rutini sorun bağı seçicisi): {@code likeLower} çağıranın
     * hazırladığı küçük harf LIKE kalıbı ({@code !} kaçışlı), en yeni önce, en çok {@code limit}. Satır içeriği {@link #find}
     * ile aynı; görünürlük KARARI çağıranın. {@code teamScope} = okuyanın göreceği takımlar — SQL ÖN süzgeci (üst küme;
     * inceleme B4: kapsam okumadan SONRA süzülünce başka takımların yeni kayıtları sınırı doldurup okuyanın kaydı hiç
     * çıkmıyordu): {@code null} = süzme yok, boş = sorgu yok. Türev DNS / Port envanteri yalnız aday satırların alan adlarıyla
     * okunur (inceleme P2 — tüm envanter her aramada iki kez okunuyordu).
     */
    public SearchResult search(NocType t, String likeLower, int limit, Collection<Long> teamScope) {
        if (teamScope != null && teamScope.isEmpty()) return new SearchResult(List.of(), false);
        int lim = Math.max(1, limit);
        String nameCol = t == NocType.SSL ? "domain" : "name";
        String key = keyColumn(t);
        List<Object> args = new ArrayList<>();
        args.add(likeLower);
        args.add(likeLower);
        StringBuilder where = new StringBuilder(" AND (LOWER(" + nameCol + ") LIKE ? ESCAPE '!' OR LOWER(" + key + ") LIKE ? ESCAPE '!')");
        if (teamScope != null) where.append(scopeClause(t, teamScope, args));
        if (!needsInventory(t)) {
            args.add(lim);
            List<Row> rows = load(t, d -> null, where + " ORDER BY id DESC LIMIT ?", args.toArray());
            return new SearchResult(rows, rows.size() >= lim);
        }
        String table = t == NocType.DNS ? "dns_monitors" : "port_monitors";
        args.add(lim);
        List<Long> ids = jdbc.queryForList("SELECT id FROM " + table + " WHERE deleted_at IS NULL" + where
                + " ORDER BY id DESC LIMIT ?", Long.class, args.toArray());
        if (ids.isEmpty()) return new SearchResult(List.of(), false);
        java.util.Set<NocType> failed = java.util.EnumSet.noneOf(NocType.class);
        List<Row> rows = new ArrayList<>(byIds(Map.of(t, ids), failed));
        if (!failed.isEmpty()) throw new IllegalStateException(t + " izlemeleri okunamadı");
        rows.sort((a, b) -> Long.compare(b.id(), a.id()));
        return new SearchResult(rows, ids.size() >= lim);
    }

    /** Arama kapsamı (üst küme): satırın takımı ya da (SSL) UG takımı ya da (türev DNS / Port) envanterin SY / UG takımı. */
    private static String scopeClause(NocType t, Collection<Long> teams, List<Object> args) {
        String marks = String.join(",", java.util.Collections.nCopies(teams.size(), "?"));
        if (t == NocType.SSL) {
            args.addAll(teams);
            args.addAll(teams);
            return " AND (team_id IN (" + marks + ") OR ug_team_id IN (" + marks + "))";
        }
        if (needsInventory(t)) {
            String col = t == NocType.DNS ? "domain" : "host";
            args.addAll(teams);
            args.addAll(teams);
            args.addAll(teams);
            return " AND (team_id IN (" + marks + ") OR ((standalone IS NULL OR standalone = FALSE) AND LOWER(" + col + ") IN "
                    + "(SELECT LOWER(ci.domain) FROM certificate_inventory ci WHERE ci.deleted_at IS NULL AND ci.active = TRUE "
                    + "AND (ci.team_id IN (" + marks + ") OR ci.ug_team_id IN (" + marks + ")))))";
        }
        args.addAll(teams);
        return " AND team_id IN (" + marks + ")";
    }

    // ── Tekil okuma ──────────────────────────────────────────────────────────

    /** Tek izleme (yoksa null) — envanterden yalnız o satırın alan adı okunur. */
    public Row find(NocType t, long id) {
        List<Row> rows = load(t, singleInventory(), " AND id = ?", new Object[]{id});
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Alarm → izleme. Önce bağlamdaki {@code monitor_id} (sweep bağlamı taşır); yoksa hedef anahtarıyla
     * (host/url/alan adı) eşleşen satırlar — birden çok eşleşmede 7/24'ü AÇIK olan tercih edilir. SSL (envanter)
     * alan adıyla çözülür. Tablonun tamamı OKUNMAZ.
     */
    public Row forAlert(NocType type, String domain, Object monitorId) {
        if (type == null) return null;
        Long id = idOf(monitorId);
        if (id != null && type != NocType.SSL) {
            Row r = find(type, id);
            if (r != null) return r;
        }
        if (domain == null || domain.isBlank()) return null;
        return pick(load(type, singleInventory(), " AND LOWER(" + keyColumn(type) + ") = ?",
                new Object[]{domain.trim().toLowerCase(Locale.ROOT)}));
    }

    private static Row pick(List<Row> rows) {
        Row best = null;
        for (Row r : rows) if (best == null || (r.nocNotify() && !best.nocNotify())) best = r;
        return best;
    }

    // ── Anlık görüntü (çok üyeli değerlendirme) ──────────────────────────────

    public Snapshot snapshot() {
        return new Snapshot();
    }

    /**
     * Bir değerlendirme boyunca yeniden kullanılan okuma: tür başına tablo EN ÇOK bir kez, envanter EN ÇOK bir kez
     * (yalnız DNS/Port gerekirse). Tür+kimlik ve tür+anahtar dizinleri bellekte.
     */
    public class Snapshot {
        private Map<String, Inv> inventory;
        private final Map<NocType, List<Row>> rows = new EnumMap<>(NocType.class);
        private final Map<NocType, Map<Long, Row>> byId = new EnumMap<>(NocType.class);
        private final Map<NocType, Map<String, Row>> byKey = new EnumMap<>(NocType.class);

        private Map<String, Inv> inventory() {
            if (inventory == null) inventory = liveInventory();
            return inventory;
        }

        List<Row> rows(NocType t) {
            return rows.computeIfAbsent(t, x -> {
                List<Row> list = load(x, needsInventory(x) ? d -> inventory().get(d) : d -> null, "", new Object[0]);
                Map<Long, Row> ids = new HashMap<>();
                Map<String, Row> keys = new HashMap<>();
                for (Row r : list) {
                    ids.put(r.id(), r);
                    String k = keyOf(r);
                    Row prev = keys.get(k);
                    if (k != null && (prev == null || (r.nocNotify() && !prev.nocNotify()))) keys.put(k, r);
                }
                byId.put(x, ids);
                byKey.put(x, keys);
                return list;
            });
        }

        public Row forAlert(NocType type, String domain, Object monitorId) {
            if (type == null) return null;
            rows(type);
            Long id = idOf(monitorId);
            if (id != null && type != NocType.SSL) {
                Row r = byId.get(type).get(id);
                if (r != null) return r;
            }
            if (domain == null || domain.isBlank()) return null;
            return byKey.get(type).get(domain.trim().toLowerCase(Locale.ROOT));
        }
    }

    /** Satırın eşleme anahtarı — {@link #keyColumn} ile aynı kavram (Port: host, DNS: alan adı, SSL: alan adı). */
    static String keyOf(Row r) {
        String k = switch (r.type()) {
            case PORT -> r.target() == null ? null : r.target().substring(0, Math.max(0, r.target().lastIndexOf(':')));
            case DNS -> r.target() == null ? null : r.target().replaceFirst(" [(][^)]*[)]$", "");
            case SCRIPTED, DBQUERY, HEARTBEAT, SSL -> r.name();
            default -> r.target();
        };
        return k == null ? null : k.toLowerCase(Locale.ROOT);
    }

    // ── Envanter ─────────────────────────────────────────────────────────────

    /** Alan adı (küçük harf) → aktif, silinmemiş envanter kaydı. TÜM tablo — yalnız toplu okumada. */
    Map<String, Inv> liveInventory() {
        Map<String, Inv> m = new HashMap<>();
        jdbc.query("SELECT domain, team_id, ug_team_id, port FROM certificate_inventory "
                        + "WHERE deleted_at IS NULL AND active = TRUE",
                rs -> {
                    String d = rs.getString(1);
                    if (d != null) m.put(d.toLowerCase(Locale.ROOT),
                            new Inv(longOrNull(rs, 2), longOrNull(rs, 3), rs.getObject(4) == null ? 443 : rs.getInt(4)));
                });
        return m;
    }

    /** Tek alan adının envanter kaydı (önbellekli) — tekil aramalarda tüm tabloyu okumamak için. */
    private Function<String, Inv> singleInventory() {
        Map<String, Inv> cache = new HashMap<>();
        return d -> {
            if (d == null) return null;
            if (cache.containsKey(d)) return cache.get(d);
            List<Inv> found = new ArrayList<>();
            jdbc.query("SELECT team_id, ug_team_id, port FROM certificate_inventory "
                            + "WHERE deleted_at IS NULL AND active = TRUE AND LOWER(domain) = ?",
                    rs -> { found.add(new Inv(longOrNull(rs, 1), longOrNull(rs, 2), rs.getObject(3) == null ? 443 : rs.getInt(3))); },
                    d);
            Inv inv = found.isEmpty() ? null : found.get(0);
            cache.put(d, inv);
            return inv;
        };
    }

    // ── Satır okuma ──────────────────────────────────────────────────────────

    /**
     * @param inv   küçük harf alan adı → canlı envanter kaydı (yalnız DNS/Port çağırır)
     * @param where ek koşul (" AND …"); parametreleri {@code args}
     */
    private List<Row> load(NocType t, Function<String, Inv> inv, String where, Object[] args) {
        List<Row> out = new ArrayList<>();
        switch (t) {
            case SSL -> jdbc.query("SELECT id, domain, port, team_id, ug_team_id, active, noc_notify, noc_group_ids "
                    + "FROM certificate_inventory WHERE deleted_at IS NULL" + where, rs -> {
                String d = rs.getString(2);
                Integer port = rs.getObject(3) == null ? null : rs.getInt(3);
                String target = port == null || port == 443 ? d : d + ":" + port;
                out.add(new Row(t, rs.getLong(1), d, target, longOrNull(rs, 4), longOrNull(rs, 5),
                        bool(rs, 6), bool(rs, 7), rs.getString(8), false));
            }, args);
            case PING -> simple(t, "SELECT id, name, host, team_id, active, noc_notify, noc_group_ids FROM ping_monitors WHERE 1=1" + where, args, out);
            case HTTP -> simple(t, "SELECT id, name, url, team_id, active, noc_notify, noc_group_ids FROM http_monitors WHERE 1=1" + where, args, out);
            case KEYWORD -> simple(t, "SELECT id, name, url, team_id, active, noc_notify, noc_group_ids FROM keyword_monitors WHERE 1=1" + where, args, out);
            case PAGE -> simple(t, "SELECT id, name, url, team_id, active, noc_notify, noc_group_ids FROM page_monitors WHERE 1=1" + where, args, out);
            case PAGESPEED -> simple(t, "SELECT id, name, url, team_id, active, noc_notify, noc_group_ids FROM pagespeed_monitors WHERE 1=1" + where, args, out);
            case SCRIPTED -> simple(t, "SELECT id, name, name, team_id, active, noc_notify, noc_group_ids FROM scripted_monitors WHERE 1=1" + where, args, out);
            case DBQUERY -> simple(t, "SELECT id, name, name, team_id, active, noc_notify, noc_group_ids FROM dbquery_monitors WHERE 1=1" + where, args, out);
            // Nabız (12. tür, 2026-11-26): hedef = ad (alarm anahtarı); anahtar / ipucu / ping adresi OKUNMAZ.
            case HEARTBEAT -> simple(t, "SELECT id, name, name, team_id, active, noc_notify, noc_group_ids FROM heartbeat_monitors WHERE 1=1" + where, args, out);
            case DOMAIN -> simple(t, "SELECT id, name, domain, team_id, active, noc_notify, noc_group_ids FROM domain_monitors WHERE 1=1" + where, args, out);
            case DNS -> jdbc.query("SELECT id, name, domain, record_type, team_id, active, standalone, noc_notify, noc_group_ids "
                    + "FROM dns_monitors WHERE deleted_at IS NULL" + where, rs -> {
                String domain = rs.getString(3);
                String rt = rs.getString(4);
                boolean standalone = bool(rs, 7);
                Long stored = longOrNull(rs, 5);
                Inv i = standalone || domain == null ? null : inv.apply(domain.toLowerCase(Locale.ROOT));
                if (!standalone && i == null) return;   // türev ama envanteri canlı değil → listede yok
                String name = rs.getString(2);
                out.add(new Row(t, rs.getLong(1), name == null || name.isBlank() ? domain : name,
                        rt == null ? domain : domain + " (" + rt + ")",
                        standalone ? stored : (i.teamId() != null ? i.teamId() : stored),
                        standalone ? null : i.ugTeamId(),
                        bool(rs, 6), bool(rs, 8), rs.getString(9), !standalone));
            }, args);
            case PORT -> jdbc.query("SELECT id, name, host, port, team_id, active, standalone, noc_notify, noc_group_ids "
                    + "FROM port_monitors WHERE deleted_at IS NULL" + where, rs -> {
                String host = rs.getString(3);
                int port = rs.getInt(4);
                boolean standalone = bool(rs, 7);
                Long stored = longOrNull(rs, 5);
                Inv i = standalone || host == null ? null : inv.apply(host.toLowerCase(Locale.ROOT));
                // Türev satır yalnız envanterin KENDİ portu için listelenir (Port listesi domain:invPort anahtarıyla eşler).
                if (!standalone && (i == null || i.port() != port)) return;
                String name = rs.getString(2);
                out.add(new Row(t, rs.getLong(1), name == null || name.isBlank() ? host : name, host + ":" + port,
                        standalone ? stored : (i.teamId() != null ? i.teamId() : stored),
                        standalone ? null : i.ugTeamId(),
                        bool(rs, 6), bool(rs, 8), rs.getString(9), !standalone));
            }, args);
        }
        return out;
    }

    private void simple(NocType t, String sql, Object[] args, List<Row> out) {
        jdbc.query(sql, rs -> {
            String name = rs.getString(2);
            String target = rs.getString(3);
            out.add(new Row(t, rs.getLong(1), name == null || name.isBlank() ? target : name, target,
                    longOrNull(rs, 4), null, bool(rs, 5), bool(rs, 6), rs.getString(7), false));
        }, args);
    }

    private static Long idOf(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return null;
        try {
            return Long.parseLong(o.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long longOrNull(ResultSet rs, int col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static boolean bool(ResultSet rs, int col) throws SQLException {
        boolean v = rs.getBoolean(col);
        return !rs.wasNull() && v;
    }
}
