package com.sitemonitor.service.report.executive;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Aylık yönetici özetinin tamamı — ekran, e-posta ve PDF aynı nesneden beslenir.
 *
 * @param month         {@code YYYY-MM} (Europe/Istanbul takvim ayı)
 * @param monthLabel    Türkçe ay adı ("Eylül 2026") — posta/PDF; arayüz kendi dilinde biçimler
 * @param from          ayın başı (UTC ISO, dahil)
 * @param to            ayın sonu (UTC ISO, hariç)
 * @param complete      ay bitti mi (bu ay "devam ediyor" ise false)
 * @param generatedAt   üretim anı (UTC ISO)
 * @param source        {@code live} (canlı hesap) | {@code snapshot} (gönderilen raporun kaydı)
 * @param status        bölümlerin en kötü durumu ({@link SectionResult#STATUS_ORDER})
 * @param headline      üst şeridin tek satırlık hükümleri (her bölümün ilk hükmü, bölüm sırasıyla)
 * @param headlineKpis  üst şeridin gösterge kutuları (her bölümün {@code headline_kpi}'si)
 * @param sections      bölümler, {@link ExecutiveSummarySection#order()} sırasıyla
 * @param settings      hesapta kullanılan hedefler (erişilebilirlik hedefi, yenileme hedef süresi…)
 * @param scope         kapsam: kurum geneli ya da tek takım (2026-10-10). Eski kayıtlarda yok → {@link Scope#ORG}.
 */
public record ExecutiveSummary(
        String month,
        @JsonProperty("month_label") String monthLabel,
        String from,
        String to,
        boolean complete,
        @JsonProperty("generated_at") String generatedAt,
        String source,
        String status,
        List<SectionResult.Verdict> headline,
        @JsonProperty("headline_kpis") List<HeadlineKpi> headlineKpis,
        List<SectionResult> sections,
        Map<String, Object> settings,
        Scope scope,
        @JsonInclude(JsonInclude.Include.NON_NULL) Note note) {

    public static final String SOURCE_LIVE = "live";
    public static final String SOURCE_SNAPSHOT = "snapshot";

    /** Notsuz kurucu (2026-12-10 öncesi çağıranlar): {@code note} = null. */
    public ExecutiveSummary(String month, String monthLabel, String from, String to, boolean complete, String generatedAt,
                            String source, String status, List<SectionResult.Verdict> headline,
                            List<HeadlineKpi> headlineKpis, List<SectionResult> sections, Map<String, Object> settings,
                            Scope scope) {
        this(month, monthLabel, from, to, complete, generatedAt, source, status, headline, headlineKpis, sections, settings,
                scope, null);
    }

    /**
     * Yöneticinin ay notu (R2, 2026-12-10): kapsamı yapılandıran kişinin aya yazdığı açıklama. Yalnız dolu notta vardır;
     * posta, PDF ve ekran en üstte "Yöneticinin notu" olarak gösterir. Gönderilen ayın kaydı notu da saklar.
     */
    public record Note(String text, @JsonProperty("updated_by") String updatedBy,
                       @JsonProperty("updated_at") String updatedAt) {
        public boolean blank() { return text == null || text.isBlank(); }
    }

    public ExecutiveSummary {
        headline = headline == null ? List.of() : List.copyOf(headline);
        headlineKpis = headlineKpis == null ? List.of() : List.copyOf(headlineKpis);
        sections = sections == null ? List.of() : List.copyOf(sections);
        settings = settings == null ? Map.of() : settings;
        scope = scope == null ? Scope.ORG : scope;
    }

    /** Üst şerit göstergesi: hangi bölümden geldiği + göstergenin kendisi. */
    public record HeadlineKpi(String section, SectionResult.Kpi kpi) { }

    /**
     * Kapsam. {@code kind} = {@value #ORG_KIND} (kurum geneli) | {@value #TEAM_KIND} (tek takım). Takım kimliği kullanıcı
     * kimliği DEĞİLDİR ({@code UserRefWire} dokunmaz).
     */
    public record Scope(String kind, @JsonProperty("team_id") Long teamId, @JsonProperty("team_name") String teamName) {
        public static final String ORG_KIND = "org";
        public static final String TEAM_KIND = "team";
        public static final Scope ORG = new Scope(ORG_KIND, null, null);

        public static Scope team(Long teamId, String teamName) {
            return new Scope(TEAM_KIND, teamId, teamName);
        }

        public boolean isTeam() { return TEAM_KIND.equals(kind) && teamId != null; }
    }

    public ExecutiveSummary withSource(String s) {
        return new ExecutiveSummary(month, monthLabel, from, to, complete, generatedAt, s, status, headline,
                headlineKpis, sections, settings, scope, note);
    }

    /** Notu verilen not ile değiştirir (boş not = notsuz özet). */
    public ExecutiveSummary withNote(Note n) {
        Note v = n == null || n.blank() ? null : n;
        return new ExecutiveSummary(month, monthLabel, from, to, complete, generatedAt, source, status, headline,
                headlineKpis, sections, settings, scope, v);
    }

    /** Anahtarıyla bölüm (yoksa null). */
    public SectionResult section(String key) {
        for (SectionResult s : sections) if (s.key().equals(key)) return s;
        return null;
    }
}
