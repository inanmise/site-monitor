package com.sitemonitor.service.crypto;

import com.sitemonitor.service.crypto.StartTlsPreamble.Protocol;
import com.sitemonitor.service.crypto.StartTlsPreamble.StartTlsException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StartTlsPreamble — STARTTLS ön konuşması (paket F4)")
class StartTlsPreambleTest {

    @Test
    @DisplayName("Port → lehçe: 25/587 SMTP, 143 IMAP, 110 POP3, 389 LDAP; doğrudan TLS portları ön konuşmasız")
    void forPort() {
        assertEquals(Protocol.SMTP, StartTlsPreamble.forPort(25));
        assertEquals(Protocol.SMTP, StartTlsPreamble.forPort(587));
        assertEquals(Protocol.IMAP, StartTlsPreamble.forPort(143));
        assertEquals(Protocol.POP3, StartTlsPreamble.forPort(110));
        assertEquals(Protocol.LDAP, StartTlsPreamble.forPort(389));
        for (int direct : new int[] {443, 465, 636, 993, 995, 8443, 0, -1}) {
            assertNull(StartTlsPreamble.forPort(direct), "port " + direct);
        }
        assertEquals(Protocol.IMAP, StartTlsPreamble.parse(" imap "));
        assertNull(StartTlsPreamble.parse("PROXY"));
        assertNull(StartTlsPreamble.parse(null));
    }

    @Test
    @DisplayName("SMTP: selamlama → EHLO (çok satırlı 250) → STARTTLS 220; kimlik bilgisi gönderilmez")
    void smtp() throws IOException {
        String server = "220 mx.example.test ESMTP\r\n"
                + "250-mx.example.test\r\n250-SIZE 1000\r\n250 STARTTLS\r\n"
                + "220 2.0.0 Ready to start TLS\r\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StartTlsPreamble.negotiate(in(server), out, Protocol.SMTP);
        String sent = out.toString(StandardCharsets.US_ASCII);
        assertEquals("EHLO pq-probe.invalid\r\nSTARTTLS\r\n", sent);
        assertFalse(sent.toUpperCase().contains("AUTH"), "kimlik bilgisi yok");
    }

    @Test
    @DisplayName("SMTP: STARTTLS reddi (454) ve 554 selamlama → StartTlsException")
    void smtpRefused() {
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                in("220 x\r\n250 x\r\n454 TLS not available\r\n"), new ByteArrayOutputStream(), Protocol.SMTP));
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                in("554 go away\r\n"), new ByteArrayOutputStream(), Protocol.SMTP));
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                in("XYZ hello\r\n"), new ByteArrayOutputStream(), Protocol.SMTP));
    }

    @Test
    @DisplayName("SMTP düşman sunucu: sonsuz 220- satırı → en çok 64 satır okunur")
    void smtpEndlessBanner() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10_000; i++) sb.append("220-still talking\r\n");
        CountingStream counting = new CountingStream(in(sb.toString()));
        assertThrows(StartTlsException.class,
                () -> StartTlsPreamble.negotiate(counting, new ByteArrayOutputStream(), Protocol.SMTP));
        assertTrue(counting.read <= StartTlsPreamble.MAX_RESPONSE_BYTES + StartTlsPreamble.MAX_LINE_BYTES + 2,
                "okunan bayt sınırlı: " + counting.read);
    }

    @Test
    @DisplayName("Düşman sunucu: satır sonu gelmeyen dev satır → ≤ 2 KB okunur, hata")
    void hugeLine() {
        byte[] huge = new byte[1_000_000];
        java.util.Arrays.fill(huge, (byte) 'A');
        CountingStream counting = new CountingStream(new ByteArrayInputStream(huge));
        assertThrows(StartTlsException.class,
                () -> StartTlsPreamble.negotiate(counting, new ByteArrayOutputStream(), Protocol.POP3));
        assertTrue(counting.read <= StartTlsPreamble.MAX_LINE_BYTES + 1, "okunan: " + counting.read);
    }

    @Test
    @DisplayName("Bağlantı yarıda kapanırsa EOF")
    void eof() {
        assertThrows(EOFException.class,
                () -> StartTlsPreamble.negotiate(in("220 hi"), new ByteArrayOutputStream(), Protocol.SMTP));
    }

    @Test
    @DisplayName("IMAP: selamlama → a STARTTLS → (etiketsiz satırlar) a OK")
    void imap() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StartTlsPreamble.negotiate(in("* OK [CAPABILITY IMAP4rev1 STARTTLS] ready\r\n* CAPABILITY x\r\na OK Begin TLS\r\n"),
                out, Protocol.IMAP);
        assertEquals("a STARTTLS\r\n", out.toString(StandardCharsets.US_ASCII));
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                in("* OK ready\r\na BAD unknown\r\n"), new ByteArrayOutputStream(), Protocol.IMAP));
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                in("* BYE\r\n"), new ByteArrayOutputStream(), Protocol.IMAP));
    }

    @Test
    @DisplayName("POP3: +OK → STLS → +OK")
    void pop3() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StartTlsPreamble.negotiate(in("+OK POP3 ready\r\n+OK Begin TLS\r\n"), out, Protocol.POP3);
        assertEquals("STLS\r\n", out.toString(StandardCharsets.US_ASCII));
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                in("+OK\r\n-ERR no\r\n"), new ByteArrayOutputStream(), Protocol.POP3));
    }

    @Test
    @DisplayName("LDAP: ExtendedRequest OID 1.3.6.1.4.1.1466.20037, mesaj kimliği 1, bind yok")
    void ldapRequest() {
        byte[] req = StartTlsPreamble.ldapStartTlsRequest();
        byte[] oid = "1.3.6.1.4.1.1466.20037".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0x30, req[0] & 0xFF);
        assertEquals(req.length - 2, req[1] & 0xFF);
        assertArrayEquals(new byte[] {0x02, 0x01, 0x01, 0x77}, java.util.Arrays.copyOfRange(req, 2, 6));
        assertEquals(0x80, req[7] & 0xFF);
        assertArrayEquals(oid, java.util.Arrays.copyOfRange(req, 9, 9 + oid.length));
    }

    @Test
    @DisplayName("LDAP: başarı (0) geçer; reddedilen sonuç, başka mesaj kimliği ve dev uzunluk hata verir")
    void ldapResponse() throws IOException {
        StartTlsPreamble.negotiate(new ByteArrayInputStream(ldapResponse(1, 0)), new ByteArrayOutputStream(), Protocol.LDAP);
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                new ByteArrayInputStream(ldapResponse(1, 2)), new ByteArrayOutputStream(), Protocol.LDAP));
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                new ByteArrayInputStream(ldapResponse(0, 0)), new ByteArrayOutputStream(), Protocol.LDAP));
        // 0x30 + 4 baytlık uzun uzunluk (16 MB) → okumadan reddedilir
        assertThrows(StartTlsException.class, () -> StartTlsPreamble.negotiate(
                new ByteArrayInputStream(new byte[] {0x30, (byte) 0x84, 0x01, 0, 0, 0}), new ByteArrayOutputStream(),
                Protocol.LDAP));
        assertEquals(-1, StartTlsPreamble.ldapExtendedResultCode(new byte[] {0x02}));
    }

    @Test
    @Timeout(10)
    @DisplayName("Hiç cevap vermeyen sunucu: okuma zaman aşımıyla kesilir (sınırlı)")
    void silentServerIsBounded() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try (Socket s = ss.accept()) {
                    Thread.sleep(5_000);
                } catch (Exception ignored) {
                }
            });
            try (Socket c = new Socket("127.0.0.1", ss.getLocalPort())) {
                c.setSoTimeout(300);
                long t0 = System.nanoTime();
                assertThrows(SocketTimeoutException.class,
                        () -> StartTlsPreamble.negotiate(c.getInputStream(), c.getOutputStream(), Protocol.SMTP));
                assertTrue((System.nanoTime() - t0) / 1_000_000 < 3_000);
            }
            server.cancel(true);
            server.get(6, TimeUnit.SECONDS);
        } catch (java.util.concurrent.CancellationException ignored) {
            // beklenen
        }
    }

    // ── yardımcılar ──────────────────────────────────────────────────

    static byte[] ldapResponse(int messageId, int resultCode) {
        byte[] ext = {0x0A, 0x01, (byte) resultCode, 0x04, 0x00, 0x04, 0x00};
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        m.writeBytes(new byte[] {0x02, 0x01, (byte) messageId, 0x78, (byte) ext.length});
        m.writeBytes(ext);
        byte[] body = m.toByteArray();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(0x30);
        all.write(body.length);
        all.writeBytes(body);
        return all.toByteArray();
    }

    private static InputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static final class CountingStream extends InputStream {
        private final InputStream in;
        int read;

        CountingStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            int c = in.read();
            if (c >= 0) read++;
            return c;
        }
    }
}
