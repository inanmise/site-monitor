package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Yıl Özeti donmuş kopyası (2026-12-31): biten yılın sayıları 1 Ocak'tan sonra bir kez hesaplanıp burada saklanır, sayfa
 * o yılı bu satırdan okur. Genel yönetici "Yeniden hesapla" ile yeniler. Yazım JDBC ile (depo yok).
 */
@Entity
@Table(name = "year_review_snapshots")
@Getter @Setter @NoArgsConstructor
public class YearReviewSnapshot {

    @Id
    @Column(name = "review_year", nullable = false)
    private Integer reviewYear;

    @Column(name = "payload_json", columnDefinition = "TEXT", nullable = false)
    private String payloadJson;

    @Column(name = "computed_at", length = 30, nullable = false)
    private String computedAt;

    @Column(name = "computed_by_name", length = 200)
    private String computedByName;

    @Column(name = "frozen", nullable = false)
    private Boolean frozen;
}
