package com.sitemonitor.service.report.executive;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Yıl Özeti köprüsü (2026-12-31): yıl içinde süresi DOLMADAN yapılan sertifika yenilemelerini aylık yönetici özetinin
 * AYNI kuralıyla ({@link RenewalTimelinessSection#detect} / {@link RenewalTimelinessSection#lapses}) sayar — ikinci bir
 * yenileme kuralı yazılmaz. Girdi Vade Takvimi'nin paylaşılan parmak izi gruplarıdır (alan adı → [parmak izi, ilk
 * görülme, bitiş]).
 */
public final class YearRenewalCounter {

    private YearRenewalCounter() { }

    /** Sayım sonucu: süresi dolmadan / dolduktan sonra yenilenen ve yenilenmeden süresi dolan. */
    public record Counts(int renewals, int beforeExpiry, int afterExpiry, int lapses) { }

    public static Counts count(Map<String, List<Object[]>> raw, Set<String> domains, Instant from, Instant to) {
        Map<String, List<RenewalTimelinessSection.Group>> groups = new HashMap<>();
        if (raw != null) {
            for (String d : domains) {
                List<Object[]> gs = raw.get(d);
                if (gs == null) continue;
                List<RenewalTimelinessSection.Group> out = new ArrayList<>(gs.size());
                for (Object[] g : gs) {
                    if (g == null || g.length < 3) continue;
                    out.add(new RenewalTimelinessSection.Group(str(g[0]), str(g[1]), str(g[2])));
                }
                groups.put(d, out);
            }
        }
        List<RenewalTimelinessSection.Renewal> rs = RenewalTimelinessSection.detect(groups, from, to, d -> 0, null);
        List<RenewalTimelinessSection.Lapse> ls = RenewalTimelinessSection.lapses(groups, from, to, to, null);
        int before = 0, after = 0;
        for (RenewalTimelinessSection.Renewal r : rs) {
            if (r.leadDays() < 0) after++;
            else before++;
        }
        return new Counts(rs.size(), before, after, ls.size());
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
