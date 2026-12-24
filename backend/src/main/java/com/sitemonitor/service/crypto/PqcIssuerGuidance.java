package com.sitemonitor.service.crypto;

import com.sitemonitor.service.keyword.KeywordFold;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Veren CA'ya göre yenileme rehberi (2026-12-24, kuantum paket K-C) — SAF VERİ kataloğu. Anahtar: veren CA'nın CN'i,
 * Türkçe harf katlamasıyla ({@link KeywordFold}) TAM eşleşme ("WE1" asla "WE10" ile eşleşmez). Eşleşmeyen her etkilenen
 * CA genel metni alır ({@link #GENERIC}). Metinler arayüzde çevrilir ({@code pqp.guide.<KOD>.*}); burada yalnız kod,
 * kesim günü ve sonraki ara sertifika adları durur.
 *
 * <p>Ekranda CA adı geçmesi kullanıcının kabul ettiği bilinçli istisnadır (2026-12-24). Kaynaklar:
 * <ul>
 *   <li>{@code GTS_WE_P256}: Google Trust Services ara sertifika geçişi — ECDSA P-256 anahtarlı WE1–WE5 ara
 *       sertifikalarının TAMAMINDAN düzenleme en geç 11 Ocak 2027'de durur; yerlerine ECDSA P-384 anahtarlı WE6–WE10
 *       gelir. Kesim günü yenilenen sertifika hâlâ WE serisinden gelebilir, bu yüzden ilk GÜVENLİ gün 12 Ocak 2027'dir.
 *       Kaynaklar: Mozilla bug 2104141 (https://bugzilla.mozilla.org/show_bug.cgi?id=2104141) ve Google Trust Services
 *       depo / duyuruları (https://pki.goog/repository/).</li>
 *   <li>Kural günü (15 Mart 2027): Chrome Root Program — Chrome Root Store zincirinde ECDSA P-256 CA anahtarına
 *       güvenin kaldırılması (bkz. {@link ChromeP256CaRule}).</li>
 * </ul>
 */
public final class PqcIssuerGuidance {

    private PqcIssuerGuidance() {}

    /** Google Trust Services WE1–WE5 (ECDSA P-256 ara sertifikalar; Mozilla bug 2104141). */
    public static final String GTS_WE_P256 = "GTS_WE_P256";
    /** Diğer etkilenen CA'lar: P-256 olmayan bir ara sertifikadan (P-384 / RSA) yeniden düzenleme istenir. */
    public static final String GENERIC = "GENERIC";
    /** Kod listesi (sıra kalıcı; arayüz eşi {@code pqcRenewalModel.GUIDANCE_CODES}). */
    public static final List<String> CODES = List.of(GTS_WE_P256, GENERIC);

    /**
     * GTS'in P-256 ara sertifikalardan düzenlemeyi en geç bıraktığı gün (11 Ocak 2027) değil, ondan SONRAKİ ilk güvenli
     * gün (İstanbul takvimi): bu günden itibaren yenilenen sertifika WE6–WE10'dan gelir. Kesim günü kendisi güvenli değildir.
     */
    public static final LocalDate GTS_WE_P256_SAFE_FROM = LocalDate.of(2027, 1, 12);

    /** Katalog girdisi: katlanmış CN, kod, ilk güvenli gün (yoksa null), sonraki ara sertifikalar (yoksa null). */
    record Entry(String cnFolded, String code, LocalDate cutoff, String next) { }

    /** GTS'in P-256 ara sertifikaları (Mozilla bug 2104141): WE1–WE5 aynı rehberi alır; tam ad eşleşmesi. */
    static final List<Entry> CATALOG = List.of(
            new Entry("we1", GTS_WE_P256, GTS_WE_P256_SAFE_FROM, "WE6–WE10"),
            new Entry("we2", GTS_WE_P256, GTS_WE_P256_SAFE_FROM, "WE6–WE10"),
            new Entry("we3", GTS_WE_P256, GTS_WE_P256_SAFE_FROM, "WE6–WE10"),
            new Entry("we4", GTS_WE_P256, GTS_WE_P256_SAFE_FROM, "WE6–WE10"),
            new Entry("we5", GTS_WE_P256, GTS_WE_P256_SAFE_FROM, "WE6–WE10"));

    /** Rehber: kod, veren CA (gösterim), ilk güvenli gün ({@code cutoff}), sonraki ara sertifikalar. */
    public record Guidance(String code, String issuer, LocalDate cutoff, String next) { }

    /** Veren CA adına göre rehber; ad yoksa / eşleşmezse {@link #GENERIC}. */
    public static Guidance of(String issuerCn) {
        String trimmed = issuerCn == null ? null : issuerCn.trim();
        String folded = trimmed == null ? null : KeywordFold.fold(trimmed);
        if (folded != null && !folded.isEmpty()) {
            for (Entry e : CATALOG) {
                if (e.cnFolded().equals(folded)) return new Guidance(e.code(), trimmed, e.cutoff(), e.next());
            }
        }
        return new Guidance(GENERIC, trimmed == null || trimmed.isEmpty() ? null : trimmed, null, null);
    }

    /** İlk güvenli güne kalan gün (İstanbul günü; 0 = bugünden itibaren güvenli, negatif = geçti); yoksa null. */
    public static Long daysLeft(Guidance g, LocalDate today) {
        if (g == null || g.cutoff() == null || today == null) return null;
        return ChronoUnit.DAYS.between(today, g.cutoff());
    }

    /**
     * API biçimi: {@code {code, issuer, cutoff, cutoff_days_left, next}} — {@code cutoff} = ilk güvenli gün (kesim yoksa iki
     * alan null); {@code cutoff_days_left} > 0 iken yenilemek henüz güvenli değildir.
     */
    public static Map<String, Object> api(Guidance g, LocalDate today) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", g.code());
        m.put("issuer", g.issuer());
        m.put("cutoff", g.cutoff() == null ? null : g.cutoff().toString());
        m.put("cutoff_days_left", daysLeft(g, today));
        m.put("next", g.next());
        return m;
    }
}
