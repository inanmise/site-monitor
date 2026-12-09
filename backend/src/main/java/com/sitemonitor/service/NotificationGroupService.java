package com.sitemonitor.service;

import com.sitemonitor.model.NotificationGroup;
import com.sitemonitor.repository.NotificationGroupRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Bir takımın alarm alıcılarının GRUP bileşenini çözer.
 *
 * <p><b>Sözleşme — bilerek "tam zincir" DEĞİL:</b> bu servis yalnız
 * <em>"bu takım/damga için geçerli bir grup var mı?"</em> sorusunu yanıtlar. Grup yoksa
 * {@link Override#NONE} döner ve çağıran KENDİ mevcut {@code Team.email} kodunu aynen işletir.
 *
 * <p>Bu ayrım geliştirmenin <b>birinci yasasının</b> mekanik güvencesidir: hiç grup tanımlı
 * olmayan bir kurulumda eski yolun tek satırı bile değişmez — çünkü grup tablosu boşken bu servis
 * hep {@code NONE} döner. Zincirin tamamını buraya taşısaydık, {@code Team.email} yedeği artık bu
 * sınıfın içinden geçerdi ve mevcut alarm testleri servisi taklit ederken (mock) sessizce alıcısız
 * kalırdı — yani "davranış aynı" iddiası testlerle kanıtlanamaz hâle gelirdi.
 *
 * <p><b>Çözümleme sırası</b> (ikisi de burada, {@code Team.email} çağıranda):
 * <ol>
 *   <li>Alarma damgalanan grup — aktif VE o takıma ait ise</li>
 *   <li>Takımın aktif varsayılan grubu</li>
 * </ol>
 *
 * <p><b>Eskalasyon kişilerine DOKUNMAZ:</b> grup yalnız takım-maili bileşeninin yerine geçer;
 * {@code escalation_contacts} (müdür/severity katmanı) çağıranda aynen ÜSTÜNE eklenmeye devam
 * eder. Grup, müdürün haberini KESMEZ (K4).
 *
 * <p><b>Neden tek servis:</b> takım maili alarm ailesinde ÜÇ ayrı yerde çözülüyor
 * ({@code EscalationService} hunisi, {@code StormService}, {@code IncidentNotificationService}).
 * Üçü ayrı grup mantığı taşısaydı zamanla sapardı — normal alarm gruba, toplu kesinti takım
 * mailine giderdi.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationGroupService {

    private final NotificationGroupRepository groupRepo;

    /** Grup başına adres tavanı (K8) — doğrulama katmanı da bunu kullanır. */
    public static final int MAX_EMAILS_PER_GROUP = 15;

    /** Geçersiz kılmanın hangi halkadan geldiği — K9 kaynak etiketi. */
    public enum Source { GROUP, TEAM_DEFAULT_GROUP, NONE }

    /**
     * @param emails    grubun adresleri; {@code NONE} ise BOŞ (çağıran kendi yedeğine düşer)
     * @param source    hangi halkadan geldi
     * @param groupId   uygulanan grup (null → yok)
     * @param groupName arayüz etiketi için grup adı
     */
    public record Override(List<String> emails, Source source, Long groupId, String groupName) {

        public static final Override NONE = new Override(List.of(), Source.NONE, null, null);

        /** Grup gerçekten uygulandı mı — çağıranın tek karar noktası. */
        public boolean applies() { return source != Source.NONE && !emails.isEmpty(); }

        /** K9 kaynak etiketi: "Grup: Ödeme-Nöbetçi"; grup yoksa null (çağıran "Takım maili" yazar). */
        public String label() { return applies() ? "Grup: " + groupName : null; }
    }

    /**
     * Tek takım için grup geçersiz kılması.
     *
     * @param teamId         takım; null → {@code NONE}
     * @param stampedGroupId alarmda damgalı grup (K5). Storm ve olay bildiriminde DAİMA null
     *                       geçilir — o yollar birçok monitörü tek bildirimde topladığı (ya da
     *                       hiç monitörü olmadığı) için içlerinden birinin grubunu seçmek keyfî
     *                       olurdu; orada yalnız takımın varsayılanı anlamlıdır.
     */
    public Override overrideFor(Long teamId, Long stampedGroupId) {
        if (teamId == null) return Override.NONE;
        return resolve(teamId, stampedGroupId, () -> groupRepo.findById(stampedGroupId),
                () -> groupRepo.findFirstByTeamIdAndIsDefaultTrueAndActiveTrue(teamId));
    }

    /**
     * {@link #overrideFor(Long, Long)}'un kuralları — TEK kaynak: grupların nereden okunduğu dışında (tek tek depo okuması ya da
     * {@link #resolver ön yüklenmiş} toplu okuma) karar ve günlük satırları aynıdır. Okumalar tembel: damgasız alarmda damga,
     * damgalı grup uygulanırsa varsayılan okunmaz (eski sorgu sayısı korunur).
     */
    private Override resolve(Long teamId, Long stampedGroupId,
                             java.util.function.Supplier<Optional<NotificationGroup>> stampedLookup,
                             java.util.function.Supplier<Optional<NotificationGroup>> defaultLookup) {
        // 1) Damgalı grup. SAHİPLİK kontrolü şart: başka takıma ait bir id damgalanmışsa (veri
        //    taşıma, elle müdahale, takım değişimi) o takımın adreslerine posta göndermek sızıntı
        //    olurdu — yok sayılır ve UYARI loglanır, sessizce yutulmaz.
        if (stampedGroupId != null) {
            Optional<NotificationGroup> stamped = stampedLookup.get();
            if (stamped.isPresent()) {
                NotificationGroup g = stamped.get();
                if (!teamId.equals(g.getTeamId())) {
                    log.warn("Bildirim grubu {} takım {} ile eşleşmiyor (grubun takımı {}) — yok sayıldı",
                            g.getId(), teamId, g.getTeamId());
                } else if (!Boolean.TRUE.equals(g.getActive())) {
                    log.debug("Damgalı bildirim grubu {} pasif — zincirin kalanına düşülüyor", g.getId());
                } else {
                    List<String> emails = deliverableEmails(g.getEmails());
                    if (!emails.isEmpty()) {
                        return new Override(emails, Source.GROUP, g.getId(), g.getName());
                    }
                    warnUnusable(g);
                }
            }
        }

        // 2) Takımın aktif varsayılan grubu
        Optional<NotificationGroup> def = defaultLookup.get();
        // Aktiflik BURADA da doğrulanır. Sorgu adı zaten aktif süzüyor ama garanti, bir metot
        // adının doğru kalmasına bağlı OLMAMALI: sorgu ileride değişirse ya da bu dal başka bir
        // kaynaktan beslenirse pasif grup sessizce uygulanır ve takım adresi atlanırdı.
        if (def.isPresent() && Boolean.TRUE.equals(def.get().getActive())) {
            List<String> emails = deliverableEmails(def.get().getEmails());
            if (!emails.isEmpty()) {
                return new Override(emails, Source.TEAM_DEFAULT_GROUP, def.get().getId(), def.get().getName());
            }
            warnUnusable(def.get());
        }

        // 3) Grup yok → çağıran KENDİ Team.email yoluna düşer (bugünkü davranış).
        return Override.NONE;
    }

    /**
     * Grup var ama GÖNDERİLEBİLİR adresi yok — zincir takım adresine düşecek.
     *
     * <p>Sessizce düşmek yeterli DEĞİL: alarm gitmeye devam eder ama kimse grubun bozuk
     * olduğunu öğrenmez. Uyarı, sorunu ops tarafında görünür kılar.
     */
    private void warnUnusable(NotificationGroup g) {
        log.warn("Bildirim grubu {} ('{}') gönderilebilir adres taşımıyor — takım adresine düşülüyor. "
               + "Kayıtlı içerik: '{}'", g.getId(), g.getName(), g.getEmails());
    }

    /** Damgasız kısayol — storm, olay bildirimi ve alarm zinciri dışı gönderimler için. */
    public Override overrideFor(Long teamId) {
        return overrideFor(teamId, null);
    }

    /** Ön yükleme okumasında tek ifadedeki en çok damgalı grup kimliği. */
    static final int RESOLVER_CHUNK = 500;

    /**
     * Çok takımlı TOPLU çözümleyici (performans 2026-11-17 — alarm akışı / alarm iletimi görüntüsü takım × damga başına
     * {@link #overrideFor} çağırıp her birinde 1–2 sorgu yapıyordu): TÜM aktif varsayılan gruplar TEK sorguda
     * ({@code findDefaultsForTeams}'in takım süzgeçsiz hâli) + verilen damgalı gruplar ({@value #RESOLVER_CHUNK}'lik dilimlerle)
     * ön yüklenir; {@link Resolver#overrideFor} AYNI kuralları ({@link #resolve}) bellekte uygular — sorgu sayısı takım
     * sayısından bağımsızdır. Birebirlik için: ön yüklenmemiş damga, ya da birden çok aktif varsayılan grubu olan takım
     * (eski {@code findFirst…} seçimi belirsiz) tek tek eski yola ({@link #overrideFor}) düşer. Ön yükleme hata verirse istisna
     * yükselir — çağıran tek tek eski yola döner (hata davranışı eskisiyle aynı).
     */
    public Resolver resolver(java.util.Collection<Long> stampedGroupIds) {
        java.util.Map<Long, List<NotificationGroup>> defaults = new java.util.HashMap<>();
        for (NotificationGroup g : groupRepo.findAllActiveDefaults()) {
            if (g != null && g.getTeamId() != null) defaults.computeIfAbsent(g.getTeamId(), k -> new ArrayList<>(1)).add(g);
        }
        java.util.Map<Long, NotificationGroup> stamped = new java.util.HashMap<>();
        Set<Long> requested = new HashSet<>();
        if (stampedGroupIds != null) {
            for (Long id : stampedGroupIds) if (id != null) requested.add(id);
        }
        List<Long> ids = new ArrayList<>(requested);
        for (int i = 0; i < ids.size(); i += RESOLVER_CHUNK) {
            for (NotificationGroup g : groupRepo.findAllById(ids.subList(i, Math.min(ids.size(), i + RESOLVER_CHUNK)))) {
                if (g != null && g.getId() != null) stamped.put(g.getId(), g);
            }
        }
        return new Resolver(defaults, stamped, requested);
    }

    /** Ön yüklenmiş grup çözümleyicisi — {@link #resolver}. Tek görüntü kurulumu boyunca kullanılır (paylaşılmaz). */
    public final class Resolver {
        private final java.util.Map<Long, List<NotificationGroup>> defaults;
        private final java.util.Map<Long, NotificationGroup> stamped;
        private final Set<Long> stampedRead;

        private Resolver(java.util.Map<Long, List<NotificationGroup>> defaults, java.util.Map<Long, NotificationGroup> stamped,
                         Set<Long> stampedRead) {
            this.defaults = defaults;
            this.stamped = stamped;
            this.stampedRead = stampedRead;
        }

        /** {@link NotificationGroupService#overrideFor(Long, Long)} ile AYNI sonuç — ön yüklü gruplardan. */
        public Override overrideFor(Long teamId, Long stampedGroupId) {
            if (teamId == null) return Override.NONE;
            if (stampedGroupId != null && !stampedRead.contains(stampedGroupId)) {
                return NotificationGroupService.this.overrideFor(teamId, stampedGroupId);   // ön yüklenmemiş damga
            }
            List<NotificationGroup> defs = defaults.getOrDefault(teamId, List.of());
            if (defs.size() > 1) return NotificationGroupService.this.overrideFor(teamId, stampedGroupId);   // belirsiz "ilk"
            return resolve(teamId, stampedGroupId, () -> Optional.ofNullable(stamped.get(stampedGroupId)),
                    () -> defs.isEmpty() ? Optional.empty() : Optional.of(defs.get(0)));
        }
    }

    /**
     * GÖNDERİLEBİLİR adresler — çözümleme yolunun kullandığı süzgeç.
     *
     * <p>{@link #parseEmails} ham içeriği döner (ekranda yönetici ne kayıtlıysa onu görmeli).
     * Burada ayrıca BİÇİM süzgeci var: adres gibi görünmeyen girdiler atılır. Aksi halde
     * {@code emails} kolonunda "asdf" gibi bir içerik taşıyan grup UYGULANIR, alarm adres
     * olmayan bir şeye gider ve takım adresi ATLANIRDI. Yazma anında doğrulama var, ama eski
     * kayıtlar / doğrudan veritabanı müdahalesi / ileride eklenecek bir yazma yolu onu delebilir;
     * garanti gönderim anında da durmalı.
     */
    public static List<String> deliverableEmails(String csv) {
        List<String> out = new ArrayList<>();
        for (String e : parseEmails(csv)) {
            if (DELIVERABLE.matcher(e).matches()) out.add(e);
        }
        return out;
    }

    /** Kasten gevşek: amaç yazım denetimi değil, "bu hiç adres değil"i elemek. */
    private static final java.util.regex.Pattern DELIVERABLE =
            java.util.regex.Pattern.compile("[^\\s@,;]+@[^\\s@,;]+\\.[^\\s@,;]{2,}");

    /** Normalize CSV → adres listesi (boşlar atılır, büyük/küçük harf duyarsız yinelenenler tekilleşir). */
    public static List<String> parseEmails(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String part : csv.split(",")) {
            String e = part.trim();
            if (!e.isEmpty() && seen.add(e.toLowerCase())) out.add(e);
        }
        return out;
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  CRUD — doğrulama ve değişmezler burada; controller ince kalır.
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Kabul edilebilir e-posta biçimi. Kasten GEVŞEK: RFC 5322'yi tam uygulayan bir regex
     * okunmaz olur ve kurumsal adreslerde yanlış-negatif üretir. Amaç yazım hatasını yakalamak
     * ("ali@" / "ali example.com"), postacı olmak değil.
     */
    private static final java.util.regex.Pattern EMAIL =
            java.util.regex.Pattern.compile("^[^\\s@,;]+@[^\\s@,;]+\\.[^\\s@,;]{2,}$");

    private static final int MAX_NAME = 100;

    /** Doğrulanmış, normalize edilmiş grup girdisi. */
    /**
     * @param keepDefault güncellemede varsayılan bayrağına DOKUNMA (gövdede {@code is_default} yok — 2026-11-13 hata
     *                    taraması: açık düzenleme formunun bayat bayrağı toplu "varsayılan yap"ı geri almasın)
     */
    public record GroupInput(String name, List<String> emails, boolean makeDefault, boolean keepDefault) {
        public GroupInput(String name, List<String> emails, boolean makeDefault) { this(name, emails, makeDefault, false); }

        /** Aynı girdi, varsayılan bayrağı değiştirilmeden (güncellemede gövdede {@code is_default} yokken). */
        public GroupInput keepingDefault() { return new GroupInput(name, emails, false, true); }
    }

    /**
     * Ham gövdeyi doğrular ve normalize eder.
     *
     * <p>BOŞ GRUP REDDEDİLİR (K8): adresi olmayan bir grup bir monitöre seçilseydi alarm
     * SESSİZCE kimseye gitmezdi — sistemin verebileceği en kötü hata. "Kimseye gönderme"
     * niyeti için grubu pasife almak var.
     */
    public GroupInput validate(String rawName, List<String> rawEmails, boolean makeDefault) {
        String name = rawName != null ? rawName.trim() : "";
        if (name.isEmpty()) throw new IllegalArgumentException("Grup adı zorunludur");
        if (name.length() > MAX_NAME)
            throw new IllegalArgumentException("Grup adı en fazla " + MAX_NAME + " karakter olabilir");

        List<String> emails = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (rawEmails != null) {
            for (String raw : rawEmails) {
                if (raw == null) continue;
                // Tek alana virgülle yapıştırılmış liste de kabul edilir (kopyala-yapıştır gerçeği).
                for (String part : raw.split("[,;]")) {
                    String e = part.trim();
                    if (e.isEmpty()) continue;
                    if (e.length() > 254 || !EMAIL.matcher(e).matches())   // ReDoS (2026-10-09): önce uzunluk
                        throw new IllegalArgumentException("Geçersiz e-posta adresi: " + e);
                    if (seen.add(e.toLowerCase())) emails.add(e);
                }
            }
        }
        if (emails.isEmpty())
            throw new IllegalArgumentException("Grup en az bir e-posta adresi içermelidir");
        if (emails.size() > MAX_EMAILS_PER_GROUP)
            throw new IllegalArgumentException(
                    "Bir grupta en fazla " + MAX_EMAILS_PER_GROUP + " adres olabilir (" + emails.size() + " girildi)");
        return new GroupInput(name, emails, makeDefault);
    }

    /** Takım içinde ad benzersizliği — {@code excludeId} güncellemede kendi satırını dışlar. */
    public void requireUniqueName(Long teamId, String name, Long excludeId) {
        if (groupRepo.existsByTeamAndName(teamId, name, excludeId))
            throw new IllegalArgumentException("Bu takımda '" + name + "' adlı bir grup zaten var");
    }

    @org.springframework.transaction.annotation.Transactional
    public NotificationGroup create(Long teamId, GroupInput in, String actor, String actorName) {
        requireUniqueName(teamId, in.name(), null);
        NotificationGroup g = new NotificationGroup();
        g.setTeamId(teamId);
        g.setName(in.name());
        g.setEmails(String.join(", ", in.emails()));
        g.setActive(true);
        g.setIsDefault(false);          // aşağıda tek-varsayılan kısıtıyla birlikte set edilir
        g.setCreatedAt(nowIso());
        g.setUpdatedAt(nowIso());
        g.setCreatedBy(actor);
        g.setCreatedByName(actorName);
        g.setUpdatedBy(actor);
        g.setUpdatedByName(actorName);
        g = groupRepo.save(g);
        if (in.makeDefault()) makeDefault(g);
        return g;
    }

    @org.springframework.transaction.annotation.Transactional
    public NotificationGroup update(NotificationGroup g, GroupInput in, String actor, String actorName) {
        requireUniqueName(g.getTeamId(), in.name(), g.getId());
        g.setName(in.name());
        g.setEmails(String.join(", ", in.emails()));
        g.setUpdatedAt(nowIso());
        g.setUpdatedBy(actor);
        g.setUpdatedByName(actorName);
        g = groupRepo.save(g);
        if (in.keepDefault()) {
            return g;                   // gövdede is_default yok → bayrak olduğu gibi (toplu "varsayılan yap" korunur)
        }
        if (in.makeDefault()) {
            makeDefault(g);
        } else if (Boolean.TRUE.equals(g.getIsDefault())) {
            // Varsayılanlığı GERİ ALMAK serbest: takım "artık grup değil, takım maili" diyebilmeli.
            g.setIsDefault(false);
            g = groupRepo.save(g);
        }
        return g;
    }

    /**
     * Bu grubu takımın varsayılanı yapar ve diğerlerini indirir (K7: takım başına EN FAZLA BİR).
     *
     * <p>Kısıt uygulama katmanında: kısmi-unique indeks ({@code WHERE is_default}) Hibernate'in
     * {@code ddl-auto} yoluyla üretilmiyor ve dolu tabloya sonradan eklenirse mevcut çift
     * varsayılanlarda SESSİZCE düşerdi — projede yaşanmış tuzağın aynısı.
     */
    @org.springframework.transaction.annotation.Transactional
    public NotificationGroup makeDefault(NotificationGroup g) {
        int demoted = groupRepo.clearOtherDefaults(g.getTeamId(), g.getId());
        if (demoted > 0)
            log.info("Takım {} varsayılan bildirim grubu değişti → '{}' ({} grup indirildi)",
                    g.getTeamId(), g.getName(), demoted);
        if (!Boolean.TRUE.equals(g.getIsDefault())) {
            g.setIsDefault(true);
            g = groupRepo.save(g);
        }
        return g;
    }

    /**
     * Toplu "varsayılan yap" (2026-11-13): yalnız bayrakları yazar — bayat okunan grubun TAMAMI kaydedilmez (aynı anda
     * tekil uçtan değişen adres listesi ezilmesin). Bu grubun bayrağı okunan takıma ve "aktif, henüz varsayılan değil"
     * koşuluna bağlı açılır; açıldıysa aynı işlemde takımın diğer varsayılanları iner (takım başına EN FAZLA BİR).
     *
     * @return {@code false} = grup bu arada değişti (silindi / taşındı / pasif / zaten varsayılan) — hiçbir şey yazılmadı
     */
    @org.springframework.transaction.annotation.Transactional
    public boolean makeDefaultTargeted(Long groupId, Long teamId) {
        if (groupRepo.bulkSetDefault(groupId, teamId) == 0) return false;
        int demoted = groupRepo.clearOtherDefaults(teamId, groupId);
        if (demoted > 0) log.info("Takım {} varsayılan bildirim grubu değişti → id={} ({} grup indirildi)", teamId, groupId, demoted);
        return true;
    }

    /**
     * KALICI silme — satır gider.
     *
     * <p>Eskiden yumuşak silmeydi ({@code active=false}) ve satır kalıyordu. İki gerçek soruna yol
     * açtı: (1) silinmiş grubun adı SONSUZA DEK rezerve kalıyordu — kullanıcı hiçbir yerde
     * göremediği bir kayda çarpıp "bu adda grup zaten var" uyarısı alıyordu; (2) hiçbir işe
     * yaramayan sahipsiz satırlar birikiyordu.
     *
     * <p>Kalıcı silme artık GÜVENLİ, çünkü silme yalnız grup HİÇBİR YERDE KULLANILMIYORKEN
     * mümkün ({@code NotificationGroupUsageService} + controller kapısı). Yani giden satırın
     * hiçbir izleme/envanter referansı yoktur.
     *
     * <p>Denetim kaydı çağıranda silmeden ÖNCE hazırlanır — satır gittikten sonra kimin neyi
     * sildiği hiçbir yerden okunamazdı.
     */
    @org.springframework.transaction.annotation.Transactional
    public void deletePermanently(NotificationGroup g) {
        log.info("Bildirim grubu kalıcı silindi: id={} takım={} ad='{}'",
                g.getId(), g.getTeamId(), g.getName());
        groupRepo.delete(g);
    }

    /** Arayüz gösterimi — CSV yerine dizi döner, "kaç adres" sayacı ekranda hesaplanmaz. */
    public java.util.Map<String, Object> toDto(NotificationGroup g) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("id", g.getId());
        m.put("team_id", g.getTeamId());
        m.put("name", g.getName());
        m.put("emails", parseEmails(g.getEmails()));
        m.put("is_default", Boolean.TRUE.equals(g.getIsDefault()));
        m.put("active", Boolean.TRUE.equals(g.getActive()));
        m.put("created_at", g.getCreatedAt());
        m.put("updated_at", g.getUpdatedAt());
        m.put("updated_by_name", g.getUpdatedByName());
        // 2026-09-20 (kullanıcı bildirimi): kim oluşturdu / kim güncelledi listede görünsün
        m.put("created_by", g.getCreatedBy());
        m.put("created_by_name", g.getCreatedByName());
        m.put("updated_by", g.getUpdatedBy());
        // Takım sohbet kanalı (İ3 §9): adres ASLA dönmez — yalnız var mı, tür ve ana makine adı
        m.put("has_webhook", g.getWebhookUrlEnc() != null && !g.getWebhookUrlEnc().isBlank());
        m.put("webhook_type", g.getWebhookUrlEnc() == null ? null : g.getWebhookType());
        m.put("webhook_host", g.getWebhookUrlEnc() == null ? null : g.getWebhookHost());
        return m;
    }

    // ── Takım sohbet kanalı (İ3 §9, 2026-12-03) ─────────────────────────────────────────────────────────────

    /** Adres üst sınırı (Teams Workflows adresleri ~300 karakter; imza parametreleri dahil). */
    public static final int MAX_WEBHOOK_URL = 2000;
    /** "Kanal var mı" ucuz kapısının ömrü (bu pod kaydederken hemen düşer; diğer podlar en çok bu kadar gecikir). */
    static final long ANY_WEBHOOK_TTL_MS = 60_000;

    private SecretCipher cipher;
    private volatile long anyWebhookCheckedAt;
    private volatile boolean anyWebhookCached;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCipher(SecretCipher cipher) { this.cipher = cipher; }

    /** Gönderilecek kanal: grubun kimliği / adı / takımı, ÇÖZÜLMÜŞ adres ve tür. {@code toString} adresi YAZMAZ. */
    public record GroupWebhook(Long groupId, String groupName, Long teamId, String url, String type, List<String> emails,
                               String host) {
        public GroupWebhook { emails = emails == null ? List.of() : List.copyOf(emails); }
        /** Ana makine adı bilinmeyen kayıt (eski çağıranlar / testler). */
        public GroupWebhook(Long groupId, String groupName, Long teamId, String url, String type, List<String> emails) {
            this(groupId, groupName, teamId, url, type, emails, null);
        }
        @java.lang.Override public String toString() { return "GroupWebhook[" + groupId + ", " + type + "]"; }
    }

    /** Doğrulanmış giriş (kaydetmeye hazır). {@code clear} = kanal kaldırılır. */
    public record WebhookInput(boolean clear, String url, String type, String host) {
        @java.lang.Override public String toString() { return "WebhookInput[clear=" + clear + ", " + type + ", " + host + "]"; }
    }

    /**
     * Gövdeden gelen kanal alanlarını doğrular. {@code url} boş / null = kanalı kaldır. Kural: mutlak {@code https://} adres,
     * ana makine adı dolu, boşluk / denetim karakteri yok, ≤ {@value #MAX_WEBHOOK_URL}. Tür verilmezse adresten çıkarılır
     * (Workflows → {@code TEAMS_WORKFLOW}, Slack → {@code SLACK}, yoksa {@code TEAMS}). Hatalar alan adlı 400.
     */
    public static WebhookInput validateWebhook(Object rawUrl, Object rawType) {
        if (rawUrl != null && !(rawUrl instanceof String)) throw fieldError("webhook_url",
                "Kanal adresi metin olmalı", "The channel address must be text");
        String url = rawUrl == null ? "" : ((String) rawUrl).trim();
        if (url.isEmpty()) return new WebhookInput(true, null, null, null);
        if (url.length() > MAX_WEBHOOK_URL) throw fieldError("webhook_url",
                "Kanal adresi çok uzun (en çok " + MAX_WEBHOOK_URL + " karakter)",
                "The channel address is too long (at most " + MAX_WEBHOOK_URL + " characters)");
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c == 0x7f) throw fieldError("webhook_url",
                    "Kanal adresinde boşluk ya da görünmez karakter var; adresi Teams / Slack'ten yeniden kopyalayın",
                    "The channel address contains a space or an invisible character; copy it again from Teams / Slack");
        }
        java.net.URI uri;
        try { uri = java.net.URI.create(url); } catch (IllegalArgumentException e) { uri = null; }
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawUserInfo() != null) {
            throw fieldError("webhook_url",
                    "Kanal adresi https:// ile başlayan geçerli bir Teams / Slack webhook adresi olmalı",
                    "The channel address must be a valid Teams / Slack webhook address starting with https://");
        }
        String type;
        if (rawType == null || (rawType instanceof String t0 && t0.isBlank())) {
            type = WebhookService.looksLikeWorkflowsUrl(url) ? WebhookService.TYPE_TEAMS_WORKFLOW
                    : isSlackHost(uri.getHost()) ? "SLACK" : "TEAMS";
        } else {
            String t = rawType instanceof String t1 ? t1.trim().toUpperCase(java.util.Locale.ROOT) : "";
            if (!WebhookService.TYPES.contains(t)) throw fieldError("webhook_type",
                    "Kanal türü TEAMS, TEAMS_WORKFLOW ya da SLACK olmalı", "The channel type must be TEAMS, TEAMS_WORKFLOW or SLACK");
            type = t;
        }
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        requireTypeFitsHost(host, type);
        return new WebhookInput(false, url, type, host);
    }

    /** {@code slack.com} ya da alt alanı (eski kural {@code endsWith("slack.com")} "notslack.com"u da Slack sayıyordu). */
    static boolean isSlackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        return h.equals("slack.com") || h.endsWith(".slack.com");
    }

    /** Bilinen Microsoft Teams / Workflows ana makinesi (eski bağlayıcı {@code *.webhook.office.com} ya da Power Automate). */
    static boolean isTeamsHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        return h.endsWith(".webhook.office.com") || h.equals("outlook.office.com") || h.endsWith(".outlook.office.com")
                || WebhookService.looksLikeWorkflowsUrl("https://" + h + "/");
    }

    /**
     * Tür ile adresin ana makinesi KESİN çelişiyorsa (İ3 bağımsız inceleme #3): Slack adresine Teams biçimi ya da Teams /
     * Workflows adresine Slack biçimi — karşı taraf iletiyi reddeder, kanal sessizce çalışmaz. Bilinmeyen ana makinede her tür
     * serbest (Slack uyumlu Mattermost / Rocket.Chat adresleri SLACK türüyle kullanılır). Alan adlı 400 {@code webhook_type}.
     */
    static void requireTypeFitsHost(String host, String type) {
        if (host == null || type == null) return;
        if (isSlackHost(host) && !"SLACK".equals(type)) throw fieldError("webhook_type",
                "Bu bir Slack adresi; kanal türü Slack olmalı", "This is a Slack address; the channel type must be Slack");
        if (isTeamsHost(host) && "SLACK".equals(type)) throw fieldError("webhook_type",
                "Bu bir Microsoft Teams adresi; kanal türü Teams ya da Teams Workflows olmalı",
                "This is a Microsoft Teams address; the channel type must be Teams or Teams Workflows");
    }

    private static RuntimeException fieldError(String field, String tr, String en) {
        return new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException(field, com.sitemonitor.util.Msg.t(tr, en));
    }

    /**
     * Kanalı yazar (hedefli UPDATE; şifreli). Şifreleyici yoksa kaydedilmez (düz metin ASLA yazılmaz). Bellekteki varlığa da
     * işlenir (yanıt DTO'su doğru olsun). Dönüş: kanal değişti mi (aynı adres + tür = değişmedi).
     */
    public boolean applyWebhook(NotificationGroup g, WebhookInput in) {
        if (g == null || g.getId() == null || in == null) return false;
        if (in.clear()) {
            if (g.getWebhookUrlEnc() == null) return false;
            groupRepo.updateWebhook(g.getId(), null, null, null);
            g.setWebhookUrlEnc(null); g.setWebhookType(null); g.setWebhookHost(null);
            anyWebhookCheckedAt = 0;
            return true;
        }
        if (cipher == null) throw new IllegalStateException("SecretCipher yok — kanal adresi şifrelenemedi");
        String current = g.getWebhookUrlEnc() == null ? null : cipher.decrypt(g.getWebhookUrlEnc());
        if (in.url().equals(current) && in.type().equals(g.getWebhookType())) return false;
        String enc = cipher.encrypt(in.url());
        groupRepo.updateWebhook(g.getId(), enc, in.type(), in.host());
        g.setWebhookUrlEnc(enc); g.setWebhookType(in.type()); g.setWebhookHost(in.host());
        // Bu pod'da kapı hemen açılır (yeni kanal bir sonraki alarmda kaçmaz); diğer podlar en çok ANY_WEBHOOK_TTL_MS sonra görür.
        anyWebhookCached = true;
        anyWebhookCheckedAt = System.currentTimeMillis();
        return true;
    }

    /**
     * Yalnız TÜR değişikliği (adres yazılı kalmadan — adres ekrana hiç dönmediği için kullanıcı onu yeniden yazmadan Workflows
     * biçimine geçebilmeli). Kanal yoksa alan adlı 400; aynı tür = değişmedi.
     */
    public boolean changeWebhookType(NotificationGroup g, Object rawType) {
        if (g == null || g.getId() == null) return false;
        String t = checkWebhookType(g, rawType);
        if (t.equals(g.getWebhookType())) return false;
        // YALNIZ tür sütunu, okunan adres hâlâ yerindeyse (İ3 bağımsız inceleme #5): eskiden okunan adres + ana makine geri
        // yazılıyordu — bu arada başka biri adresi değiştirdiyse ya da kaldırdıysa eski adres geri gelirdi.
        if (groupRepo.updateWebhookTypeIfUnchanged(g.getId(), t, g.getWebhookUrlEnc()) == 0) {
            throw fieldError("webhook_url", "Kanal adresi bu arada değişti ya da kaldırıldı; pencereyi kapatıp yeniden açın",
                    "The channel address changed or was removed in the meantime; close the window and open it again");
        }
        g.setWebhookType(t);
        return true;
    }

    /** Yalnız-tür değişikliğinin doğrulaması (kaydetmeden ÖNCE çağrılır): bilinen tür + kayıtlı kanal; normalize tür döner. */
    public static String checkWebhookType(NotificationGroup g, Object rawType) {
        String t = rawType instanceof String t1 ? t1.trim().toUpperCase(java.util.Locale.ROOT) : "";
        if (!WebhookService.TYPES.contains(t)) throw fieldError("webhook_type",
                "Kanal türü TEAMS, TEAMS_WORKFLOW ya da SLACK olmalı", "The channel type must be TEAMS, TEAMS_WORKFLOW or SLACK");
        if (g == null || g.getWebhookUrlEnc() == null) throw fieldError("webhook_url",
                "Önce kanal adresini girin", "Enter the channel address first");
        requireTypeFitsHost(g.getWebhookHost(), t);
        return t;
    }

    /** Herhangi bir etkin grupta kanal var mı — 60 sn önbellek; okunamazsa "var" (sorgu yapılır, kanal kaçmaz). */
    public boolean anyWebhookConfigured() {
        long now = System.currentTimeMillis();
        if (anyWebhookCheckedAt != 0 && now - anyWebhookCheckedAt < ANY_WEBHOOK_TTL_MS) return anyWebhookCached;
        try {
            anyWebhookCached = groupRepo.anyActiveWebhook() > 0;
        } catch (RuntimeException e) {
            log.debug("Bildirim grubu kanal kapısı okunamadı: {}", e.toString());
            anyWebhookCached = true;
        }
        anyWebhookCheckedAt = now;
        return anyWebhookCached;
    }

    /**
     * Bir takımın alarm postası hangi gruba gidiyorsa ({@link #overrideFor} — AYNI zincir) o grubun kanalı; grup
     * uygulanmıyorsa ya da grubun kanalı yoksa null. Adres ÇÖZÜLEMEZSE {@code url} null bir kayıt döner (çağıran iz yazar). Kapı ({@link #anyWebhookConfigured}) kapalıyken
     * hiçbir sorgu yapılmaz.
     */
    public GroupWebhook webhookFor(Long teamId, Long stampedGroupId) {
        if (teamId == null || !anyWebhookConfigured()) return null;
        Override ov = overrideFor(teamId, stampedGroupId);
        if (ov == null || !ov.applies() || ov.groupId() == null) return null;
        Optional<NotificationGroup> g = groupRepo.findById(ov.groupId());
        if (g.isEmpty() || g.get().getWebhookUrlEnc() == null || g.get().getWebhookUrlEnc().isBlank()) return null;
        String url = cipher == null ? null : cipher.decrypt(g.get().getWebhookUrlEnc());
        if (url == null || url.isBlank()) {
            // Sessiz kalmaz: adres null döner, çağıran "okunamadı" satırı yazar (notification_logs)
            log.warn("Bildirim grubu {} kanal adresi çözülemedi (anahtar değişmiş olabilir) — kanala gönderilmedi", ov.groupId());
            url = null;
        }
        return new GroupWebhook(g.get().getId(), g.get().getName(), teamId, url, g.get().getWebhookType(), ov.emails(),
                g.get().getWebhookHost());
    }

    private static String nowIso() {
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now());
    }
}
