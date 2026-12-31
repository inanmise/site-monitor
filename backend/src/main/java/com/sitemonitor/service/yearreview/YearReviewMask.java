package com.sitemonitor.service.yearreview;

/**
 * Yıl Özeti kullanıcı adı maskesi (2026-12-31, sunucu tarafında uygulanır — tam ad tarayıcıya hiç gitmez): ilk 2 ve son 1
 * karakter görünür, aradakiler "•" ({@code ab12cd} → {@code ab•••d}); en çok 6 nokta. 3 ya da daha kısa ad → ilk karakter +
 * "••". Boş ad → "•••". Kod noktası bazlıdır (Türkçe harfler bölünmez).
 */
public final class YearReviewMask {

    public static final char DOT = '•';
    static final int MAX_DOTS = 6;

    private YearReviewMask() { }

    public static String mask(String username) {
        if (username == null) return "" + DOT + DOT + DOT;
        String s = username.strip();
        int[] cp = s.codePoints().toArray();
        if (cp.length == 0) return "" + DOT + DOT + DOT;
        if (cp.length <= 3) return new String(cp, 0, 1) + DOT + DOT;
        int dots = Math.min(MAX_DOTS, cp.length - 3);
        StringBuilder sb = new StringBuilder();
        sb.appendCodePoint(cp[0]).appendCodePoint(cp[1]);
        for (int i = 0; i < dots; i++) sb.append(DOT);
        sb.appendCodePoint(cp[cp.length - 1]);
        return sb.toString();
    }
}
