package com.sitemonitor.service.heartbeat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

/** İşin iletisi: denetim karakterleri, maskeleme (sunulan anahtar, her hbk_ anahtarı, belirteç, URL sorgusu), kırpma. */
class HeartbeatMessageTest {

    @Test
    void zeroOrNull_storesNothing() {
        assertThat(HeartbeatMessage.clean("merhaba", null, 0)).isNull();
        assertThat(HeartbeatMessage.clean(null, null, 500)).isNull();
        assertThat(HeartbeatMessage.clean("   \r\n\t ", null, 500)).isNull();
    }

    @Test
    void controlCharacters_strippedNewlinesKept() {
        String s = HeartbeatMessage.clean("a\u0000b\u0007c\r\nd\re\tf\u007Fg\u0085h", null, 500);
        assertThat(s).isEqualTo("abc\nd\ne\tfgh");
    }

    @Test
    void bidiControls_stripped() {
        String s = HeartbeatMessage.clean("ok‮evil⁦x⁩‏y", null, 500);
        assertThat(s).isEqualTo("okevilxy");
    }

    @Test
    void presentedKey_masked_evenEncoded() {
        String key = HeartbeatKeys.newKey();
        String s = HeartbeatMessage.clean("curl hata verdi: anahtar " + key + " reddedildi", key, 500);
        assertThat(s).doesNotContain(key).contains("*****");
    }

    @Test
    void anyHeartbeatKey_masked() {
        String other = HeartbeatKeys.newKey();
        String s = HeartbeatMessage.clean("eski anahtar " + other + ", bitti", null, 500);
        assertThat(s).doesNotContain(other.substring(4)).contains("hbk_•••").endsWith(", bitti");
    }

    @Test
    void tokensAndQueryValues_masked() {
        String s = HeartbeatMessage.clean(
                "Authorization: Bearer abc.def.ghi\nGET https://x.example/a?token=SECRETVALUE&page=2 password=hunter22",
                null, 500);
        assertThat(s).doesNotContain("abc.def.ghi").doesNotContain("SECRETVALUE").doesNotContain("hunter22")
                .contains("page=2");
    }

    @Test
    void clippedToCapAndColumn() {
        String s = HeartbeatMessage.clean("x".repeat(2000), null, 100);
        assertThat(s).hasSize(100).endsWith("…");
        String big = HeartbeatMessage.clean("y".repeat(2000), null, 5000);
        assertThat(big).hasSize(HeartbeatMessage.MAX_STORED_CHARS);
    }

    @Test
    void clip_neverSplitsSurrogatePair() {
        String emoji = "😀";
        String s = HeartbeatMessage.clip("ab" + emoji + "cdef", 4);
        assertThat(s).isEqualTo("ab…");
        assertThat(Character.isHighSurrogate(s.charAt(s.length() - 2))).isFalse();
    }

    @Test
    void shortCopy_bounded() {
        assertThat(HeartbeatMessage.shortCopy(null, 10)).isNull();
        assertThat(HeartbeatMessage.shortCopy("abcdefghijkl", 5)).isEqualTo("abcd…");
        assertThat(HeartbeatMessage.shortCopy("abc", 0)).isEqualTo("…");
    }

    @Test
    void userAgent_cleanedAndBounded() {
        assertThat(HeartbeatMessage.cleanUserAgent(null)).isNull();
        assertThat(HeartbeatMessage.cleanUserAgent("curl/8.5\r\nX-Injected: 1")).isEqualTo("curl/8.5X-Injected: 1");
        assertThat(HeartbeatMessage.cleanUserAgent("a".repeat(5000))).hasSize(200);
        assertThat(HeartbeatMessage.cleanUserAgent(" \t ")).isNull();
    }

    @Test
    void hugeInput_isLinear() {
        String hostile = ("hbk_" + "a".repeat(50) + " token= ").repeat(400) + "?".repeat(100_000);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> HeartbeatMessage.clean(hostile, "hbk_x", 500));
    }
}
