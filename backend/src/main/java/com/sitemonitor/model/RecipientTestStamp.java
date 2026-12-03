package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Bildirim grubu / takım adresi test postasının son sonucu (Y2, 2026-12-03). Hedef başına TEK satır ({@code kind} GROUP |
 * TEAM × {@code target_id}); yalnız test postası ucunun hedefli UPDATE / INSERT'ü yazar. {@code last_ok_at} = en son
 * "başarılı" test (en az bir adres kabul edildi ya da kuyruğa alındı VE hiçbiri reddedilmedi). Adres listesi SAKLANMAZ —
 * yalnız sınıf sayıları ({@code last_summary}, ör. {@code accepted=2,rejected=1}).
 */
@Entity
@Table(name = "recipient_test_stamps",
        uniqueConstraints = @UniqueConstraint(name = "uk_recipient_test_stamp", columnNames = {"kind", "target_id"}))
@Data
@NoArgsConstructor
public class RecipientTestStamp {

    public static final String KIND_GROUP = "GROUP";
    public static final String KIND_TEAM = "TEAM";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "kind", length = 10, nullable = false)
    private String kind;

    @Column(name = "target_id", nullable = false)
    private Long targetId;

    @Column(name = "last_at", length = 30)
    private String lastAt;

    @Column(name = "last_ok_at", length = 30)
    private String lastOkAt;

    @Column(name = "last_by", length = 120)
    private String lastBy;

    @Column(name = "last_summary", length = 200)
    private String lastSummary;
}
