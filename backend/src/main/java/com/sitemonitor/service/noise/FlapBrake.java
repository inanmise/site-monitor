package com.sitemonitor.service.noise;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.EscalationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Titreşim (flap) freni (İ2 §14, 2026-12-03; VARSAYILAN KAPALI). Karar VERİTABANINDAN verilir (aynı anahtarın son açılışları
 * {@code alert_events}'te sayılır), pod belleğinden DEĞİL — lider değişimi kuralı (bellek liderlikle sıfırlanır) burada da
 * geçerli.
 *
 * <ul>
 *   <li><b>Açılış:</b> aynı alarm anahtarı (alan adı + tür) son {@code window-hours} saatte bu açılışla birlikte
 *       {@code min-openings} kez açıldıysa: pencerede henüz frenlenmiş açılış yoksa {@link Decision#NOTICE} (alarm normal
 *       alıcılara bir kez "titreşiyor" notuyla gider), varsa {@link Decision#SUPPRESSED} (tek tek bildirilmez —
 *       {@code notification_logs} SKIPPED satırı, saatlik özete girer, {@link FlapDigestJob}). Değişiklik alarmları (kenar
 *       tetikli, elle kapanır) frenlenmez.</li>
 *   <li><b>Kapanış:</b> frenlenen alarm {@code stable-minutes} dakika kesintisiz sağlıklı kalmadan kapanmaz
 *       ({@link #holdClose}); arada DOWN görülürse bekleme sıfırlanır ({@link #noteDown}). 0 = beklemesiz.</li>
 * </ul>
 * Ayar kapalıyken {@link #decide} sorgu yapmadan {@link Decision#NONE} döner (akış bayt bayt aynı); okuma hatası da NONE
 * (bildirim bugünkü gibi gider — fren yalnız kanıtla devreye girer). Kapanış bekletmesi yalnız frenlenmiş alarma bakar.
 */
@Slf4j
@Component
public class FlapBrake {

    public static final String NOTICE = "NOTICE";
    public static final String SUPPRESSED = "SUPPRESSED";
    /** Açılış e-postasının konu öneki (NOTICE). */
    public static final String SUBJECT_PREFIX = "[TİTREŞİYOR] ";

    /** Frenlenmeyen türler — kenar tetikli değişiklik alarmları (her değişiklik bildirilir, elle kapanır). */
    static final Set<String> EXEMPT_TYPES = Set.of(EscalationService.TYPE_DNS_CHANGED,
            EscalationService.TYPE_DOMAINMON_CHANGED, EscalationService.TYPE_KEYWORD_CHANGED);

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    public enum Decision { NONE, NOTICE, SUPPRESSED }

    /** Karar + bağlam ({@code openings} = pencere içindeki açılış sayısı, bu açılış dahil). */
    public record Verdict(Decision decision, int openings, int windowHours) {
        static final Verdict NONE_VERDICT = new Verdict(Decision.NONE, 0, 0);
        public boolean braked() { return decision != Decision.NONE; }
    }

    private final AlertEventRepository repo;
    private final AppSettingsService settings;
    private Supplier<Instant> clock = Instant::now;

    public FlapBrake(AlertEventRepository repo, AppSettingsService settings) {
        this.repo = repo;
        this.settings = settings;
    }

    /** Test dikişi. */
    void setClock(Supplier<Instant> clock) { this.clock = clock; }

    AlertNoiseSettings.Config config() {
        return AlertNoiseSettings.read(settings);
    }

    /** Fren açık mı (bellek okuması). */
    public boolean enabled() {
        return config().flapEnabled();
    }

    /**
     * Yeni açılan (kaydedilmiş, henüz bildirilmemiş) alarm için karar. Ayar kapalı / değişiklik türü / kimliksiz → NONE
     * (sorgu yok). Sayım okunamazsa NONE (bildirim bugünkü gibi gider).
     */
    public Verdict decide(AlertEvent opened) {
        if (opened == null || opened.getId() == null || opened.getDomain() == null || opened.getAlertType() == null) {
            return Verdict.NONE_VERDICT;
        }
        AlertNoiseSettings.Config cfg = config();
        if (!cfg.flapEnabled() || EXEMPT_TYPES.contains(opened.getAlertType())) return Verdict.NONE_VERDICT;
        String since = ISO.format(clock.get().minus(Duration.ofHours(cfg.flapWindowHours())));
        try {
            List<Object[]> rows = repo.countFlapOpenings(opened.getDomain(), opened.getAlertType(), since, opened.getId());
            Object[] r = rows == null || rows.isEmpty() ? null : rows.get(0);
            long prior = r != null && r.length > 0 && r[0] instanceof Number n ? n.longValue() : 0;
            long braked = r != null && r.length > 1 && r[1] instanceof Number b ? b.longValue() : 0;
            int openings = (int) Math.min(Integer.MAX_VALUE, prior + 1);
            if (openings < cfg.flapMinOpenings()) return Verdict.NONE_VERDICT;
            return new Verdict(braked > 0 ? Decision.SUPPRESSED : Decision.NOTICE, openings, cfg.flapWindowHours());
        } catch (RuntimeException e) {
            log.warn("Titreşim freni açılış sayımı okunamadı — bildirim bugünkü gibi gider: {} [{}] ({})",
                    opened.getDomain(), opened.getAlertType(), e.getClass().getSimpleName());
            return Verdict.NONE_VERDICT;
        }
    }

    /** Kararı alarma yazar (hedefli UPDATE). Yazılamazsa uyarı — gönderim kararı yine verilmiştir. */
    public void record(AlertEvent event, Decision decision) {
        if (event == null || event.getId() == null || decision == null || decision == Decision.NONE) return;
        try {
            repo.setFlapBrake(event.getId(), decision.name());
            event.setFlapBrake(decision.name());
        } catch (RuntimeException e) {
            log.warn("Titreşim freni kararı alarma yazılamadı (olay #{}): {}", event.getId(), e.getClass().getSimpleName());
        }
    }

    /**
     * Kapanış bekletmesi: {@code true} = bu tur KAPATMA. Yalnız frenlenmiş alarm, fren açık ve kararlılık süresi &gt; 0 iken.
     * İlk "kapanabilir" anı koşullu yazılır; süre dolunca {@code false} (kapanır). Okunamayan damga = beklemeden kapanır
     * (alarm asılı kalmasın).
     */
    public boolean holdClose(AlertEvent e) {
        if (e == null || e.getId() == null || e.getFlapBrake() == null) return false;
        AlertNoiseSettings.Config cfg = config();
        if (!cfg.flapEnabled() || cfg.flapStableMinutes() <= 0) return false;
        Instant now = clock.get();
        String since = e.getFlapHealthySince();
        if (since == null || since.isBlank()) {
            try {
                int n = repo.markFlapHealthySince(e.getId(), ISO.format(now));
                if (n > 0) {
                    e.setFlapHealthySince(ISO.format(now));
                    log.info("Titreşim freni: {} [{}] sağlıklı — kapanış {} dk kararlılık bekliyor (olay #{})",
                            e.getDomain(), e.getAlertType(), cfg.flapStableMinutes(), e.getId());
                }
                return true;
            } catch (RuntimeException ex) {
                log.warn("Titreşim freni bekleme damgası yazılamadı (olay #{}) — alarm beklemeden kapanır: {}",
                        e.getId(), ex.getClass().getSimpleName());
                return false;
            }
        }
        Instant start;
        try {
            start = LocalDateTime.parse(since.length() > 19 ? since.substring(0, 19) : since).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException ex) {
            return false;
        }
        if (start.isAfter(now)) start = now;   // ileri saat (başka pod'un saati) → şimdi kabul
        boolean hold = Duration.between(start, now).toMinutes() < cfg.flapStableMinutes();
        if (hold) {
            log.debug("Titreşim freni: {} [{}] kapanış bekliyor ({} dk / {} dk)", com.sitemonitor.service.SecretMask.logUrl(e.getDomain()), e.getAlertType(),
                    Duration.between(start, now).toMinutes(), cfg.flapStableMinutes());
        }
        return hold;
    }

    /** DOWN görüldü: bekleme sıfırlanır — yalnız damga doluysa yazılır (normal yolda sorgu yok). */
    public void noteDown(AlertEvent e) {
        if (e == null || e.getId() == null || e.getFlapHealthySince() == null) return;
        try {
            repo.clearFlapHealthySince(e.getId());
            e.setFlapHealthySince(null);
        } catch (RuntimeException ex) {
            log.debug("Titreşim freni bekleme damgası sıfırlanamadı (olay #{}): {}", e.getId(), ex.getClass().getSimpleName());
        }
    }

    /** Açılış iletisine eklenen not (NOTICE). */
    public static String noticeSentence(Verdict v) {
        return " Bu alarm son " + v.windowHours() + " saatte " + v.openings() + " kez açıldı (titreşiyor); "
                + "bu pencerede sonraki açılışlar tek tek bildirilmez, saatlik titreşim özetinde toplanır.";
    }

    /** SUPPRESSED açılışın karar satırı durumu. */
    public static String suppressedStatus(Verdict v) {
        return "SKIPPED: titreşim freni — bu alarm son " + v.windowHours() + " saatte " + v.openings()
                + " kez açıldı; açılış tek tek bildirilmedi, saatlik titreşim özetine girer";
    }
}
