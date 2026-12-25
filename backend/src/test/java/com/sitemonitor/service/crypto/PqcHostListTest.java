package com.sitemonitor.service.crypto;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Toplu tarama satır ayrıştırıcısı (2026-12-11, kuantum geçişi paket B). {@link #TABLE} ön yüz ikiziyle
 * ({@code components/pqc/bulk/pqcHostListModel.js}) PAYLAŞILIR — iki taraf ayrışamaz ({@code pqcHostListModel.test.js}).
 * Sütunlar: girdi, beklenen ana bilgisayar, beklenen port, beklenen hata kodu (üçü de null = atlanan satır).
 */
class PqcHostListTest {

    static final String[][] TABLE = {
            {"example.com", "example.com", "443", null},
            {"Example.COM:8443", "example.com", "8443", null},
            {"https://api.example.com/path?q=1", "api.example.com", "443", null},
            {"HTTP://x.example.com:80/", "x.example.com", "80", null},
            {"  'quoted.example.com'  ", "quoted.example.com", "443", null},
            {"\"dq.example.com:9443\"", "dq.example.com", "9443", null},
            {"a.example.com,Takım A,not", "a.example.com", "443", null},
            {",,b.example.com", "b.example.com", "443", null},
            {"c.example.com;8443;x", "c.example.com", "443", null},
            {"d.example.com#frag", "d.example.com", "443", null},
            {"trailing.example.com.", "trailing.example.com", "443", null},
            {"10.0.0.1", "10.0.0.1", "443", null},
            {"host", null, null, "INVALID_HOST"},
            {"localhost:8443", null, null, "INVALID_HOST"},
            {"10.0.0.1:636", "10.0.0.1", "636", null},
            {"ftp://f.example.com", null, null, "INVALID_HOST"},
            {"user@h.example.com", null, null, "INVALID_HOST"},
            {"https://user:pw@h.example.com/", null, null, "INVALID_HOST"},
            {"[::1]", null, null, "IPV6_UNSUPPORTED"},
            {"2001:db8::1", null, null, "IPV6_UNSUPPORTED"},
            {"h.example.com:0", null, null, "INVALID_PORT"},
            {"h.example.com:70000", null, null, "INVALID_PORT"},
            {"h.example.com:", null, null, "INVALID_PORT"},
            {"h.example.com:8a", null, null, "INVALID_PORT"},
            {"h.example.com:123456", null, null, "INVALID_PORT"},
            {"*.example.com", null, null, "WILDCARD"},
            {"-bad.example.com", null, null, "INVALID_HOST"},
            {"bad-.example.com", null, null, "INVALID_HOST"},
            {"under_score.example.com", null, null, "INVALID_HOST"},
            {"a..example.com", null, null, "INVALID_HOST"},
            {"space in.example.com", null, null, "INVALID_HOST"},
            {"10.0.0.01", null, null, "INVALID_HOST"},
            {"256.1.1.1", null, null, "INVALID_HOST"},
            {"1.2.3", null, null, "INVALID_HOST"},
            {"https://", null, null, "INVALID_HOST"},
            {"münchen.de", "xn--mnchen-3ya.de", "443", null},
            {"#yorum satırı", null, null, null},
            {"   ", null, null, null},
            {",,,", null, null, null},
            {"''", null, null, null},
            // paket H (2026-12-24): iki tarafta TEK kırpma kümesi (IpRanges.isTrimChar = ipRanges.js isTrimCode)
            {"\u00a0nbsp.example.com\u00a0", "nbsp.example.com", "443", null},
            {"\ufeffbom.example.com", "bom.example.com", "443", null},
            {"\u2007fig.example.com:8443\u202f", "fig.example.com", "8443", null},
            {"\u001cfs.example.com\u001f", "fs.example.com", "443", null},
            {"\u3000ideo.example.com\u3000", "ideo.example.com", "443", null},
            {"\u0085nel.example.com", "nel.example.com", "443", null},
            {"\u00a0,cell.example.com", "cell.example.com", "443", null},
            {"'\u00a0q.example.com\u00a0'", "q.example.com", "443", null},
            {"\u00a0\u00a0", null, null, null},
            {"\u00a0#yorum", null, null, null},
            {"a\u00a0b.example.com", null, null, "INVALID_HOST"},
    };

    @Test
    void table() {
        for (String[] row : TABLE) {
            PqcHostList.One one = PqcHostList.parseLine(row[0]);
            assertThat(one.host()).as(row[0]).isEqualTo(row[1]);
            assertThat(one.host() == null ? null : String.valueOf(one.port())).as(row[0]).isEqualTo(row[2]);
            assertThat(one.error()).as(row[0]).isEqualTo(row[3]);
        }
    }

    /**
     * Paket K-B (2026-12-24): girdi TÜRÜ. Sütunlar: girdi, ad, port, tür, hata kodu. Ön yüz ikizi aynı tabloyu okur
     * ({@code pqcBulkModels.test.js}).
     */
    static final String[][] KIND_TABLE = {
            {"example.com", "example.com", "443", "tls", null},
            {"example.com:22", "example.com", "22", "ssh", null},
            {"ssh://Git.Example.com", "git.example.com", "22", "ssh", null},
            {"SSH://git.example.com:2222", "git.example.com", "2222", "ssh", null},
            {"ssh://git.example.com:22/path", "git.example.com", "22", "ssh", null},
            {"ssh://user@git.example.com", null, null, null, "INVALID_HOST"},
            {"ssh://git.example.com:0", null, null, null, "INVALID_PORT"},
            {"https://example.com:22", "example.com", "22", "tls", null},
            {"http://example.com:22/", "example.com", "22", "tls", null},
            {"mx:Example.COM", "example.com", "25", "mail", null},
            {"MX: posta.example.com.", "posta.example.com", "25", "mail", null},
            {"mx:example.com/x", "example.com", "25", "mail", null},
            {"mx:example.com:25", null, null, null, "INVALID_PORT"},
            {"mx:10.0.0.1", null, null, null, "INVALID_HOST"},
            {"mx:*.example.com", null, null, null, "WILDCARD"},
            {"mx:", null, null, null, "INVALID_HOST"},
            {"mx:münchen.de", "xn--mnchen-3ya.de", "25", "mail", null},
            {"mx:example.com,Takım A", "example.com", "25", "mail", null},
            {"example.com:25", "example.com", "25", "tls", null},
            {"10.0.0.1:22", "10.0.0.1", "22", "ssh", null},
            {"smtp://example.com", null, null, null, "INVALID_HOST"},
    };

    @Test
    void kindTable() {
        for (String[] row : KIND_TABLE) {
            PqcHostList.One one = PqcHostList.parseLine(row[0]);
            assertThat(one.host()).as(row[0]).isEqualTo(row[1]);
            assertThat(one.host() == null ? null : String.valueOf(one.port())).as(row[0]).isEqualTo(row[2]);
            assertThat(one.kind()).as(row[0]).isEqualTo(row[3]);
            assertThat(one.error()).as(row[0]).isEqualTo(row[4]);
        }
    }

    @Test
    void kindKeysDoNotCollide() {
        PqcHostList.Parsed p = PqcHostList.parse("example.com:22\nssh://example.com\nhttps://example.com:22\n"
                + "mx:example.com\nexample.com:25\nMX:EXAMPLE.com\n");
        assertThat(p.entries()).extracting(PqcHostList.Entry::key)
                .containsExactly("ssh:example.com:22", "example.com:22", "mx:example.com", "example.com:25");
        assertThat(p.entries()).extracting(PqcHostList.Entry::kind).containsExactly("ssh", "tls", "mail", "tls");
        assertThat(p.duplicates()).isEqualTo(2);
        assertThat(new PqcHostList.Entry(1, "a.example.com", 443).kind()).isEqualTo("tls");
        assertThat(PqcHostList.KINDS).containsExactly("tls", "ssh", "mail");
    }

    @Test
    void longLineIsAnErrorNotAScan() {
        String raw = "a".repeat(PqcHostList.MAX_LINE_CHARS + 1) + ".com";
        assertThat(PqcHostList.parseLine(raw).error()).isEqualTo(PqcHostList.E_LINE_TOO_LONG);
    }

    @Test
    void parseDedupesCountsAndCaps() {
        StringBuilder sb = new StringBuilder("host,port\n");   // başlık satırı: "host" tek etiketli geçerli ad DEĞİL mi? geçerli — sayılır
        sb.append("example.com\r\nEXAMPLE.com:443\nexample.com:8443\nbad_host\n\n# yorum\n");
        PqcHostList.Parsed p = PqcHostList.parse(sb.toString());
        assertThat(p.entries()).extracting(PqcHostList.Entry::key)
                .containsExactly("example.com:443", "example.com:8443");
        assertThat(p.duplicates()).isEqualTo(1);
        assertThat(p.errors()).extracting(PqcHostList.LineError::line, PqcHostList.LineError::code, PqcHostList.LineError::text)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1, PqcHostList.E_INVALID_HOST, "host,port"),
                        org.assertj.core.groups.Tuple.tuple(5, PqcHostList.E_INVALID_HOST, "bad_host"));
        assertThat(p.linesTruncated()).isFalse();
    }

    @Test
    void moreThanMaxHostsBecomesLimitErrors() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < PqcHostList.MAX_HOSTS + 3; i++) sb.append("h").append(i).append(".example.com\n");
        PqcHostList.Parsed p = PqcHostList.parse(sb.toString());
        assertThat(p.entries()).hasSize(PqcHostList.MAX_HOSTS);
        assertThat(p.errors()).hasSize(3).allSatisfy(e -> assertThat(e.code()).isEqualTo(PqcHostList.E_LIMIT));
    }

    @Test
    void linesBeyondMaxAreNotReadAndSaySo() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < PqcHostList.MAX_LINES + 5; i++) sb.append("#\n");
        sb.append("late.example.com\n");
        PqcHostList.Parsed p = PqcHostList.parse(sb.toString());
        assertThat(p.entries()).isEmpty();
        assertThat(p.linesTruncated()).isTrue();
    }

    @Test
    void emptyAndNull() {
        assertThat(PqcHostList.parse(null).entries()).isEmpty();
        assertThat(PqcHostList.parse("").entries()).isEmpty();
        assertThat(PqcHostList.parse("\n\n").errors()).isEmpty();
    }

    @Test
    void errorCodesListIsStable() {
        assertThat(PqcHostList.ERROR_CODES).containsExactly("INVALID_HOST", "INVALID_PORT", "IPV6_UNSUPPORTED", "WILDCARD",
                "LINE_TOO_LONG", "LIMIT");
    }
}
