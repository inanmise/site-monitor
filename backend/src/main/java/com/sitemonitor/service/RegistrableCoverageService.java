package com.sitemonitor.service;

import com.sitemonitor.model.Team;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.repository.TeamRepository;
import com.sitemonitor.util.TtlMemo;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Envanterdeki alan adlarının KAYIT (registrar) bitiş kapsaması (2026-12-03, S1 madde 3).
 *
 * <p>Sertifikası izlenen {@code app.ornek.com.tr}'nin bağlı olduğu {@code ornek.com.tr} kaydının bitişi için bir Alan Adı
 * izlemesi var mı? {@link DomainExpiryRefreshService} envanterin TÜM kayıtlı alanlarının bitişini her gün
 * {@code certificate_inventory.domain_expiry} önbelleğine yazar; bu servis o önbelleği OKUR (ek RDAP / WHOIS yok) ve
 * alan adı izlemeleriyle ({@code DomainMonitor.domain} → kayıtlı alan) karşılaştırır.
 *
 * <ul>
 *   <li>Org geneli ham veri iki dar sorgu (envanter + alan adı izlemeleri) + takım adları; {@code site.monitor.inventory
 *       .registrable-coverage.cache-ms} (60 sn) bellekte, {@code fresh} en çok 5 sn'de bir yeniden hesaplar.</li>
 *   <li>Görüş kapsamı her çağrıda bellekte uygulanır: bir kayıt alanı, çağıranın görebildiği (SY ya da UG takımı) en az bir
 *       envanter satırı varsa listelenir; host listesi yalnız görülen satırlardır. Takımsız satır yalnız org geneli
 *       görüntüleyiciye.</li>
 *   <li>Kapsam durumu: {@code monitored} (görülen etkin izleme), {@code monitored_other} (etkin izleme var ama çağıranın
 *       görmediği bir takımda — ad / kimlik verilmez), {@code paused} (yalnız görülen duraklatılmış izleme), {@code none}.</li>
 *   <li>Hiçbir şeyi değiştirmez — "İzleme oluştur" mevcut {@code POST /api/monitoring/domain} ucunu kullanır.</li>
 * </ul>
 */
@Service
public class RegistrableCoverageService {

    /** Kayıt alanı başına döndürülen en çok host (fazlası {@code host_count} ile sayılır). */
    public static final int MAX_HOSTS = 20;
    /** Yanıttaki en çok kayıt alanı (izlenmeyenler önde; fazlası {@code truncated}). */
    public static final int MAX_ITEMS = 2000;
    /** {@code fresh} isteğinin en kısa aralığı. */
    static final long FRESH_MIN_MS = 5_000L;

    /**
     * Kurum içi / özel kullanım kökleri (RFC 6761 / 6762 / 2606 / 8375 / 9476 ve yaygın iç ağ adları) — bunların altındaki
     * adlar KAYIT EDİLEBİLİR alan değildir: RDAP / WHOIS kaydı yoktur, "izleme oluştur" kalıcı UNKNOWN alarmı üretirdi
     * (S1 inceleme M5). Paketteki kamu son ek listesi seçilmiş bir alt kümedir; listede olmayan kök varsayılan {@code *}
     * kuralıyla tek etiketli son ek sayılır, bu yüzden {@code app.bank.local} → {@code bank.local} "kayıtlı alan" olurdu.
     * Yalnız bu kapsama servisi için; {@link PublicSuffixService}'in diğer kullanıcıları değişmez.
     */
    static final Set<String> PRIVATE_TLDS = Set.of(
            "local", "localhost", "localdomain", "internal", "intranet", "corp", "lan", "home", "private",
            "test", "invalid", "example", "arpa", "onion", "alt");

    public static final String STATE_MONITORED = "monitored";
    public static final String STATE_MONITORED_OTHER = "monitored_other";
    public static final String STATE_PAUSED = "paused";
    public static final String STATE_NONE = "none";

    private final CertificateInventoryRepository inventoryRepo;
    private final DomainMonitorRepository domainMonitorRepo;
    private final TeamRepository teamRepo;
    private final PublicSuffixService publicSuffixService;
    private final TtlMemo<Snapshot> memo = new TtlMemo<>(2);
    private final AtomicLong lastFresh = new AtomicLong();
    /**
     * Önbellek kuşağı: {@link #invalidate()} artırır; anahtar kuşağı taşır, bu yüzden geçersizleştirmeden ÖNCE başlamış bir
     * hesap sonucunu eski anahtara yazar ve okunmaz (S1 inceleme L11).
     */
    private final AtomicLong generation = new AtomicLong();

    @Value("${site.monitor.inventory.registrable-coverage.cache-ms:60000}")
    long cacheMs = 60_000L;

    public RegistrableCoverageService(CertificateInventoryRepository inventoryRepo, DomainMonitorRepository domainMonitorRepo,
                                      TeamRepository teamRepo, PublicSuffixService publicSuffixService) {
        this.inventoryRepo = inventoryRepo;
        this.domainMonitorRepo = domainMonitorRepo;
        this.teamRepo = teamRepo;
        this.publicSuffixService = publicSuffixService;
    }

    record Host(long id, String domain, Long teamId, Long ugTeamId, String groupName) {}

    record Group(String registrable, List<Host> hosts, String expiry, String expiryCheckedAt, String registrar) {}

    record Mon(long id, String name, boolean active, Long teamId) {}

    record Snapshot(List<Group> groups, Map<String, List<Mon>> monitors, List<Host> unresolvable, Map<Long, String> teamNames) {}

    /**
     * Çağıranın görüş kapsamında kapsama raporu.
     *
     * @param canSeeTeam       envanter satırı / izleme takımı görülebilir mi ({@code null} = org geneli görüntüleyici)
     * @param canCreateInTeam  bu takımda alan adı izlemesi oluşturabilir mi (izin + takım yazma kapsamı)
     */
    public Map<String, Object> view(Predicate<Long> canSeeTeam, Predicate<Long> canCreateInTeam, boolean fresh, Instant now) {
        return view(canSeeTeam, canCreateInTeam, null, fresh, now);
    }

    /**
     * @param ownWriteTeam bu takıma KENDİ kapsamıyla mı yazar ({@code null} = bilinmiyor, hepsi kendi); hayırsa takım
     *                     {@code create_team_locked_ids} listesine girer — yalnız erişim paylaşımıyla yazılan takımda 7/24
     *                     ve bildirim yönlendirmesi paylaşılmaz, oluşturma penceresi 7/24 sorusunu SORMAZ (S1 inceleme L8)
     */
    public Map<String, Object> view(Predicate<Long> canSeeTeam, Predicate<Long> canCreateInTeam, Predicate<Long> ownWriteTeam,
                                    boolean fresh, Instant now) {
        Snapshot snap = snapshot(fresh);
        boolean all = canSeeTeam == null;
        Predicate<Long> seeTeam = t -> t == null ? all : (all || canSeeTeam.test(t));

        List<Map<String, Object>> items = new ArrayList<>();
        int monitored = 0, monitoredOther = 0, paused = 0, none = 0, unknownExpiry = 0;
        Integer nearestDays = null;
        String nearestRegistrable = null;
        for (Group g : snap.groups()) {
            List<Host> hosts = new ArrayList<>();
            for (Host h : g.hosts()) {
                if (seeTeam.test(h.teamId()) || (h.ugTeamId() != null && seeTeam.test(h.ugTeamId()))) hosts.add(h);
            }
            if (hosts.isEmpty()) continue;
            List<Mon> mons = snap.monitors().getOrDefault(g.registrable(), List.of());
            Mon visibleActive = null, visiblePaused = null;
            boolean otherActive = false;
            for (Mon m : mons) {
                boolean visible = seeTeam.test(m.teamId());
                if (m.active()) {
                    if (visible) { if (visibleActive == null) visibleActive = m; } else otherActive = true;
                } else if (visible && visiblePaused == null) visiblePaused = m;
            }
            String state = visibleActive != null ? STATE_MONITORED
                    : otherActive ? STATE_MONITORED_OTHER
                    : visiblePaused != null ? STATE_PAUSED : STATE_NONE;
            Integer days = g.expiry() == null ? null : DomainCheckerService.daysUntil(g.expiry(), now);
            switch (state) {
                case STATE_MONITORED -> monitored++;
                case STATE_MONITORED_OTHER -> monitoredOther++;
                case STATE_PAUSED -> paused++;
                default -> none++;
            }
            boolean uncovered = STATE_NONE.equals(state) || STATE_PAUSED.equals(state);
            if (uncovered) {
                if (days == null) unknownExpiry++;
                else if (nearestDays == null || days < nearestDays) { nearestDays = days; nearestRegistrable = g.registrable(); }
            }
            items.add(item(g, hosts, state, visibleActive != null ? visibleActive : visiblePaused, days, uncovered,
                    canCreateInTeam, ownWriteTeam, snap.teamNames()));
        }
        items.sort(ITEM_ORDER);
        boolean truncated = items.size() > MAX_ITEMS;
        if (truncated) items = new ArrayList<>(items.subList(0, MAX_ITEMS));

        int unresolvable = 0;
        for (Host h : snap.unresolvable()) {
            if (seeTeam.test(h.teamId()) || (h.ugTeamId() != null && seeTeam.test(h.ugTeamId()))) unresolvable++;
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", monitored + monitoredOther + paused + none);
        summary.put("monitored", monitored);
        summary.put("monitored_other", monitoredOther);
        summary.put("paused", paused);
        summary.put("unmonitored", paused + none);
        summary.put("nearest_unmonitored_days", nearestDays);
        summary.put("nearest_unmonitored", nearestRegistrable);
        summary.put("unknown_expiry", unknownExpiry);
        summary.put("unresolvable_hosts", unresolvable);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("items", items);
        out.put("truncated", truncated);
        out.put("max_hosts", MAX_HOSTS);
        out.put("generated_at", now.toString());
        return out;
    }

    /** İzlenmeyenler önde (yok, sonra duraklatılmış), sonra en az kalan gün (bilinmeyen sonda), sonra ad. */
    private static final Comparator<Map<String, Object>> ITEM_ORDER = Comparator
            .comparingInt((Map<String, Object> m) -> stateRank((String) m.get("state")))
            .thenComparing(m -> (Integer) m.get("days"), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(m -> (String) m.get("registrable"));

    private static int stateRank(String s) {
        return switch (s) {
            case STATE_NONE -> 0;
            case STATE_PAUSED -> 1;
            case STATE_MONITORED_OTHER -> 2;
            default -> 3;
        };
    }

    private static Map<String, Object> item(Group g, List<Host> hosts, String state, Mon mon, Integer days, boolean uncovered,
                                            Predicate<Long> canCreateInTeam, Predicate<Long> ownWriteTeam,
                                            Map<Long, String> teamNames) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("registrable", g.registrable());
        m.put("state", state);
        m.put("expiry", g.expiry());
        m.put("days", days);
        m.put("registrar", g.registrar());
        m.put("expiry_checked_at", g.expiryCheckedAt());
        m.put("host_count", hosts.size());
        List<Map<String, Object>> hs = new ArrayList<>();
        for (int i = 0; i < hosts.size() && i < MAX_HOSTS; i++) {
            Host h = hosts.get(i);
            Map<String, Object> hm = new LinkedHashMap<>();
            hm.put("id", h.id());
            hm.put("domain", h.domain());
            hm.put("team_id", h.teamId());
            hs.add(hm);
        }
        m.put("hosts", hs);
        // Takımlar: SY sıklık sırasında, sonra UG
        Map<Long, Integer> syCount = new LinkedHashMap<>();
        Set<Long> ug = new LinkedHashSet<>();
        Map<String, Integer> groupCount = new HashMap<>();
        for (Host h : hosts) {
            if (h.teamId() != null) syCount.merge(h.teamId(), 1, Integer::sum);
            if (h.ugTeamId() != null) ug.add(h.ugTeamId());
            if (h.groupName() != null && !h.groupName().isBlank()) groupCount.merge(h.groupName().trim(), 1, Integer::sum);
        }
        List<Long> sy = new ArrayList<>(syCount.keySet());
        sy.sort(Comparator.comparingInt((Long t) -> -syCount.get(t)).thenComparing(t -> t));
        List<Map<String, Object>> teams = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (Long t : sy) if (seen.add(t)) teams.add(team(t, "sy", teamNames));
        for (Long t : ug) if (seen.add(t)) teams.add(team(t, "ug", teamNames));
        m.put("teams", teams);
        // Oluşturma yalnız HİÇ izlemesi olmayan kayıt alanında önerilir: görülen duraklatılmış izleme varken yeni oluşturma aynı
        // takımda "zaten izleniyor" (400) ile düşerdi — satır "duraklatılmış izleme var" der ve izlemeyi açtırır (S1 inceleme L8).
        List<Long> createTeams = new ArrayList<>();
        List<Long> lockedTeams = new ArrayList<>();
        if (STATE_NONE.equals(state) && canCreateInTeam != null) {
            for (Long t : seen) {
                if (!canCreateInTeam.test(t)) continue;
                createTeams.add(t);
                if (ownWriteTeam != null && !ownWriteTeam.test(t)) lockedTeams.add(t);
            }
        }
        m.put("create_team_ids", createTeams);
        m.put("create_team_locked_ids", lockedTeams);
        m.put("can_create", !createTeams.isEmpty());
        m.put("default_group", groupCount.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey).findFirst().orElse(null));
        if (mon != null) {
            Map<String, Object> mm = new LinkedHashMap<>();
            mm.put("id", mon.id());
            mm.put("name", mon.name());
            mm.put("active", mon.active());
            mm.put("team_id", mon.teamId());
            m.put("monitor", mm);
        }
        return m;
    }

    private static Map<String, Object> team(Long id, String role, Map<Long, String> names) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", id);
        t.put("name", names.get(id));
        t.put("role", role);
        return t;
    }

    private Snapshot snapshot(boolean fresh) {
        boolean doFresh = false;
        if (fresh) {
            long n = System.currentTimeMillis();
            long last = lastFresh.get();
            if (n - last >= FRESH_MIN_MS && lastFresh.compareAndSet(last, n)) doFresh = true;
        }
        return memo.get("org:" + generation.get(), cacheMs, doFresh, this::compute);
    }

    /**
     * Bu pod'un önbelleğini düşürür (alan adı izlemesi oluşturuldu / değişti / silindi): sonraki okuma yeniden hesaplar —
     * az önce oluşturulan izleme "izlenmiyor" görünmez (S1 inceleme L11). Diğer pod'lar en çok {@code cache-ms} (60 sn)
     * eski kalabilir; istemci oluşturmadan sonra {@code fresh} ile okur.
     */
    public void invalidate() {
        generation.incrementAndGet();
        memo.clear();
    }

    Snapshot compute() {
        Map<String, List<Host>> hostsByReg = new LinkedHashMap<>();
        Map<String, String[]> expiryByReg = new HashMap<>();   // [expiry, checkedAt, registrar] — en yeni denetlenen satır
        List<Host> unresolvable = new ArrayList<>();
        for (Object[] r : inventoryRepo.findRegistrableCoverageRows()) {
            if (r == null || r[0] == null || r[1] == null) continue;
            Host h = new Host(((Number) r[0]).longValue(), (String) r[1], toLong(r[2]), toLong(r[3]), (String) r[7]);
            String reg = registrable(h.domain());
            if (reg == null) { unresolvable.add(h); continue; }
            hostsByReg.computeIfAbsent(reg, k -> new ArrayList<>()).add(h);
            String expiry = (String) r[4], checkedAt = (String) r[5], registrar = (String) r[6];
            if (expiry == null || expiry.isBlank()) continue;
            String[] cur = expiryByReg.get(reg);
            if (cur == null || compareNullable(checkedAt, cur[1]) > 0) expiryByReg.put(reg, new String[] {expiry, checkedAt, registrar});
        }
        Map<String, List<Mon>> monitors = new HashMap<>();
        for (Object[] r : domainMonitorRepo.findCoverageRows()) {
            if (r == null || r[0] == null || r[2] == null) continue;
            String reg = registrable((String) r[2]);
            if (reg == null) continue;
            monitors.computeIfAbsent(reg, k -> new ArrayList<>())
                    .add(new Mon(((Number) r[0]).longValue(), (String) r[1], Boolean.TRUE.equals(r[3]), toLong(r[4])));
        }
        Map<Long, String> names = new HashMap<>();
        for (Team t : teamRepo.findAll()) if (t != null && t.getId() != null) names.put(t.getId(), t.getName());
        List<Group> groups = new ArrayList<>(hostsByReg.size());
        for (var e : hostsByReg.entrySet()) {
            String[] ex = expiryByReg.get(e.getKey());
            groups.add(new Group(e.getKey(), List.copyOf(e.getValue()),
                    ex == null ? null : ex[0], ex == null ? null : ex[1], ex == null ? null : ex[2]));
        }
        return new Snapshot(List.copyOf(groups), Map.copyOf(monitors), List.copyOf(unresolvable), Map.copyOf(names));
    }

    /** Host'un kayıtlı alanı (küçük harf) ya da null (IP, tek etiket, kendisi public suffix, çözülemeyen). */
    String registrable(String host) {
        if (host == null || host.isBlank() || host.length() > 255) return null;
        String h = host.trim();
        // IP adresi kayıtlı alan değildir (PSL "*" kuralı 10.0.0.1'i "0.1" sanırdı)
        if (h.indexOf(':') >= 0 || h.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.')) return null;
        if (privateTld(h)) return null;
        try {
            String reg = publicSuffixService.registrableDomain(h);
            return reg == null || reg.isBlank() ? null : reg.toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Son etiket (sondaki nokta yok sayılır) {@link #PRIVATE_TLDS} içinde mi. */
    static boolean privateTld(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        int dot = h.lastIndexOf('.');
        String tld = dot < 0 ? h : h.substring(dot + 1);
        return PRIVATE_TLDS.contains(tld);
    }

    private static int compareNullable(String a, String b) {
        if (a == null) return b == null ? 0 : -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }

    private static Long toLong(Object o) {
        return o == null ? null : ((Number) o).longValue();
    }
}
