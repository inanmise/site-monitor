# Prod Dağıtım Kontrol Listesi — Site Monitor

> Hedef kitle: prod'a `helm upgrade` yapan operatör. Bu dosya prod için **tek geçerli** dağıtım
> komutunu ve öncesi / sırası / sonrası / geri alma adımlarını tanımlar. README, `environments/master.yaml`
> başlığı ve GitHub Release notu buraya yönlendirir. Olay anı prosedürleri: [`RUNBOOK.md`](RUNBOOK.md).
>
> Kaynak: prod kapısı 2026-09-25 bulguları (P3-1 dağıtım komutları, P3-2 secret key, P3-3 bellek,
> P10-1 CHANGELOG) ve 2026-09-26 kullanıcı kararları (3Gi bellek, bilinçli DEBUG log seviyesi).

## Sabitler — önce bunları doğru bulun

Hiçbirini tahmin etmeyin; hepsi canlı kümeden okunur.

```bash
helm list -A | grep -i monitor               # gerçek release adı + namespace + şu anki APP VERSION

export REL=<helm list'teki NAME>              # README/master.yaml'daki örnek adlara GÜVENMEYİN
export NS=<helm list'teki NAMESPACE>
export VERSION=X.Y.Z                          # yayınlanacak sürüm, ör. 20.87.0 (git tag'i vX.Y.Z)
export IMAGE_REPO=ghcr.io/<owner>/site-monitor   # ya da kurum içi ayna (mirror) — aynı imaj
export PRIVATE_VALUES=/guvenli/yol/prod-private.yaml   # REPO DIŞI, aşağıya bakın

export DEPLOY=$(kubectl get deploy -n "$NS" -l app.kubernetes.io/instance="$REL" -o name)
export SECRET=$(kubectl get deploy -n "$NS" -l app.kubernetes.io/instance="$REL" \
  -o jsonpath='{.items[0].spec.template.spec.containers[0].envFrom[?(@.secretRef)].secretRef.name}')
echo "$DEPLOY / $SECRET"                      # ikisi de dolu olmalı
```

> **Yanlış release adı = ikinci kurulum.** `helm upgrade --install` bulamadığı adla sessizce **yeni**
> bir release kurar (aynı host'a ikinci Ingress, aynı DB'ye ikinci zamanlayıcı). `REL`/`NS` mutlaka
> `helm list` çıktısından alınır.

> **Hangi chart?** Komut chart'ı ve `master.yaml`'ı **dağıtılan tag'in kendisinden** alır. Bu listedeki chart
> düzeltmeleri (`v` önekli etiket varsayılanı, prod bellek 3Gi / 1.5Gi, `image.digest`, `imagePullSecrets`)
> v20.86.0'dan **sonraki** ilk sürümle gelir. v20.86.0 ya da daha eski bir tag'den dağıtılırsa: etiket komutta
> zaten açık verildiği için imaj doğru çekilir, ama bellek eski değerde (1536Mi) kalır — o durumda komuta
> `--set resources.limits.memory=3Gi --set resources.requests.memory=1536Mi` ekleyin; `image.digest` ve
> `imagePullSecrets` o chart'ta yoktur (sessizce yok sayılır).

### İmaj etiketi `v` önekli

`release.yml` imajı yalnız `ghcr.io/<owner>/site-monitor:vX.Y.Z` ve `:latest` olarak basar. Öneksiz
`X.Y.Z` etiketi registry'de **yoktur** → `ImagePullBackOff`. Chart artık `image.tag` boşken
`v<Chart.AppVersion>` üretir; komut yine de etiketi açıkça verir. Yerelde `scripts/build-image.sh` ile
üretilen imajlar öneksizdir — öyle bir imaj dağıtılacaksa etiketi birebir yazın.

## Öncesi (T-1 gün … T-15 dk)

**[ENGEL]** işaretli maddeler tamamlanmadan dağıtılmaz. Sorgular salt okurdur (yazan sorgu ayrıca işaretlidir).

### 0. Prod hangi sürümde? — sürüme bağlı bir kerelik adımlar [ENGEL]
Bu listedeki "bir kerelik" bölümlerden hangilerinin geçerli olduğu prod'un **şu an çalışan** sürümüne bağlıdır. Tahmin
etmeyin, okuyun (üçü aynı sürümü göstermeli):

```bash
helm list -A | grep -i monitor                                       # APP VERSION sütunu
kubectl get deploy -n "$NS" -l app.kubernetes.io/instance="$REL" \
  -o jsonpath='{..containers[0].image}{"\n"}'                        # imaj etiketi vX.Y.Z
kubectl exec -n "$NS" "$DEPLOY" -- cat /app/VERSION                  # çalışan imajın sürümü
export PROD_VERSION=X.Y.Z
```
Arayüzden: menüdeki sürüm çipi ya da Sistem Sağlığı → Sürüm & Dağıtım. Sonra [`CHANGELOG.md`](../CHANGELOG.md)'yi
`PROD_VERSION`'dan `VERSION`'a kadar okuyun ve aşağıdaki tabloda **prod sürümünden SONRA gelen** her satırı uygulayın
(prod sürümü eşikten eskiyse satır geçerlidir; bir satırı atlamak için prod'un o sürümü zaten koşmuş olması gerekir).

| Prod sürümü | Yapılacak | |
|---|---|---|
| < 20.123.0 | Günlük biçimi JSON olur (`LOG_FORMAT=json`, ECS alanları) — günlük toplayıcı JSON satırlarını okuyabiliyor mu? Okuyamıyorsa komuta `--set config.logFormat=text` ekleyin | **ENGEL** |
| ≤ 20.164.x | [İlk çok pod sürümüne geçiş](#ilk-çok-pod-sürümüne-geçiş-20164-ve-öncesi--bu-sürüm--bir-kerelik) (olaysız push çiftleri; Pazartesi ~10:00–12:00 haftalık erişilebilirlik penceresinde dağıtmayın) | **ENGEL** |
| ≤ 20.165.0 | [20.165.1 öncesi kontroller](#201651-öncesi-kontroller-hata-düzeltme-sürümü--bir-kerelik) (anahtar kelime çiftleri; geçiş bitene dek elle "Şimdi kontrol et" yok) | **ENGEL** |
| ≤ 20.165.x | [Çok pod Sürüm 2a öncesi kontroller](#çok-pod-sürüm-2a-öncesi-kontroller--bir-kerelik) | **ENGEL** |
| ≤ 20.166.x | [Çok pod Sürüm 2b öncesi kontroller](#çok-pod-sürüm-2b-öncesi-kontroller--bir-kerelik) — kota / LimitRange `ephemeral-storage` 1Gi / 4Gi ve bellek 1.5Gi / 3Gi'yi rollout'taki 2 pod için kaldırıyor mu | **ENGEL** |
| ≤ 20.167.x | [Çok pod Sürüm 3-1](#çok-pod-sürüm-3-1-öncesi--sonrası-kontroller--bir-kerelik) — değerlendirme durumu ikili yazımı varsayılan AÇIK (`verify`): DBA'ya yazım yükünü (≈ 100 upsert/sn 3 kat ölçekte, günde 3–5 GB WAL) bildirin; gerekirse dağıtımdan sonra `site.monitor.eval-state.mode` = `off` | |
| ≤ 20.168.0 | [Denetim zinciri düzeltmesi öncesi](#denetim-zinciri-düzeltmesi-öncesi--bir-kerelik) (sayıları not edin) | |
| ≤ 20.170.x | [3-2](#çok-pod-sürüm-3-2--bir-kerelik) (prod ≤ 20.168.x), [3-3](#çok-pod-sürüm-3-3--bir-kerelik) (≤ 20.169.x), [3-4](#çok-pod-sürüm-3-4--bir-kerelik) (≤ 20.170.x) — üç anahtar da KAPALI kalır (aşağıdaki "Çok pod anahtarları kapalı") | **ENGEL** |
| ≤ 20.172.x | [k6 sürüm geçişi (0.49 → 2.3)](#k6-sürüm-geçişi-049--23) — 20.172.x'te gölge tarama yapılmadıysa 2.3'e taramasız geçilir; `site.monitor.scripted.k6-bin` değerini not edin | |
| ≤ 20.177.x | [Sentetik izleme (k6) sertleştirmesi](#sentetik-izleme-k6-sertleştirmesi--bir-kerelik) — `file-read-report` boş olmalı (varsayılan BLOCK: listede kalan senaryolar KOŞMAZ), `mem-limit` Go biçiminde | **ENGEL** |
| 20.173 – 20.184 ve alarm akışı AÇIK | [Alarm akışı 7/24 süzgeci](#alarm-akışı-724-süzgeci-ve-kaynak-analizi-algoritma-3--bir-kerelik) (< 20.179: 7/24'e bildirilmeyen açık alarmlar bir kez RESOLVED gelir) ve aşağıdaki "20.185 → 20.208" bölümü (< 20.185: akış artık RESOLVED satırı göndermez) — merkezi izleme ekibine ÖNCEDEN haber verin | **ENGEL** |
| < 20.176.0 | Veritabanı sorgu izlemesi kullanılacaksa: pod'lardan hedef veritabanlarına çıkış (egress) kuralı ve hedefte salt okur hesap (ayrıntı RUNBOOK "Veritabanı sorgu izleme") | |
| < 20.186.3 | [20.185 → 20.208](#20185--20208--bir-kerelik): 15 gereksiz indeksin düşürülmesi + gece `REINDEX CONCURRENTLY` (DBA bildirimi, tablo sahipliği, disk payı) | **ENGEL** |
| < 20.208.0 | [20.185 → 20.208](#20185--20208--bir-kerelik): kullanıcı duyuruları (anahtar kelime eşleşmesi, POST yönlendirmesi, sayfa hızı SLA'sı, alan adı çözüm postaları) | |
| ≤ 20.211.x | [k6 2.4 terfisi](#k6-24-terfisi-230-imajdan-çıktı) — prod'un imajında 2.4.0 adayı YOK: bu sürümle senaryo kontrolleri 2.3.0'dan 2.4.0'a TARAMASIZ geçer (imajda 2.3.0 kalmadı). Önce taramak için 20.217.x'i ara sürüm olarak dağıtıp uyumluluk taramasını orada koşun; taramasız geçilecekse bilinen farkı (hiç bitmeyen Promise → ERROR) betik sahiplerine duyurun ve ilk saat senaryo alarmlarını izleyin | |
| 20.212 – 20.217 | [k6 2.4 terfisi](#k6-24-terfisi-230-imajdan-çıktı) — dağıtımdan ÖNCE, mevcut sürümde k6 motoru → uyumluluk taramasını koşun ve gerilemeleri kapatın: bu sürümden sonra HER ortam 2.4.0 koşar ("Adayı etkin yap" yapılmış olsun olmasın); imajda karşılaştıracak / dönecek 2.3.0 yok | **ENGEL** |

### Her dağıtımda — engelleyici ön kontroller
- [ ] **[ENGEL] Çok pod anahtarları KAPALI** (sürüm değişikliğiyle birlikte açılmaz; açmak ayrı bir karardır):
  ```sql
  SELECT setting_key, setting_value FROM app_settings
   WHERE setting_key IN ('site.monitor.checks.distributed.enabled', 'site.monitor.checks.cert-chunks.enabled',
                         'site.monitor.eval-state.read-enabled');
  ```
  Satır yok ya da değer `false` olmalı; ConfigMap / `config.extraEnv`'de `DISTRIBUTED_CHECKS_ENABLED`, `CERT_CHUNKS_ENABLED`,
  `EVAL_STATE_READ_ENABLED` yok (`kubectl get cm -n "$NS" -l app.kubernetes.io/instance="$REL" -o yaml | grep -E
  "DISTRIBUTED_CHECKS_ENABLED|CERT_CHUNKS_ENABLED|EVAL_STATE_READ_ENABLED"` → boş). `master.yaml` `replicaCount: 1`.
- [ ] **[ENGEL] Route / NetScaler sınırları.** Prod trafiği NetScaler → OpenShift; etkin sınırlar NetScaler'ınki ve OpenShift
      Route'unkidir (Ingress'teki `nginx.ingress.kubernetes.io/*` ek açıklamaları yalnız bir NGINX ingress denetleyicisi Ingress'i
      sunuyorsa — [`openshift-install.md`](../helm/site-monitor/docs/openshift-install.md) "Option B" — geçerlidir):
  ```bash
  oc get route -n "$NS" -o wide
  oc get route -n "$NS" -o yaml | grep -E "haproxy.router.openshift.io/timeout|kind: Ingress"   # Ingress'ten mi üretilmiş?
  oc get ingress -n "$NS"
  oc get ingresscontroller -n openshift-ingress-operator
  ```
  Beklenen: Route zaman aşımı **≥ 960 sn**. Ek açıklama yoksa HAProxy yönlendiricisinin varsayılanı **30 sn**'dir ve uzun
  istekler yarıda kesilir. En uzunları, istemcinin 900 sn'ye dek beklediği yönetim işleridir: gizli anahtar yeniden şifreleme
  (sunucu bütçesi 8 dk), toplu kullanıcı pasifleştirme (≤ 5000 kişi), elle saklama (retention) koşusu, yönetici özeti gönderimi /
  testi / "Şimdi gönder", envanter içe aktarımı, takım LDAP eşitlemesi; ardından canlı kontroller (≤ 420 sn — port HTTP "Test"
  ≤ 360 sn, k6 testi ≤ 210 sn), SQL Playground dışa aktarımı (≤ 600 sn), rapor PDF'leri / e-posta önizlemesi (≤ 300 sn).
  Düzeltme (Route Ingress'ten üretildiyse Ingress'in ek açıklamasını taşır — chart artık
  `haproxy.router.openshift.io/timeout: "960s"` yazar; elle oluşturulmuş Route'ta):
  `oc annotate route <ad> -n "$NS" haproxy.router.openshift.io/timeout=960s --overwrite`.
  **NetScaler (ağ ekibi):** en büyük istek gövdesi **≥ 12 MB** (uygulamanın `spring.servlet.multipart.max-request-size=12MB`'ı —
  haftalık rapor görselleri, kanal raporu görselleri, sertifika dosyası yükleme) ve uygulamanın sanal sunucusunda sunucu / boşta
  / yanıt zaman aşımı **≥ 960 sn**. Daha kısa bir sınır yukarıdaki yönetim akışlarını NetScaler'da keser: sunucu işi bitirir,
  arayüz yalnız "sonuç bilinmiyor — sayfayı yenileyip kontrol edin" der (ikinci tıklama aynı işi yeniden başlatabilir).
  Biri dar kalıyorsa ya düzeltilir ya da "uzun istekler kesilir / büyük yükleme reddedilir" bilinçli kabul edilip kaydedilir.
- [ ] **[ENGEL] Dağıtımdan HEMEN önce (T-5 dk) uzun işlem yok.** Açılışta Hibernate `ddl-auto` yeni kolonları
      `ALTER TABLE … ADD COLUMN` ile ekler — bu deyim **`lock_timeout` olmadan** koşar (şema yamalarının 20 sn sınırı ona
      uygulanmaz): tabloyu tutan uzun bir işlemin arkasında süresiz bekler ve o sırada o tablonun BÜTÜN sorguları onun arkasında
      sıraya girer (yeni pod Ready olmaz, eski pod'un istekleri de durur). Boş dönmeli:
  ```sql
  SELECT pid, usename, application_name, state, now() - xact_start AS sure, left(query, 80) AS sorgu
    FROM pg_stat_activity
   WHERE datname = current_database() AND xact_start IS NOT NULL AND now() - xact_start > interval '30 seconds'
   ORDER BY xact_start;
  ```
  Satır varsa sahibiyle konuşun ya da bitmesini bekleyin. Kullanıcılara duyurun: **dağıtım bitene dek SQL Playground sorgusu,
  büyük dışa aktarım (aktivite, olaylar, SQL, kanal raporu) ve elle / toplu "Şimdi kontrol et" yok.**
- [ ] **Saat:** saat başı (`:00` saatlik sertifika taraması), 03:00 (gece temizliği), 04:40 (şişmiş indeks bakımı) ve 04:45
      (taban çizgisi örnek budaması) çevresinde dağıtmayın.

### İlk çok pod sürümüne geçiş (20.164 ve öncesi → bu sürüm) — bir kerelik
Bu bölüm yalnız prod çok pod sürüm 1'i (2026-10-21) İLK kez aldığında geçerlidir; sonraki dağıtımlarda atlanır.

- [ ] **Sessiz bir saat seçildi.** Kapanan eski pod kendi eski ayarlarıyla kapanır: grace 60 sn, preStop yok, 30 sn'lik
      aşamalar, liderlik kirası yalnız `@PreDestroy`'da bırakılır. Beklenen: geçişte birkaç 502; eski pod 60 sn'yi aşarsa
      izleme ~4 dk durur (kira 180 sn dolana dek); eski pod'un kuyruğundaki "ÇÖZÜLDÜ" postaları kaybolabilir. Yeni
      kapanış (preStop 10, grace 120, kira ilk anda bırakılır) bir SONRAKİ dağıtımda devreye girer.
- [ ] **Haftalık erişilebilirlik penceresi DEĞİL** (tetik günü — varsayılan Pazartesi — ~10:00–12:00 Europe/Istanbul;
      Ayarlar → Haftalık Erişilebilirlik'teki cron). Bir 20.164.0 pod'u koşarken bu pencerede dağıtılmaz: eski pod bütün
      takımları tek işlemde gönderir, gönderirken öldürülürse kayıtları geri sarılır ve yeni sürümün telafi turu o takımlara
      postayı İKİNCİ kez gönderir.
- [ ] **Olaysız push çiftleri yok** (yeni tekil indeks `ux_push_eventless_key_user` bu satırlarla kurulamazdı; her açılışta
      yeniden dener ve düşer) — boş dönmeli:
  ```sql
  SELECT dedupe_key, username, COALESCE(team_id, 0) AS team, count(*)
    FROM user_push_deliveries
   WHERE alert_event_id IS NULL AND push_trigger NOT IN ('TEST', 'OVERFLOW_SUMMARY') AND created_at >= '2026-10-21'
   GROUP BY 1, 2, 3 HAVING count(*) > 1;
  ```
  Satır dönerse geçmişi silmeden giderin — her grubun en eski satırı kalır, sonrakilerin anahtarı tekilleşir:
  ```sql
  UPDATE user_push_deliveries d SET dedupe_key = LEFT(d.dedupe_key, 40) || ':dup' || d.id
   WHERE d.id IN (SELECT id FROM (
           SELECT id, ROW_NUMBER() OVER (PARTITION BY dedupe_key, username, COALESCE(team_id, 0) ORDER BY id) AS rn
             FROM user_push_deliveries
            WHERE alert_event_id IS NULL AND push_trigger NOT IN ('TEST', 'OVERFLOW_SUMMARY')
              AND created_at >= '2026-10-21') x WHERE rn > 1);
  ```
- [ ] **Kaynak başına birden çok ONGOING ağ kesintisi satırı** — bilgi amaçlı; varsa tek seferlik iş
      (`NetworkOutageOngoingDedupe`, açılıştan ~150 sn sonra) en yenisini bırakıp gerisini kapatır, sonra `ux_noe_one_ongoing`'i kurar:
  ```sql
  SELECT COALESCE(source, 'CERT') AS kaynak, count(*) FROM network_outage_events WHERE status = 'ONGOING'
   GROUP BY 1 HAVING count(*) > 1;
  ```
- [ ] Yeni kapanış sırası biliniyor: SIGTERM'de kira bırakılır, sonra push işçisi durdurulup bildirim havuzlarıyla aynı 20 sn
      içinde boşaltılır. Bir pod push batch'i gönderirken ÇÖKERSE o batch ≤ 10 dk sonra başka pod'dan gider (bilinçli: iki kez
      gitmesindense gecikir) — dağıtım sonrası push geçmişinde 10 dk'lık gecikme hata değildir.
- [ ] Geçiş penceresinde (eski + yeni pod birlikte) beklenen yinelenmeler biliniyor: eski pod'un bellekten yönetici kesinti
      postası, eski yolla kapanan fırtınanın ikinci kurtarma postası, eski pod'da sahiplenmesiz push / haftalık rapor —
      [`RUNBOOK.md` → Sürüm geçişi sırasında](RUNBOOK.md#sürüm-geçişi-sırasında-eski--yeni-pod-birlikte).

### 20.165.1 öncesi kontroller (hata düzeltme sürümü) — bir kerelik
Bu bölüm prod 20.165.0 ya da öncesinden 20.165.1'e ilk geçerken geçerlidir; sonraki dağıtımlarda atlanır. Sorgular salt okur.

- [ ] **Anahtar kelime izlemesi çiftleri yok** — yeni tekil indeks `uq_kwm_team_url_kw` = `(team_id, LOWER(url), LOWER(keyword))`
      (uygulamanın kuralı) bu satırlarla kurulamaz; o durumda bir WARN yazılır ve eski `uq_kwm_team_url` yerinde kalır. Boş dönmeli:
  ```sql
  SELECT team_id, lower(url), lower(keyword), count(*) FROM keyword_monitors GROUP BY 1, 2, 3 HAVING count(*) > 1;
  ```
  Satır dönerse dağıtımdan önce takımla konuşup çiftlerden birini silin ya da anahtar kelimesini değiştirin (ekrandan —
  izleme geçmişi ve değişiklik kaydı korunur).
- [ ] **ECDSA / keyEncipherment'sız RSA güven etkisi (CHECKS-1)** — bugün YANLIŞLIKLA "güvenilmiyor" görünen kayıtlar; dağıtımdan
      sonraki ilk kontrolde TRUSTED olurlar. Önce / sonra karşılaştırmak için sayıları not edin:
  ```sql
  SELECT public_key_algorithm, trust_status, count(*) FROM latest_checks WHERE status <> 'error' GROUP BY 1, 2 ORDER BY 1, 2;
  SELECT count(*) FROM latest_checks WHERE public_key_algorithm = 'RSA' AND trust_status = 'UNTRUSTED'
     AND (key_usage IS NULL OR key_usage NOT LIKE '%Key Encipherment%');
  SELECT count(*) FROM alert_events WHERE alert_type = 'UNTRUSTED_CA' AND resolved = false;
  SELECT grade, count(*) FROM tls_grade_status WHERE reasons LIKE '%CERT_UNTRUSTED%' GROUP BY 1;
  ```
  Beklenen: EC satırlarının UNTRUSTED sayısı ilk saatlik kontrolden sonra düşer; açık `UNTRUSTED_CA` alarmları (yalnız
  `site.monitor.trust.alert-untrusted` açıksa var) normal bir çözüm postasıyla kapanır; TLS notları yükselir (bildirim yok);
  otomatik pin bir kez yeniden pinlenir (hata süresince yenilenmiş host'larda tek bir "sertifika değişti" damgası). Takımlara
  "çok sayıda çözüm postası gelebilir" diye önceden duyurun.
- [ ] **Anahtar boyu kuralı (DATA-13)** — EdDSA / ML-DSA ve boyu bilinmeyen (≤ 0) anahtarlar artık "kısa anahtar" sayılmaz;
      zayıf algoritma listesinden çıkacak satırlar (bilgi amaçlı):
  ```sql
  SELECT public_key_algorithm, public_key_size, count(*) FROM latest_checks
   WHERE public_key_algorithm ILIKE '%dsa%' OR public_key_size < 0 GROUP BY 1, 2;
  ```
- [ ] **Geçiş sırasında elle "Şimdi kontrol et" yok** — eski (20.165) ve yeni pod'un birlikte çalıştığı pencerede eski pod'a düşen
      elle sertifika kontrolü EC / keyEncipherment'sız RSA kaydını yeniden UNTRUSTED yazar; sonraki TLS profili turu bunu A → F
      not DÜŞÜŞÜ sayar ve takıma "TLS notu düştü" postası + push gider. Takımlara dağıtım bitene (tüm pod'lar 20.165.1) kadar
      kartlardan / toplu "Şimdi kontrol et" kullanmamalarını duyurun. Sertifika taramaları lidere bağlı DEĞİLDİR (kilidi alan
      pod koşar): dağıtımı saat başından (`:00` saatlik tarama) uzak bir zamana koyun — taramayı eski pod alırsa etki aynıdır.
- [ ] `SELECT count(*) FROM escalation_contacts;` — `webhook_url` TEXT'e genişler (`ALTER COLUMN … TYPE TEXT`); küçük tablo,
      kilit kaygısı yok (sayı binlerle ölçülmüyorsa ek bir şey gerekmez).
- [ ] Davranış değişiklikleri duyuruldu: (1) bir kullanıcının **sistem rolü** gerçekten değiştirilince (elle, yöneticinin "AD'den
      yeniden eşitle"siyle ya da AD grup → rol eşlemesiyle; ve yöneticinin "otomatik parola sıfırlama"sında) o kişinin oturumu
      kapanır, yeni rolüyle yeniden girer; (2) **silinen kullanıcının** açık oturumu ve
      "beni hatırla" çerezi bir sonraki istekte düşer; (3) kanal teknik hata raporu kanalı / şablonu ya da süren bakım penceresi
      olan **takım silinemez** — önce "Taşı"; (4) başında / sonunda boşluk olan yeni parola reddedilir (girişteki kırpma aynı);
      (5) kapsamlı müdür başka takım için **haftalık rapor** açamaz (400, takım adımının altında gerekçe); (6) 443 dışı portta
      kontrol edilen sertifikanın "HTTP durumu" yalnız port HTTP konuşuyorsa (ALPN h2 / http/1.1 ya da bilinen HTTPS portu)
      okunur — LDAPS / SMTPS / IMAPS satırlarında boş kalır; (7) DNS'te çözülemeyen alan adı (NXDOMAIN) toplu ağ kesintisi
      oranına sayılmaz (sınıfı DNS, alarm seviyesi UYARI).

### Çok pod Sürüm 2a öncesi kontroller — bir kerelik
Bu bölüm prod çok pod Sürüm 2a'yı (pod'lar arası önbellek yolu, küme geneli güvenlik sınırları, rapor / hatırlatma gönderim
yollarının sahiplenmesi) İLK kez aldığında geçerlidir; sonraki dağıtımlarda atlanır. Sorgular salt okur (aksi yazılmadıkça).

- [ ] **20.165.0 tekil indeksi `ux_push_eventless_key_user` kurulabilir mi.** İndeksin `created_at >= '2026-10-21'` kesimi
      tarihe bağlıdır: prod 2026-10-21'den sonra hâlâ eski bir sürümle (20.164 ya da öncesi) koştuysa eski pod'lar bu
      tarihten sonra da olaysız push çifti yazmış olabilir. O zaman arka plandaki kurulum HER açılışta düşer (WARN
      `⚠ Şema yaması BAŞARISIZ (ertelenmiş indeks; sonraki açılış yeniden dener): ux_push_eventless_key_user …`, indeks yok;
      yazma yolundaki ön denetim çiftleri yine engeller, yani push iki kez gitmez). Boş dönmeli:
  ```sql
  SELECT dedupe_key, username, COALESCE(team_id, 0) AS team, count(*), min(id) AS ilk, max(id) AS son
    FROM user_push_deliveries
   WHERE alert_event_id IS NULL AND push_trigger NOT IN ('TEST', 'OVERFLOW_SUMMARY') AND created_at >= '2026-10-21'
   GROUP BY 1, 2, 3 HAVING count(*) > 1;
  ```
  Satır dönerse üç yol: **(a)** fazla satırlar geçmiş kaydıdır (gönderilmiş ya da atlanmış push kararları — hiçbir şey
  yeniden gönderilmez), silinebilir; her grubun en eski satırı kalır (bu sorgu YAZAR — önce "Mevcut durumun dökümü"):
  ```sql
  DELETE FROM user_push_deliveries WHERE id IN (SELECT id FROM (
           SELECT id, ROW_NUMBER() OVER (PARTITION BY dedupe_key, username, COALESCE(team_id, 0) ORDER BY id) AS rn
             FROM user_push_deliveries
            WHERE alert_event_id IS NULL AND push_trigger NOT IN ('TEST', 'OVERFLOW_SUMMARY')
              AND created_at >= '2026-10-21') x WHERE rn > 1);
  ```
  **(b)** geçmişi silmeden anahtarı tekilleştirin — [İlk çok pod sürümüne geçiş](#ilk-çok-pod-sürümüne-geçiş-20164-ve-öncesi--bu-sürüm--bir-kerelik)
  bölümündeki `UPDATE`; **(c)** WARN'ı kabul edin (indeks kurulmaz, her açılışta bir WARN; davranış değişmez). (a) ya da
  (b)'den sonra indeks bir sonraki açılışta kurulur (aşağıda "İlk 15 dakika" → tekil indeksler).
- [ ] **`audit_log`'a sütun eklenir** (`seq_locked`, ddl-auto + şema yaması; `ADD COLUMN … BOOLEAN`, varsayılansız —
      PostgreSQL'de yalnız katalog değişikliği). Kısa ACCESS EXCLUSIVE kilidi `audit_log` üzerindeki uzun bir işlemin arkasında
      kuyruğa girebilir: dağıtım sırasında denetim günlüğünde uzun süren SQL Playground / dışa aktarım sorgusu koşmayın. Aynısı
      `executive_summary_reports` / `executive_summary_team_reports` (`send_started_claim`, `send_trace_name`),
      `tech_error_reminders.inflight_at`, `tls_grade_changes.notify_attempts`, `domain_expiry_reminders.claim_token` için de
      geçerlidir (küçük tablolar).
- [ ] **Bu sürümün yeni tekil indeksleri ön kontrol istemez:** `ux_audit_seq` (`WHERE seq_locked IS NOT NULL`) ve
      `ux_der_mon_exp_thr` (`WHERE claim_token IS NOT NULL`) yalnız yeni kodun yazdığı satırları kapsar — eski sürümlerin
      satırları (olası çiftleri dahil) dışarıda kalır, arka plan kurulumunu düşüremez.
- [ ] **Geçiş penceresinde (eski + yeni pod birlikte) beklenenler biliniyor** — [`RUNBOOK.md` → Sürüm geçişi sırasında](RUNBOOK.md#sürüm-geçişi-sırasında-eski--yeni-pod-birlikte):
      önbellek yolu yalnız yeni pod'lar arasında çalışır (eski pod'un önbelleği TTL ile tazelenir), giriş IP sınırı eski
      pod'da hâlâ pod başınadır, eski pod kuyruktaki kanal raporunun üzerine yeniden göndermeye izin verir (409 `SEND_QUEUED`
      yok), eski pod'un denetim kaydı zinciri yeni pod'unkiyle çatallanabilir (bütünlük denetimi bu pencere için yanlış
      "kurcalama" diyebilir).
- [ ] **Geçiş bitene kadar (toplu) kullanıcı pasifleştirmesi yapılmayacak** (MP-51): eski pod ayrık `app_users` varlığını
      hâlâ birleştirerek kaydeder ve eşzamanlı bir pasifleştirmeyi geri açabilir. Geçiş sırasında yapıldıysa, sonra:
      `SELECT username, active FROM app_users WHERE username IN ('<ad-1>', '<ad-2>');` ile pasifleştirilen hesapların
      hâlâ `active = false` olduğunu doğrulayın (toplu işlemde: işlemin önizlemesindeki / sonucundaki kullanıcı adları).
- [ ] Davranış değişiklikleri duyuruldu: (1) kanal teknik hata raporu, önceki gönderimi posta sunucusunun yeniden deneme
      kuyruğundayken (20 dk) yeniden GÖNDERİLMEZ — 409 "Önceki gönderim hâlâ posta kuyruğunda"; gönder penceresi kilitli
      kalıp mevcut kuyruğun sonucunu bekler (iki farklı içerikli kopya gitmesin diye); (2) Veri Saklama Politikaları → "Şimdi
      temizle", gece temizliği ya da başka bir elle koşu sürerken 409 "Temizlik şu an çalışıyor", kilit durumu okunamazsa 503
      döner (ikisinde de hiçbir şey silinmez); (3) bir pod'da kaydedilen ayar / paylaşım / nöbet değişikliği
      öteki pod'larda ~2 sn içinde geçerli olur (eskiden 30 sn – 5 dk); (4) giriş IP bloğu bütün pod'larda ortaktır — elle
      kaldırma: [`RUNBOOK.md` → Takılı kayıtlar ve sınırlar](RUNBOOK.md#takılı-kayıtlar-ve-sınırlar-çok-pod-sürüm-2a).

### Çok pod Sürüm 2b öncesi kontroller — bir kerelik
Bu bölüm prod çok pod Sürüm 2b'yi (Sistem Sağlığı kümeyi gösterir, kendi kendini izleme küme gerçekleriyle + saat uyumu,
yuvarlanan dağıtımda boş sayfa yok, alarm yazımları hedefli, sürüm bildirimi kümede bir kez, chart sertleştirmesi) İLK kez
aldığında geçerlidir; sonraki dağıtımlarda atlanır.

- [ ] **Kota geçici diski kabul ediyor:** chart artık `ephemeral-storage` request 1Gi / limit 4Gi ister (rollout'ta
      replika + 1 pod). Namespace ResourceQuota `requests.ephemeral-storage` / `limits.ephemeral-storage` tanımlıysa yer
      olmalı; LimitRange daha küçük bir tavan koyuyorsa yeni pod `Pending` / reddedilir ve `--atomic` geri alır:
      `kubectl describe resourcequota -n "$NS"; kubectl describe limitrange -n "$NS"`.
- [ ] **DB boşta bağlantısı düşer:** Helm artık `DB_POOL_MIN=5` yazar (önceden uygulama varsayılanı 10). Değiştirmek
      için `config.dbPoolMin` (0 … dbPoolMax).
- [ ] **PDB değeri:** prod'da PDB açıksa `minAvailable` replika sayısından küçük olmalı (`helm template` aksi hâlde
      reddeder) — tek replikada PDB kapalı kalır (`master.yaml`).
- [ ] **İlk dağıtım penceresi:** 20.166.0 pod'larında `boot-guard.js` ve taşınan sayfa dosyaları yoktur; geçiş
      sırasında bir kullanıcı bir kez boş sayfa görebilir — **F5 düzeltir**; destek / 7/24 ekibine önceden söyleyin.
      Sonraki dağıtımlarda eski sekmeler son 5 sürümün taşınan dosyalarıyla çalışır; yeni sürümün dosyası eski pod'a
      düşerse sayfa kendini bir kez yeniler.
- [ ] **İmaj önceki sürümlerin sayfa dosyalarını taşıyor:** release iş akışının derleme günlüğünde `::warning::önceki sürüm
      imajı okunamadı` YOK (varsa imaj yine çalışır ama taşınan dosya 0 olur — dağıtım penceresinde boş sayfa riski sürer).
      Prod'da çalışan sürüm 5'ten çok sürüm geride ise eski sekmeler bir kez yenilenir (beklenen).
- [ ] **Staging:** `topologySpreadConstraints.matchLabelKeys` Kubernetes ≥ 1.27 ister (1.25–1.26'da alfa / kapalı, ≤ 1.24'te
      Helm doğrulama hatası) — `kubectl version` ile doğrulayın; eskiyse staging için `matchLabelKeys: []` +
      `whenUnsatisfiable: ScheduleAnyway`.
- [ ] **Geri alma yalnız `helm rollback` ile** (`kubectl rollout undo` sürüm geçmişini şaşırtır: ROLLBACK satırı / bildirimi
      düşmez — [`RUNBOOK.md` → Geri alma](RUNBOOK.md#geri-alma-rollback)).
- [ ] Geçiş penceresinde (eski + yeni pod birlikte) beklenenler biliniyor — [`RUNBOOK.md` → Sürüm geçişi sırasında](RUNBOOK.md#sürüm-geçişi-sırasında-eski--yeni-pod-birlikte):
      eski pod alarmı hâlâ bütün varlıkla kaydeder (yeni pod'un kapattığı bir alarmı yeniden açabilir — son eski pod
      gidince biter), eski pod heartbeat'i pod adı olmadan yazar, tarama kartı bir süre eski pod'un koşusunu göstermeyebilir.
- [ ] **Grafana panosu:** revizyon 4 (sağlık bölümünün sonunda çok pod çalışma panelleri) — dağıtımdan sonra Ayarlar →
      Grafana panosu → JSON indir ve aynı UID ile içe aktarın.

### Çok pod Sürüm 3-1 öncesi / sonrası kontroller — bir kerelik
Bu bölüm prod çok pod Sürüm 3-1'i (uzun yan işler tarama liderinden alınır, TLS profili her pod'da, kurum geneli Grafana
ölçülerini takipçi yayar, alarm değerlendirme durumu dört tabloya aynalanır + doğrulanır — kararlar yine bellekten) İLK kez
aldığında geçerlidir; sonraki dağıtımlarda atlanır. Ayrıntı: [`RUNBOOK.md` → Yan işler](RUNBOOK.md#yan-işler-ve-lider-ertelemesi-çok-pod-sürüm-3-1),
[Kalıcı değerlendirme durumu](RUNBOOK.md#kalıcı-değerlendirme-durumu-çok-pod-sürüm-3-1).

**Öncesi**
- [ ] **Şema: dört yeni, boş tablo açılışta kurulur** — ön kontrol / yedek gerekmez, mevcut tablolara sütun eklenmez. İlk yeni
      pod Ready olunca `EvalStateSchemaPatch`: `monitor_eval_state`, `monitor_last_status`, `monitor_eval_type_state`,
      `monitor_confirmations` + `idx_mls_type_domain` (tabloyla birlikte, boşken); PostgreSQL'de üçüne `fillfactor = 70`.
      Uygulama kullanıcısının `CREATE TABLE` hakkı olmalı (öteki şema yamaları gibi).
- [ ] **Veritabanı yazım yükü kabul edilebilir:** lider, değişen değerleri saniyede bir toplu yazar (izleme başına son sonuç
      değişince ya da 2 dk'da bir) — bugünkü ölçeğin 3 katında tahmin ≈ 100 upsert/sn (≈ 12 bin kalem ÷ 120 sn), günde
      3–5 GB WAL; toplu kesintide kısa patlamalar; her ifadenin 15 sn sorgu zaman aşımı var ([`RUNBOOK.md` → Kalıcı
      değerlendirme durumu → Kapatmak](RUNBOOK.md#kalıcı-değerlendirme-durumu-çok-pod-sürüm-3-1)). Sorun
      olursa canlı kapatma: Ayarlar → Genel → İzleme Alarmları → `site.monitor.eval-state.mode` = `off` (yalnız GLOBAL admin;
      alarm kararları etkilenmez).
- [ ] **İki pod'da P1 çıkış eşitliği TLS profilini de kapsar:** TLS profili yoklaması artık herhangi bir pod'dan çıkar
      (sertifika taramalarıyla aynı hedefler); `scripts/multipod-egress-check.sh` her `TLS_TARGETS` hedefine doğrudan TLS el
      sıkışması dener — her node'da `TLS OK` ve aynı `veren`. Tek pod'da etkisi yok.
- [ ] **Geçiş penceresinde beklenenler biliniyor** — [`RUNBOOK.md` → Sürüm geçişi sırasında](RUNBOOK.md#sürüm-geçişi-sırasında-eski--yeni-pod-birlikte):
      eski lider + yeni takipçide dönem başına en çok bir fazla TLS tıkı; eski pod kalıcı durumu yazmaz; yeni lider, eski
      takipçinin heartbeat'ini görünce cron yan işlerini 20 sn erteler (eski takipçi alır — çift iş yok); eski pod tamamlanma
      damgası yazmadığı için yeni lider bayat taramayı / yönetici özeti telafisini ona bırakmaz (20.167.0'daki gibi yarışırlar);
      olay aksiyonu hatırlatmasında susturulmuş bakım gününde sahip başına bir fazla `SKIPPED` satırı olabilir (posta değil).
- [ ] **Ayarlar:** iki yeni GLOBAL_ONLY anahtar — `site.monitor.eval-state.mode` (`verify`; env `EVAL_STATE_MODE`) ve
      `site.monitor.scheduler.leader-yield.enabled` (açık; env `SCHEDULER_LEADER_YIELD_ENABLED`); açılış anahtarları
      `site.monitor.scheduler.side-jobs.threads` (8, env `SCHEDULER_SIDE_JOBS_THREADS`; uzun iş şeridi — daha küçük değer 8'e,
      zamanlayıcı havuzu `SCHEDULING_POOL_SIZE` daha büyükse ona yükseltilir, en çok 32, 0 = satır içi; ayrıca liderin ertelenen
      kısa cron denemeleri için 5 iş parçacıklı sabit kısa şerit) ve `site.monitor.scheduler.leader-yield.cron-defer-ms`
      (20000, en çok 25000). Helm değeri gerekmez (varsayılanlar `application.properties`'te).
- [ ] **Davranış değişiklikleri duyuruldu** (iki pod'da): (1) saatlik sertifika taraması, gece temizliği, raporlar ve
      hatırlatmalar çoğunlukla TAKİPÇİ pod'da koşar (günlükte o pod'un adıyla); tetiğe göre en çok 20 sn gecikebilir (cron payı
      içinde); (2) Sistem Sağlığı → Küme kartında yeni bölümler: "Kalıcı değerlendirme durumu" (Küme), "Yanıtlayan pod" altında
      "Değerlendirme kaydı" ve "Yan işler"; (3) Grafana kurum ölçülerini takipçi yayar (lider yalnız kendi pod ölçülerini);
      tek pod'da bayat tarama / TLS profili kadansı 20.167.0 ile aynı ("bitiş + gecikme").
- [ ] **Grafana panosu:** revizyon 6 (sağlık bölümünün sonunda kalıcı değerlendirme durumu ve kurum ölçüsü yerleşimi
      panelleri; "Veri tazeliği" yalnız kurum ölçülerini yayan pod'ları sayar) — dağıtımdan sonra Ayarlar → Grafana panosu →
      JSON indir ve aynı UID ile içe aktarın.
- [ ] **Prometheus her pod'u ayrı kazıyor** (`role: pod`, Service üzerinden değil) — Sürüm 3-1'den beri iki pod'da iş ölçümleri
      (`/metrics/sitemonitor`) yalnız takipçide; yük dengeli kazımada iş serileri gidip gelir.

**Sonrası** (açılıştan ~15 dk sonra; günlükler TÜM pod'lardan — aşağıdaki "İlk 15 dakika" `L`)
- [ ] Tablolar kuruldu — dördü dolu dönmeli:
      `SELECT to_regclass('monitor_eval_state'), to_regclass('monitor_last_status'), to_regclass('monitor_eval_type_state'), to_regclass('monitor_confirmations');`
      Günlükte her pod'da bir kez `Kalıcı değerlendirme durumu kaydedicisi çalışıyor`, ilk yeni pod'da
      `Kalıcı değerlendirme durumu şeması: N değişiklik uygulandı`, lider pod'da `Kalıcı değerlendirme durumu: kuşak N alındı`
      (`kubectl logs $L | grep "Kalıcı değerlendirme"`).
- [ ] Kuşak satırını lider yazıyor ve nabız taze:
      `SELECT gen, writer, to_timestamp(updated_ms / 1000.0) FROM monitor_eval_type_state WHERE alert_type = '*';` → `writer`
      = Küme kartındaki tarama lideri (`<pod adı>-<8 hane>`), zaman en çok ~60 sn önce.
- [ ] Sistem Sağlığı → Zamanlayıcı ve yürütücüler → Küme kartı → "Kalıcı değerlendirme durumu": ilk ~5 dk "henüz doğrulama
      yok", sonra bir tur "bilinmiyor — eşitleniyor" (normal), ~10-15 dk'da **"bellek ve tablolar uyuşuyor"**. "Yanıtlayan pod"
      lider iken "Değerlendirme kaydı" = "yazıyor (kuşak N)", yazma hatası 0, "son yazım başarısız" uyarısı yok, çitlenme
      uyarısı (lider ama yazma kuşağı başka pod'da) yok, kanca hatası 0 ya da hiç gösterilmiyor.
- [ ] Kanaryalar: `kubectl logs $L | grep -c "Kalıcı değerlendirme doğrulaması"` → 0 (uyuşmazlık WARN'ı);
      `kubectl logs $L | grep -c "Kalıcı değerlendirme durumu yazılamadı"` → 0; `kubectl logs $L | grep "Yan iş .* başarısız"` → boş.
- [ ] Tek pod: "Yan işler" satırı "başka canlı pod yok" (ya da "son bakışta başka canlı pod yoktu" / "henüz bakılmadı"),
      ertelenen / bırakılan 0 (bugünkü yerleşim). İki pod: aşağıdaki
      "Çok pod (1 → 2 replika)" → 4. adım.
- [ ] Bir hafta boyunca günlük: Küme kartı "uyuşuyor", Grafana "Doğrulama uyuşmazlığı (tür)" 0 — 3-2 geçiş ölçütü için
      kayıt tutun ([RUNBOOK → Kalıcı değerlendirme durumu](RUNBOOK.md#kalıcı-değerlendirme-durumu-çok-pod-sürüm-3-1)).

**Geri alma:** `helm rollback` yeterli. Dört tablo, `round:tls-profile` / `round:incident-action-reminder` / `round:<tur>:done`
satırları, `cluster_observations` satırları
`eval-state-verify` / `metrics-org` ve iki ayar anahtarı kalır, eski kod kullanmaz (dış anahtar / tetikleyici yok — silmeyin,
yeniden yükseltmede kaldığı yerden yazılır); eski sürümde TLS profili yine yalnız liderde koşar ve her pod kurum ölçülerini
yayar.

### Çok pod Sürüm 3-2 — bir kerelik
Bu bölüm prod çok pod Sürüm 3-2'yi (yeni tarama lideri devirde kalıcı değerlendirme durumunu YÜKLER — yeni bir ayarın
arkasında, varsayılan KAPALI) İLK kez aldığında geçerlidir; sonraki dağıtımlarda yalnız "Açıldıktan sonra" maddesi kalır.
Ayrıntı: [`RUNBOOK.md` → Kalıcı değerlendirme durumunu devirde okuma](RUNBOOK.md#kalıcı-değerlendirme-durumunu-devirde-okuma-çok-pod-sürüm-3-2).

**Öncesi**
- [ ] **Dağıtım ayar KAPALIYKEN yapılır** (varsayılan: `site.monitor.eval-state.read-enabled` = false, env
      `EVAL_STATE_READ_ENABLED` verilmez). Sürüm değişikliği ile ayarı açmak aynı adımda YAPILMAZ — kapalıyken davranış
      20.168.1 ile birebir aynıdır (kararlar, bildirimler, kaydedicinin SQL ifadeleri, kapanış, teyit listesi, günlük).
- [ ] **Şema:** `monitor_eval_type_state`'e üç boş, NULL olabilir `BIGINT` sütun eklenir (`state_gen`, `flushed_ms`,
      `handover_ms`; `ADD COLUMN IF NOT EXISTS`, 20 sn kilit beklemesi, küçük tablo) — ön kontrol / yedek gerekmez. Eski
      (20.168.x) pod'ların ifadeleri sütun listesi verdiğinden etkilenmez.
- [ ] **Kapanış bütçesi:** Helm `terminationGracePeriodSeconds` 120 değişmedi (bütçe 101 sn = preStop 10 + uygulama 91;
      devir boşaltması yalnız ayar açıkken ve en çok 1 sn).

**Sonrası** (açılıştan ~15 dk sonra; günlükler TÜM pod'lardan — aşağıdaki "İlk 15 dakika" `L`)
- [ ] Sütunlar eklendi: `SELECT column_name FROM information_schema.columns WHERE table_name = 'monitor_eval_type_state'
      AND column_name IN ('state_gen', 'flushed_ms', 'handover_ms');` → üç satır.
- [ ] Ayar kapalıyken iz yok: `kubectl logs $L | grep -cE "devirde yüklen|Devir öncesi kalıcı durum"` → 0; `'*'` satırında
      `state_gen` boş kalır (`SELECT gen, writer, state_gen, flushed_ms, handover_ms FROM monitor_eval_type_state WHERE
      alert_type = '*';`); doğrulama "bellek ve tablolar uyuşuyor" sürer; Küme kartı "Devirde yüklenen durum: Kapalı".
- [ ] Takipçi pod yanıtlarken bir Sayfa izlemesinin "Teyit denemesi X/N" listesi ayar kapalıyken boş kalır (bugünkü davranış)
      — beklenen.

**Açma — ayrı bir adım** (RUNBOOK → Devirde okuma → "Açma ölçütü" + "Açmak")
- [ ] Ölçüt karşılandı: iki prod pod'unda ≥ 7 gün doğrulama 0 uyuşmazlık (bilinmeyen turlar hariç), yazma hatası < %0,1,
      "sürdürülemeyecek zincir" 0, "bastırma penceresi tohumu" karar farkı < %1, en az bir gerçek liderlik değişiminde
      devralınan sayılar > 0; kip `verify`.
- [ ] **TÜM pod'lar 3-2 (ya da üstü) sürümünde** — rollout bitti, eski ReplicaSet'in pod'u kalmadı (`kubectl get pods -n
      "$NS" -l app.kubernetes.io/instance="$REL"` hepsi aynı imaj). 20.168.x bir takipçi devir aralığındaki "Şimdi kontrol
      et" sonucunu yerel değerlendirir; sayaç sıfırlaması yeni lidere ulaşmaz (RUNBOOK → Devirde okuma → R-6).
- [ ] Önce staging: ayar açılır (Ayarlar → Genel → İzleme Alarmları → "Devirde kalıcı değerlendirme durumunu yükle (çok
      pod)", yalnız GLOBAL admin), lider pod yanıtlarken "Devir hazırlığı: Hazır — tam devir mümkün"; zorlanmış devir
      (`kubectl rollout restart deploy/<ad>` ya da lider pod'u silmek) → yeni lider yanıtlarken "Devirde yüklenen durum: Tam
      (temiz devir)", sonraki doğrulama turları "eşitleniyor" → "uyuşuyor"; günlükte eski liderde `Devir öncesi kalıcı durum
      boşaltıldı ve işaretlendi`, yeni liderde `Kalıcı değerlendirme durumu devirde yüklendi (tam)`. Kart "Güncel değil"
      (gri) derse rapor şimdiki liderden başka pod'undur (yeni lider yükleme yayımlamadı — ayar / kip kapalıydı ya da eski
      sürüm lider); lider yanıtlarken "Bu pod" satırına bakın.
- [ ] Sonra prod, aynı kontrollerle. Geri dönüş: ayarı kapatmak anında güvenlidir (sonraki devir bugünkü gibi).

**Açıldıktan sonra — her prod dağıtımında**
- [ ] Yeni lider yanıtlarken Küme kartı "Devirde yüklenen durum: Tam (temiz devir)". "Yalnız gözlemler" bir çökme / zorla
      öldürmeden sonra normaldir — devir sırasında biri "Şimdi kontrol et"e bastıysa da ("Yükleme anında değerlendirilmemiş
      elle kontrol sonucu vardı"); başka bir sonuç (turuncu neden ya da "Yüklenmedi") görülürse nedenini kaydedin ve RUNBOOK →
      Devirde okuma → "İzlenecekler"e bakın. `kubectl logs $L | grep -c "devirde yüklenmedi"` → 0 beklenir.
- [ ] Doğrulama devirden sonra yine "uyuşuyor"; uyuşmazlık > 0 → ayarı kapatın, sonra inceleyin.

**Geri alma:** `helm rollback` yeterli; ayar anahtarı, üç sütun ve `cluster_observations` satırı `eval-state-load` kalır,
eski kod yok sayar (silmeyin); kapanış 1 sn kısalır.

### Çok pod Sürüm 3-3 — bir kerelik
Bu bölüm prod çok pod Sürüm 3-3'ü (dağıtık kontroller — tarama lideri port, ping, HTTP, içerik, sayfa, sayfa hızı, DNS ve
senaryo izlemelerinin zamanlanmış kontrollerini pod'lara dağıtır, sonucu yine kendisi değerlendirir; yeni bir ana anahtarın
arkasında, varsayılan KAPALI) İLK kez aldığında geçerlidir; anahtarı açmak AYRI bir karardır.
Ayrıntı: [`RUNBOOK.md` → Dağıtık kontroller](RUNBOOK.md#dağıtık-kontroller-çok-pod-sürüm-3-3).

**Öncesi**
- [ ] **Dağıtım ana anahtar KAPALIYKEN yapılır** (varsayılan: `site.monitor.checks.distributed.enabled` = false, env
      `DISTRIBUTED_CHECKS_ENABLED` verilmez; `DISTRIBUTED_CHECKS_TYPES`, `CHECK_WORKER_*`, `CHECK_DISPATCH_MS`,
      `CHECK_DRAIN_MS`, `CHECK_RESULT_STALE_MS` de verilmez — varsayılanlar `application.properties`'te, Helm değeri
      gerekmez). Kapalıyken davranış 20.169.0 ile birebir aynıdır (alarm kararları, bildirimler, SQL ifadeleri, iş
      parçacıkları, günlük satırları, kapanış). Sürüm değişikliği ile anahtarı açmak aynı adımda YAPILMAZ.
- [ ] **Şema: iki yeni, boş tablo açılışta kurulur** — ön kontrol / yedek gerekmez, mevcut tablolara dokunulmaz. İlk yeni pod
      Ready olunca `CheckJobSchemaPatch`: `monitor_check_jobs` + `idx_mcj_state`, `monitor_check_workers`; PostgreSQL'de
      ayrıca kısmi tekil `ux_mcj_open` ve kuyruk tablosunun otomatik süpürme ayarı (tabloyla birlikte, boşken). Uygulama
      kullanıcısının `CREATE TABLE` hakkı olmalı (öteki şema yamaları gibi).
- [ ] **Kapanış bütçesi:** Helm `terminationGracePeriodSeconds` 120 değişmedi (bütçe 101 sn = preStop 10 + uygulama 91;
      işçi ve sonuç boşaltıcısı beklemeleri yalnız anahtar açıkken ve ortak 10 sn'lik yok etme süresinin içinde).
- [ ] **Grafana panosu:** revizyon 7 (sağlık bölümünün sonunda dağıtık kontrol panelleri; anahtar kapalıyken "veri yok") —
      dağıtımdan sonra Ayarlar → Grafana panosu → JSON indir ve aynı UID ile içe aktarın.
- [ ] **Kendi kendini izleme:** yeni kontrol "Dağıtık kontrol kuyruğu" (orta önem) — anahtar kapalıyken "Uygulanmaz", posta
      üretmez.

**Sonrası** (açılıştan ~15 dk sonra; günlükler TÜM pod'lardan — aşağıdaki "İlk 15 dakika" `L`)
- [ ] Tablolar kuruldu — ikisi dolu dönmeli (PostgreSQL'de üçü):
      `SELECT to_regclass('monitor_check_jobs'), to_regclass('monitor_check_workers'), to_regclass('ux_mcj_open');`
      İlk yeni pod'da `Dağıtık kontrol kuyruğu şeması: N değişiklik uygulandı`; `Dağıtık kontrol kuyruğu şeması
      uygulanamadı` / `… kurulamadı` satırı olmamalı (`kubectl logs $L | grep "Dağıtık kontrol kuyruğu"`).
- [ ] Anahtar kapalıyken iz yok: `kubectl logs $L | grep -cE "Dağıtık kontroller (açık görüldü|:)"` → 0; kuyruk ve işçi
      tablosu boş (`SELECT COUNT(*) FROM monitor_check_jobs;` → 0, `SELECT COUNT(*) FROM monitor_check_workers;` → 0);
      Sistem Sağlığı → Küme kartı → "Dağıtık kontroller: Kapalı"; Kendi kendini izleme → "Dağıtık kontrol kuyruğu:
      Uygulanmaz"; `bash scripts/multipod-smoke.sh dup-check` bölüm 9'u gösterir, sayısı 0.
- [ ] İzleme taramaları bugünkü gibi liderde (Küme kartı → son tarama tıkı ilerliyor; İzleme Panosu'nda gecikmiş izleme yok).

**Açma — ayrı bir adım** (RUNBOOK → Dağıtık kontroller → "Açmadan önce" + "Tür tür açın")
- [ ] **TÜM pod'lar 3-3 (ya da üstü) sürümünde** — rollout bitti, eski ReplicaSet'in pod'u kalmadı (`kubectl get pods -n
      "$NS" -l app.kubernetes.io/instance="$REL"` hepsi aynı imaj). Eski bir pod işçi olmaz, eski bir lider hiç iş
      göndermez (güvenli ama işler dağılmaz).
- [ ] **P1 çıkış eşitliği her node'da** dağıtılacak türlerin hedefleriyle (`scripts/multipod-egress-check.sh`; `TARGETS` /
      `TLS_TARGETS`'a port ve HTTP / içerik / sayfa izlemelerinden doğrudan hedefler), ping için her pod'da ICMP
      (`kubectl exec -n "$NS" <pod> -- ping -c 1 -W 2 127.0.0.1`), senaryo için k6 (imajda). 3-1 doğrulaması iki pod'da
      "uyuşuyor".
- [ ] Önce staging: `SMOKE_IMAGE=<imaj> SMOKE_DISTRIBUTED=1 bash scripts/multipod-smoke.sh` yeşil; sonra tür listesi
      `port,ping` yazılır ve kaydedilir, SONRA ana anahtar açılır (Ayarlar → Genel → Zamanlayıcı, yalnız GLOBAL admin — liste
      boşsa sekiz türün hepsi dağıtılır). Lider pod yanıtlarken Küme kartı "Dağıtık kontroller: Açık", `port` / `ping`
      "dağıtık".
- [ ] Her adımın geçme ölçütü (en az 3 gün): dedektör bölüm 9 (a)(b) boş, (c) STUCK = 0; sahiplenme p95 < 10 sn; en eski
      değerlendirilmemiş sonuç < 10 sn; kayıp iş < %0,1; "Dağıtık kontrol kuyruğu" Sağlıklı; alarm gürültüsünde yeni bir
      alarm sınıfı farkı yok. Sonraki adımlar: `+http,keyword` → `+page,pagespeed` → `+dns` → `+scripted`; sonra prod, aynı
      sırayla.
- [ ] Geri dönüş anında güvenlidir: ana anahtarı kapatmak (ya da türü listeden çıkarmak) o türü bir sonraki klasik tıkta
      lidere döndürür.

**Geri alma:** önce ana anahtarı kapatın (açıksa), sonra `helm rollback`. İki tablo, iki ayar anahtarı ve kendi kendini
izlemenin `check_queue` satırı kalır, eski kod yok sayar (silmeyin); anahtar açıkken geri alınırsa kuyruktaki sonuçlar
değerlendirilmez (izleme başına en çok bir değerlendirme kaybı, çift kontrol yok).

### Çok pod Sürüm 3-4 — bir kerelik
Bu bölüm prod çok pod Sürüm 3-4'ü (parçalı sertifika taraması — `cert-check` kilidini kazanan pod sertifika turunun
koordinatörü olur, alan adlarını 20'lik parçalara böler, her pod parçaları ölçer; kayıt, toplu ağ kesintisi kuralı ve alarm
kararları yine tur bitince koordinatörde tek kez verilir; kendi anahtarının arkasında, varsayılan KAPALI, 3-3'ün anahtarından
bağımsız) İLK kez aldığında geçerlidir; anahtarı açmak AYRI bir karardır.
Ayrıntı: [`RUNBOOK.md` → Parçalı sertifika taraması](RUNBOOK.md#parçalı-sertifika-taraması-çok-pod-sürüm-3-4).

**Öncesi**
- [ ] **Dağıtım anahtar KAPALIYKEN yapılır** (varsayılan: `site.monitor.checks.cert-chunks.enabled` = false, env
      `CERT_CHUNKS_ENABLED` verilmez; `CERT_CHUNK_*` pod ayarları da verilmez — varsayılanlar `application.properties`'te, Helm
      değeri gerekmez). Kapalıyken davranış 20.170.0 ile birebir aynıdır (sertifika taraması, alarm ve kesinti kararları,
      bildirimler, SQL ifadeleri, iş parçacıkları, günlük satırları, kapanış). Sürüm değişikliği ile anahtarı açmak aynı adımda
      YAPILMAZ.
- [ ] **Şema: iki yeni, boş tablo açılışta kurulur** — ön kontrol / yedek gerekmez, mevcut tablolara dokunulmaz. İlk yeni pod
      Ready olunca `CertSweepSchemaPatch`: `cert_sweep_runs` + `idx_csr_state`, `cert_sweep_chunks` + tekil `ux_csc_run_chunk` +
      `idx_csc_state`; PostgreSQL'de ayrıca parça tablosunun otomatik süpürme ayarı (tablolarla birlikte, boşken). Uygulama
      kullanıcısının `CREATE TABLE` hakkı olmalı (öteki şema yamaları gibi). Saklama yönetimi listesinde iki yeni satır görünür.
- [ ] **Kapanış bütçesi:** Helm `terminationGracePeriodSeconds` 120 değişmedi (bütçe 101 sn = preStop 10 + uygulama 91;
      parça işçisinin ≤ 0,5 sn'lik beklemesi yalnız anahtar açıkken ve ortak 10 sn'lik yok etme süresinin içinde).
- [ ] **Grafana panosu:** revizyon 9 (sağlık bölümünün sonunda, dağıtık kontrol panellerinden sonra parçalı sertifika taraması
      panelleri; anahtar kapalıyken "veri yok") — dağıtımdan sonra Ayarlar → Grafana panosu → JSON indir ve aynı UID ile içe
      aktarın.
- [ ] **Kendi kendini izleme:** yeni kontrol YOK; "Sertifika taraması" kontrolü anahtar açıkken parçalı tur ayrıntısı taşır
      (karar değişmez).

**Sonrası** (açılıştan ~15 dk sonra; günlükler TÜM pod'lardan — aşağıdaki "İlk 15 dakika" `L`)
- [ ] Tablolar kuruldu — ikisi dolu dönmeli: `SELECT to_regclass('cert_sweep_runs'), to_regclass('cert_sweep_chunks');`
      İlk yeni pod'da `Parçalı sertifika taraması şeması: N değişiklik uygulandı`; `Parçalı sertifika taraması şeması
      uygulanamadı` / `Parçalı tarama: … kurulamadı` satırı olmamalı
      (`kubectl logs $L | grep -E "Parçalı sertifika taraması şeması|Parçalı tarama: "`).
- [ ] Anahtar kapalıyken iz yok: `kubectl logs $L | grep -cE "Parçalı sertifika taraması (açık görüldü|işçisi)|Sertifika taraması parçalı"`
      → 0; tablolar boş (`SELECT COUNT(*) FROM cert_sweep_runs;` → 0, `SELECT COUNT(*) FROM cert_sweep_chunks;` → 0); Sistem
      Sağlığı → Küme kartı → "Parçalı sertifika taraması: Kapalı", tarama kartında "Tur kipi" satırı yok;
      `bash scripts/multipod-smoke.sh dup-check` bölüm 10'u gösterir, sayısı 0.
- [ ] Sertifika taramaları bugünkü gibi (tarama kartında son tur ilerliyor; günlükte `Certificate check started` /
      `Check complete` satırları; kendi kendini izleme → "Sertifika taraması" Sağlıklı).

**Açma — ayrı bir adım** (RUNBOOK → Parçalı sertifika taraması → "Açmadan önce" + "Açmak")
- [ ] **TÜM pod'lar 3-4 (ya da üstü) sürümünde** — rollout bitti, eski ReplicaSet'in pod'u kalmadı (`kubectl get pods -n
      "$NS" -l app.kubernetes.io/instance="$REL"` hepsi aynı imaj). Eski bir pod parça almaz (güvenli ama iş dağılmaz).
- [ ] **P1 çıkış eşitliği her node'da** sertifika hedefleriyle (`scripts/multipod-egress-check.sh`; `TLS_TARGETS`'a envanterden
      temsilî `host:443`'ler — vekil üzerinden kontrol edilen kayıtlardan da): her node'da `TLS OK` ve aynı `veren`.
- [ ] Önce staging: `SMOKE_IMAGE=<imaj> SMOKE_CERT_CHUNKS=1 bash scripts/multipod-smoke.sh` yeşil; sonra anahtar açılır
      (Ayarlar → Genel → Zamanlayıcı → "Parçalı sertifika taraması (çok pod)", yalnız GLOBAL admin). Her pod'un günlüğünde bir
      kez `Parçalı sertifika taraması işçisi başladı …`; ilk büyük turdan sonra Küme kartında son tur "parçalı".
- [ ] Geçme ölçütü (en az 3 gün; prod'da 1 → 2 replika adımından sonra): dedektör bölüm 10 (a)–(d) boş; her saatlik parçalı
      tur DONE (ABANDONED yalnız dağıtım / pod öldürmede); "Son saatlik sertifika taraması" klasik turdan uzun değil; devralınan
      parça ve ikinci görüş ≈ 0; alarm gürültüsünde yeni bir alarm sınıfı farkı yok.
- [ ] Geri dönüş anında güvenlidir: anahtarı kapatmak sonraki turu klasiğe döndürür; sürmekte olan parçalı tur normal biter.

**Geri alma:** önce anahtarı kapatın (açıksa), sonra `helm rollback`. İki tablo ve ayar satırı kalır, eski kod yok sayar
(silmeyin); eski sürümün ayar sayfası anahtarı listelemez. Geri alma anında açık kalmış bir parçalı koşu (koordinatörü yarıda
kapandı) hiçbir sonuç kaydetmemiştir: eski pod'lar onu okumaz — satır etkisiz kalır, sertifikalar eski pod'un klasik turlarıyla
kontrol edilir; yeniden 3-4'e geçilip anahtar açıkken ilk sertifika turu onu sahipsiz (ORPHANED) kapatır.

### Denetim zinciri düzeltmesi öncesi — bir kerelik
- [ ] **Prod etkileniyor mu (salt okunur):**
      `SELECT count(*) FILTER (WHERE seq IS NULL) AS seqsiz_eski, count(*) FILTER (WHERE seq = 1) AS seq_bir,
              count(*) FILTER (WHERE seq = 1 AND seq_locked) AS seq_bir_kilitli,
              min(event_time) FILTER (WHERE seq = 1) AS bozuk_donem_baslangici, to_regclass('ux_audit_seq') AS indeks
       FROM audit_log;`
      `seq_bir > 1` → etkileniyor (beklenen: `seqsiz_eski > 0`, `indeks` boş). Değerleri not edin — dağıtımdan sonra
      yeniden başlatma satırının `rows_before` / `seq1_rows` ayrıntısıyla karşılaştırılır (ayrıntı kilitten hemen önce
      sayılır; birkaç satır fark olabilir). `seq_bir ≤ 1` → yeniden başlatma YAZILMAZ ve işaret (marker) de yazılmaz (beklenen;
      her açılışta iki satırlık bir yoklama yapılır).

### Sentetik izleme (k6) sertleştirmesi — bir kerelik
- [ ] **Dosya okuyan betikler:** genel yönetici oturumuyla `GET /api/admin/scripted/file-read-report` → `monitors` ve
      `templates` listesi boş mu? Bu sürümle varsayılan BLOCK: listedeki izlemeler (dosya okuma, `handleSummary`, yerel
      import, sistem yolu) KOŞMAZ — yalnız `console` için `handleSummary` kullanan ya da bir değişkenine `open` adını
      veren betik de listede çıkar (sezgisel tarama). Liste boş değilse: betikleri sahip takımlarla düzeltin (dosya okumak
      yerine değer ortam değişkeniyle gelsin; `handleSummary` kaldırılsın) YA DA bilinçli karar olarak env
      `SCRIPTED_FILE_READ_POLICY=REPORT` verin (Helm `config.extraEnv`) — bu durumda betiklerin pod dosyalarını okuma riski
      sürer (işlem sertleştirmesi sırları yine korur).
- [ ] **Kayıtlı bellek sınırı:** `SELECT setting_value FROM app_settings WHERE setting_key = 'site.monitor.scripted.mem-limit';`
      — Go biçiminde değilse (`512MB` gibi) yeni sürüm onu k6'ya VERMEZ (WARN) ve kayıt ekranı düzeltmeyi ister.
- [ ] **Sonrası:** tüm pod'ların günlüğünde "[K6] İşlem sertleştirmesi uygulandı" satırı ve "restricted method" uyarısının
      YOKLUĞU (`kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep -iE "sertleştirme|restricted method"`).
      Bir sentetik izlemede "Şimdi kontrol et" normal sonuç vermeli. `jcmd` artık bağlanmaz — iş parçacığı dökümü `kill -3 1`.

### Alarm akışı 7/24 süzgeci ve kaynak analizi algoritma 3 — bir kerelik
- [ ] **Alarm akışı yalnız 7/24 alarmlarını verir (varsayılan AÇIK, `site.monitor.alarm-feed.noc-only`):** dağıtımdan
      sonraki ilk çağrıda, daha önce akışa OPEN olarak gönderilmiş ama 7/24'e bildirilmeyen (izlemede "7/24 ekibine bildir"
      kapalı, izleme pasif, 7/24 ayarında türü kapalı ya da 7/24'ün en düşük seviyesinin altında) her açık alarm BİR KEZ
      RESOLVED (kapsam dışı) olarak gelir; sonra yalnız 7/24 alarmları gelir. Dağıtımdan ÖNCE merkezi izleme ekibine haber
      verin. Eski davranış gerekirse dağıtımdan sonra Ayarlar → Platform → Alarm akışı → "Yalnız 7/24'e bildirilen alarmlar"
      kapatılır (ya da env `ALARM_FEED_NOC_ONLY=false`). İzleme listesi ya da 7/24 ayarı okunamazsa akış 503 döner — hiçbir
      alarm sahte RESOLVED ile kapatılmaz. **20.185'ten beri** varsayılan kip "yalnız açık alarmlar"dır
      (`site.monitor.alarm-feed.resolved-mode` = `none`): o kipte bu tek seferlik RESOLVED dalgası da GELMEZ — 7/24'e
      bildirilmeyen alarm akıştan çıkar ve merkezi sistem onu kendisi kapatır (kayıtlı `status` / `clear` değeri korunur).
- [ ] **Kaynak analizi:** yeni kolonlar (`page_resource_scans` 10 kolon, `page_monitors.resource_budget_json`) açılışta
      `patch()` ile eklenir, boş tablo / yedek gerekmez. Analiz yalnız istenince koşar; algoritma 3 tarama sırasında ek ağ
      isteği yapar (sunucu başına bağlantı ölçümü ≤ 30, kaynak haritası HEAD ≤ 10) — hedef sitelere giden trafik biraz artar.
      Karışık podlarda eski pod algoritma 2 üretir ve "Siteyi analiz et" isteğini tek sayfa koşar.

### 20.185 → 20.208 — bir kerelik
Prod 20.185'ten eskiyse geçerlidir (satırın sürümünden eskiyse o satır). Ayrıntı: [`CHANGELOG.md`](../CHANGELOG.md).

**Öncesi**
- [ ] **(< 20.186.3) [ENGEL] DBA bilgilendirildi — indeks bakımı:** açılıştan ~3 dk sonra (yalnız PostgreSQL, başka sürüm
      koşan canlı pod kalmayınca) 15 gereksiz indeks `DROP INDEX CONCURRENTLY` ile düşürülür (`idx_act_type`,
      `idx_act_type_mon`, `idx_*_monitor_id` × 9, `idx_pri_check`, `idx_mch_type_key_hour`, `idx_cc_domain`,
      `idx_uc_domain_port`; tek seferlik, nişan `2026-11-06-redundant-index-cleanup`); her gece **04:40** İstanbul'da şişmiş
      indeksler `REINDEX INDEX CONCURRENTLY` ile yeniden kurulur (gece başına ≤ 6 indeks / 4 GB / 45 dk). Ertelemek için
      `config.extraEnv.INDEX_MAINTENANCE_ENABLED: "false"` (ikisi de koşmaz). Ön koşullar:
  ```sql
  -- tablo sahibi uygulama kullanıcısı olmalı (DROP INDEX / REINDEX sahiplik ister) — boş dönmeli
  SELECT tablename, tableowner FROM pg_tables WHERE schemaname = current_schema() AND tableowner <> current_user;
  -- en büyük indeksler: REINDEX CONCURRENTLY yeniden kurarken indeksin bir kopyası kadar ek disk ister
  SELECT c.relname, pg_size_pretty(pg_relation_size(c.oid)) FROM pg_class c
   WHERE c.relkind = 'i' ORDER BY pg_relation_size(c.oid) DESC LIMIT 5;
  ```
  Disk boşluğu en büyük indeksin en az iki katı olmalı (tahmin; iş gece başına en çok 4 GB yeniden kurar).
- [ ] **(< 20.186.3) Geri alma hazırlığı:** bu sürümden 20.186.3 öncesine geri dönülürse eski sürüm 15 indeksi açılışta
      KİLİTLEYEREK kurar — listenin sonundaki "Geri alma" bölümünün ilk maddesi.
- [ ] **(< 20.185) Alarm akışı açıksa:** varsayılan "yalnız açık alarmlar" (`site.monitor.alarm-feed.resolved-mode` = `none`):
      akış RESOLVED satırı GÖNDERMEZ; merkezi sistem alarmı akışta göremeyince kendisi kapatır. Daha önce Ayarlar'da `status` /
      `clear` kaydedildiyse o değer kalır. Merkezi izleme ekibine önceden haber verin.
- [ ] **(< 20.196) Veritabanı kapasitesi:** dağıtımdan sonra Sistem Sağlığı → Veritabanı büyümesi'nde kapasite (GiB) girilecek
      (aşağıda Sonrası) — DBA'dan veritabanının kullanabileceği disk alanını önceden öğrenin.
- [ ] **Kullanıcı duyuruları** (prod'un sürümünden sonra gelenler):
  - (< 20.183) **Anahtar kelime izlemesi** Türkçe büyük / küçük harf katlamasıyla eşleşir (İ / I / ı / i aynı) ve sayfanın
    karakter kümesini okur — bazı izlemelerin sonucu değişebilir (bulunmayan kelime bulunabilir ya da tersi).
  - (< 20.186.1) **Yönlendirme:** POST isteği 301 / 302 yönlendirmesinden sonra GET olarak sürer (tarayıcı gibi; 303 her zaman
    GET, 307 / 308 yöntemi korur) — HTTP ve anahtar kelime izlemelerinde form gönderen izlemelerin sonucu değişebilir.
    Anahtar kelime izlemesinin özel başlık / Basic auth / gövdesi yalnız AYNI kökene (ve aynı host'un http:80 → https:443
    yükseltmesine) gider. İçerik değişimi taban çizgisi bir kez alarmsız yenilenir.
  - (< 20.200) **Sayfa hızı:** kart SLA'sı / erişilebilirlik artık yalnız sayfa AÇILMADIĞINDA düşer — eşik aşımı ayrı "bütçe
    uyumu" olarak görünür (SLA rakamları YÜKSELİR); TTFB eşiği son adımın sunucu süresine bakar (yeni bağlantıyla ölçülür).
    Grafana panolarında sayfa hızı SLA geçmişi bu tarihte kırılır.
  - (< 20.208) **Alan adı izlemesinde "veri yok" (`DOMAINMON_UNKNOWN`) alarmları** artık etkin kurtarmayla kapanır
    (`site.monitor.domain.recovery-interval-ms` 60000; `0` = eski davranış): ilk saatlerde birikmiş alarmlar için ÇÖZÜM
    POSTASI DALGASI beklenir. Süresi dolmuş alan adının posta konusu "N GÜN ÖNCE DOLDU" olur (posta kuralları konuya
    bakıyorsa).
  - Açık alarm anlık görüntüsü (dağıtımdan ~1 saat sonra karşılaştırmak için):
  ```sql
  SELECT alert_type, count(*) FROM alert_events
   WHERE resolved = false AND (alert_type LIKE 'KEYWORD%' OR alert_type LIKE 'PAGESPEED%' OR alert_type LIKE 'DOMAINMON%'
                               OR alert_type LIKE 'HTTP%')
   GROUP BY 1 ORDER BY 1;
  ```
- [ ] **Güvenlik / ağ ekibine dış trafik bilgisi:** (≥ 20.199) kaynak analizinin görsel indirme ucu her istekte izlenen siteye
      yeni bir GET yapar (≤ 25 MiB, pod başına aynı anda 4, hedef host başına dakikada 30); (≥ 20.202) "Tüm siteyi tara" bir
      koşuda hedef siteye en çok 2500 sayfa / 150 dk / 7500 MB / 75 000 nesne indirir (≥ 20.209; önce 1000 / 60 dk / 3000 MB /
      30 000) ve pod'un iki tarama yuvasından birini 150 dk'ya dek tutar; önce `robots.txt` ve site haritasını
      okur. İkisi de yalnız kullanıcı isteyince çalışır ([`RUNBOOK.md` → Sayfa kaynak analizi](RUNBOOK.md#sayfa-kaynak-analizi)).

**Sonrası**
- [ ] **(< 20.186.3)** ~3–15 dk sonra `kubectl logs $L | grep -E "Gereksiz indeks"` → `… tamamlandı … nişan yazıldı`; ertesi
      sabah `kubectl logs $L | grep -E "Şişmiş indeks|İndeks bakımı"` (gece özeti). `Gereksiz indeks … şimdilik düşürülmedi`
      kapsayan dizin henüz kurulmadıysa normaldir ([`RUNBOOK.md` → İndeks bakımı](RUNBOOK.md#indeks-bakımı)).
- [ ] **(< 20.196)** Sistem Sağlığı → Veritabanı büyümesi → **Kapasite (GiB)** girin (yalnız GLOBAL admin; ya da env
      `DB_CAPACITY_GB`). Girilmezse dolma tahmini yok ve kendi kendini izlemenin "Veritabanı doluluğu" kontrolü "uygulanmaz".
      İlk tahmin en az 7 günlük görüntüden sonra.
- [ ] Kendi kendini izleme **10 kontrol** gösterir (`check_queue` anahtar kapalıyken "uygulanmaz", `db_capacity` kapasite
      girilene dek "uygulanmaz", `cleanup` gece temizliği ilk kez çalışana dek "uygulanmaz"); `curl -s -o /dev/null -w "%{http_code}\n" https://<host>/api/public/health/watchdog` → 200.
- [ ] **Grafana panosu revizyon 18** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; sayfa hızı, sayfa hızı büyüme eşikleri,
      taban çizgisi benimseme, veritabanı boyutu / dolmaya kalan gün panelleri) — Ayarlar → Grafana panosu → JSON indir ve aynı UID ile içe aktarın.
      İş ölçümleri yalnız `METRICS_EXPORT_TOKEN` tanımlıysa `/metrics/sitemonitor`'dadır.
- [ ] **(< 20.208)** İlk saatte Bildirim Geçmişi'nde `DOMAINMON_UNKNOWN` çözüm postaları beklenir; ~1 saat sonra yukarıdaki açık
      alarm sorgusunu yeniden koşup karşılaştırın (`DOMAINMON_UNKNOWN` düşer; `KEYWORD%` / `HTTP%` / `PAGESPEED%` sayılarında
      açıklanamayan sıçrama → takımlarla bakın).
- [ ] Bir kerelik işler bitti — açılıştan ~15 dk sonra (bir sorun yoksa hepsi yazılır; ilgili özellik hiç gerekmiyorsa bazıları
      hiç yazılmaz, ör. zincir sağlamsa `audit-chain-restart`):
  ```sql
  SELECT patch_key, applied_at FROM schema_patch_markers
   WHERE patch_key IN ('2026-10-30-k6-settings-normalize', '2026-11-20-k6-24-promotion-normalize',
                       '2026-10-23-audit-chain-restart',
                       '2026-11-06-redundant-index-cleanup', '2026-10-31-holiday-calendar-seed',
                       '2026-11-14-ad-org-role-lock-repair', '2026-10-18-tech-error-outage-sentence',
                       '2026-11-15-holiday-calendar-10y', '2026-11-19-derived-monitor-orphan-cleanup',
                       '2026-11-26-availability-rollup-recompute', '2026-11-26-bootstrap-admin-placeholder-password',
                       '2026-12-03-availability-maintenance-backfill', '2026-12-03-cert-last-known-backfill')
   ORDER BY applied_at;
  ```
  Uzun sürebilenler: `2026-11-26-availability-rollup-recompute` (erişilebilirlik özetini haftalık dilimlerle yeniden hesaplar,
  15 dk sonra başlar, saatlik turlarla birkaç saat sürebilir; başka sürümde pod yaşarken bekler) ve
  `2026-12-03-availability-maintenance-backfill` (20 dk sonra). `2026-11-26-bootstrap-admin-placeholder-password`, bootstrap
  `admin` hesabının parolası bir yer tutucuysa (`REPLACE_ME`, `CHANGE_ME` …) o hesaba "parolayı değiştir" zorunluluğu koyar —
  prod'da bu hesabı kullanan varsa önceden haber verin.

### 20.209 → 20.211 — bir kerelik
Prod 20.211'den eskiyse geçerlidir. Ayrıntı: [`CHANGELOG.md`](../CHANGELOG.md). Kapı raporu:
[`PROD_KAPISI_2026-11-15.md`](../PROD_KAPISI_2026-11-15.md).

**Öncesi**
- [ ] **(< 20.210) [ENGEL] NetScaler sınırları:** gövde ≥ 12 MB, boşta / yanıt zaman aşımı ≥ 960 sn; elle kurulmuş
      OpenShift Route'ta `haproxy.router.openshift.io/timeout=960s` (yukarıdaki "Her dağıtımda" maddesi).
- [ ] **(< 20.210) CSP:** NetScaler / Route kendi `Content-Security-Policy` başlığını ekliyorsa `script-src`'de
      `'wasm-unsafe-eval'` olmalı. Yoksa görsel aracı AVIF üretemez, WebP'ye düşer. Uygulamanın kendi başlığı bunu
      zaten içerir.
- [ ] **(< 20.211) Yayın sağlığı:** v20.211.0 Release koşusunda Trivy raporunda Alpine 0, `app.jar` 0, yalnız
      `usr/bin/k6` 6 HIGH olmalı (k6 2.4.0 sonraki yama sürümünde). Daha fazlası varsa imaj eski katmanla
      derlenmiştir; `APK_REFRESH` derleme argümanını kontrol edin.
- [ ] **Kullanıcı duyuruları:**
  - (< 20.211) **Haftalık nöbet bildirimi** geldi: varsayılan kapalı, takım nöbet çizelgesi penceresinden kendisi açar.
  - (< 20.210) **Sayfa hızı izlemelerine iki seçenek geldi:**
    - genişletilmiş ölçüm (yeni izlemelerde açık);
    - büyüme alarmı (önceki hafta medyanına göre).
  - (< 20.210) **Tatil takvimi:** 2026–2035 yılları otomatik doldurulur. Tatile bakan izlemelerin planı yenilenir.

**Sonrası**
- [ ] **(< 20.210)** Bir kerelik işler sorgusunda `2026-11-15-holiday-calendar-10y` görünür (ilk tohumdan sonra).
      Ayarlar → Tatil takvimi 2035'e dek dolu olmalı.
- [ ] **(< 20.210)** Görsel aracında bir PNG'yi AVIF'e dönüştürün; sonuç `image/avif` olmalı. Tarayıcı konsolunda CSP
      hatası olmamalı.

### Nabız izleme (12. tür) — bir kerelik
Nabız izlemeyi getiren sürümden eskiyse geçerlidir. Ayrıntı: [`RUNBOOK.md` → Nabız izleme](RUNBOOK.md#nabız-izleme).

**Öncesi**
- [ ] **[ENGEL] Ağ geçidi:** NetScaler / Route `POST /api/public/heartbeat/…` isteklerini (gövde ≤ 8 KiB, başlık
      `X-Heartbeat-Key`) uygulamaya geçirmeli; WAF kuralı bu başlığı ya da yolu kesmemeli. Kurum dışındaki iş sunucuları
      sinyal gönderecekse dış erişim kuralı ayrıca açılır (yalnız bu yol).
- [ ] **Kullanıcı duyurusu:** zamanlanmış işler için yeni izleme türü "Nabız izleme". İlk gerçek işleri dağıtım BİTTİKTEN
      sonra bağlayın: dağıtım sırasında eski sürümlü pod'a düşen sinyal 401 alır.

**Sonrası**
- [ ] Yol açık mı: `curl -s -o /dev/null -w "%{http_code}\n" -X POST https://<host>/api/public/heartbeat/hb_yok` → **401**
      (`HEARTBEAT_UNAUTHORIZED`). 404 / 403 / HTML → ağ geçidi kuralı eksik.
- [ ] Deneme izlemesi: Nabız izleme → Yeni (aralık 1 saat), gösterilen anahtarla `curl -fsS -X POST -H "X-Heartbeat-Key: …"
      https://<host>/api/public/heartbeat/<kimlik>` → 200; kart "Zamanında". Sonra izlemeyi silin.
- [ ] Uygulama günlüğünde `Nabız alımı SESSİZ` / `Nabız alımı KAPALI` yok (tüm pod'lar:
      `kubectl logs $L | grep -E "Nabız alım"`).
- [ ] **Grafana panosu revizyon 19** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; nabız izleme panelleri) — Ayarlar →
      Grafana panosu → JSON indir ve aynı UID ile içe aktarın.

**Geri alma:** tablolar (`heartbeat_monitors`, `heartbeat_events`) ve `heartbeat` ayar grubu kalır, eski sürüm okumaz. Eski
sürümde işlerin sinyalleri 401 alır ve nabız alarmı açılmaz — geri almadan önce işi bağlı takımlara haber verin.

### Güvenilir erişilebilirlik (R1) — bir kerelik
Planlı bakımın erişilebilirlikten düşülmesini, Durum Sayfası 90 günlük şeridini ve Durum İzleme türünü getiren sürümden
eskiyse geçerlidir. Ayrıntı: [`RUNBOOK.md` → Erişilebilirlik nasıl hesaplanır](RUNBOOK.md#erişilebilirlik-nasıl-hesaplanır).

**Öncesi**
- [ ] **Kullanıcı duyurusu (⚠ Davranış):** planlı bakım pencerelerindeki kontroller artık erişilebilirliğe sayılmaz
      (Ayarlar → Genel → İzleme Alarmları "Planlı bakımı erişilebilirlikten düş", varsayılan AÇIK). Bakımda kesinti yaşamış
      izlemelerin yüzdesi yükselir; KAPALI = önceki sayım, bayt bayt aynı. Yönetici özetinin hedefi açıkça yazılmamışsa
      kurum SLA hedefini (`site.monitor.sla.target-pct`) kullanır.
- [ ] Bir kerelik geçmiş işaretleme işi (`2026-12-03-availability-maintenance-backfill`) dağıtımdan ~20 dk sonra, başka
      sürüm koşan pod kalmayınca başlar; hâlâ ETKİN olan bakım pencerelerinin tanımından geçmiş kontrol satırlarını işaretler
      ve yalnız o dilimlerin saatlik / günlük özetini yeniden yazar (duraklatılmış / silinmiş pencerenin geçmişi kurulamaz).

**Sonrası**
- [ ] Bir kerelik işler sorgusunda `2026-12-03-availability-maintenance-backfill` görünür (birkaç saat sürebilir).
- [ ] Durum Sayfası'nda hizmet satırlarının altında 90 günlük şerit var; bir güne dokununca gün yüzdesi ve kesinti alarmı
      adedi yazılır. İzleme Panosu tür listesinde "Durum İzleme" var. Durum İzleme'nin Durum Sayfası'na katılımı ayarla
      (varsayılan KAPALI).
- [ ] **Grafana panosu revizyon 20** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; erişilebilirlik / başarı eşikleri kurum
      SLA hedefinden) — Ayarlar → Grafana panosu → JSON indir ve aynı UID ile içe aktarın.

**Geri alma:** yeni kolonlar (`in_maintenance`, `maint_checks`, `maint_up`) ve iki ayar kalır, eski sürüm okumaz; eski sürüm
bakımı yeniden sayar (yüzdeler önceki gibi). Nişan satırı kalır — yeniden yükseltmede iş tekrar koşmaz.

### Takım karnesi panelleri (R3) — bir kerelik

**Sonrası**
- [ ] **Grafana panosu revizyon 21** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; izleme bölümünün sonunda takım
      erişilebilirliği 7 / 30 gün, MTTA / MTTR 7 gün ve veri kalitesi puanı panelleri) — Ayarlar → Grafana panosu → JSON
      indir ve aynı UID ile içe aktarın. Yeni seriler (`sitemonitor_team_availability_ratio`, `sitemonitor_alerts_mtta_seconds`,
      `sitemonitor_alerts_mttr_seconds`, `sitemonitor_data_quality_score`) yalnız belirteçli `/metrics/sitemonitor` ucundadır;
      ölçümü / örneği / puanı olmayan takım panelde görünmez (0 değildir).

**Geri alma:** eski sürüm bu serileri yazmaz; içe aktarılmış revizyon 21 panelleri "veri yok" gösterir.

### Nöbet rutinleri paket D (yönetici panosu, aylık uyum raporu, denetim izi) — bir kerelik

**Sonrası**
- [ ] **Grafana panosu revizyon 22** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; izleme bölümünün sonunda nöbet rutini
      zamanında tamamlanma oranı (30 gün) ve önem başına açık sorun panelleri) — Ayarlar → Grafana panosu → JSON indir ve aynı
      UID ile içe aktarın. Yeni seriler (`sitemonitor_oncall_routine_completion_ratio`,
      `sitemonitor_oncall_routine_open_problems`) yalnız belirteçli `/metrics/sitemonitor` ucundadır; sonuçlanmış günü olmayan
      takım panelde görünmez (0 değildir).
- [ ] **Aylık uyum raporu** takım ayarıdır, varsayılan KAPALI; açan takım bir sonraki ayın 1'i 09:00'da ilk raporu alır.

**Geri alma:** eski sürüm yeni tabloları (`oncall_routine_monthly_reports`, `oncall_routine_audit_reports`,
`oncall_routine_report_settings`) okumaz, aylık rapor göndermez; içe aktarılmış revizyon 22 panelleri "veri yok" gösterir.

### Kuantum geçişi paket E (geri sayım / gerileme bildirimleri, yönetici özeti, Grafana) — bir kerelik

**Sonrası**
- [ ] **Grafana panosu revizyon 23** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; sertifika bölümünün sonunda Chrome P-256
      kuralına kalan gün ve takım × kuantum hazırlık seviyesi panelleri) — Ayarlar → Grafana panosu → JSON indir ve aynı UID
      ile içe aktarın. Yeni seriler (`sitemonitor_pqc_certificates`, `sitemonitor_pqc_days_left`) yalnız belirteçli
      `/metrics/sitemonitor` ucundadır.
- [ ] **Bildirimler varsayılan AÇIK:** ilk saatlik turda (açılıştan ~8 dk sonra) kritik sertifikası olan takımlar yalnız EN YAKIN
      geri sayım eşiğinin özetini alır (kural 15 Mart 2027; 90 / 60 / 30 / 14 / 7 gün). İlk tur seviyeleri yalnız kaydeder —
      gerileme bildirimi ilk turdan sonraki değişimler içindir. İstenmiyorsa Ayarlar → Genel → Kuantum geçişi'nden kapatın.

**Geri alma:** eski sürüm yeni tabloları (`pqc_countdown_notices`, `pqc_level_status`, `pqc_level_changes`) okumaz, bildirim
göndermez; içe aktarılmış revizyon 23 kuantum panelleri "veri yok" gösterir.

### Kuantum geçişi paket G3 (veri hassasiyeti önceliği, takım sıralaması, Grafana) — bir kerelik

**Sonrası**
- [ ] **Grafana panosu revizyon 24** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; kuantum panellerinin sonunda takım
      kuantum hazırlık puanı (hedef eşiği = Ayarlar'daki takım hedefi) ve HNDL riski taşıyan sertifikalar tablosu) — Ayarlar →
      Grafana panosu → JSON indir ve aynı UID ile içe aktarın. Yeni seriler (`sitemonitor_pqc_team_score`,
      `sitemonitor_pqc_hndl_at_risk`) yalnız belirteçli `/metrics/sitemonitor` ucundadır; puanı hesaplanamayan takımın puan
      serisi yoktur (0 değildir).
- [ ] **Veri hassasiyeti** envanterde yeni, boş bir alandır (`certificate_inventory.data_sensitivity`); boş kalan kayıtlar
      "belirtilmemiş" sayılır, düşük öncelik sayılmaz. Takımlar envanter formundan ya da CSV içe aktarımıyla doldurur.

**Geri alma:** eski sürüm `data_sensitivity` sütununu okumaz ve yazmaz (değerler kalır); öncelik sırası ve takım sıralaması
görünmez; içe aktarılmış revizyon 24 panellerinin yeni ikisi "veri yok" gösterir.

### Gece temizliği bekçi kontrolü (2026-12-24) — bir kerelik

**Sonrası**
- [ ] Kendi kendini izleme yeni **"Gece temizliği"** (`cleanup`) kontrolünü gösterir: son gerçek saklama çalışmasında
      başarısız politika varsa ya da son çalışma 36 saatten eskiyse, iki ardışık ölçümde doğrulanınca bildirir. Legal hold
      açıkken ve temizlik hiç çalışmamışken "uygulanmaz".
- [ ] **Grafana panosu revizyon 25** (`GrafanaDashboardGenerator.DASHBOARD_REVISION`; yalnız "Kendi kendini izleme
      kontrolleri" panelinin açıklaması yeni kontrolü anar — seri zaten bütün kontrolleri taşır) — Ayarlar → Grafana panosu →
      JSON indir ve aynı UID ile içe aktarın (isteğe bağlı).

**Geri alma:** eski sürüm `cleanup` kontrolünü bilmez; `watchdog_state` tablosundaki satırı kalır, okunmaz.

### Varsayılanı açık gelen özellikler — prod kararı (2026-12-24 prod kapısı) — bir kerelik
Bu özellikler Helm değeri olmadan da AÇIK gelir. Prod'da istenmiyorsa `config.extraEnv` ile kapatın (master.yaml).

**Öncesi**
- [ ] **Herkese açık `/check` sayfası** (oturumsuz SSL / TLS / kuantum denetleyicisi): varsayılan AÇIK
      (`PUBLIC_CHECK_ENABLED=true`) ve **iç adresleri de denetler** (`PUBLIC_CHECK_ALLOW_INTERNAL=true`: RFC 1918 / ULA /
      CGNAT). Route / NetScaler internetten erişilebiliyorsa en az `PUBLIC_CHECK_ALLOW_INTERNAL=false` yapın (yoksa iç ağın
      443 portları dışarıdan yoklanabilir); sayfa hiç istenmiyorsa `PUBLIC_CHECK_ENABLED=false` (bütün `/check` uçları 404).
      Kurum geneli kuantum özeti (yalnız sayılar) Ayarlar → Genel → `site.monitor.public-check.pqc-summary` ile kapatılır.
      Ayrıntı: [`RUNBOOK.md` → Herkese açık /check sayfası](RUNBOOK.md#herkese-açık-check-sayfası).
- [ ] **Gece AD hesap eşitlemesi:** LDAP etkin + sunucu + arama tabanı doluysa her gece 02:30'da koşar
      (`AD_SYNC_ENABLED=true`) ve AD'de kapalı / bulunmayan / süresi dolmuş hesapları OTOMATİK pasife alır (eşik:
      `AD_SYNC_MAX_DEACTIVATE_PCT` 10 / `…_MIN` 5 aşılırsa tur durur, kimse değişmez). İlk geceden ÖNCE Kullanıcılar →
      "AD eşitlemesi" kartından **kuru çalıştırma** yapın ve listeyi okuyun; LDAP bind hesabının tüm kullanıcıları
      okuyabildiğini doğrulayın. İstenmiyorsa `AD_SYNC_ENABLED=false`. Ayrıntı:
      [`RUNBOOK.md` → Gece AD hesap eşitlemesi](RUNBOOK.md#gece-ad-hesap-eşitlemesi-kişi-yaşam-döngüsü).
- [ ] **Beni hatırla:** çerez her kullanımda 7 gün uzar ama oluşturulduğu andan en fazla **30 gün** yaşar
      (`REMEMBER_MAX_LIFETIME_SECONDS=2592000`, 0 = sınırsız). Boşta otomatik çıkış çerezi silmez (girişte "Devam et");
      elle "Çıkış yap" siler. AD hesabı kapatılan kişi çerezle giremez (AD'ye sorulur, AD yanıt vermezse son 24 saatte
      doğrulanmış olmalı).

**Geri alma:** eski sürümler bu ayarları bilir ya da yok sayar; kayıtlı bir değer kalırsa zararsızdır.

### Kapsam ve sürüm
- [ ] Dağıtılan şey **tag'lenmiş sürüm** (`git checkout v$VERSION`); çalışma ağacındaki commit'lenmemiş iş
      bu dağıtıma dahil değildir.
- [ ] **[ENGEL] Yayın kapısı yeşil:** GitHub → Actions'ta o commit için `ci.yml` ("CI — Build & Test") iş akışının **bütün
      işleri** yeşil — Backend, Backend PostgreSQL IT, Backend k6 contract, Frontend, Frontend unit 1–4/4, Frontend coverage
      gate, Frontend E2E 1–4/4, Helm Lint, Image assets.
- [ ] **[ENGEL] İmaj açılış testi:** `release.yml`'in `v$VERSION` koşusunda **image-boot-test** işi yeşil (yayından SONRA koşar;
      kırmızıysa sürüm yine yayınlanmıştır ama imaj prod'a gitmez). Artefakt `image-boot-log`'da: `[K6] ✅ k6 bulundu — sürüm
      v2.4.0` (2026-11-20 terfisinden beri; `[K6] aday k6 …` satırı yok), `[K6] İşlem sertleştirmesi uygulandı`, "Şema yamaları: … 0 başarısız", taşınan sayfa dosyaları (`carried`).
- [ ] **Trivy kapısı:** 2026-11-16'dan beri `release` işi HIGH / CRITICAL bulguda (düzeltmesi olanlar) imajı İTMEDEN durur
      (`scripts/trivy-gate.mjs`); sürüm yayınlandıysa kapı geçmiştir. İstisnalar yalnız `.trivyignore.yaml`'dadır: şu an tek
      blok k6 2.4.0 (`usr/bin/k6`, 4 CVE, **son tarih 2027-01-31**). O tarihe kadar k6 yeni sürüm çıkarmazsa yayın yeniden
      durur — tarihi gerekçesiyle yenilemek ya da k6'yı yükseltmek gerekir ([`RUNBOOK.md` → Yayın güvenlik kapısı
      (Trivy)](RUNBOOK.md#yayın-güvenlik-kapısı-trivy)).
- [ ] Prod'un şu anki sürümünden `$VERSION`'a kadar [`CHANGELOG.md`](../CHANGELOG.md) okundu (20.218.0'dan sonraki sürümlerin
      commit bazında listesi: `docs/releases/index.json` ya da Yardım → Yenilikler; bu belgedeki "bir kerelik" bölümleri
      davranış değişikliklerini sürüm sürüm verir); özellikle
      **⚠ Davranış**, **Yeni yapılandırma** ve **Operatör notu** işaretli satırlar. Örnek: v20.72.0'dan beri
      envanter erişilebilirlik (HTTP) süpürmesi **5 dk → 60 dk** — kullanıcılara duyurulmalı.

### Mevcut durumun dökümü (geri dönüş için)
- [ ] Değerler ve nesneler repo DIŞINDA, erişimi kısıtlı bir yere alındı (**sır içerir**):
  ```bash
  helm get values "$REL" -n "$NS" -o yaml      > prod-values-user-before.yaml   # yalnız elle verilenler
  helm get values "$REL" -n "$NS" -a -o yaml   > prod-values-all-before.yaml    # birleşik
  helm history "$REL" -n "$NS"                                                  # geri dönülecek REVISION'ı not edin
  kubectl get deploy,cm -n "$NS" -o yaml       > prod-objects-before.yaml
  kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" \
    -o jsonpath='{..imageID}{"\n"}'                                              # çalışan imajın digest'i (geri alma için)
  ```
- [ ] **Açılışta kurulacak indeks (v20.86.0):** yeni sürüm açılırken
      `CREATE INDEX IF NOT EXISTS idx_audit_actor_team_time ON audit_log(actor_team_id, event_time)` koşar —
      `CONCURRENTLY` değildir: kurulurken `audit_log` yazımları bekler ve büyük tabloda açılış süresi uzar
      (startup bütçesi ~300 sn). `SELECT count(*) FROM audit_log;` milyonlar düzeyindeyse indeksi dağıtımdan
      **önce** kilitsiz kurun; açılıştaki yama o zaman işsiz geçer:
      ```sql
      CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_actor_team_time ON audit_log (actor_team_id, event_time);
      ```
- [ ] **DB yedeği** alındı ve geri yüklenebilir olduğu biliniyor: platformun DB snapshot'ı ya da
      `pg_dump -Fc -h <db-host> -U <db-user> -d <db-adi> -f sitemonitor-$(date +%F).dump`.
      Şema yamaları geriye dönük uyumludur (bkz. Geri alma) ama veri bozan bir hataya karşı tek güvence budur.

### SECRET KEY — değiştirilmeyecek
`SITE_MONITOR_SECRET_KEY` UI'dan kaydedilen sırları (LDAP bind parolası, SMTP parolası, HTTP/Keyword özel
başlık sırları, kişi-push başlık sırları, PageSpeed API anahtarı, senaryo env sırları) şifreler. Değer
değişirse uygulama **açılır ama** bu sırların hepsi `null` çözülür — tek iz `SecretCipher: decrypt failed`
WARN satırıdır. Anahtar yayınla birlikte değiştirilmez; değişim ayrı bir bakım işidir ve **döndürme** ile yapılır
(yeni + önceki anahtar, "Yeniden şifrele", önceki anahtarı kaldır — [`RUNBOOK.md` → Anahtar döndürme](RUNBOOK.md#anahtar-döndürme)).

- [ ] Secret'taki değer ile **çalışan pod'un** kullandığı değer aynı (değer basılmaz, yalnız özet karşılaştırılır):
  ```bash
  live=$(kubectl exec -n "$NS" "$DEPLOY" -- sh -c 'printf %s "$SITE_MONITOR_SECRET_KEY" | sha256sum')
  sec=$(kubectl get secret "$SECRET" -n "$NS" -o jsonpath='{.data.SITE_MONITOR_SECRET_KEY}' | base64 -d | sha256sum)
  [ "${live%% *}" = "${sec%% *}" ] && echo "AYNI - devam" || echo "FARKLI - DUR, RUNBOOK'a bak"
  ```
  Farklıysa biri Secret'ı pod açıldıktan sonra değiştirmiştir; bu yayında **pod'daki** değer esas alınır.
- [ ] Anahtar `REPLACE_…` gibi eski bir yer tutucuysa bile **bu yayında değiştirilmez**
      (`… | base64 -d | grep -c '^REPLACE'`). Değişim ayrı bir bakım işidir.
- [ ] Secret'ta `SITE_MONITOR_SECRET_KEY` yok da eski adla `CERT_MONITOR_SECRET_KEY` varsa: yeni anahtar
      **üretmeyin**, aynı değeri yeni ada kopyalayın.

### Secret ve özel değerler
- [ ] **Tercih edilen:** `secret.existingSecret="$SECRET"` — Secret'a helm hiç dokunmaz. İçinde şu anahtarlar
      bulunmalı (eksik anahtar pod'a env olarak gelmez):
      `ADMIN_USERNAME, ADMIN_PASSWORD, DB_PASSWORD, SPRING_MAIL_USERNAME, SPRING_MAIL_PASSWORD,
      SITE_MONITOR_EMAIL_FROM, SITE_MONITOR_SECRET_KEY, HTTP_PROXY_USER, HTTP_PROXY_PASS`. İsteğe bağlı:
      `METRICS_EXPORT_TOKEN` (Grafana iş ölçümleri `/metrics/sitemonitor`; ≥ 32 karakter, yoksa uç 404 döner) ve yalnız anahtar
      döndürme sırasında `SITE_MONITOR_SECRET_KEY_PREVIOUS`.
      ```bash
      # yalnız anahtar ADLARINI listeler, değer basmaz
      kubectl get secret "$SECRET" -n "$NS" -o go-template='{{range $k, $v := .data}}{{$k}}{{"\n"}}{{end}}'
      ```
  Secret şu an chart tarafından üretiliyorsa (`<release>-sitemonitor-chart-secret`) aynı adı
  `existingSecret` olarak vermek güvenlidir: chart Secret'ı artık render etmez, `helm.sh/resource-policy: keep`
  nesneyi silinmekten korur, pod aynı Secret'ı okumaya devam eder.
- [ ] **existingSecret kullanılmayacaksa** her `secret.*` değeri **şu anki** değeriyle verilmelidir. Verilmeyen
      her anahtar `values.yaml` yer tutucusuna düşer ve helm canlı Secret'ın **üzerine yazar** (`keep` yalnız
      silmeyi engeller, üzerine yazmayı değil):

      | Eksik bırakılan | Yerine yazılan | Sonuç |
      |---|---|---|
      | `secret.secretKey` | `""` | prod profili açılışta durur (CrashLoop, `--atomic` geri alır) |
      | `secret.dbPassword` | `REPLACE_ME` | DB'ye bağlanamaz |
      | `secret.smtpPassword` / `smtpUser` / `emailFrom` | yer tutucu / örnek posta kutusu | pod açılır, SMTP env'den geliyorsa alarm e-postaları **sessizce** FAILED |
      | `secret.httpProxyUser/Pass` | `""` | kimlikli vekil arkasında RDAP/dış kontroller **sessizce** düşer |
      | `secret.adminUsername` | `admin` | bootstrap-admin kimliği (Ayarlar SMTP/LDAP/secret geçidi) başka kullanıcıya kayar |

      Değerleri `--set` ile vermeyin (virgül/ters bölü içeren değerler bölünür); repo dışı, erişimi kısıtlı bir
      `-f prod-secrets.yaml` dosyası kullanın ve dağıtımdan sonra silin.
- [ ] `PRIVATE_VALUES` (repo dışı, commit edilmez) hazır:
  ```yaml
  # prod-private.yaml — REPO DIŞI
  config:
    dbHost: "<prod-db-host>"
    dbPort: "5432"
    dbName: "<canlı değer — rename sonrası da eski DB adı olabilir>"
    dbUser: "<canlı değer>"
    # prod-values-user-before.yaml'da olup master.yaml'da OLMAYAN her config.* anahtarı buraya
    # (ör. smtpHost/smtpPort/smtpSslTrust — verilmezse values.yaml varsayılanına döner).
  # imagePullSecrets:            # registry özel ise (özel GHCR paketi / kurum içi ayna)
  #   - name: <pull-secret-adı>
  ```
  Kural: `prod-values-user-before.yaml`'daki **her** anahtar ya `master.yaml`'da ya `PRIVATE_VALUES`'ta
  ya da komutta olmalı. Olmayan her anahtar bu dağıtımda chart varsayılanına döner.

### master.yaml'ın getireceği sapma kapanışı (drift)
Belgeli komut çalışmadığı için prod bugüne dek `--reuse-values` ile yükseltildi ve `master.yaml` prod'a
ulaşmadı. Bu dağıtım onu **ilk kez** uygular — aşağıdaki değişiklikler bilinçli olmalı:

- [ ] `DB_POOL_MAX` → **30** (son bilinen canlı değer 10 — `prod-values-all-before.yaml` ile doğrulayın). Postgres kapasitesi yeterli:
  ```sql
  SHOW max_connections;
  SELECT count(*) FROM pg_stat_activity;
  ```
  `max_connections` ≥ **(replika + 1) × dbPoolMax + 25** (yedek, yönetim araçları, izleme payı) — `maxSurge: 1`
  yüzünden rollout sırasında eski ve yeni pod havuzları **birlikte** açıktır (tek replikada 2 × 30 + 25 = 85, iki
  replikada 3 × 30 + 25 = 115). PgBouncer varsa yalnız `session` kipinde ([`db-scaling.md`](db-scaling.md) §3).
- [ ] `NO_PROXY` → master.yaml'daki sonek listesi (son bilinen canlı değer boş): listedeki iç hedefler artık vekile
      girmeden **doğrudan** gider. Egress kuralları buna izin veriyor mu?
- [ ] `CORS_ALLOWED_ORIGINS` → master.yaml'daki köken (son bilinen canlı değer boş).
- [ ] Vekil host/port, `whoisEnabled=false`, ingress host/TLS secret adı: `prod-values-all-before.yaml` ile aynı mı?

### Kaynak ve küme
- [ ] Bellek **3Gi limit / 1.5Gi request** (CPU değişmedi: 500m / 2000m). Namespace kotası rollout penceresinde
      **replika + 1** pod'u kaldırmalı (tek replikada eski + yeni = 2, iki replikada 3):
  ```bash
  kubectl describe resourcequota -n "$NS"
  kubectl describe limitrange -n "$NS"
  kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" \
    -o jsonpath='{..lastState.terminated.reason}{"\n"}'     # OOMKilled geçmişi var mı?
  ```
  Kota ya da node yetmezse yeni pod `Pending` kalır ve `--atomic` zaman aşımında geri alır.
- [ ] Registry erişimi: küme `$IMAGE_REPO:v$VERSION`'ı çekebiliyor (özel paket → `imagePullSecrets`).
- [ ] `/var/log` emptyDir'i DEBUG hacmini taşıyabilir: log dosyaları toplam ≈1,2 GB ile sınırlı (FILE 500 MB, ERROR 200 MB,
      AUDIT 500 MB); chart `sizeLimit: 2Gi` ve `ephemeral-storage` 1Gi request / 4Gi limit koyar — düğümün ephemeral-storage
      payı ve namespace kotası buna yetmeli.

### Log seviyesi kararı
- [ ] Prod **DEBUG** ile koşar — bu kullanıcının **bilinçli** kararıdır; komut `--set config.logLevel=DEBUG`
      taşır. Bu bayrak düşerse prod sessizce `master.yaml`'daki INFO'ya döner. Yeniden başlatmasız alternatif:
      Ayarlar → Loglama (DB override env'i ezer).

### Uygulama içi ön kontroller (UI)
- [ ] Ayarlar → SMTP: kayıtlı bir satır var mı? Yoksa mail **env'den** (Secret'taki `SPRING_MAIL_*`) gelir ve
      Secret'ın doğru olması şarttır.
- [ ] Ayarlar → Genel: `site.monitor.system-admin.email` dolu; kurumsal CA paketi
      (`site.monitor.trust.ca-bundle-pem`) DB'de dolu (master.yaml'da `caBundlePem` yok).
- [ ] Yapılandırma sağlığı kartı yeşil.
- [ ] NetScaler / Route zaman aşımı ve gövde sınırı: yukarıdaki **"Route / NetScaler sınırları"** maddesi (≥ 960 sn, ≥ 12 MB).
      Chart'ın Ingress'i v1.0.0'dan beri 1m / 60 sn yazıyordu; 2026-11-15'ten beri 16m / 960 sn + OpenShift Route zaman aşımı.

## Sırası — tek komut

```bash
git checkout "v${VERSION}"        # chart + environments/master.yaml bu sürümün kendisi

# 1) Kuru koşu: render edilen image satırını ve ConfigMap'i okuyun (existingSecret ile Secret basılmaz)
helm upgrade --install "$REL" ./helm/site-monitor --namespace "$NS" \
  -f helm/site-monitor/values.yaml \
  -f helm/site-monitor/environments/master.yaml \
  -f "$PRIVATE_VALUES" \
  --set image.repository="$IMAGE_REPO" \
  --set image.tag="v${VERSION}" \
  --set secret.existingSecret="$SECRET" \
  --set config.logLevel=DEBUG \
  --dry-run=server | grep -E 'image:|replicas:|terminationGracePeriodSeconds|sleep [0-9]|DB_POOL_MAX|DB_POOL_MIN|NO_PROXY|CORS_ALLOWED|LOG_LEVEL|LOG_FORMAT|DB_HOST|SPRING_SESSION_STORE_TYPE|ephemeral-storage|proxy-body-size|proxy-read-timeout|haproxy.router'
# Beklenen (prod, tek pod): replicas: 1, terminationGracePeriodSeconds: 120, sleep 10, DB_POOL_MAX "30", DB_POOL_MIN "5",
# SPRING_SESSION_STORE_TYPE "jdbc", LOG_FORMAT "json" (ya da bilinçli "text"), proxy-body-size 16m, proxy-read-timeout "960",
# haproxy.router.openshift.io/timeout 960s

# 2) Gerçek dağıtım — AYNI komut, --dry-run yerine --atomic --wait --timeout
helm upgrade --install "$REL" ./helm/site-monitor --namespace "$NS" \
  -f helm/site-monitor/values.yaml \
  -f helm/site-monitor/environments/master.yaml \
  -f "$PRIVATE_VALUES" \
  --set image.repository="$IMAGE_REPO" \
  --set image.tag="v${VERSION}" \
  --set secret.existingSecret="$SECRET" \
  --set config.logLevel=DEBUG \
  --atomic --wait --timeout 10m
```

- **`--reuse-values` YOK.** Eski değerleri taşımak yerine her değer bir dosyadan gelir; sapma böyle kapanır.
- **`--atomic`**: pod 10 dk içinde hazır olmazsa helm önceki revizyona döner (Helm 4'te adı
  `--rollback-on-failure`; `--atomic` uyarıyla çalışmaya devam eder).
- İçeriği digest'le sabitlemek için: `--set image.digest=sha256:<digest>` (tag korunur, çekim digest'le yapılır;
  eski chart'larda eşdeğeri `--set image.tag="vX.Y.Z@sha256:<digest>"`).
- existingSecret kullanılmıyorsa `--set secret.existingSecret=…` yerine `-f /guvenli/yol/prod-secrets.yaml`
  (tüm `secret.*` anahtarları, **şu anki** değerleriyle).
- Rollout sırasında replika + 1 pod kısa süre birlikte koşar: izleme taramalarını tarama liderliği kirası, diğer
  işleri `scheduler_lock` / küme turları tek pod'a verir. Eski pod preStop (10 sn) + zarif kapanışla (≤ 100 sn, grace 120)
  kapanır ve kirayı hemen bırakır — İLK çok pod sürümüne geçişte değil: o dağıtımda eski pod kendi eski kapanışını kullanır
  (yukarıdaki bir kerelik bölüm). Bu pencerede çift bildirim görülürse not edin ve çift-iş dedektörünü koşun
  ([`RUNBOOK.md` → Çok pod](RUNBOOK.md#çok-pod)).
- **İki ya da daha çok replikada** `--timeout 15m` kullanın: pod'lar sırayla değişir (her biri açılışta ≤ 300 sn
  bekleyebilir); 10 dk yetmezse `--atomic` gereksiz yere geri alır. Prod çok eski bir sürümdeyse (bu listede birçok
  "bir kerelik" bölüm geçerliyse) tek pod'da da `--timeout 15m` (açılışta birçok kolon / tablo eklenir).
- **Rollout boyunca kilit kuyruğunu izleyin** (ayrı bir oturumda, 10–20 sn'de bir):
  ```sql
  SELECT pid, now() - query_start AS sure, wait_event_type, wait_event, left(query, 80) AS sorgu
    FROM pg_stat_activity WHERE wait_event_type = 'Lock' ORDER BY query_start;
  ```
  Bir `ALTER TABLE` bir dakikadan uzun bekliyorsa arkasındaki sorgular da bekliyordur: önünü tutan oturumu bulun
  (`SELECT pg_blocking_pids(<pid>);`) ve sahibiyle konuşun; gerekirse `SELECT pg_cancel_backend(<engelleyen pid>);` (yalnız
  uygulamaya ait olmayan, bilinen bir rapor / el sorgusu ise).

## Sonrası

### İlk 15 dakika
> **Günlükler TÜM pod'lardan okunur:** `kubectl logs "$DEPLOY"` yalnız BİR pod'u okur; birden çok pod varken diğerindeki
> hata görünmez. Aşağıdaki komutlar `L` ile çalışır (tek pod'da da aynen geçerli; `--prefix` satırın pod'unu yazar):
> ```bash
> L="-n $NS -l app.kubernetes.io/instance=$REL --prefix --tail=-1"
> ```
- [ ] `kubectl rollout status "$DEPLOY" -n "$NS"` tamam; `/health/readiness` 200.
- [ ] Açılış "ETKİN KONFİGÜRASYON" dökümü (her pod için; `kubectl logs $L | grep -A200 'ETKİN KONFİGÜRASYON'`):
      `maximum-pool-size = 30`, `NO_PROXY` dolu, vekil host dolu, "RDAP istemcisi proxy üzerinden" satırı,
      `site.monitor.secret-key = configured`, `LOG_LEVEL = DEBUG`, sürüm = `$VERSION`.
- [ ] Nav sürüm çipi `$VERSION`; Sistem Sağlığı → Sürüm & Dağıtım'da `env=prod` ve yeni helm revizyonu.
      Ortam adı önceliği: Ayarlar → Genel Ayarlar → **Ortam adı** (DB, boş değilse) > Helm `config.environmentName`
      (`APP_ENVIRONMENT`) > otomatik (pod'da `unknown`); `env=prod` görünmüyorsa önce o alana bakın — oradaki değer
      Helm değerini ezer, boşaltınca Helm değerine döner (yeniden başlatma gerekmez).
- [ ] Şema yamaları: `kubectl logs $L | grep -E 'Schema patch (applied|skipped)|Şema yamaları:'` —
      `applied` bu sürümün eklediklerini listeler; `skipped` satırları (DEBUG'ta görünür) tek tek okunur,
      beklenmeyen bir SQL hatası varsa geri almayı düşünün.
- [ ] **Geçersiz (INVALID) indeks — önce bekleyin, sonra bakın.** Ertelenmiş indeksler pod Ready olduktan SONRA arka planda
      `CREATE INDEX CONCURRENTLY` ile kurulur (aşağıdaki "Ertelenmiş indeksler" maddesi); kurulurken indeks katalogda
      `indisvalid = false` görünür — bu hata değildir. Sıra:
      1. Özet satırını bekleyin: `kubectl logs $L | grep 'Ertelenmiş indeksler:'` → `Ertelenmiş indeksler: N kuruldu, …`
         (büyük tabloda dakikalar sürer; her şey zaten geçerliyse satır DEBUG düzeyindedir).
      2. Kurulmakta olanı görün — burada görünen indeks **ASLA düşürülmez**:
         `SELECT p.pid, c.relname AS tablo, i.relname AS indeks, p.phase FROM pg_stat_progress_create_index p
          JOIN pg_class c ON c.oid = p.relid LEFT JOIN pg_class i ON i.oid = p.index_relid;`
      3. Ancak ondan sonra: `SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid WHERE NOT i.indisvalid;`
         → boş olmalı.
      - `<ad>_ccnew` / `<ad>_ccold` (`_ccnew1` …) yarıda kalmış `REINDEX CONCURRENTLY` kalıntısıdır — indeks bakımı işi kendisi
        düşürür (açılıştan ~3 dk sonraki kalıntı taraması ya da 04:40 gece koşusunun başı); elle düşürmeyin.
      - Ertelenmiş katalogdaki bir indeks (ör. `idx_act_alert`, `idx_ae_domain_id`, `idx_dnsr_pending`, `idx_portc_fail`,
        `idx_nl_te_channel`) INVALID kaldıysa bir sonraki açılış onu kendisi düşürüp yeniden kurar — elle müdahale gerekmez.
        Acilse ve 2. adımda GÖRÜNMÜYORSA: `DROP INDEX CONCURRENTLY <ad>;` ve TEK pod'u yeniden başlatın.
      - **İstisna — `ux_…` tekil indeksler:** INVALID / eksik kalmalarının nedeni çift satırdır; düşür-yeniden başlat döngüye
        girer. Önce çiftleri giderin ("İlk çok pod sürümüne geçiş" / "Çok pod Sürüm 2a" bölümlerindeki sorgular), sonra TEK
        pod'u yeniden başlatın.
- [ ] **Çok pod sürüm 1'in tekil indeksleri** (açılıştan ~5 dk sonra) — ikisi de dolu dönmeli:
      `SELECT to_regclass('ux_push_eventless_key_user'), to_regclass('ux_noe_one_ongoing');`
      `ux_push_eventless_key_user` boşsa: günlükte `kubectl logs $L | grep ux_push_eventless_key_user` (CONCURRENTLY kurulum
      çift satırla düştü) → "İlk çok pod sürümüne geçiş" bölümündeki tekilleştirme UPDATE'i, sonra tek pod'u yeniden
      başlatın (ertelenmiş kurucu açılışta yeniden dener). `ux_noe_one_ongoing` boşsa: `kubectl logs $L | grep -i
      'noe-ongoing\|NetworkOutageOngoingDedupe'` — iş saatlik yeniden dener (pod başına en çok 24 deneme).
- [ ] Sayfa dosyaları taşındı (RUNBOOK "Yuvarlanan dağıtımda sayfa dosyaları"):
      `kubectl exec -n "$NS" <pod> -- cat /app/frontend/carry-report.json` → `included` dağıtımdan önce çalışan sürümü
      içeriyor ya da o sürümden beri arayüz değişmedi (`carried: 0` o zaman doğrudur) ve
      `curl -sI https://<host>/boot-guard.js | grep -i cache-control` → `no-store`.
- [ ] **Çok pod Sürüm 3-1** (ilk kez alındıysa): yukarıdaki ["Çok pod Sürüm 3-1 öncesi / sonrası kontroller"](#çok-pod-sürüm-3-1-öncesi--sonrası-kontroller--bir-kerelik)
      → **Sonrası** maddeleri (tablolar, kuşak satırı, Küme kartı doğrulaması, kanaryalar).
- [ ] **Çok pod Sürüm 3-3** (ilk kez alındıysa): yukarıdaki ["Çok pod Sürüm 3-3 — bir kerelik"](#çok-pod-sürüm-3-3--bir-kerelik)
      → **Sonrası** maddeleri (iki tablo kuruldu, ana anahtar kapalıyken iz yok, taramalar liderde).
- [ ] **Çok pod Sürüm 3-4** (ilk kez alındıysa): yukarıdaki ["Çok pod Sürüm 3-4 — bir kerelik"](#çok-pod-sürüm-3-4--bir-kerelik)
      → **Sonrası** maddeleri (iki tablo kuruldu, anahtar kapalıyken iz yok, sertifika taramaları bugünkü gibi).
- [ ] **Çok pod Sürüm 2b:** Sistem Sağlığı → Kendi kendini izleme → "Saat uyumu" Sağlıklı (pod saatleri arası fark < 5 sn); Zamanlayıcı ve
      yürütücüler → Küme kartında tarama lideri dolu; Heartbeat → "Pod'lar" kartında "sessiz" pod yok.
- [ ] **Çok pod Sürüm 2a** (açılıştan ~5 dk sonra): her pod'un günlüğünde bir kez `Önbellek yolu çalışıyor`
      (`kubectl logs $L | grep "Önbellek yolu"` — `yoklanamadı` / `yayını başarısız` satırı olmamalı); yeni tablolar ve
      indeksler dolu dönmeli:
      `SELECT to_regclass('cache_bus'), to_regclass('rate_limit_counters'), to_regclass('ux_audit_seq'), to_regclass('ux_der_mon_exp_thr'), to_regclass('idx_lir_ip_reported');`
      `ux_push_eventless_key_user` bu sürümden sonra da boşsa yukarıdaki "Çok pod Sürüm 2a öncesi kontroller" (a) / (b).
- [ ] **Ertelenmiş indeksler (2026-10-08):** filtre indeksleri (`DeferredIndexBuilder.CATALOG` — uptime_checks, audit_log,
      activity_log, alert_events, push / bildirim günlükleri, rollup'lar…) açılışta DEĞİL, pod Ready olduktan sonra arka
      planda `CONCURRENTLY` kurulur; readiness beklemez, büyük tabloda dakikalar sürebilir (sorgular o sırada indekssiz,
      eskisi gibi çalışır). İlerleme: `grep -E 'deferred index built|Ertelenmiş indeks'`; özet satırı
      `Ertelenmiş indeksler: N kuruldu …`. Yarıda kalan (pod öldü) INVALID indeksi bir sonraki açılış kendisi düşürüp
      yeniden kurar — elle müdahale gerekmez. Oturum `application_name = sitemonitor-deferred-index` ile görünür.

### Duman testi (sırları da çözdürür)
- [ ] Yerel admin girişi + bir LDAP kullanıcısı girişi; Ayarlar → LDAP test-bind.
- [ ] Ayarlar → SMTP → test e-postası gerçekten gelir.
- [ ] Özel başlık sırrı taşıyan bir HTTP/Keyword izlemesinde "Şimdi Kontrol Et".
- [ ] Bir senaryo (k6) koşusu; bir alan adı RDAP sorgusu (vekil üzerinden).
- [ ] Bir test alarmı → e-posta + webhook + push üçü de ulaşır.

### Kanaryalar — duman testinden SONRA (sırlar kullanılınca çözülür)
```bash
kubectl logs $L | grep -c "decrypt failed"                                         # 0 OLMALI (bütün pod'lar)
kubectl logs $L | grep -cE "Denetim izinde BOŞLUK|AUDIT fallback"                  # 0 olmalı
kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" \
  -o custom-columns=POD:.metadata.name,RESTART:.status.containerStatuses[0].restartCount,SEBEP:.status.containerStatuses[0].lastState.terminated.reason
                                                                                   # her pod RESTART 0, SEBEP <none> (OOMKilled yok)
```
- `decrypt failed` > 0 → anahtar değişmiştir: **hemen** [Geri alma](#geri-alma) ya da önceki anahtarı Secret'a
  geri koyup `kubectl rollout restart`. Sırları yeniden girmek son çaredir (RUNBOOK).

### İlk 24 saat
- [ ] **Geri alma penceresi (24 sa):** eski sürümün okuyamadığı / kaydederken sildiği kayıtları bu sürede açtırmayın —
      anahtar kelime çoklu kural / içerik değişimi, veritabanı sorgusu akıllı kuralları (ANOMALY / FROZEN), sayfa hızı tür
      bütçeleri / zamanlama, kanal raporu şablonu / rapor alanları, alarm iletimi. Prod bu özelliklerin sürümünden eskiyse
      takımlara "yarından itibaren" deyin.
- [ ] `restartCount` 0, `OOMKilled` yok; bellek çalışma kümesi < limitin %85'i
      (`kubectl top pod -n "$NS"`); aşıyorsa RUNBOOK → Bellek.
- [ ] 5xx oranı, sweep süreleri (Sistem Sağlığı), Bildirim Geçmişi'nde FAILED artışı yok, push outbox birikmiyor,
      Postgres bağlantı sayısı `max_connections`'ın altında rahat.
- [ ] **Denetim zinciri (açılıştan ~15 dk sonra):** `SELECT id, seq, event_time, detail FROM audit_log WHERE event_type = 'AUDIT_CHAIN_RESTART';`
      → etkilenen ortamda TEK satır (`prev_hash = 'GENESIS'`); TÜM pod'ların günlüğünde bir kez
      `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep "Denetim zinciri YENİDEN BAŞLATILDI"`.
      ~1 saat içinde `SELECT to_regclass('ux_audit_seq');` dolu (değilse günlükte `ux_audit_seq` satırına bakın — eski pod
      yazıyorsa ertelenir, 3 denemeden sonra bir sonraki açılış kurar). Denetim Logu → "Bütünlüğü doğrula": "Zincir sağlam"
      + "Zincir … tarihinden itibaren doğrulandı — öncesindeki N kayıt …". Yeni bir denetim yazımının planı (isteğe bağlı,
      salt okunur): `EXPLAIN SELECT * FROM audit_log WHERE seq IS NOT NULL ORDER BY seq DESC LIMIT 1;` → `Index Scan Backward
      using idx_audit_seq`, Sort YOK.

## Çok pod (1 → 2 replika)

> Çok pod sürüm 1 (2026-10-21). Prod'u iki pod'a almak **iki ayrı dağıtımdır**: önce yeni sürüm TEK pod'la dağıtılıp
> doğrulanır, sonra AYNI imajla yalnız replika sayısı değişir. Sürüm değişikliği ile replika artışı aynı `helm upgrade`'de
> yapılmaz (iki yeni sürüm pod'u aynı anda açılıp açılış tohumlamasında yarışır). İşleyiş, devir süreleri ve kilitler:
> [`RUNBOOK.md` → Çok pod](RUNBOOK.md#çok-pod).

### 0. Önce staging
- [ ] Staging (`environments/release.yaml`) sabit **2 replika**, HPA kapalı koşuyor; yeni sürüm orada en az 24-48 saat
      koştu ve çift-iş dedektörü her gün temiz (aşağıdaki 4. adım, staging veritabanına karşı).
- [ ] HPA kaldırıldıktan sonra staging gerçekten 2 pod: `kubectl get deploy,hpa -n <staging-ns>` → Deployment `2/2`, HPA
      yok. Eski HPA'nın büyüttüğü sayı kaldıysa (Helm 4 sunucu tarafı uygulamada alan sahipliği HPA'da kalabilir):
      `kubectl scale deploy/<ad> -n <staging-ns> --replicas=2`; HPA nesnesi durduysa `kubectl delete hpa/<ad> -n <staging-ns>`.
- [ ] (Önerilen) Yeni imajla iki pod duman testi koşuldu: `SMOKE_IMAGE=<imaj> bash scripts/multipod-smoke.sh`
      (Docker; tek lider, A'da açılan oturum B'de geçerli, lidere SIGTERM → devir ≤ 40 sn ve geri, Sürüm 3-1'den beri her
      devirden sonra kalıcı değerlendirme durumu doğrulaması 0 uyuşmazlık + devralınan satırlar, çift iş yok).

### 1. Ön koşullar (P1-P5) — her biri kanıtıyla
- [ ] **P1 — Her node'dan aynı çıkış.** Pod'ların koşabileceği her node'da vekil (RDAP), SMTP, LDAP / AD, push ağ
      geçidi ve doğrudan kontrol edilen iç hedefler erişilebilir:
      ```bash
      NS="$NS" REL="$REL" TARGETS="<ldap-host>:636 <push-host>:443 <iç-hedef>:443" \
        TLS_TARGETS="<ldap-host>:636 <push-host>:443 <envanter-alanı>:443" \
        bash scripts/multipod-egress-check.sh <node-1> <node-2> <node-3>      # çıkış kodu 0 olmalı
      ```
      Bir node başarısızsa: kural düzeltilir ya da pod'lar sağlam node'lara sabitlenir (`master.yaml` → `nodeSelector` /
      `affinity`). Bu yapılmadan ikinci pod açılmaz — ilk devirde toplu "kesinti" alarmı ya da sessiz posta kaybı olur.
      Her TLS hedefi her node'da `TLS OK` ve `veren` node'dan node'a aynı olmalı (düz metin hedefleri — ör. SMTP 25 —
      `TLS_TARGETS`'a koymayın; verilmezse `TARGETS` kullanılır).
- [ ] **P2 — Saat.** Egress betiğinin yazdığı node saatleri (`saat <epoch>`) birbirinden ve DB saatinden
      (`SELECT extract(epoch from now());`) en çok 1-2 sn farklı.
- [ ] **P3 — DB bağlantıları.** `SHOW max_connections;` ≥ `3 × dbPoolMax + 25` (2 replika + rollout'ta 1 ek pod).
      `dbPoolMax` 30 → ≥ 115 (pratikte 120); `max_connections` 100 ise `dbPoolMax: "25"` (3 × 25 + 25 = 100).
      PgBouncer varsa kipi `session` (DBA'ya sorun; `transaction` kipi uyumsuz). Formül: [`db-scaling.md`](db-scaling.md) §3.
- [ ] **P4 — Kota.** `kubectl describe resourcequota -n "$NS"` → 3 pod sığar (prod: 3 × 1.5Gi / 500m request,
      3 × 3Gi / 2 CPU limit); en az bir node'da yeni pod'a yer var.
- [ ] **P5 — Prometheus.** Kazıma `role: pod` ile pod başına (Service üzerinden değil); iki pod'da
      `up{job="site-monitor"}` iki seri; `sum(sitemonitor_sweep_leader) == 1` (iş ölçümleri belirteçli
      `/metrics/sitemonitor` ucundadır — belirteç yoksa liderliği Sistem Sağlığı'ndan okuyun).

### 2. Yeni sürüm TEK pod'la
- [ ] Yukarıdaki "Sırası — tek komut" ile, `replicaCount: 1` (master.yaml'ın bu sürümdeki değeri) dağıtıldı ve
      "Sonrası" kontrolleri temiz. Tek pod davranışı değişmez; yeni olan: grace 120 sn, preStop 10 sn.

### 3. Replika 1 → 2 (AYRI commit + `helm upgrade`, aynı imaj)
- [ ] `environments/master.yaml`: `replicaCount: 2`, `podDisruptionBudget.enabled: true` (`minAvailable: 1`),
      `config.dbPoolMax` P3'e göre. `topologySpreadConstraints` yalnız ≥ 3 zamanlanabilir node varsa açılır
      (`matchLabelKeys: ["pod-template-hash"]`, Kubernetes ≥ 1.27; daha az node'da `whenUnsatisfiable: ScheduleAnyway`).
      `autoscaling.enabled: false` kalır. `config.sessionStoreType` `jdbc` (değilse `helm template` reddeder).
- [ ] Kuru koşu: `--dry-run=server` çıktısında `replicas: 2`, `PodDisruptionBudget`, `SPRING_SESSION_STORE_TYPE: "jdbc"`,
      `terminationGracePeriodSeconds: 120`, preStop `sleep 10`.
- [ ] Aynı komut, aynı `image.tag` (sürüm DEĞİŞMEZ), `--atomic --wait --timeout 15m`.

### 4. Sonrası (iki pod)
- [ ] `kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" -o wide` → iki pod Ready, tercihen farklı node'larda.
- [ ] Sistem Sağlığı → `session_store: jdbc`; Zamanlayıcı ve yürütücüler → Küme kartı: "Tarama lideri" TEK pod adı (sayfayı
      birkaç kez yenileyin — yanıtlayan pod değişse de lider adı aynı kalmalı; "Lider mi: Evet" yalnız o pod yanıtlayınca).
- [ ] Heartbeat → "Pod'lar" kartı: iki pod "canlı", "sessiz" yok; Sertifika taraması kartı son koşuyu ve koşturan pod'u gösterir
      (hangi pod yanıtlarsa aynı).
- [ ] Grafana: `sum(sitemonitor_sweep_leader) == 1`; Sistem Sağlığı → Metrikler sayfasında iki canlı pod.
- [ ] Giriş yapın, birkaç sayfa gezin: oturum düşmüyor (istekler iki pod'a dağılır).
- [ ] Kanaryalar iki pod'da da temiz (`kubectl logs $L …`, yukarıda); `kubectl logs $L | grep "Tarama liderliği"` →
      bir pod "bu pod'da", diğeri sessiz ya da "başka pod'a geçti".
- [ ] Bir test alarmı → e-posta + push **birer kez** gelir.
- [ ] Bir hafta boyunca her gün çift-iş dedektörü (salt okur):
      ```bash
      PGHOST=<db-host> PGDATABASE=<db> PGUSER=<kullanıcı> PGPASSWORD=… bash scripts/multipod-smoke.sh dup-check
      ```
      `DUP_TOTAL=0` ve `STUCK_TOTAL=0` beklenir; tek tük kontrol çifti (hatadan sonraki doğrulama kontrolü) normaldir —
      satırların anlamı: [`RUNBOOK.md` → Çok pod](RUNBOOK.md#çok-pod).
- [ ] (İsteğe bağlı) Devir provası, düşük trafikli bir saatte: lider pod'u silin (`kubectl delete pod -n "$NS" <lider>`)
      → diğer pod ≤ ~35 sn'de lider olur, izleme kesintisiz devam eder. Sürüm 3-1'den beri: yeni lider pod yanıtlarken
      Küme kartı → "Değerlendirme kaydı" → "devralınan (kuşak N)" satırı dolu ve ~10 dk içinde "Kalıcı değerlendirme
      durumu" yeni kuşakta yine "uyuşuyor" (aradaki "eşitleniyor" turu normal).
- [ ] **Çok pod Sürüm 3-1 — yan işler takipçide:** Küme kartı → "Yanıtlayan pod" → "Yan işler": lider pod yanıtlarken
      "başka canlı pod var" (ya da "son bakışta başka canlı pod vardı"), takipçi yanıtlarken "yalnız tarama lideri bakar";
      her iki pod'da "lider erteleme açık"; ilk saat başından sonra lider pod'da "ertelendi" sayacı > 0 ve Sertifika
      taraması kartında saatlik turu koşturan pod çoğunlukla takipçi. Kümenin tamamı: dedektörün bölüm 0b'si (turların son
      sahiplenen pod'u — `round:cert-hourly`, `round:cert-stale`, `round:tls-profile` çoğunlukla takipçide; `round:<tur>:done`
      satırları turu son BAŞARIYLA bitiren pod — lider yalnız buna bakarak bırakır). Grafana "Kurum ölçülerini yayan pod"
      ≥ 1 (lider `sitemonitor_exporter_org_families` 0, takipçi 1).

### 5. Geri dönüş (2 → 1)
- [ ] `master.yaml`: `replicaCount: 1` **ve** `podDisruptionBudget.enabled: false` (tek replikada `minAvailable: 1`
      node drain'i süresiz bloke eder), aynı komut — ya da `helm rollback "$REL" <2. adımdaki revizyon>`.
      Veri ve şema değişmez; oturumlar JDBC'de kalır.

## k6 sürüm geçişi (0.49 → 2.3)

Bu sürümden (Yayın B + C, 2026-10-30) beri imajda tek k6 var: `/usr/bin/k6` = v2.3.0; 0.49 imajdan çıktı ve 2.0'dan eski bir
k6 "desteklenmiyor" olarak koşmaz. Senaryo kontrolleri dağıtımla birlikte 2.3'e geçer. Ayrıntı: RUNBOOK → "k6 sürüm geçişi
(0.49 → 2.3)".

### Öncesi
- [ ] Gölge tarama yapıldı mı? 20.172.x (Yayın A) prod'da koşup uyumluluk taraması orada bitirildiyse sorun yok. Yapılmadıysa
      bu sürüm 2.3'e TARAMASIZ geçirir (0.49 olmadığı için tarama artık 0.49 ↔ 2.3 karşılaştıramaz) — önerilen: önce
      20.172.x'i dağıtıp taramayı orada koşmak; değilse bu riski bilerek kabul edin ve ilk saati yakından izleyin.
- [ ] Dağıtım bitene kadar senaryo betiği düzenlenmeyecek (yeni pod'da kaydedilen `?.` / `??` / `{...}` eski 0.49 pod'unda
      sözdizimi hatası verir).

### Dağıtımdan hemen sonra
- [ ] Bütün pod'larda `[K6] ✅ k6 bulundu — sürüm v2.3.0 (…)`; `desteklenmiyor` / `k6 bulunamadı` satırı YOK. Parantezdeki
      yol: Yayın A'da "Adayı etkin yap" yapıldıysa prod'da **`(/opt/k6-next/k6)`** (etkin ayar BİLEREK korunur; bu imajda
      `/usr/bin/k6`'ya sembolik bağ = 2.3), yapılmadıysa `(k6)`:
      `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep '\[K6\]'`
- [ ] Dağıtım bittikten ≤ ~10 dk sonra tek pod'da `[K6] Ayar normalleştirmesi tamamlandı — …` ya da
      `… değiştirilecek eski yedek / aday yolu yok` (nişan `2026-10-30-k6-settings-normalize`; yalnız yedek / aday yolunu
      sıfırlar, etkin ayara dokunmaz):
      `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep 'Ayar normalleştirmesi'`
- [ ] Ayarlar → Platform → k6 motoru: Etkin = v2.3.0 "Çalışıyor" (yol `/opt/k6-next/k6` ya da `k6`); Yedek ve Aday
      "Tanımlı değil" (elle başka yol girilmediyse); "Yedeğe geri dön" kapalı; "Desteklenen en eski k6 sürümü v2.0.0".
- [ ] İlk saat: yeni kontrol satırlarında `k6 v2.3.0`; senaryo alarm sayısı ve "Senaryo yavaş" alarmları önceki günle aynı.
      Yeni TLS / 403 hataları → RUNBOOK'taki "Gerileme" maddeleri (TLS kaçışı, User-Agent) aynen uygulanır.

### Geri alma
- [ ] **20.172.x'e** `helm rollback`: `/usr/bin/k6` yeniden 0.49 olur. Etkin ayar `/opt/k6-next/k6` ise (Yayın A'da geçiş
      yapıldıysa) eski imajda GERÇEK 2.3 koşmaya devam eder — bir şey yapmak gerekmez. Etkin ayar `k6` ise senaryo kontrolleri
      0.49 ile koşar ve bu sürümden sonra modern sözdizimiyle kaydedilen betikler hata verir; 2.3'te kalmak için 20.172.x'te
      k6 motoru → **Adayı etkin yap** (oradaki varsayılan aday gerçek 2.3).
- [ ] **Yayın A'dan eski bir sürüme:** ÖNCE Ayarlar'da `site.monitor.scripted.k6-bin` = `k6` (ayar `/opt/k6-next/k6` ise —
      eski imajda o yol yoktur, bütün senaryo kontrolleri "k6 bulunamadı" ile atlanır), SONRA `helm rollback`.
- [ ] Not: `/opt/k6-next/k6` sembolik bağı, kayıtlı bir `/opt/k6-next/k6` değerini ÖNCE taşıyan bir sürüme dek imajda kalır;
      bağı kaldıran bir sürüm bu kayıtlı değere bakmalıdır (normalleştirme nişanına değil).

## k6 sürüm geçişi (2.3 → 2.4, aday ikili)

> **TARİHÇE — yalnız 20.212 – 20.217 sürümleri için geçerlidir.** 2026-11-20'deki terfi sürümünden beri imajda aday ikili
> yoktur ve etkin k6 2.4.0'dır; güncel sürüme geçerken aşağıdaki ["k6 2.4 terfisi"](#k6-24-terfisi-230-imajdan-çıktı)
> bölümünü uygulayın. Bu bölümdeki "Geçiş" adımları, terfi sürümüne geçmeden ÖNCE hâlâ 20.212 – 20.217 koşan bir ortamda
> uyumluluk taraması yapmak için kullanılır.

20.212.0'dan (2026-11-16) 20.217.x'e dek imajda İKİ k6 vardı: **etkin** `/usr/bin/k6` = v2.3.0 (değişmedi) ve **aday**
`/opt/k6-candidate/k6` = v2.4.0. `site.monitor.scripted.k6-bin-candidate` varsayılanı bu yoldu. O sürümlerin dağıtımı senaryo
kontrollerini DEĞİŞTİRMEZ; 2.4.0'a geçiş aşağıdaki adımlarla, dağıtımdan sonra elle yapılırdı. Trivy'nin 2.3.0 ikilisinde
gösterdiği 6 HIGH bulgu (go1.26.8, golang.org/x/net v0.58.0) o sürümlerde listelenmeye devam etti; 2. adımda (terfi sürümü,
2026-11-20) kapandı. Ayrıntı: RUNBOOK → "k6 sürüm geçişi (2.3 → 2.4, aday ikili)".

### Öncesi
- [ ] Prod'da k6 motoru → Ayarlar kartında "Aday ikili yolu" BOŞ görünüyorsa veritabanında `none` kayıtlı olabilir
      (biri boşaltıp kaydetmiş): `SELECT setting_value FROM app_settings WHERE setting_key = 'site.monitor.scripted.k6-bin-candidate';`
      → `none` ise dağıtımdan sonra alana `/opt/k6-candidate/k6` yazıp kaydedin (varsayılan, kayıtlı değeri ezmez).
- [ ] `site.monitor.scripted.k6-bin` değerini not edin (`k6` beklenir; `/opt/k6-next/k6` de olur — ikisi de bu imajda 2.3.0).

### Dağıtımdan hemen sonra
- [ ] Bütün pod'larda `[K6] ✅ k6 bulundu — sürüm v2.3.0 (…)` VE `[K6] aday k6 — sürüm v2.4.0 (/opt/k6-candidate/k6)`;
      `desteklenmiyor` / `bulunamadı` satırı YOK:
      `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep '\[K6\]'`
- [ ] Ayarlar → Platform → k6 motoru: Etkin = v2.3.0 "Çalışıyor" (Go sürümü: go1.26.8), Aday = v2.4.0 "Çalışıyor"
      (Go sürümü: go1.26.11); hiçbir motor satırında "kaçışları yok sayar" uyarısı yok; "Adayı etkin yap" AÇIK (dağıtım
      bitmişse — başka sürüm koşan pod varken kapalıdır).

### Geçiş (dağıtım bittikten sonra, mesai içinde)
- [ ] k6 motoru → yan etkili betikleri (gerçek işlem yapan, e-posta / SMS tetikleyen) **Tarama dışı** listesine ekleyin → kaydet.
- [ ] **Uyumluluk taramasını başlat** → bitmesini bekleyin (her etkin senaryo aday ile bir kez koşar; geçmişe satır, alarm,
      bildirim yazılmaz).
- [ ] Sonuçlarda **Gerileme (REGRESSION)** ve **Yeni hata (NEW_FAIL)** satırlarını tek tek inceleyin; "Dalgalı" satırları
      "Yeniden tara" ile doğrulayın. Bilinen 2.4 farkı: `default()` hiç bitmeyen bir Promise döndüren betik 2.4'te
      `did not finish …` ile ERROR olur (2.3'te PASS) — betiği düzeltin (Promise'i bekleyin ya da döndürmeyin).
- [ ] Gerileme yoksa (ya da hepsi kabul edildiyse) **Adayı etkin yap** → onay penceresindeki hazırlık özeti "temiz" olmalı.
      Sonuç: `k6-bin` = `/opt/k6-candidate/k6`, yedek = eski etkin yol (`k6`); diğer pod'lar 10 sn içinde geçer.
- [ ] Hemen ardından bir senaryo izlemesinde **Şimdi kontrol et** → kontrol geçmişindeki yeni satır `k6 v2.4.0`; ilk saat
      senaryo alarm sayısı ve "Senaryo yavaş" alarmları önceki günle aynı.
- [ ] Sorun görürseniz k6 motoru → **Yedeğe geri dön** (yeniden dağıtım yok; etkin yeniden 2.3.0).

### Geri alma
- [ ] **Geçiş YAPILDIYSA ve 20.211.x'e `helm rollback` gerekiyorsa: ÖNCE k6 motoru → "Yedeğe geri dön", SONRA `helm rollback`.**
      Doğrulandı: 20.211.0 imajında `/opt/k6-candidate/k6` YOK. Kayıtlı `k6-bin` = `/opt/k6-candidate/k6` ile geri dönülürse
      etkin ikili "k6 bulunamadı" olur → senaryo taraması hiç koşmaz (her turda `[K6] Sentetik izleme YÜRÜTÜLMÜYOR — k6
      bulunamadı …` uyarısı), kontrol satırı yazılmaz, alarm açılmaz / kapanmaz; "Şimdi kontrol et" ve form "Test" "k6
      bulunamadı" der. Unutulduysa 20.211.0'da k6 motoru → "Yedeğe geri dön" yine çalışır (yedek = eski etkin yol, o imajda var).
- [ ] Geçiş YAPILMADIYSA (`k6-bin` = `k6`) geri alma k6 için güvenlidir; 20.211.0 aday varsayılanını bilmez: aday yolu kayıtlı DEĞİLSE aday "tanımlı değil" görünür; kayıtlıysa (ör. "Öncesi" adımında `none` yerine yol yazıldıysa) "Bulunamadı" görünür — zararsızdır, hiçbir izleme o ikiliyi koşmaz.

## k6 2.4 terfisi (2.3.0 imajdan çıktı)

Prod **≤ 20.217.x** ise geçerlidir (2026-11-20; k6 2.3 → 2.4 geçişinin 2. adımı). Bu sürümden beri imajda TEK k6 ikilisi
var: `/usr/bin/k6` = **v2.4.0**. k6 2.3.0 imajdan çıktı, imajda aday ikili yok; `/opt/k6-candidate/k6` ve `/opt/k6-next/k6`
etkin ikiliye sembolik bağdır. **Dağıtımdan sonra her ortam 2.4.0 koşar** — 1. adımda "Adayı etkin yap" yapılmış olsun
olmasın — ve imajda karşılaştıracak ya da "Yedeğe geri dön" ile dönülecek bir 2.3.0 YOKTUR. Neden şimdi: yayın Trivy
kapısında yeni bir bulguyla durdu (CVE-2026-97054, `usr/bin/k6` — k6 2.3.0 / go1.26.8); istisna eklemek yerine terfi
seçildi. Ayrıntı: RUNBOOK → "k6 sürüm geçişi (2.3 → 2.4, aday ikili)" → "2. adım — terfi".

### Öncesi (mevcut sürümde, dağıtımdan ÖNCE)
- [ ] **[ENGEL] Prod 20.212 – 20.217 ise (imajında 2.4.0 adayı var) uyumluluk taramasını ŞİMDİ koşun:** Ayarlar → Platform →
      k6 motoru → yan etkili betikleri (gerçek işlem yapan, e-posta / SMS tetikleyen) **Tarama dışı** listesine ekleyin →
      **Uyumluluk taramasını başlat** → bitmesini bekleyin. **Gerileme (REGRESSION)** ve **Yeni hata (NEW_FAIL)** satırlarını
      tek tek inceleyip kapatın (betik sahibine düzelttirin; TLS için GODEBUG kaçışı, WAF için User-Agent — RUNBOOK "Sonraki
      k6 yükseltmesi" → 4. madde). "Dalgalı" satırları "Yeniden tara" ile doğrulayın. "Adayı etkin yap"a basmak ŞART DEĞİL —
      önemli olan gerilemelerin dağıtımdan önce kapanmasıdır; bu sürümden sonra bu taramayı yapacak eski ikili kalmaz.
- [ ] Aday satırı "Tanımlı değil" görünüyorsa (alan bir kez boşaltılmış, veritabanında `none` kayıtlı) taramadan önce "Aday
      ikili yolu" alanına `/opt/k6-candidate/k6` yazıp kaydedin (yalnız 20.212 – 20.217'de; terfi sürümünde bu yol aday DEĞİLDİR).
- [ ] **Prod ≤ 20.211.x ise** imajında 2.4.0 adayı yoktur, tarama yapılamaz: ya önce 20.217.x'i ara sürüm olarak dağıtıp
      taramayı orada koşun, ya da taramasız geçişi kabul edin (aşağıdaki bilinen fark + ilk saat izleme).
- [ ] **Bilinen davranış farkı — betik sahiplerine duyurun:** `default()` hiç bitmeyen (settle olmayan) bir Promise
      döndüren betik 2.4'te `did not finish: it is still awaiting an operation that never completed` ile **ERROR** olur
      (2.3'te PASS). Düzeltme: Promise'i `await` edin ya da döndürmeyin. Tarama bunu REGRESSION gösterir. Diğer ölçülen
      farklar karar değiştirmez (RUNBOOK'taki liste).
- [ ] Mevcut ayarları not edin (geri alma için):
      ```sql
      SELECT setting_key, setting_value FROM app_settings
       WHERE setting_key IN ('site.monitor.scripted.k6-bin', 'site.monitor.scripted.k6-bin-rollback',
                             'site.monitor.scripted.k6-bin-candidate');
      ```
      `k6-bin` beklenen değerler: satır yok / `k6`, `/opt/k6-next/k6` ya da (1. adımda geçiş yapıldıysa)
      `/opt/k6-candidate/k6` — üçü de terfi imajında 2.4.0'dır ve dağıtım bu değere DOKUNMAZ.
- [ ] Dağıtım sürerken senaryo betiği düzenlemeyin ve k6 motorunda "Adayı etkin yap" / "Yedeğe geri dön" kullanmayın
      (başka sürüm koşan pod varken zaten kapalıdır).

### Dağıtımdan hemen sonra
- [ ] BÜTÜN pod'larda `[K6] ✅ k6 bulundu — sürüm v2.4.0 (…)`; `[K6] aday k6 …`, `desteklenmiyor` ya da `k6 bulunamadı`
      satırı YOK. Parantezdeki yol kayıtlı etkin ayardır: `(k6)`, `(/opt/k6-next/k6)` ya da `(/opt/k6-candidate/k6)` — üçü de
      aynı 2.4.0 ikilisi:
      `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep '\[K6\]'`
- [ ] Dağıtım bittikten ≤ ~10 dk sonra tek pod'da ayar normalleştirmesinin 2. geçişi:
      `[K6] Ayar normalleştirmesi tamamlandı — … [geçiş 2026-11-20-k6-24-promotion-normalize]` ya da
      `… değiştirilecek eski yedek / aday yolu yok … [geçiş 2026-11-20-k6-24-promotion-normalize]`
      (nişan `schema_patch_markers` `2026-11-20-k6-24-promotion-normalize`; yalnız yedek ∈ {`k6`, `/usr/bin/k6`,
      `/opt/k6-next/k6`, `/opt/k6-candidate/k6`} ve aday = `/opt/k6-candidate/k6` kayıtlarını siler, ETKİN ayara dokunmaz):
      `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep 'Ayar normalleştirmesi'`
- [ ] Ayarlar → Platform → k6 motoru: Etkin = v2.4.0 "Çalışıyor" (Go sürümü: go1.26.11); Yedek ve Aday "Tanımlı değil"
      (elle başka bir yol girilmediyse); "Adayı etkin yap" ve "Yedeğe geri dön" kapalı — beklenen.
- [ ] Bir senaryo izlemesinde **Şimdi kontrol et** → kontrol geçmişindeki yeni satır `k6 v2.4.0`. İlk saat: senaryo alarm
      sayısı ve "Senaryo yavaş" alarmları önceki günle aynı; yeni ERROR'larda "did not finish" arayın (bilinen fark).
- [ ] Release koşusunda Trivy kapısı geçti. Terfi anında `usr/bin/k6` için istisna yoktu; 2026-12-23'ten beri k6 2.4.0'ın
      4 Go CVE'si için `.trivyignore.yaml`'da son tarihli (2027-01-31) bir istisna bloğu var (yukarıda "Kapsam ve sürüm").

### Geri alma
- [ ] **Hedef 20.212 – 20.217:** o imajlarda `/usr/bin/k6` = 2.3.0, `/opt/k6-candidate/k6` = gerçek 2.4.0 adayı. Kayıtlı etkin
      ayar `/opt/k6-candidate/k6` ise senaryolar 2.4.0 ile koşmaya devam eder. Etkin ayar `k6` (varsayılan) ya da
      `/opt/k6-next/k6` ise senaryolar **2.3.0'a döner** (açık CVE'li sürüm) — 2.4.0'da kalmak için geri aldıktan sonra k6
      motoru → **Adayı etkin yap**. Yedek alanı terfide sıfırlandı; orada "Yedeğe geri dön" gerekiyorsa alana `k6` yeniden
      yazılabilir. Bu sürümler Trivy kapısından yeniden YAYINLANAMAZ (CVE-2026-97054) — geri alma geçici olmalı.
- [ ] **Hedef ≤ 20.211.x ve etkin ayar `/opt/k6-candidate/k6` ise: ÖNCE Ayarlar → Genel'de `site.monitor.scripted.k6-bin` =
      `k6` yapın, SONRA `helm rollback`.** O imajlarda `/opt/k6-candidate/k6` YOK; yedek sıfırlandığı için "Yedeğe geri dön"
      sunulmaz. Yapılmazsa hedefte bütün senaryo kontrolleri "k6 bulunamadı" ile durur (kontrol satırı yazılmaz, alarm ne
      açılır ne kapanır). Terfi imajında `k6` da 2.4.0 olduğu için bu ayar değişikliği davranışı değiştirmez; hedefte `k6` =
      2.3.0'dır.
- [ ] Etkin ayar `k6` ya da `/opt/k6-next/k6` ise ≤ 20.211.x'e geri alma k6 için ek adım istemez (hedefte 2.3.0 koşar;
      20.172.x ve öncesi için "k6 sürüm geçişi (0.49 → 2.3)" → "Geri alma").

## Geri alma

**Karar ölçütü:** 15 dk içinde readiness yeşil değil **ya da** e-posta / LDAP / `decrypt failed` kanaryası
kırmızı → geri al. Tartışma sonra. Yalnız `helm rollback` (`kubectl rollout undo` değil).

**Önce — hedef sürüme göre [ENGEL] adımlar** (hedef = dönülecek sürüm):
- [ ] **Hedef < 20.186.3 ve gereksiz indeks işi koştuysa** (`SELECT patch_key FROM schema_patch_markers WHERE patch_key =
      '2026-11-06-redundant-index-cleanup';` dolu ya da günlükte `Gereksiz indeks düşürüldü`): `helm rollback`'ten ÖNCE
      [`RUNBOOK.md` → İndeks bakımı → "Geri alma — önce dizinleri kurun"](RUNBOOK.md#indeks-bakımı)'daki 15
      `CREATE INDEX CONCURRENTLY IF NOT EXISTS` deyimini `psql` ile tek tek koşun ve INVALID denetimini yapın. Yapılmazsa eski
      sürüm bu indeksleri açılışta düz `CREATE INDEX` ile kurar: yapım boyunca o tablolara yazımlar bekler (`activity_log`'da
      dakikalar), işlem içinden yazılan aktivite satırları 10 sn sonra kaybolur, geri dönen pod geç hazır olur.
- [ ] **Hedef ≤ 20.168.0:** aşağıdaki `ux_audit_seq` maddesi.
- [ ] **Kanal teknik hata raporu — veri kaybı:** hedef 20.159'dan eskiyse (anomali konu alanları, konu görselleri), 20.158'den
      eskiyse (kısaltmalı sayıların birimi `values.units`), 20.142'den eskiyse (SLA hedefi, kutucuklar, `compare` hesabı, rapor
      hedefleri), 20.136'dan eskiyse (trend bölümü) ya da 20.134'ten eskiyse (yönetici özeti, tablo bölümü): eski sürümde kanal
      raporu / şablonu **DÜZENLENMEZ** ve "son şablonu uygula" kullanılmaz — eski pod o alanları bilmez, kaydettiği rapordan ya
      da şablondan SİLER (göçler varsayılan şablonları zaten yeniden yazdı). Takımlara geri alma süresince rapor ekranını
      kullanmamalarını duyurun; yeniden ileri gidilene dek yalnız okuma / PDF indirme.
- [ ] **Alarm akışı açıksa:** hedef < 20.185 → akış yeniden RESOLVED satırı gönderir; < 20.179 → 7/24'e bildirilmeyen açık
      alarmlar yeniden OPEN gelir; < 20.173 → uç yok (404). Merkezi izleme ekibine haber verin.
- [ ] **k6:** etkin ayar (`site.monitor.scripted.k6-bin`) `/opt/k6-candidate/k6` ise (20.212 – 20.217'de "Adayı etkin yap"
      yapılmış) ve hedef ≤ 20.211.x → ÖNCE Ayarlar → Genel'de `site.monitor.scripted.k6-bin` = `k6` (o imajlarda
      `/opt/k6-candidate/k6` yok; yapılmazsa bütün senaryo kontrolleri "k6 bulunamadı" ile durur. Terfi sürümünde yedek
      sıfırlandığı için "Yedeğe geri dön" sunulmaz — "k6 2.4 terfisi" → "Geri alma"; geri alınan sürüm 20.212 – 20.217 ise
      yol yine "Yedeğe geri dön"dür — "k6 sürüm geçişi (2.3 → 2.4, aday ikili)" → "Geri alma"). Hedef 20.212 – 20.217 →
      etkin ayar `/opt/k6-candidate/k6` ise 2.4.0 koşar; `k6` / `/opt/k6-next/k6` ise senaryolar 2.3.0'a döner (orada k6
      motoru → "Adayı etkin yap" ile 2.4.0'a alın). Hedef
      20.172.x → sorun yok (etkin ayar `/opt/k6-next/k6` ise 2.3 koşar; `k6` ise 20.172.x'te k6 motoru → "Adayı etkin yap");
      hedef < 20.172 → ÖNCE `site.monitor.scripted.k6-bin` = `k6`; hedef < 20.178 → dosya okuyan senaryolar yeniden koşar
      (dosya okuma politikası eski sürümde REPORT) — "k6 sürüm geçişi (0.49 → 2.3)" → "Geri alma".
- [ ] Çok pod anahtarları açıksa (3-3, 3-4, 3-2 okuma) geri almadan ÖNCE kapatın.
- [ ] Hedef chart'ın Ingress ek açıklamaları geri gelir (2026-11-15 öncesi: 1m / 60 sn, `haproxy.router.openshift.io/timeout`
      yok); elle `oc annotate` ile verilmiş Route zaman aşımı kalır.

```bash
helm history "$REL" -n "$NS"                                   # öncekini seçin (Öncesi'nde not edilen)
helm rollback "$REL" <önceki-REVISION> -n "$NS" --wait --timeout 10m
kubectl rollout status "$DEPLOY" -n "$NS"
```

- İmaj ve değerler birlikte döner; `existingSecret` kullanıldıysa Secret'a dokunulmaz.
- Önceki revizyon `--reuse-values` dönemindense eski sapma (pool 10, boş NO_PROXY/CORS) da geri gelir — beklenen.
- Tag'e güvenmiyorsanız (`release.yml` aynı tag'i yeniden basabilir) önceki imajı digest'le sabitleyin:
  önceki sürümün tag'ini checkout edip [Sırası](#sırası--tek-komut)'ndaki komutu
  `--set image.tag="v<önceki>@sha256:<Öncesi'nde kaydedilen imageID digest'i>"` ile koşun. Digest'i etiketin
  içine yazmak **her** chart sürümünde çalışır (`repo:tag@sha256:…`); ayrı `image.digest` değeri yalnız
  v20.86.0'dan sonraki chart'larda vardır.
- **Denetim zinciri düzeltmesinden ÖNCEYE dönülüyorsa** (20.168.0 ve öncesi): `helm rollback`'ten önce (ya da hemen
  ardından) `DROP INDEX CONCURRENTLY IF EXISTS ux_audit_seq;` — eski kod her satıra seq 1 yazar; indeks varken ikinci
  yazımdan itibaren denetim kayıtları fallback dosyasına düşer. Yeniden yükseltmede iş çiftleri temizler, indeks yeniden kurulur.
- **Şema:** yamalar yalnız ekler (`ADD COLUMN` / `CREATE TABLE`, `ddl-auto=update`) → eski sürüm yeni şemada
  açılır; yeni kolonlara yazılan veri eski sürümde görünmez ama kaybolmaz. İstisna: varsayılansız `NOT NULL`
  kolon eski sürümün INSERT'ünü kırar — sürümün CHANGELOG'unda böyle bir şema notu varsa geri almadan önce okuyun.
  Çok pod sürüm 1'in iki tekil indeksi (`ux_push_eventless_key_user`, `ux_noe_one_ongoing`) geri almada kalır ve silinmez:
  eski sürümün yazımları önce "var mı?" diye bakar ve tekil ihlalini yakalar (ayrıntı: [`RUNBOOK.md` → Geri alma](RUNBOOK.md#geri-alma-rollback)).
  Çok pod Sürüm 3-1'in dört tablosu (`monitor_eval_state`, `monitor_last_status`, `monitor_eval_type_state`,
  `monitor_confirmations`) ve `round:tls-profile` satırı da kalır; eski sürüm onları hiç okumaz. Çok pod Sürüm 3-3'ün iki
  tablosu (`monitor_check_jobs`, `monitor_check_workers`), iki ayar anahtarı ve `check_queue` kendi kendini izleme satırı da
  kalır — dağıtık kontrol anahtarı açıksa geri almadan ÖNCE kapatın. Çok pod Sürüm 3-4'ün iki tablosu (`cert_sweep_runs`,
  `cert_sweep_chunks`) ve ayar anahtarı da kalır, eski kod okumaz — parçalı sertifika taraması anahtarı açıksa geri almadan
  ÖNCE kapatın (açık kalmış bir koşu satırı etkisizdir; 3-4'e dönülünce sahipsiz kapatılır).
- **Secret key bu dağıtımda değiştiyse** rollback kurtarmaz: yeni anahtarla şifrelenen girişler eski anahtarla
  çözülemez. Bu yüzden anahtar değişimi hiçbir yayınla birlikte yapılmaz.
- Son çare: DB yedeğinden geri yükleme (veri kaybı: yedekten sonraki kayıtlar) — platform ekibiyle.
