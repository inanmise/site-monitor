package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushRecipientResolver;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.OnCallRoutineSlaMail;
import com.sitemonitor.service.oncallroutine.OnCallRoutineProblemRules.SlaInfo;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.Responsible;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import com.sitemonitor.service.SecretMask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Sorun çözüm süresi bildirimleri (2026-12-11, paket B) — rutin turunda (kilit çağıranda) koşar. Takım ayarı KAPALIYSA hiçbir
 * şey okunmaz / gönderilmez (varsayılan; bugünkü davranış).
 *
 * <ul>
 *   <li><b>Süre doldu</b> → sorumluya push (atanan kişi; yoksa o günün rutin sorumlusu / nöbetçi). Tür {@code SLA}.</li>
 *   <li><b>İki katı doldu</b> → takım yöneticisine ({@code teams.manager_id}; yoksa takım lideri) e-posta + push. Tür
 *       {@code SLA_MGR}.</li>
 * </ul>
 * Her süre ihlali BİR KEZ bildirilir: anahtar {@code <sorun>@<süre başlangıcı>} (yeniden açılış yeni süredir), bildirim
 * satırı GÖNDERMEDEN ÖNCE sahiplenilir (iki pod → tek gönderim); sonuç koşullu yazılır; ölen podun SENDING satırı yarıda kalan
 * kuralıyla UNKNOWN olur (yeniden gönderilmez). Sistem bakımı susturması → sahiplenme yok (susturma bitince, pencere içindeyse
 * gönderilir). Eşik geçeli {@link OnCallRoutineCodes#SLA_NOTICE_WINDOW_HOURS} saatten fazla olan ihlal bildirilmez (ayar geç
 * açılınca eski sorunlar için toplu push gitmesin). Pasif / silinmiş alıcı atlanır (karar satırı). Her karar bir
 * {@code notification_logs} satırı (tetik {@link OnCallRoutineCodes#TRIGGER_SLA}). Tur sınırlı: en çok {@link #SCAN_MAX}
 * açık sorun okunur, en çok {@link #SEND_MAX} gönderim yapılır.
 */
@Slf4j
@Component
public class OnCallRoutineProblemSla {

    /** Tur başına okunan en çok açık sorun (tek sorgu, en eski önce). */
    static final int SCAN_MAX = 1000;
    /** Tur başına en çok gönderim (kalanı sonraki tur). */
    static final int SEND_MAX = 50;

    static final String ROLE = "PERSON";
    static final String PUSH_QUEUED = "SENT: push kuyruğa alındı (yalnız push)";
    static final String PUSH_NOT_SENT = "SKIPPED: push gönderilmedi — kişinin tercihi ya da kanal kapalı";
    static final String PUSH_FAILED = "FAILED: push kuyruğa alınamadı";
    static final String SKIP_NO_RESPONSIBLE = "SKIPPED: sorumlu yok (atanan kişi ya da nöbetçi bulunamadı)";
    static final String SKIP_NO_MANAGER = "SKIPPED: takımın yöneticisi ya da lideri yok";
    static final String SKIP_INACTIVE = "SKIPPED: alıcı pasif ya da silinmiş";
    static final String SKIP_NO_EMAIL = "SKIPPED: yöneticinin e-posta adresi yok";
    static final String SKIP_ASSIGNEE_GONE = "SKIPPED: atanan kişi pasif ya da takımdan ayrılmış, günün sorumlusu da yok";
    /** Yalnız push satırlarının e-posta sütunu — SMTP istatistiği bunu başarısız e-posta saymaz (inceleme 2026-12-11 B6). */
    static final String MAIL_NONE = "SKIPPED: e-posta yok (yalnız push bildirimi)";

    private final OnCallRoutineStore store;
    private final OnCallRoutineService svc;
    private final TeamRepository teams;
    private final AppUserRepository users;
    private final NotificationLogRepository notificationLogs;

    @Autowired(required = false) EmailNotificationService email;
    @Autowired(required = false) UserPushService push;
    @Autowired(required = false) SystemMaintenanceService systemMaintenance;
    @Autowired(required = false) AppSettingsService appSettings;
    @Autowired(required = false) OnCallRoutineVisibility visibility;

    Clock clock = Clock.systemUTC();

    public OnCallRoutineProblemSla(OnCallRoutineStore store, OnCallRoutineService svc, TeamRepository teams,
                                   AppUserRepository users, NotificationLogRepository notificationLogs) {
        this.store = store;
        this.svc = svc;
        this.teams = teams;
        this.users = users;
        this.notificationLogs = notificationLogs;
    }

    /** Bir aday: sorun + süre durumu + bildirim türü + anahtar. */
    record Candidate(TeamCtx ctx, ProblemRow problem, SlaInfo sla, String kind, String ref) { }

    /** Bildirilmesi gereken aday türleri (saf; pencere kuralı dahil). */
    static List<String> dueKinds(SlaInfo s, Instant now) {
        List<String> out = new ArrayList<>();
        if (s == null || OnCallRoutineProblemRules.SLA_OK.equals(s.state())) return out;
        Duration window = Duration.ofHours(OnCallRoutineCodes.SLA_NOTICE_WINDOW_HOURS);
        if (now.isBefore(s.dueAt().plus(window))) out.add(OnCallRoutineCodes.NOTICE_SLA);
        if (OnCallRoutineProblemRules.SLA_ESCALATED.equals(s.state()) && now.isBefore(s.escalateAt().plus(window))) {
            out.add(OnCallRoutineCodes.NOTICE_SLA_MANAGER);
        }
        return out;
    }

    /**
     * Tarama alt sınırı (inceleme 2026-12-11 B1): bildirim penceresi en geç {@code süre başlangıcı + 2 × en büyük saat + pencere}
     * anında kapanır — bundan eski açık sorunlar aday üretemez, okunmaz (yoksa en eskiden başlayan 1000'lik okuma onlarla
     * dolup yeni ihlalleri hiç görmüyordu). Bir saat pay bırakılır.
     */
    static Instant scanSince(OnCallRoutineSettings.Sla rule, Instant now) {
        int max = Math.max(rule.highHours(), Math.max(rule.mediumHours(), rule.lowHours()));
        return now.minus(Duration.ofHours(2L * max + OnCallRoutineCodes.SLA_NOTICE_WINDOW_HOURS + 1L));
    }

    /**
     * Tur başına toplu okumalar (inceleme 2026-12-11 P7 + B3): sorumlular TEK toplu çağrı, takım satırları tek okuma, kişiler
     * dar satırla tek okuma, atananların üyeliği tek sorgu ({@code null} = okunamadı → atanan korunur).
     */
    record Prepared(Map<Long, Responsible> responsibles, Map<Long, Team> teams, Map<Long, AppUser> people,
                    Map<Long, Set<Long>> memberOf) {

        Responsible responsible(Long teamId) {
            return responsibles.get(teamId);
        }

        /** Kişi atanan olarak hâlâ geçerli mi: var, etkin, kullanıcı adı dolu ve (üyelik okunduysa) takımın etkin üyesi. */
        boolean assigneeValid(Long userId, Long teamId) {
            AppUser u = people.get(userId);
            if (!pushable(u)) return false;
            if (memberOf == null) return true;
            Set<Long> ts = memberOf.get(userId);
            return ts != null && ts.contains(teamId);
        }
    }

    static boolean pushable(AppUser u) {
        return u != null && !Boolean.FALSE.equals(u.getActive()) && u.getUsername() != null && !u.getUsername().isBlank();
    }

    static boolean activeUser(AppUser u) {
        return u != null && !Boolean.FALSE.equals(u.getActive());
    }

    /** Tur: verilen (etkin rutinli) takımların süre ihlallerini bildirir; gönderilen bildirim sayısını döner. Fırlatmaz. */
    public int run(List<TeamCtx> ctxs, Instant now, BooleanSupplier stop) {
        return run(ctxs, now, stop, new int[] {SEND_MAX});
    }

    /**
     * {@link #run} — turun ORTAK gönderim bütçesiyle (inceleme 2026-12-24: iş takımları sayfa sayfa işler; tur başına en çok
     * {@link #SEND_MAX} deneme sınırı sayfalar arasında korunur). Bu çağrının denediği gönderim sayısı bütçeden düşülür.
     */
    public int run(List<TeamCtx> ctxs, Instant now, BooleanSupplier stop, int[] sendBudget) {
        if (ctxs == null || ctxs.isEmpty()) return 0;
        int cap = sendBudget == null || sendBudget.length == 0 ? SEND_MAX : Math.min(SEND_MAX, sendBudget[0]);
        if (cap <= 0) return 0;
        Map<Long, TeamCtx> byTeam = new HashMap<>();
        Map<Long, String> since = new HashMap<>();
        for (TeamCtx c : ctxs) {
            if (c == null || c.settings() == null || !c.settings().problems().sla().enabled()) continue;
            if (!c.teamActive() || c.deleted() || !visible(c.teamId())) continue;
            byTeam.put(c.teamId(), c);
            since.put(c.teamId(), OnCallRoutineStore.ts(scanSince(c.settings().problems().sla(), now)));
        }
        if (byTeam.isEmpty()) return 0;
        try {
            List<Candidate> cands = new ArrayList<>();
            for (ProblemRow pr : store.openProblemsOfTeams(since, SCAN_MAX)) {
                TeamCtx c = byTeam.get(pr.teamId());
                if (c == null) continue;
                SlaInfo s = OnCallRoutineProblemRules.sla(c.settings().problems().sla(), pr, now);
                for (String kind : dueKinds(s, now)) {
                    cands.add(new Candidate(c, pr, s, kind, OnCallRoutineProblemRules.slaRef(pr, s)));
                }
            }
            if (cands.isEmpty()) return 0;
            Set<String> refs = new LinkedHashSet<>();
            for (Candidate cd : cands) refs.add(cd.ref());
            Set<String> decided = store.decidedNoticeKeys(byTeam.keySet(),
                    List.of(OnCallRoutineCodes.NOTICE_SLA, OnCallRoutineCodes.NOTICE_SLA_MANAGER), refs);
            List<Candidate> open = new ArrayList<>();
            for (Candidate cd : cands) if (!decided.contains(cd.kind() + "|" + cd.ref())) open.add(cd);
            if (open.isEmpty()) return 0;
            if (muted()) {
                log.info("Nöbet rutini çözüm süresi bildirimi sistem bakımı nedeniyle bekletildi ({} aday)", open.size());
                return 0;
            }
            if (open.size() > cap) open = new ArrayList<>(open.subList(0, cap));
            if (sendBudget != null && sendBudget.length > 0) sendBudget[0] -= open.size();
            LocalDate today = OnCallRoutineCalendar.localDate(now);
            Prepared prep = prepare(open, today);
            int sent = 0;
            for (Candidate cd : open) {
                if (stop != null && stop.getAsBoolean()) break;
                try {
                    sent += OnCallRoutineCodes.NOTICE_SLA.equals(cd.kind())
                            ? overdue(cd, now, prep) : escalated(cd, now, prep);
                } catch (RuntimeException e) {
                    log.warn("Nöbet rutini çözüm süresi bildirimi değerlendirilemedi (takım {} sorun {}): {}", cd.ctx().teamId(),
                            cd.problem().id(), e.toString());
                }
            }
            return sent;
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüm süresi taraması koşamadı (sonraki tur yeniden dener): {}", e.toString());
            return 0;
        }
    }

    /** Toplu okumalar — bir okuma hatası turu düşürür (karar satırı yazılmaz; sonraki tur yeniden dener). */
    Prepared prepare(List<Candidate> open, LocalDate today) {
        Map<Long, TeamCtx> teamCtx = new java.util.LinkedHashMap<>();
        Set<Long> assigneeTeams = new LinkedHashSet<>();
        Set<Long> escalatedTeams = new LinkedHashSet<>();
        Set<Long> ids = new LinkedHashSet<>();
        for (Candidate cd : open) {
            teamCtx.putIfAbsent(cd.ctx().teamId(), cd.ctx());
            if (cd.problem().assigneeId() != null) {
                ids.add(cd.problem().assigneeId());
                assigneeTeams.add(cd.ctx().teamId());
            }
            if (OnCallRoutineCodes.NOTICE_SLA_MANAGER.equals(cd.kind())) escalatedTeams.add(cd.ctx().teamId());
        }
        Map<Long, Responsible> resp = svc.responsibles(new ArrayList<>(teamCtx.values()), today);
        for (Responsible r : resp.values()) if (r != null && r.userId() != null) ids.add(r.userId());
        Map<Long, Team> teamRows = new HashMap<>();
        if (!escalatedTeams.isEmpty()) {
            for (Team t : teams.findAllById(escalatedTeams)) {
                if (t == null || t.getId() == null) continue;
                teamRows.put(t.getId(), t);
                if (t.getManagerId() != null) ids.add(t.getManagerId());
                if (t.getLeaderId() != null) ids.add(t.getLeaderId());
            }
        }
        Map<Long, AppUser> people = OnCallRoutineShareUsers.load(users, ids);
        Map<Long, Set<Long>> memberOf = assigneeTeams.isEmpty() ? Map.of() : svc.memberships(assigneeTeams);
        return new Prepared(resp, teamRows, people, memberOf);
    }

    // ── Süre doldu → sorumluya push ─────────────────────────────────────────────────────────

    int overdue(Candidate cd, Instant now, Prepared prep) {
        TeamCtx c = cd.ctx();
        ProblemRow pr = cd.problem();
        String at = OnCallRoutineStore.ts(now);
        Long userId = null;
        boolean assigneeGone = false;
        if (pr.assigneeId() != null) {
            // Atanan kişi pasif / silinmiş / artık takımın etkin üyesi değilse günün sorumlusuna düşülür (inceleme B3)
            if (prep.assigneeValid(pr.assigneeId(), c.teamId())) userId = pr.assigneeId();
            else assigneeGone = true;
        }
        if (userId == null) {
            Responsible r = prep.responsible(c.teamId());
            userId = r == null ? null : r.userId();
        }
        OnCallRoutineSlaMail.Info info = info(c, pr, cd.sla(), now, null);
        String subject = pushSubject(c.teamName());
        if (userId == null) {
            if (store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SKIPPED, "NO_RESPONSIBLE", null, at,
                    SchedulerService.instanceId()) != null) {
                saveLog(c.teamName(), List.of(), subject, assigneeGone ? SKIP_ASSIGNEE_GONE : SKIP_NO_RESPONSIBLE, null);
            }
            return 0;
        }
        AppUser u = prep.people().get(userId);
        if (!pushable(u)) {
            if (store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SKIPPED, "RECIPIENT_INACTIVE", userId, at,
                    SchedulerService.instanceId()) != null) {
                saveLog(nameOf(u, c.teamName()), List.of(), subject, SKIP_INACTIVE, null);
            }
            return 0;
        }
        Long id = store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SENDING, null, u.getId(), at,
                SchedulerService.instanceId());
        if (id == null) return 0;   // başka pod / tur karar verdi
        int q = 0;
        String pushState = OnCallRoutineNotifier.PUSH_SKIPPED;
        String pushResult;
        try {
            if (push == null) {
                pushResult = PUSH_NOT_SENT;
            } else {
                int limit = push.messageCharLimit();
                q = pushTo(u, c, pr, OnCallRoutineSlaMail.pushOverdue(info, false, limit),
                        OnCallRoutineSlaMail.pushOverdue(info, true, limit), "or-sla:" + cd.ref() + ":1", now);
                pushState = q > 0 ? OnCallRoutineNotifier.PUSH_DELIVERED : OnCallRoutineNotifier.PUSH_SKIPPED;
                pushResult = q > 0 ? PUSH_QUEUED : PUSH_NOT_SENT;
            }
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüm süresi push'u kuyruğa alınamadı (takım {}): {}", c.teamName(), e.toString());
            saveLog(nameOf(u, c.teamName()), List.of(), subject, MAIL_NONE,
                    pushNote(PUSH_FAILED + " (" + e.getClass().getSimpleName() + ")"));
            finish(id, at, OnCallRoutineCodes.N_FAILED, "ERROR", null, OnCallRoutineNotifier.PUSH_FAILED, 0,
                    e.getClass().getSimpleName(), null);
            return 0;
        }
        // Yalnız push: e-posta sütunu SKIPPED (SMTP istatistiği bu satırı e-posta saymaz); push sonucu mesaj alanında (B6)
        Long trace = saveLog(nameOf(u, c.teamName()), List.of(), subject, MAIL_NONE, pushNote(pushResult));
        finish(id, at, q > 0 ? OnCallRoutineCodes.N_SENT : OnCallRoutineCodes.N_SKIPPED, q > 0 ? null : "NO_RECIPIENT", null,
                pushState, q, null, trace);
        return q > 0 ? 1 : 0;
    }

    static String pushNote(String result) {
        return "Push: " + result;
    }

    // ── İki katı doldu → yöneticiye e-posta + push ──────────────────────────────────────────

    int escalated(Candidate cd, Instant now, Prepared prep) {
        TeamCtx c = cd.ctx();
        ProblemRow pr = cd.problem();
        String at = OnCallRoutineStore.ts(now);
        Team team = prep.teams().get(c.teamId());
        Long managerId = team == null ? null : team.getManagerId();
        Long leaderId = team == null ? null : team.getLeaderId();
        AppUser manager = managerId == null ? null : prep.people().get(managerId);
        AppUser leader = leaderId == null ? null : prep.people().get(leaderId);
        // Yönetici pasif / silinmişse lidere düşülür (inceleme B3)
        AppUser u;
        boolean toLeader;
        if (activeUser(manager)) {
            u = manager;
            toLeader = false;
        } else if (activeUser(leader)) {
            u = leader;
            toLeader = true;
        } else {
            u = null;
            toLeader = false;
        }
        String responsibleName = null;
        if (pr.assigneeId() != null && prep.assigneeValid(pr.assigneeId(), c.teamId())) responsibleName = pr.assigneeName();
        if (responsibleName == null || responsibleName.isBlank()) {
            Responsible r = prep.responsible(c.teamId());
            responsibleName = r == null ? null : r.name();
        }
        OnCallRoutineSlaMail.Info info = info(c, pr, cd.sla(), now, responsibleName, toLeader, overdueNotice(c.teamId(), cd.ref()));
        String subject = OnCallRoutineSlaMail.managerSubject(info, false);
        if (u == null) {
            Long target = managerId != null ? managerId : leaderId;
            String reason = target == null ? "NO_MANAGER" : "RECIPIENT_INACTIVE";
            if (store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SKIPPED, reason, target, at,
                    SchedulerService.instanceId()) != null) {
                saveLog(target == null ? c.teamName() : nameOf(manager != null ? manager : leader, c.teamName()), List.of(), subject,
                        target == null ? SKIP_NO_MANAGER : SKIP_INACTIVE, null);
            }
            return 0;
        }
        Long id = store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SENDING, null, u.getId(), at,
                SchedulerService.instanceId());
        if (id == null) return 0;
        boolean en = "en".equalsIgnoreCase(u.getPushLang());
        subject = OnCallRoutineSlaMail.managerSubject(info, en);   // iz satırı GÖNDERİLEN konuyla (421 sonucu konuyla eşlenir)
        String mailStatus = null;
        List<String> to = List.of();
        String html = null;
        OnCallRoutineNotifier.Outcome mailOut;
        OnCallRoutineNotifier.Outcome pushOut = OnCallRoutineNotifier.Outcome.SKIPPED;
        int q = 0;
        try {
            String addr = u.getEmail() == null ? null : u.getEmail().trim();
            if (addr == null || addr.isEmpty() || !addr.contains("@") || email == null) {
                mailStatus = SKIP_NO_EMAIL;
                mailOut = OnCallRoutineNotifier.Outcome.SKIPPED;
            } else {
                to = List.of(addr);
                MailDoc.Mail m = OnCallRoutineSlaMail.managerMail(info, en);
                html = m.html();
                String st;
                try {
                    st = email.sendHtml(new String[] {addr}, null, subject, m.html(), m.text(), null, false, null);
                } catch (RuntimeException e) {
                    st = "FAILED: " + e.getClass().getSimpleName();
                    log.warn("Nöbet rutini çözüm süresi e-postası gönderilemedi (takım {}): {}", c.teamName(), e.toString());
                }
                mailStatus = st == null ? "FAILED: sonuç yok" : st;
                mailOut = OnCallRoutineNotifier.mailOutcomeOf(mailStatus);
                log.info("Nöbet rutini çözüm süresi e-postası: takım={} alıcı={} durum={}", c.teamName(), SecretMask.maskEmails(to),
                        mailStatus);
            }
            if (push != null && u.getUsername() != null && !u.getUsername().isBlank()) {
                int limit = push.messageCharLimit();
                try {
                    q = pushTo(u, c, pr, OnCallRoutineSlaMail.pushEscalated(info, false, limit),
                            OnCallRoutineSlaMail.pushEscalated(info, true, limit), "or-sla:" + cd.ref() + ":2", now);
                    pushOut = q > 0 ? OnCallRoutineNotifier.Outcome.DELIVERED : OnCallRoutineNotifier.Outcome.SKIPPED;
                } catch (RuntimeException e) {
                    pushOut = OnCallRoutineNotifier.Outcome.FAILED;
                    log.warn("Nöbet rutini çözüm süresi push'u kuyruğa alınamadı (takım {}): {}", c.teamName(), e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüm süresi bildirimi hazırlanamadı (takım {}): {}", c.teamName(), e.toString());
            saveLog(nameOf(u, c.teamName()), List.of(), subject,
                    "FAILED: çözüm süresi bildirimi hazırlanamadı (" + e.getClass().getSimpleName() + ")", null);
            finish(id, at, OnCallRoutineCodes.N_FAILED, "ERROR", null, null, 0, e.getClass().getSimpleName(), null);
            return 0;
        }
        String status = OnCallRoutineNotifier.finalStatus(mailOut, pushOut);
        String pushNote = pushOut == OnCallRoutineNotifier.Outcome.DELIVERED ? " · push " + q
                : pushOut == OnCallRoutineNotifier.Outcome.FAILED ? " · push kuyruğa alınamadı" : " · push gönderilmedi";
        Long trace = saveLog(nameOf(u, c.teamName()), to, subject, mailStatus + pushNote, html);
        finish(id, at, status, OnCallRoutineCodes.N_SKIPPED.equals(status) ? "NO_RECIPIENT" : null,
                OnCallRoutineNotifier.clip(mailStatus, OnCallRoutineNotifier.LOG_FIELD_MAX), OnCallRoutineNotifier.pushClass(pushOut), q,
                null, trace);
        return OnCallRoutineCodes.N_SKIPPED.equals(status) || OnCallRoutineCodes.N_FAILED.equals(status) ? 0 : 1;
    }

    /** Süre dolduğundaki sorumlu bildiriminin durumu (yönetici e-postası cümlesi; okunamazsa / yoksa UNKNOWN). */
    OnCallRoutineSlaMail.OverdueNotice overdueNotice(Long teamId, String ref) {
        try {
            OnCallRoutineStore.NoticeRow n = store.notice(teamId, OnCallRoutineCodes.NOTICE_SLA, ref);
            if (n == null || n.status() == null) return OnCallRoutineSlaMail.OverdueNotice.UNKNOWN;
            if (OnCallRoutineCodes.N_SENT.equals(n.status())) return OnCallRoutineSlaMail.OverdueNotice.NOTIFIED;
            if (OnCallRoutineCodes.N_SKIPPED.equals(n.status()) || OnCallRoutineCodes.N_FAILED.equals(n.status())) {
                return OnCallRoutineSlaMail.OverdueNotice.NOT_NOTIFIED;
            }
            return OnCallRoutineSlaMail.OverdueNotice.UNKNOWN;
        } catch (RuntimeException e) {
            return OnCallRoutineSlaMail.OverdueNotice.UNKNOWN;
        }
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────

    int pushTo(AppUser u, TeamCtx c, ProblemRow pr, String tr, String en, String key, Instant now) {
        String level = "HIGH".equals(pr.severity()) ? "HIGH" : "WARNING";
        String dn = u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() : u.getUsername();
        String skip = UserPushRecipientResolver.preferenceSkip(u, level, null, now);
        UserPushService.DirectRecipient r = new UserPushService.DirectRecipient(u.getUsername().trim(), dn,
                Boolean.TRUE.equals(u.getPushOptOut()), u.getPushLang(), skip);
        Map<String, Object> res = push.enqueueDirectLocalized(List.of(r), c.teamId(), OnCallRoutineCodes.TRIGGER_SLA, level,
                OnCallRoutineCodes.PUSH_TYPE, c.teamName(), new UserPushService.LocalizedText(tr, en), key);
        return res != null && res.get("queued") instanceof Number n ? n.intValue() : 0;
    }

    OnCallRoutineSlaMail.Info info(TeamCtx c, ProblemRow pr, SlaInfo s, Instant now, String responsibleName) {
        return info(c, pr, s, now, responsibleName, false, OnCallRoutineSlaMail.OverdueNotice.NOTIFIED);
    }

    OnCallRoutineSlaMail.Info info(TeamCtx c, ProblemRow pr, SlaInfo s, Instant now, String responsibleName, boolean toLeader,
                                   OnCallRoutineSlaMail.OverdueNotice overdue) {
        return new OnCallRoutineSlaMail.Info(c.teamName(), c.teamId(), pr.id(), pr.severity(), pr.taskTitle(), pr.note(),
                s.openedAt(), s.hours(), now, responsibleName, baseUrl(), toLeader, overdue);
    }

    static String pushSubject(String team) {
        return "[Site Monitor] Nöbet rutini sorun çözüm süresi doldu: " + (team == null || team.isBlank() ? "takım" : team.trim());
    }

    private void finish(Long id, String claimedAt, String status, String reason, String mailStatus, String pushStatus, int count,
                        String err, Long trace) {
        try {
            store.finishNotice(id, claimedAt, status, reason, mailStatus, pushStatus, count, err, OnCallRoutineStore.ts(clock.instant()),
                    trace);
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüm süresi bildirim satırı sonuçlanamadı (yarıda kalan kuralı kapatır): {}", e.toString());
        }
    }

    private static String nameOf(AppUser u, String fallback) {
        if (u == null) return fallback;
        if (u.getDisplayName() != null && !u.getDisplayName().isBlank()) return u.getDisplayName();
        return u.getUsername() == null ? fallback : u.getUsername();
    }

    boolean muted() {
        try {
            return systemMaintenance != null && systemMaintenance.notificationsMuted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    boolean visible(Long teamId) {
        try {
            return visibility == null || visibility.teamVisible(teamId);
        } catch (RuntimeException e) {
            return true;
        }
    }

    String baseUrl() {
        try {
            return appSettings == null ? "" : appSettings.getString("site.monitor.app.base-url", "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    Long saveLog(String recipientName, List<String> recipients, String subject, String status, String html) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(OnCallRoutineStore.ts(clock.instant()));
            n.setRecipientName(recipientName);
            n.setRecipientEmail(String.join(", ", recipients == null ? List.of() : recipients));
            n.setRecipientRole(ROLE);
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(OnCallRoutineCodes.TRIGGER_SLA);
            if (email != null) n.setEmailFrom(email.getEmailFrom());
            NotificationLog saved = notificationLogs.save(n);
            return saved == null ? null : saved.getId();
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüm süresi günlük satırı yazılamadı: {}", e.toString());
            return null;
        }
    }
}
