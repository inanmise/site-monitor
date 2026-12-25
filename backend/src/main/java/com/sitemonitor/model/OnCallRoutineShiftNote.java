package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

/**
 * Nöbet rutini vardiya devir notu (2026-12-24, N-C) — takım × gün × vardiya: vardiyanın sorumlusunun bir sonraki vardiyaya
 * kısa notu. Yalnız depo yazar (ekle-yoksa + {@code note_version} karşılaştırmalı UPDATE); varlık şemayı kurar.
 */
@Entity
@DynamicUpdate
@Table(name = "oncall_routine_shift_notes",
        uniqueConstraints = @UniqueConstraint(name = "uk_orsn_team_day_shift", columnNames = {"team_id", "routine_day", "shift_id"}))
@Data
@NoArgsConstructor
public class OnCallRoutineShiftNote {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(name = "routine_day", length = 10, nullable = false)
    private String routineDay;

    @Column(name = "shift_id", length = 40, nullable = false)
    private String shiftId;

    @Column(columnDefinition = "TEXT")
    private String note;

    @Column(name = "note_version", nullable = false)
    private Integer noteVersion = 0;

    @JsonIgnore
    @Column(name = "note_by_id")
    private Long noteById;

    @Column(name = "note_by_name", length = 200)
    private String noteByName;

    @Column(name = "note_at", length = 30)
    private String noteAt;

    @Column(name = "created_at", length = 30)
    private String createdAt;
}
