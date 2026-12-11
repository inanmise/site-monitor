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

    /** Tur: verilen (etkin rutinli) takımların süre ihlallerini bildirir; gönderilen bildirim sayısını döner. Fırlatmaz. */
    public int run(List<TeamCtx> ctxs, Instant now, BooleanSupplier stop) {
        if (ctxs == null || ctxs.isEmpty()) return 0;
        Map<Long, TeamCtx> byTeam = new HashMap<>();
        for (TeamCtx c : ctxs) {
            if (c == null || c.settings() == null || !c.settings().problems().sla().enabled()) continue;
            if (!c.teamActive() || c.deleted() || !visible(c.teamId())) continue;
            byTeam.put(c.teamId(), c);
        }
        if (byTeam.isEmpty()) return 0;
        try {
            List<Candidate> cands = new ArrayList<>();
            for (ProblemRow pr : store.openProblemsOfTeams(byTeam.keySet(), SCAN_MAX)) {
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
            int sent = 0;
            int budget = SEND_MAX;
            LocalDate today = OnCallRoutineCalendar.localDate(now);
            Map<Long, Responsible> responsibles = new HashMap<>();
            for (Candidate cd : open) {
                if (budget <= 0 || (stop != null && stop.getAsBoolean())) break;
                budget--;
                try {
                    sent += OnCallRoutineCodes.NOTICE_SLA.equals(cd.kind())
                            ? overdue(cd, now, today, responsibles) : escalated(cd, now, today, responsibles);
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

    // ── Süre doldu → sorumluya push ─────────────────────────────────────────────────────────

    int overdue(Candidate cd, Instant now, LocalDate today, Map<Long, Responsible> responsibles) {
        TeamCtx c = cd.ctx();
        ProblemRow pr = cd.problem();
        String at = OnCallRoutineStore.ts(now);
        Long userId = pr.assigneeId();
        if (userId == null) {
            Responsible r = responsibles.computeIfAbsent(c.teamId(), k -> svc.responsible(c, today));
            userId = r == null ? null : r.userId();
        }
        OnCallRoutineSlaMail.Info info = info(c, pr, cd.sla(), now, null);
        String subject = pushSubject(c.teamName());
        if (userId == null) {
            if (store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SKIPPED, "NO_RESPONSIBLE", null, at,
                    SchedulerService.instanceId()) != null) {
                saveLog(c.teamName(), List.of(), subject, SKIP_NO_RESPONSIBLE, null);
            }
            return 0;
        }
        AppUser u = users.findById(userId).orElse(null);
        if (u == null || Boolean.FALSE.equals(u.getActive()) || u.getUsername() == null || u.getUsername().isBlank()) {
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
        String logStatus;
        try {
            if (push == null) {
                logStatus = PUSH_NOT_SENT;
            } else {
                int limit = push.messageCharLimit();
                q = pushTo(u, c, pr, OnCallRoutineSlaMail.pushOverdue(info, false, limit),
                        OnCallRoutineSlaMail.pushOverdue(info, true, limit), "or-sla:" + cd.ref() + ":1", now);
                pushState = q > 0 ? OnCallRoutineNotifier.PUSH_DELIVERED : OnCallRoutineNotifier.PUSH_SKIPPED;
                logStatus = q > 0 ? PUSH_QUEUED : PUSH_NOT_SENT;
            }
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini çözüm süresi push'u kuyruğa alınamadı (takım {}): {}", c.teamName(), e.toString());
            saveLog(nameOf(u, c.teamName()), List.of(), subject, PUSH_FAILED + " (" + e.getClass().getSimpleName() + ")", null);
            finish(id, at, OnCallRoutineCodes.N_FAILED, "ERROR", null, OnCallRoutineNotifier.PUSH_FAILED, 0,
                    e.getClass().getSimpleName(), null);
            return 0;
        }
        Long trace = saveLog(nameOf(u, c.teamName()), List.of(), subject, logStatus, null);
        finish(id, at, q > 0 ? OnCallRoutineCodes.N_SENT : OnCallRoutineCodes.N_SKIPPED, q > 0 ? null : "NO_RECIPIENT", null,
                pushState, q, null, trace);
        return q > 0 ? 1 : 0;
    }

    // ── İki katı doldu → yöneticiye e-posta + push ──────────────────────────────────────────

    int escalated(Candidate cd, Instant now, LocalDate today, Map<Long, Responsible> responsibles) {
        TeamCtx c = cd.ctx();
        ProblemRow pr = cd.problem();
        String at = OnCallRoutineStore.ts(now);
        Team team = teams.findById(c.teamId()).orElse(null);
        Long managerId = team == null ? null : team.getManagerId() != null ? team.getManagerId() : team.getLeaderId();
        String responsibleName = pr.assigneeName();
        if (responsibleName == null || responsibleName.isBlank()) {
            Responsible r = responsibles.computeIfAbsent(c.teamId(), k -> svc.responsible(c, today));
            responsibleName = r == null ? null : r.name();
        }
        OnCallRoutineSlaMail.Info info = info(c, pr, cd.sla(), now, responsibleName);
        String subject = OnCallRoutineSlaMail.managerSubject(info, false);
        if (managerId == null) {
            if (store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SKIPPED, "NO_MANAGER", null, at,
                    SchedulerService.instanceId()) != null) {
                saveLog(c.teamName(), List.of(), subject, SKIP_NO_MANAGER, null);
            }
            return 0;
        }
        AppUser u = users.findById(managerId).orElse(null);
        if (u == null || Boolean.FALSE.equals(u.getActive())) {
            if (store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SKIPPED, "RECIPIENT_INACTIVE", managerId, at,
                    SchedulerService.instanceId()) != null) {
                saveLog(nameOf(u, c.teamName()), List.of(), subject, SKIP_INACTIVE, null);
            }
            return 0;
        }
        Long id = store.claim(c.teamId(), cd.kind(), cd.ref(), OnCallRoutineCodes.N_SENDING, null, u.getId(), at,
                SchedulerService.instanceId());
        if (id == null) return 0;
        boolean en = "en".equalsIgnoreCase(u.getPushLang());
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
                    st = email.sendHtml(new String[] {addr}, null, OnCallRoutineSlaMail.managerSubject(info, en), m.html(), m.text(),
                            null, false, null);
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
        return new OnCallRoutineSlaMail.Info(c.teamName(), c.teamId(), pr.id(), pr.severity(), pr.taskTitle(), pr.note(),
                s.openedAt(), s.hours(), now, responsibleName, baseUrl());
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
