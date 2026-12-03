package com.sitemonitor.service;

import com.sitemonitor.model.LdapSettings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.naming.AuthenticationException;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.PartialResultException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.InitialLdapContext;
import javax.naming.ldap.LdapContext;
import javax.naming.ldap.StartTlsRequest;
import javax.naming.ldap.StartTlsResponse;
import javax.net.SocketFactory;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runtime LDAP / Active Directory operations driven entirely by the current
 * {@link LdapSettings} (no Spring beans wired at startup → fully reconfigurable
 * without a restart). Built on the JDK's JNDI LDAP provider, so no extra
 * dependency is required. Supports LDAPS (direct TLS), StartTLS, skip-cert
 * verification, and an optional internal-CA PEM trust bundle.
 *
 * <p>Phase 1 exposes only {@link #testConnection()} (service-account bind) and
 * {@link #queryUser(String)} (the "what does AD return for this user" inspector).
 * User authentication + provisioning land in a later phase.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LdapDirectoryService {

    private static final String CTX_FACTORY = "com.sun.jndi.ldap.LdapCtxFactory";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    /** Cap for multi-match searches (e.g. memberOf group membership). */
    private static final int MAX_MATCHES = 50;

    private final LdapSettingsService settingsService;

    /** Trust-all uyarısı için kısma penceresi — her bağlantıda değil, en fazla 10 dk'da bir loglanır. */
    private static final long TRUST_ALL_WARN_INTERVAL_MS = 600_000L;
    private final java.util.concurrent.atomic.AtomicLong lastTrustAllWarnAt =
            new java.util.concurrent.atomic.AtomicLong(0L);

    // ── Public operations ────────────────────────────────────────────────────

    /** Binds with the service account against the current settings. */
    public Map<String, Object> testConnection() {
        return testConnection(false);
    }

    /**
     * Bind testi. {@code forceVerify=true} ise KAYITLI ayar değiştirilmeden sertifika doğrulaması
     * AÇIK (yüklü CA PEM ile) denenir — admin, "sertifika doğrulamasını atla" seçeneğini kapatmadan
     * önce bağlantının gerçekten kurulacağını görebilsin diye. Yeşilse ayar güvenle kapatılabilir.
     */
    public Map<String, Object> testConnection(boolean forceVerify) {
        LdapSettings s = settingsService.getOrDefaults();
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.getHost() == null || s.getHost().isBlank()) {
            out.put("success", false);
            out.put("error", "LDAP host yapılandırılmamış");
            return out;
        }
        if (forceVerify) out.put("verified", true);
        long start = System.currentTimeMillis();
        try (LdapConn conn = open(s, forceVerify)) {   // forceVerify: kayıtlı ayar değişmeden doğrulama açık
            // A trivial read proves the bind + transport actually work.
            conn.ctx.getAttributes("", new String[]{"namingContexts"});
            out.put("success", true);
            out.put("message", "Bind başarılı (" + url(s) + ")");
            out.put("elapsed_ms", System.currentTimeMillis() - start);
        } catch (Exception e) {
            out.put("success", false);
            out.put("error", rootMessage(e));
        }
        return out;
    }

    /**
     * Searches the directory for {@code username} and returns the raw attribute
     * set of the first match plus resolved group memberships — the inspector the
     * admin uses to decide field mappings before provisioning is wired in.
     */
    public Map<String, Object> queryUser(String value, String searchAttr) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Arama değeri boş olamaz");
        }
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()) {
            throw new IllegalArgumentException("LDAP host yapılandırılmamış");
        }
        if (s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            throw new IllegalArgumentException("Base DN yapılandırılmamış");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        String filter = buildUserFilter(s, value.trim(), searchAttr);
        out.put("filter", filter);
        try (LdapConn conn = open(s)) {
            SearchControls controls = new SearchControls();
            controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
            controls.setCountLimit(MAX_MATCHES);   // memberOf/group searches can match many
            controls.setTimeLimit(READ_TIMEOUT_MS);
            controls.setReturningAttributes(null); // all attributes

            List<Map<String, Object>> matches = new ArrayList<>();
            SearchResult firstResult = null;
            Map<String, Object> firstAttrs = null;
            NamingEnumeration<SearchResult> results = conn.ctx.search(s.getBaseDn(), filter, controls);
            try {
                while (results.hasMore()) {
                    SearchResult r = results.next();
                    Map<String, Object> attrs = readAttributes(r.getAttributes());
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("dn", r.getNameInNamespace());
                    summary.put("username", firstAttr(attrs, s.getUserAttribute(), null));
                    summary.put("displayName", firstAttr(attrs, s.getDisplayAttribute(), null));
                    summary.put("email", firstAttr(attrs, s.getEmailAttribute(), null));
                    matches.add(summary);
                    if (firstResult == null) { firstResult = r; firstAttrs = attrs; }
                }
            } catch (PartialResultException | javax.naming.SizeLimitExceededException ignored) {
                // AD referral chasing / size cap — return what we collected so far.
            }

            out.put("found", !matches.isEmpty());
            out.put("count", matches.size());
            out.put("matches", matches);
            // Single hit → also include the full attribute set + resolved groups.
            if (matches.size() == 1 && firstResult != null) {
                String dn = firstResult.getNameInNamespace();
                out.put("dn", dn);
                out.put("attributes", firstAttrs);
                out.put("groups", resolveGroups(conn.ctx, s, dn, firstAttrs));
            }
            return out;
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException(rootMessage(e), e);
        }
    }

    /**
     * Kısmi (substring) kullanıcı araması — yöneticinin AD'den kullanıcı bulup çekmesi için (2026-11-11).
     * Verilen metin kullanıcı adı (sAMAccountName), görünen ad (displayName), e-posta ve cn (sicil) içinde
     * {@code *metin*} olarak aranır. Değer önce {@link #escapeFilter} ile kaçışlanır (kullanıcının yazdığı
     * {@code *} ( ) \ zararsızlaşır — LDAP filtre injection yok), sonra etrafına LİTERAL {@code *} konur.
     * Yalnız KULLANICI HESAPLARI döner ({@link #buildSearchFilter}: posta kişisi / bilgisayar hesabı / grup değil).
     * Sonuç {@code limit} ile sınırlı (≤ {@link #MAX_MATCHES}); her kayıt özet döner (dn, kullanıcı adı,
     * görünen ad, e-posta, unvan, departman). Tam özellikler/gruplar için {@link #queryUser} ya da
     * {@link #lookupUser} kullanılır. Bağlantı / okuma hatası → {@link DirectoryUnavailableException}.
     */
    public List<Map<String, Object>> searchUsers(String query, int limit) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Arama değeri boş olamaz");
        }
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()) {
            throw new IllegalArgumentException("LDAP host yapılandırılmamış");
        }
        if (s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            throw new IllegalArgumentException("Base DN yapılandırılmamış");
        }
        int cap = Math.max(1, Math.min(limit <= 0 ? 25 : limit, MAX_MATCHES));
        String userAttr = searchUserAttr(s);
        String dispAttr = (s.getDisplayAttribute() != null && !s.getDisplayAttribute().isBlank())
                ? s.getDisplayAttribute() : "displayName";
        String mailAttr = (s.getEmailAttribute() != null && !s.getEmailAttribute().isBlank())
                ? s.getEmailAttribute() : "mail";
        String filter = buildSearchFilter(s, query.trim());

        List<Map<String, Object>> out = new ArrayList<>();
        try (LdapConn conn = open(s)) {
            SearchControls controls = new SearchControls();
            controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
            controls.setCountLimit(cap);
            controls.setTimeLimit(READ_TIMEOUT_MS);
            controls.setReturningAttributes(new String[]{
                    userAttr, dispAttr, mailAttr, "cn", "title", "department"});
            NamingEnumeration<SearchResult> results = conn.ctx.search(s.getBaseDn(), filter, controls);
            try {
                while (results.hasMore() && out.size() < cap) {
                    SearchResult r = results.next();
                    Map<String, Object> a = readAttributes(r.getAttributes());
                    String username = firstAttr(a, userAttr, null);
                    // Savunma: kullanıcı adı olmayan (posta kişisi) ya da "$" ile biten (bilgisayar) kayıt listelenmez.
                    if (!isUserAccountName(username)) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("dn", r.getNameInNamespace());
                    m.put("username", username);
                    m.put("displayName", firstAttr(a, dispAttr, null));
                    m.put("email", firstAttr(a, mailAttr, null));
                    m.put("title", firstAttr(a, "title", null));
                    m.put("department", firstAttr(a, "department", null));
                    out.add(m);
                }
            } catch (PartialResultException | javax.naming.SizeLimitExceededException ignored) {
                // AD referral chasing / count cap — return what we collected so far.
            }
            return out;
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception e) {
            // Bağlantı / bind / okuma hatası "sonuç yok" DEĞİLDİR (2026-11-13 hata taraması) — çağıran 503 der.
            throw new DirectoryUnavailableException(rootMessage(e), e);
        }
    }

    /** AD'de normal kullanıcı hesabının {@code sAMAccountType} değeri (SAM_USER_OBJECT; bilgisayar 805306369, grup 268435456). */
    public static final String AD_NORMAL_USER_ACCOUNT = "805306368";

    /** Arama ve görüntülemenin kullanıcı-adı özniteliği (ayarda yoksa {@code sAMAccountName}). */
    private static String searchUserAttr(LdapSettings s) {
        return (s.getUserAttribute() != null && !s.getUserAttribute().isBlank())
                ? s.getUserAttribute() : "sAMAccountName";
    }

    /**
     * AD'DEN KULLANICI ARAMA süzgeci (2026-11-13 hata taraması — saf, birim testi). Yalnız bu uçta kullanılır; GİRİŞ /
     * provizyon süzgeçlerine ({@link #buildUserFilter}) dokunmaz.
     *
     * <p>Arama, ayarın temel süzgecinin ({@code (objectclass=person)}) yanında KENDİ sabit kullanıcı koşulunu taşır:
     * kullanıcı-adı özniteliği var ({@code (sAMAccountName=*)} — AD posta kişisinde yoktur) ve AD'de
     * {@code (sAMAccountType=805306368)} (normal kullanıcı hesabı — bilgisayar {@code PC01$} ve grup dışlanır). AD
     * koşulu yalnız kullanıcı özniteliği {@code sAMAccountName} iken eklenir (AD olmayan dizinde bu öznitelik yoktur;
     * süzgeç hiçbir şey döndürmezdi). Temel süzgeç bir {@code {{username}}} şablonuysa düşer — sabit koşul yine uygulanır.
     */
    String buildSearchFilter(LdapSettings s, String query) {  // package-private: birim testi
        String q = escapeFilter(query);
        String userAttr = searchUserAttr(s);
        String dispAttr = (s.getDisplayAttribute() != null && !s.getDisplayAttribute().isBlank())
                ? s.getDisplayAttribute() : "displayName";
        String mailAttr = (s.getEmailAttribute() != null && !s.getEmailAttribute().isBlank())
                ? s.getEmailAttribute() : "mail";
        String or = "(|(" + userAttr + "=*" + q + "*)(" + dispAttr + "=*" + q + "*)"
                + "(" + mailAttr + "=*" + q + "*)(cn=*" + q + "*))";
        String userClause = "(" + userAttr + "=*)"
                + ("sAMAccountName".equalsIgnoreCase(userAttr) ? "(sAMAccountType=" + AD_NORMAL_USER_ACCOUNT + ")" : "");
        String base = s.getUserSearchFilter();
        String plainBase = (base != null && !base.isBlank() && !base.contains("{{username}}")) ? base : "";
        return "(&" + plainBase + userClause + or + ")";
    }

    /** Kullanıcı hesabı adı mı: boş değil ve {@code $} ile bitmiyor (AD bilgisayar hesapları {@code PC01$}). */
    public static boolean isUserAccountName(String username) {
        return username != null && !username.isBlank() && !username.strip().endsWith("$");
    }

    /**
     * AD kaydı bir NORMAL kullanıcı hesabı mı (AD'den çekme savunması, 2026-11-13). Ad {@code $} ile bitmemeli;
     * {@code sAMAccountType} varsa {@value #AD_NORMAL_USER_ACCOUNT} olmalı; {@code objectClass} bilgisayar / kişi
     * (contact) / grup içermemeli. Öznitelik yoksa (AD olmayan dizin) yalnız ad kuralı uygulanır.
     */
    public static boolean isUserAccount(Map<String, Object> attrs, String username) {
        if (!isUserAccountName(username)) return false;
        String type = firstAttr(attrs, "sAMAccountType", null);
        if (type != null && !AD_NORMAL_USER_ACCOUNT.equals(type.trim())) return false;
        if (attrs != null) {
            for (Map.Entry<String, Object> e : attrs.entrySet()) {
                if (!"objectClass".equalsIgnoreCase(e.getKey())) continue;
                List<?> values = e.getValue() instanceof List<?> l ? l : List.of(String.valueOf(e.getValue()));
                for (Object v : values) {
                    String c = String.valueOf(v).trim();
                    if (c.equalsIgnoreCase("computer") || c.equalsIgnoreCase("contact") || c.equalsIgnoreCase("group")) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Dizine ulaşılamadı / okunamadı (bağlantı, bind, zaman aşımı, yapılandırma eksik) — "kayıt yok"tan AYRI (2026-11-13). */
    public static class DirectoryUnavailableException extends RuntimeException {
        public DirectoryUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Identity returned by a successful {@link #authenticate}. */
    /** Authenticated identity + the full AD attribute map (incl. memberOf) for provisioning. */
    public record LdapUser(String username, String dn, Map<String, Object> attributes) {}

    /**
     * Verifies AD credentials: finds the user with the service account, then binds
     * as that user's DN with the supplied password. Returns the user's directory
     * identity on success, {@link Optional#empty()} on wrong password / user-not-found.
     * Throws {@link IllegalStateException} on configuration / connectivity errors.
     */
    public Optional<LdapUser> authenticate(String username, String rawPassword) {
        if (username == null || username.isBlank() || rawPassword == null || rawPassword.isEmpty()) {
            return Optional.empty();
        }
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()
                || s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            throw new IllegalStateException("LDAP yapılandırması eksik (host/base DN)");
        }

        String userDn;
        Map<String, Object> attrs;
        String filter = buildUserFilter(s, username.trim(), null);
        try (LdapConn conn = open(s)) {
            SearchResult first = loginEntry(conn, s, filter, READ_TIMEOUT_MS, null);
            if (first == null) return Optional.empty(); // not in directory
            userDn = first.getNameInNamespace();
            attrs = readAttributes(first.getAttributes());
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException(rootMessage(e), e);
        }

        if (!bindAs(s, userDn, rawPassword)) {
            return Optional.empty(); // wrong password
        }
        String sam = firstAttr(attrs, s.getUserAttribute(), username.trim());
        return Optional.of(new LdapUser(sam, userDn, attrs));
    }

    /**
     * Service-account lookup of a single directory entry by an attribute
     * (e.g. {@code cn=<sicil>}). Returns the entry's attributes (with its DN under
     * key {@code "_dn"}), or empty if not found / on error.
     *
     * <p><b>TEK kayıt şartı (2026-09-26).</b> Eskiden ilk eşleşme dönüyordu: AD'de aynı {@code cn} farklı
     * OU'larda iki kez bulunabilir (ör. eski/pasif hesap), ve müdür provizyonu sırası belirsiz ilk kaydı —
     * belki eski hesabın gruplarıyla — uygulamaya yazıyordu. Birden çok eşleşmede boş döner ve uyarı loglanır.
     */
    public Optional<Map<String, Object>> findOne(String attr, String value) {
        if (value == null || value.isBlank()) return Optional.empty();
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()
                || s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            return Optional.empty();
        }
        return searchUnique(s, buildUserFilter(s, value.trim(), attr), attr + "=" + value);
    }

    /**
     * Yapılandırılmış GİRİŞ filtresiyle (kullanıcı adı) tek kaydı bulur — parola doğrulamadan. Yönetici
     * "AD ile karşılaştır / yeniden eşitle" eylemi bunu kullanır: kullanıcının giriş anında göreceği kaydın
     * aynısı. Birden çok eşleşme ya da hata → boş.
     */
    public Optional<Map<String, Object>> findUser(String username) {
        if (username == null || username.isBlank()) return Optional.empty();
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()
                || s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            return Optional.empty();
        }
        return searchUnique(s, buildUserFilter(s, username.trim(), null), "user=" + username);
    }

    /**
     * {@link #findUser} ile AYNI arama (giriş filtresi, tek kayıt şartı) — yalnız AD'den kullanıcı ekleme uçları için
     * (2026-11-13 hata taraması): bulunamadı / belirsiz → boş, ama bağlantı / bind / okuma hatası ve eksik yapılandırma
     * {@link DirectoryUnavailableException} fırlatır. {@link #findUser} her hatayı yutup boş dönüyordu; AD erişilemezken
     * ekran "AD'de bu kullanıcı bulunamadı" diyordu. Giriş / eşitleme yolları {@link #findUser}'ı kullanmaya devam eder.
     */
    public Optional<Map<String, Object>> lookupUser(String username) {
        if (username == null || username.isBlank()) return Optional.empty();
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()
                || s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            throw new DirectoryUnavailableException("LDAP host / base DN yapılandırılmamış", null);
        }
        String what = "user=" + username;
        try {
            return searchUniqueOrThrow(s, buildUserFilter(s, username.trim(), null), what);
        } catch (Exception e) {
            throw new DirectoryUnavailableException(rootMessage(e), e);
        }
    }

    /**
     * AD hesap durumu aramasının varlık sonucu (H paketi B4). Belirsizlik yok (bağımsız inceleme, 2026-11-26): parola girişi
     * aynı aramanın İLK kaydıyla doğrular ({@link #loginEntry}); hesap durumu da o kaydın durumudur.
     */
    public enum AccountPresence { FOUND, NOT_FOUND }

    /** AD hesap durumu: varlık + ham {@code userAccountControl} değeri (AD dışı dizinde {@code null}). */
    public record AccountLookup(AccountPresence presence, String userAccountControl) {
        /** {@code userAccountControl} içinde ACCOUNTDISABLE (0x2) biti var mı; değer yok / okunamaz → {@code false}. */
        public boolean disabled() {
            return accountDisabled(userAccountControl);
        }
    }

    /** AD {@code userAccountControl} ACCOUNTDISABLE biti. */
    static final long UAC_ACCOUNTDISABLE = 0x2L;
    /** Hesap durumu araması sunucu süre sınırı (ms) — çağıran ayrıca kendi bekleme sınırını uygular. */
    static final int ACCOUNT_STATE_TIME_LIMIT_MS = 4000;

    /** Ondalık {@code userAccountControl} değerinde ACCOUNTDISABLE biti; boş / sayı değil → {@code false} (bilinmiyor ≠ devre dışı). */
    public static boolean accountDisabled(String userAccountControl) {
        if (userAccountControl == null) return false;
        String t = userAccountControl.strip();
        if (t.isEmpty() || t.length() > 20) return false;
        try {
            return (Long.parseLong(t) & UAC_ACCOUNTDISABLE) != 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * SALT OKUNUR hesap durumu araması (H paketi B4, 2026-11-26): beni-hatırla / kodla girişte AD hesabının hâlâ var ve etkin
     * olduğunu sormak için. Parola girişinin ({@link #authenticate}) AYNI aramasını yapar ({@link #loginEntry}: giriş filtresi,
     * alt ağaç, İLK kayıt — bağımsız inceleme aynı gün: eskiden 2+ kayıt "belirsiz" sayılıyordu; parola girişi çalışan hesap 24 sa
     * sonra beni-hatırla / kodla girişte reddediliyordu), YALNIZ {@code userAccountControl} okunur; kayıt yok → {@code NOT_FOUND}.
     * Bağlantı / bind / okuma hatası ve eksik yapılandırma {@link DirectoryUnavailableException} fırlatır ("bilinmiyor" — "yok"
     * değil). Hiçbir şey yazmaz.
     */
    public AccountLookup lookupAccountState(String username) {
        if (username == null || username.isBlank()) return new AccountLookup(AccountPresence.NOT_FOUND, null);
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()
                || s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            throw new DirectoryUnavailableException("LDAP host / base DN yapılandırılmamış", null);
        }
        try (LdapConn conn = open(s)) {
            return accountLookupOf(loginEntry(conn, s, buildUserFilter(s, username.trim(), null),
                    ACCOUNT_STATE_TIME_LIMIT_MS, new String[] {"userAccountControl"}));
        } catch (DirectoryUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new DirectoryUnavailableException(rootMessage(e), e);
        }
    }

    /** Gece AD hesap eşitlemesi (Y2, 2026-12-03) için okunan nitelikler: durum + son kullanma + fark raporu alanları. */
    static final String[] SYNC_ATTRS = {"userAccountControl", "accountExpires", "displayName", "mail", "mobile", "title",
            "department"};

    /**
     * Bir kişinin AD kaydı (Y2): varlık, ham {@code userAccountControl}, ham {@code accountExpires} (AD Integer8) ve fark
     * raporu alanları ({@code displayName}, {@code mail}, {@code mobile}, {@code title}, {@code department} — ilk değer, metin).
     */
    public record SyncEntry(AccountPresence presence, String userAccountControl, String accountExpires, Map<String, String> fields) {
        public boolean disabled() {
            return accountDisabled(userAccountControl);
        }
    }

    /**
     * Bir tur boyunca açık TEK dizin bağlantısı (Y2 gece eşitlemesi). Her {@link #lookup} parola girişinin AYNI aramasıdır
     * ({@link #loginEntry}: giriş filtresi, alt ağaç, İLK kayıt) — eşitleme, kişinin parolayla gireceği kaydın durumunu okur.
     * Okuma hatası {@link DirectoryUnavailableException} fırlatır ("bilinmiyor" — "yok" değil); hiçbir şey yazmaz.
     */
    public interface AccountSession extends AutoCloseable {
        SyncEntry lookup(String username);

        /** Bağlama (bind) hesabının parola son kullanma anı (AD {@code msDS-UserPasswordExpiryTimeComputed}); okunamaz / süresiz → null. */
        java.time.Instant bindPasswordExpiresAt();

        @Override
        void close();
    }

    /** Eşitleme oturumu açar; yapılandırma eksik / bağlantı kurulamadı → {@link DirectoryUnavailableException}. */
    public AccountSession openAccountSession() {
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()
                || s.getBaseDn() == null || s.getBaseDn().isBlank()) {
            throw new DirectoryUnavailableException("LDAP host / base DN yapılandırılmamış", null);
        }
        final LdapConn conn;
        try {
            conn = open(s);
        } catch (Exception e) {
            throw new DirectoryUnavailableException(rootMessage(e), e);
        }
        return new AccountSession() {
            @Override
            public SyncEntry lookup(String username) {
                if (username == null || username.isBlank()) return new SyncEntry(AccountPresence.NOT_FOUND, null, null, Map.of());
                try {
                    return syncEntryOf(loginEntry(conn, s, buildUserFilter(s, username.trim(), null),
                            ACCOUNT_STATE_TIME_LIMIT_MS, SYNC_ATTRS));
                } catch (Exception e) {
                    throw new DirectoryUnavailableException(rootMessage(e), e);
                }
            }

            @Override
            public java.time.Instant bindPasswordExpiresAt() {
                String dn = s.getBindDn();
                if (dn == null || dn.isBlank() || dn.indexOf('=') < 0) return null;   // UPN / anonim bağlama: DN değil
                try {
                    Attributes a = conn.ctx.getAttributes(dn, new String[] {"msDS-UserPasswordExpiryTimeComputed"});
                    Attribute at = a == null ? null : a.get("msDS-UserPasswordExpiryTimeComputed");
                    Object v = at == null ? null : at.get();
                    return v == null ? null : adFileTime(String.valueOf(v));
                } catch (Exception e) {
                    return null;
                }
            }

            @Override
            public void close() {
                try {
                    conn.close();
                } catch (Exception ignored) {
                    // kapanış hatası eşitleme sonucunu değiştirmez
                }
            }
        };
    }

    /** Arama kaydından eşitleme kaydı (saf; birim testi için ayrı): kayıt yok → {@code NOT_FOUND}. */
    static SyncEntry syncEntryOf(SearchResult entry) throws NamingException {
        if (entry == null) return new SyncEntry(AccountPresence.NOT_FOUND, null, null, Map.of());
        Attributes attrs = entry.getAttributes();
        Map<String, String> fields = new LinkedHashMap<>();
        String uac = null;
        String exp = null;
        if (attrs != null) {
            for (String id : SYNC_ATTRS) {
                Attribute a = attrs.get(id);
                Object v = a == null || a.size() == 0 ? null : a.get();
                if (v == null || v instanceof byte[]) continue;
                String txt = String.valueOf(v);
                if (txt.length() > 512) txt = txt.substring(0, 512);
                switch (id) {
                    case "userAccountControl" -> uac = txt;
                    case "accountExpires" -> exp = txt;
                    default -> fields.put(id, txt);
                }
            }
        }
        return new SyncEntry(AccountPresence.FOUND, uac, exp, fields);
    }

    /**
     * AD Integer8 zaman değeri (1601-01-01'den bu yana 100 ns) → an; 0, {@code Long.MAX_VALUE} (süresiz), sayı değil, sınır
     * dışı → {@code null}.
     */
    public static java.time.Instant adFileTime(String raw) {
        if (raw == null) return null;
        String t = raw.strip();
        if (t.isEmpty() || t.length() > 20) return null;
        long v;
        try {
            v = Long.parseLong(t);
        } catch (NumberFormatException e) {
            return null;
        }
        if (v <= 0 || v == Long.MAX_VALUE) return null;
        long epochOffset100ns = 116_444_736_000_000_000L;   // 1601 → 1970
        long since1970 = v - epochOffset100ns;
        long seconds = Math.floorDiv(since1970, 10_000_000L);
        long nanos = Math.floorMod(since1970, 10_000_000L) * 100L;
        if (seconds > 253_402_300_799L) return null;        // 9999-12-31 sonrası: pratikte süresiz
        return java.time.Instant.ofEpochSecond(seconds, nanos);
    }

    /**
     * Giriş kaydı araması — parola girişi ve hesap durumu için TEK kural: giriş filtresi, alt ağaç, en çok 2 kayıt istenir,
     * İLK kayıt kullanılır ({@link #firstResult}). {@code attrs} = döndürülecek öznitelikler ({@code null} = hepsi).
     */
    private SearchResult loginEntry(LdapConn conn, LdapSettings s, String filter, int timeLimitMs, String[] attrs)
            throws NamingException {
        SearchControls controls = new SearchControls();
        controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
        controls.setCountLimit(2);
        controls.setTimeLimit(timeLimitMs);
        controls.setReturningAttributes(attrs);
        return firstResult(conn.ctx.search(s.getBaseDn(), filter, controls));
    }

    /** Giriş kaydından hesap durumu (saf; birim testi için ayrı): kayıt yok → {@code NOT_FOUND}. */
    static AccountLookup accountLookupOf(SearchResult entry) throws NamingException {
        if (entry == null) return new AccountLookup(AccountPresence.NOT_FOUND, null);
        javax.naming.directory.Attribute uac = entry.getAttributes() == null
                ? null : entry.getAttributes().get("userAccountControl");
        Object v = uac == null ? null : uac.get();
        return new AccountLookup(AccountPresence.FOUND, v == null ? null : String.valueOf(v));
    }

    private Optional<Map<String, Object>> searchUnique(LdapSettings s, String filter, String what) {
        try {
            return searchUniqueOrThrow(s, filter, what);
        } catch (Exception e) {
            log.debug("LDAP lookup {} failed: {}", what, rootMessage(e));
            return Optional.empty();
        }
    }

    /** Tek kayıt araması: 0 / 2+ eşleşme → boş; bağlantı / okuma hatası → istisna (çağıran karar verir). */
    private Optional<Map<String, Object>> searchUniqueOrThrow(LdapSettings s, String filter, String what) throws Exception {
        try (LdapConn conn = open(s)) {
            SearchControls c = new SearchControls();
            c.setSearchScope(SearchControls.SUBTREE_SCOPE);
            c.setCountLimit(2);
            c.setTimeLimit(READ_TIMEOUT_MS);
            c.setReturningAttributes(null);
            List<SearchResult> hits = new ArrayList<>();
            NamingEnumeration<SearchResult> results = conn.ctx.search(s.getBaseDn(), filter, c);
            try {
                while (results.hasMore() && hits.size() < 2) hits.add(results.next());
            } catch (javax.naming.SizeLimitExceededException tooMany) {
                if (hits.size() < 2) hits.add(null);    // sınır aşıldı → en az iki kayıt var
            } catch (PartialResultException ignored) {
                // AD referral — toplananla yetin.
            }
            if (!uniqueHit(hits)) {
                if (hits.size() > 1) log.warn("LDAP araması belirsiz ({}): birden çok kayıt eşleşti — hiçbiri kullanılmadı", what);
                return Optional.empty();
            }
            SearchResult first = hits.get(0);
            Map<String, Object> a = readAttributes(first.getAttributes());
            a.put("_dn", first.getNameInNamespace());
            return Optional.of(a);
        }
    }

    /** Tam olarak BİR eşleşme mi (0 → yok, 2+ → belirsiz). Birim testi için ayrı. */
    static boolean uniqueHit(List<?> hits) {
        return hits != null && hits.size() == 1 && hits.get(0) != null;
    }

    /** Rol eşlemesi önizlemesi: bir kuralın (DN ya da CN) çözüldüğü grup DN'leri ve DOĞRUDAN üyelerinin kullanıcı adları. */
    public record GroupMembers(String spec, List<String> groupDns, java.util.Set<String> usernames, boolean truncated) {}

    /** Bir kuralda en çok kaç üye okunur (sayfa başına 500, en çok 20 sayfa) ve CN ile en çok kaç grup çözülür. */
    public static final int MEMBER_CAP = 10_000;
    static final int MEMBER_PAGE = 500;
    static final int GROUP_CAP = 20;

    /**
     * Grup kurallarının DOĞRUDAN üyeleri (2026-10-11, LDAP rol eşlemesi önizlemesi). Kural {@code =} ve virgül içeriyorsa tam DN,
     * değilse grup adı (CN) — {@code (&(objectClass=group)(cn=…))} ile en çok {@value #GROUP_CAP} grup DN'ine çözülür.
     * Üyeler {@code (memberOf=<dn>)} aramasıyla, sayfalı (AD'nin 1000 satır sınırı) ve {@value #MEMBER_CAP} tavanıyla
     * okunur; tavan aşılırsa {@code truncated}. Girişte kullanılan {@code memberOf} da doğrudan üyelik olduğu için iki
     * yol aynı sonucu verir. Hizmet hesabıyla, salt okuma.
     *
     * @throws IllegalArgumentException LDAP yapılandırılmamışsa
     * @throws IllegalStateException    dizine ulaşılamazsa (kök neden metniyle)
     */
    public List<GroupMembers> membersOfGroups(List<String> specs) {
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()) throw new IllegalArgumentException("LDAP host yapılandırılmamış");
        if (s.getBaseDn() == null || s.getBaseDn().isBlank()) throw new IllegalArgumentException("Base DN yapılandırılmamış");
        List<GroupMembers> out = new ArrayList<>();
        if (specs == null || specs.isEmpty()) return out;
        try (LdapConn conn = open(s)) {
            return membersOn(conn.ctx, s, specs);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException(rootMessage(e), e);
        }
    }

    /** {@link #membersOfGroups} gövdesi, açık bir bağlam üzerinde (test dikişi: bağlam taklit edilebilir). */
    List<GroupMembers> membersOn(LdapContext ctx, LdapSettings s, List<String> specs) throws Exception {
        List<GroupMembers> out = new ArrayList<>();
        String userAttr = (s.getUserAttribute() != null && !s.getUserAttribute().isBlank()) ? s.getUserAttribute() : "sAMAccountName";
        // CN kuralı TÜM dizinde aranır (2026-10-12): girişte eşleme kullanıcının memberOf DN'lerinin CN'ine bakar, grubun nerede
        // durduğuna değil. Grup arama tabanıyla sınırlamak, taban dışındaki bir grubun üyelerini önizlemede "değişmez" gösterip
        // anahtar açılınca rollerini değiştirirdi. Base DN çoğu kurulumda KULLANICI arama tabanıdır (OU=Users,DC=…) — kök onun
        // DC= son eki (adlandırma bağlamı); DC bileşeni yoksa base DN'in kendisi.
        String groupBase = namingContextOf(s.getBaseDn());
        for (String spec : specs) {
            if (spec == null || spec.isBlank()) { out.add(new GroupMembers(spec, List.of(), java.util.Set.of(), false)); continue; }
            String trimmed = spec.trim();
            List<String> dns = new ArrayList<>();
            if (com.sitemonitor.service.ldap.LdapRoleMapping.isDnSpec(trimmed)) {
                dns.add(trimmed);
            } else {
                String cn = trimmed.regionMatches(true, 0, "CN=", 0, 3) ? trimmed.substring(3) : trimmed;
                SearchControls gc = new SearchControls();
                gc.setSearchScope(SearchControls.SUBTREE_SCOPE);
                gc.setCountLimit(GROUP_CAP);
                gc.setTimeLimit(READ_TIMEOUT_MS);
                gc.setReturningAttributes(new String[]{"distinguishedName"});
                NamingEnumeration<SearchResult> gr = ctx.search(groupBase,
                        "(&(objectClass=group)(cn=" + escapeFilter(cn.trim()) + "))", gc);
                try {
                    while (gr.hasMore() && dns.size() < GROUP_CAP) dns.add(gr.next().getNameInNamespace());
                } catch (PartialResultException | javax.naming.SizeLimitExceededException ignored) {
                    // referans / tavan — bulunanlarla devam
                }
            }
            java.util.Set<String> users = new java.util.LinkedHashSet<>();
            boolean truncated = false;
            for (String dn : dns) {
                truncated |= collectMembers(ctx, s.getBaseDn(), dn, userAttr, users);
                if (users.size() >= MEMBER_CAP) { truncated = true; break; }
            }
            out.add(new GroupMembers(trimmed, dns, users, truncated));
        }
        return out;
    }

    /** DN'in DC= son eki ("OU=Users,DC=ornek,DC=local" → "DC=ornek,DC=local"); DC bileşeni yoksa DN'in kendisi. */
    static String namingContextOf(String dn) {
        if (dn == null) return null;
        String[] parts = dn.split(",");
        int first = -1;
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].trim().regionMatches(true, 0, "DC=", 0, 3)) { first = i; break; }
        }
        if (first < 0) return dn.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = first; i < parts.length; i++) {
            if (sb.length() > 0) sb.append(',');
            sb.append(parts[i].trim());
        }
        return sb.toString();
    }

    /** {@code (memberOf=dn)} — sayfalı; tavan ya da sayfa sınırı aşılırsa true. Kullanıcı adları BÜYÜK harfe çevrilir. */
    private boolean collectMembers(LdapContext ctx, String base, String groupDn, String userAttr, java.util.Set<String> users)
            throws Exception {
        SearchControls c = new SearchControls();
        c.setSearchScope(SearchControls.SUBTREE_SCOPE);
        c.setTimeLimit(READ_TIMEOUT_MS);
        c.setReturningAttributes(new String[]{userAttr});
        String filter = "(memberOf=" + escapeFilter(groupDn) + ")";
        byte[] cookie = null;
        int pages = 0;
        try {
            do {
                ctx.setRequestControls(new javax.naming.ldap.Control[]{
                        new javax.naming.ldap.PagedResultsControl(MEMBER_PAGE, cookie, javax.naming.ldap.Control.NONCRITICAL)});
                NamingEnumeration<SearchResult> r = ctx.search(base, filter, c);
                try {
                    while (r.hasMore()) {
                        SearchResult sr = r.next();
                        Attribute a = sr.getAttributes() != null ? sr.getAttributes().get(userAttr) : null;
                        Object v = (a != null && a.size() > 0) ? a.get() : null;
                        if (v != null && !v.toString().isBlank()) users.add(v.toString().trim().toUpperCase(java.util.Locale.ROOT));
                        if (users.size() >= MEMBER_CAP) return true;
                    }
                } catch (PartialResultException ignored) {
                    // AD referansı — bu sayfada bulunanlarla devam
                }
                cookie = null;
                javax.naming.ldap.Control[] resp = ctx.getResponseControls();
                if (resp != null) {
                    for (javax.naming.ldap.Control rc : resp) {
                        if (rc instanceof javax.naming.ldap.PagedResultsResponseControl prc) cookie = prc.getCookie();
                    }
                }
                if (++pages >= MEMBER_CAP / MEMBER_PAGE && cookie != null && cookie.length > 0) return true;
            } while (cookie != null && cookie.length > 0);
            return false;
        } catch (javax.naming.SizeLimitExceededException e) {
            return true;   // sunucu sayfalamayı desteklemiyorsa tavan
        } finally {
            try { ctx.setRequestControls(null); } catch (Exception ignored) { /* bağlantı kapanıyor */ }
        }
    }

    /** Reads the {@code mail} attribute of a group entry by its full DN (service account). */
    public Optional<String> groupMail(String groupDn) {
        if (groupDn == null || groupDn.isBlank()) return Optional.empty();
        LdapSettings s = settingsService.getOrDefaults();
        if (s.getHost() == null || s.getHost().isBlank()) return Optional.empty();
        try (LdapConn conn = open(s)) {
            Attributes a = conn.ctx.getAttributes(groupDn, new String[]{"mail"});
            Attribute m = (a != null) ? a.get("mail") : null;
            if (m != null && m.size() > 0 && m.get() != null) {
                return Optional.of(m.get().toString());
            }
        } catch (Exception e) {
            log.debug("groupMail {} failed: {}", groupDn, rootMessage(e));
        }
        return Optional.empty();
    }

    /** Binds as a specific user DN to verify their password. true=ok, false=bad credentials. */
    private boolean bindAs(LdapSettings s, String userDn, String password) {
        boolean startTls = Boolean.TRUE.equals(s.getStartTls());
        boolean ldaps = Boolean.TRUE.equals(s.getUseLdaps()) && !startTls;
        boolean skipVerify = effectiveSkipVerify(s, false);
        boolean customTls = ldaps && needsCustomTls(s, skipVerify);

        Hashtable<String, Object> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, CTX_FACTORY);
        env.put(Context.PROVIDER_URL, url(s));
        env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(CONNECT_TIMEOUT_MS));
        env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(READ_TIMEOUT_MS));

        DirContext ctx = null;
        StartTlsResponse tls = null;
        try {
            if (ldaps) {
                env.put(Context.SECURITY_PROTOCOL, "ssl");
                if (customTls) {
                    ConfigurableSslSocketFactory.set(buildSslSocketFactory(s, skipVerify));
                    env.put("java.naming.ldap.factory.socket", ConfigurableSslSocketFactory.class.getName());
                }
            }
            if (startTls) {
                LdapContext lc = new InitialLdapContext(env, null);
                tls = (StartTlsResponse) lc.extendedOperation(new StartTlsRequest());
                if (skipVerify) {
                    tls.setHostnameVerifier(ACCEPT_ALL_HOSTS);
                    tls.negotiate(buildSslSocketFactory(s, true));
                } else if (s.getCaCertPem() != null && !s.getCaCertPem().isBlank()) {
                    tls.negotiate(buildSslSocketFactory(s, false));
                } else {
                    tls.negotiate();
                }
                lc.addToEnvironment(Context.SECURITY_AUTHENTICATION, "simple");
                lc.addToEnvironment(Context.SECURITY_PRINCIPAL, userDn);
                lc.addToEnvironment(Context.SECURITY_CREDENTIALS, password);
                lc.reconnect(null); // throws AuthenticationException on bad creds
                ctx = lc;
            } else {
                env.put(Context.SECURITY_AUTHENTICATION, "simple");
                env.put(Context.SECURITY_PRINCIPAL, userDn);
                env.put(Context.SECURITY_CREDENTIALS, password);
                ctx = new InitialDirContext(env);
            }
            return true;
        } catch (AuthenticationException ae) {
            return false;
        } catch (Exception e) {
            throw new IllegalStateException(rootMessage(e), e);
        } finally {
            if (tls != null) try { tls.close(); } catch (Exception ignored) {}
            if (ctx != null) try { ctx.close(); } catch (Exception ignored) {}
            if (customTls) ConfigurableSslSocketFactory.clear();
        }
    }

    /** Case-insensitive single-value attribute read from a {@link #readAttributes} map. */
    static String firstAttr(Map<String, Object> attrs, String name, String fallback) {  // package-private: birim testi
        if (attrs == null || name == null) return fallback;
        for (Map.Entry<String, Object> e : attrs.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                Object v = e.getValue();
                String val = (v instanceof List<?> list && !list.isEmpty())
                        ? String.valueOf(list.get(0)) : String.valueOf(v);
                if (val != null && !val.isBlank() && !"null".equals(val)) return val;
            }
        }
        return fallback;
    }

    // ── Connection handling ──────────────────────────────────────────────────

    private LdapConn open(LdapSettings s) throws Exception {
        return open(s, false);
    }

    /** {@code forceVerify=true}: kayıtlı "doğrulamayı atla" ayarı GEÇİCİ olarak yok sayılır (yalnız test yolu). */
    private LdapConn open(LdapSettings s, boolean forceVerify) throws Exception {
        boolean startTls = Boolean.TRUE.equals(s.getStartTls());
        boolean ldaps = Boolean.TRUE.equals(s.getUseLdaps()) && !startTls;
        boolean skipVerify = effectiveSkipVerify(s, forceVerify);

        Hashtable<String, Object> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, CTX_FACTORY);
        env.put(Context.PROVIDER_URL, url(s));
        env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(CONNECT_TIMEOUT_MS));
        env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(READ_TIMEOUT_MS));

        boolean customTls = ldaps && needsCustomTls(s, skipVerify);
        try {
            if (ldaps) {
                env.put(Context.SECURITY_PROTOCOL, "ssl");
                if (customTls) {
                    ConfigurableSslSocketFactory.set(buildSslSocketFactory(s, skipVerify));
                    env.put("java.naming.ldap.factory.socket", ConfigurableSslSocketFactory.class.getName());
                }
            }

            if (startTls) {
                // StartTLS: connect anonymously in the clear, negotiate TLS, then bind.
                LdapContext ctx = new InitialLdapContext(env, null);
                StartTlsResponse tls = null;
                try {
                    tls = (StartTlsResponse) ctx.extendedOperation(new StartTlsRequest());
                    if (skipVerify) {
                        tls.setHostnameVerifier(ACCEPT_ALL_HOSTS);
                        tls.negotiate(buildSslSocketFactory(s, true));
                    } else if (s.getCaCertPem() != null && !s.getCaCertPem().isBlank()) {
                        tls.negotiate(buildSslSocketFactory(s, false));
                    } else {
                        tls.negotiate();
                    }
                    applyBind(ctx, s);
                    ctx.reconnect(null);
                    return new LdapConn(ctx, tls, false);
                } catch (Exception inner) {
                    // negotiate/bind/reconnect başarısızsa yarı-açık ctx+tls sızmasın:
                    // LdapConn dönmediği için çağırandaki try-with-resources close() çalışmaz.
                    try { if (tls != null) tls.close(); } catch (Exception ignored) {}
                    try { ctx.close(); } catch (Exception ignored) {}
                    throw inner;
                }
            }

            applyBindEnv(env, s);
            LdapContext ctx = new InitialLdapContext(env, null);
            return new LdapConn(ctx, null, customTls);
        } catch (Exception e) {
            // Bağlantı/bind kurulamazsa LdapConn dönmez → çağırandaki try-with-resources
            // close()'u çağrılamaz → ThreadLocal SSL factory havuzdaki thread'de sızar.
            // Hata yolunda da temizle (yalnız customTls set ettiyse).
            if (customTls) ConfigurableSslSocketFactory.clear();
            throw e;
        }
    }

    private void applyBindEnv(Hashtable<String, Object> env, LdapSettings s) {
        if (s.getBindDn() != null && !s.getBindDn().isBlank()) {
            env.put(Context.SECURITY_AUTHENTICATION, "simple");
            env.put(Context.SECURITY_PRINCIPAL, s.getBindDn());
            String pw = settingsService.decryptedBindPassword();
            env.put(Context.SECURITY_CREDENTIALS, pw != null ? pw : "");
        } else {
            env.put(Context.SECURITY_AUTHENTICATION, "none");
        }
    }

    private void applyBind(LdapContext ctx, LdapSettings s) throws NamingException {
        if (s.getBindDn() != null && !s.getBindDn().isBlank()) {
            ctx.addToEnvironment(Context.SECURITY_AUTHENTICATION, "simple");
            ctx.addToEnvironment(Context.SECURITY_PRINCIPAL, s.getBindDn());
            String pw = settingsService.decryptedBindPassword();
            ctx.addToEnvironment(Context.SECURITY_CREDENTIALS, pw != null ? pw : "");
        } else {
            ctx.addToEnvironment(Context.SECURITY_AUTHENTICATION, "none");
        }
    }

    static boolean needsCustomTls(LdapSettings s, boolean skipVerify) {   // package-private: test görsün
        return skipVerify || (s.getCaCertPem() != null && !s.getCaCertPem().isBlank());
    }

    /**
     * Geçerli "doğrulamayı atla" değeri + UYARI. Atlama açıkken sertifika zinciri ve hostname HİÇ
     * doğrulanmaz; bind parolası ve tüm kullanıcı parolaları bu kanaldan geçtiği için LDAPS yalnız
     * şifreleme sağlar, kimlik doğrulama sağlamaz (aktif MITM mümkün). CA PEM yüklüyse de kullanılmaz.
     * {@code forceVerify} test yolundan gelir: kayıtlı ayarı değiştirmeden doğrulamalı deneme yapılır.
     */
    boolean effectiveSkipVerify(LdapSettings s, boolean forceVerify) {   // package-private: test görsün
        boolean skip = !forceVerify && Boolean.TRUE.equals(s.getSkipCertVerification());
        if (skip) warnTrustAllThrottled(s);
        return skip;
    }

    private void warnTrustAllThrottled(LdapSettings s) {
        long now = System.currentTimeMillis();
        long last = lastTrustAllWarnAt.get();
        if (now - last < TRUST_ALL_WARN_INTERVAL_MS || !lastTrustAllWarnAt.compareAndSet(last, now)) return;
        boolean pemLoaded = s.getCaCertPem() != null && !s.getCaCertPem().isBlank();
        log.warn("LDAP sertifika doğrulaması KAPALI (skip_cert_verification=true) — bind ve kullanıcı "
                + "parolaları doğrulanmamış TLS üzerinden geçiyor{}. Yönetim → LDAP ekranından "
                + "\"CA ile doğrulayarak test et\" yeşil dönüyorsa bu ayarı kapatın.",
                pemLoaded ? "; yüklü CA sertifikası KULLANILMIYOR" : "");
    }

    private SSLSocketFactory buildSslSocketFactory(LdapSettings s, boolean skipVerify) throws Exception {
        if (skipVerify) {
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{TRUST_ALL}, new SecureRandom());
            return sc.getSocketFactory();
        }
        if (s.getCaCertPem() != null && !s.getCaCertPem().isBlank()) {
            return socketFactoryFromPem(s.getCaCertPem());
        }
        return (SSLSocketFactory) SSLSocketFactory.getDefault();
    }

    private SSLSocketFactory socketFactoryFromPem(String pem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certs =
                cf.generateCertificates(new ByteArrayInputStream(pem.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        for (Certificate c : certs) {
            ks.setCertificateEntry("ca-" + (i++), c);
        }
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory
                .getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, tmf.getTrustManagers(), new SecureRandom());
        return sc.getSocketFactory();
    }

    // ── Search helpers ─────────────────────────────────────────────────────────

    /**
     * Builds the user search filter.
     * <ul>
     *   <li>{@code searchAttr == "_raw_"} → {@code value} is used as a raw LDAP filter.</li>
     *   <li>{@code searchAttr} given (mail/cn/displayName/…) → {@code (&(<baseFilter>)(<attr>=<value>))}.</li>
     *   <li>blank → configured {@code userAttribute} / {{username}} template (default behaviour).</li>
     * </ul>
     */
    String buildUserFilter(LdapSettings s, String value, String searchAttr) {  // package-private: birim testi
        if ("_raw_".equals(searchAttr)) {
            return value; // admin-supplied raw LDAP filter
        }
        String esc = escapeFilter(value);
        String base = s.getUserSearchFilter();

        if (searchAttr != null && !searchAttr.isBlank()) {
            // Değer escapeFilter'lı ama attribute ADI da filtreye gömülüyor → LDAP filtre injection'ı
            // önlemek için yalnız geçerli attribute adı kabul et (admin-gated uçta savunma derinliği).
            if (!searchAttr.matches("[a-zA-Z][a-zA-Z0-9-]*")) {
                throw new IllegalArgumentException("Geçersiz arama attribute adı: " + searchAttr);
            }
            String inner = "(" + searchAttr + "=" + esc + ")";
            // Combine with a plain base filter (skip when base is a {{username}} template).
            if (base != null && !base.isBlank() && !base.contains("{{username}}")) {
                return "(&" + base + inner + ")";
            }
            return inner;
        }

        if (base != null && base.contains("{{username}}")) {
            return base.replace("{{username}}", esc);
        }
        String attr = (s.getUserAttribute() != null && !s.getUserAttribute().isBlank())
                ? s.getUserAttribute() : "sAMAccountName";
        String inner = "(" + attr + "=" + esc + ")";
        if (base != null && !base.isBlank()) {
            return "(&" + base + inner + ")";
        }
        return inner;
    }

    private List<String> resolveGroups(LdapContext ctx, LdapSettings s, String userDn,
                                       Map<String, Object> attrs) {
        // Prefer memberOf returned on the user entry…
        if (!Boolean.TRUE.equals(s.getSkipMemberOf())) {
            Object memberOf = attrs.get("memberOf");
            if (memberOf instanceof List<?> list && !list.isEmpty()) {
                List<String> g = new ArrayList<>();
                for (Object o : list) g.add(String.valueOf(o));
                return g;
            }
            if (memberOf instanceof String one && !one.isBlank()) {
                List<String> g = new ArrayList<>();
                g.add(one);
                return g;
            }
        }
        // …otherwise (or when skipping memberOf) do a separate group search.
        if (s.getGroupSearchBase() != null && !s.getGroupSearchBase().isBlank()) {
            try {
                String gf = (s.getGroupFilter() != null && !s.getGroupFilter().isBlank())
                        ? s.getGroupFilter() : "(objectclass=group)";
                String filter = "(&" + gf + "(member=" + escapeFilter(userDn) + "))";
                SearchControls controls = new SearchControls();
                controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
                controls.setReturningAttributes(new String[]{"cn", "distinguishedName"});
                List<String> groups = new ArrayList<>();
                NamingEnumeration<SearchResult> results = ctx.search(s.getGroupSearchBase(), filter, controls);
                try {
                    while (results.hasMore()) {
                        groups.add(results.next().getNameInNamespace());
                    }
                } catch (PartialResultException ignored) {
                    // AD referral chasing — stop at what we have.
                }
                return groups;
            } catch (NamingException e) {
                log.debug("Group search failed: {}", e.getMessage());
            }
        }
        return new ArrayList<>();
    }

    /** İlk kayıt; referans (referral) öncesi gerçek kayıt yoksa {@code null} = bulunamadı. Birim testi için paket içi. */
    static SearchResult firstResult(NamingEnumeration<SearchResult> results) throws NamingException {
        try {
            if (results.hasMore()) return results.next();
        } catch (PartialResultException ignored) {
            // No real match before a referral — treat as not found.
        }
        return null;
    }

    private Map<String, Object> readAttributes(Attributes attributes) throws NamingException {
        Map<String, Object> map = new LinkedHashMap<>();
        if (attributes == null) return map;
        NamingEnumeration<? extends Attribute> all = attributes.getAll();
        while (all.hasMore()) {
            Attribute attr = all.next();
            String id = attr.getID();
            if (attr.size() == 1) {
                map.put(id, renderValue(attr.get()));
            } else {
                List<Object> values = new ArrayList<>();
                for (int i = 0; i < attr.size(); i++) values.add(renderValue(attr.get(i)));
                map.put(id, values);
            }
        }
        return map;
    }

    private Object renderValue(Object v) {
        if (v == null) return null;
        if (v instanceof byte[] bytes) {
            // Binary attributes (objectSid, objectGUID…) — show as base64 so they're readable.
            return "base64:" + Base64.getEncoder().encodeToString(bytes);
        }
        return v.toString();
    }

    private static String url(LdapSettings s) {
        boolean ldaps = Boolean.TRUE.equals(s.getUseLdaps()) && !Boolean.TRUE.equals(s.getStartTls());
        String scheme = ldaps ? "ldaps" : "ldap";
        int port = s.getPort() != null ? s.getPort() : (ldaps ? 636 : 389);
        return scheme + "://" + s.getHost() + ":" + port;
    }

    /** RFC 4515 filter escaping. */
    static String escapeFilter(String v) {  // package-private: birim testi
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\5c");
                case '*' -> sb.append("\\2a");
                case '(' -> sb.append("\\28");
                case ')' -> sb.append("\\29");
                case '\0' -> sb.append("\\00");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        int causeDepth = 0;   // neden zinciri tavanı: A→B→A döngüsü sonsuza dek dönmesin
        while (cur.getCause() != null && cur.getCause() != cur && causeDepth++ < com.sitemonitor.util.CauseChain.MAX_DEPTH) cur = cur.getCause();
        String msg = cur.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : cur.getClass().getSimpleName();
    }

    // ── Supporting types ─────────────────────────────────────────────────────

    private record LdapConn(LdapContext ctx, StartTlsResponse tls, boolean customTls) implements AutoCloseable {
        @Override
        public void close() {
            try { if (tls != null) tls.close(); } catch (Exception ignored) {}
            try { if (ctx != null) ctx.close(); } catch (Exception ignored) {}
            if (customTls) ConfigurableSslSocketFactory.clear();
        }
    }

    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    };

    private static final HostnameVerifier ACCEPT_ALL_HOSTS = (hostname, session) -> true;

    /**
     * SSLSocketFactory whose behaviour is supplied per-call via a ThreadLocal,
     * so JNDI (which only accepts a factory <em>class name</em>) can use a
     * dynamically-built SSLContext (skip-cert or custom-CA). JNDI instantiates
     * it through the static {@link #getDefault()}.
     */
    public static final class ConfigurableSslSocketFactory extends SSLSocketFactory {
        private static final ThreadLocal<SSLSocketFactory> DELEGATE = new ThreadLocal<>();

        public static void set(SSLSocketFactory f) { DELEGATE.set(f); }
        public static void clear() { DELEGATE.remove(); }

        public static SocketFactory getDefault() { return new ConfigurableSslSocketFactory(); }

        private SSLSocketFactory delegate() {
            SSLSocketFactory f = DELEGATE.get();
            return f != null ? f : (SSLSocketFactory) SSLSocketFactory.getDefault();
        }

        @Override public String[] getDefaultCipherSuites() { return delegate().getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate().getSupportedCipherSuites(); }

        @Override public java.net.Socket createSocket(java.net.Socket sck, String host, int port, boolean autoClose) throws java.io.IOException {
            return delegate().createSocket(sck, host, port, autoClose);
        }
        @Override public java.net.Socket createSocket(String host, int port) throws java.io.IOException {
            return delegate().createSocket(host, port);
        }
        @Override public java.net.Socket createSocket(String host, int port, java.net.InetAddress localHost, int localPort) throws java.io.IOException {
            return delegate().createSocket(host, port, localHost, localPort);
        }
        @Override public java.net.Socket createSocket(java.net.InetAddress host, int port) throws java.io.IOException {
            return delegate().createSocket(host, port);
        }
        @Override public java.net.Socket createSocket(java.net.InetAddress address, int port, java.net.InetAddress localAddress, int localPort) throws java.io.IOException {
            return delegate().createSocket(address, port, localAddress, localPort);
        }
    }
}
