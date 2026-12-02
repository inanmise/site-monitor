package com.sitemonitor.service.heartbeat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Nabız anahtarı ve genel kimliği (saf, 2026-11-26).
 *
 * <ul>
 *   <li>Genel kimlik: {@code hb_} + 22 base62 karakter ({@code SecureRandom}, ~131 bit) — URL'de durur, GİZLİ DEĞİLDİR.</li>
 *   <li>Anahtar: {@code hbk_} + base64url(32 rastgele bayt) = 47 karakter; YALNIZ bir kez gösterilir, SHA-256 hex özetiyle
 *       saklanır ({@code key_hash}). Tersine çevrilemez özet bir şifre çözme konumu değildir —
 *       {@code SecretRotationService.LOCATIONS} kapsamı dışındadır ({@code *_enc} kolonu yok).</li>
 *   <li>Doğrulama sabit zamanlıdır ({@link MessageDigest#isEqual}); bilinmeyen kimlikte de bir özet karşılaştırması yapılır
 *       ({@link #DUMMY_HASH}) — yanıt süresi kimliğin varlığını sızdırmasın.</li>
 * </ul>
 */
public final class HeartbeatKeys {

    public static final String PUBLIC_ID_PREFIX = "hb_", KEY_PREFIX = "hbk_";
    public static final int PUBLIC_ID_RANDOM_CHARS = 22, KEY_RANDOM_BYTES = 32;
    /** Kabul edilen başlık değerinin üst sınırı — özet almadan ÖNCE uzunluk denetimi. */
    public static final int MAX_PRESENTED_CHARS = 200;

    private static final char[] BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Bilinmeyen kimlik / anahtarsız izleme için zamanlama eşitliği: hiçbir anahtarın özeti olmayan sabit. */
    static final String DUMMY_HASH = sha256Hex("hbk_dummy-never-a-real-key-" + "0".repeat(32));

    private HeartbeatKeys() {}

    /** Yeni genel kimlik. */
    public static String newPublicId() {
        StringBuilder sb = new StringBuilder(PUBLIC_ID_PREFIX.length() + PUBLIC_ID_RANDOM_CHARS).append(PUBLIC_ID_PREFIX);
        for (int i = 0; i < PUBLIC_ID_RANDOM_CHARS; i++) sb.append(BASE62[RANDOM.nextInt(BASE62.length)]);
        return sb.toString();
    }

    /** Yeni anahtar (düz metin — çağıran yalnız bir kez gösterir, saklamaz). */
    public static String newKey() {
        byte[] b = new byte[KEY_RANDOM_BYTES];
        RANDOM.nextBytes(b);
        return KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Genel kimliğin biçimi ({@code hb_} + 3–40 harf / rakam / alt çizgi — yol deseniyle aynı sınıf). */
    public static boolean validPublicId(String s) {
        if (s == null || s.length() < 3 || s.length() > 40) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** SHA-256 hex (64 küçük harf). null → null. */
    public static String hash(String key) {
        return key == null ? null : sha256Hex(key);
    }

    /** "…" + son 4 karakter; null / kısa → null. */
    public static String hint(String key) {
        if (key == null || key.length() < 8) return null;
        return "…" + key.substring(key.length() - 4);
    }

    /**
     * Sunulan anahtar geçerli mi: güncel özetle ya da örtüşme sürüyorsa ({@code now < prevExpiresMs}) önceki özetle. Özetler
     * HER ZAMAN karşılaştırılır (sabit zaman); boş / aşırı uzun / null sunum ya da anahtarsız izleme → false (ama yine bir
     * karşılaştırma yapılır).
     */
    public static boolean verify(String presented, String keyHash, String prevKeyHash, Long prevExpiresMs, long now) {
        String p = presented == null ? "" : presented.trim();
        boolean usable = !p.isEmpty() && p.length() <= MAX_PRESENTED_CHARS;
        byte[] got = (usable ? sha256Hex(p) : DUMMY_HASH).getBytes(StandardCharsets.US_ASCII);
        byte[] cur = (keyHash == null ? DUMMY_HASH : keyHash).getBytes(StandardCharsets.US_ASCII);
        boolean current = MessageDigest.isEqual(got, cur) && keyHash != null;
        boolean prevLive = prevKeyHash != null && prevExpiresMs != null && now < prevExpiresMs;
        byte[] prev = (prevKeyHash == null ? DUMMY_HASH : prevKeyHash).getBytes(StandardCharsets.US_ASCII);
        boolean previous = MessageDigest.isEqual(got, prev) && prevLive;
        return usable && (current || previous);
    }

    /** Bilinmeyen kimlikte zamanlama eşitliği için boş karşılaştırma (sonucu kullanılmaz). */
    public static void dummyCompare(String presented) {
        verify(presented, null, null, null, 0L);
    }

    static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 yok", e);
        }
    }
}
