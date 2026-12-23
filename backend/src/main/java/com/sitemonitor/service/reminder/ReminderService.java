package com.sitemonitor.service.reminder;

import com.sitemonitor.config.GlobalExceptionHandler.CodedConflictException;
import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.model.Reminder;
import com.sitemonitor.model.ReminderCompletion;
import com.sitemonitor.model.ReminderImage;
import com.sitemonitor.model.ReminderList;
import com.sitemonitor.model.ReminderSubtask;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.ReminderCompletionRepository;
import com.sitemonitor.repository.ReminderImageRepository;
import com.sitemonitor.repository.ReminderListRepository;
import com.sitemonitor.repository.ReminderNoticeRepository;
import com.sitemonitor.repository.ReminderRepository;
import com.sitemonitor.repository.ReminderSubtaskRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.techerror.TechErrorImageValidator;
import com.sitemonitor.util.Msg;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Hatırlatmalar (2026-12-11) — okuma / yazma / yaşam döngüsü. Erişim kuralı tek yerde ({@link Viewer}): takım hatırlatmasını
 * kurum geneli görüntüleyici ya da takımın kendi kapsamı (görüş ∪ yönetim ∪ üyelik — paylaşım ve 7/24 genişletmez) OKUR;
 * yönetici, üye ya da genel yönetici YAZAR. Kişisel hatırlatmayı yalnız sahibi görür ve yönetir (genel yönetici dahil
 * başkası göremez, sayısı da sızmaz). Görünmeyen kayıt = 404.
 */
@Service
public class ReminderService {

    private static final Logger log = LoggerFactory.getLogger(ReminderService.class);

    public static final String KEY_ENABLED = "site.monitor.reminders.enabled";
    public static final String KEY_SEND_TIME = "site.monitor.reminders.send-time";
    public static final String KEY_NOTICE_RETENTION = "site.monitor.reminders.notice-retention-days";

    /** Liste yanıtının üst sınırı (kişisel + görünen takım hatırlatmaları). */
    public static final int MAX_LIST = 5000;
    /** Satır kilidi bekleme sınırı (PostgreSQL {@code SET LOCAL lock_timeout}); aşılınca 503 LOCK_CONFLICT. */
    static final long LOCK_TIMEOUT_MS = 10_000L;
    /** {@code ReminderRepository.LIST_ORDER}'ın Java ikizi: etkin önce, bitiş günü erken önce (tarihsiz sonda), en yeni kimlik. */
    static final java.util.Comparator<Reminder> LIST_ORDER = java.util.Comparator
            .comparingInt((Reminder r) -> ReminderRules.STATUS_ACTIVE.equals(r.getStatus()) ? 0 : 1)
            .thenComparingInt(r -> r.getDueDate() == null ? 1 : 0)
            .thenComparing(r -> r.getDueDate() == null ? "" : r.getDueDate())
            .thenComparing(Reminder::getId, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()));
    static final int CHUNK = 500;
    /** Saklanan zaman damgası: UTC, saniye, {@code Z} ekli (kesir yok). */
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(java.time.ZoneOffset.UTC);

    private final ReminderRepository reminders;
    private final ReminderListRepository lists;
    private final ReminderSubtaskRepository subtasks;
    private final ReminderImageRepository images;
    private final ReminderCompletionRepository completions;
    private final ReminderNoticeRepository notices;
    private final TeamRepository teams;
    private final AppUserRepository users;

    @Autowired(required = false)
    private AppSettingsService settings;

    @PersistenceContext
    private EntityManager em;

    private Supplier<Instant> clock = Instant::now;
    /** Liste sınırı — testler kesme yolunu küçük sayıyla sınar (üretimde {@link #MAX_LIST}). */
    int maxList = MAX_LIST;
    private volatile Boolean postgres;

    public ReminderService(ReminderRepository reminders, ReminderListRepository lists, ReminderSubtaskRepository subtasks,
                           ReminderImageRepository images, ReminderCompletionRepository completions,
                           ReminderNoticeRepository notices, TeamRepository teams, AppUserRepository users) {
        this.reminders = reminders;
        this.lists = lists;
        this.subtasks = subtasks;
        this.images = images;
        this.completions = completions;
        this.notices = notices;
        this.teams = teams;
        this.users = users;
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    void setSettings(AppSettingsService settings) {
        this.settings = settings;
    }

    // ── Görüntüleyici ───────────────────────────────────────────────────────────────────────────

    /**
     * İsteği yapan. {@code readTeams} null = tüm takımlar (kurum geneli görüntüleyici); {@code writeTeams} null = tüm takımlar
     * (genel yönetici). {@code canManage} = {@code reminders.manage/edit}. {@code users}: opak / sayısal kullanıcı kimliği
     * çözümleyici (bulunamazsa null).
     */
    public record Viewer(Long userId, String name, Set<Long> readTeams, Set<Long> writeTeams, boolean canManage,
                         Function<Object, Long> users) {
        /** Ad TEK yerde kesilir: {@code created_by_name} / {@code updated_by_name} / {@code done_by_name} 200 karakter. */
        public Viewer {
            name = ReminderRules.cutName(name);
        }

        boolean readsTeam(Long teamId) {
            return teamId != null && (readTeams == null || readTeams.contains(teamId));
        }

        boolean writesTeam(Long teamId) {
            return canManage && teamId != null && (writeTeams == null || writeTeams.contains(teamId));
        }
    }

    /**
     * Sahiplik izdüşümü (varlık YÜKLENMEZ): erişim kilitten ÖNCE bununla denetlenir — yetkisiz istek hiçbir satırı
     * kilitlemez; yönetilen sürümlü varlık da olmadığı için ardından alınan satır kilidi sürüm denetimine takılmaz.
     */
    record Owner(String type, Long teamId, Long userId) {
        static Owner of(Reminder r) {
            return new Owner(r.getOwnerType(), r.getTeamId(), r.getOwnerUserId());
        }

        static Owner of(ReminderList l) {
            return new Owner(l.getOwnerType(), l.getTeamId(), l.getOwnerUserId());
        }

        boolean personal() {
            return ReminderRules.OWNER_USER.equals(type);
        }

        /** Görsel bayt sınırının sahip anahtarı ({@link #ownerKey}). */
        String key() {
            return personal() ? "U:" + userId : "T:" + teamId;
        }
    }

    static boolean canRead(Viewer v, Owner o) {
        if (o.personal()) return v.userId() != null && v.userId().equals(o.userId());
        return v.readsTeam(o.teamId());
    }

    static boolean canEdit(Viewer v, Owner o) {
        if (o.personal()) return v.canManage() && v.userId() != null && v.userId().equals(o.userId());
        return v.writesTeam(o.teamId());
    }

    boolean canRead(Viewer v, Reminder r) {
        return canRead(v, Owner.of(r));
    }

    boolean canEdit(Viewer v, Reminder r) {
        return canEdit(v, Owner.of(r));
    }

    boolean canRead(Viewer v, ReminderList l) {
        return canRead(v, Owner.of(l));
    }

    boolean canEdit(Viewer v, ReminderList l) {
        return canEdit(v, Owner.of(l));
    }

    private Reminder readable(Viewer v, Long id) {
        Reminder r = id == null ? null : reminders.findById(id).orElse(null);
        if (r == null || !canRead(v, r)) throw notFound();
        return r;
    }

    private Reminder editable(Viewer v, Long id) {
        Reminder r = readable(v, id);
        if (!canEdit(v, r)) throw forbidden();
        return r;
    }

    private static SecurityException forbidden() {
        return new SecurityException(Msg.t("Bu hatırlatmayı değiştirme yetkiniz yok.",
                "You don't have permission to change this reminder."));
    }

    static NoSuchElementException notFound() {
        return new NoSuchElementException(Msg.t("Hatırlatma bulunamadı ya da erişiminiz yok.",
                "The reminder wasn't found, or you don't have access to it."));
    }

    // ── Ayarlar ─────────────────────────────────────────────────────────────────────────────────

    public boolean enabled() {
        if (settings == null) return true;
        try {
            return settings.getBoolean(KEY_ENABLED, true);
        } catch (RuntimeException e) {
            return true;
        }
    }

    public LocalTime sendTime() {
        if (settings == null) return LocalTime.of(9, 0);
        try {
            return ReminderRules.sendTime(settings.getString(KEY_SEND_TIME, ReminderRules.DEFAULT_SEND_TIME));
        } catch (RuntimeException e) {
            return LocalTime.of(9, 0);
        }
    }

    // ── Okuma ───────────────────────────────────────────────────────────────────────────────────

    /** Görünen tüm hatırlatmalar + listeler (sabit sayıda sorgu). */
    @Transactional(readOnly = true)
    public Map<String, Object> list(Viewer v) {
        // Her kaynak en çok MAX_LIST + 1 satır, LIST_ORDER sırasıyla (etkin + erken biten önce) okunur; birleşik liste aynı
        // sırayla dizilip MAX_LIST'te kesilir. Kesilen taraf tamamlanmış / en geç bitenlerdir, "truncated" doğru söyler.
        int cap = maxList;
        List<Reminder> rows = new ArrayList<>();
        PageRequest page = PageRequest.of(0, cap + 1);
        if (v.userId() != null) rows.addAll(reminders.findPersonal(v.userId(), page));
        if (v.readTeams() == null) {
            rows.addAll(reminders.findAllTeamOwned(page));
        } else if (!v.readTeams().isEmpty()) {
            for (List<Long> part : chunks(v.readTeams())) rows.addAll(reminders.findForTeams(part, page));
        }
        rows.sort(LIST_ORDER);
        boolean truncated = rows.size() > cap;
        if (truncated) rows = new ArrayList<>(rows.subList(0, cap));

        List<ReminderList> ls = new ArrayList<>();
        if (v.userId() != null) ls.addAll(lists.findPersonal(v.userId()));
        if (v.readTeams() == null) ls.addAll(lists.findAllTeamOwned());
        else if (!v.readTeams().isEmpty()) for (List<Long> part : chunks(v.readTeams())) ls.addAll(lists.findForTeams(part));

        Ctx ctx = context(rows, ls);
        Instant now = clock.get();
        LocalTime st = sendTime();
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Reminder r : rows) items.add(row(r, ctx, v, now, st));
        List<Map<String, Object>> listOut = new ArrayList<>();
        for (ReminderList l : ls) listOut.add(listRow(l, ctx, v));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("lists", listOut);
        data.put("teams", teamOptions(v, ctx));
        data.put("can_personal", v.canManage() && v.userId() != null);
        data.put("server_now", ISO.format(now));
        data.put("truncated", truncated);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("enabled", enabled());
        s.put("send_time", String.format(Locale.ROOT, "%02d:%02d", st.getHour(), st.getMinute()));
        data.put("settings", s);
        data.put("limits", limits());
        return data;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(Viewer v, Long id) {
        return detail(v, readable(v, id));
    }

    private Map<String, Object> detail(Viewer v, Reminder r) {
        List<ReminderList> ls = new ArrayList<>();
        if (r.getListId() != null) lists.findById(r.getListId()).ifPresent(ls::add);
        Ctx ctx = context(List.of(r), ls);
        Map<String, Object> out = row(r, ctx, v, clock.get(), sendTime());
        // Ek (geriye uyumlu): listenin adı — sonucu bilinmeyen kaydetmeden sonra "Yeni liste: Y" gerçekten Y'ye mi bağlandı
        // sorusunu istemci bununla yanıtlar (liste satırı zaten okundu; yeni sorgu yok).
        out.put("list_name", ls.isEmpty() ? null : ls.get(0).getName());
        List<Map<String, Object>> st = new ArrayList<>();
        for (ReminderSubtask s : subtasks.forReminder(r.getId())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("title", s.getTitle());
            m.put("done", s.isDone());
            m.put("done_at", s.getDoneAt());
            m.put("done_by_name", s.getDoneByName());
            st.add(m);
        }
        out.put("subtasks", st);
        List<Map<String, Object>> im = new ArrayList<>();
        for (Object[] x : images.metaFor(r.getId())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", x[0]);
            m.put("file_name", x[1]);
            m.put("content_type", x[2]);
            m.put("size_bytes", x[3]);
            m.put("width", x[4]);
            m.put("height", x[5]);
            m.put("created_at", x[6]);
            m.put("created_by_name", x[7]);
            im.add(m);
        }
        out.put("images", im);
        List<Map<String, Object>> co = new ArrayList<>();
        for (ReminderCompletion c : completions.findRecent(r.getId(), PageRequest.of(0, 20))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("target_date", c.getTargetDate());
            m.put("done_at", c.getDoneAt());
            m.put("done_by_name", c.getDoneByName());
            m.put("note", c.getNote());
            co.add(m);
        }
        out.put("completions", co);
        return out;
    }

    /** Satır zenginleştirme bağlamı: takım adları, sorumlu kişiler + üyelikleri, alt görev / görsel sayıları. */
    record Ctx(Map<Long, String> teamNames, Map<Long, Object[]> people, Map<Long, Set<Long>> memberships,
               Map<Long, long[]> subtaskCounts, Map<Long, Long> imageCounts, Map<Long, Long> listCounts) { }

    private Ctx context(Collection<Reminder> rows, Collection<ReminderList> ls) {
        Set<Long> teamIds = new HashSet<>();
        Set<Long> people = new HashSet<>();
        List<Long> ids = new ArrayList<>(rows.size());
        for (Reminder r : rows) {
            ids.add(r.getId());
            if (r.getTeamId() != null) teamIds.add(r.getTeamId());
            if (r.getResponsibleUserId() != null) people.add(r.getResponsibleUserId());
        }
        for (ReminderList l : ls) if (l.getTeamId() != null) teamIds.add(l.getTeamId());
        Map<Long, String> names = new HashMap<>();
        for (Team t : teams.findAll()) names.put(t.getId(), t.getName());   // takım sayısı küçük; tek okuma
        Map<Long, Object[]> ppl = new HashMap<>();
        Map<Long, Set<Long>> mem = new HashMap<>();
        if (!people.isEmpty()) {
            for (List<Long> part : chunks(people)) {
                for (Object[] x : users.findOnCallReminderRows(part)) ppl.put((Long) x[0], x);
                for (Object[] x : users.findPrimaryTeamsOf(part)) {
                    if (x[1] != null) mem.computeIfAbsent((Long) x[0], k -> new HashSet<>()).add((Long) x[1]);
                }
                for (Object[] x : users.findTeamPairsOf(part)) {
                    if (x[1] != null) mem.computeIfAbsent((Long) x[0], k -> new HashSet<>()).add((Long) x[1]);
                }
            }
        }
        Map<Long, long[]> sc = new HashMap<>();
        Map<Long, Long> ic = new HashMap<>();
        if (!ids.isEmpty()) {
            for (List<Long> part : chunks(ids)) {
                for (Object[] x : subtasks.countsFor(part)) {
                    sc.put((Long) x[0], new long[]{((Number) x[1]).longValue(), x[2] == null ? 0 : ((Number) x[2]).longValue()});
                }
                for (Object[] x : images.countsFor(part)) ic.put((Long) x[0], ((Number) x[1]).longValue());
            }
        }
        Map<Long, Long> lc = new HashMap<>();
        List<Long> listIds = new ArrayList<>();
        for (ReminderList l : ls) listIds.add(l.getId());
        if (!listIds.isEmpty()) {
            for (List<Long> part : chunks(listIds)) {
                for (Object[] x : reminders.countActiveByList(part)) lc.put((Long) x[0], ((Number) x[1]).longValue());
            }
        }
        return new Ctx(names, ppl, mem, sc, ic, lc);
    }

    Map<String, Object> row(Reminder r, Ctx ctx, Viewer v, Instant now, LocalTime st) {
        LocalDate due = ReminderRules.storedDate(r.getDueDate());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("owner_type", r.getOwnerType());
        m.put("team_id", r.getTeamId());
        m.put("team_name", r.getTeamId() == null ? null : ctx.teamNames().get(r.getTeamId()));
        m.put("list_id", r.getListId());
        m.put("title", r.getTitle());
        m.put("notes", r.getNotes());
        m.put("url", r.getUrl());
        m.put("flagged", r.isFlagged());
        m.put("priority", r.getPriority() == null ? ReminderRules.PRIORITY_NONE : r.getPriority());
        m.put("tags", ReminderRules.storedTags(r.getTags()));
        m.put("due_date", due == null ? null : due.toString());
        m.put("due_time", due == null ? null : r.getDueTime());
        m.put("due_at", due == null ? null : utcIso(ReminderRules.dueMoment(due, r.getDueTime(), st)));
        m.put("repeat_unit", r.getRepeatUnit() == null ? ReminderRules.REPEAT_NONE : r.getRepeatUnit());
        m.put("repeat_every", r.getRepeatEvery());
        LocalDate anchor = ReminderRules.storedDate(r.getAnchorDate());
        m.put("anchor_date", anchor == null ? null : anchor.toString());   // tekrar ızgarası (ay sonu: 31 → 28 sıkışır, çapa 31 kalır)
        m.put("lead_days", r.getLeadDays() == null ? ReminderRules.DEFAULT_LEADS : ReminderRules.storedLeads(r.getLeadDays()));
        m.put("notify_mail", r.isNotifyMail());
        m.put("notify_push", r.isNotifyPush());
        Long resp = r.getResponsibleUserId();
        m.put("responsible_user_id", resp);
        Object[] p = resp == null ? null : ctx.people().get(resp);
        m.put("responsible_name", p == null ? null : personName(p));
        m.put("responsible_state", resp == null ? null : responsibleState(r, p, ctx));
        m.put("status", r.getStatus());
        m.put("state", ReminderRules.state(r.getStatus(), due, r.getDueTime(), st, now));
        m.put("done_at", r.getDoneAt());
        m.put("done_by_name", r.getDoneByName());
        m.put("done_note", r.getDoneNote());
        m.put("validity_due", ReminderRules.STATUS_ACTIVE.equals(r.getStatus())
                && ReminderRules.validityApplies(r.getRepeatUnit(), due)
                && ReminderRules.validityDue(validityAnchor(r), ReminderRules.today(now)));
        long[] sc = ctx.subtaskCounts().get(r.getId());
        m.put("subtasks_total", sc == null ? 0 : sc[0]);
        m.put("subtasks_done", sc == null ? 0 : sc[1]);
        Long ic = ctx.imageCounts().get(r.getId());
        m.put("image_count", ic == null ? 0 : ic);
        m.put("created_at", r.getCreatedAt());
        m.put("created_by_name", r.getCreatedByName());
        m.put("updated_at", r.getUpdatedAt());
        m.put("updated_by_name", r.getUpdatedByName());
        m.put("version", r.getVersion());
        m.put("can_edit", canEdit(v, r));
        return m;
    }

    private Map<String, Object> listRow(ReminderList l, Ctx ctx, Viewer v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("owner_type", l.getOwnerType());
        m.put("team_id", l.getTeamId());
        m.put("team_name", l.getTeamId() == null ? null : ctx.teamNames().get(l.getTeamId()));
        m.put("name", l.getName());
        m.put("color", l.getColor());
        Long c = ctx.listCounts().get(l.getId());
        m.put("active_count", c == null ? 0 : c);
        m.put("version", l.getVersion());
        m.put("can_edit", canEdit(v, l));
        return m;
    }

    private List<Map<String, Object>> teamOptions(Viewer v, Ctx ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Team t : teams.findAll()) {
            if (Boolean.FALSE.equals(t.getActive())) continue;
            if (!v.readsTeam(t.getId())) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("name", t.getName());
            m.put("can_write", v.writesTeam(t.getId()));
            out.add(m);
        }
        out.sort((a, b) -> String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name"))));
        return out;
    }

    static Map<String, Object> limits() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("max_title", ReminderRules.MAX_TITLE);
        m.put("max_notes", ReminderRules.MAX_NOTES);
        m.put("max_url", ReminderRules.MAX_URL);
        m.put("max_tags", ReminderRules.MAX_TAGS);
        m.put("max_tag_len", ReminderRules.MAX_TAG_LEN);
        m.put("max_subtasks", ReminderRules.MAX_SUBTASKS);
        m.put("max_subtask_title", ReminderRules.MAX_SUBTASK_TITLE);
        m.put("max_lead_values", ReminderRules.MAX_LEAD_VALUES);
        m.put("max_lead_days", ReminderRules.MAX_LEAD_DAYS);
        m.put("max_images", ReminderRules.MAX_IMAGES);
        m.put("max_image_bytes", TechErrorImageValidator.MAX_BYTES);
        m.put("max_lists", ReminderRules.MAX_LISTS);
        m.put("max_list_name", ReminderRules.MAX_LIST_NAME);
        m.put("max_per_team", ReminderRules.MAX_PER_TEAM);
        m.put("max_per_user", ReminderRules.MAX_PER_USER);
        m.put("max_every_months", ReminderRules.MAX_EVERY_MONTHS);
        m.put("max_every_years", ReminderRules.MAX_EVERY_YEARS);
        m.put("colors", ReminderRules.COLORS);
        return m;
    }

    static String personName(Object[] p) {
        String dn = p[2] instanceof String s && !s.isBlank() ? s : null;
        return dn != null ? dn : (String) p[1];
    }

    /** ok | inactive | left | deleted — sorumlu kişinin bugünkü durumu (bildirim kuralıyla aynı). */
    static String responsibleState(Reminder r, Object[] person, Ctx ctx) {
        if (person == null) return "deleted";
        if (!Boolean.TRUE.equals(person[4])) return "inactive";
        Set<Long> mem = ctx.memberships().get(r.getResponsibleUserId());
        if (r.getTeamId() != null && (mem == null || !mem.contains(r.getTeamId()))) return "left";
        return "ok";
    }

    static LocalDate validityAnchor(Reminder r) {
        LocalDate v = ReminderRules.storedDate(r.getValidConfirmedAt());
        if (v != null) return v;
        String c = r.getCreatedAt();
        if (c == null || c.length() < 10) return null;
        try {
            return Instant.parse(c).atZone(ReminderRules.ZONE).toLocalDate();
        } catch (RuntimeException e) {
            return ReminderRules.storedDate(c.substring(0, 10));
        }
    }

    static String utcIso(Instant at) {
        if (at == null) return null;
        String s = LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC).toString();
        return s.length() == 16 ? s + ":00" : s;
    }

    // ── Yazma ───────────────────────────────────────────────────────────────────────────────────

    /** Yeni hatırlatma (ve istenirse yeni liste + alt görevler) — tek işlem. */
    @Transactional
    public Map<String, Object> create(Viewer v, Map<String, Object> body) {
        if (!v.canManage()) throw new SecurityException(Msg.t("Hatırlatma oluşturma yetkiniz yok.",
                "You don't have permission to create reminders."));
        String owner = body.get("owner_type") instanceof String s ? s.trim().toUpperCase(Locale.ROOT) : "";
        Reminder r = new Reminder();
        if (ReminderRules.OWNER_USER.equals(owner)) {
            if (v.userId() == null) throw ReminderRules.field("owner_type", "Kişisel hatırlatma için oturum kişisi gerekli",
                    "A personal reminder needs a signed-in person");
            r.setOwnerType(owner);
            r.setOwnerUserId(v.userId());
            if (reminders.countPersonal(v.userId()) >= ReminderRules.MAX_PER_USER) {
                throw new CodedConflictException("REMINDER_LIMIT", Msg.t("Kişisel hatırlatma sınırına ulaşıldı (en çok "
                        + ReminderRules.MAX_PER_USER + "). Tamamlanmış ya da gereksiz hatırlatmaları silin.",
                        "The personal reminder limit was reached (at most " + ReminderRules.MAX_PER_USER
                                + "). Delete completed or unneeded reminders."));
            }
        } else if (ReminderRules.OWNER_TEAM.equals(owner)) {
            Long teamId = id(body.get("team_id"));
            if (teamId == null || !teamExists(teamId)) throw ReminderRules.field("team_id", "Takım seçin", "Choose a team");
            if (!v.writesTeam(teamId)) throw new SecurityException(Msg.t("Bu takıma hatırlatma ekleme yetkiniz yok.",
                    "You can't add reminders to this team."));
            r.setOwnerType(owner);
            r.setTeamId(teamId);
            if (reminders.countForTeam(teamId) >= ReminderRules.MAX_PER_TEAM) {
                throw new CodedConflictException("REMINDER_LIMIT", Msg.t("Takımın hatırlatma sınırına ulaşıldı (en çok "
                        + ReminderRules.MAX_PER_TEAM + "). Tamamlanmış ya da gereksiz hatırlatmaları silin.",
                        "The team's reminder limit was reached (at most " + ReminderRules.MAX_PER_TEAM
                                + "). Delete completed or unneeded reminders."));
            }
        } else {
            throw ReminderRules.field("owner_type", "Hatırlatma takıma ya da size ait olmalı",
                    "The reminder must belong to a team or to you");
        }
        Instant now = clock.get();
        r.setTitle(ReminderRules.title(body.get("title")));
        r.setStatus(ReminderRules.STATUS_ACTIVE);
        r.setPriority(ReminderRules.PRIORITY_NONE);
        r.setRepeatUnit(ReminderRules.REPEAT_NONE);
        r.setNotifyMail(true);
        r.setNotifyPush(true);
        r.setLeadDays(ReminderRules.leadsCsv(ReminderRules.DEFAULT_LEADS));
        r.setCreatedAt(ISO.format(now));
        r.setCreatedById(v.userId());
        r.setCreatedByName(v.name());
        r.setUpdatedAt(ISO.format(now));
        r.setUpdatedByName(v.name());
        apply(v, r, body, true, now, null);
        Reminder saved = reminders.saveAndFlush(r);
        if (body.containsKey("subtasks")) replaceSubtasks(saved, body.get("subtasks"), v.name(), now);
        return detail(v, saved);
    }

    /** Değişen alanlar + {@code version}. */
    @Transactional
    public Map<String, Object> update(Viewer v, Long id, Map<String, Object> body) {
        // Kilit sırası (sınıf sonundaki "Kilit sırası"): erişim düz okumayla → liste satırı → hatırlatma satırı → alt satırlar
        // (görsel sahip anahtarı, alt görevler). Hatırlatma satırı görseller yeniden anahtarlanmadan ÖNCE kilitlenir:
        // eşzamanlı görsel yüklemesi ya önce biter (yeni görseli de taşınır) ya takım değişimini görüp 409 alır.
        Owner probed = probe(v, id);
        // Başka takıma taşıma: önce iki takımın satırı (kimlik sırasıyla) — hedef takımın görsel bayt sınırı, aynı takıma
        // eşzamanlı görsel yükleme / başka taşıma ile birlikte aşılamaz (sahip satırı kilidi, bkz. uploadImage).
        if (!probed.personal() && body.containsKey("team_id")) {
            Long to = id(body.get("team_id"));
            if (to != null && !to.equals(probed.teamId())) {
                // Hedef takım ve taşıma yetkisi kilitten ÖNCE kilitsiz okumayla denetlenir: yetkisiz biri (ya da var olmayan
                // takım kimliği) hiçbir takımın satırını FOR UPDATE ile tutamaz. Kilit altında apply() yeniden denetler.
                if (!teamExists(to)) throw ReminderRules.field("team_id", "Takım seçin", "Choose a team");
                if (!v.writesTeam(to)) throw new SecurityException(Msg.t("Bu takıma hatırlatma taşıma yetkiniz yok.",
                        "You can't move reminders to this team."));
                if (probed.teamId() == null) lockIds("SELECT id FROM teams WHERE id = ? FOR UPDATE", to);
                else lockIds("SELECT id FROM teams WHERE id IN (?, ?) ORDER BY id FOR UPDATE", probed.teamId(), to);
            }
        }
        Long listTo = body.get("new_list") instanceof Map<?, ?> ? null : id(body.get("list_id"));
        ReminderList preLocked = listTo == null ? null : lockListForAssign(v, listTo);
        Reminder r = lockProbed(v, id);
        checkVersion(r, body.get("version"));
        if (body.containsKey("owner_type")) {
            Object o = body.get("owner_type");
            if (!(o instanceof String s) || !s.trim().equalsIgnoreCase(r.getOwnerType())) {
                throw ReminderRules.field("owner_type", "Hatırlatmanın sahibi (takım / kişisel) değiştirilemez — yeni hatırlatma oluşturun",
                        "A reminder's owner (team / personal) can't be changed — create a new reminder");
            }
        }
        Instant now = clock.get();
        apply(v, r, body, false, now, preLocked);
        r.setUpdatedAt(ISO.format(now));
        r.setUpdatedByName(v.name());
        Reminder saved = reminders.saveAndFlush(r);
        if (body.containsKey("subtasks")) replaceSubtasks(saved, body.get("subtasks"), v.name(), now);
        return detail(v, saved);
    }

    /**
     * Alanları uygular (oluşturmada yoksa varsayılan; güncellemede yalnız gönderilen anahtarlar). {@code lockedList}:
     * güncellemenin hatırlatma satırından ÖNCE kilitlediği liste (kilit sırası); oluşturmada null — liste burada kilitlenir.
     */
    private void apply(Viewer v, Reminder r, Map<String, Object> body, boolean create, Instant now, ReminderList lockedList) {
        if (!create && body.containsKey("title")) r.setTitle(ReminderRules.title(body.get("title")));
        if (body.containsKey("notes")) r.setNotes(ReminderRules.notes(body.get("notes")));
        if (body.containsKey("url")) r.setUrl(ReminderRules.url(body.get("url")));
        if (body.containsKey("flagged")) r.setFlagged(ReminderRules.bool(body.get("flagged"), "flagged"));
        if (body.containsKey("priority")) r.setPriority(ReminderRules.priority(body.get("priority")));
        if (body.containsKey("tags")) r.setTags(ReminderRules.tagsCsv(ReminderRules.tags(body.get("tags"))));
        if (body.containsKey("notify_mail")) r.setNotifyMail(ReminderRules.bool(body.get("notify_mail"), "notify_mail"));
        if (body.containsKey("notify_push")) r.setNotifyPush(ReminderRules.bool(body.get("notify_push"), "notify_push"));
        if (body.containsKey("lead_days")) r.setLeadDays(ReminderRules.leadsCsv(ReminderRules.leads(body.get("lead_days"))));

        // Takım değişimi (yalnız takım hatırlatması)
        if (!create && body.containsKey("team_id") && ReminderRules.OWNER_TEAM.equals(r.getOwnerType())) {
            Long to = id(body.get("team_id"));
            if (to == null || !teamExists(to)) throw ReminderRules.field("team_id", "Takım seçin", "Choose a team");
            if (!to.equals(r.getTeamId())) {
                if (!v.writesTeam(to)) throw new SecurityException(Msg.t("Bu takıma hatırlatma taşıma yetkiniz yok.",
                        "You can't move reminders to this team."));
                if (reminders.countForTeam(to) >= ReminderRules.MAX_PER_TEAM) {
                    throw new CodedConflictException("REMINDER_LIMIT", Msg.t("Hedef takımın hatırlatma sınırı dolu.",
                            "The target team's reminder limit is full."));
                }
                // Görseller hedef takımın bayt sınırına sayılır (güncelleme iki takımın satırını önce kilitledi).
                long carried = r.getId() == null ? 0 : images.bytesForReminder(r.getId());
                if (carried > 0 && images.bytesOf("T:" + to) + carried > ReminderRules.MAX_TEAM_IMAGE_BYTES) {
                    long mb = ReminderRules.MAX_TEAM_IMAGE_BYTES / (1024 * 1024);
                    throw new CodedConflictException("REMINDER_MOVE_IMAGE_LIMIT", Msg.t("Hedef takımın görsel alanı yetmiyor (en çok "
                            + mb + " MB): bu hatırlatmanın görselleri sığmaz. Hedef takımın eski hatırlatmalarındaki gereksiz görselleri "
                            + "ya da bu hatırlatmadan bazı görselleri silip yeniden deneyin.", "The target team's image space isn't "
                            + "enough (at most " + mb + " MB) for this reminder's images. Delete images you don't need from the target "
                            + "team's older reminders or from this reminder and try again."));
                }
                r.setTeamId(to);
                r.setListId(null);
                if (r.getResponsibleUserId() != null && !isMember(r.getResponsibleUserId(), to)) r.setResponsibleUserId(null);
                if (r.getId() != null) images.setOwnerKey(List.of(r.getId()), "T:" + to);
            }
        }

        // Liste
        if (body.get("new_list") instanceof Map<?, ?> nl) {
            r.setListId(createListFor(v, r, nl, now).getId());
        } else if (body.containsKey("list_id")) {
            Long lid = id(body.get("list_id"));
            if (lid == null) {
                r.setListId(null);
            } else {
                // Liste satırı KİLİTLENİR: eşzamanlı liste silmesi ya önce biter (satır yok → alan hatası) ya bu kayıt
                // kesinleşene dek bekler (sonra "Listesiz"e düşürür) — silinmiş listeye asılı list_id kalmaz.
                // Güncellemede liste hatırlatmadan ÖNCE kilitlendi (lockedList); kilitlenmediyse yazanın yazamadığı bir
                // listedir — sahibi tutmaz, alan hatası (kilit alınmaz). Oluşturmada liste burada kilitlenir.
                ReminderList l = lockedList != null && lid.equals(lockedList.getId()) ? lockedList
                        : create ? lockListForAssign(v, lid) : lists.findById(lid).orElse(null);
                if (l == null || !sameOwner(l, r)) {
                    throw ReminderRules.field("list_id", "Liste bu hatırlatmanın sahibine (takım / kişi) ait değil",
                            "The list doesn't belong to this reminder's owner (team / person)");
                }
                r.setListId(lid);
            }
        }

        // Sorumlu kişi (yalnız takım)
        if (body.containsKey("responsible_user_id")) {
            Object raw = body.get("responsible_user_id");
            if (raw == null || (raw instanceof String s && s.isBlank())) {
                r.setResponsibleUserId(null);
            } else {
                if (!ReminderRules.OWNER_TEAM.equals(r.getOwnerType())) {
                    throw ReminderRules.field("responsible_user_id", "Kişisel hatırlatmanın sorumlusu zaten sizsiniz",
                            "You are already responsible for a personal reminder");
                }
                Long uid = v.users() == null ? null : v.users().apply(raw);
                if (uid == null || !isActiveMember(uid, r.getTeamId())) {
                    throw ReminderRules.field("responsible_user_id", "Sorumlu kişi takımın etkin bir üyesi olmalı",
                            "The responsible person must be an active member of the team");
                }
                r.setResponsibleUserId(uid);
            }
        }

        // Tarih + saat + tekrar
        boolean dueTouched = body.containsKey("due_at") || body.containsKey("due_date") || body.containsKey("due_time");
        LocalDate oldDate = ReminderRules.storedDate(r.getDueDate());
        String oldTime = r.getDueTime();
        if (body.containsKey("due_at")) {
            Object raw = body.get("due_at");
            if (raw == null || (raw instanceof String s && s.isBlank())) {
                r.setDueDate(null);
                r.setDueTime(null);
            } else {
                LocalDateTime at = ReminderRules.dueAt(raw);
                r.setDueDate(at.toLocalDate().toString());
                r.setDueTime(String.format(Locale.ROOT, "%02d:%02d", at.getHour(), at.getMinute()));
            }
        } else {
            if (body.containsKey("due_date")) {
                Object raw = body.get("due_date");
                r.setDueDate(raw == null || (raw instanceof String s && s.isBlank()) ? null
                        : ReminderRules.date(raw, "due_date").toString());
            }
            if (body.containsKey("due_time")) r.setDueTime(ReminderRules.time(body.get("due_time")));
            if (r.getDueDate() == null) r.setDueTime(null);
        }
        String oldUnit = r.getRepeatUnit();
        Integer oldEvery = r.getRepeatEvery();
        if (body.containsKey("repeat_unit") || body.containsKey("repeat_every")) {
            String unit = body.containsKey("repeat_unit") ? ReminderRules.repeatUnit(body.get("repeat_unit")) : r.getRepeatUnit();
            Object every = body.containsKey("repeat_every") ? body.get("repeat_every") : r.getRepeatEvery();
            r.setRepeatUnit(unit);
            r.setRepeatEvery(ReminderRules.repeatEvery(every, unit));
        }
        if (!ReminderRules.REPEAT_NONE.equals(r.getRepeatUnit()) && r.getDueDate() == null) {
            throw ReminderRules.field("repeat_unit", "Tekrarlayan hatırlatma için bir tarih seçin",
                    "Choose a date for a repeating reminder");
        }
        LocalDate newDate = ReminderRules.storedDate(r.getDueDate());
        boolean dateChanged = !Objects.equals(oldDate, newDate);
        boolean dueChanged = dateChanged || !Objects.equals(oldTime, r.getDueTime());
        boolean repeatChanged = !Objects.equals(oldUnit, r.getRepeatUnit()) || !Objects.equals(oldEvery, r.getRepeatEvery());
        if (create || (dueTouched && dueChanged)) r.setScheduledAt(ISO.format(now));
        // Çapa (tekrar ızgarasının başlangıcı) yalnız GÜN ya da tekrar kuralı değişince bugünkü hedefe taşınır. Yalnız saat
        // değişince çapa KALIR — ay sonu ızgarası kaymasın (çapa 31 Ocak → hedef 28 Şubat, saat değişse de sonraki 31 Mart).
        if (create || (dueTouched && dateChanged) || repeatChanged || r.getAnchorDate() == null) {
            r.setAnchorDate(r.getDueDate());
        }
    }

    private boolean sameOwner(ReminderList l, Reminder r) {
        if (!Objects.equals(l.getOwnerType(), r.getOwnerType())) return false;
        return ReminderRules.OWNER_USER.equals(r.getOwnerType()) ? Objects.equals(l.getOwnerUserId(), r.getOwnerUserId())
                : Objects.equals(l.getTeamId(), r.getTeamId());
    }

    private ReminderList createListFor(Viewer v, Reminder r, Map<?, ?> nl, Instant now) {
        ReminderList l = new ReminderList();
        l.setOwnerType(r.getOwnerType());
        l.setTeamId(r.getTeamId());
        l.setOwnerUserId(r.getOwnerUserId());
        l.setName(ReminderRules.listName(nl.get("name"), "new_list.name"));
        l.setColor(nl.get("color") == null ? "blue" : ReminderRules.color(nl.get("color"), "new_list.color"));
        return saveList(l, now);
    }

    private ReminderList saveList(ReminderList l, Instant now) {
        List<ReminderList> same = ReminderRules.OWNER_USER.equals(l.getOwnerType())
                ? lists.findPersonal(l.getOwnerUserId()) : lists.listsOfTeam(l.getTeamId());
        if (l.getId() == null && same.size() >= ReminderRules.MAX_LISTS) {
            throw new CodedConflictException("REMINDER_LIST_LIMIT", Msg.t("Liste sınırına ulaşıldı (en çok "
                    + ReminderRules.MAX_LISTS + "). Kullanılmayan bir listeyi silin.",
                    "The list limit was reached (at most " + ReminderRules.MAX_LISTS + "). Delete a list you don't use."));
        }
        String key = l.getName().toLowerCase(Locale.ROOT);
        for (ReminderList o : same) {
            if (!Objects.equals(o.getId(), l.getId()) && o.getName().toLowerCase(Locale.ROOT).equals(key)) {
                throw new CodedConflictException("REMINDER_LIST_NAME_TAKEN", Msg.t("Bu adla bir liste zaten var — başka bir ad seçin.",
                        "A list with this name already exists — choose another name."), Map.of("field", "name"));
            }
        }
        if (l.getCreatedAt() == null) l.setCreatedAt(ISO.format(now));
        return lists.saveAndFlush(l);
    }

    /** Alt görev listesini değiştirir: id'li olanlar güncellenir, id'siz yenisi, gelmeyen silinir. */
    private void replaceSubtasks(Reminder r, Object raw, String actor, Instant now) {
        if (!(raw instanceof List<?> in)) throw ReminderRules.field("subtasks", "Alt görevler bir liste olmalı",
                "Subtasks must be a list");
        if (in.size() > ReminderRules.MAX_SUBTASKS) throw ReminderRules.field("subtasks",
                "En çok " + ReminderRules.MAX_SUBTASKS + " alt görev eklenebilir",
                "At most " + ReminderRules.MAX_SUBTASKS + " subtasks can be added");
        Map<Long, ReminderSubtask> existing = new HashMap<>();
        for (ReminderSubtask s : subtasks.forReminder(r.getId())) existing.put(s.getId(), s);
        Set<Long> kept = new HashSet<>();
        List<ReminderSubtask> save = new ArrayList<>();
        int order = 0;
        for (Object o : in) {
            if (!(o instanceof Map<?, ?> m)) throw ReminderRules.field("subtasks", "Alt görev biçimi geçersiz", "Invalid subtask");
            String title = ReminderRules.subtaskTitle(m.get("title"));
            Long sid = id(m.get("id"));
            ReminderSubtask s = sid == null ? null : existing.get(sid);
            if (s == null) {
                s = new ReminderSubtask();
                s.setReminderId(r.getId());
            } else {
                kept.add(sid);
            }
            // Sözleşme 1: VAR OLAN alt görevde "done" anahtarı yoksa saklı işaret (done / done_by / done_at) KORUNUR —
            // düzenleme penceresi açıkken başkasının attığı tik kaybolmaz; istemci "done"u yalnız kullanıcı değiştirince yollar.
            boolean keepStored = s.getId() != null && !m.containsKey("done");
            if (!keepStored) {
                boolean done = m.get("done") instanceof Boolean b && b;
                if (done && !s.isDone()) {
                    s.setDoneAt(ISO.format(now));
                    s.setDoneByName(actor);
                } else if (!done) {
                    s.setDoneAt(null);
                    s.setDoneByName(null);
                }
                s.setDone(done);
            }
            s.setTitle(title);
            s.setSortOrder(order++);
            save.add(s);
        }
        List<Long> drop = new ArrayList<>();
        for (Long eid : existing.keySet()) if (!kept.contains(eid)) drop.add(eid);
        if (!drop.isEmpty()) subtasks.deleteByIds(drop);
        subtasks.saveAll(save);
    }

    @Transactional
    public Map<String, Object> toggleSubtask(Viewer v, Long id, Long sid, Object done) {
        Reminder r = lock(v, id);   // hatırlatma → alt görev (tamamlamanın sırası)
        ReminderSubtask s = subtasks.findById(sid).orElse(null);
        if (s == null || !r.getId().equals(s.getReminderId())) throw notFound();
        boolean d = ReminderRules.bool(done, "done");
        if (d != s.isDone()) {
            Instant now = clock.get();
            s.setDone(d);
            s.setDoneAt(d ? ISO.format(now) : null);
            s.setDoneByName(d ? v.name() : null);
            subtasks.saveAndFlush(s);   // hatırlatma satırına dokunulmaz: sürüm artmaz (açık pencere 409 almaz)
        }
        return detail(v, r);
    }

    @Transactional
    public void delete(Viewer v, Long id) {
        // Hatırlatma satırı alt satırlardan ÖNCE kilitlenir (tamamlamanın sırası): eşzamanlı tamamlama ile kilitlenme olmaz.
        Reminder r = lock(v, id);
        purge(List.of(r.getId()));
    }

    /** Hatırlatmayı ve bağlı satırlarını siler (sırayla; tek işlem içinde). */
    void purge(List<Long> ids) {
        if (ids.isEmpty()) return;
        for (List<Long> part : chunks(ids)) {
            subtasks.deleteForReminders(part);
            images.deleteForReminders(part);
            completions.deleteForReminders(part);
            notices.deleteForReminders(part);
            reminders.deleteByIds(part);
        }
    }

    /** Sonuç: güncel satır + {@code advanced} (tekrarlı ileri alındı mı) + {@code next_due_date}. */
    public record Completion(Map<String, Object> reminder, boolean advanced, String nextDueDate, Reminder entity,
                             String previousDue) { }

    @Transactional
    public Completion complete(Viewer v, Long id, Map<String, Object> body) {
        Reminder r = lock(v, id);
        // Sözleşme 3: tamamlama sürümsüz kabul edilmez — eski pencereden gelen ikinci tık başka dönemi kapatmasın.
        if (body.get("version") == null) throw ReminderRules.field("version",
                "Sürüm eksik — sayfayı yenileyip yeniden deneyin", "The version is missing — refresh the page and try again");
        checkVersion(r, body.get("version"));
        if (!ReminderRules.STATUS_ACTIVE.equals(r.getStatus())) {
            throw new CodedConflictException("REMINDER_ALREADY_DONE", Msg.t("Bu hatırlatma zaten tamamlanmış.",
                    "This reminder is already completed."));
        }
        String note = ReminderRules.note(body.get("note"));
        Instant now = clock.get();
        LocalDate due = ReminderRules.storedDate(r.getDueDate());
        String prev = r.getDueDate();
        ReminderCompletion c = new ReminderCompletion();
        c.setReminderId(r.getId());
        c.setTargetDate(prev);
        c.setDoneAt(ISO.format(now));
        c.setDoneByName(v.name());
        c.setNote(note);
        ReminderCompletion savedC = completions.saveAndFlush(c);
        if (savedC.getId() != null && savedC.getId() > ReminderRules.MAX_COMPLETIONS_KEPT) {
            List<ReminderCompletion> keep = completions.findRecent(r.getId(), PageRequest.of(0, ReminderRules.MAX_COMPLETIONS_KEPT));
            if (keep.size() >= ReminderRules.MAX_COMPLETIONS_KEPT) {
                completions.pruneOlder(r.getId(), keep.get(keep.size() - 1).getId());
            }
        }
        // Anlar karşılaştırılır: bugün henüz gelmemiş dönem (ör. 17:00) eski dönem 10:00'da kapatılınca atlanmaz.
        LocalDate next = due == null ? null : ReminderRules.nextTarget(ReminderRules.storedDate(r.getAnchorDate()) == null
                        ? due : ReminderRules.storedDate(r.getAnchorDate()), r.getRepeatUnit(), r.getRepeatEvery(), due,
                now, r.getDueTime(), sendTime());
        boolean advanced = next != null;
        // Tamamlama "bu hâlâ geçerli" teyididir: yıllık geçerlilik sorusunun çapası bugüne taşınır.
        r.setValidConfirmedAt(ReminderRules.today(now).toString());
        if (advanced) {
            r.setDueDate(next.toString());
            r.setScheduledAt(ISO.format(now));
            r.setDoneNote(note);
            r.setDoneAt(ISO.format(now));
            r.setDoneByName(v.name());
            // Yeni dönemde alt görevler yeniden işaretlenir (kontrol listesi her dönem).
            List<ReminderSubtask> st = subtasks.forReminder(r.getId());
            for (ReminderSubtask s : st) {
                s.setDone(false);
                s.setDoneAt(null);
                s.setDoneByName(null);
            }
            subtasks.saveAll(st);
        } else {
            r.setStatus(ReminderRules.STATUS_DONE);
            r.setDoneAt(ISO.format(now));
            r.setDoneByName(v.name());
            r.setDoneNote(note);
        }
        r.setUpdatedAt(ISO.format(now));
        r.setUpdatedByName(v.name());
        Reminder saved = reminders.saveAndFlush(r);
        return new Completion(detail(v, saved), advanced, advanced ? next.toString() : null, saved, prev);
    }

    @Transactional
    public Map<String, Object> reopen(Viewer v, Long id, Map<String, Object> body) {
        Reminder r = lock(v, id);
        checkVersion(r, body.get("version"));
        if (ReminderRules.STATUS_ACTIVE.equals(r.getStatus())) return detail(v, r);
        Instant now = clock.get();
        r.setStatus(ReminderRules.STATUS_ACTIVE);
        r.setDoneAt(null);
        r.setDoneByName(null);
        r.setDoneNote(null);
        r.setScheduledAt(ISO.format(now));
        r.setUpdatedAt(ISO.format(now));
        r.setUpdatedByName(v.name());
        return detail(v, reminders.saveAndFlush(r));
    }

    /** "Hâlâ geçerli mi?" — keep: teyit bugüne; remove: silinir (dönüş null). */
    @Transactional
    public Map<String, Object> validity(Viewer v, Long id, Object action) {
        Reminder r = lock(v, id);
        String a = action instanceof String s ? s.trim().toLowerCase(Locale.ROOT) : "";
        if ("remove".equals(a)) {
            purge(List.of(r.getId()));
            return null;
        }
        if (!"keep".equals(a)) throw ReminderRules.field("action", "Seçim 'geçerli' ya da 'kaldır' olmalı",
                "The choice must be 'keep' or 'remove'");
        Instant now = clock.get();
        r.setValidConfirmedAt(ReminderRules.today(now).toString());
        r.setUpdatedAt(ISO.format(now));
        r.setUpdatedByName(v.name());
        return detail(v, reminders.saveAndFlush(r));
    }

    /**
     * Yazılacak hatırlatma: erişim önce sahiplik izdüşümüyle (düz okuma, kilitsiz — yetkisiz istek satır kilitlemez), sonra
     * satır kilidi (yönetilen sürümlü varlık yüklenip sonra kilitlenince Hibernate sürüm denetimi
     * {@code OptimisticLockException} → 500 veriyordu; izdüşüm varlık yüklemez), sonra kilitli satırla yeniden denetim (bu
     * arada silindi / taşındı). Kilit çatışması 503 LOCK_CONFLICT, sürüm çatışması 409 — hiçbiri 500 değil.
     */
    private Reminder lock(Viewer v, Long id) {
        probe(v, id);
        return lockProbed(v, id);
    }

    /** Erişimi {@link #probe} ile denetlenmiş hatırlatmanın satırını kilitler (sınırlı bekleme) ve erişimi yeniden denetler. */
    private Reminder lockProbed(Viewer v, Long id) {
        if (em == null) return editable(v, id);
        Reminder r = lockRow(Reminder.class, id);
        if (r == null || !canRead(v, r)) throw notFound();
        if (!canEdit(v, r)) throw forbidden();
        return r;
    }

    /** Hatırlatmanın sahipliği (düz okuma); yoksa null. */
    private Owner ownerOf(Long id) {
        if (id == null) return null;
        if (em == null) return reminders.findById(id).map(Owner::of).orElse(null);
        List<?> o = em.createQuery("SELECT r.ownerType, r.teamId, r.ownerUserId FROM Reminder r WHERE r.id = :id")
                .setParameter("id", id).getResultList();
        if (o.isEmpty()) return null;
        Object[] x = (Object[]) o.get(0);
        return new Owner((String) x[0], (Long) x[1], (Long) x[2]);
    }

    /** Yazma erişimi — kilitsiz: görünmüyorsa 404, yazamıyorsa 403. */
    private Owner probe(Viewer v, Long id) {
        Owner o = ownerOf(id);
        if (o == null || !canRead(v, o)) throw notFound();
        if (!canEdit(v, o)) throw forbidden();
        return o;
    }

    private static void checkVersion(Reminder r, Object raw) {
        if (raw == null) return;
        Long ver = id(raw);
        if (ver == null) throw ReminderRules.field("version", "Sürüm sayı olmalı", "The version must be a number");
        if (!ver.equals(r.getVersion())) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("current_version", r.getVersion());
            extra.put("updated_by_name", r.getUpdatedByName());
            extra.put("updated_at", r.getUpdatedAt());
            throw new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                    "Hatırlatma siz açtıktan sonra başkası tarafından değiştirildi. Son hâli yükleyip yeniden deneyin.",
                    "The reminder was changed by someone else after you opened it. Load the latest version and try again."), extra);
        }
    }

    // ── Görseller ───────────────────────────────────────────────────────────────────────────────

    public record ImageHead(Long reminderId, String contentType, long sizeBytes, String createdAt) { }

    @Transactional
    public Map<String, Object> uploadImage(Viewer v, Long id, byte[] data, String fileName) {
        // Sahip başına bayt sınırı kilitsiz denetlenirse iki eşzamanlı yükleme (farklı hatırlatmalar) sınırı birlikte aşar:
        // erişim önce düz okumayla (yetkisiz istek sahip satırını kilitlemez), sonra SAHİP satırı (takım / kullanıcı), sonra
        // hatırlatma — kilit sırası (sınıf sonundaki "Kilit sırası"), kilitlenme yok. Sahip bu arada değiştiyse (takım
        // taşındı ya da güncelleme takımı değiştirdi) çatışma: görsel daima hatırlatmanın GÜNCEL sahibiyle kalır.
        Owner probed = probe(v, id);
        lockOwnerRow(probed);
        Reminder r = lockProbed(v, id);
        if (!probed.key().equals(ownerKey(r))) {
            throw new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t(
                    "Hatırlatma bu arada başka bir takıma taşındı. Sayfayı yenileyip yeniden deneyin.",
                    "The reminder was moved to another team meanwhile. Refresh the page and try again."));
        }
        TechErrorImageValidator.Checked chk = TechErrorImageValidator.check(data);
        if (images.countFor(r.getId()) >= ReminderRules.MAX_IMAGES) {
            throw new CodedConflictException("REMINDER_IMAGE_LIMIT", Msg.t("Bir hatırlatmaya en çok " + ReminderRules.MAX_IMAGES
                    + " görsel eklenebilir. Gereksiz bir görseli silin.", "A reminder can have at most " + ReminderRules.MAX_IMAGES
                    + " images. Delete an image you don't need."));
        }
        String key = ownerKey(r);
        long cap = ReminderRules.OWNER_USER.equals(r.getOwnerType()) ? ReminderRules.MAX_USER_IMAGE_BYTES : ReminderRules.MAX_TEAM_IMAGE_BYTES;
        if (images.bytesOf(key) + data.length > cap) {
            throw new CodedConflictException("REMINDER_IMAGE_TOTAL_LIMIT", Msg.t("Görsel alanı doldu (en çok " + (cap / (1024 * 1024))
                    + " MB). Eski hatırlatmalardaki gereksiz görselleri silin.", "Image space is full (at most "
                    + (cap / (1024 * 1024)) + " MB). Delete images you don't need from older reminders."));
        }
        Instant now = clock.get();
        ReminderImage im = new ReminderImage();
        im.setReminderId(r.getId());
        im.setOwnerKey(key);
        im.setContentType(chk.contentType());
        im.setWidth(chk.width());
        im.setHeight(chk.height());
        im.setSizeBytes(data.length);
        im.setData(data);
        im.setFileName(cleanFileName(fileName));
        im.setCreatedAt(ISO.format(now));
        im.setCreatedByName(v.name());
        // Hatırlatma satırına dokunulmaz: sürüm ARTMAZ — açık düzenleme penceresi görsel ekledi diye 409 almasın.
        ReminderImage saved = images.saveAndFlush(im);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", saved.getId());
        m.put("file_name", saved.getFileName());
        m.put("content_type", saved.getContentType());
        m.put("size_bytes", saved.getSizeBytes());
        m.put("width", saved.getWidth());
        m.put("height", saved.getHeight());
        m.put("created_at", saved.getCreatedAt());
        m.put("created_by_name", saved.getCreatedByName());
        return m;
    }

    @Transactional
    public void deleteImage(Viewer v, Long id, Long imageId) {
        Reminder r = lock(v, id);
        if (images.deleteOne(imageId, r.getId()) == 0) throw notFound();
    }

    /** Görselin başı (bayt okunmaz) — erişim kuralı hatırlatmanınki; görünmüyorsa 404. */
    @Transactional(readOnly = true)
    public ImageHead imageHead(Viewer v, Long imageId) {
        List<Object[]> h = images.headOf(imageId);
        if (h.isEmpty()) throw notFound();
        Object[] x = h.get(0);
        readable(v, (Long) x[0]);
        return new ImageHead((Long) x[0], (String) x[1], ((Number) x[2]).longValue(), (String) x[3]);
    }

    @Transactional(readOnly = true)
    public byte[] imageData(Long imageId) {
        return images.findData(imageId);
    }

    /** Sahip satırını ({@code teams} ya da {@code app_users}) {@code FOR UPDATE} ile kilitler — varlık yüklemeden. */
    private void lockOwnerRow(Owner o) {
        Long ownerId = o.personal() ? o.userId() : o.teamId();
        if (em == null || ownerId == null) return;
        lockIds(o.personal() ? "SELECT id FROM app_users WHERE id = ? FOR UPDATE" : "SELECT id FROM teams WHERE id = ? FOR UPDATE",
                ownerId);
    }

    static String ownerKey(Reminder r) {
        return ReminderRules.OWNER_USER.equals(r.getOwnerType()) ? "U:" + r.getOwnerUserId() : "T:" + r.getTeamId();
    }

    static String cleanFileName(String raw) {
        if (raw == null) return null;
        String s = ReminderRules.oneLine(raw).trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        return s.isEmpty() ? null : (s.length() > 200 ? s.substring(0, 200) : s);
    }

    // ── Listeler ────────────────────────────────────────────────────────────────────────────────

    @Transactional
    public Map<String, Object> createList(Viewer v, Map<String, Object> body) {
        if (!v.canManage()) throw new SecurityException(Msg.t("Liste oluşturma yetkiniz yok.", "You can't create lists."));
        String owner = body.get("owner_type") instanceof String s ? s.trim().toUpperCase(Locale.ROOT) : "";
        ReminderList l = new ReminderList();
        if (ReminderRules.OWNER_USER.equals(owner) && v.userId() != null) {
            l.setOwnerType(owner);
            l.setOwnerUserId(v.userId());
        } else if (ReminderRules.OWNER_TEAM.equals(owner)) {
            Long teamId = id(body.get("team_id"));
            if (teamId == null || !teamExists(teamId)) throw ReminderRules.field("team_id", "Takım seçin", "Choose a team");
            if (!v.writesTeam(teamId)) throw new SecurityException(Msg.t("Bu takıma liste ekleme yetkiniz yok.",
                    "You can't add lists to this team."));
            l.setOwnerType(owner);
            l.setTeamId(teamId);
        } else {
            throw ReminderRules.field("owner_type", "Liste takıma ya da size ait olmalı", "The list must belong to a team or to you");
        }
        l.setName(ReminderRules.listName(body.get("name"), "name"));
        l.setColor(body.get("color") == null ? "blue" : ReminderRules.color(body.get("color"), "color"));
        ReminderList saved = saveList(l, clock.get());
        Ctx ctx = context(List.of(), List.of(saved));
        return listRow(saved, ctx, v);
    }

    @Transactional
    public Map<String, Object> updateList(Viewer v, Long id, Map<String, Object> body) {
        ReminderList l = editableList(v, id);
        Object ver = body.get("version");
        if (ver != null && !Objects.equals(id(ver), l.getVersion())) {
            throw new CodedConflictException("CONCURRENT_MODIFICATION", Msg.t("Liste siz açtıktan sonra değiştirildi. Yenileyip yeniden deneyin.",
                    "The list was changed after you opened it. Refresh and try again."), Map.of("current_version", l.getVersion()));
        }
        if (body.containsKey("name")) l.setName(ReminderRules.listName(body.get("name"), "name"));
        if (body.containsKey("color")) l.setColor(ReminderRules.color(body.get("color"), "color"));
        ReminderList saved = saveList(l, clock.get());
        return listRow(saved, context(List.of(), List.of(saved)), v);
    }

    /**
     * Liste silinir; hatırlatmaları silinmez, "Listesiz"e düşer. Dönüş: taşınan hatırlatma sayısı. Liste satırı önce
     * KİLİTLENİR (kaydetme de aynı satırı kilitler) — aynı anda listeye atanan hatırlatma silinmiş listeye asılı kalmaz.
     */
    @Transactional
    public int deleteList(Viewer v, Long id) {
        listProbe(v, id);                 // erişim düz okumayla: yetkisiz istek satır kilitlemez
        ReminderList l = lockList(id);
        if (l == null || !canRead(v, l)) throw listNotFound();
        if (!canEdit(v, l)) throw listForbidden();
        // Kilit sırası: liste → listedeki hatırlatmalar (kimlik sırasıyla) — toplu UPDATE satırları tarama sırasıyla kilitler.
        lockIds("SELECT id FROM reminders WHERE list_id = ? ORDER BY id FOR UPDATE", l.getId());
        int moved = reminders.clearList(l.getId());
        lists.delete(l);
        lists.flush();
        return moved;
    }

    /** Liste satırını {@code FOR UPDATE} ile okur (kalıcılık bağlamı yoksa düz okuma); yoksa null. */
    private ReminderList lockList(Long listId) {
        if (listId == null) return null;
        if (em == null) return lists.findById(listId).orElse(null);
        return lockRow(ReminderList.class, listId);
    }

    /** Liste yazma erişimi — kilitsiz izdüşüm: görünmüyorsa 404, yazamıyorsa 403. */
    private void listProbe(Viewer v, Long id) {
        Owner o = listOwnerOf(id);
        if (o == null || !canRead(v, o)) throw listNotFound();
        if (!canEdit(v, o)) throw listForbidden();
    }

    /** Listenin sahipliği (düz okuma, varlık yüklenmez); yoksa null. */
    private Owner listOwnerOf(Long id) {
        if (id == null) return null;
        if (em == null) return lists.findById(id).map(Owner::of).orElse(null);
        List<?> x = em.createQuery("SELECT l.ownerType, l.teamId, l.ownerUserId FROM ReminderList l WHERE l.id = :id")
                .setParameter("id", id).getResultList();
        if (x.isEmpty()) return null;
        Object[] a = (Object[]) x.get(0);
        return new Owner((String) a[0], (Long) a[1], (Long) a[2]);
    }

    /**
     * Hatırlatmanın atanacağı liste: yazan bu listeyi YAZABİLİYORSA satırı kilitlenir (eşzamanlı liste silmesi ya önce biter
     * ya bu kayıt kesinleşene dek bekler); yazamıyorsa kilit alınmaz, null (çağıran alan hatası verir — listenin sahibi
     * hatırlatmanınkini tutmaz).
     */
    private ReminderList lockListForAssign(Viewer v, Long listId) {
        Owner o = listOwnerOf(listId);
        if (o == null || !canEdit(v, o)) return null;
        return lockList(listId);
    }

    private static NoSuchElementException listNotFound() {
        return new NoSuchElementException(Msg.t("Liste bulunamadı.", "The list wasn't found."));
    }

    private static SecurityException listForbidden() {
        return new SecurityException(Msg.t("Bu listeyi değiştirme yetkiniz yok.", "You can't change this list."));
    }

    /*
     * ── Kilit sırası (TEK sıra — her çok-kilitli yol buna uyar) ─────────────────────────────────────────────────────────
     *   1. sahip satırları      : teams / app_users          (TeamAdminService takım taşımada takım satırlarını önce kilitler;
     *                                                          görsel yükleme sahip satırını)
     *   2. liste satırları      : reminder_lists  (kimlik sırasıyla)
     *   3. hatırlatma satırları : reminders       (kimlik sırasıyla)
     *   4. alt satırlar         : reminder_subtasks / reminder_images / reminder_completions / reminder_notices
     * Bir yol bu basamaklardan yalnız bir kısmını alabilir ama SIRAYI bozamaz (ör. güncelleme: liste → hatırlatma → görsel;
     * silme: hatırlatma → alt satırlar; liste silme: liste → listedeki hatırlatmalar; takım taşıma / takım silme / kullanıcı
     * silme: listeler → hatırlatmalar → alt satırlar). Toplu UPDATE / DELETE satırları tarama sırasıyla kilitlediği için
     * birden çok satır önce {@link #lockIds} ile kimlik sırasıyla kilitlenir. Erişim kilitten ÖNCE düz okumayla denetlenir
     * ({@link #probe} / {@link #listProbe}); her bekleme {@link #LOCK_TIMEOUT_MS} ile sınırlı ({@link #bounded}).
     */

    /**
     * Satırı {@code SELECT … FOR UPDATE} ile okur ve tazeler (sınırlı bekleme); yoksa null. JPA kilit istisnaları istemciye
     * 500 olarak gitmesin: kilit bekleme zaman aşımı / kilitlenme → {@code PessimisticLockingFailureException} (503
     * LOCK_CONFLICT), sürüm çatışması → {@code OptimisticLockingFailureException} (409 CONCURRENT_MODIFICATION).
     */
    private <T> T lockRow(Class<T> type, Long id) {
        return bounded(() -> {
            try {
                T row = em.find(type, id, LockModeType.PESSIMISTIC_WRITE);
                if (row != null) em.refresh(row);
                return row;
            } catch (jakarta.persistence.EntityNotFoundException e) {
                return null;
            } catch (jakarta.persistence.PersistenceException e) {
                throw lockFailure(e, type, id);
            }
        });
    }

    /**
     * Sorgunun döndürdüğü satırları kilitler (sınırlı bekleme) ve kimliklerini döndürür; sorgu {@code ORDER BY id FOR
     * UPDATE} ile yazılır — kimlik sırasıyla kilit (bkz. "Kilit sırası").
     */
    private List<Long> lockIds(String sql, Object... params) {
        if (em == null) return List.of();
        return bounded(() -> {
            jakarta.persistence.Query q = em.createNativeQuery(sql);
            for (int i = 0; i < params.length; i++) q.setParameter(i + 1, params[i]);
            try {
                List<Long> out = new ArrayList<>();
                for (Object o : q.getResultList()) if (o instanceof Number n) out.add(n.longValue());
                return out;
            } catch (jakarta.persistence.PersistenceException e) {
                throw lockFailure(e, Reminder.class, null);
            }
        });
    }

    /**
     * Kilit bekleme sınırı: PostgreSQL'de etkin işlem içinde {@code SET LOCAL lock_timeout} {@link #LOCK_TIMEOUT_MS} (55P03
     * → 503 LOCK_CONFLICT; Hibernate PostgreSQL lehçesi sorgu ipucundaki pozitif kilit süresini yok sayar), adım bitince
     * önceki değer geri yüklenir (çağıranın işleminin kalanı — ör. takım taşıma — etkilenmez). H2 / işlem yokken olduğu gibi.
     */
    <T> T bounded(Supplier<T> step) {
        if (em == null || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || !isPostgres()) {
            return step.get();
        }
        String prev;
        try {
            prev = String.valueOf(em.createNativeQuery("SELECT current_setting('lock_timeout')").getSingleResult());
            em.createNativeQuery("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT_MS + "ms'").executeUpdate();
        } catch (jakarta.persistence.PersistenceException e) {
            throw lockFailure(e, Reminder.class, null);
        }
        T out = step.get();
        // Başarısız adımda geri yükleme yok: 55P03 işlemi zaten bozar (geri alınır).
        em.createNativeQuery("SELECT set_config('lock_timeout', ?, true)").setParameter(1, prev).getSingleResult();
        return out;
    }

    private boolean isPostgres() {
        Boolean p = postgres;
        if (p != null) return p;
        try {
            String product = em.unwrap(org.hibernate.Session.class)
                    .doReturningWork(c -> c.getMetaData().getDatabaseProductName());
            p = product != null && product.toLowerCase(Locale.ROOT).contains("postgres");
            postgres = p;
            return p;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** JPA kilit / sürüm istisnasını Spring karşılığına çevirir (503 LOCK_CONFLICT / 409); başkası olduğu gibi döner. */
    static RuntimeException lockFailure(jakarta.persistence.PersistenceException e, Class<?> type, Object id) {
        if (e instanceof jakarta.persistence.OptimisticLockException) {
            return new org.springframework.orm.ObjectOptimisticLockingFailureException(type, id, e);
        }
        if (e instanceof jakarta.persistence.PessimisticLockException || e instanceof jakarta.persistence.LockTimeoutException) {
            return new org.springframework.dao.PessimisticLockingFailureException(String.valueOf(e.getMessage()), e);
        }
        Throwable c = e;
        for (int guard = 0; c != null && guard < com.sitemonitor.util.CauseChain.MAX_DEPTH; guard++, c = c.getCause()) {
            if (c instanceof org.hibernate.exception.LockAcquisitionException
                    || c instanceof org.hibernate.PessimisticLockException
                    || c instanceof org.hibernate.exception.LockTimeoutException) {
                return new org.springframework.dao.PessimisticLockingFailureException(String.valueOf(e.getMessage()), e);
            }
            if (c instanceof org.hibernate.StaleStateException) {
                return new org.springframework.orm.ObjectOptimisticLockingFailureException(type, id, e);
            }
        }
        return e;
    }

    private ReminderList editableList(Viewer v, Long id) {
        ReminderList l = id == null ? null : lists.findById(id).orElse(null);
        if (l == null || !canRead(v, l)) throw listNotFound();
        if (!canEdit(v, l)) throw listForbidden();
        return l;
    }

    // ── Takım üyeleri (sorumlu seçici) ──────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> teamMembers(Viewer v, Long teamId) {
        if (teamId == null || !teamExists(teamId) || !v.readsTeam(teamId)) {
            throw new NoSuchElementException(Msg.t("Takım bulunamadı.", "The team wasn't found."));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] x : users.findTeamMemberDirectoryRows(teamId)) {
            if (!Boolean.TRUE.equals(x[13])) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", x[0]);
            String dn = x[2] instanceof String s && !s.isBlank() ? s : (String) x[1];
            m.put("name", dn);
            m.put("active", true);
            out.add(m);
        }
        out.sort((a, b) -> String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name"))));
        return out;
    }

    boolean isMember(Long userId, Long teamId) {
        for (Object[] x : users.findPrimaryTeamsOf(List.of(userId))) if (teamId.equals(x[1])) return true;
        for (Object[] x : users.findTeamPairsOf(List.of(userId))) if (teamId.equals(x[1])) return true;
        return false;
    }

    boolean isActiveMember(Long userId, Long teamId) {
        List<Object[]> p = users.findOnCallReminderRows(List.of(userId));
        if (p.isEmpty() || !Boolean.TRUE.equals(p.get(0)[4])) return false;
        return isMember(userId, teamId);
    }

    private boolean teamExists(Long teamId) {
        return teams.findById(teamId).filter(t -> !Boolean.FALSE.equals(t.getActive())).isPresent();
    }

    // ── Gelen kutusu ────────────────────────────────────────────────────────────────────────────

    /** Kişiye düşen, 7 gün içinde biten ya da geciken etkin hatırlatmalar (en çok {@code limit}). */
    @Transactional(readOnly = true)
    public List<Reminder> dueForPerson(Long userId, Collection<Long> memberTeams, Instant now, int limit) {
        if (userId == null) return List.of();
        List<Long> t = memberTeams == null || memberTeams.isEmpty() ? List.of(-1L) : new ArrayList<>(memberTeams);
        String to = ReminderRules.today(now).plusDays(ReminderRules.SOON_DAYS).toString();
        return reminders.findDueForPerson(userId, t, to, PageRequest.of(0, Math.max(1, limit)));
    }

    // ── Yaşam döngüsü ───────────────────────────────────────────────────────────────────────────

    /** Takım silme / taşıma etkisi (bilgi). */
    public Map<String, Object> impact(Long teamId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reminders", reminders.countForTeam(teamId));
        m.put("lists", lists.countForTeam(teamId));
        return m;
    }

    /** Takım taşıma: hatırlatmalar + listeler hedef takıma; aynı ada sahip liste varsa yine taşınır (adın sonuna takım). */
    @Transactional
    public Map<String, Object> moveTeam(Long from, Long to) {
        // Kilit sırası: çağıran (TeamAdminService) takım satırlarını kilitledi → iki takımın listeleri → taşınan
        // hatırlatmalar (kimlik sırasıyla) → görseller. Liste silme / listeye atama (liste → hatırlatma) ile ters sıra yok.
        lockIds("SELECT id FROM reminder_lists WHERE owner_type = 'TEAM' AND (team_id = ? OR team_id = ?) ORDER BY id FOR UPDATE",
                from, to);
        lockIds("SELECT id FROM reminders WHERE owner_type = 'TEAM' AND team_id = ? ORDER BY id FOR UPDATE", from);
        List<Long> ids = reminders.idsOfTeam(from);
        int moved = reminders.moveTeam(from, to);
        if (!ids.isEmpty()) for (List<Long> part : chunks(ids)) images.setOwnerKey(part, "T:" + to);
        // Sorumlu hedef takımın üyesi değilse sorumluluk boşalır (hatırlatma takıma düşer) — üye olmayan kişi sorumlu kalmaz.
        int responsibleCleared = 0;
        for (List<Long> part : chunks(ids)) {
            for (Long uid : reminders.responsiblesOf(part)) {
                if (!isMember(uid, to)) responsibleCleared += reminders.clearResponsibleIn(part, uid);
            }
        }
        // Hedefte aynı adlı liste varsa taşınan liste yeniden adlandırılır — yeni ad da TEKİL olmalı (hedefin adları, taşınan
        // ve adı değişmeyen listeler, bu döngüde verilen adlar); sütun sınırında kesilen ad bile çakışmaz.
        Set<String> targetNames = new HashSet<>();
        for (ReminderList l : lists.listsOfTeam(to)) targetNames.add(l.getName().toLowerCase(Locale.ROOT));
        List<ReminderList> moving = lists.listsOfTeam(from);
        Set<String> taken = new HashSet<>(targetNames);
        for (ReminderList l : moving) {
            String lc = l.getName().toLowerCase(Locale.ROOT);
            if (!targetNames.contains(lc)) taken.add(lc);
        }
        for (ReminderList l : moving) {
            if (targetNames.contains(l.getName().toLowerCase(Locale.ROOT))) {
                String n = renamedListName(l.getName(), from, taken);
                taken.add(n.toLowerCase(Locale.ROOT));
                l.setName(n);
                lists.save(l);
            }
        }
        int listsMoved = lists.moveTeam(from, to);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reminders", moved);
        m.put("lists", listsMoved);
        m.put("responsible_cleared", responsibleCleared);
        return m;
    }

    /**
     * Taşınan listenin tekil yeni adı: {@code "<ad> (<eski takım>)"}, doluysa {@code "<ad> (<eski takım>-2)"}, … —
     * {@value ReminderRules#MAX_LIST_NAME} karakteri aşmaz (önce ad kesilir, ek korunur; vekil çift bölünmez). Deneme sınırlı.
     */
    static String renamedListName(String name, Long from, Set<String> taken) {
        String base = name == null ? "" : name.trim();
        String candidate = null;
        int max = ReminderRules.MAX_LISTS * 4 + 4;
        for (int n = 1; n <= max; n++) {
            String suffix = n == 1 ? " (" + from + ")" : " (" + from + "-" + n + ")";
            int room = Math.max(0, ReminderRules.MAX_LIST_NAME - suffix.length());
            String b = base;
            if (b.length() > room) {
                int cut = room;
                if (cut > 0 && Character.isHighSurrogate(b.charAt(cut - 1))) cut--;
                b = b.substring(0, cut).stripTrailing();
            }
            candidate = b + suffix;
            if (!taken.contains(candidate.toLowerCase(Locale.ROOT))) return candidate;
        }
        return candidate;
    }

    @Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager txm;

    /** Takım silindiğinde: hatırlatmalar ve listeler silinir — silme onaylandıktan SONRA kendi işleminde. */
    public void deleteForTeam(Long teamId) {
        if (teamId == null) return;
        afterCommitOwn(() -> {
            // Kilit sırası: listeler → hatırlatmalar (kimlik sırasıyla) → alt satırlar.
            lockIds("SELECT id FROM reminder_lists WHERE owner_type = 'TEAM' AND team_id = ? ORDER BY id FOR UPDATE", teamId);
            lockIds("SELECT id FROM reminders WHERE owner_type = 'TEAM' AND team_id = ? ORDER BY id FOR UPDATE", teamId);
            purge(reminders.idsOfTeam(teamId));
            lists.deleteForTeam(teamId);
        }, "Hatırlatmalar takımla silinemedi (takım " + teamId + ") — yetim saklama kuralı temizler");
    }

    /** Kullanıcı silindiğinde: kişisel hatırlatmaları + listeleri silinir, sorumlu olduğu takım hatırlatmalarında sorumlu boşalır. */
    public void deleteUser(Long userId) {
        if (userId == null) return;
        afterCommitOwn(() -> {
            // Kilit sırası: kişisel listeler → kişisel + sorumlu olduğu hatırlatmalar (kimlik sırasıyla) → alt satırlar.
            lockIds("SELECT id FROM reminder_lists WHERE owner_type = 'USER' AND owner_user_id = ? ORDER BY id FOR UPDATE", userId);
            lockIds("SELECT id FROM reminders WHERE (owner_type = 'USER' AND owner_user_id = ?) OR responsible_user_id = ?"
                    + " ORDER BY id FOR UPDATE", userId, userId);
            purge(reminders.idsOfPersonal(userId));
            lists.deleteForUser(userId);
            reminders.clearResponsible(userId);
        }, "Kişisel hatırlatmalar kullanıcıyla silinemedi (kullanıcı " + userId + ") — yetim saklama kuralı temizler");
    }

    /**
     * Çağıranın işleminden bağımsız temizlik (nöbet rutini deseni): etkin işlem varsa onaylandıktan SONRA kendi işleminde
     * ({@code REQUIRES_NEW}), yoksa hemen. Hata yalnız WARN — takım / kullanıcı silmesini geri aldırmaz.
     */
    private void afterCommitOwn(Runnable work, String failure) {
        Runnable run = () -> {
            try {
                if (txm == null) {
                    work.run();
                } else {
                    org.springframework.transaction.support.TransactionTemplate own =
                            new org.springframework.transaction.support.TransactionTemplate(txm);
                    own.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    own.executeWithoutResult(st -> work.run());
                }
            } catch (RuntimeException e) {
                log.warn("{}: {}", failure, e.getClass().getSimpleName());
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            run.run();
                        }
                    });
        } else {
            run.run();
        }
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────────────────────────

    static Long id(Object raw) {
        if (raw instanceof Integer i) return i.longValue();
        if (raw instanceof Long l) return l;
        if (raw instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return n.longValue();
        if (raw instanceof String s && s.trim().matches("\\d{1,18}")) return Long.parseLong(s.trim());
        return null;
    }

    static <T> List<List<T>> chunks(Collection<T> in) {
        List<List<T>> out = new ArrayList<>();
        List<T> cur = new ArrayList<>(Math.min(CHUNK, in.size()));
        for (T t : new LinkedHashSet<>(in)) {
            cur.add(t);
            if (cur.size() == CHUNK) {
                out.add(cur);
                cur = new ArrayList<>(CHUNK);
            }
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }

    /** Alan hatası kolaylığı (denetleyici). */
    static FieldValidationException field(String name, String tr, String en) {
        return ReminderRules.field(name, tr, en);
    }

    static Logger log() {
        return log;
    }
}
