package com.sitemonitor.service.heartbeat;

import com.sitemonitor.model.HeartbeatEvent;
import com.sitemonitor.model.HeartbeatMonitor;
import com.sitemonitor.repository.HeartbeatEventRepository;
import com.sitemonitor.repository.HeartbeatMonitorRepository;
import com.sitemonitor.service.ActivityLogService;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.MonitoringOutageService;
import com.sitemonitor.service.SchedulerService;
import com.sitemonitor.service.dbquery.HolidayCalendarService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Nabız İzleme değerlendirme turu (12. tür, 2026-11-26) — YALNIZ tarama liderinde, {@code SchedulerService.runHeartbeatChecks}
 * kilidi ({@code heartbeat-sweep}) altında koşar. Pasif türdür: hiçbir hedefe istek atılmaz; tur bir DB okumasıdır.
 *
 * <ol>
 *   <li>Etkin izlemeler TEK sorguyla ({@link HeartbeatMonitorRepository#findByActiveTrue}); liste boşsa saat de takvim de
 *       OKUNMAZ (nabız izlemesi olmayan kurulumda tek bir ek deyim çalışmaz — 3-3 K-1 deyim dökümü bozulmaz).</li>
 *   <li>Tatil takvimi + veritabanı saati ({@link HeartbeatClock}); her izleme için saf {@link HeartbeatEvaluator#evaluate}.
 *       Karar YALNIZ DB kolonları + DB saati + takvimdir — pod belleği karar vermez, yeni lider ilk turda aynı kararı
 *       yeniden hesaplar.</li>
 *   <li>{@code due_ms} önbelleği yalnız DEĞİŞTİYSE ve okunan çapa (son sonuç + kurulma anı) değişmediyse yazılır
 *       ({@link HeartbeatMonitorRepository#updateDueIfAnchor}).</li>
 *   <li>MISSED satırı KAÇIRILAN HER vade için BİR kez ({@code miss:<izleme>:<vadeMs>}, alınma anı = o vadenin son anı;
 *       kesintinin ilk {@link HeartbeatSchedule#MAX_MISSED_ROWS} dönemi — inceleme 2026-12-03, eskiden kesinti başına tek
 *       satır), OVERRUN satırı başlangıç başına BİR kez ({@code over:<izleme>:<startMs>}) — tekil {@code dedupe_key}: iki pod /
 *       yeniden deneme ikinci satırı yazamaz. Satırlardan önce çapa yeniden okunur: tur sırasında sinyal geldiyse yazılmaz.</li>
 *   <li>Üç türün SweepItem'ları MOS'a sırayla beslenir: LATE → FAIL → OVERRUN. {@code alert-enabled=false} iken ERKEN
 *       DÖNÜLMEZ — MOS kapalı türü sessiz uzlaştırmaya çevirir, açık alarmlar kapanmaya devam eder.</li>
 * </ol>
 *
 * <p><b>Öğeler.</b> {@code domain} = izleme adı (alarm anahtarı), {@code detail} = {@link HeartbeatAlarmText#DETAIL}
 * (sabit — teyit zinciri anahtarı değişmesin), {@code up} = !karar, hata {@code [HB_…] cümle}. R7: nabız alarmı İŞ alarmıdır —
 * kod öneki MOS'ta CONFIG sınıfına düşer, ASLA ağ / kesinti sınıfı değildir, filo kesinti bastırmasına girmez. LATE / OVERRUN
 * 1 teyit (5 sn); teyit yalnız satırı YENİDEN OKUR (prob yok) — tur sırasında gelen sinyalin oluşturacağı titreşimi keser.
 * FAIL teyitsiz açılır (iş kendisi bildirdi). Kurtarma ilk sağlıklı turda (pasif, 1 kontrol). NO_KEY (anahtar üretilmemiş —
 * iş sinyal gönderemez) ve duraklatılmış izleme öğe ÜRETMEZ.
 *
 * <p><b>Alım sessizliği koruması.</b> Küme genelinde son GELEN sinyal ({@link HeartbeatEventRepository#lastPingAt})
 * {@link HeartbeatSettings#KEY_SILENCE_MINUTES} dakikadan eskiyse VE son anı o sessiz aralığa düşen en az
 * {@link HeartbeatSettings#SILENCE_MIN_MONITORS} izleme varsa, sorun büyük olasılıkla işlerde değil SiteMonitor'ün alım
 * yolundadır (ağ geçidi, giriş kuralı): gecikmiş izlemelerin LATE öğeleri BESLENMEZ ve MISSED satırları YAZILMAZ. Öğe hiç
 * beslenmediği için MOS o izlemeye dokunmaz — yeni LATE alarmı açılmaz, açık LATE alarmı KAPANMAZ (yeniden uyarısı da sessiz
 * aralık boyunca bekler); gecikmemiş izlemelerin (up) öğeleri beslenmeye devam eder. FAIL / OVERRUN etkilenmez (işin kendisi
 * bildirdi / başladığını bildirdi). Alım yönetici tarafından kapatıldıysa ({@code ingest-enabled=false}) sinyal hiç gelemez:
 * aynı kural dakika beklemeden uygulanır. Hiç sinyal görülmemiş kümede kanıt yoktur — koruma devreye girmez. Giriş / çıkışta
 * bir WARN; durum {@link #ingestSilence()} / {@link #isIngestSilent()} ile okunur (sayfa bandı, dışa aktarıcı).
 *
 * <p>Okuma hatası = bilinmiyor: izlemeler okunamazsa tur atlanır (yanlış alarm yok); son sinyal anı okunamazsa o tur yeni
 * gecikme öğesi beslenmez.
 */
@Slf4j
@Service
public class HeartbeatSweep {

    /** LATE / OVERRUN teyit aralığı (ms) — teyit satırı yeniden okur. */
    static final long CONFIRM_INTERVAL_MS = 5_000L;
    /** Bu pod'un "satır zaten yazıldı" belleği (yalnız gereksiz varlık sorgusunu keser; karar DB tekil anahtarında). */
    static final int DEDUPE_MEMO_MAX = 10_000;
    /** Aynı türden WARN en çok bu aralıkta bir (sel olmasın). */
    static final long WARN_EVERY_MS = 60_000L;
    /**
     * Sessizlik durumu bu pod'da bundan eski karara dayanıyorsa "bilinmiyor" sayılır (pod artık lider değil ya da tur
     * dönmüyor) — takipçi pod eski bir "sessiz" kararı göstermesin.
     */
    public static final long STATUS_FRESH_MS = 120_000L;

    /** Sessizlik nedenleri — kalıcı (sayfa bandı / dışa aktarıcı). */
    public static final String REASON_NO_PINGS = "NO_PINGS", REASON_INGEST_DISABLED = "INGEST_DISABLED";

    /**
     * Alım sessizliği durumu. {@code silent} yalnız {@code fresh} iken anlamlıdır; {@code sinceMs} = korumanın bu pod'da
     * devreye girdiği an (veritabanı saati), {@code lastPingMs} = kararda görülen son gelen sinyal anı.
     */
    public record IngestSilence(boolean silent, String reason, Long sinceMs, Long lastPingMs, boolean fresh) {
        static final IngestSilence NONE = new IngestSilence(false, null, null, null, false);
    }

    private record State(boolean silent, String reason, Long sinceMs, Long lastPingMs, long decidedAtWallMs) {
        static final State INITIAL = new State(false, null, null, null, 0L);
    }

    private final HeartbeatMonitorRepository monitorRepo;
    private final HeartbeatEventRepository eventRepo;
    private final HeartbeatClock clock;
    private final HolidayCalendarService holidays;
    private final MonitoringOutageService outage;
    private final AppSettingsService settings;

    /** İsteğe bağlı — elle kurulan testlerde yok. */
    @Autowired(required = false)
    private ActivityLogService activity;

    /** Pod duvar saati (yalnız WARN sınırı ve durumun tazeliği için — karar DB saatiyle). Test enjekte eder. */
    private LongSupplier wallClock = System::currentTimeMillis;

    private volatile State state = State.INITIAL;
    private final Set<String> recorded = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> warnAt = new ConcurrentHashMap<>();

    public HeartbeatSweep(HeartbeatMonitorRepository monitorRepo, HeartbeatEventRepository eventRepo, HeartbeatClock clock,
                          HolidayCalendarService holidays, MonitoringOutageService outage, AppSettingsService settings) {
        this.monitorRepo = monitorRepo;
        this.eventRepo = eventRepo;
        this.clock = clock;
        this.holidays = holidays;
        this.outage = outage;
        this.settings = settings;
    }

    void setActivity(ActivityLogService activity) {
        this.activity = activity;
    }

    void setWallClock(LongSupplier wallClock) {
        this.wallClock = wallClock == null ? System::currentTimeMillis : wallClock;
    }

    // ── Alım sessizliği durumu (dışa açık) ───────────────────────────────────

    /**
     * Bu pod'un son tur kararı. Karar {@link #STATUS_FRESH_MS}'ten eskiyse (takipçi pod, duran tur) {@code fresh=false} ve
     * {@code silent=false} döner — çağıran "bilinmiyor" der, eski kararı göstermez.
     */
    public IngestSilence ingestSilence() {
        State s = state;
        if (s.decidedAtWallMs() <= 0L) return IngestSilence.NONE;
        boolean fresh = wallClock.getAsLong() - s.decidedAtWallMs() <= STATUS_FRESH_MS;
        if (!fresh) return new IngestSilence(false, null, null, s.lastPingMs(), false);
        return new IngestSilence(s.silent(), s.reason(), s.sinceMs(), s.lastPingMs(), true);
    }

    /** Alım sessizliği koruması şu an devrede mi (taze karar + sessiz) — yeni LATE öğeleri tutuluyor. */
    public boolean isIngestSilent() {
        return ingestSilence().silent();
    }

    /** Korumanın devreye girdiği an (veritabanı saati, epoch ms) — devrede değilse ya da karar bayatsa null. */
    public Long silentSinceMs() {
        IngestSilence s = ingestSilence();
        return s.silent() ? s.sinceMs() : null;
    }

    /**
     * Koruma kuralı (saf, herhangi bir pod'da hesaplanabilir — denetleyici kendi okuduğu verilerle sayfa bandını kurabilir):
     * son gelen sinyal {@code minutes} dakikadan eski VE son anı ({@code lateSinceMs}) o sessiz aralığa (son sinyalden sonra)
     * düşen en az {@link HeartbeatSettings#SILENCE_MIN_MONITORS} gecikmiş izleme var. Hiç sinyal yoksa / koruma kapalıysa
     * ({@code minutes <= 0}) false.
     */
    public static boolean silenceHolds(Collection<Long> lateSinceMs, Long lastPingMs, long nowMs, int minutes) {
        if (minutes <= 0 || lastPingMs == null || lateSinceMs == null) return false;
        if (nowMs - lastPingMs <= minutes * 60_000L) return false;
        int inSpan = 0;
        for (Long d : lateSinceMs) {
            if (d != null && d > lastPingMs) inSpan++;
        }
        return inSpan >= HeartbeatSettings.SILENCE_MIN_MONITORS;
    }

    private record Eval(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v) {}

    // ── Tur ─────────────────────────────────────────────────────────────────

    /** Tek tur (çağıran: lider + {@code heartbeat-sweep} kilidi). Asla fırlatmaz. */
    public void run() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            warn("run", "Nabız turu beklenmedik bir hatayla bitti (karar yok, sonraki tur yeniden dener): {}", e);
        }
    }

    private void runOnce() {
        List<HeartbeatMonitor> monitors;
        try {
            monitors = monitorRepo.findByActiveTrue();
        } catch (RuntimeException e) {
            warn("read", "Nabız izlemeleri okunamadı — bu tur atlandı (karar yok, yanlış alarm yok): {}", e);
            return;
        }
        if (monitors == null || monitors.isEmpty()) {
            decideSilence(false, null, null, null, "etkin nabız izlemesi kalmadı");
            return;   // saat / takvim OKUNMAZ
        }
        Set<LocalDate> days = safeHolidays();
        long now = clock.nowMs();

        List<Eval> evals = new ArrayList<>(monitors.size());
        for (HeartbeatMonitor m : monitors) {
            if (m == null || m.getId() == null) continue;
            try {
                HeartbeatEvaluator.Verdict v = HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(m), now, days);
                evals.add(new Eval(m, v));
                writeDue(m, v);
            } catch (RuntimeException e) {
                warn("eval", "Nabız izlemesi değerlendirilemedi (izleme={}): {}", m.getId(), e);
            }
        }

        boolean holdLate = silenceGuard(evals, now);

        List<MonitoringOutageService.SweepItem> late = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> fail = new ArrayList<>();
        List<MonitoringOutageService.SweepItem> overrun = new ArrayList<>();
        int held = 0;
        for (Eval ev : evals) {
            HeartbeatMonitor m = ev.m();
            HeartbeatEvaluator.Verdict v = ev.v();
            // PAUSED / NO_KEY: öğe yok (iş sinyal gönderemez — alarm üretilmez; duraklatmada alarmları denetleyici kapatır)
            if (!evaluable(m)) continue;
            try {
                boolean isLate = v.problems().contains(HeartbeatEvaluator.PROBLEM_LATE);
                if (isLate && holdLate) {
                    held++;   // yeni gecikme öğesi tutulur — açık LATE alarmı da dokunulmadan kalır
                } else {
                    if (isLate) recordMissed(m, v, now, days);
                    late.add(lateItem(m, v, now));
                }
                if (v.problems().contains(HeartbeatEvaluator.PROBLEM_OVERRUN)) recordOverrun(m, v, now);
                fail.add(failItem(m, v, now));
                overrun.add(overrunItem(m, v, now));
            } catch (RuntimeException e) {
                warn("item", "Nabız alarm öğesi kurulamadı (izleme={}): {}", m.getId(), e);
            }
        }
        if (held > 0) log.debug("Nabız alım sessizliği: {} izlemenin gecikme öğesi bu tur tutuldu", held);

        feed(HeartbeatAlarmText.TYPE_LATE, late);
        feed(HeartbeatAlarmText.TYPE_FAIL, fail);
        feed(HeartbeatAlarmText.TYPE_OVERRUN, overrun);
    }

    /** Etkin ve anahtarı üretilmiş mi (öğe üretilir). */
    private static boolean evaluable(HeartbeatMonitor m) {
        return m != null && Boolean.TRUE.equals(m.getActive()) && m.getKeyHash() != null;
    }

    private Set<LocalDate> safeHolidays() {
        try {
            Set<LocalDate> d = holidays == null ? null : holidays.days();
            return d == null ? Set.of() : d;
        } catch (RuntimeException e) {
            // HolidayCalendarService okuma hatasını kendisi yutar (önceki özet); yine de fırlatırsa "tatil yok" sayılır.
            warn("holidays", "Tatil takvimi okunamadı — bu tur tatil yok sayıldı: {}", e);
            return Set.of();
        }
    }

    // ── Önbellek ─────────────────────────────────────────────────────────────

    /** {@code due_ms} yalnız değiştiyse; okunan çapaya koşullu (araya giren sinyal yeni çapayla zaten yazdı). */
    private void writeDue(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v) {
        if (m.getArmedMs() == null) return;
        if (Objects.equals(v.dueMs(), m.getDueMs())) return;
        try {
            if (v.dueMs() == null) {
                // Tanım hiç çalışmıyor (bozuk / hep yasak): önbellek silinir (yalnız arayüz — karar okumaz)
                monitorRepo.clearDue(m.getId());
            } else {
                monitorRepo.updateDueIfAnchor(m.getId(), v.dueMs(),
                        m.getLastTerminalMs() == null ? -1L : m.getLastTerminalMs(), m.getArmedMs());
            }
        } catch (RuntimeException e) {
            warn("due", "Nabız izlemesinin beklenen anı yazılamadı (izleme={}): {}", m.getId(), e);
        }
    }

    // ── Alım sessizliği koruması ─────────────────────────────────────────────

    /** Yeni LATE öğeleri bu tur tutulsun mu (durumu da günceller). */
    private boolean silenceGuard(List<Eval> evals, long now) {
        boolean ingestOn = settings == null || settings.getBoolean(HeartbeatSettings.KEY_INGEST_ENABLED, true);
        int minutes = HeartbeatIngestService.clamp(settings == null ? HeartbeatSettings.DEFAULT_SILENCE_MINUTES
                        : settings.getInt(HeartbeatSettings.KEY_SILENCE_MINUTES, HeartbeatSettings.DEFAULT_SILENCE_MINUTES),
                HeartbeatSettings.MIN_SILENCE_MINUTES, HeartbeatSettings.MAX_SILENCE_MINUTES);
        List<Long> lateDeadlines = new ArrayList<>();
        for (Eval ev : evals) {
            if (evaluable(ev.m()) && ev.v().problems().contains(HeartbeatEvaluator.PROBLEM_LATE)
                    && ev.v().lateSinceMs() != null) {
                lateDeadlines.add(ev.v().lateSinceMs());
            }
        }
        if (!ingestOn) {
            // Yönetici alımı kapattı: hiçbir iş sinyal GÖNDEREMEZ — gecikme işin değil, kapalı kapının sonucudur.
            decideSilence(true, REASON_INGEST_DISABLED, now, null, null);
            return true;
        }
        if (minutes <= 0) {
            decideSilence(false, null, null, null, "koruma kapatıldı");
            return false;
        }
        // Yeterince gecikmiş izleme yoksa koşul zaten sağlanamaz — son sinyal anı sorgusu da yapılmaz
        if (lateDeadlines.size() < HeartbeatSettings.SILENCE_MIN_MONITORS) {
            decideSilence(false, null, null, null, "yeterince geciken izleme yok");
            return false;
        }
        Long lastPing;
        try {
            lastPing = parseUtc(eventRepo.lastPingAt());
        } catch (RuntimeException e) {
            warn("silence", "Küme genelinde son nabız anı okunamadı — bu tur yeni gecikme alarmı beslenmedi (bilinmiyor): {}", e);
            return true;   // durum değişmez (bilinmiyor) — ama kanıtsız yeni alarm da açılmaz
        }
        if (lastPing == null) {
            // Hiç sinyal görülmemiş küme: alım yolunun çalıştığına dair kanıt yok — koruma devreye girmez
            decideSilence(false, null, null, null, "küme hiç sinyal görmemiş");
            return false;
        }
        boolean holds = silenceHolds(lateDeadlines, lastPing, now, minutes);
        decideSilence(holds, REASON_NO_PINGS, now, lastPing, "sinyal yeniden geliyor ya da sessiz aralıkta yeterince geciken izleme yok");
        return holds;
    }

    /** Durum geçişi: giriş / çıkışta TEK WARN; her turda karar anı tazelenir. */
    private void decideSilence(boolean silent, String reason, Long nowMs, Long lastPing, String exitWhy) {
        State prev = state;
        long wall = wallClock.getAsLong();
        if (silent) {
            boolean entering = !prev.silent() || !Objects.equals(prev.reason(), reason);
            Long since = entering ? nowMs : prev.sinceMs();
            state = new State(true, reason, since, lastPing, wall);
            if (entering) {
                if (REASON_INGEST_DISABLED.equals(reason)) {
                    log.warn("⚠ Nabız alımı KAPALI (site.monitor.heartbeat.ingest-enabled=false) — işler sinyal gönderemez; "
                            + "YENİ gecikme (LATE) alarmları tutuluyor. Açık alarmlar ve FAIL / OVERRUN etkilenmez.");
                } else {
                    long silentMs = nowMs == null || lastPing == null ? 0L : nowMs - lastPing;
                    log.warn("⚠ Nabız alımı SESSİZ: küme genelinde son sinyal {} önce ({} UTC) — sorun büyük olasılıkla "
                            + "SiteMonitor'ün alım yolunda (ağ geçidi / giriş kuralı). YENİ gecikme (LATE) alarmları tutuluyor; "
                            + "açık alarmlar ve FAIL / OVERRUN etkilenmez.",
                            HeartbeatAlarmText.duration(silentMs / 1000L), HeartbeatAlarmText.iso(lastPing));
                }
            }
            return;
        }
        state = new State(false, null, null, lastPing, wall);
        if (prev.silent()) {
            String why = REASON_INGEST_DISABLED.equals(prev.reason()) ? "alım yeniden açıldı" : exitWhy;
            log.warn("Nabız alım sessizliği koruması kalktı ({}) — gecikme (LATE) alarmları yeniden değerlendiriliyor", why);
        }
    }

    // ── Olay satırları (vade / başlangıç başına bir kez) ─────────────────────

    /**
     * Kaçırılan HER vade için bir MISSED satırı (en çok {@link HeartbeatSchedule#MAX_MISSED_ROWS}, kesintinin ilk dönemleri):
     * bilinen anahtarlar bellekten, kalanlar TEK sorguyla ({@link HeartbeatEventRepository#existingDedupeKeys}) elenir; yeni
     * satırdan önce çapa yeniden okunur (arada sinyal geldiyse yazılmaz — sonraki tur yeniden karar verir). Satırın alınma anı
     * o vadenin son anıdır (oran / geçmiş dönemi doğru zamana koyar).
     */
    private void recordMissed(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v, long now, Set<LocalDate> days) {
        if (v.dueMs() == null) return;
        int grace = m.getGraceSeconds() == null ? HeartbeatMonitor.DEFAULT_GRACE_SECONDS : m.getGraceSeconds();
        List<Long> dues = HeartbeatSchedule.missedDues(HeartbeatSchedule.specOf(m), v.dueMs(), grace, now, days,
                HeartbeatSchedule.MAX_MISSED_ROWS);
        Map<String, Long> todo = new LinkedHashMap<>();
        for (Long due : dues) {
            String key = missKey(m.getId(), due);
            if (!recorded.contains(key)) todo.put(key, due);
        }
        if (todo.isEmpty()) return;
        try {
            List<String> existing = eventRepo.existingDedupeKeys(new ArrayList<>(todo.keySet()));
            if (existing != null) for (String k : existing) {
                if (todo.remove(k) != null) remember(k);
            }
        } catch (RuntimeException ex) {
            warn("event", "Nabız kaçırılan dönem satırları okunamadı (izleme={}): {}", m.getId(), ex);
            return;
        }
        if (todo.isEmpty() || anchorMoved(m)) return;
        for (Map.Entry<String, Long> t : todo.entrySet()) {
            long due = t.getValue();
            HeartbeatEvent e = baseEvent(m, HeartbeatEvent.SIGNAL_MISSED, Math.min(now, due + grace * 1000L), t.getKey());
            e.setExpectedAt(HeartbeatAlarmText.iso(due));
            insertNew(m, e, HeartbeatAlarmText.clock(due, now));
        }
    }

    /** Turun okuduğu çapa (son sonuç + kurulma anı) satırda hâlâ aynı mı — değiştiyse true (okunamazsa false: yazılır). */
    private boolean anchorMoved(HeartbeatMonitor m) {
        try {
            List<Object[]> rows = monitorRepo.anchorOf(m.getId());
            if (rows == null || rows.isEmpty() || rows.get(0) == null || rows.get(0).length < 2) return false;
            Object[] r = rows.get(0);
            Long term = r[0] instanceof Number n ? n.longValue() : null;
            Long armed = r[1] instanceof Number n ? n.longValue() : null;
            return !Objects.equals(term, m.getLastTerminalMs()) || !Objects.equals(armed, m.getArmedMs());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private void recordOverrun(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v, long now) {
        Long start = m.getLastStartMs();
        if (start == null) return;
        HeartbeatEvent e = baseEvent(m, HeartbeatEvent.SIGNAL_OVERRUN, now, overKey(m.getId(), start));
        e.setExpectedAt(HeartbeatAlarmText.iso(v.dueMs()));
        e.setDurationMs(Math.max(0L, now - start));
        e.setRunId(m.getLastRunId());
        insertOnce(m, e, null);
    }

    /** Kaçırma satırının tekillik anahtarı — kalıcı biçim. */
    static String missKey(Long monitorId, long dueMs) {
        return "miss:" + monitorId + ":" + dueMs;
    }

    /** Süre aşımı satırının tekillik anahtarı — kalıcı biçim. */
    static String overKey(Long monitorId, long startMs) {
        return "over:" + monitorId + ":" + startMs;
    }

    private static HeartbeatEvent baseEvent(HeartbeatMonitor m, String signal, long now, String dedupeKey) {
        HeartbeatEvent e = new HeartbeatEvent();
        e.setMonitorId(m.getId());
        e.setReceivedMs(now);
        e.setReceivedAt(HeartbeatAlarmText.iso(now));
        e.setSignal(signal);
        e.setOk(false);
        e.setDedupeKey(dedupeKey);
        return e;
    }

    /** Tekil anahtarla bir kez yaz; ihlal = başka pod / önceki tur zaten yazdı. Yeni satır için etkinlik kaydı. */
    private void insertOnce(HeartbeatMonitor m, HeartbeatEvent e, String expectedClock) {
        String key = e.getDedupeKey();
        if (recorded.contains(key)) return;
        try {
            if (eventRepo.existsByDedupeKey(key)) {
                remember(key);
                return;
            }
        } catch (RuntimeException ex) {
            warn("event", "Nabız olay satırı yazılamadı (izleme={}): {}", m.getId(), ex);
            return;
        }
        insertNew(m, e, expectedClock);
    }

    /** Varlığı önceden elenmiş satırı yaz; tekil dizin ihlali = başka pod yazdı. */
    private void insertNew(HeartbeatMonitor m, HeartbeatEvent e, String expectedClock) {
        String key = e.getDedupeKey();
        try {
            HeartbeatEvent saved = eventRepo.save(e);
            remember(key);
            recordActivity(m, saved != null ? saved : e, expectedClock);
        } catch (DataIntegrityViolationException dup) {
            remember(key);   // aynı vade / başlangıç zaten kayıtlı (yarışı tekil dizin keser)
        } catch (RuntimeException ex) {
            warn("event", "Nabız olay satırı yazılamadı (izleme={}): {}", m.getId(), ex);
        }
    }

    private void remember(String key) {
        if (recorded.size() >= DEDUPE_MEMO_MAX) recorded.clear();
        recorded.add(key);
    }

    private void recordActivity(HeartbeatMonitor m, HeartbeatEvent e, String expectedClock) {
        ActivityLogService a = activity;
        if (a == null) return;
        try {
            a.recordCheck(ActivityLogService.HEARTBEAT, m.getId(), m.getName(), m.getName(), m.getTeamId(), false,
                    "heartbeat", HeartbeatIngestService.activityResult(e, expectedClock), ActivityLogService.refs(e));
        } catch (Exception ex) {
            log.debug("nabız etkinlik satırı atlandı (izleme={}): {}", m.getId(), ex.getClass().getSimpleName());
        }
    }

    // ── Öğeler ───────────────────────────────────────────────────────────────

    private MonitoringOutageService.SweepItem lateItem(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v, long now) {
        boolean down = v.problems().contains(HeartbeatEvaluator.PROBLEM_LATE);
        Map<String, Object> ctx = baseCtx(m, v);
        ctx.put("monitor_confirm_attempts", 1);
        ctx.put("monitor_confirm_interval_ms", CONFIRM_INTERVAL_MS);
        ctx.put("monitor_recovery_checks", 1);
        if (down) {
            ctx.put(HeartbeatAlarmText.CTX_MISSED, v.missedPeriods());
            ctx.put(HeartbeatAlarmText.CTX_LATE_BY, v.lateBySeconds());
        }
        String err = down ? errorFor(HeartbeatEvaluator.PROBLEM_LATE, m, v, now) : null;
        putError(ctx, err);
        return new MonitoringOutageService.SweepItem(HeartbeatAlarmText.TYPE_LATE, m.getName(), HeartbeatAlarmText.DETAIL,
                !down, err, SchedulerService.chanCtx(ctx, m), recheck(m.getId(), HeartbeatEvaluator.PROBLEM_LATE));
    }

    private MonitoringOutageService.SweepItem failItem(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v, long now) {
        boolean down = v.problems().contains(HeartbeatEvaluator.PROBLEM_FAIL);
        Map<String, Object> ctx = baseCtx(m, v);
        ctx.put("monitor_confirm_attempts", 0);   // iş kendisi bildirdi — teyitsiz açılır
        ctx.put("monitor_recovery_checks", 1);
        if (down) {
            putIf(ctx, HeartbeatAlarmText.CTX_EXIT_CODE, m.getLastExitCode());
            putIf(ctx, HeartbeatAlarmText.CTX_MESSAGE,
                    HeartbeatMessage.shortCopy(m.getLastMessage(), HeartbeatAlarmText.CTX_MESSAGE_MAX));
            putIf(ctx, HeartbeatAlarmText.CTX_RUN_ID, m.getLastRunId());
            putIf(ctx, HeartbeatAlarmText.CTX_DURATION_MS, m.getLastRunMs());
        }
        String err = down ? errorFor(HeartbeatEvaluator.PROBLEM_FAIL, m, v, now) : null;
        putError(ctx, err);
        return new MonitoringOutageService.SweepItem(HeartbeatAlarmText.TYPE_FAIL, m.getName(), HeartbeatAlarmText.DETAIL,
                !down, err, SchedulerService.chanCtx(ctx, m), recheck(m.getId(), HeartbeatEvaluator.PROBLEM_FAIL));
    }

    private MonitoringOutageService.SweepItem overrunItem(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v, long now) {
        boolean down = v.problems().contains(HeartbeatEvaluator.PROBLEM_OVERRUN);
        Map<String, Object> ctx = baseCtx(m, v);
        ctx.put("monitor_confirm_attempts", 1);
        ctx.put("monitor_confirm_interval_ms", CONFIRM_INTERVAL_MS);
        ctx.put("monitor_recovery_checks", 1);
        if (down) {
            putIf(ctx, HeartbeatAlarmText.CTX_RUN_STARTED_AT, HeartbeatAlarmText.iso(m.getLastStartMs()));
            putIf(ctx, HeartbeatAlarmText.CTX_MAX_RUNTIME, m.getMaxRuntimeSeconds());
            putIf(ctx, HeartbeatAlarmText.CTX_RUN_ID, m.getLastRunId());
            if (m.getLastStartMs() != null) ctx.put(HeartbeatAlarmText.CTX_DURATION_MS, Math.max(0L, now - m.getLastStartMs()));
        }
        String err = down ? errorFor(HeartbeatEvaluator.PROBLEM_OVERRUN, m, v, now) : null;
        putError(ctx, err);
        return new MonitoringOutageService.SweepItem(HeartbeatAlarmText.TYPE_OVERRUN, m.getName(), HeartbeatAlarmText.DETAIL,
                !down, err, SchedulerService.chanCtx(ctx, m), recheck(m.getId(), HeartbeatEvaluator.PROBLEM_OVERRUN));
    }

    /** Üç türün ortak bağlamı (zaman değerleri UTC ISO; işin metni yalnız FAIL'de ayrıca). */
    private static Map<String, Object> baseCtx(HeartbeatMonitor m, HeartbeatEvaluator.Verdict v) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("monitor_name", m.getName());
        ctx.put("monitor_id", m.getId());
        if (m.getTeamId() != null) ctx.put("team_id", m.getTeamId());
        if (m.getNotificationGroupId() != null) ctx.put("notification_group_id", m.getNotificationGroupId());
        if (m.getPurpose() != null && !m.getPurpose().isBlank()) ctx.put(HeartbeatAlarmText.CTX_PURPOSE, m.getPurpose().trim());
        ctx.put(HeartbeatAlarmText.CTX_STATE, v.state());
        putIf(ctx, HeartbeatAlarmText.CTX_EXPECTED_AT, HeartbeatAlarmText.iso(v.dueMs()));
        putIf(ctx, HeartbeatAlarmText.CTX_DEADLINE_AT, HeartbeatAlarmText.iso(v.deadlineMs()));
        putIf(ctx, HeartbeatAlarmText.CTX_LAST_SUCCESS_AT, HeartbeatAlarmText.iso(m.getLastSuccessMs()));
        putIf(ctx, HeartbeatAlarmText.CTX_LAST_SIGNAL, m.getLastSignal());
        putIf(ctx, HeartbeatAlarmText.CTX_SCHEDULE_TEXT, HeartbeatAlarmText.scheduleText(HeartbeatSchedule.specOf(m)));
        // Son kaynak IP BİLEREK yok (2026-12-03): kimlik izidir — alarm bağlamı posta / 7/24 / alarm ayrıntısına gider.
        return ctx;
    }

    /** Sistem cümlesi (kod öneki atılmış) bağlamın {@code error} anahtarına — posta / 7/24 metni buradan okur. */
    private static void putError(Map<String, Object> ctx, String itemError) {
        if (itemError == null) return;
        String sentence = HeartbeatAlarmText.stripCode(itemError);
        if (sentence != null && !sentence.isBlank()) ctx.put("error", sentence);
    }

    private static void putIf(Map<String, Object> ctx, String key, Object value) {
        if (value != null) ctx.put(key, value);
    }

    /** {@code [HB_…] cümle} — cümleler ağ sözcüğü içermez ({@link HeartbeatAlarmText}). */
    static String errorFor(String problem, HeartbeatMonitor m, HeartbeatEvaluator.Verdict v, long now) {
        return switch (problem) {
            case HeartbeatEvaluator.PROBLEM_FAIL -> HeartbeatAlarmText.itemError(HeartbeatAlarmText.CODE_FAIL,
                    HeartbeatAlarmText.failSentence(m.getLastExitCode()));
            case HeartbeatEvaluator.PROBLEM_OVERRUN -> HeartbeatAlarmText.itemError(HeartbeatAlarmText.CODE_OVERRUN,
                    HeartbeatAlarmText.overrunSentence(m.getLastStartMs(), m.getMaxRuntimeSeconds(), now));
            default -> HeartbeatAlarmText.itemError(HeartbeatAlarmText.CODE_LATE,
                    HeartbeatAlarmText.lateSentence(v.dueMs(), v.deadlineMs(), v.missedPeriods(), now));
        };
    }

    // ── Teyit: satır YENİDEN okunur (prob yok) ───────────────────────────────

    private Supplier<Map<String, Object>> recheck(Long id, String problem) {
        return () -> recheckNow(id, problem);
    }

    /**
     * Teyit / kurtarma yeniden kontrolü: izlemeyi DB'den yeniden okur ve kararı yeniden hesaplar. Ping araya girdiyse "up"
     * (tur sırasında gelen sinyal titreşimi açmaz); izleme silinmiş / duraklatılmış / anahtarsız ya da okunamıyorsa
     * "skipped" (kanıt yok — zincir iptal). Alım sessizliğinde LATE teyidi kanıt sayılmaz ("skipped").
     */
    Map<String, Object> recheckNow(Long id, String problem) {
        try {
            HeartbeatMonitor fresh = id == null ? null : monitorRepo.findById(id).orElse(null);
            if (!evaluable(fresh)) {
                return Map.of("status", "skipped", "error", "nabız izlemesi artık değerlendirilmiyor");
            }
            if (HeartbeatEvaluator.PROBLEM_LATE.equals(problem) && state.silent()) {
                return Map.of("status", "skipped", "error", "nabız alımı sessiz — gecikme kanıtı sayılmaz");
            }
            long now = clock.nowMs();
            HeartbeatEvaluator.Verdict v = HeartbeatEvaluator.evaluate(HeartbeatEvaluator.of(fresh), now, safeHolidays());
            if (!v.problems().contains(problem)) return Map.of("status", "up");
            return Map.of("status", "down", "error", errorFor(problem, fresh, v, now));
        } catch (RuntimeException e) {
            return Map.of("status", "skipped", "error", "nabız durumu okunamadı");
        }
    }

    // ── Besleme ──────────────────────────────────────────────────────────────

    private void feed(String alertType, List<MonitoringOutageService.SweepItem> items) {
        try {
            outage.handleSweepResults(alertType, items);
        } catch (RuntimeException e) {
            log.warn("Nabız {} işlenemedi: {}", alertType, e.toString(), e);
        }
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────

    /** UTC ISO ({@code yyyy-MM-dd'T'HH:mm:ss}, isteğe bağlı kesir / Z) → epoch ms; boş / bozuk → null. */
    static Long parseUtc(String iso) {
        if (iso == null || iso.isBlank()) return null;
        String s = iso.trim().replace(' ', 'T');
        if (s.endsWith("Z")) s = s.substring(0, s.length() - 1);
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Türe göre dakikada en çok bir WARN (aynı sorunun sel olmaması için); son argüman istisnaysa yalnız sınıf adı yazılır. */
    private void warn(String kind, String message, Object... args) {
        long now = wallClock.getAsLong();
        AtomicLong at = warnAt.computeIfAbsent(kind, k -> new AtomicLong(Long.MIN_VALUE / 2));
        long last = at.get();
        Object[] safe = args.clone();
        if (safe.length > 0 && safe[safe.length - 1] instanceof Throwable t) safe[safe.length - 1] = t.getClass().getSimpleName();
        if (now - last >= WARN_EVERY_MS && at.compareAndSet(last, now)) log.warn(message, safe);
        else log.debug(message, safe);
    }
}
