package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Ara sertifika bitiş bildirimi — takım özeti (2026-12-03, S1 madde 12). Yaprak sertifika uzun süre geçerliyken sunucuya
 * kurulu ara sertifika (kendinden imzalı kök hariç) eşik gün içinde dolacaksa takım bunu tek e-postada duyar: alan adı,
 * ara sertifikanın konusu, bitiş tarihi (İstanbul günü), kalan gün; sertifika penceresine derin bağlantı. Bağlantısız düz
 * metin eşi MailDoc ile üretilir. Yeni alarm türü değildir — bilgilendirmedir.
 */
public final class IntermediateExpiryMail {

    private IntermediateExpiryMail() {}

    /**
     * Tek satır. {@code subject} = ara sertifikanın X.500 konusu; {@code notAfter} = UTC ISO; {@code uploaded} = dosyadan
     * izlenen (yüklenen) sertifika — bağlı sunucusu yoktur, metin "yenilenmiş zinciri yükleyin" der (S1 inceleme L12).
     */
    public record Row(String domain, String subject, String notAfter, int daysRemaining, boolean uploaded) {
        public Row(String domain, String subject, String notAfter, int daysRemaining) {
            this(domain, subject, notAfter, daysRemaining, false);
        }
    }

    static final String UPLOADED_SUFFIX = " (yüklenen)";
    static final String NOTE_SERVER = "Ne yapılmalı: sertifikayı veren CA'nın güncel ara sertifikasını sunucuya (yük dengeleyici, "
            + "WAF, web sunucusu) kurun. Çoğu durumda yaprak sertifikayı yenilemeniz gerekmez.";
    static final String NOTE_UPLOADED = "Yüklenen sertifikaların bağlı olduğu bir sunucu yoktur: CA'nın güncel ara sertifikasını "
            + "içeren yenilenmiş zinciri Site Monitor'e yükleyin (Yüklenen sertifikalar → Yenile) ve sertifikanın kullanıldığı "
            + "uygulamada (anahtar deposu, güven deposu) ara sertifikayı güncelleyin.";
    static final String NOTE_ONCE = "Bu bildirim her ara sertifika için bir kez gider (eşik değiştirilse de yeniden "
            + "gönderilmez); ara sertifika değişince yeni zincir yeniden değerlendirilir.";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    public static String subject(String teamName, List<Row> rows) {
        int n = rows == null ? 0 : rows.size();
        if (n == 1) {
            Row r = rows.get(0);
            return "[Site Monitor] Ara sertifika " + daysPhrase(r.daysRemaining()) + ": " + r.domain();
        }
        return "[Site Monitor] Ara sertifika bitişi yaklaşıyor · " + n + " sertifika" + (blank(teamName) ? "" : " · " + teamName);
    }

    public static MailDoc.Mail build(String teamName, List<Row> rows, String appUrl) {
        List<Row> all = rows == null ? List.of() : rows;
        int nearest = all.stream().mapToInt(Row::daysRemaining).min().orElse(0);
        long uploaded = all.stream().filter(Row::uploaded).count();
        Tone tone = nearest <= 7 ? Tone.DESTRUCTIVE : Tone.WARNING;
        MailDoc d = MailDoc.create(subject(teamName, all))
                .preheader(all.size() + " sertifikanın ara sertifikası " + daysPhrase(nearest) + " — yaprak sertifika "
                        + "geçerli olsa da zincir kırılacak")
                .kicker("Ara sertifika bitişi");
        d.badges(Badge.tint(all.size() + " SERTİFİKA", tone), Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title((blank(teamName) ? "" : teamName + " — ") + "Ara sertifika bitişi yaklaşıyor",
                uploaded == 0
                        ? "Aşağıdaki uçların sunduğu zincirdeki ara sertifika, yaprak sertifikadan önce doluyor. Ara sertifika "
                                + "dolunca tarayıcılar ve istemciler zinciri doğrulayamaz; yaprak sertifika geçerli olsa da site "
                                + "güvensiz görünür."
                        : "Aşağıdaki sertifikaların zincirindeki ara sertifika, yaprak sertifikadan önce doluyor. Ara sertifika "
                                + "dolunca istemciler zinciri doğrulayamaz; yaprak sertifika geçerli olsa da bağlantı güvensiz "
                                + "sayılır.");
        d.stats(List.of(Stat.of("Sertifika", String.valueOf(all.size())),
                new Stat("En yakın bitiş", daysShort(nearest), tone.strong, null)));
        String base = appUrl == null ? "" : appUrl.replaceAll("/+$", "");
        List<List<Cell>> cells = new ArrayList<>();
        for (Row r : all) {
            String url = base.isBlank() ? "" : base + "/?tab=dashboard&domain=" + urlEncode(r.domain()) + "&open=cert";
            String suffix = r.uploaded() ? UPLOADED_SUFFIX : "";
            cells.add(List.of(
                    url.isBlank() ? Cell.of(r.domain() + suffix)
                            : Cell.html(MailKit.link(url, r.domain()) + suffix, r.domain() + suffix),
                    Cell.of(shortSubject(r.subject())),
                    Cell.of(day(r.notAfter())),
                    Cell.of(daysShort(r.daysRemaining()), (r.daysRemaining() <= 7 ? Tone.DESTRUCTIVE : Tone.WARNING).strong, true)));
        }
        d.table(List.of(Col.of("Sertifika"), Col.opt("Ara sertifika"), Col.nw("Bitiş"), Col.nw("Kalan")), cells);
        d.note(noteText(uploaded, all.size()));
        if (!base.isBlank()) d.button(base + "/?tab=warnings", "Uyarılar'ı aç →");
        String why = "Bu e-posta, takımınızın sorumlu olduğu sertifikaların ara sertifikası yakında dolacağı için gönderildi. "
                + "Bildirimi Ayarlar → Genel → Sertifika izleme bölümünden kapatabilir ya da eşiğini değiştirebilirsiniz.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — Ara sertifika bitişi", "Site Monitor");
        return d.build();
    }

    /** Ne yapılmalı notu: yalnız sunucu, yalnız yüklenen ya da ikisi (karışık özet). */
    static String noteText(long uploaded, int total) {
        if (uploaded <= 0) return NOTE_SERVER + " " + NOTE_ONCE;
        if (uploaded >= total) return "Ne yapılmalı: " + NOTE_UPLOADED + " " + NOTE_ONCE;
        return NOTE_SERVER + " " + NOTE_UPLOADED + " " + NOTE_ONCE;
    }

    /** "12 gün sonra bitiyor" / "bugün bitiyor". */
    static String daysPhrase(int days) {
        return days <= 0 ? "bugün bitiyor" : days + " gün sonra bitiyor";
    }

    static String daysShort(int days) {
        return days <= 0 ? "Bugün" : days + " gün";
    }

    /** X.500 konusundan CN (yoksa ilk bileşen); uzun konu kırpılmaz, olduğu gibi kalır. */
    static String shortSubject(String subject) {
        if (blank(subject)) return "—";
        for (String part : subject.split(",")) {
            String p = part.trim();
            if (p.regionMatches(true, 0, "CN=", 0, 3) && p.length() > 3) return p.substring(3);
        }
        return subject;
    }

    /** UTC ISO bitiş → İstanbul günü (gg.aa.yyyy); çözülemezse ham değer. */
    static String day(String iso) {
        if (blank(iso)) return "—";
        try {
            return LocalDateTime.parse(iso.length() > 19 ? iso.substring(0, 19) : iso)
                    .atZone(ZoneOffset.UTC).withZoneSameInstant(ORG_ZONE).format(DAY);
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s == null ? "" : s, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
