package com.sitemonitor.service;

import com.sitemonitor.model.RememberMeToken;
import com.sitemonitor.repository.RememberMeTokenRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class RememberMeService {

    public static final String COOKIE_NAME = "site-monitor-remember";
    /** Rename öncesi verilmiş cookie'ler — okuma/silmede tanınır ki mevcut "beni hatırla"
     *  oturumları rename ile düşmesin; yeni cookie her zaman yeni adla yazılır. */
    public static final String LEGACY_COOKIE_NAME = "cert-monitor-remember";   // geriye-uyum: eski cookie adı

    @Value("${site.monitor.remember.ttl-seconds:604800}")
    private long ttlSeconds;

    /**
     * Mutlak tavan (2026-12-11): sürgülü süre her kullanımda 7 gün uzar, ama belirteç oluşturulduğu andan en çok bu kadar
     * yaşar — çalınmış bir çerez düzenli kullanılsa bile sonsuza dek geçerli kalmasın. 0 ya da negatif = tavan yok.
     */
    @Value("${site.monitor.remember.max-lifetime-seconds:2592000}")
    private long maxLifetimeSeconds;

    private final RememberMeTokenRepository repo;

    /** Meta'sız üretim — geriye uyum (testler ve eski çağıranlar). */
    public String generateToken(String username) {
        return generateToken(username, null, null);
    }

    /**
     * Token üretir ve cihaz meta'sını yazar (Cihaz Geçmişi ekranı).
     *
     * <p>Meta KİMLİK DOĞRULAMA verisi DEĞİL — eşleştirme hâlâ yalnız hash üzerinden yapılır;
     * bunlar kullanıcının kendi cihazını listede tanıyabilmesi içindir. Ham UA SAKLANMAZ,
     * yalnız {@link UserAgentSummary} özeti tutulur.
     *
     * @param username CANONICAL kullanıcı adı (yazılan case DEĞİL) — iptal yolu da bununla arar
     */
    public String generateToken(String username, String ip, String userAgent) {
        String token = UUID.randomUUID().toString();   // ham token yalnız cookie'de; DB'de SHA-256 hash'i saklanır
        RememberMeToken entity = new RememberMeToken();
        entity.setToken(sha256(token));
        entity.setUsername(username);
        entity.setExpiresAt(Instant.now().getEpochSecond() + ttlSeconds);
        entity.setCreatedAt(nowIso());
        entity.setIpAddress(ip);
        entity.setUaSummary(UserAgentSummary.labelOf(userAgent));
        repo.save(entity);
        log.debug("Remember-me token oluşturuldu: user={}", username);
        return token;
    }

    public Optional<String> validate(String token) {
        return validate(token, null);
    }

    /**
     * Token'ı doğrular ve BAŞARILIYSA "son kullanım" izini günceller — Cihaz Geçmişi ekranında
     * "bu cihaz en son ne zaman otomatik girdi" sorusunun cevabı budur; onsuz kullanılmayan bir
     * cihaz hâlâ taze görünürdü.
     *
     * <p>İz yazımı BEST-EFFORT: hata yutulur, çünkü bir güncelleme hatası GİRİŞİ engellememeli.
     */
    public Optional<String> validate(String token, String ip) {
        if (token == null || token.isBlank()) return Optional.empty();
        Optional<RememberMeToken> row = repo.findByToken(sha256(token))
                .filter(t -> Instant.now().getEpochSecond() < t.getExpiresAt());
        row.ifPresent(t -> {
            try {
                repo.touchUse(t.getId(), nowIso(), (ip != null && !ip.isBlank()) ? ip : t.getIpAddress());
            } catch (Exception e) {
                log.debug("Remember-me son-kullanım izi yazılamadı: {}", e.getMessage());
            }
        });
        return row.map(RememberMeToken::getUsername);
    }

    /** Çerez belirteci süresi dolmamış ve verilen kullanıcıya mı ait? Salt okuma — "son kullanım" izine dokunmaz. */
    public boolean isValidFor(String token, String username) {
        if (token == null || token.isBlank() || username == null) return false;
        return repo.findByToken(sha256(token))
                .filter(t -> Instant.now().getEpochSecond() < t.getExpiresAt())
                .map(RememberMeToken::getUsername)
                .filter(username::equalsIgnoreCase)
                .isPresent();
    }

    /**
     * SÜRGÜLÜ SÜRE (2026-12-11, kullanıcı kararı: "her kullanımda 7 gün uzasın"): geçerli belirtecin bitişini şimdi + TTL'ye,
     * en çok oluşturulma + {@code max-lifetime-seconds} tavanına ilerletir. Belirteç bu kullanıcıya ait değilse, süresi
     * dolmuşsa, silinmişse ya da tavana ulaşmışsa hiçbir şey yazılmaz.
     *
     * @return uzatıldıysa çerezin yeni Max-Age'i (saniye); aksi hâlde boş — çağıran çerezi yalnız doluysa yeniden yazar.
     *         Hata yutulur (uzatma girişi asla engellemez).
     */
    public java.util.OptionalLong slide(String rawToken, String username) {
        if (rawToken == null || rawToken.isBlank() || username == null) return java.util.OptionalLong.empty();
        try {
            Optional<RememberMeToken> row = repo.findByToken(sha256(rawToken));
            if (row.isEmpty()) return java.util.OptionalLong.empty();
            RememberMeToken t = row.get();
            long now = Instant.now().getEpochSecond();
            if (t.getExpiresAt() <= now || !username.equalsIgnoreCase(t.getUsername())) return java.util.OptionalLong.empty();
            long target = slideTarget(t, now);
            if (target <= t.getExpiresAt()) return java.util.OptionalLong.empty();
            if (repo.extendIfUnchanged(t.getId(), t.getExpiresAt(), target, now) != 1) return java.util.OptionalLong.empty();
            return java.util.OptionalLong.of(target - now);
        } catch (Exception e) {
            log.debug("Remember-me süresi uzatılamadı: {}", e.getMessage());
            return java.util.OptionalLong.empty();
        }
    }

    /**
     * Yeni bitiş: şimdi + TTL, tavan açıksa oluşturulma + tavanı aşmaz. Tavan açıkken oluşturulma okunamıyorsa (tarihsiz
     * eski satır) UZATILMAZ — mevcut bitiş döner (2026-12-24 prod kapısı): eski yedek "ilk bitiş − TTL" her uzatmadan sonra
     * İLERİ kayıyordu (bitiş değişince türetilen oluşturulma da değişir), tavan hiç dolmuyor, belirteç sonsuza dek uzuyordu.
     * Böyle bir satır ilk bitişinde düşer; kullanıcı bir kez yeniden girer (yeni satır oluşturulma damgasıyla yazılır).
     */
    long slideTarget(RememberMeToken t, long now) {
        long target = now + ttlSeconds;
        if (maxLifetimeSeconds > 0) {
            Long created = createdEpoch(t);
            if (created == null) return t.getExpiresAt();
            target = Math.min(target, created + maxLifetimeSeconds);
        }
        return target;
    }

    /** Oluşturulma anı (epoch sn); boş / okunamayan damga → {@code null}. */
    private static Long createdEpoch(RememberMeToken t) {
        String c = t.getCreatedAt();
        if (c == null || c.isBlank()) return null;
        try {
            return java.time.LocalDateTime.parse(c.length() > 19 ? c.substring(0, 19) : c)
                    .toEpochSecond(java.time.ZoneOffset.UTC);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Hatırlama çerezinin TEK yazım kuralı — giriş ve sürgülü uzatma aynı bayrakları kullanır. SameSite=Strict ZORUNLU
     * (bkz. AuthController: bu çerez TAM oturum kurar; uygulamanın tek CSRF savunması Strict'tir).
     */
    public static org.springframework.http.ResponseCookie cookie(String rawToken, long maxAgeSeconds, boolean secure) {
        return org.springframework.http.ResponseCookie.from(COOKIE_NAME, rawToken)
                .maxAge(maxAgeSeconds)
                .httpOnly(true)
                .secure(secure)
                .path("/")
                .sameSite("Strict")
                .build();
    }

    public void invalidate(String token) {
        if (token != null && !token.isBlank()) {
            repo.deleteByToken(sha256(token));
        }
    }

    private static String nowIso() {
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(Instant.now());
    }

    /**
     * Bir cookie token'ının DB'deki karşılığı olan hash — "bu cihaz mı" karşılaştırması için.
     * Değerin KENDİSİ hiçbir yanıta yazılmaz; yalnız satır eşleştirmede kullanılır.
     */
    public String hashOf(String rawToken) {
        return (rawToken == null || rawToken.isBlank()) ? null : sha256(rawToken);
    }

    /** Bearer token'ı DB'de düz saklamamak için SHA-256 (Base64). DB-read/backup ile cookie replay'i engeller (CWE-522). */
    static String sha256(String token) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Base64.getEncoder().encodeToString(d);
        } catch (Exception e) {
            throw new IllegalStateException("remember-me hash failed", e);
        }
    }

    /** Kullanıcının tüm remember-me token'larını iptal eder (tek aktif oturum — yeni login eski
     *  tarayıcıların sessizce geri dönmesini engeller). */
    public void invalidateAllForUser(String username) {
        if (username != null && !username.isBlank()) {
            repo.deleteByUsername(username);
        }
    }

    @Scheduled(fixedDelayString = "${site.monitor.remember.cleanup-interval-ms:3600000}")
    public void cleanExpired() {
        long now = Instant.now().getEpochSecond();
        repo.deleteExpired(now);
        log.debug("Süresi dolmuş remember-me token'ları temizlendi");
    }
}
