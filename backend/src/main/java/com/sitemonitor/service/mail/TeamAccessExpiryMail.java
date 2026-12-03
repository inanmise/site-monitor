package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Badge;
import com.sitemonitor.service.mail.MailKit.Cell;
import com.sitemonitor.service.mail.MailKit.Col;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.util.ArrayList;
import java.util.List;

/**
 * Süresi yaklaşan erişim paylaşımı hatırlatması (Y2, 2026-12-03). Sahip takımın yöneticisine (ve kişi paylaşımında alıcı
 * kişiye) TEK özet: paylaşan takım, alan (takım / kişi), düzey, bitiş günü, kalan gün. Paylaşım süresi dolunca kendiliğinden
 * kapanır; devam edecekse Yönetim → Erişim paylaşımı'ndan uzatılır. Düz metin eşi MailDoc'tan.
 */
public final class TeamAccessExpiryMail {

    private TeamAccessExpiryMail() {}

    /** {@code days}: 0 = bugün biter, 1 = yarın, … */
    public record Row(String ownerTeam, String grantee, String level, String expiresDay, long days) { }

    public static String subject(List<Row> rows) {
        long soonest = rows == null || rows.isEmpty() ? 7 : rows.stream().mapToLong(Row::days).min().orElse(7);
        return "[Site Monitor] Erişim paylaşımı süresi doluyor · " + (rows == null ? 0 : rows.size()) + " paylaşım"
                + (soonest <= 1 ? " · " + (soonest <= 0 ? "bugün" : "yarın") : "");
    }

    public static MailDoc.Mail build(String recipientName, List<Row> rows, boolean asGrantee, String appUrl) {
        List<Row> all = rows == null ? List.of() : rows;
        long soonest = all.stream().mapToLong(Row::days).min().orElse(7);
        Tone tone = soonest <= 1 ? Tone.WARNING : Tone.INFO;
        MailDoc d = MailDoc.create(subject(all)).preheader(all.size() + " paylaşımın süresi yakında doluyor").kicker("Erişim paylaşımı");
        d.badges(Badge.tint(soonest <= 0 ? "BUGÜN" : soonest == 1 ? "YARIN" : soonest + " GÜN", tone), Badge.outline("Site Monitor"));
        d.title("Erişim paylaşımlarının süresi doluyor",
                (recipientName == null || recipientName.isBlank() ? "Merhaba" : "Merhaba " + recipientName) + ", "
                        + (asGrantee ? "size verilen aşağıdaki erişim paylaşımlarının süresi yakında doluyor. Süre dolunca o takımın "
                        + "izlemelerine bu düzeyde erişiminiz kalkar; devam etmesi gerekiyorsa paylaşımı veren takımın yöneticisine "
                        + "başvurun."
                        : "yönettiğiniz takımın verdiği aşağıdaki erişim paylaşımlarının süresi yakında doluyor. Süre dolunca paylaşım "
                        + "kendiliğinden kapanır; devam edecekse Erişim paylaşımı ekranından bitiş tarihini uzatın."));
        List<List<Cell>> cells = new ArrayList<>();
        for (Row r : all) {
            Tone rt = r.days() <= 1 ? Tone.WARNING : Tone.INFO;
            cells.add(List.of(Cell.of(r.ownerTeam(), null, true), Cell.of(r.grantee()), Cell.of(levelText(r.level())),
                    Cell.of(dayText(r), rt.strong, r.days() <= 1)));
        }
        if (!cells.isEmpty()) d.table(List.of(Col.of("Paylaşan takım"), Col.of("Alan"), Col.nw("Düzey"), Col.nw("Bitiş")), cells);
        String base = appUrl == null ? "" : appUrl.replaceAll("/+$", "");
        if (!base.isBlank()) {
            d.button(base + (asGrantee ? "/?tab=admin&g_tab=sharing" : "/?tab=admin&g_tab=sharing&g_astate=expiring"),
                    asGrantee ? "Benimle paylaşılanları aç →" : "Erişim paylaşımını aç →");
        }
        String why = asGrantee ? "Bu e-posta, size verilen bir erişim paylaşımının süresi 7 gün içinde dolduğu için gönderildi."
                : "Bu e-posta, yönettiğiniz takımın verdiği bir erişim paylaşımının süresi 7 gün içinde dolduğu için gönderildi. "
                + "Hatırlatma 7 gün ve 1 gün kala gelir.";
        d.footerWhyCustom(why, why);
        d.footerMeta("Site Monitor — erişim paylaşımı", "Site Monitor");
        return d.build();
    }

    static String dayText(Row r) {
        String day = formatDay(r.expiresDay());
        return r.days() <= 0 ? day + " · bugün biter" : r.days() == 1 ? day + " · yarın biter" : day + " · " + r.days() + " gün kaldı";
    }

    static String levelText(String level) {
        if (level == null) return "—";
        return switch (level) {
            case "VIEW" -> "Görüntüleme";
            case "EXECUTE" -> "Çalıştırma";
            case "EDIT" -> "Düzenleme";
            case "DELETE" -> "Silme";
            default -> level;
        };
    }

    static String formatDay(String iso) {
        if (iso == null || iso.length() != 10 || iso.charAt(4) != '-' || iso.charAt(7) != '-') return iso == null ? "—" : iso;
        return iso.substring(8, 10) + "." + iso.substring(5, 7) + "." + iso.substring(0, 4);
    }
}
