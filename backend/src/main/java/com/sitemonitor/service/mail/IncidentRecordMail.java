package com.sitemonitor.service.mail;

import com.sitemonitor.service.mail.MailKit.Row;
import com.sitemonitor.service.mail.MailTokens.Tone;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "Olay &amp; Hata Geçmişi" kaydı bildirim e-postası — YÖNETİCİ ÖZETİ düzeni (2026-12-03, kullanıcı isteği: "tasarım daha
 * profesyonel, görünürlük daha iyi"; seçilen taslak "Yönetici özeti"). Kanal teknik hata raporu postasının ailesinden
 * ({@link TechErrorReportMail}: lacivert band, değer kutucukları, Outlook hayalet hücreleri) ama ÇERÇEVELİ: logo + alt bilgi
 * kalır. Yukarıdan aşağı:
 *
 * <ol>
 *   <li>kısa selamlama satırı ("Sayın X, ekibinize ait … oluşturuldu.");</li>
 *   <li>lacivert BAND — önem renginde ÜST kenar (kritik kırmızı, yüksek turuncu, orta kehribar, düşük gri, bilinmeyen nötr;
 *       taslaktaki SOL kenar proje kuralıyla (sol renkli şerit yok — {@code EmailResponsiveContractTest}) üste alındı),
 *       üst etiket "YENİ OLAY / OLAY GÜNCELLENDİ / OLAY ÇÖZÜLDÜ" + önem hapı, başlık (sarar, kesilmez) ve tek meta satırı
 *       "Takım · Kanal · Oluş zamanı" (Europe/Istanbul; yalnız var olan parçalar);</li>
 *   <li>DURUM ŞERİDİ — tek cümle, tonlu: çözülmüş olay (tür ne olursa olsun) yeşil "Olay N sonra çözüldü" / "Yeni olay —
 *       N sonra çözüldü", yeni "Kritik önemde yeni olay — İnceleniyor", güncellendi "Durum: …"; SLA ihlali varsa
 *       " · SLA ihlal edildi";</li>
 *   <li>en çok 4 KUTUCUK — Süre, Etkilenen müşteri, Teknik hata (YALNIZ girilmişse — girilmeyen teknik hata adedi postada hiç
 *       görünmez), SLA (ihlal kırmızı "İhlal"; çözülmüş ve ihlal işaretlenmemiş kayıtta NÖTR "İhlal yok" — alan varsayılanı
 *       false olduğundan "karşılandı" iddia edilmez, asla yeşil değil); bilinmeyen değer "—" (nötr, ASLA 0 ya da yeşil),
 *       çözülmemiş olayın süresi "Sürüyor" (nötr); hiçbir kutucuk gerçek değer taşımıyorsa kutucuk satırı hiç çizilmez;</li>
 *   <li>ZAMAN ÇİZELGESİ — Oluş → Tespit → Çözülme (tablo hücreleri + kenarlık; flex / grid / görsel yok), altında
 *       "Tespit: oluştan X sonra · Çözüm: oluştan Y sonra" — farklar GÖSTERİLEN dakikalardan hesaplanır (saniyeler atılır),
 *       saklanan süre yalnız Süre kutucuğu ve damga eksikken yedek;</li>
 *   <li>birincil düğme "Olay kaydını aç";</li>
 *   <li>bölüm kartları: Kök Neden (RCA), İş Etkisi, Çözüm / Müdahale Adımları, Teknik Açıklama — yalnız dolu olanlar kart;
 *       boş kalan ilk üçü tek nötr "Henüz girilmeyen bölümler" kutusunda adlarıyla (boş Teknik Açıklama hiç anılmaz) —
 *       gövdeler çağıranın işlediği markdown HTML'i (görsel planı ve notları değişmeden);</li>
 *   <li>OLAY KÜNYESİ — YALNIZ dolu alanlar (önem, durum, takım, kanal, servis, kategori, problem tipi, kodlar, error budget,
 *       kesinti kaynaklı + Kesinti ID, runbook — kaydın runbook kuralına uyan adres bağlantı, uymayan düz metin —, etiketler);
 *       bilinmeyen kesinti cevabı (null) "Hayır" yazılmaz;</li>
 *   <li>kapanış bağlantısı ve alt bilgi ("neden aldınız" cümlesi gerçek alıcı kaynaklarından — {@link Recipients}).</li>
 * </ol>
 *
 * <p>Düz metin aynı bilgiyi aynı sırada taşır. Durum / önem / kategori kodları ham yazılmaz (Türkçe adları); tanınmayan önem ya
 * da durum hiç yazılmaz. Konu satırı ÇAĞIRANDADIR ve değişmez ({@code notification_logs} / 421 geri yazımı ona bakar).
 */
public final class IncidentRecordMail {

    private IncidentRecordMail() {}

    /** Bölüm kartı: başlık, ham markdown (düz metin), işlenmiş HTML gövde, {@code always} = boşken de çizilir. */
    public record Section(String title, String markdown, String html, boolean always) {}

    /**
     * Postanın GERÇEKTEN gittiği alıcı kaynakları ({@code IncidentNotificationService} çözer — gönderim ve önizleme aynı
     * kural): takımın varsayılan bildirim grubu (takım adresinin YERİNE geçer), takımın e-posta adresi, takım lideri (etkin ve
     * e-postası varsa). Alt bilgideki "neden aldınız" cümlesi bundan kurulur; {@code null} ya da hiçbiri → nötr cümle.
     */
    public record Recipients(boolean group, boolean teamAddress, boolean leader) {
        boolean any() {
            return group || teamAddress || leader;
        }
    }

    /**
     * Girdi: {@code inc} = olay haritası (controller dto ya da önizlemede DOĞRULANMAMIŞ form gövdesi — her değer savunmalı
     * okunur), {@code kind} = NEW / RESOLVED / diğerleri güncelleme, {@code ctaUrl} null / boş / izinsiz şema → düğme ve
     * bağlantı çizilmez (önizleme de gerçek bağlantıyı verir), {@code stamp} = alt bilgi damgası, {@code recipients} = alıcı
     * kaynakları (null = bilinmiyor → nötr alt bilgi cümlesi).
     */
    public record Input(Map<String, Object> inc, String managerName, String kind, String ctaUrl,
                        List<Section> sections, String stamp, Recipients recipients) {
        public Input(Map<String, Object> inc, String managerName, String kind, String ctaUrl, List<Section> sections, String stamp) {
            this(inc, managerName, kind, ctaUrl, sections, stamp, null);
        }
    }

    /** Lacivert band ve renkler — yalnız {@link MailTokens}'tan. */
    static final String NAVY = MailTokens.NAVY;
    static final String NAVY_SUB = MailTokens.NAVY_SUB;
    static final String WHITE = MailTokens.ON_DARK;
    /** Zaman çizelgesi bağlantı çizgisi ve boş adım halkası. */
    static final String LINE = MailTokens.LINE_STRONG;

    /** Zaman çizelgesi içinde gün / saat biçimi (Europe/Istanbul). */
    private static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final Locale TR = Locale.forLanguageTag("tr-TR");

    /**
     * Önem: Türkçe ad (büyük / küçük), band üst kenar rengi, hap zemini / yazısı (lacivert üstünde okunur kontrast),
     * durum şeridi tonu.
     */
    enum Severity {
        CRITICAL("KRİTİK", "Kritik", MailTokens.SEV_CRITICAL_EDGE, MailTokens.SEV_CRITICAL_PILL_BG, MailTokens.SEV_CRITICAL_PILL_FG, Tone.DESTRUCTIVE),
        HIGH("YÜKSEK", "Yüksek", MailTokens.SEV_HIGH_EDGE, MailTokens.SEV_HIGH_PILL_BG, MailTokens.SEV_HIGH_PILL_FG, Tone.WARNING),
        MEDIUM("ORTA", "Orta", MailTokens.SEV_MEDIUM_EDGE, MailTokens.SEV_MEDIUM_PILL_BG, MailTokens.SEV_MEDIUM_PILL_FG, Tone.WARNING),
        LOW("DÜŞÜK", "Düşük", MailTokens.SEV_LOW_EDGE, MailTokens.SEV_LOW_PILL_BG, MailTokens.SEV_LOW_PILL_FG, Tone.NEUTRAL);

        final String upper;
        final String word;
        final String edge;
        final String pillBg;
        final String pillFg;
        final Tone tone;

        Severity(String upper, String word, String edge, String pillBg, String pillFg, Tone tone) {
            this.upper = upper;
            this.word = word;
            this.edge = edge;
            this.pillBg = pillBg;
            this.pillFg = pillFg;
            this.tone = tone;
        }

        static Severity of(Object o) {
            if (!(o instanceof String s)) return null;
            return switch (s.strip()) {
                case "CRITICAL" -> CRITICAL;
                case "HIGH" -> HIGH;
                case "MEDIUM" -> MEDIUM;
                case "LOW" -> LOW;
                default -> null;
            };
        }
    }

    /** Önemi bilinmeyen kaydın band üst kenarı (nötr arduvaz). */
    static final String EDGE_UNKNOWN = MailTokens.SEV_UNKNOWN_EDGE;

    /** Durum kodu → Türkçe ad; tanınmayan / boş → null (ham kod yazılmaz). */
    static String statusText(Object o) {
        if (!(o instanceof String s)) return null;
        return switch (s.strip()) {
            case "OPEN" -> "Açık";
            case "INVESTIGATING" -> "İnceleniyor";
            case "MITIGATED" -> "Hafifletildi";
            case "RESOLVED" -> "Çözüldü";
            default -> null;
        };
    }

    static Tone statusTone(Object o) {
        if (!(o instanceof String s)) return Tone.NEUTRAL;
        return switch (s.strip()) {
            case "RESOLVED" -> Tone.SUCCESS;
            case "OPEN" -> Tone.DESTRUCTIVE;
            case "INVESTIGATING", "MITIGATED" -> Tone.WARNING;
            default -> Tone.NEUTRAL;
        };
    }

    /** Sabit kategori kodu → Türkçe ad (uygulamadaki {@code inc.cat*} adları); kod değilse kayıttaki metin olduğu gibi. */
    static String categoryText(Object o) {
        String s = text(o);
        if (s == null) return null;
        return switch (s) {
            case "DATABASE" -> "Veritabanı";
            case "NETWORK" -> "Ağ";
            case "CERTIFICATE" -> "Sertifika";
            case "APPLICATION" -> "Uygulama";
            case "INFRASTRUCTURE" -> "Altyapı";
            case "OTHER" -> "Diğer";
            default -> s;
        };
    }

    // ── Kurulum ──────────────────────────────────────────────────────────────────────────────────────

    public static MailDoc build(Input in) {
        Map<String, Object> inc = in.inc() == null ? Map.of() : in.inc();
        String kind = "NEW".equals(in.kind()) ? "NEW" : "RESOLVED".equals(in.kind()) ? "RESOLVED" : "UPDATED";
        boolean resolvedKind = "RESOLVED".equals(kind);
        boolean isNew = "NEW".equals(kind);

        String title = inc.get("title") == null ? "" : String.valueOf(inc.get("title"));
        String team = text(inc.get("team_name"));
        Severity sev = Severity.of(inc.get("severity"));
        Object statusRaw = inc.get("status");
        String status = statusText(statusRaw);
        boolean statusResolved = "RESOLVED".equals(statusRaw instanceof String s ? s.strip() : null);
        boolean resolved = resolvedKind || statusResolved;
        boolean slaBreached = Boolean.TRUE.equals(inc.get("sla_breached"));
        boolean slaFalse = Boolean.FALSE.equals(inc.get("sla_breached"));

        LocalDateTime occurred = utc(inc.get("occurred_at"));
        LocalDateTime detected = utc(inc.get("detected_at"));
        LocalDateTime resolvedAt = utc(inc.get("resolved_at"));
        // Zaman çizelgesi farkları GÖSTERİLEN dakikalardan (saniyeler atılır — İstanbul ofseti tam saat olduğundan UTC dakikası
        // gösterilen dakikadır): 10:00:45 → 10:01:10 ekranda 10:00 → 10:01 = "1 dk", 0 değil.
        LocalDateTime occM = minute(occurred), detM = minute(detected), resM = minute(resolvedAt);
        Long stamped = occM != null && resM != null && !resM.isBefore(occM) ? Long.valueOf(Duration.between(occM, resM).toMinutes()) : null;
        // Süre kutucuğu: kayıttaki süre (elle girilmiş olabilir), yoksa damgalardan
        Long stored = count(inc.get("duration_minutes"));
        Long duration = stored != null ? stored : stamped;
        // "… sonra çözüldü" (durum cümlesi ve zaman çizelgesi farkı): GÖSTERİLEN damgalardan; damga eksikse saklanan süre yedek
        Long resolveDelta = stamped != null ? stamped : (resolved ? stored : null);

        String eyebrow = resolvedKind ? "Olay Çözüldü" : isNew ? "Yeni Olay Bildirimi" : "Olay Güncellendi";
        String kickerWord = resolvedKind ? "OLAY ÇÖZÜLDÜ" : isNew ? "YENİ OLAY" : "OLAY GÜNCELLENDİ";

        // Durum şeridinin cümlesi + tonu (preheader da onu kullanır). Çözülmüş olay, bildirim türü ne olursa olsun (zaten
        // çözülmüş girilen YENİ kayıt, durumu Çözüldü olan güncelleme) yeşil "… çözüldü" cümlesi alır — kırmızı / sarı değil.
        String sentence;
        Tone tone;
        if (resolved) {
            tone = Tone.SUCCESS;
            String part = resolveDelta == null ? "çözüldü"
                    : resolveDelta < 1 ? "1 dakikadan kısa sürede çözüldü"
                    : durationText(resolveDelta) + " sonra çözüldü";
            sentence = resolvedKind ? "Olay " + part
                    : isNew ? (sev == null ? "Yeni olay" : sev.word + " önemde yeni olay") + " — " + part
                    : "Olay kaydı güncellendi — " + part;
        } else if (isNew) {
            tone = sev == null ? Tone.INFO : sev.tone;
            String head = sev == null ? "Yeni olay" : sev.word + " önemde yeni olay";
            sentence = status == null ? head : head + " — " + status;
        } else {
            tone = status == null ? Tone.NEUTRAL : statusTone(statusRaw);
            sentence = status == null ? "Olay kaydı güncellendi" : "Durum: " + status;
        }

        MailDoc d = MailDoc.create("[Site Monitor] " + eyebrow + " — " + title).wide()
                .preheader(preheader(sev, team, sentence, slaBreached))
                .kicker("Olay & Hata Bildirimi");

        // 1) Selamlama — kısa, tek satır
        String manager = in.managerName() != null && !in.managerName().isBlank() ? in.managerName() : "Yetkili";
        String intro = resolvedKind ? "ekibinize ait bir olay kaydı çözüldü; özet aşağıda."
                : isNew ? "ekibinize ait yeni bir olay kaydı oluşturuldu; özet aşağıda."
                : "ekibinize ait bir olay kaydı güncellendi; güncel özet aşağıda.";
        d.noteHtml("<strong style=\"font-weight:600;color:" + MailTokens.FG + "\">Sayın " + MailKit.esc(manager) + ",</strong> "
                + MailKit.esc(intro), "Sayın " + manager + ", " + intro);

        // 2) Band
        String meta = join(team, text(inc.get("channel")), occurred != null ? istFull(occurred) : rawDate(inc.get("occurred_at")));
        d.raw(bandHtml(sev, kickerWord, title, meta), bandPlain(sev, kickerWord, title, meta));

        // 3) Durum şeridi
        d.raw(statusHtml(tone, sentence, slaBreached), statusPlain(tone, sentence, slaBreached));

        // 4) Kutucuklar
        List<Tile> tiles = tiles(duration, count(inc.get("affected_customers")), count(inc.get("tech_error_count")),
                slaBreached, slaFalse && resolved, resolved);
        if (anyKnown(tiles)) d.raw(tilesHtml(tiles), tilesPlain(tiles));

        // 5) Zaman çizelgesi — farklar gösterilen dakikalardan; damga eksikse (çözülmüş kayıtta) saklanan süre yedek
        Long detectDelta = occM != null && detM != null && !detM.isBefore(occM)
                ? Long.valueOf(Duration.between(occM, detM).toMinutes()) : null;
        List<Step> steps = List.of(
                step("Oluş", occurred, inc.get("occurred_at"), sev == null ? EDGE_UNKNOWN : sev.edge, "—"),
                step("Tespit", detected, inc.get("detected_at"), MailTokens.PRIMARY, "—"),
                step("Çözülme", resolvedAt, inc.get("resolved_at"), MailTokens.SUCCESS, resolved ? "—" : "Henüz çözülmedi"));
        String deltas = deltaLine(detectDelta, resolveDelta);
        d.card("Zaman çizelgesi", null, timelineHtml(steps, deltas), timelinePlain(steps, deltas));

        // 6) Birincil düğme (düz metinde bağlantı en sonda bir kez yazılır)
        boolean cta = in.ctaUrl() != null && !in.ctaUrl().isBlank() && MailKit.safeHref(in.ctaUrl());
        if (cta) d.raw(MailKit.button(in.ctaUrl(), "Olay kaydını aç", MailKit.Variant.PRIMARY, d.contentWidth()), "");

        // 7) Bölüm kartları — dolu olanlar kart; boş kalan "her zaman" bölümleri (kök neden, iş etkisi, çözüm) TEK nötr kutuda
        //    adlarıyla sayılır: üç boş "—" kartı özeti bitmemiş gösteriyordu; bilgi (neyin girilmediği) korunur
        List<String> missing = new ArrayList<>();
        if (in.sections() != null) {
            for (Section s : in.sections()) {
                boolean blank = s.html() == null || s.html().isBlank();
                if (blank) {
                    if (s.always()) missing.add(s.title());
                    continue;
                }
                String md = s.markdown();
                d.card(s.title(), null, s.html(), md == null || md.isBlank() ? "—" : md);
            }
        }
        if (!missing.isEmpty()) {
            String list = String.join(" · ", missing);
            d.raw(MailKit.alert(Tone.NEUTRAL, "Henüz girilmeyen bölümler", MailKit.esc(list)),
                    "Henüz girilmeyen bölümler: " + list);
        }

        // 8) Künye — yalnız dolu alanlar
        List<Row> facts = facts(inc, sev, statusRaw, status, team);
        if (!facts.isEmpty()) {
            StringBuilder t = new StringBuilder();
            for (Row r : facts) t.append(r.label()).append(": ").append(r.text()).append('\n');
            d.card("Olay künyesi", null, MailKit.keyValue(facts), t.toString());
        }

        // 9) Kapanış bağlantısı
        if (cta) {
            d.noteHtml("Yorumlar, ekler ve kaydın tamamı için " + MailKit.link(in.ctaUrl(), "olay kaydını açın") + ".",
                    "Olay kaydını aç: " + in.ctaUrl());
        }

        String teamHtml = team == null ? "ekibinizin" : "<strong style=\"color:" + MailTokens.FG + "\">" + MailKit.esc(team) + "</strong> ekibinin";
        String teamText = team == null ? "ekibinizin" : team + " ekibinin";
        String to = recipientsPhrase(in.recipients());
        String tail = to == null ? "gönderildi." : to + " gönderildi.";
        d.footerWhyCustom("Bu e-posta, " + teamHtml + " bir olay kaydı Site Monitor&#39;de kaydedilirken bildirim gönderilmesi "
                        + "seçildiği için " + tail,
                "Bu e-posta, " + teamText + " bir olay kaydı Site Monitor'de kaydedilirken bildirim gönderilmesi seçildiği için "
                        + tail);
        d.footerMeta("Site Monitor — Olay & Hata Bildirimi", in.stamp() == null ? null : "Oluşturuldu: " + in.stamp());
        return d;
    }

    // ── Preheader ────────────────────────────────────────────────────────────────────────────────────

    /** Gelen kutusu özeti: "Kritik · Takım A · Olay 1 sa 30 dk sonra çözüldü" (yalnız var olan parçalar). */
    static String preheader(Severity sev, String team, String sentence, boolean slaBreached) {
        String s = sentence;
        if (sev != null && s.startsWith(sev.word + " önemde ")) {
            s = s.substring((sev.word + " önemde ").length());
            if (!s.isEmpty()) s = s.substring(0, 1).toUpperCase(TR) + s.substring(1);   // "Yüksek · Takım A · Yeni olay — Açık"
        }
        return join(sev == null ? null : sev.word, team, s + (slaBreached ? " · SLA ihlal edildi" : ""));
    }

    /**
     * Alt bilgi alıcı ifadesi: "takımın varsayılan bildirim grubuna ve takım liderine" — yalnız GERÇEKTEN kullanılan
     * kaynaklar; kaynak bilinmiyorsa (null / hiçbiri) null → cümle alıcı saymadan "… seçildiği için gönderildi." biter.
     */
    static String recipientsPhrase(Recipients r) {
        if (r == null || !r.any()) return null;
        List<String> p = new ArrayList<>(3);
        if (r.group()) p.add("takımın varsayılan bildirim grubuna");
        if (r.teamAddress()) p.add("takımın e-posta adresine");
        if (r.leader()) p.add("takım liderine");
        if (p.size() == 1) return p.get(0);
        return String.join(", ", p.subList(0, p.size() - 1)) + " ve " + p.get(p.size() - 1);
    }

    // ── Band ─────────────────────────────────────────────────────────────────────────────────────────

    static String bandHtml(Severity sev, String kickerWord, String title, String meta) {
        String edge = sev == null ? EDGE_UNKNOWN : sev.edge;
        StringBuilder sb = new StringBuilder(1200);
        sb.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"border-collapse:separate\"")
          .append(" data-slot=\"inc-mail-band\" data-severity=\"").append(sev == null ? "unknown" : sev.name()).append("\"><tr>")
          .append("<td class=\"px\" bgcolor=\"").append(NAVY).append("\" style=\"background-color:").append(NAVY)
          .append(";border-top:4px solid ").append(edge).append(";border-radius:").append(MailTokens.RADIUS_CARD)
          .append("px;padding:20px 24px 22px;font-family:").append(MailTokens.FONT).append("\">")
          // Üst etiket + önem hapı: iki tablo hücresi, dar ekranda da yan yana kalır (ikisi de kısa sabit metin)
          .append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"border-collapse:separate\"><tr>")
          .append("<td valign=\"middle\" style=\"padding:0 8px 0 0;font-family:").append(MailTokens.FONT)
          .append(";font-size:12px;line-height:18px;font-weight:600;letter-spacing:0.08em;color:").append(NAVY_SUB).append("\">")
          .append(MailKit.esc(kickerWord)).append("</td>");
        if (sev != null) {
            sb.append("<td valign=\"middle\"><table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"border-collapse:separate\"><tr>")
              .append("<td bgcolor=\"").append(sev.pillBg).append("\" data-slot=\"inc-mail-severity\" style=\"background-color:").append(sev.pillBg)
              .append(";border-radius:").append(MailTokens.RADIUS_CONTROL).append("px;padding:2px 8px;font-family:").append(MailTokens.FONT)
              .append(";font-size:12px;line-height:16px;font-weight:700;letter-spacing:0.04em;color:").append(sev.pillFg)
              .append(";white-space:nowrap\">").append(MailKit.esc(sev.upper)).append("</td></tr></table></td>");
        }
        sb.append("</tr></table>")
          .append("<h1 class=\"h1\" style=\"margin:10px 0 0;font-family:").append(MailTokens.FONT)
          .append(";font-size:22px;line-height:30px;font-weight:600;letter-spacing:-0.2px;color:").append(WHITE)
          .append(";word-break:break-word;overflow-wrap:anywhere\">").append(MailKit.esc(title.isBlank() ? "—" : title)).append("</h1>");
        if (meta != null && !meta.isBlank()) {
            sb.append("<p style=\"margin:8px 0 0;font-family:").append(MailTokens.FONT).append(";font-size:14px;line-height:20px;color:")
              .append(NAVY_SUB).append(";word-break:break-word;overflow-wrap:anywhere\">").append(MailKit.esc(meta)).append("</p>");
        }
        return sb.append("</td></tr></table>").toString();
    }

    static String bandPlain(Severity sev, String kickerWord, String title, String meta) {
        return kickerWord + (sev == null ? "" : " · " + sev.upper) + "\n" + (title.isBlank() ? "—" : title)
                + (meta == null || meta.isBlank() ? "" : "\n" + meta);
    }

    // ── Durum şeridi ─────────────────────────────────────────────────────────────────────────────────

    static String statusHtml(Tone t, String sentence, boolean slaBreached) {
        // Ayraç cümleye yapışık (&nbsp;): dar ekranda satır "· SLA ihlal edildi" diye ayraçla başlamaz, ayraçtan SONRA kırılır
        String sla = slaBreached
                ? "&nbsp;&middot; <span style=\"font-weight:600;color:" + Tone.DESTRUCTIVE.text + ";white-space:nowrap\">SLA ihlal edildi</span>" : "";
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"border-collapse:separate\""
                + " data-slot=\"inc-mail-status\" data-tone=\"" + t.name().toLowerCase(Locale.ROOT) + "\"><tr>"
                + "<td bgcolor=\"" + t.bg + "\" style=\"background-color:" + t.bg + ";border:1px solid " + t.border + ";border-radius:"
                + MailTokens.RADIUS_INNER + "px;padding:12px 14px\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>"
                + "<td width=\"20\" valign=\"top\" style=\"width:20px;padding:1px 10px 0 0\">" + MailKit.icon(t) + "</td>"
                + "<td valign=\"top\" style=\"font-family:" + MailTokens.FONT + ";font-size:15px;line-height:22px;font-weight:600;color:" + t.text
                + ";word-break:break-word;overflow-wrap:anywhere\">" + MailKit.esc(sentence) + sla + "</td>"
                + "</tr></table></td></tr></table>";
    }

    static String statusPlain(Tone t, String sentence, boolean slaBreached) {
        String marker = t == Tone.SUCCESS ? "✔ " : (t == Tone.DESTRUCTIVE || t == Tone.WARNING) ? "(!) " : "";
        return marker + sentence + (slaBreached ? " · SLA ihlal edildi" : "");
    }

    // ── Kutucuklar ───────────────────────────────────────────────────────────────────────────────────

    /** Kutucuk: {@code key} (test / ekran görüntüsü kancası), etiket, değer, durum. */
    record Tile(String key, String label, String value, String state) {}

    /** En az bir kutucuk gerçek bir değer taşıyor mu? ("—" ve "Sürüyor" değer değildir — hepsi öyleyse satır çizilmez.) */
    static boolean anyKnown(List<Tile> tiles) {
        for (Tile t : tiles) if (!"unknown".equals(t.state()) && !"ongoing".equals(t.state())) return true;
        return false;
    }

    /**
     * Üç ya da dört kutucuk. Durum: {@code value} (bilinen değer), {@code unknown} ("—", nötr), {@code ongoing} (çözülmemiş
     * olayın süresi: "Sürüyor", nötr), {@code breach} (SLA ihlali, kırmızı), {@code clear} (SLA "İhlal yok", NÖTR — yalnız
     * çözülmüş ve ihlal işaretlenmemiş kayıtta; alanın varsayılanı false olduğundan "karşılandı" iddia edilmez, yeşil değil).
     * Teknik hata kutucuğu YALNIZ adet girilmişse çizilir (girilmeyen teknik hata adedi postada hiç görünmez — 2026-11-20 kuralı).
     */
    static List<Tile> tiles(Long duration, Long customers, Long techErrors, boolean slaBreached, boolean slaClear, boolean resolved) {
        List<Tile> out = new ArrayList<>(4);
        // Çözülmemiş olayın süresi "bilinmiyor" değil, SÜRÜYOR — nötr yazılır; kutucuk satırının çizilme kararında değer sayılmaz
        out.add(duration != null ? new Tile("duration", "Süre", durationText(duration), "value")
                : resolved ? new Tile("duration", "Süre", "—", "unknown")
                : new Tile("duration", "Süre", "Sürüyor", "ongoing"));
        out.add(customers == null ? new Tile("customers", "Etkilenen müşteri", "—", "unknown")
                : new Tile("customers", "Etkilenen müşteri", group(customers), "value"));
        if (techErrors != null) out.add(new Tile("tech_errors", "Teknik hata", group(techErrors), "value"));
        out.add(slaBreached ? new Tile("sla", "SLA", "İhlal", "breach")
                : slaClear ? new Tile("sla", "SLA", "İhlal yok", "clear")
                : new Tile("sla", "SLA", "—", "unknown"));
        return out;
    }

    /**
     * Akışkan-melez kutucuk satırı ({@link MailKit#stats} deseni): masaüstünde 3'lü / 4'lü satır, telefonda {@code .tile} ile
     * ikişerli (4 → 2×2, 3 → 2 + 1);
     * stil atan istemcide en dar 96 px'te sarar; Outlook'ta yüzde genişlikli hayalet hücreler. Aralık iki yana eşit (4 + 4 px):
     * tek yanlı 8 px, son kutucuğu durum şeridinin sağ kenarından içeride bırakıyordu (ekran görüntüsünde ölçüldü).
     */
    static String tilesHtml(List<Tile> tiles) {
        int n = tiles.size();
        String pct = (100 / n) + "%";
        StringBuilder sb = new StringBuilder("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" data-slot=\"inc-mail-tiles\">"
                + "<tr><td style=\"font-size:0;line-height:0\">");
        sb.append("<!--[if mso]><table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr><![endif]-->");
        for (Tile t : tiles) {
            String bg = MailTokens.CARD, border = MailTokens.BORDER, color = MailTokens.FG;
            switch (t.state()) {
                case "unknown", "ongoing" -> color = MailTokens.MUTED;
                case "breach" -> { bg = Tone.DESTRUCTIVE.bg; border = Tone.DESTRUCTIVE.border; color = Tone.DESTRUCTIVE.text; }
                default -> { }   // value / clear: kart zemini, ana yazı rengi (yeşil yok)
            }
            sb.append("<!--[if mso]><td width=\"").append(pct).append("\" valign=\"top\"><![endif]-->")
              .append("<div class=\"tile\" style=\"display:inline-block;vertical-align:top;width:100%;min-width:96px;max-width:").append(pct).append("\">")
              .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr><td style=\"padding:0 4px 8px\">")
              .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"border-collapse:separate\"><tr>")
              .append("<td bgcolor=\"").append(bg).append("\" data-tile=\"").append(t.key()).append("\" data-state=\"").append(t.state())
              .append("\" style=\"background-color:").append(bg).append(";border:1px solid ").append(border).append(";border-radius:")
              .append(MailTokens.RADIUS_INNER).append("px;padding:12px 14px;font-family:").append(MailTokens.FONT).append("\">")
              .append("<p style=\"margin:0;font-size:12px;line-height:16px;font-weight:500;color:").append(MailTokens.MUTED)
              .append(";word-break:break-word;overflow-wrap:anywhere\">").append(MailKit.esc(t.label())).append("</p>")
              .append("<p style=\"margin:4px 0 0;font-size:20px;line-height:26px;font-weight:600;color:").append(color)
              .append(";word-break:break-word;overflow-wrap:anywhere\">").append(MailKit.esc(t.value())).append("</p>")
              .append("</td></tr></table></td></tr></table></div><!--[if mso]></td><![endif]-->");
        }
        sb.append("<!--[if mso]></tr></table><![endif]--></td></tr></table>");
        return sb.toString();
    }

    static String tilesPlain(List<Tile> tiles) {
        StringBuilder t = new StringBuilder();
        for (Tile tile : tiles) t.append(tile.label()).append(": ").append(tile.value()).append('\n');
        return t.toString();
    }

    // ── Zaman çizelgesi ──────────────────────────────────────────────────────────────────────────────

    /** Adım: ad, gün ve saat satırı (gün yoksa {@code missing} metni), nokta rengi (null = boş halka). */
    record Step(String label, String day, String time, String dot) {}

    static Step step(String label, LocalDateTime utc, Object raw, String color, String missing) {
        if (utc != null) {
            LocalDateTime ist = utc.atZone(ZoneOffset.UTC).withZoneSameInstant(IST).toLocalDateTime();
            return new Step(label, ist.format(DAY), ist.format(HM), color);
        }
        String r = rawDate(raw);
        return r == null ? new Step(label, missing, null, null) : new Step(label, r, null, color);
    }

    /**
     * "Tespit: oluştan 5 dk sonra · Çözüm: oluştan 1 sa 30 dk sonra" — ikisi de OLUŞTAN ölçülür (gösterilen dakikalar);
     * hesaplanabilen parçalar, ikisi de yoksa null.
     */
    static String deltaLine(Long detect, Long resolve) {
        List<String> p = new ArrayList<>(2);
        if (detect != null) p.add("Tespit: " + (detect < 1 ? "oluşla aynı dakikada" : "oluştan " + durationText(detect) + " sonra"));
        if (resolve != null) p.add("Çözüm: " + (resolve < 1 ? "oluşla aynı dakikada" : "oluştan " + durationText(resolve) + " sonra"));
        return p.isEmpty() ? null : String.join(" · ", p);
    }

    static String timelineHtml(List<Step> steps, String deltas) {
        StringBuilder sb = new StringBuilder(2400);
        sb.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" data-slot=\"inc-mail-timeline\"><tr>");
        int n = steps.size();
        for (int i = 0; i < n; i++) {
            Step s = steps.get(i);
            String w = i == n - 1 ? "34%" : "33%";
            sb.append("<td width=\"").append(w).append("\" valign=\"top\" align=\"center\" data-step=\"").append(i)
              // Hücre yatay boşluksuz: komşu adımların çizgi yarıları birleşir (boşluk metin paragraflarında)
              .append("\" data-done=\"").append(s.dot() != null).append("\" style=\"width:").append(w).append(";padding:0 0 12px\">")
              .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
              .append(lineCell(i > 0)).append(dotCell(s.dot())).append(lineCell(i < n - 1))
              .append("</tr></table>")
              .append("<p style=\"margin:8px 0 0;padding:0 4px;font-family:").append(MailTokens.FONT)
              .append(";font-size:12px;line-height:16px;font-weight:600;letter-spacing:0.04em;color:").append(MailTokens.MUTED).append("\">")
              .append(MailKit.esc(s.label().toUpperCase(TR))).append("</p>")
              .append("<p style=\"margin:4px 0 0;padding:0 4px;font-family:").append(MailTokens.FONT).append(";font-size:")
              .append(s.time() == null ? "13px;line-height:18px;font-weight:500;color:" + MailTokens.MUTED
                      : "14px;line-height:20px;font-weight:600;color:" + MailTokens.FG)
              .append(";word-break:break-word;overflow-wrap:anywhere\">").append(MailKit.esc(s.day())).append("</p>");
            if (s.time() != null) {
                sb.append("<p style=\"margin:0;padding:0 4px;font-family:").append(MailTokens.FONT).append(";font-size:13px;line-height:18px;color:")
                  .append(MailTokens.MUTED).append("\">").append(MailKit.esc(s.time())).append("</p>");
            }
            sb.append("</td>");
        }
        sb.append("</tr></table>");
        if (deltas != null) {
            sb.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
              .append("<td align=\"center\" data-slot=\"inc-mail-deltas\" style=\"padding:12px 0 0;border-top:1px solid ").append(MailTokens.DIVIDER)
              .append(";font-family:").append(MailTokens.FONT).append(";font-size:13px;line-height:20px;color:").append(MailTokens.MUTED)
              .append(";text-align:center;word-break:break-word;overflow-wrap:anywhere\">").append(MailKit.esc(deltas)).append("</td></tr></table>");
        }
        return sb.toString();
    }

    /**
     * Adımlar arası bağlantı çizgisinin yarısı (ilk adımın solu, son adımın sağı boş). Genişlik VERİLMEZ: iki yarı %50 + %50
     * olunca tablo düzeni 14 px'lik noktaya 0 bırakıyordu (Chromium'da ölçüldü); genişliksiz iki hücre kalan yeri eşit paylaşır.
     */
    private static String lineCell(boolean visible) {
        if (!visible) return "<td style=\"font-size:0;line-height:0\">&nbsp;</td>";
        return "<td valign=\"middle\" style=\"font-size:0;line-height:0\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>"
                + "<td height=\"2\" bgcolor=\"" + LINE + "\" style=\"height:2px;background-color:" + LINE
                + ";font-size:0;line-height:0;mso-line-height-rule:exactly\">&nbsp;</td></tr></table></td>";
    }

    /** Adım noktası: dolu (renkli) ya da boş halka (adım gerçekleşmedi / bilinmiyor). Genişlik iki haneli — şerit kuralına takılmaz. */
    private static String dotCell(String color) {
        String inner = color == null
                ? "<td width=\"10\" height=\"10\" bgcolor=\"" + MailTokens.CARD + "\" style=\"width:10px;height:10px;background-color:" + MailTokens.CARD
                  + ";border:2px solid " + LINE + ";border-radius:7px;font-size:0;line-height:0;mso-line-height-rule:exactly\">&nbsp;</td>"
                : "<td width=\"14\" height=\"14\" bgcolor=\"" + color + "\" style=\"width:14px;height:14px;background-color:" + color
                  + ";border-radius:7px;font-size:0;line-height:0;mso-line-height-rule:exactly\">&nbsp;</td>";
        return "<td width=\"14\" valign=\"middle\" style=\"width:14px\">"
                + "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"border-collapse:separate\"><tr>"
                + inner + "</tr></table></td>";
    }

    static String timelinePlain(List<Step> steps, String deltas) {
        StringBuilder t = new StringBuilder();
        for (Step s : steps) {
            t.append(s.label()).append(": ").append(s.day());
            if (s.time() != null) t.append(' ').append(s.time());
            t.append('\n');
        }
        if (deltas != null) t.append(deltas).append('\n');
        return t.toString();
    }

    // ── Künye ────────────────────────────────────────────────────────────────────────────────────────

    static List<Row> facts(Map<String, Object> inc, Severity sev, Object statusRaw, String status, String team) {
        List<Row> rows = new ArrayList<>();
        if (sev != null) rows.add(new Row("Önem", MailKit.pill(sev.word, sev.tone, sev == Severity.CRITICAL), sev.word));
        if (status != null) rows.add(new Row("Durum", MailKit.strong(status, statusTone(statusRaw).strong), status));
        add(rows, "Takım", team);
        add(rows, "Kanal", text(inc.get("channel")));
        add(rows, "Servis / Domain", text(inc.get("service")));
        add(rows, "Kategori", categoryText(inc.get("category")));
        add(rows, "Problem tipi", csv(inc.get("problem_types")));
        add(rows, "Etkilenen servisler", csv(inc.get("affected_services")));
        add(rows, "Etkilenen uygulama", text(inc.get("affected_app")));
        add(rows, "Etkilenen sistemler", text(inc.get("affected_systems")));
        Long tx = count(inc.get("affected_transactions"));
        if (tx != null) rows.add(Row.of("Etkilenen işlem", group(tx)));
        add(rows, "Hata kodu", text(inc.get("error_code")));
        add(rows, "Fonksiyon kodu", text(inc.get("function_code")));
        add(rows, "Kanal kodu", text(inc.get("channel_code")));
        String burn = percent(inc.get("error_budget_burn_pct"));
        if (burn != null) rows.add(Row.of("Error Budget Tüketimi", burn));
        // Kesinti kaynaklı (2026-11-20): yalnız cevap verilmişse; bilinmeyen (null / bozuk) "Hayır" yazılmaz, Kesinti ID yalnız evet iken
        Object outage = inc.get("outage_related");
        if (Boolean.TRUE.equals(outage)) {
            String id = text(inc.get("outage_id"));
            rows.add(Row.of("Kesinti kaynaklı", id == null ? "Evet" : "Evet · Kesinti ID: " + id));
        } else if (Boolean.FALSE.equals(outage)) {
            rows.add(Row.of("Kesinti kaynaklı", "Hayır"));
        }
        // Runbook: kaydın KENDİ kuralına (IncidentService.runbookUrlProblem — http(s) + yetki kısmı, boşluk / kontrol karakteri yok)
        // uyan adres bağlantı olur; uymayan eski / bozuk değer (kural öncesi kayıt, önizlemenin doğrulanmamış gövdesi) düz metin
        String runbook = text(inc.get("runbook_url"));
        if (runbook != null) {
            rows.add(com.sitemonitor.service.IncidentService.runbookUrlProblem(runbook)
                    ? Row.of("Runbook", runbook) : new Row("Runbook", MailKit.link(runbook, runbook), runbook));
        }
        add(rows, "Etiketler", csv(inc.get("tags")));
        return rows;
    }

    private static void add(List<Row> rows, String label, String value) {
        if (value != null) rows.add(Row.of(label, value));
    }

    // ── Değer okuma (önizleme gövdesi doğrulanmamış gelir) ───────────────────────────────────────────

    /** Kırpılmış metin; null / boş / "null" yazısı → null. Sayı / boolean değil yalnız metin ve sayı okunur. */
    static String text(Object o) {
        if (o == null) return null;
        if (!(o instanceof String) && !(o instanceof Number)) return null;
        String s = String.valueOf(o).strip();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    /** Virgüllü liste → "a, b, c" (boş öğeler düşer). */
    static String csv(Object o) {
        String s = text(o);
        if (s == null) return null;
        List<String> parts = new ArrayList<>();
        for (String p : s.split(",", 200)) {
            String v = p.strip();
            if (!v.isEmpty()) parts.add(v);
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    /**
     * Negatif olmayan tam sayı (0 … 10^15); okunamazsa null (çizilmez / "—"). Kayıt yolunda {@code Long}/{@code Integer},
     * önizlemede JSON sayısı ya da rakam metni olabilir — bozuk değer e-postaya yazılmaz.
     */
    static Long count(Object o) {
        if (o instanceof Number n) {
            double v = n.doubleValue();
            if (Double.isNaN(v) || v < 0 || v > 1e15 || v != Math.rint(v)) return null;
            return (n instanceof Double || n instanceof Float) ? Long.valueOf((long) v) : Long.valueOf(n.longValue());
        }
        if (o instanceof String s) {
            String t = s.strip();
            if (t.isEmpty() || t.length() > 16) return null;
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c < '0' || c > '9') return null;
            }
            long v = Long.parseLong(t);
            return v > 1_000_000_000_000_000L ? null : Long.valueOf(v);
        }
        return null;
    }

    /** Error budget tüketimi → "%38" / "%12,5" (Türkçe, en çok iki ondalık); okunamazsa / negatifse null. */
    static String percent(Object o) {
        double v;
        if (o instanceof Number n) v = n.doubleValue();
        else if (o instanceof String s && !s.isBlank() && s.strip().length() <= 24) {
            try { v = Double.parseDouble(s.strip()); } catch (NumberFormatException e) { return null; }
        } else return null;
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0 || v > 1_000_000) return null;
        java.text.NumberFormat f = java.text.NumberFormat.getNumberInstance(TR);
        f.setMaximumFractionDigits(2);
        f.setMinimumFractionDigits(0);
        return "%" + f.format(v);
    }

    /** Binlik ayraçlı tam sayı (1.250) — e-posta Türkçedir. */
    static String group(long v) {
        return String.format(TR, "%,d", v);
    }

    /**
     * Dakika → "45 dk" / "1 sa 30 dk" / "1 gün 2 sa 15 dk" / "1 gün 59 dk" — ASLA eksik söylemez (dakika hiç atılmaz),
     * sıfır parçalar yazılmaz; 1 dakikadan kısa "< 1 dk".
     */
    static String durationText(long minutes) {
        if (minutes < 1) return "< 1 dk";
        long days = minutes / 1440, h = (minutes % 1440) / 60, m = minutes % 60;
        List<String> p = new ArrayList<>(3);
        if (days > 0) p.add(group(days) + " gün");
        if (h > 0) p.add(h + " sa");
        if (m > 0) p.add(m + " dk");
        return String.join(" ", p);
    }

    /**
     * Saklanan zaman (UTC; {@code yyyy-MM-dd'T'HH:mm[:ss[.kesir]]}, isteğe bağlı {@code Z} / ofset) → UTC LocalDateTime;
     * okunamazsa null.
     */
    static LocalDateTime utc(Object o) {
        String s = o instanceof String str ? str.strip() : null;
        if (s == null || s.isEmpty() || s.length() > 40) return null;
        try {
            return OffsetDateTime.parse(s).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (RuntimeException ignored) { /* ofsetsiz */ }
        try {
            return LocalDateTime.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Dakikaya kırpılmış zaman (gösterilen dakika); null → null. */
    static LocalDateTime minute(LocalDateTime t) {
        return t == null ? null : t.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
    }

    /** Istanbul "dd.MM.yyyy HH:mm". */
    static String istFull(LocalDateTime utc) {
        return utc.atZone(ZoneOffset.UTC).withZoneSameInstant(IST).toLocalDateTime().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"));
    }

    /**
     * Çözülemeyen dolu zaman değeri — eski davranış: en azından okunur "gg.aa.yyyy ss:dd" (saat dilimi çevrilmeden), olmazsa
     * metin olduğu gibi; boş → null.
     */
    static String rawDate(Object o) {
        String s = text(o);
        if (s == null || o instanceof Number) return null;
        if (s.length() >= 16 && s.charAt(4) == '-' && s.charAt(7) == '-') {
            return s.substring(8, 10) + "." + s.substring(5, 7) + "." + s.substring(0, 4) + " " + s.substring(11, 16);
        }
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    private static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(p);
        }
        return sb.toString();
    }
}
