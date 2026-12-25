package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Takım panosu (Kişisel Panom P-A, 2026-12-25): takımı yöneten kişinin kendi panolarından birini takıma YAYINLAMASI. Takım
 * başına tek satır (birincil anahtar = takım). Üyeler bunu salt okunur ek sekme ("Takım: &lt;ad&gt;") olarak görür; her kutu
 * izleyenin KENDİ yetkileriyle okunur. Yerleşim, kişisel pano belgesinin kutu kurallarıyla doğrulanır
 * ({@code UserPreferencesService.normalizeTeamLayout}).
 */
@Entity
@Table(name = "team_dashboards")
@Data
@NoArgsConstructor
public class TeamDashboard {

    @Id
    @Column(name = "team_id")
    private Long teamId;

    /** Yayındaki pano adı (1–40 kod noktası). */
    @Column(nullable = false, length = 80)
    private String name;

    /** Doğrulanmış yerleşim JSON'u ({@code {v:1, widgets, range?, refreshSec?, phoneWidgets?}}), en çok 64 KB. */
    @Column(name = "layout_json", columnDefinition = "TEXT", nullable = false)
    private String layoutJson;

    /** Yayınlayan kişinin o anki görünen adı (kullanıcı kimliği tutulmaz). */
    @Column(name = "published_by_name", length = 200)
    private String publishedByName;

    /** UTC {@code yyyy-MM-ddTHH:mm:ss}. */
    @Column(name = "published_at", length = 30)
    private String publishedAt;

    @Version
    private Long version;
}
