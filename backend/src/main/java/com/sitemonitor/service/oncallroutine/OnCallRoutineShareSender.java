package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.AppUserRepository;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.PermissionService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SystemMaintenanceService;
import com.sitemonitor.service.UserPushRecipientResolver;
import com.sitemonitor.service.UserPushService;
import com.sitemonitor.service.mail.MailDoc;
import com.sitemonitor.service.mail.OnCallRoutineShareMail;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.CommentRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.RecipientRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineShareStore.ShareRow;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.ProblemRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * "Kişiye bildir" gönderici (2026-12-02): bekleyen alıcı satırlarını İDDİA ederek (PENDING → SENDING, iki pod aynı satırı
 * göndermez) push + e-posta gönderir, sonucu koşullu yazar. Yanıt e-postaları kişi + sorun başına en çok 10 dakikada bir
 * birleşik gönderilir; görülmemiş elle bildirim / atama 30 dk sonra TEK hatırlatma push'u alır. 15 dakikadan eski SENDING
 * iddiası UNKNOWN olur ve yeniden GÖNDERİLMEZ (tek iz satırı). Her e-posta kararı TEK {@code notification_logs} satırı bırakır
 * (gönderildi / kuyrukta / atlandı / başarısız); push kararları push teslimat satırlarındadır. Elle bildirim ve yanıtlar sistem
 * bakımında susturulmaz; hatırlatma susturulur (iz + bakım bitince bir kez). Asla fırlatmaz.
 */
@Slf4j
@Component
public class OnCallRoutineShareSender {

    static final int PAGE = 50;
    static final int MAX_PAGES = 10;
    static final int MAX_DIGESTS = 100;
    static final int MAX_REMINDERS = 100;
    static final int MAX_STALE = 100;
    static final String ROLE = "PERSON";
    static final String UNKNOWN_TRACE = "FAILED: sonuç bilinmiyor — gönderen pod durdu; yeniden gönderilmedi";

    private final OnCallRoutineShareStore shares;
    private final OnCallRoutineStore store;
    private final AppUserRepository users;
    private final TeamRepository teams;
    private final NotificationLogRepository notificationLogs;

    @Autowired(required = false) EmailNotificationService email;
    @Autowired(required = false) UserPushService push;
    @Autowired(required = false) SystemMaintenanceService systemMaintenance;
    @Autowired(required = false) AppSettingsService appSettings;
    @Autowired(required = false) OnCallRoutineVisibility visibility;
    @Autowired(required = false) PermissionService permissions;
    /** Yanıt özeti grup iddiası sorun satırı kilidi altında (yoksa — elle kurulan testler — kilitsiz tek UPDATE). */
    @Autowired(required = false) PlatformTransactionManager txm;

    Clock clock = Clock.systemUTC();

    public OnCallRoutineShareSender(OnCallRoutineShareStore shares, OnCallRoutineStore store, AppUserRepository users,
                                    TeamRepository teams, NotificationLogRepository notificationLogs) {
        this.shares = shares;
        this.store = store;
        this.users = users;
        this.teams = teams;
        this.notificationLogs = notificationLogs;
    }

    Instant now() {
        return clock.instant();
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

    /**
     * Alıcı paylaşılan öğeyi açabilir mi (hatırlatma kararı): takım ÜYESİ (takım dışı alıcının postasında bağlantı yok —
     * rutini açamaz), modül o takım için açık ve rolü rutini okuyabiliyor. İzin servisi yoksa (elle kurulan testler) izin
     * denetimi atlanır; izin okunamazsa açabilir sayılır (bir okuma hatası hatırlatmayı susturmasın).
     */
    boolean canOpen(RecipientRow r, AppUser u) {
        return canOpen(r, u, r != null && !r.external());
    }

    /**
     * {@link #canOpen(RecipientRow, AppUser)} — üyelik çağırandan ({@code member}): hatırlatmada paylaşım anındaki
     * "takım dışı" işareti değil, O ANKİ üyelik kullanılır (2026-12-11 kullanıcı kararı; {@link #memberNow}).
     */
    boolean canOpen(RecipientRow r, AppUser u, boolean member) {
        if (r == null || u == null || !member) return false;
        if (!visible(r.teamId())) return false;
        if (permissions == null) return true;
        try {
            return permissions.allows(u.getSystemRole(), OnCallRoutineCodes.PERM_READ, "view");
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Kişi şu an takımın etkin üyesi mi (birincil + çoklu üyelik) — hatırlatma anında yeniden okunur; {@code cache} tur
     * içinde takım başına tek okuma tutar (≤ {@link #MAX_REMINDERS} satır, sınırlı). Okunamazsa null (çağıran paylaşım
     * anındaki işarete döner).
     */
    Boolean memberNow(Long teamId, Long userId, Map<Long, Set<Long>> cache) {
        if (teamId == null || userId == null) return null;
        Set<Long> ids = cache.computeIfAbsent(teamId, t -> {
            try {
                Set<Long> out = new HashSet<>();
                for (Object[] row : users.findActiveMemberRowsOfTeams(List.of(t))) {
                    if (row != null && row[0] instanceof Number id) out.add(id.longValue());
                }
                return out;
            } catch (RuntimeException e) {
                log.debug("Hatırlatma için takım üyeleri okunamadı (paylaşım anındaki işaret kullanılır): {}", e.toString());
                return null;
            }
        });
        return ids == null ? null : ids.contains(userId);
    }

    static boolean remindable(String kind) {
        return OnCallRoutineCodes.SHARE.equals(kind) || OnCallRoutineCodes.SHARE_ASSIGN.equals(kind);
    }

    String baseUrl() {
        try {
            return appSettings == null ? "" : appSettings.getString("site.monitor.app.base-url", "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String owner() {
        try {
            return SchedulerService.instanceId();
        } catch (RuntimeException e) {
            return "pod";
        }
    }

    /** Ucuz kapı: bekleyen satır, zamanı gelmiş özet, hatırlatma adayı ya da yarıda kalmış iddia var mı. */
    public boolean anyWork(Instant now) {
        try {
            String ts = OnCallRoutineStore.ts(now);
            if (shares.existsPending()) return true;
            if (shares.existsDueDigest(ts)) return true;
            if (shares.existsStale(OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.STALE_SENDING)))) return true;
            return shares.existsRemindCandidate(OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.SHARE_REMIND_WINDOW)),
                    OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.SHARE_REMIND_AFTER)));
        } catch (RuntimeException e) {
            log.debug("Kişiye bildir ön kapısı okunamadı (tablo henüz yok?): {}", e.toString());
            return false;
        }
    }

    public record Result(int sent, int digests, int reminders, int stale) {
        public int total() {
            return sent + digests + reminders + stale;
        }
    }

    /** Tek geçiş (kilit gerekmez — her satır iddiayla korunur). Asla fırlatmaz. */
    public Result process(Instant now, BooleanSupplier stop) {
        int stale = 0, sent = 0, digests = 0, reminders = 0;
        try {
            stale = sweepStale(now);
            if (stopped(stop)) return new Result(sent, digests, reminders, stale);
            long after = 0;
            for (int page = 0; page < MAX_PAGES; page++) {
                List<RecipientRow> rows = shares.pending(after, PAGE);
                if (rows.isEmpty()) break;
                for (RecipientRow r : rows) {
                    after = Math.max(after, r.id());
                    if (stopped(stop)) return new Result(sent, digests, reminders, stale);
                    if (sendOne(r)) sent++;
                }
                if (rows.size() < PAGE) break;
            }
            if (stopped(stop)) return new Result(sent, digests, reminders, stale);
            digests = sendDigests(now, stop);
            if (stopped(stop)) return new Result(sent, digests, reminders, stale);
            reminders = remind(now, stop);
        } catch (RuntimeException e) {
            log.warn("Kişiye bildir gönderimi tamamlanamadı (sonraki tur yeniden dener): {}", e.toString());
        }
        return new Result(sent, digests, reminders, stale);
    }

    private static boolean stopped(BooleanSupplier stop) {
        try {
            return stop != null && stop.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Ana gönderim
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    /** Bir alıcı satırını gönderir; true = bu çağrı iddia etti ve bitirdi. */
    boolean sendOne(RecipientRow r) {
        String claimedAt = OnCallRoutineStore.ts(now());
        if (shares.claim(r.id(), claimedAt, owner()) != 1) return false;
        String mailState = r.mailState(), mailReason = r.mailReason(), mailStatus = null, mailAt = null;
        Long logId = null;
        String pushState = r.pushState(), pushReason = r.pushReason();
        String trigger = triggerOf(r.kind());
        String subject = null;
        try {
            ShareRow s = shares.share(r.shareId());
            Team team = s == null ? null : teams.findById(r.teamId()).orElse(null);
            AppUser u = OnCallRoutineShareUsers.one(users, r.userId());
            String gate = null;
            if (s == null || team == null || u == null) gate = "NOT_FOUND";
            else if (!Boolean.TRUE.equals(u.getActive())) gate = "INACTIVE";
            else if (routineDeleted(r.teamId())) gate = "ROUTINE_DELETED";
            else if (!visible(r.teamId())) gate = "MODULE_HIDDEN";
            boolean en = u != null && "en".equalsIgnoreCase(u.getPushLang());
            String teamName = team == null ? null : team.getName();
            if (s != null) subject = OnCallRoutineShareMail.subject(info(s, r, teamName, List.of(), 0), en);
            if (gate != null) {
                if (pending(pushState)) {
                    pushState = OnCallRoutineShareStore.C_SKIPPED;
                    pushReason = gate;
                }
                if (pending(mailState) || OnCallRoutineShareStore.C_WAIT.equals(mailState)) {
                    mailState = OnCallRoutineShareStore.C_SKIPPED;
                    mailReason = gate;
                }
                logId = saveLog(trigger, personName(u, r), u == null ? null : u.getEmail(),
                        subject == null ? fallbackSubject() : subject, skipText(gate) + pushNote(pushState, pushReason), null);
                shares.finish(r.id(), claimedAt, mailState, mailReason, null, null, logId, pushState, pushReason,
                        OnCallRoutineStore.ts(now()));
                return true;
            }
            // Push (serbest metin ve bağlantı yok)
            if (pending(pushState)) {
                String[] pr = sendPush(s, r, u, teamName, false);
                pushState = pr[0];
                pushReason = pr[1];
            }
            // E-posta — adres paylaşımdan sonra silinmiş olabilir (AD eşitleme / yönetici): gönderimden hemen önce yeniden
            // denetlenir; boş adres "FAILED: NullPointerException" değil, adres yok kararıdır (hata avı 2026-12-10)
            if (pending(mailState) && !OnCallRoutineShareService.emailUsable(u.getEmail())) {
                mailState = OnCallRoutineShareStore.C_SKIPPED;
                mailReason = "NO_EMAIL";
            }
            if (pending(mailState)) {
                OnCallRoutineShareMail.Share info = info(s, r, teamName, List.of(), 0);
                MailDoc.Mail m = OnCallRoutineShareMail.mail(info, en);
                String st = sendMail(u.getEmail(), subject, m);
                mailStatus = st;
                mailState = mailStateOf(st);
                mailReason = OnCallRoutineShareStore.C_SKIPPED.equals(mailState) ? "SKIPPED" : null;
                mailAt = OnCallRoutineStore.ts(now());
                logId = saveLog(trigger, personName(u, r), u.getEmail(), subject, st + pushNote(pushState, pushReason), m.html());
            } else if (OnCallRoutineShareStore.C_SKIPPED.equals(mailState)) {
                // Ön kararla atlanan e-posta: karar izi (yanıtta da tek satır — özet beklemez)
                logId = saveLog(trigger, personName(u, r), u.getEmail(), subject, skipText(mailReason) + pushNote(pushState, pushReason),
                        null);
            }
            // Hatırlatma kararı gönderimde verilir ve satırda kalır: açamayacağı öğe için kimseye "hâlâ bakmadın" denmez. Takım
            // DIŞI alıcı için karar burada VERİLMEZ (2026-12-11): üyelik hatırlatma anında yeniden okunur — o arada takıma
            // giren kişi normal üye gibi hatırlatılır, giremeyen o an NO_ACCESS olur.
            String remindState = remindable(r.kind()) && !canOpen(r, u, true) ? OnCallRoutineShareStore.REMIND_NO_ACCESS : null;
            shares.finish(r.id(), claimedAt, mailState, mailReason, mailStatus, mailAt, logId, pushState, pushReason, remindState,
                    OnCallRoutineStore.ts(now()));
            return true;
        } catch (RuntimeException e) {
            log.warn("Kişiye bildir satırı gönderilemedi (satır {}): {}", r.id(), e.toString());
            if (pending(pushState)) {
                pushState = OnCallRoutineShareStore.C_FAILED;
                pushReason = "ERROR";
            }
            if (pending(mailState) || OnCallRoutineShareStore.C_SENDING.equals(mailState)) {
                mailState = OnCallRoutineShareStore.C_FAILED;
                mailReason = "ERROR";
                if (logId == null) {
                    logId = saveLog(trigger, r.userName(), null, subject == null ? fallbackSubject() : subject,
                            "FAILED: " + e.getClass().getSimpleName(), null);
                }
            }
            try {
                shares.finish(r.id(), claimedAt, mailState, mailReason, mailStatus, mailAt, logId, pushState, pushReason,
                        OnCallRoutineStore.ts(now()));
            } catch (RuntimeException ignored) {
                // iddia SENDING kalır → 15 dk sonra UNKNOWN (yeniden gönderilmez)
            }
            return false;
        }
    }

    static boolean pending(String state) {
        return OnCallRoutineShareStore.C_PENDING.equals(state);
    }

    boolean routineDeleted(Long teamId) {
        try {
            OnCallRoutineStore.TeamRow row = store.team(teamId);
            return row != null && row.deleted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    OnCallRoutineShareMail.Share info(ShareRow s, RecipientRow r, String teamName, List<OnCallRoutineShareMail.Reply> replies,
                                      int replyCount) {
        return new OnCallRoutineShareMail.Share(s.kind(), s.sourceKind(), teamName, s.teamId(), s.day(), s.title(), s.severity(),
                s.excerpt(), s.message(), s.senderName(), r.external(), s.problemId(), r.id(), replies, replyCount, baseUrl());
    }

    /** Push; dönüş {durum, neden}. Anahtar alıcı satırına bağlı (aynı satır iki kez push almaz). */
    String[] sendPush(ShareRow s, RecipientRow r, AppUser u, String teamName, boolean reminder) {
        if (push == null) return new String[] {OnCallRoutineShareStore.C_SKIPPED, "PUSH_OFF"};
        try {
            if (!push.enabled()) return new String[] {OnCallRoutineShareStore.C_SKIPPED, "PUSH_OFF"};
            if (u.getUsername() == null || u.getUsername().isBlank()) {
                return new String[] {OnCallRoutineShareStore.C_SKIPPED, "NO_USERNAME"};
            }
            int limit = push.messageCharLimit();
            String tr, en, key, trigger;
            if (reminder) {
                tr = OnCallRoutineShareMail.pushReminder(teamName, s.senderName(), false, limit);
                en = OnCallRoutineShareMail.pushReminder(teamName, s.senderName(), true, limit);
                key = "or-share-rem:" + r.id();
                trigger = OnCallRoutineCodes.TRIGGER_SHARE_REMINDER;
            } else if (OnCallRoutineCodes.SHARE_REPLY.equals(s.kind())) {
                tr = OnCallRoutineShareMail.pushReply(teamName, s.senderName(), false, limit);
                en = OnCallRoutineShareMail.pushReply(teamName, s.senderName(), true, limit);
                key = "or-share:" + r.id();
                trigger = OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY;
            } else {
                tr = OnCallRoutineShareMail.push(s.kind(), s.sourceKind(), teamName, s.senderName(), s.severity(), false, limit);
                en = OnCallRoutineShareMail.push(s.kind(), s.sourceKind(), teamName, s.senderName(), s.severity(), true, limit);
                key = "or-share:" + r.id();
                trigger = triggerOf(s.kind());
            }
            String dn = u.getDisplayName() != null && !u.getDisplayName().isBlank() ? u.getDisplayName() : u.getUsername();
            String skip = UserPushRecipientResolver.preferenceSkip(u, "WARNING", null, now());
            UserPushService.DirectRecipient dr = new UserPushService.DirectRecipient(u.getUsername().trim(), dn,
                    Boolean.TRUE.equals(u.getPushOptOut()), u.getPushLang(), skip);
            Map<String, Object> res = push.enqueueDirectLocalized(List.of(dr), r.teamId(), trigger, "WARNING",
                    OnCallRoutineCodes.PUSH_TYPE, teamName, new UserPushService.LocalizedText(tr, en), key);
            int q = res != null && res.get("queued") instanceof Number n ? n.intValue() : 0;
            if (q > 0) return new String[] {OnCallRoutineShareStore.C_SENT, null};
            String reason = Boolean.TRUE.equals(u.getPushOptOut()) ? "OPTED_OUT" : skip != null ? "PREFERENCE" : "SKIPPED";
            return new String[] {OnCallRoutineShareStore.C_SKIPPED, reason};
        } catch (RuntimeException e) {
            log.warn("Kişiye bildir push'u kuyruğa alınamadı (satır {}): {}", r.id(), e.toString());
            return new String[] {OnCallRoutineShareStore.C_FAILED, "ERROR"};
        }
    }

    String sendMail(String to, String subject, MailDoc.Mail m) {
        if (email == null) return "SKIPPED: e-posta servisi yok";
        String st;
        try {
            st = email.sendHtml(new String[] {to.trim()}, null, subject, m.html(), m.text(), null, false, null);
        } catch (RuntimeException e) {
            st = "FAILED: " + e.getClass().getSimpleName();
            log.warn("Kişiye bildir e-postası gönderilemedi: {}", e.toString());
        }
        String out = st == null ? "FAILED: sonuç yok" : st;
        log.info("Nöbet rutini kişiye bildir e-postası: alıcı={} durum={}", SecretMask.maskEmail(to), out);
        return out;
    }

    static String mailStateOf(String status) {
        if (status == null) return OnCallRoutineShareStore.C_FAILED;
        if (status.startsWith("SENT")) return OnCallRoutineShareStore.C_SENT;
        if (status.startsWith("QUEUED")) return OnCallRoutineShareStore.C_QUEUED;
        if (status.startsWith("SKIPPED")) return OnCallRoutineShareStore.C_SKIPPED;
        return OnCallRoutineShareStore.C_FAILED;
    }

    static String triggerOf(String kind) {
        if (kind == null) return OnCallRoutineCodes.TRIGGER_SHARE;
        return switch (kind) {
            case OnCallRoutineCodes.SHARE_ASSIGN -> OnCallRoutineCodes.TRIGGER_PROBLEM_ASSIGNED;
            case OnCallRoutineCodes.SHARE_RESOLVED -> OnCallRoutineCodes.TRIGGER_PROBLEM_RESOLVED;
            case OnCallRoutineCodes.SHARE_REPLY -> OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY;
            default -> OnCallRoutineCodes.TRIGGER_SHARE;
        };
    }

    /** Ön karar / kapı nedeninin günlük metni (SKIPPED — gönderilmedi; FAILED değil). */
    static String skipText(String reason) {
        if (reason == null) return "SKIPPED";
        return switch (reason) {
            case "NO_EMAIL" -> "SKIPPED: kişinin e-posta adresi yok";
            case "MAIL_UNAVAILABLE" -> "SKIPPED: e-posta servisi yok";
            case "MAINTENANCE" -> "SKIPPED: sistem bakımı";
            case "INACTIVE" -> "SKIPPED: pasif kullanıcı";
            case "NOT_FOUND" -> "SKIPPED: kişi ya da kayıt bulunamadı";
            case "ROUTINE_DELETED" -> "SKIPPED: rutin silindi";
            case "MODULE_HIDDEN" -> "SKIPPED: modül bu takım için kapalı";
            default -> "SKIPPED: " + reason;
        };
    }

    static String pushNote(String state, String reason) {
        if (state == null) return "";
        return switch (state) {
            case OnCallRoutineShareStore.C_SENT -> " · push kuyruğa alındı";
            case OnCallRoutineShareStore.C_FAILED -> " · push başarısız";
            case OnCallRoutineShareStore.C_SKIPPED -> " · push atlandı (" + (reason == null ? "—" : reason) + ")";
            default -> "";
        };
    }

    static String personName(AppUser u, RecipientRow r) {
        if (u != null) {
            return OnCallRoutineService.displayNameOf(u.getUsername(), u.getDisplayName(), u.getFirstName(), u.getLastName());
        }
        return r == null ? null : r.userName();
    }

    static String fallbackSubject() {
        return "[Site Monitor] Nöbet rutini: kişiye bildir";
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yanıt özeti (Z5)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    int sendDigests(Instant now, BooleanSupplier stop) {
        String nowTs = OnCallRoutineStore.ts(now);
        List<RecipientRow> due = shares.dueDigests(nowTs, MAX_DIGESTS);
        if (due.isEmpty()) return 0;
        // (sorun, kişi) başına bir e-posta — grup TOPLUCA sahiplenilir (iki pod grubu bölüştürüp iki posta üretmez)
        Map<String, RecipientRow> groups = new LinkedHashMap<>();
        for (RecipientRow r : due) groups.putIfAbsent(r.problemId() + ":" + r.userId(), r);
        int n = 0;
        for (RecipientRow g : groups.values()) {
            if (stopped(stop)) break;
            try {
                if (sendDigest(g.problemId(), g.userId(), nowTs)) n++;
            } catch (RuntimeException e) {
                log.warn("Kişiye bildir yanıt özeti gönderilemedi: {}", e.toString());
            }
        }
        return n;
    }

    static final int MAX_GROUP = 200;

    /**
     * Grup iddiası (2026-12-03): sorun satırının kilidi altında grubun zamanı gelmiş özet satırları TEK koşullu UPDATE ile
     * SENDING olur. Aynı grubu sahiplenmeye çalışan ikinci pod kilidi bekler, sonra bekleyen satır bulamaz — tek posta.
     * Kilit sırası sorun → alıcı satırları (yanıt ekleme ve atama ile aynı). İşlem yalnız iddiayı kapsar; posta işlem dışında.
     */
    List<RecipientRow> claimDigestGroup(Long problemId, Long userId, String nowTs, String at) {
        if (txm == null) return claimDigestRows(problemId, userId, nowTs, at);
        List<RecipientRow> out = new TransactionTemplate(txm).execute(st -> {
            if (problemId != null) store.lockProblem(problemId);
            return claimDigestRows(problemId, userId, nowTs, at);
        });
        return out == null ? List.of() : out;
    }

    private List<RecipientRow> claimDigestRows(Long problemId, Long userId, String nowTs, String at) {
        List<Long> ids = shares.dueDigestIds(problemId, userId, nowTs, MAX_GROUP);
        if (ids.isEmpty()) return List.of();
        Instant nowI = parseTs(nowTs);
        if (nowI != null && problemId != null) {
            String recent = OnCallRoutineStore.ts(nowI.minus(OnCallRoutineCodes.REPLY_MAIL_GAP));
            // Aynı kişi × sorun için ana gönderimi süren canlı bir yanıt varsa özet onu bekler — ikisi tek postaya girer
            // (inceleme #9). Bekleme sınırlı: o satır saniyeler içinde DONE olur ya da 10 dk sonra canlı sayılmaz.
            if (shares.pendingReplySibling(problemId, userId, recent)) return List.of();
            // Son 10 dakikada bu kişiye bu sorun için yanıt postası gittiyse özet son posta + 10 dk'ya kayar
            String last = shares.lastReplyMailAt(problemId, userId, recent);
            Instant lastI = parseTs(last);
            if (lastI != null) {
                Instant next = lastI.plus(OnCallRoutineCodes.REPLY_MAIL_GAP);
                if (nowI.isBefore(next)) {
                    shares.postponeDigestIds(ids, OnCallRoutineStore.ts(next));
                    return List.of();
                }
            }
        }
        int n = shares.claimDigestIds(ids, at);
        if (n <= 0) return List.of();
        return n == ids.size() ? shares.recipientsByIds(ids) : shares.claimedDigestRows(ids, at);
    }

    static Instant parseTs(String ts) {
        if (ts == null) return null;
        try {
            return Instant.parse(ts.endsWith("Z") ? ts : ts + "Z");
        } catch (RuntimeException e) {
            return null;
        }
    }

    boolean sendDigest(Long problemId, Long userId, String nowTs) {
        String at = OnCallRoutineStore.ts(now());
        List<RecipientRow> mine = claimDigestGroup(problemId, userId, nowTs, at);
        if (mine.isEmpty()) return false;
        RecipientRow first = mine.get(0);
        String state = OnCallRoutineShareStore.C_FAILED, reason = "ERROR", status = null;
        Long logId = null;
        String subject = fallbackSubject();
        try {
            Map<Long, ShareRow> byId = shares.shares(mine.stream().map(RecipientRow::shareId).toList());
            Set<Long> commentIds = new HashSet<>();
            for (ShareRow s : byId.values()) if (s.commentId() != null) commentIds.add(s.commentId());
            List<CommentRow> comments = shares.commentsByIds(commentIds);
            ShareRow s0 = byId.get(first.shareId());
            Team team = teams.findById(first.teamId()).orElse(null);
            AppUser u = OnCallRoutineShareUsers.one(users, first.userId());
            ProblemRow pr = first.problemId() == null ? null : store.problem(first.problemId());
            boolean en = u != null && "en".equalsIgnoreCase(u.getPushLang());
            String teamName = team == null ? null : team.getName();
            List<OnCallRoutineShareMail.Reply> replies = new ArrayList<>();
            for (CommentRow c : comments) replies.add(new OnCallRoutineShareMail.Reply(c.authorName(), c.createdAt(), c.body()));
            ShareRow base = s0 == null ? null : new ShareRow(s0.id(), s0.teamId(), OnCallRoutineCodes.SHARE_REPLY, s0.sourceKind(),
                    s0.problemId(), s0.itemId(), s0.taskId(), s0.day(), pr == null ? s0.title() : pr.taskTitle(),
                    pr == null ? s0.severity() : pr.severity(), null, null, null, null, null, null, s0.createdAt());
            if (base != null) subject = OnCallRoutineShareMail.subject(info(base, first, teamName, replies, replies.size()), en);
            String gate = null;
            if (base == null || team == null || u == null || pr == null) gate = "NOT_FOUND";
            else if (!Boolean.TRUE.equals(u.getActive())) gate = "INACTIVE";
            else if (routineDeleted(first.teamId())) gate = "ROUTINE_DELETED";
            else if (!visible(first.teamId())) gate = "MODULE_HIDDEN";
            else if (replies.isEmpty()) gate = "NOT_FOUND";
            if (gate != null) {
                state = OnCallRoutineShareStore.C_SKIPPED;
                reason = gate;
                status = skipText(gate);
                logId = saveLog(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY, personName(u, first), u == null ? null : u.getEmail(),
                        subject, status, null);
            } else if (!OnCallRoutineShareService.emailUsable(u.getEmail())) {
                state = OnCallRoutineShareStore.C_SKIPPED;
                reason = "NO_EMAIL";
                status = skipText(reason);
                logId = saveLog(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY, personName(u, first), u.getEmail(), subject, status, null);
            } else {
                MailDoc.Mail m = OnCallRoutineShareMail.mail(info(base, first, teamName, replies, replies.size()), en);
                status = sendMail(u.getEmail(), subject, m);
                state = mailStateOf(status);
                reason = OnCallRoutineShareStore.C_SKIPPED.equals(state) ? "SKIPPED" : null;
                logId = saveLog(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY, personName(u, first), u.getEmail(), subject, status, m.html());
            }
        } catch (RuntimeException e) {
            log.warn("Kişiye bildir yanıt özeti hazırlanamadı: {}", e.toString());
            status = "FAILED: " + e.getClass().getSimpleName();
            if (logId == null) logId = saveLog(OnCallRoutineCodes.TRIGGER_PROBLEM_REPLY, first.userName(), null, subject, status, null);
        }
        for (RecipientRow r : mine) {
            try {
                shares.finishDigest(r.id(), at, state, reason, status, logId);
            } catch (RuntimeException e) {
                log.debug("Yanıt özeti satırı yazılamadı (UNKNOWN'a düşer): {}", e.toString());
            }
        }
        return OnCallRoutineShareStore.C_SENT.equals(state) || OnCallRoutineShareStore.C_QUEUED.equals(state);
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Hatırlatma (Z3)
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    int remind(Instant now, BooleanSupplier stop) {
        List<RecipientRow> rows = shares.remindCandidates(OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.SHARE_REMIND_WINDOW)),
                OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.SHARE_REMIND_AFTER)), MAX_REMINDERS);
        if (rows.isEmpty()) return 0;
        // Sorunların güncel durumu tek sorguda: çözülen sorun ya da başkasına geçmiş atama hatırlatılmaz. Okunamazsa bu tur
        // hiçbir hatırlatma gönderilmez (eski bir hatırlatma yanlışlıkla gitmesin; sonraki tur yeniden dener).
        Set<Long> problemIds = new HashSet<>();
        for (RecipientRow r : rows) if (r.problemId() != null) problemIds.add(r.problemId());
        Map<Long, Object[]> states;
        try {
            states = shares.problemStates(problemIds);
        } catch (RuntimeException e) {
            log.debug("Hatırlatma için sorun durumları okunamadı (sonraki tur): {}", e.toString());
            return 0;
        }
        boolean muted = muted();
        int n = 0;
        Map<Long, Set<Long>> memberCache = new HashMap<>();
        for (RecipientRow r : rows) {
            if (stopped(stop)) break;
            try {
                if (obsoleteReminder(r, states)) {
                    shares.skipReminder(r.id(), OnCallRoutineShareStore.REMIND_SKIPPED);
                    continue;
                }
                // Üyelik O AN yeniden okunur (2026-12-11): paylaşımda takım dışı olup sonra takıma giren normal üye gibi
                // hatırlatılır; takımdan çıkan (ya da hiç girmeyen) rutini açamaz → NO_ACCESS. Okunamazsa paylaşım anındaki işaret.
                Boolean member = memberNow(r.teamId(), r.userId(), memberCache);
                boolean isMember = member == null ? !r.external() : member;
                if (!isMember) {
                    shares.skipReminder(r.id(), OnCallRoutineShareStore.REMIND_NO_ACCESS);
                    continue;
                }
                if (muted) {
                    // Bakım: iddia yok; TEK iz (bakım bitince bir kez gönderilir)
                    if (r.remindState() == null && shares.markReminderMuted(r.id()) == 1) {
                        ShareRow s = shares.share(r.shareId());
                        Team team = teams.findById(r.teamId()).orElse(null);
                        String subject = s == null ? fallbackSubject()
                                : OnCallRoutineShareMail.subject(info(s, r, team == null ? null : team.getName(), List.of(), 0), false);
                        saveLog(OnCallRoutineCodes.TRIGGER_SHARE_REMINDER, r.userName(), null, subject, skipText("MAINTENANCE"), null);
                    }
                    continue;
                }
                String at = OnCallRoutineStore.ts(now());
                if (shares.claimReminder(r.id(), at) != 1) continue;
                String state = OnCallRoutineShareStore.C_SKIPPED;
                try {
                    ShareRow s = shares.share(r.shareId());
                    Team team = teams.findById(r.teamId()).orElse(null);
                    AppUser u = OnCallRoutineShareUsers.one(users, r.userId());
                    if (s != null && team != null && u != null && Boolean.TRUE.equals(u.getActive()) && !routineDeleted(r.teamId())) {
                        // Alıcı öğeyi açamıyorsa (modül takıma gizli, rolü rutini okuyamıyor) hatırlatma üretilmez
                        if (canOpen(r, u, true)) {   // üyelik yukarıda o anki hâliyle denetlendi
                            String[] res = sendPush(s, r, u, team.getName(), true);
                            state = res[0];
                        } else {
                            state = OnCallRoutineShareStore.REMIND_NO_ACCESS;
                        }
                    }
                } finally {
                    shares.finishReminder(r.id(), at, state);
                }
                if (OnCallRoutineShareStore.C_SENT.equals(state)) n++;
            } catch (RuntimeException e) {
                log.warn("Kişiye bildir hatırlatması gönderilemedi (satır {}): {}", r.id(), e.toString());
            }
        }
        return n;
    }

    /**
     * Hatırlatma artık anlamsız mı: sorunun kaydı yok, sorun ÇÖZÜLDÜ ya da (atama satırında) sorumlu artık bu kişi değil.
     * Görev / gün notu bildirimlerinin sorunu yoktur — onlar için hep anlamlı.
     */
    static boolean obsoleteReminder(RecipientRow r, Map<Long, Object[]> states) {
        if (r.problemId() == null) return false;
        Object[] st = states == null ? null : states.get(r.problemId());
        if (st == null) return true;
        if (OnCallRoutineCodes.PROBLEM_RESOLVED.equals(st[0])) return true;
        return OnCallRoutineCodes.SHARE_ASSIGN.equals(r.kind()) && !java.util.Objects.equals(st[1], r.userId());
    }

    // ═══════════════════════════════════════════════════════════════════════════════════════════
    // Yarıda kalan iddialar
    // ═══════════════════════════════════════════════════════════════════════════════════════════

    int sweepStale(Instant now) {
        String before = OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.STALE_SENDING));
        int n = 0;
        for (RecipientRow r : shares.staleSending(before, MAX_STALE)) {
            try {
                if (shares.markUnknown(r.id(), r.claimedAt(), OnCallRoutineStore.ts(now())) != 1) continue;
                n++;
                // E-posta yalnız ön kararı PENDING olan satırda denenmiş olabilir; WAIT (özet bekliyordu) / SKIPPED satırda
                // posta hiç denenmedi — "posta hatası" izi yazılmaz
                traceUnknown(r, r.claimedAt(), pending(r.mailState()), false);
            } catch (RuntimeException e) {
                log.debug("Yarıda kalmış bildirim satırı kapatılamadı: {}", e.toString());
            }
        }
        for (RecipientRow r : shares.staleDigests(before, MAX_STALE)) {
            try {
                if (shares.markDigestUnknown(r.id(), r.mailAt()) != 1) continue;
                n++;
                traceUnknown(r, r.mailAt(), true, true);
            } catch (RuntimeException e) {
                log.debug("Yarıda kalmış yanıt özeti kapatılamadı: {}", e.toString());
            }
        }
        for (RecipientRow r : shares.staleReminders(before, MAX_STALE)) {
            try {
                if (shares.finishReminder(r.id(), r.remindedAt(), OnCallRoutineShareStore.C_UNKNOWN) == 1) n++;
            } catch (RuntimeException e) {
                log.debug("Yarıda kalmış hatırlatma kapatılamadı: {}", e.toString());
            }
        }
        return n;
    }

    /** Yarıda kalan satırda e-posta HİÇ denenmediyse (özet bekliyordu / ön kararla atlanmıştı) iz metni — başarısızlık değil. */
    static final String UNKNOWN_NO_MAIL_TRACE = "SKIPPED: sonuç bilinmiyor — gönderen pod durdu; e-posta gönderilmedi";

    /**
     * UNKNOWN izi (tek satır). İddia anından beri AYNI kişiye (adres) aynı tetik + konuyla satır yazılmışsa — pod göndermiş,
     * sonucu yazamamış — yazılmaz; aynı konulu başka bir alıcının satırı bu kişiyi "izlenmiş" saymaz. Yanıt özetinde konu
     * yanıt sayısına göre değiştiğinden ({@code byAddressOnly}) tetik + adres + zaman yeter.
     *
     * @param mailAttempted e-posta denenmiş olabilir mi (değilse metin {@link #UNKNOWN_NO_MAIL_TRACE}, "posta hatası" değil)
     */
    void traceUnknown(RecipientRow r, String claimedAt, boolean mailAttempted, boolean byAddressOnly) {
        String trigger = triggerOf(r.kind());
        String subject = fallbackSubject();
        String address = "";
        String name = r.userName();
        try {
            AppUser u = OnCallRoutineShareUsers.one(users, r.userId());
            if (u != null) {
                address = u.getEmail() == null ? "" : u.getEmail().trim();
                name = personName(u, r);
            }
            ShareRow s = shares.share(r.shareId());
            Team team = teams.findById(r.teamId()).orElse(null);
            boolean en = u != null && "en".equalsIgnoreCase(u.getPushLang());
            if (s != null) subject = OnCallRoutineShareMail.subject(info(s, r, team == null ? null : team.getName(), List.of(), 0), en);
        } catch (RuntimeException ignored) {
            // genel konu, adres yok
        }
        boolean traced = false;
        try {
            traced = claimedAt != null && (byAddressOnly
                    ? notificationLogs.existsByTriggerAndRecipientEmailAndSentAtGreaterThanEqual(trigger, address, claimedAt)
                    : notificationLogs.existsByTriggerAndSubjectAndRecipientEmailAndSentAtGreaterThanEqual(trigger, subject, address,
                    claimedAt));
        } catch (RuntimeException ignored) {
            // okunamazsa iz yazılır
        }
        if (traced) return;
        String status = mailAttempted ? UNKNOWN_TRACE
                : UNKNOWN_NO_MAIL_TRACE + (OnCallRoutineShareStore.C_SKIPPED.equals(r.mailState()) && r.mailReason() != null
                        ? " (" + r.mailReason() + ")" : "");
        saveLog(trigger, name, address, subject, status, null);
    }

    // ── Günlük ───────────────────────────────────────────────────────────────────────────────

    Long saveLog(String trigger, String name, String address, String subject, String status, String html) {
        try {
            NotificationLog n = new NotificationLog();
            n.setAlertEventId(0L);
            n.setSentAt(OnCallRoutineStore.ts(now()));
            n.setRecipientName(name);
            n.setRecipientEmail(address == null ? "" : address.trim());
            n.setRecipientRole(ROLE);
            n.setSubject(subject);
            n.setMessage(html);
            n.setEmailStatus(status);
            n.setWebhookStatus("SKIPPED");
            n.setTrigger(trigger);
            if (email != null) n.setEmailFrom(email.getEmailFrom());
            NotificationLog saved = notificationLogs.save(n);
            return saved == null ? null : saved.getId();
        } catch (RuntimeException e) {
            log.warn("Kişiye bildir günlük satırı yazılamadı: {}", e.toString());
            return null;
        }
    }
}
