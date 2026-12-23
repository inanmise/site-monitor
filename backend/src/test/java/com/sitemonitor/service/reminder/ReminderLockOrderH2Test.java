package com.sitemonitor.service.reminder;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.ReminderImageRepository;
import com.sitemonitor.repository.ReminderListRepository;
import com.sitemonitor.repository.ReminderNoticeRepository;
import com.sitemonitor.repository.ReminderRepository;
import com.sitemonitor.repository.ReminderSubtaskRepository;
import com.sitemonitor.repository.TeamRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hatırlatmalar — kilit sırası (2026-12-17 inceleme, bulgu 3 / 5): her çok-kilitli yol TEK sıraya uyar — sahip satırları
 * (teams / app_users) → listeler → hatırlatmalar (kimlik sırasıyla) → alt satırlar. Hibernate'in ürettiği SQL yakalanır;
 * satır kilitleyen her deyimin (FOR UPDATE, UPDATE, DELETE, INSERT) tablosu ilk dokunuş sırasıyla basamaklara çevrilir ve
 * basamak hiç geriye düşmemeli. Çok satır kilitleyen yollarda hatırlatmalara ilk dokunuş kimlik sırasıyla FOR UPDATE olmalı
 * (toplu UPDATE / DELETE satırları tarama sırasıyla kilitler). Ters sıra PostgreSQL'de kilitlenme (40P01) demekti: liste
 * silme / listeye atama (liste → hatırlatma) ile takım taşıma (hatırlatma → liste) ya da silme (alt satır → hatırlatma) ile
 * tamamlama (hatırlatma → alt satır).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:reminderlockorder;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.sitemonitor.service.reminder.ReminderLockOrderH2Test$SqlCapture"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(ReminderService.class)
class ReminderLockOrderH2Test {

    /** Kayıt açıkken Hibernate'in ürettiği her SQL. */
    public static class SqlCapture implements org.hibernate.resource.jdbc.spi.StatementInspector {
        static volatile List<String> sink;

        @Override
        public String inspect(String sql) {
            List<String> s = sink;
            if (s != null && s.size() < 5000) s.add(sql);
            return sql;
        }
    }

    @Autowired ReminderService svc;
    @Autowired ReminderRepository reminders;
    @Autowired ReminderListRepository lists;
    @Autowired ReminderSubtaskRepository subtasks;
    @Autowired ReminderImageRepository images;
    @Autowired ReminderNoticeRepository notices;
    @Autowired TeamRepository teams;
    @Autowired AppUserRepository users;

    Long teamA, teamB, alice, bob;

    @BeforeEach
    void setUp() {
        SqlCapture.sink = null;
        notices.deleteAll();
        subtasks.deleteAll();
        images.deleteAll();
        reminders.deleteAll();
        lists.deleteAll();
        users.deleteAll();
        teams.deleteAll();
        Team a = new Team();
        a.setName("Takım A");
        teamA = teams.save(a).getId();
        Team b = new Team();
        b.setName("Takım B");
        teamB = teams.save(b).getId();
        alice = user("alice", teamA);
        bob = user("bob", teamB);
        Instant now = ZonedDateTime.of(LocalDateTime.parse("2027-03-01T08:00"), ReminderRules.ZONE).toInstant();
        svc.setClock(() -> now);
    }

    Long user(String name, Long team) {
        AppUser u = new AppUser();
        u.setUsername(name);
        u.setDisplayName(name.toUpperCase(Locale.ROOT));
        u.setEmail(name + "@x.test");
        u.setActive(true);
        u.setPasswordHash("x");
        u.setSystemRole("USER");
        u.setTeamId(team);
        u.getTeamIds().add(team);
        return users.save(u).getId();
    }

    ReminderService.Viewer member() {
        return new ReminderService.Viewer(alice, "Ali", Set.of(teamA), Set.of(teamA), true, ReminderService::id);
    }

    ReminderService.Viewer admin() {
        return new ReminderService.Viewer(bob, "Yönetici", null, null, true, ReminderService::id);
    }

    static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    Long create(ReminderService.Viewer v, Object... kv) {
        return ((Number) svc.create(v, body(kv)).get("id")).longValue();
    }

    Long list(ReminderService.Viewer v, Long team, String name) {
        return ((Number) svc.createList(v, body("owner_type", "TEAM", "team_id", team, "name", name, "color", "red"))
                .get("id")).longValue();
    }

    long ver(Long id) {
        return reminders.findById(id).orElseThrow().getVersion();
    }

    /** İşlemi çalıştırır, ürettiği SQL'i döndürür. */
    static List<String> capture(Runnable op) {
        List<String> sql = new CopyOnWriteArrayList<>();
        SqlCapture.sink = sql;
        try {
            op.run();
        } finally {
            SqlCapture.sink = null;
        }
        return new ArrayList<>(sql);
    }

    static int rank(String table) {
        return switch (table) {
            case "teams", "app_users" -> 0;
            case "reminder_lists" -> 1;
            case "reminders" -> 2;
            case "reminder_subtasks", "reminder_images", "reminder_completions", "reminder_notices" -> 3;
            default -> -1;
        };
    }

    /** Deyim satır kilitliyorsa (FOR UPDATE / UPDATE / DELETE / INSERT) tablosu, değilse null. */
    static String lockedTable(String sql) {
        String s = sql.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+", " ");
        if (s.startsWith("update ")) return word(s, "update ".length());
        if (s.startsWith("delete from ")) return word(s, "delete from ".length());
        if (s.startsWith("insert into ")) return word(s, "insert into ".length());
        if (s.contains(" for update")) {
            int i = s.indexOf(" from ");
            return i < 0 ? null : word(s, i + " from ".length());
        }
        return null;
    }

    static String word(String s, int from) {
        int e = from;
        while (e < s.length() && s.charAt(e) != ' ' && s.charAt(e) != '(') e++;
        return s.substring(from, e);
    }

    /** Sıralı basamaklı tablolara ilk dokunuşlar (ilk dokunuş sırasıyla). */
    static List<String> firstTouches(List<String> sql) {
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String q : sql) {
            String t = lockedTable(q);
            if (t != null && rank(t) >= 0) seen.add(t);
        }
        return new ArrayList<>(seen);
    }

    static void assertOrdered(List<String> sql, String... expectedFirstTouches) {
        List<String> touches = firstTouches(sql);
        int prev = -1;
        for (String t : touches) {
            assertThat(rank(t)).as("kilit sırası geriye düştü: %s%nSQL: %s", touches, sql).isGreaterThanOrEqualTo(prev);
            prev = rank(t);
        }
        if (expectedFirstTouches.length > 0) assertThat(touches).containsExactly(expectedFirstTouches);
    }

    /** Hatırlatmalara ilk dokunuş kimlik sırasıyla FOR UPDATE mı (çok satırlı yollar). */
    static void assertRemindersLockedInIdOrderFirst(List<String> sql) {
        String first = sql.stream().filter(q -> "reminders".equals(lockedTable(q))).findFirst().orElseThrow();
        String f = first.toLowerCase(Locale.ROOT);
        assertThat(f).as("hatırlatmalara ilk dokunuş: %s", first).contains("for update").contains("order by");
    }

    @Test
    @DisplayName("güncelleme (liste + takım değişimi): iki takım satırı (hedefin görsel bayt sınırı) → liste → hatırlatma → görsel")
    void updateWithListAndTeamChange() throws Exception {
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Taşınacak");
        svc.uploadImage(member(), id, ReminderServiceH2Test.png(), "a.png");
        Long listB = list(admin(), teamB, "Hedef");
        long v0 = ver(id);
        List<String> sql = capture(() -> svc.update(admin(), id, body("team_id", teamB, "list_id", listB, "version", v0)));
        assertOrdered(sql, "teams", "reminder_lists", "reminders", "reminder_images");
        assertThat(sql).anyMatch(q -> q.toLowerCase(Locale.ROOT).contains("from teams where id in"));
        assertThat(reminders.findById(id).orElseThrow().getListId()).isEqualTo(listB);
        assertThat(images.findAll()).allSatisfy(im -> assertThat(im.getOwnerKey()).isEqualTo("T:" + teamB));
    }

    /** Hata beklenen işlemin SQL'i (işlem fırlatsa da yakalanan deyimler döner). */
    static List<String> captureFailing(Runnable op, Class<? extends Throwable> expected) {
        List<String> sql = new CopyOnWriteArrayList<>();
        SqlCapture.sink = sql;
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(op::run).isInstanceOf(expected);
        } finally {
            SqlCapture.sink = null;
        }
        return new ArrayList<>(sql);
    }

    @Test
    @DisplayName("inceleme 2026-12-24: yetkisiz / var olmayan hedef takıma taşıma — denetim kilitten ÖNCE, hiçbir takım satırı "
            + "FOR UPDATE ile tutulmaz; hatırlatma değişmez")
    void unauthorizedOrUnknownTargetLocksNoTeam() {
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Taşınamaz");
        long v0 = ver(id);
        // Üye yalnız A takımına yazar: B'ye taşıma yetkisiz
        List<String> denied = captureFailing(() -> svc.update(member(), id, body("team_id", teamB, "version", v0)),
                SecurityException.class);
        assertThat(denied).as("yetkisiz taşımada takım satırı kilitlenmez").noneMatch(q -> "teams".equals(lockedTable(q)));
        assertThat(denied).noneMatch(q -> lockedTable(q) != null);
        // Var olmayan takım kimliği: alan hatası, kilit yok
        List<String> unknown = captureFailing(() -> svc.update(admin(), id, body("team_id", 987654321L, "version", v0)),
                com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException.class);
        assertThat(unknown).noneMatch(q -> "teams".equals(lockedTable(q)));
        assertThat(reminders.findById(id).orElseThrow().getTeamId()).isEqualTo(teamA);
        assertThat(ver(id)).isEqualTo(v0);
    }

    @Test
    @DisplayName("silme: hatırlatma satırı alt satırlardan ÖNCE kilitlenir (tamamlamanın sırası)")
    void deleteLocksReminderBeforeChildren() throws Exception {
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Silinecek",
                "subtasks", List.of(Map.of("title", "a")));
        svc.uploadImage(member(), id, ReminderServiceH2Test.png(), "a.png");
        List<String> sql = capture(() -> svc.delete(member(), id));
        assertOrdered(sql);
        assertThat(firstTouches(sql).get(0)).isEqualTo("reminders");
        assertThat(reminders.findById(id)).isEmpty();
    }

    @Test
    @DisplayName("tamamlama ve alt görev işareti: hatırlatma → alt satırlar")
    void completeAndToggleOrder() {
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Aylık", "due_date", "2027-03-01",
                "repeat_unit", "MONTH", "repeat_every", 1, "subtasks", List.of(Map.of("title", "a")));
        Long sid = subtasks.forReminder(id).get(0).getId();
        assertOrdered(capture(() -> svc.toggleSubtask(member(), id, sid, true)), "reminders", "reminder_subtasks");
        assertOrdered(capture(() -> svc.complete(member(), id, body("version", ver(id)))));
    }

    @Test
    @DisplayName("görsel yükleme: sahip satırı → hatırlatma → görsel")
    void uploadImageOrder() throws Exception {
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Görselli");
        byte[] png = ReminderServiceH2Test.png();
        assertOrdered(capture(() -> svc.uploadImage(member(), id, png, "a.png")), "teams", "reminders", "reminder_images");
    }

    @Test
    @DisplayName("liste silme: liste → listedeki hatırlatmalar (kimlik sırasıyla FOR UPDATE, sonra toplu UPDATE)")
    void deleteListOrder() {
        Long listA = list(member(), teamA, "Silinecek liste");
        Long r1 = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Bir", "list_id", listA);
        create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "İki", "list_id", listA);
        List<String> sql = capture(() -> svc.deleteList(member(), listA));
        assertOrdered(sql, "reminder_lists", "reminders");
        assertRemindersLockedInIdOrderFirst(sql);
        assertThat(reminders.findById(r1).orElseThrow().getListId()).isNull();
    }

    @Test
    @DisplayName("takım taşıma: listeler → hatırlatmalar (kimlik sırasıyla) → görseller — liste silmeyle ters sıra yok")
    void moveTeamOrder() throws Exception {
        list(member(), teamA, "Kaynak liste");
        list(admin(), teamB, "Hedef liste");
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Taşınan");
        create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Taşınan 2");
        svc.uploadImage(member(), id, ReminderServiceH2Test.png(), "a.png");
        List<String> sql = capture(() -> svc.moveTeam(teamA, teamB));
        assertOrdered(sql, "reminder_lists", "reminders", "reminder_images");
        assertRemindersLockedInIdOrderFirst(sql);
        assertThat(reminders.findById(id).orElseThrow().getTeamId()).isEqualTo(teamB);
    }

    @Test
    @DisplayName("takım silme temizliği: listeler → hatırlatmalar (kimlik sırasıyla) → alt satırlar")
    void deleteForTeamOrder() throws Exception {
        list(member(), teamA, "Takım listesi");
        Long id = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Silinecek",
                "subtasks", List.of(Map.of("title", "a")));
        svc.uploadImage(member(), id, ReminderServiceH2Test.png(), "a.png");
        List<String> sql = capture(() -> svc.deleteForTeam(teamA));
        assertOrdered(sql);
        assertThat(firstTouches(sql).subList(0, 2)).containsExactly("reminder_lists", "reminders");
        assertRemindersLockedInIdOrderFirst(sql);
        assertThat(reminders.findById(id)).isEmpty();
    }

    @Test
    @DisplayName("kullanıcı silme temizliği: kişisel listeler → hatırlatmalar (kimlik sırasıyla) → alt satırlar")
    void deleteUserOrder() {
        svc.createList(member(), body("owner_type", "USER", "name", "Kişisel", "color", "red"));
        Long personal = create(member(), "owner_type", "USER", "title", "Kişisel", "subtasks", List.of(Map.of("title", "a")));
        Long team = create(member(), "owner_type", "TEAM", "team_id", teamA, "title", "Sorumlu",
                "responsible_user_id", alice);
        List<String> sql = capture(() -> svc.deleteUser(alice));
        assertOrdered(sql);
        assertThat(firstTouches(sql).subList(0, 2)).containsExactly("reminder_lists", "reminders");
        assertRemindersLockedInIdOrderFirst(sql);
        assertThat(reminders.findById(personal)).isEmpty();
        assertThat(reminders.findById(team).orElseThrow().getResponsibleUserId()).isNull();
    }

    @Test
    @DisplayName("sınıflandırıcı: kilitleyen deyimler tanınır, düz okuma sayılmaz")
    void lockedTableClassifier() {
        assertThat(lockedTable("select r1_0.id from reminders r1_0 where r1_0.id=? for update")).isEqualTo("reminders");
        assertThat(lockedTable("SELECT id FROM reminders WHERE list_id = ? ORDER BY id FOR UPDATE")).isEqualTo("reminders");
        assertThat(lockedTable("update reminder_images set owner_key=? where reminder_id in (?)")).isEqualTo("reminder_images");
        assertThat(lockedTable("delete from reminder_subtasks where reminder_id in (?)")).isEqualTo("reminder_subtasks");
        assertThat(lockedTable("insert into reminder_images (a,b) values (?,?)")).isEqualTo("reminder_images");
        assertThat(lockedTable("select r1_0.team_id from reminders r1_0 where r1_0.id=?")).isNull();
        assertThat(firstTouches(List.of("update reminder_images set x=1", "select 1 from reminder_lists l for update")))
                .containsExactly("reminder_images", "reminder_lists");
    }
}
