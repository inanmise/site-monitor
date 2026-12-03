package com.sitemonitor.service.userlife;

import com.sitemonitor.service.evalstate.EvalStateSql;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Kişi yaşam döngüsü okumaları (Y2, 2026-12-03) — ayrılış etki analizi, ayrıcalıklı erişim panosu ve bildirim alıcıları
 * için SABİT sayıda, DAR sorgu. Paylaşılan depo arayüzlerine (bildirim grubu, eskalasyon, nöbet …) yöntem eklemek yerine
 * buradan okunur: hiçbir sorgu fotoğraf / büyük metin taşımaz, {@code IN} listeleri {@value #CHUNK}'lük parçalanır,
 * her deyim {@value #QUERY_TIMEOUT_SECONDS} sn ile sınırlı. Yalnız okur.
 */
@Component
public class UserLifecycleQueries {

    /** {@code IN} parça boyu (PostgreSQL / H2 parametre sınırlarının çok altında). */
    static final int CHUNK = 500;
    static final int QUERY_TIMEOUT_SECONDS = 10;

    private final NamedParameterJdbcTemplate jdbc;

    public UserLifecycleQueries(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(EvalStateSql.withQueryTimeout(jdbc, QUERY_TIMEOUT_SECONDS));
    }

    // ── Satır tipleri ────────────────────────────────────────────────────────────────────

    /** Kullanıcı (dar): fotoğraf / takım koleksiyonu yok. */
    public record UserRow(long id, String username, String displayName, String email, String systemRole,
                          String authSource, boolean active, Long teamId, Long managerId, String orgRole,
                          String lastLoginAt, String createdAt) {
        public boolean ldap() { return "LDAP".equalsIgnoreCase(authSource); }
        public String name() {
            return displayName != null && !displayName.isBlank() ? displayName : username;
        }
    }

    public record TeamRow(long id, String name, boolean active, Long leaderId, Long managerId, String email) { }

    public record ContactRow(long id, Long userId, Long teamId, String name, String email, String minAlertLevel,
                             boolean active) { }

    public record ScheduleRow(long teamId, boolean enabled, String memberIds) { }

    public record OverrideRow(long id, long teamId, long userId, String startsAt, String endsAt) { }

    public record NocRow(long teamId, long userId, int position) { }

    public record GroupRow(long id, long teamId, String name, String emails, boolean isDefault) { }

    public record ExecRow(long teamId, boolean enabled, boolean includeManager, String recipientUserIds) { }

    public record ActionRow(long id, long incidentId, String title, String status, long ownerUserId, String dueDate) { }

    public record ForwardRow(long id, long ownerTeamId, long recipientTeamId, String recipientUserIds, boolean enabled,
                             String expiresAt) { }

    public record GrantRow(long id, long ownerTeamId, String granteeType, Long granteeTeamId, Long granteeUserId,
                           String level, String expiresAt, String createdBy) { }

    public record AssignRow(long teamId, String scope, String scopeKey, long userId) { }

    public record ChannelRow(long id, long teamId, String name, boolean active, String executiveEmails) { }

    // ── Kullanıcılar / takımlar ────────────────────────────────────────────────────────────

    private static final String USER_COLS = "id, username, display_name, email, system_role, auth_source, active, "
            + "team_id, manager_id, org_role, last_login_at, created_at";

    private static UserRow userRow(ResultSet rs, int i) throws SQLException {
        return new UserRow(rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                rs.getString("email"), rs.getString("system_role"), rs.getString("auth_source"),
                rs.getBoolean("active"), longOrNull(rs, "team_id"), longOrNull(rs, "manager_id"),
                rs.getString("org_role"), rs.getString("last_login_at"), rs.getString("created_at"));
    }

    public List<UserRow> users(Collection<Long> ids) {
        return chunked(ids, part -> jdbc.query("SELECT " + USER_COLS + " FROM app_users WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", part), UserLifecycleQueries::userRow));
    }

    /** Gece AD eşitlemesi adayı (Y2): fark raporu alanları + kilitli alanlar. */
    public record SyncCandidate(long id, String username, String displayName, String email, String phone, String title,
                                String department, String lockedFields, Long teamId) { }

    /**
     * Etkin LDAP hesapları (Y2 gece eşitlemesi), kimlik sırasıyla; {@code limit + 1} satır okunur — çağıran fazlayı görür.
     * Kullanıcı adı boş satır alınmaz.
     */
    public List<SyncCandidate> activeLdapUsers(int limit) {
        return jdbc.query("SELECT id, username, display_name, email, phone, title, department, locked_fields, team_id "
                        + "FROM app_users WHERE active = TRUE AND UPPER(auth_source) = 'LDAP' AND username IS NOT NULL "
                        + "ORDER BY id LIMIT :lim",
                new MapSqlParameterSource("lim", Math.max(1, limit) + 1),
                (rs, i) -> new SyncCandidate(rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                        rs.getString("email"), rs.getString("phone"), rs.getString("title"), rs.getString("department"),
                        rs.getString("locked_fields"), longOrNull(rs, "team_id")));
    }

    public List<UserRow> allUsers() {
        return jdbc.query("SELECT " + USER_COLS + " FROM app_users WHERE username IS NOT NULL",
                new MapSqlParameterSource(), UserLifecycleQueries::userRow);
    }

    /** Ek takım üyelikleri ({@code app_user_teams}) — {@code [userId, teamId]}. */
    public List<long[]> memberships(Collection<Long> userIds) {
        return chunked(userIds, part -> jdbc.query("SELECT user_id, team_id FROM app_user_teams WHERE user_id IN (:ids)",
                new MapSqlParameterSource("ids", part), (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}));
    }

    public List<long[]> allMemberships() {
        return jdbc.query("SELECT user_id, team_id FROM app_user_teams WHERE team_id IS NOT NULL",
                new MapSqlParameterSource(), (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)});
    }

    public List<TeamRow> teams() {
        return jdbc.query("SELECT id, name, active, leader_id, manager_id, email FROM teams", new MapSqlParameterSource(),
                (rs, i) -> new TeamRow(rs.getLong("id"), rs.getString("name"), rs.getBoolean("active"),
                        longOrNull(rs, "leader_id"), longOrNull(rs, "manager_id"), rs.getString("email")));
    }

    /** Etkin hesap bayrakları — haritada olmayan kimlik = silinmiş. */
    public Map<Long, Boolean> activeFlags(Collection<Long> ids) {
        Map<Long, Boolean> out = new LinkedHashMap<>();
        for (long[] r : chunked(ids, part -> jdbc.query("SELECT id, active FROM app_users WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", part), (rs, i) -> new long[] {rs.getLong(1), rs.getBoolean(2) ? 1 : 0}))) {
            out.put(r[0], r[1] == 1);
        }
        return out;
    }

    /** Adres (küçük harf) → o adresi taşıyan ETKİN hesaplar. */
    public Map<String, Set<Long>> activeOwnersOfEmails(Collection<String> emailsLower) {
        Map<String, Set<Long>> out = new LinkedHashMap<>();
        List<String> list = emailsLower == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(emailsLower));
        for (int i = 0; i < list.size(); i += CHUNK) {
            List<String> part = list.subList(i, Math.min(list.size(), i + CHUNK));
            jdbc.query("SELECT id, LOWER(TRIM(email)) AS e FROM app_users WHERE active = TRUE AND email IS NOT NULL "
                    + "AND LOWER(TRIM(email)) IN (:emails)", new MapSqlParameterSource("emails", part), rs -> {
                out.computeIfAbsent(rs.getString("e"), k -> new LinkedHashSet<>()).add(rs.getLong("id"));
            });
        }
        return out;
    }

    // ── Eskalasyon kişileri ─────────────────────────────────────────────────────────────────

    private static final String CONTACT_COLS = "id, user_id, team_id, name, email, min_alert_level, active";

    private static ContactRow contactRow(ResultSet rs, int i) throws SQLException {
        return new ContactRow(rs.getLong("id"), longOrNull(rs, "user_id"), longOrNull(rs, "team_id"), rs.getString("name"),
                rs.getString("email"), rs.getString("min_alert_level"), rs.getBoolean("active"));
    }

    /** Kişiye kimlikle bağlı ya da adresi kişinin adresi olan eskalasyon kişileri (her durum). */
    public List<ContactRow> contactsOf(Collection<Long> userIds, Collection<String> emailsLower) {
        Map<Long, ContactRow> out = new LinkedHashMap<>();
        for (ContactRow c : chunked(userIds, part -> jdbc.query("SELECT " + CONTACT_COLS
                + " FROM escalation_contacts WHERE user_id IN (:ids)", new MapSqlParameterSource("ids", part),
                UserLifecycleQueries::contactRow))) out.put(c.id(), c);
        List<String> emails = emailsLower == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(emailsLower));
        for (int i = 0; i < emails.size(); i += CHUNK) {
            List<String> part = emails.subList(i, Math.min(emails.size(), i + CHUNK));
            for (ContactRow c : jdbc.query("SELECT " + CONTACT_COLS + " FROM escalation_contacts WHERE email IS NOT NULL "
                    + "AND LOWER(TRIM(email)) IN (:emails)", new MapSqlParameterSource("emails", part),
                    UserLifecycleQueries::contactRow)) out.putIfAbsent(c.id(), c);
        }
        return new ArrayList<>(out.values());
    }

    public List<ContactRow> contactsOfTeams(Collection<Long> teamIds) {
        return chunked(teamIds, part -> jdbc.query("SELECT " + CONTACT_COLS + " FROM escalation_contacts WHERE team_id IN (:ids)",
                new MapSqlParameterSource("ids", part), UserLifecycleQueries::contactRow));
    }

    // ── Nöbet / 7/24 ────────────────────────────────────────────────────────────────────────

    /** Tüm çizelgeler (takım başına bir satır — küçük tablo). */
    public List<ScheduleRow> schedules() {
        return jdbc.query("SELECT team_id, enabled, member_ids FROM oncall_schedules", new MapSqlParameterSource(),
                (rs, i) -> new ScheduleRow(rs.getLong("team_id"), rs.getBoolean("enabled"), rs.getString("member_ids")));
    }

    /** Kişilerin henüz bitmemiş nöbet yer değiştirmeleri ({@code ends_at > nowIso}). */
    public List<OverrideRow> futureOverrides(Collection<Long> userIds, String nowIso) {
        return chunked(userIds, part -> jdbc.query("SELECT id, team_id, user_id, starts_at, ends_at FROM oncall_overrides "
                + "WHERE user_id IN (:ids) AND ends_at > :now ORDER BY starts_at, id",
                new MapSqlParameterSource("ids", part).addValue("now", nowIso),
                (rs, i) -> new OverrideRow(rs.getLong("id"), rs.getLong("team_id"), rs.getLong("user_id"),
                        rs.getString("starts_at"), rs.getString("ends_at"))));
    }

    public List<NocRow> nocEntriesOf(Collection<Long> userIds) {
        return chunked(userIds, part -> jdbc.query("SELECT team_id, user_id, position FROM noc_team_call_list WHERE user_id IN (:ids)",
                new MapSqlParameterSource("ids", part), (rs, i) -> new NocRow(rs.getLong(1), rs.getLong(2), rs.getInt(3))));
    }

    public List<NocRow> nocEntriesOfTeams(Collection<Long> teamIds) {
        return chunked(teamIds, part -> jdbc.query("SELECT team_id, user_id, position FROM noc_team_call_list WHERE team_id IN (:ids)",
                new MapSqlParameterSource("ids", part), (rs, i) -> new NocRow(rs.getLong(1), rs.getLong(2), rs.getInt(3))));
    }

    // ── Bildirim grupları / yönetici özeti ─────────────────────────────────────────────────

    /** Etkin bildirim grupları (adres listesi dahil) — takım başına birkaç satır. */
    public List<GroupRow> activeGroups() {
        return jdbc.query("SELECT id, team_id, name, emails, is_default FROM notification_groups WHERE active = TRUE",
                new MapSqlParameterSource(), (rs, i) -> new GroupRow(rs.getLong("id"), rs.getLong("team_id"),
                        rs.getString("name"), rs.getString("emails"), rs.getBoolean("is_default")));
    }

    public List<ExecRow> execSettings() {
        return jdbc.query("SELECT team_id, enabled, include_manager, recipient_user_ids FROM executive_summary_team_settings",
                new MapSqlParameterSource(), (rs, i) -> new ExecRow(rs.getLong("team_id"), rs.getBoolean("enabled"),
                        rs.getBoolean("include_manager"), rs.getString("recipient_user_ids")));
    }

    // ── Olay aksiyonları / iletim / paylaşım / rutin ────────────────────────────────────────

    public List<ActionRow> openActionsOf(Collection<Long> userIds) {
        return chunked(userIds, part -> jdbc.query("SELECT id, incident_id, title, status, owner_user_id, due_date "
                + "FROM incident_action_items WHERE owner_user_id IN (:ids) AND status IN ('OPEN', 'IN_PROGRESS') "
                + "ORDER BY due_date, id", new MapSqlParameterSource("ids", part),
                (rs, i) -> new ActionRow(rs.getLong("id"), rs.getLong("incident_id"), rs.getString("title"),
                        rs.getString("status"), rs.getLong("owner_user_id"), rs.getString("due_date"))));
    }

    /** Seçili üyelere giden alarm iletimleri (üye listesi CSV). */
    public List<ForwardRow> memberForwards() {
        return jdbc.query("SELECT id, owner_team_id, recipient_team_id, recipient_user_ids, enabled, expires_at "
                + "FROM alert_forwards WHERE recipient_kind = 'MEMBERS'", new MapSqlParameterSource(),
                (rs, i) -> new ForwardRow(rs.getLong("id"), rs.getLong("owner_team_id"), rs.getLong("recipient_team_id"),
                        rs.getString("recipient_user_ids"), rs.getBoolean("enabled"), rs.getString("expires_at")));
    }

    private static final String GRANT_COLS = "id, owner_team_id, grantee_type, grantee_team_id, grantee_user_id, "
            + "access_level, expires_at, created_by";

    private static GrantRow grantRow(ResultSet rs, int i) throws SQLException {
        return new GrantRow(rs.getLong("id"), rs.getLong("owner_team_id"), rs.getString("grantee_type"),
                longOrNull(rs, "grantee_team_id"), longOrNull(rs, "grantee_user_id"), rs.getString("access_level"),
                rs.getString("expires_at"), rs.getString("created_by"));
    }

    public List<GrantRow> grantsReceivedBy(Collection<Long> userIds) {
        return chunked(userIds, part -> jdbc.query("SELECT " + GRANT_COLS + " FROM team_access_grants WHERE grantee_user_id IN (:ids)",
                new MapSqlParameterSource("ids", part), UserLifecycleQueries::grantRow));
    }

    /** Bu kullanıcı adlarının (büyük harf) verdiği paylaşımlar ({@code created_by}). */
    public List<GrantRow> grantsGivenBy(Collection<String> upperUsernames) {
        List<String> list = upperUsernames == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(upperUsernames));
        List<GrantRow> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += CHUNK) {
            List<String> part = list.subList(i, Math.min(list.size(), i + CHUNK));
            out.addAll(jdbc.query("SELECT " + GRANT_COLS + " FROM team_access_grants WHERE UPPER(created_by) IN (:names)",
                    new MapSqlParameterSource("names", part), UserLifecycleQueries::grantRow));
        }
        return out;
    }

    /** Tüm paylaşımlar (ayrıcalıklı erişim panosu; sahip takım başına ≤ 200). */
    public List<GrantRow> allGrants() {
        return jdbc.query("SELECT " + GRANT_COLS + " FROM team_access_grants ORDER BY id", new MapSqlParameterSource(),
                UserLifecycleQueries::grantRow);
    }

    /** Nöbet rutini devralmaları, {@code scope_key >= sinceKey} (gün / hafta anahtarı yyyy-MM-dd). */
    public List<AssignRow> routineAssignmentsOf(Collection<Long> userIds, String sinceKey) {
        return chunked(userIds, part -> jdbc.query("SELECT team_id, scope, scope_key, user_id FROM oncall_routine_assignments "
                + "WHERE user_id IN (:ids) AND scope_key >= :since ORDER BY scope_key",
                new MapSqlParameterSource("ids", part).addValue("since", sinceKey),
                (rs, i) -> new AssignRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4))));
    }

    public List<ChannelRow> channelsOfTeams(Collection<Long> teamIds) {
        return chunked(teamIds, part -> jdbc.query("SELECT id, team_id, name, active, executive_emails FROM tech_error_channels "
                + "WHERE team_id IN (:ids)", new MapSqlParameterSource("ids", part),
                (rs, i) -> new ChannelRow(rs.getLong("id"), rs.getLong("team_id"), rs.getString("name"),
                        rs.getBoolean("active"), rs.getString("executive_emails"))));
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────

    public static Long longOrNull(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    /** {@code IN} sorgusunu {@value #CHUNK}'lük parçalarla koşturur; boş girdi → sorgu yok. */
    static <T, K> List<T> chunked(Collection<K> keys, Function<List<K>, List<T>> query) {
        if (keys == null || keys.isEmpty()) return new ArrayList<>();
        List<K> list = new ArrayList<>(new LinkedHashSet<>(keys));
        list.removeIf(java.util.Objects::isNull);
        List<T> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += CHUNK) out.addAll(query.apply(list.subList(i, Math.min(list.size(), i + CHUNK))));
        return out;
    }

    /** Virgül / noktalı virgül / boşlukla ayrılmış kimlik listesi (bozuk parça atlanır, ≤ 1000). */
    public static List<Long> parseIds(String csv) {
        List<Long> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        for (String p : csv.split("[,;\\s]+")) {
            if (p.isEmpty() || p.length() > 18) continue;
            try { out.add(Long.parseLong(p)); } catch (NumberFormatException ignored) { /* atlanır */ }
            if (out.size() >= 1000) break;
        }
        return out;
    }

    /** Adres listesi (virgül / noktalı virgül / boşluk / satır sonu) → küçük harf, tekil, sıralı; ≤ 500. */
    public static List<String> parseEmails(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        for (String p : text.split("[,;\\s]+")) {
            String e = p.trim().toLowerCase(Locale.ROOT);
            if (e.isEmpty() || e.indexOf('@') <= 0 || out.contains(e)) continue;
            out.add(e);
            if (out.size() >= 500) break;
        }
        return out;
    }
}
