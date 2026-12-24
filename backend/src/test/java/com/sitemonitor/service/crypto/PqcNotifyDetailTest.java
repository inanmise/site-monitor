package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Kuantum seviye geçmişi bildirim ayrıntısı (2026-12-24): kodlama, okuma, eski Türkçe metnin satır koduna eşlenmesi. */
class PqcNotifyDetailTest {

    @Test
    @DisplayName("kodlama ↔ okuma: takım başına e-posta kodu, üye ve push sayısı; bilinmeyen kod OTHER, bozuk parça atlanır")
    void encodeDecode() {
        String enc = PqcNotifyDetail.encode(List.of(new PqcNotifyDetail.Team(7, PqcNotifyDetail.MAIL_MEMBERS, 4, 2),
                new PqcNotifyDetail.Team(9, PqcNotifyDetail.MAIL_TEAM, 0, 0)));
        assertThat(enc).isEqualTo("pqd1;7=MEMBERS,4,2;9=TEAM,0,0");
        assertThat(PqcNotifyDetail.decode(enc)).containsExactly(new PqcNotifyDetail.Team(7, "MEMBERS", 4, 2),
                new PqcNotifyDetail.Team(9, "TEAM", 0, 0));
        assertThat(PqcNotifyDetail.decode("pqd1;5=FUTURE_CODE,1,1;x=TEAM,0,0;6=TEAM;8=TEAM,a,b"))
                .containsExactly(new PqcNotifyDetail.Team(5, PqcNotifyDetail.MAIL_OTHER, 1, 1),
                        new PqcNotifyDetail.Team(8, "TEAM", 0, 0));
        assertThat(PqcNotifyDetail.decode("bazı takımlara ulaşmadı")).isEmpty();
        assertThat(PqcNotifyDetail.decode(null)).isEmpty();
        assertThat(PqcNotifyDetail.encode(List.of())).isEqualTo("pqd1");
    }

    @Test
    @DisplayName("çok takım 255 karaktere sığdırılır (sığmayan eklenmez, yarım parça yok)")
    void encodeFits() {
        List<PqcNotifyDetail.Team> many = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) many.add(new PqcNotifyDetail.Team(1_000_000_000_000L + i, PqcNotifyDetail.MAIL_MEMBERS_QUEUED, 50, 999));
        String enc = PqcNotifyDetail.encode(many);
        assertThat(enc.length()).isLessThanOrEqualTo(255);
        assertThat(PqcNotifyDetail.decode(enc)).allMatch(t -> t.mail().equals(PqcNotifyDetail.MAIL_MEMBERS_QUEUED) && t.push() == 999);
    }

    @Test
    @DisplayName("satır kodu: durum + (eski) Türkçe ayrıntı → kalıcı kod; ham metin asla kod olmaz")
    void rowCodes() {
        assertThat(PqcNotifyDetail.rowCode(null, null)).isEqualTo("NOT_NOTIFIED");
        assertThat(PqcNotifyDetail.rowCode("PENDING", null)).isEqualTo("PENDING");
        assertThat(PqcNotifyDetail.rowCode("SENDING", null)).isEqualTo("SENDING");
        assertThat(PqcNotifyDetail.rowCode("SENT", null)).isEqualTo("SENT");
        assertThat(PqcNotifyDetail.rowCode("PARTIAL", "bazı takımlara ulaşmadı")).isEqualTo("PARTIAL");
        assertThat(PqcNotifyDetail.rowCode("FAILED", "hiçbir takıma ulaşmadı")).isEqualTo("FAILED");
        assertThat(PqcNotifyDetail.rowCode("UNKNOWN", PqcNoticeService.STATUS_RESULT_UNKNOWN)).isEqualTo("RESULT_UNKNOWN");
        assertThat(PqcNotifyDetail.rowCode("SKIPPED", PqcNoticeService.SKIP_OFF)).isEqualTo("NOTICES_OFF");
        assertThat(PqcNotifyDetail.rowCode("SKIPPED", PqcNoticeService.SKIP_NO_TEAM)).isEqualTo("NO_TEAM");
        assertThat(PqcNotifyDetail.rowCode("SKIPPED", PqcNoticeService.SKIP_NO_RECIPIENT)).isEqualTo("NO_RECIPIENT");
        assertThat(PqcNotifyDetail.rowCode("SKIPPED", "pqd1;3=NO_RECIPIENT,0,0")).isEqualTo("NO_RECIPIENT");
        assertThat(PqcNotifyDetail.rowCode("SKIPPED", "pqd1;3=TEAM_INACTIVE,0,0")).isEqualTo("SKIPPED");
        assertThat(PqcNotifyDetail.rowCode("SKIPPED", "beklenmeyen metin")).isEqualTo("SKIPPED");
        assertThat(PqcNotifyDetail.rowCode("WHATEVER", null)).isEqualTo("OTHER");
        assertThat(PqcNotifyDetail.ROW_CODES).contains(PqcNotifyDetail.rowCode("SENT", null));
    }

    @Test
    @DisplayName("e-posta kodu yalnız durum önekinden: SENT / QUEUED / SKIPPED / diğer — takım ya da üye hedefi")
    void mailCodes() {
        assertThat(PqcNotifyDetail.mailCode("SENT", false)).isEqualTo("TEAM");
        assertThat(PqcNotifyDetail.mailCode("SENT", true)).isEqualTo("MEMBERS");
        assertThat(PqcNotifyDetail.mailCode("QUEUED_RETRY: 421", false)).isEqualTo("TEAM_QUEUED");
        assertThat(PqcNotifyDetail.mailCode("QUEUED_RETRY: 421", true)).isEqualTo("MEMBERS_QUEUED");
        assertThat(PqcNotifyDetail.mailCode("SKIPPED: pasif kullanıcı", true)).isEqualTo("MAIL_SKIPPED");
        assertThat(PqcNotifyDetail.mailCode("FAILED: 550 mailbox smtp.internal:25", false)).isEqualTo("TEAM_FAILED");
        assertThat(PqcNotifyDetail.mailCode(null, true)).isEqualTo("MEMBERS_FAILED");
    }
}
