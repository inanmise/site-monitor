package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Yıl Özeti metinleri (2026-12-31): yıl × dil başına giriş, teşekkür, gelecek yıl daveti ve öne çıkanlar listesi. Yalnız
 * genel yönetici yazar; satır yoksa koddaki varsayılan metin gösterilir. {@code version} iyimser kilit (koşullu UPDATE).
 * Yazım JDBC ile (depo yok).
 */
@Entity
@Table(name = "year_review_texts",
       uniqueConstraints = @UniqueConstraint(name = "uq_yrt_year_lang", columnNames = {"review_year", "lang"}))
@Getter @Setter @NoArgsConstructor
public class YearReviewText {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "review_year", nullable = false)
    private Integer reviewYear;

    /** {@code tr} | {@code en}. */
    @Column(name = "lang", nullable = false, length = 4)
    private String lang;

    @Column(name = "intro", columnDefinition = "TEXT")
    private String intro;

    @Column(name = "thanks_text", columnDefinition = "TEXT")
    private String thanksText;

    @Column(name = "invite_text", columnDefinition = "TEXT")
    private String inviteText;

    /** JSON dizi: [{"title","body"}]. */
    @Column(name = "highlights_json", columnDefinition = "TEXT")
    private String highlightsJson;

    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;

    @Column(name = "updated_by_name", length = 200)
    private String updatedByName;
}
