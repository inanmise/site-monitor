package com.sitemonitor.service;

import com.sitemonitor.service.cache.CacheBus;
import com.sitemonitor.service.cache.CacheBusNames;
import com.sitemonitor.model.QuietDigestItem;
import com.sitemonitor.model.Team;
import com.sitemonitor.repository.QuietDigestItemRepository;
import com.sitemonitor.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Takım sessiz saatleri (2026-10-01, onaylı öneri 15) — "Tanımlanmadıkça bildirim zamanı değişmez. Kritik alarmlar
 * sessiz saatte de gider, ertelenen her bildirim kayda geçer."
 *
 * <p><b>Karar.</b> Bir alarm bildirimi (açılış / seviye artışı / günlük hatırlatma — {@link #DEFERRABLE_TRIGGERS}) bir
 * sahip takımın penceresine düşer ve seviyesi o takım için ertelenebilirse ({@link QuietHours#defers}: varsayılan yalnız
 * UYARI; KRİTİK asla) o takımın alıcıları (takım adresi / bildirim grubu, takım kişileri, üyelerin push'u) bildirimi
 * ŞİMDİ almaz; alarm {@code quiet_digest_items}'a yazılır ve pencere bitince tek özet e-postasıyla gider
 * ({@link QuietDigestService}). Elle yeniden gönderim (MANUAL) bilinçli bir eylemdir — ertelenmez.
 *
 * <p><b>Maliyet.</b> Ayarlar bellek-içi önbellekten okunur: dakikada en çok BİR sorgu ({@code findQuietConfigured}),
 * alarm/alıcı başına sorgu YOK. Tanımlı takım yoksa harita boştur ve gönderim yolu bugünküyle bayt bayt aynıdır. Ayar
 * değişince bu pod'da önbellek hemen düşer ({@link #invalidate}); öteki pod'lar önbellek veri yoluyla (2026-10-22, çok pod
 * R2-A, MP-30: {@link CacheBus}, ad {@link CacheBusNames#QUIET_HOURS}) en geç bir yoklama aralığında (~2 sn) görür —
 * eskiden {@link #CACHE_TTL} boyunca tarama lideri kapatılan pencerede UYARI postasını özete erteliyordu (ya da tersi).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamQuietHoursService {

    /** Ertelenebilen e-posta tetikleri. MANUAL (elle yeniden gönderim) ve çözüm ertelenmez. */
    public static final List<String> DEFERRABLE_TRIGGERS = List.of("INITIAL", "ESCALATION", "DAILY_REALERT",
            "ACK_EXPIRED");   // süresi dolan onayın hatırlatması da bir hatırlatmadır (2026-11-19)
    /** Eskalasyon adımı ertelemesinin kayıt tetiği (adım pencere sonrasına bekletilir). */
    public static final String STEP_TRIGGER = "ESCALATION_STEP";
    static final Duration CACHE_TTL = Duration.ofSeconds(60);
    static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final TeamRepository teamRepo;
    private final QuietDigestItemRepository itemRepo;

    /** Test kancası (paket-özel). */
    Clock clock = Clock.systemUTC();

    private record Snapshot(Map<Long, QuietHours> byTeam, long loadedAtMillis) {}

    private volatile Snapshot snapshot;

    public Instant now() {
        return Instant.now(clock);
    }

    /** Sessiz saati tanımlı takımlar → pencere (önbellek; bayatsa TEK sorguyla tazelenir). Hata = boş harita. */
    Map<Long, QuietHours> configured() {
        Snapshot s = snapshot;
        long nowMs = clock.millis();
        if (s != null && nowMs - s.loadedAtMillis() < CACHE_TTL.toMillis()) return s.byTeam();
        return reload(nowMs).byTeam();
    }

    private synchronized Snapshot reload(long nowMs) {
        Snapshot s = snapshot;
        if (s != null && nowMs - s.loadedAtMillis() < CACHE_TTL.toMillis()) return s;
        long gen = generation.get();
        Map<Long, QuietHours> map = new HashMap<>();
        try {
            for (Team t : teamRepo.findQuietConfigured()) {
                if (t == null || t.getId() == null) continue;
                QuietHours q = QuietHours.parse(t.getQuietStart(), t.getQuietEnd(), t.getQuietDays(), t.getQuietMinLevel());
                if (q != null) map.put(t.getId(), q);
            }
        } catch (Exception e) {
            // DB anlık düştüyse: bilinen son ayar (bayat işaretli önceki görüntü) kullanılır — öteki pod'un boşaltması hıçkırıkta
            // tüm pod'larda sessiz saati kaldırmasın (çok pod R2-A inceleme C-2). Önceki görüntü yoksa (açılış, kolon henüz yok):
            // sessiz saat YOK say — bildirim asla engellenmez (eski davranış).
            map.clear();
            if (s != null) map.putAll(s.byTeam());
            log.debug("Sessiz saat ayarları okunamadı ({}): {}", s != null ? "önceki ayar kullanılıyor" : "pencere yok sayıldı",
                    e.getMessage());
        }
        Snapshot fresh = new Snapshot(Map.copyOf(map), nowMs);
        if (generation.get() == gen) snapshot = fresh;   // yükleme sırasında boşaltıldıysa saklanmaz
        return fresh;
    }

    /** Takım ayarı değişti — bu pod'un önbelleği hemen düşer; öteki pod'lar veri yoluyla (MP-30). */
    public void invalidate() {
        invalidateLocal();
        CacheBus b = cacheBus;
        if (b != null) b.bump(CacheBusNames.QUIET_HOURS);
    }

    /** Pod'lar arası boşaltma (MP-30) — yoksa yalnız bu pod. */
    private volatile CacheBus cacheBus;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCacheBus(CacheBus bus) {
        this.cacheBus = bus;
        if (bus != null) bus.register(CacheBusNames.QUIET_HOURS, this::invalidateLocal);
    }

    /** Yalnız bu pod (yeniden yayın yok). Kuşak artar: boşaltmadan ÖNCE başlamış yükleme eski ayarı saklamaz. */
    void invalidateLocal() {
        generation.incrementAndGet();
        // SİLİNMEZ, bayat işaretlenir: yeniden okuma hata verirse önceki ayar kullanılır (C-2)
        Snapshot s = snapshot;
        snapshot = s == null ? null : new Snapshot(s.byTeam(), Long.MIN_VALUE / 2);
    }

    private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();

    public boolean anyConfigured() {
        return !configured().isEmpty();
    }

    public boolean isConfigured(Long teamId) {
        return teamId != null && configured().containsKey(teamId);
    }

    /** Takımın {@code now} anındaki pencere oluşumu; pencere dışı / ayar yok → null. */
    public QuietHours.Occurrence activeWindow(Long teamId, Instant now) {
        if (teamId == null) return null;
        QuietHours q = configured().get(teamId);
        return q == null ? null : q.occurrenceAt(now);
    }

    /** Bu seviyedeki bildirim bu takım için ŞİMDİ ertelenir mi? Ertelenirse pencere, değilse null. */
    public QuietHours.Occurrence deferral(Long teamId, String level, Instant now) {
        if (teamId == null) return null;
        QuietHours q = configured().get(teamId);
        if (q == null || !q.defers(level)) return null;
        return q.occurrenceAt(now);
    }

    /**
     * Otomatik seviye yükseltme kapısı (İ2 §8, 2026-12-03 inceleme): bu seviyedeki alarm bu takım için ŞU AN pencerede
     * erteleniyor mu ({@link Hold#inWindow}) ya da en son ertelenen pencere {@code since} anından SONRA mı bitti
     * ({@link Hold#endedAt}) — yükseltme sessiz saati delmesin, onaysız süre pencere bitişinden sayılsın. Takımda pencere
     * yok / seviye ertelenmiyor / okunamadı → {@code null} (bugünkü davranış).
     */
    public Hold raiseHold(Long teamId, String level, Instant now, Instant since) {
        if (teamId == null || now == null) return null;
        try {
            QuietHours q = configured().get(teamId);
            if (q == null || !q.defers(level)) return null;
            QuietHours.Occurrence occ = q.occurrenceAt(now);
            if (occ != null) return new Hold(true, occ.endInstant());
            Instant last = q.lastEndBefore(now);
            if (last != null && since != null && last.isAfter(since)) return new Hold(false, last);
            return null;
        } catch (Exception e) {
            log.debug("Sessiz saat yükseltme kararı verilemedi (takım {}): {}", teamId, e.getMessage());
            return null;
        }
    }

    /** {@link #raiseHold} sonucu: pencere içinde mi, ve ilgili pencerenin bitişi. */
    public record Hold(boolean inWindow, Instant endedAt) {}

    /**
     * Fırtına üyesinin BİREYSEL push'u (2026-10-03) ŞİMDİ takımın sessiz saatine mi düşüyor? {@code EscalationService}
     * e-posta hunisinin push kuralının tek takımlık eşi: ertelenebilir tetik ({@link #DEFERRABLE_TRIGGERS}) + takımda
     * pencere tanımlı + seviye ertelenir + şu an pencerede. Özet kaydı YAZMAZ — fırtınada e-postayı fırtına postası taşır;
     * push yalnız karar satırı ({@code SKIPPED_TEAM_QUIET}) bırakır. Takım / tetik yoksa ya da hata olursa false (push gider).
     */
    public boolean defersPush(Long teamId, String level, String mailTrigger) {
        if (teamId == null || mailTrigger == null || !DEFERRABLE_TRIGGERS.contains(mailTrigger)) return false;
        try {
            return isConfigured(teamId) && deferral(teamId, level, now()) != null;
        } catch (Exception e) {
            log.debug("Sessiz saat push kararı verilemedi (takım {}) — push gönderiliyor: {}", teamId, e.getMessage());
            return false;
        }
    }

    /**
     * Ertelemeyi kaydeder (yoksa). Aynı (alarm, takım, pencere) için ikinci çağrı yeni satır açmaz.
     *
     * @return kayıt BU çağrıda oluştuysa true
     */
    public boolean recordDeferral(Long alertEventId, Long teamId, QuietHours.Occurrence occ, String level,
                                  String trigger, Instant now) {
        if (alertEventId == null || teamId == null || occ == null) return false;
        QuietDigestItem i = new QuietDigestItem();
        i.setAlertEventId(alertEventId);
        i.setTeamId(teamId);
        i.setWindowKey(occ.key());
        i.setWindowEnd(ISO.format(occ.endInstant()));
        i.setAlertLevel(level);
        i.setFirstTrigger(trigger);
        i.setOpeningDeferred("INITIAL".equals(trigger));
        i.setDeferredAt(ISO.format(now));
        try {
            itemRepo.saveAndFlush(i);
            return true;
        } catch (DataIntegrityViolationException dup) {
            return false;   // bu pencerede zaten ertelenmiş — özet bir kez
        }
    }

    /** Takım(lar) pencere içinde bu alarm için ertelenmeyen bildirim aldı → bekleyen kayıt özette tekrar edilmez. */
    public void supersede(Long alertEventId, Collection<Long> teamIds, Instant now) {
        if (alertEventId == null || teamIds == null || teamIds.isEmpty()) return;
        itemRepo.supersede(alertEventId, teamIds, ISO.format(now));
    }

    /** Alarmın bekleyen (özeti gitmemiş, geçersizleşmemiş) kayıtları. */
    public List<QuietDigestItem> pendingForEvent(Long alertEventId) {
        if (alertEventId == null) return List.of();
        return itemRepo.findPendingByAlertEventId(alertEventId);
    }

    /** Toplu: alarm → bekleyen kaydı olan takımlar (eskalasyon adımı turu; tur başına bir sorgu). */
    public Map<Long, Set<Long>> pendingTeamsByEvent(Collection<Long> alertEventIds) {
        Map<Long, Set<Long>> out = new HashMap<>();
        if (alertEventIds == null || alertEventIds.isEmpty()) return out;
        for (QuietDigestItem i : itemRepo.findPendingByAlertEventIdIn(alertEventIds)) {
            out.computeIfAbsent(i.getAlertEventId(), k -> new HashSet<>()).add(i.getTeamId());
        }
        return out;
    }
}
