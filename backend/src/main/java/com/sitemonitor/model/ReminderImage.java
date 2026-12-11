package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Hatırlatma görseli (2026-12-11) — kanal teknik hata raporu kuralları ({@code TechErrorImageValidator}: PNG / JPEG, ≤ 5 MB,
 * ≤ 6000 px, ≤ 12 MP). {@code owner_key} ("T:&lt;takım&gt;" | "U:&lt;kişi&gt;") sahip başına toplam bayt sınırı içindir.
 * Bayt yalnız görsel ucunda okunur; listeler dar projeksiyon kullanır. {@code @Lob} yok: PostgreSQL'de BYTEA.
 */
@Entity
@Table(name = "reminder_images", indexes = {
        @Index(name = "idx_remi_reminder", columnList = "reminder_id"),
        @Index(name = "idx_remi_owner", columnList = "owner_key")
})
@Data
@NoArgsConstructor
public class ReminderImage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reminder_id", nullable = false)
    private Long reminderId;

    @Column(name = "owner_key", nullable = false, length = 40)
    private String ownerKey;

    @Column(name = "content_type", nullable = false, length = 20)
    private String contentType;

    @Column(name = "file_name", length = 200)
    private String fileName;

    @Column(nullable = false)
    private int width;

    @Column(nullable = false)
    private int height;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    /** Uzunluk H2 içindir; PostgreSQL'de BYTEA. */
    @JsonIgnore
    @Column(nullable = false, length = 10 * 1024 * 1024)
    private byte[] data;

    @Column(name = "created_at", nullable = false, length = 30)
    private String createdAt;

    @Column(name = "created_by_name", length = 200)
    private String createdByName;
}
