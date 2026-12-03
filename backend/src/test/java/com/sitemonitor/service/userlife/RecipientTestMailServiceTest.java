package com.sitemonitor.service.userlife;

import com.sitemonitor.model.NotificationLog;
import com.sitemonitor.model.RecipientTestStamp;
import com.sitemonitor.repository.NotificationLogRepository;
import com.sitemonitor.service.EmailNotificationService;
import com.sitemonitor.service.InactiveRecipientGuard;
import com.sitemonitor.service.lockout.RateLimitCounterService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Bildirim grubu / takım adresi test postası (Y2 §10): adres başına sonuç sınıfı, iz satırı, kalıcı damga, kişi başı sınır. */
class RecipientTestMailServiceTest {

    EmailNotificationService email;
    NotificationLogRepository logs;
    RateLimitCounterService counters;
    InactiveRecipientGuard guard;
    JdbcTemplate jdbc;
    RecipientTestMailService svc;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:rtest" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE recipient_test_stamps (id BIGINT AUTO_INCREMENT PRIMARY KEY, kind VARCHAR(10) NOT NULL, "
                + "target_id BIGINT NOT NULL, last_at VARCHAR(30), last_ok_at VARCHAR(30), last_by VARCHAR(120), "
                + "last_summary VARCHAR(200), CONSTRAINT uk_rts UNIQUE (kind, target_id))");
        email = mock(EmailNotificationService.class);
        logs = mock(NotificationLogRepository.class);
        counters = mock(RateLimitCounterService.class);
        guard = mock(InactiveRecipientGuard.class);
        svc = new RecipientTestMailService(email, logs, counters, jdbc);
        svc.setInactiveGuard(guard);
        svc.setClock(Clock.fixed(Instant.parse("2026-12-03T08:00:00Z"), ZoneOffset.UTC));
    }

    void reply(String addr, String status) {
        when(email.sendHtml(argThat(a -> a != null && a.length == 1 && addr.equals(a[0])), any(), any(), any(), any(), any(),
                anyBoolean(), any())).thenReturn(status);
    }

    @Test
    void classesPerAddress_logRowEach_stampKeepsLastSuccess() {
        reply("a@x.com", "SENT");
        reply("b@x.com", "QUEUED_RETRY: 421");
        reply("c@x.com", "FAILED: 550 mailbox unavailable");
        when(guard.isInactiveOnlyEmail("d@x.com")).thenReturn(true);

        Map<String, Object> r = svc.test(RecipientTestStamp.KIND_GROUP, 5L, "NOC", "Ödeme",
                "a@x.com; b@x.com, c@x.com d@x.com, bozuk-adres", "Ayşe");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) r.get("results");
        assertThat(rows).extracting(m -> m.get("address") + "=" + m.get("result"))
                .containsExactly("a@x.com=accepted", "b@x.com=queued", "c@x.com=rejected", "d@x.com=inactive",
                        "bozuk-adres=invalid");
        assertThat(r.get("ok")).isEqualTo(false);
        // Ham SMTP metni yanıtta yok.
        assertThat(r.toString()).doesNotContain("550").doesNotContain("421");
        // Pasif / geçersiz adrese posta gitmez.
        verify(email, times(3)).sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        ArgumentCaptor<NotificationLog> log = ArgumentCaptor.forClass(NotificationLog.class);
        verify(logs, times(5)).save(log.capture());
        assertThat(log.getAllValues()).allSatisfy(n -> assertThat(n.getTrigger()).isEqualTo(RecipientTestMailService.TRIGGER_GROUP));
        Map<String, Object> st = svc.stamps(RecipientTestStamp.KIND_GROUP, List.of(5L)).get(5L);
        assertThat(st.get("last_ok_at")).isNull();
        assertThat(st.get("last_summary")).isEqualTo("accepted=1,queued=1,rejected=1,inactive=1,invalid=1");

        // Başarılı test → son başarı ilerler; ardından başarısız test son başarıyı SİLMEZ.
        svc.setClock(Clock.fixed(Instant.parse("2026-12-03T09:00:00Z"), ZoneOffset.UTC));
        assertThat(svc.test(RecipientTestStamp.KIND_GROUP, 5L, "NOC", "Ödeme", "a@x.com", "Ayşe").get("ok")).isEqualTo(true);
        svc.setClock(Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC));
        svc.test(RecipientTestStamp.KIND_GROUP, 5L, "NOC", "Ödeme", "c@x.com", "Ayşe");
        st = svc.stamps(RecipientTestStamp.KIND_GROUP, List.of(5L)).get(5L);
        assertThat(st.get("last_at")).isEqualTo("2026-12-03T10:00:00");
        assertThat(st.get("last_ok_at")).isEqualTo("2026-12-03T09:00:00");
        // Takım damgası ayrı.
        assertThat(svc.stamps(RecipientTestStamp.KIND_TEAM, List.of(5L))).isEmpty();
    }

    @Test
    void disabledChannelAndQueuedOnly() {
        reply("a@x.com", "SKIPPED_DISABLED");
        Map<String, Object> r = svc.test(RecipientTestStamp.KIND_TEAM, 9L, "Ödeme", null, "a@x.com", "Ali");
        assertThat(r.get("ok")).isEqualTo(false);
        assertThat(((Map<?, ?>) r.get("counts")).get("disabled")).isEqualTo(1);

        reply("a@x.com", "QUEUED_RETRY");
        assertThat(svc.test(RecipientTestStamp.KIND_TEAM, 9L, "Ödeme", null, "a@x.com", "Ali").get("ok")).isEqualTo(true);
    }

    @Test
    void addressCap_restCountedUntested() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < RecipientTestMailService.MAX_ADDRESSES + 4; i++) sb.append("u").append(i).append("@x.com,");
        when(email.sendHtml(any(), any(), any(), any(), any(), any(), anyBoolean(), any())).thenReturn("SENT");
        Map<String, Object> r = svc.test(RecipientTestStamp.KIND_GROUP, 1L, "G", null, sb.toString(), "A");
        assertThat(r.get("untested")).isEqualTo(4);
        verify(email, times(RecipientTestMailService.MAX_ADDRESSES)).sendHtml(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any());
    }

    @Test
    void rateLimit_refusedWithoutCounting() {
        when(counters.blockedSeconds(anyString())).thenReturn(42L);
        assertThatThrownBy(() -> svc.consume("ayse"))
                .isInstanceOfSatisfying(RecipientTestMailService.LimitedException.class, e -> assertThat(e.retryAfterSeconds).isEqualTo(42L));
        verify(counters, never()).hit(anyString(), any());

        when(counters.blockedSeconds(anyString())).thenReturn(0L);
        svc.consume("Ayse");
        verify(counters).hit(argThat(k -> k.contains("recipient-test") && k.contains("ayse")),
                argThat(l -> l.max() == RecipientTestMailService.PER_MINUTE));
    }

    @Test
    void classOf_table() {
        assertThat(RecipientTestMailService.classOf("SENT")).isEqualTo("accepted");
        assertThat(RecipientTestMailService.classOf("QUEUED_RETRY: x")).isEqualTo("queued");
        assertThat(RecipientTestMailService.classOf("SKIPPED_DISABLED")).isEqualTo("disabled");
        assertThat(RecipientTestMailService.classOf("SKIPPED: pasif kullanıcı")).isEqualTo("inactive");
        assertThat(RecipientTestMailService.classOf("FAILED: x")).isEqualTo("rejected");
        assertThat(RecipientTestMailService.classOf(null)).isEqualTo("rejected");
        assertThat(RecipientTestMailService.CLASSES).containsExactly("accepted", "queued", "rejected", "inactive", "disabled", "invalid");
    }
}
