package com.sitemonitor.service.crypto;

import java.util.Map;

/**
 * Takım kuantum hazırlık puanı (2026-12-12, kuantum geçişi paket F2). SAF; tek tanım — Kuantum Geçişi sayfasının takım
 * tablosu, takım eğilimi ve kurum puanı aynı kuralı kullanır.
 *
 * <p>Puan = 100 × (HAZIR × 1 + KISMİ × 0,5 + RİSK × 0,25 + KRİTİK × 0) ÷ KARARLI, AŞAĞI yuvarlanmış tam sayı (0–100).
 * KARARLI = KRİTİK + RİSK + KISMİ + HAZIR. BİLİNMEYEN paydaya girmez, ayrı sayılır ({@link Score#unknown});
 * UYGULANMAZ (yüklenen sertifika — bağlantı ölçülemez) hiç sayılmaz. Hiç kararlı sertifika yoksa puan {@code null}
 * (veri yok — asla 0 ya da yeşil değil). Aşağı yuvarlama hedef karşılaştırmasıyla tutarlıdır: tam sayı hedef T için
 * {@code floor(x) >= T} ancak ve ancak {@code x >= T} — hedefin hemen altındaki bir oran hiçbir zaman hedefte görünmez.
 */
public final class PqcTeamScore {

    /** Kurum hedefi (Ayarlar → Genel → Kuantum geçişi; GLOBAL_ONLY, kayıtta 0–100 katı). Hedef tarih kural günüdür. */
    public static final String KEY_TARGET = "site.monitor.pqc.team-target";
    public static final int DEFAULT_TARGET = 90;
    public static final int MIN_TARGET = 0;
    public static final int MAX_TARGET = 100;

    /** Okuma anı: aralık dışı (ortam değişkeni, eski kayıt) değer varsayılana düşer — sayfa asla bozuk hedef çizmez. */
    public static int targetOrDefault(int v) {
        return v < MIN_TARGET || v > MAX_TARGET ? DEFAULT_TARGET : v;
    }

    /** Ağırlıklar dördün katı: 4 = HAZIR, 2 = KISMİ, 1 = RİSK, 0 = KRİTİK (tam sayı aritmetiği, kayan nokta yok). */
    static final int W_READY = 4, W_PARTIAL = 2, W_RISK = 1, W_CRITICAL = 0, W_SCALE = 4;

    /**
     * @param score   0–100 ya da null (kararlı sertifika yok)
     * @param decided paydaki sertifika sayısı
     * @param unknown bilinmeyen (ölçülmemiş) sertifika sayısı — paydaya girmez, ayrıca bildirilir
     */
    public record Score(Integer score, int decided, int unknown) {}

    private PqcTeamScore() {}

    /** Seviye sayaçlarından ({@link PqcReadiness#LEVELS} anahtarları; eksik anahtar 0). */
    public static Score of(Map<String, ? extends Number> levels) {
        if (levels == null) return new Score(null, 0, 0);
        return of(n(levels.get(PqcReadiness.CRITICAL)), n(levels.get(PqcReadiness.RISK)), n(levels.get(PqcReadiness.PARTIAL)),
                n(levels.get(PqcReadiness.READY)), n(levels.get(PqcReadiness.UNKNOWN)));
    }

    public static Score of(int critical, int risk, int partial, int ready, int unknown) {
        long decided = (long) Math.max(0, critical) + Math.max(0, risk) + Math.max(0, partial) + Math.max(0, ready);
        int unk = Math.max(0, unknown);
        if (decided <= 0) return new Score(null, 0, unk);
        long weighted = (long) Math.max(0, ready) * W_READY + (long) Math.max(0, partial) * W_PARTIAL
                + (long) Math.max(0, risk) * W_RISK + (long) Math.max(0, critical) * W_CRITICAL;
        long score = (weighted * 100L) / (decided * W_SCALE);   // tam sayı bölmesi = aşağı yuvarlama
        return new Score((int) Math.max(0, Math.min(100, score)), (int) decided, unk);
    }

    /** Hedefin altında mı; puan bilinmiyorsa null (bilinmeyen ne "altında" ne "üstünde"). */
    public static Boolean belowTarget(Integer score, int target) {
        return score == null ? null : score < target;
    }

    private static int n(Number v) {
        return v == null ? 0 : v.intValue();
    }
}
