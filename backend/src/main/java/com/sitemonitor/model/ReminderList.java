package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Hatırlatma listesi (2026-12-11): konuya göre gruplama, seçilebilir renk ({@code ReminderRules.COLORS}). Takım listesi
 * takıma, kişisel liste sahibine aittir; liste silinince hatırlatmalar silinmez — "Listesiz"e düşer.
 */
@Entity
@Table(name = "reminder_lists", indexes = {
        @Index(name = "idx_reml_team", columnList = "team_id"),
        @Index(name = "idx_reml_owner_user", columnList = "owner_user_id")
})
@Data
@NoArgsConstructor
public class ReminderList {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_type", nullable = false, length = 8)
    private String ownerType;

    @Column(name = "team_id")
    private Long teamId;

    @JsonIgnore
    @Column(name = "owner_user_id")
    private Long ownerUserId;

    @Column(nullable = false, length = 80)
    private String name;

    @Column(nullable = false, length = 16)
    private String color = "blue";

    @Column(name = "created_at", length = 30)
    private String createdAt;

    @Version
    private Long version;
}
