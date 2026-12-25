package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Item;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Row;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Sheet;
import com.sitemonitor.service.oncallroutine.OnCallRoutineService.TeamCtx;
import com.sitemonitor.service.oncallroutine.OnCallRoutineStore.DayRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Nöbet rutini otomatik tamamlama (N-B, 2026-12-25) — VARSAYILAN KAPALI. "Görevi bir kişi işaretler" kuralını bilerek
 * gevşetir: takım ayarı {@code auto_complete} açık VE görev şablonda {@code monitor.auto_complete: true} ise, görevin bağlı
 * izlemesi (ya da nabız izlemesi) görevin bu günkü penceresinde SAĞLIKLI sonuç bildirdiğinde görev "SiteMonitor (otomatik)"
 * adına "yapıldı" işaretlenir ve kanıt eklenir.
 *
 * <p>Kurallar: yalnız BEKLEYEN ve hiç kimsenin dokunmadığı satır ({@link OnCallRoutineService#autoEligible}); yalnız AÇIK
 * gün; insan durumu asla ezilmez; durum CAS'ı ile satır başına bir kez (iki pod aynı anda koşsa da). Rutin işinin
 * içinde koşar (her pod; kararı DB verir, bellek değil). Bir tur en çok {@link #PER_TICK} görev değerlendirir; sağlıksız
 * bulunan görev {@link #RECHECK_MS} sonra yeniden değerlendirilir (pod belleğinde yalnız yük kısıtı — karar vermez).
 */
@Slf4j
@Service
public class OnCallRoutineAutoComplete {

    /** Bir turda (tüm takımlar) değerlendirilen en çok görev. */
    public static final int PER_TICK = 100;

    /** Sağlıksız / kanıtsız bulunan görevin yeniden değerlendirilme aralığı. */
    static final long RECHECK_MS = 5 * 60_000L;

    /** Yeniden değerlendirme belleğinin üst sınırı (dolarsa temizlenir — yalnız yük kısıtıdır). */
    static final int MEMO_MAX = 10_000;

    private final OnCallRoutineService svc;
    private final OnCallRoutineStore store;

    @Autowired(required = false) OnCallRoutineProblemLinks links;
    @Autowired(required = false) OnCallRoutineMonitorEvidence evidence;

    /** {@code team|gün|dönem|anahtar|görev} → bu andan önce yeniden bakılmaz. */
    private final Map<String, Long> nextLook = new ConcurrentHashMap<>();

    public OnCallRoutineAutoComplete(OnCallRoutineService svc, OnCallRoutineStore store) {
        this.svc = svc;
        this.store = store;
    }

    /** Görevin otomatik tamamlama için seçilmiş izleme bağı (yoksa null). */
    static OnCallRoutineMonitorRef.Ref autoRef(OnCallRoutineTemplate.Template t, String taskId) {
        OnCallRoutineMonitorRef.Ref r = OnCallRoutineMonitorWire.refOf(t, taskId);
        return r != null && r.autoComplete() && r.nocType() != null && r.nocType() != NocType.SSL ? r : null;
    }

    /** Şablonda otomatik tamamlamalı en az bir etkin görev var mı (saf — sorgu yok). */
    static boolean anyAutoTask(OnCallRoutineTemplate.Template t) {
        if (t == null) return false;
        for (OnCallRoutineTemplate.Section s : t.sections()) {
            for (OnCallRoutineTemplate.Task k : s.tasks()) {
                if (k.active() && k.monitor() != null && k.monitor().autoComplete()) return true;
            }
        }
        return false;
    }

    /** Takımın kapısı (saf): ayar açık, rutin etkin / yapılandırılmış / silinmemiş, takım etkin, modül görünür. */
    static boolean teamGate(TeamCtx c) {
        return c != null && c.settings() != null && c.settings().autoComplete() && c.enabled() && c.configured()
                && !c.deleted() && c.teamActive() && OnCallRoutineVisibility.visible(c.teamId())
                && anyAutoTask(c.template());
    }

    /**
     * Bir sayfa takımı değerlendirir. Dönen: otomatik işaretlenen görev sayısı. {@code budget[0]} değerlendirilen görev
     * başına azalır; {@code stopping} kapanışta erken çıkar.
     */
    public int run(List<TeamCtx> ctxs, Instant now, BooleanSupplier stopping, int[] budget) {
        if (links == null || evidence == null || ctxs == null || ctxs.isEmpty()) return 0;
        int done = 0;
        for (TeamCtx c : ctxs) {
            if (stopping.getAsBoolean() || budget[0] <= 0) break;
            if (!teamGate(c)) continue;
            try {
                done += team(c, now, stopping, budget);
            } catch (RuntimeException e) {
                log.warn("Nöbet rutini otomatik tamamlama değerlendirilemedi (takım {}): {}", c.teamId(), e.toString());
            }
        }
        return done;
    }

    int team(TeamCtx c, Instant now, BooleanSupplier stopping, int[] budget) {
        LocalDate today = OnCallRoutineCalendar.localDate(now);
        if (!c.workday(today) || c.paused(today) || c.inDeletedSpan(today)) return 0;
        DayRow day = store.day(c.teamId(), today.toString());
        if (day != null && !OnCallRoutineCodes.DAY_OPEN.equals(day.status())) return 0;
        List<Row> rows = store.items(c.teamId(), OnCallRoutinePlan.periodsSeenFrom(today));
        Sheet sheet = svc.sheet(c, today, day, rows, today);
        LocalTime nowLocal = now.atZone(OnCallRoutineCodes.TZ).toLocalTime();
        long nowMs = now.toEpochMilli();
        pruneMemo(today);

        List<Item> cands = new ArrayList<>();
        Map<NocType, Set<Long>> wanted = new EnumMap<>(NocType.class);
        for (Item it : sheet.items()) {
            if (it.removed() || !OnCallRoutineCodes.PENDING.equals(it.state())) continue;
            if (it.row() != null && !OnCallRoutineService.autoEligible(it.row())) continue;
            if (it.notBefore(today, today, nowLocal)) continue;
            OnCallRoutineMonitorRef.Ref ref = autoRef(c.template(), it.taskId());
            if (ref == null) continue;
            Long next = nextLook.get(memoKey(c, today, it));
            if (next != null && next > nowMs) continue;
            cands.add(it);
            wanted.computeIfAbsent(ref.nocType(), k -> new LinkedHashSet<>()).add(ref.id());
        }
        if (cands.isEmpty()) return 0;
        Set<NocType> failed = new HashSet<>();
        Map<String, NocMonitorDirectory.Row> byKey = new HashMap<>();
        for (NocMonitorDirectory.Row r : links.monitorRows(wanted, failed)) byKey.put(r.key(), r);

        int done = 0;
        for (Item it : cands) {
            if (stopping.getAsBoolean() || budget[0] <= 0) break;
            budget[0]--;
            OnCallRoutineMonitorRef.Ref ref = autoRef(c.template(), it.taskId());
            if (ref == null || failed.contains(ref.nocType())) continue;
            NocMonitorDirectory.Row row = byKey.get(ref.type().toUpperCase(java.util.Locale.ROOT) + ":" + ref.id());
            // İzleme takımın olmalı (kayıttaki sahiplik kuralı) — başka takıma taşınan izleme görevi tamamlatmaz
            if (row == null || !(c.teamId().equals(row.teamId()) || c.teamId().equals(row.ugTeamId()))) {
                remember(c, today, it, nowMs);
                continue;
            }
            LocalTime from = today.equals(it.dueDay()) ? time(it.windowFrom()) : null;
            LocalTime to = today.equals(it.dueDay()) ? time(it.windowTo()) : null;
            Map<String, Object> ev = evidence.healthyIn(row, today, from, to);
            if (ev == null) {
                remember(c, today, it, nowMs);
                continue;
            }
            try {
                if (svc.autoComplete(c, today, it.taskId(), it.periodKind(), it.periodKey(), ev)) done++;
                else remember(c, today, it, nowMs);
            } catch (RuntimeException e) {
                // Kural dışı (gün kapandı, görev kaldırıldı, rutin silindi) ya da kilit çatışması: sonraki turda yeniden
                remember(c, today, it, nowMs);
                log.debug("Nöbet rutini otomatik tamamlama atlandı (takım {}, görev {}): {}", c.teamId(), it.taskId(),
                        e.getClass().getSimpleName());
            }
        }
        if (done > 0) log.info("Nöbet rutini otomatik tamamlama: takım {} için {} görev", c.teamId(), done);
        return done;
    }

    static LocalTime time(String hhmm) {
        if (hhmm == null || hhmm.isBlank()) return null;
        try {
            return LocalTime.parse(hhmm);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String memoKey(TeamCtx c, LocalDate day, Item it) {
        return c.teamId() + "|" + day + "|" + it.periodKind() + "|" + it.periodKey() + "|" + it.taskId();
    }

    void remember(TeamCtx c, LocalDate day, Item it, long nowMs) {
        if (nextLook.size() >= MEMO_MAX) nextLook.clear();
        nextLook.put(memoKey(c, day, it), nowMs + RECHECK_MS);
    }

    /** Dünün anahtarları atılır (gün değişince bellek büyümez). */
    void pruneMemo(LocalDate today) {
        if (nextLook.isEmpty()) return;
        String marker = "|" + today + "|";
        nextLook.keySet().removeIf(k -> !k.contains(marker));
    }

    /** Testler: yük belleğini boşaltır. */
    void clearMemo() {
        nextLook.clear();
    }
}
