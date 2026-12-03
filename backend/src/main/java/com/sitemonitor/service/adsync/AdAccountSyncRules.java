package com.sitemonitor.service.adsync;

import com.sitemonitor.model.LdapFieldLocks;
import com.sitemonitor.service.LdapDirectoryService;
import com.sitemonitor.service.LdapDirectoryService.AccountPresence;
import com.sitemonitor.service.LdapDirectoryService.SyncEntry;
import com.sitemonitor.service.userlife.UserLifecycleQueries.SyncCandidate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Gece AD hesap eşitlemesinin SAF kuralları (Y2, 2026-12-03) — karar tablosu {@code AdAccountSyncRulesTest}'te.
 *
 * <ul>
 *   <li>{@link #reasonOf}: AD kaydı yok → {@code NOT_FOUND}; {@code userAccountControl} ACCOUNTDISABLE biti →
 *       {@code DISABLED}; {@code accountExpires} geçmişte → {@code EXPIRED}; aksi {@code null} (dokunulmaz). Okunamayan
 *       değer (sayı değil, boş) "etkin" sayılır — bilinmeyen bir hesabı pasife almak yerine dokunmamak.</li>
 *   <li>{@link #thresholdExceeded}: etkilenen ≥ {@code minCount} VE etkilenen / toplam &gt; {@code pct} % → TUR DURUR
 *       (yanlış base DN / filtre koruması — hiçbir hesap değişmez).</li>
 *   <li>{@link #driftOf}: AD ile yerel arasında farklı alanlar (görünen ad, e-posta, telefon, unvan, birim); yönetici
 *       tarafından kilitlenmiş alan ({@code locked_fields}) farka sayılmaz — bilinçli yerel değerdir.</li>
 * </ul>
 */
public final class AdAccountSyncRules {

    private AdAccountSyncRules() {}

    public static final String REASON_DISABLED = "DISABLED";
    public static final String REASON_NOT_FOUND = "NOT_FOUND";
    public static final String REASON_EXPIRED = "EXPIRED";

    /** Fark raporunda bakılan alanlar (LdapFieldLocks anahtarları) → AD niteliği. Sıra = rapor sırası. */
    public static final List<String[]> DRIFT_FIELDS = List.of(
            new String[] {LdapFieldLocks.DISPLAY_NAME, "displayName"},
            new String[] {LdapFieldLocks.EMAIL, "mail"},
            new String[] {LdapFieldLocks.PHONE, "mobile"},
            new String[] {LdapFieldLocks.TITLE, "title"},
            new String[] {LdapFieldLocks.DEPARTMENT, "department"});

    public static String reasonOf(SyncEntry e, Instant now) {
        if (e == null) return null;
        if (e.presence() == AccountPresence.NOT_FOUND) return REASON_NOT_FOUND;
        if (e.disabled()) return REASON_DISABLED;
        Instant exp = LdapDirectoryService.adFileTime(e.accountExpires());
        if (exp != null && now != null && !exp.isAfter(now)) return REASON_EXPIRED;
        return null;
    }

    public static boolean thresholdExceeded(int affected, int total, int pct, int minCount) {
        if (affected <= 0) return false;
        if (affected < Math.max(1, minCount)) return false;
        if (total <= 0) return true;
        // affected / total > pct / 100  ⇔  affected * 100 > pct * total (tamsayı, taşmasız)
        return (long) affected * 100L > (long) Math.max(0, pct) * (long) total;
    }

    public static List<String> driftOf(SyncCandidate u, SyncEntry e) {
        List<String> out = new ArrayList<>();
        if (u == null || e == null || e.presence() != AccountPresence.FOUND || e.fields() == null) return out;
        Set<String> locked = LdapFieldLocks.parse(u.lockedFields());
        for (String[] f : DRIFT_FIELDS) {
            if (locked.contains(f[0])) continue;
            if (!e.fields().containsKey(f[1])) continue;            // AD'de nitelik yok / okunmadı → bilinmiyor, fark sayılmaz
            String ad = e.fields().get(f[1]);
            String local = switch (f[0]) {
                case LdapFieldLocks.DISPLAY_NAME -> u.displayName();
                case LdapFieldLocks.EMAIL -> u.email();
                case LdapFieldLocks.PHONE -> u.phone();
                case LdapFieldLocks.TITLE -> u.title();
                default -> u.department();
            };
            if (!Objects.equals(norm(ad), norm(local))) out.add(f[0]);
        }
        return out;
    }

    private static String norm(String s) {
        if (s == null) return null;
        String t = s.strip();
        return t.isEmpty() ? null : t.toUpperCase(Locale.ROOT);
    }
}
