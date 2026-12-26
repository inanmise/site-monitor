package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import java.time.Instant;

/** Bir ürünle eşleşen, puanı eşik üstü CVE. (cveId, productId) tekildir: aynı CVE iki kez bildirilmez. */
@Data
@Entity
@Table(name = "cve_alerts",
        uniqueConstraints = @UniqueConstraint(columnNames = {"cve_id", "product_id"}))
public class CveAlert {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "cve_id", nullable = false, length = 32)
    private String cveId;
    @Column(name = "product_id", nullable = false)
    private Long productId;
    private double score;
    @Column(columnDefinition = "TEXT")
    private String description;
    private Instant publishedAt;
    private Instant detectedAt;
    /** NONE | PENDING | SENDING | SENT | FAILED | SKIPPED | UNKNOWN */
    @Column(length = 16)
    private String emailStatus;
    private int emailAttempts;
}
