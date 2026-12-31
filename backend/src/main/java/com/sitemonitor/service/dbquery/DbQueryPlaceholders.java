package com.sitemonitor.service.dbquery;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Sorgudaki zaman yer tutucuları (V-C, 2026-12-31): {@code :last_run}, {@code :last_ok_run}, {@code :today_start},
 * {@code :now}, {@code :window_start}. SAF — veritabanına dokunmaz.
 *
 * <p>Tarama {@link SqlLexer} belirteçleri üzerindedir (yorum, dize, tırnaklı ad içindeki {@code :x} sayılmaz): bir
 * {@code :} sembolünün HEMEN ardından (boşluksuz) bir sözcük gelirse ve {@code :} hemen öncesinde {@code :}, {@code [}, {@code ]},
 * {@code )}, sözcük, tırnaklı ad ya da sayı YOKSA bu bir yer tutucudur — {@code x::date} (PostgreSQL dönüşümü),
 * {@code arr[lo:hi]}, {@code arr[:hi]} ve {@code a:b} yer tutucu sayılmaz. Bilinen ad → {@link Occurrence}, bilinmeyen ad → denetim
 * reddi ({@code SQL_UNKNOWN_PLACEHOLDER}).
 *
 * <p>Değerler JDBC parametresi olarak bağlanır, METNE ASLA eklenmez ({@link #forExecution}). Değerler
 * {@code site.monitor.dbquery.local-timezone} saat dilimindeki duvar saatidir ({@link LocalDateTime}).
 */
public final class DbQueryPlaceholders {

    public static final String LAST_RUN = "last_run";
    public static final String LAST_OK_RUN = "last_ok_run";
    public static final String TODAY_START = "today_start";
    public static final String NOW = "now";
    public static final String WINDOW_START = "window_start";

    /** Bilinen adlar — sıra kalıcı (UI ipucu ve testler okur). */
    public static final List<String> NAMES = List.of(LAST_RUN, LAST_OK_RUN, TODAY_START, NOW, WINDOW_START);

    /** Bir sorguda en çok kaç yer tutucu (her biri bir JDBC parametresi). */
    public static final int MAX_OCCURRENCES = 50;

    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    private DbQueryPlaceholders() {}

    /** Bir yer tutucu geçişi: ad (küçük harf), {@code :} konumu ve bitiş (hariç). */
    public record Occurrence(String name, int start, int end) {}

    /** Tarama sonucu: bilinen geçişler (kaynak sırasıyla) ve ilk bilinmeyen ad (yoksa null). */
    public record Scan(List<Occurrence> occurrences, String unknownName, int unknownPos) {
        public boolean any() { return !occurrences.isEmpty(); }
        public boolean hasUnknown() { return unknownName != null; }
        /** Sorgunun kullandığı adlar (tekil, ilk görülme sırasıyla). */
        public List<String> names() {
            List<String> out = new ArrayList<>();
            for (Occurrence o : occurrences) if (!out.contains(o.name())) out.add(o.name());
            return out;
        }
    }

    private static final Scan NONE = new Scan(List.of(), null, -1);

    /** Sorguyu tarar. Sözcük çözümleyici hata verirse (kapanmamış dize …) boş döner — denetim zaten reddeder. */
    public static Scan scan(String sql, DbType type) {
        if (sql == null || sql.indexOf(':') < 0 || type == null) return NONE;
        SqlLexer.Lexed lx = SqlLexer.lex(sql, type);
        if (lx.error() != null) return NONE;
        List<SqlLexer.Token> t = lx.tokens();
        List<Occurrence> out = new ArrayList<>();
        for (int i = 0; i + 1 < t.size(); i++) {
            SqlLexer.Token c = t.get(i);
            if (!c.isSymbol(':')) continue;
            SqlLexer.Token next = t.get(i + 1);
            if (next.kind() != SqlLexer.Kind.WORD || next.start() != c.end()) continue;
            if (i > 0) {
                SqlLexer.Token prev = t.get(i - 1);
                if (prev.end() == c.start() && (prev.isSymbol(':') || prev.isSymbol('[') || prev.isSymbol(']') || prev.isSymbol(')')
                        || prev.kind() == SqlLexer.Kind.WORD || prev.kind() == SqlLexer.Kind.QUOTED
                        || prev.kind() == SqlLexer.Kind.NUMBER)) continue;
            }
            String name = next.text().toLowerCase(Locale.ROOT);
            if (!NAMES.contains(name)) return new Scan(List.of(), next.text(), c.start());
            if (out.size() >= MAX_OCCURRENCES) return new Scan(List.of(), next.text(), c.start());
            out.add(new Occurrence(name, c.start(), next.end()));
            i++;
        }
        return out.isEmpty() ? NONE : new Scan(List.copyOf(out), null, -1);
    }

    /**
     * Denetimin göreceği metin: her yer tutucu AYNI UZUNLUKTA bir sayıyla ({@code 1…1}) değişir — satır / sütun
     * konumları kaynakla aynı kalır, ayrıştırıcı bir sabit görür. Yer tutucusuz metin aynen döner.
     */
    public static String forGuard(String sql, Scan scan) {
        if (scan == null || !scan.any()) return sql;
        StringBuilder sb = new StringBuilder(sql);
        for (Occurrence o : scan.occurrences()) {
            for (int k = o.start(); k < o.end(); k++) sb.setCharAt(k, '1');
        }
        return sb.toString();
    }

    /** Çalıştırılacak metin + parametre sırası. */
    public record Execution(String sql, List<String> order) {}

    /**
     * Çalıştırılacak metin: yer tutucular {@code ?} olur; PostgreSQL'de metindeki diğer çıplak {@code ?} sembolleri
     * (JSON işleçleri) {@code ??} olarak kaçar (pgjdbc PreparedStatement kuralı). Dize / yorum içindeki {@code ?}
     * dokunulmaz (sürücüler onları parametre saymaz).
     */
    public static Execution forExecution(String sql, DbType type, Scan scan) {
        if (scan == null || !scan.any()) return new Execution(sql, List.of());
        List<int[]> qmarks = new ArrayList<>();
        if (type == DbType.POSTGRESQL) {
            SqlLexer.Lexed lx = SqlLexer.lex(sql, type);
            for (SqlLexer.Token tk : lx.tokens()) if (tk.isSymbol('?')) qmarks.add(new int[]{tk.start()});
        }
        StringBuilder sb = new StringBuilder(sql.length() + 8);
        List<String> order = new ArrayList<>();
        int pos = 0, qi = 0, oi = 0;
        List<Occurrence> occ = scan.occurrences();
        while (pos < sql.length()) {
            int nextQ = qi < qmarks.size() ? qmarks.get(qi)[0] : Integer.MAX_VALUE;
            int nextO = oi < occ.size() ? occ.get(oi).start() : Integer.MAX_VALUE;
            if (nextQ == Integer.MAX_VALUE && nextO == Integer.MAX_VALUE) { sb.append(sql, pos, sql.length()); break; }
            if (nextQ < nextO) {
                sb.append(sql, pos, nextQ).append("??");
                pos = nextQ + 1;
                qi++;
            } else {
                Occurrence o = occ.get(oi);
                sb.append(sql, pos, o.start()).append('?');
                order.add(o.name());
                pos = o.end();
                oi++;
            }
        }
        return new Execution(sb.toString(), List.copyOf(order));
    }

    private static final DateTimeFormatter PLAN_ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT);

    /**
     * YALNIZ maliyet ön kontrolü (EXPLAIN / SHOWPLAN — sorgu ÇALIŞTIRILMAZ) için metin: her yer tutucu, kodun ürettiği
     * türlü bir zaman sabitiyle değişir ({@code CAST('…' AS timestamp | DATETIME | datetime2)}). Değer metne yalnız burada
     * girer ve sabit rakam / tire / iki nokta dışında karakter taşımaz; çalıştırma her zaman bağlı parametredir
     * ({@link #forExecution}). Sabit {@code )} ile biter — ardından gelen bir dize sabitiyle birleşemez. Yer tutucusuz
     * metin aynen döner.
     *
     * <p>İnceleme 2026-12-31: plan okuması yer tutuculu sorguda hiç yapılmıyordu ("okunamaz") — sorguya
     * {@code AND :now IS NOT NULL} eklemek yöneticinin BLOCK maliyet sınırını atlatıyordu.
     */
    public static String forPlan(String sql, DbType type, Scan scan, Values v) {
        if (scan == null || !scan.any()) return sql;
        StringBuilder sb = new StringBuilder(sql.length() + scan.occurrences().size() * 40);
        int pos = 0;
        for (Occurrence o : scan.occurrences()) {
            LocalDateTime t = v == null ? null : v.values().get(o.name());
            if (t == null) t = LocalDateTime.now(ZoneId.of("Europe/Istanbul"));
            sb.append(sql, pos, o.start()).append(planLiteral(type, t));
            pos = o.end();
        }
        sb.append(sql, pos, sql.length());
        return sb.toString();
    }

    private static String planLiteral(DbType type, LocalDateTime t) {
        return switch (type == null ? DbType.POSTGRESQL : type) {
            case MSSQL -> "CAST('" + PLAN_ISO.format(t) + "' AS datetime2)";
            case MYSQL -> "CAST('" + SHOW.format(t) + "' AS DATETIME)";
            default -> "CAST('" + SHOW.format(t) + "' AS timestamp)";
        };
    }

    /** Çözülmüş değerler (yerel duvar saati) + açıklama kaynakları. */
    public record Values(Map<String, LocalDateTime> values, boolean lastRunFallback, boolean lastOkFallback) {
        /** Ekranda / postada gösterilecek "ad = değer" çiftleri — yalnız sorgunun kullandığı adlar. */
        public Map<String, String> shown(List<String> used) {
            Map<String, String> out = new LinkedHashMap<>();
            for (String n : used) {
                LocalDateTime v = values.get(n);
                if (v != null) out.put(n, SHOW.format(v));
            }
            return out;
        }
    }

    /**
     * Değerleri çözer. {@code lastRunStart} / {@code lastOkStart} yoksa (ilk çalıştırma) {@code :window_start} kullanılır.
     * {@code intervalSeconds} = izlemenin etkin aralığı (null / ≤ 0 → 300 sn).
     */
    public static Values resolve(Instant now, ZoneId zone, Integer intervalSeconds, Instant lastRunStart,
                                 Instant lastOkStart) {
        ZoneId z = zone == null ? ZoneId.of("Europe/Istanbul") : zone;
        long iv = intervalSeconds == null || intervalSeconds <= 0 ? 300L : intervalSeconds;
        Instant window = now.minusSeconds(iv);
        LocalDateTime nowL = LocalDateTime.ofInstant(now, z);
        Map<String, LocalDateTime> m = new LinkedHashMap<>();
        m.put(NOW, nowL);
        m.put(WINDOW_START, LocalDateTime.ofInstant(window, z));
        m.put(TODAY_START, LocalDate.ofInstant(now, z).atStartOfDay());
        m.put(LAST_RUN, LocalDateTime.ofInstant(lastRunStart == null ? window : lastRunStart, z));
        m.put(LAST_OK_RUN, LocalDateTime.ofInstant(lastOkStart == null ? window : lastOkStart, z));
        return new Values(m, lastRunStart == null, lastOkStart == null);
    }

    /** Parametre değerleri (çalıştırma sırasıyla). */
    public static List<LocalDateTime> bind(Execution ex, Values v) {
        List<LocalDateTime> out = new ArrayList<>(ex.order().size());
        for (String n : ex.order()) out.add(v.values().get(n));
        return out;
    }

    /** Postada / alarm bağlamında tek satır: "last_run = 2026-12-31 10:00:00 · now = …". */
    public static String windowText(Map<String, String> shown) {
        if (shown == null || shown.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : shown.entrySet()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(':').append(e.getKey()).append(" = ").append(e.getValue());
        }
        return sb.toString();
    }
}
