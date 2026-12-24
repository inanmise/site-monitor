package com.sitemonitor.service.dbquery;

import com.sitemonitor.model.DbConnectionProfile;
import com.sitemonitor.repository.DbConnectionProfileRepository;
import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.function.LongSupplier;

/**
 * Bağlantı koruması (V-A, 2026-12-24): kimlik doğrulama devresi, günlük çalıştırma sınırı ve parola süresi kaydı. Durum
 * BAĞLANTI SATIRINDADIR (küme geneli): her karar koşullu, hedefli UPDATE'tir — pod belleği karar vermez.
 *
 * <ul>
 *   <li><b>Devre:</b> art arda {@value #DEFAULT_THRESHOLD} (ayar) {@code DB_AUTH} → devre AÇILIR; açıkken hiçbir çalıştırma
 *       bağlanmaz. Kapanır: başarılı bağlantı denemesi, parola değişimi ya da (bekleme {@code > 0} ise) tek yarı açık yoklama
 *       — yoklamayı iki pod'dan yalnız biri sahiplenir; başarısız yoklama devreyi açık tutar (sonraki yoklama bekleme sonra).</li>
 *   <li><b>Günlük sınır:</b> {@code max_runs_per_day} doluysa (İstanbul günü) bağlantı açacak çalıştırma yapılmaz — sayaç
 *       atomik ({@link DbConnectionProfileRepository#countRun}); sınır yoksa sayaç hiç yazılmaz.</li>
 *   <li><b>Parola süresi:</b> günün ilk başarılı çalıştırmasında ve her bağlantı denemesinde okunur, burada yazılır.</li>
 * </ul>
 * Her açılış / kapanış bir denetim satırı bırakır (yalnız koşullu UPDATE'i kazanan yazar).
 */
@Service
public class DbConnectionGuard {

    private static final Logger log = LoggerFactory.getLogger(DbConnectionGuard.class);

    public static final String KEY_THRESHOLD = "site.monitor.dbquery.auth-breaker-threshold";
    public static final String KEY_COOLDOWN = "site.monitor.dbquery.auth-breaker-cooldown-minutes";
    public static final int DEFAULT_THRESHOLD = 3, MIN_THRESHOLD = 1, MAX_THRESHOLD = 20;
    public static final int DEFAULT_COOLDOWN_MINUTES = 60, MAX_COOLDOWN_MINUTES = 1_440;
    /** Günlük sınırın üst değeri (form ve sunucu doğrulaması). */
    public static final int MAX_RUNS_PER_DAY = 100_000;

    /** Kalıcı hata kodları (çalıştırma satırı / API). */
    public static final String DB_AUTH_BREAKER_OPEN = "DB_AUTH_BREAKER_OPEN";
    public static final String DB_DAILY_LIMIT = "DB_DAILY_LIMIT";

    public static final String AUDIT_OPEN = "DBQUERY_CONNECTION_BREAKER_OPEN";
    public static final String AUDIT_CLOSE = "DBQUERY_CONNECTION_BREAKER_CLOSE";

    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final DbConnectionProfileRepository profiles;
    private final AppSettingsService settings;
    private AuditService audit;
    /** Saat (testler sabitler). */
    LongSupplier clock = System::currentTimeMillis;
    /** Bu pod'da başarısız yarı açık yoklama sayısı (denetim satırı yazılmaz; günlük + sayaç). */
    private final java.util.concurrent.atomic.AtomicLong probeFailures = new java.util.concurrent.atomic.AtomicLong();

    /** Bu pod'un başlangıcından beri başarısız yarı açık yoklama sayısı. */
    public long probeFailures() { return probeFailures.get(); }

    public DbConnectionGuard(DbConnectionProfileRepository profiles, AppSettingsService settings) {
        this.profiles = profiles;
        this.settings = settings;
    }

    @Autowired(required = false)
    void setAudit(AuditService audit) { this.audit = audit; }

    // ── Ayarlar ──────────────────────────────────────────────────────────────

    public int threshold() {
        try {
            int v = settings.getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD);
            return v < MIN_THRESHOLD || v > MAX_THRESHOLD ? DEFAULT_THRESHOLD : v;
        } catch (RuntimeException e) {
            return DEFAULT_THRESHOLD;
        }
    }

    /** Yarı açık yoklamanın beklemesi (dk); 0 = yalnız elle (bağlantı denemesi / parola değişimi). */
    public int cooldownMinutes() {
        try {
            int v = settings.getInt(KEY_COOLDOWN, DEFAULT_COOLDOWN_MINUTES);
            return v < 0 || v > MAX_COOLDOWN_MINUTES ? DEFAULT_COOLDOWN_MINUTES : v;
        } catch (RuntimeException e) {
            return DEFAULT_COOLDOWN_MINUTES;
        }
    }

    /**
     * Ayar kaydı doğrulaması ({@code AppSettingsService.save}): eşik {@value #MIN_THRESHOLD}–{@value #MAX_THRESHOLD}, bekleme
     * 0–{@value #MAX_COOLDOWN_MINUTES} dk; boş = varsayılan. Başka anahtar → dokunmaz. Alan hatası TAM anahtar.
     */
    public static void validateSetting(String key, String value) {
        if (!KEY_THRESHOLD.equals(key) && !KEY_COOLDOWN.equals(key)) return;
        if (value == null || value.isBlank()) return;
        boolean threshold = KEY_THRESHOLD.equals(key);
        int min = threshold ? MIN_THRESHOLD : 0, max = threshold ? MAX_THRESHOLD : MAX_COOLDOWN_MINUTES;
        Integer v = null;
        String t = value.trim();
        if (t.length() <= 6 && t.chars().allMatch(ch -> ch >= '0' && ch <= '9')) v = Integer.valueOf(t);
        if (v == null || v < min || v > max) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(key, threshold
                    ? com.sitemonitor.util.Msg.t("Parola reddi eşiği " + min + "–" + max + " arasında bir tam sayı olmalı.",
                            "The password rejection threshold must be a whole number between " + min + " and " + max + ".")
                    : com.sitemonitor.util.Msg.t("Yoklama beklemesi 0–" + max + " dakika arasında bir tam sayı olmalı (0 = yalnız elle).",
                            "The probe wait must be a whole number between 0 and " + max + " minutes (0 = manual only)."));
        }
    }

    // ── Devre ────────────────────────────────────────────────────────────────

    public static boolean breakerOpen(DbConnectionProfile p) {
        return p != null && p.getAuthBreakerOpenAt() != null && !p.getAuthBreakerOpenAt().isBlank();
    }

    /** Çalıştırma kapısının kararı. */
    public enum Gate { ALLOW, PROBE, BLOCKED }

    /**
     * Zamanlanmış çalıştırmanın devre kapısı (kararı verir VE yoklamayı sahiplenir): kapalı → ALLOW; açık ve yoklama vakti
     * geldi ve sahiplenme KAZANILDI → PROBE (tek bağlantı denemesi); aksi BLOCKED (bağlanmaz). {@code probeAllowed} false
     * (elle / deneme / teyit) → açık devre her zaman BLOCKED. Çalıştırıcı {@link #decide} + izin/sınır + {@link #claimProbe}
     * sırasını kullanır (denenmeyen yoklama hak tüketmesin, inceleme 2026-12-24); bu birleşik biçim aynı kuraldır.
     */
    public Gate gate(DbConnectionProfile p, boolean probeAllowed) {
        Gate g = decide(p, probeAllowed);
        if (g != Gate.PROBE) return g;
        return claimProbe(p) != null ? Gate.PROBE : Gate.BLOCKED;
    }

    /**
     * Kapı kararı, YAZMADAN: kapalı → ALLOW; açık + yoklama izni + bekleme doldu → PROBE (henüz sahiplenilmedi — çağıran
     * izin ve günlük sınırı aldıktan sonra {@link #claimProbe} ile sahiplenir); aksi BLOCKED.
     */
    public Gate decide(DbConnectionProfile p, boolean probeAllowed) {
        if (!breakerOpen(p)) return Gate.ALLOW;
        if (!probeAllowed || p.getId() == null) return Gate.BLOCKED;
        int cooldown = cooldownMinutes();
        if (cooldown <= 0) return Gate.BLOCKED;
        String seen = p.getAuthBreakerProbeAt();
        Instant base = parse(seen != null && !seen.isBlank() ? seen : p.getAuthBreakerOpenAt());
        Instant now = Instant.ofEpochMilli(clock.getAsLong());
        if (base != null && base.plus(cooldown, ChronoUnit.MINUTES).isAfter(now)) return Gate.BLOCKED;
        return Gate.PROBE;
    }

    /** Sahiplenilmiş yarı açık yoklama ({@link #releaseProbe} için: devrenin açılış anı, önceki ve yazılan damga). */
    public record ProbeClaim(String openAt, String previous, String claimedAt) { }

    /**
     * Yarı açık yoklamayı SAHİPLENİR (koşullu UPDATE — iki pod'dan yalnız biri kazanır). Kazanılamadı / yazılamadı → null
     * (çağıran bağlanmaz). Vakit denetimi {@link #decide}'dadır.
     */
    public ProbeClaim claimProbe(DbConnectionProfile p) {
        if (!breakerOpen(p) || p.getId() == null) return null;
        String openAt = p.getAuthBreakerOpenAt(), seen = p.getAuthBreakerProbeAt();
        boolean first = seen == null || seen.isBlank();
        String at = ISO.format(Instant.ofEpochMilli(clock.getAsLong()).truncatedTo(ChronoUnit.SECONDS));
        try {
            int won = first ? profiles.claimFirstAuthProbe(p.getId(), openAt, at)
                    : profiles.claimNextAuthProbe(p.getId(), openAt, seen, at);
            return won == 1 ? new ProbeClaim(openAt, first ? null : seen, at) : null;
        } catch (RuntimeException e) {
            log.debug("Bağlantı devresi yoklaması sahiplenilemedi (#{}): {}", p.getId(), e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Sahiplenilen ama bağlanılmayan (günlük sınır doldu …) yoklamanın hakkını geri verir: damga yalnız hâlâ bu
     * sahiplenmenin değeriyse önceki değerine döner (koşullu) — sonraki zamanlanmış çalıştırma yeniden yoklayabilir.
     */
    public void releaseProbe(Long profileId, ProbeClaim claim) {
        if (profileId == null || claim == null) return;
        try {
            if (claim.previous() == null)
                profiles.releaseFirstAuthProbe(profileId, claim.openAt(), claim.claimedAt());
            else profiles.releaseNextAuthProbe(profileId, claim.openAt(), claim.claimedAt(), claim.previous());
        } catch (RuntimeException e) {
            log.debug("Bağlantı devresi yoklaması geri verilemedi (#{}): {}", profileId, e.getClass().getSimpleName());
        }
    }

    /**
     * Bağlantıyı açan bir girişimin sonucu: {@code DB_AUTH} sayacı artırır (eşikte devre açılır; yoklamaysa açık kalır),
     * oturum açma başarılıysa ({@code loginWorked}) sayaç sıfırlanır ve devre (yoklamadaysa) kapanır. Diğer hatalar
     * (erişilemez, zaman aşımı…) devreye dokunmaz.
     */
    public void afterAttempt(DbConnectionProfile p, String failureReason, boolean loginWorked, boolean probe, String via) {
        if (p == null || p.getId() == null) return;
        Long id = p.getId();
        try {
            if (DbQueryErrors.DB_AUTH.equals(failureReason)) {
                if (probe || breakerOpen(p)) {
                    // Başarısız yarı açık yoklama devreyi AÇIK tutar — yeni bir açılış değildir, denetim satırı yazılmaz
                    // (yalnız gerçek açılış denetlenir; inceleme 2026-12-24): günlük satırı + pod sayacı. Açıkken yapılan
                    // bağlantı denemesi (kullanıcının kendi işlemi, ayrıca denetlenir) devre satırına yazmaz.
                    if (probe) {
                        probeFailures.incrementAndGet();
                        log.warn("Veritabanı bağlantısı #{} yarı açık yoklaması yine parola reddi aldı — devre açık kalıyor "
                                + "(sonraki yoklama {} dk sonra)", id, cooldownMinutes());
                    }
                    return;
                }
                profiles.noteAuthFail(id);
                int th = threshold();
                String at = ISO.format(Instant.ofEpochMilli(clock.getAsLong()).truncatedTo(ChronoUnit.SECONDS));
                if (profiles.openAuthBreaker(id, at, th) == 1) {
                    log.warn("Veritabanı bağlantısı #{} parolası art arda {} kez reddedildi — kimlik doğrulama devresi "
                            + "AÇILDI (bağlantı yeniden denenmeyecek; parolayı düzeltip bağlantıyı deneyin)", id, th);
                    audit(AUDIT_OPEN, id, "{\"reason\":\"auth_failures\",\"threshold\":" + th + ",\"via\":\"" + safe(via) + "\"}");
                }
                return;
            }
            if (loginWorked) {
                if (probe || breakerOpen(p)) {
                    if (profiles.closeAuthBreaker(id) == 1) {
                        log.info("Veritabanı bağlantısı #{} kimlik doğrulama devresi KAPANDI ({})", id, safe(via));
                        audit(AUDIT_CLOSE, id, "{\"reason\":\"" + (probe ? "probe_ok" : "login_ok") + "\",\"via\":\""
                                + safe(via) + "\"}");
                    }
                } else {
                    profiles.resetAuthFails(id);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Bağlantı devresi durumu yazılamadı (#{}): {}", id, e.getClass().getSimpleName());
        }
    }

    /** Parola değişti (düzenleme / kayıt): devre kapanır, sayaç sıfırlanır — açıksa denetim satırı. */
    public void onPasswordChanged(Long profileId) {
        if (profileId == null) return;
        try {
            if (profiles.closeAuthBreaker(profileId) == 1)
                audit(AUDIT_CLOSE, profileId, "{\"reason\":\"password_changed\"}");
            else profiles.resetAuthFails(profileId);
        } catch (RuntimeException e) {
            log.warn("Bağlantı devresi sıfırlanamadı (#{}): {}", profileId, e.getClass().getSimpleName());
        }
        try {
            // Yeni parolanın süresi eskisinden farklı olabilir — bir sonraki deneme / çalıştırma yeniden okur
            profiles.recordPasswordExpiry(profileId, null, null, null);
        } catch (RuntimeException e) {
            log.debug("Bağlantı parola süresi sıfırlanamadı (#{}): {}", profileId, e.getClass().getSimpleName());
        }
    }

    /** Oturum açma başarılı sayılır mı: sorgu çalıştı ya da hata oturum AÇILDIKTAN sonra geldi. */
    public static boolean loginWorked(boolean ok, String failureReason) {
        return ok || DbQueryErrors.DB_SQL_ERROR.equals(failureReason)
                || DbQueryErrors.DB_ACCOUNT_WRITABLE.equals(failureReason);
    }

    // ── Günlük sınır ─────────────────────────────────────────────────────────

    /** Bugün (İstanbul) — {@code yyyy-MM-dd}. */
    public String today() {
        return LocalDate.ofInstant(Instant.ofEpochMilli(clock.getAsLong()), DbPasswordExpiry.ORG_ZONE).toString();
    }

    /** Sınır var mı (1..{@value #MAX_RUNS_PER_DAY}). */
    public static Integer limitOf(DbConnectionProfile p) {
        Integer v = p == null ? null : p.getMaxRunsPerDay();
        return v == null || v < 1 ? null : Math.min(v, MAX_RUNS_PER_DAY);
    }

    /** Bugünkü sayı (sayaç başka güne aitse 0). */
    public int runsToday(DbConnectionProfile p) {
        if (p == null || p.getRunsDay() == null || !p.getRunsDay().equals(today())) return 0;
        return p.getRunsToday() == null ? 0 : p.getRunsToday();
    }

    /** Okunan satıra göre bugün sınır dolu mu (ön kontrol — kesin karar {@link #countRun}). */
    public boolean limitReached(DbConnectionProfile p) {
        Integer limit = limitOf(p);
        return limit != null && runsToday(p) >= limit;
    }

    /** Bir çalıştırmayı sayar; sınır doluysa false (çalıştırma yapılmaz). Sınır yoksa yazmadan true. */
    public boolean countRun(DbConnectionProfile p) {
        Integer limit = limitOf(p);
        if (limit == null || p.getId() == null) return true;
        try {
            return profiles.countRun(p.getId(), today(), limit) == 1;
        } catch (RuntimeException e) {
            // Sayaç yazılamadı: sınır bir koruma ama bilinmeyen durumda izleme durmasın — çalıştırma yapılır (WARN)
            log.warn("Bağlantının günlük çalıştırma sayacı yazılamadı (#{}): {}", p.getId(), e.getClass().getSimpleName());
            return true;
        }
    }

    /** Sınırın sıfırlanacağı an (İstanbul gece yarısı) — Retry-After için saniye. */
    public long secondsToMidnight() {
        Instant now = Instant.ofEpochMilli(clock.getAsLong());
        Instant next = LocalDate.ofInstant(now, DbPasswordExpiry.ORG_ZONE).plusDays(1)
                .atStartOfDay(DbPasswordExpiry.ORG_ZONE).toInstant();
        return Math.max(1, ChronoUnit.SECONDS.between(now, next));
    }

    // ── Parola süresi ────────────────────────────────────────────────────────

    /** Bu çalıştırma parola süresini okumalı mı: bugün (İstanbul) henüz okunmadı. */
    public boolean needsExpiryRead(DbConnectionProfile p) {
        if (p == null || p.getId() == null) return false;
        Instant checked = parse(p.getPasswordExpiryCheckedAt());
        if (checked == null) return true;
        return !LocalDate.ofInstant(checked, DbPasswordExpiry.ORG_ZONE).toString().equals(today());
    }

    public void recordExpiry(Long profileId, DbPasswordExpiry.Result r) {
        if (profileId == null || r == null) return;
        try {
            String at = ISO.format(Instant.ofEpochMilli(clock.getAsLong()).truncatedTo(ChronoUnit.SECONDS));
            String exp = r.expiresAt() == null ? null : ISO.format(r.expiresAt().truncatedTo(ChronoUnit.SECONDS));
            profiles.recordPasswordExpiry(profileId, r.state(), DbPasswordExpiry.EXPIRES.equals(r.state()) ? exp : null, at);
        } catch (RuntimeException e) {
            log.warn("Bağlantı parola süresi yazılamadı (#{}): {}", profileId, e.getClass().getSimpleName());
        }
    }

    // ── yardımcılar ──────────────────────────────────────────────────────────

    static Instant parse(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return ISO.parse(iso.trim(), Instant::from);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void audit(String type, Long id, String detail) {
        if (audit == null) return;
        try {
            audit.recordSystemEvent(type, "DBQUERY_CONNECTION", String.valueOf(id), detail);
        } catch (RuntimeException e) {
            log.debug("Bağlantı devresi denetim satırı yazılamadı (#{}): {}", id, e.getClass().getSimpleName());
        }
    }

    private static String safe(String v) {
        if (v == null) return "";
        StringBuilder b = new StringBuilder(Math.min(v.length(), 32));
        for (int i = 0; i < v.length() && b.length() < 32; i++) {
            char c = v.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_') b.append(c);
        }
        return b.toString();
    }
}
