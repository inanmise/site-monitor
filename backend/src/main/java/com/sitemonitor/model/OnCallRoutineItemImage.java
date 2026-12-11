package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Nöbet rutini görevinin KANIT görseli (paket A, 2026-12-11) — sorun görselinin deseni: yalnız PNG / JPEG, tür / boyut /
 * piksel yüklemede baytlardan doğrulanır ({@code TechErrorImageValidator}); görev satırı başına en çok 4, takımın toplam
 * görsel sınırı (200 MB) sorun görselleriyle ORTAKTIR. {@code @Lob} bilinçli olarak yok (PostgreSQL'de BYTEA).
 */
@Entity
@Table(name = "oncall_routine_item_images",
        indexes = @Index(name = "idx_orii_item", columnList = "item_id"))
@Data
@NoArgsConstructor
public class OnCallRoutineItemImage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "item_id", nullable = false)
    private Long itemId;

    @Column(name = "content_type", length = 20, nullable = false)
    private String contentType;

    @Column(name = "file_name", length = 200)
    private String fileName;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(nullable = false)
    private Integer width;

    @Column(nullable = false)
    private Integer height;

    @JsonIgnore
    @Column(nullable = false, length = 10 * 1024 * 1024)
    private byte[] data;

    @Column(name = "created_by_name", length = 200)
    private String createdByName;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
