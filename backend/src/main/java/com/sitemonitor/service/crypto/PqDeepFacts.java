package com.sitemonitor.service.crypto;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Derin PQ ölçümünün (2026-12-24, kuantum geçişi paket K-A) saf parçaları: düğüm (yük dengeleyici arkasındaki IP) sonucu
 * biçimi, düğüm seviyesi ve saklanan JSON'lardan {@link PqcReadiness.Deep} üretimi.
 *
 * <p>Düğüm seviyesi YALNIZ anahtar değişimi ölçümünden gelir (zincir bütün düğümlerde aynı sertifikadan okunur, düğüm
 * başına yeniden okunmaz): TLS 1.3 yok, PQ yok ya da büyük ClientHello düşürülüyor → {@code RISK}; PQ var → {@code READY};
 * ölçülemedi → {@code UNKNOWN}. Ulaşılamayan bir düğüm asla "hazır" değildir.
 */
public final class PqDeepFacts {

    /** Her adres ölçüldü. */
    public static final String N_OK = "ok";
    /** Bütçe doldu, bazı adresler ölçülmedi (UNKNOWN). */
    public static final String N_PARTIAL = "partial";
    /** Kayıt vekilden geçiyor: vekil tek bir uca bağlanır, IP başına sonda yapılamaz. */
    public static final String N_PROXY = "proxy";
    /** Tek adres var (yük dengeleyici düğümü listelenemez). */
    public static final String N_SINGLE = "single";
    /** Ad çözülemedi. */
    public static final String N_UNRESOLVED = "unresolved";
    /** Güvenlik politikası (SSRF) adresleri engelledi. */
    public static final String N_BLOCKED = "blocked";

    public static final List<String> NODE_STATUSES = List.of(N_OK, N_PARTIAL, N_PROXY, N_SINGLE, N_UNRESOLVED,
            N_BLOCKED);

    /** IP başına sondanın üst sınırı (ilk 8 A/AAAA kaydı). */
    public static final int MAX_NODES = 8;

    /** Derin ölçüm bundan eskiyse hazırlık hükmünde kullanılmaz (günlük iş birkaç gün aksasa bile tazelik korunur). */
    public static final int DEEP_MAX_AGE_DAYS = 8;

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private PqDeepFacts() {}

    /**
     * Tek düğüm.
     *
     * @param ip     düğüm adresi
     * @param tls13  TLS 1.3 (null = bilinmiyor)
     * @param kex    {@link PqKeyExchangeProbe.Result} adı
     * @param group  seçilen grup (null = yok)
     * @param compat büyük ClientHello uyumu (null = ölçülmedi)
     * @param level  {@code READY} / {@code RISK} / {@code UNKNOWN}
     */
    public record Node(String ip, Boolean tls13, String kex, String group, String compat, String level) {

        public Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ip", ip);
            m.put("tls13", tls13);
            m.put("kex", kex);
            m.put("group", group);
            m.put("compat", compat);
            m.put("level", level);
            return m;
        }
    }

    /**
     * Düğüm ölçümü.
     *
     * @param status {@link #NODE_STATUSES} üyesi
     * @param total  çözülen adres sayısı (≤ {@link #MAX_NODES}; ölçülmeyen de sayılır)
     * @param nodes  ölçülen düğümler (bütçe dolunca kalanlar {@code UNKNOWN})
     */
    public record Nodes(String status, int total, List<Node> nodes) {

        public Nodes {
            status = NODE_STATUSES.contains(status) ? status : N_UNRESOLVED;
            nodes = nodes == null ? List.of() : List.copyOf(nodes.subList(0, Math.min(nodes.size(), MAX_NODES)));
            total = Math.max(0, Math.min(total, MAX_NODES));
        }

        public static Nodes of(String status) {
            return new Nodes(status, 0, List.of());
        }

        public long count(String level) {
            return nodes.stream().filter(n -> level.equals(n.level())).count();
        }

        /** Satır hükmüne girer mi: en az iki düğüm ölçülmeye çalışıldı. */
        public boolean counts() {
            return (N_OK.equals(status) || N_PARTIAL.equals(status)) && nodes.size() >= 2;
        }

        public String json() {
            List<Map<String, Object>> list = new ArrayList<>(nodes.size());
            for (Node n : nodes) list.add(n.asMap());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("v", 1);
            m.put("st", status);
            m.put("total", total);
            m.put("nodes", list);
            return JSON.writeValueAsString(m);
        }

        public Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status);
            m.put("total", total);
            m.put("ready", count(PqcReadiness.READY));
            m.put("risk", count(PqcReadiness.RISK));
            m.put("unknown", count(PqcReadiness.UNKNOWN));
            List<Map<String, Object>> list = new ArrayList<>(nodes.size());
            for (Node n : nodes) list.add(n.asMap());
            m.put("nodes", Collections.unmodifiableList(list));
            return m;
        }

        /** Saklanan JSON'u okur; okunamayan → null. */
        public static Nodes parse(String json) {
            if (json == null || json.isBlank() || json.length() > 8000) return null;
            try {
                JsonNode n = JSON.readTree(json);
                if (n == null || !n.isObject() || n.path("v").asInt(0) != 1) return null;
                String st = n.path("st").asString("");
                if (!NODE_STATUSES.contains(st)) return null;
                List<Node> list = new ArrayList<>();
                JsonNode arr = n.path("nodes");
                if (arr.isArray()) {
                    for (int i = 0; i < arr.size() && i < MAX_NODES; i++) {
                        JsonNode x = arr.get(i);
                        JsonNode t = x.path("tls13");
                        list.add(new Node(text(x, "ip"), t.isBoolean() ? t.asBoolean() : null, text(x, "kex"),
                                text(x, "group"), text(x, "compat"), level(text(x, "level"))));
                    }
                }
                return new Nodes(st, n.path("total").asInt(list.size()), list);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.path(key);
        if (!v.isString()) return null;
        String s = v.asString();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }

    private static String level(String s) {
        return PqcReadiness.READY.equals(s) || PqcReadiness.RISK.equals(s) ? s : PqcReadiness.UNKNOWN;
    }

    /** SAF: bir düğümün sondası → düğüm seviyesi. */
    public static String nodeLevel(PqKeyExchangeProbe.Detail d) {
        if (d == null) return PqcReadiness.UNKNOWN;
        if (Boolean.FALSE.equals(d.tls13())) return PqcReadiness.RISK;
        if (PqKeyExchangeProbe.COMPAT_FAILED.equals(d.helloCompat())) return PqcReadiness.RISK;
        if (d.result() == PqKeyExchangeProbe.Result.SUPPORTED) return PqcReadiness.READY;
        if (d.result() == PqKeyExchangeProbe.Result.NOT_SUPPORTED && Boolean.TRUE.equals(d.tls13())) {
            return PqcReadiness.RISK;
        }
        return PqcReadiness.UNKNOWN;
    }

    /** SAF: düğüm sondası → {@link Node}. */
    public static Node node(String ip, PqKeyExchangeProbe.Detail d) {
        if (d == null) return new Node(ip, null, PqKeyExchangeProbe.Result.UNKNOWN.name(), null, null, PqcReadiness.UNKNOWN);
        return new Node(ip, d.tls13(), d.result().name(), d.group(), d.helloCompat(), nodeLevel(d));
    }

    /**
     * Saklanan derin ölçümden hazırlık gerçekleri. Ölçüm yok / okunamıyor / {@link #DEEP_MAX_AGE_DAYS} günden eski →
     * {@link PqcReadiness.Deep#NONE} (hüküm paket K-A öncesiyle aynı).
     *
     * @param measuredAt UTC zaman damgası (yyyy-MM-ddTHH:mm:ss[...][Z])
     */
    public static PqcReadiness.Deep deep(String groupsJson, String nodesJson, String measuredAt, Instant now) {
        if (!fresh(measuredAt, now)) return PqcReadiness.Deep.NONE;
        return deepOf(PqGroupMatrix.Result.parse(groupsJson), Nodes.parse(nodesJson));
    }

    /** SAF: ölçülmüş matris + düğümler → hazırlık gerçekleri (toplu tarama / tedarikçi anlık ölçümü; yaş denetimi yok). */
    public static PqcReadiness.Deep deepOf(PqGroupMatrix.Result g, Nodes n) {
        boolean draftOnly = g != null && g.draftOnly();
        if (n == null || !n.counts()) return new PqcReadiness.Deep(draftOnly, 0, 0, 0);
        long unknown = n.count(PqcReadiness.UNKNOWN) + Math.max(0, n.total() - n.nodes().size());
        return new PqcReadiness.Deep(draftOnly, n.total(), (int) n.count(PqcReadiness.RISK), (int) unknown);
    }

    /** Ölçüm zamanı okunabilir ve {@link #DEEP_MAX_AGE_DAYS} günden yeni mi (gelecekteki zaman da kabul — saat kayması). */
    public static boolean fresh(String measuredAt, Instant now) {
        Instant at = parseInstant(measuredAt);
        if (at == null || now == null) return false;
        return !at.isBefore(now.minus(Duration.ofDays(DEEP_MAX_AGE_DAYS)));
    }

    /** UTC zaman damgası okuyucu (bölgesiz = UTC); okunamaz → null. */
    public static Instant parseInstant(String s) {
        if (s == null || s.isBlank() || s.length() > 40) return null;
        String v = s.trim();
        try {
            if (v.endsWith("Z") || v.endsWith("z")) return Instant.parse(v.toUpperCase(Locale.ROOT));
            return LocalDateTime.parse(v).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
