package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Stat;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Veritabanı bağlantı hesabının parolası yakında doluyor (2026-12-24, V-A). Takıma TEK bağlantı için bilgi postası:
 * bağlantı adı, tür, sunucu / veritabanı (kullanıcı adı ve parola ASLA yazılmaz), bitiş günü (İstanbul) ve kalan gün; ne
 * yapılmalı (DBA'dan parolayı yenilemesini isteyin, ardından bağlantı formunda yeni parolayı girip "Bağlantıyı dene").
 * Yeni alarm türü değildir — bilgilendirmedir.
 */
public final class DbPasswordExpiryMail {

    private DbPasswordExpiryMail() {}

    /** Bağlantı bilgisi. {@code expiresAt} = UTC ISO; {@code daysLeft} = İstanbul takvim günü (geçmişse ≤ 0). */
    public record Info(String connectionName, String dbType, String host, Integer port, String database,
                       String expiresAt, long daysLeft) { }

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");

    public static String subject(String connectionName, long daysLeft) {
        return "[Site Monitor] Veritabanı hesabının parolası " + phrase(daysLeft) + ": " + safe(connectionName);
    }

    public static MailDoc.Mail build(String teamName, Info info, String appUrl) {
        Tone tone = info.daysLeft() <= 3 ? Tone.DESTRUCTIVE : Tone.WARNING;
        MailDoc d = MailDoc.create(subject(info.connectionName(), info.daysLeft()))
                .preheader("Bağlantının veritabanı hesabının parolası " + phrase(info.daysLeft())
                        + " — parola dolunca bu bağlantıyı kullanan izlemeler çalışamaz")
                .kicker("Veritabanı bağlantısı");
        d.badges(Badge.tint(shortDays(info.daysLeft()).toUpperCase(java.util.Locale.ROOT), tone),
                Badge.outline(blank(teamName) ? "Site Monitor" : teamName));
        d.title(safe(info.connectionName()) + " — parola " + phrase(info.daysLeft()),
                "Site Monitor'ün bu bağlantıda kullandığı veritabanı hesabının parolası "
                        + (info.daysLeft() < 0 ? "dolmuş görünüyor." : day(info.expiresAt()) + " tarihinde doluyor.")
                        + " Parola dolunca veritabanı girişi reddeder; bu bağlantıyı kullanan tüm sorgu izlemeleri "
                        + "\"giriş reddedildi\" hatasıyla durur.");
        d.stats(List.of(new Stat("Kalan", shortDays(info.daysLeft()), tone.strong, null),
                Stat.of("Bitiş", day(info.expiresAt()))));
        List<MailKit.Row> rows = new ArrayList<>();
        rows.add(MailKit.Row.of("Bağlantı", safe(info.connectionName())));
        if (!blank(info.dbType())) rows.add(MailKit.Row.of("Tür", typeLabel(info.dbType())));
        String target = blank(info.host()) ? null
                : info.host() + (info.port() == null ? "" : ":" + info.port())
                        + (blank(info.database()) ? "" : " / " + info.database());
        if (target != null) rows.add(MailKit.Row.of("Sunucu", target));
        d.keyValue(rows);
        d.note("Ne yapılmalı: hesabın parolasını DBA'nıza yeniletin, ardından Site Monitor'de bu bağlantının formunda yeni "
                + "parolayı girip \"Bağlantıyı dene\" ile doğrulayın. Bu bildirim aynı bitiş tarihi için 14, 3 ve 1 gün "
                + "kala birer kez gider.");
        String base = appUrl == null ? "" : appUrl.replaceAll("/+$", "");
        if (!base.isBlank()) d.button(base + "/?tab=dbquery", "Veritabanı sorgu izlemesini aç →");
        String why = "Bu e-posta, takımınızın bir veritabanı bağlantısının hesap parolası yakında dolacağı için gönderildi. "
                + "Bitiş tarihi bağlantı denendiğinde ve günün ilk başarılı çalıştırmasında veritabanından okunur.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — Veritabanı bağlantısı", "Site Monitor");
        return d.build();
    }

    /** "12 gün sonra doluyor" / "bugün doluyor" / "doldu". */
    static String phrase(long days) {
        if (days < 0) return "doldu";
        if (days == 0) return "bugün doluyor";
        return days + " gün sonra doluyor";
    }

    static String shortDays(long days) {
        if (days < 0) return "Doldu";
        if (days == 0) return "Bugün";
        return days + " gün";
    }

    static String typeLabel(String type) {
        return switch (type) {
            case "POSTGRESQL" -> "PostgreSQL";
            case "MSSQL" -> "Microsoft SQL Server";
            case "ORACLE" -> "Oracle";
            case "MYSQL" -> "MySQL / MariaDB";
            default -> type;
        };
    }

    /** UTC ISO → İstanbul günü (gg.aa.yyyy); çözülemezse ham değer. */
    static String day(String iso) {
        if (blank(iso)) return "—";
        try {
            return LocalDateTime.parse(iso.length() > 19 ? iso.substring(0, 19) : iso)
                    .atZone(ZoneOffset.UTC).withZoneSameInstant(ORG_ZONE).format(DAY);
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private static String safe(String s) { return blank(s) ? "—" : s; }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
