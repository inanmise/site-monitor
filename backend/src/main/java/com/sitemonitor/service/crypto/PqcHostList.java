package com.sitemonitor.service.crypto;

import java.net.IDN;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Toplu kuantum taraması / tedarikçi listesi girdisi (2026-12-11, kuantum geçişi paket B) — SAF ayrıştırıcı. Kullanıcının
 * yapıştırdığı (ya da .txt / .csv dosyasından okunan) metni satır satır {@code host[:port]} girdilerine çevirir; her
 * hatalı satır NEDENİYLE döner (sessiz atlama yok). İstemci önizlemesi ({@code pqcBulkModel.parseHostList}) aynı kuralı
 * uygular — tek doğruluk tablosu {@code PqcHostListTest.TABLE}.
 *
 * <p>Kurallar (her satır en çok {@value #MAX_LINE_CHARS} karakter, düz tarama — düzenli ifade yok):
 * <ul>
 *   <li>boş satır ve {@code #} ile başlayan satır atlanır;</li>
 *   <li>CSV / TSV satırında ({@code , ; sekme}) İLK boş olmayan sütun alınır, çevreleyen tırnak atılır;</li>
 *   <li>{@code http://} / {@code https://} öneki atılır; başka bir şema, kullanıcı bilgisi ({@code @}) geçersizdir;</li>
 *   <li>yol / sorgu / parça ({@code / ? #}) kesilir; {@code :port} 1–65535 (yoksa 443);</li>
 *   <li>IPv6 desteklenmez ({@value #E_IPV6}), joker {@code *} geçersizdir ({@value #E_WILDCARD});</li>
 *   <li>ad IDN → ASCII (küçük harf); etiketler {@code [a-z0-9-]}, 1–63, tire ile başlamaz / bitmez; tamamı ≤ 253;
 *       yalnız rakam ve noktadan oluşan ad 4 sekizlili IPv4 olmalı;</li>
 *   <li>aynı {@code host:port} bir kez sayılır (tekrarlar sayılır, hata değildir);</li>
 *   <li>en çok {@value #MAX_HOSTS} geçerli girdi; fazlası {@value #E_LIMIT}.</li>
 * </ul>
 *
 * <p><b>Tür (2026-12-24, paket K-B).</b> Her girdinin bir türü vardır ({@link #KINDS}): {@code tls} (varsayılan),
 * {@code ssh} ({@code ssh://ad[:port]} ya da düz {@code ad:22}; varsayılan port 22 — kimlik doğrulama YOK, yalnız anahtar
 * değişimi listesi okunur) ve {@code mail} ({@code mx:alan.adı} — MX kayıtları aranır, her MX sunucusunda port 25 STARTTLS;
 * port yazılamaz, IP adresi geçersizdir). {@code https://ad:22} açıkça TLS'tir. Tekrar anahtarı türe göredir
 * ({@link Entry#key()}).
 */
public final class PqcHostList {

    /** Bir taramadaki / tek eklemedeki en çok geçerli ana bilgisayar (üçüncü taraf ana bilgisayarlara trafik — sınırlı). */
    public static final int MAX_HOSTS = 200;
    /** Girdinin en çok karakteri (aşarsa istek reddedilir, kısmi okuma yok). */
    public static final int MAX_INPUT_CHARS = 64_000;
    /** En çok satır (fazlası okunmaz; yanıtta belirtilir). */
    public static final int MAX_LINES = 2_000;
    public static final int MAX_LINE_CHARS = 300;
    public static final int DEFAULT_PORT = 443;
    public static final int SSH_PORT = 22;
    public static final int SMTP_PORT = 25;

    public static final String KIND_TLS = "tls";
    public static final String KIND_SSH = "ssh";
    public static final String KIND_MAIL = "mail";
    /** Girdi türleri (kalıcı; arayüz {@code pqb.kind.<tür>}). */
    public static final List<String> KINDS = List.of(KIND_TLS, KIND_SSH, KIND_MAIL);

    public static final String E_INVALID_HOST = "INVALID_HOST";
    public static final String E_INVALID_PORT = "INVALID_PORT";
    public static final String E_IPV6 = "IPV6_UNSUPPORTED";
    public static final String E_WILDCARD = "WILDCARD";
    public static final String E_LINE_TOO_LONG = "LINE_TOO_LONG";
    public static final String E_LIMIT = "LIMIT";

    /** Hata kodları (kalıcı; arayüz {@code pqb.err.<KOD>}). */
    public static final List<String> ERROR_CODES = List.of(E_INVALID_HOST, E_INVALID_PORT, E_IPV6, E_WILDCARD,
            E_LINE_TOO_LONG, E_LIMIT);

    public record Entry(int line, String host, int port, String kind) {
        /** TLS girdisi (paket B biçimi). */
        public Entry(int line, String host, int port) { this(line, host, port, KIND_TLS); }
        public String key() { return keyOf(kind, host, port); }
    }

    public record LineError(int line, String text, String code) {}

    /** @param linesTruncated {@value #MAX_LINES} satırdan fazlası okunmadı */
    public record Parsed(List<Entry> entries, List<LineError> errors, int duplicates, boolean linesTruncated) {}

    /** Tek bir satırın sonucu: girdi ya da hata kodu (null + null = atlanan satır). */
    public record One(String host, int port, String error, String kind) {
        /** TLS sonucu (paket B biçimi). */
        public One(String host, int port, String error) { this(host, port, error, host == null ? null : KIND_TLS); }
        static One skip() { return new One(null, 0, null, null); }
        static One err(String code) { return new One(null, 0, code, null); }
        public boolean skipped() { return host == null && error == null; }
    }

    /** SAF: tekrar anahtarı — TLS {@code ad:port} (paket B ile aynı), SSH {@code ssh:ad:port}, e-posta {@code mx:ad}. */
    public static String keyOf(String kind, String host, int port) {
        if (KIND_SSH.equals(kind)) return "ssh:" + host + ":" + port;
        if (KIND_MAIL.equals(kind)) return "mx:" + host;
        return host + ":" + port;
    }

    private PqcHostList() {}

    public static Parsed parse(String text) {
        List<Entry> entries = new ArrayList<>();
        List<LineError> errors = new ArrayList<>();
        if (text == null || text.isEmpty()) return new Parsed(entries, errors, 0, false);
        Set<String> seen = new HashSet<>();
        int duplicates = 0;
        int lineNo = 0;
        int pos = 0;
        boolean truncated = false;
        int len = text.length();
        while (pos <= len) {
            int nl = text.indexOf('\n', pos);
            int end = nl < 0 ? len : nl;
            lineNo++;
            if (lineNo > MAX_LINES) { truncated = pos < len; break; }
            String raw = text.substring(pos, end);
            pos = end + 1;
            One one = parseLine(raw);
            if (one.skipped()) {
                if (nl < 0) break;
                continue;
            }
            String shown = clip(strip(raw));
            if (one.error() != null) {
                errors.add(new LineError(lineNo, shown, one.error()));
            } else {
                String key = keyOf(one.kind(), one.host(), one.port());
                if (!seen.add(key)) {
                    duplicates++;
                } else if (entries.size() >= MAX_HOSTS) {
                    errors.add(new LineError(lineNo, shown, E_LIMIT));
                } else {
                    entries.add(new Entry(lineNo, one.host(), one.port(), one.kind()));
                }
            }
            if (nl < 0) break;
        }
        return new Parsed(entries, errors, duplicates, truncated);
    }

    private static String clip(String s) {
        return s.length() <= 120 ? s : s.substring(0, 120) + "…";
    }

    /** SAF: tek satır → girdi / hata / atla. */
    public static One parseLine(String raw) {
        if (raw == null) return One.skip();
        String s = strip(raw);
        if (s.isEmpty() || s.startsWith("#")) return One.skip();
        if (s.length() > MAX_LINE_CHARS) return One.err(E_LINE_TOO_LONG);
        // CSV / TSV: ilk boş olmayan sütun
        if (s.indexOf(',') >= 0 || s.indexOf(';') >= 0 || s.indexOf('\t') >= 0) {
            String first = null;
            int start = 0;
            for (int i = 0; i <= s.length(); i++) {
                if (i == s.length() || s.charAt(i) == ',' || s.charAt(i) == ';' || s.charAt(i) == '\t') {
                    String cell = unquote(strip(s.substring(start, i)));
                    if (!cell.isEmpty()) { first = cell; break; }
                    start = i + 1;
                }
            }
            if (first == null) return One.skip();
            s = first;
        } else {
            s = unquote(s);
            if (s.isEmpty()) return One.skip();
        }
        String lower = s.toLowerCase(Locale.ROOT);
        String kind = null;                              // null = porta göre (22 → ssh, başka → tls)
        if (lower.startsWith("https://")) { s = s.substring(8); kind = KIND_TLS; }
        else if (lower.startsWith("http://")) { s = s.substring(7); kind = KIND_TLS; }
        else if (lower.startsWith("ssh://")) { s = s.substring(6); kind = KIND_SSH; }
        else if (lower.startsWith("mx:")) { s = strip(s.substring(3)); kind = KIND_MAIL; }
        else if (s.contains("://")) return One.err(E_INVALID_HOST);
        int cut = s.length();
        for (char c : new char[] {'/', '?', '#'}) {
            int i = s.indexOf(c);
            if (i >= 0) cut = Math.min(cut, i);
        }
        s = s.substring(0, cut);
        if (s.isEmpty()) return One.err(E_INVALID_HOST);
        if (s.indexOf('@') >= 0) return One.err(E_INVALID_HOST);
        if (s.startsWith("[")) return One.err(E_IPV6);
        int colons = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ':') colons++;
        if (colons > 1) return One.err(E_IPV6);
        if (KIND_MAIL.equals(kind) && colons > 0) return One.err(E_INVALID_PORT);   // MX denetimi hep port 25
        int port = KIND_SSH.equals(kind) ? SSH_PORT : KIND_MAIL.equals(kind) ? SMTP_PORT : DEFAULT_PORT;
        String host = s;
        if (colons == 1) {
            int c = s.indexOf(':');
            host = s.substring(0, c);
            String p = s.substring(c + 1);
            if (p.isEmpty() || p.length() > 5) return One.err(E_INVALID_PORT);
            int v = 0;
            for (int i = 0; i < p.length(); i++) {
                char ch = p.charAt(i);
                if (ch < '0' || ch > '9') return One.err(E_INVALID_PORT);
                v = v * 10 + (ch - '0');
            }
            if (v < 1 || v > 65535) return One.err(E_INVALID_PORT);
            port = v;
        }
        if (host.indexOf('*') >= 0) return One.err(E_WILDCARD);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return One.err(E_INVALID_HOST);
        String ascii;
        try {
            ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return One.err(E_INVALID_HOST);
        }
        if (!validHostname(ascii)) return One.err(E_INVALID_HOST);
        if (KIND_MAIL.equals(kind) && isIpv4Literal(ascii)) return One.err(E_INVALID_HOST);   // MX araması ada yapılır
        if (kind == null) kind = port == SSH_PORT ? KIND_SSH : KIND_TLS;
        return new One(ascii, port, null, kind);
    }

    private static boolean isIpv4Literal(String h) {
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) return false;
        }
        return true;
    }

    /**
     * Baştaki / sondaki görünmez karakterleri kırpar (2026-12-24, paket H). Java {@code strip()} ile JS {@code trim()} aynı
     * kümeyi kırpmaz (bölünmez boşluk / BOM / U+001C…) — web / Excel'den yapıştırılan satır bir tarafta geçerli, öbüründe
     * hatalıydı. TEK küme iki tarafta: {@link com.sitemonitor.service.dns.IpRanges#isTrimChar} = ön yüz
     * {@code ipRanges.js isTrimCode}.
     */
    static String strip(String s) {
        String c = com.sitemonitor.service.dns.IpRanges.clean(s);
        return c == null ? "" : c;
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return strip(s.substring(1, s.length() - 1));
        }
        return s;
    }

    /** SAF: küçük harfli ASCII ad (ya da IPv4) geçerli mi. */
    static boolean validHostname(String h) {
        if (h == null || h.isEmpty() || h.length() > 253) return false;
        boolean digitsAndDots = true;
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) { digitsAndDots = false; break; }
        }
        if (digitsAndDots) return validIpv4(h);
        if (h.indexOf('.') < 0) return false;   // tek etiketli ad (CSV başlığı "host", "localhost") ölçülmez
        int start = 0;
        for (int i = 0; i <= h.length(); i++) {
            if (i == h.length() || h.charAt(i) == '.') {
                int n = i - start;
                if (n < 1 || n > 63) return false;
                if (h.charAt(start) == '-' || h.charAt(i - 1) == '-') return false;
                for (int k = start; k < i; k++) {
                    char c = h.charAt(k);
                    boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
                    if (!ok) return false;
                }
                start = i + 1;
            }
        }
        return true;
    }

    static boolean validIpv4(String h) {
        String[] parts = h.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            if (p.length() > 1 && p.charAt(0) == '0') return false;
            int v = Integer.parseInt(p);
            if (v > 255) return false;
        }
        return true;
    }
}
