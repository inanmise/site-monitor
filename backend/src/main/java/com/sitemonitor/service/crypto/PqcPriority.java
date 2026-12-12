package com.sitemonitor.service.crypto;

import com.sitemonitor.model.DataSensitivity;

import java.util.List;

/**
 * Kuantum geçişi eylem listesinin ÖNCELİK puanı (2026-12-12, paket G3). SAF ve tek kaynak; ön yüz ikizi
 * {@code components/pqc/pqcPriorityModel.js} aynı doğruluk tablosuyla ({@code PqcPriorityTest.TABLE}) sınanır.
 *
 * <p>Puan 0–100 = seviye + veri hassasiyeti + katman + "şimdi topla, sonra çöz" (HNDL) eki, 100'de kesilir:
 * <ul>
 *   <li>seviye: KRİTİK {@value #L_CRITICAL}, RİSK {@value #L_RISK}, KISMİ {@value #L_PARTIAL}; diğer seviyeler eylem
 *       listesinde değildir → puan {@code null};</li>
 *   <li>hassasiyet ({@link DataSensitivity}): GENEL {@value #S_PUBLIC}, İÇ {@value #S_INTERNAL}, GİZLİ
 *       {@value #S_CONFIDENTIAL}, ÇOK GİZLİ {@value #S_SECRET}; BELİRTİLMEMİŞ {@value #S_UNKNOWN} — bilinmeyen asla
 *       "düşük" sayılmaz (GENEL ve İÇ'in üstünde);</li>
 *   <li>katman: 1 {@value #T1}, 2 {@value #T2}, 3 {@value #T3}, 4 {@value #T4}, katmansız {@value #T_NONE};</li>
 *   <li>HNDL eki {@value #HNDL_BONUS}: nedenlerde {@code NO_PQ_KEX} ya da {@code NO_TLS13} VAR ve hassasiyet GİZLİ / ÇOK
 *       GİZLİ — bugün kaydedilen trafik kuantum bilgisayarla yıllar sonra çözülebilir; zincir sorunu olmasa bile üste
 *       çıkar (RİSK + ÇOK GİZLİ + HNDL > KRİTİK + GENEL).</li>
 * </ul>
 * HNDL durumu: {@code true} risk altında, {@code false} değil (neden yok ya da hassasiyet düşük), {@code null} neden var
 * ama hassasiyet belirtilmemiş (bilinmiyor — ayrı sayılır). Bant: ≥{@value #BAND_P1} P1 · ≥{@value #BAND_P2} P2 ·
 * ≥{@value #BAND_P3} P3 · altı P4.
 */
public final class PqcPriority {

    public static final int L_CRITICAL = 50, L_RISK = 30, L_PARTIAL = 10;
    public static final int S_PUBLIC = 0, S_INTERNAL = 5, S_UNKNOWN = 10, S_CONFIDENTIAL = 15, S_SECRET = 25;
    public static final int T1 = 15, T2 = 10, T3 = 5, T4 = 0, T_NONE = 7;
    public static final int HNDL_BONUS = 25;
    public static final int MAX = 100;
    public static final int BAND_P1 = 70, BAND_P2 = 50, BAND_P3 = 30;

    /** HNDL nedenleri: kuantum sonrası anahtar değişimi yok / TLS 1.3 yok. */
    public static final List<String> HNDL_REASONS = List.of(PqcReadiness.R_NO_PQ_KEX, PqcReadiness.R_NO_TLS13);

    /**
     * @param priority 0–100 ya da null (eylem listesi dışında bir seviye)
     * @param band     P1–P4 ya da null
     * @param hndl     true risk, false değil, null bilinmiyor (neden var, hassasiyet belirtilmemiş)
     * @param exposed  nedenlerde HNDL nedeni var mı (hassasiyetten bağımsız)
     */
    public record Result(Integer priority, String band, Boolean hndl, boolean exposed) {}

    private PqcPriority() {}

    public static Result of(String level, List<String> reasons, String sensitivity, Integer tier) {
        boolean exposed = false;
        if (reasons != null) for (String r : reasons) if (r != null && HNDL_REASONS.contains(r)) { exposed = true; break; }
        String sens = sensitivity != null && DataSensitivity.VALUES.contains(sensitivity) ? sensitivity : null;
        Boolean hndl = !exposed ? Boolean.FALSE : sens == null ? null : DataSensitivity.high(sens);
        Integer lp = levelPoints(level);
        if (lp == null) return new Result(null, null, hndl, exposed);
        int total = lp + sensitivityPoints(sens) + tierPoints(tier) + (Boolean.TRUE.equals(hndl) ? HNDL_BONUS : 0);
        total = Math.max(0, Math.min(MAX, total));
        return new Result(total, band(total), hndl, exposed);
    }

    static Integer levelPoints(String level) {
        if (PqcReadiness.CRITICAL.equals(level)) return L_CRITICAL;
        if (PqcReadiness.RISK.equals(level)) return L_RISK;
        if (PqcReadiness.PARTIAL.equals(level)) return L_PARTIAL;
        return null;
    }

    static int sensitivityPoints(String code) {
        if (code == null) return S_UNKNOWN;
        return switch (code) {
            case DataSensitivity.PUBLIC -> S_PUBLIC;
            case DataSensitivity.INTERNAL -> S_INTERNAL;
            case DataSensitivity.CONFIDENTIAL -> S_CONFIDENTIAL;
            case DataSensitivity.SECRET -> S_SECRET;
            default -> S_UNKNOWN;
        };
    }

    static int tierPoints(Integer tier) {
        if (tier == null) return T_NONE;
        return switch (tier) { case 1 -> T1; case 2 -> T2; case 3 -> T3; case 4 -> T4; default -> T_NONE; };
    }

    public static String band(int score) {
        if (score >= BAND_P1) return "P1";
        if (score >= BAND_P2) return "P2";
        if (score >= BAND_P3) return "P3";
        return "P4";
    }
}
