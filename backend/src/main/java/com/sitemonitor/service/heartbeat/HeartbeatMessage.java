package com.sitemonitor.service.heartbeat;

import com.sitemonitor.service.SecretMask;

import java.util.List;

/**
 * İşin gönderdiği iletinin (sinyal gövdesi) temizlenmesi — saf, doğrusal (2026-11-26).
 *
 * <p>Sıra: uzunluk tavanı (ham {@link #MAX_RAW_CHARS}; gövde zaten {@code PublicBodyLimitFilter} ile 8 KiB) → denetim
 * karakterleri atılır (satır sonu ve sekme kalır; {@code \r\n} → {@code \n}; C0 / C1 / DEL ve yön denetim karakterleri
 * atılır) → maskeleme: sunulan anahtar ({@link SecretMask#maskValues}), her {@code hbk_…} biçimli anahtar ({@link #maskKeys}),
 * Authorization / Cookie / JWT / token değerleri ({@link SecretMask#maskTokens}), URL sorgu değerleri
 * ({@link SecretMask#maskUrlQuery}) → kırpma ({@code max-message-chars}; 0 = saklama yok, null döner).
 *
 * <p>Hiçbir yerde düzenli ifadeyle ham metin taranmaz (iç maskeleyiciler doğrusal). Ham ileti günlüğe YAZILMAZ.
 */
public final class HeartbeatMessage {

    /** Ham iletinin işlenecek üst sınırı (karakter) — fazlası işlenmeden atılır. */
    public static final int MAX_RAW_CHARS = 8192;
    /** Saklanan iletinin mutlak üst sınırı (kolon genişliği). */
    public static final int MAX_STORED_CHARS = 500;

    private static final String KEY_MASK = HeartbeatKeys.KEY_PREFIX + "•••";

    private HeartbeatMessage() {}

    /**
     * @param raw          işin gönderdiği metin (null olabilir)
     * @param presentedKey bu istekte sunulan anahtar (maskelenir; null olabilir)
     * @param maxChars     saklanacak en çok karakter ({@code site.monitor.heartbeat.max-message-chars}); ≤ 0 → null
     * @return temizlenmiş, maskeli, kırpılmış ileti; boş kalırsa null
     */
    public static String clean(String raw, String presentedKey, int maxChars) {
        if (raw == null || maxChars <= 0) return null;
        String s = raw.length() > MAX_RAW_CHARS ? raw.substring(0, MAX_RAW_CHARS) : raw;
        s = stripControls(s);
        if (presentedKey != null && presentedKey.length() > 3) s = SecretMask.maskValues(s, List.of(presentedKey));
        s = maskKeys(s);
        s = SecretMask.maskTokens(s);
        s = SecretMask.maskUrlQuery(s);
        s = s.strip();
        if (s.isEmpty()) return null;
        int cap = Math.min(maxChars, MAX_STORED_CHARS);
        return clip(s, cap);
    }

    /** Kısa (alarm bağlamı / 7/24) kopya — en çok {@code cap} karakter, "…" ile. */
    public static String shortCopy(String cleaned, int cap) {
        if (cleaned == null) return null;
        return clip(cleaned, Math.max(1, cap));
    }

    /** Denetim karakterlerini atar: satır sonu / sekme kalır, CR LF → LF, tek CR → LF. Doğrusal. */
    static String stripControls(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c == '\r') {
                if (i + 1 < n && s.charAt(i + 1) == '\n') continue;
                sb.append('\n');
                continue;
            }
            if (c == '\n' || c == '\t') { sb.append(c); continue; }
            if (c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) continue;
            // Yön denetimi (Trojan Source tarzı karışıklık): LRE…RLO, LRI…PDI, LRM / RLM / ALM
            if ((c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069) || c == 0x200E || c == 0x200F || c == 0x061C) continue;
            sb.append(c);
        }
        return sb.toString();
    }

    /** {@code hbk_} + base64url karakter dizisini maskeler (herhangi bir nabız anahtarı — eski / başka izlemenin de). Doğrusal. */
    static String maskKeys(String s) {
        int at = s.indexOf(HeartbeatKeys.KEY_PREFIX);
        if (at < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (at >= 0) {
            sb.append(s, i, at);
            int j = at + HeartbeatKeys.KEY_PREFIX.length();
            while (j < s.length() && isB64Url(s.charAt(j))) j++;
            sb.append(KEY_MASK);
            i = j;
            at = s.indexOf(HeartbeatKeys.KEY_PREFIX, i);
        }
        sb.append(s, i, s.length());
        return sb.toString();
    }

    private static boolean isB64Url(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    /** {@code cap} karaktere kırpar; vekil çifti bölünmez. */
    static String clip(String s, int cap) {
        if (s.length() <= cap) return s;
        int end = Math.max(0, cap - 1);
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }

    /** User-Agent: denetim karakterleri (satır sonu dahil) atılır, ≤ 200. */
    public static String cleanUserAgent(String ua) {
        if (ua == null) return null;
        String s = ua.length() > 1000 ? ua.substring(0, 1000) : ua;
        StringBuilder sb = new StringBuilder(Math.min(s.length(), 200));
        for (int i = 0; i < s.length() && sb.length() < 200; i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) continue;
            sb.append(c);
        }
        String out = sb.toString().strip();
        return out.isEmpty() ? null : out;
    }
}
