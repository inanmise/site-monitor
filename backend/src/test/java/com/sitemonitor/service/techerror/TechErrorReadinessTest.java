package com.sitemonitor.service.techerror;

import com.sitemonitor.service.techerror.TechErrorReadiness.Progress;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues.Values;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Doluluk ölçüsü (2026-12-25, UX paketi A). {@link #PROGRESS_TEMPLATE} ve {@link #PROGRESS_TABLE} istemcideki
 * {@code techErrorProgressModel.test.js} tarafından bu KAYNAKTAN okunur — Java ve JS aynı sonucu vermeli (tek doğruluk tablosu).
 * JSON metinleri tek tırnaklıdır (Java kaynağında kaçış yükü olmasın); iki taraf da {@code '} → {@code "} çevirir.
 *
 * <p>Tablo yarım saat aralığı, sırası ters aralık ya da geçersiz tarih İÇERMEZ: saklı raporda olamazlar (katı kayıt reddeder,
 * hoşgörülü okuma düşürür); düzenleyicinin taslağı onları sayar — bu bilinçli fark yalnız düzenlenirken görülür.
 */
class TechErrorReadinessTest {

    /** Rakam alanları (oran + değişim + toplam hesabı, muaf alan), özete gömülü bölüm, iki görsel yuvası, iki anomali bölümü. */
    static final String[][] PROGRESS_TEMPLATE = {
        { "{'lang':'tr','title':'{kanal} {ay} {yil}','sections':["
                + "{'id':'exec','kind':'summary','title':'Yönetici Özeti','lines':['Teknik hata {f:err} adettir.']},"
                + "{'id':'un','kind':'metrics','title':'Map','host':'exec','fields':[{'id':'unc','label':'Map adedi','type':'number'}]},"
                + "{'id':'fig','kind':'metrics','title':'Verileri','fields':["
                + "{'id':'tx','label':'Toplam işlem','type':'number'},"
                + "{'id':'err','label':'Teknik hata','type':'number'},"
                + "{'id':'rate','label':'Oran','type':'percent','calc':{'kind':'ratio','num':'err','den':'tx'}},"
                + "{'id':'had','label':'Kesinti oldu mu?','type':'yesno'},"
                + "{'id':'oe','label':'Kesinti hata','type':'number','skip_if_no':'had'},"
                + "{'id':'chg','label':'Değişim','type':'percent','calc':{'kind':'change','of':'tx'}},"
                + "{'id':'ois','label':'Konulardan','type':'number','calc':{'kind':'issue_sum'}},"
                + "{'id':'note','label':'Not','type':'textarea'},"
                + "{'id':'src','label':'Kaynak','type':'text'}]},"
                + "{'id':'img','kind':'images','title':'Görseller','slots':[{'id':'s1','label':'Bir','width':'half'},{'id':'s2','label':'İki','width':'full'}]},"
                + "{'id':'iss','kind':'issues','title':'Anomali','ask_time':true,'ask_outage':true,'ask_impact':false,'allow_images':false},"
                + "{'id':'iss2','kind':'issues','title':'Diğer'}"
                + "]}" },
    };

    /** { ad, değerler (JSON), görselli yuvalar (virgüllü), geçen ayın alanları (JSON | null), dolu, toplam }. */
    static final String[][] PROGRESS_TABLE = {
        // tx, err, had, oe, chg (geçen ay yok → elle), ois (kesinti konusu yok → elle), unc + 2 yuva; oran hesaplanır (sayılmaz)
        { "boş rapor: elle girilecek 7 rakam + 2 yuva", "{}", "", null, "0", "9" },
        { "kesinti Hayır: bağlı alan muaf, sayılmaz", "{'fields':{'tx':1000,'err':5,'had':false}}", "", null, "3", "8" },
        { "geçen ay var: değişim hesaplanır, sayılmaz", "{'fields':{'tx':1000}}", "", "{'tx':900}", "1", "8" },
        { "metin ve uzun metin alanları sayılmaz", "{'fields':{'note':'açıklama','src':'kaynak'}}", "", null, "0", "9" },
        { "bir yuvada görsel; şablonda olmayan yuva sayılmaz", "{}", "s1,zz", null, "1", "9" },
        { "hepsi dolu", "{'fields':{'tx':1000,'err':5,'had':true,'oe':2,'chg':3.5,'ois':0,'unc':7}}", "s1,s2", null, "9", "9" },
        { "kesinti Evet, ID yok: ID sayılır; adedi olmayan kesinti konusu toplamı düzeltilecek girdi → boş sayılır",
          "{'issues':{'iss':[{'id':'k1','topic':'A','outage':true}]}}", "", null, "0", "10" },
        { "kesinti Evet, ID ve adet var: ID dolu, toplam hesaplanır",
          "{'issues':{'iss':[{'id':'k1','topic':'A','outage':true,'outage_id':'INC-1','errors':5}]}}", "", null, "1", "9" },
        { "saat aralığı ve tarih: üçü de dolu",
          "{'issues':{'iss':[{'id':'k1','topic':'A','date':'2026-09-12','start':'09:00','end':'10:30'}]}}", "", null, "3", "12" },
        { "saat aralığı, tarih yok: tarih boş",
          "{'issues':{'iss':[{'id':'k1','topic':'A','start':'09:00','end':'10:30'}]}}", "", null, "2", "12" },
        { "ertesi gün biten aralık geçerlidir",
          "{'issues':{'iss':[{'id':'k1','topic':'A','date':'2026-09-12','start':'23:30','end':'01:15','end_next_day':true}]}}", "", null, "3", "12" },
        { "soru sormayan anomali bölümünün konuları sayılmaz",
          "{'issues':{'iss2':[{'id':'x','topic':'B','outage':true,'start':'09:00','end':'10:00'}]}}", "", null, "0", "9" },
        { "kesinti Hayır cevaplı konu: ID istenmez", "{'issues':{'iss':[{'id':'k1','topic':'A','outage':false}]}}", "", null, "0", "9" },
        { "hesabı kullanılamayan oranın yazılı değeri sayılmaz (formül eksik → sistemin işi)", "{'fields':{'rate':5}}", "", null, "0", "9" },
        { "bölen 0 ama hata var: oran düzeltilecek girdi, boş sayılır (hazırlık listesiyle aynı)", "{'fields':{'tx':0,'err':5}}", "", null, "2", "10" },
        { "0 ÷ 0: doğru girdinin sonucu, oran sayılmaz", "{'fields':{'tx':0,'err':0}}", "", null, "2", "9" },
    };

    static Template template() {
        return TechErrorTemplate.fromStored(json(PROGRESS_TEMPLATE[0][0]));
    }

    static String json(String s) {
        return s == null ? null : s.replace('\'', '"');
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> previous(String s) {
        if (s == null) return null;
        return new LinkedHashMap<>((Map<String, Object>) TechErrorTemplate.JSON.readValue(json(s), Map.class));
    }

    static Set<String> slots(String csv) {
        if (csv == null || csv.isBlank()) return Set.of();
        return Arrays.stream(csv.split(",")).map(String::trim).filter(x -> !x.isEmpty()).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("doğruluk tablosu: Java ölçüsü = beklenen (JS ikizi aynı tabloyu okur)")
    void table() {
        Template t = template();
        assertThat(t.sections()).hasSize(6);
        for (String[] row : PROGRESS_TABLE) {
            Values v = TechErrorValues.fromStored(json(row[1]), t);
            Progress p = TechErrorReadiness.progress(t, v, previous(row[3]), slots(row[2]));
            assertThat(p).as(row[0]).isNotNull();
            assertThat(p.filled()).as(row[0] + " — dolu").isEqualTo(Integer.parseInt(row[4]));
            assertThat(p.total()).as(row[0] + " — toplam").isEqualTo(Integer.parseInt(row[5]));
        }
    }

    @Test
    @DisplayName("görseller bilinmiyorsa ya da şablon yoksa ölçü yok (yüzde gösterilmez, asla 'tamam' denmez)")
    void unknownWithoutImagesOrTemplate() {
        Template t = template();
        assertThat(TechErrorReadiness.progress(t, Values.empty(), null, null)).isNull();
        assertThat(TechErrorReadiness.progress(null, Values.empty(), null, Set.of())).isNull();
        // Değerler okunamadı (null) → boş rapor sayılır
        assertThat(TechErrorReadiness.progress(t, null, null, Set.of())).isEqualTo(new Progress(0, 9));
    }

    @Test
    @DisplayName("yüzde aşağı yuvarlanır: 100 yalnız hepsi doluyken; toplam 0 → yüzde yok")
    void percentIsFloored() {
        assertThat(new Progress(199, 200).percent()).isEqualTo(99);
        assertThat(new Progress(200, 200).percent()).isEqualTo(100);
        assertThat(new Progress(1, 3).percent()).isEqualTo(33);
        assertThat(new Progress(0, 0).percent()).isNull();
        assertThat(new Progress(3, 9).asMap()).containsEntry("filled", 3).containsEntry("total", 9).hasSize(2);
    }

    @Test
    @DisplayName("varsayılan şablon: kesinti Hayır cevaplanınca bağlı alanlar düşer, hesaplananlar hiç sayılmaz")
    void defaultTemplate() {
        Template t = TechErrorTemplate.defaults("tr");
        Progress empty = TechErrorReadiness.progress(t, Values.empty(), null, Set.of());
        assertThat(empty).isNotNull();
        assertThat(empty.total()).isPositive();
        assertThat(empty.filled()).isZero();
        Values noOutage = TechErrorValues.fromStored("{\"fields\":{\"had-outage\":false}}", t);
        Progress p = TechErrorReadiness.progress(t, noOutage, null, Set.of());
        assertThat(p.filled()).isEqualTo(1);
        assertThat(p.total()).isLessThan(empty.total());
    }
}
