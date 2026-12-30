package com.sitemonitor.service.oncallroutine;

import com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException;
import com.sitemonitor.service.noc.NocType;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Nöbet rutini görevinin bağlı izlemesi (N-B, 2026-12-25) — SAF model + doğrulama. Görev başına isteğe bağlı TEK izleme:
 * {@code monitor: {type, id, auto_complete?}}; {@code type} = {@link NocType} anahtarının küçük harfli adı (12 tür: ssl,
 * ping, http, keyword, page, pagespeed, scripted, dns, port, domain, dbquery, heartbeat), {@code id} = izleme kimliği
 * (sertifika için envanter kaydı kimliği). Bağlantı yoksa görev bağsızdır ({@code null}) ve tel / kanonik JSON'a hiçbir
 * anahtar YAZILMAZ — eski şablonlar birebir. Katı okumada alan adlı 400 ({@code template.<bölüm>.<görev>.monitor[.<alan>]}),
 * esnek okumada bozuk bağ sessizce düşer.
 *
 * <p>{@code auto_complete} (yalnız açıkça true): takım ayarı da açıksa görev, izleme pencere içinde sağlıklı sonuç
 * bildirince SiteMonitor tarafından "yapıldı" işaretlenir. Kanıt / ölçüm / dört göz / sistem doğrulaması isteyen görevde ve
 * sertifika kaydında kullanılamaz (insan tiki gerekir). Sahiplik (izleme takımın mı, kaydeden görebiliyor mu) burada değil,
 * kayıtta {@link OnCallRoutineService#saveTemplate} denetler.
 */
public final class OnCallRoutineMonitorRef {

    private OnCallRoutineMonitorRef() {}

    /** Kalıcı tür anahtarları (ön yüz bu listeyi okur) — {@link NocType} sırasıyla. */
    public static final List<String> TYPES = typeKeys();

    /** Otomatik tamamlamaya uygun OLMAYAN türler (sertifika: zamanlanmış "sağlıklı kontrol" kavramı yok). */
    public static final List<String> NO_AUTO_COMPLETE_TYPES = List.of("ssl");

    public record Ref(String type, long id, boolean autoComplete) {
        public NocType nocType() {
            return NocType.parse(type);
        }

        /** Aynı izleme mi (otomatik tamamlama seçimi hariç). */
        public boolean sameMonitor(Ref o) {
            return o != null && type.equals(o.type) && id == o.id;
        }
    }

    private static List<String> typeKeys() {
        List<String> out = new java.util.ArrayList<>();
        for (NocType t : NocType.values()) out.add(t.name().toLowerCase(Locale.ROOT));
        return List.copyOf(out);
    }

    /**
     * {@code tm.get("monitor")} okuması. {@code blocksAuto} = görevin kalite tanımı insan tiki istiyor mu (kanıt, zorunlu
     * ölçüm, dört göz, sistem doğrulaması) — öyleyse {@code auto_complete} katıda 400, esnekte düşer.
     */
    static Ref parse(Map<?, ?> tm, String p, boolean strict, boolean blocksAuto) {
        Object raw = tm.get("monitor");
        if (raw == null) return null;
        String f = p + "monitor";
        if (!(raw instanceof Map<?, ?> mm)) {
            if (strict) throw field(f, "İzleme bağı nesne olmalı.", "The monitor link must be an object.");
            return null;
        }
        if (mm.isEmpty()) return null;
        Object ty = mm.get("type");
        String type = ty instanceof String s ? s.trim().toLowerCase(Locale.ROOT) : null;
        if (type == null || !TYPES.contains(type)) {
            if (strict) throw field(f + ".type", "İzleme türü tanınmadı.", "The monitor type is not recognised.");
            return null;
        }
        Object idRaw = mm.get("id");
        Long id = idRaw instanceof Number n && !(idRaw instanceof Double || idRaw instanceof Float)
                ? Long.valueOf(n.longValue()) : idRaw instanceof Double d && d == Math.rint(d) ? Long.valueOf(d.longValue()) : null;
        if (id == null && idRaw instanceof String s && s.trim().matches("\\d{1,18}")) id = Long.valueOf(s.trim());
        if (id == null || id <= 0) {
            if (strict) throw field(f + ".id", "İzleme kimliği geçersiz.", "The monitor id is not valid.");
            return null;
        }
        Object ac = mm.get("auto_complete");
        boolean auto = false;
        if (ac instanceof Boolean b) auto = b;
        else if (ac != null && strict) {
            throw field(f + ".auto_complete", "Açık / kapalı değeri bekleniyor.", "An on / off value is expected.");
        }
        if (auto && NO_AUTO_COMPLETE_TYPES.contains(type)) {
            if (strict) throw field(f + ".auto_complete", "Sertifika kayıtlarında otomatik tamamlama kullanılamaz.",
                    "Automatic completion is not available for certificate records.");
            auto = false;
        }
        if (auto && blocksAuto) {
            if (strict) throw field(f + ".auto_complete",
                    "Kanıt, zorunlu ölçüm, dört göz ya da sistem doğrulaması isteyen görev otomatik tamamlanamaz — bu görevde insan tiki gerekir.",
                    "A task that asks for evidence, a required measurement, four eyes or system verification cannot be completed automatically — it needs a person's tick.");
            auto = false;
        }
        return new Ref(type, id, auto);
    }

    /** Kalite tanımı insan tiki istiyor mu (otomatik tamamlamayı engeller). */
    static boolean blocksAuto(OnCallRoutineQuality.Quality q) {
        if (q == null) return false;
        return q.needsEvidence() || (q.measure() != null && q.measure().required()) || q.fourEyes() || q.verify() != null;
    }

    /** Tel / kanonik biçim — yalnız bağ varsa. */
    static void putWire(Map<String, Object> m, Ref r) {
        if (r == null) return;
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("type", r.type());
        o.put("id", r.id());
        if (r.autoComplete()) o.put("auto_complete", true);
        m.put("monitor", o);
    }

    static FieldValidationException field(String field, String tr, String en) {
        return OnCallRoutineTemplate.field(field, tr, en);
    }
}
