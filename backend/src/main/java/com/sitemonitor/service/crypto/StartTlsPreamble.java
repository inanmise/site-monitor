package com.sitemonitor.service.crypto;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Düz metinle açılıp {@code STARTTLS} ile TLS'e geçen uçlar için kısa ön konuşma (2026-12-12, kuantum geçişi paket F4).
 * Yalnız {@link PqKeyExchangeProbe} kullanır: ön konuşma bittikten sonra aynı soketten ClientHello gönderilir.
 *
 * <p>Protokol PORTTAN seçilir ({@link #forPort}): SMTP 25 / 587, IMAP 143, POP3 110, LDAP 389. Doğrudan TLS konuşan portlar
 * (443, LDAPS 636, SMTPS 465, IMAPS 993, POP3S 995 …) ön konuşma İSTEMEZ — onlar zaten sondanın doğrudan yolundan ölçülür.
 *
 * <p><b>Sınırlar:</b> her sunucu yanıtı en çok {@link #MAX_RESPONSE_BYTES} bayt ve {@link #MAX_LINES} satır; satır başına
 * {@link #MAX_LINE_BYTES}. Okumalar soketin zaman aşımıyla ve sondanın toplam süre bekçisiyle kesilir (sonsuz bekleme yok).
 * HİÇBİR kimlik bilgisi gönderilmez (AUTH / LOGIN / BIND yok): yalnız selamlama, EHLO, STARTTLS / STLS ve LDAP StartTLS
 * genişletilmiş isteği. Düzenli ifade kullanılmaz; satırlar doğrusal okunur.
 */
public final class StartTlsPreamble {

    /** STARTTLS lehçesi (değer adı DB'de {@code pq_starttls} kolonuna yazılır, kalıcı). */
    public enum Protocol { SMTP, IMAP, POP3, LDAP }

    /** Bir sunucu yanıtının (çok satırlı olabilir) toplam bayt tavanı. */
    static final int MAX_RESPONSE_BYTES = 8 * 1024;
    /** Bir sunucu yanıtının satır tavanı. */
    static final int MAX_LINES = 64;
    /** Tek satırın bayt tavanı (RFC 5321 metin satırı 1000; pay bırakıldı). */
    static final int MAX_LINE_BYTES = 2048;
    /** LDAP yanıt gövdesinin tavanı (BER uzunluğu). */
    static final int MAX_LDAP_BYTES = 8 * 1024;

    /** EHLO adı: hiçbir gerçek alan adını taklit etmeyen ayrılmış ad (RFC 2606 .invalid). */
    static final String EHLO_NAME = "pq-probe.invalid";

    /** LDAP StartTLS OID'si (RFC 4511 §4.14.1). */
    static final String LDAP_STARTTLS_OID = "1.3.6.1.4.1.1466.20037";

    private StartTlsPreamble() {}

    /** Ön konuşma başarısız (sunucu STARTTLS'i reddetti, beklenmeyen yanıt, sınır aşıldı). Ağ hatası değil. */
    public static final class StartTlsException extends IOException {
        public StartTlsException(String message) {
            super(message);
        }
    }

    /** Port → lehçe; doğrudan TLS ya da bilinmeyen port → null (ön konuşma yok). */
    public static Protocol forPort(int port) {
        return switch (port) {
            case 25, 587 -> Protocol.SMTP;
            case 143 -> Protocol.IMAP;
            case 110 -> Protocol.POP3;
            case 389 -> Protocol.LDAP;
            default -> null;
        };
    }

    /** Kalıcı ad ({@code pq_starttls}) → lehçe; tanınmayan → null. */
    public static Protocol parse(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Protocol.valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Ön konuşmayı yürütür. Döndüğünde soket TLS ClientHello'ya hazırdır.
     *
     * @throws StartTlsException sunucu reddetti / beklenmeyen yanıt / sınır aşıldı
     * @throws IOException       okuma-yazma hatası, zaman aşımı, bağlantı kapandı
     */
    public static void negotiate(InputStream in, OutputStream out, Protocol p) throws IOException {
        if (p == null) return;
        switch (p) {
            case SMTP -> smtp(in, out);
            case IMAP -> imap(in, out);
            case POP3 -> pop3(in, out);
            case LDAP -> ldap(in, out);
        }
    }

    // ── SMTP (RFC 3207) ───────────────────────────────────────────────

    private static void smtp(InputStream in, OutputStream out) throws IOException {
        expectSmtp(in, 220, "selamlama");
        send(out, "EHLO " + EHLO_NAME + "\r\n");
        expectSmtp(in, 250, "EHLO");
        send(out, "STARTTLS\r\n");
        expectSmtp(in, 220, "STARTTLS");
    }

    /** Çok satırlı SMTP yanıtını okur ({@code 250-…} … {@code 250 …}); son satırın kodu {@code code} olmalı. */
    static void expectSmtp(InputStream in, int code, String step) throws IOException {
        int total = 0;
        for (int i = 0; i < MAX_LINES; i++) {
            String line = readLine(in);
            total += line.length() + 2;
            if (total > MAX_RESPONSE_BYTES) throw new StartTlsException("SMTP " + step + ": yanıt çok uzun");
            if (line.length() < 3) throw new StartTlsException("SMTP " + step + ": geçersiz yanıt");
            int got = parseCode(line);
            if (got < 0) throw new StartTlsException("SMTP " + step + ": geçersiz yanıt kodu");
            boolean last = line.length() == 3 || line.charAt(3) != '-';
            if (last) {
                if (got != code) throw new StartTlsException("SMTP " + step + ": " + got);
                return;
            }
        }
        throw new StartTlsException("SMTP " + step + ": çok fazla satır");
    }

    // ── IMAP (RFC 3501 §6.2.1) ────────────────────────────────────────

    private static void imap(InputStream in, OutputStream out) throws IOException {
        String greeting = readLine(in);
        if (!startsWithIgnoreCase(greeting, "* OK") && !startsWithIgnoreCase(greeting, "* PREAUTH")) {
            throw new StartTlsException("IMAP selamlama reddedildi");
        }
        send(out, "a STARTTLS\r\n");
        int total = 0;
        for (int i = 0; i < MAX_LINES; i++) {
            String line = readLine(in);
            total += line.length() + 2;
            if (total > MAX_RESPONSE_BYTES) throw new StartTlsException("IMAP: yanıt çok uzun");
            if (line.startsWith("* ")) continue;                 // etiketsiz bilgi satırı (CAPABILITY …)
            if (startsWithIgnoreCase(line, "a OK")) return;
            throw new StartTlsException("IMAP STARTTLS reddedildi");
        }
        throw new StartTlsException("IMAP: çok fazla satır");
    }

    // ── POP3 (RFC 2595 §4) ────────────────────────────────────────────

    private static void pop3(InputStream in, OutputStream out) throws IOException {
        if (!readLine(in).startsWith("+OK")) throw new StartTlsException("POP3 selamlama reddedildi");
        send(out, "STLS\r\n");
        if (!readLine(in).startsWith("+OK")) throw new StartTlsException("POP3 STLS reddedildi");
    }

    // ── LDAP (RFC 4511 §4.14) ─────────────────────────────────────────

    private static void ldap(InputStream in, OutputStream out) throws IOException {
        out.write(ldapStartTlsRequest());
        out.flush();
        int tag = in.read();
        if (tag < 0) throw new java.io.EOFException("LDAP: bağlantı kapandı");
        if (tag != 0x30) throw new StartTlsException("LDAP: beklenmeyen yanıt");
        int len = readBerLength(in);
        if (len <= 0 || len > MAX_LDAP_BYTES) throw new StartTlsException("LDAP: geçersiz uzunluk");
        byte[] body = in.readNBytes(len);
        if (body.length != len) throw new java.io.EOFException("LDAP: eksik yanıt");
        int result = ldapExtendedResultCode(body);
        if (result != 0) throw new StartTlsException("LDAP StartTLS reddedildi (" + result + ")");
    }

    /**
     * LDAPMessage { messageID 1, ExtendedRequest [APPLICATION 23] { requestName [0] "1.3.6.1.4.1.1466.20037" } }.
     */
    static byte[] ldapStartTlsRequest() {
        byte[] oid = LDAP_STARTTLS_OID.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        ext.write(0x80);                     // [0] requestName (context, primitive)
        ext.write(oid.length);
        ext.writeBytes(oid);
        byte[] e = ext.toByteArray();
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.writeBytes(new byte[] {0x02, 0x01, 0x01});   // messageID INTEGER 1
        msg.write(0x77);                     // [APPLICATION 23] ExtendedRequest (constructed)
        msg.write(e.length);
        msg.writeBytes(e);
        byte[] m = msg.toByteArray();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(0x30);
        all.write(m.length);
        all.writeBytes(m);
        return all.toByteArray();
    }

    /**
     * SAF: LDAPMessage gövdesinden (dış SEQUENCE başlığı hariç) ExtendedResponse sonuç kodu. Mesaj kimliği 1 olmalı (0 =
     * istenmemiş "Notice of Disconnection" → başarısızlık). Okunamazsa {@code -1}.
     */
    static int ldapExtendedResultCode(byte[] b) {
        try {
            int p = 0;
            if ((b[p++] & 0xFF) != 0x02) return -1;   // messageID INTEGER
            int idLen = b[p++] & 0xFF;
            if (idLen < 1 || idLen > 4) return -1;
            long id = 0;
            for (int i = 0; i < idLen; i++) id = (id << 8) | (b[p++] & 0xFF);
            if (id != 1) return -1;
            if ((b[p++] & 0xFF) != 0x78) return -1;   // [APPLICATION 24] ExtendedResponse
            int[] lp = berLength(b, p);
            if (lp == null) return -1;
            p = lp[1];
            if ((b[p++] & 0xFF) != 0x0A) return -1;   // resultCode ENUMERATED
            int rcLen = b[p++] & 0xFF;
            if (rcLen < 1 || rcLen > 4) return -1;
            int rc = 0;
            for (int i = 0; i < rcLen; i++) rc = (rc << 8) | (b[p++] & 0xFF);
            return rc;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** BER uzunluğu (kısa ya da en çok 4 baytlık uzun biçim) — dizi içinden: {değer, sonraki konum}. */
    private static int[] berLength(byte[] b, int p) {
        int first = b[p++] & 0xFF;
        if (first < 0x80) return new int[] {first, p};
        int n = first & 0x7F;
        if (n < 1 || n > 4) return null;
        int v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (b[p++] & 0xFF);
        return v < 0 ? null : new int[] {v, p};
    }

    private static int readBerLength(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) throw new java.io.EOFException("LDAP: bağlantı kapandı");
        if (first < 0x80) return first;
        int n = first & 0x7F;
        if (n < 1 || n > 4) throw new StartTlsException("LDAP: geçersiz uzunluk");
        int v = 0;
        for (int i = 0; i < n; i++) {
            int x = in.read();
            if (x < 0) throw new java.io.EOFException("LDAP: bağlantı kapandı");
            v = (v << 8) | x;
        }
        return v;
    }

    // ── yardımcılar ──────────────────────────────────────────────────

    /**
     * Bir satır okur ({@code \n}'e kadar; {@code \r} atılır). Bayt bayt okur (TLS baytlarını tampona almaz). Satır
     * {@link #MAX_LINE_BYTES}'ı aşarsa {@link StartTlsException}; bağlantı satır ortasında kapanırsa EOF.
     */
    public static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int i = 0; i <= MAX_LINE_BYTES; i++) {
            int c = in.read();
            if (c < 0) throw new java.io.EOFException("bağlantı kapandı");
            if (c == '\n') {
                byte[] raw = b.toByteArray();
                int n = raw.length;
                if (n > 0 && raw[n - 1] == '\r') n--;
                return new String(raw, 0, n, StandardCharsets.ISO_8859_1);
            }
            b.write(c);
        }
        throw new StartTlsException("satır çok uzun");
    }

    private static int parseCode(String line) {
        int v = 0;
        for (int i = 0; i < 3; i++) {
            char c = line.charAt(i);
            if (c < '0' || c > '9') return -1;
            v = v * 10 + (c - '0');
        }
        return v;
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static void send(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}
