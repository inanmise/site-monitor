package com.sitemonitor.service.mail;

import java.util.Map;

/**
 * Alarm e-postasında "Arıza sınıfı" bölümü (İ1 madde 6, 2026-12-03): son kontrolün hata türü (Kontrol Geçmişi'nin kısa etiketi
 * + aşama) ve İLK ADIM ("Hata türü: TLS — güven zinciri (TLS aşaması) · İlk adım: …").
 *
 * <p><b>Bayt-özdeşlik sözleşmesi:</b> bağlamda {@value #CTX_LABEL} yoksa ya da boşsa HER yardımcı hiçbir şey eklemez —
 * posta bugünküyle aynı kalır. Anahtarları yalnız {@code EscalationService.withFailureClass} gönderim kopyasına yazar (ayar
 * açık + bilinen arıza kodu); alarmın saklanan bağlamına hiçbir zaman girmezler. Metin {@link MailKit#esc} ile kaçırılır.
 */
public final class FailureClassNote {

    /** Gönderim bağlamındaki anahtar — değer: "Etiket (aşama)". */
    public static final String CTX_LABEL = "failure_class_label";
    /** Gönderim bağlamındaki anahtar — değer: ilk adım metni (boş olabilir). */
    public static final String CTX_STEP = "failure_class_step";

    public static final String TITLE = "Arıza sınıfı";
    public static final String SUBTITLE = "Son kontrolün hata türü ve ilk adım";
    static final String LABEL_PREFIX = "Hata türü: ";
    static final String STEP_PREFIX = "İlk adım: ";
    /** Bir alanın e-postadaki üst sınırı (katalog metinleri bunun çok altında; savunma). */
    static final int MAX = 600;

    private FailureClassNote() {}

    static String value(Map<String, Object> ctx, String key) {
        if (ctx == null) return null;
        Object v = ctx.get(key);
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : RunbookNote.truncate(s, MAX);
    }

    /** "Hata türü: … · İlk adım: …" tek satır (7/24 postası, akış gövdesi, webhook) — etiket yoksa {@code null}. */
    public static String line(Map<String, Object> ctx) {
        String label = value(ctx, CTX_LABEL);
        if (label == null) return null;
        String step = value(ctx, CTX_STEP);
        return LABEL_PREFIX + label + (step == null ? "" : " · " + STEP_PREFIX + step);
    }

    /** Alarm e-postası kartı (HTML + düz metin pariteli) — etiket yoksa HİÇBİR ŞEY eklemez. */
    public static void appendTo(MailDoc d, Map<String, Object> ctx) {
        String label = value(ctx, CTX_LABEL);
        if (d == null || label == null) return;
        String step = value(ctx, CTX_STEP);
        String html = MailKit.paragraph("<strong>" + MailKit.esc(LABEL_PREFIX) + "</strong>" + MailKit.esc(label));
        String text = LABEL_PREFIX + label;
        if (step != null) {
            html = MailKit.space(html, 8)
                    + MailKit.paragraph("<strong>" + MailKit.esc(STEP_PREFIX) + "</strong>" + MailKit.esc(step));
            text += "\n" + STEP_PREFIX + step;
        }
        d.card(TITLE, SUBTITLE, html, text);
    }

    /** Düz metin alarm e-postası için aynı bölüm — etiket yoksa "". */
    public static String textBlock(Map<String, Object> ctx) {
        String label = value(ctx, CTX_LABEL);
        if (label == null) return "";
        String step = value(ctx, CTX_STEP);
        return "\n" + TITLE + ":\n" + LABEL_PREFIX + label + "\n" + (step == null ? "" : STEP_PREFIX + step + "\n");
    }
}
