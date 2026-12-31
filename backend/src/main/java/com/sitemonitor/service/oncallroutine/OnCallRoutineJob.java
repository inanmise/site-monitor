package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.oncallroutine.OnCallRoutineCalendar.Period;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.DayRow;
import com.sitemonitor.service.schedule.SideJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Nöbet rutini işi (2026-11-26, §5.1): yarıda kalan bildirimler, tamamlama bildirimleri, hatırlatmalar, gün / hafta / ay
 * kapanışı ve devir özeti. Ucuz kapı (≤ 3 {@code exists}, kilitsiz) → gövde pod'un YAN İŞ koşucusunda
 * ({@code SideJob.fixedDelay}) → küme kilidi {@code oncall-routine}. Kapanışta yeni adım başlamaz ({@code closing} ya da
 * {@code sideJobsStopping}). Her takım kendi denemesinde; tur asla fırlatmaz. Sınırlar: ≤ 500 takım, ≤ 50 gün kapanışı / tur.
 */
@Slf4j
@Component
public class OnCallRoutineJob {

    /** Etkin olmayan (borçlu) takım adayları tur başına en çok bu kadar (kimlik sorgusu). */
    static final int MAX_TEAMS = 500;
    /**
     * Etkin takımlar kimlik anahtarı sayfalarıyla işlenir (inceleme 2026-12-24 — ilk 500 takım dışındakiler sessizce
     * işlenmiyordu): sayfa başına bağlam bir kez kurulur, gün kapanışı ön okumaları sayfa başına TEK sorgudur.
     */
    static final int TEAM_PAGE = 200;
    /** Tur başına en çok bu kadar sayfa (≤ 5000 takım). Kesilirse sonraki tur kaldığı yerden sürer (pod başına imleç). */
    static final int MAX_TEAM_PAGES = 25;
    /** Takım sayfalarının tur başına süre bütçesi; aşılınca tur keser, sonraki tur imleçten sürer (WARN). */
    static final Duration TEAM_BUDGET = Duration.ofSeconds(45);
    static final int MAX_DAY_CLOSES = 50;
    static final int MAX_PERIOD_CLOSES = 100;
    static final int WEEKS_BACK = 5;
    static final int MONTHS_BACK = 2;
    /** Gün kapanışı ertesi gün bu saatten sonra (İstanbul). */
    static final LocalTime CLOSE_AFTER = LocalTime.of(0, 30);
    /**
     * Gün kapanışının en çok ne kadar geriye yetiştiği (2026-12-11): iş bundan uzun durmuşsa daha eski günler kapanmaz
     * (sınırlı tarama). Kalıcı işaret ({@code day_closed_through}) bu sınır içinde geç kapanışı sağlar.
     */
    static final int MAX_CATCHUP_DAYS = 60;

    private final OnCallRoutineStore store;
    private final OnCallRoutineService svc;
    private final OnCallRoutineNotifier notifier;

    @Autowired(required = false) SchedulerService scheduler;
    /** "Kişiye bildir" gönderici (2026-12-02) — yoksa (dilim testleri) atlanır. */
    @Autowired(required = false) OnCallRoutineShareSender shareSender;
    /** Sorun çözüm süresi bildirimleri (2026-12-11, paket B) — takım ayarı kapalıyken hiçbir şey okumaz. */
    @Autowired(required = false) OnCallRoutineProblemSla problemSla;
    /** Otomatik tamamlama (N-B, varsayılan kapalı; takım ayarı + görev bazında açılır). */
    @Autowired(required = false) OnCallRoutineAutoComplete autoComplete;
    /** Otomatik tamamlamanın tur başına değerlendirme bütçesi (sayfalar arasında ortak; her turda yenilenir). */
    private volatile int[] autoBudget = {OnCallRoutineAutoComplete.PER_TICK};

    @Value("${site.monitor.oncall-routine.tick-ms:60000}")
    long tickMs = 60_000;

    Clock clock = Clock.systemUTC();

    private volatile boolean closing;
    /** Kesilen turun kaldığı yer (pod başına; null = baştan). Sonraki tur bu kimlikten SONRAKİ takımlardan başlar. */
    private volatile Long resumeAfter;
    /** Kesilme uyarısının son yazıldığı an (dakikada en çok bir WARN). */
    private volatile long lastCutWarnMs;
    /** Sayfa hatası uyarısının son yazıldığı an (dakikada en çok bir WARN; arada atlananlar sayılır). */
    private volatile long lastPageWarnMs;
    private final java.util.concurrent.atomic.AtomicInteger suppressedPageWarns = new java.util.concurrent.atomic.AtomicInteger();
    /** Süre ölçümü (test seam): artan nanosaniye. */
    java.util.function.LongSupplier nanoClock = System::nanoTime;

    /** Bu pod'da kapatılmış hafta / ay dönemleri (yeniden başlatmada bir kez daha koşar — işlem eşgüçlü). */
    private final Set<String> closedPeriods = ConcurrentHashMap.newKeySet();

    public OnCallRoutineJob(OnCallRoutineStore store, OnCallRoutineService svc, OnCallRoutineNotifier notifier) {
        this.store = store;
        this.svc = svc;
        this.notifier = notifier;
    }

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        closing = true;
    }

    boolean stopping() {
        if (closing) return true;
        try {
            return scheduler != null && scheduler.sideJobsStopping();
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${site.monitor.oncall-routine.tick-ms:60000}",
               initialDelayString = "${site.monitor.oncall-routine.initial-delay-ms:90000}")
    public void scheduledTick() {
        if (closing) return;
        if (!anyWork(clock.instant())) return;
        SchedulerService s = scheduler;
        if (s == null) {
            tickAndLog();
            return;
        }
        Runnable body = () -> {
            if (!closing) s.runWithSchedulerLock(OnCallRoutineCodes.LOCK_NAME, this::tickAndLog);
        };
        if (!s.offloadSideJob(SideJob.fixedDelay(OnCallRoutineCodes.LOCK_NAME, tickMs, body))) body.run();
    }

    /** Ucuz kapı: etkin takım VAR ya da yarıda kalmış sahiplenme ya da bildirilmemiş tamamlama. */
    boolean anyWork(Instant now) {
        try {
            if (store.anyEnabled()) return true;
            // Duraklatılmış / silinmiş rutinin gün sonu ETKİN bulduğu günler ve dönemler hâlâ kapanabilir (2026-12-11);
            // tek satırlık kimlik sorgusu (perf 2026-12-11). Dönem borcu sütunu henüz yoksa (ilk açılış) yalnız gün borcuna bakılır.
            if (anyCloseCandidate()) return true;
            if (shareSender != null && shareSender.anyWork(now)) return true;
            if (store.existsStaleSending(OnCallRoutineStore.ts(now.minus(OnCallRoutineCodes.STALE_SENDING)))) return true;
            return store.existsPendingNotice(OnCallRoutineStore.ts(now.minus(Duration.ofHours(OnCallRoutineCodes.NOTICE_WINDOW_HOURS))));
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini ön kapısı okunamadı (tablo henüz yok?): {}", e.toString());
            return false;
        }
    }

    /**
     * Tamamlama sonrası bildirimi hemen dener — kilitsiz yan iş (her bildirim sahiplenmeyle korunur; ada göre birleştirilir).
     * Koşucu yoksa / üstlenmezse sonraki tur gönderir (≤ 60 sn); isteği asla bekletmez.
     */
    public void kick() {
        if (closing) return;
        SchedulerService s = scheduler;
        if (s == null) return;
        try {
            s.offloadSideJob(SideJob.heavy(OnCallRoutineCodes.NOTIFY_JOB_NAME, () -> {
                if (!closing) notifier.sendPendingCompletions(clock.instant(), this::stopping);
                if (!closing && shareSender != null) shareSender.process(clock.instant(), this::stopping);
            }));
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini bildirim tetiği kuyruğa alınamadı (sonraki tur gönderir): {}", e.toString());
        }
    }

    public record TickResult(int stale, int completions, int reminders, int closedDays, int closedPeriods, int handovers) { }

    private void tickAndLog() {
        TickResult r = tick(clock.instant());
        if (r.stale() + r.completions() + r.reminders() + r.closedDays() + r.handovers() > 0) {
            log.info("Nöbet rutini turu: {} yarıda kalmış, {} tamamlama bildirimi, {} hatırlatma, {} gün kapanışı, {} dönem, {} devir",
                    r.stale(), r.completions(), r.reminders(), r.closedDays(), r.closedPeriods(), r.handovers());
        }
    }

    /** Tek tur (kilit çağıranda). Asla fırlatmaz. */
    public TickResult tick(Instant now) {
        int stale = 0, completions = 0, reminders = 0, closedDays = 0, periods = 0, handovers = 0;
        try {
            stale = notifier.sweepStale(now);
            if (stopping()) return new TickResult(stale, 0, 0, 0, 0, 0);
            completions = notifier.sendPendingCompletions(now, this::stopping);
            if (stopping()) return new TickResult(stale, completions, 0, 0, 0, 0);
            // 2b) "Kişiye bildir" — rutini etkin takım olmasa da (silinmiş / duraklatılmış rutinin yanıtları) bekleyenler gider
            if (shareSender != null) {
                try {
                    OnCallRoutineShareSender.Result sr = shareSender.process(now, this::stopping);
                    if (sr.total() > 0) {
                        log.info("Kişiye bildir: {} gönderim, {} yanıt özeti, {} hatırlatma, {} yarıda kalmış", sr.sent(), sr.digests(),
                                sr.reminders(), sr.stale());
                    }
                } catch (RuntimeException e) {
                    log.warn("Kişiye bildir gönderimi koşamadı: {}", e.toString());
                }
                if (stopping()) return new TickResult(stale, completions, 0, 0, 0, 0);
            }
            // Etkin olmayan ama gün / dönem kapanışı borcu kalabilecek takımlar (duraklatıldı / silindi): YALNIZ kapanışlara
            // girer. Yalnız kimlik okunur (perf 2026-12-11).
            java.util.LinkedHashSet<Long> owingIds = new java.util.LinkedHashSet<>(dayCloseCandidates());
            owingIds.addAll(periodCloseCandidates());
            int[] budget = {MAX_DAY_CLOSES};
            int[] periodBudget = {MAX_PERIOD_CLOSES};
            int[] slaBudget = {OnCallRoutineProblemSla.SEND_MAX};
            autoBudget = new int[]{OnCallRoutineAutoComplete.PER_TICK};
            // 3–6) Etkin takımlar: kimlik sayfaları (tam satır yalnız sayfadaki takımlar için, bağlam sayfa başına bir kez)
            long deadline = nanoClock.getAsLong() + TEAM_BUDGET.toNanos();
            Long after = resumeAfter;
            Long lastDone = null;
            boolean cut = false;
            int pages = 0;
            while (!stopping()) {
                if (pages >= MAX_TEAM_PAGES || nanoClock.getAsLong() > deadline) {
                    cut = true;
                    break;
                }
                List<Long> ids;
                try {
                    ids = store.enabledTeamIds(after, TEAM_PAGE);
                } catch (RuntimeException e) {
                    // Kimlikler okunamadı: tur keser, imleç SIFIRLANIR (aşağıda — kesilme sayılmaz) → sonraki tur baştan başlar;
                    // imleçten önceki takımlar aynı yerde düşen bir okuma yüzünden hiç işlenmeden kalmaz
                    pageWarn("Nöbet rutini takım sayfası okunamadı (takım " + after + " sonrası); sonraki tur baştan başlar", e);
                    break;
                }
                if (ids.isEmpty()) break;
                pages++;
                try {
                    List<TeamCtx> ctxs = svc.ctxs(ids);
                    int[] counts = processEnabledPage(ctxs, now, budget, periodBudget, slaBudget);
                    reminders += counts[0];
                    closedDays += counts[1];
                    periods += counts[2];
                    handovers += counts[3];
                } catch (RuntimeException e) {
                    // Bir sayfanın hatası turu durdurmaz: sayfa atlanır, imleç sayfanın ötesine geçer (sonraki sayfalar işlenir;
                    // atlanan sayfa sonraki turda yeniden denenir)
                    pageWarn("Nöbet rutini takım sayfası işlenemedi (takım " + ids.get(0) + "–" + ids.get(ids.size() - 1)
                            + "); sayfa atlandı, sonraki tur yeniden dener", e);
                }
                after = ids.get(ids.size() - 1);
                lastDone = after;
                if (ids.size() < TEAM_PAGE) break;
            }
            if (cut && lastDone != null) {
                resumeAfter = lastDone;
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastCutWarnMs > 60_000) {
                    lastCutWarnMs = nowMs;
                    log.warn("Nöbet rutini turu {} sayfadan sonra süre / sayfa sınırında kesildi; sonraki tur takım {} sonrasından sürer",
                            pages, lastDone);
                }
            } else if (!stopping()) {
                resumeAfter = null;
            }
            // Etkin olmayan borçlu takımlar: yalnız gün / dönem kapanışı (bütçeler etkin takımlarla ortak)
            if (!owingIds.isEmpty() && !stopping() && (budget[0] > 0 || periodBudget[0] > 0)) {
                List<TeamCtx> owingCtxs = svc.ctxs(new ArrayList<>(owingIds));
                CloseInputs in = closeInputs(owingCtxs, now);
                for (TeamCtx c : owingCtxs) {
                    if (stopping() || budget[0] <= 0) break;
                    try {
                        closedDays += closeDays(c, now, budget, in);
                    } catch (RuntimeException e) {
                        log.warn("Nöbet rutini gün kapanışı yapılamadı (takım {}): {}", c.teamId(), e.toString());
                    }
                }
                for (TeamCtx c : owingCtxs) {
                    if (stopping() || periodBudget[0] <= 0) break;
                    try {
                        periods += closePeriods(c, now, periodBudget);
                    } catch (RuntimeException e) {
                        log.warn("Nöbet rutini dönem kapanışı yapılamadı (takım {}): {}", c.teamId(), e.toString());
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini turu tamamlanamadı (sonraki tur yeniden dener): {}", e.toString());
        }
        return new TickResult(stale, completions, reminders, closedDays, periods, handovers);
    }

    /** Sayfa hatası uyarısı: dakikada en çok bir WARN (araya düşenler bir sonraki satırda sayılır). */
    private void pageWarn(String what, RuntimeException e) {
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastPageWarnMs > 60_000) {
            lastPageWarnMs = nowMs;
            int skipped = suppressedPageWarns.getAndSet(0);
            log.warn("{}{}: {}", what, skipped > 0 ? " (son dakikada " + skipped + " benzer uyarı daha)" : "", e.toString());
        } else {
            suppressedPageWarns.incrementAndGet();
        }
    }

    /**
     * Bir sayfa etkin takım: hatırlatmalar, çözüm süresi, gün kapanışı, dönem kapanışı, devir. Gün kapanışının ön okumaları
     * (kapanış durumu + son günlerin satırları) sayfa başına TEK sorgudur. Dönen: {hatırlatma, gün, dönem, devir}.
     */
    int[] processEnabledPage(List<TeamCtx> ctxs, Instant now, int[] budget, int[] periodBudget, int[] slaBudget) {
        int reminders = 0, closedDays = 0, periods = 0, handovers = 0;
        // Otomatik tamamlama (N-B): hatırlatmalardan ÖNCE — otomatik tamamlanan görev hatırlatmada bekleyen sayılmaz
        int[] auto = autoBudget;
        if (autoComplete != null && !stopping() && auto[0] > 0) {
            try {
                autoComplete.run(ctxs, now, this::stopping, auto);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini otomatik tamamlama koşamadı: {}", e.toString());
            }
        }
        for (TeamCtx c : ctxs) {
            if (stopping()) break;
            try {
                reminders += notifier.reminders(c, now);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini hatırlatması değerlendirilemedi (takım {}): {}", c.teamId(), e.toString());
            }
        }
        // Sorun çözüm süresi (paket B): yalnız ayarı açık takımlar; gönderim bütçesi TUR başına (sayfalar arasında ortak)
        if (problemSla != null && !stopping() && slaBudget[0] > 0) {
            try {
                int n = problemSla.run(ctxs, now, this::stopping, slaBudget);
                if (n > 0) log.info("Nöbet rutini çözüm süresi: {} bildirim", n);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini çözüm süresi taraması koşamadı: {}", e.toString());
            }
        }
        if (budget[0] > 0 && !stopping()) {
            CloseInputs in = closeInputs(ctxs, now);
            for (TeamCtx c : ctxs) {
                if (stopping() || budget[0] <= 0) break;
                try {
                    closedDays += closeDays(c, now, budget, in);
                } catch (RuntimeException e) {
                    log.warn("Nöbet rutini gün kapanışı yapılamadı (takım {}): {}", c.teamId(), e.toString());
                }
            }
        }
        for (TeamCtx c : ctxs) {
            if (stopping() || periodBudget[0] <= 0) break;
            try {
                periods += closePeriods(c, now, periodBudget);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini dönem kapanışı yapılamadı (takım {}): {}", c.teamId(), e.toString());
            }
        }
        for (TeamCtx c : ctxs) {
            if (stopping()) break;
            try {
                if (handover(c, now, budget)) handovers++;
            } catch (RuntimeException e) {
                log.warn("Nöbet devri değerlendirilemedi (takım {}): {}", c.teamId(), e.toString());
            }
        }
        // Gün özeti (kanal) + yönetici bildirimi (2026-12-24, N-C): yalnız takım ayarı açıksa; kapanıştan SONRA (aynı tur)
        for (TeamCtx c : ctxs) {
            if (stopping()) break;
            try {
                notifier.dayNotices(c, now);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini gün bildirimleri değerlendirilemedi (takım {}): {}", c.teamId(), e.toString());
            }
        }
        return new int[] {reminders, closedDays, periods, handovers};
    }

    /**
     * Gün kapanışı ön okumaları (bir sayfa takım): kapanış durumları ve [bugün − 8, dün] gün satırları — iki sorgu. Okunamazsa
     * null alanlar → {@link #closeDays} takım başına okur (eski yol).
     */
    record CloseInputs(Map<Long, OnCallRoutineStore.DayCloseState> states, LocalDate rowsFrom, Map<Long, Map<String, DayRow>> rows) {
        static final CloseInputs NONE = new CloseInputs(null, null, null);
    }

    CloseInputs closeInputs(List<TeamCtx> ctxs, Instant now) {
        List<Long> ids = new ArrayList<>();
        for (TeamCtx c : ctxs) if (c.templateVersion() > 0) ids.add(c.teamId());
        if (ids.isEmpty()) return CloseInputs.NONE;
        LocalDate today = OnCallRoutineCalendar.localDate(now);
        LocalDate from = today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS + 1L);
        Map<Long, OnCallRoutineStore.DayCloseState> states = null;
        Map<Long, Map<String, DayRow>> rows = null;
        try {
            states = store.dayCloseStates(ids);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini gün kapanışı durumları okunamadı (sütun henüz yok?): {}", e.toString());
        }
        try {
            rows = new HashMap<>();
            for (DayRow r : store.daysOfTeamsBetween(ids, from.toString(), today.minusDays(1).toString())) {
                rows.computeIfAbsent(r.teamId(), k -> new HashMap<>()).put(r.day(), r);
            }
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini gün satırları toplu okunamadı: {}", e.toString());
            rows = null;
        }
        return new CloseInputs(states, rows == null ? null : from, rows);
    }

    private List<Long> dayCloseCandidates() {
        try {
            return store.dayCloseCandidates(MAX_TEAMS);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini kapanış adayları okunamadı (sütun henüz yok?): {}", e.toString());
            return List.of();
        }
    }

    private List<Long> periodCloseCandidates() {
        try {
            return store.periodCloseCandidates(MAX_TEAMS);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini dönem kapanışı adayları okunamadı (sütun henüz yok?): {}", e.toString());
            return List.of();
        }
    }

    /** Gün ya da dönem borcu olan etkin olmayan takım var mı; dönem sütunu yoksa yalnız gün borcu. */
    private boolean anyCloseCandidate() {
        try {
            return store.anyCloseCandidate();
        } catch (RuntimeException e) {
            return !store.dayCloseCandidates(1).isEmpty();
        }
    }

    /**
     * Gün kapanışı (§5.4): etkinleşme gününden sonra, iş günü, gün sonunda duraklatılmamış / silinmemiş, kapanma anı geçmiş
     * ({@link #closeAt}: ertesi gün 00:30; gece yarısını geçen son vardiyada o vardiyanın bitişi + 30 dk).
     * Tarama [bugün − 8, bugün − 1] ve — kalıcı işaret ({@code day_closed_through}) daha gerideyse — işaretin
     * ertesinden başlar (en çok {@link #MAX_CATCHUP_DAYS} gün): iş 8 günden uzun durduysa kaçan günler geç de olsa kapanır.
     * Bir gün fazladan geriye bakılır: kullanıcının yeniden açtığı geçmiş gün düzenleme penceresinden ÇIKTIĞI gün kapanır
     * ({@link #closeDue}). Rutin sonradan duraklatılsa ya da silinse de gün sonu onu ETKİN bulmuş gün kapanır (2026-12-11):
     * duraklatma / silinme yalnız o günden SONRAKİ günleri kapsar; etkin olmayan takımlar da bu kapanışa girer
     * ({@link OnCallRoutineStore#dayCloseCandidates}). Yeniden etkinleştirmede kapanmadan kalan günler borç aralığıdır.
     */
    int closeDays(TeamCtx c, Instant now, int[] budget) {
        return closeDays(c, now, budget, CloseInputs.NONE);
    }

    /** {@link #closeDays} — ön okunmuş durum / satırlarla (sayfa başına toplu); eksikse takım için okunur. */
    int closeDays(TeamCtx c, Instant now, int[] budget, CloseInputs in) {
        if (c.templateVersion() <= 0) return 0;
        LocalDate today = OnCallRoutineCalendar.localDate(now);
        String since = c.row() == null ? null : c.row().enabledSince();
        OnCallRoutineStore.DayCloseState state = in.states() != null
                ? in.states().getOrDefault(c.teamId(), new OnCallRoutineStore.DayCloseState(null, null, List.of()))
                : dayCloseState(c.teamId());
        LocalDate marker = state == null ? null : day(state.closedThrough());
        LocalDate from = today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS + 1L);
        if (marker != null && marker.plusDays(1).isBefore(from)) from = marker.plusDays(1);
        LocalDate floor = today.minusDays(MAX_CATCHUP_DAYS);
        if (from.isBefore(floor)) from = floor;
        Map<String, DayRow> rows;
        if (in.rows() != null && in.rowsFrom() != null && !from.isBefore(in.rowsFrom())) {
            rows = in.rows().getOrDefault(c.teamId(), Map.of());
        } else {
            rows = new HashMap<>();
            for (DayRow r : store.days(c.teamId(), from.toString(), today.minusDays(1).toString())) rows.put(r.day(), r);
        }
        int n = 0;
        LocalDate decidedThrough = from.minusDays(1);
        boolean contiguous = true;
        for (LocalDate d = from; d.isBefore(today); d = d.plusDays(1)) {
            if (budget[0] <= 0 || stopping()) break;
            DayRow row = rows.get(d.toString());
            boolean decided;
            if (closeDue(c, d, since, now, row)) {
                if (row == null && nothingDue.contains(c.teamId() + "|" + d)) {
                    decided = true;   // zorunlu günlük görevi yok (bu pod biliyor)
                } else {
                    budget[0]--;
                    OnCallRoutineService.CloseResult r = closeOneResult(c, d);
                    if (r == null) break;   // hata: bu takımda bu tur durur (işaret buradan ilerlemez)
                    if (r == OnCallRoutineService.CloseResult.CLOSED) n++;
                    decided = true;
                }
            } else {
                decided = !stillPending(c, d, now, row);
            }
            if (contiguous && decided) decidedThrough = d;
            else contiguous = false;
        }
        if (decidedThrough.isAfter(from.minusDays(1)) && (marker == null || decidedThrough.isAfter(marker))) {
            try {
                store.markDaysClosed(c.teamId(), decidedThrough.toString());
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini gün kapanışı işareti yazılamadı (takım {}): {}", c.teamId(), e.toString());
            }
        }
        return n + closeOwed(c, state, now, budget);
    }

    /**
     * Kapanması henüz gelmemiş ama sonra kapanabilecek gün: kapanma anı ({@link OnCallRoutineService#dayCloseAt} — ertesi gün
     * 00:30, gece yarısını geçen son vardiyada vardiya bitişi + 30 dk) gelmedi ya da yeniden açılmış ve düzenlenebilir.
     */
    static boolean stillPending(TeamCtx c, LocalDate d, Instant now, DayRow row) {
        if (now.isBefore(closeAt(c, d))) return true;
        return reopenedAndEditable(row, d, OnCallRoutineCalendar.localDate(now));
    }

    /** Günün kapanma anı — tek kural {@link OnCallRoutineService#dayCloseAt} (takımın güncel şablonuyla). */
    static Instant closeAt(TeamCtx c, LocalDate d) {
        return OnCallRoutineService.dayCloseAt(c == null ? null : c.template(), d);
    }

    /**
     * Borç aralıkları (2026-12-11): yeniden etkinleştirmede {@code enabled_since} bugüne geçtiği için normal taramaya girmeyen,
     * gün sonu rutini ETKİN bulmuş günler. Duraklatma ve etkinleşme kuralı sorulmaz (aralık zaten o günlerdir); iş günü,
     * silinmiş dönem, açık gün satırı ve yeniden açılmış gün kuralları geçerli. Karar verilen günler aralıktan düşer (koşullu).
     */
    int closeOwed(TeamCtx c, OnCallRoutineStore.DayCloseState state, Instant now, int[] budget) {
        if (state == null || state.owed().isEmpty()) return 0;
        LocalDate today = OnCallRoutineCalendar.localDate(now);
        LocalDate floor = today.minusDays(MAX_CATCHUP_DAYS);
        LocalDate first = null, last = null;
        for (OnCallRoutineDeletion.Range r : state.owed()) {
            if (first == null || r.from().isBefore(first)) first = r.from();
            if (last == null || r.to().isAfter(last)) last = r.to();
        }
        if (first.isBefore(floor)) first = floor;
        if (!last.isBefore(today)) last = today.minusDays(1);
        Map<String, DayRow> rows = new HashMap<>();
        if (!last.isBefore(first)) {
            for (DayRow r : store.days(c.teamId(), first.toString(), last.toString())) rows.put(r.day(), r);
        }
        int n = 0;
        boolean halted = false;
        List<OnCallRoutineDeletion.Range> remaining = new ArrayList<>();
        for (OnCallRoutineDeletion.Range r : state.owed()) {
            LocalDate keepFrom = null;
            LocalDate start = r.from().isBefore(floor) ? floor : r.from();
            for (LocalDate d = start; !d.isAfter(r.to()); d = d.plusDays(1)) {
                if (!d.isBefore(today)) {
                    keepFrom = d;
                    break;
                }
                if (halted || budget[0] <= 0 || stopping()) {
                    halted = true;
                    keepFrom = d;
                    break;
                }
                DayRow row = rows.get(d.toString());
                if (owedDue(c, d, now, row)) {
                    if (row == null && nothingDue.contains(c.teamId() + "|" + d)) continue;
                    budget[0]--;
                    OnCallRoutineService.CloseResult res = closeOneResult(c, d);
                    if (res == null) {
                        halted = true;
                        keepFrom = d;
                        break;
                    }
                    if (res == OnCallRoutineService.CloseResult.CLOSED) n++;
                } else if (stillPending(c, d, now, row) && c.workday(d) && !c.inDeletedSpan(d)) {
                    keepFrom = d;
                    break;
                }
            }
            if (keepFrom != null) remaining.add(new OnCallRoutineDeletion.Range(keepFrom, r.to()));
        }
        String next = OnCallRoutineStore.owedJson(remaining);
        String seen = state.owedJson();
        if (next == null ? seen != null : !next.equals(seen)) {
            try {
                store.setDayCloseOwed(c.teamId(), seen, next);
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini borç aralığı yazılamadı (takım {}): {}", c.teamId(), e.toString());
            }
        }
        return n;
    }

    /** Borç günü kapatılmalı mı: iş günü, silinmiş dönemde değil, kapanma anı ({@link #closeAt}) geçmiş, gün açık ve yeniden açılmış değil. */
    static boolean owedDue(TeamCtx c, LocalDate d, Instant now, DayRow row) {
        if (!c.workday(d) || c.inDeletedSpan(d)) return false;
        if (now.isBefore(closeAt(c, d))) return false;
        if (row != null && !OnCallRoutineCodes.DAY_OPEN.equals(row.status())) return false;
        return !reopenedAndEditable(row, d, OnCallRoutineCalendar.localDate(now));
    }

    private OnCallRoutineStore.DayCloseState dayCloseState(Long teamId) {
        try {
            return store.dayCloseState(teamId);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini gün kapanışı durumu okunamadı (takım {}): {}", teamId, e.toString());
            return null;
        }
    }

    static LocalDate day(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDate.parse(s.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Bu pod'da "kapatılacak bir şey yok" denmiş günler ({@code takım|gün}): zorunlu günlük görevi olmayan şablonda (yalnız
     * haftalık / aylık) her iş günü her turda yeniden değerlendirilip kapanış bütçesini tüketmesin. Yeniden başlatmada bir kez
     * daha değerlendirilir (yazma yok, eşgüçlü).
     */
    private final Set<String> nothingDue = ConcurrentHashMap.newKeySet();

    private boolean closeOne(TeamCtx c, LocalDate d) {
        OnCallRoutineService.CloseResult r = svc.closeDayResult(c, d);
        if (r == OnCallRoutineService.CloseResult.NOTHING_DUE) {
            if (nothingDue.size() > 50_000) nothingDue.clear();   // sınırlı bellek
            nothingDue.add(c.teamId() + "|" + d);
        }
        return r == OnCallRoutineService.CloseResult.CLOSED;
    }

    /** {@link #closeOne}'ın sonucu; hata → null (WARN; çağıran bu takımda turu bırakır). */
    private OnCallRoutineService.CloseResult closeOneResult(TeamCtx c, LocalDate d) {
        try {
            OnCallRoutineService.CloseResult r = svc.closeDayResult(c, d);
            if (r == OnCallRoutineService.CloseResult.NOTHING_DUE) {
                if (nothingDue.size() > 50_000) nothingDue.clear();   // sınırlı bellek
                nothingDue.add(c.teamId() + "|" + d);
            }
            return r;
        } catch (RuntimeException e) {
            log.warn("Nöbet rutini günü kapatılamadı (takım {} gün {}): {}", c.teamId(), d, e.toString());
            return null;
        }
    }

    /**
     * Gün kapatılmalı mı (saf kural). Kullanıcının YENİDEN AÇTIĞI geçmiş gün ({@code completion_seq > 0} ve durum OPEN)
     * düzenleme penceresi içindeyken kapatılmaz — yoksa iş bir dakika içinde onu INCOMPLETE yapar, açılan işaretlenmemiş
     * görevler MISSED olurdu; penceresinden çıktığı gün kapanır.
     */
    static boolean closeDue(TeamCtx c, LocalDate d, String enabledSince, Instant now, DayRow row) {
        if (enabledSince == null || d.toString().compareTo(enabledSince) < 0) return false;
        if (!c.workday(d) || c.paused(d)) return false;
        // Rutinin silinmiş olduğu gün (2026-12-02): geri getirildikten sonra da MISSED / INCOMPLETE yapılmaz
        if (c.inDeletedSpan(d)) return false;
        if (now.isBefore(closeAt(c, d))) return false;
        if (row != null && !OnCallRoutineCodes.DAY_OPEN.equals(row.status())) return false;
        return !reopenedAndEditable(row, d, OnCallRoutineCalendar.localDate(now));
    }

    /** Yeniden açılmış (bir kez tamamlanmış, şimdi OPEN) ve hâlâ düzenlenebilir geçmiş gün. */
    static boolean reopenedAndEditable(DayRow row, LocalDate d, LocalDate today) {
        return row != null && row.completionSeq() > 0 && OnCallRoutineCodes.DAY_OPEN.equals(row.status())
                && !d.isBefore(today.minusDays(OnCallRoutineCodes.EDIT_WINDOW_DAYS));
    }

    /**
     * Biten haftalar (≤ 5 geri, bittikten ≥ 1 gün sonra) ve aylar (≤ 2 geri). Bu pod'da bir kez. {@code budget} = bu turda
     * en çok kaç dönem işlemi (her biri bir işlem); bitince kalan dönemler sonraki turda (işaretlenmez).
     */
    int closePeriods(TeamCtx c, Instant now, int[] budget) {
        if (!c.configured()) return 0;
        LocalDate today = OnCallRoutineCalendar.localDate(now);
        String since = c.row() == null ? null : c.row().enabledSince();
        if (since == null) return 0;
        Owed owed = new Owed(c.teamId());
        int n = 0;
        LocalDate thisMonday = OnCallRoutineCalendar.monday(today);
        // Kalıcı işaret (week_closed_through): başka pod / yeniden başlatma kapanmış dönemi bütçe harcamadan atlar — işaret
        // yalnız bellekte olmayan ilk aday için okunur (tik başına en çok bir sorgu).
        String weekThrough = null;
        boolean weekRead = false;
        for (int w = WEEKS_BACK; w >= 1; w--) {          // en eskiden yeniye (kalıcı işaret tekdüze ilerler)
            if (stopping() || budget[0] <= 0) return n;
            LocalDate mon = thisMonday.minusWeeks(w);
            LocalDate sun = mon.plusDays(6);
            if (!today.isAfter(sun.plusDays(1))) continue;          // bittikten ≥ 1 gün sonra
            String key = c.teamId() + "|WEEK|" + mon;
            if (closedPeriods.contains(key)) continue;
            if (!weekRead) {
                weekRead = true;
                weekThrough = markerOrNull(c.teamId(), OnCallRoutineCodes.KIND_WEEK);
            }
            if (weekThrough != null && mon.toString().compareTo(weekThrough) <= 0) {
                closedPeriods.add(key);
                continue;
            }
            // Dönemin hiçbir günü sonunda rutin etkin değildi (başlamadan / duraklatılmışken biten dönem): kapatılmaz
            if (!periodTouched(c, mon, sun, owed)) continue;
            budget[0]--;
            n += svc.closePeriod(c, OnCallRoutineCodes.KIND_WEEK, mon.toString(), sun, owed.ranges());
            closedPeriods.add(key);
        }
        YearMonth cur = YearMonth.from(today);
        String monthThrough = null;
        boolean monthRead = false;
        for (int m = MONTHS_BACK; m >= 1; m--) {
            if (stopping() || budget[0] <= 0) return n;
            YearMonth ym = cur.minusMonths(m);
            LocalDate last = ym.atEndOfMonth();
            if (!today.isAfter(last.plusDays(1))) continue;
            String key = c.teamId() + "|MONTH|" + ym;
            if (closedPeriods.contains(key)) continue;
            if (!monthRead) {
                monthRead = true;
                monthThrough = markerOrNull(c.teamId(), OnCallRoutineCodes.KIND_MONTH);
            }
            if (monthThrough != null && ym.toString().compareTo(monthThrough) <= 0) {
                closedPeriods.add(key);
                continue;
            }
            if (!periodTouched(c, ym.atDay(1), last, owed)) continue;
            budget[0]--;
            n += svc.closePeriod(c, OnCallRoutineCodes.KIND_MONTH, ym.toString(), last, owed.ranges());
            closedPeriods.add(key);
        }
        if (closedPeriods.size() > 50_000) closedPeriods.clear();   // sınırlı bellek
        owed.prune(today);
        return n;
    }

    /**
     * Dönemin en az bir günü sonunda rutin etkin miydi ({@link OnCallRoutineService#periodActive}; inceleme 2026-12-11 #5).
     * Dönem borcu yalnız borçsuz kural yetmediğinde okunur (etkin takımın çoğu dönemi ek sorgu açmaz). En çok 31 gün.
     */
    static boolean periodTouched(TeamCtx c, LocalDate first, LocalDate last, Owed owed) {
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            if (OnCallRoutineService.periodActive(c, d, List.of())) return true;
        }
        List<OnCallRoutineDeletion.Range> r = owed == null ? List.of() : owed.ranges();
        if (r.isEmpty()) return false;
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            if (OnCallRoutineService.periodActive(c, d, r)) return true;
        }
        return false;
    }

    /**
     * Takımın dönem kapanışı borcu — tembel okunur (tur başına en çok bir kez), okunamazsa boş (kapanış yalnız borçsuz
     * kuralla karar verir). {@link #prune}: geriye bakış penceresinden ({@link OnCallRoutineService#PERIOD_OWED_LOOKBACK_DAYS})
     * çıkan aralıklar koşullu yazımla düşer; kalmazsa sütun null olur ve takım aday listesinden çıkar.
     */
    final class Owed {
        private final Long teamId;
        private OnCallRoutineStore.PeriodCloseOwed read;

        Owed(Long teamId) {
            this.teamId = teamId;
        }

        List<OnCallRoutineDeletion.Range> ranges() {
            if (read == null) {
                try {
                    read = store.periodCloseOwed(teamId);
                } catch (RuntimeException e) {
                    log.debug("Nöbet rutini dönem borcu okunamadı (takım {}): {}", teamId, e.toString());
                    read = new OnCallRoutineStore.PeriodCloseOwed(null, List.of());
                }
            }
            return read.ranges();
        }

        void prune(LocalDate today) {
            if (read == null || read.json() == null) return;
            LocalDate floor = today.minusDays(OnCallRoutineService.PERIOD_OWED_LOOKBACK_DAYS);
            List<OnCallRoutineDeletion.Range> keep = new ArrayList<>();
            for (OnCallRoutineDeletion.Range r : read.ranges()) {
                if (!r.to().isBefore(floor)) keep.add(r);
            }
            if (keep.size() == read.ranges().size()) return;
            try {
                store.setPeriodCloseOwed(teamId, read.json(), OnCallRoutineStore.owedJson(keep));
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini dönem borcu budanamadı (takım {}): {}", teamId, e.toString());
            }
        }
    }

    /** Kalıcı dönem işareti; okunamazsa null (kapanış servisi işaretini işlem içinde yine okur — çift kapanış olmaz). */
    private String markerOrNull(Long teamId, String kind) {
        try {
            return store.periodClosedThrough(teamId, kind);
        } catch (RuntimeException e) {
            log.debug("Nöbet rutini dönem işareti okunamadı (takım {} {}): {}", teamId, kind, e.toString());
            return null;
        }
    }

    int closePeriods(TeamCtx c, Instant now) {
        return closePeriods(c, now, new int[] {Integer.MAX_VALUE});
    }

    /**
     * Önceki devir dönemi son 24 saatte bittiyse: kapanma zamanı GELMİŞ günlerini kapat, özeti sakla, bildirimi gönder. Gün
     * YALNIZ {@link #closeDue} doğruysa kapanır (kapanma anı geçmiş — {@link #closeAt}): devir saati gün başlangıcından geç olan rotasyonda
     * (gün 09:00, devir Pazartesi 10:00) devir günü önceki döneme aittir ve devir anında hâlâ BUGÜN'dür — öğlen kapatılmaz,
     * görevleri MISSED olmaz, sonraki tamamlaması geç sayılmaz. Bitmemiş gün özete girmez ({@code OnCallRoutineService
     * .daySettled}); gün kapanışı onu ertesi gece kapatır.
     */
    boolean handover(TeamCtx c, Instant now, int[] budget) {
        if (!c.configured()) return false;
        Period current = OnCallRoutineCalendar.periodAt(c.rotation(), c.dayStart(), now);
        Period prev = OnCallRoutineCalendar.previous(c.rotation(), c.dayStart(), current);
        if (prev.end().isAfter(now) || !now.isBefore(prev.end().plus(Duration.ofHours(OnCallRoutineCodes.NOTICE_WINDOW_HOURS)))) {
            return false;
        }
        String since = c.row() == null ? null : c.row().enabledSince();
        if (since == null || prev.last().toString().compareTo(since) < 0) return false;
        // Dönemin kapanma zamanı gelmiş günleri önce kapanır (özet bitmiş günlerden kurulur)
        List<LocalDate> toClose = new ArrayList<>();
        Map<String, DayRow> rows = new HashMap<>();
        for (DayRow r : store.days(c.teamId(), prev.first().toString(), prev.last().toString())) rows.put(r.day(), r);
        for (LocalDate d : prev.days()) {
            DayRow r = rows.get(d.toString());
            if (!closeDue(c, d, since, now, r)) continue;
            if (r == null && nothingDue.contains(c.teamId() + "|" + d)) continue;
            toClose.add(d);
        }
        for (LocalDate d : toClose) {
            if (budget[0] <= 0 || stopping()) return false;   // sonraki tur devam eder
            budget[0]--;
            closeOne(c, d);
        }
        return notifier.handover(c, prev, now);
    }
}
