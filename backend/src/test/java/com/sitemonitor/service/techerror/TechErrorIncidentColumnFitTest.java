package com.sitemonitor.service.techerror;

import static com.sitemonitor.service.techerror.TechErrorIncidentLinks.GROUPS;
import static com.sitemonitor.service.techerror.TechErrorIncidentLinks.NOTE_CODES;
import static com.sitemonitor.service.techerror.TechErrorIncidentLinks.PARTS;
import static com.sitemonitor.service.techerror.TechErrorIncidentLinks.csv;
import static org.assertj.core.api.Assertions.assertThat;

import com.sitemonitor.model.TechErrorReportIncident;
import jakarta.persistence.Column;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Bağ satırının CSV sütunları, kodun yazabileceği EN UZUN değeri taşımalı (2026-12-24 hata: "Olay bilgileri" parçaları
 * eklenince 13 parçanın hepsi ~104 karakter tuttu, {@code parts} sütunu 60'tı ve rapora alma "Girilen değerlerden biri
 * izin verilen uzunluğu aşıyor" ile reddedildi). Yeni bir parça / grup / not kodu eklendiğinde bu kapı sütunun yetip
 * yetmediğini söyler; eski veritabanlarını genişleten {@code patch()} satırı da aynı uzunluğu yazmalı.
 */
class TechErrorIncidentColumnFitTest {

    private static int columnLength(String field) throws NoSuchFieldException {
        Column c = TechErrorReportIncident.class.getDeclaredField(field).getAnnotation(Column.class);
        assertThat(c).as(field + " @Column").isNotNull();
        return c.length();
    }

    @Test
    @DisplayName("tüm açıklama parçaları seçildiğinde CSV parts sütununa sığar")
    void allPartsFitTheColumn() throws Exception {
        String all = csv(PARTS, PARTS);
        assertThat(all.length()).isGreaterThan(60); // hatanın kendisi: eski sütun bunu taşıyamıyordu
        assertThat(columnLength("parts")).isEqualTo(TechErrorReportIncident.PARTS_COLUMN_LENGTH);
        assertThat(all.length()).isLessThanOrEqualTo(TechErrorReportIncident.PARTS_COLUMN_LENGTH);
        // İçe alma isteği bir parçayı iki kez de gönderebilir (denetim ≤ 2 × PARTS) — CSV yine tekildir.
        List<String> twice = new ArrayList<>(PARTS);
        twice.addAll(PARTS);
        assertThat(csv(twice, PARTS)).isEqualTo(all);
    }

    @Test
    @DisplayName("tüm gruplar sabitlenince CSV pinned sütununa, tüm not kodları sync_notes sütununa sığar")
    void groupsAndNotesFit() throws Exception {
        assertThat(csv(GROUPS, GROUPS).length()).isLessThanOrEqualTo(columnLength("pinned"));
        assertThat(csv(NOTE_CODES, NOTE_CODES).length()).isLessThanOrEqualTo(columnLength("syncNotes"));
        assertThat(TechErrorIncidentSyncService.notesCsv(NOTE_CODES)).isEqualTo(csv(NOTE_CODES, NOTE_CODES));
    }

    @Test
    @DisplayName("eski veritabanlarını genişleten şema yaması aynı uzunluğu yazar")
    void schemaPatchWidensToTheEntityLength() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/sitemonitor/service/SchedulerService.java"),
                StandardCharsets.UTF_8);
        assertThat(src).contains("patch(\"ALTER TABLE tech_error_report_incidents ALTER COLUMN parts TYPE VARCHAR("
                + TechErrorReportIncident.PARTS_COLUMN_LENGTH + ")\");");
    }
}
