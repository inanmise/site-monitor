package com.sitemonitor.service.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MailDocFooterWhyTest {

    private static int count(String s, String part) {
        int n = 0, i = 0;
        while ((i = s.indexOf(part, i)) >= 0) { n++; i += part.length(); }
        return n;
    }

    @Test
    @DisplayName("Özel 'neden' gövdesinden sonra footerWhy çağrılırsa özel kip sıfırlanır; etiket bir kez")
    void footerWhyResetsCustom() {
        String text = MailDoc.create("t").title("Başlık", "alt")
                .footerWhyCustom("<b>Özel gövde</b>", "Özel gövde")
                .footerWhy("Takım A")
                .text();
        assertThat(text).doesNotContain("Özel gövde");
        assertThat(count(text, "Neden bu e-postayı aldınız?")).isEqualTo(1);
        assertThat(text).contains("Takım A ekibine");
    }

    @Test
    @DisplayName("Özel gövde tek başına etiketle birlikte yazılır")
    void customAlone() {
        String text = MailDoc.create("t").title("Başlık", "alt")
                .footerWhyCustom("<b>Özel gövde</b>", "Özel gövde")
                .text();
        assertThat(text).contains("Özel gövde");
        assertThat(count(text, "Neden bu e-postayı aldınız?")).isEqualTo(1);
    }
}
