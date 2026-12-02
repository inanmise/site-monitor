package com.sitemonitor.service.heartbeat;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Nabız anahtarı / genel kimlik: biçim, özet, sabit zamanlı doğrulama, örtüşme süresi. */
class HeartbeatKeysTest {

    @Test
    void publicId_format() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String id = HeartbeatKeys.newPublicId();
            assertThat(id).startsWith("hb_").hasSize(3 + HeartbeatKeys.PUBLIC_ID_RANDOM_CHARS);
            assertThat(id.substring(3)).matches("[0-9A-Za-z]{22}");
            assertThat(HeartbeatKeys.validPublicId(id)).isTrue();
            seen.add(id);
        }
        assertThat(seen).hasSize(200);
    }

    @Test
    void validPublicId_rules() {
        assertThat(HeartbeatKeys.validPublicId(null)).isFalse();
        assertThat(HeartbeatKeys.validPublicId("ab")).isFalse();
        assertThat(HeartbeatKeys.validPublicId("abc")).isTrue();
        assertThat(HeartbeatKeys.validPublicId("a".repeat(40))).isTrue();
        assertThat(HeartbeatKeys.validPublicId("a".repeat(41))).isFalse();
        assertThat(HeartbeatKeys.validPublicId("hb_abc;x")).isFalse();
        assertThat(HeartbeatKeys.validPublicId("hb_abc/../x")).isFalse();
        assertThat(HeartbeatKeys.validPublicId("hb_ğüş")).isFalse();
        assertThat(HeartbeatKeys.validPublicId("hb_a%2Fb")).isFalse();
    }

    @Test
    void key_format_and_hash() {
        String key = HeartbeatKeys.newKey();
        assertThat(key).startsWith("hbk_").hasSize(47);
        assertThat(key.substring(4)).matches("[A-Za-z0-9_-]{43}");
        String h = HeartbeatKeys.hash(key);
        assertThat(h).matches("[0-9a-f]{64}");
        assertThat(HeartbeatKeys.hash(key)).isEqualTo(h);
        assertThat(HeartbeatKeys.hash(HeartbeatKeys.newKey())).isNotEqualTo(h);
        assertThat(HeartbeatKeys.hash(null)).isNull();
        // bilinen vektör (SHA-256("abc"))
        assertThat(HeartbeatKeys.hash("abc")).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void hint_lastFour() {
        assertThat(HeartbeatKeys.hint("hbk_abcdefghWXYZ")).isEqualTo("…WXYZ");
        assertThat(HeartbeatKeys.hint("short")).isNull();
        assertThat(HeartbeatKeys.hint(null)).isNull();
    }

    @Test
    void verify_currentKey() {
        String key = HeartbeatKeys.newKey();
        String h = HeartbeatKeys.hash(key);
        assertThat(HeartbeatKeys.verify(key, h, null, null, 0)).isTrue();
        assertThat(HeartbeatKeys.verify("  " + key + " ", h, null, null, 0)).as("kenar boşluğu kırpılır").isTrue();
        assertThat(HeartbeatKeys.verify(key + "x", h, null, null, 0)).isFalse();
        assertThat(HeartbeatKeys.verify("", h, null, null, 0)).isFalse();
        assertThat(HeartbeatKeys.verify(null, h, null, null, 0)).isFalse();
        assertThat(HeartbeatKeys.verify("x".repeat(HeartbeatKeys.MAX_PRESENTED_CHARS + 1), h, null, null, 0)).isFalse();
    }

    @Test
    void verify_noKeyGenerated_neverAccepts() {
        String key = HeartbeatKeys.newKey();
        assertThat(HeartbeatKeys.verify(key, null, null, null, 0)).isFalse();
        // sahte özetin kaynağını bilen biri bile (DUMMY_HASH) anahtarsız izlemeye giremez
        assertThat(HeartbeatKeys.verify("hbk_dummy-never-a-real-key-" + "0".repeat(32), null, null, null, 0)).isFalse();
    }

    @Test
    void verify_previousKey_onlyWhileOverlapLasts() {
        String oldKey = HeartbeatKeys.newKey(), newKey = HeartbeatKeys.newKey();
        String cur = HeartbeatKeys.hash(newKey), prev = HeartbeatKeys.hash(oldKey);
        long expires = 10_000L;
        assertThat(HeartbeatKeys.verify(oldKey, cur, prev, expires, 9_999L)).isTrue();
        assertThat(HeartbeatKeys.verify(oldKey, cur, prev, expires, 10_000L)).as("süre bitti").isFalse();
        assertThat(HeartbeatKeys.verify(oldKey, cur, prev, null, 0L)).as("süresiz önceki anahtar yok sayılır").isFalse();
        assertThat(HeartbeatKeys.verify(newKey, cur, prev, expires, 50_000L)).isTrue();
    }

    @Test
    void dummyCompare_neverThrows() {
        HeartbeatKeys.dummyCompare(null);
        HeartbeatKeys.dummyCompare("");
        HeartbeatKeys.dummyCompare("x".repeat(5000));
    }
}
