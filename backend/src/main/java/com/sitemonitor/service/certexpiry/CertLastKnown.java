package com.sitemonitor.service.certexpiry;

import com.sitemonitor.service.CertificateFacts;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * Ulaşılamayan uçta "son bilinen bitiş" (2026-12-03, S1 madde 1) — tek kural kaynağı.
 *
 * <p>Hatalı kontrol ({@code status=error}) sertifikayı okuyamaz; {@code latest_checks.not_after} null yazılır. Son
 * BAŞARILI okumanın bitişi ayrı kolonlarda saklanır ({@code last_ok_*}) ve yalnız gösterilir: "Ulaşılamıyor — son görülen
 * sertifika N gün sonra bitiyor (gg.aa'da görüldü)". Son görülenden sonra sertifika yenilenmiş olabilir; metin bu yüzden
 * hep "son görülen" der ve görüldüğü anı taşır — bayat veri taze gibi sunulmaz.
 *
 * <p>İsteğe bağlı ayar {@link #KEY_UNREACHABLE_LEVEL} (varsayılan KAPALI): açıkken ağ / DNS kaynaklı hatalı kontrolün
 * süre (EXPIRY) alarmının seviyesi = max(WARNING, son bilinen güne göre tier seviyesi). Kapalıyken alarm birebir aynı.
 */
public final class CertLastKnown {

    /** Ağ / DNS hatasında EXPIRY seviyesi son bilinen güne göre yükselsin mi (GLOBAL_ONLY, varsayılan false). */
    public static final String KEY_UNREACHABLE_LEVEL = "site.monitor.cert.unreachable-level-from-last-known";

    private CertLastKnown() {}

    /** Başarılı okuma mı: hata değil ve bitiş tarihi var. */
    public static boolean isOkRead(Map<String, Object> result) {
        if (result == null || "error".equals(result.get("status"))) return false;
        Object na = result.get("not_after");
        return na instanceof String s && !s.isBlank();
    }

    /**
     * Saklı bitişe kalan tam gün (checker kuralı: floorDiv, negatifi korur); çözülemezse null.
     * Biçim: {@code yyyy-MM-dd'T'HH:mm:ss} (UTC, dilimsiz) ya da ISO anı.
     */
    public static Integer daysUntil(String notAfterIso, Instant now) {
        Instant t = parse(notAfterIso);
        if (t == null || now == null) return null;
        long d = CertificateFacts.daysRemaining(t, now);
        if (d > Integer.MAX_VALUE || d < Integer.MIN_VALUE) return null;
        return (int) d;
    }

    /** Dilimsiz UTC zaman damgası ya da ISO anı → anı; çözülemezse null. */
    public static Instant parse(String iso) {
        if (iso == null || iso.isBlank() || iso.length() > 40) return null;
        String s = iso.trim();
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            try {
                return Instant.parse(s);
            } catch (RuntimeException e2) {
                return null;
            }
        }
    }
}
