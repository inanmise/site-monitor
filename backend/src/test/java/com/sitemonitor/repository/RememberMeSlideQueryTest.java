package com.sitemonitor.repository;

import com.sitemonitor.model.RememberMeToken;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sürgülü hatırlama (2026-12-11) — hedefli güncellemeler gerçek JPQL ile: uzatma yalnız okunan bitiş hâlâ yerindeyse,
 * belirteç süresi dolmamışsa ve yeni değer ileriyse yazar; silinmiş belirteç ne uzatılır ne de "son kullanım" ile dirilir.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class RememberMeSlideQueryTest {

    @Autowired RememberMeTokenRepository repo;
    @Autowired EntityManager em;

    private RememberMeToken token(String hash, long expiresAt) {
        RememberMeToken t = new RememberMeToken();
        t.setToken(hash);
        t.setUsername("ALICE");
        t.setExpiresAt(expiresAt);
        t.setIpAddress("10.0.0.1");
        RememberMeToken saved = repo.save(t);
        em.flush();
        return saved;
    }

    @Test
    @DisplayName("okunan bitiş yerindeyse ileri yazılır; ikinci (bayat) uzatma 0 satır")
    void extendIsConditional() {
        RememberMeToken t = token("h1", 2_000);
        assertThat(repo.extendIfUnchanged(t.getId(), 2_000, 5_000, 1_000)).isEqualTo(1);
        assertThat(repo.extendIfUnchanged(t.getId(), 2_000, 6_000, 1_000)).isZero();   // bayat okunan değer
        em.clear();
        assertThat(repo.findByToken("h1")).get().extracting(RememberMeToken::getExpiresAt).isEqualTo(5_000L);
    }

    @Test
    @DisplayName("süresi dolmuş ya da geri giden değer yazılmaz")
    void expiredOrBackwardsNotWritten() {
        RememberMeToken t = token("h2", 900);
        assertThat(repo.extendIfUnchanged(t.getId(), 900, 5_000, 1_000)).isZero();   // süresi dolmuş
        RememberMeToken u = token("h3", 9_000);
        assertThat(repo.extendIfUnchanged(u.getId(), 9_000, 5_000, 1_000)).isZero();  // geri gitmez
    }

    @Test
    @DisplayName("silinmiş belirteç: uzatma ve son kullanım izi 0 satır, satır geri gelmez")
    void deletedTokenStaysDeleted() {
        RememberMeToken t = token("h4", 9_000);
        repo.deleteByToken("h4");
        em.flush();
        em.clear();
        assertThat(repo.touchUse(t.getId(), "2026-12-11T10:00:00", "10.0.0.2")).isZero();
        assertThat(repo.extendIfUnchanged(t.getId(), 9_000, 19_000, 1_000)).isZero();
        assertThat(repo.findByToken("h4")).isEmpty();
    }

    @Test
    @DisplayName("son kullanım izi hedefli yazılır")
    void touchWritesUseAndIp() {
        RememberMeToken t = token("h5", 9_000);
        assertThat(repo.touchUse(t.getId(), "2026-12-11T10:00:00", "10.0.0.9")).isEqualTo(1);
        em.clear();
        RememberMeToken r = repo.findByToken("h5").orElseThrow();
        assertThat(r.getLastUsedAt()).isEqualTo("2026-12-11T10:00:00");
        assertThat(r.getIpAddress()).isEqualTo("10.0.0.9");
        assertThat(r.getExpiresAt()).isEqualTo(9_000L);
    }
}
