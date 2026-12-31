package com.sitemonitor.service.crypto;

import com.sitemonitor.service.AppSettingsService;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * Kurum iç hedef tarihi (2026-12-24, paket K-D): {@value #KEY} (GLOBAL_ONLY, grup {@code pqc}; boş = Chrome kural günü
 * {@link PqcOverviewService#DEADLINE}). Doluysa geri sayım, hız kartı, takım hızı ve geri sayım bildirimleri BU tarihi
 * kullanır; sayfa iki tarihi de gösterir. Kayıt katı ({@link #problem}), çalışma anı hoşgörülü ({@link #parse}: bozuk
 * değer = ayar yok → Chrome günü).
 */
public final class PqcTarget {

    private PqcTarget() {}

    public static final String KEY = "site.monitor.pqc.internal-target-date";
    /** Geçmişe en çok bu kadar gün geri (kayıt kuralı): eski bir hedef yanlışlıkla saklanmasın. */
    public static final int MAX_PAST_DAYS = 365;

    /** Kayıt doğrulaması: null = geçerli (boş da geçerli — ayarı kaldırır); aksi halde hata nedeni kodu. */
    public static String problem(String raw, LocalDate today) {
        if (raw == null || raw.isBlank()) return null;
        LocalDate d = parseStrict(raw);
        if (d == null) return "format";
        if (d.isBefore(today.minusDays(MAX_PAST_DAYS))) return "too_old";
        if (d.isAfter(PqcOverviewService.DEADLINE)) return "after_deadline";
        return null;
    }

    /** {@code yyyy-MM-dd} gerçek gün; aksi halde null. */
    static LocalDate parseStrict(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() != 10 || s.charAt(4) != '-' || s.charAt(7) != '-') return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Hoşgörülü okuma: kurallara uyan değer, yoksa null (Chrome günü kullanılır). */
    public static LocalDate parse(String raw) {
        LocalDate d = parseStrict(raw);
        if (d == null || d.isAfter(PqcOverviewService.DEADLINE)) return null;
        return d;
    }

    /** Ayardan iç hedef (okunamazsa / boşsa null). */
    public static LocalDate internal(AppSettingsService settings) {
        if (settings == null) return null;
        try {
            return parse(settings.getString(KEY, ""));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Etkin hedef: iç hedef, yoksa Chrome kural günü. */
    public static LocalDate effective(AppSettingsService settings) {
        LocalDate d = internal(settings);
        return d == null ? PqcOverviewService.DEADLINE : d;
    }
}
