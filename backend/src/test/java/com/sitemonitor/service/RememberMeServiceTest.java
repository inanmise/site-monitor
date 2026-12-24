package com.sitemonitor.service;

import com.sitemonitor.model.RememberMeToken;
import com.sitemonitor.repository.RememberMeTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RememberMeServiceTest {

    @Mock RememberMeTokenRepository repo;

    private RememberMeService service;

    @BeforeEach
    void setUp() {
        service = new RememberMeService(repo);
        ReflectionTestUtils.setField(service, "ttlSeconds", 604800L);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    // ── generateToken ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("generateToken returns non-null, non-blank string")
    void generateToken_returnsNonNullString() {
        String token = service.generateToken("alice");
        assertThat(token).isNotNull().isNotBlank();
    }

    @Test
    @DisplayName("generateToken persists entity with correct username")
    void generateToken_persistsWithCorrectUsername() {
        ArgumentCaptor<RememberMeToken> captor = ArgumentCaptor.forClass(RememberMeToken.class);

        service.generateToken("alice");

        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getUsername()).isEqualTo("alice");
    }

    @Test
    @DisplayName("generateToken persists entity with future expiry")
    void generateToken_persistsWithFutureExpiry() {
        ArgumentCaptor<RememberMeToken> captor = ArgumentCaptor.forClass(RememberMeToken.class);

        service.generateToken("alice");

        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getExpiresAt()).isGreaterThan(Instant.now().getEpochSecond());
    }

    @Test
    @DisplayName("generateToken: DB'de ham token DEĞİL SHA-256 hash saklanır (dönen ham token cookie'ye gider)")
    void generateToken_storesHashNotRaw() {
        ArgumentCaptor<RememberMeToken> captor = ArgumentCaptor.forClass(RememberMeToken.class);
        String raw = service.generateToken("alice");
        verify(repo).save(captor.capture());
        assertThat(captor.getValue().getToken()).isEqualTo(RememberMeService.sha256(raw)).isNotEqualTo(raw);
    }

    // ── validate ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("validate: known, non-expired token → returns username")
    void validate_knownNonExpiredToken_returnsUsername() {
        RememberMeToken t = token("my-token", "alice", Instant.now().getEpochSecond() + 600);
        when(repo.findByToken(RememberMeService.sha256("my-token"))).thenReturn(Optional.of(t));   // DB'de hash saklanır

        Optional<String> result = service.validate("my-token");
        assertThat(result).contains("alice");
    }

    @Test
    @DisplayName("validate: expired token → empty")
    void validate_expiredToken_returnsEmpty() {
        RememberMeToken t = token("old-token", "alice", Instant.now().getEpochSecond() - 1);
        when(repo.findByToken(RememberMeService.sha256("old-token"))).thenReturn(Optional.of(t));

        assertThat(service.validate("old-token")).isEmpty();
    }

    @Test
    @DisplayName("validate: unknown token → empty")
    void validate_unknownToken_returnsEmpty() {
        when(repo.findByToken("unknown")).thenReturn(Optional.empty());
        assertThat(service.validate("unknown")).isEmpty();
    }

    @Test
    @DisplayName("validate: null token → empty (no repo call)")
    void validate_nullToken_returnsEmpty() {
        assertThat(service.validate(null)).isEmpty();
        verify(repo, never()).findByToken(any());
    }

    @Test
    @DisplayName("validate: blank token → empty (no repo call)")
    void validate_blankToken_returnsEmpty() {
        assertThat(service.validate("   ")).isEmpty();
        verify(repo, never()).findByToken(any());
    }

    // ── invalidate ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("invalidate: known token → calls deleteByToken")
    void invalidate_knownToken_callsDeleteByToken() {
        service.invalidate("tok-123");
        verify(repo).deleteByToken(RememberMeService.sha256("tok-123"));
    }

    @Test
    @DisplayName("invalidate: null token → repo NOT called")
    void invalidate_nullToken_doesNotCallRepo() {
        service.invalidate(null);
        verify(repo, never()).deleteByToken(any());
    }

    // ── invalidateAllForUser (tek aktif oturum) ────────────────────────────────

    @Test
    @DisplayName("invalidateAllForUser: kullanıcı adı → deleteByUsername çağrılır")
    void invalidateAllForUser_callsDeleteByUsername() {
        service.invalidateAllForUser("alice");
        verify(repo).deleteByUsername("alice");
    }

    @Test
    @DisplayName("invalidateAllForUser: null/blank → repo çağrılmaz")
    void invalidateAllForUser_blank_doesNotCallRepo() {
        service.invalidateAllForUser(null);
        service.invalidateAllForUser("  ");
        verify(repo, never()).deleteByUsername(any());
    }

    // ── cleanExpired ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("cleanExpired → calls deleteExpired with current epoch second (±5s tolerance)")
    void cleanExpired_callsDeleteExpiredWithCurrentTime() {
        ArgumentCaptor<Long> captor = ArgumentCaptor.forClass(Long.class);
        long before = Instant.now().getEpochSecond();

        service.cleanExpired();

        verify(repo).deleteExpired(captor.capture());
        long captured = captor.getValue();
        long after = Instant.now().getEpochSecond();
        assertThat(captured).isBetween(before - 5, after + 5);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private RememberMeToken token(String token, String username, long expiresAt) {
        RememberMeToken t = new RememberMeToken();
        t.setToken(token);
        t.setUsername(username);
        t.setExpiresAt(expiresAt);
        return t;
    }

    // ── Cihaz meta'si (Cihaz Gecmisi ekrani) ─────────────────────────────────

    @Test
    @DisplayName("Uretim cihaz meta'sini yazar; HAM UA saklanmaz, yalniz OZET")
    void generateStoresDeviceMeta() {
        ArgumentCaptor<RememberMeToken> cap = ArgumentCaptor.forClass(RememberMeToken.class);
        String ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36";

        service.generateToken("N12345", "10.1.2.3", ua);

        verify(repo).save(cap.capture());
        RememberMeToken saved = cap.getValue();
        assertThat(saved.getUaSummary()).isEqualTo("Windows · Chrome");
        assertThat(saved.getIpAddress()).isEqualTo("10.1.2.3");
        assertThat(saved.getCreatedAt()).isNotBlank();
        // Ham UA hicbir kolona yazilmaz — ekranda gerekirse audit satirindan okunur.
        assertThat(saved.getUaSummary()).doesNotContain("Mozilla");
    }

    @Test
    @DisplayName("Basarili dogrulama SON KULLANIM izini gunceller (kullanilmayan cihaz taze gorunmesin)")
    void validateStampsLastUsed() {
        RememberMeToken t = new RememberMeToken();
        t.setUsername("N12345");
        t.setExpiresAt(Instant.now().getEpochSecond() + 3600);
        when(repo.findByToken(anyString())).thenReturn(Optional.of(t));

        var user = service.validate("ham-token", "10.9.9.9");

        assertThat(user).contains("N12345");
        // Hedefli güncelleme — okunan varlık save EDİLMEZ (silinmiş belirteci diriltmesin)
        verify(repo).touchUse(eq(t.getId()), argThat(v -> v != null && !v.isBlank()), eq("10.9.9.9"));
        verify(repo, never()).save(any(RememberMeToken.class));
    }

    @Test
    @DisplayName("Iz yazimi PATLASA BILE giris engellenmez (best-effort)")
    void validateSurvivesTrailWriteFailure() {
        // Bir metadata guncelleme hatasi kullaniciyi disarida birakmamali.
        RememberMeToken t = new RememberMeToken();
        t.setUsername("N12345");
        t.setExpiresAt(Instant.now().getEpochSecond() + 3600);
        when(repo.findByToken(anyString())).thenReturn(Optional.of(t));
        when(repo.touchUse(any(), any(), any())).thenThrow(new RuntimeException("DB down"));

        assertThat(service.validate("ham-token", "10.9.9.9")).contains("N12345");
    }

    @Test
    @DisplayName("SURESI DOLMUS token'da iz YAZILMAZ ve kullanici donmez")
    void expiredTokenLeavesNoTrail() {
        RememberMeToken t = new RememberMeToken();
        t.setUsername("N12345");
        t.setExpiresAt(Instant.now().getEpochSecond() - 1);
        when(repo.findByToken(anyString())).thenReturn(Optional.of(t));

        assertThat(service.validate("ham-token", "10.9.9.9")).isEmpty();
        assertThat(t.getLastUsedAt()).isNull();
        verify(repo, never()).save(any(RememberMeToken.class));
        verify(repo, never()).touchUse(any(), any(), any());
    }

    // ── Sürgülü süre (2026-12-11) ─────────────────────────────────────────────

    private static String isoAgo(long seconds) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC).format(Instant.now().minusSeconds(seconds));
    }

    private RememberMeToken row(String user, long expiresIn, String createdAt) {
        RememberMeToken t = new RememberMeToken();
        t.setId(7L);
        t.setUsername(user);
        t.setExpiresAt(Instant.now().getEpochSecond() + expiresIn);
        t.setCreatedAt(createdAt);
        return t;
    }

    @Test
    @DisplayName("Sürgülü: geçerli belirteç şimdi + 7 güne uzar, yeni Max-Age döner")
    void slide_extendsToNowPlusTtl() {
        ReflectionTestUtils.setField(service, "maxLifetimeSeconds", 2592000L);
        RememberMeToken t = row("N12345", 3600, isoAgo(6 * 86400));
        when(repo.findByToken(anyString())).thenReturn(Optional.of(t));
        when(repo.extendIfUnchanged(eq(7L), eq(t.getExpiresAt()), anyLong(), anyLong())).thenReturn(1);

        var maxAge = service.slide("ham", "n12345");   // ad büyük-küçük harf duyarsız

        assertThat(maxAge).isPresent();
        assertThat(maxAge.getAsLong()).isBetween(604800L - 5, 604800L);
    }

    @Test
    @DisplayName("Sürgülü: mutlak tavan (oluşturulma + 30 gün) aşılmaz; tavandaysa yazılmaz")
    void slide_respectsMaxLifetime() {
        ReflectionTestUtils.setField(service, "maxLifetimeSeconds", 2592000L);
        // 28 gün önce oluşturulmuş: tavana 2 gün kaldı → 2 güne uzar, 7 güne değil
        RememberMeToken t = row("U", 3600, isoAgo(28 * 86400));
        when(repo.findByToken(anyString())).thenReturn(Optional.of(t));
        when(repo.extendIfUnchanged(anyLong(), anyLong(), anyLong(), anyLong())).thenReturn(1);
        assertThat(service.slide("ham", "U").getAsLong()).isBetween(2 * 86400L - 5, 2 * 86400L);

        // 30 günden yaşlı ve bitişi tavanda: uzatma yok, sorgu da yok
        reset(repo);
        RememberMeToken old = row("U", 3600, isoAgo(30 * 86400 - 3600));
        when(repo.findByToken(anyString())).thenReturn(Optional.of(old));
        assertThat(service.slide("ham", "U")).isEmpty();
        verify(repo, never()).extendIfUnchanged(anyLong(), anyLong(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("Sürgülü: tavan 0 = sınırsız uzar (tarihsiz satır da); tavan açıkken tarihsiz eski satır uzatılmaz")
    void slide_noCapAndLegacyRow() {
        ReflectionTestUtils.setField(service, "maxLifetimeSeconds", 0L);
        RememberMeToken t = row("U", 60, isoAgo(400 * 86400));
        when(repo.findByToken(anyString())).thenReturn(Optional.of(t));
        when(repo.extendIfUnchanged(anyLong(), anyLong(), anyLong(), anyLong())).thenReturn(1);
        assertThat(service.slide("ham", "U").getAsLong()).isBetween(604800L - 5, 604800L);
        long now = Instant.now().getEpochSecond();
        assertThat(service.slideTarget(row("U", 86400, null), now)).isEqualTo(now + 604800L);   // tavan yok → tarih gerekmez

        // Tavan açık + tarihsiz satır: oluşturulma bilinmiyor → mevcut bitiş (uzatma yok; 2026-12-24 prod kapısı)
        ReflectionTestUtils.setField(service, "maxLifetimeSeconds", 2592000L);
        RememberMeToken legacy = row("U", 86400, null);
        assertThat(service.slideTarget(legacy, now)).isEqualTo(legacy.getExpiresAt());
    }

    @Test
    @DisplayName("Sürgülü (2026-12-24): oluşturulma damgası boş / okunamayan satır tavan açıkken hiç uzatılmaz — tavan sonsuza dek kaymaz")
    void slide_withoutCreatedAt_neverPastCap() {
        ReflectionTestUtils.setField(service, "maxLifetimeSeconds", 2592000L);
        for (String created : new String[] {null, "", "   ", "bozuk-tarih"}) {
            reset(repo);
            RememberMeToken t = row("U", 3600, created);
            when(repo.findByToken(anyString())).thenReturn(Optional.of(t));
            when(repo.extendIfUnchanged(anyLong(), anyLong(), anyLong(), anyLong())).thenReturn(1);
            // Defalarca kaydırılsa da (eski yedek "ilk bitiş − TTL" her uzatmada ileri kayıyordu) hiçbir yazım yapılmaz
            for (int i = 0; i < 5; i++) {
                assertThat(service.slide("ham", "U")).as("created=%s deneme %d", created, i).isEmpty();
            }
            verify(repo, never()).extendIfUnchanged(anyLong(), anyLong(), anyLong(), anyLong());
        }
    }

    @Test
    @DisplayName("Sürgülü: başka kullanıcının, süresi dolmuş, bilinmeyen belirteç ya da kaybedilen CAS → uzatma yok")
    void slide_refusals() {
        ReflectionTestUtils.setField(service, "maxLifetimeSeconds", 2592000L);
        when(repo.findByToken(anyString())).thenReturn(Optional.of(row("BOB", 3600, isoAgo(86400))));
        assertThat(service.slide("ham", "ALICE")).isEmpty();

        when(repo.findByToken(anyString())).thenReturn(Optional.of(row("ALICE", -1, isoAgo(86400))));
        assertThat(service.slide("ham", "ALICE")).isEmpty();

        when(repo.findByToken(anyString())).thenReturn(Optional.empty());
        assertThat(service.slide("ham", "ALICE")).isEmpty();

        when(repo.findByToken(anyString())).thenReturn(Optional.of(row("ALICE", 3600, isoAgo(86400))));
        when(repo.extendIfUnchanged(anyLong(), anyLong(), anyLong(), anyLong())).thenReturn(0);
        assertThat(service.slide("ham", "ALICE")).isEmpty();

        assertThat(service.slide(null, "ALICE")).isEmpty();
        assertThat(service.slide("ham", null)).isEmpty();
        when(repo.findByToken(anyString())).thenThrow(new RuntimeException("DB down"));
        assertThat(service.slide("ham", "ALICE")).isEmpty();
    }

    @Test
    @DisplayName("Çerez tek kuraldan: HttpOnly + SameSite=Strict + path / + verilen Max-Age")
    void cookieFlags() {
        String c = RememberMeService.cookie("tok", 1234, true).toString();
        assertThat(c).startsWith(RememberMeService.COOKIE_NAME + "=tok")
                .contains("Max-Age=1234").contains("HttpOnly").contains("Secure")
                .contains("SameSite=Strict").contains("Path=/");
    }
}
