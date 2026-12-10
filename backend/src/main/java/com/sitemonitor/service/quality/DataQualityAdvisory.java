package com.sitemonitor.service.quality;

import java.util.Arrays;
import java.util.List;

/**
 * Veri kalitesi DANIŞMA denetimleri (Öneri 13, R3, 2026-12-10) — puanın DIŞINDA kalan öneriler.
 *
 * <p><b>Puana ASLA girmez</b> (kullanıcı kararı): {@link DataQualityRule} kataloğuna eklenmez, {@link DataQualityScore}
 * onları görmez; takım / kurum puanı, bantlar, günlük görüntü ({@code data_quality_daily}), eğilim ve yönetici özeti
 * bugünkü 16 kuralla birebir aynı kalır. Yanıtta ayrı alanda ({@code advisories}) taşınır; eski istemci görmez.
 *
 * <p>Arayüz metinleri kurallarla aynı ad alanındadır: {@code dq.rule.<KOD>.title|why|fix}
 * ({@code DataQualityRuleI18nGateTest} TR + EN metni ve arayüz listesini ({@code dataQualityCodes.js}
 * {@code DATA_QUALITY_ADVISORIES}) sıra dahil pinler). Kod adları KALICIDIR.
 */
public enum DataQualityAdvisory {

    /**
     * Aktif izlemenin bütün bildirim anahtarları kapalı: takım e-postası ({@code notify_email}), kişisel push
     * ({@code notify_webhook}) ve 7/24 ({@code noc_notify}). Alarm açılır ama takıma hiçbir yoldan gitmez (yalnız
     * eskalasyon kişilerinin kendi webhook'ları — YÜKSEK / KRİTİK seviyede — kalır). Pay: aktif izlemeler.
     */
    MON_SILENT(DataQualityRule.Scope.MONITOR),
    /**
     * Katman 1–2 aktif envanter kaydının sahip takımlarının (SY ya da UG) hiçbirinde sertifika ailesi ({@code cert})
     * takım kılavuzu yok — sertifika / erişilebilirlik alarmları "Ne yapılmalı" notu olmadan gider (bu ailenin izleme
     * başına rehberi yoktur; tek kaynak takım kılavuzudur). Pay: sahibi aktif takım olan katman 1–2 aktif kayıtlar.
     */
    INV_NO_RUNBOOK(DataQualityRule.Scope.INVENTORY),
    /**
     * Katman 1 (müşteriye açık üretim) aktif kaydı olan takımda (SY ya da UG) etkin ve üyeli nöbet çizelgesi yok —
     * mesai dışı YÜKSEK / KRİTİK alarmda nöbetçiye ulaşılamaz. Pay: katman 1 varlığı olan aktif takımlar.
     */
    TEAM_NO_ONCALL(DataQualityRule.Scope.TEAM),
    /**
     * Takımın aktif eskalasyon kişisi pasif ya da SİLİNMİŞ bir hesaba bağlı — pasif hesabın adresleri bildirimlerden
     * düşer, kişi kağıt üstünde vardır ama kimse almaz. Pay: hesaba bağlı en az bir aktif eskalasyon kişisi olan aktif
     * takımlar.
     */
    TEAM_ESCALATION_PASSIVE(DataQualityRule.Scope.TEAM);

    public final DataQualityRule.Scope scope;

    DataQualityAdvisory(DataQualityRule.Scope scope) {
        this.scope = scope;
    }

    /** Katalog sırası — arayüz listesiyle aynı. */
    public static final List<String> CODES = Arrays.stream(values()).map(Enum::name).toList();
}
