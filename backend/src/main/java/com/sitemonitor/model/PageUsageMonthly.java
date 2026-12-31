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
 * Aylık ekran kullanımı (Yıl Özeti, 2026-12-31) — kişisel veri YOK: ay × sekme başına kişi-gün, ping, tekil kişi ve tekil
 * takım SAYISI. {@code page_usage_daily} (90 gün saklanır) her gün {@code PageUsageMonthlyJob} ile bu tabloya özetlenir;
 * böylece günlük ham satırlar silinse de yıllık ekran istatistiği kalır. Satır yazımı JDBC ile (depo yok); bu sınıf yalnız
 * şemayı tanımlar. Sekme {@code *} = ayın TÜM ekranlarındaki tekil kişi sayısı (ekranlar arası tekrar sayılmaz).
 */
@Entity
@Table(name = "page_usage_monthly",
       uniqueConstraints = @UniqueConstraint(name = "uq_pum_month_tab", columnNames = {"usage_month", "tab"}))
@Getter @Setter @NoArgsConstructor
public class PageUsageMonthly {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Europe/Istanbul ayı ({@code yyyy-MM}). */
    @Column(name = "usage_month", nullable = false, length = 7)
    private String usageMonth;

    /** Sekme anahtarı; {@code *} = ayın tümü. */
    @Column(name = "tab", nullable = false, length = 40)
    private String tab;

    /** Kişi-gün: (gün, kişi) çifti sayısı. */
    @Column(name = "person_days", nullable = false)
    private Long personDays;

    /** Ping toplamı (15 sn'de bir; süre tahmini için). */
    @Column(name = "pings", nullable = false)
    private Long pings;

    @Column(name = "unique_users", nullable = false)
    private Integer uniqueUsers;

    /** Birincil takımı bilinen kişilerin tekil takım sayısı (bilinmiyorsa null). */
    @Column(name = "unique_teams")
    private Integer uniqueTeams;

    @Column(name = "first_day", length = 10)
    private String firstDay;

    @Column(name = "last_day", length = 10)
    private String lastDay;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;
}
