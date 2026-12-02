package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.repository.DnsMonitorRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.HttpMonitorRepository;
import com.sitemonitor.repository.KeywordMonitorRepository;
import com.sitemonitor.repository.PageMonitorRepository;
import com.sitemonitor.repository.PageSpeedMonitorRepository;
import com.sitemonitor.repository.PingMonitorRepository;
import com.sitemonitor.repository.PortMonitorRepository;
import com.sitemonitor.repository.ScriptedMonitorRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Alarm olayı → izleme referansı (ad, aile, sekme, monitor_id) — N+1'siz (2026-09-20).
 *
 * <p>{@code IncidentsController.resolveMonitors} ile aynı anahtarlama (AlertEvent.domain = izlemenin url/host/domain/ad
 * alanı); bildirim kutusu "İzlemeye git" eylemi için servis olarak açıldı. Olay ekranı kendi kopyasını taşır — o
 * kopya kapı testleriyle pinli, iki yerde değişiklik gerekirse önce burası, sonra oradaki `family`/`tabFor`.
 */
@Service
@RequiredArgsConstructor
public class MonitorRefResolver {

    private final HttpMonitorRepository httpMonitorRepo;
    private final PortMonitorRepository portMonitorRepo;
    private final KeywordMonitorRepository keywordMonitorRepo;
    private final PingMonitorRepository pingMonitorRepo;
    private final DnsMonitorRepository dnsMonitorRepo;
    private final DomainMonitorRepository domainMonitorRepo;
    private final PageMonitorRepository pageMonitorRepo;
    private final ScriptedMonitorRepository scriptedMonitorRepo;
    private final PageSpeedMonitorRepository pageSpeedMonitorRepo;
    /** Veritabanı sorgu izlemesi (11. tür, 2026-10-31) — alan enjeksiyonu: elle kurulan testler değişmesin; yokken aile çözülmez. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DbQueryMonitorRepository dbQueryMonitorRepo;
    /** Nabız izlemesi (12. tür, 2026-11-26) — alan enjeksiyonu (dbquery emsali): yokken aile çözülmez. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.HeartbeatMonitorRepository heartbeatMonitorRepo;

    /**
     * Dar sütunlu okuma (performans 2026-11-06, PF2 #1): aile başına yalnız {@code (anahtar, ad, id)} — tam varlık listesi
     * k6 betiğini, ortam JSON'unu, dbquery SQL'ini ve sayfa / başlık sütunlarını da çekiyordu (zil her dakika). Sıra kimliğe
     * göre: "anahtar başına İLK satır" kuralı (küçük id) eski tam liste okumasıyla aynı kalır. Bean yoksa (elle kurulan birim
     * testi) eski tam liste yolu.
     */
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    /** Aile → (varlık, anahtar alanı, silinmiş satır süzgeci). Anahtar alanı {@link #resolve}'un eski {@code index} çağrılarıyla aynı. */
    private record RefSource(String entity, String keyField, boolean softDelete) {}
    private static final Map<String, RefSource> REF_SOURCES = Map.ofEntries(
            Map.entry("http",      new RefSource("HttpMonitor",      "url",    false)),
            Map.entry("port",      new RefSource("PortMonitor",      "host",   true)),
            Map.entry("keyword",   new RefSource("KeywordMonitor",   "url",    false)),
            Map.entry("ping",      new RefSource("PingMonitor",      "host",   false)),
            Map.entry("dns",       new RefSource("DnsMonitor",       "domain", true)),
            Map.entry("domain",    new RefSource("DomainMonitor",    "domain", false)),
            Map.entry("page",      new RefSource("PageMonitor",      "url",    false)),
            Map.entry("scripted",  new RefSource("ScriptedMonitor",  "name",   false)),
            Map.entry("pagespeed", new RefSource("PageSpeedMonitor", "url",    false)),
            Map.entry("dbquery",   new RefSource("DbQueryMonitor",   "name",   false)),
            // Nabız (12. tür): alarm anahtarı = izleme adı (tüm takımlarda tekil)
            Map.entry("heartbeat", new RefSource("HeartbeatMonitor", "name",   false)));

    /** İsteğe bağlı depolu aile (alan enjeksiyonu) bean yokken çözülmez — elle kurulan testlerde JPQL varlık adı bile yok olabilir. */
    private boolean familyUnavailable(String fam) {
        return ("dbquery".equals(fam) && dbQueryMonitorRepo == null)
                || ("heartbeat".equals(fam) && heartbeatMonitorRepo == null);
    }

    /** {@code (anahtar, ad, id)} satırları — kimliğe göre sıralı; silinmiş Port/DNS satırı yok. */
    private Map<String, Object[]> refIndex(RefSource src) {
        String jpql = "SELECT m." + src.keyField() + ", m.name, m.id FROM " + src.entity() + " m"
                + (src.softDelete() ? " WHERE m.deletedAt IS NULL" : "") + " ORDER BY m.id";
        Map<String, Object[]> m = new HashMap<>();
        for (Object[] r : em.createQuery(jpql, Object[].class).getResultList()) {
            if (r[0] != null) m.putIfAbsent((String) r[0], new Object[]{ r[1], r[2] });
        }
        return m;
    }

    /**
     * Takım duyarlı DAR okuma (2026-11-13, Olaylar zenginleştirmesi): yalnız verilen anahtarların izlemeleri, aday listesi
     * olarak — aile → anahtar → {@code [ad, id, teamId]} (kimlik sırasında; silinmiş Port/DNS satırı yok). Aynı URL'yi /
     * host'u iki takım izleyebilir: seçimi çağıran olayın damgalı takımına göre yapar ({@code IncidentsController}) —
     * başka takımın izlemesi asla seçilmez. Anahtarlar 500'lük parçalarla {@code IN}; aile başına en çok
     * ⌈n / 500⌉ sorgu. {@code em} yoksa (elle kurulan birim testi) {@code null} — çağıran eski tam liste yoluna düşer.
     */
    public Map<String, Map<String, List<Object[]>>> candidates(Map<String, ? extends java.util.Collection<String>> keysByFamily) {
        if (em == null) return null;
        Map<String, Map<String, List<Object[]>>> out = new HashMap<>();
        for (Map.Entry<String, ? extends java.util.Collection<String>> e : keysByFamily.entrySet()) {
            RefSource src = REF_SOURCES.get(e.getKey());
            if (src == null || e.getValue() == null || e.getValue().isEmpty() || familyUnavailable(e.getKey())) continue;
            List<String> keys = new java.util.ArrayList<>(new java.util.LinkedHashSet<>(e.getValue()));
            keys.removeIf(java.util.Objects::isNull);
            Map<String, List<Object[]>> byKey = new HashMap<>();
            String jpql = "SELECT m." + src.keyField() + ", m.name, m.id, m.teamId FROM " + src.entity() + " m WHERE m."
                    + src.keyField() + " IN :keys" + (src.softDelete() ? " AND m.deletedAt IS NULL" : "") + " ORDER BY m.id";
            for (int i = 0; i < keys.size(); i += 500) {
                List<String> part = keys.subList(i, Math.min(keys.size(), i + 500));
                for (Object[] r : em.createQuery(jpql, Object[].class).setParameter("keys", part).getResultList()) {
                    if (r[0] != null) byKey.computeIfAbsent((String) r[0], k -> new java.util.ArrayList<>()).add(new Object[]{ r[1], r[2], r[3] });
                }
            }
            out.put(e.getKey(), byKey);
        }
        return out;
    }

    /**
     * Takım duyarlı seçimin sonucu (2026-11-19): {@code teamId} seçilen izleme SATIRININ takımı (izleyicinin o izlemeyi
     * açıp açamayacağı buna göre karar verilir); çözülemeyen olayda {@code monitorId} / {@code teamId} null, ad = alan adı.
     */
    public record Pick(String name, String family, String tab, Long monitorId, Long teamId, boolean certain) {
        /** Kesin seçim (eski çağıranlar / testler). */
        public Pick(String name, String family, String tab, Long monitorId, Long teamId) {
            this(name, family, tab, monitorId, teamId, true);
        }
    }

    /**
     * Olaylar ekranı ve Alarm Geçmişi'nin ORTAK takım duyarlı çözümlemesi (2026-11-19 — iki kopya yerine tek yer; kural
     * 2026-11-13 Olaylar zenginleştirmesinden): her olay için bir {@link Pick}. Sertifika ailesi (ACCESSIBILITY dahil)
     * izleme satırına çözülmez. Dar okuma ({@link #candidates}); seçim {@link #pickMonitor}. {@code em} yoksa (elle kurulan
     * birim testi) {@code null} — çağıran kendi eski yoluna düşer.
     *
     * @param inventoryTeams alan adı → envanter SY / UG takımları (damgasız olayın seçimi için; null → boş)
     */
    public Map<Long, Pick> pick(List<AlertEvent> events, Function<String, Set<Long>> inventoryTeams) {
        if (em == null) return null;
        Map<Long, Pick> out = new HashMap<>();
        if (events == null || events.isEmpty()) return out;
        Map<String, Set<String>> keys = new HashMap<>();
        for (AlertEvent e : events) {
            String fam = family(e.getAlertType());
            if (!"cert".equals(fam) && e.getDomain() != null) keys.computeIfAbsent(fam, k -> new java.util.HashSet<>()).add(e.getDomain());
        }
        Map<String, Map<String, List<Object[]>>> idx = keys.isEmpty() ? Map.of() : candidates(keys);
        for (AlertEvent e : events) {
            if (e.getId() == null) continue;
            String fam = family(e.getAlertType());
            Map<String, List<Object[]>> byKey = idx == null ? null : idx.get(fam);
            Set<Long> inv = inventoryTeams == null || e.getDomain() == null ? Set.of() : inventoryTeams.apply(e.getDomain());
            List<Object[]> cands = byKey == null ? null : byKey.get(e.getDomain());
            Long ctxId = contextMonitorId(e.getContextJson());
            Object[] ref = byKey == null ? null : pickMonitor(cands, ctxId, e.getTeamId(), inv);
            Long id = ref != null && ref[1] instanceof Number n ? Long.valueOf(n.longValue()) : null;
            Long team = ref != null && ref.length > 2 && ref[2] instanceof Number t ? Long.valueOf(t.longValue()) : null;
            boolean certain = ref == null || !pickedByFallback(cands, ctxId, e.getTeamId(), inv);
            out.put(e.getId(), new Pick(ref != null ? (String) ref[0] : e.getDomain(), fam, tabFor(fam), id, team, certain));
        }
        return out;
    }

    /**
     * Aday seçimi — {@code cands}: kimlik sıralı {@code [ad, id, teamId]}. Önce alarm bağlamının {@code monitor_id}'si
     * (aynı anahtarlı adaylar arasında KESİN eşleşme — izleme takım değiştirse de olayı açan izleme odur), sonra takım
     * kuralı: damgalı olay YALNIZ kendi takımının izlemesini alır (başka takımın izlemesi asla); damgasız olay envanter
     * takımının izlemesini, o da yoksa ilk adayı (kimlik sırası — eski davranış).
     */
    public static Object[] pickMonitor(List<Object[]> cands, Long contextMonitorId, Long stampedTeam, Set<Long> inventoryTeams) {
        if (cands == null || cands.isEmpty()) return null;
        if (contextMonitorId != null) {
            for (Object[] c : cands) if (contextMonitorId.equals(c[1] instanceof Number n ? Long.valueOf(n.longValue()) : null)) return c;
        }
        if (stampedTeam != null) {
            for (Object[] c : cands) if (stampedTeam.equals(c[2])) return c;
            return null;
        }
        if (inventoryTeams != null && !inventoryTeams.isEmpty()) {
            for (Object[] c : cands) if (c[2] != null && inventoryTeams.contains(c[2])) return c;
        }
        return cands.get(0);
    }

    /**
     * {@link #pickMonitor} seçimi YALNIZ "ilk aday" geri dönüşüyle mi yaptı (bağlam kimliği / damga / envanter takımı
     * eşleşmedi ve birden çok aday var)? O zaman seçilen izleme başka bir takımın aynı adlı / aynı adresli izlemesi olabilir
     * (2026-11-19, yayın sonrası düzeltme) — Alarm Geçmişi satırı yanlış izlemeyi adlandırıp ona bağlantı vermesin.
     */
    public static boolean pickedByFallback(List<Object[]> cands, Long contextMonitorId, Long stampedTeam, Set<Long> inventoryTeams) {
        if (cands == null || cands.size() <= 1 || stampedTeam != null) return false;
        if (contextMonitorId != null) {
            for (Object[] c : cands) if (contextMonitorId.equals(c[1] instanceof Number n ? Long.valueOf(n.longValue()) : null)) return false;
        }
        if (inventoryTeams != null && !inventoryTeams.isEmpty()) {
            for (Object[] c : cands) if (c[2] != null && inventoryTeams.contains(c[2])) return false;
        }
        return true;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper CTX_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    /** Alarm bağlamındaki izleme kimliği (sayı ya da 1–18 haneli sayısal metin); yoksa / okunamazsa null. Sınırlı: yalnız
     *  alan adı geçen metin ayrıştırılır. */
    public static Long contextMonitorId(String contextJson) {
        if (contextJson == null || contextJson.isBlank() || !contextJson.contains("monitor_id")) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode v = CTX_MAPPER.readTree(contextJson).get("monitor_id");
            if (v == null || v.isNull()) return null;
            if (v.isNumber()) return v.longValue();
            if (v.isTextual()) {
                String s = v.asText();
                if (s.length() >= 1 && s.length() <= 18 && s.chars().allMatch(c -> c >= '0' && c <= '9')) return Long.valueOf(s);
            }
        } catch (Exception ignored) { /* bağlam yok / bozuk */ }
        return null;
    }

    /** @param family cert | http | port | … ; {@code tab} arayüz sekmesi; {@code monitorId} çözülemezse null */
    public record Ref(String name, String family, String tab, Long monitorId) {}

    public Map<Long, Ref> resolve(List<AlertEvent> events) {
        Map<Long, Ref> byEvent = new HashMap<>();
        if (events.isEmpty()) return byEvent;
        Set<String> fams = events.stream().map(e -> family(e.getAlertType())).collect(Collectors.toSet());
        Map<String, Map<String, Object[]>> idx = new HashMap<>();
        if (em != null) {
            for (String fam : fams) {
                RefSource src = REF_SOURCES.get(fam);
                if (src == null || familyUnavailable(fam)) continue;
                idx.put(fam, refIndex(src));
            }
            return refs(events, idx, byEvent);
        }
        // Port/DNS: SİLİNMİŞ standalone satır (deleted_at, 2026-09-27) indekse girmez — anahtar başına İLK satır kazandığı
        // için silinmiş eski satır canlı izlemeyi gölgeleyip derin bağlantıyı açılamayan bir izlemeye götürebilirdi.
        if (fams.contains("http"))      idx.put("http",      index(httpMonitorRepo.findAll(),      m -> m.getUrl(),    m -> m.getName(), m -> m.getId()));
        if (fams.contains("port"))      idx.put("port",      index(portMonitorRepo.findAll().stream().filter(m -> m.getDeletedAt() == null).toList(),      m -> m.getHost(),   m -> m.getName(), m -> m.getId()));
        if (fams.contains("keyword"))   idx.put("keyword",   index(keywordMonitorRepo.findAll(),   m -> m.getUrl(),    m -> m.getName(), m -> m.getId()));
        if (fams.contains("ping"))      idx.put("ping",      index(pingMonitorRepo.findAll(),      m -> m.getHost(),   m -> m.getName(), m -> m.getId()));
        if (fams.contains("dns"))       idx.put("dns",       index(dnsMonitorRepo.findAll().stream().filter(m -> m.getDeletedAt() == null).toList(),       m -> m.getDomain(), m -> m.getName(), m -> m.getId()));
        if (fams.contains("domain"))    idx.put("domain",    index(domainMonitorRepo.findAll(),    m -> m.getDomain(), m -> m.getName(), m -> m.getId()));
        if (fams.contains("page"))      idx.put("page",      index(pageMonitorRepo.findAll(),      m -> m.getUrl(),    m -> m.getName(), m -> m.getId()));
        if (fams.contains("scripted"))  idx.put("scripted",  index(scriptedMonitorRepo.findAll(),  m -> m.getName(),   m -> m.getName(), m -> m.getId()));
        if (fams.contains("pagespeed")) idx.put("pagespeed", index(pageSpeedMonitorRepo.findAll(), m -> m.getUrl(),    m -> m.getName(), m -> m.getId()));
        if (fams.contains("dbquery") && dbQueryMonitorRepo != null)
            idx.put("dbquery", index(dbQueryMonitorRepo.findAll(), m -> m.getName(), m -> m.getName(), m -> m.getId()));
        if (fams.contains("heartbeat") && heartbeatMonitorRepo != null)
            idx.put("heartbeat", index(heartbeatMonitorRepo.findAll(), m -> m.getName(), m -> m.getName(), m -> m.getId()));
        return refs(events, idx, byEvent);
    }

    private static Map<Long, Ref> refs(List<AlertEvent> events, Map<String, Map<String, Object[]>> idx, Map<Long, Ref> byEvent) {
        for (AlertEvent e : events) {
            String fam = family(e.getAlertType());
            Object[] ref = idx.containsKey(fam) ? idx.get(fam).get(e.getDomain()) : null;
            byEvent.put(e.getId(), new Ref(ref != null ? (String) ref[0] : e.getDomain(), fam, tabFor(fam), ref != null ? (Long) ref[1] : null));
        }
        return byEvent;
    }

    /** Arayüz derin bağlantı paramları: izleme sekmelerinde {@code monitor}, sertifikada pano araması {@code q}. */
    public static Map<String, Object> paramsFor(Ref ref, String domain) {
        Map<String, Object> p = new LinkedHashMap<>();
        if (ref == null) return p;
        // Genel Bakış canlı sekme geçişinde `domain` paramını uygular (App onNav); `q` yalnız ilk yüklemede okunur (QA ISSUE-001).
        if ("cert".equals(ref.family())) { if (domain != null && !domain.isBlank()) p.put("domain", domain); return p; }
        // Ad anahtarlı aileler (sentetik, veritabanı sorgusu, nabız): derin bağlantı kimlikle verilmez (ad anahtarlı ailelerin
        // ortak kuralı — sayfa adı arama kutusuyla bulur)
        if (ref.monitorId() != null && !"scripted".equals(ref.family()) && !"dbquery".equals(ref.family())
                && !"heartbeat".equals(ref.family())) p.put("monitor", ref.monitorId());
        return p;
    }

    private static <T> Map<String, Object[]> index(List<T> rows, Function<T, String> key, Function<T, String> name, Function<T, Long> id) {
        Map<String, Object[]> m = new HashMap<>();
        for (T r : rows) {
            String k = key.apply(r);
            if (k != null) m.putIfAbsent(k, new Object[]{ name.apply(r), id.apply(r) });
        }
        return m;
    }

    public static String family(String type) {
        if (type == null) return "cert";
        if (type.startsWith("KEYWORD"))    return "keyword";
        if (type.startsWith("PORT_"))      return "port";
        if (type.startsWith("PING"))       return "ping";
        if (type.startsWith("DNS_"))       return "dns";
        if (type.startsWith("DOMAINMON_")) return "domain";
        if (type.startsWith("PAGESPEED_")) return "pagespeed";   // PAGE_ önekinden ÖNCE: "PAGESPEED_DOWN".startsWith("PAGE_") false ama okunurluk
        if (type.startsWith("PAGE_"))      return "page";
        if (type.startsWith("SCRIPTED_"))  return "scripted";
        if (type.startsWith("DBQUERY_"))   return "dbquery";
        if (type.startsWith("HEARTBEAT_")) return "heartbeat";
        if ("HTTP_DOWN".equals(type) || "HTTP_SSL".equals(type) || "HTTP_SLOW".equals(type) || "DOMAIN_EXPIRY".equals(type)) return "http";
        return "cert";
    }

    public static String tabFor(String fam) {
        return switch (fam) {
            case "http" -> "http"; case "port" -> "port"; case "keyword" -> "keyword";
            case "ping" -> "ping"; case "dns" -> "dns";  case "domain" -> "domain";
            case "page" -> "page"; case "scripted" -> "scripted"; case "pagespeed" -> "pagespeed";
            case "dbquery" -> "dbquery";
            case "heartbeat" -> "heartbeat";
            default -> "dashboard";
        };
    }
}
