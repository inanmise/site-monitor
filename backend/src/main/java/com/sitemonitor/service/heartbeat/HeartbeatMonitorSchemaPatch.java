package com.sitemonitor.service.heartbeat;

import com.sitemonitor.service.schema.DeferredIndexBuilder;
import com.sitemonitor.service.schema.SchemaDdlGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Nabız izleme adının TÜM takımlarda tekilliği (2026-11-26) — PostgreSQL tekil ifade indeksi {@value #NAME_INDEX}
 * ({@code LOWER(name)}). Alarm anahtarı izleme ADIDIR (dbquery emsali, {@code DbQueryMonitorSchemaPatch}): denetleyicinin
 * "önce bak, sonra kaydet" denetimi iki pod'da aynı anda geçebilirdi; indeks ikinci kaydı keser, denetleyici ihlali aynı
 * 409'a ({@code DUPLICATE_RECORD}, alan {@code name}) çevirir.
 *
 * <p>Açılışta, İDEMPOTENT: indeks katalogda varsa ifade hiç çalışmaz ({@link SchemaDdlGuard#alreadyInPlace}); yoksa kilit
 * beklemesi sınırlı kurulur (tablo küçüktür — izleme tanımları). Var olan aynı adlı kayıtlar indeksi kurdurmaz: UYARI, adlar
 * günlükte (en çok 10), sonraki açılışta yeniden denenir. H2'de ifade indeksi yok. Tür okunamazsa bu açılışta hiçbir şey
 * yapılmaz (asla "PostgreSQL değil → bitti").
 */
@Slf4j
@Service
public class HeartbeatMonitorSchemaPatch {

    /** İndeks adı — KALICI (denetleyici ihlal tanıması da bunu arar). */
    public static final String NAME_INDEX = "ux_hbm_name_lower";

    /** Tek dize: {@code SchemaDdlGuardPostgresTest} kaynak taramasıyla "açılıştan sonra zaten yerinde" kapısına girer. */
    public static final String DDL = "CREATE UNIQUE INDEX IF NOT EXISTS ux_hbm_name_lower ON heartbeat_monitors ((LOWER(name)))";

    static final String SQL_DUPLICATES = "SELECT MIN(name) FROM heartbeat_monitors GROUP BY LOWER(name) HAVING COUNT(*) > 1 "
            + "ORDER BY MIN(name) LIMIT 10";

    private final JdbcTemplate jdbc;

    public HeartbeatMonitorSchemaPatch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            apply();
        } catch (Exception e) {
            log.warn("Nabız izleme ad indeksi yaması uygulanamadı (sonraki açılışta yeniden denenecek): {}",
                    e.getClass().getSimpleName());
        }
    }

    /** @return {@code true} = indeks bu koşuda kuruldu; {@code false} = zaten vardı, PostgreSQL değil, tür bilinmiyor ya da kurulamadı. */
    public boolean apply() {
        Boolean pg = DeferredIndexBuilder.postgresOrNull(jdbc.getDataSource());
        if (pg == null) {
            log.info("Nabız izleme ad indeksi: veritabanı türü okunamadı — bu açılışta atlandı, sonraki açılışta yeniden denenecek");
            return false;
        }
        if (!pg) return false;
        SchemaDdlGuard guard = new SchemaDdlGuard(jdbc);
        if (guard.alreadyInPlace(DDL)) return false;
        try {
            guard.executeBounded(DDL, false);
            log.info("Nabız izleme ad indeksi kuruldu ({}) — izleme adı tüm takımlarda tekil", NAME_INDEX);
            return true;
        } catch (Exception e) {
            if (SchemaDdlGuard.isLockTimeout(e)) {
                log.warn("Nabız izleme ad indeksi kurulamadı: tablo kilidi {} sn içinde alınamadı — sonraki açılışta yeniden denenecek",
                        SchemaDdlGuard.LOCK_TIMEOUT_SECONDS);
                return false;
            }
            List<String> dup = duplicates();
            if (!dup.isEmpty()) {
                log.warn("Nabız izleme ad indeksi kurulamadı: aynı adlı izlemeler var ({}) — biri yeniden adlandırılınca sonraki "
                        + "açılışta kurulur; uygulama yeni çift adı bu arada da reddeder", String.join(", ", dup));
            } else {
                log.warn("Nabız izleme ad indeksi kurulamadı (sonraki açılışta yeniden denenecek): {}", e.getClass().getSimpleName());
            }
            return false;
        }
    }

    /** Var olan aynı adlı izlemeler (en çok 10); okunamazsa boş. */
    List<String> duplicates() {
        try {
            return jdbc.queryForList(SQL_DUPLICATES, String.class);
        } catch (Exception e) {
            return List.of();
        }
    }
}
