package com.sitemonitor.service.techerror;

import com.sitemonitor.service.techerror.TechErrorTemplate.Field;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * B2 BİRİM SORUSUNUN ONAYI (2026-12-25, kullanıcı isteği: "geçen ay x idi bu ay y, birim doğru mu? diyor ama onaylanacak
 * bir yer yok; bu yüzden eksik yer varmış gibi görünüyor"). Rakamın geçen aya göre 10 katı / onda biri olduğunu soran
 * hazırlık sorusu (`readinessModel.scaleWarning`) "Evet, doğru" ile onaylanır; onay raporun değerlerinde
 * {@code scale_ok: {<alan>: "<bu ay>|<geçen ay>"}} olarak saklanır ve YALNIZ bu ayın ve geçen ayın değeri tam bu metni
 * verdiği sürece sayılır (rakam ya da geçen ayın rakamı değişirse soru geri gelir — karar okunurken verilir).
 *
 * <p>Sunucu biçimi, yeri ve BU AYIN yarısını süzer: sayı / yüzde alanı, değeri olan, muaf olmayan alan; metnin ilk yarısı
 * alanın saklanan değerinin kanonik metnine eşit (değer 6 ondalığa yuvarlanarak saklandığından taslaktakiyle aynı metni
 * verir); en çok {@link #MAX_CHARS} karakter; alan sayısından fazla kayıt varsa hiçbiri. Geçen ayın yarısını istemci
 * denetler (geçen ayın raporu orada). Kullanılabilir otomatik hesabı olan alanın onayı {@link TechErrorCalc#applyDetailed}
 * içinde düşer. PDF / e-posta / dışa aktarım / analiz bu anahtarı okumaz.
 *
 * <p>Kanonik sayı metni {@link #text}: 6 ondalığa yarım yukarı ({@link TechErrorValues#compact} ile aynı ölçek), sondaki
 * sıfırlar atılmış, üssüz düz ondalık; sıfır "0". İstemci ikizi {@code techErrorModel.scaleText} — tek doğruluk tablosu
 * {@code TechErrorScaleCheckTest.TEXT_TABLE} (JS testi okur).
 */
public final class TechErrorScaleCheck {

    /** Bir onay metninin en çok uzunluğu. */
    public static final int MAX_CHARS = 100;

    private TechErrorScaleCheck() {}

    /** Sayının kanonik metni (yukarıdaki kural); {@code null} / sonlu olmayan → {@code null}. */
    public static String text(Number n) {
        if (n == null) return null;
        BigDecimal b;
        if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
            b = BigDecimal.valueOf(n.longValue());
        } else {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) return null;
            b = BigDecimal.valueOf(d);
        }
        b = b.setScale(6, RoundingMode.HALF_UP);
        if (b.signum() == 0) return "0";
        return b.stripTrailingZeros().toPlainString();
    }

    /** Onay metni {@code "<bu ay>|<geçen ay>"}; biri yoksa {@code null}. */
    public static String value(Number cur, Number prev) {
        String c = text(cur), p = text(prev);
        return c == null || p == null ? null : c + "|" + p;
    }

    /** Saklanabilir biçim: iki düz ondalık sayı metni ("-" isteğe bağlı) {@code |} ile, en çok {@link #MAX_CHARS}. */
    static boolean wellFormed(String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_CHARS) return false;
        int bar = s.indexOf('|');
        if (bar < 0 || s.indexOf('|', bar + 1) >= 0) return false;
        return plainNumber(s, 0, bar) && plainNumber(s, bar + 1, s.length());
    }

    private static boolean plainNumber(String s, int from, int to) {
        int i = from;
        if (i < to && s.charAt(i) == '-') i++;
        int digits = 0;
        boolean dot = false;
        int fracDigits = 0;
        for (; i < to; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (dot) fracDigits++;
                else digits++;
            } else if (c == '.' && !dot && digits > 0) {
                dot = true;
            } else {
                return false;
            }
        }
        return digits > 0 && (!dot || fracDigits > 0);
    }

    /** Onay metninin bir yarısının sayısı (görüntü için); okunamazsa {@code null}. */
    static Double part(String s, int index) {
        if (!wellFormed(s)) return null;
        String[] p = s.split("\\|", -1);
        try {
            return Double.valueOf(p[index]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Ham {@code scale_ok} haritasını şablona göre süzer (katı kayıtta da hoşgörülü okumada da sessizce düşürür, asla 400
     * değil): bilinmeyen alan, sayı / yüzde olmayan alan, değeri olmayan (muaf alanın değeri zaten yoktur) ya da muaf alan,
     * dizgi olmayan / bozuk biçimli / {@link #MAX_CHARS}'tan uzun değer, ilk yarısı alanın şimdiki değerini vermeyen değer
     * (rakam değişti → onay geçersiz); şablonun alan sayısından fazla kayıt → hiçbiri.
     */
    public static Map<String, String> filter(Object raw, Template t, Map<String, Object> fields) {
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty() || t == null) return Map.of();
        if (m.size() > t.allFields().size()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (Field f : t.allFields()) {
            if (!"number".equals(f.type()) && !"percent".equals(f.type())) continue;
            if (!(m.get(f.id()) instanceof String s) || !wellFormed(s)) continue;
            if (!(fields.get(f.id()) instanceof Number n)) continue;
            String cur = text(n);
            if (cur == null || !s.startsWith(cur + "|")) continue;
            if (TechErrorTemplate.exempt(f, fields)) continue;
            out.put(f.id(), s);
        }
        return out.isEmpty() ? Map.of() : out;
    }

    /** Onaylar arasında, değeri sayı olarak kalan alanlarınkiler (hesap bir alanı boşaltırsa onayı sahipsiz kalmasın). */
    static Map<String, String> keepWithValue(Map<String, String> scaleOk, Map<String, Object> fields) {
        if (scaleOk.isEmpty()) return scaleOk;
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : scaleOk.entrySet()) if (fields.get(e.getKey()) instanceof Number) out.put(e.getKey(), e.getValue());
        return out.size() == scaleOk.size() ? scaleOk : out;
    }
}
