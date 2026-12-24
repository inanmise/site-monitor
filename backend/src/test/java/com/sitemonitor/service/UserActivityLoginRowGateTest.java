package com.sitemonitor.service;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.AuditLog;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.AuditLogRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kullanıcı etkinliği özeti (2026-12-24 perf): 7 günlük pencere ve 4 haftalık ısı haritaları artık TEK dar okumadan
 * ({@code findLoginRowsSince}), aktif kullanıcılar zaten yüklü dar kullanıcı satırlarından, oturum LOGIN satırları tek
 * toplu sorgudan gelir. Kapılar: (1) özetin denetim satırından okuduğu her alan dar sorguda var (yoksa geçici nesnede
 * null kalırdı), (2) sorgu sütun sırası = dönüştürücü sırası (kayıpsız), (3) özet tam varlık / kişi başı oturum sorgusu
 * okumaz, (4) pencere ve ısı haritası aynı okumadan doğru süzülür.
 */
class UserActivityLoginRowGateTest {

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** {@code findLoginRowsSince} sütunları — {@code UserActivityService.loginRow} sırası. */
    private static final List<String> LOGIN_COLUMNS = List.of("id", "eventTime", "eventType", "actor", "actorTeamId",
            "actorRole", "ipAddress", "ipCountry", "ipCity", "ipOrg", "ipReverseHost", "userAgent", "outcome",
            "failureReason", "anomalyFlags");

    /** {@code findSessionLoginRows} sütunları — {@code UserActivityService.sessionLoginRow} sırası. */
    private static final List<String> SESSION_COLUMNS = List.of("actor", "sessionId", "eventTime", "id", "ipAddress",
            "ipCountry", "ipCity", "ipOrg", "userAgent");

    private static Path main(String rel) {
        Path p = Path.of("src/main/java/com/sitemonitor").resolve(rel);
        return Files.exists(p) ? p : Path.of("backend").resolve(p);
    }

    private static String body(String src, String signature) {
        int from = src.indexOf(signature);
        assertThat(from).as("bulunamadı: " + signature).isGreaterThan(0);
        return src.substring(from, src.indexOf("\n    }\n", from));
    }

    private static String cap(String f) { return Character.toUpperCase(f.charAt(0)) + f.substring(1); }

    @Test
    @DisplayName("kapı: özetin denetim satırından okuduğu her alan dar sorguda (zaman çizelgesi kendi tam sorgusunu okur)")
    void everyReadAuditFieldIsProjected() throws IOException {
        String src = Files.readString(main("service/UserActivityService.java"), StandardCharsets.UTF_8);
        String timeline = body(src, "public Map<String, Object> userTimeline(");
        String rest = src.replace(timeline, "");
        Set<String> used = new TreeSet<>();
        Matcher m = Pattern.compile("\\b(?:a|b|ev|found)\\.get([A-Z][A-Za-z0-9]*)\\(\\)").matcher(rest);
        while (m.find()) used.add(m.group(1));
        assertThat(used).isNotEmpty();
        Set<String> allowed = new TreeSet<>();
        for (String c : LOGIN_COLUMNS) allowed.add(cap(c));
        for (String c : SESSION_COLUMNS) allowed.add(cap(c));
        assertThat(allowed).containsAll(used);
    }

    @Test
    @DisplayName("kapı: sorgu sütun sırası dönüştürücüyle aynı — her alan kayıpsız geçici nesneye geçer")
    void queryColumnsMatchMappers() throws Exception {
        String repo = Files.readString(main("repository/AuditLogRepository.java"), StandardCharsets.UTF_8);
        assertThat(selectColumns(repo, "findLoginRowsSince")).containsExactlyElementsOf(LOGIN_COLUMNS);
        assertThat(selectColumns(repo, "findSessionLoginRows")).containsExactlyElementsOf(SESSION_COLUMNS);

        AuditLog src = new AuditLog();
        src.setId(42L); src.setEventTime("2026-12-20T08:15:00"); src.setEventType("LOGIN_FAILED"); src.setActor("N42");
        src.setActorTeamId(7L); src.setActorRole("TEAM_ADMIN"); src.setIpAddress("192.0.2.42"); src.setIpCountry("TR");
        src.setIpCity("İstanbul"); src.setIpOrg("Örnek ISP"); src.setIpReverseHost("host.example.com");
        src.setUserAgent("Mozilla/5.0 Gate"); src.setOutcome("FAILURE"); src.setFailureReason("BAD_PASSWORD:x");
        src.setAnomalyFlags("UNUSUAL_IP,OFF_HOURS"); src.setSessionId("sess-42");

        AuditLog c = UserActivityService.loginRow(rowOf(src, LOGIN_COLUMNS));
        assertThat(c).usingRecursiveComparison().comparingOnlyFields(LOGIN_COLUMNS.toArray(String[]::new)).isEqualTo(src);
        assertThat(UserActivityService.loginRow(AuditLoginStubs.loginRows(List.of(src)).get(0)))
                .as("test fikstürü de aynı sırayı üretir")
                .usingRecursiveComparison().comparingOnlyFields(LOGIN_COLUMNS.toArray(String[]::new)).isEqualTo(src);

        src.setEventType("LOGIN");
        AuditLog s = UserActivityService.sessionLoginRow(rowOf(src, SESSION_COLUMNS));
        assertThat(s).usingRecursiveComparison().comparingOnlyFields(SESSION_COLUMNS.toArray(String[]::new)).isEqualTo(src);
        assertThat(s.getEventType()).isEqualTo("LOGIN");

        assertThat(UserActivityService.loginRow(null)).isNull();
        assertThat(UserActivityService.loginRow(new Object[3])).isNull();
        assertThat(UserActivityService.sessionLoginRow(new Object[9])).as("aktör / oturum yoksa eşleştirilemez").isNull();
    }

    private static Object[] rowOf(AuditLog a, List<String> cols) throws Exception {
        Object[] r = new Object[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            Method g = AuditLog.class.getMethod("get" + cap(cols.get(i)));
            r[i] = g.invoke(a);
        }
        return r;
    }

    private static List<String> selectColumns(String repo, String method) {
        int at = repo.indexOf(" " + method + "(");
        assertThat(at).as(method).isGreaterThan(0);
        int q = repo.lastIndexOf("@Query(", at);
        String query = repo.substring(q, at).replaceAll("\"\\s*\\+\\s*\"", "");
        Matcher m = Pattern.compile("SELECT (.*?) FROM AuditLog", Pattern.DOTALL).matcher(query);
        assertThat(m.find()).as(method + " SELECT").isTrue();
        List<String> out = new ArrayList<>();
        for (String part : m.group(1).split(",")) {
            String t = part.trim();
            assertThat(t).startsWith("a.");
            out.add(t.substring(2));
        }
        return out;
    }

    @Test
    @DisplayName("kapı: özet tam varlık okumaz, ısı haritası ikinci kez okumaz, aktif kullanıcılar ayrı sorgulanmaz")
    void overviewSourceGate() throws IOException {
        String src = Files.readString(main("service/UserActivityService.java"), StandardCharsets.UTF_8);
        String overview = body(src, "public Map<String, Object> getOverview()");
        String heat = body(src, "private List<Map<String, Object>> buildWeeklyHeatmaps(");
        String active = body(src, "private List<Map<String, Object>> buildActiveUsers(");
        for (String b : List.of(overview, heat, active)) {
            assertThat(b).doesNotContain("findLoginEventsSince").doesNotContain("findAllWithActiveSession")
                    .doesNotContain("findTopByActorAndSessionIdAndEventTypeOrderByEventTimeDesc");
        }
        assertThat(heat).doesNotContain("auditLogRepo.");
    }

    @Test
    @DisplayName("davranış: tek dar okuma; pencere 7 günü, ısı haritası 4 haftayı alır; oturum satırları tek sorguda")
    @SuppressWarnings("unchecked")
    void overviewReadsOnceAndFiltersWindow() {
        AuditLogRepository audit = mock(AuditLogRepository.class);
        AppUserRepository users = mock(AppUserRepository.class);
        TeamRepository teams = mock(TeamRepository.class);
        UserService userService = mock(UserService.class);
        AppSettingsService settings = mock(AppSettingsService.class);
        PageUsageService usage = mock(PageUsageService.class);
        when(settings.getInt(eq("site.monitor.ui.inactivity-minutes"), anyInt())).thenReturn(30);
        when(usage.rowsSince(anyInt())).thenReturn(List.of());
        when(teams.findAll()).thenReturn(List.of());

        Instant now = Instant.now();
        AuditLog recent = login(1L, "alice", now.minus(1, ChronoUnit.HOURS), "sess-a");
        AuditLog old = login(2L, "bob", now.minus(9, ChronoUnit.DAYS), "sess-old");   // 7 günden eski, 4 haftadan yeni
        when(audit.findLoginRowsSince(any(), anyString())).thenReturn(AuditLoginStubs.loginRows(List.of(old, recent)));

        AppUser alice = user(1L, "alice", "sess-a", now.minusSeconds(30));
        AppUser bob = user(2L, "bob", "sess-b", now.minusSeconds(30));
        AppUser carol = user(3L, "carol", "sess-c", now.minusSeconds(30));
        AppUser gone = user(4L, "dave", "TERMINATED:x", now.minusSeconds(30));   // sonlandırılmış: aktif değil
        AppUser idle = user(5L, "erin", null, now.minusSeconds(30));             // oturum yok
        when(users.findActivityRows()).thenReturn(UserActivityRows.rowsOf(List.of(carol, gone, bob, idle, alice)));
        when(users.findAllTeamMembershipPairs()).thenReturn(List.of());
        when(userService.hasLiveSession(any())).thenReturn(true);

        // alice + bob'un oturum LOGIN satırı toplu sorgudan; carol eşleşmez → yalnız onun için kişi başı yedek sorgu
        when(audit.findSessionLoginRows(any(), any())).thenAnswer(i -> {
            Collection<String> actors = i.getArgument(0);
            Collection<String> sids = i.getArgument(1);
            assertThat(actors).containsExactlyInAnyOrder("alice", "bob", "carol");
            assertThat(sids).containsExactlyInAnyOrder("sess-a", "sess-b", "sess-c");
            return List.of(
                    new Object[] { "alice", "sess-a", ISO.format(now.minus(20, ChronoUnit.MINUTES)), 10L, "192.0.2.1", "TR", "A", "Org", "UA" },
                    new Object[] { "alice", "sess-a", ISO.format(now.minus(40, ChronoUnit.MINUTES)), 9L, "192.0.2.9", "TR", "A", "Org", "UA" },
                    new Object[] { "bob", "sess-b", ISO.format(now.minus(5, ChronoUnit.MINUTES)), 11L, "192.0.2.2", "TR", "B", "Org", "UA" },
                    new Object[] { "alice", "sess-b", ISO.format(now), 12L, "192.0.2.99", null, null, null, null });   // çift eşleşmez
        });
        when(audit.findTopByActorAndSessionIdOrderByEventTimeDesc(anyString(), anyString())).thenReturn(Optional.empty());
        when(audit.findTopByActorAndEventTypeAndOutcomeOrderByEventTimeDesc(anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());

        UserActivityService svc = new UserActivityService(audit, users, teams, userService, usage,
                mock(org.springframework.jdbc.core.JdbcTemplate.class), settings);
        Map<String, Object> o = svc.getOverview();

        Map<String, Object> summary = (Map<String, Object>) o.get("summary");
        assertThat(((Number) summary.get("logins_7d")).longValue()).as("9 günlük satır pencereye girmez").isEqualTo(1L);
        long heatTotal = ((List<Map<String, Object>>) o.get("heatmaps")).stream()
                .mapToLong(h -> ((Number) h.get("total")).longValue()).sum();
        assertThat(heatTotal).as("ısı haritaları aynı okumadan 4 haftayı sayar").isEqualTo(2L);

        List<Map<String, Object>> active = (List<Map<String, Object>>) o.get("active_users");
        assertThat(active).extracting(r -> r.get("username")).containsExactly("alice", "bob", "carol");
        assertThat(active.get(0).get("ip")).as("aynı oturumda en yeni LOGIN satırı").isEqualTo("192.0.2.1");
        assertThat(active.get(1).get("ip")).isEqualTo("192.0.2.2");
        assertThat(active.get(2).get("ip")).as("eşleşmeyen oturum yedeğe düşer").isNull();

        verify(audit, times(1)).findLoginRowsSince(any(), anyString());
        verify(audit, never()).findLoginEventsSince(any(), any());
        verify(audit, times(1)).findSessionLoginRows(any(), any());
        verify(audit, never()).findTopByActorAndSessionIdAndEventTypeOrderByEventTimeDesc(any(), any(), any());
        verify(audit, times(1)).findTopByActorAndSessionIdOrderByEventTimeDesc(anyString(), anyString());
        verify(audit, times(1)).findTopByActorAndSessionIdOrderByEventTimeDesc("carol", "sess-c");
        verify(users, never()).findAllWithActiveSession();
        verify(users, never()).findAll();
    }

    @Test
    @DisplayName("aktif kullanıcılar büyük / küçük harf ayrımı yapmadan ad sırasıyla (eski veritabanı sıralaması gibi)")
    @SuppressWarnings("unchecked")
    void activeUsersCaseInsensitiveOrder() {
        AuditLogRepository audit = mock(AuditLogRepository.class);
        AppUserRepository users = mock(AppUserRepository.class);
        AppSettingsService settings = mock(AppSettingsService.class);
        PageUsageService usage = mock(PageUsageService.class);
        TeamRepository teams = mock(TeamRepository.class);
        UserService userService = mock(UserService.class);
        when(settings.getInt(eq("site.monitor.ui.inactivity-minutes"), anyInt())).thenReturn(30);
        when(usage.rowsSince(anyInt())).thenReturn(List.of());
        when(teams.findAll()).thenReturn(List.of());
        Instant now = Instant.now();
        when(users.findActivityRows()).thenReturn(UserActivityRows.rowsOf(List.of(
                user(1L, "bob", "s1", now), user(2L, "Alice", "s2", now), user(3L, "carol", "s3", now))));
        when(users.findAllTeamMembershipPairs()).thenReturn(List.of());
        when(userService.hasLiveSession(any())).thenReturn(true);
        when(audit.findSessionLoginRows(any(), any())).thenReturn(List.of());
        when(audit.findTopByActorAndSessionIdOrderByEventTimeDesc(anyString(), anyString())).thenReturn(Optional.empty());
        when(audit.findTopByActorAndEventTypeAndOutcomeOrderByEventTimeDesc(anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        UserActivityService svc = new UserActivityService(audit, users, teams, userService, usage,
                mock(org.springframework.jdbc.core.JdbcTemplate.class), settings);
        List<Map<String, Object>> active = (List<Map<String, Object>>) svc.getOverview().get("active_users");
        assertThat(active).extracting(r -> r.get("username")).containsExactly("Alice", "bob", "carol");
    }

    @Test
    @DisplayName("davranış: aktif oturum yoksa oturum sorgusu hiç çalışmaz")
    void noLiveSessionNoSessionQuery() {
        AuditLogRepository audit = mock(AuditLogRepository.class);
        AppUserRepository users = mock(AppUserRepository.class);
        AppSettingsService settings = mock(AppSettingsService.class);
        PageUsageService usage = mock(PageUsageService.class);
        TeamRepository teams = mock(TeamRepository.class);
        when(settings.getInt(eq("site.monitor.ui.inactivity-minutes"), anyInt())).thenReturn(30);
        when(usage.rowsSince(anyInt())).thenReturn(List.of());
        when(teams.findAll()).thenReturn(List.of());
        when(users.findActivityRows()).thenReturn(UserActivityRows.rowsOf(List.of(user(1L, "alice", null, Instant.now()))));
        UserActivityService svc = new UserActivityService(audit, users, teams, mock(UserService.class), usage,
                mock(org.springframework.jdbc.core.JdbcTemplate.class), settings);
        svc.getOverview();
        verify(audit, never()).findSessionLoginRows(any(), any());
    }

    private static AuditLog login(Long id, String actor, Instant when, String sid) {
        AuditLog a = new AuditLog();
        a.setId(id); a.setEventType("LOGIN"); a.setEventTime(ISO.format(when)); a.setActor(actor);
        a.setOutcome("SUCCESS"); a.setIpAddress("198.51.100." + id); a.setSessionId(sid);
        return a;
    }

    private static AppUser user(Long id, String name, String sid, Instant lastSeen) {
        AppUser u = new AppUser();
        u.setId(id); u.setUsername(name); u.setActive(true); u.setActiveSessionId(sid);
        u.setLastSeenAt(ISO.format(lastSeen));
        return u;
    }
}
