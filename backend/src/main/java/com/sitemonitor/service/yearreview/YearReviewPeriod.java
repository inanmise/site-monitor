package com.sitemonitor.service.yearreview;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Yıl Özeti dönemi (2026-12-31): Europe/Istanbul takvim yılı. Zaman damgaları veritabanında UTC metin
 * ({@code yyyy-MM-dd'T'HH:mm:ss}) olduğundan sınırlar UTC metin olarak üretilir; İstanbul sabit UTC+3 (yaz saati yok),
 * saatlik UTC kovası +3 saat kaydırılarak gün / ay / haftanın günü / saat bulunur.
 */
public final class YearReviewPeriod {

    public static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final int year;

    public YearReviewPeriod(int year) {
        this.year = year;
    }

    public int year() { return year; }

    /** Yıl başı (İstanbul 1 Ocak 00:00) — UTC an. */
    public Instant start() {
        return LocalDate.of(year, 1, 1).atStartOfDay(ZONE).toInstant();
    }

    /** Yıl sonu (İstanbul ertesi yıl 1 Ocak 00:00, hariç) — UTC an. */
    public Instant end() {
        return LocalDate.of(year + 1, 1, 1).atStartOfDay(ZONE).toInstant();
    }

    public String fromUtc() { return ISO.format(start()); }

    public String toUtc() { return ISO.format(end()); }

    /** İstanbul gün sınırları ({@code yyyy-MM-dd}, dahil) — İstanbul günüyle saklanan tablolar için. */
    public String firstDay() { return year + "-01-01"; }

    public String lastDay() { return year + "-12-31"; }

    /** UTC metin damgasının ({@code yyyy-MM-ddTHH[...]}) İstanbul yerel zamanı; okunamazsa null. */
    public static LocalDateTime local(String utcText) {
        if (utcText == null || utcText.length() < 13) return null;
        try {
            String s = utcText.length() >= 19 ? utcText.substring(0, 19) : utcText.substring(0, 13) + ":00:00";
            return LocalDateTime.parse(s).plusHours(3);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** UTC metin damgasının anı; okunamazsa null. */
    public static Instant instant(String utcText) {
        if (utcText == null || utcText.length() < 19) return null;
        try {
            return LocalDateTime.parse(utcText.substring(0, 19)).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** İstanbul yılı içinde mi? */
    public boolean contains(LocalDateTime local) {
        return local != null && local.getYear() == year;
    }

    /** Bugün (İstanbul) bu yıl içinde mi — yıl canlı mı? */
    public static int currentYear(Instant now) {
        return now.atZone(ZONE).getYear();
    }
}
