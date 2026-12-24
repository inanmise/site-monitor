package com.sitemonitor.service.dbquery;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Okuma kopyası / yüksek erişilebilirlik ayarları (2026-12-24, V-A):
 *
 * <ul>
 *   <li>{@code extraHosts} — PostgreSQL ve Oracle (yalnız SERVICE kipi) için ek {@code host:port} listesi (≤
 *       {@link #MAX_EXTRA_HOSTS}). Her ad SsrfGuard'dan geçer; bağlantı doğrulanan IP'ye kilitlenir (ad yeniden
 *       çözülmez).</li>
 *   <li>{@code targetServerType} — yalnız PostgreSQL: any | primary | preferSecondary | secondary.</li>
 *   <li>{@code mssqlReadOnlyIntent} — yalnız MSSQL: {@code applicationIntent=ReadOnly} (null = açık, bugünkü davranış).</li>
 *   <li>{@code mssqlMultiSubnetFailover} — yalnız MSSQL: adın doğrulanan adreslerinden ulaşılanı seç
 *       ({@code multiSubnetFailover=true}).</li>
 * </ul>
 */
public record DbConnectionHa(List<HostPort> extraHosts, String targetServerType, Boolean mssqlReadOnlyIntent,
                             boolean mssqlMultiSubnetFailover) {

    public static final int MAX_EXTRA_HOSTS = 4;
    public static final List<String> TARGET_SERVER_TYPES = List.of("any", "primary", "preferSecondary", "secondary");
    public static final DbConnectionHa NONE = new DbConnectionHa(List.of(), null, null, false);

    public DbConnectionHa {
        extraHosts = extraHosts == null ? List.of() : List.copyOf(extraHosts);
    }

    /** {@code applicationIntent=ReadOnly} gönderilsin mi (null = evet; yalnız açıkça false kapatır). */
    public boolean readOnlyIntent() {
        return !Boolean.FALSE.equals(mssqlReadOnlyIntent);
    }

    /** Geçerli hedef sunucu türü (bilinmeyen / boş = null — sürücü varsayılanı "any"). */
    public String effectiveTargetServerType() {
        if (targetServerType == null) return null;
        for (String t : TARGET_SERVER_TYPES) if (t.equalsIgnoreCase(targetServerType.trim())) return t;
        return null;
    }

    /** Ek sunucu (ad ya da IP literali + port). */
    public record HostPort(String host, int port) {
        @Override
        public String toString() {
            return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
    }

    /**
     * Saklanan CSV'yi okur ({@code host:port, host:port}; IPv6 köşeli parantezle). Okuma GEVŞEKTİR — bozuk parça atlanır,
     * en çok {@link #MAX_EXTRA_HOSTS} öğe; kayıt doğrulaması {@link #parseStrict} ile yapılır. Port yoksa {@code defaultPort}.
     */
    public static List<HostPort> parseLenient(String csv, int defaultPort) {
        List<HostPort> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        for (String part : csv.split(",", MAX_EXTRA_HOSTS * 4 + 1)) {
            if (out.size() >= MAX_EXTRA_HOSTS) break;
            HostPort hp = parseOne(part, defaultPort);
            if (hp != null) out.add(hp);
        }
        return out;
    }

    /** Sıkı okuma: hatalı parça → {@link IllegalArgumentException} (ileti Türkçe/İngilizce çağıranda kurulur). */
    public static List<HostPort> parseStrict(String csv, int defaultPort) {
        List<HostPort> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        String[] parts = csv.split(",", -1);
        if (parts.length > MAX_EXTRA_HOSTS) throw new IllegalArgumentException("too_many");
        for (String part : parts) {
            if (part.isBlank()) throw new IllegalArgumentException("empty");
            HostPort hp = parseOne(part, defaultPort);
            if (hp == null) throw new IllegalArgumentException("invalid:" + part.trim());
            out.add(hp);
        }
        return out;
    }

    /** Listeyi saklama biçimine çevirir (boş = null). */
    public static String format(List<HostPort> hosts) {
        if (hosts == null || hosts.isEmpty()) return null;
        StringBuilder b = new StringBuilder();
        for (HostPort h : hosts) {
            if (b.length() > 0) b.append(',');
            b.append(h);
        }
        return b.toString();
    }

    static HostPort parseOne(String raw, int defaultPort) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 300) return null;
        String host;
        String portPart = null;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 2) return null;
            host = s.substring(1, close);
            String rest = s.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) return null;
                portPart = rest.substring(1);
            }
        } else {
            int c = s.indexOf(':');
            if (c >= 0 && s.indexOf(':', c + 1) >= 0) return null;   // köşeli parantezsiz IPv6 belirsiz
            host = c >= 0 ? s.substring(0, c) : s;
            portPart = c >= 0 ? s.substring(c + 1) : null;
        }
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) return null;
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '-' || ch == ':' || ch == '_';
            if (!ok) return null;
        }
        int port = defaultPort;
        if (portPart != null) {
            if (portPart.isEmpty() || portPart.length() > 5) return null;
            for (int i = 0; i < portPart.length(); i++) if (portPart.charAt(i) < '0' || portPart.charAt(i) > '9') return null;
            port = Integer.parseInt(portPart);
        }
        if (port < 1 || port > 65535) return null;
        return new HostPort(host, port);
    }
}
