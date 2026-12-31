package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import java.time.Instant;

/** NVD taramasının imleci — tek satır (id=1). */
@Data
@Entity
@Table(name = "cve_sync_state")
public class CveSyncState {
    @Id
    private Long id = 1L;
    /** Bu ana kadarki değişiklikler okundu. Yalnız başarılı turda ilerler. */
    private Instant syncedUntil;
    private Instant lastAttemptAt;
    @Column(length = 300)
    private String lastError;
}
