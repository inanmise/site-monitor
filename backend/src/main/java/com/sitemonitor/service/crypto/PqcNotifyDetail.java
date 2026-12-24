package com.sitemonitor.service.crypto;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Kuantum seviye değişikliği bildirim sonucunun KODLANMIŞ ayrıntısı (2026-12-24, seviye geçmişi): {@code pqc_level_changes
 * .notify_detail} artık ham Türkçe metin değil, takım başına makine okunur bir özet tutar —
 * {@code pqd1;<takım>=<E-POSTA KODU>,<üye adres sayısı>,<push sayısı>;…} (≤ 255). Geçmiş ekranı bunu sözcüğe çevirir;
 * SMTP metni asla taşınmaz. Sürümden önce yazılmış satırların Türkçe metni {@link #rowCode} ile satır koduna eşlenir.
 *
 * <p>Kodlar KALICIDIR (arayüz {@code pqp.lc.mail.<KOD>} / {@code pqp.lc.row.<KOD>}; listeyi değiştirme, yalnız ekle).
 */
public final class PqcNotifyDetail {

    private PqcNotifyDetail() { }

    public static final String PREFIX = "pqd1";
    static final int MAX_CHARS = 255;

    // ── takım başına e-posta sonucu ──
    /** Takım adresine / varsayılan gruba gönderildi. */
    public static final String MAIL_TEAM = "TEAM";
    /** Takım adresine gönderildi, posta sunucusu yeniden deneyecek (421). */
    public static final String MAIL_TEAM_QUEUED = "TEAM_QUEUED";
    /** Takım adresi yok — push'u alan aktif üyelerin kişisel adreslerine gönderildi. */
    public static final String MAIL_MEMBERS = "MEMBERS";
    public static final String MAIL_MEMBERS_QUEUED = "MEMBERS_QUEUED";
    public static final String MAIL_TEAM_FAILED = "TEAM_FAILED";
    public static final String MAIL_MEMBERS_FAILED = "MEMBERS_FAILED";
    /** Posta servisi atladı (genel e-posta kanalı kapalı ya da adresler yalnız pasif hesaplara ait). */
    public static final String MAIL_SKIPPED = "MAIL_SKIPPED";
    /** Takım adresi de, adresi olan üye de yok. */
    public static final String MAIL_NO_RECIPIENT = "NO_RECIPIENT";
    /** Takım ayarında e-posta kanalı kapalı (haftalık özet). */
    public static final String MAIL_OFF = "MAIL_OFF";
    /** Takım ya da alıcılar okunamadı. */
    public static final String MAIL_UNREADABLE = "UNREADABLE";
    public static final String MAIL_TEAM_INACTIVE = "TEAM_INACTIVE";
    /** Bildirim hazırlanamadı (uygulama hatası). */
    public static final String MAIL_ERROR = "ERROR";

    public static final List<String> MAIL_CODES = List.of(MAIL_TEAM, MAIL_TEAM_QUEUED, MAIL_MEMBERS, MAIL_MEMBERS_QUEUED,
            MAIL_TEAM_FAILED, MAIL_MEMBERS_FAILED, MAIL_SKIPPED, MAIL_NO_RECIPIENT, MAIL_OFF, MAIL_UNREADABLE,
            MAIL_TEAM_INACTIVE, MAIL_ERROR);
    /** Tanınmayan (ileride eklenen) e-posta kodu — arayüz genel bir cümle basar. */
    public static final String MAIL_OTHER = "OTHER";

    // ── satır kodu (durum + ayrıntıdan türetilir) ──
    public static final String ROW_SENT = "SENT";
    public static final String ROW_PARTIAL = "PARTIAL";
    public static final String ROW_FAILED = "FAILED";
    public static final String ROW_NO_RECIPIENT = "NO_RECIPIENT";
    public static final String ROW_NO_TEAM = "NO_TEAM";
    public static final String ROW_NOTICES_OFF = "NOTICES_OFF";
    public static final String ROW_RESULT_UNKNOWN = "RESULT_UNKNOWN";
    public static final String ROW_PENDING = "PENDING";
    public static final String ROW_SENDING = "SENDING";
    /** Bildirim gerekmeyen değişiklik (Hazır'a varmayan iyileşme) ya da bildirim öncesi sürümün satırı. */
    public static final String ROW_NOT_NOTIFIED = "NOT_NOTIFIED";
    public static final String ROW_SKIPPED = "SKIPPED";
    public static final String ROW_OTHER = "OTHER";

    public static final List<String> ROW_CODES = List.of(ROW_SENT, ROW_PARTIAL, ROW_FAILED, ROW_NO_RECIPIENT, ROW_NO_TEAM,
            ROW_NOTICES_OFF, ROW_RESULT_UNKNOWN, ROW_PENDING, ROW_SENDING, ROW_NOT_NOTIFIED, ROW_SKIPPED, ROW_OTHER);

    /** Bir takıma giden bildirimin özeti. {@code members} = e-postanın gittiği üye adresi sayısı (takım adresinde 0). */
    public record Team(long teamId, String mail, int members, int push) { }

    /** Takım sonuçlarını kodlar; sığmayan takım eklenmez (en çok iki takım — SY ve UG — her zaman sığar). */
    public static String encode(Collection<Team> teams) {
        StringBuilder sb = new StringBuilder(PREFIX);
        if (teams != null) {
            for (Team t : teams) {
                if (t == null) continue;
                String mail = t.mail() == null ? MAIL_OTHER : t.mail();
                String part = ";" + t.teamId() + "=" + mail + "," + Math.max(0, t.members()) + "," + Math.max(0, t.push());
                if (sb.length() + part.length() > MAX_CHARS) break;
                sb.append(part);
            }
        }
        return sb.toString();
    }

    /** Kodlanmış ayrıntıyı okur; eski (Türkçe) metin ya da bozuk değer → boş liste. Doğrusal, sınırlı. */
    public static List<Team> decode(String detail) {
        List<Team> out = new ArrayList<>();
        if (detail == null || !detail.startsWith(PREFIX) || detail.length() > MAX_CHARS * 2) return out;
        String[] parts = detail.split(";", 12);
        for (int i = 1; i < parts.length && out.size() < 10; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            Long id = parseLong(p.substring(0, eq));
            String[] v = p.substring(eq + 1).split(",", 4);
            if (id == null || v.length < 3) continue;
            String mail = MAIL_CODES.contains(v[0]) ? v[0] : MAIL_OTHER;
            out.add(new Team(id, mail, parseInt(v[1]), parseInt(v[2])));
        }
        return out;
    }

    /**
     * Satır kodu — durumdan ve (eski satırlarda) Türkçe ayrıntı metninden. Tanınmayan metin asla ekrana taşınmaz: genel
     * {@link #ROW_SKIPPED} / {@link #ROW_OTHER} kodu döner.
     */
    public static String rowCode(String state, String detail) {
        if (state == null || state.isBlank()) return ROW_NOT_NOTIFIED;
        return switch (state) {
            case PqcNoticeService.ST_PENDING -> ROW_PENDING;
            case PqcNoticeService.ST_SENDING -> ROW_SENDING;
            case PqcNoticeService.ST_SENT -> ROW_SENT;
            case PqcNoticeService.ST_PARTIAL -> ROW_PARTIAL;
            case PqcNoticeService.ST_FAILED -> ROW_FAILED;
            case PqcNoticeService.ST_UNKNOWN -> ROW_RESULT_UNKNOWN;
            case PqcNoticeService.ST_SKIPPED -> skippedCode(detail);
            default -> ROW_OTHER;
        };
    }

    private static String skippedCode(String detail) {
        if (detail == null) return ROW_SKIPPED;
        if (detail.startsWith(PREFIX)) {
            // Takımlar denendi, hiçbirine ulaşmadı: hepsinin nedeni "alıcı yok" ise satır da öyle der, aksi hâlde genel
            // "atlandı" (takım pasif, e-posta kapalı …) — ayrıntıyı takım satırları söyler.
            List<Team> teams = decode(detail);
            return !teams.isEmpty() && teams.stream().allMatch(t -> MAIL_NO_RECIPIENT.equals(t.mail()))
                    ? ROW_NO_RECIPIENT : ROW_SKIPPED;
        }
        if (PqcNoticeService.SKIP_OFF.equals(detail)) return ROW_NOTICES_OFF;
        if (PqcNoticeService.SKIP_NO_TEAM.equals(detail)) return ROW_NO_TEAM;
        if (PqcNoticeService.SKIP_NO_RECIPIENT.equals(detail)) return ROW_NO_RECIPIENT;
        return ROW_SKIPPED;
    }

    /** E-posta sonucu: posta servisinin döndüğü durum metninden (yalnız öneki okunur; metin saklanmaz). */
    static String mailCode(String status, boolean toMembers) {
        if (status == null) return toMembers ? MAIL_MEMBERS_FAILED : MAIL_TEAM_FAILED;
        if (status.startsWith("SENT")) return toMembers ? MAIL_MEMBERS : MAIL_TEAM;
        if (status.startsWith("QUEUED")) return toMembers ? MAIL_MEMBERS_QUEUED : MAIL_TEAM_QUEUED;
        if (status.startsWith("SKIPPED")) return MAIL_SKIPPED;
        return toMembers ? MAIL_MEMBERS_FAILED : MAIL_TEAM_FAILED;
    }

    private static Long parseLong(String s) {
        if (s == null || s.isEmpty() || s.length() > 18) return null;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return null;
        return Long.parseLong(s);
    }

    private static int parseInt(String s) {
        if (s == null || s.isEmpty() || s.length() > 6) return 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return 0;
        return Integer.parseInt(s);
    }
}
