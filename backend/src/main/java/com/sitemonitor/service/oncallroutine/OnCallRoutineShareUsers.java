package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.repository.AppUserRepository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * "Kişiye bildir" kişi okuması (2026-12-03): tam {@link AppUser} varlığı yerine DAR satır
 * ({@link AppUserRepository#findShareUserRows}) — AD fotoğrafı ve takım koleksiyonu yüklenmez. Satır, kanal kararının ve
 * push tercih denetiminin okuduğu alanlarla AYRIK (yönetilmeyen) bir {@link AppUser} nesnesine çevrilir; bu nesne asla
 * kaydedilmez.
 */
final class OnCallRoutineShareUsers {

    static final int CHUNK = 500;

    private OnCallRoutineShareUsers() { }

    /** Kimlik → kişi (yalnız bulunanlar). Boş / null kimlikler atlanır; 500'lük parçalar. */
    static Map<Long, AppUser> load(AppUserRepository users, Collection<Long> ids) {
        Map<Long, AppUser> out = new HashMap<>();
        if (users == null || ids == null || ids.isEmpty()) return out;
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long id : ids) if (id != null) unique.add(id);
        List<Long> all = new ArrayList<>(unique);
        for (int i = 0; i < all.size(); i += CHUNK) {
            List<Object[]> rows = users.findShareUserRows(all.subList(i, Math.min(all.size(), i + CHUNK)));
            if (rows == null) continue;
            for (Object[] r : rows) {
                AppUser u = of(r);
                if (u != null && u.getId() != null) out.put(u.getId(), u);
            }
        }
        return out;
    }

    static AppUser one(AppUserRepository users, Long id) {
        if (id == null) return null;
        return load(users, List.of(id)).get(id);
    }

    /** Dar satırdan ayrık kişi (sıra: {@link AppUserRepository#findShareUserRows}). */
    static AppUser of(Object[] r) {
        if (r == null || r.length < 14 || !(r[0] instanceof Number id)) return null;
        AppUser u = new AppUser();
        u.setId(id.longValue());
        u.setUsername((String) r[1]);
        u.setDisplayName((String) r[2]);
        u.setFirstName((String) r[3]);
        u.setLastName((String) r[4]);
        u.setEmail((String) r[5]);
        u.setActive((Boolean) r[6]);
        u.setPushOptOut((Boolean) r[7]);
        u.setPushLang((String) r[8]);
        u.setPushMinLevel((String) r[9]);
        u.setPushFamilies((String) r[10]);
        u.setPushSnoozeUntil((String) r[11]);
        u.setPushSnoozeCritical((Boolean) r[12]);
        u.setSystemRole((String) r[13]);
        return u;
    }
}
