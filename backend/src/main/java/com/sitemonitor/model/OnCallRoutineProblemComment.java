package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Nöbet rutini sorununa yanıt / yorum (2026-12-02): düz metin (≤ 2000 karakter), düzenlenmez; yalnız yazan silebilir.
 * Sorun silinince birlikte silinir. Yalnız düz SQL yazar.
 */
@Entity
@Table(name = "oncall_routine_problem_comments",
        indexes = @Index(name = "idx_orpc_problem", columnList = "problem_id, id"))
@Data
@NoArgsConstructor
public class OnCallRoutineProblemComment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "problem_id", nullable = false)
    private Long problemId;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String body;

    @JsonIgnore
    @Column(name = "author_id")
    private Long authorId;

    @Column(name = "author_name", length = 200)
    private String authorName;

    @Column(name = "created_at", length = 19, nullable = false)
    private String createdAt;
}
