package com.sitemonitor.service.retention;

import com.sitemonitor.service.retention.RetentionPolicy.DataClass;
import com.sitemonitor.service.retention.RetentionPolicy.Mode;
import com.sitemonitor.service.retention.RetentionPolicy.TimeKind;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Saklama politikalarının TEK DOĞRULUK KAYNAĞI — {@code PermissionCatalog} ile aynı desen.
 *
 * <p><b>Liste sırası = çalıştırma sırasıdır.</b> Gerçek FK kısıtı olmasa da çocuk tablolar
 * ebeveynlerinden önce, öksüz temizlikleri ebeveyn silindikten SONRA gelmelidir; bu sıra
 * eskiden {@code cleanupOldLogs} gövdesindeki satır sırasıyla korunuyordu, artık burada yaşıyor.
 *
 * <p>{@code where} alanındaki SQL parçaları, dönüşüm öncesi koddan BİREBİR alınmıştır;
 * {@code RetentionSqlIdentityTest} üretilen cümleleri eski metinlerle karşılaştırır (davranış-nötrlük).
 */
public final class RetentionCatalog {

    private RetentionCatalog() { }

    /** Legal hold: açıkken HİÇBİR silme yapılmaz (soruşturma/denetim valfi). */
    public static final String HOLD_KEY = "site.monitor.retention.hold-enabled";
    /** Batch dilim boyutu (mevcut anahtar). */
    public static final String BATCH_KEY = "site.monitor.retention.purge-batch-size";

    /**
     * Gece temizliğinin zamanlaması — TEK doğruluk kaynağı.
     *
     * <p>Bu ifade dört yerde birden yazılıydı ({@code SchedulerService} annotation'ı, admin API'sinin
     * {@code cleanup_cron} alanı, {@link RetentionDocGenerator} ve {@code docs/db-scaling.md}); saat
     * değişince arayüz ile gerçek çalışma zamanı ayrışırdı. Artık hepsi buradan okur.
     *
     * <p>{@code ZONE} zorunlu: konteynerde JVM saat dilimi GMT olduğu için zone'suz bir cron
     * "gece 03:00" yerine 06:00 İstanbul'da koşardı (2026-08-10'da prod'da tam olarak bu oldu).
     */
    public static final String CLEANUP_CRON_KEY = "site.monitor.scheduler.cleanup-cron";
    public static final String CLEANUP_CRON_DEFAULT = "0 0 3 * * *";
    public static final String CLEANUP_ZONE = "Europe/Istanbul";

    private static RetentionPolicy age(String id, String table, String col, String settingKey,
                                       int def, int min, boolean batched, DataClass dc, String why) {
        return new RetentionPolicy(id, table, col, TimeKind.ISO_STRING, settingKey, def, min, false,
                "{t}", Mode.AGE, batched, dc, why);
    }

    private static RetentionPolicy guarded(String id, String table, String col, String settingKey,
                                           int def, int min, String where, DataClass dc, String why) {
        return new RetentionPolicy(id, table, col, TimeKind.ISO_STRING, settingKey, def, min, false,
                where, Mode.AGE, false, dc, why);
    }

    private static RetentionPolicy orphan(String id, String table, String where, DataClass dc, String why) {
        return new RetentionPolicy(id, table, null, TimeKind.ISO_STRING, null, 0, 0, false,
                where, Mode.ORPHAN_ONLY, false, dc, why);
    }

    private static RetentionPolicy info(String id, String table, Mode mode, DataClass dc, String why) {
        return new RetentionPolicy(id, table, null, TimeKind.ISO_STRING, null, 0, 0, false,
                null, mode, false, dc, why);
    }

    /**
     * Çalıştırma sırasına göre tüm politikalar. Ham izleme serileri TÜR BAZINDA ayrı anahtar alır:
     * hepsi 180 gün varsayılanla başlar (eski tek {@code tsCutoff} davranışı), ama ileride tür bazında
     * farklılaştırmak kod değişikliği gerektirmez.
     */
    public static final List<RetentionPolicy> ALL = List.of(

        // ── Rollup (ham seriler silinse de uzun-dönem trend burada yaşar) ──────────────────────
        new RetentionPolicy("rollup-daily", "monitor_check_daily", "day", TimeKind.DATE10,
                "site.monitor.rollup.retention-days", 730, 90, false, "{t}", Mode.AGE, false,
                DataClass.OPERATIONAL,
                "Günlük özet (uptime/yanıt süresi trendi). Ham seriler kısalsa da 2 yıllık trend korunur."),

        new RetentionPolicy("rollup-hourly", "monitor_check_hourly", "hour_bucket", TimeKind.DATE13,
                "site.monitor.rollup.hourly-retention-days", 365, 60, false, "{t}", Mode.AGE, false,
                DataClass.OPERATIONAL,
                "Saatlik özet. Ham seri kısaldığında olayın hangi SAATTE olduğu burada kalır "
                + "(günlük özet bunu kaybeder). Ham serinin ~%1,7'si kadar yer kaplar."),

        // ── Sayfa kullanımı (2026-09-13): kullanıcı×sekme×gün ping sayısı — System Health "kim neyi kullanıyor" ──
        new RetentionPolicy("page-usage-daily", "page_usage_daily", "day", TimeKind.DATE10,
                "site.monitor.page-usage.retention-days", 90, 7, false, "{t}", Mode.AGE, false,
                DataClass.PERSONAL,
                "Günlük sayfa kullanımı özeti (kullanıcı adı + sekme anahtarı + ping sayısı; URL/parametre yok). "
                + "System Health kullanıcı etkinliği bölümünün 'en çok kullanılan sayfalar / hiç açılmayanlar / "
                + "takım benimseme' tabloları buradan beslenir. Kişisel veri olduğundan kısa tutulur."),

        // ── Denetim ve sistem kayıtları ───────────────────────────────────────────────────────
        age("audit-log", "audit_log", "event_time", "site.monitor.audit.retention-days",
                365, 30, true, DataClass.SECURITY_AUDIT,
                "Kullanıcı eylem denetimi. Silmeden ÖNCE JSONL arşivi yazılır; süre uyum birimi onayına tabidir."),
        // batched=false BİLİNÇLİ: batch'li silme büyük seri tablolar için var (id + ANALYZE).
        // Yapılandırma değişiklikleri kontrol kayıtları gibi akmaz — hacim düşük, tek DELETE yeter.
        guarded("monitor-change-log", "monitor_change_log", "created_at",
                "site.monitor.monitoring.change-retention-days", 730, 30,
                "{t} AND resource_kind <> 'SYSTEM'",
                DataClass.SECURITY_AUDIT,
                "İzleme yapılandırması değişiklik geçmişi (kim/ne zaman/hangi IP/neyi değiştirdi). "
                + "audit_log'dan UZUN tutulur (730 gün): ayrı tablo olmasının sebeplerinden biri de budur — "
                + "denetim değeri yüksek, hacim düşük (yapılandırma değişiklikleri kontrol kayıtları gibi akmaz). "
                + "SYSTEM satırları HARİÇ: geri doldurmanın 'koştu' nişanı orada duruyor; silinirse bir "
                + "sonraki açılış geçmişi ikinci kez doldurmaya kalkardı."),
        age("user-push-deliveries", "user_push_deliveries", "created_at",
                "site.monitor.userpush.retention-days",
                1095, 90, true, DataClass.PERSONAL,
                "Kişi-bazlı webhook (push) teslimat günlüğü — kime, ne zaman, hangi içerikle, hangi "
                + "alarm için, sonuç ne + API'nin verdiği notificationId. ÇOK UZUN saklama (3 yıl) "
                + "bilinçli ürün kararı (2026-08-27): kurum tarafında iz sürme ve denetim için "
                + "kanıt zinciri. Sicil içerir → PERSONAL."),
        age("notification-logs", "notification_logs", "sent_at", "site.monitor.notification.retention-days",
                365, 30, true, DataClass.PERSONAL,
                "Gönderilen bildirim geçmişi (alıcı adı/e-postası içerir). Kişisel veri saklama süreleri "
                + "1 yılda eşitlendi (2026-08 kullanıcı kararı) — denetimde tek bir pencere savunulur."),
        age("domain-expiry-reminders", "domain_expiry_reminders", "sent_at", "site.monitor.notification.retention-days",
                365, 30, false, DataClass.PERSONAL,
                "Alan adı bitiş hatırlatma izleri (2026-09-22): eşik başına bir kez gönderim kaydı + alıcı e-postaları. "
                + "Bildirim geçmişiyle AYNI pencere (aynı ayar anahtarı): tekrar-gönderim kilidi bitiş tarihi + eşik "
                + "çiftine bağlı; 30 gün alt sınırı en gevşek eşiğin (60 gün) yarısıdır, purge sonrası daha sıkı eşik "
                + "zaten gönderilmiş/kapsanmış olur — ikinci e-posta gitmez."),
        guarded("noc-deliveries", "noc_deliveries", "created_at", "site.monitor.notification.retention-days",
                365, 30,
                "{t} AND (alert_event_id IS NULL OR alert_event_id NOT IN (SELECT id FROM alert_events WHERE resolved = false)) "
                + "AND (storm_id IS NULL OR storm_id NOT IN (SELECT id FROM alert_storms WHERE resolved = false))",
                DataClass.OPERATIONAL,
                "7/24 İzleme Ekibi (NOC) teslim izi (2026-09-27): alarm/fırtına başına açılış ve çözüm e-postasının "
                + "gidip gitmediği, grup kimlikleri ve alıcı SAYISI (adres yok — gövde ve alıcı notification_logs'ta, "
                + "maskeli). Bildirim geçmişiyle AYNI pencere (aynı ayar anahtarı). HÂLÂ AÇIK alarmın ya da sürmekte olan "
                + "fırtınanın satırı SİLİNMEZ: açılış izi giderse aynı alarm için NOC'a ikinci açılış gider, kapanışta da "
                + "'açılış gitmedi' sanılıp ÇÖZÜLDÜ hiç gitmez."),
        guarded("alert-escalation-steps", "alert_escalation_steps", "sent_at", "site.monitor.notification.retention-days",
                365, 30,
                "{t} AND alert_event_id NOT IN (SELECT id FROM alert_events WHERE resolved = false)",
                DataClass.OPERATIONAL,
                "Zamana bağlı eskalasyon adımı kararları (2026-10-01): alarm × gecikmeli kişi × seviye başına adımın "
                + "gönderildiği / neden atlandığı ve tekilleştirme kilidi (kişi kimliği, adres YOK — alıcı ve gövde "
                + "notification_logs'ta). Bildirim geçmişiyle AYNI pencere (aynı ayar anahtarı). HÂLÂ AÇIK alarmın satırı "
                + "SİLİNMEZ: silinirse aynı alarm için aynı kişiye ikinci adım gider ve kişi alarmın 'döngüsünden' düşer."),
        guarded("quiet-digest-items", "quiet_digest_items", "deferred_at", "site.monitor.notification.retention-days",
                365, 30,
                "{t} AND digest_sent_at IS NOT NULL",
                DataClass.OPERATIONAL,
                "Sessiz saat özetine ertelenen alarmlar (2026-10-01): alarm × takım × pencere başına erteleme kaydı, "
                + "özetin gönderim durumu ve tekilleştirme kilidi (adres YOK — alıcı ve gövde notification_logs'ta). Bildirim "
                + "geçmişiyle AYNI pencere (aynı ayar anahtarı). Özeti HENÜZ GİTMEMİŞ satır SİLİNMEZ: silinirse ertelenen "
                + "bildirim hiç teslim edilmez ve çözümü ayrı posta olarak gider."),
        age("sql-query-history", "sql_query_history", "executed_at", "site.monitor.sql-history.retention-days",
                365, 7, false, DataClass.SECURITY_AUDIT,
                "Admin SQL çalışma alanı geçmişi (kullanıcı + serbest SQL metni). Denetim penceresiyle "
                + "aynı 1 yıl (2026-08 kararı); hacmi düşüktür."),
        orphan("sql-saved-queries-orphan", "sql_saved_queries",
                "shared = false AND owner_username NOT IN (SELECT username FROM app_users)", DataClass.CONTENT,
                "SQL Playground kayıtlı sorguları (2026-11-13): sahibi silinen kullanıcının PAYLAŞILMAMIŞ kayıtları silinir; "
                + "paylaşılanlar kaydedenin görünen adıyla (owner_name) kalır — başkaları kullanıyor olabilir. Kişi başına "
                + "≤ 200 kayıt, birikmez. Parametre değeri saklanmaz (yalnız türleri)."),
        info("sql-running-queries", "sql_running_queries", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Çalışan SQL Playground sorguları (2026-11-13): sorgu başına TEK satır (sahip, pod, PostgreSQL pid'i, "
                + "çalıştırma etiketi) — başka pod'a düşen durdurma isteği için. Sorgu bitince satır silinir; ölen pod'un "
                + "kalıntısını bir sonraki başlangıç 3 dk sonra temizler. En çok aynı anda çalışan sorgu kadar satır, "
                + "birikmez. SQL metni yok (yalnız parmak izi)."),

        // ── Ham izleme serileri (tür bazında ayarlanır; eski ortak 180g davranışı korunur) ─────
        age("series-uptime", "uptime_checks", "checked_at", "site.monitor.series.uptime.retention-days",
                180, 30, true, DataClass.OPERATIONAL, "Erişilebilirlik ham serisi."),
        age("series-certificate", "certificate_checks", "checked_at", "site.monitor.series.certificate.retention-days",
                180, 30, true, DataClass.OPERATIONAL, "Sertifika kontrol ham serisi."),
        age("series-port", "port_checks", "checked_at", "site.monitor.series.port.retention-days",
                180, 30, true, DataClass.OPERATIONAL, "Port kontrol ham serisi (30 sn kadans)."),
        age("series-keyword", "keyword_results", "checked_at", "site.monitor.series.keyword.retention-days",
                180, 30, true, DataClass.OPERATIONAL, "İçerik kontrol ham serisi (sayfa parçacığı içerebilir)."),
        orphan("keyword-change-baselines-orphan", "keyword_change_baselines",
                "monitor_id NOT IN (SELECT id FROM keyword_monitors)", DataClass.OPERATIONAL,
                "İzlemesi silinmiş anahtar kelime içerik değişimi temelleri (2026-11-05). İzleme başına tek satır; izleme silinirken "
                + "servis siler, silme başarısız olursa öksüz kalan satır burada temizlenir."),
        age("series-ping", "ping_checks", "checked_at", "site.monitor.series.ping.retention-days",
                180, 30, true, DataClass.OPERATIONAL, "Ping ham serisi (30 sn kadans)."),
        guarded("series-dns", "dns_records", "checked_at", "site.monitor.series.dns.retention-days",
                180, 30,
                // Baseline koruması YALNIZ yaşayan monitörler için. Eskiden GROUP BY monitor_id
                // silinmiş monitörlerin id'lerini de grupluyordu, dolayısıyla her ÖKSÜZ monitör
                // için en yeni satır sonsuza kadar korunuyordu — koruma, temizlenemeyen bir
                // kalıntıya dönüşmüştü. Öksüzlerin tamamını aşağıdaki dns-records-orphan alır.
                "{t} AND monitor_id IN (SELECT id FROM dns_monitors) "
                + "AND id NOT IN (SELECT MAX(id) FROM dns_records "
                + "WHERE monitor_id IN (SELECT id FROM dns_monitors) GROUP BY monitor_id)",
                DataClass.OPERATIONAL,
                "DNS kayıt serisi. Yaşayan her monitörün EN YENİ satırı baseline'dır (değişiklik tespiti ona bakar) → asla silinmez."),
        orphan("anomaly-ack-orphan", "login_anomaly_ack",
                "audit_id NOT IN (SELECT id FROM audit_log)", DataClass.OPERATIONAL,
                "Denetim satırı budanmış anomali onayı damgası (System Health #3). Ebeveyn audit_log yaş kuralına uyar."),
        orphan("dns-records-orphan", "dns_records",
                "monitor_id NOT IN (SELECT id FROM dns_monitors)", DataClass.OPERATIONAL,
                "Monitörü kalıcı silinmiş DNS serisi. FK/CASCADE yok; öksüz satırlar hiçbir yaş kuralına takılmıyordu."),
        age("http-metric-minute", "http_metric_minute", "bucket_minute", "site.monitor.metrics.http.retention-days",
                7, 1, false, DataClass.OPERATIONAL,
                "Uygulamanın kendi HTTP metrik kovaları (dakikalık). Kısa tutulur; hacmi yüksektir."),
        age("system-metric-samples", "system_metric_samples", "sampled_at", "site.monitor.metrics.system.retention-days",
                7, 1, false, DataClass.OPERATIONAL,
                "SiteMonitor'ün kendi çalışma metrikleri (JVM, havuzlar, HTTP, günlük olayları) — pod başına dakikada bir satır "
                + "(Sistem Sağlığı → Metrikler, 2026-10-13). Kısa tutulur."),
        // ── Veritabanı büyümesi (2026-11-13, Sistem Sağlığı → Veritabanı büyümesi) ──────────────────────────────
        new RetentionPolicy("db-size-daily", "db_size_daily", "snap_day", TimeKind.DATE10,
                "site.monitor.db.size-history.retention-days", 730, 90, false, "{t}", Mode.AGE, false,
                DataClass.OPERATIONAL,
                "Veritabanı ve tablo boyutlarının günlük görüntüsü (gün × tablo başına bir satır, ~160 satır / gün): büyüme "
                + "eğrisi, tahmin ve saklama önerileri buradan hesaplanır. Tahmin son 30 güne bakar; uzun geçmiş yıllık eğilim "
                + "için. Kişisel veri yok."),
        info("db-health-analysis-runs", "db_health_analysis_runs", Mode.EXTERNAL, DataClass.PERSONAL,
                "İstek üzerine koşan veritabanı sağlık analizinin sonuçları (koşturan kullanıcı adı, bulgular, tablo / dizin "
                + "adları ve sayılar — SQL metni ya da satır verisi yok). DbHealthAnalysisService her koşudan sonra kendisi "
                + "budar: en yeni 50 koşu ve 180 günden yenisi kalır."),
        guarded("login-anomaly", "login_anomaly_incident", "opened_at", "site.monitor.failed-login.retention-days",
                365, 7, "resolved = true AND {t}", DataClass.SECURITY_AUDIT,
                "Başarısız giriş anomali olayları. Yalnız ÇÖZÜLMÜŞ olanlar silinir; açık olaylar durur. "
                + "Güvenlik penceresiyle aynı 1 yıl (2026-08 kararı)."),
        age("series-http", "http_checks", "checked_at", "site.monitor.series.http.retention-days",
                180, 30, true, DataClass.OPERATIONAL, "HTTP kontrol ham serisi (en hızlı büyüyen serilerden)."),

        // ── Sayfa bütünlüğü: ÖNCE çocuk (issues), SONRA ana (checks) ───────────────────────────
        age("page-resource-issues", "page_resource_issues", "checked_at", "site.monitor.metrics.page-issues.retention-days",
                90, 1, true, DataClass.OPERATIONAL,
                "Sayfa kaynak sorunları — kontrol başına 0..N satır. Ana kayıttan ÖNCE silinir (çocuk-ebeveyn sırası)."),
        age("page-checks", "page_checks", "checked_at", "site.monitor.metrics.page.retention-days",
                180, 1, true, DataClass.OPERATIONAL, "Sayfa bütünlüğü kontrol serisi."),
        age("page-resource-scans", "page_resource_scans", "started_at", "site.monitor.page.resource-scan.retention-days",
                365, 30, false, DataClass.OPERATIONAL,
                "Sayfa Bütünlüğü \"Kaynak analizi\" çalıştırmaları (2026-10-31, yalnız kullanıcı isteyince): özet + analiz 1 yıl "
                + "(yükleme süresi grafiği ve geçmiş), nesne listesi izleme başına son 20 çalıştırmada (servis kendisi bırakır). "
                + "Sayfanın nesne adreslerini ve çalıştıranın görünen adını içerir."),
        age("series-scripted", "scripted_checks", "checked_at", "site.monitor.metrics.scripted.retention-days",
                180, 1, true, DataClass.OPERATIONAL,
                "Senaryo (k6) kontrol serisi — çıktı kuyruğu ve kontrol JSON'u içerir."),

        // ── Sayfa hızı: ÖNCE çocuk (kaynak kırılımı), SONRA ana (ölçümler) ────────────────────
        guarded("pagespeed-resources", "pagespeed_resources", "checked_at",
                "site.monitor.metrics.pagespeed-resources.retention-days",
                90, 1, "keep_reason = 'BREACH' AND {t}", DataClass.OPERATIONAL,
                "Sayfa hızı kaynak kırılımı. YALNIZ eşik-ihlali anlarının donmuş delilleri yaşa göre silinir; "
                + "keep_reason='LATEST' satırları retention DIŞIDIR çünkü her kontrolde zaten üzerine yazılır — "
                + "onları yaşa göre silmek son ölçümün kırılımını ekrandan kaybettirirdi."),
        age("pagespeed-checks", "pagespeed_checks", "checked_at", "site.monitor.metrics.pagespeed.retention-days",
                180, 1, true, DataClass.OPERATIONAL,
                "Sayfa hızı ölçüm serisi (süre/TTFB/bayt/istek özeti)."),

        // ── Veritabanı sorgu izlemesi (2026-10-31): alarm anı satırları + çalıştırma serisi ────────────────────
        guarded("dbquery-alert-rows", "dbquery_alert_rows", "captured_at", "site.monitor.dbquery.alert-rows.retention-days",
                90, 1, "{t} AND alert_event_id NOT IN (SELECT id FROM alert_events WHERE resolved = false)", DataClass.PERSONAL,
                "Veritabanı sorgu alarmının ALARM ANINDAKİ sonuç satırları (≤ 50 satır × 20 kolon, maskeli kolonlar yazılmaz): alarm "
                + "maili ve alarm ayrıntısında gösterilir. Sorgu sonucu kişisel / iş verisi içerebilir. HÂLÂ AÇIK alarmın satırı "
                + "SİLİNMEZ (alarm ayrıntısı kanıtını kaybetmesin); izleme silinince aynı işlemde silinir."),
        age("dbquery-checks", "dbquery_checks", "checked_at", "site.monitor.metrics.dbquery.retention-days",
                180, 1, true, DataClass.OPERATIONAL,
                "Veritabanı sorgu izlemesi çalıştırma serisi: durum, süre, satır SAYISI, ölçülen değer, kural sonuçları ve maskeli "
                + "hata metni — satır verisi YOKTUR (izleme bir veri çekme aracı değildir)."),

        // ── Nabız izleme (2026-11-26, 12. tür): gelen sinyaller + süpürmenin kaydettiği kaçırma / aşım olayları ────────────
        age("heartbeat-events", "heartbeat_events", "received_at", "site.monitor.metrics.heartbeat.retention-days",
                90, 1, true, DataClass.OPERATIONAL,
                "Nabız izleme olay serisi: zamanlanmış işin gönderdiği sinyaller (başarı / başarısızlık / başlangıç) ve "
                + "süpürmenin yazdığı kaçırılan / süresi aşan çalışmalar — zaman, süre, çalışma kimliği, çıkış kodu, kaynak IP, "
                + "kullanıcı aracısı ve MASKELİ kısa ileti (anahtar asla saklanmaz). Dakikalık bir iş günde ≈ 2880 satır yazar. "
                + "İzlemenin canlı durumu (son sinyal, sonraki beklenen an) izleme satırında tutulur; eski olayların silinmesi "
                + "alarm kararını etkilemez. İzleme silinince aynı işlemde silinir."),
        age("heartbeat-rejections", "heartbeat_rejections", "rejected_at", "site.monitor.heartbeat.rejection-retention-days",
                30, 7, false, DataClass.SECURITY_AUDIT,
                "Nabız izlemesine reddedilen sinyal denemeleri (2026-12-25): var olan bir izlemenin kimliğine anahtarsız, yanlış "
                + "anahtarlı, adreste anahtarlı, izin verilmeyen kaynaktan ya da izleme sınırını aşan istekler — zaman, neden, "
                + "sinyal, kaynak IP ve kullanıcı aracısı (anahtar asla saklanmaz). İzleme başına en yeni 20 satır tutulur, aynı "
                + "neden + kaynak dakikada bir kez yazılır; izleme silinince aynı işlemde silinir."),

        new RetentionPolicy("system-heartbeat", "system_heartbeat", "recorded_at", TimeKind.TIMESTAMP,
                "site.monitor.heartbeat.retention-days", 30, 7, false, "{t}", Mode.AGE, false,
                DataClass.OPERATIONAL,
                "Dakikada bir yazılan canlılık nabzı. recorded_at gerçek TIMESTAMP'tir → parametre CAST edilir."),

        guarded("series-domain", "domain_checks", "checked_at", "site.monitor.series.domain.retention-days",
                180, 30,
                // series-dns ile AYNI düzeltme (kardeş süpürmesi): baseline koruması YALNIZ yaşayan
                // monitörler için. GROUP BY monitor_id silinmiş monitörlerin id'lerini de gruplayınca
                // her öksüz monitör için İKİ satır sonsuza kadar korunuyordu ve domain_checks için
                // bir …-orphan kuralı da yoktu — koruma, temizlenemeyen bir kalıntıya dönüşmüştü.
                "{t} AND monitor_id IN (SELECT id FROM domain_monitors) "
                + "AND id NOT IN (SELECT MAX(id) FROM domain_checks "
                + "WHERE monitor_id IN (SELECT id FROM domain_monitors) GROUP BY monitor_id) "
                + "AND id NOT IN (SELECT MAX(id) FROM domain_checks "
                + "WHERE source <> 'NONE' AND monitor_id IN (SELECT id FROM domain_monitors) GROUP BY monitor_id)",
                DataClass.OPERATIONAL,
                "Alan adı kontrol serisi. Yaşayan her monitör için İKİ baseline korunur: en yeni satır ve en yeni source<>'NONE' satırı."),
        orphan("domain-checks-orphan", "domain_checks",
                "monitor_id NOT IN (SELECT id FROM domain_monitors)", DataClass.OPERATIONAL,
                "Monitörü kalıcı silinmiş alan adı kontrol satırları — deleteDomain seriye dokunmuyor, baseline koruması da öksüzleri tutuyordu."),
        age("diagnostic-runs", "diagnostic_runs", "executed_at", "site.monitor.diagnostics.retention-days",
                365, 7, false, DataClass.PERSONAL,
                "Elle çalıştırılan tanılamalar (çalıştıran kullanıcı ve kaynak IP içerir). "
                + "Kişisel veri penceresiyle aynı 1 yıl (2026-08 kararı)."),
        guarded("alert-events", "alert_events", "resolved_at", "site.monitor.alert.retention-days",
                365, 90, "resolved = true AND {t}", DataClass.PERSONAL,
                "Alarm olayları. Yalnız ÇÖZÜLMÜŞ alarmlar silinir — açık/onaylanmış alarmlar ASLA silinmez."),

        // ── Sorun bildirimleri: görseller → rapor → öksüz mail logları ─────────────────────────
        // DİKKAT: "resolved_at" bu tabloda DEĞİL, EBEVEYN tablodadır (login_issue_reports) —
        // AGE_VIA_PARENT modunda zaman kolonu ebeveyne aittir ve WHERE onu alt sorguda kullanır.
        // Silme doğru ({t} kullanılmıyor), ama RetentionService.bounds() kolonu ÇOCUK tabloda
        // arıyordu ve hatayı catch(Exception) ile yutuyordu: Ayarlar → Veri Saklama ekranında bu
        // kural için "en eski/en yeni kayıt" kalıcı boş görünüyor, operatör "bu tabloda veri yok"
        // sanıyordu. Düzeltme bounds() tarafında; kapı RetentionColumnExistsTest.
        new RetentionPolicy("login-issue-images", "login_issue_report_images", "resolved_at", TimeKind.ISO_STRING,
                "site.monitor.login-issue.retention-days", 365, 90, false,
                "report_id IN (SELECT id FROM login_issue_reports WHERE status = 'RESOLVED' AND resolved_at < ?)",
                Mode.AGE_VIA_PARENT, false, DataClass.PERSONAL,
                "Sorun bildirimi ekran görüntüleri (base64, ≤5 adet). Ebeveyn raporun yaşına göre, ondan ÖNCE silinir."),
        guarded("login-issue-reports", "login_issue_reports", "resolved_at", "site.monitor.login-issue.retention-days",
                365, 90, "status = 'RESOLVED' AND {t}", DataClass.PERSONAL,
                "Kullanıcı sorun bildirimleri (e-posta, IP, serbest metin). Yalnız ÇÖZÜLMÜŞ olanlar; açık bildirimler durur."),
        orphan("login-issue-mail-logs", "login_issue_mail_logs",
                "report_id NOT IN (SELECT id FROM login_issue_reports)", DataClass.PERSONAL,
                "Bildirim mail geçmişi — raporu silinince öksüz kalır; mail kaydı raporuyla birlikte ölür."),
        orphan("issue-report-comments-orphan", "issue_report_comments",
                "report_id NOT IN (SELECT id FROM login_issue_reports)", DataClass.PERSONAL,
                "Sorun bildirimi konuşma dizisi (yazar adı + serbest metin + durum geçişleri). Raporuyla birlikte silinir; öksüz kalan temizlenir."),
        // ── Kodla giriş istekleri (2026-10-02) ─────────────────────────────────────────────────
        age("login-otp-challenges", "login_otp_challenges", "created_at", "site.monitor.login.otp.retention-days",
                30, 1, false, DataClass.PERSONAL,
                "Push / e-posta ile kodla giriş istekleri: istek başına TEK satır — kullanıcı adı, kanal, kodun HMAC özeti (kodun "
                + "kendisi YOK; istekte girilen telefon / e-posta da YOK — 2026-10-03, yalnız eşleşme sonucu `delivery_status`'ta), "
                + "süre, deneme sayısı, durum, IP ve tarayıcı. Satır en çok birkaç dakika işe yarar (kod ≤ 300 sn); "
                + "IP / kullanıcı sınırları 15 dakikalık pencereye bakar. Olayların kalıcı izi denetim kaydındadır."),

        // ── İçerik ve olay kayıtları ──────────────────────────────────────────────────────────
        age("weekly-report-images", "weekly_report_images", "created_at", "site.monitor.weekly-report.image-retention-days",
                730, 30, false, DataClass.CONTENT,
                "Haftalık rapor görselleri (BYTEA, satır başına MB'lar). Rapor METNİ korunur, yalnız çok eski görsel silinir."),
        age("activity-log", "activity_log", "activity_time", "site.monitor.activity.retention-days",
                365, 1, true, DataClass.PERSONAL,
                "Birleşik aktivite akışı — her kontrol +1 satır (en hızlı büyüyen seri). Aktör kullanıcı adı içerir. "
                + "2026-08 kullanıcı kararıyla 90 → 365 gün: kişisel veri pencereleri eşitlendi. "
                + "DİKKAT: satır sayısı ~4 katına çıkar; büyüme Ayarlar → Veri Saklama'dan izlenmeli."),
        age("network-outage", "network_outage_events", "detected_at", "site.monitor.network-outage.retention-days",
                365, 30, false, DataClass.OPERATIONAL, "Ağ kesintisi olayları (nadir)."),
        new RetentionPolicy("incident-records", "incident_records", "occurred_at", TimeKind.ISO_STRING,
                "site.monitor.incident.retention-days", 0, 0, true,
                "status = 'RESOLVED' AND {t}", Mode.AGE, false, DataClass.CONTENT,
                "Elle girilen SRE olay kayıtları. VARSAYILAN 0 = hiç silinmez (opt-in); >0 verilirse yalnız ÇÖZÜLMÜŞ olaylar."),

        // ── 2026-08 taramasıyla kapatılan boşluklar (daha önce HİÇ temizlenmiyordu) ────────────
        age("incident-images", "incident_images", "created_at", "site.monitor.incident.image-retention-days",
                730, 90, false, DataClass.CONTENT,
                "Olay görselleri (BYTEA, ≤5 MB/satır). Olay METNİ korunur — weekly_report_images deseni. "
                + "Daha önce hiç silinmiyordu: en yüksek satır-boyutu × sonsuz saklama riski."),
        orphan("incident-images-orphan", "incident_images",
                "incident_id IS NOT NULL AND incident_id NOT IN (SELECT id FROM incident_records)",
                DataClass.CONTENT,
                "Olayı silinmiş görseller. Olay silme cascade YAPMIYOR → her silinen olay MB'larca öksüz bırakıyordu."),
        new RetentionPolicy("incident-images-draft", "incident_images", "created_at", TimeKind.ISO_STRING,
                "site.monitor.incident.draft-image-retention-days", 7, 1, false,
                "incident_id IS NULL AND {t}", Mode.AGE, false, DataClass.CONTENT,
                "Kaydedilmeyen taslak yüklemeleri: incident_id kalıcı olarak NULL kalır, hiçbir olaya bağlanmaz."),
        orphan("page-resource-scans-orphan", "page_resource_scans",
                "monitor_id NOT IN (SELECT id FROM page_monitors)", DataClass.OPERATIONAL,
                "İzlemesi silinmiş kaynak analizleri (2026-10-31). İzleme silinirken servis siler; silme başarısız olursa "
                + "öksüz kalan satır burada temizlenir."),
        orphan("incident-postmortems-orphan", "incident_postmortems",
                "incident_id NOT IN (SELECT id FROM incident_records)", DataClass.CONTENT,
                "Olayı silinmiş postmortem raporları (2026-10-11). Olay silme temizliği başarısız olursa öksüz kalan satır burada silinir."),
        orphan("incident-action-items-orphan", "incident_action_items",
                "incident_id NOT IN (SELECT id FROM incident_records)", DataClass.PERSONAL,
                "Olayı silinmiş postmortem aksiyonları (2026-10-11): sahip adı içerir. Olay yaşadıkça aksiyonlar da yaşar."),
        orphan("alert-comments-orphan", "alert_comments",
                "alert_event_id NOT IN (SELECT id FROM alert_events)", DataClass.PERSONAL,
                "Alarm yorumları. alert_events 1 yılda siliniyor ama yorumlar kalıyordu → kalıcı öksüz."),
        orphan("noc-call-log-orphan", "noc_call_log",
                "alert_id IS NULL OR alert_id NOT IN (SELECT id FROM alert_events)", DataClass.PERSONAL,
                "7/24 arama kayıtları (2026-09-27): aranan kişinin adı + serbest not (telefon YOK). Uyarısıyla yaşar — "
                + "alert_events kendi politikasıyla silinince kayıt öksüz kalır ve burada temizlenir (alarm yorumları deseni)."),
        orphan("weekly-report-comments-orphan", "weekly_report_comments",
                "report_id NOT IN (SELECT id FROM weekly_reports)", DataClass.PERSONAL,
                "Haftalık rapor yorum dizisi (yazar adı + serbest metin). Raporuyla birlikte silinir; öksüz kalan temizlenir."),
        age("weekly-report-mails", "weekly_report_mails", "created_at", "site.monitor.weekly-report.mail-retention-days",
                730, 90, false, DataClass.PERSONAL,
                "Haftalık rapor mail geçmişi — gönderilen postanın TAM HTML gövdesini saklar (alıcı adresleriyle)."),
        age("weekly-availability", "weekly_availability_log", "created_at", "site.monitor.weekly-availability.retention-days",
                1095, 180, false, DataClass.OPERATIONAL,
                "Haftalık erişilebilirlik gönderim kaydı (takım × hafta). 3 yıl: yıllık karşılaştırma için."),
        age("cert-inventory-report", "cert_inventory_report_log", "created_at",
                "site.monitor.cert-inventory-report.retention-days",
                730, 180, false, DataClass.OPERATIONAL,
                "Aylık envanter raporu gönderim kaydı (yıl × ay). Kaç kayıt/kaç bulgu vardı bilgisini "
                + "taşır; hijyen trendinin yıllar arası karşılaştırması için 2 yıl."),
        age("cert-note-revisions", "certificate_note_revisions", "edited_at", "site.monitor.cert-note-revision.retention-days",
                730, 180, false, DataClass.PERSONAL,
                "Sertifika notu düzeltme geçmişi — her düzenlemede +1 satır, hiç silinmiyordu. Notun kendisi korunur."),
        guarded("alert-storms", "alert_storms", "resolved_at", "site.monitor.storm.retention-days",
                365, 90, "resolved = true AND {t}", DataClass.OPERATIONAL,
                "Alarm fırtınası kayıtları. Yalnız çözülmüş fırtınalar silinir."),
        orphan("alert-storm-members-orphan", "alert_storm_members",
                "NOT EXISTS (SELECT 1 FROM alert_storms s WHERE s.id = alert_storm_members.storm_id)", DataClass.OPERATIONAL,
                "Fırtına üyelik kaydı (kim hangi fırtınadaydı — gözlem/analiz ekranı). Fırtına satırı silinince yetim kalır."),
        orphan("storm-push-coverage-orphan", "storm_push_coverage",
                "NOT EXISTS (SELECT 1 FROM alert_storms s WHERE s.id = storm_push_coverage.storm_id) "
                + "OR NOT EXISTS (SELECT 1 FROM alert_events e WHERE e.id = storm_push_coverage.alert_event_id)",
                DataClass.OPERATIONAL,
                "Fırtına push'u ↔ üye alarm bağı (2026-10-04): hangi toplu fırtına push'unun hangi alarmı kapsadığı — alarm "
                + "detayı, push geçmişim ve teslimat günlüğü buradan okur. Kişi verisi yok (anahtar + kimlikler). Fırtına ya da "
                + "alarm kendi politikasıyla silinince yetim kalır ve burada temizlenir."),
        age("scripted-drafts", "scripted_drafts", "updated_at", "site.monitor.scripted.draft-retention-days",
                30, 1, false, DataClass.CONTENT,
                "k6 script düzenleme formunun otomatik kaydedilen taslakları. Kaydedilince silinirler; "
                + "burada kalanlar terk edilmiş oturumlardır (incident-images-draft ile aynı mantık)."),
        orphan("user-preferences-orphan", "user_preferences",
                "user_id NOT IN (SELECT id FROM app_users)", DataClass.PERSONAL,
                "Kişisel arayüz tercihleri (favori izlemeler, açılış sekmesi, kayıtlı görünümler, tarayıcı tercihleri aynası) — "
                + "kullanıcı başına tek satır. Kullanıcı silinince öksüz kalır ve burada temizlenir."),
        orphan("scripted-versions-orphan", "scripted_script_versions",
                "monitor_id NOT IN (SELECT id FROM scripted_monitors)",
                DataClass.CONTENT,
                "Monitörü silinmiş script sürümleri. Sürüm geçmişi monitör silinirken BİLİNÇLİ olarak "
                + "silinmiyor (denetim değeri); öksüz kalan satırlar burada temizlenir."),
        age("k6-compat-scans", "k6_compat_scans", "started_at", "site.monitor.scripted.compat-scan.retention-days",
                180, 7, false, DataClass.PERSONAL,
                "k6 uyumluluk taramaları (2026-10-29, k6 sürüm geçişi — gölge koşu): taramayı başlatan yöneticinin adı, "
                + "aday / etkin ikili sürümü ve sayaçlar. Geçiş bittikten sonra değeri azalır; kişisel veri penceresinin içinde."),
        orphan("k6-compat-results-orphan", "k6_compat_results",
                "scan_id NOT IN (SELECT id FROM k6_compat_scans)", DataClass.CONTENT,
                "Taraması silinmiş k6 uyumluluk sonuçları (izleme adı, durum, maskeli hata metni) — tarama kendi "
                + "politikasıyla silinince yetim kalır ve burada temizlenir."),

        // ── Merkezi izleme alarm akışı (2026-10-30): dış çağrı günlüğü ─────────────────────────────
        age("alarm-feed-requests", "alarm_feed_requests", "requested_at", "site.monitor.alarm-feed.log-retention-days",
                90, 7, true, DataClass.SECURITY_AUDIT,
                "Alarm akışının (GET /api/public/alarm-feed, belirteçsiz) dış çağrı günlüğü: zaman, istemci IP'si, ham "
                + "X-Forwarded-For, user-agent, sonuç, dönen satır sayısı, yanıt özeti. Dakikada bir çağıran istemci için "
                + "günde ≈ 1.440 satır; erişim kanıtı olarak denetim penceresinde tutulur."),
        age("alarm-feed-callers", "alarm_feed_callers", "last_seen_at", "site.monitor.alarm-feed.log-retention-days",
                90, 7, false, DataClass.PERSONAL,
                "Alarm akışını çağıran IP başına tek satır (ilk / son görülme, çağrı sayısı, son user-agent). Çağrı günlüğüyle "
                + "aynı pencere: o süre boyunca hiç çağırmayan IP silinir."),
        age("alarm-feed-blocks", "alarm_feed_blocks", "updated_at", "site.monitor.alarm-feed.log-retention-days",
                90, 7, false, DataClass.SECURITY_AUDIT,
                "Alarm akışının otomatik IP engelleri (IP başına tek satır: son engelin başlangıç / bitişi, tetikleyen "
                + "dakikalık çağrı sayısı, toplam engel sayısı, son user-agent, elle kaldıran). Bitmiş engel geçmiş ve "
                + "tekrarında süreyi katlamak için kalır; çağrı günlüğüyle aynı süre sonra silinir."),
        orphan("alarm-feed-responses-orphan", "alarm_feed_responses",
                "NOT EXISTS (SELECT 1 FROM alarm_feed_requests r WHERE r.response_hash = alarm_feed_responses.hash)",
                DataClass.CONTENT,
                "Alarm akışının döndürdüğü yanıt gövdelerinin birebir kopyası (gzip, özetle tekil; alarm hedefleri, takım "
                + "adları ve e-posta adresleri içerir). Hiçbir çağrı satırı göstermeyen gövde yetimdir ve silinir."),
        age("alarm-feed-responses", "alarm_feed_responses", "last_used_at", "site.monitor.alarm-feed.body-retention-days",
                30, 3, false, DataClass.CONTENT,
                "Alarm akışı yanıt gövdelerinin kopyası — son kullanılmasından (aynı gövde yeniden döndükçe tazelenir) bu "
                + "süre sonra silinir; çağrı satırı (özetiyle) kendi süresince kalır, ekranda 'gövde artık saklanmıyor' görünür."),
        info("alarm-feed-events", "alarm_feed_events", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Alarm akışının merkezi sisteme AÇIK bildirdiği olaylar (gönderilen anahtar + satırın kopyası: hedef, takım "
                + "adı / adresleri) — anahtar değişince, çözülünce, kapsamdan çıkınca ya da silinince eski olaya 'çözüldü' "
                + "göndermek için. AlarmFeedService saatte bir kendisi siler (teslim edilen kapanış: kapanışı ve ilk teslimi "
                + "pencere + 2 günden eski; hiç teslim edilemeyen: fark edilmesinden 7 gün; akış kapalıyken 30 günden eski "
                + "bütün satırlar)."),

        // ── Temizliğin kendi çalışma geçmişi (öz-referans) ─────────────────────────────────────
        age("retention-run-items", "retention_run_item", "created_at", "site.monitor.retention.run-history-retention-days",
                180, 30, false, DataClass.OPERATIONAL,
                "Gece temizliği çalışma detayı (tablo başına silinen satır). Ana kayıttan ÖNCE silinir."),
        age("retention-runs", "retention_run", "started_at", "site.monitor.retention.run-history-retention-days",
                180, 30, false, DataClass.OPERATIONAL,
                "Gece temizliği çalışma özeti — sağlık sinyali ve ekrandaki geçmiş buradan beslenir."),

        // ── Bilgi satırları: bu uygulama silmez, ama kapsanmış sayılır ─────────────────────────
        info("deployment-history", "deployment_history", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Sürüm & dağıtım geçmişi (K10, 2026-09-10): her pod açılışı bir satır (sürüm/commit/ortam/helm rev). "
                + "ASLA silinmez — 'hangi sürüm ne zaman devreye alındı' sorusunun tek kalıcı kaynağı; yalnız elle "
                + "girilen (MANUAL) satır admin tarafından silinebilir. Büyüme sınırlı (~günde birkaç satır)."),
        info("today-panel-snapshots", "today_panel_snapshots", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Sizin için — bugün paneli dünden bugüne görüntüsü (2026-09-23): saatte bir satır, kartların satır "
                + "KİMLİKLERİ (JSON). TodayPanelService her kayıtta 72 saatten eskileri siler → en fazla ~72 satır."),
        info("user-bulk-operations", "user_bulk_operations", Mode.BOUNDED, DataClass.PERSONAL,
                "Sistem geneli toplu pasife alma kayıtları (2026-10-02): çalıştırma başına TEK satır — yönetici, ölçüt, not, "
                + "pasife alınan kullanıcı kimlikleri. ASLA silinmez: 'kim, ne zaman, kimleri kapattı' sorusunun ve geri "
                + "almanın tek kaynağı (deployment_history ile aynı gerekçe). Büyüme sınırlı (yılda birkaç satır)."),
        info("system-maintenance-windows", "system_maintenance_windows", Mode.BOUNDED, DataClass.PERSONAL,
                "Sistem Bakım Modu pencereleri (2026-10-02): bakım başına TEK satır — plan/gerçek zamanlar, kim planladı/"
                + "başlattı/bitirdi, kapatılan oturum, engellenen giriş, susturulan bildirim sayıları. ASLA silinmez: bakım "
                + "geçmişinin ve denetimin tek kaynağı (user_bulk_operations ile aynı gerekçe). Büyüme sınırlı (yılda birkaç satır)."),
        age("system-maintenance-suppressions", "system_maintenance_suppressions", "first_at",
                "site.monitor.notification.retention-days", 365, 30, false, DataClass.OPERATIONAL,
                "Sistem bakımında susturulan alarm bildirimleri (2026-10-02): bakım × alarm başına TEK satır — bitişteki "
                + "bildirim telafisinin listesi ve kararı. Bildirim günlüğüyle (notification_logs) aynı süre: iz o günlükte, "
                + "bu tablo onun bakım özetidir. Kişisel veri yok (alarm kimliği + tetik + sayaç)."),
        info("page-usage-monthly", "page_usage_monthly", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Aylık ekran kullanımı özeti (Yıl Özeti, 2026-12-31): ay × sekme başına TEK satır — açılış günü, ping, tekil "
                + "kişi ve tekil takım SAYISI. Kullanıcı adı yok (kişisel veri değil); günlük tablonun 90 günlük saklaması "
                + "dolduktan sonra yıllık özetin tek kaynağıdır. Büyüme sınırlı (ayda ~90 satır), silinmez."),
        info("year-review-snapshots", "year_review_snapshots", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Yıl Özeti dondurulmuş sonucu (2026-12-31): yıl başına TEK satır — biten yılın kurum geneli sayıları (maskeli "
                + "kullanıcı adları, takım adları; tam ad / e-posta yok). Yeniden hesaplayan kişi sütunu yalnız genel yöneticinin "
                + "görünen adını ya da nötr 'Genel yönetici' etiketini tutar (sicil değil) ve yalnız genel yöneticilere gösterilir. "
                + "Geçmiş yılın ekranı ve e-postası bu kayıttan çizilir; yılda bir satır, silinmez."),
        info("year-review-texts", "year_review_texts", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Yıl Özeti metinleri (2026-12-31): yıl × dil başına bir satır — giriş, teşekkür, davet ve öne çıkanlar metni (genel "
                + "yöneticinin yazdığı serbest metin). Son güncelleyen sütunu genel yöneticinin görünen adını ya da nötr "
                + "'Genel yönetici' etiketini tutar (sicil değil) ve yalnız genel yöneticilere gösterilir. Yılda en çok iki satır "
                + "(TR + EN), silinmez."),
        info("executive-summary-reports", "executive_summary_reports", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Aylık yönetici özeti gönderim kaydı (2026-10-10): ay başına TEK satır — durum, alıcı sayısı, dilim sonucu ve "
                + "gönderilen özetin içeriği (sayılar, takım adları; kişisel veri yok). 'Tam bir kez' kapısıdır; yılda 12 satır, "
                + "silinmez (geçmiş ayın ekranı bu kayıttan çizilir)."),
        orphan("executive-summary-team-reports-orphan", "executive_summary_team_reports",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = executive_summary_team_reports.team_id)",
                DataClass.OPERATIONAL,
                "Takım yönetici özeti gönderim kaydı (2026-10-10): takım × ay başına TEK satır — durum, alıcı sayısı, dilim "
                + "sonucu ve gönderilen takım özetinin içeriği (sayılar, takım adı; kişisel veri yok). Zamanlanmış gönderim her "
                + "koşuda seçilebilir pencereden (24 ay) eski satırları siler; takım silinince yetim satır burada temizlenir."),
        orphan("executive-summary-notes-orphan", "executive_summary_notes",
                "team_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = executive_summary_notes.team_id)",
                DataClass.PERSONAL,
                "Aylık yönetici özeti ay notu (2026-12-10, R2): kapsam (kurum / takım) × ay başına TEK satır — notun metni ve "
                + "yazan kişinin adı. Zamanlanmış gönderim her koşuda seçilebilir pencereden (24 ay) eski notları siler; takım "
                + "silinince yetim takım notu burada temizlenir."),
        orphan("executive-summary-team-settings-orphan", "executive_summary_team_settings",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = executive_summary_team_settings.team_id)",
                DataClass.PERSONAL,
                "Takım yönetici özeti ayarı (2026-10-10): takım başına TEK satır — açık/kapalı, alıcı seçenekleri, seçilen "
                + "üyelerin kullanıcı kimlikleri ve ek e-posta adresleri. Takım silinince yetim satır burada temizlenir; aksi "
                + "hâlde takım sayısı kadar satır."),
        orphan("tech-error-channels-orphan", "tech_error_channels",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = tech_error_channels.team_id)", DataClass.PERSONAL,
                "Kanal teknik hata raporu kanalları (2026-10-13): takım başına birkaç satır — kanal adı, şablon ve onu "
                + "kaydedenin kullanıcı kimliği. Kanal ve raporlar ekip kararıyla silinir (ASLA otomatik değil); takımı "
                + "silinmiş kanal burada temizlenir, raporları ve görselleri sonraki yetim kurallarıyla gider."),
        orphan("tech-error-reports-orphan", "tech_error_reports",
                "channel_id NOT IN (SELECT id FROM tech_error_channels)", DataClass.CONTENT,
                "Kanal teknik hata raporları (2026-10-13): kanal × ay başına TEK satır — ekibin girdiği oranlar, adetler, "
                + "anomali açıklamaları ve gönderim sonucu. Üst yönetime giden belgenin kaydı olduğu için süreyle "
                + "silinmez (kanal başına yılda 12 satır); kanalı silinmiş rapor burada temizlenir."),
        orphan("tech-error-report-images-orphan", "tech_error_report_images",
                "report_id NOT IN (SELECT id FROM tech_error_reports)", DataClass.CONTENT,
                "Teknik hata raporu grafik görselleri (2026-10-13; BYTEA, ≤ 5 MB/satır, rapor başına ≤ 40 MB). Raporuyla "
                + "yaşar (rapor silme aynı işlemde siler); raporu silinmiş öksüz görsel burada temizlenir."),
        orphan("tech-error-report-events-orphan", "tech_error_report_events",
                "report_id NOT IN (SELECT id FROM tech_error_reports)", DataClass.PERSONAL,
                "Teknik hata raporu değişiklik geçmişi (2026-10-14): kim, ne zaman, hangi alanı neyden neye değiştirdi; "
                + "görsel, şablon uygulama ve gönderim olayları (değişikliği yapanın adı ve kullanıcı kimliği). Rapor başına "
                + "en çok 500 satır (eskiler her eklemede budanır); rapor silinince aynı işlemde silinir, öksüz satır burada "
                + "temizlenir."),
        orphan("tech-error-approval-tokens-orphan", "tech_error_approval_tokens",
                "report_id NOT IN (SELECT id FROM tech_error_reports)", DataClass.PERSONAL,
                "Teknik hata raporu PO onayı e-posta bağlantı belirteçleri (2026-10-17): onaylayıcı başına bir satır, yalnız "
                + "SHA-256 özeti ve kullanıcı kimliği; 14 gün geçerli, tek kullanımlık; yeni istek eskileri 'yerine geçti' "
                + "damgalar (eski bağlantı sebebini söyler), süresi de dolmuş yerine geçilmiş satırlar bir sonraki istekte "
                + "budanır. Rapor silinince aynı işlemde silinir; öksüz satır burada temizlenir."),
        orphan("tech-error-reminders-orphan", "tech_error_reminders",
                "channel_id NOT IN (SELECT id FROM tech_error_channels)", DataClass.OPERATIONAL,
                "Teknik hata raporu hatırlatma talepleri (2026-10-17): kanal × dönem × tür (dönem / onay / atlama sebebi) başına "
                + "TEK satır — son hatırlatma günü ve sayacı (iki pod aynı hatırlatmayı iki kez göndermesin; atlama sebebi günlüğe "
                + "bir kez yazılsın). Kişisel veri yok. Hatırlatma işi her koşuda 6 aydır güncellenmemiş satırları siler; kanal "
                + "silinince aynı işlemde silinir, öksüz satır burada temizlenir."),
        orphan("tech-error-template-versions-orphan", "tech_error_template_versions",
                "channel_id NOT IN (SELECT id FROM tech_error_channels)", DataClass.PERSONAL,
                "Kanal şablonu sürüm geçmişi (2026-10-14): her şablon kaydının tam kopyası (≤ 64 KB) ve kaydedenin adı / "
                + "kullanıcı kimliği. Kanal başına en çok 100 sürüm (eskiler budanır); kanal silinince aynı işlemde silinir, "
                + "öksüz satır burada temizlenir."),
        orphan("tech-error-channel-notes-orphan", "tech_error_channel_notes",
                "channel_id NOT IN (SELECT id FROM tech_error_channels)", DataClass.PERSONAL,
                "Kanal notu (2026-11-20): kanal başına TEK Markdown belgesi (≤ 60 000 karakter; \"bu kanalın verisini nereden / "
                + "nasıl alıyorum\") ve oluşturan / son kaydedenin adı ile kullanıcı kimliği. Ekip kararıyla yaşar (ASLA "
                + "otomatik silinmez); kanal silinince aynı işlemde silinir, öksüz satır burada temizlenir."),
        orphan("tech-error-channel-note-images-orphan", "tech_error_channel_note_images",
                "channel_id NOT IN (SELECT id FROM tech_error_channels)", DataClass.CONTENT,
                "Kanal notu görselleri (2026-11-20): kanalı silinmiş görseller. Kanal silinince aynı işlemde silinir; silme "
                + "başarısız olursa satır başına megabaytlarca öksüz kalan görsel burada temizlenir."),
        new RetentionPolicy("tech-error-channel-note-images-unlinked", "tech_error_channel_note_images",
                "link_changed_at", TimeKind.TIMESTAMP,
                "site.monitor.tech-error-report.note-image-unlinked-retention-days", 30, 7, false,
                "linked = FALSE AND {t}", Mode.AGE, false, DataClass.CONTENT,
                "Kanal notunda KULLANILMAYAN görseller: yüklenip nota hiç eklenmeyen ya da nottan çıkarılan görsel bağsız "
                + "kalır; süre, bağın düştüğü (ya da görselin yüklendiği) andan sayılır. Not kaydı bağı yeniden kurarsa "
                + "(ör. eski bir sürüm geri yüklenince) görsel silinmez. Kayıtlı notta kullanılan görsele ASLA dokunulmaz "
                + "(incident-images-draft ile aynı mantık). link_changed_at gerçek TIMESTAMP'tir → parametre CAST edilir."),
        orphan("tech-error-channel-note-versions-orphan", "tech_error_channel_note_versions",
                "channel_id NOT IN (SELECT id FROM tech_error_channels)", DataClass.PERSONAL,
                "Kanal notu sürüm geçmişi (2026-11-20): her not kaydının tam kopyası (≤ 60 000 karakter) ve kaydedenin adı. "
                + "Kanal başına en çok 20 sürüm (eskiler her kayıtta budanır); kanal silinince aynı işlemde silinir, öksüz "
                + "satır burada temizlenir."),
        orphan("tech-error-report-incidents-orphan", "tech_error_report_incidents",
                "report_id NOT IN (SELECT id FROM tech_error_reports)", DataClass.PERSONAL,
                "Teknik hata raporu anomali konusu ↔ olay kaydı canlı bağı (2026-11-20): rapor, bölüm, konu, olay kimliği, alan "
                + "parmak izleri, sabitlenmiş alanlar ve içe alanın adı. Konu silinince / şablondan çıkınca, rapor ya da kanal "
                + "silinince aynı işlemde silinir; eski bir pod'un bıraktığı öksüz satır burada temizlenir."),
        orphan("tech-error-review-notes-orphan", "tech_error_review_notes",
                "report_id NOT IN (SELECT id FROM tech_error_reports)", DataClass.PERSONAL,
                "Teknik hata raporu PO bölüm notları (UX paket B, 2026-12-25): bölüm / alan kimliği, not metni (≤ 1000 karakter), "
                + "yazanın ve çözüldü işaretleyenin adı. Rapor ya da kanal silinince aynı işlemde silinir; eski bir pod'un "
                + "bıraktığı öksüz satır burada temizlenir."),
        orphan("dbquery-alert-rows-orphan", "dbquery_alert_rows",
                "NOT EXISTS (SELECT 1 FROM alert_events e WHERE e.id = dbquery_alert_rows.alert_event_id) "
                + "OR NOT EXISTS (SELECT 1 FROM dbquery_monitors m WHERE m.id = dbquery_alert_rows.monitor_id)", DataClass.PERSONAL,
                "Alarm anı sorgu sonucu satırları (2026-10-31): alarmı (alert_events kendi politikasıyla) ya da izlemesi silinmiş "
                + "satır öksüz kalır ve burada temizlenir (alarm yorumları deseni)."),
        orphan("db-connection-profiles-orphan", "db_connection_profiles",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = db_connection_profiles.team_id)", DataClass.PERSONAL,
                "Takımın kayıtlı veritabanı bağlantıları (2026-10-31): sunucu / port / veritabanı / kullanıcı adı, ŞİFRELİ parola ve "
                + "ekleyen / güncelleyenin adı. Ekip kararıyla silinir (ASLA otomatik değil; kullanan izleme varken silinemez). Takım "
                + "silme, bağlantısı olan takımı reddeder (önce taşı); takımı yine de yok olmuş satır burada temizlenir."),
        orphan("heartbeat-events-orphan", "heartbeat_events",
                "NOT EXISTS (SELECT 1 FROM heartbeat_monitors m WHERE m.id = heartbeat_events.monitor_id)", DataClass.OPERATIONAL,
                "İzlemesi silinmiş nabız olayları (2026-11-26). İzleme silinirken aynı işlemde toplu silinir; silme başarısız "
                + "olursa ya da eski bir pod izlemeyi silerse öksüz kalan satır burada temizlenir."),
        orphan("heartbeat-rejections-orphan", "heartbeat_rejections",
                "NOT EXISTS (SELECT 1 FROM heartbeat_monitors m WHERE m.id = heartbeat_rejections.monitor_id)", DataClass.SECURITY_AUDIT,
                "İzlemesi silinmiş nabız reddi kayıtları (2026-12-25). İzleme silinirken aynı işlemde toplu silinir; silme "
                + "başarısız olursa ya da eski bir pod izlemeyi silerse öksüz kalan satır burada temizlenir."),
        orphan("dbquery-templates-orphan", "dbquery_templates",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = dbquery_templates.team_id)", DataClass.PERSONAL,
                "Takımın sorgu şablonları (2026-10-31): takım başına en çok 50 adlandırılmış sorgu + kural kümesi ve ekleyen / "
                + "güncelleyenin adı. Ekip kararıyla silinir (ASLA otomatik değil); takımı silinmiş satır burada temizlenir."),
        orphan("tech-error-team-templates-orphan", "tech_error_team_templates",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = tech_error_team_templates.team_id)", DataClass.PERSONAL,
                "Takımın teknik hata raporu şablon kütüphanesi (2026-10-18): takım başına en çok 20 adlandırılmış şablon "
                + "(≤ 64 KB), takım varsayılanı işareti ve ekleyen / güncelleyenin adı ve kullanıcı kimliği. Ekip kararıyla "
                + "silinir (ASLA otomatik değil); takımı silinmiş kütüphane satırı burada temizlenir (kanallarla aynı yol)."),
        age("oncall-weekly-notices", "oncall_weekly_notices", "created_at", "site.monitor.oncall.weekly-notice.retention-days",
                400, 90, false, DataClass.OPERATIONAL,
                "Haftalık nöbet bildirimi gönderim kaydı (2026-11-15): takım × hafta başına TEK satır — durum, neden kodu, e-posta "
                + "sonucu, push adedi (kişisel veri yok). 'Takım × hafta en çok bir kez' kapısıdır; pencere son sonucu buradan "
                + "gösterir. Yılda takım başına 52 satır; bir yıl + birkaç hafta (400 gün) yeter."),
        orphan("oncall-reminder-prefs-orphan", "oncall_reminder_prefs",
                "NOT EXISTS (SELECT 1 FROM app_users u WHERE u.id = oncall_reminder_prefs.user_id)", DataClass.PERSONAL,
                "Kişisel nöbet başlangıç hatırlatması tercihi (İ3 §12): kişi başına tek satır; kişi silinince yetim kalan satır "
                + "burada temizlenir (hatırlatma işi silinmiş kişiyi zaten atlar)."),
        info("oncall-start-reminders", "oncall_start_reminders", Mode.EXTERNAL, DataClass.PERSONAL,
                "Kişisel nöbet başlangıç hatırlatması talep satırları (İ3 §12): kişi × takım × nöbet başlangıcı başına tek satır "
                + "(çift gönderimi önler) — durum, e-posta / push sonucu. Hatırlatma işi 30 günden eski satırları saatte bir siler; "
                + "metin ya da adres tutmaz."),
        orphan("mydash-mail-subscriptions-orphan", "mydash_mail_subscriptions",
                "NOT EXISTS (SELECT 1 FROM app_users u WHERE u.id = mydash_mail_subscriptions.user_id)", DataClass.PERSONAL,
                "Kişisel Panom sabah e-posta özeti aboneliği (P-D, 2026-12-25): kişi başına tek satır (açık / kapalı, saat, pano, "
                + "kayıtlı görünüm adları). Gönderim işi silinmiş kişinin aboneliğini zaten kaldırır; kalan yetim satır burada "
                + "temizlenir."),
        info("mydash-mail-sends", "mydash_mail_sends", Mode.EXTERNAL, DataClass.PERSONAL,
                "Kişisel Panom sabah özeti gönderim talep satırları (P-D, 2026-12-25): kişi × İstanbul günü başına tek satır (çift "
                + "gönderimi önler) — durum ve e-posta sonucu. Gönderim işi 60 günden eski satırları siler; e-posta gövdesi ya da "
                + "adres tutmaz."),
        orphan("team-guides-orphan", "team_guides",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = team_guides.team_id)", DataClass.OPERATIONAL,
                "Takım × izleme ailesi çalışma kılavuzu (İ3 §13): takım silinince aynı anda silinir; silme hatası ya da eski bir "
                + "sürümün takım silmesi yetim satır bırakırsa burada temizlenir."),
        orphan("team-dashboards-orphan", "team_dashboards",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = team_dashboards.team_id)", DataClass.OPERATIONAL,
                "Takım panosu (Kişisel Panom, 2026-12-25): takım silinince onaydan sonra kendi işleminde silinir; silme hatası "
                + "ya da eski bir sürümün takım silmesi yetim satır bırakırsa burada temizlenir."),
        orphan("oncall-weekly-notices-orphan", "oncall_weekly_notices",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_weekly_notices.team_id)", DataClass.OPERATIONAL,
                "Haftalık nöbet bildirimi gönderim kaydı: takım silinince OnCallService aynı anda siler; silme hatası ya da "
                + "eski bir sürümün takım silmesi yetim satır bırakırsa burada temizlenir."),
        // ── Nöbet rutinleri (2026-11-26): tek ayar anahtarı, varsayılan 730 gün ──────────────────────────────────
        age("oncall-routine-days", "oncall_routine_days", "created_at", "site.monitor.oncall-routine.retention-days",
                730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini günleri (2026-11-26): takım × gün başına TEK satır — durum, sorumlunun ve tamamlayanın adı, "
                + "sayaçlar, günün notu. Takvim, istatistik ve devir özeti buradan okur; iki yıl yeter."),
        age("oncall-routine-items", "oncall_routine_items", "created_at", "site.monitor.oncall-routine.retention-days",
                730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini görev işaretleri: görev × dönem başına TEK satır — o anki başlık / açıklama / bağlantı kopyası, "
                + "durum, işaretleyenin adı, atlama nedeni, görev notu."),
        age("oncall-routine-events", "oncall_routine_events", "at", "site.monitor.oncall-routine.retention-days",
                730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini alan geçmişi (kim, ne zaman, ne yaptı): işaret, not, sorun, tamamlama, devralma olayları — "
                + "işlemi yapanın adı ve kısa ayrıntı (bağlantı adresi YOK)."),
        guarded("oncall-routine-problems", "oncall_routine_problems", "resolved_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, "{t} AND status = 'RESOLVED'", DataClass.PERSONAL,
                "Nöbet rutini sorunları: önem, not, çözüm notu, açan / çözenin adı. Yalnız ÇÖZÜLMÜŞ sorunlar çözülme "
                + "tarihine göre silinir; açık sorun asla yaşlanıp silinmez."),
        age("oncall-routine-handovers", "oncall_routine_handovers", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.PERSONAL,
                "Nöbet devirleri: dönem başına TEK satır — sonraki nöbetçiye not, devir özeti, onaylayanın adı."),
        age("oncall-routine-shift-notes", "oncall_routine_shift_notes", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini vardiya devir notları: gün × vardiya başına TEK satır — vardiyanın sorumlusunun sonraki "
                + "vardiyaya kısa notu ve yazanın adı."),
        age("oncall-routine-assignments", "oncall_routine_assignments", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.OPERATIONAL,
                "Nöbet rutini devralmaları: gün ya da dönem için sorumluyu değiştiren kayıtlar (yalnız rutin sorumlusu; "
                + "alarm nöbet çizelgesine dokunmaz)."),
        age("oncall-routine-notices", "oncall_routine_notices", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.OPERATIONAL,
                "Nöbet rutini bildirim kayıtları: tamamlama / hatırlatma / devir başına TEK satır — durum, neden kodu, "
                + "e-posta sonucu, push adedi. 'En çok bir kez' kapısıdır; kişisel veri yok."),
        info("oncall-routine-template-versions", "oncall_routine_template_versions", Mode.BOUNDED, DataClass.PERSONAL,
                "Nöbet rutini şablon sürümleri: takım başına en çok 200 sürüm (her kayıtta en eskiler silinir) ve kaydedenin "
                + "adı. Takım silinince birlikte silinir."),
        orphan("oncall-routine-teams-orphan", "oncall_routine_teams",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_teams.team_id)", DataClass.PERSONAL,
                "Nöbet rutini şablonu ve ayarları: takım silinince aynı anda silinir; silme hatası yetim satır bırakırsa "
                + "burada temizlenir."),
        orphan("oncall-routine-template-versions-orphan", "oncall_routine_template_versions",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_template_versions.team_id)", DataClass.PERSONAL,
                "Nöbet rutini şablon sürümleri: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-days-orphan", "oncall_routine_days",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_days.team_id)", DataClass.PERSONAL,
                "Nöbet rutini günleri: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-items-orphan", "oncall_routine_items",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_items.team_id)", DataClass.PERSONAL,
                "Nöbet rutini görev işaretleri: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-problems-orphan", "oncall_routine_problems",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_problems.team_id)", DataClass.PERSONAL,
                "Nöbet rutini sorunları: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-handovers-orphan", "oncall_routine_handovers",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_handovers.team_id)", DataClass.PERSONAL,
                "Nöbet devirleri: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-shift-notes-orphan", "oncall_routine_shift_notes",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_shift_notes.team_id)", DataClass.PERSONAL,
                "Nöbet rutini vardiya devir notları: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-assignments-orphan", "oncall_routine_assignments",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_assignments.team_id)", DataClass.OPERATIONAL,
                "Nöbet rutini devralmaları: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-events-orphan", "oncall_routine_events",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_events.team_id)", DataClass.PERSONAL,
                "Nöbet rutini alan geçmişi: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-notices-orphan", "oncall_routine_notices",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_notices.team_id)", DataClass.OPERATIONAL,
                "Nöbet rutini bildirim kayıtları: takımı silinmiş satır burada temizlenir."),
        // ── Nöbet rutini paket D (2026-12-11): aylık uyum raporu, denetim izi kaydı, rapor ayarı ─────────────────
        age("oncall-routine-monthly-reports", "oncall_routine_monthly_reports", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini aylık uyum raporu gönderim kayıtları: takım × ay başına TEK satır — durum, neden kodu, alıcı "
                + "kaynağı ve adresleri, e-posta sonucu, uyum oranı. 'En çok bir kez' kapısıdır."),
        orphan("oncall-routine-monthly-reports-orphan", "oncall_routine_monthly_reports",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_monthly_reports.team_id)", DataClass.OPERATIONAL,
                "Nöbet rutini aylık rapor kayıtları: takımı silinmiş satır burada temizlenir."),
        age("oncall-routine-audit-reports", "oncall_routine_audit_reports", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini denetim izi rapor kaydı: rapor no, takım, aralık, oluşturanın adı, veri ve dosya özeti (SHA-256). "
                + "PDF'in kendisi saklanmaz; kayıt silinince o rapor artık doğrulanamaz."),
        orphan("oncall-routine-report-settings-orphan", "oncall_routine_report_settings",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_report_settings.team_id)", DataClass.OPERATIONAL,
                "Nöbet rutini rapor ayarı (takım başına tek satır, aylık rapor açık / kapalı): takımı silinmiş satır burada "
                + "temizlenir."),
        // ── Hatırlatmalar (2026-12-11): takım + kişisel hatırlatmalar, listeler, alt görevler, görseller, bildirim kayıtları ──
        info("reminders", "reminders", Mode.BOUNDED, DataClass.PERSONAL,
                "Hatırlatmalar: takım başına en çok 500, kişi başına en çok 200 kayıt; kullanıcı siler. Başlık, notlar, bağlantı, "
                + "etiketler, sorumlu ve tamamlayanın adı. Takım silinince takım hatırlatmaları, kullanıcı silinince kişisel "
                + "hatırlatmaları birlikte silinir."),
        info("reminder-lists", "reminder_lists", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Hatırlatma listeleri: takım ya da kişi başına en çok 50 liste (ad + renk). Sahibi silinince birlikte silinir."),
        info("reminder-completions", "reminder_completions", Mode.BOUNDED, DataClass.PERSONAL,
                "Hatırlatma tamamlama geçmişi: hatırlatma başına en yeni 50 kayıt (hedef tarih, tamamlayanın adı, not)."),
        orphan("reminders-orphan", "reminders",
                "(owner_type = 'TEAM' AND NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = reminders.team_id)) "
                + "OR (owner_type = 'USER' AND NOT EXISTS (SELECT 1 FROM app_users u WHERE u.id = reminders.owner_user_id))",
                DataClass.PERSONAL,
                "Hatırlatmalar: takımı ya da sahibi silinmiş satır (silme hatası yetim bıraktıysa) burada temizlenir."),
        orphan("reminder-lists-orphan", "reminder_lists",
                "(owner_type = 'TEAM' AND NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = reminder_lists.team_id)) "
                + "OR (owner_type = 'USER' AND NOT EXISTS (SELECT 1 FROM app_users u WHERE u.id = reminder_lists.owner_user_id))",
                DataClass.OPERATIONAL, "Hatırlatma listeleri: sahibi silinmiş satır burada temizlenir."),
        orphan("reminder-subtasks-orphan", "reminder_subtasks",
                "NOT EXISTS (SELECT 1 FROM reminders r WHERE r.id = reminder_subtasks.reminder_id)", DataClass.PERSONAL,
                "Hatırlatma alt görevleri: hatırlatması silinmiş satır burada temizlenir."),
        orphan("reminder-images-orphan", "reminder_images",
                "NOT EXISTS (SELECT 1 FROM reminders r WHERE r.id = reminder_images.reminder_id)", DataClass.CONTENT,
                "Hatırlatma görselleri: hatırlatması silinmiş görsel burada temizlenir."),
        orphan("reminder-completions-orphan", "reminder_completions",
                "NOT EXISTS (SELECT 1 FROM reminders r WHERE r.id = reminder_completions.reminder_id)", DataClass.PERSONAL,
                "Hatırlatma tamamlama geçmişi: hatırlatması silinmiş satır burada temizlenir."),
        guarded("reminder-notices", "reminder_notices", "created_at",
                "site.monitor.reminders.notice-retention-days", 180, 30, "{t} AND status <> 'SENDING'", DataClass.OPERATIONAL,
                "Hatırlatma bildirim kayıtları: hatırlatma × tür × an başına TEK satır — durum, e-posta sonucu, push adedi. "
                + "'En çok bir kez' kapısıdır; kişisel veri yok. Gönderimdeki satır silinmez."),
        orphan("reminder-notices-orphan", "reminder_notices",
                "NOT EXISTS (SELECT 1 FROM reminders r WHERE r.id = reminder_notices.reminder_id)", DataClass.OPERATIONAL,
                "Hatırlatma bildirim kayıtları: hatırlatması silinmiş satır burada temizlenir."),
        orphan("oncall-routine-problem-images-orphan", "oncall_routine_problem_images",
                "problem_id NOT IN (SELECT p.id FROM oncall_routine_problems p)", DataClass.PERSONAL,
                "Nöbet rutini sorun görselleri (ekran görüntüleri): sorunu silinmiş ya da yaşlanıp silinmiş görsel burada "
                + "temizlenir."),
        orphan("oncall-routine-item-images-orphan", "oncall_routine_item_images",
                "item_id NOT IN (SELECT i.id FROM oncall_routine_items i)", DataClass.PERSONAL,
                "Nöbet rutini görev kanıt görselleri (2026-12-11): görev satırı silinmiş ya da yaşlanıp silinmiş görsel burada "
                + "temizlenir."),
        // ── Nöbet rutini "Kişiye bildir" (2026-12-02) ────────────────────────────────────────────────────────────
        age("oncall-routine-shares", "oncall_routine_shares", "created_at", "site.monitor.oncall-routine.retention-days",
                730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini 'kişiye bildir' gönderimleri: elle bildirim / atama / çözüldü / yanıt başına TEK satır — "
                + "kaynağın başlık / önem / not kopyası, gönderenin adı ve mesajı."),
        age("oncall-routine-share-recipients", "oncall_routine_share_recipients", "created_at",
                "site.monitor.oncall-routine.retention-days", 730, 90, false, DataClass.PERSONAL,
                "Nöbet rutini 'kişiye bildir' alıcıları: kişi başına TEK satır — alıcının adı, kanal sonuçları (e-posta / "
                + "push), görüldü ve hatırlatma zamanı. 'En çok bir kez' kapısıdır."),
        orphan("oncall-routine-shares-orphan", "oncall_routine_shares",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = oncall_routine_shares.team_id)", DataClass.PERSONAL,
                "Nöbet rutini 'kişiye bildir' gönderimleri: takımı silinmiş satır burada temizlenir."),
        orphan("oncall-routine-share-recipients-orphan", "oncall_routine_share_recipients",
                "share_id NOT IN (SELECT s.id FROM oncall_routine_shares s)", DataClass.PERSONAL,
                "Nöbet rutini 'kişiye bildir' alıcıları: gönderimi silinmiş ya da yaşlanıp silinmiş satır burada temizlenir."),
        orphan("oncall-routine-problem-comments-orphan", "oncall_routine_problem_comments",
                "problem_id NOT IN (SELECT p.id FROM oncall_routine_problems p)", DataClass.PERSONAL,
                "Nöbet rutini sorun yanıtları (düz metin, yazanın adı): sorunu silinmiş ya da yaşlanıp silinmiş yanıt burada "
                + "temizlenir; açık sorunun yanıtı yaşlanıp silinmez."),
        orphan("alert-forwards-orphan", "alert_forwards",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = alert_forwards.owner_team_id) "
                + "OR NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = alert_forwards.recipient_team_id)", DataClass.PERSONAL,
                "Alarm iletimleri (2026-11-05): takımın alarmlarını başka takıma ya da o takımın seçilen üyelerine ileten "
                + "kayıtlar — takım başına en çok 100 satır; kapsam, alıcı takım, seçilen üyelerin kullanıcı kimlikleri, not ve "
                + "ekleyen / güncelleyenin kullanıcı adı. Takımı yönetenin kararıyla silinir (ASLA otomatik değil); takım silme ve "
                + "taşıma aynı işlemde siler / taşır, kullanıcı silme üye listesinden çıkarır. Sahibi ya da alıcısı olan takımı "
                + "yok olmuş satır burada temizlenir."),
        // ── Kişi yaşam döngüsü (Y2, 2026-12-03) ─────────────────────────────────────────────────────────────────
        info("ad-account-sync-runs", "ad_account_sync_runs", Mode.BOUNDED, DataClass.PERSONAL,
                "Gecelik AD hesap eşitlemesi turları: tur başına TEK satır — durum, sayılar, pasife alınan hesapların kullanıcı "
                + "adı ve nedeni, alan farkı (yalnız alan ADLARI, değer yok). Her turda en yeni 90 tur dışındaki satırlar "
                + "silinir → en fazla ~90 satır."),
        orphan("recipient-test-stamps-orphan", "recipient_test_stamps",
                "(kind = 'GROUP' AND NOT EXISTS (SELECT 1 FROM notification_groups g WHERE g.id = recipient_test_stamps.target_id)) "
                + "OR (kind = 'TEAM' AND NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = recipient_test_stamps.target_id))",
                DataClass.OPERATIONAL,
                "Bildirim grubu / takım adresi test postası damgaları: hedef başına TEK satır (son test ve son başarılı test "
                + "zamanı, deneyenin adı, sınıf sayıları). Grubu ya da takımı silinmiş satır burada temizlenir."),
        info("schema-table-registry", "schema_table_registry", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Tablo kayıt defteri (SQL Playground, 2026-09-11): tablo başına TEK satır — ilk görülme anı ve son veri "
                + "değişimi. Tablo sayısı kadar satır; asla silinmez (silinirse 'oluşturma' bilgisi kaybolur)."),
        info("data-quality-daily", "data_quality_daily", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Takım veri kalitesi puanının günlük görüntüsü (2026-10-10): gün × kova (takım / kurum / sahipsiz) başına TEK "
                + "satır — puan, bulgu ve incelenen öğe sayısı (30 günlük eğilim çizgisi). DataQualitySnapshotJob her yazımda "
                + "120 günden eski satırları siler → en fazla ~120 × (takım sayısı + 2) satır. Kişisel veri yok."),
        info("cert-health-daily", "cert_health_daily", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Sertifika sağlığının günlük görüntüsü (2026-11-13, İstatistikler 90 günlük serisi): gün × kova (takım / kurum) "
                + "başına TEK satır — toplam, değerlendirilen, temiz, 30 / 7 gün altı, dolmuş ve hatalı sertifika sayısı. "
                + "CertHealthSnapshotJob her yazımda 120 günden eski satırları siler → en fazla ~120 × (takım sayısı + 1) satır. "
                + "Kişisel veri yok."),
        info("pqc-daily", "pqc_daily", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Kuantum geçişi hazırlığının günlük görüntüsü (2026-12-11, eğilim / burn-down): gün × kova (SY takımı / "
                + "takımsız / kurum) başına TEK satır — kritik, risk, kısmen, hazır, bilinmiyor ve uygulanmaz sertifika "
                + "sayısı. PqcSnapshotJob her yazımda 400 günden eski satırları siler → en fazla ~400 × (takım sayısı + 2) "
                + "satır. Kişisel veri yok."),
        info("pqc-bulk-scans", "pqc_bulk_scans", Mode.EXTERNAL, DataClass.PERSONAL,
                "Kuantum geçişi toplu taraması (2026-12-11, paket B): kişi başına başlattığı tarama satırı — sahibin adı, "
                + "hedef ana bilgisayar listesi, sayılar, durum. KİŞİSEL (yalnız başlatan görür). PqcBulkScanService her "
                + "taramada 30 günden eski bitmiş taramaları sonuçlarıyla siler (çağrı başına ≤ 200)."),
        orphan("pqc-bulk-results-orphan", "pqc_bulk_results",
                "NOT EXISTS (SELECT 1 FROM pqc_bulk_scans s WHERE s.id = pqc_bulk_results.scan_id)",
                DataClass.OPERATIONAL,
                "Toplu tarama sonuç satırları: taraması silinmiş satır (budama yarıda kaldıysa) burada temizlenir."),
        orphan("pqc-watch-hosts-orphan", "pqc_watch_hosts",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = pqc_watch_hosts.team_id)",
                DataClass.OPERATIONAL,
                "Tedarikçi izleme listesi (2026-12-11, paket B): takımı silinmiş ana bilgisayar satırı burada temizlenir."),
        orphan("pqc-watch-daily-orphan", "pqc_watch_daily",
                "NOT EXISTS (SELECT 1 FROM pqc_watch_hosts h WHERE h.id = pqc_watch_daily.host_id)",
                DataClass.OPERATIONAL,
                "Tedarikçi günlük ölçümleri: ana bilgisayarı silinmiş satır burada temizlenir. Yaşlı satırları (400 günden eski) "
                + "PqcWatchScanJob her turda siler (≤ 2000)."),
        orphan("pqc-vendor-requests-orphan", "pqc_vendor_requests",
                "NOT EXISTS (SELECT 1 FROM certificate_inventory i WHERE i.id = pqc_vendor_requests.inventory_id)",
                DataClass.OPERATIONAL,
                "Kuantum tedarikçi takibi (2026-12-12, paket G2): envanter kaydı silinmiş talep satırı. Kalıcı silme satırı aynı "
                + "işlemde siler; bu kural yalnız yarıda kalan / eski sürüm silmelerinin yedeği."),
        orphan("pqc-exceptions-orphan", "pqc_exceptions",
                "NOT EXISTS (SELECT 1 FROM certificate_inventory i WHERE i.id = pqc_exceptions.inventory_id)",
                DataClass.OPERATIONAL,
                "Kuantum risk istisnaları (2026-12-24, paket K-D): envanter kaydı silinmiş istisna satırı. Kalıcı silme ve takım "
                + "silme satırı aynı işlemde siler; bu kural yalnız yarıda kalan / eski sürüm silmelerinin yedeği."),
        info("spring-session", "spring_session", Mode.EXTERNAL, DataClass.PERSONAL,
                "Spring Session JDBC deposu — Spring'in kendi dakikalık cleanup job'ı süresi dolan oturumları siler "
                + "(spring.session.timeout=24h). Bu uygulama dokunmaz."),
        info("spring-session-attributes", "spring_session_attributes", Mode.EXTERNAL, DataClass.PERSONAL,
                "Oturum öznitelikleri — ebeveyn spring_session satırıyla FK CASCADE silinir."),
        info("remember-me-tokens", "remember_me_tokens", Mode.EXTERNAL, DataClass.PERSONAL,
                "RememberMeService saatlik olarak süresi dolmuş token'ları siler (site.monitor.remember.cleanup-interval-ms)."),
        info("login-unknown-lockouts", "login_unknown_lockouts", Mode.EXTERNAL, DataClass.PERSONAL,
                "Bilinmeyen kullanıcı adının ilerleyici giriş kilidi (2026-10-09): ad başına TEK satır — kanonik ad, kademe, "
                + "kilit bitişi, son kilit anı (parola / IP yok). Satır yalnız kaba kuvvet eşiğinde doğar. UnknownUserLockoutService "
                + "saatlik siler: son yazımı site.monitor.lockout.unknown-retention-days'ten (365 gün — denetim kaydıyla aynı; "
                + "mevcut hesabın kademesi kendiliğinden sıfırlanmadığından uzun) eski satırlar ve "
                + "site.monitor.lockout.unknown-max-rows (50.000) üstündeki en eskiler."),
        info("rate-limit-counters", "rate_limit_counters", Mode.EXTERNAL, DataClass.PERSONAL,
                "Pod'lar arası ortak oran sınırı sayacı (2026-10-23, çok pod Sürüm 2a): anahtar başına TEK satır — kapsam + değer "
                + "(giriş ucunda istemci IP'si: login-ip:<ip>), sabit pencere başlangıcı, deneme sayısı, blok bitişi. Satır "
                + "expires_at'ten (pencere ve bloğun büyüğü, girişte 60 sn) sonra hiçbir kararı etkilemez; "
                + "RateLimitCounterService saatlik siler (her pod, idempotent). Başarılı oturum o IP'nin satırını hemen siler."),
        // ── TLS yapılandırma notu (2026-10-10) ──────────────────────────────────────────────────
        age("tls-grade-changes", "tls_grade_changes", "changed_at", "site.monitor.series.certificate.retention-days",
                180, 30, false, DataClass.OPERATIONAL,
                "TLS notu değişim günlüğü (önceki → yeni not, neden kodları, alan adı, takım kimliği; kişi verisi yok). "
                + "Sertifika kontrol serisinden türer → aynı pencere (aynı ayar anahtarı). Satır yalnız not DEĞİŞİNCE doğar."),
        // ── Ara sertifika bitiş bildirimi (2026-12-03, S1 madde 12) ─────────────────────────────────
        age("cert-intermediate-notices", "cert_intermediate_notices", "not_after", "site.monitor.cert.intermediate-notice.retention-days",
                30, 7, false, DataClass.OPERATIONAL,
                "Ara sertifika bitiş bildirimi talepleri (alan adı, ara sertifika seri no, takım kimlikleri, gönderim durumu, "
                + "deneme sayısı; kişi verisi yok). Satır, (alan, seri) başına bildirimin bir kez gitmesini sağlar; bu yüzden "
                + "yaşı oluşturma anından DEĞİL ara sertifikanın bitişinden (not_after) sayılır: ara sertifika dolmadan satır "
                + "silinmez, yoksa aynı ara sertifika için ikinci bildirim giderdi. Bitişten bu kadar gün sonra silinir."),
        // ── Kuantum geçişi bildirimleri (2026-12-12, paket E) ───────────────────────────────────────
        age("pqc-level-changes", "pqc_level_changes", "changed_at", "site.monitor.series.certificate.retention-days",
                180, 30, false, DataClass.OPERATIONAL,
                "Kuantum hazırlık seviyesi değişim günlüğü (alan adı, önceki → yeni seviye, takım kimlikleri, bildirim "
                + "durumu; kişi verisi yok). Satır yalnız karara bağlanmış seviye DEĞİŞİNCE doğar; sertifika kontrol serisiyle "
                + "aynı pencere (aynı ayar anahtarı)."),
        orphan("pqc-level-status-orphan", "pqc_level_status",
                "NOT EXISTS (SELECT 1 FROM certificate_inventory i WHERE i.domain = pqc_level_status.domain)",
                DataClass.OPERATIONAL,
                "Alan adı başına son bilinen kuantum hazırlık seviyesi (gerileme bildiriminin tabanı). Bildirim turu listede "
                + "olmayan alan adını zaten budar; envanterden silinen alan adının kalan satırı burada temizlenir."),
        info("pqc-countdown-notices", "pqc_countdown_notices", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Kuantum geçişi geri sayım bildirimi talepleri: takım × eşik (gün) başına TEK satır (gönderim durumu, kalan "
                + "gün, kritik sertifika sayısı; kişi verisi yok) — en fazla takım sayısı × eşik sayısı satır. Satır, eşiğin "
                + "takıma bir kez gitmesini sağlar; silinmez (silinirse aynı eşik yeniden gönderilirdi)."),
        orphan("pqc-countdown-notices-orphan", "pqc_countdown_notices",
                "team_id <> 0 AND NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = pqc_countdown_notices.team_id)",
                DataClass.OPERATIONAL,
                "Silinen takımın geri sayım bildirimi satırları burada temizlenir (takımsız iz satırları, team_id = 0, kalır)."),
        info("pqc-target-countdown-notices", "pqc_target_countdown_notices", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Kuantum geçişi İÇ HEDEF geri sayım bildirimi talepleri (2026-12-31, K-D): takım × hedef tarihi × eşik (gün) "
                + "başına TEK satır (gönderim durumu, kalan gün, kritik sertifika sayısı; kişi verisi yok). Chrome kural günü "
                + "geri sayımından ayrıdır; hedef tarihi değişince yeni hedefin eşikleri yeniden gönderilir. Satır sayısı takım × "
                + "eşik × yapılan hedef değişikliği ile sınırlıdır; silinmez (silinirse aynı hedefin eşiği yeniden gönderilirdi)."),
        orphan("pqc-target-countdown-notices-orphan", "pqc_target_countdown_notices",
                "team_id <> 0 AND NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = pqc_target_countdown_notices.team_id)",
                DataClass.OPERATIONAL,
                "Silinen takımın iç hedef geri sayım satırları burada temizlenir (takımsız iz satırları, team_id = 0, kalır)."),
        info("pqc-weekly-settings", "pqc_weekly_settings", Mode.BOUNDED, DataClass.OPERATIONAL,
                "Kuantum geçişi haftalık takım özeti ayarı: takım başına TEK satır (açık / kapalı, kanallar, gün, saat, son "
                + "değiştirenin görünen adı) — en fazla takım sayısı kadar satır."),
        orphan("pqc-weekly-settings-orphan", "pqc_weekly_settings",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = pqc_weekly_settings.team_id)",
                DataClass.OPERATIONAL,
                "Silinen takımın haftalık kuantum özeti ayarı burada temizlenir."),
        info("pqc-weekly-notices", "pqc_weekly_notices", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Kuantum geçişi haftalık takım özeti gönderim kayıtları: takım × hafta başına TEK satır (durum, sebep kodu; "
                + "kişi verisi yok). Gönderim işi 400 günden eski satırları her turda kendisi siler."),
        orphan("pqc-weekly-notices-orphan", "pqc_weekly_notices",
                "NOT EXISTS (SELECT 1 FROM teams t WHERE t.id = pqc_weekly_notices.team_id)",
                DataClass.OPERATIONAL,
                "Silinen takımın haftalık kuantum özeti gönderim kayıtları burada temizlenir."),
        orphan("tls-grade-status-orphan", "tls_grade_status",
                "NOT EXISTS (SELECT 1 FROM certificate_inventory i WHERE i.id = tls_grade_status.inventory_id)",
                DataClass.OPERATIONAL,
                "Envanter kaydı başına son bilinen TLS notu (düşüş göstergesinin karşılaştırma tabanı). Kayıt silinince "
                + "yetim kalır ve burada temizlenir; aksi hâlde envanter kadar satır, birikmez."),
        orphan("tls-profiles-orphan", "tls_profiles",
                "NOT EXISTS (SELECT 1 FROM certificate_inventory i WHERE i.domain = tls_profiles.domain)",
                DataClass.OPERATIONAL,
                "Alan adı başına TLS profili (kabul edilen protokol sürümleri, OCSP stapling desteği, zayıf takım kabulü — günlük "
                + "yoklama). Envanterden silinen alan adının satırı burada temizlenir; aksi hâlde alan adı kadar satır."),
        info("password-history", "password_history", Mode.EXTERNAL, DataClass.PERSONAL,
                "UserService her şifre değişiminde kullanıcı başına son N kayda kırpar → kullanıcı başına sınırlı."),
        info("monitor-check-schedule", "monitor_check_schedule", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Küme geneli izleme vadesi ve süpürme turu kaydı (2026-10-09): izleme başına TEK satır (sıradaki vade, son "
                + "sahiplenen pod) + birkaç 'round:' satırı. Zaman serisi değil, birikmez; silinen izlemelerin satırlarını "
                + "SchedulerService gece temizliği canlı izleme kümesiyle budar (tur satırları kalır). Kişisel veri yok."),
        // ── Kalıcı değerlendirme durumu (2026-10-23, çok pod Sürüm 3-1, paket A1) ─────────────────────────────────────
        info("monitor-eval-state", "monitor_eval_state", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Alarm anahtarı (tür × alan adı) başına kurtarma durumu — tarama liderinin belleğinin aynası (ardışık sağlıklı "
                + "sayısı, son sayım, etkin kurtarma zinciri; 3-1'de karara girmez). İzleme × alarm türü kadar satır, "
                + "zaman serisi değil. EvalStateRecorder günde bir siler: 7 günden eski satırlardan sayaçsız ve zincirsiz "
                + "olanlar ile daha eski bir kuşağın (önceki liderin) olanlar, sayıdan bağımsız. Kişisel veri yok."),
        info("monitor-last-status", "monitor_last_status", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "İzleme kalemi başına son gözlenen sonuç (UP/DOWN, ağ sınıfı, sahiplik kimlikleri; ham hata metni YOK) — "
                + "tarama liderinin kardeş / pencere belleğinin aynası. İzleme × alarm türü kadar satır, durum değişince ya "
                + "da en çok 120 sn'de bir güncellenir; bellek bir kalemin DOWN gözlemini budayınca (izleme duraklatıldı / "
                + "silindi, 26 sa'lik TTL) satırı da silinir. EvalStateRecorder günde bir siler: son gözlemi 7 günden eski "
                + "kalemler. Kişisel veri yok."),
        info("monitor-eval-type-state", "monitor_eval_type_state", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Alarm türü başına bayraklar (ağ kesintisi bastırması, ilk zamanlanmış tur, tur aralığı) + kuşak / yazan "
                + "nabzı satırı ('*'). Alarm türü kadar satır (≤ 31), güncellenir, birikmez. EvalStateRecorder günde bir "
                + "siler: daha eski bir kuşağın 7 günden eski satırları (artık taranmayan türler); '*' satırı asla. Kişisel "
                + "veri yok."),
        info("monitor-confirmations", "monitor_confirmations", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Süren teyit zincirleri (tarama liderinin belleğinin aynası; deneme sayısı, bağlam JSON'u ≤ 16 KB). Zincir "
                + "bitince satır silinir; önceki kuşakların zincirleri her yeni kuşakta ABANDONED işaretlenir. "
                + "EvalStateRecorder günde bir siler: ABANDONED ya da 1 saattir güncellenmeyen satırlar. İzleme sayısıyla "
                + "sınırlı, kişisel veri yok."),
        // ── Dağıtık kontroller (2026-10-29, çok pod Sürüm 3-3, paket A) ─────────────────────────────────────────────
        info("monitor-check-jobs", "monitor_check_jobs", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Dağıtık izleme kontrolü kuyruğu (ana anahtar site.monitor.checks.distributed.enabled açıkken): kontrol işi "
                + "başına satır — tür, izleme kimliği, durum (bekliyor / sahiplenildi / bitti), kira, sonuç JSON'u. İzleme "
                + "başına en çok bir açık iş; tarama lideri biten sonucu değerlendirirken satırı SİLER, 10 dakikadan eski "
                + "biten sonuç değerlendirilmeden silinir, iki kez sahiplenilip bitmeyen iş biçilir. Kuyruk izleme sayısı + "
                + "birkaç saniyelik birikimle sınırlı, birikmez. Ana anahtar kapalıyken boş. Kişisel veri yok."),
        info("monitor-check-workers", "monitor_check_workers", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Dağıtık kontrol işçileri: pod örneği başına TEK satır (yetenekler, yuva, sayaçlar, son nabız), anahtar "
                + "açıkken 10 sn'de bir güncellenir. Tarama lideri saatte bir, nabzı 1 günden eski satırları siler (biten "
                + "pod'lar). Pod sayısıyla sınırlı, kişisel veri yok."),
        // ── Parçalı sertifika taraması (2026-10-29, çok pod Sürüm 3-4, paket A) ───────────────────────────────────────
        info("cert-sweep-runs", "cert_sweep_runs", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Parçalı sertifika taraması koşuları (site.monitor.checks.cert-chunks.enabled açıkken): parçalı tur başına "
                + "TEK satır — tür, koordinatör pod, durum (sürüyor / karar / bitti / düştü / bırakıldı), alan adı ve parça "
                + "sayısı, pod başına parça payı. Her parçalı tur başında 7 günden eski kapalı koşular silinir (en çok 1000). "
                + "Saatlik turla günde ≈ 24–300 satır, birikmez. Anahtar kapalıyken boş. Kişisel veri yok."),
        info("cert-sweep-chunks", "cert_sweep_chunks", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Parçalı sertifika taramasının parçaları: koşu başına ≤ 500 satır (20 alan adı), sahiplenen pod, kira ve "
                + "ölçüm sonucu JSON'u (koordinatör okuyup kaydeder; API'den dönmez, günlüğe yazılmaz). Koşu kapanınca "
                + "koordinatör parçalarını SİLER; ölen koordinatörün parçalarını bir sonraki parçalı tur siler. Tablo en "
                + "çok bir koşunun parçalarını tutar, birikmez. Anahtar kapalıyken boş. Kişisel veri yok."),
        // ── Dinamik taban çizgisi (2026-11-12) ───────────────────────────────────────────────────────────────────────
        info("monitor-baseline-samples", "monitor_baseline_samples", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Dinamik yanıt-süresi taban çizgisi örnekleri (yalnız taban çizgisi AÇIK izlemeler): zamanlanmış kontrol "
                + "başına bir satır — tür, izleme kimliği, yanıt süresi (ms) ve bu değerin öğrenilen bantı ihlal edip "
                + "etmediği. Değerlendirici bantı bu tablodan okur; elle / teyit / kurtarma kontrolleri yazmaz. İzleme "
                + "başına en yeni 1500 satır tutulur (gerisi budanır), hedef değişince / taban çizgisi kapatılınca o "
                + "izlemenin satırları silinir. Hiçbir izleme açmadıkça boş. Kişisel veri yok."),
        // ── Gürültü ve ulaşma (2026-12-03, İ2) ───────────────────────────────────────────────────────────────────────
        info("alert-flap-digests", "alert_flap_digests", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Titreşim freni saatlik özet postası sahiplenmesi (takım × saat başına TEK satır: durum, alarm sayısı). "
                + "Özet bir kez gitsin diye yazılır; FlapDigestJob her turda 90 günden eski satırları siler. Fren kapalıyken "
                + "boş. Kişisel veri yok."),
        info("alert-unreached-notices", "alert_unreached_notices", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Kimseye ulaşmayan alarm güvenlik ağı (alarm başına TEK satır: teslim edildi işareti ya da bildirim durumu, "
                + "alıcı kümesi türü). 'Alarm başına bir kez' kapısıdır; UnreachedAlertNet her turda 90 günden eski satırları "
                + "siler (aday penceresi 48 saat). Ağ kapalıyken boş. Kişisel veri yok."),
        info("maintenance-end-checks", "maintenance_end_checks", Mode.EXTERNAL, DataClass.OPERATIONAL,
                "Bakım sonu doğrulaması (pencere × bitiş anı başına TEK satır: durum, sağlıklı / sorunlu / denetlenemeyen "
                + "sayıları). Özet postası bir kez gitsin ve bakım listesi son sonucu göstersin diye yazılır; "
                + "MaintenanceEndVerifier her turda bitişi 90 günden eski satırları siler. Kişisel veri yok."),
        info("monitor-pause-plans", "monitor_pause_plans", Mode.EXTERNAL, DataClass.PERSONAL,
                "Süreli duraklatma planları (izleme başına TEK satır: devam anı, neden, duraklatanın adı). Otomatik devam "
                + "işi izlemeyi açınca satırı siler; izleme herhangi bir yoldan elle sürdürülünce plan hemen silinir; silinmiş "
                + "ya da yeniden açılmış izlemenin bekleyen ya da başarısız planını saatlik temizlik siler; kullanıcı planı "
                + "kaldırabilir. Vade en çok 90 gün sonrası olduğu için satır birikmez.")
    );

    /** Yalnız gerçekten satır silen kurallar (çalıştırma sırasında). */
    public static List<RetentionPolicy> executable() {
        return ALL.stream().filter(RetentionPolicy::deletes).toList();
    }

    /** Ekranda düzenlenebilir kurallar. */
    public static List<RetentionPolicy> configurable() {
        return ALL.stream().filter(RetentionPolicy::configurable).toList();
    }

    public static Optional<RetentionPolicy> byId(String id) {
        return ALL.stream().filter(p -> p.id().equals(id)).findFirst();
    }

    /** Bir tablonun tüm kuralları (incident_images'ın üç kuralı vardır). */
    public static List<RetentionPolicy> byTable(String table) {
        return ALL.stream().filter(p -> p.table().equalsIgnoreCase(table)).toList();
    }

    /** Katalogda adı geçen tüm tablolar — bekçi testi ve DbGrowthMetrics bunu kullanır. */
    public static List<String> tables() {
        return ALL.stream().map(RetentionPolicy::table).distinct().sorted().toList();
    }

    /** Ayar anahtarı → varsayılan gün (AppSettingsCatalog ile senkron olmalı; test kilitler). */
    public static Map<String, Integer> settingDefaults() {
        return configurable().stream()
                .collect(Collectors.toMap(RetentionPolicy::settingKey, RetentionPolicy::defaultDays, (a, b) -> a));
    }

    /**
     * Kontrol Geçmişi ekranındaki "kind" → saklama politikası eşlemesi. Eskiden
     * {@code MonitoringController.historyRetentionDays} bu süreleri elle sabitliyor ve yorumunda
     * "cleanup ile elle senkron tutuluyor" diyordu — artık aynı kaynaktan okunur.
     */
    public static String policyIdForHistoryKind(String kind) {
        return switch (kind == null ? "" : kind) {
            case "ping"      -> "series-ping";
            case "port"      -> "series-port";
            case "keyword"   -> "series-keyword";
            case "http"      -> "series-http";
            case "page"      -> "page-checks";
            case "pagespeed" -> "pagespeed-checks";
            case "dbquery"   -> "dbquery-checks";
            case "heartbeat" -> "heartbeat-events";
            case "scripted"  -> "series-scripted";
            case "dns"       -> "series-dns";
            case "domain"    -> "series-domain";
            case "uptime"    -> "series-uptime";
            case "ssl", "certificate" -> "series-certificate";
            default -> null;
        };
    }
}
