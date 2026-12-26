package com.sitemonitor.service.cve;

import java.util.List;
import java.util.Locale;

/** Saf eşleştirme kuralı. Sürüm aralığı DEĞERLENDİRİLMEZ: ürünün her sürümü eşleşir. */
public final class CveMatcher {

    public static final double MIN_SCORE = 8.0;

    private CveMatcher() {}

    /**
     * @param cpe           "vendor:product" ya da boş
     * @param criteria      CVE'nin etkilenen CPE ölçütleri ({@code cpe:2.3:a:vendor:product:...})
     * @param description   İngilizce açıklama — yeni CVE'lerde CPE çoğu kez henüz yoktur
     */
    public static boolean matches(String name, String cpe, List<String> criteria, String description) {
        if (cpe != null && !cpe.isBlank()) {
            String wanted = cpe.trim().toLowerCase(Locale.ROOT);
            for (String c : criteria) {
                String[] p = c.toLowerCase(Locale.ROOT).split(":");
                if (p.length > 4 && wanted.equals(p[3] + ":" + p[4])) return true;
            }
        }
        return containsWord(description, name);
    }

    /** Tam sözcük araması (regex'siz): "Java" adı "JavaScript" ile eşleşmez. */
    static boolean containsWord(String text, String word) {
        if (text == null || word == null || word.isBlank()) return false;
        String t = text.toLowerCase(Locale.ROOT);
        String w = word.trim().toLowerCase(Locale.ROOT);
        for (int i = t.indexOf(w); i >= 0; i = t.indexOf(w, i + 1)) {
            int end = i + w.length();
            boolean left = i == 0 || !Character.isLetterOrDigit(t.charAt(i - 1));
            boolean right = end == t.length() || !Character.isLetterOrDigit(t.charAt(end));
            if (left && right) return true;
        }
        return false;
    }
}
