package com.sitemonitor.service.heartbeat;

import com.sitemonitor.service.checks.AnchoredDbClock;
import com.sitemonitor.service.checks.DbClock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Nabız izlemenin saati (2026-11-26): veritabanına çapalı ({@link AnchoredDbClock}), iş makinelerinin saatine asla
 * güvenilmez — sinyalin {@code received_ms}'i, taramanın {@code now}'u ve kira-benzeri karşılaştırmalar aynı saatle.
 *
 * <p>3-3'ün ortak saat çekirdeği DEĞİL, kendi örneği: dağıtık kontrol anahtarı kapalıyken 3-3 saati hiç çapalanmaz
 * (K-1, {@code DistributedChecksOffSqlTranscriptTest}); nabız ise yalnız etkin nabız izlemesi varken (tarama) ya da bir
 * sinyal geldiğinde (alım) çapalanır — nabız izlemesi olmayan kurulumda tek bir {@code CURRENT_TIMESTAMP} deyimi çalışmaz.
 *
 * <p>{@link DbClock}'u UYGULAMAZ (faz 2, 2026-12-02): uygulasaydı bağlamda iki {@code DbClock} çekirdeği olurdu
 * ({@code anchoredDbClock}, {@code heartbeatClock}) ve türe göre {@code DbClock} isteyen her yer (3-3 / 3-4 depoları,
 * {@code SystemController}) açılışta {@code NoUniqueBeanDefinitionException} ile düşerdi — uygulama hiç başlamazdı.
 * Ayrı tür, ayrı çekirdek; içte {@link AnchoredDbClock}'a devreder.
 */
@Component
public class HeartbeatClock {

    private final DbClock delegate;

    /** Üretim kurucusu — iki kurucu var; Spring'in hangisini kullanacağı açık olmalı (yoksa varsayılan kurucu aranır, açılış düşer). */
    @org.springframework.beans.factory.annotation.Autowired
    public HeartbeatClock(JdbcTemplate jdbc) {
        this.delegate = new AnchoredDbClock(jdbc);
    }

    /** Test: verilen saat. */
    public HeartbeatClock(DbClock delegate) {
        this.delegate = delegate == null ? DbClock.SYSTEM : delegate;
    }

    /** Şimdi (epoch ms, veritabanı saatine çapalı). */
    public long nowMs() {
        return delegate.nowMs();
    }

    /** Değer şu an pod saatinden mi geliyor (çapa alınamadı). */
    public boolean stale() {
        return delegate.stale();
    }
}
