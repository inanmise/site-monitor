package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Btn;
import com.sitemonitor.service.mail.MailKit.Variant;
import com.sitemonitor.service.mail.MailTokens.Tone;
import com.sitemonitor.service.report.executive.ExecutiveSummary;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * "Yönetici özeti hazır — gözden geçirin" postası (R2, 2026-12-10): gönderim öncesi gözden geçirme açıkken kapsamın
 * yapılandırıcılarına gider. Raporun kendisini değil, bekleyen işi anlatır: ay, kapsam, kendiliğinden gönderim anı ve
 * uygulamadaki "Onayla ve gönder" bağlantısı. Ek yok.
 */
public final class ExecutiveSummaryReviewMail {

    private ExecutiveSummaryReviewMail() { }

    public static final String KICKER = "Yönetici Özeti · Gözden Geçirme";

    public static String subject(ExecutiveSummary s) {
        String month = s.monthLabel() == null || s.monthLabel().isBlank() ? s.month() : s.monthLabel();
        return "[Site Monitor] Yönetici özeti hazır — gözden geçirin: " + (team(s) ? teamName(s) + " — " : "") + month;
    }

    private static boolean team(ExecutiveSummary s) {
        return s.scope() != null && s.scope().isTeam();
    }

    private static String teamName(ExecutiveSummary s) {
        String n = s.scope() == null ? null : s.scope().teamName();
        return n == null || n.isBlank() ? "#" + (s.scope() == null ? "" : s.scope().teamId()) : n;
    }

    /**
     * @param autoSendAtLocal kendiliğinden gönderim anı (Türkiye saati, okunur metin)
     * @param days            kendiliğinden gönderim süresi (gün)
     */
    public static MailDoc.Mail build(ExecutiveSummary s, String baseUrl, String autoSendAtLocal, int days) {
        String base = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        boolean links = base.startsWith("http://") || base.startsWith("https://");
        String month = s.monthLabel() == null || s.monthLabel().isBlank() ? s.month() : s.monthLabel();
        String scope = team(s) ? teamName(s) + " takımının" : "Kurum geneli";
        MailDoc d = MailDoc.create(subject(s)).wide()
                .preheader(month + " özeti gönderilmeden önce onayınızı bekliyor")
                .kicker(KICKER)
                .title(month + " · Yönetici Özeti hazır", "Gönderilmeden önce gözden geçirmeniz bekleniyor");
        String body = scope + " " + month + " yönetici özeti hesaplandı ve alıcılara GÖNDERİLMEDİ. "
                + "Özeti uygulamada inceleyin; isterseniz bu ay için bir not ekleyin (postanın ve PDF'in en üstünde "
                + "\"Yöneticinin notu\" olarak görünür), sonra \"Onayla ve gönder\" deyin.";
        d.paragraphHtml(MailKit.esc(body), body);
        String auto = "Onaylanmazsa " + days + " gün sonra (" + (autoSendAtLocal == null ? "—" : autoSendAtLocal)
                + ", Türkiye saati) kendiliğinden gönderilir.";
        d.alert(Tone.WARNING, "Bekleyen onay", auto);
        if (links) {
            String teamParam = team(s) ? "&ex_team=" + s.scope().teamId() : "";
            d.buttons(null, List.of(new Btn(base + "/?tab=executive&ex_m="
                    + URLEncoder.encode(s.month() == null ? "" : s.month(), StandardCharsets.UTF_8) + teamParam,
                    "Özeti aç ve gözden geçir", Variant.PRIMARY)));
        }
        String why = "Bu posta, yönetici özeti ayarlarında \"Gönderim öncesi gözden geçirme\" açık olduğu için bu kapsamı "
                + "yapılandırabilen kişilere (global yöneticiler" + (team(s) ? " ve takımı yöneten müdürler" : "") + ") gönderildi.";
        d.footerWhyCustom(MailKit.esc(why), why)
         .footerMeta("Site Monitor — Aylık Yönetici Özeti", null);
        return d.build();
    }
}
