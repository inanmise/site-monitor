package com.sitemonitor.service.crypto;

import com.sitemonitor.model.Team;
import com.sitemonitor.repository.TeamRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Kuantum hazırlık seviyesi değişiklik geçmişi (2026-12-24): {@code pqc_level_changes} satırlarını görünür kılar — Kuantum
 * Geçişi sayfasındaki "Seviye değişiklikleri" kartı ve sertifika penceresindeki son değişiklik satırı okur. Bildirim
 * sonucu sözcük değil KOD olarak döner ({@link PqcNotifyDetail}); ham SMTP / Türkçe ayrıntı metni asla dönmez.
 *
 * <p>Kapsam süzgeci SQL'de, {@code LIMIT}'ten önce: kurum geneli görmeyen kişi yalnız SY ya da UG takımı görebildiği
 * takımlardan olan satırları alır; takımsız satır yalnız kurum geneline. Sabit iki deyim (sayfa + sınırlı sayım), her biri
 * {@value #QUERY_TIMEOUT_SECONDS} sn sorgu zaman aşımıyla. Salt okuma.
 */
@Slf4j
@Service
public class PqcLevelChangeService {

    public static final int DEFAULT_DAYS = 90;
    public static final int MAX_DAYS = 400;
    public static final int DEFAULT_SIZE = 25;
    /** Sayfa başına en çok satır (sert tavan). */
    public static final int MAX_SIZE = 200;
    /** En çok sayfa numarası (OFFSET ≤ MAX_PAGE × MAX_SIZE). */
    public static final int MAX_PAGE = 1000;
    /** Toplam sayım bu kadarda kesilir ({@code total_capped}); sayfalama yine çalışır. */
    public static final int COUNT_CAP = 10_000;
    public static final int MAX_DOMAIN_CHARS = 255;
    static final int QUERY_TIMEOUT_SECONDS = 10;
    /** {@code kind} süzgeci: all | regress | improve. */
    public static final List<String> KINDS = List.of("all", "regress", "improve");

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final String COLUMNS = "id, domain, team_id, ug_team_id, from_level, to_level, kind, changed_at, "
            + "notify_state, notify_detail, notified_at";

    private final JdbcTemplate jdbc;
    private final TeamRepository teamRepo;

    public PqcLevelChangeService(JdbcTemplate jdbc, TeamRepository teamRepo) {
        JdbcTemplate t = new JdbcTemplate(jdbc.getDataSource());
        t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.jdbc = t;
        this.teamRepo = teamRepo;
    }

    /** Doğrulanmış sorgu. {@code teams} null = kurum geneli (takımsız satırlar dahil); boş = hiçbir takım. */
    public record Query(List<Long> teams, String domain, String kind, int days, int page, int size) { }

    public Map<String, Object> list(Query q, Instant now) {
        List<Map<String, Object>> rows = new ArrayList<>();
        long total = 0;
        boolean capped = false;
        boolean noTeams = q.teams() != null && q.teams().isEmpty();
        if (!noTeams) {
            StringBuilder where = new StringBuilder(" WHERE changed_at >= ?");
            List<Object> args = new ArrayList<>();
            args.add(ISO.format(now.minusSeconds(q.days() * 86_400L)));
            if ("regress".equals(q.kind())) {
                where.append(" AND kind = ?");
                args.add(PqcNoticeService.KIND_REGRESS);
            } else if ("improve".equals(q.kind())) {
                where.append(" AND kind = ?");
                args.add(PqcNoticeService.KIND_IMPROVE);
            }
            if (q.domain() != null) {
                where.append(" AND LOWER(domain) = ?");
                args.add(q.domain().toLowerCase(Locale.ROOT));
            }
            if (q.teams() != null) {
                String marks = String.join(",", java.util.Collections.nCopies(q.teams().size(), "?"));
                where.append(" AND (team_id IN (").append(marks).append(") OR ug_team_id IN (").append(marks).append("))");
                args.addAll(q.teams());
                args.addAll(q.teams());
            }
            List<Object> pageArgs = new ArrayList<>(args);
            pageArgs.add(q.size());
            pageArgs.add((long) q.page() * q.size());
            List<Map<String, Object>> raw = jdbc.queryForList("SELECT " + COLUMNS + " FROM pqc_level_changes" + where
                    + " ORDER BY changed_at DESC, id DESC LIMIT ? OFFSET ?", pageArgs.toArray());
            List<Object> countArgs = new ArrayList<>(args);
            countArgs.add(COUNT_CAP + 1);
            Number n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM pqc_level_changes" + where
                    + " LIMIT ?) x", Number.class, countArgs.toArray());
            total = n == null ? 0 : n.longValue();
            capped = total > COUNT_CAP;
            if (capped) total = COUNT_CAP;
            Map<Long, String> names = teamNames(raw);
            for (Map<String, Object> r : raw) rows.add(row(r, names));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", rows);
        out.put("page", q.page());
        out.put("size", q.size());
        out.put("total", total);
        out.put("total_capped", capped);
        out.put("truncated", capped);
        out.put("has_more", (long) (q.page() + 1) * q.size() < total || capped && rows.size() == q.size());
        out.put("days", q.days());
        out.put("kind", q.kind());
        out.put("domain", q.domain());
        out.put("max_size", MAX_SIZE);
        return out;
    }

    private Map<Long, String> teamNames(List<Map<String, Object>> raw) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Map<String, Object> r : raw) {
            Long a = longOrNull(r.get("team_id"));
            Long b = longOrNull(r.get("ug_team_id"));
            if (a != null) ids.add(a);
            if (b != null) ids.add(b);
        }
        Map<Long, String> names = new HashMap<>();
        if (ids.isEmpty()) return names;
        try {
            for (Team t : teamRepo.findAllById(ids)) {
                if (t != null && t.getId() != null) names.put(t.getId(), t.getName());
            }
        } catch (RuntimeException e) {
            log.warn("Kuantum seviye geçmişi: takım adları okunamadı: {}", e.getClass().getSimpleName());
        }
        return names;
    }

    static Map<String, Object> row(Map<String, Object> r, Map<Long, String> names) {
        Map<String, Object> m = new LinkedHashMap<>();
        Long teamId = longOrNull(r.get("team_id"));
        Long ugTeamId = longOrNull(r.get("ug_team_id"));
        m.put("id", longOrNull(r.get("id")));
        m.put("domain", str(r.get("domain")));
        m.put("team_id", teamId);
        m.put("team_name", teamId == null ? null : names.get(teamId));
        m.put("ug_team_id", ugTeamId);
        m.put("ug_team_name", ugTeamId == null ? null : names.get(ugTeamId));
        m.put("from_level", str(r.get("from_level")));
        m.put("to_level", str(r.get("to_level")));
        m.put("kind", str(r.get("kind")));
        m.put("changed_at", utc(str(r.get("changed_at"))));
        m.put("notify", notify(str(r.get("notify_state")), str(r.get("notify_detail")), str(r.get("notified_at")), names));
        return m;
    }

    /**
     * Bildirim özeti: {@code state} (ham durum), {@code code} ({@link PqcNotifyDetail#ROW_CODES}), takım başına
     * {@code teams} (yalnız yeni biçimde yazılmış satırlarda; eski satırda boş liste — arayüz "ayrıntı yok" der),
     * {@code push} (toplam kuyruğa alınan push; ayrıntı yoksa null = bilinmiyor) ve {@code notified_at} (UTC, Z).
     */
    static Map<String, Object> notify(String state, String detail, String notifiedAt, Map<Long, String> names) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("state", state);
        n.put("code", PqcNotifyDetail.rowCode(state, detail));
        List<Map<String, Object>> teams = new ArrayList<>();
        Integer push = null;
        boolean coded = detail != null && detail.startsWith(PqcNotifyDetail.PREFIX);
        if (coded) {
            int total = 0;
            for (PqcNotifyDetail.Team t : PqcNotifyDetail.decode(detail)) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("team_id", t.teamId());
                tm.put("team_name", names.get(t.teamId()));
                tm.put("mail", t.mail());
                tm.put("members", t.members());
                tm.put("push", t.push());
                teams.add(tm);
                total += t.push();
            }
            push = total;
        }
        n.put("teams", teams);
        n.put("detailed", coded);
        n.put("push", push);
        // Bildirim gerekmeyen / beklemedeki satırda zaman gösterilmez (sahiplenme anı bilgi değil)
        n.put("notified_at", PqcNoticeService.ST_SENDING.equals(state) || state == null ? null : utc(notifiedAt));
        return n;
    }

    /** Depodaki bölgesiz UTC damgası → {@code …Z}; zaten bölgeli ya da boşsa olduğu gibi. */
    static String utc(String v) {
        if (v == null || v.isBlank()) return null;
        String t = v.trim();
        if (t.endsWith("Z") || t.endsWith("z") || t.length() < 19) return t;
        char c = t.charAt(t.length() - 6);
        if ((c == '+' || c == '-') && t.charAt(t.length() - 3) == ':') return t;
        return t + "Z";
    }

    private static Long longOrNull(Object o) { return o instanceof Number n ? Long.valueOf(n.longValue()) : null; }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }
}
