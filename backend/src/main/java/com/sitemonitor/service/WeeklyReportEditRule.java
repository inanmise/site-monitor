package com.sitemonitor.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;

/**
 * Haftalık raporun TAKIMCA düzenlenebilirlik zaman kuralı — TEK kaynak (2026-11-26, P4; kullanıcı kararı: iade edilen rapor
 * iade anından itibaren 7 gün düzeltilebilsin). Servis ({@code requireCanModify}, geri çekme), liste / detay bayrakları
 * ({@code can_edit}, {@code can_withdraw}) ve bildirim kutusu ({@code weekly_rejected}) aynı yardımcıyı kullanır.
 *
 * <p>Kural: rapor haftası içinde bulunulan ya da bir önceki ISO haftaysa (bugünkü pencere) VEYA rapor son {@code days} × 24
 * saat içinde iade edildiyse ({@code rejected_at}). Durum şartı (DRAFT / REJECTED, geri çekmede PENDING_APPROVAL) ayrıca ve
 * bugünkü gibi denetlenir — ilk kayıt REJECTED'ı DRAFT'a çevirdiği için kural duruma değil {@code rejected_at}'e bakar.
 * {@code days = 0} → bugünkü kural birebir. Saf: veritabanı ve saat okumaz (anı çağıran verir).
 */
public final class WeeklyReportEditRule {

    /** Ayar anahtarı (kalıcı). */
    public static final String KEY = "site.monitor.weekly-report.rejected-edit-days";
    public static final int DEFAULT_DAYS = 7;
    public static final int MIN_DAYS = 0;
    public static final int MAX_DAYS = 60;

    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");

    private WeeklyReportEditRule() { }

    /** Ayar değerini 0–60 aralığına kırpar (bozuk / aralık dışı kayıt da güvenli). */
    public static int clampDays(int days) {
        return Math.max(MIN_DAYS, Math.min(MAX_DAYS, days));
    }

    /**
     * İade süresinin bitişi ({@code rejectedAt} + {@code days} gün); süre kapalıysa ({@code days ≤ 0}), iade anı yoksa ya da
     * okunamıyorsa {@code null}.
     */
    public static Instant graceUntil(String rejectedAt, int days) {
        if (days <= 0) return null;
        Instant at = parseUtc(rejectedAt);
        return at == null ? null : at.plusSeconds((long) clampDays(days) * 86_400L);
    }

    /** {@code now} iade süresi içinde mi (sınır dahil)? */
    public static boolean inGrace(String rejectedAt, int days, Instant now) {
        Instant until = graceUntil(rejectedAt, days);
        return until != null && now != null && !now.isAfter(until);
    }

    /** Rapor haftası, {@code today} günü İÇİNDE bulunulan ya da bir önceki ISO hafta mı (yıl sınırında weekBasedYear). */
    public static boolean inEditWindow(int reportYear, int weekNo, LocalDate today) {
        if (today == null) return false;
        for (LocalDate d : new LocalDate[]{today, today.minusWeeks(1)}) {
            if (d.get(WeekFields.ISO.weekBasedYear()) == reportYear && d.get(WeekFields.ISO.weekOfWeekBasedYear()) == weekNo) {
                return true;
            }
        }
        return false;
    }

    /**
     * İade süresinin dayanağı (2026-11-26, inceleme D3): iade, raporun SON kararıysa {@code rejectedAt}, değilse {@code null}
     * (süre bu raporu açmaz). Son karar = durum REJECTED ya da DRAFT (iade sonrası ilk kayıt REJECTED'ı DRAFT yapar) VE iade
     * anı son gönderimden ({@code submittedAt}) ve son onaydan ({@code approvedAt}) ÖNCE değil. Böylece iadeden sonra yeniden
     * gönderilip onaylanmış ve yönetici tarafından revizyona açılmış (DRAFT) rapor, ya da yeniden gönderilmiş (onay bekleyen)
     * rapor eski iade süresiyle açılmaz. Okunamayan karşı damga → süre yok (temkinli).
     */
    public static String graceRejectedAt(String status, String rejectedAt, String submittedAt, String approvedAt) {
        if (!"REJECTED".equals(status) && !"DRAFT".equals(status)) return null;
        Instant rejected = parseUtc(rejectedAt);
        if (rejected == null) return null;
        if (!notAfter(submittedAt, rejected) || !notAfter(approvedAt, rejected)) return null;
        return rejectedAt;
    }

    /** Damga yoksa ya da iade anından sonra değilse true; okunamıyorsa false. */
    private static boolean notAfter(String stamp, Instant rejected) {
        if (stamp == null || stamp.isBlank()) return true;
        Instant at = parseUtc(stamp);
        return at != null && !at.isAfter(rejected);
    }

    /** Zaman kuralı: hafta penceresi ∨ iade süresi. {@code year}/{@code week} null → yalnız iade süresi. */
    public static boolean timeAllows(Integer reportYear, Integer weekNo, String rejectedAt, int days, Instant now) {
        LocalDate today = now == null ? null : now.atZone(IST).toLocalDate();
        if (reportYear != null && weekNo != null && inEditWindow(reportYear, weekNo, today)) return true;
        return inGrace(rejectedAt, days, now);
    }

    /** UTC ISO ("yyyy-MM-ddTHH:mm:ss", bölgesiz) ya da Z / ofsetli → Instant; okunamazsa null. */
    static Instant parseUtc(String iso) {
        if (iso == null || iso.isBlank()) return null;
        String s = iso.trim();
        try {
            if (s.endsWith("Z") || s.endsWith("z")) return Instant.parse(s.toUpperCase(java.util.Locale.ROOT));
            int t = s.indexOf('T');
            if (t > 0 && (s.lastIndexOf('+') > t || s.lastIndexOf('-') > t)) return java.time.OffsetDateTime.parse(s).toInstant();
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        } catch (Exception e) {
            return null;
        }
    }
}
