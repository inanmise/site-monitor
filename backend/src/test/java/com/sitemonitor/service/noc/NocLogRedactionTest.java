package com.sitemonitor.service.noc;

import com.sitemonitor.model.NotificationLog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link NocLogRedaction#forViewer} — okuma yüzeyi maskesi. Bu kural eskiden yalnız kaldırılan
 * {@code /api/admin/system/smtp-logs} ucunun testinden (ExtendedHealthServiceTest) pinleniyordu (2026-12-24);
 * alarm bildirim listesi ({@code AdminController}) aynı yardımcıyı kullanmaya devam ettiği için burada doğrudan sabitlenir.
 */
class NocLogRedactionTest {

    @Test
    @DisplayName("7/24 satırı: alıcı adres sayısına, gövdedeki tel: bağlantısı son iki haneye iner; diğer satır aynı nesne")
    void forViewer_masksNocRowOnly() {
        NotificationLog noc = new NotificationLog();
        noc.setId(3L);
        noc.setRecipientRole(NocLogRedaction.ROLE);
        noc.setRecipientEmail("noc1@example.com, noc2@example.com");
        noc.setMessage("<p>Nöbetçi: <a href=\"tel:+905550000012\">+90 555 000 00 12</a></p>");
        noc.setEmailStatus("SENT");
        NotificationLog team = new NotificationLog();
        team.setId(4L);
        team.setRecipientEmail("takim-a@example.com");
        team.setMessage("<p>tel:+905550000034</p>");
        team.setEmailStatus("SENT");

        NotificationLog maskedNoc = NocLogRedaction.forViewer(noc);
        assertThat(maskedNoc).isNotSameAs(noc);
        assertThat(maskedNoc.getRecipientEmail()).isEqualTo("2 adres");
        assertThat(maskedNoc.getMessage())
                .doesNotContain("905550000012").doesNotContain("href=\"tel:")
                .contains(NocLogRedaction.MASK + "12");
        // Saklanan satır değişmez (kopya döner)
        assertThat(noc.getRecipientEmail()).isEqualTo("noc1@example.com, noc2@example.com");

        assertThat(NocLogRedaction.forViewer(team)).isSameAs(team);
        assertThat(team.getMessage()).isEqualTo("<p>tel:+905550000034</p>");
    }
}
