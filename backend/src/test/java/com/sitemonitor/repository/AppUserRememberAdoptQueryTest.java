package com.sitemonitor.repository;

import com.sitemonitor.model.AppUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hatırlanan giriş yarışı (2026-12-11) — {@code adoptRememberedSession} gerçek JPQL ile: canlı / NULL kayıt kardeş oturuma
 * geçer, kesim işareti (TERMINATED) asla ezilmez, kullanıcı adı büyük-küçük harf duyarsız eşleşir.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class AppUserRememberAdoptQueryTest {

    @Autowired AppUserRepository repo;
    @Autowired EntityManager em;

    private void user(String username, String sid) {
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setSystemRole("USER");
        u.setActive(true);
        u.setActiveSessionId(sid);
        repo.save(u);
        em.flush();
    }

    @Test
    @DisplayName("canlı sid → kardeş oturum alır; küçük harfli ad da eşleşir")
    void liveSidIsReplaced() {
        user("ALICE", "s-1");
        assertThat(repo.adoptRememberedSession("alice", "s-2")).isEqualTo(1);
        em.clear();
        assertThat(repo.findActiveSessionIdByUsername("ALICE")).contains("s-2");
    }

    @Test
    @DisplayName("NULL (eski) kayıt → kardeş oturum alır")
    void nullSidIsAdopted() {
        user("BOB", null);
        assertThat(repo.adoptRememberedSession("BOB", "s-2")).isEqualTo(1);
        em.clear();
        assertThat(repo.findActiveSessionIdByUsername("BOB")).contains("s-2");
    }

    @Test
    @DisplayName("TERMINATED kesim işareti asla ezilmez (çıkış / yönetici sonlandırması geri alınmaz)")
    void terminatedIsKept() {
        user("CAROL", "TERMINATED:abc");
        assertThat(repo.adoptRememberedSession("CAROL", "s-2")).isZero();
        em.clear();
        assertThat(repo.findActiveSessionIdByUsername("CAROL")).contains("TERMINATED:abc");
    }
}
