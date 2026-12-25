package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.noc.NocMonitorDirectory;
import com.sitemonitor.service.noc.NocType;
import com.sitemonitor.service.oncallroutine.OnCallRoutineMonitorRef.Ref;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.Item;
import com.sitemonitor.service.oncallroutine.OnCallRoutinePlan.RowExtra;
import com.sitemonitor.service.oncallroutine.OnCallRoutineTemplate.Template;
import lombok.extern.slf4j.Slf4j;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gün / hafta sayfasındaki görev satırlarına izleme bağı, "Şimdi kontrol et" bayrağı, kanıt ve tik anı sayaçlarını ekler
 * (N-B, 2026-12-25). Sayfa başına en çok TEK izleme dizini okuması ({@link OnCallRoutineProblemLinks#monitorRows}); bağı ve
 * kanıtı olmayan sayfada hiç okuma yok ve tel eskisiyle birebir aynı (anahtar yazılmaz).
 *
 * <p>Görünürlük: izleme bağının adı / hedefi ve kanıtın adı / özeti yalnız okuyanın izlemeyi görebildiği durumda
 * ({@code Viewer.monitor(type, takım, UG)} + tür okuma izni); aksi halde {@code hidden: true} (ad yok). Okunamayan tür →
 * {@code unavailable: true} ("bilinmiyor", "silinmiş" değil). {@code can_check} = gün yazılabilir + görev kaldırılmamış +
 * izleme görünür ve etkin + okuyan izlemenin kendi "Şimdi kontrol et" uç noktasının kurallarını geçiyor
 * ({@code Viewer.canTrigger}) — sunucu aynı denetimi kontrol ucunda yeniden yapar.
 */
@Slf4j
final class OnCallRoutineMonitorWire {

    private OnCallRoutineMonitorWire() {}

    /** Şablonun görev kimliği → izleme bağı haritası (bağsız görev yok). */
    static Map<String, Ref> refs(Template t) {
        Map<String, Ref> m = new HashMap<>();
        if (t == null) return m;
        for (OnCallRoutineTemplate.Section s : t.sections()) {
            for (OnCallRoutineTemplate.Task k : s.tasks()) {
                if (k.monitor() != null) m.put(k.id(), k.monitor());
            }
        }
        return m;
    }

    /** Şablondaki görevin izleme bağı (yoksa null). */
    static Ref refOf(Template t, String taskId) {
        if (t == null || taskId == null) return null;
        for (OnCallRoutineTemplate.Section s : t.sections()) {
            for (OnCallRoutineTemplate.Task k : s.tasks()) {
                if (taskId.equals(k.id())) return k.monitor();
            }
        }
        return null;
    }

    /**
     * @param open    gün yazımı açık (yapılandırılmış, silinmemiş, iş yetkisi, pencere içinde, duraklatılmamış)
     * @param dayOpen yukarıdaki + iş günü + gün tamamlanmamış (yalnız günlük görevler için)
     */
    static void annotate(OnCallRoutineProblemLinks links, Template template, OnCallRoutineProblemLinks.Viewer viewer,
                         boolean open, boolean dayOpen, List<Item> items, List<Map<String, Object>> wires) {
        annotate(links, template, viewer, null, open, dayOpen, items, wires);
    }

    /**
     * @param teamId rutinin takımı: izleme bu takımın değilse (sonradan başka takıma taşındı) {@code can_check} false —
     *               kontrol ucu aynı kuralla reddeder ({@code TASK_MONITOR_MISSING}); null = denetlenmez (testler)
     */
    static void annotate(OnCallRoutineProblemLinks links, Template template, OnCallRoutineProblemLinks.Viewer viewer,
                         Long teamId, boolean open, boolean dayOpen, List<Item> items, List<Map<String, Object>> wires) {
        if (items == null || items.isEmpty() || wires == null || wires.size() != items.size()) return;
        OnCallRoutineProblemLinks.Viewer v = viewer == null ? OnCallRoutineProblemLinks.Viewer.NONE : viewer;
        Map<String, Ref> refs = refs(template);
        int n = items.size();
        Ref[] itemRefs = new Ref[n];
        Map<String, Object>[] evidence = newMaps(n);
        Map<NocType, Set<Long>> wanted = new EnumMap<>(NocType.class);
        boolean any = false;
        for (int x = 0; x < n; x++) {
            Item i = items.get(x);
            Ref r = i.removed() ? null : refs.get(i.taskId());
            itemRefs[x] = r;
            if (r != null && r.nocType() != null) {
                wanted.computeIfAbsent(r.nocType(), k -> new LinkedHashSet<>()).add(r.id());
                any = true;
            }
            RowExtra ex = i.row() == null ? null : i.row().ex();
            if (ex == null) continue;
            if (ex.signalsJson() != null) any = true;
            if (ex.evidenceJson() != null) {
                Map<String, Object> ev = OnCallRoutineEvidence.read(ex.evidenceJson());
                if (ev.isEmpty()) continue;
                evidence[x] = ev;
                any = true;
                NocType et = ev.get("monitor_type") instanceof String s ? NocType.parse(s) : null;
                Long eid = ev.get("monitor_id") instanceof Number num ? num.longValue() : null;
                if (et != null && eid != null) wanted.computeIfAbsent(et, k -> new LinkedHashSet<>()).add(eid);
            }
        }
        if (!any) return;
        Map<String, NocMonitorDirectory.Row> dir = new HashMap<>();
        Set<NocType> failed = EnumSet.noneOf(NocType.class);
        boolean dirKnown = links != null;
        if (links != null && !wanted.isEmpty()) {
            try {
                for (NocMonitorDirectory.Row row : links.monitorRows(wanted, failed)) dir.put(row.key(), row);
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini izleme bağları okunamadı: {}", e.getClass().getSimpleName());
                dirKnown = false;
            }
        }
        for (int x = 0; x < n; x++) {
            Item i = items.get(x);
            Map<String, Object> w = wires.get(x);
            Ref r = itemRefs[x];
            if (r != null) {
                NocType t = r.nocType();
                Map<String, Object> mw = new LinkedHashMap<>();
                mw.put("type", r.type());
                mw.put("id", r.id());
                if (r.autoComplete()) mw.put("auto_complete", true);
                boolean canCheck = false;
                if (t == null || !dirKnown || failed.contains(t)) {
                    mw.put("unavailable", true);
                } else {
                    NocMonitorDirectory.Row row = dir.get(t.name() + ":" + r.id());
                    if (row == null) {
                        mw.put("missing", true);
                    } else if (!OnCallRoutineEvidence.mayRead(r.type(), v::allows)
                            || !v.monitor(t, row.teamId(), row.ugTeamId())) {
                        mw.put("hidden", true);
                    } else {
                        mw.put("name", row.name());
                        if (row.target() != null) mw.put("target", SecretMask.maskUrlQuery(row.target()));
                        mw.put("active", row.active());
                        boolean writable = OnCallRoutineCodes.KIND_DAY.equals(i.periodKind()) ? dayOpen : open;
                        canCheck = writable && row.active() && ownedBy(row, teamId)
                                && v.canTrigger(t, row.teamId(), row.ugTeamId());
                    }
                }
                w.put("monitor", mw);
                w.put("can_check", canCheck);
            }
            RowExtra ex = i.row() == null ? null : i.row().ex();
            Map<String, Object> ev = evidence[x];
            if (ev != null && ex != null) {
                w.put("evidence", OnCallRoutineEvidence.wire(ex.evidenceJson(), evidenceVisible(ev, dir, dirKnown, failed, v)));
            }
            if (ex != null && ex.signalsJson() != null) {
                List<Map<String, Object>> sw = OnCallRoutineEvidence.signalsWire(ex.signalsJson(), v::allows);
                if (sw != null) w.put("signals_at_tick", sw);
            }
        }
    }

    /**
     * Kanıtın adı / özeti okuyana gösterilir mi: tür okuma izni + izleme okuyanın kapsamında. İzleme silinmişse yalnız izin
     * yeter (kayıt tarihî); tür okunamadıysa gizli (güvenli taraf).
     */
    static boolean evidenceVisible(Map<String, Object> ev, Map<String, NocMonitorDirectory.Row> dir, boolean dirKnown,
                                   Set<NocType> failed, OnCallRoutineProblemLinks.Viewer v) {
        Object type = ev.get("monitor_type");
        if (!OnCallRoutineEvidence.mayRead(type, v::allows)) return false;
        NocType t = type instanceof String s ? NocType.parse(s) : null;
        Long id = ev.get("monitor_id") instanceof Number num ? num.longValue() : null;
        if (t == null || id == null) return false;
        if (!dirKnown || failed.contains(t)) return false;
        NocMonitorDirectory.Row row = dir.get(t.name() + ":" + id);
        return row == null || v.monitor(t, row.teamId(), row.ugTeamId());
    }

    /**
     * Şablon görev bağlarının ekran adları (şablon düzenleyici): {@code "tür:kimlik"} → {@code {type, id, name, target, active,
     * own}} ya da {@code missing} / {@code hidden} / {@code unavailable}. Bağ yoksa null. Tek toplu dizin okuması.
     */
    static Map<String, Object> templateRefs(OnCallRoutineProblemLinks links, Template template,
                                            OnCallRoutineProblemLinks.Viewer viewer, Long teamId) {
        Map<String, Ref> refs = refs(template);
        if (refs.isEmpty()) return null;
        OnCallRoutineProblemLinks.Viewer v = viewer == null ? OnCallRoutineProblemLinks.Viewer.NONE : viewer;
        Map<NocType, Set<Long>> wanted = new EnumMap<>(NocType.class);
        for (Ref r : refs.values()) {
            if (r.nocType() != null) wanted.computeIfAbsent(r.nocType(), k -> new LinkedHashSet<>()).add(r.id());
        }
        Map<String, NocMonitorDirectory.Row> dir = new HashMap<>();
        Set<NocType> failed = EnumSet.noneOf(NocType.class);
        boolean known = links != null;
        if (links != null && !wanted.isEmpty()) {
            try {
                for (NocMonitorDirectory.Row row : links.monitorRows(wanted, failed)) dir.put(row.key(), row);
            } catch (RuntimeException e) {
                log.debug("Nöbet rutini şablon izleme bağları okunamadı: {}", e.getClass().getSimpleName());
                known = false;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Ref r : refs.values()) {
            String key = r.type() + ":" + r.id();
            if (out.containsKey(key)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", r.type());
            m.put("id", r.id());
            NocType t = r.nocType();
            if (t == null || !known || failed.contains(t)) {
                m.put("unavailable", true);
            } else {
                NocMonitorDirectory.Row row = dir.get(t.name() + ":" + r.id());
                if (row == null) {
                    m.put("missing", true);
                } else if (!OnCallRoutineEvidence.mayRead(r.type(), v::allows) || !v.monitor(t, row.teamId(), row.ugTeamId())) {
                    m.put("hidden", true);
                } else {
                    m.put("name", row.name());
                    if (row.target() != null) m.put("target", SecretMask.maskUrlQuery(row.target()));
                    m.put("active", row.active());
                    m.put("own", ownedBy(row, teamId));
                }
            }
            out.put(key, m);
        }
        return out;
    }

    /** İzleme rutinin takımının mı (SY ya da UG); {@code teamId} null = denetlenmez. */
    static boolean ownedBy(NocMonitorDirectory.Row row, Long teamId) {
        return teamId == null || teamId.equals(row.teamId()) || teamId.equals(row.ugTeamId());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object>[] newMaps(int n) {
        return (Map<String, Object>[]) new Map[n];
    }
}
