package com.sitemonitor.service.report.executive;

import com.sitemonitor.service.schema.SchemaDdlGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Yönetici özeti "gönderim öncesi gözden geçirme" kolonları (2026-12-10, R2 — uçtan uca öneri 10) — açılışta, İDEMPOTENT
 * ({@code ReportIntegritySchemaPatch} deseni; paylaşılan {@code SchedulerService.applySchemaPatches}'e dokunulmaz).
 *
 * <ul>
 *   <li>{@code executive_summary_reports|executive_summary_team_reports.review_state|reviewed_by|reviewed_at} — ayın
 *       gözden geçirme durumu ({@code PENDING} → {@code APPROVED} / {@code AUTO}); NULL = gözden geçirme yok (eski satır,
 *       ayar kapalı). Varlıkta {@code insertable/updatable=false}, yalnız hedefli koşullu sorgular yazar.</li>
 *   <li>{@code executive_summary_team_settings.review_enabled} — takımın gözden geçirme anahtarı (NULL = kapalı).</li>
 * </ul>
 * Kolonlar varlıklarda da tanımlı (ddl-auto ekler); bu yama ddl-auto'nun sessizce atladığı ortamları kapatır. Hepsi NULLABLE,
 * varsayılansız. Her ifade kendi try/catch'inde ({@link SchemaDdlGuard} kilit beklemesi sınırlı). Kapı:
 * {@code ExecutiveSummarySchemaPatchTest}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExecutiveSummarySchemaPatch {

    /** Tablo, kolon, tür (NULLABLE). */
    record Col(String table, String column, String type) { }

    static final List<Col> COLUMNS = List.of(
            new Col("executive_summary_reports", "review_state", "VARCHAR(16)"),
            new Col("executive_summary_reports", "reviewed_by", "VARCHAR(100)"),
            new Col("executive_summary_reports", "reviewed_at", "VARCHAR(40)"),
            new Col("executive_summary_team_reports", "review_state", "VARCHAR(16)"),
            new Col("executive_summary_team_reports", "reviewed_by", "VARCHAR(100)"),
            new Col("executive_summary_team_reports", "reviewed_at", "VARCHAR(40)"),
            new Col("executive_summary_team_settings", "review_enabled", "BOOLEAN"));

    private final JdbcTemplate jdbc;

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            apply();
        } catch (Exception e) {
            log.warn("Yönetici özeti şema yaması uygulanamadı (sonraki açılışta yeniden denenecek): {}", e.getMessage());
        }
    }

    /** @return bu koşuda EKLENEN kolon sayısı (0 = güncel ya da tablo yok). */
    public int apply() {
        SchemaDdlGuard guard = new SchemaDdlGuard(jdbc);
        int added = 0;
        for (Col c : COLUMNS) {
            try {
                if (!tableExists(c.table())) continue;
                if (columnExists(c.table(), c.column())) continue;
                guard.executeBounded("ALTER TABLE " + c.table() + " ADD COLUMN " + c.column() + " " + c.type(), false);
                added++;
            } catch (Exception e) {
                log.warn("Yönetici özeti şema yaması uygulanamadı: {}.{} — {}", c.table(), c.column(), e.getMessage());
            }
        }
        if (added > 0) log.info("Yönetici özeti şema yaması: {} kolon eklendi", added);
        return added;
    }

    boolean tableExists(String table) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
              + "WHERE lower(table_schema)='public' AND lower(table_name)=lower(?)",
                Integer.class, table);
        return n != null && n > 0;
    }

    boolean columnExists(String table, String col) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns "
              + "WHERE lower(table_schema)='public' AND lower(table_name)=lower(?) AND lower(column_name)=lower(?)",
                Integer.class, table, col);
        return n != null && n > 0;
    }
}
