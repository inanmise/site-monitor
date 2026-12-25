package com.sitemonitor.service.report;

import com.sitemonitor.service.techerror.TechErrorPdfInput;
import com.sitemonitor.service.techerror.TechErrorTemplate;
import com.sitemonitor.service.techerror.TechErrorTemplate.Template;
import com.sitemonitor.service.techerror.TechErrorValues;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Kanal teknik hata raporu PDF'i (2026-10-13): başlık, biçimli değerler, anomali, 2 kolonlu grafikler, dil. */
class TechErrorReportPdfWriterTest {

    static byte[] chart(int w, int h, Color c) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    static TechErrorPdfInput input(String lang, Map<String, TechErrorPdfInput.Image> images) {
        Template t = TechErrorTemplate.defaults(lang);
        Map<String, Object> f = new HashMap<>();
        f.put("error-rate", 0.42);
        f.put("total-tx", 1250000);
        f.put("sla-above", true);
        f.put("unmapped-note", "İlk satır\nİkinci satır");
        Map<String, Object> issue = new LinkedHashMap<>();
        issue.put("id", "a");
        issue.put("topic", "Kart Limiti");
        issue.put("title_auto", true);
        issue.put("description", "12 Eylül 09:40'ta mobil uygulamada limit sorgusu zaman aşımına uğradı.");
        issue.put("customers", 1200);
        issue.put("errors", 3400);
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("fields", f, "issues", Map.of("issues", List.of(issue))), t);
        return new TechErrorPdfInput(t, v, "Mobil", "Dijital Kanallar", 2026, 9, "Ayşe Yılmaz",
                Instant.parse("2026-10-02T06:30:00Z"), images);
    }

    static String text(byte[] pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(doc);
        }
    }

    /** Sayfalara çizilen görsellerin ölçüsü {genişlik, yükseklik} (çizim sırasıyla). */
    static List<float[]> drawnImages(byte[] pdf) throws IOException {
        List<float[]> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (PDPage p : doc.getPages()) {
                class Recorder extends org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine {
                    Recorder() { super(p); }
                    @Override public void drawImage(org.apache.pdfbox.pdmodel.graphics.image.PDImage image) {
                        var m = getGraphicsState().getCurrentTransformationMatrix();
                        out.add(new float[]{ m.getScalingFactorX(), m.getScalingFactorY() });
                    }
                    @Override public void appendRectangle(java.awt.geom.Point2D a, java.awt.geom.Point2D b, java.awt.geom.Point2D c,
                                                          java.awt.geom.Point2D d) { }
                    @Override public void clip(int windingRule) { }
                    @Override public void moveTo(float x, float y) { }
                    @Override public void lineTo(float x, float y) { }
                    @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) { }
                    @Override public java.awt.geom.Point2D getCurrentPoint() { return new java.awt.geom.Point2D.Float(); }
                    @Override public void closePath() { }
                    @Override public void endPath() { }
                    @Override public void strokePath() { }
                    @Override public void fillPath(int windingRule) { }
                    @Override public void fillAndStrokePath(int windingRule) { }
                    @Override public void shadingFill(org.apache.pdfbox.cos.COSName name) { }
                }
                new Recorder().processPage(p);
            }
        }
        return out;
    }

    /** PDF'e gömülen görsellerin piksel ölçüleri {genişlik, yükseklik}. */
    static List<int[]> embeddedSizes(byte[] pdf) throws IOException {
        List<int[]> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (PDPage p : doc.getPages()) {
                for (var name : p.getResources().getXObjectNames()) {
                    if (p.getResources().getXObject(name) instanceof PDImageXObject img) out.add(new int[]{ img.getWidth(), img.getHeight() });
                }
            }
        }
        return out;
    }

    static int imageCount(byte[] pdf) throws IOException {
        int n = 0;
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (PDPage p : doc.getPages()) {
                for (var name : p.getResources().getXObjectNames()) {
                    if (p.getResources().getXObject(name) instanceof PDImageXObject) n++;
                }
            }
        }
        return n;
    }

    @Test
    @DisplayName("TR: başlık, dönem, biçimli değerler, anomali başlığı kalıptan, boş alan —, sayfa numarası Türkçe")
    void turkish() throws IOException {
        byte[] pdf = TechErrorReportPdfWriter.render(input("tr", Map.of()));
        String s = text(pdf);
        assertThat(s).contains("Mobil Kanalı Teknik Hata Mesajları - Eylül 2026");
        assertThat(s).contains("%0,42").contains("1.250.000").contains("Evet");
        assertThat(s).contains("1. Kart Limiti: Hata Artışı");
        // 2026-10-18: varsayılan şablonda anomali soruları açık — sayaç satırı yerine giriş metni (müşteri sayısı girilmiş →
        // müşteri etkisi var; toplam yok → pay yok)
        assertThat(s).contains("Bu konu nedeniyle 3.400 teknik hata alındı.").contains("Müşteri etkisi: 1.200 müşteri.");
        // Map yapılmamış hata açıklaması "Verileri" bölümünde (7. sürüm, 2026-10-17): alanın adıyla basılır; ayrı bölüm başlığı yok
        assertThat(s).contains("İlk satır").contains("İkinci satır").contains("Map yapılmamış hatalar hakkında açıklama");
        assertThat(s).doesNotContain("Map Yapılmamış Hatalar");
        assertThat(s.indexOf("Mobil Kanalı — Eylül 2026 Verileri")).isLessThan(s.indexOf("Map yapılmamış hatalar hakkında açıklama"));
        assertThat(s).contains("Bu bölüme görsel yüklenmedi.");
        assertThat(s).contains("Sayfa 1 /");
        assertThat(s).doesNotContain("Hazırlayan:").doesNotContain("Üretim:");   // kapakta kimlik / üretim yok (2026-11-16)
    }

    @Test
    @DisplayName("grafikler: yüklenen görseller gömülür, yüklenmeyen yuva PDF'e girmez, çizilemeyen görselin yerine uyarı")
    void images() throws IOException {
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("monthly-tx", new TechErrorPdfInput.Image(chart(800, 400, Color.BLUE), 800, 400));
        imgs.put("annual-summary", new TechErrorPdfInput.Image(chart(800, 400, Color.RED), 800, 400));
        imgs.put("tech-ratio", new TechErrorPdfInput.Image(chart(1600, 500, Color.GREEN), 1600, 500));
        imgs.put("channel-business-errors", new TechErrorPdfInput.Image(new byte[]{ 1, 2, 3 }, 100, 100));   // bozuk
        byte[] pdf = TechErrorReportPdfWriter.render(input("tr", imgs));
        String s = text(pdf);
        String flat = s.replaceAll("[\\s\\u00a0]+", " ");                          // yarım sütunda başlık iki satıra sarabilir
        assertThat(flat).contains("Toplam Operasyon Adetleri (Son 12 Ay)")
                .contains("Yıllık Operasyon ve Hata Dağılım Özeti (Son 12 Ay)")
                .contains("Eylül 2026 Teknik Hataların Tüm Operasyonlara Oranı (Günlük)");
        assertThat(flat).doesNotContain("Kota & Maplenmemiş Hata Adetleri");   // yüklenmedi → yok
        assertThat(s).contains("Görsel çizilemedi");
        assertThat(imageCount(pdf)).isGreaterThanOrEqualTo(3 + 1);           // 3 grafik + marka logosu
    }

    @Test
    @DisplayName("EN şablon: İngilizce ay, sayı biçimi ve sayfa etiketi; dosya adı dile göre")
    void english() throws IOException {
        byte[] pdf = TechErrorReportPdfWriter.render(input("en", Map.of()));
        String s = text(pdf);
        assertThat(s).contains("Mobil Channel Technical Error Messages - September 2026");
        assertThat(s).contains("0.42%").contains("1,250,000").contains("Yes").contains("Page 1 /");
        assertThat(TechErrorReportPdfWriter.fileName("Bireysel İnternet Şubesi", 2026, 9, "tr"))
                .isEqualTo("bireysel-internet-subesi-teknik-hata-2026-09.pdf");
        assertThat(TechErrorReportPdfWriter.fileName("POS", 2025, 12, "en")).isEqualTo("pos-technical-errors-2025-12.pdf");
    }

    @Test
    @DisplayName("kesinti yok ('Hayır'): kesinti günleri hariç oran ve kesinti kaynaklı alanlar PDF'e girmez; 'Evet' ise girer")
    void outageFieldsLeftOutWhenNoOutage() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, Object> f = new HashMap<>();
        f.put("error-rate", 0.42);
        f.put("had-outage", false);
        f.put("error-rate-excl", 0.3);
        f.put("outage-errors", 12);
        TechErrorValues.Values no = TechErrorValues.normalize(Map.of("fields", f), t);
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, no, "ATM", "Takım", 2026, 9, null, null, Map.of())));
        // 2026-10-18: kesinti cevabı özetin kesinti cümlesinde ("Hayır" dalı) — soru Verileri'nde tekrar basılmaz
        assertThat(s).contains("Dönemde kesinti yaşanmamıştır.").doesNotContain("Dönemde kesinti oldu mu?").contains("Teknik hata oranı");
        assertThat(s).doesNotContain("Kesinti günleri hariç").doesNotContain("Kesinti kaynaklı");
        f.put("had-outage", true);
        TechErrorValues.Values yes = TechErrorValues.normalize(Map.of("fields", f), t);
        String y = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, yes, "ATM", "Takım", 2026, 9, null, null, Map.of())))
                .replaceAll("[\\s\\u00a0]+", " ");
        // "Evet": kesinti hariç oran özet cümlesinde (2026-10-18: Oranları bölümünde tekrar basılmaz); cümlesi düşen kesinti
        // adedi (oranı girilmedi) Verileri bölümünde
        assertThat(y).contains("Kesintiler hariç teknik hata oranı %0,3").doesNotContain("Kesinti günleri hariç").contains("Kesinti kaynaklı")
                .contains("Dönemde kesinti yaşanmıştır.");
    }

    @Test
    @DisplayName("tüm alanları muaf gösterge bölümü başlığıyla birlikte basılmaz; e-posta özetinde yönetici soru yer kaplamaz")
    void fullyExemptSectionAndMailStats() throws IOException {
        Map<String, Object> raw = TechErrorTemplate.toMap(TechErrorTemplate.defaults("tr"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> secs = new java.util.ArrayList<>((List<Map<String, Object>>) raw.get("sections"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("id", "outage-detail");
        extra.put("kind", "metrics");
        extra.put("title", "Kesinti Ayrıntıları");
        extra.put("fields", List.of(Map.of("id", "outage-days", "label", "Kesinti gün sayısı", "type", "number", "skip_if_no", "had-outage")));
        int afterSummary = 0;     // "Verileri" bölümünün ardına (2026-10-17: önünde özet kartına gömülü map / kota bölümleri var)
        for (int i = 0; i < secs.size(); i++) if ("summary".equals(secs.get(i).get("id"))) afterSummary = i + 1;
        secs.add(afterSummary, extra);
        // Kutucuksuz özet: e-postanın gösterge zinciri sınanıyor (kutucuklar varken zincir basılmaz — 4b)
        secs.replaceAll(sec -> {
            if (!"exec-summary".equals(sec.get("id"))) return sec;
            Map<String, Object> c = new LinkedHashMap<>(sec);
            c.remove("tiles");
            return c;
        });
        raw.put("sections", secs);
        Template t = TechErrorTemplate.normalize(raw);
        Map<String, Object> f = new HashMap<>();
        f.put("had-outage", false);
        f.put("error-count", 52500);
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("fields", f), t);
        TechErrorPdfInput in = new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 9, null, null, Map.of());
        assertThat(text(TechErrorReportPdfWriter.render(in))).doesNotContain("Kesinti Ayrıntıları");
        f.put("had-outage", true);
        TechErrorPdfInput yes = new TechErrorPdfInput(t, TechErrorValues.normalize(Map.of("fields", f), t), "ATM", "Takım", 2026, 9,
                null, null, Map.of());
        assertThat(text(TechErrorReportPdfWriter.render(yes))).contains("Kesinti Ayrıntıları");
        // e-posta (S5 yeniden tasarım 2026-10-17): gösterge bölümleri PDF'teki gibi gövdede; kesinti cevabı (2026-10-18) özetin
        // cümlesinde, soru tekrar basılmaz
        String html = com.sitemonitor.service.mail.TechErrorReportMail.build(yes, null, "atm.pdf").html();
        assertThat(html).contains("Dönemde kesinti yaşanmıştır.").doesNotContain("Dönemde kesinti oldu mu?")
                .contains("Ay içindeki teknik hata adedi").contains("Kesinti Ayrıntıları");
        // "Hayır": bağlı rakamlar muaf → e-postada da yok, soru görünür; tüm alanları muaf bölüm PDF'teki gibi HİÇ basılmaz
        // (inceleme 2026-10-17: başlık + "muaf" notu PDF ile çelişiyordu)
        String noHtml = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "atm.pdf").html();
        assertThat(noHtml).contains("Dönemde kesinti yaşanmamıştır.").doesNotContain("Kesinti günleri hariç").doesNotContain("Kesinti gün sayısı")
                .doesNotContain("Kesinti Ayrıntıları").doesNotContain("bu ay muaf");
    }

    @Test
    @DisplayName("çok uzun metin sessizce kesilmez: sınırı aşınca 'kısaltıldı' notu basılır")
    void overlongTextIsMarked() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 4000; i++) b.append("x").append(i % 10).append('\n');
        Map<String, Object> f = new HashMap<>();
        f.put("unmapped-note", b.substring(0, Math.min(b.length(), TechErrorValues.MAX_LONG_TEXT)));
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("fields", f), t);
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 1, null, null, Map.of())));
        assertThat(s).contains("metin kısaltıldı");
    }

    @Test
    @DisplayName("görsel yuvanın genişliğini doldurur (kullanıcı kararı 2026-10-16): küçük büyür, büyük küçülür, oran korunur; yalnız sayfaya sığmayan uzun görsel en çok IMAGE_MAX_H")
    void imagesFillSlotWidth() throws IOException {
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("annual-summary", new TechErrorPdfInput.Image(chart(3000, 1400, Color.BLUE), 3000, 1400));   // yarım, büyük
        imgs.put("monthly-tx", new TechErrorPdfInput.Image(chart(300, 180, Color.RED), 300, 180));            // yarım, küçük
        imgs.put("annual-table", new TechErrorPdfInput.Image(chart(600, 2400, Color.GRAY), 600, 2400));       // tam, çok uzun
        imgs.put("tech-ratio", new TechErrorPdfInput.Image(chart(400, 80, Color.GREEN), 400, 80));            // tam, küçük
        byte[] pdf = TechErrorReportPdfWriter.render(input("tr", imgs));
        List<float[]> d = drawnImages(pdf).stream().filter(x -> x[0] > 120).toList();      // marka logosu küçük
        float full = PdfCanvas.CONTENT_W, half = (PdfCanvas.CONTENT_W - 16) / 2;
        assertThat(d).hasSize(4);
        assertThat(d.get(0)[0]).isCloseTo(half, org.assertj.core.data.Offset.offset(0.5f));
        assertThat(d.get(0)[1]).isCloseTo(half * 1400 / 3000, org.assertj.core.data.Offset.offset(0.5f));
        assertThat(d.get(1)[0]).isCloseTo(half, org.assertj.core.data.Offset.offset(0.5f));               // 300 px → yuva genişliği
        assertThat(d.get(1)[1]).isCloseTo(half * 180 / 300, org.assertj.core.data.Offset.offset(0.5f));
        assertThat(d.get(2)[1]).isCloseTo(TechErrorReportPdfWriter.IMAGE_MAX_H, org.assertj.core.data.Offset.offset(0.5f));
        assertThat(d.get(2)[0]).isCloseTo(TechErrorReportPdfWriter.IMAGE_MAX_H * 600 / 2400, org.assertj.core.data.Offset.offset(0.5f));
        assertThat(d.get(3)[0]).isCloseTo(full, org.assertj.core.data.Offset.offset(0.5f));                // 400 px → tam genişlik
        assertThat(d.get(3)[1]).isCloseTo(full * 80 / 400, org.assertj.core.data.Offset.offset(0.5f));
        // Bölüm başlığı (3 satır) + resim yazısı (3 satır) + en uzun görsel + aralıklar bir sayfaya sığar
        float usable = PdfCanvas.PAGE.getHeight() - PdfCanvas.MARGIN - PdfCanvas.BOTTOM;
        assertThat(3 * 15 + 6 + 3 * 10.5f + 2 + TechErrorReportPdfWriter.IMAGE_MAX_H + 20).isLessThanOrEqualTo(usable);
        assertThat(TechErrorReportPdfWriter.fit(200, 100, 50, 640)).containsExactly(200f, 100f);
        // Gömülen çözünürlük (2026-10-16): çizim ölçüsünün en çok 6 katı (≈ 432 dpi) — 3000 px'lik görsel yarım yuvada alan
        // ortalamasıyla küçülür; sınır içindekiler (300 / 400 / 600 px) olduğu gibi gömülür
        List<int[]> px = embeddedSizes(pdf);
        int halfCap = (int) Math.ceil(half * PdfCanvas.EMBED_SCALE);
        assertThat(px).anySatisfy(s -> assertThat(s[0]).isEqualTo(halfCap));
        assertThat(px).anySatisfy(s -> assertThat(s).containsExactly(300, 180));
        assertThat(px).anySatisfy(s -> assertThat(s).containsExactly(400, 80));
        assertThat(px).anySatisfy(s -> assertThat(s).containsExactly(600, 2400));
        assertThat(px).noneSatisfy(s -> assertThat(s[0]).isEqualTo(3000));
        assertThat(TechErrorReportPdfWriter.fit(200, 1000, 500, 640)).containsExactly(200f, 100f);
    }

    @Test
    @DisplayName("inceleme 2026-10-16: gri PNG PDF'te ekrandaki tonuyla basılır (küçültülse de küçültülmese de 128 → 128, 188 değil)")
    void grayPngKeepsToneInPdf() throws IOException {
        BufferedImage small = new BufferedImage(400, 100, BufferedImage.TYPE_BYTE_GRAY);
        BufferedImage wide = new BufferedImage(3000, 400, BufferedImage.TYPE_BYTE_GRAY);
        for (BufferedImage g : List.of(small, wide)) {
            for (int y = 0; y < g.getHeight(); y++) for (int x = 0; x < g.getWidth(); x++) g.getRaster().setSample(x, y, 0, 128);
        }
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("tech-ratio", new TechErrorPdfInput.Image(png(small), 400, 100));               // tam yuva, sığar
        imgs.put("annual-summary", new TechErrorPdfInput.Image(png(wide), 3000, 400));            // yarım yuva, küçülür
        byte[] pdf = TechErrorReportPdfWriter.render(input("tr", imgs));
        int seen = 0;
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (PDPage p : doc.getPages()) {
                for (var name : p.getResources().getXObjectNames()) {
                    // marka logosu hariç: 400 × 100 (sığan) ve ≈ 1522 × 202 (küçülen)
                    if (p.getResources().getXObject(name) instanceof PDImageXObject img
                            && ((img.getWidth() == 400 && img.getHeight() == 100) || (img.getWidth() > 1400 && img.getHeight() < 300))) {
                        BufferedImage b = img.getImage();
                        assertThat(b.getRGB(b.getWidth() / 2, b.getHeight() / 2) & 0xff).as(name.getName()).isBetween(127, 129);
                        seen++;
                    }
                }
            }
        }
        assertThat(seen).isEqualTo(2);
    }

    static byte[] png(BufferedImage img) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    @DisplayName("çok yassı ve çizilemeyen görsel: uyarı kutusu kendi satırına sığar (sonraki başlıkla çakışmaz)")
    void flatBrokenImageReservesBox() throws IOException {
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("tech-ratio", new TechErrorPdfInput.Image(new byte[]{ 9, 9, 9 }, 6000, 16));   // bozuk + çok yassı
        byte[] pdf = TechErrorReportPdfWriter.render(input("tr", imgs));
        assertThat(text(pdf)).contains("Görsel çizilemedi");
    }

    @Test
    @DisplayName("yer tutucu tekrarı başlığı şişiremez: çözüm 300 karakterde kesilir")
    void placeholderExpansionIsCapped() {
        String pattern = "{kanal}".repeat(28);
        String r = TechErrorTemplate.resolve(pattern, "K".repeat(120), 2026, 9, "tr");
        assertThat(r).hasSizeLessThanOrEqualTo(TechErrorTemplate.MAX_RESOLVED).endsWith("…");
        assertThat(TechErrorTemplate.resolveIssueTitle("{konu} ".repeat(17), "T".repeat(120)))
                .hasSizeLessThanOrEqualTo(TechErrorTemplate.MAX_RESOLVED);
        assertThat(TechErrorTemplate.resolve("{kanal} {ay} {yil}", "Mobil", 2026, 9, "tr")).isEqualTo("Mobil Eylül 2026");
    }

    @Test
    @DisplayName("uzun içerik sayfalara bölünür, hiçbir şey düşmez (30 başlık × uzun açıklama)")
    void longContentPaginates() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        List<Object> issues = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            issues.add(Map.of("id", "i" + i, "topic", "Konu " + i, "title_auto", true,
                    "description", ("Uzun açıklama satırı " + i + " ").repeat(40)));
        }
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("issues", Map.of("issues", issues)), t);
        byte[] pdf = TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 1, null, null, Map.of()));
        String s = text(pdf);
        assertThat(s).contains("30. Konu 29: Hata Artışı");
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isGreaterThan(2);
        }
    }

    @Test
    @DisplayName("otomatik trend: girilen rakamlardan son 12 ay çubuk grafik (kısaltılmış etiket, ay adları); iki aydan az veri → not")
    void trendCharts() throws IOException {
        Template t = com.sitemonitor.service.techerror.TechErrorTestTemplates.withTrend("tr");
        TechErrorValues.Values cur = TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", 0.42, "total-tx", 125_430_112)), t);
        com.sitemonitor.model.TechErrorReport aug = new com.sitemonitor.model.TechErrorReport();
        aug.setId(2L);
        aug.setReportYear(2026);
        aug.setReportMonth(8);
        aug.setTemplateJson(TechErrorTemplate.toJson(t));
        aug.setValuesJson(TechErrorValues.toJson(TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", 0.5)), t)));
        var trend = com.sitemonitor.service.techerror.TechErrorTrend.build(t, cur, 2026, 9, List.of(aug));
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, cur, "Mobil", "Takım", 2026, 9, null, null, Map.of(), trend)))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).contains("Otomatik Trendler (Son 12 Ay)").contains("Teknik hata oranı (Son 12 Ay)")
                .contains("%0,42").contains("%0,5").contains("Eki").contains("Ağu").contains("Eyl");
        // toplam işlem yalnız bu ay → grafik yerine not; diğerleri hiç → not
        assertThat(s).contains("Toplam işlem adedi (Son 12 Ay)").contains("Trend için en az iki ayın rakamı gerekir");
        assertThat(s).doesNotContain("125M");
        // EN
        Template en = com.sitemonitor.service.techerror.TechErrorTestTemplates.withTrend("en");
        TechErrorValues.Values ev = TechErrorValues.normalize(Map.of("fields", Map.of("total-tx", 1_250_000)), en);
        aug.setTemplateJson(TechErrorTemplate.toJson(en));
        aug.setValuesJson(TechErrorValues.toJson(TechErrorValues.normalize(Map.of("fields", Map.of("total-tx", 900_000)), en)));
        var et = com.sitemonitor.service.techerror.TechErrorTrend.build(en, ev, 2026, 9, List.of(aug));
        String e = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(en, ev, "ATM", "Team", 2026, 9, null, null, Map.of(), et)))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(e).contains("Automatic Trends (Last 12 Months)").contains("Total transactions (Last 12 Months)")
                .contains("1.3M").contains("900k").contains("Sep");
    }

    @Test
    @DisplayName("trend: bu ay muaf alanın grafiği basılmaz; uzun adda zaman tabanı kalır; negatif değerler çizilir (inceleme 2026-10-15)")
    @SuppressWarnings("unchecked")
    void trendReviewRules() throws IOException {
        Template base = com.sitemonitor.service.techerror.TechErrorTestTemplates.withTrend("tr");
        Map<String, Object> raw = new LinkedHashMap<>(TechErrorTemplate.toMap(base));
        List<Object> sections = new ArrayList<>();
        for (Object o : (List<Object>) raw.get("sections")) {
            Map<String, Object> sec = new LinkedHashMap<>((Map<String, Object>) o);
            if ("auto-trend".equals(sec.get("id"))) sec.put("series", List.of("error-rate", "outage-errors"));
            if ("metrics".equals(sec.get("kind"))) {
                List<Object> fs = new ArrayList<>();
                for (Object fo : (List<Object>) sec.get("fields")) {
                    Map<String, Object> f = new LinkedHashMap<>((Map<String, Object>) fo);
                    if ("error-rate".equals(f.get("id"))) f.put("label", "Kanalın tüm işlemleri içinde teknik hataların oranı ".repeat(3).trim());
                    fs.add(f);
                }
                sec.put("fields", fs);
            }
            sections.add(sec);
        }
        raw.put("sections", sections);
        Template t = TechErrorTemplate.normalize(raw);
        com.sitemonitor.model.TechErrorReport aug = new com.sitemonitor.model.TechErrorReport();
        aug.setId(2L);
        aug.setReportYear(2026);
        aug.setReportMonth(8);
        aug.setTemplateJson(TechErrorTemplate.toJson(t));
        aug.setValuesJson(TechErrorValues.toJson(TechErrorValues.normalize(
                Map.of("fields", Map.of("error-rate", -12.25, "had-outage", true, "outage-errors", 437)), t)));
        com.sitemonitor.model.TechErrorReport jul = new com.sitemonitor.model.TechErrorReport();
        jul.setId(3L);
        jul.setReportYear(2026);
        jul.setReportMonth(7);
        jul.setTemplateJson(TechErrorTemplate.toJson(t));
        jul.setValuesJson(TechErrorValues.toJson(TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", -7.75)), t)));
        // Bu ay "Dönemde kesinti oldu mu?" = Hayır → kesinti alanı muaf: grafiği de basılmaz
        TechErrorValues.Values cur = TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", -2.5, "had-outage", false)), t);
        var trend = com.sitemonitor.service.techerror.TechErrorTrend.build(t, cur, 2026, 9, List.of(aug, jul));
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, cur, "Mobil", "Takım", 2026, 9, null, null, Map.of(), trend)))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).doesNotContain("Kesinti kaynaklı teknik hata adedi (Son 12 Ay)");
        // Uzun ad kısaltılır ama "(Son 12 Ay)" düşmez: kısaltmanın hemen ardında (bölüm başlığındaki ek değil)
        assertThat(s).contains("… (Son 12 Ay)");
        // Yalnız grafikte olan değerler (Temmuz / Ağustos): negatif çubuk etiketleri basılır
        assertThat(s).contains("%-7,75").contains("%-12,25");
        // Soru "Evet" ise kesinti grafiği (ya da notu) basılır
        TechErrorValues.Values yes = TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", 0.4, "had-outage", true, "outage-errors", 12)), t);
        var yt = com.sitemonitor.service.techerror.TechErrorTrend.build(t, yes, 2026, 9, List.of(aug));
        String y = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, yes, "Mobil", "Takım", 2026, 9, null, null, Map.of(), yt)))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(y).contains("Kesinti kaynaklı teknik hata adedi (Son 12 Ay)").contains("437");
    }

    /** Sayfadaki sözcükler: metin, sol / sağ x, taban çizgisi (yukarıdan aşağı), sayfa. */
    private record Word(String text, float left, float right, float baseline, int page) {
        float center() { return (left + right) / 2; }
    }

    private static List<Word> words(byte[] pdf) throws IOException {
        List<Word> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            PDFTextStripper st = new PDFTextStripper() {
                @Override
                protected void writeString(String text, List<TextPosition> pos) {
                    if (pos.isEmpty()) return;
                    TextPosition a = pos.get(0);
                    TextPosition b = pos.get(pos.size() - 1);
                    out.add(new Word(text.trim(), a.getXDirAdj(), b.getXDirAdj() + b.getWidthDirAdj(), a.getYDirAdj(), getCurrentPageNo()));
                }
            };
            st.setSortByPosition(true);
            st.getText(doc);
        }
        return out;
    }

    @Test
    @DisplayName("trend: en derin negatif çubuğun etiketi ay adının ÜSTÜNDE kalır (alt etiket payı — inceleme 2026-10-15)")
    void trendNegativeLabelClearsMonthNames() throws IOException {
        Template t = com.sitemonitor.service.techerror.TechErrorTestTemplates.withTrend("tr");
        com.sitemonitor.model.TechErrorReport aug = new com.sitemonitor.model.TechErrorReport();
        aug.setId(2L);
        aug.setReportYear(2026);
        aug.setReportMonth(8);
        aug.setTemplateJson(TechErrorTemplate.toJson(t));
        aug.setValuesJson(TechErrorValues.toJson(TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", -12.25)), t)));
        TechErrorValues.Values cur = TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", -2.5)), t);
        var trend = com.sitemonitor.service.techerror.TechErrorTrend.build(t, cur, 2026, 9, List.of(aug));
        List<Word> ws = words(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, cur, "Mobil", "Takım", 2026, 9, null, null, Map.of(), trend)));
        Word label = ws.stream().filter(w -> w.text().equals("%-12,25")).findFirst().orElseThrow();
        // Aynı çubuğun ay adı: aynı sayfada, merkezi etiketin merkezine yakın
        Word month = ws.stream().filter(w -> w.text().equals("Ağu") && w.page() == label.page()
                && Math.abs(w.center() - label.center()) < 6).findFirst().orElseThrow();
        // Yukarıdan aşağı: ay adının taban çizgisi etiketinkinden en az bir satır aşağıda (pay yokken fark ~1,4 pt idi)
        assertThat(month.baseline() - label.baseline()).isGreaterThan(6f);
    }

    @Test
    @DisplayName("görsel bölümü başlığı sayfa sonunda yalnız kalmaz: başlık ile ilk görsel satırı aynı sayfada (inceleme 2026-10-15)")
    void imageSectionTitleNeverOrphaned() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("annual-summary", new TechErrorPdfInput.Image(chart(800, 600, Color.BLUE), 800, 600));
        imgs.put("monthly-tx", new TechErrorPdfInput.Image(chart(800, 600, Color.RED), 800, 600));
        // Konu sayısı bölümün sayfadaki yerini kaydırır: sınır durumlarını da tarar
        for (int n = 0; n < 28; n++) {
            List<Object> issues = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                issues.add(Map.of("id", "k" + i, "topic", "Konu " + i, "title_auto", true, "description", ("Satır " + i + " ").repeat(12)));
            }
            TechErrorValues.Values v = TechErrorValues.normalize(Map.of("issues", Map.of("issues", issues)), t);
            byte[] pdf = TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, imgs));
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                int titlePage = -1, captionPage = -1;
                for (int pg = 1; pg <= doc.getNumberOfPages(); pg++) {
                    PDFTextStripper st = new PDFTextStripper();
                    st.setStartPage(pg);
                    st.setEndPage(pg);
                    String txt = st.getText(doc).replaceAll("[\\s\\u00a0]+", " ");
                    if (tocPage(txt)) continue;      // R19: ≥ 4 sayfada 1. sayfa kapak + içindekiler — başlıkları listeler
                    if (titlePage < 0 && txt.contains("12 Aylık Özetler")) titlePage = pg;
                    if (captionPage < 0 && txt.contains("Yıllık Operasyon ve Hata")) captionPage = pg;
                }
                assertThat(titlePage).as("konu sayısı %d", n).isPositive();
                assertThat(captionPage).as("konu sayısı %d", n).isEqualTo(titlePage);
            }
        }
    }

    @Test
    @DisplayName("yönetici özeti PDF'in başında, rakamlar kalıptan; boş tablo basılmaz, dolu tablo grup satırıyla basılır")
    void executiveSummaryAndTable() throws IOException {
        // Varsayılanda tablo yok (SLA tablosu ekran görüntüsü, 2026-10-15) — tablo bölümü türü sınanır: şablona eklenir
        Map<String, Object> rawT = new LinkedHashMap<>(TechErrorTemplate.toMap(TechErrorTemplate.defaults("tr")));
        List<Object> secsT = new ArrayList<>((List<?>) rawT.get("sections"));
        secsT.add(Map.of("id", "sla-table", "kind", "table", "title", "SLA Erişilebilirlik Tablosu",
                "columns", List.of(Map.of("id", "functions", "label", "Fonksiyon adedi", "type", "number"),
                        Map.of("id", "availability", "label", "Erişilebilirlik (kesintisiz)", "type", "percent")),
                "rows", List.of(Map.of("id", "total", "label", "{kanal} Kanalı Toplam", "group", true),
                        Map.of("id", "sla-critical", "label", "SLA dahil ve kritik"))));
        rawT.put("sections", secsT);
        Template t = TechErrorTemplate.normalize(rawT);
        String sla = "sla-table";
        String empty = text(TechErrorReportPdfWriter.render(input("tr", Map.of())));
        assertThat(empty).contains("Yönetici Özeti").contains("verilerine göre teknik hata oranı").contains("%0,42");
        assertThat(empty.indexOf("Yönetici Özeti")).isLessThan(empty.indexOf("Teknik hata oranı"));   // özet göstergelerden önce
        // Boş TABLO basılmaz (SLA ekran görüntüsü bölümü ise başlığı ve "görsel yüklenmedi" notuyla basılır)
        assertThat(text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, TechErrorValues.normalize(Map.of(), t), "Mobil",
                "Takım", 2026, 9, null, null, Map.of())))).doesNotContain("Fonksiyon adedi").doesNotContain("Mobil Kanalı Toplam");
        Map<String, Object> rows = new LinkedHashMap<>();
        rows.put("total", Map.of("functions", 1250, "availability", 99.5));
        rows.put("sla-critical", Map.of("functions", 40));
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("fields", Map.of("error-rate", 0.42),
                "tables", Map.of(sla, rows)), t);
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of())));
        assertThat(s).contains("SLA Erişilebilirlik Tablosu").contains("Mobil Kanalı Toplam").contains("SLA dahil ve kritik")
                .contains("1.250").contains("%99,5").contains("Fonksiyon");
    }

    @Test
    @DisplayName("uzun tablo sayfaya bölünür ve başlık satırı yeni sayfada tekrar çizilir")
    void longTableRepeatsHeader() throws IOException {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        List<Object> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) rows.add(Map.of("id", "r" + i, "label", "Satır " + i, "group", i % 10 == 0));
        raw.put("sections", List.of(Map.of("id", "tb", "kind", "table", "title", "Uzun Tablo",
                "columns", List.of(Map.of("id", "a", "label", "Benzersiz Sütun Başlığı", "type", "text")), "rows", rows)));
        Template t = TechErrorTemplate.normalize(raw);
        Map<String, Object> vals = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) vals.put("r" + i, Map.of("a", ("uzun hücre metni " + i + " ").repeat(8)));
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("tables", Map.of("tb", vals)), t);
        byte[] pdf = TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 9, null, null, Map.of()));
        String s = text(pdf);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isGreaterThan(1);
        }
        assertThat(s.split("Benzersiz Sütun Başlığı", -1).length - 1).isGreaterThan(1);
        assertThat(s).contains("Satır 39");
    }

    @Test
    @DisplayName("sayı hücresi karakter ortasından bölünmez: önce küçülür, sığmazsa yalnız ayraçtan bölünür")
    void numberCellNeverSplitsDigits() throws IOException {
        try (PdfCanvas c = new PdfCanvas()) {
            PdfCanvas.NumberCell fits = c.numberCell("125.430.112", 31.8f, c.regular, 8f, 5.5f, '.');
            assertThat(fits.lines()).containsExactly("125.430.112");
            assertThat(fits.size()).isLessThan(8f).isGreaterThanOrEqualTo(5.5f);
            PdfCanvas.NumberCell big = c.numberCell("1.250.000.000.000.000", 31.8f, c.regular, 8f, 5.5f, '.');
            assertThat(big.lines().size()).isGreaterThan(1);
            assertThat(String.join("", big.lines())).isEqualTo("1.250.000.000.000.000");
            for (int i = 0; i < big.lines().size() - 1; i++) assertThat(big.lines().get(i)).endsWith(".");
            assertThat(c.numberCell("%99,5", 200f, c.regular, 8f, 5.5f, '.')).isEqualTo(new PdfCanvas.NumberCell(List.of("%99,5"), 8f));
            // Ondalık kısım ve işaret ayrılmaz: yalnız binlik ayracından bölünür (TR '.', EN ',')
            PdfCanvas.NumberCell dec = c.numberCell("%-1.234.567,89", 12f, c.regular, 8f, 5.5f, '.');
            assertThat(String.join("", dec.lines())).isEqualTo("%-1.234.567,89");
            assertThat(dec.lines().get(dec.lines().size() - 1)).endsWith("567,89");
            PdfCanvas.NumberCell en = c.numberCell("1,234,567.89", 12f, c.regular, 8f, 5.5f, ',');
            assertThat(en.lines().get(en.lines().size() - 1)).isEqualTo("567.89");
        }
    }

    /** {@code n} sütunlu tablo (her biri sayı, ya da {@code textCol} ile bir metin sütunu). */
    static Template wideTable(int n, boolean textCol) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        List<Object> cols = new java.util.ArrayList<>();
        for (int k = 0; k < n; k++) cols.add(Map.of("id", "c" + k, "label", "Sütun " + k, "type", textCol && k == 0 ? "text" : "number"));
        raw.put("sections", List.of(Map.of("id", "tb", "kind", "table", "title", "Geniş Tablo", "columns", cols,
                "rows", List.of(Map.of("id", "a", "label", "Toplam", "group", true), Map.of("id", "b", "label", "Alt")))));
        return TechErrorTemplate.normalize(raw);
    }

    @Test
    @DisplayName("10 sütunlu tablo: 9 haneli sayı tek parça basılır; sığmayan metin hücresi kısaltılırsa tablo altına not düşülür")
    void wideTableKeepsNumbersAndNotesCuts() throws IOException {
        Template t = wideTable(10, false);
        Map<String, Object> row = new LinkedHashMap<>();
        for (int k = 0; k < 10; k++) row.put("c" + k, 125430112);
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("tables", Map.of("tb", Map.of("a", row))), t);
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 9, null, null, Map.of())));
        assertThat(s.split("125\\.430\\.112", -1).length - 1).isEqualTo(10);
        assertThat(s).doesNotContain("kısaltıldı");
        Template tt = wideTable(10, true);
        TechErrorValues.Values tv = TechErrorValues.normalize(Map.of("tables", Map.of("tb", Map.of("b",
                Map.of("c0", "çok uzun açıklama metni ".repeat(8).trim())))), tt);
        String ts = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(tt, tv, "ATM", "Takım", 2026, 9, null, null, Map.of())));
        assertThat(ts).contains("Bu tablodaki bazı hücreler kısaltıldı; tamamı Site Monitor'de.");
    }

    @Test
    @DisplayName("tablo başlığı sayfa sonunda yalnız kalmaz: başlık ile sütun başlıkları her uzunlukta aynı sayfada")
    void tableTitleNeverOrphaned() throws IOException {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("lang", "tr");
        raw.put("title", "{kanal}");
        raw.put("sections", List.of(
                Map.of("id", "pad", "kind", "text", "title", "Dolgu", "text", ""),
                Map.of("id", "tb", "kind", "table", "title", "Erişilebilirlik Tablosu",
                        "columns", List.of(Map.of("id", "a", "label", "Benzersizbaşlık", "type", "number")),
                        "rows", List.of(Map.of("id", "r", "label", "Satır")))));
        Template t = TechErrorTemplate.normalize(raw);
        for (int lines = 1; lines <= 70; lines++) {
            TechErrorValues.Values v = TechErrorValues.normalize(Map.of(
                    "texts", Map.of("pad", "dolgu satırı\n".repeat(lines).trim()),
                    "tables", Map.of("tb", Map.of("r", Map.of("a", 5)))), t);
            byte[] pdf = TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 9, null, null, Map.of()));
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                for (int p = 1; p <= doc.getNumberOfPages(); p++) {
                    PDFTextStripper st = new PDFTextStripper();
                    st.setStartPage(p);
                    st.setEndPage(p);
                    String page = st.getText(doc);
                    if (tocPage(page)) continue;     // R19: içindekiler başlıkları listeler (bu fikstür 4 sayfaya varmaz)
                    if (page.contains("Erişilebilirlik Tablosu")) {
                        assertThat(page).as("dolgu %d satır, sayfa %d", lines, p).contains("Benzersizbaşlık").contains("Satır");
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("açıklamalarda madde, alt madde ve kalın yazı PDF'te işaretleriyle basılır; ** işareti görünmez")
    void richTextInPdf() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("fields", Map.of(
                "unmapped-note", "Giriş satırı\n- Birinci madde\n  - Alt madde\n1. Numaralı\n**Kalın** son")), t);
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "ATM", "Takım", 2026, 9, null, null, Map.of())));
        assertThat(s).contains("• Birinci madde").contains("– Alt madde").contains("1. Numaralı").contains("Kalın son");
        assertThat(s).doesNotContain("**");
    }

    @Test
    @DisplayName("e-posta yönetici özetiyle açılır: kalın rakam HTML'de <strong>, düz metin eşinde işaretsiz")
    void mailOpensWithSummary() {
        TechErrorPdfInput in = input("tr", Map.of());
        var m = com.sitemonitor.service.mail.TechErrorReportMail.build(in, "https://sm.example", "mobil.pdf");
        assertThat(m.html()).contains("Yönetici Özeti").contains("<strong>%0,42</strong>");
        assertThat(m.text()).contains("teknik hata oranı %0,42 olarak").doesNotContain("**");
        // 2026-12-25: kapanış notu yok ("adetleri ekip girmiştir …" satırı kaldırıldı)
        assertThat(m.html()).doesNotContain("ekip girmiştir");
    }

    @Test
    @DisplayName("2026-12-25: PDF ve e-postada kapanış notu yok (oran hesaplansa da hesaplanmasa da); e-posta kutucuklarında girilen adetler + otomatik oranlar")
    void noClosingNoteAndMailStats() throws IOException {
        Template ct = TechErrorTemplate.defaults("tr");
        TechErrorValues.Values cv = com.sitemonitor.service.techerror.TechErrorCalc.apply(ct, TechErrorValues.normalize(
                Map.of("fields", Map.of("total-tx", 1000, "error-count", 5, "quota-count", 1)), ct), null);
        TechErrorPdfInput in = new TechErrorPdfInput(ct, cv, "Mobil", "Takım", 2026, 9, null, null, Map.of());
        assertNoClosingNote(text(TechErrorReportPdfWriter.render(in)));
        var m = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "mobil.pdf");
        // S5 (2026-10-17): kutucuklar özetin başında, gösterge bölümleri PDF'teki gibi gövdede (oranlar bölümü dahil). 2026-10-18:
        // özette yazılan değer (kota oranı cümlede, adetler kutucukta) gösterge bölümünde tekrar basılmaz; yazılmayanlar basılır
        assertThat(m.html())
                .contains("data-slot=\"te-tiles\"").contains("Toplam işlem adedi").contains("Teknik hata oranı").contains("Kota hatası adedi")
                .contains("teknik hataların <strong>%20</strong> kadarını").doesNotContain("Kota hatalarının teknik hatalara oranı")
                .contains("data-slot=\"te-values\"").contains("Map yapılmamış hataların teknik hatalara oranı");
        assertNoClosingNote(m.html());
        assertNoClosingNote(m.text());
        // Kutucuksuz özet (takım listeyi boşalttı): şerit yok; cümlede yazılan değerler yine tekrar edilmez, kutucuktan gelen
        // (cümlesi olmayan) değer artık gösterge bölümünde
        Template noTiles = new Template(ct.lang(), ct.title(), ct.sections().stream()
                .map(s -> "exec-summary".equals(s.id()) ? s.withTiles(List.of()) : s).toList());
        var nt = com.sitemonitor.service.mail.TechErrorReportMail.build(new TechErrorPdfInput(noTiles, cv, "Mobil", "Takım", 2026, 9,
                null, null, Map.of()), null, "mobil.pdf");
        assertThat(nt.html()).doesNotContain("te-tiles").doesNotContain("Kota hatalarının teknik hatalara oranı").doesNotContain("Toplam işlem adedi")
                .contains("toplam işlem adedi <strong>1.000</strong>").contains("Kritik fonksiyonların SLA oranı");
        // Şablonda oran formülü var ama bu ay hiçbiri hesaplanamadı (adet girilmemiş; oran elle): eski "sistem hesaplamaz" notu da yok
        TechErrorPdfInput none = input("tr", Map.of());
        assertNoClosingNote(text(TechErrorReportPdfWriter.render(none)));
        assertNoClosingNote(com.sitemonitor.service.mail.TechErrorReportMail.build(none, null, "m.pdf").html());
        // Hesaplanan alanı olmayan (eski) şablon: not yok
        Template d = TechErrorTemplate.defaults("tr");
        Template old = new Template(d.lang(), d.title(), d.sections().stream().filter(s -> !"rates".equals(s.id())).toList());
        TechErrorPdfInput oldIn = new TechErrorPdfInput(old, TechErrorValues.normalize(Map.of(), old), "Mobil", "Takım", 2026, 9,
                null, null, Map.of());
        assertNoClosingNote(text(TechErrorReportPdfWriter.render(oldIn)));
        assertNoClosingNote(com.sitemonitor.service.mail.TechErrorReportMail.build(oldIn, null, "m.pdf").html());
        // İngilizce şablon da aynı
        TechErrorPdfInput en = input("en", Map.of());
        assertNoClosingNote(text(TechErrorReportPdfWriter.render(en)));
        assertNoClosingNote(com.sitemonitor.service.mail.TechErrorReportMail.build(en, null, "m.pdf").html());
    }

    /** 2026-12-25: kaldırılan kapanış notunun hiçbir biçimi (TR / EN, hesaplanan / hesaplanmayan) çıktıda yok. */
    static void assertNoClosingNote(String out) {
        String flat = out.replaceAll("[\\s\\u00a0]+", " ");
        assertThat(flat).doesNotContain("ekip girmiştir").doesNotContain("Site Monitor tarafından hesaplanmıştır")
                .doesNotContain("bu adetlerden hesaplamıştır").doesNotContain("sistem hesaplamaz")
                .doesNotContain("bu rakamları hesaplamaz").doesNotContain("entered by the team")
                .doesNotContain("calculated by Site Monitor").doesNotContain("does not calculate");
    }

    @Test
    @DisplayName("2026-10-17: özete gömülü map / kota bölümleri (4a düzeni; ekip şablonda gömebilir) PDF'te ayrı bölüm değil; açıklama ilgili cümlenin altında, cümlesi düşen adet kendi satırında; e-posta aynı; kutucuklara girmez")
    void summaryEmbeddedNotesAndFacts() throws IOException {
        Template t = com.sitemonitor.service.techerror.TechErrorTestTemplates.hostedDefaults("tr");
        TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", Map.of(
                "total-tx", 1000, "error-count", 5, "unmapped-count", 2, "unmapped-note", "Yeni **kodlar** eşlenmedi", "quota-count", 1)), t), null);
        TechErrorPdfInput in = new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of());
        String s = text(TechErrorReportPdfWriter.render(in)).replaceAll("[\\s\\u00a0]+", " ");
        int unmapped = s.indexOf("Map yapılmamış hata adedi 2 olup");
        // Notun başlığı alanın adı (inceleme 2026-10-17): sabit "Açıklama" iki notu ayırt ettirmezdi
        int note = s.indexOf("Map yapılmamış hatalar hakkında açıklama Yeni kodlar eşlenmedi");
        int quota = s.indexOf("Kota hatası adedi 1 olup");
        assertThat(unmapped).as("map cümlesi").isPositive();
        assertThat(note).as("açıklama map cümlesinin altında").isGreaterThan(unmapped);
        assertThat(quota).as("kota cümlesi açıklamadan sonra").isGreaterThan(note);
        assertThat(s).doesNotContain("Map Yapılmamış Hatalar").doesNotContain("Kota Hataları");   // gömülü bölüm başlığı basılmaz
        var m = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "m.pdf");
        assertThat(m.html()).contains("Map yapılmamış hatalar hakkında açıklama").contains("<strong>kodlar</strong>")
                .doesNotContain("Map Yapılmamış Hatalar");
        assertThat(m.text()).contains("Map yapılmamış hatalar hakkında açıklama:\nYeni kodlar eşlenmedi");
        // Açıklama kota CÜMLESİNDEN önce (kutucuk şeridindeki "Kota hatası adedi" etiketi özetin başındadır — 4b)
        assertThat(m.html().indexOf("Yeni")).isLessThan(m.html().indexOf("Kota hatası adedi <strong>1</strong>"));
        // Cümlesi düşen adet (teknik hata adedi yok → oran yok): PDF'te kendi satırında, sessizce kaybolmaz
        TechErrorValues.Values v2 = TechErrorValues.normalize(Map.of("fields", Map.of("unmapped-count", 2, "unmapped-note", "Not")), t);
        String s2 = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v2, "Mobil", "Takım", 2026, 9, null, null, Map.of())))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s2).contains("Map yapılmamış hata adedi: 2").doesNotContain("olup teknik hataların");
        assertThat(s2.indexOf("Map yapılmamış hata adedi: 2")).isLessThan(s2.indexOf("hakkında açıklama Not"));
        // Bütün adetler girilmiş, not yok: özet TEK paragraf (gömülü bölüm bir şey eklemiyorsa paragraf bölünmez)
        TechErrorValues.Values v3 = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields",
                Map.of("total-tx", 1000, "error-count", 5, "unmapped-count", 2, "quota-count", 1)), t), null);
        List<com.sitemonitor.service.techerror.TechErrorSummary.Block> blocks = com.sitemonitor.service.techerror.TechErrorSummary.blocks(
                t.sections().get(0), t, v3, "Mobil", 2026, 9);
        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0).text()).contains("Map yapılmamış hata adedi **2** olup").contains("Kota hatası adedi **1** olup");
    }

    @Test
    @DisplayName("7. sürüm (inceleme 2026-10-17): Verileri'ndeki boş açıklama (textarea) PDF'te ve e-postada basılmaz; dolu açıklama alanın adıyla basılır; kısa metin alanı boşsa '—'; yalnız boş notlardan oluşan bölümün başlığı da basılmaz")
    void blankTextareaNotPrinted() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        TechErrorValues.Values empty = TechErrorValues.normalize(Map.of("fields", Map.of("total-tx", 1000, "error-count", 5)), t);
        TechErrorPdfInput in = new TechErrorPdfInput(t, empty, "Mobil", "Takım", 2026, 9, null, null, Map.of());
        String s = text(TechErrorReportPdfWriter.render(in)).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).contains("Mobil Kanalı — Eylül 2026 Verileri").contains("Toplam işlem adedi")
                .doesNotContain("Map yapılmamış hatalar hakkında açıklama").doesNotContain("Kota hataları hakkında açıklama");
        var m = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "m.pdf");
        assertThat(m.html()).doesNotContain("Map yapılmamış hatalar hakkında açıklama").doesNotContain("Kota hataları hakkında açıklama");
        assertThat(m.text()).doesNotContain("hakkında açıklama:");
        // Dolu açıklama basılır (alanın adıyla, Verileri bölümünde)
        TechErrorValues.Values filled = TechErrorValues.normalize(Map.of("fields", Map.of("total-tx", 1000, "quota-note", "Kota **notu**")), t);
        TechErrorPdfInput in2 = new TechErrorPdfInput(t, filled, "Mobil", "Takım", 2026, 9, null, null, Map.of());
        String s2 = text(TechErrorReportPdfWriter.render(in2)).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s2).contains("Kota hataları hakkında açıklama Kota notu").doesNotContain("Map yapılmamış hatalar hakkında açıklama");
        assertThat(com.sitemonitor.service.mail.TechErrorReportMail.build(in2, null, "m.pdf").html())
                .contains("Kota hataları hakkında açıklama").contains("<strong>notu</strong>").doesNotContain("Map yapılmamış hatalar hakkında açıklama");
        // Kısa metin alanı boşsa "—" kalır; yalnız boş notlardan oluşan bölümün başlığı basılmaz
        Map<String, Object> raw = TechErrorTemplate.toMap(t);
        @SuppressWarnings("unchecked") List<Map<String, Object>> secs = new ArrayList<>((List<Map<String, Object>>) raw.get("sections"));
        secs.add(1, new LinkedHashMap<>(Map.of("id", "kisa", "kind", "metrics", "title", "Kısa Metinler", "fields", List.of(
                Map.of("id", "kisa-metin", "label", "Kısa açıklama", "type", "text")))));
        secs.add(2, new LinkedHashMap<>(Map.of("id", "yalniz-not", "kind", "metrics", "title", "Yalnız Notlar", "fields", List.of(
                Map.of("id", "not-1", "label", "Birinci not", "type", "textarea"),
                Map.of("id", "not-2", "label", "İkinci not", "type", "textarea")))));
        raw.put("sections", secs);
        Template t3 = TechErrorTemplate.normalize(raw);
        TechErrorPdfInput in3 = new TechErrorPdfInput(t3, TechErrorValues.normalize(Map.of("fields", Map.of("total-tx", 1)), t3), "Mobil", "Takım", 2026, 9,
                null, null, Map.of());
        String s3 = text(TechErrorReportPdfWriter.render(in3)).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s3).contains("Kısa Metinler").contains("Kısa açıklama " + com.sitemonitor.service.techerror.TechErrorFormat.EMPTY).doesNotContain("Yalnız Notlar").doesNotContain("Birinci not");
        var m3 = com.sitemonitor.service.mail.TechErrorReportMail.build(in3, null, "m.pdf");
        assertThat(m3.html()).contains("Kısa Metinler").doesNotContain("Yalnız Notlar").doesNotContain("Birinci not");
    }

    @Test
    @DisplayName("2026-10-17 (4b): özetin başında renkli kutucuklar — PDF'te değer, fark ve hedef (özet metninden önce); e-postada ton renkleri, boş değer '—' (gizlenmez); EN 'target' / 'pts'; fark cümlesi geçen ayla")
    void tilesInPdfAndMail() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, Object> f = new HashMap<>();
        f.put("total-tx", 1000);
        f.put("error-count", 5);
        f.put("quota-count", 1);
        f.put("sla-rate", 99.9);
        Map<String, Object> prev = new HashMap<>();
        prev.put("total-tx", 800);
        prev.put("error-count", 4);
        prev.put("error-rate", 0.6);
        prev.put("sla-rate", 99.8);
        TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), prev);
        TechErrorPdfInput in = new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of()).withPrevious(prev);
        String s = text(TechErrorReportPdfWriter.render(in)).replaceAll("[\\s\\u00a0]+", " ");
        // Kutucuk: etiket, değer, fark (ok çizimdir, metinde yok) [· hedef]
        assertThat(s).contains("Teknik hata oranı %0,5 −0,1 puan")                       // 5 / 1000; geçen ay %0,6 → düştü
                .contains("Toplam işlem adedi 1.000 +200 (+%25)")
                .contains("Ay içindeki teknik hata adedi 5 +1 (+%25)")
                .contains("Map yapılmamış hata adedi —")                                   // girilmedi: bilinmiyor, gizlenmez
                .contains("Kota hatası adedi 1 ")
                .contains("Kritik fonksiyonların SLA oranı %99,9 +0,1 puan · hedef %99,95");
        assertThat(s.indexOf("Toplam işlem adedi 1.000")).isLessThan(s.indexOf("verilerine göre teknik hata oranı"));
        // Fark cümlesi geçen ayla üretilir
        assertThat(s).contains("Önceki aya göre teknik hata adedi +1 (+%25), teknik hata oranı −0,1 puan değişmiştir.");
        assertThat(s).contains("SLA oranı %99,9 (hedef %99,95, fark −0,05 puan) ile hedefin altında kalmıştır.");
        // E-posta: ton renkleri (oran düştü → iyi, SLA hedefin altında → kötü, adet yönsüz → nötr, boş → bilinmiyor), düz metin eşi
        var m = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "m.pdf");
        String html = m.html();
        assertThat(html).contains("data-slot=\"te-tiles\"");
        assertThat(toneOf(html, "Teknik hata oranı")).isEqualTo("good");
        assertThat(toneOf(html, "Kritik fonksiyonların SLA oranı")).isEqualTo("bad");
        assertThat(toneOf(html, "Toplam işlem adedi")).isEqualTo("neutral");
        assertThat(toneOf(html, "Map yapılmamış hata adedi")).isEqualTo("unknown");
        assertThat(html).contains("▲ +200 (+%25)").contains("▼ −0,1 puan").contains("▲ +0,1 puan").contains("\">hedef %99,95")
                .contains("data-slot=\"te-tile-delta\"").contains("data-slot=\"te-tile-target\"").contains("tutturulamadı");
        assertThat(m.text()).contains("Toplam işlem adedi: 1.000 (▲ +200 (+%25))")
                .contains("Kritik fonksiyonların SLA oranı: %99,9 (▲ +0,1 puan · hedef %99,95)")
                .contains("Map yapılmamış hata adedi: —");
        assertThat(html.indexOf("te-tiles")).isLessThan(html.indexOf("verilerine göre teknik hata oranı"));
        // Geçen ay yok: fark yok, yön yok → oran nötr, SLA yine hedefe göre; fark cümlesi düşer
        TechErrorPdfInput noPrev = new TechErrorPdfInput(t, com.sitemonitor.service.techerror.TechErrorCalc.apply(t,
                TechErrorValues.normalize(Map.of("fields", f), t), null), "Mobil", "Takım", 2026, 9, null, null, Map.of());
        String h2 = com.sitemonitor.service.mail.TechErrorReportMail.build(noPrev, null, "m.pdf").html();
        assertThat(toneOf(h2, "Teknik hata oranı")).isEqualTo("neutral");
        assertThat(toneOf(h2, "Kritik fonksiyonların SLA oranı")).isEqualTo("bad");
        assertThat(h2).doesNotContain("▲").doesNotContain("▼").doesNotContain("Önceki aya göre teknik hata adedi");
        // EN: "target", "pts", İngilizce sayı biçimi
        Template en = TechErrorTemplate.defaults("en");
        TechErrorValues.Values ev = com.sitemonitor.service.techerror.TechErrorCalc.apply(en, TechErrorValues.normalize(Map.of("fields", f), en), prev);
        var em = com.sitemonitor.service.mail.TechErrorReportMail.build(
                new TechErrorPdfInput(en, ev, "Mobile", "Team", 2026, 9, null, null, Map.of()).withPrevious(prev), null, "m.pdf");
        assertThat(em.text()).contains("SLA rate of critical functions: 99.9% (▲ +0.1 pts · target 99.95%)")
                .contains("Total transactions: 1,000 (▲ +200 (+25%))");
    }

    @Test
    @DisplayName("inceleme 2026-10-17: özet başlığı ilk kutucuk satırıyla aynı sayfada (uzun bir bölümün ardına taşınmış özet, sınır durumları taranır)")
    void summaryTitleNeverOrphanedByTiles() throws IOException {
        // Özet, anomali bölümünün ARDINA alınır: konu sayısı başlığın sayfadaki yerini kaydırır
        Map<String, Object> raw = TechErrorTemplate.toMap(TechErrorTemplate.defaults("tr"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> secs = new ArrayList<>((List<Map<String, Object>>) raw.get("sections"));
        // Tek kutucuk (ilk satır): yalnız kutucukta geçen metinle bulunur — SLA kutucuğunun "hedef %99,95" alt satırı (Verileri
        // kartı hedefi basmaz; 7. sürümde map adedi de Verileri kartı olduğundan o etiket artık tekil değil); birden çok satırda
        // ikinci satır sayfa sonunda meşru olarak bölünebilir
        Map<String, Object> exec = new LinkedHashMap<>(secs.remove(0));
        exec.put("tiles", List.of("sla-rate"));
        int issuesAt = -1;
        for (int i = 0; i < secs.size(); i++) if ("issues".equals(secs.get(i).get("kind"))) issuesAt = i;
        secs.add(issuesAt + 1, exec);
        raw.put("sections", secs);
        // Tek satırlı ve 2–3 satıra sarılan başlık (sectionTitle'ın ayırdığı yer satır sayısına bağlı)
        for (String title : List.of("Yönetici Özeti", "Yönetici Özeti — Dönemin Öne Çıkan Göstergeleri, Hedefe Uzaklık ve Önceki Aya Göre Farklar (Kanal Bazında Değerlendirme)")) {
        exec.put("title", title);
        Template t = TechErrorTemplate.normalize(raw);
        for (int n = 0; n < 28; n++) {
            List<Object> issues = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                issues.add(Map.of("id", "k" + i, "topic", "Konu " + i, "title_auto", true, "description", ("Satır " + i + " ").repeat(12)));
            }
            Map<String, Object> f = new HashMap<>();
            f.put("total-tx", 1000);
            f.put("error-count", 5);
            f.put("sla-rate", 99.9);
            TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t,
                    TechErrorValues.normalize(Map.of("fields", f, "issues", Map.of("issues", issues)), t), null);
            byte[] pdf = TechErrorReportPdfWriter.render(new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of()));
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                int titlePage = -1, tilePage = -1;
                for (int pg = 1; pg <= doc.getNumberOfPages(); pg++) {
                    PDFTextStripper st = new PDFTextStripper();
                    st.setStartPage(pg);
                    st.setEndPage(pg);
                    String txt = st.getText(doc).replaceAll("[\\s\\u00a0]+", " ");
                    if (tocPage(txt)) continue;      // R19: ≥ 4 sayfada 1. sayfa kapak + içindekiler — başlıkları listeler
                    if (titlePage < 0 && txt.contains("Yönetici Özeti")) titlePage = pg;
                    // Yalnız kutucukta geçen metin: SLA kutucuğunun hedef alt satırı (özet cümlesi kutucuklardan SONRA gelir)
                    if (tilePage < 0 && txt.contains("hedef %99,95")) tilePage = pg;
                }
                assertThat(titlePage).as("konu sayısı %d", n).isPositive();
                assertThat(tilePage).as("konu sayısı %d: kutucuklar başlıkla aynı sayfada", n).isEqualTo(titlePage);
            }
        }
        }
    }

    /** Sayfaya çizilen yeşil sıfır işaretleri (dolu yol, renk {@link PdfCanvas#ZERO_OK}) — kutuları {sol, üst, sağ, alt} (üstten ölçülü). */
    static List<List<float[]>> zeroTicks(byte[] pdf) throws IOException {
        List<List<float[]>> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (PDPage p : doc.getPages()) {
                List<float[]> page = new ArrayList<>();
                float h = p.getMediaBox().getHeight();
                class Recorder extends org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine {
                    float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
                    int curves;
                    Recorder() { super(p); }
                    void add(java.awt.geom.Point2D q) {
                        minX = Math.min(minX, (float) q.getX()); maxX = Math.max(maxX, (float) q.getX());
                        minY = Math.min(minY, (float) q.getY()); maxY = Math.max(maxY, (float) q.getY());
                    }
                    void reset() { minX = minY = Float.MAX_VALUE; maxX = maxY = -Float.MAX_VALUE; curves = 0; }
                    @Override public void drawImage(org.apache.pdfbox.pdmodel.graphics.image.PDImage image) { }
                    @Override public void appendRectangle(java.awt.geom.Point2D a, java.awt.geom.Point2D b, java.awt.geom.Point2D c,
                                                          java.awt.geom.Point2D d) { add(a); add(b); add(c); add(d); }
                    @Override public void clip(int windingRule) { }
                    @Override public void moveTo(float x, float y) { add(new java.awt.geom.Point2D.Float(x, y)); }
                    @Override public void lineTo(float x, float y) { add(new java.awt.geom.Point2D.Float(x, y)); }
                    @Override public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
                        curves++;
                        add(new java.awt.geom.Point2D.Float(x3, y3));
                    }
                    @Override public java.awt.geom.Point2D getCurrentPoint() { return new java.awt.geom.Point2D.Float(); }
                    @Override public void closePath() { }
                    @Override public void endPath() { reset(); }
                    @Override public void strokePath() { reset(); }
                    @Override public void fillPath(int windingRule) throws IOException {
                        float[] rgb = getGraphicsState().getNonStrokingColor().getComponents();
                        if (curves == 4 && rgb.length == 3 && Math.abs(rgb[0] - PdfCanvas.ZERO_OK[0]) < 0.01f
                                && Math.abs(rgb[1] - PdfCanvas.ZERO_OK[1]) < 0.01f && Math.abs(rgb[2] - PdfCanvas.ZERO_OK[2]) < 0.01f) {
                            page.add(new float[] { minX, h - maxY, maxX, h - minY });
                        }
                        reset();
                    }
                    @Override public void fillAndStrokePath(int windingRule) { reset(); }
                    @Override public void shadingFill(org.apache.pdfbox.cos.COSName name) { }
                }
                new Recorder().processPage(p);
                out.add(page);
            }
        }
        return out;
    }

    /** Sayfadaki karakter kutuları {sol, üst, sağ, alt} (üstten ölçülü) — işaretin yazıya binmediğini ölçmek için. */
    static List<List<float[]>> glyphBoxes(byte[] pdf) throws IOException {
        List<List<float[]>> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                List<float[]> page = new ArrayList<>();
                PDFTextStripper st = new PDFTextStripper() {
                    @Override
                    protected void writeString(String text, List<TextPosition> pos) {
                        for (TextPosition tp : pos) {
                            if (tp.getUnicode().isBlank()) continue;
                            page.add(new float[] { tp.getXDirAdj(), tp.getYDirAdj() - tp.getHeightDir(), tp.getXDirAdj() + tp.getWidthDirAdj(), tp.getYDirAdj() });
                        }
                    }
                };
                st.setStartPage(i);
                st.setEndPage(i);
                st.getText(doc);
                out.add(page);
            }
        }
        return out;
    }

    @Test
    @DisplayName("2026-10-18: kısaltmayla girilen sayı PDF ve e-postada kısaltmasıyla (gösterge, özet cümlesi, kutucuk, anomali adedi); sıfır adetin yanında yeşil tik — yazıya binmez, bir kez; e-postada tek CID ek")
    void abbreviatedNumbersAndZeroTicks() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, Object> f = new HashMap<>();
        f.put("total-tx", 4_400_000_000L);
        f.put("error-count", 1_250_000);
        f.put("unmapped-count", 0);
        f.put("quota-count", 0);
        Map<String, Object> issue = new LinkedHashMap<>(Map.of("id", "a", "topic", "Kart Limiti", "title_auto", true,
                "customers", 0, "errors", 681_600));
        TechErrorValues.Values raw = TechErrorValues.normalize(Map.of("fields", f, "issues", Map.of("issues", List.of(issue)),
                "units", Map.of("total-tx", 9, "error-count", 6, "issues.issues.a.errors", 3)), t);
        Map<String, Object> prev = new HashMap<>(Map.of("total-tx", 4_350_000_000L));
        TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, raw, prev);
        TechErrorPdfInput in = new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of()).withPrevious(prev);
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        String s = text(pdf).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).contains("Toplam işlem adedi 4,4G +50M (+%1,15)")                  // kutucuk: kısaltmalı değer + kısa fark
                .contains("Ay içindeki teknik hata adedi 1,25M")
                .contains("4,4G olarak")                                                     // özet cümlesi {f:total-tx}
                .contains("Bu konu nedeniyle 681,6k teknik hata alındı")                 // anomali giriş metni (kısaltmalı adet)
                .doesNotContain("4.400.000.000");
        // Sıfır işareti: kutucukta 2 (map / kota adedi); gösterge kartı yok — 2026-10-18: değer özette gösterildi, Verileri'nde
        // tekrar basılmaz (kart işareti aşağıda özetsiz şablonla); anomali adedi PDF satırında işaretlenmez
        List<List<float[]>> ticks = zeroTicks(pdf);
        List<List<float[]>> glyphs = glyphBoxes(pdf);
        int total = 0;
        for (int p = 0; p < ticks.size(); p++) {
            for (float[] c : ticks.get(p)) {
                total++;
                assertThat(c[2] - c[0]).as("çap").isBetween(8.5f, 10.5f);
                for (float[] g : glyphs.get(p)) {
                    boolean overlap = Math.min(c[2], g[2]) - Math.max(c[0], g[0]) > 0.3f && Math.min(c[3], g[3]) - Math.max(c[1], g[1]) > 0.3f;
                    assertThat(overlap).as("işaret yazıya biniyor (sayfa " + (p + 1) + ")").isFalse();
                }
            }
        }
        assertThat(total).isEqualTo(2);
        // Özetsiz şablon (bugünkü çıktı aynen): gösterge kartlarında 2 işaret — kart işareti de yazıya binmez
        Template noSummary = new Template(t.lang(), t.title(), t.sections().stream().filter(x -> !"summary".equals(x.kind())).toList());
        TechErrorPdfInput nsIn = new TechErrorPdfInput(noSummary, v, "Mobil", "Takım", 2026, 9, null, null, Map.of()).withPrevious(prev);
        byte[] nsPdf = TechErrorReportPdfWriter.render(nsIn);
        List<List<float[]>> nsTicks = zeroTicks(nsPdf);
        List<List<float[]>> nsGlyphs = glyphBoxes(nsPdf);
        int nsTotal = 0;
        for (int p = 0; p < nsTicks.size(); p++) {
            for (float[] c : nsTicks.get(p)) {
                nsTotal++;
                for (float[] g : nsGlyphs.get(p)) {
                    boolean overlap = Math.min(c[2], g[2]) - Math.max(c[0], g[0]) > 0.3f && Math.min(c[3], g[3]) - Math.max(c[1], g[1]) > 0.3f;
                    assertThat(overlap).as("kart işareti yazıya biniyor (sayfa " + (p + 1) + ")").isFalse();
                }
            }
        }
        assertThat(nsTotal).isEqualTo(2);
        assertThat(text(nsPdf).replaceAll("[\\s\\u00a0]+", " ")).contains("Toplam işlem adedi 4,4G").contains("Ay içindeki teknik hata adedi 1,25M");
        // Sıfırsız rapor: hiç işaret yok
        assertThat(zeroTicks(TechErrorReportPdfWriter.render(input("tr", Map.of()))).stream().mapToInt(List::size).sum()).isZero();
        // İnceleme 2026-10-18: "toplam işlem 0" (yalnız oran tabanı) işaretlenmez — yalnız hata adedi (kutucuk = 1; değer özette
        // gösterildiği için Verileri kartı yok — veri tekrarı yok)
        Map<String, Object> z = new HashMap<>(Map.of("total-tx", 0, "error-count", 0, "unmapped-count", 3, "quota-count", 2));
        TechErrorValues.Values zv = com.sitemonitor.service.techerror.TechErrorCalc.apply(t,
                TechErrorValues.normalize(Map.of("fields", z), t), Map.of());
        TechErrorPdfInput zin = new TechErrorPdfInput(t, zv, "Mobil", "Takım", 2026, 9, null, null, Map.of());
        assertThat(zeroTicks(TechErrorReportPdfWriter.render(zin)).stream().mapToInt(List::size).sum()).isEqualTo(1);
        String zhtml = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(zin,
                com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(), null, "m.pdf").mail().html();
        assertThat(zhtml.split("src=\"cid:" + com.sitemonitor.service.mail.TechErrorZeroMark.CID + "\"", -1).length - 1).isEqualTo(1);
        // E-posta: kısaltmalı değer, sıfır işareti görseli (alt metinli, ölçülü) ve TEK ek
        var built = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(in,
                com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(), null, "m.pdf");
        String html = built.mail().html();
        assertThat(html).contains("4,4G").contains("+50M (+%1,15)").contains("681,6k").doesNotContain("4.400.000.000");
        int zeroImgs = html.split("src=\"cid:" + com.sitemonitor.service.mail.TechErrorZeroMark.CID + "\"", -1).length - 1;
        assertThat(zeroImgs).isEqualTo(2);                                                  // 2 kutucuk (değer kutusu tekrar yok)
        // Özetsiz şablonun postası: 2 değer kutusunda işaret, yine tek ek
        var nsBuilt = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(nsIn,
                com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(), null, "m.pdf");
        assertThat(nsBuilt.mail().html().split("src=\"cid:" + com.sitemonitor.service.mail.TechErrorZeroMark.CID + "\"", -1).length - 1).isEqualTo(2);
        assertThat(nsBuilt.inline()).filteredOn(i -> com.sitemonitor.service.mail.TechErrorZeroMark.CID.equals(i.cid())).hasSize(1);
        assertThat(html).contains("width=\"16\" height=\"16\" alt=\"sıfır — sorun yok\"");
        assertThat(built.inline()).filteredOn(i -> com.sitemonitor.service.mail.TechErrorZeroMark.CID.equals(i.cid())).hasSize(1)
                .allSatisfy(i -> {
                    assertThat(i.contentType()).isEqualTo("image/png");
                    assertThat(i.data()).isNotEmpty();
                });
        assertThat(built.mail().text()).contains("Kota hatası adedi: 0 ✓ (sıfır — sorun yok)");
        // Sıfırsız postada ek yok
        var plain = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(input("tr", Map.of()),
                com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(), null, "m.pdf");
        assertThat(plain.mail().html()).doesNotContain("cid:" + com.sitemonitor.service.mail.TechErrorZeroMark.CID);
        assertThat(plain.inline()).noneMatch(i -> com.sitemonitor.service.mail.TechErrorZeroMark.CID.equals(i.cid()));
    }

    /**
     * Kullanıcının sözü (2026-10-18): "teknik hata adedine 4,4G veya benzeri şeklinde ifadeler yazdığımda bu verilerin doğrudan
     * pdf'de mailde yönetici özetinde gözükmesini istemiştim." VARSAYILAN şablon (TR + EN), istemcinin gönderdiği gövde
     * (4,4G → 4.400.000.000 + üs 9) → kayıt süzgeci ({@code normalize}, katı) → saklı JSON → okuma ({@code fromStored}) → canlı
     * hesap: {@code TechErrorReportService.pdfInput} ile aynı zincir. PDF metninde ve e-posta HTML'inde yönetici özeti cümlesi,
     * özet kutucuğu "4,4G" (EN "4.4G") yazar; tam sayı hiçbir yerde yok. 2026-10-18 (veri tekrarı yok): "Verileri" bölümü
     * özette gösterilen değeri tekrar basmaz — sayı PDF'te ve e-postada tam iki kez (kutucuk + cümle).
     */
    @Test
    @DisplayName("kullanıcı isteği 2026-10-18: teknik hata adedine 4,4G yazılınca PDF ve e-postada yönetici özeti cümlesi, kutucuğu 4,4G, Verileri tekrar etmez (2026-10-18) — varsayılan TR + EN şablon")
    void technicalErrorCountTypedAbbreviatedReachesExecutiveSummary() throws IOException {
        record Case(String lang, String shown, String delta, String sentence, String label, String execTitle, String figuresTitle,
                    String ratesTitle) { }
        List<Case> cases = List.of(
                new Case("tr", "4,4G", "+400M (+%10)", "Ay içindeki teknik hata adedi 4,4G olarak gerçekleşmiştir.",
                        "Ay içindeki teknik hata adedi", "Yönetici Özeti", "Mobil Kanalı — Eylül 2026 Verileri",
                        "Mobil Kanalı — Eylül 2026 Oranları (otomatik)"),
                new Case("en", "4.4G", "+400M (+10%)", "There were 4.4G technical errors in the month.",
                        "Technical errors in the month", "Executive Summary", "Mobil Channel — September 2026 Figures",
                        "Mobil Channel — September 2026 Rates (automatic)"));
        for (Case c : cases) {
            Template t = TechErrorTemplate.defaults(c.lang());
            // İstemcinin kayıt gövdesi: "4,4G" yazılan alan = sayı + üs (techErrorModel.parseNumber / abbreviationExp)
            Map<String, Object> body = Map.of(
                    "fields", Map.of("total-tx", 200_000_000_000L, "error-count", 4_400_000_000L),
                    "units", Map.of("error-count", 9));
            TechErrorValues.Values saved = TechErrorValues.normalize(body, t);
            assertThat(saved.unit("error-count")).as(c.lang()).isEqualTo(9);
            TechErrorValues.Values stored = TechErrorValues.fromStored(TechErrorValues.toJson(saved), t);
            Map<String, Object> prev = new HashMap<>(Map.of("total-tx", 190_000_000_000L, "error-count", 4_000_000_000L));
            TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, stored, prev);
            TechErrorPdfInput in = new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of()).withPrevious(prev);

            // PDF: bölümleri içerik sırasıyla ayır (içindekiler sayfası başlıkları önce listeler — son geçiş içeriktir)
            String s = text(TechErrorReportPdfWriter.render(in)).replaceAll("[\\s\\u00a0]+", " ");
            String exec = between(s, c.execTitle(), c.figuresTitle());
            String figures = between(s, c.figuresTitle(), c.ratesTitle());
            assertThat(exec).as(c.lang() + " PDF yönetici özeti cümlesi").contains(c.sentence());
            assertThat(exec).as(c.lang() + " PDF özet kutucuğu (değer + kısa fark)").contains(c.label() + " " + c.shown() + " " + c.delta());
            // 2026-10-18 (kullanıcı isteği: veri tekrarı yok): değer özette gösterildi → Verileri bölümünde tekrar basılmaz;
            // PDF'te tam iki kez — kutucuk ve cümle
            assertThat(figures).as(c.lang() + " PDF Verileri değeri tekrar yok").doesNotContain(c.label()).doesNotContain(c.shown());
            assertThat(s.split(java.util.regex.Pattern.quote(c.shown()), -1).length - 1).as(c.lang() + " PDF'te 4,4G sayısı").isEqualTo(2);
            assertThat(s).as(c.lang() + " PDF tam sayı yok").doesNotContain("4.400.000.000").doesNotContain("4,400,000,000");

            // E-posta: özet metni, renkli kutucuk ve Verileri değer kutucuğu
            String html = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(in,
                    com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(), null, "m.pdf").mail().html();
            int tilesAt = html.indexOf("data-slot=\"te-tiles\"");
            int valuesAt = html.indexOf("data-slot=\"te-values\"");
            assertThat(tilesAt).as(c.lang() + " e-posta kutucuk şeridi").isPositive();
            assertThat(valuesAt).as(c.lang() + " e-posta değer kutucukları").isGreaterThan(tilesAt);
            String tilesEnd = "<!--[if mso]></tr></table><![endif]--></td></tr></table>";
            int tilesClose = html.indexOf(tilesEnd, tilesAt) + tilesEnd.length();
            String tiles = html.substring(tilesAt, tilesClose);
            String summaryText = html.substring(tilesClose, valuesAt);
            String values = html.substring(valuesAt, html.indexOf(tilesEnd, valuesAt));
            String cellValue = "\">" + c.label() + "</p><p style=\"[^\"]*\">" + java.util.regex.Pattern.quote(c.shown()) + "</p>";
            assertThat(tiles).as(c.lang() + " e-posta özet kutucuğu").containsPattern(cellValue);
            assertThat(tiles).as(c.lang() + " e-posta kutucuk farkı").contains(c.delta());
            assertThat(summaryText).as(c.lang() + " e-posta yönetici özeti cümlesi")
                    .contains(c.sentence().replace(c.shown(), "<strong>" + c.shown() + "</strong>"));
            assertThat(values).as(c.lang() + " e-posta Verileri değeri tekrar yok").doesNotContainPattern(cellValue)
                    .doesNotContain(c.label()).doesNotContain(c.shown());
            assertThat(html.split(java.util.regex.Pattern.quote(c.shown()), -1).length - 1).as(c.lang() + " e-postada 4,4G sayısı").isEqualTo(2);
            assertThat(html).as(c.lang() + " e-posta tam sayı yok").doesNotContain("4.400.000.000").doesNotContain("4,400,000,000");
        }
    }

    /** {@code from}'un SON geçişinden (içerik; içindekiler önce listeler) sonraki {@code to}'ya kadar olan metin. */
    private static String between(String s, String from, String to) {
        int a = s.lastIndexOf(from);
        assertThat(a).as("bölüm başlığı: " + from).isGreaterThanOrEqualTo(0);
        int b = s.indexOf(to, a + from.length());
        assertThat(b).as("sonraki bölüm başlığı: " + to).isGreaterThan(a);
        return s.substring(a, b);
    }

    @Test
    @DisplayName("S5 2026-10-17: e-posta kutucukları telefonda tek sütun (.stack); Outlook hücresi ile satır içi genişlik satırdaki sayıya göre aynı")
    void mailTileClassFollowsPerRow() {
        Template d = TechErrorTemplate.defaults("tr");
        Map<String, Object> f = new HashMap<>();
        f.put("total-tx", 1000);
        f.put("error-count", 5);
        f.put("unmapped-count", 2);
        f.put("quota-count", 1);
        f.put("sla-rate", 99.9);
        List<String> all = List.of("error-rate", "total-tx", "error-count", "unmapped-count", "quota-count", "sla-rate");
        for (int n : new int[] { 1, 2, 3, 4, 6 }) {
            Template t = new Template(d.lang(), d.title(), d.sections().stream()
                    .map(s -> "exec-summary".equals(s.id()) ? s.withTiles(all.subList(0, n)) : s).toList());
            TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, TechErrorValues.normalize(Map.of("fields", f), t), null);
            String html = com.sitemonitor.service.mail.TechErrorReportMail.build(new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9,
                    null, null, Map.of()), null, "m.pdf").html();
            String strip = html.substring(html.indexOf("data-slot=\"te-tiles\""));
            strip = strip.substring(0, strip.indexOf("</td></tr></table>", strip.indexOf("<!--[if mso]></tr></table><![endif]-->")));
            // Telefonda tek sütun: her kutucuk .stack (kullanıcı kararı S5); masaüstünde satırda en çok 3
            assertThat(strip.split("class=\"stack\"", -1).length - 1).as("%d kutucuk", n).isEqualTo(n);
            assertThat(strip).doesNotContain("class=\"tile3\"").doesNotContain("class=\"tile\"");
            // Outlook hücresi ile satır içi genişlik aynı
            String pct = n == 1 ? "100%" : n == 2 ? "50%" : "33.33%";
            assertThat(strip).contains("<td width=\"" + pct + "\"").contains("max-width:" + pct);
        }
    }

    /** E-posta kutucuğunun tonu: etiketin önündeki en yakın {@code data-tone}. */
    private static String toneOf(String html, String label) {
        int at = html.indexOf("\">" + label + "</p>");
        assertThat(at).as("kutucuk " + label).isPositive();
        int tone = html.lastIndexOf("data-tone=\"", at);
        return html.substring(tone + 11, html.indexOf('"', tone + 11));
    }

    // ── Kapakta kimlik yok (2026-11-16) ──────────────────────────────────────────────────────────────

    /** Çıktıda hiçbir zaman geçmemesi gereken kimlik / üretim sözcükleri (TR + EN). */
    static final List<String> PROVENANCE_WORDS = List.of("Hazırlayan:", "Oluşturan:", "Son düzenleyen:", "Onaylayan:", "Onay:", "Üretim:",
            "Türkiye saati", "Prepared by:", "Created by:", "Last edited by:", "Approved by:", "Approval:", "Generated:", "Turkey time");

    @Test
    @DisplayName("kapak yalnız başlık + takım · kanal · dönem: oluşturan / son düzenleyen / onaylayan / onay durumu / üretim satırı ve kişi adı yok (kullanıcı isteği 2026-11-16); ilk bölüm bandın altında başlar; TR + EN")
    void coverHasNoProvenance() throws Exception {
        TechErrorPdfInput base = input("tr", Map.of());
        TechErrorPdfInput.Provenance p = new TechErrorPdfInput.Provenance("Ayşe Yılmaz", Instant.parse("2026-09-03T11:05:00Z"),
                "Ali Veli", Instant.parse("2026-09-05T06:12:00Z"), "approved", "Mehmet PO", Instant.parse("2026-09-06T07:00:00Z"));
        TechErrorPdfInput.Provenance pending = new TechErrorPdfInput.Provenance("Ayşe Yılmaz", Instant.parse("2026-09-03T11:05:00Z"),
                null, null, "pending", null, null);
        for (TechErrorPdfInput in : List.of(base, base.withProvenance(p), base.withProvenance(pending), input("en", Map.of()),
                input("en", Map.of()).withProvenance(p))) {
            byte[] pdf = new TechErrorReportPdfWriter().write(in);
            String s = text(pdf);
            for (String w : PROVENANCE_WORDS) assertThat(s).as(w).doesNotContain(w);
            assertThat(s).doesNotContain("Ali Veli").doesNotContain("Mehmet PO").doesNotContain("03.09.2026 14:05");
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                String first = flat(pageText(doc, 1));
                assertThat(first).as("başlık ve takım · kanal · dönem kapakta").contains(flat(in.title()));
            }
        }
        // Kapak bandı kısaldı ama ilk bölüm başlığı yine bandın ALTINDA (en alçak kapak sözcüğünün altında) başlar
        List<Word> ws = words(new TechErrorReportPdfWriter().write(base.withProvenance(p)));
        float teamLine = ws.stream().filter(w -> w.page() == 1 && w.text().contains("Kanallar")).map(Word::baseline).findFirst().orElseThrow();
        float firstSection = ws.stream().filter(w -> w.page() == 1 && w.text().startsWith("Yönetici")).map(Word::baseline).findFirst().orElseThrow();
        assertThat(firstSection).as("ilk bölüm takım satırının altında").isGreaterThan(teamLine + 20);
    }

    // ── R19 (2026-10-17): üst bilgi, içindekiler, yer imleri, örnek önizleme ────────────────────────────────

    /**
     * İçindekiler sayfası mı (doğal yerleşimi ≥ 4 sayfa olan raporda 1. sayfa: kapak + içindekiler, içerik 2. sayfadan):
     * başlıkları listelediği için "başlık hangi sayfada" taramaları atlar.
     */
    static boolean tocPage(String pageText) {
        String flat = pageText.replaceAll("[\\s\\u00a0]+", " ");
        return flat.contains("İçindekiler") || flat.contains(" Contents ");
    }

    /** Sayfanın metni, KONUMA göre (üst bilgi ve sayfa numarası en sonda basılır — akış sırasıyla sonda çıkarlardı). */
    private static String pageText(PDDocument doc, int page) throws IOException {
        PDFTextStripper st = new PDFTextStripper();
        st.setSortByPosition(true);
        st.setStartPage(page);
        st.setEndPage(page);
        return st.getText(doc);
    }

    private static String flat(String s) {
        return s.replaceAll("[\\s\\u00a0]+", " ").trim();
    }

    /** Şablonun bölüm başlıkları, yer tutucular çözülmüş (raporda basılanlar bunlardan süzülür). */
    private static List<String> titles(Template t, String channel) {
        List<String> out = new ArrayList<>();
        for (var s : t.sections()) out.add(TechErrorTemplate.resolve(s.title(), channel, 2026, 9, t.lang()));
        return out;
    }

    /** Yer imleri: başlık → hedef sayfa (1 tabanlı), sırasıyla. */
    private static List<Map.Entry<String, Integer>> bookmarks(PDDocument doc) throws IOException {
        List<Map.Entry<String, Integer>> out = new ArrayList<>();
        var outline = doc.getDocumentCatalog().getDocumentOutline();
        if (outline == null) return out;
        for (var item : outline.children()) {
            var dest = (org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination) item.getDestination();
            out.add(Map.entry(item.getTitle(), dest.retrievePageNumber() + 1));
        }
        return out;
    }

    /** İçindekiler satırları (konum sırasıyla okunmuş sayfadan): başlık → sayfa numarası; üst bilgi ve sayfa numarası atlanır. */
    private static List<Map.Entry<String, Integer>> tocEntries(String tocText) {
        List<Map.Entry<String, Integer>> out = new ArrayList<>();
        java.util.regex.Pattern line = java.util.regex.Pattern.compile("^(.*?)[\\s.]+(\\d+)$");
        boolean started = false;
        for (String raw : tocText.split("\\R")) {
            String l = flat(raw);
            if (!started) {                                  // üst bilgi satırı başlıktan önce
                started = l.startsWith("İçindekiler") || l.startsWith("Contents");
                continue;
            }
            if (l.startsWith("Sayfa ") || l.startsWith("Page ")) break;
            java.util.regex.Matcher m = line.matcher(l);
            if (m.matches() && !m.group(1).isBlank()) out.add(Map.entry(m.group(1).trim(), Integer.parseInt(m.group(2))));
        }
        return out;
    }

    private static TechErrorPdfInput longReport(String lang, Map<String, Object> texts) {
        Template t = TechErrorTemplate.defaults(lang);
        List<Object> issues = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            issues.add(Map.of("id", "i" + i, "topic", "Konu " + i, "title_auto", true,
                    "description", ("Uzun açıklama satırı " + i + " ").repeat(40)));
        }
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("issues", Map.of("issues", issues), "texts", texts), t);
        return new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of());
    }

    @Test
    @DisplayName("R19 üst bilgi: kapak dışındaki her sayfada kanal · dönem + rapor başlığı; ilk sayfada yok; bandın içine içerik çizilmez; kısa raporun sayfa sayısı aynı (2)")
    void runningHeaderOnContinuationPages() throws IOException {
        for (String lang : List.of("tr", "en")) {
            byte[] pdf = TechErrorReportPdfWriter.render(input(lang, Map.of()));
            List<Word> ws = words(pdf);
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                assertThat(doc.getNumberOfPages()).as("R19 öncesiyle aynı sayfa sayısı (%s)", lang).isEqualTo(2);
            }
            // Üst bilgi taban çizgisi sayfanın üstünden 24 pt; içerik 36 + 10 pt'ten başlar
            assertThat(ws.stream().filter(w -> w.page() == 1 && w.baseline() < 32).toList()).as("kapakta üst bilgi yok").isEmpty();
            String head = ws.stream().filter(w -> w.page() == 2 && w.baseline() < 32).map(Word::text)
                    .collect(java.util.stream.Collectors.joining(" "));
            if ("tr".equals(lang)) {
                assertThat(flat(head)).startsWith("Mobil · Eylül 2026").contains("Mobil Kanalı Teknik Hata Mesajları - Eylül 2026");
            } else {
                assertThat(flat(head)).startsWith("Mobil · September 2026").contains("Mobil Channel Technical Error Messages - September 2026");
            }
            assertThat(ws.stream().filter(w -> w.page() == 2 && w.baseline() >= 32 && w.baseline() < 800).toList())
                    .as("içerik üst bilgi bandının altında (%s)", lang)
                    .allMatch(w -> w.baseline() >= 36 + PdfCanvas.HEADER_BAND - 1);
        }
    }

    @Test
    @DisplayName("R19 içindekiler: doğal yerleşimi ≥ 4 sayfa olan raporda 1. sayfada kapak bandının altında, içerik 2. sayfadan; yalnız BASILAN bölümler (boşaltılmış metin bölümü yok), numaralar son sayfalamaya göre doğru; yer imleri her bölüme bir tane, doğru sayfaya; satırlar iç bağlantı")
    void tableOfContentsAndBookmarks() throws IOException {
        TechErrorPdfInput in = longReport("tr", Map.of("trend-note", ""));      // metin bölümü bilerek boşaltıldı → basılmaz
        List<String> expected = new ArrayList<>(titles(in.template(), "Mobil"));
        expected.remove("Grafikler hakkında");
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        List<Word> ws = words(pdf);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            int pages = doc.getNumberOfPages();
            assertThat(pages).isGreaterThanOrEqualTo(TechErrorReportPdfWriter.TOC_MIN_PAGES + 1);
            String toc = pageText(doc, 1);
            assertThat(tocPage(toc)).isTrue();
            assertThat(flat(toc)).as("kapak bandı içindekilerin üstünde")
                    .startsWith("Mobil Kanalı Teknik Hata Mesajları - Eylül 2026");
            for (int p = 2; p <= pages; p++) assertThat(tocPage(pageText(doc, p))).as("içindekiler yalnız 1. sayfada: %d", p).isFalse();
            List<Map.Entry<String, Integer>> entries = tocEntries(toc);
            assertThat(entries.stream().map(Map.Entry::getKey).toList()).isEqualTo(expected);
            // Her girdinin numarası, başlığın (içindekiler dışında) İLK göründüğü sayfa; içerik 2. sayfada başlar
            for (var e : entries) {
                int first = -1;
                for (int p = 2; p <= pages && first < 0; p++) {
                    if (flat(pageText(doc, p)).contains(e.getKey())) first = p;
                }
                assertThat(first).as(e.getKey()).isEqualTo(e.getValue());
            }
            assertThat(entries.get(0).getValue()).as("ilk bölüm 2. sayfanın başında").isEqualTo(2);
            // Yer imleri: bölüm başına bir tane, aynı sıra ve sayfa
            assertThat(bookmarks(doc)).isEqualTo(entries);
            // İçindekiler satırları tıklanır (görünmez iç bağlantı)
            assertThat(doc.getPage(0).getAnnotations()).hasSize(entries.size());
            // 1. sayfa kapak: üst bilgi yok; sayfa numarası toplamı içindekiler dahil
            assertThat(ws.stream().filter(w -> w.page() == 1 && w.baseline() < 32).toList()).as("kapakta üst bilgi yok").isEmpty();
            assertThat(flat(toc)).contains("Sayfa 1 / " + pages);
            assertThat(flat(pageText(doc, 2))).startsWith("Mobil · Eylül 2026");
        }
        // Boyut merdiveni (EMBED_SCALES) PDF'i birkaç kez üretir: her geçişte (iki geçişin ikisi de) aynı içindekiler
        byte[] low = TechErrorReportPdfWriter.render(in, TechErrorReportPdfWriter.EMBED_SCALES[TechErrorReportPdfWriter.EMBED_SCALES.length - 1]);
        try (PDDocument a = Loader.loadPDF(pdf); PDDocument b = Loader.loadPDF(low)) {
            assertThat(b.getNumberOfPages()).isEqualTo(a.getNumberOfPages());
            assertThat(tocEntries(pageText(b, 1))).isEqualTo(tocEntries(pageText(a, 1)));
            assertThat(bookmarks(b)).isEqualTo(bookmarks(a));
        }
    }

    @Test
    @DisplayName("R19 inceleme: içindekiler hiçbir bölümü bölmez — doğal yerleşimde 1. sayfada başlayıp 2. sayfaya taşan yönetici özeti, içindekilerle birlikte 2. sayfadan başlar ve ARDIŞIK sayfalarda sürer (araya içindekiler girmez); numaralar = yer imleri; görselli raporda da aynı")
    void tocNeverSplitsASection() throws IOException {
        StringBuilder sum = new StringBuilder();
        for (int i = 1; i <= 120; i++) sum.append("Özetsatırı ").append(i).append(": yönetici özetinin uzun bir paragrafı, sayfalar boyunca sürer.\n\n");
        Map<String, Object> texts = Map.of("exec-summary", sum.toString().trim());
        TechErrorPdfInput plain = longReport("tr", texts);
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("annual-summary", new TechErrorPdfInput.Image(chart(800, 600, Color.BLUE), 800, 600));
        imgs.put("monthly-tx", new TechErrorPdfInput.Image(chart(800, 600, Color.RED), 800, 600));
        TechErrorPdfInput withImages = new TechErrorPdfInput(plain.template(), plain.values(), "Mobil", "Takım", 2026, 9, null, null, imgs);
        for (TechErrorPdfInput in : List.of(plain, withImages)) {
            byte[] pdf = TechErrorReportPdfWriter.render(in);
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                int pages = doc.getNumberOfPages();
                String toc = pageText(doc, 1);
                assertThat(tocPage(toc)).isTrue();
                assertThat(toc).as("içindekiler sayfasında içerik gövdesi yok").doesNotContain("Özetsatırı");
                List<Integer> bodyPages = new ArrayList<>();
                int titlePage = -1;
                for (int p = 2; p <= pages; p++) {
                    String txt = flat(pageText(doc, p));
                    assertThat(tocPage(txt)).as("içerik sayfası %d içindekiler değil", p).isFalse();
                    if (titlePage < 0 && txt.contains("Yönetici Özeti")) titlePage = p;
                    if (txt.contains("Özetsatırı")) bodyPages.add(p);
                }
                assertThat(titlePage).isEqualTo(2);
                assertThat(bodyPages).as("gövde birden çok sayfaya yayılır").hasSizeGreaterThanOrEqualTo(2);
                assertThat(bodyPages.get(0)).as("gövde başlığın sayfasında başlar").isEqualTo(titlePage);
                for (int k = 1; k < bodyPages.size(); k++) {
                    assertThat(bodyPages.get(k)).as("gövde ardışık sayfalarda sürer").isEqualTo(bodyPages.get(k - 1) + 1);
                }
                // Paragraflar sırayla ve eksiksiz: ilk ve son paragraf basılı, son paragraf son gövde sayfasında
                assertThat(flat(pageText(doc, bodyPages.get(0)))).contains("Özetsatırı 1:");
                assertThat(flat(pageText(doc, bodyPages.get(bodyPages.size() - 1)))).contains("Özetsatırı 120:");
                List<Map.Entry<String, Integer>> entries = tocEntries(toc);
                assertThat(entries).isNotEmpty();
                assertThat(bookmarks(doc)).as("içindekiler numaraları = yer imleri").isEqualTo(entries);
                for (var e : entries) assertThat(flat(pageText(doc, e.getValue()))).as(e.getKey()).contains(e.getKey());
            }
        }
    }

    @Test
    @DisplayName("R19 inceleme: kısa rapor başlığı (\"POS\") üst bilgide basılır — \"çok kısa kaldı\" kuralı yalnız KISALTILAN başlığa uygulanır")
    void shortTitleShowsInHeader() throws IOException {
        Map<String, Object> raw = new LinkedHashMap<>(TechErrorTemplate.toMap(TechErrorTemplate.defaults("tr")));
        raw.put("title", "POS");
        Template t = TechErrorTemplate.normalize(raw);
        TechErrorPdfInput base = input("tr", Map.of());
        TechErrorPdfInput in = new TechErrorPdfInput(t, base.values(), "Mobil", "Dijital Kanallar", 2026, 9, "Ayşe Yılmaz",
                Instant.parse("2026-10-02T06:30:00Z"), Map.of());
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        List<Word> ws = words(pdf);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isGreaterThanOrEqualTo(2);
        }
        String head = flat(ws.stream().filter(w -> w.page() == 2 && w.baseline() < 32).map(Word::text)
                .collect(java.util.stream.Collectors.joining(" ")));
        assertThat(head).startsWith("Mobil · Eylül 2026").endsWith("POS");
    }

    @Test
    @DisplayName("R19 inceleme: PDF belge başlığı = çözülmüş rapor başlığı (görüntüleyici sekmesi bunu gösterir); şablon önizlemesinde \"— örnek önizleme\" eki")
    void documentTitle() throws IOException {
        TechErrorPdfInput in = input("tr", Map.of());
        try (PDDocument doc = Loader.loadPDF(TechErrorReportPdfWriter.render(in))) {
            assertThat(doc.getDocumentInformation().getTitle()).isEqualTo("Mobil Kanalı Teknik Hata Mesajları - Eylül 2026");
            assertThat(doc.getDocumentCatalog().getViewerPreferences().displayDocTitle()).isTrue();
        }
        TechErrorPdfInput sample = com.sitemonitor.service.techerror.TechErrorSampleValues.previewInput(TechErrorTemplate.defaults("en"),
                "Mobile", "Digital", "Jane Doe", 2026, 9, Instant.parse("2026-10-17T09:00:00Z"));
        try (PDDocument doc = Loader.loadPDF(TechErrorReportPdfWriter.render(sample))) {
            assertThat(doc.getDocumentInformation().getTitle()).isEqualTo(sample.title() + " — sample preview");
        }
        try (PDDocument doc = Loader.loadPDF(TechErrorReportPdfWriter.render(sample.withSample(false)))) {
            assertThat(doc.getDocumentInformation().getTitle()).isEqualTo(sample.title());
        }
    }

    @Test
    @DisplayName("R19: 4 sayfadan kısa raporda içindekiler YOK (sayfa takımı aynı), yer imleri yine var — basılan her bölüme bir tane")
    void shortReportHasBookmarksButNoToc() throws IOException {
        TechErrorPdfInput in = input("tr", Map.of());
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isEqualTo(2);
            assertThat(text(pdf)).doesNotContain("İçindekiler");
            List<Map.Entry<String, Integer>> marks = bookmarks(doc);
            assertThat(marks.stream().map(Map.Entry::getKey).toList()).isEqualTo(titles(in.template(), "Mobil"));
            for (var m : marks) assertThat(flat(pageText(doc, m.getValue()))).as(m.getKey()).contains(m.getKey());
            assertThat(doc.getPage(0).getAnnotations()).isEmpty();
        }
    }

    @Test
    @DisplayName("R19 EN: içindekiler başlığı \"Contents\", üst bilgi İngilizce dönem")
    void tableOfContentsEnglish() throws IOException {
        byte[] pdf = TechErrorReportPdfWriter.render(longReport("en", Map.of()));
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            String toc = flat(pageText(doc, 1));
            assertThat(toc).contains("Contents").contains("Executive Summary").contains("Page 1 / ");
            assertThat(toc).doesNotContain("İçindekiler");
            assertThat(flat(pageText(doc, 2))).startsWith("Mobil · September 2026");
            assertThat(tocEntries(pageText(doc, 1))).isNotEmpty();
            assertThat(bookmarks(doc)).isEqualTo(tocEntries(pageText(doc, 1)));
        }
    }

    @Test
    @DisplayName("R19 şablon önizlemesi: ilk sayfada \"ÖRNEK ÖNİZLEME\" şeridi + örnek rakamlar (kapakta hazırlayan satırı yok — 2026-11-16); SONRAKİ HER sayfanın üst bilgisi \"ÖRNEK ÖNİZLEME · \" ile başlar (şerit yalnız 1. sayfada); gerçek raporda (sample=false) hiç yok")
    void sampleBannerOnFirstPage() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        TechErrorPdfInput in = com.sitemonitor.service.techerror.TechErrorSampleValues.previewInput(t, "Mobil", "Dijital Kanallar",
                "Ayşe Yılmaz", 2026, 9, Instant.parse("2026-10-17T09:00:00Z"));
        assertThat(in.sample()).isTrue();
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        String total = com.sitemonitor.service.techerror.TechErrorFormat.count((Number) in.values().fields().get("total-tx"), "tr");
        assertThat(flat(text(pdf))).contains(total);
        List<Word> ws = words(pdf);
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            String first = flat(pageText(doc, 1));
            assertThat(first).contains("ÖRNEK ÖNİZLEME — örnek değerlerle üretildi, gönderilmez")
                    .doesNotContain("Hazırlayan:").doesNotContain("Ayşe Yılmaz");
            assertThat(first.indexOf("ÖRNEK ÖNİZLEME")).as("şerit kapak bandının altında, ilk bölümden önce").isLessThan(first.indexOf("Yönetici Özeti"));
            int pages = doc.getNumberOfPages();
            assertThat(pages).isGreaterThanOrEqualTo(2);
            for (int p = 2; p <= pages; p++) {
                int pg = p;
                String head = flat(ws.stream().filter(w -> w.page() == pg && w.baseline() < 32).map(Word::text)
                        .collect(java.util.stream.Collectors.joining(" ")));
                assertThat(head).as("sayfa %d üst bilgisi", p).startsWith("ÖRNEK ÖNİZLEME · Mobil · Eylül 2026");
                assertThat(pageText(doc, p)).as("şerit yalnız 1. sayfada").doesNotContain("örnek değerlerle üretildi");
            }
        }
        String real = text(TechErrorReportPdfWriter.render(in.withSample(false)));
        assertThat(real).doesNotContain("ÖRNEK ÖNİZLEME").doesNotContain("örnek önizleme");
        // 2026-10-18: varsayılan şablonun örnek önizlemesi artık tek sayfaya sığıyor (Verileri / Oranları özete çözülür) — üst bilgi
        // denetimi için uzun bir metin bölümü devam sayfası açar
        Map<String, Object> enRaw = new LinkedHashMap<>(TechErrorTemplate.toMap(TechErrorTemplate.defaults("en")));
        @SuppressWarnings("unchecked") List<Object> enSecs = new ArrayList<>((List<Object>) enRaw.get("sections"));
        enSecs.add(Map.of("id", "long-note", "kind", "text", "title", "Long note",
                "text", "A long paragraph line that fills the page for the running header check.\n\n".repeat(60).trim()));
        enRaw.put("sections", enSecs);
        Template e = TechErrorTemplate.normalize(enRaw);
        byte[] enPdf = TechErrorReportPdfWriter.render(com.sitemonitor.service.techerror.TechErrorSampleValues.previewInput(e, "Mobile",
                "Digital", "Jane Doe", 2026, 9, Instant.parse("2026-10-17T09:00:00Z")));
        String en = flat(text(enPdf));
        assertThat(en).contains("SAMPLE PREVIEW — generated with sample values, never sent").doesNotContain("Prepared by:").doesNotContain("Jane Doe");
        String enHead = flat(words(enPdf).stream().filter(w -> w.page() == 2 && w.baseline() < 32).map(Word::text)
                .collect(java.util.stream.Collectors.joining(" ")));
        assertThat(enHead).startsWith("SAMPLE PREVIEW · Mobile · September 2026");
        assertThat(TechErrorReportPdfWriter.previewFileName("Bireysel İnternet Şubesi", "tr")).isEqualTo("bireysel-internet-subesi-sablon-onizleme.pdf");
        assertThat(TechErrorReportPdfWriter.previewFileName("POS", "en")).isEqualTo("pos-template-preview.pdf");
    }

    // ── Anomali konuları (2026-10-18) ────────────────────────────────────────────────────────────────

    static Map<String, Object> topic(String id, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("topic", "Konu " + id);
        m.put("title_auto", true);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** Varsayılan şablonun anomali bölümü, verilen anahtarlarla (ör. no_impact_display = hide_topic). */
    @SuppressWarnings("unchecked")
    static Template withIssueOption(String lang, String key, Object value) {
        Map<String, Object> raw = new LinkedHashMap<>(TechErrorTemplate.toMap(TechErrorTemplate.defaults(lang)));
        List<Map<String, Object>> secs = new ArrayList<>();
        for (Map<String, Object> sec : (List<Map<String, Object>>) raw.get("sections")) {
            Map<String, Object> sc = new LinkedHashMap<>(sec);
            if ("issues".equals(sec.get("kind"))) sc.put(key, value);
            secs.add(sc);
        }
        raw.put("sections", secs);
        return TechErrorTemplate.normalize(raw);
    }

    static TechErrorPdfInput anomalyInput(Template t, List<Object> topics, Map<String, TechErrorPdfInput.Image> imgs) {
        TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, TechErrorValues.normalize(
                Map.of("fields", Map.of("error-count", 5000), "issues", Map.of("issues", topics)), t, java.time.YearMonth.of(2026, 9)), null);
        return new TechErrorPdfInput(t, v, "Mobil", "Dijital Kanallar", 2026, 9, "Ayşe Yılmaz", Instant.parse("2026-10-02T06:30:00Z"), imgs);
    }

    @Test
    @DisplayName("anomali (TR): başlığın altında cevaplardan kurulan giriş metni (zaman, adet, pay, Kesinti ID, müşteri), ardından açıklama ve konunun görselleri (tam genişlik, açıklaması üstte); müşteri etkisi yok → 'Müşteri etkisi yok.'; eski sayaç satırı yok")
    void anomalyLeadAndImages() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("iss:issues:k1:1", new TechErrorPdfInput.Image(chart(1200, 400, Color.BLUE), 1200, 400));
        TechErrorPdfInput in = anomalyInput(t, List.of(
                topic("k1", "date", "2026-09-12", "start", "14:00", "end", "15:30", "errors", 170, "outage", true, "outage_id", "INC-2026-0915",
                        "impact", true, "customers", 320, "description", "Limit sorgusu zaman aşımına uğradı.", "captions", Map.of("1", "Hata grafiği")),
                topic("k2", "errors", 25, "outage", false, "impact", false)), imgs);
        String s = text(TechErrorReportPdfWriter.render(in)).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).contains("1. Konu k1: Hata Artışı")
                .contains("12 Eylül 2026, 14:00–15:30 arasında 170 teknik hata alındı; bu, dönemdeki tüm teknik hataların %3,4 kadarıdır.")
                .contains("Kesinti kaynaklıdır (Kesinti ID: INC-2026-0915). Müşteri etkisi: 320 müşteri.")
                .contains("Limit sorgusu zaman aşımına uğradı.").contains("Hata grafiği")
                .contains("2. Konu k2: Hata Artışı").contains("Bu konu nedeniyle 25 teknik hata alındı; bu, dönemdeki tüm teknik hataların %0,5 kadarıdır.")
                .contains("Kesinti kaynaklı değildir. Müşteri etkisi yok.")
                .doesNotContain("Etkilenen müşteri sayısı:");
        // Giriş metni açıklamadan önce, görselin açıklaması açıklamadan sonra
        assertThat(s.indexOf("Kesinti kaynaklıdır")).isLessThan(s.indexOf("Limit sorgusu"));
        assertThat(s.indexOf("Limit sorgusu")).isLessThan(s.indexOf("Hata grafiği"));
        // Görsel tam genişlikte çizilir (marka logosu küçük)
        List<float[]> drawn = drawnImages(TechErrorReportPdfWriter.render(in)).stream().filter(x -> x[0] > 120).toList();
        assertThat(drawn).hasSize(1);
        assertThat(drawn.get(0)[0]).isGreaterThan(450f);
    }

    @Test
    @DisplayName("anomali: 'konuyu rapora alma' — müşteri etkisi olmayan konu PDF'e hiç girmez, numaralar basılanlara göre; hepsi etkisizse not; EN giriş metni")
    void anomalyHideTopicAndEnglish() throws IOException {
        Template hide = withIssueOption("tr", "no_impact_display", "hide_topic");
        String s = text(TechErrorReportPdfWriter.render(anomalyInput(hide, List.of(
                topic("k1", "errors", 10, "impact", false), topic("k2", "errors", 20, "impact", true)), Map.of())))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).doesNotContain("Konu k1").contains("1. Konu k2: Hata Artışı").doesNotContain("2. Konu");
        String none = text(TechErrorReportPdfWriter.render(anomalyInput(hide, List.of(topic("k1", "impact", false)), Map.of())))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(none).doesNotContain("Konu k1").contains("Bu ay müşteri etkisi olan bir konu yok.");

        Template en = TechErrorTemplate.defaults("en");
        String e = text(TechErrorReportPdfWriter.render(anomalyInput(en, List.of(topic("k1", "date", "2026-09-30", "start", "23:30",
                "end", "01:15", "end_next_day", true, "errors", 1, "outage", false, "impact", false)), Map.of()))).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(e).contains("1. Konu k1: Error Increase")
                .contains("On 30 September 2026, 23:30 – 01:15 the next day, 1 technical error occurred; this is 0.02% of all technical errors in the period.")
                .contains("It was not caused by an outage. No customer impact.");
    }

    @Test
    @DisplayName("anomali + kısaltma (2026-10-18): '1,25M' yazılan konu hata adedi giriş metninde PDF'te ve e-postada '1,25M' (müşteri '4,4k'); pay SAYIYLA hesaplanır (1.250.000 ÷ 50.000.000 = %2,5); konu adedine sıfır işareti yok; eski düzen sayaç satırı da kısaltmalı")
    void anomalyAbbreviatedCounts() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, Object> raw = Map.of("fields", Map.of("error-count", 50_000_000),
                "issues", Map.of("issues", List.of(
                        topic("k1", "date", "2026-09-12", "errors", 1_250_000, "impact", true, "customers", 4400),
                        topic("k2", "errors", 0, "impact", false))),
                "units", Map.of("error-count", 6, "issues.issues.k1.errors", 6, "issues.issues.k1.customers", 3, "issues.issues.k2.errors", 3));
        TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t,
                TechErrorValues.normalize(raw, t, java.time.YearMonth.of(2026, 9)), null);
        // Pay sayıyla: kısaltma yalnız gösterim (0 adetin üssü saklanmaz)
        assertThat(v.issues().get("issues").get(0).share().doubleValue()).isEqualTo(2.5);
        assertThat(v.issueUnit("issues", "k1", "errors")).isEqualTo(6);
        assertThat(v.issueUnit("issues", "k2", "errors")).isNull();
        TechErrorPdfInput in = new TechErrorPdfInput(t, v, "Mobil", "Takım", 2026, 9, null, null, Map.of());
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        String s = text(pdf).replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).contains("12 Eylül 2026 tarihinde 1,25M teknik hata alındı; bu, dönemdeki tüm teknik hataların %2,5 kadarıdır.")
                .contains("Müşteri etkisi: 4,4k müşteri.")
                .contains("Bu konu nedeniyle 0 teknik hata alındı; bu, dönemdeki tüm teknik hataların %0 kadarıdır.")
                .doesNotContain("1.250.000 teknik hata").doesNotContain("4.400 müşteri");
        // Konu adedi sıfır işaretini çizmez (gösterge kartları dışında işaret yok)
        int ticks = 0;
        for (List<float[]> p : zeroTicks(pdf)) ticks += p.size();
        String html = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(in, null, null, "m.pdf").mail().html();
        String card = html.substring(html.indexOf("data-slot=\"te-issue\""));
        assertThat(card).contains("<strong>1,25M</strong> teknik hata alındı").contains("<strong>%2,5</strong>")
                .contains("Müşteri etkisi: <strong>4,4k</strong> müşteri.").doesNotContain("cid:te-zero-ok");
        // Eski düzen: sayaç satırı da kısaltmalı
        Template legacy = com.sitemonitor.service.techerror.TechErrorTestTemplates.beforeAnomaly("tr");
        TechErrorValues.Values lv = TechErrorValues.normalize(Map.of("issues", Map.of("issues", List.of(
                topic("k1", "customers", 1200, "errors", 3_400_000))), "units", Map.of("issues.issues.k1.errors", 6)), legacy);
        String ls = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(legacy, lv, "Mobil", "Takım", 2026, 9, null, null, Map.of())))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(ls).contains("Etkilenen müşteri sayısı: 1.200 Bu konudan kaynaklı teknik hata adedi: 3,4M");
        assertThat(ticks).as("konu adedine işaret yok").isZero();
    }

    @Test
    @DisplayName("anomali: eski düzendeki bölüm (2026-10-18 öncesi şablon) eski sayaç satırını basar — giriş metni yok")
    void anomalyLegacyLayoutUnchanged() throws IOException {
        Template legacy = com.sitemonitor.service.techerror.TechErrorTestTemplates.beforeAnomaly("tr");
        TechErrorValues.Values v = TechErrorValues.normalize(Map.of("issues", Map.of("issues", List.of(
                topic("k1", "customers", 1200, "errors", 3400)))), legacy);
        String s = text(TechErrorReportPdfWriter.render(new TechErrorPdfInput(legacy, v, "Mobil", "Takım", 2026, 9, null, null, Map.of())))
                .replaceAll("[\\s\\u00a0]+", " ");
        assertThat(s).contains("Etkilenen müşteri sayısı: 1.200 Bu konudan kaynaklı teknik hata adedi: 3.400")
                .doesNotContain("teknik hata alındı").doesNotContain("Müşteri etkisi:");
    }

    @Test
    @DisplayName("anomali: konu başlığı sayfa sonunda yalnız kalmaz — her başlığın ardından aynı sayfada giriş metni gelir (konu sayısı tarayarak)")
    void anomalyTitleNeverOrphaned() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        for (int n = 6; n <= 18; n += 3) {
            List<Object> topics = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                topics.add(topic("k" + i, "date", "2026-09-12", "start", "14:00", "end", "15:30", "errors", 10 + i, "outage", false,
                        "impact", false, "description", ("Satır " + i + " açıklaması ").repeat(14)));
            }
            byte[] pdf = TechErrorReportPdfWriter.render(anomalyInput(t, topics, Map.of()));
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                int titles = 0;
                for (int pg = 1; pg <= doc.getNumberOfPages(); pg++) {
                    PDFTextStripper st = new PDFTextStripper();
                    st.setStartPage(pg);
                    st.setEndPage(pg);
                    String[] lines = st.getText(doc).split("\\R");
                    if (tocPage(String.join(" ", lines))) continue;
                    for (int i = 0; i < lines.length; i++) {
                        if (!lines[i].matches("\\d+\\. Konu k\\d+: Hata Artışı")) continue;
                        titles++;
                        assertThat(i + 1).as("konu sayısı %d, sayfa %d: %s", n, pg, lines[i]).isLessThan(lines.length);
                        assertThat(lines[i + 1]).as("konu sayısı %d, sayfa %d", n, pg).startsWith("12 Eylül 2026");
                    }
                }
                assertThat(titles).as("konu sayısı %d", n).isEqualTo(n);
            }
        }
    }

    @Test
    @DisplayName("anomali (inceleme 2026-10-18): giriş metni ve açıklaması olmayan, yalnız görseli olan konunun başlığı ilk görsel satırıyla"
            + " aynı sayfada (30 pt'lik pay başlığı sayfa sonunda yalnız bırakıyordu) — önündeki konu sayısı sayfadaki yeri kaydırır")
    void anomalyImageOnlyTopicTitleNeverOrphaned() throws IOException {
        Template t = TechErrorTemplate.defaults("tr");
        Map<String, TechErrorPdfInput.Image> imgs = new LinkedHashMap<>();
        imgs.put("iss:issues:img:1", new TechErrorPdfInput.Image(chart(1200, 600, Color.BLUE), 1200, 600));
        for (int n = 0; n <= 14; n++) {
            List<Object> topics = new ArrayList<>();
            for (int i = 0; i < n; i++) topics.add(topic("k" + i, "description", ("Satır " + i + " açıklaması ").repeat(9)));
            topics.add(topic("img", "captions", Map.of("1", "Yalnız görselli konunun grafiği")));
            byte[] pdf = TechErrorReportPdfWriter.render(anomalyInput(t, topics, imgs));
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                int titlePage = -1, captionPage = -1;
                for (int pg = 1; pg <= doc.getNumberOfPages(); pg++) {
                    PDFTextStripper st = new PDFTextStripper();
                    st.setStartPage(pg);
                    st.setEndPage(pg);
                    String txt = st.getText(doc).replaceAll("[\\s\\u00a0]+", " ");
                    if (tocPage(txt)) continue;
                    if (titlePage < 0 && txt.contains("Konu img: Hata Artışı")) titlePage = pg;
                    if (captionPage < 0 && txt.contains("Yalnız görselli konunun grafiği")) captionPage = pg;
                }
                assertThat(titlePage).as("önünde %d konu", n).isPositive();
                assertThat(captionPage).as("önünde %d konu", n).isEqualTo(titlePage);
            }
        }
    }

    // ── Veri tekrarı yok (2026-10-18) ───────────────────────────────────────────────────────────────────

    /**
     * Gerçekçi dolu rapor (kullanıcı isteği 2026-10-18: "Verileri ve Oranları (otomatik) kısımlarındaki veriler Yönetici
     * Özeti'nde tekrarlanıyor"): varsayılan şablon, bütün adetler girilmiş (teknik hata adedi "4,4G" kısaltmasıyla), kesinti
     * VAR, SLA girilmiş, oranlar hesaplanmış, iki not dolu, bir anomali konusu; geçen ay teknik hata adedi ve oranı var.
     */
    static TechErrorPdfInput realistic(String lang, int extraIssues, Map<String, Object> texts, Template template) {
        Template t = template != null ? template : TechErrorTemplate.defaults(lang);
        boolean en = "en".equals(lang);
        Map<String, Object> f = new HashMap<>();
        f.put("total-tx", 200_000_000_000L);
        f.put("error-count", 4_400_000_000L);
        f.put("unmapped-count", 123_456);
        f.put("unmapped-note", en ? "New error codes were not mapped; **E-1042** card limit." : "Yeni hata kodları eşlenmedi; **E-1042** kart limiti.");
        f.put("quota-count", 7_890);
        f.put("quota-note", en ? "The quota was exceeded on the campaign day." : "Kampanya gününde kota aşıldı.");
        f.put("had-outage", true);
        f.put("outage-errors", 400_000_000);
        f.put("sla-rate", 99.97);
        f.put("tx-increase", true);               // geçen ayın toplam işlem adedi yok → elle girilir (MANUAL)
        f.put("tx-increase-pct", 5.26);
        List<Object> issues = new ArrayList<>();
        issues.add(Map.of("id", "a", "topic", en ? "Card Limit" : "Kart Limiti", "title_auto", true, "customers", 1_200, "errors", 681_600,
                "description", en ? "Limit query timed out on 12 September." : "12 Eylül'de limit sorgusu zaman aşımına uğradı."));
        for (int i = 0; i < extraIssues; i++) {
            issues.add(Map.of("id", "x" + i, "topic", "Konu " + i, "title_auto", true,
                    "description", ("Uzun açıklama satırı " + i + " ").repeat(40)));
        }
        Map<String, Object> body = new HashMap<>(Map.of("fields", f, "issues", Map.of("issues", issues), "units", Map.of("error-count", 9)));
        if (texts != null) body.put("texts", texts);
        Map<String, Object> prev = new HashMap<>(Map.of("error-count", 4_000_000_000L, "error-rate", 2.1));
        TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t, TechErrorValues.normalize(body, t), prev);
        return new TechErrorPdfInput(t, v, "Mobil", "Dijital Kanallar", 2026, 9, "Ayşe Yılmaz", Instant.parse("2026-10-02T06:30:00Z"),
                Map.of()).withPrevious(prev);
    }

    /** Kutucukta çizilen değerler (kutucuk + cümlede: iki kez) ve yalnız cümlede yazılanlar (bir kez). */
    static final List<String> TILE_FIGURES = List.of("error-rate", "total-tx", "error-count", "unmapped-count", "quota-count", "sla-rate");
    static final List<String> SENTENCE_FIGURES = List.of("error-rate-excl", "tx-increase-pct", "unmapped-rate", "quota-rate", "outage-errors",
            "outage-share");

    /** Alanın PDF / e-postadaki biçimli değeri (aynı biçimleyici, kısaltma üssüyle). */
    static String shownValue(TechErrorPdfInput in, String id) {
        for (var f : in.template().allFields()) {
            if (f.id().equals(id)) {
                return com.sitemonitor.service.techerror.TechErrorFormat.value(f, in.values().fields().get(id), in.template().lang(),
                        in.values().unit(id));
            }
        }
        throw new AssertionError("alan yok: " + id);
    }

    /** Değerin metindeki geçiş sayısı; komşu rakam / ayraçla birleşik geçiş sayılmaz ("%2" ≠ "%2,2", "7.890" ≠ "17.890"). */
    static int occurrences(String text, String value) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<![0-9A-Za-z.,%])" + java.util.regex.Pattern.quote(value)
                + "(?![0-9A-Za-z]|[.,][0-9])").matcher(text);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    /** İçindekiler sayfaları dışındaki sayfaların metni (üst bilgi rakam taşımaz), düzleştirilmiş. */
    static String body(byte[] pdf) throws IOException {
        StringBuilder b = new StringBuilder();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            for (int p = 1; p <= doc.getNumberOfPages(); p++) {
                PDFTextStripper st = new PDFTextStripper();
                st.setStartPage(p);
                st.setEndPage(p);
                String page = st.getText(doc);
                if (tocPage(page)) continue;
                b.append(page).append('\n');
            }
        }
        return b.toString().replaceAll("[\\s\\u00a0]+", " ");
    }

    @Test
    @DisplayName("2026-10-18 veri tekrarı yok + Verileri kaldırıldı (kullanıcı kararı): varsayılan TR + EN şablon, gerçekçi dolu rapor — Verileri ve Oranları hiç basılmaz; her rakam özette (kutucuktakiler kutucuk + cümle), kesinti cümlesi bir kez, iki not özetin sonunda alan adlarıyla bir kez")
    void noDuplicateFiguresInPdf() throws IOException {
        for (String lang : List.of("tr", "en")) {
            boolean en = "en".equals(lang);
            TechErrorPdfInput in = realistic(lang, 0, null, null);
            assertThat(shownValue(in, "error-count")).as(lang).isEqualTo(en ? "4.4G" : "4,4G");
            String s = body(TechErrorReportPdfWriter.render(in));
            String figuresTitle = en ? "Mobil Channel — September 2026 Figures" : "Mobil Kanalı — Eylül 2026 Verileri";
            String ratesTitle = en ? "Mobil Channel — September 2026 Rates (automatic)" : "Mobil Kanalı — Eylül 2026 Oranları (otomatik)";
            String issuesTitle = en ? "Errors With an Abnormal Increase" : "Anormal Artış Gösteren Hatalar";
            assertThat(s).as(lang + " Verileri basılmaz: her değeri özette").doesNotContain(figuresTitle);
            assertThat(s).as(lang + " Oranları basılmaz: her oran özette").doesNotContain(ratesTitle);
            int issuesAt = s.indexOf(issuesTitle);
            assertThat(issuesAt).isPositive();
            String summary = s.substring(0, issuesAt);
            String rest = s.substring(issuesAt);
            for (String id : TILE_FIGURES) {
                String val = shownValue(in, id);
                assertThat(occurrences(summary, val)).as(lang + " " + id + " = " + val + " özette kutucuk + cümle").isEqualTo(2);
                assertThat(occurrences(rest, val)).as(lang + " " + id + " = " + val + " özet dışında tekrar yok").isZero();
            }
            for (String id : SENTENCE_FIGURES) {
                String val = shownValue(in, id);
                assertThat(occurrences(s, val)).as(lang + " " + id + " = " + val + " PDF'te bir kez").isEqualTo(1);
                assertThat(occurrences(summary, val)).as(lang + " " + id + " özette").isEqualTo(1);
            }
            // Kesinti cümlesi bir kez; soru hiçbir yerde
            assertThat(count(s, en ? "There was an outage in the period." : "Dönemde kesinti yaşanmıştır.")).as(lang).isEqualTo(1);
            assertThat(s).doesNotContain(en ? "Was there an outage in the period?" : "Dönemde kesinti oldu mu?");
            // Notlar özetin SONUNDA (son cümleden sonra, anomalilerden önce), alan adıyla, bir kez
            int lastSentence = summary.indexOf(en ? "Under the SLA commitment" : "SLA taahhüdü kapsamında");
            for (String part : en
                    ? List.of("About the unmapped errors", "E-1042 card limit", "About the quota errors", "The quota was exceeded on the campaign day.")
                    : List.of("Map yapılmamış hatalar hakkında açıklama", "E-1042 kart limiti", "Kota hataları hakkında açıklama",
                            "Kampanya gününde kota aşıldı.")) {
                assertThat(count(s, part)).as(lang + " bir kez: " + part).isEqualTo(1);
                assertThat(summary.indexOf(part)).as(lang + " özetin sonunda: " + part).isGreaterThan(lastSentence);
            }
            // Anomali adetleri kendi bölümünde, bir kez
            assertThat(occurrences(s, en ? "681,600" : "681.600")).isEqualTo(1);
            assertThat(occurrences(s, en ? "1,200" : "1.200")).isEqualTo(1);
            for (String label : en
                    ? List.of("Total transactions", "Technical errors in the month", "Technical errors caused by outages", "Above the SLA target?")
                    : List.of("Toplam işlem adedi", "Ay içindeki teknik hata adedi", "Kesinti kaynaklı teknik hata adedi", "SLA hedefin üstünde mi?")) {
                assertThat(rest).as(lang + " tekrar yok: " + label).doesNotContain(label);
            }
            String yes = en ? "Yes" : "Evet";
            assertThat(java.util.regex.Pattern.compile("(?<!\\p{L})" + yes + "(?!\\p{L})").matcher(s).results().count())
                    .as(lang + " evet/hayır kartı yok").isZero();
            // Oranların etiketleri hiçbir yerde (özet cümleleri kendi sözcükleriyle yazar)
            assertThat(s).doesNotContain(en ? "Share of unmapped errors in technical errors" : "Map yapılmamış hataların teknik hatalara oranı")
                    .doesNotContain(en ? "Change compared with the previous month" : "Önceki aya göre değişim oranı");
            // Kapanış (yöntem) notu yok (2026-12-25)
            assertNoClosingNote(s);
        }
    }

    static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) n++;
        return n;
    }

    @Test
    @DisplayName("2026-10-18 veri tekrarı yok + Verileri kaldırıldı, e-posta: aynı rapor TR + EN — HTML ve düz metinde Verileri / Oranları yok, değer kutucuğu yok; her rakam özette (kutucuktakiler şerit + cümle), notlar özetin sonunda bir kez")
    void noDuplicateFiguresInMail() {
        for (String lang : List.of("tr", "en")) {
            boolean en = "en".equals(lang);
            TechErrorPdfInput in = realistic(lang, 0, null, null);
            var m = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(in, com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(),
                    null, "m.pdf").mail();
            String figuresTitle = en ? "Mobil Channel — September 2026 Figures" : "Mobil Kanalı — Eylül 2026 Verileri";
            String ratesTitle = en ? "Rates (automatic)" : "Oranları (otomatik)";
            String issuesTitle = en ? "Errors With an Abnormal Increase" : "Anormal Artış Gösteren Hatalar";
            java.util.Locale tr = java.util.Locale.forLanguageTag("tr");
            for (String doc : List.of(m.html(), m.text())) {
                boolean plain = doc == m.text();                     // düz metin eşinde başlıklar büyük harf (MailDoc.heading)
                assertThat(doc).as(lang + " Verileri yok").doesNotContain(plain ? figuresTitle.toUpperCase(tr) : figuresTitle);
                assertThat(doc).as(lang + " Oranları yok").doesNotContain(plain ? ratesTitle.toUpperCase(tr) : ratesTitle);
                int issuesAt = doc.indexOf(plain ? issuesTitle.toUpperCase(tr) : issuesTitle);
                assertThat(issuesAt).as(lang + " anomaliler" + (plain ? " (düz metin)" : "")).isPositive();
                String summary = doc.substring(0, issuesAt);
                String rest = doc.substring(issuesAt);
                for (String id : TILE_FIGURES) {
                    String val = shownValue(in, id);
                    assertThat(occurrences(summary, val)).as(lang + " " + id + " = " + val + " şerit + cümle").isEqualTo(2);
                    assertThat(occurrences(rest, val)).as(lang + " " + id + " tekrar yok").isZero();
                }
                for (String id : SENTENCE_FIGURES) {
                    String val = shownValue(in, id);
                    assertThat(occurrences(doc, val)).as(lang + " " + id + " = " + val + " bir kez").isEqualTo(1);
                }
                assertThat(count(doc, en ? "There was an outage in the period." : "Dönemde kesinti yaşanmıştır.")).as(lang).isEqualTo(1);
                for (String label : en ? List.of("About the unmapped errors", "About the quota errors")
                        : List.of("Map yapılmamış hatalar hakkında açıklama", "Kota hataları hakkında açıklama")) {
                    assertThat(count(doc, label)).as(lang + " not bir kez: " + label).isEqualTo(1);
                    assertThat(summary).as(lang + " not özette: " + label).contains(label);
                }
            }
            String html = m.html();
            assertThat(html).as(lang + " değer kutucuğu yok").doesNotContain("data-slot=\"te-values\"").contains("data-slot=\"te-tiles\"")
                    .contains("<strong>E-1042</strong>");
        }
    }

    @Test
    @DisplayName("2026-12-25: kesinti kaynaklı teknik hata adedi anomali konularından toplanır — PDF ve e-postadaki kesinti cümlesi TOPLAMI yazar (girilen değer yok sayılır, rapora alınmayan konu da sayılır)")
    void issueSumFeedsOutageSentence() throws IOException {
        for (String lang : List.of("tr", "en")) {
            boolean en = "en".equals(lang);
            Template base = TechErrorTemplate.defaults(lang);
            List<TechErrorTemplate.Section> secs = new ArrayList<>();
            for (var sec : base.sections()) {
                if ("issues".equals(sec.kind())) {
                    var o = sec.opts();                               // "müşteri etkisi yoksa konuyu rapora alma"
                    sec = sec.withOptions(new TechErrorTemplate.IssueOptions(o.askTime(), o.timeLabel(), o.askOutage(), o.outageLabel(),
                            o.outageIdLabel(), o.askImpact(), o.impactLabel(), "hide_topic", o.allowImages(), o.ratioOf()));
                }
                secs.add(sec);
            }
            Template t = new Template(base.lang(), base.title(), secs);
            Map<String, Object> f = new HashMap<>();
            f.put("total-tx", 1_000_000);
            f.put("error-count", 5_000);
            f.put("had-outage", true);
            f.put("outage-errors", 400_000_000);                      // istemcinin değeri — toplam onun yerine geçer
            List<Object> issues = List.of(
                    Map.of("id", "a", "topic", "Kart", "title_auto", true, "errors", 1_200, "outage", true, "outage_id", "INC-1",
                            "impact", true, "customers", 10),
                    Map.of("id", "b", "topic", "Limit", "title_auto", true, "errors", 300, "outage", true, "outage_id", "INC-2",
                            "impact", false),                         // PDF / e-postaya girmez ama toplama sayılır
                    Map.of("id", "c", "topic", "Diğer", "title_auto", true, "errors", 9_999, "outage", false));
            TechErrorValues.Values v = com.sitemonitor.service.techerror.TechErrorCalc.apply(t,
                    TechErrorValues.normalize(Map.of("fields", f, "issues", Map.of("issues", issues)), t), Map.of());
            assertThat(v.fields()).as(lang).containsEntry("outage-errors", 1_500L).containsEntry("outage-share", 30L);
            TechErrorPdfInput in = new TechErrorPdfInput(t, v, "Mobil", "Dijital Kanallar", 2026, 9, "Ayşe Yılmaz",
                    Instant.parse("2026-10-02T06:30:00Z"), Map.of());
            String sentence = en ? "1,500 technical errors were caused by outages" : "Teknik hataların 1.500 adedi kesinti kaynaklı";
            String pdf = body(TechErrorReportPdfWriter.render(in));
            assertThat(pdf).as(lang).contains(sentence).doesNotContain(en ? "400,000,000" : "400.000.000")
                    .doesNotContain("INC-2");                                  // gizlenen konu basılmaz (yine de toplandı)
            var m = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(in, com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(),
                    null, "m.pdf").mail();
            assertThat(m.text()).as(lang).contains(sentence);
            assertThat(m.html()).as(lang).contains(en ? "1,500" : "1.500").doesNotContain(en ? "400,000,000" : "400.000.000");
        }
    }

    /** Kesinti cümlesi göçünden ÖNCE açılmış rapor: kopyalanmış şablonun özetinde kesinti cümlesi yok (bugünkü varsayılan − cümle). */
    static Template withoutOutageLine(String lang) {
        Template d = TechErrorTemplate.defaults(lang);
        String line = "en".equals(lang) ? TechErrorTemplate.OUTAGE_LINE_EN : TechErrorTemplate.OUTAGE_LINE_TR;
        List<com.sitemonitor.service.techerror.TechErrorTemplate.Section> secs = new ArrayList<>();
        for (var sec : d.sections()) {
            if (!"summary".equals(sec.kind())) {
                secs.add(sec);
                continue;
            }
            List<String> lines = new ArrayList<>(sec.lines());
            assertThat(lines.remove(line)).as(lang + " varsayılanda kesinti cümlesi").isTrue();
            secs.add(sec.withLines(List.copyOf(lines)));
        }
        return TechErrorTemplate.normalize(TechErrorTemplate.toMap(new Template(d.lang(), d.title(), List.copyOf(secs))));
    }

    @Test
    @DisplayName("bütünleştirme incelemesi 2026-10-18: ESKİ rapor (kopyalanmış özetinde kesinti cümlesi yok) — kesinti cevabını hiçbir cümle yazmaz, Verileri PDF'te ve e-postada YERİNDE kalır: \"Dönemde kesinti oldu mu?\" + notlar (bir kez, özette değil); özette gösterilen değerler orada tekrar basılmaz")
    void oldReportWithoutOutageSentenceKeepsFiguresSection() throws IOException {
        for (String lang : List.of("tr", "en")) {
            boolean en = "en".equals(lang);
            TechErrorPdfInput in = realistic(lang, 0, null, withoutOutageLine(lang));
            String figuresTitle = en ? "Mobil Channel — September 2026 Figures" : "Mobil Kanalı — Eylül 2026 Verileri";
            String question = en ? "Was there an outage in the period?" : "Dönemde kesinti oldu mu?";
            String issuesTitle = en ? "Errors With an Abnormal Increase" : "Anormal Artış Gösteren Hatalar";
            List<String> notes = en
                    ? List.of("About the unmapped errors", "E-1042 card limit", "About the quota errors", "The quota was exceeded on the campaign day.")
                    : List.of("Map yapılmamış hatalar hakkında açıklama", "E-1042 kart limiti", "Kota hataları hakkında açıklama",
                            "Kampanya gününde kota aşıldı.");
            // PDF
            String s = body(TechErrorReportPdfWriter.render(in));
            int figuresAt = s.indexOf(figuresTitle);
            assertThat(figuresAt).as(lang + " Verileri basılır").isPositive();
            int issuesAt = s.indexOf(issuesTitle);
            assertThat(issuesAt).as(lang).isGreaterThan(figuresAt);
            String figures = s.substring(figuresAt, issuesAt);
            assertThat(count(s, question)).as(lang + " kesinti sorusu bir kez").isEqualTo(1);
            assertThat(figures).as(lang + " soru Verileri'nde").contains(question);
            assertThat(s).as(lang + " kesinti cümlesi yok").doesNotContain(en ? "There was an outage in the period." : "Dönemde kesinti yaşanmıştır.");
            for (String part : notes) {
                assertThat(count(s, part)).as(lang + " PDF not bir kez: " + part).isEqualTo(1);
                assertThat(figures).as(lang + " not Verileri'nde: " + part).contains(part);
            }
            for (String id : TILE_FIGURES) {
                assertThat(occurrences(figures, shownValue(in, id))).as(lang + " " + id + " Verileri'nde tekrar yok").isZero();
            }
            // E-posta (HTML + düz metin)
            var m = com.sitemonitor.service.mail.TechErrorReportMail.buildFull(in, com.sitemonitor.service.mail.TechErrorMailImages.Result.empty(),
                    null, "m.pdf").mail();
            java.util.Locale tr = java.util.Locale.forLanguageTag("tr");
            for (String doc : List.of(m.html(), m.text())) {
                boolean plain = doc == m.text();
                int fAt = doc.indexOf(plain ? figuresTitle.toUpperCase(tr) : figuresTitle);
                assertThat(fAt).as(lang + " e-posta Verileri" + (plain ? " (düz metin)" : "")).isPositive();
                int iAt = doc.indexOf(plain ? issuesTitle.toUpperCase(tr) : issuesTitle);
                assertThat(iAt).isGreaterThan(fAt);
                String mf = doc.substring(fAt, iAt);
                assertThat(count(doc, question)).as(lang + " e-posta soru bir kez").isEqualTo(1);
                assertThat(mf).contains(question);
                for (String label : en ? List.of("About the unmapped errors", "About the quota errors")
                        : List.of("Map yapılmamış hatalar hakkında açıklama", "Kota hataları hakkında açıklama")) {
                    assertThat(count(doc, label)).as(lang + " e-posta not bir kez: " + label).isEqualTo(1);
                    assertThat(mf).as(lang + " e-posta not Verileri'nde: " + label).contains(label);
                }
            }
        }
    }

    @Test
    @DisplayName("2026-10-18: basılmayan Verileri ve Oranları bölümleri içindekilerde ve yer imlerinde de yok; numaralar son sayfalamaya göre doğru (uzun gerçekçi rapor, TR + EN)")
    void omittedSectionNotInTocOrBookmarks() throws IOException {
        for (String lang : List.of("tr", "en")) {
            boolean en = "en".equals(lang);
            TechErrorPdfInput in = realistic(lang, 29, null, null);       // + 1 = 30 konu (bölüm sınırı)
            List<String> expected = new ArrayList<>(titles(in.template(), "Mobil"));
            expected.remove(en ? "Mobil Channel — September 2026 Rates (automatic)" : "Mobil Kanalı — Eylül 2026 Oranları (otomatik)");
            expected.remove(en ? "Mobil Channel — September 2026 Figures" : "Mobil Kanalı — Eylül 2026 Verileri");
            byte[] pdf = TechErrorReportPdfWriter.render(in);
            try (PDDocument doc = Loader.loadPDF(pdf)) {
                int pages = doc.getNumberOfPages();
                assertThat(pages).isGreaterThanOrEqualTo(TechErrorReportPdfWriter.TOC_MIN_PAGES + 1);
                List<Map.Entry<String, Integer>> entries = tocEntries(pageText(doc, 1));
                assertThat(entries.stream().map(Map.Entry::getKey).toList()).as(lang).isEqualTo(expected);
                for (var e : entries) {
                    int first = -1;
                    for (int p = 2; p <= pages && first < 0; p++) if (flat(pageText(doc, p)).contains(e.getKey())) first = p;
                    assertThat(first).as(lang + " " + e.getKey()).isEqualTo(e.getValue());
                }
                assertThat(bookmarks(doc)).as(lang).isEqualTo(entries);
            }
        }
    }

    @Test
    @DisplayName("2026-10-18: Verileri'nin bir değeri özette değilse (SLA oranı girilmedi → SLA cümlesi düştü) bölüm o değer + notlarıyla YERİNDE basılır; notlar özete taşınmaz (bir kez); PDF ve e-posta")
    void figuresSectionKeptWhenAValueIsNotInSummary() throws IOException {
        TechErrorPdfInput base = realistic("tr", 0, null, null);
        Map<String, Object> fields = new HashMap<>(base.values().fields());
        fields.remove("sla-rate");
        fields.remove("sla-above");
        TechErrorPdfInput in = new TechErrorPdfInput(base.template(), base.values().withFields(fields), "Mobil", "Dijital Kanallar", 2026, 9,
                "Ayşe Yılmaz", Instant.parse("2026-10-02T06:30:00Z"), Map.of()).withPrevious(base.previous());
        byte[] pdf = TechErrorReportPdfWriter.render(in);
        String s = body(pdf);
        int figuresAt = s.indexOf("Mobil Kanalı — Eylül 2026 Verileri");
        int issuesAt = s.indexOf("Anormal Artış Gösteren Hatalar");
        assertThat(figuresAt).as("Verileri basılır").isPositive();
        String figures = s.substring(figuresAt, issuesAt);
        assertThat(figures).contains("SLA hedefin üstünde mi? " + com.sitemonitor.service.techerror.TechErrorFormat.EMPTY)
                .contains("Map yapılmamış hatalar hakkında açıklama").contains("Kota hataları hakkında açıklama Kampanya gününde kota aşıldı.")
                .doesNotContain("Toplam işlem adedi").doesNotContain("Dönemde kesinti oldu mu?");
        assertThat(count(s, "Map yapılmamış hatalar hakkında açıklama")).as("not bir kez").isEqualTo(1);
        assertThat(count(s, "Kampanya gününde kota aşıldı.")).isEqualTo(1);
        assertThat(s.substring(0, figuresAt)).doesNotContain("Kota hataları hakkında açıklama");
        assertThat(s).doesNotContain("Mobil Kanalı — Eylül 2026 Oranları (otomatik)");
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertThat(bookmarks(doc)).extracting(Map.Entry::getKey).contains("Mobil Kanalı — Eylül 2026 Verileri")
                    .doesNotContain("Mobil Kanalı — Eylül 2026 Oranları (otomatik)");
        }
        String html = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "m.pdf").html();
        int hFig = html.indexOf("Mobil Kanalı — Eylül 2026 Verileri");
        assertThat(hFig).isPositive();
        assertThat(count(html, "Kota hataları hakkında açıklama")).isEqualTo(1);
        assertThat(html.indexOf("Kota hataları hakkında açıklama")).isGreaterThan(hFig);
        String values = html.substring(html.indexOf("data-slot=\"te-values\"", hFig));
        values = values.substring(0, values.indexOf("<!--[if mso]></tr></table><![endif]--></td></tr></table>"));
        assertThat(values.split("class=\"stack\"", -1).length - 1).as("yalnız SLA sorusu").isEqualTo(1);
        assertThat(values).contains("SLA hedefin üstünde mi?");
    }

    @Test
    @DisplayName("2026-10-18: Verileri çözülünce boş notlar hiç basılmaz (özette de yok); yalnız notlardan oluşan ekibin bölümü yerinde kalır")
    void dissolvedSectionDropsBlankNotes() throws IOException {
        TechErrorPdfInput base = realistic("tr", 0, null, null);
        Map<String, Object> fields = new HashMap<>(base.values().fields());
        fields.remove("unmapped-note");
        fields.remove("quota-note");
        // Ekibin yalnız notlu bölümü (değer alanı yok): çözülmez
        Template d = base.template();
        Map<String, Object> raw = TechErrorTemplate.toMap(d);
        @SuppressWarnings("unchecked") List<Map<String, Object>> secs = new ArrayList<>((List<Map<String, Object>>) raw.get("sections"));
        secs.add(2, new LinkedHashMap<>(Map.of("id", "notlar", "kind", "metrics", "title", "Ekip Notları", "fields", List.of(
                Map.of("id", "ekip-notu", "label", "Ekibin notu", "type", "textarea")))));
        raw.put("sections", secs);
        Template t = TechErrorTemplate.normalize(raw);
        fields.put("ekip-notu", "Serbest not metni.");
        TechErrorPdfInput in = new TechErrorPdfInput(t, base.values().withFields(fields), "Mobil", "Dijital Kanallar", 2026, 9, null, null,
                Map.of()).withPrevious(base.previous());
        String s = body(TechErrorReportPdfWriter.render(in));
        assertThat(s).doesNotContain("Mobil Kanalı — Eylül 2026 Verileri").doesNotContain("hakkında açıklama")
                .contains("Ekip Notları Ekibin notu Serbest not metni.");
        String html = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "m.pdf").html();
        assertThat(html).doesNotContain("Mobil Kanalı — Eylül 2026 Verileri").doesNotContain("hakkında açıklama").contains("Ekip Notları");
    }

    @Test
    @DisplayName("2026-10-18: elle düzenlenmiş özet yalnız kutucuklarını sayar — cümlelerin yazdığı oranlar ve kesinti adedi gösterge bölümlerinde yine basılır (içeriği bilinmeyen metne güvenilmez)")
    void manualSummaryCountsOnlyTiles() throws IOException {
        TechErrorPdfInput in = realistic("tr", 0, Map.of("exec-summary", "Elle yazılmış yönetici özeti."), null);
        String s = body(TechErrorReportPdfWriter.render(in));
        int figuresAt = s.indexOf("Mobil Kanalı — Eylül 2026 Verileri");
        int ratesAt = s.indexOf("Mobil Kanalı — Eylül 2026 Oranları (otomatik)");
        assertThat(figuresAt).isPositive();
        assertThat(ratesAt).as("Oranları geri geldi").isGreaterThan(figuresAt);
        assertThat(s).contains("Elle yazılmış yönetici özeti.");
        String rest = s.substring(figuresAt);
        for (String id : TILE_FIGURES) assertThat(occurrences(rest, shownValue(in, id))).as(id + " kutucukta — tekrar yok").isZero();
        for (String id : SENTENCE_FIGURES) assertThat(occurrences(rest, shownValue(in, id))).as(id + " gösterge bölümünde").isEqualTo(1);
        assertThat(rest).contains("Kesinti kaynaklı teknik hata adedi").contains("SLA hedefin üstünde mi?")
                .contains("Map yapılmamış hataların teknik hatalara oranı").doesNotContain("Toplam işlem adedi");
        String html = com.sitemonitor.service.mail.TechErrorReportMail.build(in, null, "m.pdf").html();
        assertThat(html).contains("Mobil Kanalı — Eylül 2026 Oranları (otomatik)").contains("Map yapılmamış hataların teknik hatalara oranı");
    }
}
