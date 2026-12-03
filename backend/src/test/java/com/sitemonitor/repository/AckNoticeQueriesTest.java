package com.sitemonitor.repository;

import com.sitemonitor.model.AppUser;
import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.UserPushDelivery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sahiplenme bildiriminin dar okumaları ve sayım dışlamaları (İ1 inceleme M2 / L7, 2026-12-03) — gerçek JPQL H2 üstünde:
 * önceki alıcılar yalnız SENT, çözüm / sahiplenme dışı, sistem sicili dışı satırların ADLARI; alıcı tercihleri büyük-küçük harf
 * duyarsız tek sorgu (foto / takım yok); alarm başına push ve e-posta sayımları sahiplenme satırlarını SAYMAZ.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class AckNoticeQueriesTest {

    @Autowired UserPushDeliveryRepository pushRepo;
    @Autowired AppUserRepository userRepo;
    @Autowired NotificationLogRepository logRepo;

    @BeforeEach
    void clean() {
        pushRepo.deleteAll();
        logRepo.deleteAll();
    }

    private void push(long eventId, String trigger, String status, String username) {
        UserPushDelivery d = new UserPushDelivery();
        d.setAlertEventId(eventId);
        d.setTrigger(trigger);
        d.setDedupeKey(trigger + ":" + username + ":" + status);
        d.setUsername(username);
        d.setStatus(status);
        d.setCreatedAt("2026-12-03T08:00:00");
        pushRepo.save(d);
    }

    @Test
    @DisplayName("önceki alıcılar: yalnız SENT; çözüm / sahiplenme satırları, sistem sicili ve başka alarm dışarıda; kimlik sıralı")
    void priorUsernames() {
        push(77L, "OPEN", "SENT", "ayse");
        push(77L, "OPEN", "SENT", "ali");
        push(77L, "ESCALATION", "SENT", "mehmet");
        push(77L, "OPEN", "FAILED", "zeynep");
        push(77L, "RESOLVE", "SENT", "can");
        push(77L, "OPEN", "SENT", "-");
        push(77L, "RE_ALERT", "SENT", "ayse");
        push(77L, "ACK", "SENT", "eski");
        push(78L, "OPEN", "SENT", "baska");

        assertThat(pushRepo.findAckPriorUsernames(77L, "-")).containsExactly("ayse", "ali", "mehmet", "ayse");
    }

    @Test
    @DisplayName("L7: alarm başına push sayımı sahiplenme (ACK) satırlarını saymaz")
    void pushCountsExcludeAck() {
        push(77L, "OPEN", "SENT", "ayse");
        push(77L, "OPEN", "SENT", "ali");
        push(77L, "ACK", "SENT", "mehmet");
        push(77L, "ACK", "SENT", "zeynep");
        Map<String, Long> byStatus = new HashMap<>();
        for (Object[] r : pushRepo.countByAlertEventIdInGroupByStatus(List.of(77L)))
            byStatus.merge((String) r[1], ((Number) r[2]).longValue(), Long::sum);
        assertThat(byStatus).containsExactlyEntriesOf(Map.of("SENT", 2L));
    }

    @Test
    @DisplayName("L7: alarm başına e-posta sayımı sahiplenme karar satırlarını (FAILED dahil) saymaz")
    void emailCountsExcludeAckNotice() {
        log(77L, "SENT", "INITIAL");
        log(77L, "FAILED: smtp", "INITIAL");
        log(77L, "FAILED: sahiplenme bildirimi gönderilemedi — pod kapanıyordu", "ACK_NOTICE");
        log(77L, "SKIPPED: e-posta gönderilmez — sahiplenme bildirimi push ile 2 kişiye kuyruğa alındı", "ACK_NOTICE");
        List<Object[]> rows = logRepo.countByAlertIds(List.of(77L));
        assertThat(rows).hasSize(1);
        assertThat(((Number) rows.get(0)[1]).longValue()).isEqualTo(1L);
        assertThat(((Number) rows.get(0)[2]).longValue()).isEqualTo(1L);
    }

    @Test
    @DisplayName("M2: alıcı tercihleri dar okuma — büyük-küçük harf duyarsız, yalnız push alanları")
    void pushPrefRows() {
        AppUser u = new AppUser();
        u.setUsername("ACKQ-N60146");
        u.setSystemRole("USER");
        u.setActive(true);
        u.setDisplayName("Ayşe Yılmaz");
        u.setPushLang("en");
        u.setPushMinLevel("HIGH");
        u.setPushQuietStart("22:00");
        u.setPushQuietEnd("07:00");
        userRepo.save(u);
        AppUser other = new AppUser();
        other.setUsername("ACKQ-N70000");
        other.setSystemRole("USER");
        other.setActive(false);
        userRepo.save(other);

        List<Object[]> rows = userRepo.findPushPrefRowsByUpperUsernames(List.of("ACKQ-N60146", "YOK"));
        assertThat(rows).hasSize(1);
        Object[] r = rows.get(0);
        assertThat(r).hasSize(13);
        assertThat(r[0]).isEqualTo("ACKQ-N60146");
        assertThat(r[1]).isEqualTo("Ayşe Yılmaz");
        assertThat(r[2]).isEqualTo(true);
        assertThat(r[4]).isEqualTo("en");
        assertThat(r[5]).isEqualTo("HIGH");
        assertThat(r[9]).isEqualTo("22:00");
        assertThat(r[10]).isEqualTo("07:00");
    }

    private void log(long eventId, String status, String trigger) {
        NotificationLog n = new NotificationLog();
        n.setAlertEventId(eventId);
        n.setEmailStatus(status);
        n.setTrigger(trigger);
        n.setSentAt("2026-12-03T08:00:00");
        n.setRecipientEmail("-");
        n.setSubject("t");
        logRepo.save(n);
    }
}
