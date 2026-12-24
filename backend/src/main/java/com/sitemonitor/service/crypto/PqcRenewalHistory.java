package com.sitemonitor.service.crypto;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Bir alan adının parmak izi geçmişi (2026-12-24, kuantum paket K-C) — {@code RenewalForecastService.sharedRenewalGroups()}
 * öğelerinden ({@code [fingerprint, first_seen, not_after]}) saf görünüm.
 *
 * <p>Yenileme kuralı yönetici özetinin "zamanında yenileme" bölümüyle AYNI ({@code RenewalTimelinessSection.detect}):
 * gruplar ilk görülmeye göre sıralanır (ilk görülmesi okunamayan grup atılır), {@code k ≥ 1} için bitişi bir öncekinden
 * SONRA olan grup bir yenilemedir (bitişi uzatmayan değişim yenileme değildir). Ek sorgu yok; liste önbellekli gruplardan.
 */
public final class PqcRenewalHistory {

    private PqcRenewalHistory() {}

    /** Bir alanda okunacak en çok grup — bozuk veride bile döngü sınırlı kalır. */
    public static final int MAX_GROUPS = 2000;

    /** Sıralı grup; {@code renewal} = bu grup bir öncekinin bitişini uzatan yenilemedir. */
    public record Group(String fingerprint, Instant firstSeen, Instant notAfter, boolean renewal) { }

    /** Ham grupları sıralı görünüme çevirir; null / boş → boş liste. */
    public static List<Group> of(List<Object[]> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<Group> base = new ArrayList<>(Math.min(raw.size(), MAX_GROUPS));
        int n = 0;
        for (Object[] g : raw) {
            if (n++ >= MAX_GROUPS) break;
            if (g == null || g.length < 3) continue;
            Instant seen = PqcOverviewService.parseInstant(str(g[1]));
            if (seen == null) continue;
            base.add(new Group(str(g[0]), seen, PqcOverviewService.parseInstant(str(g[2])), false));
        }
        base.sort(Comparator.comparing(Group::firstSeen));
        List<Group> out = new ArrayList<>(base.size());
        for (int k = 0; k < base.size(); k++) {
            Group g = base.get(k);
            boolean renewal = false;
            if (k > 0) {
                Instant prev = base.get(k - 1).notAfter();
                renewal = prev != null && g.notAfter() != null && g.notAfter().isAfter(prev);
            }
            out.add(new Group(g.fingerprint(), g.firstSeen(), g.notAfter(), renewal));
        }
        return out;
    }

    /** Parmak izinin SON göründüğü sıra (büyük/küçük harf duyarsız); yoksa / boşsa -1. */
    public static int indexOf(List<Group> gs, String fingerprint) {
        if (gs == null || fingerprint == null || fingerprint.isBlank()) return -1;
        String fp = fingerprint.trim();
        for (int k = gs.size() - 1; k >= 0; k--) {
            String g = gs.get(k).fingerprint();
            if (g != null && g.trim().equalsIgnoreCase(fp)) return k;
        }
        return -1;
    }

    /** En yeni yenilemenin sırası; hiç yenileme yoksa -1. */
    public static int lastRenewal(List<Group> gs) {
        if (gs == null) return -1;
        for (int k = gs.size() - 1; k >= 1; k--) if (gs.get(k).renewal()) return k;
        return -1;
    }

    /** Yenilemelerin (ilk görülme) anları, eskiden yeniye. */
    public static List<Instant> renewalTimes(List<Group> gs) {
        List<Instant> out = new ArrayList<>();
        if (gs == null) return out;
        for (Group g : gs) if (g.renewal()) out.add(g.firstSeen());
        return out;
    }

    static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
