package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushRecipientResolver;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Actor;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Perms;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Responsible;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.CommentRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.InboxRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.ItemNote;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.PersonHit;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.DayRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Nöbet rutini "Kişiye bildir" (2026-12-02): sorunu / görev notunu / gün notunu seçilen kişilere iletme (Z1), "Gördüm" ve
 * gelen kutusu (Z3), sorun sorumlusu (Z4), yanıtlar (Z5), çözüldü bildirimi (Z6), seçici seçenekleri (Z2 / Z7) ve takım dışı
 * kişi araması (Z8).
 *
 * <p>Gönderim modeli: istek İŞLEMDE gönderim + alıcı satırlarını yazar (kanal ön kararı satırda — atlanan kanalın nedeni);
 * işlem bittikten sonra iş tetiklenir ({@link OnCallRoutineService#kickNotices()}) ve {@link OnCallRoutineShareSender} satır
 * başına iddia → gönder → sonuç yazar. İstek hiçbir zaman e-posta / push beklemez. Gönderen sunucuda çıkarılır, pasif /
 * silinmiş kişi düşer ve yanıtta nedeniyle döner; yetki denetimi denetleyicidedir (çalışma yetkisi: genel yönetici, takım
 * yöneticisi, üye — paylaşım / 7/24 asla).
 */
@Slf4j
@Component
public class OnCallRoutineShareService {

    static final int INBOX_LIMIT = 100;
    static final Duration INBOX_WINDOW = Duration.ofDays(30);
    static final int PRIOR_LIMIT = 50;
    static final int SEARCH_MIN = 2;
    static final int SEARCH_MAX_CHARS = 100;

    private final OnCallRoutineShareStore shares;
    private final OnCallRoutineStore store;
    private final OnCallRoutineService svc;
    private final AppUserRepository users;
    private final TeamRepository teams;
    private final TransactionTemplate tx;

    @Autowired(required = false) UserPushService push;
    @Autowired(required = false) EmailNotificationService email;
    @Autowired(required = false) SystemMaintenanceService systemMaintenance;

    public OnCallRoutineShareService(OnCallRoutineShareStore shares, OnCallRoutineStore store, OnCallRoutineService svc,
                                     AppUserRepository users, TeamRepository teams, PlatformTransactionManager txm) {
        this.shares = shares;
        this.store = store;
        this.svc = svc;
        this.users = users;
        this.teams = teams;
        this.tx = new TransactionTemplate(txm);
    }

    Instant now() {
        return svc.now();
    }

    String stamp() {
        return OnCallRoutineStore.ts(now());
    }

    boolean muted() {
        try {
            return systemMaintenance != null && systemMaintenance.notificationsMuted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Saatlik sınır aşıldı: kalan saniye ile (denetleyici 429 döner; hiçbir şey yazılmadı). */
    public static final class RateLimitedException extends RuntimeException {
        private final long retryAfterSeconds;

        public RateLimitedException(long retryAfterSeconds) {
            super("share rate limited");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z1 — elle bildirim
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * İstek: kaynak (PROBLEM + {@code problemId} | ITEM_NOTE + {@code itemId} (+ {@code day}) | DAY_NOTE + {@code day}),
     * alıcılar (iç kimlik; denetleyici opak kimliği çözer — çözülemeyenler {@code unresolved} sayısıdır), mesaj (≤ 500).
     */
    public record ShareRequest(String source, Long problemId, Long itemId, String day, List<Long> userIds, int unresolved,
                               String message) {
        public ShareRequest {
            userIds = userIds == null ? List.of() : userIds;
        }
    }

    /** Kaynağın çözülmüş hâli (gönderim satırının anlık görüntüsü). */
    record Source(String kind, Long problemId, Long itemId, String taskId, String day, String title, String severity,
                  String excerpt) { }

    /** Alıcı kararı: atlandıysa {@code skip} dolu (satır yazılmaz); değilse kanal ön kararları. */
    record Decision(Long userId, String name, boolean external, String skip, String mailState, String mailReason,
                    String pushState, String pushReason) {
        boolean recipient() {
            return skip == null;
        }
    }

    /** Kilit altındaki kararın sonucu: yazılan gönderim (yoksa null) + kilit altında "yakın zamanda bildirildi" bulunanlar. */
    record Locked(Long shareId, Set<Long> recent) { }

    public Map<String, Object> share(TeamCtx c, ShareRequest req, Actor a) {
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        String message = message(req.message());
        Source src = source(c, req);
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Long id : req.userIds()) if (id != null && id > 0) ids.add(id);
        int unresolved = Math.max(0, req.unresolved());
        if (ids.isEmpty() && unresolved == 0) throw OnCallRoutineErrors.shareNoRecipient();
        if (ids.size() + unresolved > OnCallRoutineCodes.MAX_SHARE_RECIPIENTS) throw OnCallRoutineErrors.shareTooMany();
        Instant now = now();
        rateLimit(a, now);

        Map<Long, AppUser> found = loadUsers(ids);
        Set<Long> members = memberIds(c.teamId());
        Set<Long> recent = shares.recentlyNotified(src.kind(), src.problemId(), src.itemId(), c.teamId(), src.day(), ids,
                OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.SHARE_REPEAT)));
        boolean pushOn = pushAvailable();
        List<Decision> decisions = new ArrayList<>();
        for (Long id : ids) {
            AppUser u = found.get(id);
            if (u == null) {
                decisions.add(skipped(id, null, false, "NOT_FOUND"));
                continue;
            }
            String name = nameOf(u);
            boolean external = members == null ? false : !members.contains(id);
            if (id.equals(a.id())) decisions.add(skipped(id, name, external, "SELF"));
            else if (!Boolean.TRUE.equals(u.getActive())) decisions.add(skipped(id, name, external, "INACTIVE"));
            else if (recent.contains(id)) decisions.add(skipped(id, name, external, "RECENTLY_NOTIFIED"));
            else decisions.add(channels(u, name, external, now, pushOn, false));
        }
        for (int i = 0; i < unresolved; i++) decisions.add(skipped(null, null, false, "NOT_FOUND"));

        List<Decision> candidates = decisions.stream().filter(Decision::recipient).toList();
        Long shareId = null;
        Set<Long> recentUnderLock = Set.of();
        if (!candidates.isEmpty()) {
            String at = OnCallRoutineStore.ts(now);
            String since = OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.SHARE_REPEAT));
            Locked locked = tx.execute(st -> {
                // Takım satırı kilidi (sıra: takım → …): iki sekme / iki pod aynı anda gönderirse saatlik sınır ve "10 dk içinde
                // bildirildi" denetimi kilit altında, INSERT ile AYNI işlemde yeniden yapılır — çift bildirim / sınır aşımı yok.
                OnCallRoutineStore.TeamLock row = store.lockTeamState(c.teamId());
                if (row == null) throw OnCallRoutineErrors.notConfigured();
                if (row.deleted()) throw OnCallRoutineErrors.routineDeleted();
                rateLimit(a, now);
                Set<Long> again = shares.recentlyNotified(src.kind(), src.problemId(), src.itemId(), c.teamId(), src.day(),
                        candidates.stream().map(Decision::userId).toList(), since);
                List<Decision> send = candidates.stream().filter(d -> !again.contains(d.userId())).toList();
                if (send.isEmpty()) return new Locked(null, again);
                Long sid = shares.insertShare(c.teamId(), OnCallRoutineCodes.SHARE, src.kind(), src.problemId(), src.itemId(),
                        src.taskId(), src.day(), src.title(), src.severity(), src.excerpt(), message, null, null, a.id(), a.name(), at);
                for (Decision d : send) {
                    shares.insertRecipient(sid, c.teamId(), OnCallRoutineCodes.SHARE, src.problemId(), d.userId(), d.name(),
                            d.external(), d.mailState(), d.mailReason(), null, d.pushState(), d.pushReason(), at);
                }
                Map<String, Object> det = new LinkedHashMap<>();
                det.put("source", src.kind());
                det.put("recipients", send.size());
                long ext = send.stream().filter(Decision::external).count();
                if (ext > 0) det.put("external", ext);
                if (src.title() != null) det.put("title", src.title());
                svc.event(c.teamId(), src.day(), OnCallRoutineCodes.EV_SHARE, src.taskId(), src.problemId(), a, at, det);
                return new Locked(sid, again);
            });
            if (locked != null) {
                shareId = locked.shareId();
                recentUnderLock = locked.recent();
            }
            if (shareId != null) svc.kickNotices();
        }
        if (!recentUnderLock.isEmpty()) {
            List<Decision> fixed = new ArrayList<>();
            for (Decision d : decisions) {
                fixed.add(d.recipient() && recentUnderLock.contains(d.userId())
                        ? skipped(d.userId(), d.name(), d.external(), "RECENTLY_NOTIFIED") : d);
            }
            decisions = fixed;
        }
        List<Decision> to = decisions.stream().filter(Decision::recipient).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("share_id", shareId);
        out.put("source", src.kind());
        out.put("sent", to.size());
        out.put("skipped", decisions.size() - to.size());
        List<Map<String, Object>> list = new ArrayList<>();
        for (Decision d : decisions) list.add(decisionWire(d));
        out.put("recipients", list);
        return out;
    }

    static String message(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) {
            throw OnCallRoutineErrors.field("message", "Mesaj metin olmalı.", "The message must be text.");
        }
        String t = s.strip();
        if (t.isEmpty()) return null;
        if (t.length() > OnCallRoutineCodes.SHARE_MESSAGE_MAX) {
            throw OnCallRoutineErrors.field("message",
                    "Mesaj en çok " + OnCallRoutineCodes.SHARE_MESSAGE_MAX + " karakter olabilir (şu an " + t.length() + ").",
                    "The message can be at most " + OnCallRoutineCodes.SHARE_MESSAGE_MAX + " characters (now " + t.length() + ").");
        }
        return t;
    }

    Source source(TeamCtx c, ShareRequest req) {
        String kind = req.source() == null ? OnCallRoutineCodes.SRC_PROBLEM : req.source();
        switch (kind) {
            case OnCallRoutineCodes.SRC_PROBLEM -> {
                ProblemRow pr = req.problemId() == null ? null : store.problem(req.problemId());
                if (pr == null || !Objects.equals(pr.teamId(), c.teamId())) throw OnCallRoutineErrors.shareSourceNotFound();
                return new Source(kind, pr.id(), pr.itemId(), pr.taskId(), pr.day(), pr.taskTitle(), pr.severity(), pr.note());
            }
            case OnCallRoutineCodes.SRC_ITEM_NOTE -> {
                ItemNote n = shares.itemNote(req.itemId());
                if (n == null || !Objects.equals(n.teamId(), c.teamId()) || n.note() == null || n.note().isBlank()) {
                    throw OnCallRoutineErrors.shareSourceNotFound();
                }
                String day = validDay(req.day()) ? req.day() : n.dueDay();
                return new Source(kind, null, n.id(), n.taskId(), day, n.title(), null, n.note());
            }
            case OnCallRoutineCodes.SRC_DAY_NOTE -> {
                if (!validDay(req.day())) {
                    throw OnCallRoutineErrors.field("day", "Gün YYYY-AA-GG biçiminde olmalı.", "The day must be YYYY-MM-DD.");
                }
                DayRow d = store.day(c.teamId(), req.day());
                if (d == null || d.note() == null || d.note().isBlank()) throw OnCallRoutineErrors.shareSourceNotFound();
                return new Source(kind, null, null, null, req.day(), null, null, d.note());
            }
            default -> throw OnCallRoutineErrors.field("source", "Kaynak PROBLEM, ITEM_NOTE ya da DAY_NOTE olmalı.",
                    "The source must be PROBLEM, ITEM_NOTE or DAY_NOTE.");
        }
    }

    static boolean validDay(String d) {
        if (d == null || d.length() != 10) return false;
        try {
            LocalDate.parse(d);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Küme geneli saatlik sınır (gönderim satırlarından sayılır — pod belleği değil). */
    void rateLimit(Actor a, Instant now) {
        if (a == null || a.id() == null) return;
        Instant since = now.minus(Duration.ofHours(1));
        List<String> stamps = shares.shareStampsSince(a.id(), OnCallRoutineStore.ts(since), OnCallRoutineCodes.SHARES_PER_HOUR + 1);
        if (stamps.size() < OnCallRoutineCodes.SHARES_PER_HOUR) return;
        long retry = 60;
        try {
            Instant oldest = Instant.parse(stamps.get(0) + "Z");
            retry = Math.max(1, Duration.between(now, oldest.plus(Duration.ofHours(1))).getSeconds() + 1);
        } catch (RuntimeException ignored) {
            // damga okunamazsa bir dakika
        }
        throw new RateLimitedException(retry);
    }

    private static Decision skipped(Long id, String name, boolean external, String reason) {
        return new Decision(id, name, external, reason, null, null, null, null);
    }

    /**
     * Kanal ön kararı (satırda saklanır): e-posta adresi yoksa / servis yoksa SKIPPED; push kapalı / kişi kapatmış / kişisel
     * tercih (seviye, erteleme) / kullanıcı adı yoksa SKIPPED; {@code mutedNotice} (bakım) → iki kanal SKIPPED MAINTENANCE.
     */
    Decision channels(AppUser u, String name, boolean external, Instant now, boolean pushOn, boolean mutedNotice) {
        String mailState = OnCallRoutineShareStore.C_PENDING, mailReason = null;
        String pushState = OnCallRoutineShareStore.C_PENDING, pushReason = null;
        if (mutedNotice) {
            return new Decision(u.getId(), name, external, null, OnCallRoutineShareStore.C_SKIPPED, "MAINTENANCE",
                    OnCallRoutineShareStore.C_SKIPPED, "MAINTENANCE");
        }
        if (email == null) {
            mailState = OnCallRoutineShareStore.C_SKIPPED;
            mailReason = "MAIL_UNAVAILABLE";
        } else if (!emailUsable(u.getEmail())) {
            mailState = OnCallRoutineShareStore.C_SKIPPED;
            mailReason = "NO_EMAIL";
        }
        if (!pushOn) {
            pushState = OnCallRoutineShareStore.C_SKIPPED;
            pushReason = "PUSH_OFF";
        } else if (u.getUsername() == null || u.getUsername().isBlank()) {
            pushState = OnCallRoutineShareStore.C_SKIPPED;
            pushReason = "NO_USERNAME";
        } else if (Boolean.TRUE.equals(u.getPushOptOut())) {
            pushState = OnCallRoutineShareStore.C_SKIPPED;
            pushReason = "OPTED_OUT";
        } else {
            String skip = null;
            try {
                skip = UserPushRecipientResolver.preferenceSkip(u, "WARNING", null, now);
            } catch (RuntimeException e) {
                log.debug("Push tercihi okunamadı (gönderim denenir): {}", e.toString());
            }
            if (skip != null) {
                pushState = OnCallRoutineShareStore.C_SKIPPED;
                pushReason = "PREFERENCE";
            }
        }
        return new Decision(u.getId(), name, external, null, mailState, mailReason, pushState, pushReason);
    }

    static boolean emailUsable(String e) {
        if (e == null) return false;
        String t = e.trim();
        int at = t.indexOf('@');
        if (at <= 0 || at != t.lastIndexOf('@') || at == t.length() - 1 || t.length() > 254) return false;
        for (int i = 0; i < t.length(); i++) if (Character.isWhitespace(t.charAt(i))) return false;
        return true;
    }

    boolean pushAvailable() {
        try {
            return push != null && push.enabled();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static Map<String, Object> decisionWire(Decision d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user_id", d.userId());
        m.put("name", d.name());
        m.put("external", d.external());
        m.put("skipped", d.skip());
        if (d.recipient()) {
            m.put("mail", OnCallRoutineShareStore.C_PENDING.equals(d.mailState()) ? "queued" : "skipped");
            m.put("mail_reason", d.mailReason());
            m.put("push", OnCallRoutineShareStore.C_PENDING.equals(d.pushState()) ? "queued" : "skipped");
            m.put("push_reason", d.pushReason());
        } else {
            m.put("mail", "skipped");
            m.put("mail_reason", d.skip());
            m.put("push", "skipped");
            m.put("push_reason", d.skip());
        }
        return m;
    }

    /** Dar kişi okuması (fotoğraf ve takım koleksiyonu yüklenmez) — {@link OnCallRoutineShareUsers}. */
    Map<Long, AppUser> loadUsers(Collection<Long> ids) {
        return OnCallRoutineShareUsers.load(users, ids);
    }

    /** Takımın etkin üyeleri (birincil + çoklu üyelik). Okunamazsa null (kimse "takım dışı" sayılmaz). */
    Set<Long> memberIds(Long teamId) {
        try {
            Set<Long> out = new HashSet<>();
            for (Object[] r : users.findActiveMemberRowsOfTeams(List.of(teamId))) {
                if (r != null && r[0] instanceof Number id) out.add(id.longValue());
            }
            return out;
        } catch (RuntimeException e) {
            log.debug("Takım üyeleri okunamadı (takım dışı işareti konmaz): {}", e.toString());
            return null;
        }
    }

    static String nameOf(AppUser u) {
        return OnCallRoutineService.displayNameOf(u.getUsername(), u.getDisplayName(), u.getFirstName(), u.getLastName());
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z2 / Z7 — seçici seçenekleri
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public Map<String, Object> options(TeamCtx c, Long me, String taskId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> people = svc.people(c.teamId(), me);
        Set<Long> memberSet = new HashSet<>();
        for (Map<String, Object> p : people) if (p.get("user_id") instanceof Long id) memberSet.add(id);
        out.put("people", people);
        Map<String, Object> oncall = null;
        try {
            Responsible r = svc.responsible(c, svc.today());
            if (r != null && r.userId() != null && r.active()) {
                oncall = new LinkedHashMap<>();
                oncall.put("user_id", r.userId());
                oncall.put("name", r.name());
                oncall.put("external", !memberSet.contains(r.userId()));
                oncall.put("is_me", r.userId().equals(me));
            }
        } catch (RuntimeException e) {
            log.debug("Nöbetçi okunamadı (seçicide çip gösterilmez): {}", e.toString());
        }
        out.put("oncall", oncall);
        List<Map<String, Object>> managers = new ArrayList<>();
        Team t = teams.findById(c.teamId()).orElse(null);
        if (t != null) {
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            if (t.getLeaderId() != null) ids.add(t.getLeaderId());
            if (t.getManagerId() != null) ids.add(t.getManagerId());
            Map<Long, AppUser> mu = loadUsers(ids);
            for (Long id : ids) {
                AppUser u = mu.get(id);
                if (u == null || !Boolean.TRUE.equals(u.getActive())) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("user_id", id);
                m.put("name", nameOf(u));
                m.put("role", id.equals(t.getLeaderId()) ? "LEADER" : "MANAGER");
                m.put("external", !memberSet.contains(id));
                m.put("is_me", id.equals(me));
                managers.add(m);
            }
        }
        out.put("managers", managers);
        List<Map<String, Object>> contacts = new ArrayList<>();
        OnCallRoutineTemplate.Located loc = taskId == null ? null : c.template().find(taskId);
        if (loc != null && !loc.task().contactUserIds().isEmpty()) {
            Map<Long, AppUser> cu = loadUsers(loc.task().contactUserIds());
            for (Long id : loc.task().contactUserIds()) {
                AppUser u = cu.get(id);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("user_id", u == null ? null : id);
                m.put("name", u == null ? null : nameOf(u));
                m.put("active", u != null && Boolean.TRUE.equals(u.getActive()));
                m.put("deleted", u == null);
                m.put("external", u != null && !memberSet.contains(id));
                m.put("is_me", id.equals(me));
                contacts.add(m);
            }
        }
        out.put("contacts", contacts);
        out.put("message_templates", c.settings().messageTemplates());
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("max_recipients", OnCallRoutineCodes.MAX_SHARE_RECIPIENTS);
        limits.put("message_max", OnCallRoutineCodes.SHARE_MESSAGE_MAX);
        limits.put("per_hour", OnCallRoutineCodes.SHARES_PER_HOUR);
        limits.put("repeat_minutes", OnCallRoutineCodes.SHARE_REPEAT.toMinutes());
        out.put("limits", limits);
        Integer used = null;
        try {
            used = shares.sharesSince(me, OnCallRoutineStore.ts(now().minus(Duration.ofHours(1))));
        } catch (RuntimeException e) {
            log.debug("Saatlik bildirim sayısı okunamadı: {}", e.toString());
        }
        out.put("sent_last_hour", used);
        out.put("push_enabled", pushAvailable());
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z8 — takım dışı kişi araması
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public Map<String, Object> search(String q, Long me) {
        String t = q == null ? "" : q.strip();
        if (t.length() > SEARCH_MAX_CHARS) {
            throw OnCallRoutineErrors.field("q", "Arama en çok " + SEARCH_MAX_CHARS + " karakter olabilir.",
                    "The search can be at most " + SEARCH_MAX_CHARS + " characters.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        out.put("items", items);
        out.put("truncated", false);
        if (t.length() < SEARCH_MIN) return out;
        List<PersonHit> hits = shares.searchActiveUsers(t, OnCallRoutineCodes.SHARE_SEARCH_MAX + 2);
        Set<Long> teamIds = new HashSet<>();
        for (PersonHit h : hits) if (h.teamId() != null) teamIds.add(h.teamId());
        Map<Long, String> teamNames = new HashMap<>();
        if (!teamIds.isEmpty()) {
            for (Team tm : teams.findAllById(teamIds)) teamNames.put(tm.getId(), tm.getName());
        }
        int n = 0;
        for (PersonHit h : hits) {
            if (h.id() == null || h.id().equals(me)) continue;
            if (n >= OnCallRoutineCodes.SHARE_SEARCH_MAX) {
                out.put("truncated", true);
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("user_id", h.id());
            m.put("name", OnCallRoutineService.displayNameOf(h.username(), h.displayName(), h.firstName(), h.lastName()));
            m.put("team_name", h.teamId() == null ? null : teamNames.get(h.teamId()));
            items.add(m);
            n++;
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z3 — gördüm + gelen kutusu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    public int markSeen(Long me, Collection<Long> recipientIds, Long problemId) {
        if (me == null) return 0;
        String at = stamp();
        int n = 0;
        if (recipientIds != null && !recipientIds.isEmpty()) {
            List<Long> ids = recipientIds.stream().filter(Objects::nonNull).distinct().limit(500).toList();
            n += shares.markSeen(me, ids, at);
        }
        if (problemId != null) n += shares.markSeenForProblem(me, problemId, at);
        return n;
    }

    public int countUnseen(Long me) {
        return shares.countUnseen(me, OnCallRoutineStore.ts(now().minus(INBOX_WINDOW)));
    }

    public Map<String, Object> inbox(Long me, boolean unseenOnly) {
        List<InboxRow> rows = shares.inbox(me, unseenOnly, OnCallRoutineStore.ts(now().minus(INBOX_WINDOW)), INBOX_LIMIT + 1);
        boolean truncated = rows.size() > INBOX_LIMIT;
        if (truncated) rows = rows.subList(0, INBOX_LIMIT);
        Set<Long> teamIds = new HashSet<>();
        for (InboxRow r : rows) if (r.teamId() != null) teamIds.add(r.teamId());
        Map<Long, String> names = new HashMap<>();
        if (!teamIds.isEmpty()) for (Team t : teams.findAllById(teamIds)) names.put(t.getId(), t.getName());
        List<Map<String, Object>> items = new ArrayList<>();
        for (InboxRow r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("kind", r.kind());
            m.put("source", r.sourceKind());
            m.put("team_id", r.teamId());
            m.put("team_name", names.get(r.teamId()));
            m.put("problem_id", r.problemId());
            m.put("task_id", r.taskId());
            m.put("day", r.day());
            m.put("title", r.title());
            m.put("severity", r.severity());
            m.put("excerpt", r.excerpt());
            m.put("message", r.message());
            m.put("sender_name", r.senderName());
            m.put("external", r.external());
            m.put("seen_at", OnCallRoutineWire.z(r.seenAt()));
            m.put("created_at", OnCallRoutineWire.z(r.createdAt()));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("truncated", truncated);
        out.put("unseen", countUnseen(me));
        out.put("window_days", INBOX_WINDOW.toDays());
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z4 — sorun sorumlusu
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Sorumluyu atar ya da kaldırır ({@code assigneeId} null). Sorumlu takımın ETKİN üyesi olmalı. Sürüm CAS'ı; aynı kişi →
     * değişiklik yok. Yeni sorumlu atayan değilse aynı işlemde ASSIGN bildirimi kurulur (iş tetiklenir).
     */
    public ProblemRow assign(ProblemRow current, int version, Long assigneeId, Actor a, TeamCtx c, Perms p) {
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        AppUser assignee = null;
        if (assigneeId != null) {
            if (!svc.activeMember(c.teamId(), assigneeId)) throw OnCallRoutineErrors.assigneeNotMember();
            assignee = OnCallRoutineShareUsers.one(users, assigneeId);
            if (assignee == null || !Boolean.TRUE.equals(assignee.getActive())) throw OnCallRoutineErrors.assigneeNotMember();
        }
        String assigneeName = assignee == null ? null : nameOf(assignee);
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        Decision d = assignee == null || assigneeId.equals(a.id()) ? null
                : channels(assignee, assigneeName, false, now, pushAvailable(), false);
        boolean[] notify = {false};
        ProblemRow out = tx.execute(st -> {
            svc.lockLiveTeam(current.teamId());
            ProblemRow pr = store.lockProblem(current.id());
            if (pr == null) throw OnCallRoutineErrors.problemNotFound();
            if (pr.version() != version) {
                // Sorun güncellemesiyle aynı sözleşme (2026-12-03): TAM güncel sorun — kart yeniden okumadan bütünüyle
                // güncellenir (yalnız sorumlu + sürüm verilseydi kartın başka alanları eski kalıp sürüm ileri taşınırdı)
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("current", svc.problemsWire(c, p, List.of(pr), svc.today()).get(0));
                throw OnCallRoutineErrors.concurrent(extra);
            }
            // Aynı kişi → değişiklik yok (silinmiş sorumlunun kalan adı temizlenebilir)
            if (Objects.equals(pr.assigneeId(), assigneeId) && (assigneeId != null || pr.assigneeName() == null)) return pr;
            int n = store.assignProblem(pr.id(), pr.version(), assigneeId, assigneeName, a.name(), at);
            if (n != 1) throw OnCallRoutineErrors.concurrent(new LinkedHashMap<>());
            // Sorumlu değişti: eski atamaların bekleyen hatırlatmaları artık anlamsız (yeni ASSIGN satırı aşağıda yazılır)
            shares.skipRemindersOfProblem(pr.id(), List.of(OnCallRoutineCodes.SHARE_ASSIGN));
            Map<String, Object> det = new LinkedHashMap<>();
            if (assigneeName != null) det.put("assignee", assigneeName);
            else det.put("cleared", true);
            if (pr.assigneeName() != null) det.put("previous", pr.assigneeName());
            if (pr.taskTitle() != null) det.put("title", pr.taskTitle());
            svc.event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_ASSIGN, pr.taskId(), pr.id(), a, at, det);
            if (d != null) {
                Long sid = shares.insertShare(pr.teamId(), OnCallRoutineCodes.SHARE_ASSIGN, OnCallRoutineCodes.SRC_PROBLEM, pr.id(),
                        pr.itemId(), pr.taskId(), pr.day(), pr.taskTitle(), pr.severity(), pr.note(), null, null, null, a.id(),
                        a.name(), at);
                shares.insertRecipient(sid, pr.teamId(), OnCallRoutineCodes.SHARE_ASSIGN, pr.id(), d.userId(), d.name(), false,
                        d.mailState(), d.mailReason(), null, d.pushState(), d.pushReason(), at);
                notify[0] = true;
            }
            return store.problem(pr.id());
        });
        if (notify[0]) svc.kickNotices();
        return out;
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z5 — yanıtlar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    static String commentBody(Object raw) {
        if (!(raw instanceof String s)) {
            throw OnCallRoutineErrors.field("body", "Yanıt metni boş olamaz.", "The reply can't be empty.");
        }
        String t = s.strip();
        if (t.isEmpty()) throw OnCallRoutineErrors.field("body", "Yanıt metni boş olamaz.", "The reply can't be empty.");
        if (t.length() > OnCallRoutineCodes.COMMENT_MAX) {
            throw OnCallRoutineErrors.field("body",
                    "Yanıt en çok " + OnCallRoutineCodes.COMMENT_MAX + " karakter olabilir (şu an " + t.length() + ").",
                    "A reply can be at most " + OnCallRoutineCodes.COMMENT_MAX + " characters (now " + t.length() + ").");
        }
        return t;
    }

    /**
     * Yanıt ekler; sorunu açan + daha önce bildirilenler + sorumluya (yazan hariç, etkin kişiler) REPLY bildirimi kurulur:
     * push her yanıtta, e-posta kişi başına en çok 10 dakikada bir — bekleyen yanıtlar tek e-postada birleşir.
     */
    public Map<String, Object> addComment(ProblemRow pr, Object rawBody, Actor a, TeamCtx c, Long me) {
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        String body = commentBody(rawBody);
        Instant now = now();
        String at = OnCallRoutineStore.ts(now);
        // Alıcılar (işlem dışında okunur — kişiler / üyelik); yazan çıkar
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (pr.createdById() != null) ids.add(pr.createdById());
        Map<Long, Boolean> priorExternal = new HashMap<>();
        for (Object[] r : shares.priorRecipients(pr.id(), PRIOR_LIMIT)) {
            if (r[0] instanceof Long id) {
                ids.add(id);
                priorExternal.put(id, Boolean.TRUE.equals(r[2]));
            }
        }
        if (pr.assigneeId() != null) ids.add(pr.assigneeId());
        if (a.id() != null) ids.remove(a.id());
        Map<Long, AppUser> found = loadUsers(ids);
        Set<Long> members = memberIds(pr.teamId());
        boolean pushOn = pushAvailable();
        List<Decision> to = new ArrayList<>();
        for (Long id : ids) {
            AppUser u = found.get(id);
            if (u == null || !Boolean.TRUE.equals(u.getActive())) continue;
            boolean external = members == null ? priorExternal.getOrDefault(id, false) : !members.contains(id);
            to.add(channels(u, nameOf(u), external, now, pushOn, false));
        }
        Long[] cid = {null};
        tx.executeWithoutResult(st -> {
            svc.lockLiveTeam(pr.teamId());
            ProblemRow locked = store.lockProblem(pr.id());
            if (locked == null) throw OnCallRoutineErrors.problemNotFound();
            if (shares.countComments(pr.id()) >= OnCallRoutineCodes.MAX_COMMENTS) {
                throw OnCallRoutineErrors.field("body",
                        "Bu soruna en çok " + OnCallRoutineCodes.MAX_COMMENTS + " yanıt yazılabilir.",
                        "A problem can have at most " + OnCallRoutineCodes.MAX_COMMENTS + " replies.");
            }
            cid[0] = shares.insertComment(pr.id(), pr.teamId(), body, a.id(), a.name(), at);
            Map<String, Object> det = new LinkedHashMap<>();
            det.put("length", body.length());
            if (pr.taskTitle() != null) det.put("title", pr.taskTitle());
            svc.event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_COMMENT, pr.taskId(), pr.id(), a, at, det);
            if (!to.isEmpty()) {
                Long sid = shares.insertShare(pr.teamId(), OnCallRoutineCodes.SHARE_REPLY, OnCallRoutineCodes.SRC_PROBLEM, pr.id(),
                        pr.itemId(), pr.taskId(), pr.day(), pr.taskTitle(), pr.severity(), null, null, cid[0], null, a.id(),
                        a.name(), at);
                for (Decision d : to) {
                    String mailState = d.mailState();
                    String due = null;
                    if (OnCallRoutineShareStore.C_PENDING.equals(mailState)) {
                        mailState = OnCallRoutineShareStore.C_WAIT;
                        due = replyDue(pr.id(), d.userId(), now);
                    }
                    shares.insertRecipient(sid, pr.teamId(), OnCallRoutineCodes.SHARE_REPLY, pr.id(), d.userId(), d.name(),
                            d.external(), mailState, d.mailReason(), due, d.pushState(), d.pushReason(), at);
                }
            }
        });
        if (!to.isEmpty()) svc.kickNotices();
        CommentRow row = shares.comment(cid[0]);
        return commentWire(row, me);
    }

    /**
     * Yanıt e-postasının zamanı: bekleyen özet varsa onun zamanı (birleşir — ana gönderimi henüz bitmemiş canlı satırınki
     * de); son 10 dakikada e-posta gittiyse son e-posta + 10 dk; değilse hemen.
     */
    String replyDue(Long problemId, Long userId, Instant now) {
        String waiting = shares.waitingReplyDue(problemId, userId,
                OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.REPLY_MAIL_GAP)));
        if (waiting != null) return waiting;
        String last = shares.lastReplyMailAt(problemId, userId, OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.REPLY_MAIL_GAP)));
        if (last != null) {
            try {
                Instant l = Instant.parse(last + "Z");
                return OnCallRoutineStore.ts(l.plus(OnCallRoutineCodes.REPLY_MAIL_GAP));
            } catch (RuntimeException ignored) {
                // okunamazsa hemen
            }
        }
        return OnCallRoutineStore.ts(now);
    }

    public Map<String, Object> comments(ProblemRow pr, Long me) {
        List<CommentRow> rows = shares.comments(pr.id(), OnCallRoutineCodes.MAX_COMMENTS);
        List<Map<String, Object>> items = new ArrayList<>();
        for (CommentRow r : rows) items.add(commentWire(r, me));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("max", OnCallRoutineCodes.MAX_COMMENTS);
        out.put("body_max", OnCallRoutineCodes.COMMENT_MAX);
        return out;
    }

    static Map<String, Object> commentWire(CommentRow r, Long me) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null) return m;
        m.put("id", r.id());
        m.put("problem_id", r.problemId());
        m.put("body", r.body());
        m.put("author_id", r.authorId());
        m.put("author_name", r.authorName());
        m.put("created_at", OnCallRoutineWire.z(r.createdAt()));
        m.put("can_delete", me != null && me.equals(r.authorId()));
        return m;
    }

    /** Yanıtı yalnız yazanı siler. Bekleyen özet e-postası silinen yanıtı içermez. */
    public void deleteComment(ProblemRow pr, Long commentId, Actor a, TeamCtx c) {
        if (c.deleted()) throw OnCallRoutineErrors.routineDeleted();
        CommentRow row = commentId == null ? null : shares.comment(commentId);
        if (row == null || !Objects.equals(row.problemId(), pr.id())) throw OnCallRoutineErrors.commentNotFound();
        if (a.id() == null || !a.id().equals(row.authorId())) {
            throw OnCallRoutineErrors.forbidden("Yalnız kendi yanıtınızı silebilirsiniz.", "You can only delete your own reply.");
        }
        String at = stamp();
        tx.executeWithoutResult(st -> {
            svc.lockLiveTeam(pr.teamId());
            ProblemRow locked = store.lockProblem(pr.id());
            if (locked == null) throw OnCallRoutineErrors.problemNotFound();
            if (shares.deleteComment(commentId, a.id()) != 1) throw OnCallRoutineErrors.commentNotFound();
            Map<String, Object> det = new LinkedHashMap<>();
            if (pr.taskTitle() != null) det.put("title", pr.taskTitle());
            svc.event(pr.teamId(), pr.day(), OnCallRoutineCodes.EV_PROBLEM_COMMENT_DELETE, pr.taskId(), pr.id(), a, at, det);
        });
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Z6 — çözüldü bildirimi
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /**
     * Sorun çözüldüğünde (bir çözüm için BİR kez — anahtar çözüm damgası): daha önce bildirilenler + sorumlu + açan (çözen
     * hariç, etkin kişiler). Sistem bakımı susturuyorsa satırlar iki kanal SKIPPED MAINTENANCE yazılır (iz bırakır, gönderilmez).
     * Asla fırlatmaz — sorun güncellemesi zaten kaydedildi.
     */
    public int onResolved(ProblemRow pr, Actor resolver) {
        try {
            if (pr == null || !OnCallRoutineCodes.PROBLEM_RESOLVED.equals(pr.status()) || pr.resolvedAt() == null) return 0;
            // Çözülen sorunun bekleyen elle bildirim / atama hatırlatmaları gönderilmez (gönderimde de denetlenir)
            try {
                shares.skipRemindersOfProblem(pr.id(), List.of(OnCallRoutineCodes.SHARE, OnCallRoutineCodes.SHARE_ASSIGN));
            } catch (RuntimeException e) {
                log.debug("Çözülen sorunun hatırlatmaları kapatılamadı (gönderimde yeniden denetlenir): {}", e.toString());
            }
            // Ref çözülme anı + sürüm (hata avı 2026-12-10): aynı saniyede çöz → yeniden aç → çöz ikinci bildirimi yutmasın
            String ref = "res:" + pr.resolvedAt() + "#" + pr.version();
            if (shares.existsShare(pr.id(), OnCallRoutineCodes.SHARE_RESOLVED, ref)) return 0;
            TeamRowView tv = teamView(pr.teamId());
            if (tv.deleted()) return 0;
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            Map<Long, Boolean> priorExternal = new HashMap<>();
            for (Object[] r : shares.priorRecipients(pr.id(), PRIOR_LIMIT)) {
                if (r[0] instanceof Long id) {
                    ids.add(id);
                    priorExternal.put(id, Boolean.TRUE.equals(r[2]));
                }
            }
            if (pr.assigneeId() != null) ids.add(pr.assigneeId());
            if (pr.createdById() != null) ids.add(pr.createdById());
            if (resolver != null && resolver.id() != null) ids.remove(resolver.id());
            if (ids.isEmpty()) return 0;
            Map<Long, AppUser> found = loadUsers(ids);
            Set<Long> members = memberIds(pr.teamId());
            Instant now = now();
            boolean pushOn = pushAvailable();
            boolean muted = muted();
            List<Decision> to = new ArrayList<>();
            for (Long id : ids) {
                AppUser u = found.get(id);
                if (u == null || !Boolean.TRUE.equals(u.getActive())) continue;
                boolean external = members == null ? priorExternal.getOrDefault(id, false) : !members.contains(id);
                to.add(channels(u, nameOf(u), external, now, pushOn, muted));
            }
            if (to.isEmpty()) return 0;
            String at = OnCallRoutineStore.ts(now);
            String message = pr.resolutionNote() == null ? null
                    : OnCallRoutineStore.fit(pr.resolutionNote().strip(), OnCallRoutineCodes.SHARE_MESSAGE_MAX);
            Integer n = tx.execute(st -> {
                // Sorun satırı kilidi: aynı çözülmeyi iki iş parçacığı birlikte kurmaz (varlık denetimi + ekleme tek sırada)
                if (store.lockProblem(pr.id()) == null) return 0;
                if (shares.existsShare(pr.id(), OnCallRoutineCodes.SHARE_RESOLVED, ref)) return 0;
                Long sid = shares.insertShare(pr.teamId(), OnCallRoutineCodes.SHARE_RESOLVED, OnCallRoutineCodes.SRC_PROBLEM,
                        pr.id(), pr.itemId(), pr.taskId(), pr.day(), pr.taskTitle(), pr.severity(), pr.note(), message, null, ref,
                        resolver == null ? null : resolver.id(), resolver == null ? null : resolver.name(), at);
                for (Decision d : to) {
                    shares.insertRecipient(sid, pr.teamId(), OnCallRoutineCodes.SHARE_RESOLVED, pr.id(), d.userId(), d.name(),
                            d.external(), d.mailState(), d.mailReason(), null, d.pushState(), d.pushReason(), at);
                }
                return to.size();
            });
            if (n != null && n > 0) svc.kickNotices();
            return n == null ? 0 : n;
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüldü bildirimi kurulamadı (sorun {}): {}", pr == null ? null : pr.id(), e.toString());
            return 0;
        }
    }

    record TeamRowView(boolean deleted) { }

    TeamRowView teamView(Long teamId) {
        OnCallRoutineStore.TeamRow row = store.team(teamId);
        return new TeamRowView(row != null && row.deleted());
    }
}
