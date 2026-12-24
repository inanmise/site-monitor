package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;

import java.time.Instant;
import java.util.List;

/**
 * "Yenilendi, hâlâ etkilenen" (2026-12-24, kuantum paket K-C) — SAF kural. Bir sertifikanın EN YENİ yenilemesi (geçmişte
 * bitişi uzatan yeni parmak izi — {@link PqcRenewalHistory}) şu an sunulan sertifika ve hâlâ {@code CHROME_P256_CA}
 * nedeniyle {@code CRITICAL} ise "tuzak"tır: yenilemeyi beklemek sorunu kendiliğinden çözmez, CA aynı P-256 ara
 * sertifikasından düzenlemeye devam ediyor.
 *
 * <p>Bilinmeyen asla iddia edilmez: geçmiş okunamadı, sertifikanın parmak izi yok ya da geçmişte bulunmuyor → {@link #UNKNOWN};
 * geçmişte hiç yenileme yok → {@link #NOT_RENEWED}; daha yeni bir yenileme görülmüş ama şu an eski sertifika sunuluyor →
 * {@link #NOT_LATEST}; şu an sunulan sertifika en yeni yenilemeden SONRA görülen ama bitişi uzatmayan bir değişim (yeniden
 * anahtarlama / aynı bitişle yeniden düzenleme) → {@link #UNKNOWN} (yenilemenin kendisi değil; tarihleri başka sertifikayı
 * anlatırdı). Yalnız {@link #TRAP} sayılır / rozet alır. {@link PqcReadiness} seviyesi DEĞİŞMEZ (seviye okuma
 * anında ölçümden; tuzak geçmiş ister — bu yüzden ayrı bir neden kodu eklenmedi).
 */
public final class PqcRenewalTrap {

    private PqcRenewalTrap() {}

    /** Kural uygulanmaz: kritik değil / neden P-256 CA değil / yüklenen (elle) sertifika. */
    public static final String NOT_CANDIDATE = "NOT_CANDIDATE";
    /** Geçmiş okunamadı ya da sertifika geçmişte bulunamadı — iddia edilmez. */
    public static final String UNKNOWN = "UNKNOWN";
    /** Okunabilen geçmişte hiç yenileme yok. */
    public static final String NOT_RENEWED = "NOT_RENEWED";
    /** Daha yeni bir yenileme görülmüş, şu an daha eski sertifika sunuluyor (karışık uç) — iddia edilmez. */
    public static final String NOT_LATEST = "NOT_LATEST";
    /** En yeni yenileme hâlâ P-256 CA zincirinde. */
    public static final String TRAP = "TRAP";
    /** Durum kodları (sıra kalıcı; arayüz eşi {@code pqcRenewalModel.TRAP_STATES}). */
    public static final List<String> STATES = List.of(NOT_CANDIDATE, UNKNOWN, NOT_RENEWED, NOT_LATEST, TRAP);

    /** Hüküm; {@code renewedAt} / {@code previousNotAfter} yalnız TRAP'ta dolu. */
    public record Verdict(String state, Instant renewedAt, Instant previousNotAfter) {
        public boolean trap() { return TRAP.equals(state); }
    }

    /** Kuralın adayı mı: CRITICAL ∧ neden {@code CHROME_P256_CA} ∧ ağ sertifikası (yüklenen değil). */
    public static boolean candidate(CertificateDto c) {
        if (c == null || !PqcReadiness.CRITICAL.equals(c.getPqcLevel())) return false;
        List<String> rs = c.getPqcReasons();
        if (rs == null || !rs.contains(PqcReadiness.R_CHROME_P256_CA)) return false;
        return !PqcOverviewService.uploaded(c);
    }

    /**
     * @param domainGroups    alanın ham grupları ({@code [fingerprint, first_seen, not_after]}; null / boş = görülmedi)
     * @param historyReadable grupların okunabildiği (false → her aday {@link #UNKNOWN})
     */
    public static Verdict evaluate(CertificateDto c, List<Object[]> domainGroups, boolean historyReadable) {
        if (!candidate(c)) return new Verdict(NOT_CANDIDATE, null, null);
        if (!historyReadable) return new Verdict(UNKNOWN, null, null);
        List<PqcRenewalHistory.Group> gs = PqcRenewalHistory.of(domainGroups);
        int current = PqcRenewalHistory.indexOf(gs, c.getFingerprint());
        if (current < 0) return new Verdict(UNKNOWN, null, null);
        int last = PqcRenewalHistory.lastRenewal(gs);
        if (last < 0) return new Verdict(NOT_RENEWED, null, null);
        if (current < last) return new Verdict(NOT_LATEST, null, null);
        // Sunulan sertifika yenilemenin kendisi değil (sonraki, bitişi uzatmayan bir değişim): tarihler onu anlatmaz.
        if (current > last) return new Verdict(UNKNOWN, null, null);
        return new Verdict(TRAP, gs.get(last).firstSeen(), gs.get(last - 1).notAfter());
    }
}
