package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Takım × izleme ailesi varsayılan çalışma kılavuzu (İ3 §13, 2026-12-03). Bir takımın belirli bir izleme ailesindeki
 * (http, ping, … , cert) bütün alarmları için "Ne yapılmalı" metni — izlemenin kendi rehberi ({@link MonitorGuide})
 * YOKSA bildirimin sonuna bu eklenir. Öncelik: izleme rehberi &gt; takım × aile kılavuzu &gt; yok. Sertifika ailesi
 * (erişilebilirlik dahil) yalnız buradan kılavuz alabilir — izleme başına rehber yüzeyi yoktur.
 */
@Entity
@Table(name = "team_guides",
       uniqueConstraints = @UniqueConstraint(name = "uq_team_guides_team_family",
               columnNames = {"team_id", "family"}))
@Data
@NoArgsConstructor
public class TeamGuide {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** {@code MonitorRefResolver.family} değeri — kalıcı adlar: {@link com.sitemonitor.service.TeamGuides#FAMILIES}. */
    @Column(nullable = false, length = 20)
    private String family;

    @Column(columnDefinition = "TEXT")
    private String guide;

    @Version
    private Long version;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;

    @Column(name = "updated_by", length = 200)
    private String updatedBy;
}
