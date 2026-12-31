# Site Monitor — Operasyon Runbook'u

> Hedef kitle: prod'u işleten ekip (nöbetçi / platform). Planlı dağıtım adımları
> [`PROD_DEPLOY_CHECKLIST.md`](PROD_DEPLOY_CHECKLIST.md)'dedir; bu dosya **olay anında** ne yapılacağını anlatır.
> Prod bugün **tek pod** çalışır (dikey ölçekleme): pod'un gitmesi = tam kesinti. Çok pod sürüm 1'den (2026-10-21) beri
> iki pod desteklenir; geçiş ayrı bir adımdır ve önce ön koşullar doğrulanır — [Çok pod](#çok-pod).
>
> Değişkenler checklist'teki gibi: `REL`, `NS`, `DEPLOY`, `SECRET` (`helm list -A`'dan okunur).
> **Günlükleri her zaman TÜM pod'lardan okuyun:** `kubectl logs "$DEPLOY"` yalnız BİR pod'u okur; birden çok pod
> varken diğerindeki satır görünmez. Bu dosyadaki komutlar `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL"
> --prefix --tail=-1` biçimindedir (`--prefix` satırın hangi pod'dan geldiğini yazar; tek pod'da da aynen çalışır).

| Belirti | Bölüm |
|---|---|
| Yeni sürüm açılmıyor / geri dönmek gerekiyor | [Dağıtım](#dağıtım-rollout) · [Geri alma](#geri-alma-rollback) |
| Aynı anda çok sayıda alarm | [Alarm fırtınası](#alarm-fırtınası) |
| DB diski doluyor, sorgular yavaş | [DB dolması](#db-dolması) |
| Tablo küçük ama indeksleri çok büyük, `_ccnew` / `_ccold` indeks, "Gereksiz indeks" günlüğü | [İndeks bakımı](#indeks-bakımı) |
| E-postalar gitmiyor | [SMTP düştü](#smtp-düştü) |
| Tarayıcı uygulamanın sertifikasına uyarı veriyor | [Uygulamanın kendi sertifikası](#uygulamanın-kendi-sertifikası) |
| Yönetici giriş yapamıyor ("hesap kilitli") | [Kilitli admin hesabı](#kilitli-admin-hesabı) |
| MP… (ikinci) hesaplarla girişi kapatmak / ön ek kuralı yüzünden kimse giremiyor | [MP hesaplarıyla giriş kapatma](#mp-hesaplarıyla-giriş-kapatma) |
| `decrypt failed`, LDAP/SMTP birden bozuldu | [Secret key](#secret-key) |
| "Denetim izinde BOŞLUK" / `AUDIT fallback` logu | [Denetim fallback](#denetim-fallback) |
| Pod `OOMKilled` / sık yeniden başlıyor | [Bellek](#bellek) |
| RDAP/HTTPS `PKIX path building failed` | [Kurumsal vekil CA rotasyonu](#kurumsal-vekil-ca-rotasyonu) |
| `/metrics` dışarıdan açık mı? | [/metrics erişimi](#metrics-erişimi) |
| Grafana panosu boş / "veri yok", Prometheus kazıma ayarı | [Grafana panosu ve Prometheus](#grafana-panosu-ve-prometheus) |
| Kullanıcının ilettiği istek kimliğini günlükte bulmak, JSON günlük, iz (trace) | [Günlükler ve izleme](#günlükler-ve-izleme) |
| Zamanlanmış işin nabzı gelmiyor, iş 401 / 429 alıyor, nabız anahtarı kayboldu, "Nabız alımı SESSİZ" | [Nabız izleme](#nabız-izleme) |
| "Uygulama sorunu: …" e-postası / dış izleyici `/api/public/health/watchdog` 503 | [Kendi kendini izleme](#kendi-kendini-izleme) |
| İki pod: hangi pod izliyor, liderlik el değiştirmiyor, aynı bildirim iki kez geldi, 1 → 2 pod geçişi | [Çok pod](#çok-pod) |

---

## Dağıtım (rollout)

Komut ve ön kontroller: [`PROD_DEPLOY_CHECKLIST.md`](PROD_DEPLOY_CHECKLIST.md) — başka komut kullanmayın.

Rollout'ta olanlar:
- `maxSurge: 1`, `maxUnavailable: 0` → yeni pod hazır olmadan eskisi kapanmaz; kısa süre **replika + 1** pod birlikte
  koşar (DB bağlantıları ve kota buna göre). İşleri tarama liderliği kirası ve `scheduler_lock` (DB) paylaştırır,
  oturumlar JDBC'de olduğu için kullanıcılar oturum kaybetmez ([Çok pod](#çok-pod)).
- Eski pod'un kapanışı (2026-10-21): önce `preStop` 10 sn (pod Service / ingress uç noktalarından düşer, istekler
  yeni pod'a gider), sonra SIGTERM → liderlik kirası hemen bırakılır, push işçisi durdurulur ve bildirim havuzlarıyla birlikte boşaltılır (≤ 20 sn), Spring
  zarif kapanışı (web ≤ 20 sn, yürütücüler ≤ 20 sn, zamanlanmış işler ≤ 20 sn, geri kalan bütün `@PreDestroy`
  beklemeleri birlikte ≤ 10 sn — `ShutdownDeadline`). Hepsi `terminationGracePeriodSeconds: 120` içinde; aşılırsa
  kubelet SIGKILL atar — kira zaten bırakılmıştır, ama süren iş kesilir ve iş kilitleri TTL'lerine (3 dk) kalır.
- **İlk çok pod sürümüne geçiş (20.164 ve öncesi → bu sürüm) BİR KERELİKTİR:** kapanan eski pod kendi eski
  ayarlarıyla kapanır — grace 60 sn, preStop yok, 30 sn'lik aşamalar, liderlik kirası yalnız `@PreDestroy`'da
  bırakılır. Bu geçişte 502 görülebilir, eski pod 60 sn'yi aşarsa izleme ~4 dk durabilir (kira 180 sn) ve eski
  pod'un kuyruğundaki "ÇÖZÜLDÜ" postaları kaybolabilir (eski sürümde kalıcı işaret yok). Sessiz bir saatte dağıtın;
  sonra Sistem Sağlığı → `sweep_leader.owner` ve Bildirim Geçmişi'ne bakın. Yukarıdaki sayılar sonraki dağıtımdan
  itibaren geçerlidir. Ön ve son kontroller: [`PROD_DEPLOY_CHECKLIST.md` → İlk çok pod sürümüne geçiş](PROD_DEPLOY_CHECKLIST.md#ilk-çok-pod-sürümüne-geçiş-20164-ve-öncesi--bu-sürüm--bir-kerelik).
- Açılışta şema yamaları uygulanır (`SchedulerService.applySchemaPatches`, idempotent `ADD COLUMN` /
  `CREATE TABLE`). Logda `Schema patch applied …` satırları.
- `startupProbe` hazır olmayı en fazla **~300 sn** bekler (30 × 10 sn); aşılırsa pod öldürülür.
  `--atomic` ile helm 10 dk içinde başarısız sayıp önceki revizyona döner.

Takıldığında:
```bash
kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" -o wide
kubectl describe pod -n "$NS" <yeni-pod>          # Events: ImagePullBackOff? Pending (kota)? probe hatası?
kubectl logs -n "$NS" <yeni-pod> --tail=300
```
| Belirti | Olası neden |
|---|---|
| `ImagePullBackOff` | etiket `v` öneksiz verildi (registry'de yalnız `:vX.Y.Z` var) ya da özel registry için `imagePullSecrets` yok |
| `Pending` | namespace kotası / node belleği 3Gi limit + 1.5Gi request'i kaldırmıyor |
| `CrashLoopBackOff`, log'da `site.monitor.secret-key … ZORUNLU` | Secret'ta `SITE_MONITOR_SECRET_KEY` boş — **yeni anahtar üretmeyin**, eski değeri geri koyun ([Secret key](#secret-key)) |
| Readiness hiç yeşil olmuyor, log'da DB hatası | `dbHost/dbName/dbUser` (özel values dosyası) ya da `DB_PASSWORD` yanlış |

## Geri alma (rollback)

```bash
helm history "$REL" -n "$NS"
helm rollback "$REL" <önceki-REVISION> -n "$NS" --wait --timeout 10m
kubectl rollout status "$DEPLOY" -n "$NS"
```

- İmaj **ve** values birlikte döner. `secret.existingSecret` kullanılıyorsa Secret'a dokunulmaz; chart Secret'ı
  render ediyorsa önceki revizyonun Secret içeriği geri yazılır.
- **`kubectl rollout undo` kullanmayın** (çok pod Sürüm 2b): eski Helm revizyon numarasını geri getirir, o pod'lar eski
  ReplicaSet'in artığı sayılır — Sürüm & Dağıtım geçmişine ROLLBACK satırı / bildirim düşmez ve ortam sonraki Helm sürümüne
  dek yeni sürümü gösterir. `helm rollback` yeni revizyon açar; eski sürüm pod'u hâlâ ayaktayken bile ROLLBACK + bildirim üretir.
- **Önceki imajın digest'i** (tag yeniden basılmış olabilir, `release.yml` var olan tag'i silip yeniden oluşturur):
  ```bash
  # çalışan / çalışmış pod'un gerçek imajı
  kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" -o jsonpath='{..imageID}{"\n"}'
  # geçmiş: Sistem Sağlığı → Sürüm & Dağıtım (deployment_history.image_ref) ya da helm get values --revision N
  ```
  Digest'le sabitlemek için önceki sürümün tag'ini checkout edip dağıtım komutunu
  `--set image.tag="v<önceki>@sha256:<digest>"` ile koşun (her chart sürümünde çalışır; v20.86.0 sonrası
  chart'larda `--set image.digest=sha256:<digest>` de olur).
- **Şema ileri-uyumlu:** yamalar yalnız kolon/tablo ekler, silmez ve yeniden adlandırmaz; `ddl-auto=update`
  eski sürümde de eksik olanı ekler, fazlasını görmezden gelir → **eski sürüm yeni şemada açılır**. Yeni
  kolonlara yazılmış veri eski sürümde görünmez ama kaybolmaz, yeniden ileri gidildiğinde geri gelir.
  İstisnalar (sürüm notunda özellikle yazılır): varsayılansız `NOT NULL` kolon (eski sürümün INSERT'ü kırılır)
  ve veri göçleri (ör. rename sürümündeki `app_settings` anahtar göçü, [`DEPLOY_GECIS_PLANI.md`](DEPLOY_GECIS_PLANI.md) §6).
- **Çok pod sürüm 1'in iki tekil indeksi geri almada KALIR** (`ux_push_eventless_key_user`, `ux_noe_one_ongoing`) — silmeyin,
  yeniden ileri gidildiğinde kullanılır. Eski sürüm onlarla çalışır: eski push yazımları önce daha GENİŞ bir anahtarla
  "var mı?" diye bakar ve ihlali yakalar, eski kesinti / bastırma yazımları ihlali yakalayıp WARN yazar (işlem dışında);
  yalnız eski bir `@Transactional` çağıranın içindeki gerçek bir yarış o çağıranı geri sarabilir (nadir). Yeni kolonlar
  (`close_state`, `resolution_notify`, `change_state`, posta durum kolonları) eski sürümce yok sayılır.
- **İndeks bakımının düşürdüğü 15 gereksiz indeks** (2026-11-06) geri almada eski sürümün ddl-auto'su / yamalarıyla açılışta
  KİLİTLEYEREK (düz `CREATE INDEX`) yeniden yaratılır: her yapım boyunca o tabloya yazımlar bekler (`activity_log`'da iki dizin;
  tablo büyüklüğüne göre saniyeler-dakikalar). **Geri almadan ÖNCE** dizinleri `CREATE INDEX CONCURRENTLY` ile kurun — komutlar ve
  etkiler: [İndeks bakımı → Geri alma](#indeks-bakımı).
- Geri alma **secret key değişikliğini** geri almaz; anahtar değiştiyse önceki değeri Secret'a geri koyun.
- Son çare DB yedeğinden dönüş (yedekten sonraki kayıtlar kaybolur) — platform/DBA ile.

## Alarm fırtınası

Çok sayıda izleme kısa sürede birlikte düştüğünde.

1. **Önce kaynağı ayırın — hedefler mi düştü, izleyen mi?** Tüm türler (HTTP, Port, DNS, Ping, RDAP) aynı
   anda kırmızıysa sorun büyük olasılıkla pod'un kendi çıkışıdır (vekil, DNS, firewall, node). Sistem Sağlığı
   ağ durumu kartı / `GET /api/system/network-status`, Tanılama ekranı ve pod'dan (birden çok pod varken izleme
   taramalarını **lider** pod koşar — `"$DEPLOY"` yerine onun adını verin, bkz. [Çok pod](#çok-pod) → "Lider kim?"):
   ```bash
   kubectl exec -n "$NS" "$DEPLOY" -- sh -c 'nslookup <iç-bir-host>; curl -sS -o /dev/null -w "%{http_code}\n" -x "$HTTP_PROXY_HOST:$HTTP_PROXY_PORT" https://data.iana.org/'
   ```
2. **Yerleşik korumalar:** izlemelerin ≥%50'si aynı anda düşerse toplu bastırma (altyapı kesintisi) devreye
   girer; daha küçük sellerde **fırtına motoru** bireysel alarmları takım başına tek toplu bildirime indirir
   (varsayılan: 5 dk'da 5 kesinti). Olaylar (incident) yine monitör başına kaydedilir; uptime% bozulmaz.
   Eşikler canlı ayarlanır: Ayarlar → Alarm / Storm (`site.monitor.storm.*`).
3. **Gürültüyü kes:**
   - Etkilenen hedefler için **Bakım penceresi** (İzleme → Bakım) — alarmları bastırır, kayıt tutmaya devam eder.
   - E-postayı geçici kapatmak: Ayarlar → SMTP → "etkin" kapalı (DB satırı, canlı). Push/webhook ayrı kanaldır.
   - Pod'u yeniden başlatmak fırtınayı **durdurmaz** (alarmlar DB'de); yalnız son çare.
4. Sonra: Alarm Geçmişi → gürültü analizi (en gürültülü hedefler, flapping adayları) ile eşikleri gözden geçirin.

## DB dolması

0. **Erken uyarı (2026-11-13):** Sistem Sağlığı → **Veritabanı büyümesi** (`?sec=dbgrowth`) — günlük boyut geçmişi
   (`db_size_daily`; saatlik iş 05:00 İstanbul'dan sonra günde bir görüntü yazar, `site.monitor.db.size-snapshot-enabled`),
   30 / 90 / 180 günlük tahmin, en çok büyüyen tablolar, saklama önerileri ("Uygula" yalnız GLOBAL admin; yalnız süreyi
   kısaltır, dosya küçülmez) ve istenince koşan sağlık analizi (ölü satır, şişmiş / kullanılmayan indeks). **Dolma tahmini
   ve kendi kendini izlemenin "Veritabanı doluluğu" kontrolü (`db_capacity`) için kapasiteyi girin:** aynı sayfada
   "Kapasite" (GiB, 1024³ bayt; yalnız GLOBAL admin, ayar `site.monitor.db.capacity-gb`) ya da env `DB_CAPACITY_GB`.
   Varsayılan **0 = bilinmiyor** → tahminde "dolmaya kalan gün" yok, `db_capacity` "uygulanmaz". Kontrol kullanım ≥ %85 ya
   da tahmin ≤ 30 gün (en az 7 günlük görüntü varken) → sorun; ≥ %95 ya da ≤ 7 gün → yüksek önem. Görüntüler 3 günden
   eskiyse tahmin yok sayılır, yalnız kullanım karar verir. Kapasite yalnız veritabanı dosyalarını sayar (WAL ve diskteki
   başka dosyalar sayılmaz) — DBA'nın verdiği kullanılabilir alanı yazın. Grafana: `sitemonitor_db_size_bytes`,
   `sitemonitor_db_days_until_full` (PostgreSQL değilse / bilinmiyorsa seri yok).
1. Ölç: Sistem Sağlığı → Veritabanı (tablo boyutları, büyüme; Prometheus `db_table_bytes`, `db_table_rows`) ya da:
   ```sql
   SELECT relname, pg_size_pretty(pg_total_relation_size(relid)) AS toplam
   FROM pg_catalog.pg_statio_user_tables ORDER BY pg_total_relation_size(relid) DESC LIMIT 15;
   ```
2. Saklama motoru her gece 03:00'te (Europe/Istanbul, tek pod, `nightly-cleanup` kilidi) çalışır — son koşum
   başarılı mı: Ayarlar → Veri Saklama koşum geçmişi (`GET /api/admin/retention/runs`). Başarısızsa önce
   `POST /api/admin/retention/dry-run`, sonra `…/run` ile elle koşun. Politika: [`RETENTION_POLITIKASI.md`](RETENTION_POLITIKASI.md).
3. Silinen satırların yeri Postgres'te hemen dosya sisteminden düşmez: autovacuum durumu, gerekirse
   bakım penceresinde tablo bazında `VACUUM (ANALYZE)`. `VACUUM FULL` tabloyu kilitler — yalnız planlı.
4. **Saklama sürelerini kısaltmak ilk çare DEĞİLDİR:** 2026-08-09 ürün kararı — gösterilen her pencere satır
   düzeyinde tam veri olmalı, özet ham verinin yerine geçmez. Önce disk/tier büyütülür; süre değişikliği
   Ayarlar → Veri Saklama'da onay akışıyla ve ürün sahibinin kararıyla yapılır.
5. Kapasite planı: [`db-scaling.md`](db-scaling.md).
6. Şişmiş indeksler (tablo küçük, indeksleri çok büyük) gece kendiliğinden yeniden kurulur — [İndeks bakımı](#indeks-bakımı).

## İndeks bakımı

İki arka plan işi (2026-11-06, yalnız PostgreSQL; ikisi de ertelenmiş indeks kurucusuyla AYNI advisory lock'u — `SMIDXBLD` —
alır, üçü asla aynı anda DDL yapmaz). Açılış anahtarı `site.monitor.index-maintenance.enabled` (env `INDEX_MAINTENANCE_ENABLED`,
true); `false` → ikisi de koşmaz.

**1. Gereksiz indeks temizliği (tek seferlik, `RedundantIndexCleanup`).** Eski kurulumlarda kalan 15 kopya / sol önek indeksi
(`idx_pri_check`, `idx_mch_type_key_hour`, `idx_act_type`, `idx_act_type_mon`, `idx_*_monitor_id` × 9, `idx_cc_domain`,
`idx_uc_domain_port`) `DROP INDEX CONCURRENTLY` ile düşürür; yeni kurulum bunları hiç yaratmaz. Açılıştan 3 dk sonra, sonra
10 dk'da bir, iş bitene dek (yan iş `redundant-index-cleanup`). Beklediği durumlar (deneme sayılmaz): **başka sürüm koşan canlı
pod** (yayılım sürüyor — Sürüm & Dağıtım geçmişi; okunamazsa da bekler), `SMIDXBLD` başka oturumda, başka pod açılış yaması
koşuyor. Her adayı düşürmeden önce katalogdan doğrular (kapsayan btree aynı tabloda, geçerli, kısmi / ifade değil, öncü sütunlar
/ opclass / sıra aynı; aday benzersiz değil, kısıt desteklemiyor). Günlük:
```bash
kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep -E "Gereksiz indeks"
```
- `Gereksiz indeks düşürüldü: <ad> ON <tablo> (<boyut>; kapsayan: …)` — her düşürme; sonunda `… tamamlandı … nişan yazıldı`
  (`schema_patch_markers` anahtarı `2026-11-06-redundant-index-cleanup`). Bir daha koşmaz.
- `… şimdilik düşürülmedi (geçerli bir kapsayan indeks yok | kapsayan … henüz geçerli / hazır değil)` — kapsayan dizin eksik /
  geçersiz (ör. `idx_act_type_mon_time` ertelenmiş kurucuda henüz kurulmadı): aday DÜŞÜRÜLMEZ, nişan yazılmaz; pod 24 turdan
  (4 saat) sonra bırakır, sonraki açılış yeniden dener. Kapsayanın durumu: `SELECT c.relname, i.indisvalid FROM pg_index i JOIN
  pg_class c ON c.oid = i.indexrelid WHERE c.relname = '<kapsayan>';`
- `… bizim tanımımız değil (benzersiz | kısmi | sütunları beklenen değil …)` — aynı adla başka bir dizin (DBA'nın): hiçbir koşulda
  düşürülmez, nişanı engellemez.
- `… düşürülemedi … kilit beklemesi aşıldı` — uzun açık bir işlem tabloyu tutuyordu (`lock_timeout`,
  `site.monitor.index-maintenance.lock-timeout-ms`, 30 sn); yarıda kalan `DROP INDEX CONCURRENTLY` adayı GEÇERSİZ bırakabilir
  (okumada kullanılmaz), sonraki tur düşürür.
- `Gereksiz indeks düşürme başka bir oturumu bekletiyordu, bırakıldı: <ad> ON <tablo> (N oturum bu DDL'i bekliyordu)` — bekçi
  (aşağıda) düşürmeyi iptal etti; tur burada biter, deneme sayılmaz, sonraki turda (10 dk) yeniden denenir. Zamanlama ayarı 0 /
  negatif verilirse açılış düşmez: aralık en az 60 sn, ilk gecikme en az 0 olarak uygulanır.

**2. Şişmiş indeks bakımı (gece, `IndexBloatMaintenance`).** Saklama silmelerinden sonra btree'de yarı boş sayfalar kalır (VACUUM
sayfayı yeniden kullanıma açar, indeksi küçültmez): yerelde `page_checks` 10 MB / 46 bin satırken indeksleri 183 MB,
`page_resource_issues` 15 MB / 61 bin satırken 338 MB idi. Her gece 04:40 İstanbul (`site.monitor.index-maintenance.bloat-cron`,
env `INDEX_MAINTENANCE_BLOAT_CRON`, `-` = kapalı) tek pod (`scheduler_lock` + küme turu `round:index-bloat-maintenance`),
yalnız saklama motorunun yaşa göre sildiği kontrol / geçmiş tablolarında, yalnız sade btree (benzersiz / birincil anahtar
dizinlerine dokunulmaz): beklenen boyut katalog tahmininden (`pg_stats` + `reltuples`), şişmiş = gerçek ≥ max(2 × beklenen,
beklenen + 64 MB). En büyük fazladan başlayarak gece başına en çok 6 indeks / 4 GB / 45 dk (`…max-indexes-per-run`,
`…max-mb-per-run`, `…time-budget-minutes`, `…min-excess-mb`; açılış anahtarları) `REINDEX INDEX CONCURRENTLY` ile yeniden kurar —
yazımlar sürer, tablo kilitlenmez; her bekleme `lock_timeout` ile, toplam süre kalan bütçe kadar `statement_timeout` ile sınırlı.
```bash
kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep -E "İndeks bakımı|Şişmiş indeks|kalıntı"
```
- `Şişmiş indeks yeniden kuruldu: <ad> ON <tablo> — <önce> → <sonra> (beklenen ≈ …)`.
- `… yeniden kurulamadı … lock_timeout'u aştı` — uzun bir işlem / eski anlık görüntü (boşta bekleyen `idle in transaction`
  oturum, uzun rapor sorgusu) yeniden kurmayı bekletti; iş vazgeçti, sonraki gece yeniden dener. Kim: `SELECT pid, state,
  xact_start, left(query, 80) FROM pg_stat_activity WHERE state <> 'idle' ORDER BY xact_start;`
- Kesilen / başarısız bir yeniden kurma GEÇERSİZ bir `<ad>_ccnew` (yeni dizin bitmedi) ya da `<ad>_ccold` (eski dizin düşürülemedi —
  yeni dizin zaten yerinde) bırakır; iş hemen, olmazsa sonraki koşunun başında düşürür (`Yarıda kalmış yeniden kurma kalıntısı
  düşürüldü`). Elle: `DROP INDEX CONCURRENTLY IF EXISTS <ad>_ccnew;` — yalnız `indisvalid = false` olanlar.
- Pod kapanırken süren deyim iptal edilir, kalan indekslere geçilmez; kalıntı sonraki gece ya da sonraki açılışta temizlenir.
- `Şişmiş indeks yeniden kurma başka bir oturumu bekletiyordu, bırakıldı: <ad> ON <tablo> (N oturum bu DDL'i bekliyordu)` — **bekçi**:
  `REINDEX` / `DROP INDEX CONCURRENTLY` sürerken ayrı bir bağlantı 2 sn'de bir "bizi bekleyen oturum var mı"
  (`pg_blocking_pids`) diye bakar; art arda 3 yoklamada (≈ 6 sn) varsa deyimi iptal eder. Tipik neden: gece dağıtılan yeni pod'un
  ddl-auto `ALTER TABLE … ADD COLUMN`'ı — o yeniden kurmayı beklerken tablonun BÜTÜN sorguları onun arkasında sıraya girerdi
  (`lock_timeout` yalnız bizim beklememizi sınırlar, bizi bekleyeni değil). Kalıntı hemen temizlenir, bu gecenin koşusu biter,
  kalanlar sonraki gece. Geçici kümede: açık bir REPEATABLE READ anlık görüntüsünü bekleyen yeniden kurmanın (lock_timeout 5 dk)
  arkasındaki `ALTER TABLE` ≈ 6 sn'de bitti. Yoklama art arda 3 kez başarısız olursa da deyim iptal edilir (kör bekçiyle uzun DDL
  koşmaz).
- `Şişmiş indeks süre bütçesi içinde yeniden kurulamadı: <ad> … — 7 gün atlanacak` — yeniden kurma BİZİM süre bütçemizi
  (`statement_timeout` = kalan bütçe; bütçenin en az dörtte üçüyle başlamış deneme) doldurdu. Dizin 7 gün KÜME GENELİNDE atlanır
  (`schema_patch_markers` anahtarı `index-bloat-skip:<ad>`; her pod okur), diğerleri sırasını alır; 7 gün sonra kayıt silinir ve
  yeniden denenir (gece özetinde `N indeks 7 günlük bütçe atlamasında`). Çözüm: `…time-budget-minutes`'ı büyütün ya da bakım
  penceresinde elle `REINDEX INDEX CONCURRENTLY <ad>;`. Erken denemek için: `DELETE FROM schema_patch_markers WHERE patch_key =
  'index-bloat-skip:<ad>';`.
- **Açılış kalıntı taraması:** pod trafiğe hazır olduktan 3 dk sonra (`site.monitor.index-maintenance.leftover-sweep.delay-ms`)
  bir kez, `SMIDXBLD` altında (doluysa dakikada bir, en çok 30 deneme), yalnız izinli tablolarda ve kurulum sürmeyen tablolarda
  yarıda kalmış `_ccnew` / `_ccold` kalıntılarını düşürür (öldürülen bir pod'un yeniden kurması gece koşusunu beklemesin —
  geçersiz `_ccnew` her yazımda güncellenir). Günlük: `Açılış kalıntı taraması: N yarıda kalmış yeniden kurma kalıntısı düşürüldü`.
- **Cron ayarı geçersizse** (`site.monitor.index-maintenance.bloat-cron`) açılış DÜŞMEZ: `Şişmiş indeks bakımı KAPALI: … geçersiz`
  WARN'ı yazılır ve gece işi o açılışta koşmaz (varsayılana sessizce dönülmez — yanlış yazılmış bir saat yoğun saatte DDL
  koşturabilirdi). Altı alanlı Spring cron yazın (ör. `0 40 4 * * *`) ya da `-` ile kapatın.

**Geri alma — önce dizinleri kurun.** Eski sürümün ddl-auto'su 13 dizini (entity `@Index`), eski şema yamaları 2 dizini
(`idx_pri_check`, `idx_mch_type_key_hour`) açılışta, trafiğe hazır olmadan, düz `CREATE INDEX` ile yeniden yaratır. Düz
`CREATE INDEX` tabloyu yapım boyunca `SHARE` kilitler: okumalar sürer, **yazımlar bekler**. Ölçüm (yerel verinin geçici kümedeki
kopyası, boş makine): `activity_log` 2,5 M satır — `idx_act_type` 2,6 sn + `idx_act_type_mon` 3,7 sn; `port_checks` 2,3 M satır —
`idx_portc_monitor_id` 1,7 sn. Üretimde tablolar (365 günlük `activity_log`) daha büyük ve disk yüklü olduğundan bu süreler
dakikalara çıkabilir. O sırada: kontrol taramalarının satır yazımları (işlem dışı) bekler — tarama ve alarm kararı gecikir;
bir işlemin içinden yazılan aktivite satırları kendi işlemlerinde 10 sn zaman aşımıyla yazılır ve bekleme 10 sn'yi aşarsa
**kaybolur** (yalnız DEBUG günlüğü, `ActivityLogService.writeOwn`); geri dönen pod'un hazır olması gecikir (Helm `--timeout`).
Bunu önlemek için geri almadan ÖNCE, üretim saatinin dışında (bu komutlar yazımları KİLİTLEMEZ, yalnız eski işlemleri bekler):

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pri_check ON page_resource_issues (check_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_mch_type_key_hour ON monitor_check_hourly (monitor_type, monitor_key, hour_bucket);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_act_type ON activity_log (monitor_type);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_act_type_mon ON activity_log (monitor_type, monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_portc_monitor_id ON port_checks (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pc_monitor_id ON page_checks (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_dnsr_monitor_id ON dns_records (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_kwr_monitor_id ON keyword_results (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pingc_monitor_id ON ping_checks (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_hc_monitor_id ON http_checks (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_dc_monitor_id ON domain_checks (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_sc_monitor_id ON scripted_checks (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_pri_monitor_id ON page_resource_issues (monitor_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_cc_domain ON certificate_checks (domain);
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_uc_domain_port ON uptime_checks (domain, port);
-- yarıda kalan (GEÇERSİZ) dizin kaldı mı? Varsa: DROP INDEX CONCURRENTLY <ad>; ve o satırı yeniden koşun
SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE NOT i.indisvalid AND c.relname IN ('idx_pri_check','idx_mch_type_key_hour','idx_act_type','idx_act_type_mon',
  'idx_portc_monitor_id','idx_pc_monitor_id','idx_dnsr_monitor_id','idx_kwr_monitor_id','idx_pingc_monitor_id',
  'idx_hc_monitor_id','idx_dc_monitor_id','idx_sc_monitor_id','idx_pri_monitor_id','idx_cc_domain','idx_uc_domain_port');
```

Dizinler bu adlarla varsa eski sürüm ddl-auto'su ve `IF NOT EXISTS` yamaları onları atlar — açılışta kilitli yapım olmaz. Bu
SQL'ler `psql` ile ayrı ayrı koşulmalı (`CONCURRENTLY` bir işlem bloğu içinde koşmaz). Yeniden ileri gidildiğinde nişan
(`2026-11-06-redundant-index-cleanup`) zaten yazılıysa iş bir daha koşmaz ve bu dizinler kalır (zararsız, yalnız fazla dizin);
düşürmek için her pod yeni sürümdeyken nişanı silin (`DELETE FROM schema_patch_markers WHERE patch_key =
'2026-11-06-redundant-index-cleanup';`) — sonraki açılışta iş yeniden doğrulayıp düşürür. Şişme bakımı geri almada iz bırakmaz
(yeniden kurulan dizin aynı tanım); bütçe atlama kayıtları (`index-bloat-skip:%`) eski sürümce yok sayılır.

## SMTP düştü

1. Kapsam: Sistem Sağlığı → SMTP / SMTP Gönderim Logu (hata sınıfı: kimlik, TLS, zaman aşımı, reddedildi).
   Bildirim Geçmişi'nde `FAILED` artışı. Push/webhook çalışmaya devam eder — kritik alarmlar oradan gider.
2. Yapılandırma nereden geliyor? Ayarlar → SMTP'de **kayıtlı satır varsa** o kullanılır (parolası
   `SITE_MONITOR_SECRET_KEY` ile şifreli); **yoksa** env: ConfigMap `SPRING_MAIL_HOST/PORT/…` + Secret
   `SPRING_MAIL_USERNAME/PASSWORD`. Bir `helm upgrade` sonrası başladıysa: Secret yer tutucuyla ezilmiş
   (checklist → Secret) ya da `decrypt failed` var ([Secret key](#secret-key)).
3. Ağ: `kubectl exec -n "$NS" "$DEPLOY" -- sh -c 'nc -zv -w 5 <smtp-host> <port>'`; kurumsal relay'e egress açık mı?
4. Düzeltme sonrası Ayarlar → SMTP → **Test e-postası**; SMTP Gönderim Logu'ndan başarısız gönderimleri
   yeniden gönderin.
5. Parola değişimi (ör. uygulama parolası iptal edildi): Ayarlar → SMTP'de yeni parolayı kaydedin (DB satırı) ya da
   Secret'ı güncelleyip `kubectl rollout restart "$DEPLOY" -n "$NS"` (existingSecret kullanılırken Secret
   değişikliği pod'u kendiliğinden yeniden başlatmaz).

## Uygulamanın kendi sertifikası

Kullanıcılar uygulamaya TLS ile gelir; sertifika **iki yerden birinde** sonlanır — hangisi olduğunu bilin:
- **Kurumsal yük dengeleyici (NetScaler)** TLS'i sonlandırıyorsa sertifika oradadır → yenileme ağ ekibinin işi.
- **Ingress** sonlandırıyorsa sertifika `ingress.tls.secretName` Secret'ındadır (prod: `site-monitor-tls`):
  ```bash
  kubectl get secret site-monitor-tls -n "$NS" -o jsonpath='{.data.tls\.crt}' | base64 -d | openssl x509 -noout -enddate -subject
  # yenileme (cert-manager yoksa): yeni zincir + anahtarla Secret'ı yerinde değiştir — pod yeniden başlamaz
  kubectl create secret tls site-monitor-tls -n "$NS" --cert=fullchain.pem --key=privkey.pem \
    --dry-run=client -o yaml | kubectl apply -f -
  ```
- Önleme: uygulamanın kendi host'unu **kendi envanterine** ekleyin (sertifika bitişi alarmı gelir) ve
  dışarıdan ikinci bir kontrol tutun — uygulama düşükken kendi sertifikasını izleyemez.

## Kilitli admin hesabı

Giriş kilidi kademelidir: ihlal başına **30 sn → 2 dk → 10 dk → 30 dk**, sonraki her ihlal yine 30 dk
(`site.monitor.lockout.durations-seconds`). Başarılı girişte sayaç sıfırlanır. Ayrıca IP bazlı kısa blok vardır
(`LOGIN_MAX_ATTEMPTS`=10 başarısız deneme → `LOGIN_BLOCK_SECONDS`=30 sn'den başlayan blok). Çok pod Sürüm 2a'dan
beri bu IP sayacı veritabanındadır (`rate_limit_counters`, bütün pod'larda ortak) — elle kaldırma:
[Takılı kayıtlar ve sınırlar](#takılı-kayıtlar-ve-sınırlar-çok-pod-sürüm-2a).

- **Bekleyin:** kilit en fazla 30 dk sürer ve kendiliğinden açılır. *Yeni sürümle (CHANGELOG → Unreleased)
  kalıcı otomatik kilit kaldırıldı.* **v20.86.0 ve öncesinde** 5. ihlal hesabı **kalıcı** kilitler
  (`permanent_lock`) ve yalnız bir yönetici açabilir.
- **Başka bir yönetici varsa:** Yönetim → Kullanıcılar → kullanıcı → Kilidi aç (`POST /api/admin/users/{id}/unlock`).
- **Hiç giriş yapabilen yönetici yoksa** (son çare, DB'de; denetim izine düşmez — olay kaydına not edin):
  ```sql
  UPDATE app_users
     SET permanent_lock = false, lockout_until = NULL, failed_block_count = 0, last_lockout_at = NULL
   WHERE username = '<kullanıcı-adı>';
  ```
- Parolayı unutmak ayrı konudur: Secret'taki `ADMIN_PASSWORD` **yalnız ilk açılışta** (boş DB) kullanılır;
  sonradan değiştirmek hiçbir şeyi değiştirmez. Başka bir yönetici "parolayı sıfırla" ile geçici parola üretir
  ve kullanıcının e-postasına gönderir (`POST /api/admin/users/{id}/auto-reset-password`; SMTP çalışıyor olmalı).

## MP hesaplarıyla giriş kapatma

İki hesabı olan kullanıcıların (N… sicil hesabı, MP… ikinci hesap) yalnız izin verilen hesapla girmesi için kullanıcı adı
ön eki kuralı (2026-10-21).

- **Açma:** Ayarlar → Güvenlik → Giriş Yöntemleri → "Kullanıcı adı ön eki" kartı (yalnız global yönetici). İzinli ön ek
  olarak `N` yazın (Enter); **Etki önizlemesi** kaç aktif kullanıcının giremeyeceğini ve ilk 50 adı gösterir. Anahtarı açıp
  Kaydet → onay. Ayar anahtarları: `site.monitor.login.username-prefix.enabled|allowed|exempt` (GLOBAL_ONLY).
- **Ne olur:** izinli ön ekle başlamayan adlar şifre, LDAP, kodla giriş ve beni hatırla yollarının hiçbirinden giremez —
  ret parola / AD parolası DOĞRULANDIKTAN sonra gelir: giriş 403 `USERNAME_PREFIX_NOT_ALLOWED`; yanlış parola ve olmayan ad
  kural kapalıyken olduğu gibi genel 401 + kilit merdivenini alır (muaf adlar, bootstrap yönetici adı yanıttan okunamaz).
  Kodla girişte aynı genel yanıt ve kod gitmez. Açık oturumlar sonraki istekte (~15 sn) kapanır, hatırlanan girişler
  silinir. Çok pod'da ayar ≤ 10 sn'de yayılır: kural açıldıktan sonraki ilk ≤ 10 sn içinde eski ayarlı bir pod bir girişi
  kabul edebilir, sonraki istek keser; kesilmiş (mezar taşı) oturum her pod'da aynı uyarıyı alır. Kurala takılan hesap e-posta
  onay bağlantılarıyla (teknik hata raporu PO onayı, haftalık rapor) da karar veremez — sayfa sebebini söyler, bağlantı
  tüketilmez — ve PO onay isteği postası almaz. Denetim: `SESSION_ENDED_USERNAME_PREFIX` ve `LOGIN_FAILED` (BLOCKED, neden
  `USERNAME_PREFIX`, kanal LOCAL / LDAP — kilit sayacına girmez).
- **Muaf liste:** ön eke bakılmadan girebilecek tam adlar (servis / acil durum hesabı). Kurulumdaki bootstrap yönetici
  (`site.monitor.username`, prod'da `ADMIN_USERNAME`) HER ZAMAN muaftır; global yöneticiler otomatik muaf DEĞİLDİR.
- **Kendini kilitleme yok:** kaydeden yöneticinin kendi hesabı kurala uymuyorsa kayıt 400 `LOCKOUT_SELF` ile reddedilir.
- **Kilitlendiyseniz (kurtarma):** bootstrap yönetici her zaman girer → kuralı kapatın ya da listeyi düzeltin. Bootstrap
  yöneticiye de erişim yoksa (son çare, DB'de; denetime düşmez — olay kaydına not edin):
  ```sql
  UPDATE app_settings SET setting_value = 'false'
   WHERE setting_key = 'site.monitor.login.username-prefix.enabled';
  ```
  Değer pod belleğinde ≤ 10 sn'de tazelenir; yeniden başlatma gerekmez.


## Gece AD hesap eşitlemesi (kişi yaşam döngüsü)

AD'de devre dışı bırakılmış (`userAccountControl` bit 2), artık bulunamayan ya da süresi dolmuş (`accountExpires`) LDAP
hesapları her gece (varsayılan 02:30 İstanbul) Site Monitor'de OTOMATİK pasife alınır (2026-12-03, Y2). Yerel hesaplar ve
kurulum yöneticisi asla değiştirilmez. Ayarlar → Genel → Kişi yaşam döngüsü (yalnız global yönetici):
`site.monitor.ad-sync.enabled` (açık; yalnız LDAP etkin + sunucu + arama tabanı doluyken koşar), `…ad-sync.cron`,
`…max-deactivate-pct` (10) ve `…max-deactivate-min` (5).

- **AD okunamazsa hiçbir şey yapılmaz.** Okuma aşamasında tek bir hata, 30 dk bütçe ya da pod kapanışı turu durdurur; tur
  satırı `DIRECTORY_UNREADABLE` / `TIME_BUDGET` / `STOPPING` der, kimse pasife alınmaz. Kalıcıysa LDAP ayarını ve bağlama
  hesabını denetleyin (Kullanıcılar sekmesindeki "AD eşitlemesi" kartı son turları gösterir). En az 2 hesabın HEPSİ
  AD'de bulunamazsa da tur okunamamış sayılır (`DIRECTORY_UNREADABLE`): arama tabanı / filtre değişmiş ya da bağlama hesabı
  okuma yetkisini yitirmiş olabilir — küçük kurumlarda eşik bunu yakalamadığı için ayrı koruma.
- **Eşik.** Etkilenecek hesap sayısı en az 5 VE etkin AD hesaplarının %10'undan fazlaysa tur durur (`ABORTED / THRESHOLD`),
  global yöneticilere "AD eşitlemesi durduruldu" postası gider, hiçbir hesap değişmez. Böyle bir sayı çoğunlukla yanlış
  arama tabanı / filtre ya da yetkisini yitirmiş bağlama hesabından gelir. Kayıtlar gerçekten kapandıysa eşiği geçici olarak
  yükseltip kartta "Şimdi çalıştır" deyin (önce "Deneme turu": kimseyi değiştirmeden listeyi gösterir); sonra eşiği geri alın.
- **Yanlışlıkla pasife alınan kişi.** Kullanıcı düzenleyicisinde etkinleştirin; AD'de hesap hâlâ kapalıysa sonraki gece yine
  pasife alınır — önce AD'yi düzeltin. Denetim kaydı: `USER_AD_SYNC_DEACTIVATE` (sistem), bildirimler `notification_logs`
  tetik `AD_ACCOUNT_SYNC`.
- **Kapatmak.** `site.monitor.ad-sync.enabled=false` (ayar sayfası ya da `AD_SYNC_ENABLED=false`); sonraki tık geçerli.
- **Çok pod.** Tur `scheduler_lock` `ad-account-sync` + küme cron turu altında tek pod'da koşar; koşan pod ölürse sonraki
  tur 1 saatten eski RUNNING satırını INTERRUPTED yapar. Günlükleri tüm pod'lardan okuyun:
  `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep -i "eşitleme"`.

## Secret key

`SITE_MONITOR_SECRET_KEY` (eski adı `CERT_MONITOR_SECRET_KEY`) UI'dan kaydedilen sırları AES-GCM ile şifreler:
LDAP bind parolası, SMTP parolası, HTTP izleme Basic Auth parolası ve özel başlıkları, Keyword izleme özel
başlıkları, senaryo (k6) env sırları, kişi-push webhook başlık sırları, PageSpeed API anahtarı.

**Anahtarı DEĞİŞTİRMEYİN, DÖNDÜRÜN** (aşağıdaki [Anahtar döndürme](#anahtar-döndürme)). Anahtar önceki anahtar
verilmeden değişirse uygulama açılır ama bu değerlerin hepsi `null` çözülür; her kullanımda tek satır
`SecretCipher: decrypt failed (wrong key or corrupt value?)` WARN'ı basılır; UI yine "secret key ayarlı" der.
Sonuç: LDAP girişleri, alarm e-postaları, başlık sırrı taşıyan izlemeler (yanlış DOWN), push ve senaryo
kontrolleri bozulur. **Dağıtımlarda anahtarı aynen taşıyın.**

Tespit:
```bash
kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep -c "decrypt failed"   # > 0 = anahtar, şifreli değerlerle uyuşmuyor
```

Anahtar yanlışlıkla değiştiyse:
1. Önceki değeri geri koyun (Secret'ta ya da `prod-values-all-before.yaml` yedeğinde; değer ekrana basılmaz):
   `kubectl edit secret "$SECRET" -n "$NS"` → `kubectl rollout restart "$DEPLOY" -n "$NS"`.
2. Hangi anahtarın doğru olduğundan emin değilseniz: Ayarlar → Secret araçları (bootstrap admin) aday anahtarla
   SMTP ve LDAP parolalarını **deneme-çözer** (`POST /api/admin/secret-tools/decrypt`) — ikisi de `ok` ise
   doğru anahtar odur. Anahtar ve çözülen değer loglanmaz; denetime yalnız sayı yazılır.

### Anahtar döndürme

2026-10-11'den beri desteklenir. `SITE_MONITOR_SECRET_KEY_PREVIOUS` (Helm `secret.secretKeyPrevious`, `existingSecret`
kullanılıyorsa Secret'a aynı adla anahtar) **yalnız çözme** anahtarıdır: şifreleme her zaman güncel anahtarla, çözme önce
güncel sonra önceki anahtarla yapılır. Saklama biçimi değişmez (`enc:v1:`), yani eski sürüme geri dönüş değerleri okur.
Ekran: Ayarlar → Anahtar Çözümleme → **Anahtar döndürme** (aynı yetki: `settings.secrets/execute`, kapsamlı müdür 403).

1. Yeni anahtar üretin (ekrandaki "Güçlü anahtar üret" ya da `openssl rand -base64 32`), kasada saklayın.
2. Secret'ta `SITE_MONITOR_SECRET_KEY` = **yeni**, `SITE_MONITOR_SECRET_KEY_PREVIOUS` = **eski** anahtar; dağıtın
   (`existingSecret` ise `kubectl rollout restart`). Açılış günlüğü: `site.monitor.secret-key-previous = set (rotation in
   progress, decrypt-only)`. Bu aşamada her şey çalışır; yeni kaydedilen değerler yeni anahtarla yazılır.
3. **Tüm pod'lar** yenilendikten sonra ekranda "Yeniden şifrele"ye basın (`POST /api/admin/secret-tools/rotation/reencrypt`,
   `scheduler_lock` `secret-reencrypt`, denetim `SECRET_REENCRYPT` yalnız sayılarla). Önceki anahtardaki her değer koşullu
   UPDATE ile güncel anahtara taşınır; arada değişen satır ezilmez ("arada değişti" sayılır, yeniden basın). Eski pod
   yeni şifrelenen değeri okuyamaz, bu yüzden dağıtım bitmeden basmayın.
4. Ekran "Tüm değerler güncel anahtarda" dediğinde (`previous_removable: true`) `SITE_MONITOR_SECRET_KEY_PREVIOUS`'ı
   kaldırıp yeniden dağıtın.

Konumlar (tek kaynak `SecretRotationService.LOCATIONS`, kapı `SecretLocationsGateTest`): LDAP bind parolası, SMTP parolası,
HTTP / Sayfa Hızı Basic Auth parolası ve özel başlıkları, Anahtar Kelime özel başlıkları, senaryo env sırları + senaryo sürüm
geçmişi, kişisel push başlık sırları, veritabanı sorgu izlemesi bağlantı parolaları. "Okunamayan" = hiçbir ayarlı anahtarla çözülmeyen değer: eski anahtar elinizdeyse önceki
anahtar olarak verin, yoksa ekrandaki kayıt listesinde değeri yeniden girin. Giriş kodları (OTP) yeniden şifrelenmez: süreleri
≤ 5 dk ve doğrulama önceki anahtarın alt anahtarıyla alınan özeti de kabul eder.

Anahtar **kayıpsa ya da sızdıysa** (planlı bakım işi, yayınla birlikte yapılmaz). Sızdıysa ve eski anahtar elinizdeyse
yukarıdaki döndürmeyi uygulayın (eski anahtar yalnız çözme için kısa süre kullanılır). Kayıpsa:
1. Yeni rastgele anahtar (≥32 karakter) Secret'a yazılır, pod yeniden başlatılır.
2. Yukarıdaki listedeki **her** sır UI'dan yeniden girilir: Ayarlar → LDAP (bind parolası), Ayarlar → SMTP,
   her HTTP/Keyword izlemesinin Basic Auth/özel başlıkları, her senaryonun env sırları, PageSpeed anahtarı,
   kullanıcıların kişi-push başlık sırları (kullanıcılara duyuru gerekir).
3. `decrypt failed` sayısı 0'a inene kadar izlenir.

## Denetim fallback

Denetim kaydı (`audit_log` tablosu) DB'ye yazılamazsa kayıt bir JSONL dosyasına düşer ve açılışta
`⚠ Denetim izinde BOŞLUK: N kayıt …` uyarısı basılır. Otomatik geri yükleme **yok** — dosya elle incelenir.

- **v20.86.0 ve öncesi:** varsayılan yol göreli `logs/audit-fallback.jsonl` → salt-okunur kök dosya sisteminde
  `/app/logs` yaratılamaz; `AUDIT fallback dosya yazımı DA başarısız — kayıt kaybı` logu = kayıt kayboldu.
- **Yeni sürüm (Unreleased):** varsayılan `${logging.file.path}/audit-fallback.jsonl` (prod:
  `/var/log/site-monitor/`), yazılamazsa `/tmp/site-monitor/`. İkisi de **emptyDir** → pod değişince silinir.
  Env ile değiştirmek: `AUDIT_FALLBACK_FILE`.

Loglarda `AUDIT DB yazımı BAŞARISIZ` görüldüğünde:
```bash
kubectl exec -n "$NS" "$DEPLOY" -- sh -c 'wc -l /var/log/site-monitor/audit-fallback.jsonl /tmp/site-monitor/audit-fallback.jsonl 2>/dev/null'
kubectl cp "$NS/<pod>:/var/log/site-monitor/audit-fallback.jsonl" ./audit-fallback-$(date +%F).jsonl
```
Dosyayı **pod yeniden başlatılmadan / dağıtım yapılmadan önce** dışarı alın, olay kaydına ekleyin; DB sorunu
(disk, bağlantı, kilit) giderilince kayıtlar denetim zincirinde **yoktur** — bu bir denetim boşluğu olarak raporlanır.

**Denetim zinciri yeniden başlatıldı (2026-10-23).** Zincirden önce yazılmış (seq'siz) satırları tutan veritabanında
2026-07-28'den beri her denetim satırı `seq = 1` aldı (PostgreSQL NULL'ları azalan sırada öne koyar); bu sürümden
sonra açılıştan ~10 dk sonra bir kez `AUDIT_CHAIN_RESTART` satırı yazılır, pod günlüğünde
`Denetim zinciri YENİDEN BAŞLATILDI` görünür ve "Bütünlüğü doğrula" sağlam zincirde "Zincir <tarih> tarihinden itibaren
doğrulandı — öncesindeki N kayıt onarımdan önce yazıldı, doğrulanamaz" der. Bu bir kurcalama DEĞİL, bilinen hatanın
izidir; eski satırlar yazıldığı gibi durur. Doğrulama hep EN ESKİ yeniden başlatma satırından başlar: ikinci bir
`AUDIT_CHAIN_RESTART` satırı meşru olarak yazılmaz — doğrulamada kırık görünürse elle eklenmiş demektir (olay kaydı açın).
Yeniden başlatma satırı yoksa doğrulama en eski kalan kayıttan başlar; saklama süresi (365 gün) en eski kayıtları
sildiyse şerit "daha eski kayıtlar saklama süresi dolduğu için silindi" der — kırık DEĞİLDİR. `ux_audit_seq` arka planda
YALNIZ bu indeks için kurulur (`grep "ux_audit_seq"`; eski sürüm bir pod son 10 dk'da zincirin bozuk bölümüne yazdıysa
hem açılış kurulumu hem iş bekler, iş bir saat sonra yeniden dener). Bu sürümden önceye GERİ DÖNÜLECEKSE önce
`DROP INDEX CONCURRENTLY IF EXISTS ux_audit_seq;` — yoksa eski kod ikinci denetim yazımından itibaren her kaydı fallback
dosyasına düşürür (`AUDIT DB yazımı BAŞARISIZ`).

## Bellek

Tek pod'da `OOMKilled` = tam kesinti. Prod: limit **3Gi**, request **1.5Gi**, `-XX:MaxRAMPercentage=75`
(heap tavanı ≈2.25Gi) + `-XX:+ExitOnOutOfMemoryError`. Heap dışı pay (~768Mi): metaspace, code cache, thread
yığınları, NIO tamponları ve senaryo izlemesinin k6 alt süreçleri (havuz 2 × en fazla ~256Mi, yumuşak tavan).

```bash
kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" -o jsonpath='{..restartCount} {..lastState.terminated.reason}{"\n"}'
kubectl top pod -n "$NS"
kubectl logs -n "$NS" <pod> --previous | tail -50    # "Terminating due to java.lang.OutOfMemoryError" = heap
```
- `OOMKilled` (çekirdek öldürdü, JVM mesajı yok) → heap değil **RSS** taştı: `config.javaOpts`'ta
  `MaxRAMPercentage=70`'e inin ya da senaryo havuzunu 1'e çekin (Ayarlar → Senaryo İzleme,
  `site.monitor.scripted.pool-size`); kota izin veriyorsa limit ↑ (chart önerisi 3584Mi).
- `OutOfMemoryError` (JVM çıktı) → heap doldu: limit ↑ ya da yük (eşzamanlı kullanıcı, büyük dışa aktarım) incelenir.
- Hedef: çalışma kümesi limitin %85'inin altında.

## Kurumsal vekil CA rotasyonu

SSL-inspection yapan vekilin CA'sı değişince RDAP/dış HTTPS çağrıları `PKIX path building failed` ile düşer.
Yeni zinciri yakalayın (Yönetim → Tanılama → vekil CA zinciri, `/api/admin/diagnostics/proxy-ca-chain`, ya da
`openssl s_client -connect data.iana.org:443 -proxy <vekil:port> -showcerts`) ve PEM'i Ayarlar → Genel →
`site.monitor.trust.ca-bundle-pem` alanına yapıştırın (canlı yüklenir). Helm'deki `config.caBundlePem` yalnız
DB'de değer yoksa kullanılır.

## /metrics erişimi

`/metrics` (Prometheus) 8080'de **kimliksiz** yayınlanır ve Ingress `/` önekiyle dışarıya da açıktır (prod kapısı
P3-6, açık). İçerik: uç envanteri (`http_server_requests{uri}`), tablo boyutları, sürüm/commit — sır/PII yok,
keşif bilgisi. Prometheus pod IP'sinden doğrudan kazır (pod anotasyonları), dolayısıyla kenarda engellemek
kazımayı bozmaz.

Seçenekler (platform ekibi kararı):
1. **Kenarda engelle** — NetScaler'da `/metrics` yoluna dışarıdan gelen isteği reddeden kural (en ucuz, uygulama değişmez).
2. Ingress-nginx snippet (`location = /metrics { deny all; }`) — birçok kümede snippet anotasyonları kapalıdır.
3. Kalıcı: ayrı yönetim portu (`management.server.port`) + Service'te yayınlamama — kod ve chart değişikliği.

Kontrol: kurum ağından `curl -s -o /dev/null -w "%{http_code}\n" https://<host>/metrics` → engellendiyse 403/404.

İzleme ölçümleri (`sitemonitor_*`: takım, izleme ve alan adları, hedefler, alarmlar) `/metrics`'te **YOKTUR** — ayrı
`/metrics/sitemonitor` ucunda, yalnız taşıyıcı belirteçle (`METRICS_EXPORT_TOKEN`) yayınlanır (bkz. "Grafana panosu ve
Prometheus"). Yine de `/metrics*` yollarını kenarda engelleyin: belirteçli uç kaba kuvvete karşı hız sınırlıdır ama kurum
ağına açık olması gerekmez; Prometheus pod IP'sinden küme içinden kazımaya devam eder.

## Herkese açık /check sayfası

`/check` oturum istemeyen bir SSL / TLS / kuantum denetleyicisidir (giriş sayfasındaki "Hızlı kontrol" bağlantısı).
Helm değeri yoktur, varsayılan değerleri şunlardır:

| Ortam değişkeni | Varsayılan | Anlamı |
|---|---|---|
| `PUBLIC_CHECK_ENABLED` | `true` | `false` → sayfa ve bütün `/check` uçları 404 |
| `PUBLIC_CHECK_ALLOW_INTERNAL` | `true` | iç adresler (RFC 1918 / ULA / CGNAT) de denetlenebilir; loopback, link-local, metadata ve ayrılmış aralıklar her zaman reddedilir |
| `PUBLIC_CHECK_RATE_PER_MINUTE` | `10` | istemci IP'si başına dakikalık sınır (küme genelinde) |
| `PUBLIC_CHECK_MAX_CONCURRENT` | `8` | pod başına eşzamanlı denetim; ayrıca IP başına en çok 2 |
| `PUBLIC_CHECK_TIMEOUT_SECONDS` | `8` | bağlantı zaman aşımı (denetimin toplam üst sınırı 30 sn) |

- **İnternete açılacaksa** en az `PUBLIC_CHECK_ALLOW_INTERNAL=false` yapın (`config.extraEnv`). Yoksa dışarıdan biri iç ağın
  443 portlarını bu sayfa üzerinden yoklayabilir. İstenmiyorsa `PUBLIC_CHECK_ENABLED=false`.
- Herkese açık modda yan istek yapılmaz: OCSP / CRL sorulmaz (iptal durumu "denetlenmedi" görünür), HSTS isteği yalnız
  doğrulanmış adrese gider, sunucunun vekil kimlik bilgileri kullanılmaz.
- Kurum geneli kuantum özeti (yalnız sayılar, ad / alan adı yok): Ayarlar → Genel → `site.monitor.public-check.pqc-summary`
  (kapalıysa `/api/public/pqc-summary` 404).
- Kontrol: `curl -s -o /dev/null -w "%{http_code}\n" https://<host>/check` → açıksa 200, kapalıysa 404.

## Kuantum geçişi — SSH ve e-posta denetimi

Kuantum Geçişi → Toplu tarama ve Tedarikçi sunucuları SSH sunucularının ve e-posta (MX) sunucularının kuantum sonrası
anahtar değişimini de ölçer; port 22 izlemesinin ayrıntı penceresinde istenince çalışan bir SSH denetimi vardır. Hiçbiri
zamanlanmış otomatik tarama değildir, alarm açmaz, sertifikanın kuantum seviyesini değiştirmez.

- **Mevcut kayıtlar için davranış değişikliği:** port 22'deki tedarikçi satırları (boş `scan_kind`) ve toplu tarama
  listesindeki çıplak `host:22` girdisi artık **SSH** olarak ölçülür. Port 22'de gerçekten TLS konuşan bir servis için
  `https://host:22` yazın; e-posta için `mx:alanadi`, başka porttaki SSH için `ssh://host:2222`.
- SSH sondası kimlik doğrulaması yapmaz: kimlik satırını ve ilk KEXINIT paketini okuyup bağlantıyı kapatır. Hedef sunucu
  günlüğünde "kimlik doğrulamadan önce kapatılan bağlantı" satırı görünür — güvenlik ekibine haber verin.
- HTTP vekili üzerinden geçmesi gereken kayıt SSH / SMTP ile **ölçülmez** (sonuç "Ölçülmedi: bu bağlantı vekil
  sunucudan geçerdi", bilinmiyor). Port penceresi izlemenin kendi vekil kararını (Otomatik / Açık / Kapalı, NO_PROXY dahil) ve IP sürümünü
  kullanır; doğrulanmış adresler sırayla denenir.
- MX kayıtları uygulama podunun sistem DNS sunucularından okunur (`site.monitor.dns.query-timeout-ms` süresiyle);
  yayılım karşılaştırması listesi (`site.monitor.dns.resolvers`) kullanılmaz. En çok 10 MX ölçülür; fazlası ölçülmemiş
  sayılır ve sonuç en iyi ihtimalle "Kısmen hazır" olur.
- Sınırlar: port penceresi kişi başına dakikada 6, pod başına aynı anda 4 denetim (429 `RATE_LIMITED` /
  `PQC_SSH_BUSY`); toplu taramada ek MX sunucuları taramanın 200 ana bilgisayar sınırından düşer.

## Sayfa kaynak analizi

Sayfa Bütünlüğü izlemesinin detayındaki **Kaynak analizi** sekmesi yalnız kullanıcı isteyince çalışır: izlemenin sayfası
sunucudan indirilir, sayfanın yüklediği nesneler (stil, betik, görsel, yazı tipi, medya, iframe, stilin `url()` ile
çağırdıkları) indirilip boyutu ve süresi ölçülür, bağlantılı belgeler ve diğer bağlantılar önce HEAD ile (boyut
`Content-Length`'ten) denetlenir; not, tahmini
yükleme süresi ve öneriler hesaplanır. İzlemeye dokunmaz (kontrol kaydı, alarm, bildirim yok). JavaScript çalıştırılmaz —
betiğin sonradan yüklediği nesneler görünmez; yükleme süresi bir tahmindir (6 paralel bağlantı varsayımı).

Sınırlar (Ayarlar → Genel → İzleme; canlı, aralık dışı değer varsayılana döner):

| Anahtar | Varsayılan | Aralık |
|---|---|---|
| `site.monitor.page.resource-scan.max-seconds` | 300 | 60–900 |
| `site.monitor.page.resource-scan.concurrency` | 6 | 1–16 |
| `site.monitor.page.resource-scan.max-objects` | 1500 | 100–5000 |
| `site.monitor.page.resource-scan.max-total-mb` | 200 | 10–1000 |
| `site.monitor.page.resource-scan.request-timeout-ms` | 15000 | 2000–60000 |
| `site.monitor.page.resource-scan.retention-days` | 365 | ≥ 30 |

Pod başına aynı anda en çok 2 tarama (fazlası 429 `RESOURCE_SCAN_BUSY`), kişi başına dakikada 3 başlatma (429
`RATE_LIMITED`), izleme başına tek çalışan tarama (409 `RESOURCE_SCAN_RUNNING` — arayüz çalışanı izler). Nesne listesi izleme
başına son 20 çalıştırmada tutulur; özetler (not, süre, boyut — tarih grafiği) 1 yıl.

**Algoritma 3 (2026-11-05): derin analiz, bütçe, eğilim, çok sayfalı analiz.** Analiz artık altı denetim alanı da üretir
(yükleme ve ağ, israf ve önbellek, görsel ve yazı tipi, güvenlik, SEO, erişilebilirlik) ve dört kategori puanı verir. Tarama
sırasında ek istekler: nesnelerden önce sunucu başına bağlantı ölçümü (en çok 30 sunucu, 6 paralel, adım başına 5 sn, toplam
15 sn; vekil üzerinden gidilen sunucu ölçülmez) ve en çok 10 kaynak haritası HEAD isteği (15 sn). Çerez DEĞERİ hiçbir yerde
saklanmaz; algoritma 3 adreslerinde sorgu dizesindeki gizli değerler maskelenir. Kütüphane açıkları çevrimdışı katalogdan
gelir (2026-11-04 tarihli, yalnız CVE kimlikli girdiler); katalog güncel değilse yeni açıklar görünmez.

İzleme başına **performans bütçesi** (`PUT /api/monitoring/page/{id}/resource-budget`; düzenleme yetkisi gerekir) analiz
sonucunda "aşıldı / geçti / ölçülemedi" bandı olarak görünür — alarm ya da bildirim ÜRETMEZ. **Eğilim**
(`…/resource-scans/trend?days=30|90|365`) en çok 200 analiz noktası ve en hızlı büyüyen nesneleri verir.

**Çok sayfalı analiz** ("Siteyi analiz et"): ana sayfanın aynı sunucudaki iç bağlantılarından en çok N − 1 sayfa
(`site.monitor.page.resource-scan.max-pages`, varsayılan 10, 2–20) taranır; ortak nesneler bir kez indirilir; süre bütçesi
bütün site içindir (`site.monitor.page.resource-scan.site-max-seconds`, 900, 120–900). Bütçe dolunca kalan sayfalar
"taranmadı" olur ve sitenin analizi "eksik" işaretlenir (`analysis.site.incomplete`; özetin "sınırlı" işareti yalnız ana
sayfa içindir). Başka sunucuya yönlenen sayfa (ör. SSO) analiz edilmez (`PAGE_OFFSITE`); ana sayfanın kırık bağlantıları
iç sayfa adayı olmaz. Sürerken "Site · sayfa n / N" ilerlemesi görünür (her pod'dan okunur).

| Anahtar | Varsayılan | Aralık |
|---|---|---|
| `site.monitor.page.resource-scan.max-pages` | 10 | 2–20 |
| `site.monitor.page.resource-scan.site-max-seconds` | 900 | 120–900 |

Sürüm geçişinde eski pod algoritma 2 üretir, "Siteyi analiz et" isteğini tek sayfa analizi olarak koşar (arayüz bunu
söyler) ve bütçe / eğilim uçlarına 404 döner. Geri almada yeni kolonlar kalır, kullanılmaz.

**Tüm site taraması (2026-11-15, "Tüm siteyi tara").** Çok sayfalı analizin büyük kipi: ana sayfanın bağlantıları, site
haritası ve taranan HER sayfanın bağlantıları (her derinlikte, genişlik önce) aynı sunucudaki sayfalarla taranır. **Hedef
siteye giden trafik bir koşuda en çok 2500 sayfa, 150 dk, 7500 MB ve 75 000 nesneye çıkabilir** (2026-11-15'te 1000 sayfa /
60 dk'dan yükseltildi) — büyük bir siteyi
istemeden önce site sahibini / güvenlik ekibini bilgilendirin (WAF / hız sınırı tetiklenebilir). Önce `robots.txt` okunur
(yalnız `Sitemap:` satırları, en çok 20); site haritası yoksa `/sitemap.xml` denenir; dizin dosyaları iki düzey açılır (en çok
50 dosya, dosya başına 10 MB, gzip açılmış en çok 50 MB, dosya başına en çok 50 000 adres; site haritası evresi en çok 120 sn,
yalnız izlenen host'tan). Bütçe dolarsa taranmayan sayfalar adıyla listelenir ve analiz "Kaldığı yerden sürdür" ile devam
ettirilir (zincir en çok 5000 sayfa). Pod başına eşzamanlı tarama sınırı (2) bunu da sayar — tek koşu pod'un iki tarama
yuvasından birini en çok 150 dk tutar (en çok 180 dk'ya ayarlanabilir). Eski sürümden kalan, değiştirilmiş (kaydedilmiş)
ayar değerleri yükseltmeyle değişmez — Ayarlar'da yeni sınırlara elle çekin. Bellek: benzersiz nesne başına bir ölçüm kopyası
tutulur (75 000 nesnede ≈ 150 MB üst sınır).

| Anahtar | Varsayılan | Aralık |
|---|---|---|
| `site.monitor.page.resource-scan.full-site-max-pages` | 2500 | 20–2500 |
| `site.monitor.page.resource-scan.full-site-max-seconds` | 9000 | 300–10800 |
| `site.monitor.page.resource-scan.full-site-max-total-mb` | 7500 | 200–25000 |
| `site.monitor.page.resource-scan.full-site-max-objects` | 75000 | 2000–150000 |

**Görsel indirme ucu (2026-11-14, görsel aracı).** Kaynak analizinin bulduğu bir görselin özgün baytlarını kullanıcıya
indirir (`POST /api/monitoring/page/{id}/resource-scans/{scanId}/image`; Sayfa Hızı için
`POST /api/monitoring/pagespeed/{id}/image`): **her istek izlenen siteye giden yeni bir GET'tir** (izlemenin vekil kararıyla,
her yönlendirme adımında güvenlik kuralı). Yalnız o taramanın (ya da Sayfa Hızı ölçümünün) kaydettiği görsel adresi kabul
edilir — başka adres 404, dışarıya istek gitmez. Sınırlar: görsel başına 25 MiB (aşan 413), toplam süre ≤ 130 sn
(ingress / Route / NetScaler zaman aşımı en az 960 sn olmalı — 900 sn'ye dek süren yönetim işleri için; bkz. PROD_DEPLOY_CHECKLIST "Route / NetScaler sınırları"), pod başına aynı anda 4, kişi başına aynı anda 2 ve dakikada 60, hedef
host başına dakikada 30 (429). https → http yönlendirme izlenmez (502 `TLS_DOWNGRADE`). Başarılı her indirme
`PAGE_RESOURCE_IMAGE_DOWNLOAD` denetim kaydı yazar. Görselin işlenmesi (küçültme, biçim) tamamen tarayıcıda yapılır;
sunucuya dosya yüklenmez.

**Sorun giderme.**
- *Tarama "yarıda kaldı" (INTERRUPTED):* çalıştıran pod kapandı ya da 45 sn kalp atışı yazamadı. Yeniden çalıştırın.
  "İptal edildi" ise bir kullanıcı iptal etti (`PAGE_RESOURCE_SCAN_CANCEL` denetim kaydı).
- *Algoritma 2 (2026-10-31):* vekil kararı her nesnenin kendi adresiyle (NO_PROXY dahil) verilir; kırık kararı Sayfa
  Bütünlüğü izlemesiyle aynıdır (401 / 403 / 429 / 503 ve WAF engelleri "doğrulanamadı", kırık değil); `<noscript>` içi,
  oynatılmayan videolar ve kullanılmayan font biçimleri sayılmaz. Bu yüzden eski analizlerle not karşılaştırılmaz
  (arayüz uyarır).
- *Ölçülmüş görsel kazancı:* en büyük 20 JPEG / PNG ikinci kez indirilip sunucuda yeniden sıkıştırılır (boyut
  küçültülmez) — hedefe o kadar ek trafik gider; pod başına 2 eşzamanlı, 200 MB çözme bütçesi.
- *Çok nesneli sayfada "ölçüm sınırlı" notu:* süre / nesne / toplam indirme tavanından biri doldu; sayılar alt sınırdır.
  Gerekirse ilgili ayarı yükseltin (tek pod'da bant genişliği ve CPU'yu düşünün).
- *Nesneler "kırık" görünüyor ama tarayıcıda açılıyor:* ölçüm pod'dan yapılır (izlemenin vekil kararıyla). Pod'un çıkışını
  kontrol edin (`scripts/multipod-egress-check.sh`); iç ağ / döngü adresleri güvenlik kuralına takılır (`BLOCKED`).
- Denetim: her başlatma `PAGE_RESOURCE_SCAN_RUN` (İzleme kategorisi) olarak yazılır.

## Veritabanı sorgu izleme

11. izleme türü (`?tab=dbquery`, 2026-10-31): kayıtlı bir veritabanı bağlantısında (PostgreSQL, Microsoft SQL Server,
Oracle, MySQL / MariaDB) **yalnız okuyan** bir SELECT çalıştırır, sonucu kurallara göre değerlendirir; kural ihlalinde (uyarı / kritik) ya da
sorgu çalıştırılamadığında alarm üretir. Alarm türleri: `DBQUERY_FAIL` (bağlantı / kimlik / sorgu hatası, zaman aşımı —
kesinti), `DBQUERY_THRESHOLD` (kural ihlali — iş alarmı, kesinti değil), `DBQUERY_SLOW` (sorgu süresi eşiği). Taramaları
yalnız tarama lideri koşar (dağıtık kontrollere dahil değil).

**Bağlantı hesabı (ZORUNLU ön koşul).** İzleme bağlantısında **en az ayrıcalıklı, salt-okur** bir veritabanı hesabı kullanın:
yalnız izlenecek tablo / görünümlerde SELECT; EXECUTE, DML, DDL ve yönetici rolü YOK. Sorgu güvenlik denetimi ve salt-okur
oturum (PostgreSQL `READ ONLY` işlem + `statement_timeout` / `lock_timeout`, MSSQL `READ UNCOMMITTED` + `LOCK_TIMEOUT`, Oracle
`SET TRANSACTION READ ONLY`, MySQL / MariaDB `READ ONLY` işlem + `READ COMMITTED` + `innodb_lock_wait_timeout` 2 sn +
`max_execution_time` / `max_statement_time`) çok katmanlı korumadır, ama veritabanında **önceden var olan** bir fonksiyonun yan etkisini
bilemez: Oracle'da `PRAGMA AUTONOMOUS_TRANSACTION` ile yazan bir fonksiyon salt-okur işleme tabi değildir; MySQL / MariaDB'de
niteliksiz bir saklı fonksiyon ya da FEDERATED tablo metinden ayırt edilemez. Asıl güvence
hesabın yetkileridir.

**Sorgu kuralları (kayıtta, denemede ve her çalıştırmadan önce denetlenir).** Tek ifade; yalnız `SELECT` / `WITH`; DDL / DML /
DCL / TCL, `SELECT … INTO`, `FOR UPDATE`, kilit ipuçları, veri değiştiren CTE, uzak nesne (Oracle dblink, MSSQL dört parçalı
ad), tehlikeli fonksiyonlar (`pg_sleep`, `pg_read_file`, `dblink`, `xp_*`, `sp_*`, `OPENROWSET`, `DBMS_*`, `UTL_*`, `WAITFOR`,
sıra / sequence …), kullanıcı / paket fonksiyonu çağrıları ve JDBC `{…}` kaçışları reddedilir. **MSSQL'de her tablo
`WITH (NOLOCK)` taşımalıdır** (yalnız NOLOCK / READUNCOMMITTED ipucu kabul). **MySQL / MariaDB'de** ayrıca `/*! … */` /
`/*M! … */` çalıştırılabilir yorumlar, `SLEEP`, `BENCHMARK`, `LOAD_FILE`, `GET_LOCK` / `RELEASE_LOCK` / `IS_FREE_LOCK`,
`INTO OUTFILE` / `DUMPFILE` / `@değişken`, `FOR UPDATE` / `FOR SHARE` / `LOCK IN SHARE MODE`, `HANDLER`, `SET`, `:=`, `LOAD DATA`,
`CALL`, `DO`, `PREPARE` / `EXECUTE` ve `sys` / `mysql` şemalarının okunması reddedilir (`information_schema` /
`performance_schema` serbest); `--` yorumu ancak ardından boşluk gelirse yorumdur. Bağlantı `sql_mode`'undaki
`ANSI_QUOTES`, `NO_BACKSLASH_ESCAPES` gibi bayraklar sorgudan önce oturumdan kaldırılır (denetimin okuduğu dil sunucunun
okuduğuyla aynı kalsın). Ayrıştırılamayan sorgu kaydedilmez (KATI).
Sorgu ≤ 10 000 karakter. Red iletisi nedeni ve düzeltmeyi söyler (`dbq.guard.<KOD>`).

**Veri görünürlüğü.** Sorgunun sonuç satırları arayüzde hiçbir yerde gösterilmez ("Sorguyu dene" yalnız durum, süre, satır
sayısı, kolon adları ve kural sonucu döndürür); yalnız alarm anındaki satırlar (≤ 50 × 20, hücre ≤ 200 karakter, maskeli
kolonlar `••••`) alarm maili ve alarm ayrıntısında görünür; ayrıntıdaki satırları yalnız izlemenin takımı (kendi kapsamı)
ve global yönetici görür — 7/24 operatörü ve erişim paylaşımıyla okuyan yalnız satır sayısını görür. Satırlar gönderim
anındaki GÜNCEL maske / "satırları maile ekle" ayarıyla yakalanır. DB hata iletilerindeki veri değerleri (dönüşüm hatası
vb.) temizlenir. **Kabul edilen kalıcı risk:** her kural bir sayı ölçer (çalıştırma başına en çok 10 kural değeri; deneme
yanıtında ve kontrol geçmişinde görünür) — bu, eşik izlemenin doğasıdır; hassas tabloları izleme hesabından gizleyin.
"Sorguyu dene", "Maliyeti denetle" ve "Şimdi kontrol et" kullanıcı başına küme çapında saatte `test-per-hour` (60)
çalışmayla sınırlıdır (tek sayaç; 10 sn oturum ve 20 sn izleme beklemesine ek; sabit pencere — kayan bir saatte en kötü ≈ 2
kat; veritabanı meşgul olduğu için çalışmayan deneme ya da elle kontrol sayılmaz). Satır yoksa alarm ayrıntısı nedenini
söyler (satırlar maile eklenmiyor / izleme okunamadı).

**Bağlantılar** takım belgesidir (Veritabanı Sorgu İzleme → Bağlantılar): yalnız sahip takım görür ve kullanır, erişim
paylaşımı ve 7/24 açmaz (izleme listesinde 7/24 operatörü yalnız bağlantı adını ve türünü görür); izleme düzenleyebilen
takım üyesi yönetir. **Erişim paylaşımı (EDIT / DELETE):** paylaşımla düzenleyen kişi bağlantıyı, sorguyu, kuralları,
maskeleri, mail içeriğini, yavaş sorgu eşiğini, zaman aşımını ve satır tavanını değiştiremez; paylaşım takımında izleme
açamaz / oraya kopyalayamaz; sorgu deneyemez, maliyet denetleyemez (403). EXECUTE ile "Şimdi kontrol et" kayıtlı sorguyu
çalıştırır. **İzleme adı tüm takımlarda tekildir** (alarm adla eşlenir; PostgreSQL `ux_dbqm_name_lower`). Aynı adlı eski
kayıtlar varsa açılışta uyarı yazılır ve dizin kurulmaz — biri yeniden adlandırılınca sonraki açılışta kurulur:
`SELECT LOWER(name), COUNT(*) FROM dbquery_monitors GROUP BY 1 HAVING COUNT(*) > 1;` Parola şifreli saklanır (`SITE_MONITOR_SECRET_KEY`, anahtar
döndürme konumu `dbquery_connection_password`) ve asla geri gösterilmez; sunucu / port / veritabanı / kullanıcı / takım değişince
ya da güvenlik gevşetilince parola yeniden istenir. Ana makine SSRF kuralından geçer ve doğrulanan IP'ye bağlanılır. Kullanan izleme
varken bağlantı silinemez (409). Sağlık paneli son denemeyi, son kullanımı, son hatayı ve kullanan izlemeleri gösterir.

**Çıkış (egress).** İzlemenin çalıştığı pod (tarama lideri; her pod lider olabilir) izlenen veritabanının portuna erişebilmeli
(varsayılan PostgreSQL 5432, MSSQL 1433, Oracle 1521, MySQL / MariaDB 3306). Çok pod'da her düğümde doğrulayın:
`NS=… REL=… TARGETS="db1.kurum:1433 db2.kurum:1521" bash scripts/multipod-egress-check.sh <düğüm…>`.

**Zamanlama.** Aralık (60 sn – 7 gün) ya da cron (5 / 6 alan, `@hourly` / `@daily` / `@weekly` / `@monthly`, Europe/Istanbul;
ardışık iki tetik ≥ `min-interval-seconds`); izinli pencereler, yasak pencereler, tatil takvimi (Ayarlar → Platform → Tatil
takvimi, global yönetici; 2026–2035 resmî tatilleri Diyanet takviminden hazır gelir — boş takvime ilk açılışta, var olan
kurulumda yalnız HİÇ günü olmayan yıllara tek seferlik eklenir (nişan `2026-11-15-holiday-calendar-10y`; tamamen boş
takvim bilinçli sayılır, ona gün eklenmez); resmî karar ya da
köprü gün farklıysa buradan düzeltin) ve ek
tarihler. 15 dakikadan fazla geciken cron tetiği (lider yoktu, pod yeniden başladı) kaçırılmış sayılır, geç çalıştırılmaz.
Aralık kipi ızgaradadır (gecikme birikmez, geç kalınca ileri atlanır). Teyit veritabanı izni alamazsa (10 sn) ilk zamanlanmış
ölçüm kanıt sayılır ve alarm yine açılır; kurtarma (kapanış) ise ölçüm ister. Değişim kuralı teyit boyunca zinciri başlatan
çalıştırmanın tabanına göre ölçülür. Zamanlama ya da tatil takvimi değişince plan hemen
yeniden kurulur. Eşzamanlılık sınırı yüzünden atlanan çalışma yalnız izinli bir anda yeniden denenir; 10 dakikadan uzun
süren atlama genel bakışta ve kartta "gecikmiş" görünür. Sorgular tarama liderinin kendi havuzunda (`dbquery-run-N`)
koşar, öteki izleme türlerinin iş parçacıklarını meşgul etmez.

**Ayarlar** (Ayarlar → Genel → Veritabanı Sorgu İzleme; hepsi GLOBAL_ONLY, canlı):

| Anahtar (`site.monitor.dbquery.` öneki) | Varsayılan | Not |
|---|---|---|
| `alert-enabled` | true | Tür alarmlarını kapatır (açık alarmlar sessiz kapanır) |
| `max-concurrency` / `per-connection-concurrency` | 4 / 2 | Pod / bağlantı başına eşzamanlı sorgu; dolu → o tur atlanır (DB_BUSY) |
| `max-timeout-seconds` | 60 | İzleme zaman aşımı tavanı (5–60) |
| `max-rows-cap` | 5000 | Okunacak satır tavanı |
| `mail-max-rows` / `mail-max-columns` | 50 / 20 | Alarm satırı sınırları |
| `min-interval-seconds` | 60 | En sık çalışma |
| `plan-check-mode` | WARN | Kayıtta maliyet ön kontrolü (PG + MSSQL + MySQL / MariaDB EXPLAIN): OFF / WARN / BLOCK |
| `max-plan-cost` / `max-plan-rows` | 1 000 000 / 10 000 000 | BLOCK / WARN eşikleri |
| `manual-cooldown-seconds` | 20 | "Şimdi kontrol et" beklemesi |
| `test-per-hour` | 60 | Kullanıcı başına saatlik "Sorguyu dene" + "Maliyeti denetle" + "Şimdi kontrol et" + "Bağlantıyı dene" (2026-11-05'ten beri) sınırı (küme çapında, 5–600) |

Saklama: `site.monitor.metrics.dbquery.retention-days` (180), alarm satırları `site.monitor.dbquery.alert-rows.retention-days`
(90; açık alarmın satırı silinmez). Yeniden uyarı: `site.monitor.realert.dbquery-minutes` (0 = genel aralık). Tarama tıkı
`site.monitor.dbquery.interval-ms` (30000, açılışta).

**Hesap yetkisi ve TLS (2026-10-31).** "Bağlantıyı dene" hesabın yazma / yönetici yetkilerini okur ve sağlık paneline
yazar. `writable-account-mode` (OFF / WARN / BLOCK, varsayılan WARN): BLOCK'ta yazabilen hesapla izleme kaydedilmez ve
çalışmaz (`DB_ACCOUNT_WRITABLE`); yetki okunamazsa engellemez. MSSQL'de yalnız veritabanı düzeyi yetkiler okunur — tek tabloya
verilmiş GRANT görülmez. Bağlantı formundaki salt-okur hesap betiğini DBA'ya verin. Kurum CA demeti PostgreSQL ve MSSQL
sürücülerine bağlıdır; Oracle'da TCPS (port 2484) seçilebilir. Yeni PostgreSQL bağlantısı varsayılan `require`. DBA tarafında
oturum `SiteMonitor dbq#<id>` adıyla görünür, sorgunun başında aynı adla bir yorum vardır.

**MySQL / MariaDB (2026-12).** Sürücü MariaDB Connector/J (LGPL-2.1; MySQL 8 sunucularına da bağlanır — GPL'li MySQL
Connector/J kullanılmaz). JDBC adresi yalnız formdaki alanlardan kurulur (`jdbc:mariadb://…`, kullanıcı adresi / özellik yok);
soket SSRF denetiminden geçen IP'ye sabitlenir. TLS kipleri `verify-full` (varsayılan: zincir + sunucu adı, kurum CA demetiyle),
`verify-ca`, `trust`, `disable` (son ikisi formda uyarı). "Bağlantıyı dene" sunucunun türünü ve sürümünü gösterir
(ör. `MariaDB 10.11.6-MariaDB`, `MySQL 8.0.36`) ve `SHOW GRANTS FOR CURRENT_USER()` ile yazma / `FILE` / yönetici yetkisini
okur (hesaba rol verilmişse rolün yetkileri görünmez: bilgi notu çıkar ve salt-okur olup olmadığı "bilinmiyor" kalır). Maliyet denetimi `EXPLAIN FORMAT=JSON`. Parolanın son kullanma
tarihi ek yetki olmadan okunamadığı için bu türde her zaman "bilinmiyor" (bildirim gitmez). Ek sunucu / yük devretme alanları
bu türde yoktur. Sorgu süresi MySQL'de `max_execution_time`, MariaDB'de `max_statement_time` ile sınırlanır; ikisi de yoksa
yalnız JDBC sorgu zaman aşımı geçerlidir. **Gerçek bir MySQL / MariaDB sunucusuyla doğrulanmadı** (sahte JDBC ile test edildi);
ilk kurulumda bir test bağlantısıyla TLS, sürüm satırı ve salt-okur oturumu doğrulayın.

**Değerlendirilemeyen sonuç.** Sorgu çalışıp kural ölçülemezse (kolon yok, sayı değil, zaman damgası değil) çalıştırma
"değerlendirilemedi" kaydedilir (kesinti değil); `unknown-alert-runs` (3) ardışık böyle çalıştırma "Hatalı sorgu"
alarmı açar (`DB_RULE_UNEVALUABLE`). Sorgu ya da kural değişince değişim kuralının tabanı yeniden kurulur. **Kabul edilen
görünürlük (kullanıcı kararı):** 7/24 operatörü ve paylaşımla okuyan, başka takımın ölçülen değerlerini (liste, geçmiş, CSV)
görür; satırlar, bağlantı adresi ve sorgu denemesi onlara kapalıdır.

**Ayarlar (ek):** `unknown-alert-runs` (3, 0 = kapalı, ≤ 20), `writable-account-mode` (WARN), `local-timezone`
(`Europe/Istanbul` — tazelik kuralında saat dilimi OLMAYAN zaman damgaları bu dilimle okunur; kural kendi dilimini
verebilir; 5 dakikadan fazla ilerideki değer "değerlendirilemedi" olur). PostgreSQL ≤ 14'te `public` şemasındaki herkese
açık CREATE yalnız bilgi olarak gösterilir, hesabı "yazabilir" yapmaz.

**Sürüm geçişi uyarısı:** tüm pod'lar bu sürüme geçene dek tazelik / mevsimsel kural ve "yalnız seçili kolonlar" kipli izleme
oluşturmayın — eski pod bu ayarları bilmez (alarm mailine ilk N kolon gider; maskeler yine uygulanır). Tatil takvimi bitmek üzereyse
(60 gün) uyarı çıkar; global yönetici gelecek yılın sabit tarihli resmî tatillerini tek tıkla ekler, dini bayramlar elle girilir.

**Sorun giderme (kontrol geçmişindeki neden kodu).**
- `DB_UNREACHABLE` / `DB_DNS` / `DB_TIMEOUT`: pod'dan veritabanına ulaşılamıyor ya da sorgu zaman aşımına uğradı — çıkış
  kuralı, port, ad çözümleme; zaman aşımı sürüyorsa sorguyu daraltın (indeks, WHERE, TOP / FETCH FIRST) ya da zaman aşımını artırın.
- `DB_AUTH`: kullanıcı / parola reddedildi — bağlantıyı düzenleyip parolayı yeniden girin.
- `DB_ACCOUNT_WRITABLE`: bağlantı hesabı yazabiliyor ve `writable-account-mode=BLOCK` — salt-okur hesap kullanın.
- `DB_RULE_UNEVALUABLE`: kurallar art arda değerlendirilemedi — kolon adlarını / kural türünü düzeltin.
- `DB_SQL_ERROR`: sorgu veritabanında hata verdi (kolon / tablo yok, yetki yok, tür dönüşümü).
- `DB_GUARD_REJECTED`: kayıtlı sorgu güncel güvenlik kurallarına takıldı (sürüm sonrası daha katı kural) — sorguyu düzeltin.
- `DB_BLOCKED`: ana makine iç ağ / meta veri kuralına takıldı (`site.monitor.ssrf.*`).
- `DB_PROFILE_MISSING` / `DB_PROFILE_OTHER_TEAM` / `DB_SECRET_UNREADABLE`: bağlantı silinmiş, başka takımda ya da parola
  çözülemiyor (anahtar değişti — parolayı yeniden girin).
- `DB_BUSY` (kayıt yazılmaz): eşzamanlılık sınırı doldu; sık görülüyorsa `max-concurrency` / `per-connection-concurrency`.
- Ağır sorgu uyarısı (plan maliyeti): `plan-check-mode=BLOCK` ile kaydı engelleyin; çalışmada zaman aşımı + satır sınırı +
  iptal bekçisi (zaman aşımı + 5 sn `cancel`, + 15 sn `abort`) sınırlar.
- Denetim: `MONITOR_*` (kaynak `DBQUERY_MONITOR`), `DBQUERY_CONNECTION_CREATE|UPDATE|DELETE|TEST`,
  `DBQUERY_TEMPLATE_CREATE|UPDATE|DELETE`, `HOLIDAY_CALENDAR_SAVE`. Parola hiçbir yere yazılmaz; istek günlüğü bu uçların
gövdesini yazmaz. İzleme oluşturma / güncelleme / geri yükleme farkı ve değişiklik geçmişi sorgu metnini içerir (geri
yükleme için gerekli; ilk 512 karakter); "Sorguyu dene" denetimi yalnız uzunluk ve özet (hash) taşır.


**Kullanıcı deneyimi paketleri (2026-11-05).** Bağlantı denemesi artık altı adımı ayrı ayrı gösterir (DNS → TCP → TLS →
giriş → sorgu → yetki) ve her başarısız adım için ne yapılacağını söyler. TCP adımı veritabanına sürücüden önce düz bir soket
açtığı için PostgreSQL günlüğünde her denemede bir "incomplete startup packet" satırı, SQL Server'da bir ön-giriş notu
görülebilir — zararsızdır. Bağlantının "Son 24 saat" sağlık kartı (`GET …/connections/{id}/health`) yalnız bağlantının kendi
takımına açıktır. "Düzelt" (`POST …/dbquery/sql-fix`) veritabanına gitmez; önerilen her sorgu yine güvenlik denetiminden geçer.
Kartta son 24 saatin değer eğilimi, grafikte alarm dönemleri ve değişiklik işaretleri, alarm postasında ilk ihlal zamanı + kaç
çalıştırmadır sürdüğü + son 10 değer görünür (yalnız ölçülen değer — satır verisi değil). Yeni kural türleri: **olağan dışı
değer** (son N çalıştırmanın olağan bandı, isteğe bağlı günlük / haftalık mevsimsellik) ve **donmuş değer** (N çalıştırmadır
değişmeyen değer); taban kurulurken (en az örnek sayısı dolana dek) kural ne ihlal ne de "kanıt yok" sayılır.

**İnceleme düzeltmeleri (2026-11-05) — operatörü ilgilendirenler.**

- **Bağlantı denemesi saatlik hakkı harcar.** TCP ve giriş adımları iç ağda "bu port açık mı" sorusunu yanıtladığı için
  "Bağlantıyı dene" de kullanıcının küme çapındaki saatlik deneme sayacından düşer (`test-per-hour`; sorgu denemesi, maliyet
  denetimi ve elle kontrolle ORTAK sayaç). Aşımda 429 `RATE_LIMITED` + `Retry-After`. Deneme çalıştırıcıya hiç ulaşmadıysa
  (`DB_BUSY`, parola çözülemedi, bağlantı silindi) hak geri verilir. Aynı oturumdan iki deneme arasında 5 sn beklenir.
- **`sql-check` / `sql-fix` 429 = yük sınırı, hata değil.** Canlı yazım denetimi ve "Düzelt" veritabanına gitmez ama sorgu
  ayrıştırma izinlerini (`max(2, CPU)`) zamanlanmış çalıştırmalarla paylaşır. `DBQUERY_BUSY` = pod'daki etkileşimli istek
  sınırı doldu (izin sayısı − 1; en az bir izin her zaman zamanlanmış çalıştırmalara kalır), `RATE_LIMITED` = kullanıcı başına
  dakikada 60 canlı denetim / 20 düzeltme önerisi. Arayüz bunu nötr "beklemede" notuyla gösterir ve birkaç kez kendisi yeniden
  dener; yapılacak bir şey yoktur. Zamanlanmış çalıştırmalarda `DB_BUSY` (ayrıştırma izni 3 sn'de alınamadı) sık görülüyorsa
  pod CPU'suna bakın. `sql-fix` artık `db_type` ister (yoksa 400); `CHECK_TIMEOUT` = güvenlik denetiminin süresi doldu (sorgu
  reddedilmedi) — birkaç saniye sonra yeniden deneyin.
- **Sağlık kartında "Bağlantı hatası" yalnız bağlantı sınıfıdır** (ulaşılamadı, DNS, zaman aşımı, kimlik, sürücü, engellendi).
  SQL hatası, yazabilen hesap reddi ya da çözülemeyen parola ayrı satırda sayılır — bağlantı sağlamdır, sorguya / hesaba bakın.
  "Son durum" yalnız zamanlanmış çalıştırmadandır.
- **Olağan dışı değer kuralı — kontrollü uyum.** Kuralı ihlal eden çalıştırmalar tabana girmez (kalıcı bir sapma kendi
  bandını genişletip alarmı sahte kapatmasın). Değer kalıcı olarak yeni bir düzeye geçtiyse alarm, pencere kadar (varsayılan
  30) ardışık ihlal çalıştırmasından sonra yeni düzey olağan sayılınca kendiliğinden kapanır — 5 dk aralıklı bir izlemede bu
  yaklaşık 2,5 saattir. Daha hızlı uyum isteniyorsa pencere küçültülür. Eşik denemesi aynı kuralı kullanır ve mevsimsiz akıllı
  kurallarda canlıyla aynı sayıda çalıştırma geri bakar.
- **Saklama denetimi.** Tabanı kontrol geçmişi saklama süresi (`site.monitor.metrics.dbquery.retention-days`, 180) içinde
  hiç dolamayacak bir olağan dışı değer kuralı kaydedilemez (400, "En az örnek" alanında `rules[N].min_samples` hatası; ör.
  haftalık mevsimde 180 gün ≈ 25 hafta). Ayar sonradan kısaltılırsa var olan kurallar kendiliğinden yeniden denetlenmez.
  `ANOMALY_SEASON_RARE` uyarısı (engellemez): mevsimsel kural + 1 saatten uzun ve günü / haftayı tam bölmeyen aralık — taban
  çok geç dolar; günü bölen bir aralık (1, 2, 3, 4, 6, 8, 12, 24 sa) seçin.
- **`insufficient_samples` ("örnek yetersiz").** Geçmiş yeterince çalıştırma içerdiği hâlde değeri boş ya da ihlal eden
  satırlar yüzünden örnek "en az örnek" sayısının altında kaldı. Bu bir kanıt eksikliğidir: kontrol satırı "değerlendirilemedi"
  (UNKNOWN) yazılır, açık eşik alarmı kanıtsız kapanmaz ve `unknown-alert-runs` (3) ardışık böyle çalıştırma "kural
  değerlendirilemedi" alarmını (`DBQUERY_FAIL`, `[DB_RULE_UNEVALUABLE]`) açabilir. Çare: sorgunun değer döndürdüğünü denetleyin,
  "en az örnek" sayısını düşürün ya da pencereyi büyütün. Yeni / kısa geçmişteki "taban kuruluyor" (`building_baseline`) ise
  alarm beslemez.
- **Alarm postasında maskeli kolonun ölçüsü `••••`.** Kuralın kolonu izlemenin güncel maskeli kolonlar listesindeyse ölçülen
  değer, "Son Değerler" tablosu, kural tablosunun "Gelen" değeri ve özet postada gizlenir; değer değerlendirme için
  veritabanında kalır. Postadaki "Son Değerler" serisi sorgu değişince kesilir (eski sorgunun ihlalleri sayılmaz).

Sürüm geçişi: eski pod bu yeni alanları üretmez, `sql-fix` ve `…/health` uçlarına 404 döner, olağan dışı / donmuş kuralları
okurken düşürür ve kaydederken reddeder — bu kuralları bütün podlar yeni sürümdeyken tanımlayın. Eski pod bağlantı
denemesini saatlik haktan düşürmez, etkileşimli denetim kapısı ve postada ölçü maskelemesi yoktur.

## Nabız izleme

12. izleme türü (`?tab=heartbeat`, 2026-11-26): SiteMonitor bir yeri yoklamaz; **zamanlanmış iş** (yedek, gece aktarımı,
cron betiği) bittiğinde SiteMonitor'e sinyal gönderir. Beklenen sinyal gelmezse, iş "başarısız" bildirirse ya da çalışma
izin verilen süreyi aşarsa alarm açılır. Alarm türleri: `HEARTBEAT_LATE` (beklenen sinyal tolerans dolana dek gelmedi),
`HEARTBEAT_FAIL` (iş başarısız bildirdi — teyitsiz açılır), `HEARTBEAT_OVERRUN` (`/start` ile başlayan çalışma azami süreyi
aştı). Üçü de **iş alarmıdır, kesinti değildir**: fırtınaya girmez, ağ kesintisi bastırmasına girmez, durum sayfasında en çok
"kısmen etkilenmiş" görünür.

**İşten gönderim.** Adres izlemenin "Bağlantı" sekmesindedir:
`POST https://<host>/api/public/heartbeat/<kimlik>` (başarı; `/success` de olur), `…/start` (başladı), `…/fail` (başarısız).
Anahtar **yalnız başlıkta** gider: `X-Heartbeat-Key: hbk_…`. İsteğe bağlı: `X-Heartbeat-Run-Id` (≤ 64, harf / rakam / `._:-` —
başlangıç ile sonucu eşler; **her çalışmada farklı olması önerilir**, ör. `yedek-$(date +%Y%m%d)`), `X-Heartbeat-Exit-Code` (tam sayı; başarı yolunda sıfır dışı kod BAŞARISIZ sayılır), gövde
≤ 8 KiB (JSON `{"message", "run_id", "exit_code"}` ya da düz metin = ileti). Yanıt `200` +
`{"success":true,"signal":…,"next_expected_at":…,"deadline_at":…}` (çok kısa biten çalışmada ek olarak `"reason":"SHORT_RUN"`,
aşağıya bakın). Örnek (cron):

```bash
curl -fsS -m 10 --retry 3 -X POST -H "X-Heartbeat-Key: $SM_HEARTBEAT_KEY" \
  https://<host>/api/public/heartbeat/hb_XXXXXXXXXXXXXXXXXXXXXX
```

**run_id ve tekrar gönderim.** Aynı `run_id` + aynı sinyal **yarım periyot** içinde (aralığın yarısı; en az 30 sn, en çok
12 sa) yeniden gelirse ve araya yeni bir `/start` girmemişse bu bir **tekrar gönderimdir** (`curl --retry`): yanıt `200` +
`"duplicate":true`, ikinci satır yazılmaz, çift sayılmaz. Aynı değer bir **sonraki çalışmada** (ör. her gece sabit
`nightly-backup`) yeni çalışmadır ve sayılır — tekillik anahtarı çalışmanın dönemini taşır (`run:<izleme>:<SİNYAL>:<runId>#<önceki
sonuç / başlangıç anı>`), iki pod'a aynı anda düşen iki kopya yine tek satırdır. Yarım periyottan geç gelen kopya yeni çalışma
sayılır; bu yüzden her çalışmada farklı bir değer önerilir.

**Hata kodları (işin günlüğünde görülür).**

| Yanıt | Kod | Ne yapılır |
|---|---|---|
| 400 | `HEARTBEAT_KEY_IN_URL` | Anahtar adreste gönderilmiş; kaydedilmedi. Başlığa taşıyın ve **anahtarı yenileyin** (adres günlüklere yazılmış olabilir). |
| 400 | `VALIDATION_FAILED` | `run_id` / `exit_code` / gövde biçimi; alan adı yanıtta. |
| 401 | `HEARTBEAT_KEY_MISSING` / `HEARTBEAT_UNAUTHORIZED` | Başlık yok / anahtar yanlış ya da süresi dolmuş, kimlik yok, anahtar hiç üretilmemiş (hepsi aynı yanıt). |
| 403 | `HEARTBEAT_SOURCE_DENIED` | İzlemenin "izinli kaynaklar" listesinde bu IP yok. |
| 404 / 405 | `HEARTBEAT_UNKNOWN_SIGNAL` / — | Yanlış son ek / POST dışında yöntem. Son ek büyük / küçük harf duyarsızdır (`/FAIL` = `/fail`). |
| 413 | `PAYLOAD_TOO_LARGE` | Gövde 8 KiB'tan büyük (uzunluk bildirilmeyen parçalı gövde de). |
| 429 | `RATE_LIMITED` | IP başına dakikada `ip-per-minute` (600), izleme başına `monitor-per-minute` (30) ya da 10 dk'da `auth-fail-per-10min` (30) yanlış anahtar. `Retry-After` kadar bekleyin. |
| 503 | `HEARTBEAT_DISABLED` / `DB_UNAVAILABLE` / `LOCK_CONFLICT` | Alım kapalı ya da veritabanı geçici olarak yok; `curl --retry` yeter. |

Yanlış anahtar sınırı yalnız **başarısız** denemeleri durdurur; doğru anahtarlı istek o IP'den yine kabul edilir (NAT arkasında
başka bir işin hatası sizi kilitlemez).

**Reddedilen istekler (2026-12-25).** İş sinyal gönderiyor ama izleme "Gecikti" diyorsa izleme → Bağlantı → **Reddedilen
istekler** kartına bakın (kartta ve listede "Son 1 saatte N istek reddedildi" çipi de görünür). İzlemenin adresine gelip
reddedilen son 20 istek (`heartbeat_rejections`) zaman, gerekçe, kaynak IP ve istemciyle listelenir. Gerekçeler: `KEY_MISSING`,
`KEY_INVALID` (anahtar yanlış / yenilenmiş / örtüşmesi bitmiş), `KEY_IN_URL`, `SOURCE_DENIED`, `RATE_LIMITED` (yalnız izleme başına
`monitor-per-minute`; IP başına sınır isteği izlemeyle eşleştirmeden reddeder, burada görünmez). Var olmayan bir kimliğe gelen
istek hiç kaydedilmez; anahtar, gövde ve ileti asla saklanmaz. Aynı izleme × gerekçe × kaynak için pod başına dakikada en çok
bir satır, izleme başına en yeni 20 satır tutulur; satırlar `site.monitor.heartbeat.rejection-retention-days` (30 gün) sonra
silinir. Kaynak IP / istemci yalnız global yönetici ve denetçiye görünür (kimlik izi). Kayıt alımın işleminin DIŞINDA yazılır:
yazılamazsa (veritabanı geçici yok) reddin kendisi değişmez.

```sql
-- bir izlemenin son reddedilen istekleri
SELECT to_timestamp(rejected_ms / 1000) AS zaman, reason, source_ip
  FROM heartbeat_rejections WHERE monitor_id = :id ORDER BY id DESC LIMIT 20;
```

**Kaynak IP ve kenar (X-Forwarded-For).** İzinli kaynaklar ve IP başına sınır istemci adresini `ClientIpResolver` ile okur
(varsayılan: `X-Forwarded-For`'un en soldaki değeri). Bu yüzden nabız yolu **kenarda kısıtlanmalı** ve kenar (NetScaler / Route /
Ingress) `X-Forwarded-For`'u kendisi yazmalıdır: kenarı atlayıp pod'a / yönlendiriciye doğrudan ulaşan biri izinli bir IP'yi
başlıkta taklit edebilir; kenar başlığı hiç yazmazsa bütün nabız trafiği tek adresten (kenarın) geliyor görünür — IP başına
sınır (`ip-per-minute`) tüm işleri tek kovada sayar ve izinli kaynak listesi işe yaramaz.

**Anahtar.** Oluştururken ve yenilerken penceresinde gösterilir. Sunucu alımda yalnız SHA-256 özetini karşılaştırır; anahtarın
kendisi ayrıca `SITE_MONITOR_SECRET_KEY` ile şifreli saklanır (`heartbeat_monitors.key_enc`, döndürme konumu `heartbeat_key`)
ki izlemenin KENDİ takımı (izlemeyi düzenleyebilen) sonradan izleme → Bağlantı → **Anahtarı göster** ile yeniden görebilsin
(2026-12-25): değer 30 sn sonra, pencere odağı kaybolunca ya da sekme gizlenince gizlenir; kişi başına dakikada 10, saatte 30
(küme geneli) — aşılınca 429; her gösterim `HEARTBEAT_KEY_REVEAL` güvenlik denetim kaydıdır (anahtar yazılmaz). Erişim paylaşımı
ve 7/24 operatörlüğü göremez (403 `HEARTBEAT_KEY_OWN_TEAM`). Bu sürümden önce üretilmiş anahtar saklanmadığı için gösterilemez
(409 `HEARTBEAT_KEY_NOT_STORED`): bir kez yenileyin. `SITE_MONITOR_SECRET_KEY` önceki anahtar tanımlanmadan değiştirilirse
saklı anahtar okunamaz (409 `HEARTBEAT_KEY_UNREADABLE`) — işlerin anahtarı yine çalışır (alım özeti okur), yalnız gösterilemez;
yenileyin ya da "Anahtar döndürme" adımıyla yeniden şifreleyin. Önceki anahtar (örtüşme) gösterilemez. Kaybolduysa ve
göremiyorsanız izleme → Bağlantı → **Anahtarı yenile**: örtüşme "hemen" / "1 saat" / "24 saat" (`max-key-overlap-hours` 24)
seçilir; örtüşmede eski anahtar da kabul edilir, "Önceki anahtarı şimdi bitir" süreyi kapatır. Yenilemeyi yalnız izlemenin
KENDİ takımı yapabilir (erişim paylaşımı ve 7/24 değil). Denetim kaydı: `HEARTBEAT_KEY_ROTATE` / `HEARTBEAT_KEY_PREVIOUS_REVOKE`
(ipucu ve örtüşme; anahtar / özet asla). CSV içe aktarılan izleme **duraklatılmış ve anahtarsız** oluşur; anahtarı üretip
etkinleştirmek gerekir. Anahtar günlüklere yazılmaz (`X-Heartbeat-Key` maskelenir, gövdeler hiç loglanmaz; gösterme ucunun
yanıtı da). Sayfa başlığındaki **Nasıl kullanılır?** penceresi istek / yanıt başvurusunu ve 23 gönderim örneğini (kabuk,
Windows, diller, zamanlayıcı ve CI) içerir.

**Hızlı kur ve crontab'dan içe aktarma (2026-12-25).** Sayfa başlığındaki **Hızlı kur** (izleme yoksa boş sayfadaki düğme de)
ad / takım → zamanlama ön ayarı → oluşturma (aynı oluşturma ucu, `generate_key: true`, aynı 7/24 sorusu) → anahtar + örnekler →
ilk sinyali bekleme adımlarından geçer; son adım 15 dk'ya kadar 3 sn'de bir `GET …/{id}/history?size=5` okur. Oluşturmanın sonucu
bilinmiyorsa (zaman aşımı / ağ / 502–504) liste adla yeniden okunur: izleme oluşmuşsa anahtarsız devam eder — anahtarı
**Anahtarı yenile** ile alın. **İçe / dışa aktar → crontab'dan içe aktar** `crontab -l` çıktısından (≤ 64 KB, ≤ 200 satır)
izlemeleri tek tek oluşturur; `@reboot`, okunamayan ya da dakikada birden sık çalışan satırlar gerekçesiyle atlanır. Sonuç, her
işi saran yeni crontab satırlarıdır: anahtar `HB_KEY_<AD>` ortam değişkeninden okunur; gerçek anahtarları satırların üstüne
yazdırma seçeneği varsayılan kapalıdır (anahtar crontab'da düz metin kalır — işin sunucusunda dosya izinlerini kısıtlayın).

**Zamanlama.** "Aralık" (son sonuçtan itibaren her N dakika / saat) ya da cron (Europe/Istanbul), + izinli pencereler,
engelli aralıklar, tatiller, ek atlanacak günler. Son an = beklenen an + tolerans (`grace`, varsayılan 5 dk). Cron'da sinyal
tetikten en çok min(tolerans, 10 dk, periyodun yarısı) ÖNCE gelirse o tetiğe sayılır (iş sunucusunun saat kayması) — 5
dakikalık cron'da en çok 2,5 dk; erken pencere kısa periyotta bir tetiği atlatmaz. Pencere dışına düşen aralık,
pencere açılınca bir tam aralık bekler. Zamanlama değişince "son başarı" sıfırlanmaz: gerçek gecikme gizlenmez. Duraklatılan
izleme yeniden açılınca bekleme süresi sayılmaz. Anahtarsız oluşturulan izlemede beklenti **ilk anahtarın üretildiği andan**
başlar (oluşturmadan anahtara kadar geçen süre gecikme sayılmaz). `/start` ile başlayan ve son andan ÖNCE başlamış bir çalışma
izlemenin "En uzun çalışma süresi" içinde sonuçlanırsa sonucu geç sayılmaz; son andan sonra başlayan çalışmanın sonucu geçtir.

**Çok kısa bitti (isteğe bağlı, varsayılan kapalı, 2026-12-25).** İzlemenin Gelişmiş ayarlarındaki "Çok kısa biten çalıştırmayı
başarısız say" + **en kısa çalışma süresi** (`min_runtime_seconds`, 1 sn – 24 sa; en uzun çalışma süresi de varsa ondan kısa
olmalı) "iş çalıştı ama hemen bitti" (boş yedek, bağlanamayan aktarım) durumunu yakalar: aynı çalışmanın `/start`'ı biliniyorsa
ve başarı sinyali bu süreden KESİN KISA sürede geldiyse sinyal başarısız olarak yazılır (`heartbeat_events.reason = SHORT_RUN`),
`HEARTBEAT_FAIL` alarmı açılır, geçmişte gerekçe "Çok kısa bitti" görünür ve `200` yanıtına `"reason":"SHORT_RUN"` eklenir.
`/start` göndermeyen işin başarı sinyali her zaman başarıdır; tam bu süre kadar süren çalışma kısa sayılmaz. Tekrar gönderim
(`run_id`) özgün sinyalle eşlenir. Eski sürümdeki bir pod bu alanı bilmez (o pod'a düşen kısa çalışma başarı sayılır).

**Alım sessizliği koruması.** Kümeye son `ingest-silence-minutes` (15) boyunca HİÇ nabız gelmediyse ve bu sürede en az 3
izlemenin son anı dolduysa, sorun büyük ihtimalle SiteMonitor'ün önündedir (NetScaler / Route / alım kapalı), işlerde değil:
yeni `HEARTBEAT_LATE` alarmları açılmaz, açık olanlar kalır (BAŞARISIZ / AŞIM etkilenmez). Uygulama günlüğünde bir WARN,
sayfada bant ve `sitemonitor_heartbeat_ingest_silent` = 1. Kontrol:

```bash
L="-n $NS -l app.kubernetes.io/instance=$REL --prefix --tail=-1"
kubectl logs $L | grep -E "Nabız alım"           # sessizliğe giriş / çıkış
curl -s -o /dev/null -w "%{http_code}\n" -X POST https://<host>/api/public/heartbeat/hb_yok   # 401 beklenir (yol açık)
```

401 yerine 404 / 403 / HTML dönüyorsa ağ geçidi yolu kesiyordur (NetScaler / Route kuralı `/api/public/heartbeat/` POST'unu
geçirmeli; gövde ≤ 8 KiB). Sessizlik koruması `ingest-silence-minutes=0` ile kapanır.

**Değerlendirme** yalnız tarama liderinde çalışır (`heartbeat-sweep` kilidi, 15 sn'de bir; "Şimdi kontrol et" yoktur).
Hüküm yalnız veritabanından okunur (son sinyaller + veritabanı saati + takvim); lider değişince yeni lider aynı sonucu
hesaplar, lidersiz anda gelen sinyaller kaybolmaz. `HEARTBEAT_LATE` / `OVERRUN` 5 sn sonra bir kez yeniden okunur (tik
sırasında gelen sinyal alarmı açtırmaz).

**Kaçırılan dönemler ve oran.** Kaçırılan HER beklenen an için bir `MISSED` satırı yazılır (alınma anı = o anın son anı);
uzun kesintide **ilk 100 dönem** (`HeartbeatSchedule.MAX_MISSED_ROWS`) satır olur — sonrası satır yazmaz (alarm açık kalır,
"zamanında %" yalnız bu dönemleri sayar). Bir dönemin `MISSED` satırı yazıldıktan sonra o dönemin GEÇ sonucu gelirse dönem
bir kez sayılır (`MISSED` satırı sayılmaz olur, geç sonuç başarısızdır). Duraklatılmış izlemeye gelen sinyal yalnız geçmişe
yazılır, orana girmez. Kart oranı ve haftalık özet aynı kuralı okur.

**Ayarlar** (Ayarlar → Genel → Nabız izleme, yalnız global yönetici): `alert-enabled`, `ingest-enabled`, `ip-per-minute`,
`monitor-per-minute`, `auth-fail-per-10min`, `max-message-chars` (500; 0 = iletiyi saklama), `ingest-silence-minutes`,
`max-key-overlap-hours`. Olay geçmişi `site.monitor.metrics.heartbeat.retention-days` (90 gün), reddedilen istekler
`site.monitor.heartbeat.rejection-retention-days` (30 gün; Ayarlar → Veri saklama). Dikkat:
`site.monitor.heartbeat.retention-days` sistem nabız tablosunun anahtarıdır, bununla ilgisi yoktur.

**Sorgular.**

```sql
-- izlemelerin son sinyali ve durumu
SELECT id, name, active, last_signal, to_timestamp(last_ping_ms / 1000) AS son_sinyal,
       to_timestamp(due_ms / 1000) AS beklenen, key_hash IS NOT NULL AS anahtar_var
  FROM heartbeat_monitors ORDER BY last_ping_ms DESC NULLS LAST;
-- küme çapında son alım (sessizlik koruması bunu okur)
SELECT MAX(received_at) FROM heartbeat_events;
-- aynı adlı eski kayıtlar (ux_hbm_name_lower kurulamadıysa)
SELECT LOWER(name), COUNT(*) FROM heartbeat_monitors GROUP BY 1 HAVING COUNT(*) > 1;
```

## Erişilebilirlik nasıl hesaplanır

Tek tanım (R1, 2026-12-03): **erişilebilirlik = sayılan başarılı kontrol ÷ sayılan kontrol**. Sayılmayanlar her yüzeyde
aynıdır (`AvailabilityRows`): elle "Şimdi kontrol et", teyit / kurtarma yeniden kontrolleri, ICMP'nin ölçemediği ping
satırları ve — ayar açıkken (varsayılan) — **planlı bakım** pencerelerindeki kontroller. Her erişilebilirlik sayısının yanında
"Bu oran nasıl hesaplandı?" açıklaması vardır; yüzeyler arasındaki kasıtlı farkları (dönem uzunluğu, gün sınırı, kaynak)
orada söyler.

| Yüzey | Dönem | Kaynak |
|---|---|---|
| İzleme kartı SLA'sı, İstatistikler, Kişisel Panom | son 7 / 30 gün, şu ana kadar | ham kontrol satırları |
| Durum Sayfası 7 gün | son 7 tamamlanmış UTC günü | günlük özet |
| Durum Sayfası 90 günlük şerit | son 90 Türkiye günü, bugün dahil | saatlik özet |
| Yönetici özeti | takvim ayı (Türkiye) | saatlik özet |
| Durum İzleme sayfası | 7 / 30 gün | sertifika taraması (bakımı ayırmaz) |

- **Ayarlar** (Ayarlar → Genel → İzleme Alarmları, yalnız global yönetici):
  `site.monitor.availability.exclude-maintenance` (env `AVAILABILITY_EXCLUDE_MAINTENANCE`, varsayılan `true`; `false` =
  önceki sayım, bayt bayt aynı) ve `site.monitor.status-page.include-uptime` (env `STATUS_PAGE_INCLUDE_UPTIME`, varsayılan
  `false`: Durum İzleme satırları Durum Sayfası hizmetlerine katılmaz).
- **Hedef:** kart, İstatistikler, Panom, Durum Sayfası şeridi, Grafana eşikleri ve (açık bir değer yazılmamışsa) yönetici özeti
  aynı hedefi kullanır: `site.monitor.sla.target-pct` (varsayılan 99,9). Gün / satır hedefin altındaysa yüzde AŞAĞI kesilir —
  hedefte görünüp hedef altı olan değer yazılmaz.
- **Bakım işareti:** yeni kontrol satırı, hedefi o an bir bakım penceresindeyse `in_maintenance = TRUE` yazar (alarm
  bastırmasıyla aynı kural); saatlik / günlük özet `maint_checks` / `maint_up` sayaçlarını tutar. Geçmiş satırlar bir kerelik
  işle (`2026-12-03-availability-maintenance-backfill`, kilit `availability-maintenance-backfill`) ETKİN pencerelerin
  tanımından işaretlenir; duraklatılmış / silinmiş pencerenin geçmişi kurulamaz.
- **Gönderilmiş yönetici özeti** (`summary_json`) değişmez; "Canlı hesapla" yeni kuralı kullanır.
- **Sorun:** bir izlemenin yüzdesi bakımdan sonra beklenenden düşükse önce bakım penceresinin hedefini (izleme URL / host / ad)
  kontrol edin — işaret alarm anahtarıyla eşleşir.

## Alarm iletimi

Bir takım (izlemenin sahibi) alarmlarını başka bir takıma ya da o takımın seçilen üyelerine ek alıcı olarak iletebilir
(Yönetim → Bildirim & Alarmlar → Alarm iletimi). Alıcılar sahip takımın aldığı her bildirimi AYRI bir e-postayla (başta
"Bu alarm X takımının izlemesine ait…" bandı) ve push ile alır.

**"İletim postası gelmedi" denetimi:**

1. Alarm ayrıntısı → Bildirim geçmişi: iletim satırları **İletim** rozetiyle görünür (`notification_logs.recipient_role = 'FORWARD'`,
   `recipient_name` = alıcı takım). Satır yoksa iletim o alarma uygulanmadı; satır SKIPPED ise nedeni yazar (kanal kapalı, alıcı yok,
   adresler zaten başka postayı aldı, elle gönderimde seçilmedi).
2. İletimin durumu: Alarm iletimi ekranı — Duraklatıldı / Süresi doldu / Alıcı takım pasif / İzleme kalmadı / Alıcı yok.
3. Kapsam: TYPES iletiminde alarmın türü listede mi ("Sertifika" = envanter kaydının sertifika + erişilebilirlik alarmları);
   MONITORS iletiminde o izleme seçili mi. Bağlamında izleme kimliği olmayan eski alarmlar yalnız "Tüm izlemeler" ile eşleşir.
4. Sessiz saat: sahip takım sessiz saatteyse iletim de ertelenir ve sahip özetiyle birlikte özet olarak gider.
5. Değişiklikler en geç 60 sn'de (her pod'un yerel görüntüsü; diğer pod'lar önbellek yolu ile ~2 sn) geçerli olur. Takım
   üyeliği, takım e-postası ve bildirim grubu değişiklikleri 60 sn içinde yansır.

```sql
-- Bir takımın iletimleri (sahip ya da alıcı)
SELECT id, owner_team_id, scope_kind, scope_types, scope_monitors, recipient_kind, recipient_team_id, enabled, expires_at
FROM alert_forwards WHERE owner_team_id = :takim OR recipient_team_id = :takim ORDER BY id;

-- Bir alarmın iletim damgası (çözüm postası bu adreslere gider)
SELECT id, forward_emails FROM alert_events WHERE id = :alarm;
```

Acil durdurma: ilgili iletimi ekrandan duraklatın (ya da `UPDATE alert_forwards SET enabled = FALSE WHERE id = :id` — 60 sn içinde
tüm pod'larda geçerli). Yuvarlanan dağıtımda eski sürümlü bir pod'un gönderdiği alarmın iletim kopyası gitmez (kabul).

**Takım taşıması sonrası duraklatılan iletimler** (Takımlar → "Tüm varlıkları taşı"): taşınan takımın kapsamı **Tüm izlemeler**
ya da **Seçilen türler** olan etkin iletimleri hedef takıma **duraklatılarak** geçer — taşınmasalar hedef takımın KENDİ
izlemelerinin alarmları da habersizce iletilmeye başlardı. Notlarının sonuna "Takım taşıması sonrası duraklatıldı: kapsam hedef
takımın tüm izlemelerini içerir, gözden geçirip yeniden etkinleştirin." eklenir; taşıma sonucu `alert_forwards_paused` sayısını
verir, silme / taşıma etki penceresi önceden `paused_on_move` ile söyler. Yapılacak: hedef takımın yöneticisi Alarm iletimi
ekranında bu iletimleri (durum **Duraklatıldı**) gözden geçirip kapsamı uygunsa yeniden etkinleştirir — etkinleştirme alıcılara
bilgi postası / push gönderir. **Seçilen izlemeler** kapsamlılar etkin taşınır (seçilen izlemeler taşınan izlemelerdir). Hedefte aynı
iletim (aynı alıcı + aynı kapsam) zaten varsa taşınan kopya silinir; hedef takıma giden ve taşınan takıma GELEN iletimler silinir.

```sql
-- Taşımayla duraklatılan iletimler (hedef takım)
SELECT id, scope_kind, recipient_team_id, note FROM alert_forwards
WHERE owner_team_id = :hedef AND enabled = FALSE AND note LIKE '%Takım taşıması sonrası duraklatıldı%';
```

Erişim paylaşımı: iletimle birlikte "görüntüleme erişimi ver" ile açılan VIEW paylaşımı iletim silinince / duraklatılınca GERİ
ALINMAZ — Yönetim → Erişim paylaşımı ekranından yönetilir.

## Haftalık nöbet bildirimi

Takım kendisi açar (Takımlar → takım menüsü → Nöbet çizelgesi → "Haftalık nöbet bildirimi"; varsayılan KAPALI). Seçilen
gün + saatte (varsayılan Pazartesi 08:30, Türkiye saati) o haftanın nöbetçisi — her devir ve yer değiştirmeyle, e-postada
telefon ve e-postasıyla — takımın alarm adresine (varsayılan bildirim grubu, yoksa takım e-postası) ve takım üyelerine push
olarak gider. Nöbet bilgisi olmayan (çizelge kapalı / sırada kimse yok / hafta boyunca var olan bir hesaba çözülen nöbetçi
yok) haftada hiçbir şey gönderilmez; o hafta "SKIPPED: nöbet bilgisi yok" diye bir kez kaydedilir.

- Takım × ISO hafta EN ÇOK BİR kez: `oncall_weekly_notices` satırı gönderimden ÖNCE eklenir (benzersiz takım × hafta; hafta
  anahtarı = haftanın Pazartesi'si). İş `scheduler_lock` `oncall-weekly-notice` altında dakikada bir bakar.
- Pod dilim anında çalışmıyorsa aynı gün içinde (gece yarısına yakın dilimde en az 1 saat) gönderir; gün de geçtiyse
  "SKIPPED: zamanı kaçırıldı" izi kalır, gönderilmez.
- Yarıda kalan gönderim (pod öldü, satır 15 dk'dan uzun SENDING) YENİDEN GÖNDERİLMEZ: UNKNOWN olur ve
  "FAILED: sonuç bilinmiyor …" izi yazılır (gönderimin izi zaten yazılmışsa ikinci iz yazılmaz).
- Aynı gün içinde 10 dk arayla, toplam en çok 3 deneme: hiçbir kanalın ulaşmadığı FAILED (iki kanal yeniden) ve
  e-postası iletilemeyen PARTIAL (yalnız e-posta; push zaten ulaştı). En-az-bir-kez: posta sunucusu postayı kabul edip
  yanıtı zaman aşımına uğrattıysa yeniden deneme aynı postayı ikinci kez gönderebilir.
- Sistem bakımı susturması açıkken gönderim BEKLER (satır yazılmaz); bakım aynı gün içinde biterse bildirim gider. Telafi
  penceresi bakım sürerken kapanırsa o hafta tek "SKIPPED: sistem bakımı" satırı + izi yazılır.
- İş yan iş koşucusunda (`oncall-weekly-notice`) koşar; çok takımlı yavaş SMTP turu zamanlayıcı havuzunu tutmaz.

"Bildirim gelmedi" denetimi: pencerenin "Son sonuç" satırı durumu ve nedeni söyler; ayrıntı SMTP günlüğünde (tetikleyici
"Haftalık nöbet bildirimi", `ONCALL_WEEKLY`) ve push günlüğünde. Veritabanından:

```sql
SELECT team_id, week_key, status, reason, mail_status, push_count, attempts, claimed_at, finished_at
FROM oncall_weekly_notices ORDER BY week_key DESC, team_id LIMIT 50;
```

Bir haftayı elle yeniden göndermek için o satırı silmek yeterlidir — ama yalnız dilimin günü içinde (telafi
penceresi) iş yeniden gönderir; gün geçtiyse "zamanı kaçırıldı" izi yazılır. Satırı silmeden önce takıma gerçekten ulaşmadığını
SMTP / push günlüğünden doğrulayın (çift bildirim olmasın).

Dağıtım sırasında (eski + yeni pod birlikte): eski pod `weekly_notice` alanını tanımaz. Pencere bunu "bu sunucu sürümü
haftalık nöbet bildirimini henüz tanımıyor" diye söyler (ayar kaydedilmemiştir) — dağıtım bitince yeniden kaydedin. Eski
pod bildirim göndermez.

## Merkezi izleme alarm akışı

Kurum içi izleme ekibi alarmları tek merkezde toplar; SiteMonitor'den **her dakika** `GET /api/public/alarm-feed` ile çeker
(2026-10-30, kullanıcı kararı: **belirteç yok**). Ayar: Ayarlar → Platform → **Alarm akışı** (yalnız global yönetici).
Varsayılan **KAPALI** — kapalıyken uç 404 `ALARM_FEED_DISABLED` döner.

**Ne döner.** JSON dizi (varsayılan; `?format=csv` → CSV). Her satır ekibin kolonları: `CREATEDTIME` (Türkiye saati,
`yyyy-MM-dd HH:mm:ss`), `SEVERITY` (Critical / Major / Warning — eşleme ayarlanır), `RCI` (hedef · alarm türü; ayarla yalnız
hedef), `RCITYPE` (izleme türü), `CATEGORY` (alarm türü), `FILTERSOURCE` (SiteMonitor), `TEXT` (kısa: `(hedef) ne oldu`),
`BODY` (durum, kaynak, hedef, ne oldu, başlangıç, takım + e-posta, alarm no + bağlantı), `MAILS` (sahip takım(lar)ın
adresleri); ek kolonlar `STATUS` (OPEN / RESOLVED), `RESOLVEDTIME`, `ALERTID`, `TEAM`, `UGTEAM`, `LINK`. EVENTKEY
gönderilmez (ekip `kaynak|||RCI|||SEVERITY` olarak kendisi kurar) — RCI bir alarmın ömrü boyunca değişmez.

Her çağrı o anki durumun **tamamıdır**: kapsamdaki bütün açık alarmlar + kapanışlar. Çözülen alarm aynı SEVERITY ile
`STATUS=RESOLVED` döner (ayarla "SEVERITY = Clear" kipine geçilir). SiteMonitor merkezi sisteme **gönderdiği** anahtarı
(kaynak + RCI + SEVERITY) ve satırı saklar: alarmın seviyesi değişince (Warning → Critical), hedef yeniden adlandırılınca ya
da seviye / kaynak ayarı değişince ESKİ anahtar, gönderilmiş haliyle `RESOLVED` döner (sahipsiz açık olay kalmaz). Kapsam
daraltılırsa (takım / tür / seviye) bildirilmiş açık alarm "akış kapsamından çıktı", alarm kaydı silinirse "alarm kaydı
silindi" diye `RESOLVED` döner. Bir kapanış çözülme penceresi (varsayılan 15 dk) boyunca, **en az bir yanıtta
gönderilene kadar** ve ilk gönderiminden sonra bir pencere daha akışta kalır — akış kapalıyken ya da ekip çağırmazken kapanan
alarm da bildirilir (RESOLVEDTIME gerçek kapanış anı), bir yanıt kaybolsa da sonraki çağrıda yine gelir. Aynı anahtarda
birden çok kapanış varsa en güncel çözülme gönderilir. Aynı yanıtta aynı anahtarla AÇIK ve ÇÖZÜLDÜ satırı asla birlikte
dönmez. Alarm verisi okunamazsa **503 `ALARM_FEED_UNAVAILABLE`** — asla boş liste.

**Yalnız açık alarmlar (2026-11-05, VARSAYILAN).** Ayarlar → Alarm akışı → Biçim → "Çözülen alarm nasıl gösterilsin" →
**Gösterilmesin — yalnız açık alarmlar** (`site.monitor.alarm-feed.resolved-mode=none`). Merkezi 7/24 sistemi durum tabanlıdır:
akışta AÇIK görmediği alarmı kendisi kapatır. Bu kipte yanıtta yalnız `STATUS=OPEN` satırları vardır — çözülen, kapsamdan çıkan,
anahtarı değişen alarm için satır gönderilmez (`X-Feed-Resolved: 0`); yukarıdaki kapanış kuralları yalnız `status` / `clear`
kiplerinde geçerlidir. SiteMonitor gönderdiği anahtarları yine saklar; bekleyen kapanışlar o yanıtla "teslim edildi" sayılır, bu
yüzden kip sonradan `status`'a çevrilince eski kapanışlar topluca akmaz (yalnız son çözülme penceresindekiler bir kez daha
`RESOLVED` görünebilir). **Satır sınırı:** açık alarm sayısı "En fazla satır"ı aşarsa sınır dışı kalan (en düşük seviyeli, en
eski) alarmlar merkezi sistemde kapanmış görünür — sınırı açık alarm sayısının epey üstünde tutun (sunucu günlüğünde saatte bir
`Alarm akışı satır sınırına ulaştı — yalnız açık kipte …` uyarısı). Daha önce `status` ya da `clear` kaydedilmiş ortamda o değer
korunur (yalnız varsayılan değişti) — yeni kipi Ayarlar'dan seçin. Geçiş sırasında eski pod `none`'ı bilmez ve kısa süre `RESOLVED`
satırı verebilir.

**Yalnız 7/24'e bildirilen alarmlar (2026-11-05, varsayılan AÇIK).** Ayarlar → Alarm akışı → Kapsam → "Yalnız 7/24'e
bildirilen alarmlar" (`site.monitor.alarm-feed.noc-only`, env `ALARM_FEED_NOC_ONLY`). Açıkken akışa yalnız 7/24 izleme ekibine
bildirilecek alarmlar girer — 7/24 e-postasıyla AYNI alarm kuralı: izlemede "7/24 izleme ekibine bildir" açık ve izleme aktif
(sertifika ve erişilebilirlik alarmında envanter kaydı), Ayarlar → 7/24'te alarmın türü açık ve alarm oradaki en düşük seviyeye
ulaşıyor (erişim kesintileri her zaman kritik sayılır). 7/24 e-postasının gerçekten gidip gitmediği (aktif 7/24 grubu, bakım
penceresi, sistem bakımı susturması) bakılmaz: akış ayrı bir kanaldır. Seviye / takım / tür süzgeçleri ayrıca uygulanır.
Anahtar açılınca ya da bir izlemenin "7/24 izleme ekibine bildir" anahtarı kapatılınca daha önce OPEN gönderilmiş açık
alarm bir kez "akış kapsamından çıktı" diye `RESOLVED` döner (merkezi ekip olayı kapatır); anahtar kapatılınca 7/24 dışı açık
alarmlar da OPEN gelmeye başlar. İzleme dizini ya da 7/24 ayarı okunamazsa yanıt **503** olur — bir alarm "7/24 dışı" sayılıp
yanlışlıkla kapatılmaz. Geçiş sırasında (eski + yeni pod birlikte) eski pod anahtarı bilmez ve bütün alarmları verir: bir 7/24
dışı alarm çağrıdan çağrıya OPEN / RESOLVED arasında gidip gelebilir (prod tek replika; yalnız geçiş anı).

**Ayar ekranındaki "Önizleme"** kayıtlı ayarlarla şu an dönecek satırları gösterir ama hiçbir kapanışı "gönderildi" işaretlemez:
henüz teslim edilmemiş bir `RESOLVED` satırı, gerçek bir çağrı onu teslim edene kadar her önizlemede görünür. Bir alarmın
günler önce çözülmüş olmasına rağmen `RESOLVED` görünmesi bu yüzden normaldir (daha önce OPEN gönderildiyse ilk çağrıya kadar
bekler; `RESOLVEDTIME` gerçek çözülme anıdır).

**Tek tüketici varsayımı.** Akış tek bir merkezi sisteme göre kurulmuştur: "teslim edildi" işareti uçtan kim çağırırsa
çağırsın konur. Aynı ucu başka bir sistem de çekiyorsa kapanışlar ilk gönderimden sonra yalnız bir pencere boyunca tekrarlanır
— ikinci tüketici o pencerede çağırmazsa bir kapanışı kaçırabilir; ikinci tüketici gerekiyorsa ayrı bir uç isteyin.

**Kip değişikliği.** "SEVERITY = Clear" kipinden durum kipine (ya da tersine) geçmek anahtarların biçimini değiştirmez;
ama geçiş anında pencerede bekleyen kapanışlar YENİ kipin satır biçimiyle döner. Geçişi kapanış yokken (gece) yapın ya da
merkezi sistemde iki biçimi de kabul edin. Seviye metinleri, kaynak (`FILTERSOURCE`) ve RCI biçimi değişince bütün açık
olaylar bir kez eski anahtarla kapanıp yenisiyle açılır. URL hedeflerinin kısa özeti sunucu gizli anahtarıyla (HMAC)
üretilir: `SITE_MONITOR_SECRET_KEY` döndürülünce sorgulu URL hedefi olan açık olaylar da bir kez yeniden anahtarlanır.

**Erişim.** Belirteç yok; önerilen: (1) ayar sayfasında **IP izin listesi** (tek adres ya da CIDR; boş = herkes),
(2) kenarda / Ingress'te yolu yalnız kurum ağına (izleme ekibinin sunucularına) açın. İstemci IP'si `ClientIpResolver` ile
çözülür (`site.monitor.client-ip.*`, varsayılan `X-Forwarded-For`'un en soldaki girdisi): izin listesi ancak kenar katmanı
`X-Forwarded-For`'u kendisi yazıyorsa güvenilirdir — pod'a / router'a kenarı atlayarak ulaşabilen biri izinli bir IP
"söyleyebilir". Bu yüzden asıl koruma kenardaki yol kısıtıdır; çağrı günlüğünde her satırda `remote_addr` ve ham zincir
görünür. IP başına dakikalık sınır (varsayılan 30) kümede ortaktır → aşılınca 429 + `Retry-After`.

**Otomatik IP engeli (2026-10-31).** Aynı IP bir dakikada **engel eşiğinden** (varsayılan 120 çağrı) fazla çağırırsa o IP
**engel süresi** boyunca (varsayılan 15 dk) her istekte doğrudan `429 ALARM_FEED_IP_BLOCKED` + `Retry-After` alır — engel sürerken
istek veritabanına dokunmaz, akış hesaplanmaz (sel altında uygulama korunur). "Tekrarında süreyi katla" açıkken son engeli 24 saat
içinde biten IP'nin yeni engeli öncekinin iki katıdır (en çok 24 saat); elle kaldırılan engel katlamayı sıfırlar. Ayar: Ayarlar →
Alarm akışı → **Otomatik engelleme** (eşik dakikalık sınırdan küçük olamaz). Engeller kümede ortaktır (diğer pod'lar en çok 5 sn
içinde uygular); veritabanına yazılamazsa engel o pod'un belleğinde yine uygulanır. Engellenen IP'ler aynı sayfadaki
**Engellenen IP'ler** kartında (kalan süre, tetikleyen çağrı sayısı, engel sayısı, son user-agent); **Engeli kaldır** engeli hemen
kaldırır ve dakika sayacını sıfırlar. Denetim: `ALARM_FEED_IP_BLOCKED` (engel yazılınca, kümede bir kez) ve
`ALARM_FEED_IP_UNBLOCKED` (elle kaldırma) — ikisi de Güvenlik kategorisinde. İzleme ekibinin kendi sunucusu engellenirse: önce
çağrı günlüğünde sonuç `BLOCKED` satırlarına ve user-agent'a bakın (döngüye giren bir istemci), ekip düzeltince engeli kaldırın;
gerekirse eşiği yükseltin ya da sunucunun adresini **Engelden muaf IP'ler** listesine ekleyin (muaf IP hiç engellenmez,
yalnız dakikalık sınır uygulanır; izin listesindeki bir IP engellenirse kartta uyarı çıkar). Engeli tamamen kapatmak için "Çok sık çağıran IP'yi otomatik engelle" anahtarını kapatın (süren
engeller de uygulanmaz). Not: istemci IP'si `X-Forwarded-For`'dan çözülür — kenar katmanı başlığı yeniden yazmıyorsa sahte IP'ler
her biri ayrı sayılır; asıl koruma yine kenardaki yol kısıtıdır.

**Günlük ve denetim.** Her çağrı (reddedilenler dahil) Ayarlar → Alarm akışı → **Çağrı günlüğü**'nde: zaman, istemci IP'si,
ham `X-Forwarded-For`, bağlantı adresi, user-agent, sonuç (OK / DISABLED / IP_DENIED / RATE_LIMITED / BLOCKED / ERROR), satır
sayıları, süre, yanıtlayan pod, istek kimliği ve kabul edilen çağrıda yanıtın **birebir kopyası** (gzip, özetle tekil;
"Yanıt gövdesini sakla" kapatılabilir; ret yanıtı sabit metindir, saklanmaz). Oran sınırına takılan çağrı IP başına dakikada
bir satır yazar; pod başına dakikada en çok 60 reddedilen çağrı yazılır (fazlası sayılır). Ana Denetim Günlüğü:
`ALARM_FEED_SETTINGS_SAVE`, `ALARM_FEED_NEW_CALLER` (kabul edilen ilk çağrı, kümede bir kez), `ALARM_FEED_ACCESS_DENIED`
(IP + neden başına 10 dk'da bir, pod başına dakikada en çok 10), `ALARM_FEED_LOG_EXPORT`. `ALARM_FEED_NEW_CALLER` bir IP'nin
İLK KABUL edilen çağrısında yazılır — önce reddedilip sonra izin listesine eklenen IP de denetime düşer. Saklama: Veri saklama →
`alarm-feed-requests` (varsayılan 90 gün) ve `alarm-feed-responses` (yanıt kopyası son dönüşünden 30 gün sonra).

**Sorun giderme.**
- Ekip "404 alarm akışı kapalı" alıyor → Ayarlar → Alarm akışı → açık mı.
- "403 bu IP adresinin izni yok" → çağrı günlüğünde istemci IP'sine bakın (`forwarded_for` zinciri). Giriş katmanı
  `X-Forwarded-For` yazmıyorsa istemci IP'si giriş katmanı olur — `site.monitor.client-ip.*` ayarlarını kontrol edin.
- "Arayan sessiz" uyarısı → ekibin işi durmuş olabilir; son çağrı zamanı ve sonucu ayar sayfasındaki "Durum" kartında.
- Bir alarm akışta yok → "Yalnız 7/24'e bildirilen alarmlar" açıksa: izlemede "7/24 izleme ekibine bildir" açık mı, izleme
  aktif mi, Ayarlar → 7/24'te tür açık mı, alarm en düşük seviyeye ulaşıyor mu (Önizleme ile doğrulayın).
- Akış 503 dönüyor ve günlükte "izleme dizini okunamadı" / "7/24 ayarı okunamadı" → veritabanı / tablo okuması geçici olarak
  başarısız; süzgeç açıkken bilinçli olarak 503 (sahte "çözüldü" yerine). Sürerse süzgeci geçici kapatmak akışı açar.
- Örnek: `curl -s https://<host>/api/public/alarm-feed | head -c 600`; pandas:
  `pd.DataFrame(requests.get(url, timeout=30).json(), columns=['CREATEDTIME','SEVERITY','RCI','RCITYPE','CATEGORY','FILTERSOURCE','TEXT','BODY','MAILS'])`.

## Grafana panosu ve Prometheus

Ayarlar → Platform → **Grafana panosu**: ölçüm aktarıcısının canlı durumu (bu pod), pano ayarları ve **JSON indir**
(global yönetici). Ayrıntı: kılavuz §15.10.

**İki uç (2026-10-18):**

| Uç | İçerik | Kimlik |
|---|---|---|
| `/metrics` | JVM, HTTP, Hikari, sürüm (`sitemonitor_build_info`), şema yaması, saklama / DB büyüme, uç etiketsiz HTTP gecikme histogramı | yok (küme içi) |
| `/metrics/sitemonitor` | İzleme envanteri: izleme durumu, alarmlar, sertifikalar / alan adları, bildirimler / fırtınalar / push, aktarıcının kendi sağlığı (`sitemonitor_*` iş ölçümleri) | `Authorization: Bearer <METRICS_EXPORT_TOKEN>` |

**Belirteç:** ortam değişkeni `METRICS_EXPORT_TOKEN` (Helm `secret.metricsExportToken` ya da `existingSecret`'e
`METRICS_EXPORT_TOKEN` anahtarı). En az 32 rastgele karakter üretin (ör. `openssl rand -hex 32`), git'e yazmayın. Yoksa ya
da 32 karakterden kısaysa `/metrics/sitemonitor` **404** döner ve aktarıcı hiç koşmaz (veritabanı yükü yok); pano yalnız
sürüm / JVM / HTTP panellerini doldurur ve "Veri tazeliği" şeridi "veri yok" der. **Belirteci bilen herkes bütün envanteri
(izleme adları, hedefler, takımlar, sertifikalar, açık alarmlar) okur** — parola gibi saklayın. Grafana takım kapsamı
uygulamaz: panoya / veri kaynağına erişebilen herkes süzgeci değiştirip bütün takımları görür; takıma özel indirilen pano
(varsayılan takım + UID) bir kolaylıktır, erişim denetimi değildir.

Yanlış / eksik belirteç **401** (gövdesiz) döner; aynı IP'den dakikada 10 başarısız denemeden sonra **429** — DOĞRU
belirteçle gelen kazıma o IP engelliyken de geçer (ortak adres / SNAT / mesh arkasında başkasının kötü istekleri
Prometheus'u kilitlemez). Denetim
günlüğünde güvenlik olayı `METRICS_EXPORT_ACCESS_DENIED` IP başına 10 dakikada bir yazılır — Prometheus'un eski / yanlış
belirteçle kazıdığını buradan görürsünüz.

**Döndürme:** yeni değeri Secret'a ve Prometheus'un belirteç dosyasına yazın, dağıtın; geçişte eski belirteçle gelen
kazımalar 401 alır (pano birkaç dakika "veri yok"). Uygulama tek belirteç tutar (önceki belirteç kabul edilmez) ve onu
AÇILIŞTA okur: Secret'ı yerinde düzenlediyseniz (`existingSecret`, `kubectl edit secret`) pod'lar kendiliğinden
yenilenmez — `kubectl rollout restart deploy/<ad> -n <ad-alanı>` çalıştırın. O zamana kadar ESKİ (sızmış olabilecek)
belirteç çalışmaya devam eder. Değeri değiştiren bir `helm upgrade` pod'ları zaten yeniden başlatır (Secret özeti).
Belirteç diğer sırlar gibi pod ortamındadır: k6 senaryoları pod dosyalarını okuyabilir (Ayarlar → k6 dosya okuma politikası,
`site.monitor.scripted.file-read-policy`) — sentetik izleme yazabilen biri ortamı görebilir.

**Prometheus kazıma örneği** (pod anotasyonlarıyla; Helm `podAnnotations` zaten ekler — ServiceMonitor kullanan kümede
ikinci uç için `endpoints: [{port: http, path: /metrics/sitemonitor, authorization: {type: Bearer, credentials: {name: …,
key: …}}}]`):

```yaml
scrape_configs:
  - job_name: site-monitor            # JVM / HTTP / uygulama sağlığı — belirteç gerekmez
    metrics_path: /metrics
    scrape_interval: 30s
    kubernetes_sd_configs:
      - role: pod
        namespaces:
          names: [<site-monitor-namespace>]
    relabel_configs:
      - source_labels: [__meta_kubernetes_pod_annotation_prometheus_io_scrape]
        action: keep
        regex: "true"
      - source_labels: [__meta_kubernetes_namespace]
        target_label: namespace
      - source_labels: [__meta_kubernetes_pod_name]
        target_label: pod
  - job_name: site-monitor-inventory  # izleme envanteri — taşıyıcı belirteç ŞART
    metrics_path: /metrics/sitemonitor
    scrape_interval: 60s
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/secrets/site-monitor/metrics-export-token
    kubernetes_sd_configs:
      - role: pod
        namespaces:
          names: [<site-monitor-namespace>]
    relabel_configs:
      - source_labels: [__meta_kubernetes_pod_annotation_prometheus_io_scrape]
        action: keep
        regex: "true"
      - source_labels: [__meta_kubernetes_namespace]
        target_label: namespace
      - source_labels: [__meta_kubernetes_pod_name]
        target_label: pod
```

Hızlı kontrol (pod içinden): `curl -s -o /dev/null -w '%{http_code}' localhost:8080/metrics/sitemonitor` → 401 (belirteç
tanımlı) ya da 404 (tanımlı değil); `curl -s -H "Authorization: Bearer $METRICS_EXPORT_TOKEN" localhost:8080/metrics/sitemonitor | grep -c '^sitemonitor_'`
sıfırdan büyük olmalı. `/metrics` çıktısında `sitemonitor_monitor` ya da takım adı GÖRÜNMEMELİ.

**Yükseltme / geri alma:** `/metrics` kazıyan mevcut Prometheus işi JVM / HTTP için aynen çalışır; iş verisi için yeni iş +
belirteç gerekir. Bu değişiklikten önceki bir sürüme geri dönmek iş serilerini yeniden kimliksiz `/metrics`'e koyar.

**Prometheus sürümü:** "Sorun yaşayan izlemeler" zaman çizelgesi `@ end()` değiştiricisini kullanır (Prometheus ≥ 2.33,
varsayılan açık).

Aynı Prometheus birden çok ortamı (test + prod) kazıyorsa sayfadaki **Prometheus etiket eşleyicisi** alanına
`namespace="<prod ad alanı>"` yazın; pano her sorguya ekler.

Pano "veri yok" gösteriyorsa sırayla:
1. Kazıma: Prometheus → Status → Targets'ta İKİ işin pod'ları da `UP` mı? `site-monitor-inventory` işi 401 diyorsa
   belirteç dosyası yanlış / eski; 404 diyorsa uygulamada `METRICS_EXPORT_TOKEN` yok (ya da 32 karakterden kısa).
2. Aktarıcı: Ayarlar sayfasındaki canlı kontrol "Çalışıyor" mu? "Belirteç yok" → adım 1; kapalıysa
   (`site.monitor.metrics.export.enabled`, env `METRICS_EXPORT_ENABLED`) açın; "Takılmış olabilir" ise pod günlüğünde
   `İzleme ölçümleri tazelenemedi` arayın — son tur 3 tazeleme aralığından (en az 3 dk) eskiyken uç iş değerlerini
   yayınlamaz (panoda "Veri tazeliği" şeridi kırmızı, iş panelleri "veri yok").
3. Okunamayan kaynak: `sitemonitor_exporter_source_up == 0` olan kaynakların serileri bilerek DÜŞER (sahte 0 yazılmaz) —
   genellikle veritabanı erişimi; Sistem Sağlığı → Veritabanı. İzleme sayıları (Etkin / Sağlıklı / Düşük …) süzgece uyan bir
   izleme türü HİÇBİR pod'da okunamazken de "veri yok" gösterir (`source=~"monitors:.*"` satırları; eksik toplam bütün filo
   gibi görünmesin).
4. Seri tavanı: `sitemonitor_exporter_capped{family} == 1` → aile başına kayıt tavanını artırın ya da izleme başına serileri
   kapatın (Prometheus yükü). Günlükte saatte bir `seri tavanına takıldı` uyarısı.

Sürüm anotasyonu "yeni görülen build etiketi" ile çizilir (`count by (version, commit, environment) (sitemonitor_build_info)
unless … offset 5m`); `changes(sitemonitor_build_info[10m])` kullanan eski elle kurulmuş panolar hiç anotasyon üretmez —
`docs/GRAFANA_SURUM_ANOTASYON.md` düzeltmesine bakın.

Çok pod: kuruluş ölçümlerini yayan her pod aynı değeri yayar; kendi sorgularınızda `max by (<ölçümün etiketleri>)` ile
birleştirin (ör. `sum(max by (type, team, team_id, state) (sitemonitor_monitors{state="down"}))`). Pod'a özgü olanlar:
`sitemonitor_sweep_leader` (toplamı 1 olmalı), `sitemonitor_exporter_*`, `sitemonitor_database_status`,
`sitemonitor_push_circuit_open`; çok pod Sürüm 2b'den beri ayrıca `sitemonitor_cluster_lock_lost`,
`sitemonitor_sweep_leader_transitions{reason}`, `sitemonitor_push_lease_renew_failed{reason}`, `sitemonitor_clock_skew_seconds`
(küme geneli olan: `sitemonitor_eval_inbox_depth`). Sağlık bölümünün sonunda çok pod çalışma panelleri (gelen kutusu, pod
saatleri arası fark — `max(sitemonitor_clock_skew_seconds) - min(…)`, kaybedilen kilit, push kira hatası, küme olayları) var;
"Okunamayan kaynaklar" her kaynağı pod sayısından bağımsız bir kez sayar.

Çok pod Sürüm 3-1'den beri kuruluş ölçümlerini (izleme, alarm, sertifika, bildirim … aileleri) tarama lideri değil
TAKİPÇİ yayar: takipçi tam bir kuruluş turundan sonra `cluster_observations` satırı `metrics-org`'u yazar; lider o satırı
2,5 × yenileme aralığı içinde taze görürse yalnız kendi pod ölçülerini yayar (`sitemonitor_exporter_org_families` 0).
Takipçinin aktarıcısı takılır ya da okuyamazsa satır eskir ve lider kendisi yaymaya döner (boşluk yerine kısa örtüşme).
Kapanan pod (dağıtım, tahliye, ölçek küçültme) gözlem YAZMAZ; satır kendisininse yerine bir kapanış işareti yazar ve lider
10 sn içinde kurum ölçülerini yaymaya başlar (lider yalnız kendi pod ölçülerini yayarken satırı 10 sn'de bir denetler;
yayımlayan pod'un öldüğü biliniyorsa satır da yok sayılır). **Sürüm 3-1'den beri iş verisi için de POD BAŞINA kazıma
şarttır:** Service / statik hedef üzerinden yük dengeli kazıma lidere düştüğünde iş serisi bulamaz (seriler gidip gelir,
alarm kuralları kapanıp yeniden açılır); belirteç değişiminde de `kubectl rollout restart` tamamlanmadan pod'lar farklı
belirteç taşıyabilir — her pod'un `up{job=…}` serisi 1 olmalı. Gözlem satırı aktarıcının yaydığını kanıtlar, Prometheus'un
kazıdığını değil: kazımayı `up` ve "Veri tazeliği" şeridiyle denetleyin.
Tek pod, eski (20.167.0) komşu ya da okunamayan satır → lider eskisi gibi yayar. "Kurum ölçülerini yayan pod" paneli 0 ise
iş panelleri boş kalır: takipçinin `sitemonitor_exporter_*` ölçümlerine ve günlüğüne bakın. Yeni pod'a özgü ölçümler:
`sitemonitor_eval_state_mode`, `_pending`, `_write_failures`, `_verify_mismatches{kind}`, `_verify_timestamp_seconds`
(son ikisi yalnız `verify` kipinde YAZAN liderde — `write` kipine geçince son rapor da yayılmaz; bilinmeyen turda
uyuşmazlık serisi yazılmaz — 0 değil, "veri yok"), `sitemonitor_exporter_org_families`. Pano revizyonu 6 ("Veri tazeliği"
şeridi yalnız kurum ölçülerini yayan pod'ların son turunu sayar — iş panelleri boşken "Güncel" demez; sağlık bölümünün
sonunda kalıcı değerlendirme durumu ve kurum ölçüsü yerleşimi panelleri) — yeni JSON'u indirip aynı UID ile içe aktarın.
Çok pod Sürüm 3-4 (pano revizyonu 9): parçalı sertifika taraması ölçümleri `sitemonitor_cert_sweep_chunks{state}`,
`sitemonitor_cert_sweep_last_run_seconds{kind,mode}`, `sitemonitor_cert_sweep_worker_chunks{outcome}` (anahtar kapalıyken
seri yok — "veri yok", 0 değil) ve sağlık bölümünün sonundaki paneller:
[Parçalı sertifika taraması](#parçalı-sertifika-taraması-çok-pod-sürüm-3-4).

Örnek Prometheus alarm kuralları:

```yaml
groups:
  - name: sitemonitor
    rules:
      - alert: SiteMonitorMonitorDown
        expr: max by (type, team, monitor) (sitemonitor_monitor_state) == 2
        for: 5m
        labels: { severity: warning }
      - alert: SiteMonitorNoSweepLeader
        expr: sum(sitemonitor_sweep_leader) == 0
        for: 5m
        labels: { severity: critical }
      - alert: SiteMonitorExporterStale
        expr: time() - max(sitemonitor_exporter_last_refresh_timestamp_seconds) > 600
        labels: { severity: warning }
      - alert: SiteMonitorOrgMetricsMissing          # çok pod Sürüm 3-1: hiçbir pod kurum ölçülerini yaymıyor
        expr: sum(sitemonitor_exporter_org_families) == 0
        for: 10m
        labels: { severity: warning }
      - alert: SiteMonitorEvalStateMismatch          # yalnız ayna — karar etkilenmez; 3-2 ölçütünü bozar
        expr: sum(max by (kind) (sitemonitor_eval_state_verify_mismatches{kind=~"recovery|sibling|suppression|round_seen|confirmation"})) > 0
        labels: { severity: warning }
```

## Günlükler ve izleme

2026-10-11'den beri **prod günlüğü JSON** (satır başına bir ECS nesnesi; stdout + `/var/log/site-monitor/*.log`), yerel
çalıştırma düz metin. Geri dönmek için `LOG_FORMAT=text` (Helm `config.logFormat: text`); çeşit `LOG_JSON_FORMAT=ecs|logstash|gelf`.

- **İstek kimliği her satırda:** hata gövdesindeki `request_id` = yanıt başlığı `X-Request-Id` = günlükte `requestId`
  (JSON) / `rid=<id>` (düz metin). Kullanıcı "Teknik ayrıntı"daki kimliği iletir:
  ```bash
  kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep '"requestId":"<id>"'   # JSON
  kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep 'rid=<id>'             # düz metin
  ```
  Birden çok pod varken istek herhangi birine düşmüş olabilir — `--prefix` satırın pod'unu gösterir.
  Aynı isteğin havuza düşen işleri (ör. "Şimdi kontrol et") da aynı kimlikle yazılır.
- **jq ile okuma:** `kubectl logs … | jq -r 'select(."log.level"=="ERROR" or .log.level=="ERROR") | .message'`
  (jq'ya giden komutta `--prefix` kullanmayın — önek satırı JSON olmaktan çıkarır; pod başına ayrı okuyun).
  Eski `grep "decrypt failed"` / `grep 'Şema yamaları'` komutları JSON satırda da çalışır (ileti kaçışsız UTF-8).
- **İz (OpenTelemetry):** her isteğin ve zamanlanmış işin bir `traceId`'si vardır (günlükte `traceId` / `trace=`).
  İzi bir toplayıcıya göndermenin **iki yolu** var; ikisini birlikte açmayın (`helm template` hata verir):

  | | A) Uygulamanın kendi gönderimi | B) OpenTelemetry Java ajanı (OpenTelemetry Operator) |
  |---|---|---|
  | Helm | `config.otel.endpoint: http://otel-collector:4318/v1/traces` (TAM OTLP/HTTP iz URL'si) | `config.otel.agent.enabled: true` + `config.otel.agent.instrumentation: <ns>/<Instrumentation adı>` |
  | Ne izlenir | HTTP istekleri ve zamanlanmış işler (Micrometer gözlemleri) | Ajanın enstrümantasyonu: Tomcat/Spring MVC, JDBC/Hibernate, Spring Data, zamanlanmış işler… |
  | Örnekleme | `config.otel.samplingProbability` (%10) | Instrumentation kaynağındaki `sampler` (`samplingProbability` uygulanmaz) |
  | Taşıma | yalnız OTLP/HTTP (4318) — imajda gRPC göndericisi yok | ajan kendi göndericisiyle gRPC (4317) da gönderir |

  **A** boşken uygulama hiçbir yere bağlanmaz; tamamen kapatmak: `OTEL_SDK_DISABLED=true`. Metrikler her iki yolda da
  Prometheus'ta kalır (OTLP metrik gönderimi yok).

  **B — ajan ile (2026-10-21).** Operatör pod'a `JAVA_TOOL_OPTIONS=-javaagent:…` ve `OTEL_*` değişkenleri ekler. Uygulama
  açılışta ajanı algılar (önyükleme sınıfı `io.opentelemetry.javaagent.bootstrap.AgentInitializer`) ve izi ajana bırakır:
  günlükte TEK satır `OpenTelemetry Java ajanı algılandı; uygulamanın kendi OTLP gönderimi kapatıldı, izleri ajan
  gönderiyor`. Boot'un kendi OTLP gönderimi ve SDK'sı kapanır, Boot ajanın `OTEL_*` değişkenlerini kendi ayarına
  eşlemez, Micrometer yeni span açmaz (günlükteki iz kimliği ajanınkidir; Tempo/Jaeger'da aynı iz). Geri almak (iki ayrı
  iz sistemi — önerilmez): `SITE_MONITOR_TRACING_DEFER_TO_AGENT=false`. `config.otel.agent.enabled` kapsayıcıya şu
  ortamı ekler (operatör kapsayıcıda zaten olan değişkeni ezmez; gerekçesiyle):

  | Değişken | Neden |
  |---|---|
  | `OTEL_INSTRUMENTATION_JAVA_HTTP_CLIENT_ENABLED=false`, `OTEL_INSTRUMENTATION_HTTP_URL_CONNECTION_ENABLED=false` | Uygulama izlenen sitelere (HTTP / Keyword / Sayfa / Sayfa hızı, HSTS, OCSP/CRL, RDAP, web-WHOIS) ve webhook / push / GeoIP servislerine `java.net.http` ve `HttpURLConnection` ile gider. Ajan bu istemcileri izlerse her isteğe `traceparent` ekler (izlenen siteye iç iz kimliğimiz gider, bazı WAF'lar tanımadığı başlığı reddedebilir) ve her kontrol için bir istemci span'ı üretir (saatte binlerce). SMTP, LDAP ve DNS ajan tarafından zaten izlenmiyor; ham soket kontrolleri (port, TLS profili, ham HTTP tanılama) da. |
  | (değişken yok — bilgi) Veritabanı sorgu izlemesi | İzlenen veritabanlarına giden JDBC çağrıları ajanın JDBC enstrümantasyonuyla span üretir (izleme başına çalıştırma başına bir span, `db.statement` ajanın varsayılan temizlemesiyle sabitlerden arındırılmış sorgu). Uygulamanın kendi veritabanı izlemesi için JDBC enstrümantasyonu açık kalır; izlenen veritabanı span'larının iz arka ucunda görünmesi istenmiyorsa `OTEL_INSTRUMENTATION_JDBC_ENABLED=false` (`config.otel.agent.extraEnv`) — kendi veritabanı span'ları da kapanır. |
  | `OTEL_METRICS_EXPORTER=none` | Metrikler Prometheus'ta (`/metrics`, `/metrics/sitemonitor`); ajanın OTLP metrikleri ikinci bir kaynak olurdu. |
  | `OTEL_SERVICE_NAME` | `config.otel.agent.serviceName`, boşsa Deployment adı. |
  | `MANAGEMENT_OPENTELEMETRY_MAP_ENVIRONMENT_VARIABLES=false` | Boot ajanın değişkenlerini kendi dışa aktarıcısına eşlemesin (eski sürümlerde açılışı düşüren şey; uygulama bunu kendisi de yapar). |
  | `OTEL_INSTRUMENTATION_COMMON_LOGGING_TRACE_ID_KEY=traceId`, `…_SPAN_ID_KEY=spanId` | JSON günlükte alan adları `traceId` / `spanId` kalır (ajanın varsayılanı `trace_id` / `span_id`; eski ajan sürümleri bu anahtarı tanımaz → `trace_id`, düz metin `trace=` ikisini de okur). |
  | `OTEL_RESOURCE_ATTRIBUTES` | `config.otel.resourceAttributes` doluysa (operatör kendi özniteliklerini ekler). |
  | `OTEL_INSTRUMENTATION_SANITIZATION_URL_EXPERIMENTAL_SENSITIVE_QUERY_PARAMETERS=AWSAccessKeyId,Signature,X-Amz-Signature,X-Amz-Credential,X-Amz-Security-Token,sig,X-Goog-Signature,token,access_token,api_key,apiKey,apikey,key,code,password,secret,signature,client_secret,subscription-key,auth,jsessionid,otp` | Ajan sunucu span'larında `url.query`'yi kaydeder; 2.32 yalnız `AWSAccessKeyId`, `Signature`, `X-Amz-*`, `sig`, `X-Goog-Signature`'ı gizler. Haftalık rapor ve teknik hata raporu onay bağlantıları (`GET /api/weekly-reports/approve-link?token=…`, `GET /api/tech-error-reports/approve-link?token=…`) 14 gün geçerli, oturumsuz onay belirteci taşır — gizlenmezse iz arka ucunu okuyan herkes raporu onaylayabilir. Ayar ajanın listesinin YERİNE geçer (genişletmez), o yüzden yerleşik adlar tekrar yazılır; eşleşme büyük/küçük harf duyarlı, kodlanmamış ad üzerinden. Uygulamada sorgu dizesinden kimlik alan başka uç yok (oturum çerezde, giriş / OTP gövdede, metrik belirteci `Authorization` başlığında) ve URL YOLUNDA kimlik taşınmaz (kapı `OtelAgentQueryRedactionGateTest`); listedeki diğer adlar derinlemesine savunma. Liste değişirse tek kaynak `OpenTelemetryAgentProbe.SENSITIVE_QUERY_PARAMETERS`. |

  Ek değişken: `config.otel.agent.extraEnv` (ör. `OTEL_LOGS_EXPORTER: none` — ajan varsayılanda uygulama günlüklerini de
  OTLP ile gönderir). Zamanlanmış iş açılımını (`OTEL_INSTRUMENTATION_SPRING_SCHEDULING_ENABLED`) KAPATMAYIN: ajanın JDBC
  açılımı ebeveyn istemez, tik span'ı olmadan tikin her SQL deyimi ayrı bir kök iz olur (daha çok iz). İz hacmini
  Instrumentation kaynağının örnekleyicisiyle azaltın. Ek açıklamayı
  `podAnnotations`'a ELLE yazmayın: yukarıdaki ortam eklenmez (uygulama yine açılır ama izlenen sitelere `traceparent`
  gider ve günlükte bunu söyleyen bir UYARI çıkar; `helm install/upgrade` notları da uyarır).

  **Bellek ve açılış:** ajan JVM'e ~100–200 MiB (metaspace + heap) ekler ve açılışı uzatır (sınıfların enstrümante
  edilmesi; ölçümde ~20 sn → ~30 sn). İlk açılışta `kubectl top pod` ve readiness süresine bakın; gerekirse
  `resources.limits.memory`'yi ve `probes.startup.failureThreshold`'u (varsayılan 30 × 10 sn) büyütün.

  **gRPC koruması (ajansız):** `OTEL_EXPORTER_OTLP_PROTOCOL=grpc` (ya da `…otlp.transport=grpc`) verilir ve ajan yoksa
  imajda gRPC göndericisi olmadığından o gönderim KAPATILIR ve günlükte tek UYARI düzeltmeyi söyler
  (`OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf` + 4318, ya da `config.otel.endpoint`). Açılış düşmez.

  **Eski sürüm (≤ 20.163) ajanla düşüyorsa — sürüm beklemeden geçici çözüm:** kapsayıcı ortamına
  `MANAGEMENT_OPENTELEMETRY_MAP_ENVIRONMENT_VARIABLES=false` ekleyin (Boot ajanın `OTEL_*` değişkenlerini eşlemez →
  "No GrpcSenderProvider found on classpath" kalkar), izlenen sitelere `traceparent` gitmesin diye
  `OTEL_INSTRUMENTATION_JAVA_HTTP_CLIENT_ENABLED=false`, `OTEL_INSTRUMENTATION_HTTP_URL_CONNECTION_ENABLED=false` ve onay
  bağlantılarının `?token=` değeri iz arka ucuna gitmesin diye url.query gizleme listesi (yukarıdaki tablo):
  ```bash
  kubectl set env -n "$NS" deploy/"$DEPLOY" -c <kapsayıcı> MANAGEMENT_OPENTELEMETRY_MAP_ENVIRONMENT_VARIABLES=false \
    OTEL_INSTRUMENTATION_JAVA_HTTP_CLIENT_ENABLED=false OTEL_INSTRUMENTATION_HTTP_URL_CONNECTION_ENABLED=false \
    OTEL_INSTRUMENTATION_SANITIZATION_URL_EXPERIMENTAL_SENSITIVE_QUERY_PARAMETERS=AWSAccessKeyId,Signature,X-Amz-Signature,X-Amz-Credential,X-Amz-Security-Token,sig,X-Goog-Signature,token,access_token,api_key,apiKey,apikey,key,code,password,secret,signature,client_secret,subscription-key,auth,jsessionid,otp
  ```
  Ek açıklamayı (`instrumentation.opentelemetry.io/inject-java`) elle kullanan HER sürüm için son üç ayar (iki istemci
  enstrümantasyonu + `url.query` listesi) gerekir; yeni sürüm eksik olanı açılışta UYARI ile söyler (`traceparent` /
  `url.query`). `podAnnotations`'ta `inject-java: "false"` (açıkça kapalı) ayarlanmamış sayılır.
  (Bir sonraki `helm upgrade` bunları siler — kalıcı yol `config.otel.agent.enabled`.) Eski sürümde uygulama kendi
  SDK'sıyla da span üretir (dışa aktarmaz); günlükteki `trace=` yine ajanın iziyle aynıdır (ölçüldü).

## Kendi kendini izleme

2026-10-11'den beri uygulama dakikada bir, kümede tek pod'da (`scheduler_lock` `watchdog`) kendi işleyişini 10 kontrolle
(aşağıdaki tablo — `WatchdogCheck` sırası; anahtarlar `sweep_leader`, `monitor_sweep`, `cert_sweep`, `notifications`,
`push_outbox`, `database`, `clock_skew`, `check_queue`, `db_capacity`, `cleanup`) ölçer ve iki
ardışık ölçümde doğrulanan sorunu / düzelmeyi bildirir (e-posta: Ayarlar → Genel → Kendi kendini izleme alıcıları, boşsa
sistem yöneticisi adresi; isteğe bağlı webhook ve doğrudan push). Ekran: Sistem Sağlığı → Kendi kendini izleme. Dış izleyici:
`GET /api/public/health/watchdog` (oturumsuz; UP/DEGRADED 200, kritik sorun ya da 5 dk'dan eski değerlendirme 503).

| Kontrol | Ne zaman sorun | İlk bakılacak yer |
|---|---|---|
| Tarama liderliği (`sweep_leader`, kritik) | Liderlik kirası bir TTL'den uzun süredir dolu, kimse almadı | Pod'lar ayakta mı, `scheduler` günlüğü; Sistem Sağlığı → Zamanlayıcı |
| İzleme taramaları (`monitor_sweep`) | Bir türde etkin izlemelerin ≥ %50'si zamanında kontrol edilmiyor | Görev havuzu doygunluğu (Zamanlayıcı ve yürütücüler), vekil |
| Sertifika taraması (`cert_sweep`) | Son sertifika sonucu 4 saatten eski | `scheduler_lock` `cert-check`, tarama günlüğü |
| Bildirim gönderimi (`notifications`) | Son 30 dk'da ≥ 3 e-postanın ≥ %50'si başarısız | [SMTP düştü](#smtp-düştü) |
| Push kuyruğu (`push_outbox`) | ≥ 10 push 10 dk'dan uzun gecikmede ya da son 30 dk'da ≥ 3 sonuçtan ≥ %50'si FAILED (ölü ağ geçidi; test gönderimleri sayılmaz) — devre kesicinin açık olması tek başına sorun değil, bilgi olarak gösterilir | Push ağ geçidi, Webhook Push Gönderim Logu |
| Veritabanı (`database`; DOWN kritik) | Bağlantı / sorgu / yazılabilirlik DEGRADED/DOWN, ya da HERHANGİ bir canlı pod'un havuzu dolu ya da açılış şema yamalarında hatası var (son sistem metriği örneği; örnek yoksa değerlendiren pod'un kendi havuzu / yaması) | [DB dolması](#db-dolması), `/api/public/health/db`, Sistem Sağlığı → Metrikler (pod başına havuz), `Şema yamaları:` günlük satırı |
| Saat uyumu (`clock_skew`, 2026-10-23) | Canlı pod'ların saatleri ARASINDAKİ fark (en ileri − en geri) > 5 sn (uyarı) / > 30 sn (ciddi); veritabanı saatinin farkı yalnız bilgidir | Düğümün NTP / chrony durumu (ön koşul P2); `system_metric_samples.clock_skew_ms` |
| Dağıtık kontrol kuyruğu (`check_queue`, 2026-10-29) | Dağıtık kontrol anahtarı AÇIKKEN: en eski bekleyen iş ya da en eski değerlendirilmemiş sonuç 120 sn'den eski, ya da kirası dolmuş sahiplenme var. Anahtar kapalıyken "uygulanmaz" (sorgu yok) | Sistem Sağlığı → Küme kartı → "Dağıtık kontroller" (işçiler, kuyruk); gerekirse ana anahtarı kapatın — [Dağıtık kontroller](#dağıtık-kontroller-çok-pod-sürüm-3-3) |
| Veritabanı doluluğu (`db_capacity`, 2026-11-13) | Kapasite (`site.monitor.db.capacity-gb` / `DB_CAPACITY_GB`) tanımlıyken kullanım ≥ %85 ya da tahmin ≤ 30 gün (en az 7 günlük görüntüyle); ≥ %95 ya da ≤ 7 gün yüksek önem. Kapasite 0 (varsayılan) ya da veritabanı PostgreSQL değilse "uygulanmaz" | [DB dolması](#db-dolması), Sistem Sağlığı → Veritabanı büyümesi |
| Gece temizliği (`cleanup`, 2026-12-24) | Son gerçek (dry-run olmayan) saklama çalışmasında başarısız politika var ya da son çalışma 36 saatten eski (Sistem Sağlığı "Gece temizliği" kartının kuralı). Legal hold açıkken ya da temizlik hiç çalışmamışken "uygulanmaz"; çalışma kaydı okunamazsa "ölçülemedi" | Ayarlar → Veri Saklama → Son çalışmalar (başarısız politikalar), `nightly-cleanup` günlük satırları |

Bildirimler `notification_logs`'ta tetik `WATCHDOG` (test `WATCHDOG_TEST`). Hiçbir kanaldan gidemeyen bildirim 15 dk'da
bir yeniden denenir; sistem bakımı "bildirimler sussun" açıkken gönderilmez (iz `SKIPPED: sistem bakımı`). Veritabanı
çökükken yalnız veritabanı kontrolü pod belleğinde değerlendirilir ve e-posta / webhook / push yine gider. Birden çok pod
varken bu "veritabanı çöktü" uyarısını yalnız son doğrulanmış lider gönderir (her pod ayrı ayrı göndermez); takipçi ancak
son okuduğu kira yenilenmemiş görünüyorsa ve üstünden bir kira süresi + doğrulama süresi geçmişse duyurur. Düzelme
bildirimi (RECOVER) önce satıra damgalanır — tek pod gönderir. Değerlendirme kilidi `watchdog` 2 dk TTL ile yenilenir.

Çok pod Sürüm 2b'den beri kontrollerin durumu yalnız küme genelindeki gerçeklerle değişir (değerlendiren pod'un belleğiyle
değil — turu hangi pod alırsa alsın sonuç aynı). Saat uyumu kontrolü pod başına saat sapmasını (ortancaya göre) gösterir ve
pod'lar arasındaki en büyük farka göre karar verir (kira ve kilitler pod saatlerini karşılaştırır); 5 sn üstü uyarı, 30 sn üstü
ciddi — düğümün NTP / chrony durumunu düzeltin (P2). Veritabanı saatinin pod'lardan farkı (`db_offset_ms`) yalnız bilgidir. Push ve veritabanı kontrollerinde "Değerlendiren pod"
satırı yalnız bilgidir. Sistem metrikleri örneklemesi kapalıysa (`site.monitor.metrics.system.enabled=false`) saat uyumu
"uygulanmaz" görünür.

## k6 sürüm geçişi (0.49 → 2.3)

**Durum (2026-10-30, Yayın B + C tek sürümde):** geçiş tamamlandı; o sürümle etkin ikili `/usr/bin/k6` = v2.3.0 oldu
(GitHub sürüm tarball'ı, sabit SHA-256). **Bugün (2026-11-20'den beri) etkin ikili v2.4.0'dır** — 2.3 → 2.4 terfisi,
aşağıdaki "k6 sürüm geçişi (2.3 → 2.4, aday ikili)"; bu bölümdeki "v2.3.0" / "2.3" ifadeleri o günkü geçişi anlatır.
0.49 imajdan çıktı; uygulama yalnız **v2.0.0 ve üstünü** koşar — daha eski bir
ikili tanımlanırsa bulunur ama koşmaz ("desteklenmiyor"). Sürüm yalnız `k6 v2.4.0 (…)` biçimindeki satırdan okunur;
okunamayan bir sürüm (ör. geliştirme derlemesi `k6 (devel) …`) "desteklenmiyor" sayılmaz, ikili koşar. `/opt/k6-next/k6` yalnız
bir **sembolik bağdır** (`/usr/bin/k6`'ya): 20.172.x'te "Adayı etkin yap" etkin ikili ayarını bu yola yazıyordu; o kayıtlı
değer BİLEREK korunur (aşağıda). Sembolik bağ, kayıtlı bir `/opt/k6-next/k6` değerini ÖNCE taşıyan gelecekteki bir sürüme
dek imajda kalır — kaldırma kararı normalleştirme nişanına değil, ayarın KAYITLI DEĞERİNE bakmalıdır. Aynı kural 2026-11-20'den
beri `/opt/k6-candidate/k6` bağı için de geçerlidir (20.212 – 20.217'de "Adayı etkin yap"ın yazdığı yol).
Ekran: **Ayarlar → Platform → k6 motoru** (yalnız genel yönetici). İnceleme raporu:
https://claude.ai/artifact/DUqdNtGqQ55Px4uxgqjqdi

**Bu sürümle kalkanlar:** `--address` bayrağı ve `site.monitor.scripted.k6-api-address` ayarı (2.x REST API'yi zaten açmaz;
veritabanında kalan satır okunmaz), "sözdizimi sürümü" (etkin ve yedekten eskisi) ve ona bağlı ES2017 kuralı — `?.`, `??`,
`{...nesne}` ve en üst düzey `await` artık betikte de şablonda da serbest —, 0.49'un Babel hata biçimi `Unexpected token (46:29)`
ve "eski motor sözdizimi" ipucu.

**Ayar normalleştirmesi (tek seferlik, kendiliğinden):** `K6SettingsNormalizer` açılıştan 3 dk sonra, sonra 10 dk'da bir
bakar; **başka sürüm koşan canlı pod varken (ya da pod sürümleri okunamazken) bekler** — eski pod'larda `k6` hâlâ 0.49'dur.
Bütün pod'lar bu sürümdeyken kendi kilidi altında (`scheduler_lock` `k6-settings-normalize`) Yayın A'nın kayıtlı yedek ve
aday yollarını varsayılana döndürür ve nişanı yazar (`schema_patch_markers` `2026-10-30-k6-settings-normalize`):
- yedek ikili `k6` / `/usr/bin/k6` / `/opt/k6-next/k6` → yok (artık etkin ikilinin kendisi);
- aday ikili `/opt/k6-next/k6` → yok.

**Etkin ikili ayarına (`site.monitor.scripted.k6-bin`) DOKUNULMAZ:** `/opt/k6-next/k6` bu imajda 2.3'e sembolik bağ,
`helm rollback` ile 20.172.x'e dönülürse orada GERÇEK 2.3'tür. Varsayılana (`k6`) çevirmek geri dönüşte bütün senaryo
izlemelerini sessizce 0.49'a düşürürdü.

Elle girilmiş başka yollar ve "kapalı" (`none`) değerleri olduğu gibi kalır; silme koşulludur (arada bir yönetici kaydettiyse
dokunulmaz). Bir şey değiştiyse günlükte `[K6] Ayar normalleştirmesi tamamlandı — …` ve denetimde
`K6_ENGINE_SETTINGS_NORMALIZE` görünür; değişecek bir şey yoksa `… değiştirilecek eski yedek / aday yolu yok`. 36 başarısız denemeden
sonra o pod bırakır (ERROR satırı; nişan yazılmaz — sonraki açılış yeniden dener). Sürüm geçmişi kapalıysa (pod sürümü sinyali
yok) hemen koşar.

2026-11-20'den beri aynı iş İKİ geçiş koşar, her biri kendi nişanıyla (1. geçiş: yukarıdaki; 2. geçiş: 2.4 terfisi —
aşağıdaki bölüm, nişan `2026-11-20-k6-24-promotion-normalize`). Nişanı yazılmış geçiş yeniden koşmaz; günlük satırlarının
sonunda `[geçiş <nişan>]`, denetim kaydında `marker` alanı hangi geçişin yazdığını söyler.

**Dağıtım sonrası denetim:**
1. Bütün pod'larda `[K6] ✅ k6 bulundu — sürüm v2.3.0 (k6)` — Yayın A'da "Adayı etkin yap" yapıldıysa yol
   `(/opt/k6-next/k6)` olur (ayar korunur, sembolik bağ 2.3'tür); `desteklenmiyor` ya da `k6 bulunamadı` satırı YOK:
   `kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep '\[K6\]'`
2. Dağıtım bittikten en çok ~10 dk sonra normalleştirme satırı (yukarıda). k6 motoru: Etkin = v2.3.0 "Çalışıyor" (yol `k6`
   ya da `/opt/k6-next/k6`), Yedek ve Aday "Tanımlı değil" (elle başka yol girilmediyse), altta "Desteklenen en eski k6
   sürümü v2.0.0".
3. Senaryo kartlarında / kontrol geçmişinde yeni satırlar `k6 v2.3.0` (`scripted_checks.k6_version`); alarm sayısı, ortalama
   süre ve "Senaryo yavaş" alarmları önceki günle aynı.

**Dağıtım sürerken (20.172.x + bu sürüm):** eski pod'lar KENDİ motorlarıyla koşar (varsayılan `k6` = 0.49, ya da Yayın A'da
aday etkin yapıldıysa `/opt/k6-next/k6` = gerçek 2.3); yeni pod'lar ayar ne derse desin 2.3 koşar. Bu arada yeni pod'da
kaydedilen modern sözdizimli (`?.`, `??`, `{...nesne}`) bir betik eski 0.49 pod'unda sözdizimi hatası verir — dağıtım bitene
kadar senaryo betiği düzenlemeyin.

**Gölge tarama yapılmadan 2.3'e geçiliyorsa:** 20.172.x'te (Yayın A) uyumluluk taraması koşulmadıysa bu sürüm 2.3'e taramasız
geçirir; bu sürümde 0.49 olmadığı için tarama artık 0.49 ↔ 2.3 karşılaştırmaz. Önerilen sıra: önce 20.172.x'i dağıtıp
taramayı orada koşun (RUNBOOK'un önceki sürümü / 20.172.x etiketi), sonra bu sürüm. Taramasız geçilirse ilk saat senaryo
alarmlarını ve "Gerileme" türü hataları (TLS, 403/WAF, modül) yakından izleyin; TLS için k6 motoru → TLS kaçışları (GODEBUG),
WAF için User-Agent ayarı aynen geçerlidir.

**Geri alma:**
- **`helm rollback` 20.172.x'e:** `/usr/bin/k6` yeniden 0.49 olur. Etkin ayar `/opt/k6-next/k6` ise (Yayın A'da "Adayı etkin
  yap" yapıldıysa — normalleştirme bu ayara dokunmaz) eski imajda da GERÇEK 2.3 koşmaya devam eder. Etkin ayar varsayılan
  `k6` ise (Yayın A'da geçiş hiç yapılmadıysa) senaryo kontrolleri 0.49 ile koşar ve bu sürümden sonra modern sözdizimiyle
  (`?.`, `??`, `{...nesne}`, en üst düzey `await`, `exec.test.fail()`) kaydedilen betikler hata verir; 2.3'te kalmak için
  20.172.x'te k6 motoru → **Adayı etkin yap** (oradaki varsayılan aday `/opt/k6-next/k6` gerçek 2.3).
- **Yayın A'dan eski bir sürüme:** imajda yalnız 0.49 vardır; etkin ayar `/opt/k6-next/k6` ise ÖNCE Ayarlar'da
  `site.monitor.scripted.k6-bin` = `k6` yapın (yoksa bütün senaryo kontrolleri "k6 bulunamadı" ile atlanır). Modern
  sözdizimli betikler o sürümde koşmaz.
- Geri alıp yeniden bu sürüme gelindiğinde nişan zaten yazılıdır; iş bir daha koşmaz. Ayar o arada `/opt/k6-next/k6`
  yapıldıysa sembolik bağ sayesinde 2.3 koşmaya devam eder.

**Sonraki k6 yükseltmesi (sayfa ve tarama bunun için duruyor):**
1. Yeni ikiliyi imaja ya da bağlı bir yola KENDİ, YENİ yoluyla koyun (ör. `/opt/k6-new/k6`) — `/opt/k6-next/k6`'ya ya da
   `/opt/k6-candidate/k6`'ya DEĞİL: bir ortamda etkin ayar hâlâ o yollardan birini gösteriyorsa aday taramasız etkin olurdu;
   iki sembolik bağ da, kayıtlı o değeri önce taşıyan bir sürüme dek kalır. Dockerfile'da aday için `K6_CANDIDATE_VERSION` +
   `K6_CANDIDATE_SHA256_AMD64|ARM64` ARG'ları, `k6-bin` aşamasında ikinci `fetch_k6` çağrısı (`/k6-candidate` çıktısı) ve
   çalışma imajında `COPY --from=k6-bin /k6-candidate <yeni yol>` + aynı `0111` sertleştirmesi eklenir; aynı değişiklikte
   `K6EngineSettings.CANDIDATE_IMAGE_PATH` ve `application.properties` aday varsayılanı o yolu gösterir (kapı
   `K6EngineSettingsTest.candidateDefaultMatchesImage`), `scripts/image-boot-check.sh` içindeki aday yolu da güncellenir.
   Sürüm + iki sağlama toplamı BİRLİKTE değişir. Örnek: 2.3 → 2.4 geçişinin 1. adımı (aşağıdaki bölüm, 20.212.0).
2. k6 motoru → "Aday ikili yolu" = o yol → kaydet → aday "Çalışıyor" olmalı (2.0'dan eskisi "Desteklenmiyor").
3. Yan etkili betikleri "Tarama dışı" listesine ekleyin → **Taramayı başlat**. Her etkin izleme aday ile BİR kez derlenir +
   koşulur ve son gerçek (zamanlanmış) kontrolüyle karşılaştırılır. Geçmişe satır, alarm, bildirim YOK; aynı anda tek betik,
   izleme havuzunu kullanmaz, kümede tek tarama (`scheduler_lock` `k6-compat-scan`).
4. Fark listesini kapatın — "Gerileme" satırları geçişi durdurur:
   - **TLS** (el sıkışma / sertifika): hedef eski TLS kullanıyor ya da vekildeki SSL inceleme cihazı büyük ClientHello'yu
     bozuyor. Asıl çözüm hedefi düzeltmek; geçici çare k6 motoru → TLS kaçışları (GODEBUG; yalnız gereken anahtar).
     Vekilli izlemelerin hepsi TLS ile düşüyorsa önce `tlsmlkem`.
   - **CHECK / 403** yalnız aday ile: WAF yeni User-Agent'a farklı davranıyor olabilir → WAF ekibine bildirin ya da
     k6 motoru → User-Agent'a kurumun bilinen değerini yazın (betik `options.userAgent` tanımlıyorsa betiğinki korunur).
   - **MODULE / SYNTAX**: betik kaldırılmış bir modül ya da yeni sürümün kabul etmediği bir kalıp kullanıyor → sahibine bildirin.
   - **Geçici (FLAKY)**: satırdaki "Yeniden tara" ile doğrulayın.
5. **Adayı etkin yap** — dağıtım bitmiş olmalı (başka sürüm koşan pod varken düğme kapalı, sunucu `K6_MIXED_VERSIONS` /
   `K6_POD_VERSIONS_UNKNOWN` ile reddeder). Etkin ikili aday olur, eski etkin yedek olur; diğer pod'lar 10 sn içinde geçer.
   Sorun → **Yedeğe geri dön** (yeniden dağıtım yok). Geri dönüş de aynı kapıya tabidir (dağıtım sürerken kapalı) ve yedek
   etkinle aynı sürümse sunulmaz (`K6_ALREADY_ACTIVE`).

**Bilinmesi gerekenler:**
- Her k6 çağrısına sistem `K6_AUTO_EXTENSION_RESOLUTION=false`, `K6_NO_USAGE_REPORT=true`,
  `K6_NEW_MACHINE_READABLE_SUMMARY=false` verir; kullanıcı `K6_*` adlarını veremez. Açık bırakılsaydı 2.x, `k6/x/…` ya da
  `"use k6 …"` gören betik için vekil üzerinden `ingest.k6.io`'ya bağlanıp eklentili bir ikili indirip çalıştırırdı. Kayıt
  da bu içe aktarımları reddeder.
- `exec.test.fail()` çıkış kodu 110 = FAIL (betik bilerek başarısız işaretledi).
- 2.x REST API'yi açmaz; hiçbir k6 komutuna `--address` verilmez.
- İkili sürümü ve sağlama toplamları Dockerfile'da (`K6_VERSION`, `K6_SHA256_AMD64|ARM64`; bir aday varken ayrıca
  `K6_CANDIDATE_*` — bugün yok); imaj derlemesi bütün yolların (`/usr/bin/k6` ve ona sembolik bağ olan `/opt/k6-next/k6`,
  `/opt/k6-candidate/k6`) `k6 version` çıktısını ve iki bağın hedefini denetler, imaj açılış testi yoklamaların günlükte
  göründüğünü ve "desteklenmiyor / bulunamadı" demediğini denetler. CI `backend-k6-contract` işi gerçek ikiliyle (etkin;
  Dockerfile'da aday varsa onunla da) sözleşme testlerini koşar.
- Etkin ikili 2.0'dan eskiyse senaryo sayfası "k6 sürümü (…) desteklenmiyor" afişi gösterir, kontroller koşmaz (koşum yolu
  da o ikiliyi başlatmaz); k6 motoru satırı "Desteklenmiyor", günlük `[K6] Sentetik izleme YÜRÜTÜLMÜYOR — k6 sürümü …
  desteklenmiyor` der. Çözüm: etkin ikiliyi `k6`'ya (imajdaki 2.4.0) çekin.
- Dosya okuma taraması (`site.monitor.scripted.file-read-policy`) `open(…)` ile birlikte `open?.(…)` çağrısını da yakalar.
- Ekranda boşaltılan yedek / aday yolu, GODEBUG ve User-Agent `none` olarak yazılır (boş değer ayarı silip ortam
  varsayılanını geri getirirdi).
- Tarama sayıları: gerileme dışında "koşulamadı", "yeni hata" (gerçek kontrolü yok, adayla düşüyor) ve "değişti" de onay
  penceresinde uyarıdır — "temiz" denmez. Tarama 2 sa 50 dk'yı aşarsa kendisi durur (kilit tavanı 3 sa); kalanları seçerek
  yeniden tarayın. Aday tanımlı değilse tarama başlamaz (`K6_CANDIDATE_NOT_SET`) — bugünkü varsayılan budur (imajda aday
  yok; yalnız 20.212 – 20.217'de varsayılan aday imajdaki `/opt/k6-candidate/k6` idi, aşağıdaki bölüm).

## k6 sürüm geçişi (2.3 → 2.4, aday ikili)

**Durum (2026-11-20): TAMAMLANDI.** 2. adım (terfi) yayınlandı — imajda TEK k6 ikilisi var: `/usr/bin/k6` = **v2.4.0**;
2.3.0 imajdan çıktı, imajda aday ikili yok. Bugünkü durum, tek seferlik ayar geçişi ve geri alma aşağıda "2. adım — terfi"
başlığında; "1. adım" ve "Geçiş" kısımları 20.212 – 20.217 için TARİHÇEDİR (ölçülen 2.3 → 2.4 davranış farkları listesi
geçerliliğini korur).

**Neden:** Trivy, imajdaki `/usr/bin/k6`'da (k6 v2.3.0 — go1.26.8, golang.org/x/net v0.58.0) 6 HIGH bulgu gösteriyordu; k6
v2.4.0 (2026-11-12 yayını; go1.26.11, golang.org/x/net v0.62.0) bunları kapatır. Kullanıcı kararı: motor sayfasındaki aday
ikili ve gölge taramayla İKİ ADIMDA geçilir. Go hâlâ 1.26.x — GODEBUG `tlsrsakex` / `tls3des` 2.4.0'da da çalışır (Go 1.27
bunları kaldırdı; Go 1.27 ile derlenmiş bir k6 aday olursa k6 motoru o satırda "kaçışları yok sayar" uyarısı gösterir).

**1. adım — 20.212.0 – 20.217.x (2026-11-16; TARİHÇE):** imajda iki ikili vardı:
- etkin `/usr/bin/k6` = **v2.3.0** (değişmedi; senaryo kontrolleri dağıtımdan sonra da bununla koşar);
- aday `/opt/k6-candidate/k6` = **v2.4.0** (Dockerfile `K6_CANDIDATE_VERSION` + `K6_CANDIDATE_SHA256_AMD64|ARM64`, aynı
  `k6-bin` aşamasında aynı kabuk işleviyle indirilir, toplam ve sürüm denetlenir); etkin ikili gibi root sahipli, `0111`.
- `site.monitor.scripted.k6-bin-candidate` varsayılanı `/opt/k6-candidate/k6` (env `SCRIPTED_K6_BIN_CANDIDATE`). Ekranda bir
  kez boşaltılıp kaydedilmiş bir ortamda `none` kayıtlıdır ve korunur — orada alana yolu bir kez yazın.
- Açılış günlüğü: `[K6] ✅ k6 bulundu — sürüm v2.3.0 (k6)` ve `[K6] aday k6 — sürüm v2.4.0 (/opt/k6-candidate/k6)`.
- Yerel geliştirmede `/opt/k6-candidate/k6` yoktur: aday "Bulunamadı" (nötr ton) görünür, `[K6] aday k6 bulunamadı (…)` INFO
  satırı yazılır; hiçbir izleme etkilenmez.

**Geçiş (1. adım sürümlerinde; dağıtım bitince, mesai içinde) — Ayarlar → Platform → k6 motoru.** Terfi sürümünde bu adımlar
gerekmez (herkes 2.4.0 koşar); terfi sürümüne geçmeden ÖNCE, hâlâ 20.212 – 20.217 koşan bir ortamda taramayı (2 – 3. madde)
koşmak içindir:
1. Motorlar: Etkin v2.3.0 (go1.26.8) "Çalışıyor", Aday v2.4.0 (go1.26.11) "Çalışıyor".
2. Yan etkili betikleri "Tarama dışı" listesine ekleyin → **Taramayı başlat** → bitmesini bekleyin.
3. **REGRESSION** ve **NEW_FAIL** satırlarını inceleyin (yukarıdaki "Sonraki k6 yükseltmesi" → 4. madde: TLS, 403 / WAF,
   modül, geçici). Gerçek ikililerle ölçülen 2.3 → 2.4 farkları (Windows ikilileri, `K6RealContractTest` + doğrudan koşum):
   - `default()` hiç bitmeyen bir Promise döndürürse 2.4 `level=error msg="did not finish: it is still awaiting an
     operation that never completed"` basar → kontrol **ERROR** (2.3'te PASS). Tarama bunu REGRESSION gösterir; betiği
     düzeltin (Promise'i `await` edin ya da döndürmeyin).
   - Yakalanmamış Promise reddi (`Uncaught (in promise)`) iki sürümde de `level=error` satırıdır → ERROR (2.4 satıra yalnız
     `hint="unhandled script exception" source=stacktrace` ekler; karar aynı).
   - Değişmeyenler: `--summary-export` dosyasının alanları ve metrikleri, `--out json` satır türleri, çıkış kodları
     (0 / 99 eşik / 107 betik hatası — ör. sözdizimi / 110 `exec.test.fail()`), k6 hata kodları (1110 kara liste, 1212 bağlantı reddi,
     1401 digest), `--blacklist-ip`, User-Agent, sözdizimi hatasının satır:sütunu, tek iterasyon kuralı.
   - Digest kimlik doğrulamasında sunucu 401'e challenge koymazsa 2.4 tek istek yapar (2.3 ikinci bir istek daha atıyordu);
     sonuç yine 401 / hata kodu 1401.
   - 2.4'te `http.query` vardır (2.3'te tanımsız); `browser_data_received` değişikliği tarayıcı modülünü kullanmayan
     SiteMonitor'ü etkilemez. WeakMap bellek sızıntısı düzeltmesi davranış değiştirmez.
4. **Adayı etkin yap** (onay penceresi hazırlık özeti "temiz" olmalı) → `k6-bin` = `/opt/k6-candidate/k6`, yedek = eski etkin
   yol (`k6`); diğer pod'lar 10 sn içinde geçer. Bir senaryoda **Şimdi kontrol et** → yeni satır `k6 v2.4.0`. Geçişten sonra
   Aday satırı etkinle aynı yolu gösterir ve "Adayı etkin yap" kapalıdır — beklenen (terfi sürümü aday varsayılanını boşaltır).
5. Sorun → **Yedeğe geri dön** (yeniden dağıtım yok).

**Geri alma (helm) — 1. adım sürümlerinden (20.212 – 20.217) 20.211.x'e:** 20.211.x imajında `/opt/k6-candidate/k6`
YOKTUR. Geçiş yapıldıysa (`k6-bin` = `/opt/k6-candidate/k6`)
**ÖNCE "Yedeğe geri dön", SONRA `helm rollback`.** Doğrulandı (20.211.0 kodu): kayıtlı yol bulunamazsa etkin yoklama
`[K6] ⚠ k6 bulunamadı (/opt/k6-candidate/k6)` der, senaryo taraması hiç koşmaz (her turda `[K6] Sentetik izleme YÜRÜTÜLMÜYOR —
k6 bulunamadı …`), kontrol satırı yazılmaz, alarm ne açılır ne kapanır; "Şimdi kontrol et" "k6 bulunamadı" diye atlanır, form
"Test" / teşhis 400 döner. Unutulduysa 20.211.0'da k6 motoru → "Yedeğe geri dön" yine çalışır (yedek = eski etkin yol, o
imajda var; bütün pod'lar 20.211.0'a geçtikten sonra). Geçiş yapılmadıysa (`k6-bin` = `k6`) geri alma k6 için güvenlidir.

**2. adım — terfi (2026-11-20, YAPILDI; kullanıcı kararı).** Tetikleyen: yayın Trivy kapısında YENİ bir bulguyla durdu —
CVE-2026-97054, `usr/bin/k6` (k6 2.3.0, go1.26.8; Go `net/http` HTTP/1 sunucusunda `MaxBytesReader` yarışı, go 1.26.11'de
kapalı). İstisna eklemek yerine terfi seçildi. Trivy'deki k6 bulguları (eski 6 HIGH + bu bulgu) bu sürümle kapandı.

*Bugünkü durum:*
- İmajda TEK ikili: `/usr/bin/k6` = **v2.4.0** (Dockerfile `K6_VERSION` = 2.4.0, 1. adımdaki aday sağlama toplamlarıyla;
  `K6_CANDIDATE_*` ARG'ları ve ikinci `fetch_k6` çağrısı kalktı). 2.3.0 imajda yok — karşılaştıracak / dönecek eski sürüm yok.
- `/opt/k6-candidate/k6` ve `/opt/k6-next/k6` → `/usr/bin/k6`'ya **SEMBOLİK BAĞ** (imaj derlemesi iki bağın hedefini ve
  sürümünü doğrular). Kayıtlı ETKİN ayar bu yollardan biri olabilir (1. adımda / Yayın A'da "Adayı etkin yap" yapılmış
  ortamlar); bağlar o yüzden durur ve aday olarak KULLANILMAZ. Bir bağı kaldırma kararı normalleştirme nişanına değil, ayarın
  KAYITLI DEĞERİNE bakmalı (önce kayıtlı o değeri taşıyan bir sürüm).
- `site.monitor.scripted.k6-bin-candidate` varsayılanı BOŞ (aday yok; `K6EngineSettings.CANDIDATE_IMAGE_PATH` boş): k6 motoru
  sayfasında Aday "Tanımlı değil", tarama `K6_CANDIDATE_NOT_SET` ile başlamaz. Tanımlı bir aday yolu bulunamıyorsa artık her
  zaman tehlike tonundadır (imajın kendi aday yolu için geçerli nötr "Bulunamadı" istisnası aday yokken uygulanmaz).
- Açılış günlüğü: `[K6] ✅ k6 bulundu — sürüm v2.4.0 (k6)` — 1. adımda "Adayı etkin yap" yapılmış ortamda yol
  `(/opt/k6-candidate/k6)`, Yayın A'dan kalan ortamda `(/opt/k6-next/k6)` (ayar korunur, bağ 2.4.0'dır); `[K6] aday k6 …`
  satırı YOKTUR.
- 1. adımda geçiş yapılmamış ortam (`k6-bin` = `k6` ya da `/opt/k6-next/k6`) bu sürümle 2.4.0'a TARAMASIZ geçer. Taramayı
  dağıtımdan ÖNCE, ortam hâlâ 20.212 – 20.217 koşarken yapın (PROD_DEPLOY_CHECKLIST → "k6 2.4 terfisi"). Bilinen davranış
  farkları yukarıdaki listededir (en önemlisi: `default()` hiç bitmeyen bir Promise döndürürse 2.4'te ERROR, 2.3'te PASS).
- `.trivyignore.yaml`'daki k6 2.3.0 bloğu silindi (dosyada istisna yok — aşağıdaki "Yayın güvenlik kapısı (Trivy)").
- CI `backend-k6-contract` yalnız etkin ikiliyi (2.4.0) koşar, aday adımı bildirimle atlanır; imaj açılış denetimi (8. adım)
  yalnız etkin yoklama satırını arar. `scripts/fetch-k6-binaries.sh` yalnız `/k6`'yı çıkarır.

*Ayar normalleştirmesinin 2. geçişi (tek seferlik, kendiliğinden):* `K6SettingsNormalizer`, nişan
`2026-11-20-k6-24-promotion-normalize` (`schema_patch_markers`); 1. geçişle aynı kilit ve aynı koşullar (açılıştan 3 dk
sonra, 10 dk'da bir; yalnız BÜTÜN pod'lar bu sürümdeyken; 36 başarısız denemede o pod bırakır):
- yedek ikili ∈ {`k6`, `/usr/bin/k6`, `/opt/k6-next/k6`, `/opt/k6-candidate/k6`} → yok — dördü de bu imajda aynı 2.4.0
  ikilisi; "Yedeğe geri dön" aynı sürüme dönerdi;
- aday ikili = `/opt/k6-candidate/k6` → yok — o yol artık etkin ikilinin kendisi (kayıtlı kalsaydı sayfa "aday hazır" derdi);
- **`k6-bin`'e DOKUNULMAZ** — kayıtlı `/opt/k6-candidate/k6` bağ sayesinde 2.4.0'ı, 20.212 – 20.217'ye `helm rollback`'te
  GERÇEK 2.4.0 adayını gösterir;
- kayıtlı etkin değer bu dört yolun DIŞINDA özel bir yolsa (elle girilmiş başka bir ikili) yedek KORUNUR — o durumda
  yedekteki `k6` gerçekten başka bir ikilidir; aday sıfırlaması atlanmaz;
- başka değerler (özel yol, `none`) olduğu gibi kalır; silme koşulludur (arada bir yönetici kaydettiyse dokunulmaz).

Günlük: `[K6] Ayar normalleştirmesi tamamlandı — … [geçiş 2026-11-20-k6-24-promotion-normalize]` ya da
`[K6] Ayar normalleştirmesi: değiştirilecek eski yedek / aday yolu yok … [geçiş …]`; değişiklik olduysa denetimde
`K6_ENGINE_SETTINGS_NORMALIZE` (`marker` = geçişin nişanı). Sonrasında k6 motoru: Etkin = v2.4.0 "Çalışıyor", Yedek ve Aday
"Tanımlı değil" (elle başka yol girilmediyse). 1. geçişin nişanı (`2026-10-30-k6-settings-normalize`) olan veritabanında
yalnız 2. geçiş koşar; nişanı hiç olmayan (çok eski sürümden gelen) veritabanında ikisi sırayla koşar.

*Dağıtım sürerken (20.212 – 20.217 + bu sürüm):* eski pod'lar KENDİ motorlarıyla koşar (varsayılan `k6` = 2.3.0, geçiş
yapıldıysa `/opt/k6-candidate/k6` = 2.4.0); yeni pod'lar ayar ne derse desin 2.4.0 koşar. 2.3 ile 2.4 arasında betik
sözdizimi farkı yoktur. "Adayı etkin yap" / "Yedeğe geri dön" dağıtım sürerken kapalıdır; normalleştirme dağıtım bitince koşar.

*Geri alma (helm) — terfi sürümünden:*
- **20.212 – 20.217'ye:** o imajlarda `/usr/bin/k6` = 2.3.0 ve `/opt/k6-candidate/k6` = GERÇEK 2.4.0 adayıdır. Kayıtlı etkin
  ayar `/opt/k6-candidate/k6` ise senaryo kontrolleri 2.4.0 ile koşmaya devam eder. Etkin ayar varsayılan `k6` (ya da
  `/opt/k6-next/k6`) ise kontroller yeniden **2.3.0** ile koşar (açık CVE'li sürüm); 2.4.0'da kalmak için orada k6 motoru →
  **Adayı etkin yap** (oradaki varsayılan aday `/opt/k6-candidate/k6`; alan boş görünüyorsa veritabanında `none` kayıtlıdır —
  yolu bir kez yazın). Yedek alanı 2. geçişte sıfırlandı: orada "Yedeğe geri dön" gerekiyorsa alana `k6` yeniden yazılabilir
  (o imajda gerçek 2.3.0). O sürümler Trivy kapısından YENİDEN YAYINLANAMAZ (CVE-2026-97054; istisna bloğu silindi) — geri
  alma yalnız mevcut imajlarla ve geçici olmalıdır.
- **≤ 20.211.x'e:** o imajlarda `/opt/k6-candidate/k6` YOKTUR. Etkin ayar o yolsa yedek sıfırlandığı için "Yedeğe geri dön"
  sunulmaz: ÖNCE Ayarlar'da `site.monitor.scripted.k6-bin` = `k6` yapın (bu imajda `k6` da 2.4.0'dır, davranış değişmez),
  SONRA `helm rollback` — yoksa hedefte bütün senaryo kontrolleri `k6 bulunamadı` ile durur (satır yazılmaz, alarm ne açılır
  ne kapanır). Hedefte `k6` = 2.3.0'dır (20.172.x ve öncesi için yukarıdaki "0.49 → 2.3" bölümünün geri alma notları).
- Geri alıp yeniden bu sürüme gelindiğinde nişanlar yazılıdır; iş bir daha koşmaz. O arada yedek alanına yazılan `k6` kalır
  (bu imajda etkinle aynı sürüm olduğu için "Yedeğe geri dön" sunulmaz — zararsız; alanı boşaltabilirsiniz).

*Sonraki k6 yükseltmesi* yine iki adımdır ve adayını YENİ bir yola koyar — yukarıdaki "Sonraki k6 yükseltmesi" maddeleri.

## Yayın güvenlik kapısı (Trivy)

2026-11-16'dan beri Trivy yayını DURDURUR (önceden yalnız rapordu).
- **release.yml (main):** imaj BİR KEZ derlenir ve yalnız yerel docker'a yüklenir, sonra taranır ("Trivy image scan
  (release gate)" + "Trivy gate (release)" adımları). Düzeltmesi olan HIGH / CRITICAL bulguda iş orada biter ve HİÇBİR ŞEY
  itilmez: imaj etiketi ve `latest`, Helm grafiği, sürüm commit'i, git etiketi oluşmaz. Temizse "Push the scanned image"
  TARANAN imajın kendisini iter (2026-11-17'den beri ikinci derleme yok; üç adın aynı imaj kimliğine baktığı denetlenir,
  itilen özet iş özetinde "Pushed (= scanned)" satırında).
- **docker-build.yml (develop, `release/**`):** aynı kural, aynı istisna dosyası; burada imaj zaten itilmiştir, iş kırmızı
  olur ("Trivy gate" adımı) ve imaj açılış testi yine koşar. Amaç main'e gelmeden görmek.
- Düzeltmesi OLMAYAN bulgular (`ignore-unfixed`) durdurmaz.
- **Bulgu mu, tarama hatası mı (2026-11-17):** kapı ikisini ayrı anlatır, ikisi de durdurur. "Trivy: N düzeltmesi olan
  HIGH/CRITICAL bulgu" → aşağıdaki adımlar. "Trivy TARAMASI ÇALIŞAMADI (bulgu değil, tarama hatası)" → Trivy'nin kendisi
  çalışamadı (veritabanı indirilemedi, zaman aşımı, imaj bulunamadı) ya da raporu okunamadı: "Trivy image scan" adımının
  günlüğüne bakın ve iş akışını yeniden koşun; bu durumda istisna EKLENMEZ.

**Yayın durduysa:**
1. Release koşusunda "Trivy gate (release)" adımında / iş özetinde (bulgu tablosu) dosya (Target), paket, CVE ve
   düzeltilmiş sürüme bakın.
2. Kapatın:
   - Alpine paketi → derleme zaten `apk upgrade` koşar; düzeltme Alpine deposuna yeni girdiyse yeniden koşmak yeter.
     Taban imaj sorunuysa Dockerfile'ın üstündeki digest yenileme yönergesi.
   - Java bağımlılığı (`app/app.jar`) → aynı ana sürüm içinde yükseltin (ana sürüm geçişi yapılmaz).
   - Bir ikili (k6 gibi) → yeni sürümü aday olarak getirin (k6 sürüm geçişi bölümü); aday zaten imajda ve taranmışsa
     terfi ettirin (2026-11-20'de k6 2.4.0 böyle etkin oldu).
3. Hemen kapatılamıyorsa: `.trivyignore.yaml`'a istisna ekleyin — **yol kapsamlı** (`paths`), **son tarihli**
   (`expired_at`) ve **gerekçeli** (`statement`). `fix(ci): …` ile main'e alın; Release yeniden koşar. Önceki koşu hiçbir şey
   itmediği için aynı sürüm numarası kullanılır.
4. İstisnanın son tarihi geçince istisna kendiliğinden düşer ve yayın yeniden durur — bilerek: sorunu kapatın ya da
   gerekçeyi gözden geçirip tarihi yenileyin.

Şu anki istisnalar (2026-12-23): **k6 2.4.0** bloğu — 4 CVE (CVE-2026-97044, -97048, -97049, -97053), yalnız `usr/bin/k6`,
son tarih **2027-01-31**. Hepsi Go stdlib / `golang.org/x/net` kaynaklı (k6 2.4.0 = go1.26.11 + x/net v0.62.0); düzeltmeler
go 1.26.12 / x/net 0.64.0'da, bunlarla derlenmiş k6 sürümü yok. Gerekçe (her CVE'nin `statement`'ında): k6 burada kısa ömürlü
bir istemci süreçtir (sunucu açmaz), her koşu zaman aşımı / bellek sınırıyla kesilir, vekil her zaman sistemce verilen
`http://` adresidir (`ProxySettings.proxyUrl`; kullanıcı vekil değişkeni tanımlayamaz — `ScriptedEnvPolicy`). **k6 yeni sürüm
çıkarınca** Dockerfile `K6_VERSION` + iki SHA-256 güncellenir ve blok silinir; 31 Ocak 2027'ye dek çıkmazsa yayın yeniden durur
— o gün gerekçe gözden geçirilip tarih yenilenir. Önceki k6 2.3.0 bloğu (5 CVE) 2026-11-20'de k6 2.4 terfisiyle silinmişti
(terfiyi tetikleyen CVE-2026-97054 için istisna eklenmedi, ikili yükseltildi).

**OWASP bağımlılık taraması (`dependency-check.yml`):** Pazartesi ve Perşembe 06:00 UTC + elle. Temiz değilse iş KIRMIZI
(önceden her durumda yeşildi):
- CVSS ≥ 7 bulgu → özetteki liste;
- NVD güncellenemedi → tarama yapılamadı;
- NVD güncellenemedi ama tarama önbellekteki ESKİ veriyle bulgusuz bitti (`stale_clean`, 2026-11-17'den beri) → temiz
  SAYILMAZ (yeni CVE'ler görülmemiş olabilir); yeniden koşun ya da `NVD_API_KEY` tanımlayın. Önceden bu durum yeşil kalıyordu.
- NVD veritabanı önbellekte tutulur (yalnız başarılı güncellemeden sonra kaydedilir); sonraki koşular yalnız farkı indirir.
  GitHub kullanılmayan önbelleği 7 günde sildiği için takvim haftada iki.
- **`NVD_API_KEY` sırrı** (https://nvd.nist.gov/developers/request-an-api-key → GitHub: Settings → Secrets and variables →
  Actions) yoksa ilk tam indirme 35–60 dk sürer ve NVD 524 zaman aşımına açıktır; özet bunu uyarır.
  Eklenti anahtarı `NVD_API_KEY` ortam değişkeninden okur (`nvdApiKeyEnvironmentVariable`; boşsa anahtarsız çalışır).
  Eklenti sürümü sır olmadan yükseltilmez: önbellek anahtarı sürümü içerir, yeni sürüm NVD verisini baştan indirir ve
  anahtarsız tam indirme NVD 429 / 524 ile düşer (2026-11-16, 12.2.2 denemesi). 13.0.0 ise anahtarsız hiç koşmuyor
  ("Invalid API Key, length of 0"; Dependabot kuralı 13'ü yok sayar). Sır eklenince 13'e geçilebilir.
- Kanıtlanmış yanlış pozitif (CPE eşleştirmesi; ör. `micrometer-registry-prometheus` Prometheus SUNUCUSUNUN CVE'leriyle
  eşleşir) → `backend/dependency-check-suppressions.xml`: CVE'ye değil yanlış CPE'ye ve yalnız o pakete bağlı, gerekçeli.
  Şu an üç madde: micrometer ↔ Prometheus sunucusu, opentelemetry-semconv ↔ OpenTelemetry-Go, angus-activation ↔ Angus
  Mail. Gerçek bulgu buraya yazılmaz; bağımlılık yükseltilir.
- Sonatype OSS Index analizcisi kapalı (kimlik doğrulaması istiyor).

**İmaj açılış testi** 1,5 GiB bellekle koşar (önceden 1 GiB: yığın %75 = 768 MiB, yığın dışına ~256 MiB kalıyor, bir kez
137 ile öldü). Açılış sonrası gerçek kullanım iş özetinde ("Bellek (açılış sonrası)"); kapsayıcı açılışta düşerse hata
satırı `OOMKilled` değerini yazar.

## Sentetik İzleme (k6) güvenliği ve koşum verisi

**Dosya okuma artık varsayılan olarak ENGELLİ (2026-10-31).** `open()`, dolaylı `open`, `k6/fs`, yerel import, `handleSummary`
(k6 dönüş anahtarlarını DOSYA olarak yazar), gRPC proto okuma ve sistem yolları içeren betik kaydedilmez, test edilmez ve
kayıtlı ise koşturulmaz (SKIPPED). Hangi izleme ve şablonların etkilendiği: `GET /api/admin/scripted/file-read-report`
(genel yönetici). Bilinçli olarak eski davranış gerekirse: Ayarlar → Sentetik → "Betikte dosya okuma" = REPORT ya da env
`SCRIPTED_FILE_READ_POLICY=REPORT`.

**İşlem sertleştirmesi.** JVM açılışta kendini dump-edilemez yapar (`prctl(PR_SET_DUMPABLE, 0)`), k6 ikilisi root sahipli
`0111`'dir: k6 betiği `/proc/1/environ` (pod sırları) ve kardeş k6 süreçlerinin ortamını (başka takımların gizli değerleri)
okuyamaz. Açılış günlüğünde "[K6] İşlem sertleştirmesi uygulandı" satırı görünür. Yan etkiler:
- `kubectl exec … -- jcmd 1 …` bağlanamaz. İş parçacığı dökümü: `kubectl exec <pod> -- kill -3 1` (döküm uygulama
  günlüğüne düşer). Bellek dökümü yalnız `HeapDumpOnOutOfMemoryError` ile.
- Çekirdek dökümü üretilmez.
- Kapatmak (yalnız teşhis için, geçici): env `SCRIPTED_PROCESS_HARDENING=false` + yeniden başlatma.
- k6 süreçleri de dump-edilemez olduğu için `/proc/<k6>/oom_score_adj` yazılamaz: bellek dolunca çekirdeğin JVM yerine k6'yı
  seçmesi sağlanamaz (ayrıcalıklı yardımcı ya da ayrı bellek cgroup'u gerekir). Bellek sınırı (`mem-limit`) ve istek tavanları
  bu yüzden önemlidir.
- openssl / ping / dig / traceroute gibi tanı araçları artık en küçük ortamla çalışır (PATH, HOME, LANG, TZ); bu araçlar
  için `OPENSSL_CONF` / `SSL_CERT_FILE` gibi değişkenlere dayanıyorsanız etkilenir.

**Uzak import.** Betikteki `https://…` import hedefi kayıtta, testte ve her koşumdan önce erişim kurallarıyla (iç ağ,
loopback, meta veri adresleri engelli) denetlenir; engelli hedefte koşum ERROR + "SSRF_BLOCKED" olur. k6'nın kendi modül
indirmesi `--blacklist-ip`'e TABİ DEĞİLDİR (ölçüldü) — denetim bu yüzden uygulamada. Bilinen açık: k6'nın izlediği yönlendirme
ve denetim ile koşum arasındaki DNS değişimi.

**Kurum geneli k6 ayarları** (istek / sn, bellek, süreç, havuz, zaman aşımı, anomali …) yalnız genel yöneticiye açıktır.
Bellek sınırı Go biçiminde yazılır: `256MiB` (`512MB` reddedilir); `0` / `off` / boş = sınır yok. Havuz boyutu
(`pool-size`) yeniden başlatmadan uygulanır.

**Test Çalıştır** kayıtla aynı kurallardan geçer; kullanıcı başına aynı anda bir, dakikada en çok 6 test; elle koşum kotasından
koşar (zamanlanmış kontrolleri geciktirmez). Kayıtlı bir izlemede gizli değerler sunucuda doldurulur (düzenleme yetkisi
gerekir); denetim kaydına betiğin SHA-256'sı yazılır.

**Anomali koruması** art arda zaman aşımında izlemeyi kapatır — ama izlemenin kendi kesinti alarmı açıkken ya da alarm
okunamıyorken KAPATMAZ (gerçek bir kesintide izleme kör kalmasın). İstek tavanı aşımında yine kapatır.

**Koşum verisi.** Her koşum adım (k6 group) başına süre / p95 / doğrulamalar, düşen eşikler, HTTPS hedeflerinin TLS sürümü ve
hatanın sınıfı (DNS, bağlantı reddi, TLS güveni, zaman aşımı, check, eşik …) ile saklanır; ayrıntıda adım trendi var.
Bu sürümden önceki satırlarda bu alanlar yoktur.

**Zamanlama.** Sentetik izlemede de cron, izinli / yasak saatler, tatil ve atlanacak günler tanımlanabilir (veritabanı sorgu
izlemesiyle aynı kurallar); hiçbir zamanlama ayarı yoksa izleme eskisi gibi her aralıkta koşar. Tatil takvimi değişince
cron + tatil atlayan izlemelerin planı yenilenir.

**Sürüm geçişi.** Eski pod varsayılan olarak REPORT çalışır (dosya okuyan betikler orada koşmaya devam eder), `keep`'i
bilmez, zamanlamalı izlemeyi düz aralıkla koşar; liderlik eski ve yeni pod arasında el değiştirirse zamanlamalı bir izleme aynı
aralıkta iki kez koşabilir (eski podun vade anahtarı ile yeni podun planı ayrı hesaplanır). Hepsi yeni sürüme geçince fark
kapanır — zamanlama penceresi / cron'u geçiş bitince tanımlayın.

## Çok pod

> Çok pod sürüm 1 (2026-10-21). Aynı imaj N replikada koşar; kullanıcı istekleri bütün pod'lara dağılır, **izleme işi
> tek pod'da (lider) koşar**. İkinci pod yüksek erişilebilirlik ve arayüz / API kapasitesi getirir, izleme kapasitesi
> getirmez (Sürüm 3-3'ten beri dağıtık kontroller açıkken getirir — aşağıda) — izleme yükü büyürse önce dikey
> ölçekleyin (CPU / bellek / `dbPoolMax`). HPA kapalı kalır.
>
> Çok pod Sürüm 2a (2026-10-23): pod'lar arası önbellek yolu (bir pod'daki yazma öteki pod'ların önbelleğini ~2 sn
> içinde boşaltır), küme geneli güvenlik sınırları (giriş IP sınırı, k6 gizli değer gösterimi, oturumsuz giriş yardımı /
> hata bildirimi) ve rapor / hatırlatma gönderim yollarının sahiplenmesi (yarıda kalan gönderim izlerden kapanır).
>
> Çok pod Sürüm 2b (2026-10-23): Sistem Sağlığı kümeyi gösterir (Küme kartı, "Küme" / "Bu pod: <ad>" etiketleri, pod'lar
> kartı), kendi kendini izleme küme genelindeki gerçeklerle karar verir (+ saat uyumu), yuvarlanan dağıtımda boş sayfa
> olmaz (son 5 sürümün sayfa dosyaları imajda, yüklenemeyen paket bir kez yenilenir), alarm kapanışları ve alarm
> yazımları bayat varlığı bütünüyle kaydetmez, sürüm geçişi bildirimi kümede bir kez gider.
>
> Çok pod Sürüm 3-1 (2026-10-23, Sürüm 3'ün ilk aşaması): uzun yan işler (sertifika taramaları, gece temizliği, raporlar,
> TLS profili …) tarama liderinden alınır — lider, başka canlı pod varken cron yan işlerini 20 sn erteler ve tur tabanlı
> ağır işleri takipçiye bırakır; uzun işler her pod'da ayrı bir yan iş koşucusunda koşar; kurum geneli Grafana ölçülerini
> takipçi yayar. Lider alarm değerlendirmesinin bellekteki durumunu dört tabloya AYNALAR ve 5 dakikada bir bellekle
> karşılaştırır — 3-1'de hiçbir karar bu tablolardan okunmaz; bu, Sürüm 3-2'nin (devirde durumu taşımak) kanıtıdır.
> İzleme kontrolleri, Sürüm 3-3'ün dağıtık kontrol anahtarı açılmadıkça yine liderde koşar.
>
> Çok pod Sürüm 3-3 (2026-10-29): **dağıtık kontroller** — yeni bir ana anahtarın arkasında, varsayılan KAPALI. Açıkken
> tarama lideri port, ping, HTTP, içerik, sayfa, sayfa hızı, DNS ve senaryo izlemelerinin zamanlanmış kontrollerini bir
> kuyruğa yazar, her pod'un işçisi bunları koşar, sonucu yine lider değerlendirir (alarm kararları, yeniden kontroller ve
> bildirimler tek pod'da kalır); ek pod'lar o zaman izleme kapasitesi de getirir. Kapalıyken her şey 20.169.0 ile
> aynıdır. Türler tek tek açılır: [Dağıtık kontroller](#dağıtık-kontroller-çok-pod-sürüm-3-3).
>
> Çok pod Sürüm 3-4 (2026-10-29): **parçalı sertifika taraması** — kendi anahtarının arkasında, varsayılan KAPALI, 3-3'ün
> anahtarından bağımsız. Açıkken sertifika taramasını koşan pod (`cert-check` kilidini kazanan) turun koordinatörü olur,
> alan adlarını 20'lik parçalara böler, her pod parçaları ölçer; kayıt, toplu ağ kesintisi kuralı ve alarm kararları yine
> tur bitince koordinatörde, bütün sonuçlar üzerinden tek kez verilir. Kapalıyken her şey 20.170.0 ile aynıdır:
> [Parçalı sertifika taraması](#parçalı-sertifika-taraması-çok-pod-sürüm-3-4).
>
> Chart HPA şablonu 2026-10-23'te düzeltildi (HPA açıkken Deployment `replicas` taşımaz, bellek metriği varsayılan yok,
> `behavior` var) ama HPA her ortamda KAPALI kalır — izleme işi lider pod'da, ek pod izleme kapasitesi eklemez. Açılırsa
> ilk `helm upgrade` Deployment'tan `replicas`'ı kaldırır ve Kubernetes HPA'nın ilk eşitlemesine kadar (~15 sn) 1
> replikaya düşer: mesai dışında ve `minReplicas ≥ 2` ile.

### Kim neyi koşar

| İş | Nerede | Çift koşmayı ne önler |
|---|---|---|
| Dokuz izleme türünün taramaları, envanter erişilebilirlik (HTTP) taraması, doğrulama / kurtarma yeniden kontrolleri, DNS ve alan adı değişiklik tespiti | **Lider** pod | Tarama liderliği kirası (`monitor_check_schedule`, anahtar `lease:sweep-leader`, 180 sn; ayrı iş parçacığında 60 sn'de bir yenilenir) + izleme başına küme vadesi + kirasını kaybetmiş pod'un zamanlanmış sonuçları alarm üretmez |
| Sürüm 3-3, dağıtık kontrol anahtarı açıkken: port, ping, HTTP, içerik, sayfa, sayfa hızı, DNS ve senaryo izlemelerinin zamanlanmış kontrolü (kontrol + geçmiş satırı) | İşi sahiplenen **herhangi** bir pod'un işçisi (lider, başka canlı işçi varken yuvalarının yarısıyla); işi lider gönderir, sonucu lider değerlendirir — teyit / kurtarma yeniden kontrolleri liderde ([Dağıtık kontroller](#dağıtık-kontroller-çok-pod-sürüm-3-3)) | Klasik taramayla aynı izleme başına küme vadesi + izleme başına tek açık iş (`ux_mcj_open`) + iş kirası (`FOR UPDATE SKIP LOCKED` sahiplenme, belirteçli tamamlama; kirası dolan iş bir kez yeniden koşar) + sonucu yalnız kira sahibi lider alır |
| Sürüm 3-4, parçalı sertifika taraması anahtarı açıkken: saatlik / bayat / tam sertifika taramasının ÖLÇÜMÜ (20 alan adlık parçalar) | Parçayı sahiplenen **herhangi** bir pod'un parça işçisi (tarama lideri, başka canlı pod varken başka pod'un turuna 10 sn sonra ve bütçesinin yarısıyla katılır); turu kilidi kazanan pod (koordinatör) kurar, sonuçları yalnız o kaydeder, kararı yalnız o verir ([Parçalı sertifika taraması](#parçalı-sertifika-taraması-çok-pod-sürüm-3-4)) | Bugünkü `cert-check` kilidi + tur satırları (kümede tek tur) + parça sahiplenmesi (`FOR UPDATE SKIP LOCKED`, belirteçli tamamlama; kirası dolan parça bir kez yeniden alınır, sonra koordinatör kendisi ölçer) + işçiler hiçbir satır yazmaz |
| Takipçide basılan "Şimdi kontrol et" sonucunun alarm değerlendirmesi (`monitor_eval_inbox` üzerinden lidere iletilir, ≤ 5 sn); veritabanı çökükken kendi-kendini-izleme uyarısı | Lider | Kira |
| Sertifika taramaları (saatlik, bayat, tam), zamanlanmış raporlar / hatırlatmalar / özetler, gece temizliği, push kuyruğu, fırtına yaşam döngüsü, eskalasyon adımları, kendi-kendini-izleme turu, yetim QUEUED_RETRY / çözüm bildirimi süpürücüleri (kanal teknik hata raporu kuyruklarını da sonuçlandırır); Sürüm 2a'dan beri kapatılan türlerin alarm uzlaştırması (`disabled-types-reconcile`), elle saklama temizliği (gece temizliğinin `nightly-cleanup` kilidiyle) ve tek seferlik izleme grubu takım doldurması; Sürüm 3-1'den beri TLS profili işi (kilit `tls-profile` + tur `round:tls-profile`, 10 dk) | Kilidi ya da turu ilk alan **herhangi** bir pod — Sürüm 3-1'den beri başka canlı pod varken tarama lideri uzun / cron yan işlerini ona bırakır ([Yan işler](#yan-işler-ve-lider-ertelemesi-çok-pod-sürüm-3-1)) | `scheduler_lock` satırı (uzun iş sürdükçe yenilenir) + küme turu (`round:<ad>`, bir dönemde bir kez) + satır başına koşullu sahiplenme (aynı push / posta iki kez gitmez) |
| Kullanıcı istekleri, "Şimdi kontrol et", tanılama, dışa aktarım | İsteği alan pod | Oturumlar PostgreSQL'de (`spring_session`) — her pod her oturumu tanır |

### Lider kim?

- **Sistem Sağlığı → Zamanlayıcı ve yürütücüler → Küme kartı:** "Tarama lideri" bölümü KÜMENİN kira satırıdır — hangi pod
  yanıtlarsa yanıtlasın aynı: lider pod adı ve kira bitişi ("süresi doldu" / "Lider yok" = kira boşta; ≈ 35 sn'lik devir
  dışında sürüyorsa izleme taramaları koşmuyor). "Yanıtlayan pod: <ad>" bölümü sayfayı O AN yanıtlayan pod'undur: "Lider mi",
  son tarama tıkı, tıkanma, tuttuğu kilitler, tur kaydı hataları, atlanan turlar, önbellek yolu. Sayfayı birkaç kez yenileyin:
  lider pod adı hep AYNI kalmalı; "Lider mi: Evet" yalnız lider pod yanıtladığında görünür. Ham değer: `GET /api/admin/system`
  → `scheduler.sweep_leader.owner` (`<pod adı>-<8 hane>`) / `owner_pod`, `held_by_me`.
- **Grafana:** `sum(sitemonitor_sweep_leader) == 1` olmalı (0 = kimse taramıyor, 2 = iki lider — olmamalı; "Kendi kendini
  izleme" → Tarama liderliği de bunu ölçer).
- **SQL:**
  ```sql
  SELECT claimed_by AS lider, to_timestamp(next_due_at / 1000.0) AS kira_bitisi
    FROM monitor_check_schedule WHERE monitor_key = 'lease:sweep-leader';
  ```
  Pod adı = `lider` değerinden son `-xxxxxxxx` çıkarılınca kalan. Liderin günlüğü:
  `kubectl logs -n "$NS" <pod adı> --tail=300`.
- **Liderliği başka pod'a taşımak:** lider pod'u silin (`kubectl delete pod -n "$NS" <pod adı>`) — zarif kapanış kirayı
  hemen bırakır, diğer pod ≤ ~35 sn'de alır. Kira satırını elle silmeyin (eski lider bir sonraki yenilemede geri alır).

### Yan işler ve lider ertelemesi (çok pod Sürüm 3-1)

Sürüm 3-1'den beri tarama lideri izlemeye ayrılır; uzun "her pod" işleri başka canlı pod'a kayar:

- **Başka canlı pod** = son 3 dk içinde heartbeat yazmış, kapanış işareti olmayan, adı dolu (`instance_id`) başka bir pod
  (Sistem Sağlığı → Heartbeat → "Pod'lar" kartında "canlı"). Karar pod başına 30 sn önbelleklenir; okunamazsa "yok" sayılır
  — lider o zaman hiçbir şeyi bırakmaz (tek pod davranışı). 20.166.0 pod'ları (adsız heartbeat) sayılmaz; bu pod'un kirli
  yeniden başlatmadan (OOM, SIGKILL — kapanış işareti yazılamadı) önceki süreci de (aynı pod adı, başka kimlik) sayılmaz.
- **Cron yan işleri** (saatlik sertifika taraması, gece temizliği, alan adı süre yenilemesi, CA sabitleme yenilemesi, haftalık
  erişilebilirlik + telafisi, Cuma haftalık rapor hatırlatması, sorun bildirimi özeti, envanter raporu, aylık yönetici özeti,
  olay aksiyonu ve kanal raporu hatırlatmaları, veri kalitesi anlık görüntüsü): lider tetiği 20 sn erteler
  (`site.monitor.scheduler.leader-yield.cron-defer-ms`, açılışta okunur, en çok 25 sn). O sürede takipçi kilidi + turu aldıysa
  lider hiçbir şey yapmaz; almadıysa (ölü, takılı, kapanıyor) lider AYNI işi 20 sn geç kendisi koşar — cron payı 60 sn,
  tetik kaybolmaz, iş iki kez koşmaz (kilit, tur ve kayıt başına sahiplenme aynen). Günlükte (saatte bir):
  `Tarama lideri '<iş>' tetiğini 20 sn erteledi`.
- **Tur tabanlı ağır işler** (bayat sertifika taraması 5 dk, TLS profili 10 dk, yönetici özeti telafisi 55 dk): turu son 2
  dönemde BAŞKA bir pod BAŞARIYLA TAMAMLADIYSA lider bırakır (`Tarama lideri '<tur>' turunu bıraktı — … tamamladı`; kanıt
  `round:<tur>:done` satırı: turu son bitiren pod ve an). Yalnız sahiplenip her turda hata veren takipçi kanıt değildir;
  bu pod'un kirli yeniden başlatmadan önceki süreci (aynı pod adı) ne canlı pod ne kanıt sayılır. Kanıt yoksa (takipçi yeni
  açıldı, takıldı, her turda hata veriyor, eski sürüm) lider son tamamlanmadan en geç 2 dönem sonra kendisi alır. Tek
  seferlik ping toparlaması: lider en çok 2 saat üst üste bırakır, sonra koşar.
- **Yan iş koşucusu:** uzun işler (saatlik / bayat sertifika taraması, gece temizliği, ping toparlaması, alan adı süre
  yenilemesi, haftalık erişilebilirlik + telafisi, TLS profili, envanter raporu, yönetici özeti + telafisi, veri kalitesi)
  8 iş parçacıklı zamanlayıcı havuzunu artık tutmaz; her pod'da ayrı bir koşucuda koşar. Uzun iş şeridi en az 8 iş
  parçacığıdır (`site.monitor.scheduler.side-jobs.threads`, varsayılan 8, env `SCHEDULER_SIDE_JOBS_THREADS`, açılışta
  okunur; daha küçük değer 8'e, zamanlayıcı havuzu `SCHEDULING_POOL_SIZE` daha büyükse ona yükseltilir, en çok 32; 0 = eskisi
  gibi zamanlayıcı iş parçacığında): bir uzun iş ancak aynı pod'da 8 başka uzun iş koşarken bekler (20.167.0'ın 8 iş
  parçacıklı havuzu o durumda zaten doluydu). Liderin ertelediği kısa cron denemeleri ayrı, 5 iş parçacıklı kısa şeritte
  koşar — uzun işlerin arkasında beklemez. Sabit gecikmeli işler (bayat tarama 5 dk, TLS profili 10 dk, ping toparlaması
  1 sa) bu pod'daki son koşunun BİTİŞİNDEN gecikme kadar sonra başlar (arada "kuyrukta" görünür — normal) — tek pod'da
  kadans 20.167.0 ile aynı. Aynı iş, öncekisi sürerken yeniden tetiklenirse atlanır. Kısa işler (CA sabitleme, Cuma
  hatırlatması, sorun özeti, olay / kanal raporu hatırlatmaları) havuzda kalır, yalnız ertelenir; olay aksiyonu hatırlatması
  da artık tetik başına küme turu alır (`round:incident-action-reminder`): sistem bakımı susturmasında sahip başına günde
  TEK "SKIPPED: sistem bakımı" satırı. Hafif kilit işleri (fırtına, eskalasyon adımı, sistem bakımı, sessiz saat özeti,
  süpürücüler, push, kendi-kendini-izleme turu) ve izleme taramaları DEĞİŞMEDİ. Kapanışta TLS profili turu ~200 ms içinde
  durur (biten yoklamalar kaydedilir, tur tamamlanmaz — sonraki tur sürdürür).
- **Durum:** Sistem Sağlığı → Zamanlayıcı ve yürütücüler → Küme kartı → "Yanıtlayan pod" → **Yan işler** (YANITLAYAN
  pod'un koşucusu): koşan / kuyruktaki işler, açılıştan beri ertelenen / başka pod'a bırakılan sayısı, lider ertelemesi açık /
  kapalı, başka canlı pod var / yok (takipçide "yalnız tarama lideri bakar"; liderde önbellek boşken "son bakışta …
  (N dk önce)" ya da "henüz bakılmadı"), son koşusu hatayla biten ya da kapanışta kesilen işler. Gösterilen iş parçacığı
  sayısı uzun iş şerididir (kısa şerit gösterilmez). Lider pod'da "ertelendi / başka pod'a bırakıldı" sayaçları artar;
  takipçide işler koşar. Kümenin tamamı (turun son sahiplenen pod'u; `scripts/multipod-dup-check.sql` bölüm 0b aynısını
  yazar):
  ```sql
  SELECT monitor_key, claimed_by, to_timestamp(claimed_at / 1000.0) AS sahiplenme
    FROM monitor_check_schedule WHERE monitor_key LIKE 'round:%' ORDER BY monitor_key;
  ```
  `round:<tur>:done` satırları turu SON BAŞARIYLA bitiren pod'u ve anı gösterir (bayat sertifika, TLS profili, yönetici
  özeti telafisi); bu satırlarda `next_due_at` vade değil, bitiş anıdır.
- **Yük yine lidere yığılıyorsa:** takipçinin heartbeat'i yazılıyor mu ("Pod'lar" kartında "canlı"), takipçinin günlüğünde
  `Yan iş '<iş>' başarısız` var mı (`kubectl logs $L | grep "Yan iş"`, [Kanaryalar](#kanaryalar--her-zaman-tüm-podlar)).
  Takipçi 20.167.0 ise de sorun yok: eski pod tetikte işi alır, lider ertelediği denemede turu alınmış bulur.
- **Kapatmak (20.167.0 yerleşimi):** Ayarlar → Genel → Zamanlayıcı → "Yan işleri tarama liderinden uzaklaştır (çok pod)"
  (`site.monitor.scheduler.leader-yield.enabled`) = kapalı — yalnız GLOBAL admin; canlı, ~10 sn içinde bütün pod'larda. Lider
  artık ertelemez / bırakmaz (her pod tetikte yarışır, kilidi kim alırsa); uzun işler yine yan iş koşucusunda koşar. Kalıcı
  varsayılan env ile: `SCHEDULER_LEADER_YIELD_ENABLED=false` (Ayarlar'da kaydedilen değer env'i ezer).
- **Çıkış eşitliği:** TLS profili yoklaması artık herhangi bir pod'dan çıkar — [P1](#ön-koşullar--1--n-geçişinden-önce)
  (her node'dan aynı çıkış) sertifika taramalarıyla aynı hedefler üzerinden onu da kapsar; P1 betiği her TLS hedefine
  doğrudan bir TLS el sıkışması da dener ve sertifikayı vereni yazar (`TLS_TARGETS`).

### Devir süreleri

| Olay | İzlemenin durduğu süre |
|---|---|
| Planlı kapanış (rollout, `kubectl drain`, `delete pod`) | **≤ ~35 sn.** preStop 10 sn boyunca lider taramaya devam eder; SIGTERM'de kira hemen bırakılır, takipçi ≤ 5 sn'de alır, ilk taraması ≤ 30 sn'de başlar. |
| Pod öldürüldü (SIGKILL, `OOMKilled`, node kaybı, grace aşıldı) | **≤ ~4 dk:** kira süresinin (180 sn) dolması + 5 sn + ilk tarama. O pod tam o an bir push batch'i gönderiyorduysa o batch ≤ 10 dk sonra başka bir pod'dan gider (gönderilmekte olan batch'in kirası 10 dk — iki kez gitmesin diye). |
| Lider kilitlendi (pod ayakta, taramalar ilerlemiyor) | 10 dk tarama tıkı yoksa lider kirayı bırakır (WARN, 2 × TTL yeniden almaz) → takipçi devralır; son tıktan 30 dk sonra hâlâ tık yoksa liveness BROKEN → kubelet pod'u yeniden başlatır. |
| Veritabanı bir pod'dan kısa süre okunamıyor (havuz doldu, ağ) | Lider, son doğrulanmış kirası bitmeden 30 sn öncesine kadar lider kalır; takipçi kendini asla lider ilan etmez; küme tur sahiplenmesi iki kez yeniden denenir, olmazsa o tur atlanır (WARN — sonraki tur / yakalama telafi eder; iki kez koşmaktansa bir kez gecikir). |

Her liderlik değişiminde yeni lider alarm kararlarının bellekteki durumunu sıfırdan kurar (doğrulama zincirleri, kurtarma
sayaçları): açılmak / kapanmak üzere olan bir alarm doğrulamasını yeni liderde baştan yapar — birkaç dakika gecikme olur,
çift bildirim olmaz. DNS / alan adı değişikliği (`DNS_CHANGED` / `DOMAINMON_CHANGED`) satırda PENDING olarak kalır; yeni
lider 2 saate kadar yeniden kuyruğa alır, değişiklik bildirimi kaybolmaz. Sürüm 3-1'de durum tablolara
yalnız AYNALANIR ([Kalıcı değerlendirme durumu](#kalıcı-değerlendirme-durumu-çok-pod-sürüm-3-1)); Sürüm 3-2'den
beri "Devirde kalıcı değerlendirme durumunu yükle" ayarı AÇIKSA yeni lider temiz devirde kurtarma sayaçlarını, DOWN
kardeşleri, bastırmayı ve tür turlarını, çökmeden sonra yalnız gözlemleri yükler; süren doğrulama zincirleri yine baştan
başlar ([Devirde okuma](#kalıcı-değerlendirme-durumunu-devirde-okuma-çok-pod-sürüm-3-2)). Ayar kapalıyken (varsayılan)
her şey yukarıdaki gibidir.

### Kalıcı değerlendirme durumu (çok pod Sürüm 3-1)

Tarama lideri alarm değerlendirmesinin bellekteki durumunu (kurtarma sayaçları, izleme başına son sonuç, toplu kesinti
bastırması, ilk zamanlanmış tur, süren teyit zincirleri) dört tabloya aynalar: `monitor_eval_state`, `monitor_last_status`,
`monitor_eval_type_state`, `monitor_confirmations` (adlar kalıcı). **3-1'de hiçbir karar bu tablolardan okunmaz** —
kayıt kapalıyken, yazamazken ya da tablolar yokken de her alarm / bildirim kararı aynıdır. Amaç Sürüm 3-2 için kanıt
toplamak: devirde durumu tablodan yüklemek güvenli mi.

- **Kim yazar:** yalnız tarama lideri, veritabanından aldığı bir **kuşak** numarasıyla (saatle değil). Yeni lider yeni kuşak
  alır — kuşak yalnız tarama lideri KİRASINI tutan pod'a verilir (kira denetimi aynı SQL ifadesinde), kirayı kaybetmiş eski
  bir lider kuşak alamaz. Eski lider bir sonraki yazımında daha yeni kuşağı görür ve yazmayı bırakır (iki lider aynı satırı
  ezmez). Lider bir şekilde çitlenmiş kalırsa (ör. kirayı kısa süre tutup kapanan bir pod kuşağı aldıysa), `'*'` satırının
  sahibi 3 dakika nabız atmadığında kendini onarır ve yeni kuşak alır (INFO `… çitten çıkıp yeni kuşak alacak`). `'*'`
  satırı elle silinirse var olan en büyük kuşağın üstünden yeniden başlar. Ham değer:
  ```sql
  SELECT gen AS kusak, writer AS yazan, to_timestamp(updated_ms / 1000.0) AS son_nabiz
    FROM monitor_eval_type_state WHERE alert_type = '*';      -- yazan = lider pod, son_nabiz en çok ~60 sn eski
  ```
  Bir 20.167.0 lider yazmaz: o sırada `son_nabiz` eskir (3-2'nin süreklilik denetimi tam buna bakar — aşağıdaki
  [Devirde okuma](#kalıcı-değerlendirme-durumunu-devirde-okuma-çok-pod-sürüm-3-2) bölümünün teşhis sorgusu).
- **Küme kartı** (Sistem Sağlığı → Zamanlayıcı ve yürütücüler → Küme kartı):
  - **"Kalıcı değerlendirme durumu" — "Küme" etiketli:** kümenin SON doğrulaması (lider 5 dakikada bir belleği tablolarla
    karşılaştırır; sonuç `cluster_observations` satırı `eval-state-verify` — hangi pod yanıtlarsa aynı). Yalnız TAZE
    "bellek ve tablolar uyuşuyor" yeşildir; "bilinmiyor", "eski" (3 turdan / 15 dk'dan eski), "henüz doğrulama yok",
    "kapalı" gridir — bilinmeyen tur asla "0 uyuşmazlık" sayılmaz. Satırlar: doğrulayan pod, kuşak, tür başına uyuşmazlık /
    karşılaştırılan / atlanan (kurtarma sayaçları, kardeş izlemelerin son sonucu, toplu kesinti bastırması, ilk zamanlanmış
    tur, süren teyit zincirleri; "sürdürülemeyecek zincir" ve "bastırma penceresi tohumu" ÖLÇÜMDÜR — kartı kırmızıya
    çekmez), ilk uyuşmaz anahtarlar (yalnız özet — düz anahtar / alan adı yok). Bilinmeyen turun nedeni yazılır:
    "eşitleniyor — sonraki tur karşılaştırır" (kuşağın ilk turu ve 15 dk'dan uzun bir aradan sonraki tur — devirden ya da
    `off` kipinden dönüşten hemen sonra NORMAL), "yazma kuşağı henüz alınmadı", "yazıcı yetişemedi", "kalıcı tablolar
    okunamadı", "bellek görüntüsü alınamadı", "doğrulayıcı beklenmedik bir hatayla durdu", "tur sonucu kaydedilemeyecek
    kadar büyüktü", "tur sırasında tarama liderliği değişti" (kuşak bırakıldı ya da çitlendi — bu tur yayımlanmaz, sonraki
    tur yeniden doğrular), "karşılaştırılacak kayıt yoktu (hepsi atlandı)" (her anahtar tur sırasında yeniden yazıldı ya da
    kirli — sonraki tur yeniden dener). "Hâlâ izleniyor mu" sorgusu hata verirse o anahtar atlanır, uyuşmazlık sayılmaz.
    Taze bir uyuşmazlık kartı uyarıya çeker; liderin günlüğünde turda bir WARN
    `Kalıcı değerlendirme doğrulaması: N uyuşmazlık — …` (karar etkilenmez).
  - **"Yanıtlayan pod" → "Değerlendirme kaydı":** YANITLAYAN pod'un kaydedicisi — kip, "yazıyor (kuşak N)" / "yazmıyor"
    (takipçide "yazmıyor" normaldir), bekleyen yazım, yazma hatası, sınır yüzünden düşen işlem, son yazım, "son yazım
    başarısız — kararlar etkilenmez, yeniden deneniyor" uyarısı (yalnız YAZAN kaydedicide; liderliği kaybeden pod'un eski
    hatası uyarı değildir), çitlenme uyarısı (bu pod lider ama yazma kuşağını başka bir pod almış — yazmıyor; o kuşağın
    sahibi 3 dk sessiz kalınca kendiliğinden devralır; yalnız lider pod yanıtlarken gösterilir — 3 dk'dan uzun sürerse kuşak
    satırını yukarıdaki SQL ile okuyun: `yazan` hangi pod, `son_nabiz` taze mi), kanca hatası sayısı (açılıştan beri; soluk
    satır — ayna eksik kalmış olabilir, kararlar etkilenmez), "tablolar henüz yok" ve **devralınan** satırlar (bu pod lider
    olunca YALNIZ bir önceki kuşaktan sayılan kurtarma sayacı, DOWN kardeş, bastırma, terk edilen zincir — karara GİRMEZ;
    3-2'nin devirde taşıyacağı durumun kanıtı). Lideri görmek için sayfayı lider pod yanıtlayana dek yenileyin ("Lider mi:
    Evet"). Ham değer: `GET /api/admin/system` → `data.eval_state.this_pod` (`flushes`, `write_failures`, `fenced`,
    `hook_failures`, `inherited` …) ve `data.eval_state.verify`.
- **Grafana** (sağlık bölümünün sonu, pano revizyonu 6): "Değerlendirme durumu kipi", "Doğrulama uyuşmazlığı" (0 olmalı;
  "veri yok" = tur bilinmiyor ya da doğrulama kapalı, 0 değil), "Son doğrulama" (≤ 15 dk), "Bekleyen durum yazımı",
  "Durum yazma hatası (24 sa)", "Kurum ölçülerini yayan pod", "Doğrulama uyuşmazlığı (tür)" zaman serisi.
- **Günlük:** `Kalıcı değerlendirme durumu yazılamadı — karar etkilenmez (bellek kaynak)` (en çok dakikada bir WARN) yalnız
  ayna yazımının aksadığını söyler; yazımlar 1 → 30 sn geri çekilerek yeniden denenir. Kuşak alımı (`kuşak N alındı` +
  devralınan sayılar — yalnız bir önceki kuşağın satırları), daha yeni lider yüzünden durma, kuşak sahibi sessiz kalınca
  kendini onarma ve budama INFO'dur; tanınmayan bir kip değeri bir kez WARN `Kalıcı değerlendirme durumu kipi tanınmadı`.
  Tüm pod'lar:
  `kubectl logs $L | grep "Kalıcı değerlendirme"`.
- **Kapatmak:** Ayarlar → Genel → İzleme Alarmları → "Kalıcı değerlendirme durumu (çok pod)"
  (`site.monitor.eval-state.mode`) — yalnız GLOBAL admin, canlı (~10 sn): `off` = hiç kayıt ve yazım yok (veritabanı yazım
  yükü sorun olursa acil kapatma; karar etkilenmez), `write` = yalnız yazım, `verify` (varsayılan) = yazım + 5 dk'da bir
  doğrulama. `off`'a geçince kayıt kuşağı bırakılır; dönüşte yeni kuşak alınır ve ilk doğrulama turu "eşitleniyor" olur
  (eski kuşağın satırları karşılaştırılmaz). Tanınmayan bir değer (yazım hatası) `verify` gibi çalışır ve günlüğe bir WARN
  yazar. Kalıcı varsayılan env ile: `EVAL_STATE_MODE`. Yazım yükü (tahmin): kararlı durumda kabaca (izleme × alarm türü
  kalemi) ÷ 2 upsert / dk (`monitor_last_status`, 120 sn tazeleme) + boşaltma başına bir `'*'` nabzı; bugünkü ~700 izlemede
  günde 0,5 GB WAL'in çok altında, 3 kat ölçekte (≈ 12 bin kalem) ≈ 100 upsert / sn ve checkpoint sayfa görüntüleriyle
  günde 3–5 GB WAL. Sık güncellenen üç tabloda güncellemeler HOT kalır (fillfactor 70). İfadelerin 15 sn sorgu zaman aşımı
  vardır — kilitli bir satır yazıcıyı en çok 15 sn bekletir.
- **3-2'ye geçiş ölçütü = devirde okuma ayarını AÇMA ölçütü** ([Devirde okuma](#kalıcı-değerlendirme-durumunu-devirde-okuma-çok-pod-sürüm-3-2)):
  prod'da 2 pod'la en az 7 gün `verify` kipinde:
  1. Her BİLİNEN doğrulama turunda kurtarma, kardeş, bastırma, ilk tur ve teyit zinciri uyuşmazlıkları 0 ("0 uyuşmazlık" =
     bu beş türün toplamı; bilinmeyen turlar — "eşitleniyor", "yazıcı yetişemedi" … — sayılmaz, ama 7 gün boyunca
     bilinen tur olmalı).
  2. Yazma hataları boşaltmaların %0,1'inden az (lider pod: `data.eval_state.this_pod.write_failures` / `flushes`;
     Grafana "Durum yazma hatası (24 sa)").
  3. "Sürdürülemeyecek zincir" yalnız silinmiş izlemelerde; "bastırma penceresi tohumu" turların %1'inden azında kararı
     değiştirir.
  4. En az bir GERÇEK liderlik değişimi görüldü ve yeni liderin "devralınan" sayılarından biri sıfırdan büyük.

  Nerede görülür: Küme kartının "Kalıcı değerlendirme durumu" bölümü (son tur), Grafana "Doğrulama uyuşmazlığı (tür)"
  zaman serisi (7 günlük aralıkla — geçmiş turlar) ve liderin günlüğündeki `Kalıcı değerlendirme doğrulaması` WARN'ları
  (hiç olmamalı).
- **Geri alma:** tablolar kalır, eski kod kullanmaz (dış anahtar / tetikleyici yok). Tablolar küçüktür (izleme × alarm
  türü); kaydedici kendi budar (son durum 7 gün — duraklatılan / silinen izlemenin DOWN satırı bellek onu budadığı anda;
  kurtarma satırı 7 gün: sıfır olanlar ve önceki kuşaklarınkiler; önceki kuşağın tür satırları 7 gün; zincir 1 saat).

### Kalıcı değerlendirme durumunu devirde okuma (çok pod Sürüm 3-2)

Ayar: Ayarlar → Genel → İzleme Alarmları → **"Devirde kalıcı değerlendirme durumunu yükle (çok pod)"**
(`site.monitor.eval-state.read-enabled`) — yalnız GLOBAL admin, canlı (~10 sn içinde tüm pod'lar), varsayılan **kapalı**,
kalıcı varsayılan env ile `EVAL_STATE_READ_ENABLED`. **Kapalıyken her şey 20.168.1 ile birebir aynıdır** (alarm kararları,
bildirimler, kaydedicinin veritabanı ifadeleri, kapanış sırası ve süresi, teyit listesi, günlük satırları); Sistem Sağlığı
yalnız "Kapalı" der.

- **Ne yapar:** tarama liderliği başka pod'a geçince yeni lider, öncekinin Sürüm 3-1'den beri tablolara aynaladığı alarm
  değerlendirme durumunu yükler:
  - **Tam (temiz devir — zarif kapanış: rollout, `kubectl delete pod`, drain):** kurtarma sayaçları (ardışık sağlıklı
    sonuç sayısı), DOWN kardeş izlemeler, toplu kesinti bastırması, tür turları (yeniden başlatmadan sonraki elle kapanış
    korumasının rahatlaması) ve bastırma penceresi (her tür kendi pencere süresiyle — doğrulamanın "bastırma penceresi
    tohumu" kuralının aynısı). Eski lider kirayı bırakmadan hemen önce (en çok 1 sn: süren değerlendirmeler ve teyit /
    kurtarma zincirlerinin yeniden kontrolleri ≤ 300 ms durulur, sonra ≤ 700 ms boşaltma) bekleyen her yazımı yapar ve bir
    **devir işareti** bırakır. İşaret yazıldıktan sonra o pod kira bırakılana dek tabloya hiçbir şey yazmaz (işareti
    silemez).
  - **Yalnız gözlemler (çökme, `OOMKilled`, SIGKILL, node kaybı, kira süresi doldu):** yalnız DOWN kardeşler ve bastırma
    penceresi — sayaçlar ve bastırma çökmeden önceki son saniyelerde bayatlamış olabilir (erken kapanış riski), taşınmaz.
  - **Yüklenmedi:** diğer her durumda bugünkü gibi sıfırdan (yeniden başlatma semantiği).

  Süren teyit zincirleri her durumda yeniden başlar. Takipçi pod'lar Sayfa izlemesi ayrıntısındaki "Teyit denemesi X/N"
  listesini tablodan gösterir (`monitor_confirmations`; ayar kapalıyken takipçide boş — bugünkü gibi). Kazanç: dağıtımda
  alarm sayaçları kaybolmaz (3 ardışık sağlıklı sonuç isteyen bir alarmın 2'si eski liderde sayıldıysa yeni liderin ilk
  sağlıklı sonucu kapatır), paylaşılan alarm DOWN kardeşi varken erken kapanmaz, toplu kesinti bastırması devirde gidip
  gelmez.
- **Açma ölçütü:** yukarıdaki "3-2'ye geçiş ölçütü" — iki prod pod'unda ≥ 7 gün: Küme kartı doğrulamasında kurtarma,
  kardeş, bastırma, ilk tur ve teyit zinciri uyuşmazlığı 0 (bilinmeyen turlar hariç), yazma hatası < %0,1, "sürdürülemeyecek
  zincir" 0 (silinmiş izlemeler hariç), "bastırma penceresi tohumu" karar farkı < %1, en az bir gerçek liderlik değişiminde
  devralınan sayılar > 0. Kip `verify` kalmalı (kip `off` iken ayar etkisizdir — kart "Kayıt kipi kapalı" der).
- **Açmak:** önce staging, sonra prod; ilk prod dağıtımında aynı kontroller. Sürüm yükseltmesiyle AYNI adımda açmayın.
  **Ayarı ancak TÜM pod'lar 3-2 (ya da üstü) sürümünü çalıştırırken açın** (R-6): 20.168.x bir takipçi, devir aralığında
  gelen bir "Şimdi kontrol et" sonucunu kendi boş belleğinde değerlendirir — DOWN sonucunun sayaç sıfırlaması yeni lidere
  ulaşmaz, yükleyici bunu göremez. `kubectl get pods -n "$NS" -l app.kubernetes.io/instance="$REL" -o
  jsonpath='{range .items[*]}{.metadata.name}{"\t"}{.spec.containers[0].image}{"\n"}{end}'` hepsinde aynı imajı göstermeli.
  1. Ayarı açın. Lider pod yanıtlarken (Küme kartı "Lider mi: Evet"; sayfayı yenileyin) "Yanıtlayan pod" bölümünde
     **"Devir hazırlığı: Hazır — tam devir mümkün"** (birkaç saniye "Hazır değil: eşitleniyor" olabilir; takipçide
     "Hazır değil: bu pod tarama lideri değil — devri yalnız lider yapar" normaldir). Diğer "Hazır değil" nedenleri: pod
     kapanıyor; durum tabloları henüz yok; devir işareti sütunları yok (ilk açılış ya da şema yaması başarısız — sonraki
     açılışta yeniden denenir; `SchemaPatch` günlüğüne bakın); yazma kuşağı başka pod'da (çit); kuşak yok.
  2. `kubectl rollout restart deploy/<ad>` (ya da lider pod'u silin). Yeni lider yanıtlarken Küme kartı →
     **"Devirde yüklenen durum: Tam (temiz devir)"**, "Önceki lider: <eski lider> · … önce yazılmıştı" (yüklenen durumun
     yaşı), sayılar ("N kurtarma sayacı · N DOWN kardeş · …") "Değerlendirme kaydı" → devralınan satırlarıyla uyumlu;
     sonraki doğrulama turu "eşitleniyor", ondan sonraki "bellek ve tablolar uyuşuyor". Kart **"Güncel değil"** (gri)
     derse kümenin son yükleme raporu şimdiki liderden başka bir pod'un raporudur: yeni lider bir yükleme yayımlamadı
     (liderliği aldığı anda ayar ya da kayıt kipi kapalıydı, ya da eski sürüm lider) — kendi başına hata değildir; lider pod
     yanıtlarken "Bu pod" etiketli satıra bakın.
  3. Günlük (tüm pod'lar):
     ```bash
     kubectl logs $L | grep -E "devirde yüklen|devirde okunamadı|Devir öncesi kalıcı durum"
     ```
     Eski liderde `Devir öncesi kalıcı durum boşaltıldı ve işaretlendi (kuşak N, … işlem, … ms)`, yeni liderde
     `Kalıcı değerlendirme durumu devirde yüklendi (tam) — kuşak N (<pod>), … sn önce yazıldı: …`.
  4. Duman testi (Docker, yerel / CI): `SMOKE_EVAL_READ=1 SMOKE_IMAGE=<imaj> bash scripts/multipod-smoke.sh` — SIGTERM
     devirlerinde "full", ardından SIGKILL'de "observations" ister.
- **İzlenecekler:** her dağıtımdan sonra kart "Tam". "Yalnız gözlemler" (neden "Temiz devir yok (çökme ya da kira süresi
  doldu)", "Arada kaydetmeyen bir lider vardı") bir çökmeden / zorla öldürmeden sonra normaldir; "Yükleme anında
  değerlendirilmemiş elle kontrol sonucu vardı" = devir aralığında biri "Şimdi kontrol et"e bastı (ya da eski lider gelen
  kutusunu boşaltamadı) — sayaçlar bilerek taşınmadı (R-8), hata değil. Eski bir temiz devir pratikte "Yalnız gözlemler /
  devir 5 dakikadan eski" değil, "Yüklenmedi: önceki liderin son tam yazımı 5 dakikadan eski" görünür (devir işareti son
  tam yazımla aynı anı taşır).
  Gri (beklenen) "Yüklenmedi" nedenleri: okuma ayarı kapalı, kayıt kipi kapalı, bu pod'da kaydedici yok, pod kapanıyor,
  durum tabloları / devir işareti sütunları henüz yok (ilk açılış), önceki kuşak yok (ilk lider), son kayıtlı kuşak bu
  pod'undu, önceki lider tam durum işareti yazmadı (eski sürüm ya da ayar kapalıydı), yükleme sırasında liderlik değişti.
  **Turuncu** (kartı uyarıya çeker, incelenmeli): durum okunamadı (veritabanı ya da satır eşleme hatası — yükleme anında
  biter, değerlendirmeler 20 sn beklemez; günlükte yalnız istisna sınıfları), yükleme sınırını aşıyor, yükleme 20 saniyede bitmedi,
  süren değerlendirme bitmedi, yükleme bitmeden değerlendirme yapıldı, önceki liderin kaydı eksikti, önceki liderin son tam
  yazımı 5 dakikadan eski, pod saatleri arasındaki fark 30 saniyeden büyük, ayar yükleme sırasında kapatıldı — günlükte WARN
  `Kalıcı değerlendirme durumu devirde yüklenmedi (<neden>) — yeniden başlatma semantiği (bugünkü davranış)`. Hepsinde
  karar güvenli tarafta kalır (bugünkü davranış). Doğrulama uyuşmazlığı > 0 → ayarı kapatın, sonra inceleyin.
- **Devir işaretlenemedi:** eski liderde INFO `Devir öncesi kalıcı durum işaretlenemedi (<sonuç>) — halef yalnız gözlemleri
  ya da hiçbir durumu yüklemez` (Küme kartında "son devir boşaltması: …", yalnız ölen pod yanıt verirken görünür):
  `budget_exceeded` (veritabanı 1 sn'de yetişemedi), `not_quiescent` (süren değerlendirme ya da bir teyit / kurtarma
  zincirinin yeniden kontrolü 300 ms'de bitmedi — zincir sürerken devir bilerek gözlemlere düşer; devir başladıktan sonra
  başlayan zincir adımı belleğe dokunmadan çıkar, yeni lider zinciri yeniden başlatır), `incomplete` (kuşak henüz
  eşitlenmemişti — pod birkaç saniyeden kısa lider kaldı ya da bekleyen işlem sınırı aşıldı; süren zincir kayıtları
  sayılmaz),
  `fenced` / `no_generation` (yazma kuşağı başka pod'daydı), `flush_failed`. Kira yine en çok 1 sn gecikmeyle bırakılır.
- **Elle kontrol ve devir aralığı:** ayar AÇIKKEN lider olmayan her pod (takipçi ve kapanmakta olan lider) "Şimdi kontrol
  et" sonucunu HER ZAMAN gelen kutusuna (`monitor_eval_inbox`) yazar — boşaltıcı ilanı aranmaz, lidersiz devir aralığında
  da sonuç boş takipçi belleğinde değerlendirilmez. Yeni lider, yükleme sürerken kutuyu boşaltmaz (ilanı yine yazar):
  yükleyici kutuda satır görürse sayaç taşımaz (yalnız gözlemler, `pending_manual_results`), satırlar yüklemeden hemen
  sonraki boşaltma turunda değerlendirilir. Ayar kapalıyken 20.168.1 ile aynı (ilan yoksa yerel değerlendirme). **Hiç lider
  yoksa 10 dakikadan uzun** (R-7) iletilen sonuçlar değerlendirilmeden silinir — elle kontrol yalnız alarm kapatabildiğinden
  en kötü ihtimalle o "Şimdi kontrol et" alarmı kapatmaz, yeni liderin bir sonraki zamanlanmış turu kapatır.
- **Kalan riskler (kabul edildi):** R-1 işaretle kira bırakılması arasındaki milisaniyelerde olan değişiklik taşınmaz;
  R-2 gözlemler son kaydedilmemiş saniyedeki DOWN'u kaçırabilir (= bugün); R-3 sessiz ara lider (temiz devirle halefin
  liderliği arasında hiç kuşak kaydetmeden lider olan pod — yazıcı geri çekilmiş, CAS düşmüş, 20.168.x, kip kapalı): hiç
  vade anahtarı sahiplenmediyse, yalnız halefin ilk taramalarının hemen yeniden sahiplendiği anahtarları sahiplendiyse ya da
  sahiplenmeleri veritabanı kesintisinde düştüyse iz bırakmaz → halef TAM yükler (bileşik arıza); R-4 tek pod'un yeniden
  başlaması durumu ancak yeni yazıcı ilk kiradan sonra 20 sn içinde koşarsa taşır; R-5 pencere tohumu şişmesi (elle `M`
  satırları, yeniden kontrol UP satırları, ≤ 120 sn yenileme gecikmesi); R-6 ayarı yalnız tüm pod'lar 3-2'deyken açın
  (yukarıda); R-7 10 dakikadan uzun lidersizlikte iletilen sonuçlar yaşlanıp silinir; R-8 devir aralığındaki bir "Şimdi
  kontrol et" o devri gözlemlere düşürür; R-9 takipçinin teyit listesi aynı liderde kuşak değişince (kayıt kipi kapalı →
  açık, harita taşması, çit iyileşmesi) süren bir zinciri bitene dek (≈ 1–2 dk) göstermez — liderin kendi listesi tamdır;
  20 dakikadır yazılmamış zincir satırı hayalettir, listelenmez.
- **Kapatmak:** ayarı kapatın (≤ 10 sn, anında güvenli): sonraki devir bugünkü gibi sıfırdan başlar; o an yüklenmiş durum
  sıradan bellektir, sıfırlanmaz; takipçinin teyit listesi belleğe döner (boş); nabızlar 3-1 ifadelerine döner. Acil
  veritabanı yükü: kip `off` (ayar o zaman etkisizdir). Geri alma (20.168.x): ayar anahtarı yok sayılır, üç sütun ve
  `eval-state-load` gözlem satırı kalır, kullanılmaz; kapanış 1 sn kısalır.
- **Teşhis SQL:**
  ```sql
  SELECT gen AS kusak, writer AS yazan, to_timestamp(updated_ms / 1000.0) AS son_nabiz, state_gen AS isaret_kusagi,
         to_timestamp(flushed_ms / 1000.0) AS kalici_an, to_timestamp(handover_ms / 1000.0) AS devir,
         handover_ms = updated_ms AS temiz_devir
    FROM monitor_eval_type_state WHERE alert_type = '*';
  SELECT instance_id, to_timestamp(observed_ms / 1000.0), payload FROM cluster_observations WHERE name = 'eval-state-load';
  ```
  `isaret_kusagi = kusak` ve taze `kalici_an` = lider tam kayıt yapıyor (ayar açık); `temiz_devir` true = son lider temiz
  devretti (halef tam katmanı yükleyebilir); `kalici_an` birkaç saniyeden uzun boş = kuşak eksik (düşen işlem / kanca
  hatası — Küme kartında bekleyen / düşen / kanca hatası satırları). `eval-state-load` = kümenin son yükleme raporu (`outcome`
  full | observations | none, `reason`, `from_generation`, sayılar) — `GET /api/admin/system` → `data.eval_state.load` ve
  `data.eval_state.this_pod.last_load` / `handover_ready` / `last_handover`.

### Dağıtık kontroller (çok pod Sürüm 3-3)

Ayarlar: Ayarlar → Genel → Zamanlayıcı → **"Dağıtık izleme kontrolleri (çok pod)"** (`site.monitor.checks.distributed.enabled`,
ana anahtar) ve **"Dağıtık kontrol türleri (virgülle)"** (`site.monitor.checks.distributed.types`) — ikisi de yalnız GLOBAL
admin, canlı (~10 sn içinde tüm pod'lar). Ana anahtar varsayılan **kapalı** (kalıcı varsayılan env ile
`DISTRIBUTED_CHECKS_ENABLED`; tür listesinin varsayılanı sekiz türün hepsi, env `DISTRIBUTED_CHECKS_TYPES`). **Kapalıyken her
şey 20.169.0 ile birebir aynıdır** (alarm kararları, bildirimler, SQL ifadeleri, iş parçacıkları, günlük satırları, kapanış);
fark yalnız açılışta şema yamasıyla kurulan iki boş tablo (`monitor_check_jobs`, `monitor_check_workers`), iki ayar
anahtarı, Küme kartında "Dağıtık kontroller: Kapalı" ve kendi kendini izlemede "Dağıtık kontrol kuyruğu: Uygulanmaz".

- **Ne yapar:** bugün dokuz izleme türünün bütün kontrollerini tarama lideri koşar; ek pod izleme kapasitesi getirmez. Anahtar
  açıkken sekiz türün — port, ping, HTTP, içerik (keyword), sayfa (tek sayfa), sayfa hızı, DNS, senaryo (k6) —
  **zamanlanmış** kontrolleri pod'lara dağıtılır:
  - Lider "neyin vadesi geldi"yi bugünkü gibi belirler (aynı küme vadesi `monitor_check_schedule`, aynı kapılar) ve kontrolü
    kendisi koşturmak yerine `monitor_check_jobs` kuyruğuna bir **kontrol işi** yazar (5 sn'de bir).
  - Her pod'un **işçisi** (varsayılan 16 yuva; lider, başka canlı işçi varken yuvalarının yarısıyla — 5 sn'den uzun bekleyen
    işi tam güçle alır) işi alır, bugünkü kontrolü koşar ve geçmiş satırını yazar, sonucu kuyruğa koyar.
  - Sonucu **yine lider değerlendirir** (2 sn'de bir, bugünkü kurallarla): alarm kararları, teyit ve kurtarma yeniden
    kontrolleri, toplu kesinti bastırması ve bildirimler tek pod'da kalır. Bir işçinin gördüğü DOWN'u lider kendi ağ
    konumundan teyit eder.
  - Liderde kalanlar: envanter erişilebilirlik turu (saatlik), derin sayfa taraması (günlük), HTTP / içerik SSL ve alan adı
    bitiş turları, alan adı kayıt izlemesi ve 16:00 kritik alan adı kontrolü, "Şimdi kontrol et" sonuçlarının
    değerlendirmesi, yetim alarm temizliği, DNS değişikliklerinin yeniden kuyruğa alınması.
  - Kontrol sıklığı DEĞİŞMEZ: bir izleme türünün klasik tıkından sık kontrol edilmez (60 sn aralıklı bir DNS izlemesi yine
    300 sn'de bir). Bir tür ancak başka en az bir canlı işçi o türü alabiliyorken ve gönderim ile sonuç boşaltma sağlıklıyken
    dağıtılır; değilse kendiliğinden bugünkü klasik taramaya döner (tek pod, eski sürüm takipçiler, işçiler kapalı, kuyruk
    yazılamıyor, lider sonuçları alamıyor). İki kip aynı vade anahtarını kullanır: geçişte bir dönem iki kez kontrol edilmez.
  - "Şimdi kontrol et" değişmez (isteği alan pod kontrol eder, değerlendirme lidere iletilir).
- **Açmadan önce (ön koşullar):**
  1. **Her pod 3-3 sürümünde** — rollout bitti, eski ReplicaSet'in pod'u kalmadı: `kubectl get pods -n "$NS" -l
     app.kubernetes.io/instance="$REL" -o jsonpath='{range .items[*]}{.metadata.name}{"\t"}{.spec.containers[0].image}{"\n"}{end}'`
     hepsinde aynı imaj. Güvenlik için şart değil (eski bir pod işçi olmaz, eski bir lider hiç iş göndermez — kontroller
     bugünkü gibi liderde kalır), kapasite için şart. Anahtarı sürüm yükseltmesiyle AYNI adımda açmayın.
  2. **P1 çıkış eşitliği her node'da** ([Ön koşullar](#ön-koşullar--1--n-geçişinden-önce)): bir kontrolü artık herhangi bir
     pod koşar, teyidini lider yapar — node'a bağlı bir izin listesi "işçi DOWN, lider UP" (alarm hiç teyit edilmez) ya da
     toplu "kesinti" üretir. `scripts/multipod-egress-check.sh`'i dağıtacağınız türlerin hedefleriyle koşun: `TARGETS` /
     `TLS_TARGETS`'a port izlemelerinin `host:port`'larından ve HTTP / içerik / sayfa izlemelerinin `host:443`'lerinden
     birkaç doğrudan (vekilsiz) hedef ekleyin. Betik ICMP'yi ve k6'yı denetlemez — onları pod'lar kendisi denetler (3, 4).
  3. **ICMP (ping için):** ping izlemesi non-root ICMP ister (Helm `podSecurityContext.sysctls` → `net.ipv4.ping_group_range`).
     İşçi ping'i ancak 127.0.0.1'e başarılı bir ICMP yoklamasından sonra ilan eder (işçi başlarken + 4 dk'da bir); ICMP'si
     olmayan pod ping işi ALMAZ (Küme kartı → İşçiler → "Yetenekler"de ping yok). Denetim her pod'da: `kubectl exec -n "$NS"
     <pod> -- ping -c 1 -W 2 127.0.0.1`; firewall'un ICMP'ye izin vermesi gereken bir hedef varsa aynı komutu o hedefe her
     node'daki bir pod'dan koşun.
  4. **k6 (senaryo için):** imajda (`/usr/bin/k6`). İşçi senaryo işini yalnız k6 kullanılabilirken ve boş k6 izni varken alır.
     Liderde k6 yoksa senaryo izlemeleri hiç koşmaz (bugünkü gibi — yeniden kontroller liderde).
  5. **3-1 doğrulaması iki pod'da temiz** (Küme kartı → "Kalıcı değerlendirme durumu: bellek ve tablolar uyuşuyor"). 3-2'nin
     "devirde okuma" ayarı şart değildir; iki ayar birbirinden bağımsızdır, hangisi önce hazırsa o açılır.
  6. **Önce staging, duman testiyle:** `SMOKE_IMAGE=<imaj> SMOKE_DISTRIBUTED=1 bash scripts/multipod-smoke.sh` (Docker, iki
     pod, tüm türler açık): iki pod'un işçisi canlı ve takipçi iş tamamlıyor; takipçiye SIGKILL → sahiplendiği işler ≤ 180 sn
     (`SMOKE_DIST_RERUN_MAX_S`) içinde başka pod'a geçer; her SIGTERM devrinden önce biten sonuçlar yeni liderin ilk
     turlarında boşaltılır (≤ `SMOKE_DIST_DRAIN_MAX_S` 120 sn); sonda anahtar kapatılır → 12 sn sonra yeni iş yok, klasik
     satırlar sürer; dedektörün bölüm 9'u bu koşuda her durumda sayılır.
- **Tür tür açın** (her adım ayrı, geçme ölçütü birkaç gün — en az 3 gün — tutunca bir sonraki):

  | Adım | Tür listesi (`site.monitor.checks.distributed.types`) |
  |---|---|
  | 1 | `port,ping` |
  | 2 | `port,ping,http,keyword` |
  | 3 | `port,ping,http,keyword,page,pagespeed` |
  | 4 | `port,ping,http,keyword,page,pagespeed,dns` |
  | 5 | `port,ping,http,keyword,page,pagespeed,dns,scripted` (= varsayılan) |

  1. **Önce tür listesini** yazın ve kaydedin, **sonra** ana anahtarı açın (ilk adımda; ikisi aynı kayıtta da olur). Dikkat:
     liste **boş bırakılırsa varsayılana — sekiz türün hepsine — döner**; "hiçbir tür" için ana anahtarı kapatın. Bilinmeyen
     bir ad kaydı reddeder (alanın altında hata).
  2. Yaklaşık bir dakika içinde (ayar yenilemesi ≤ 10 sn, işçilerin ilk nabzı ve işçi kaydının okunması) Küme kartında — lider
     pod yanıtlarken ("Lider mi: Evet"; takipçi yanıt verirse türler "bilinmiyor" görünür, sayfayı yenileyin) —
     **Dağıtık kontroller: Açık** ve listedeki türler **dağıtık**. Günlükte (tüm pod'lar) `Dağıtık kontroller açık görüldü —
     N başlatıcı çalıştırılıyor`, liderde her tür için `Dağıtık kontroller: <tür> artık dağıtık (canlı işçi: N)`.
  3. Sonraki adımda yalnız listeyi genişletin (ana anahtar açık kalır).
- **Her adımdan sonra izleyin:**
  - **Küme kartı → Dağıtık kontroller** (Sistem Sağlığı → Zamanlayıcı ve yürütücüler; "Küme" etiketli): ana anahtar, tür
    kipleri, kuyruk kutucukları (bekleyen iş, en eski bekleyen, değerlendirmeyi bekleyen, en eski sonuç — 30 sn üstü
    turuncu ve kartı uyarıya çeker), şu an koşan iş ve "kirası doldu" satırları, işçiler (pod, yetenekler, yuva, tamamlanan /
    geç, sahiplenme p95, son nabız) ve **yetenek uyuşmazlığı** uyarısı. "Yanıtlayan pod" → **Dağıtık kontrol işçisi**: yuva /
    meşgul, tamamlanan / geç / zaman aşımı / başarısız, sahiplenme p95, veritabanına yazılamayan denemeler, "veritabanı saati
    okunamıyor" uyarısı; liderde gönderim / değerlendirme sayaçları ve sonuç boşaltıcısı. Bölümün durum rozeti hiç yeşil
    olmaz (açık = bilgi, kapalı / bilinmeyen = gri); yeşil yalnız canlı bir işçinin nabız rozetidir.
  - **Grafana (pano revizyonu 7)** → "SiteMonitor sağlığı" bölümünün sonu: Bekleyen kontrol işi, En eski bekleyen iş, En eski
    değerlendirilmeyen sonuç (30 sn turuncu / 120 sn kırmızı), Kontrol yuvası doluluğu, Sahiplenme gecikmesi p95, Kayıp
    kontrol işi (24 sa) ve "Kontrol kuyruğu (tür ve durum)", "Kontrol gecikmesi", "Kontrol işçileri (pod başına, 5 dk)"
    grafikleri. Anahtar kapalıyken hepsi "veri yok" der (0 değil). Yük yayılıyorsa "Kontrol işçileri"nde her pod'un tamamlanan
    işi artar.
  - **Kendi kendini izleme → Dağıtık kontrol kuyruğu:** en eski bekleyen iş ya da değerlendirilmeyen sonuç 2 dk'yı aşarsa ya
    da kirası dolmuş sahiplenme varsa (art arda `confirm-checks` turunda) uyarı; anahtar kapalıyken "Uygulanmaz". Hep
    "Sağlıklı" kalmalı.
  - **Günlükler — TÜM pod'lar:**
    ```bash
    L="-n $NS -l app.kubernetes.io/instance=$REL --prefix --tail=-1"
    kubectl logs $L | grep "Dağıtık kontroller:" | tail -20     # tür kipi geçişleri (lider; nedeniyle)
    kubectl logs $L | grep -cE "Kontrol işleri (art arda [0-9]+ kez )?gönderilemedi|Kontrol işi [0-9]+ kez sahiplenildi"   # 0 olmalı
    kubectl logs $L | grep -E "Dağıtık kontrol (sonuç|işçi|işleri|işi|saati|kuyruğu)" | tail -20   # işçi / boşaltıcı / saat / şema uyarıları
    ```
  - **Çift iş dedektörü** (günde bir): `PGHOST=… PGDATABASE=… PGUSER=… PGPASSWORD=… bash scripts/multipod-smoke.sh dup-check`
    → **bölüm 9** (`monitor_check_jobs` yoksa atlanır): (a) izleme başına birden çok açık iş; (b) sağlıklı bir izlemenin, son
    60 dk'da (`dist_minutes`) izleme aralığının yarısından (`period_frac` 0.5) yakın iki zamanlanmış satırı — yalnız ana
    anahtar AÇIKKEN sayılır (`period_strict=auto`; "Şimdi kontrol et", yavaş yanıt teyitleri ve ölen işçinin işinin yeniden
    koşması tek tük yanlış pozitif verebilir — oran önemli, satırları tek tek inceleyin); (c) anahtar açıkken 5 dk'dan
    (`done_stale_s` 300) eski değerlendirilmemiş sonuç (STUCK).
- **Geçme ölçütü (her adım, en az 3 gün):** bölüm 9 (a) ve (b) boş, (c) STUCK = 0; sahiplenme gecikmesi p95 < 10 sn; en eski
  değerlendirilmemiş sonuç < 10 sn; kayıp iş (`lost`) işlerin %0,1'inden az; "Dağıtık kontrol kuyruğu" hep Sağlıklı; alarm
  gürültüsü görünümünde yeni bir alarm sınıfı farkı yok. Biri tutmazsa son eklenen türü listeden çıkarın, sonra inceleyin.
- **Kapatmak (anında güvenli):** ana anahtarı kapatın (≤ 10 sn tüm pod'larda) ya da bir türü listeden çıkarın — o tür bir
  sonraki klasik tıkta (≤ 30 sn; sayfa / sayfa hızı / senaryo ≤ 60 sn; DNS ≤ 300 sn) lidere döner, yeni iş gönderilmez,
  işçiler koşmakta olan işleri bitirir. Listeden çıkarılan türün kuyruktaki işleri biter ve değerlendirilir. Ana anahtar
  kapalıyken kuyruktaki değerlendirilmemiş sonuçlar bırakılır: anahtar yeniden açılınca **açılıştan ÖNCE gönderilmiş işlerin
  sonuçları uygulanmadan atılır** (eski bir sonuç yeni bir klasik sonucun önüne geçmez); 10 dk'dan eski sonuçlar zaten
  değerlendirilmeden düşer, 20 dk'dan eskileri biçme siler. Anahtar açıkken pod'ları yeniden başlatmak (rollout) kuyruğu korur.
- **Bir pod'da kontrol koşmasın:** o pod'a env `CHECK_WORKER_ENABLED=false` (Helm `config.extraEnv`, açılışta okunur) — pod iş
  almaz, nabız yazmaz (Küme kartının işçi listesinde görünmez, "Yanıtlayan pod" satırı "bu pod kontrol koşmuyor" der); lider
  olursa yine gönderir ve değerlendirir. Yuva sayısı `CHECK_WORKER_SLOTS` (16, 1–64, açılışta okunur).
- **Sorun giderme:**
  - **Kuyruk büyüyor / en eski bekleyen iş 30 sn'yi aşıyor:** işçiler yetişemiyor. Küme kartında işçiler canlı mı, yuvalar
    dolu mu (Grafana "Kontrol yuvası doluluğu"), sahiplenme p95 ne? Bir pod istediği kadar iş bulduğu turdan sonra yuvası boşalır
    boşalmaz (en çok 50 ms arayla) yeni iş alır; liderde yuvaların yarısı — aynı ana denk gelen dönemlerde (yeniden başlatma,
    devir sonrası) birkaç saniyelik kuyruk olağandır. Kalıcıysa: pod ekleyin, `CHECK_WORKER_SLOTS`'u artırın (yeniden başlatma) ya da son
    eklenen türü listeden çıkarın. Doymuş kümede bir izlemenin dönemleri tek açık işe birleşir (izleme daha seyrek kontrol
    edilir), kuyruk sınırsız büyümez. İşçide `Dağıtık kontrol sonuçları yazılamıyor — birikim dolu` = tamamlamalar veritabanına
    yazılamıyor (bağlantı havuzu / DB); yazılana dek o pod yeni iş almaz.
  - **Sonuçlar değerlendirilmeyi bekliyor (en eski sonuç büyüyor):** lider boşaltmıyor. Lider pod yanıtlarken "Yanıtlayan pod"
    → sonuç boşaltıcısı: "son alma" ilerliyor mu, alma / uygulama hatası var mı? Günlükte `Dağıtık kontrol sonuç boşaltıcısı
    çalışamıyor — eksik bileşen: …`. Devirden hemen sonra (3-2 yüklemesi sürerken, ≤ 20 sn) beklemek normaldir. Boşaltıcı
    30 sn'den uzun alamazsa türler kendiliğinden klasiğe döner (`… artık klasik (sonuçlar boşaltılamıyor)`); 10 dk'dan eski
    sonuçlar değerlendirilmeden atılır, 20 dk'dan eskileri biçmede silinir (WARN `Dağıtık kontrol sonuçları
    değerlendirilmeden silindi …`).
  - **Bir tür klasiğe dönüp duruyor:** liderde `Dağıtık kontroller: <tür> artık klasik (<neden>)`: `canlı işçi: 0` — o türü
    alabilen başka canlı işçi yok (yetenek eksik, işçi kapalı, nabız 30 sn'den eski; son görülmeden 60 sn sonra döner);
    `canlı işçi: bilinmiyor` — işçi tablosu okunamadı (hemen döner); `ayar kapalı ya da bu pod lider değil`; `gönderim düşüyor`
    ve `sonuç boşaltıcısı yok` / `sonuçlar boşaltılamıyor` (aşağıda / yukarıda). Kısa süreli dönüş zararsızdır — aynı vade
    anahtarı, dönem iki kez kontrol edilmez.
  - **Gönderim düşüyor:** liderde `Kontrol işleri gönderilemedi (<tür>) — vadesi gelen izlemeler sonraki tıkta yeniden
    sunulur` (vadesi harcanan izlemeler ≤ 10 dk bekletilip yeniden sunulur, dönem kaybolmaz); art arda 2 kez → `Kontrol işleri
    art arda 2 kez gönderilemedi (<tür>) — tür 60 sn klasik taramaya döner …` (Küme kartı "Yanıtlayan pod" → gönderim
    bekletmesi). Neden çoğunlukla veritabanı ya da tablo: `SELECT to_regclass('monitor_check_jobs'),
    to_regclass('monitor_check_workers'), to_regclass('ux_mcj_open');` — boşsa açılış günlüğünde `Dağıtık kontrol kuyruğu
    şeması uygulanamadı` / `… kurulamadı` (sonraki açılışta yeniden denenir). `ux_mcj_open` yoksa (PostgreSQL) gönderim yine
    çalışır, tekliği ifadenin kendisi korur.
  - **Ping ilan edilmiyor ("ping yok" çipi):** pod ICMP yoklamasından geçemedi (`kubectl exec … -- ping -c 1 -W 2 127.0.0.1`)
    ya da son 5 dk'da bir ping kontrolü "uygulanamaz" (ICMP yok) döndü; yoklamanın "yok"u bir sonraki başarılı yoklamaya (4 dk)
    dek sürer — tek bir "uygulanamaz" sonucu ping'i en çok ~9 dk gizleyebilir. O pod ping almaz, işi öteki pod'lar (ya da
    klasik taramada lider) koşar. **Yetenek uyuşmazlığı** uyarısı: o pod lider olursa ping (ya da k6 yoksa senaryo) yeniden
    kontrolleri ölçülemez — pod'u düzeltin ya da türü listeden çıkarın.
  - **Senaryo (k6):** işçi senaryo işini yalnız boş k6 izniyle alır; aynı pod'daki bir yeniden kontrol ya da "Şimdi kontrol
    et" izni araya girip alırsa iş klasikteki gibi bekler; bekleme + koşum işçi zaman aşımını (kira − 10 sn) aşarsa iş
    `worker_timeout` ile biter, geçmiş satırı yazılmaz.
  - **Bir işçi pod'u öldü / takıldı:** sahiplendiği işler kiraları dolunca (port, ping, HTTP, içerik, DNS 150 sn; senaryo
    210 sn; sayfa / sayfa hızı `max-check-seconds` + 30 sn, en az 150, en çok 600 sn) başka pod'da BİR kez yeniden koşar;
    ikinci kez yarıda kalan iş düşer (liderde WARN `Kontrol işi 2 kez sahiplenildi, tamamlanmadı — düşürüldü …`, `lost`) ve o
    izleme bir dönem kontrolsüz kalır. Kira süresini kaçıran bir işçinin geç sonucu atılır ("geç"); işçi zaman aşımında
    (kira − 10 sn) kesilen kontrolün sonucu klasikteki "kontrol düştü" gibi alarm kalemi üretmez.
  - **Teşhis SQL:**
    ```sql
    SELECT state, job_type, COUNT(*) AS adet, to_timestamp(MIN(created_ms) / 1000.0) AS en_eski
      FROM monitor_check_jobs GROUP BY 1, 2 ORDER BY 1, 2;
    SELECT pod, caps AS yetenekler, slots AS yuva, busy AS mesgul, completed AS tamamlanan, late AS gec,
           to_timestamp(heartbeat_ms / 1000.0) AS son_nabiz, stopping AS duruyor, version AS surum
      FROM monitor_check_workers ORDER BY heartbeat_ms DESC;
    ```
    `state`: PENDING = gönderildi, sahiplenilmedi; CLAIMED = bir işçide koşuyor; DONE = sonuç liderin değerlendirmesini
    bekliyor. Ham değer: `GET /api/admin/system` → `data.check_jobs` (`mode`, `queue`, `workers`, `this_pod`).
- **Bilinen sınırlar (kabul edildi):** işçisi ölen iş kira dolunca en az bir kez daha koşar (ölen pod sonucu yazmadıysa),
  ikinci ölümde düşer; donan (kendi zaman aşımını bile işletemeyen) bir işçinin işi başka pod'da yeniden koşarsa o dönem iki
  geçmiş satırı olur, geç sonuç atılır; bütün teyit ve kurtarma yeniden kontrolleri liderin 4 + 2 iş parçacığında koşar (ağ
  dışı toplu arızada zincir adımları sıra bekler); aynı ana denk gelen dönemlerde (yeniden başlatma, devir sonrası) birkaç
  saniyelik kuyruk olur; devirden sonra boşaltıcı birikimi bitirene dek klasik
  bir tıkı bir kez atlayabilir (DNS'te 300 sn'ye dek gecikme); bekletilen dönemler, gönderim sağlığı ve klasik damgalar lider
  belleğindedir — liderlik değişince izleme başına en çok bir dönem kaybolur ya da sonuç güvenli tarafta atılır (asla çift
  değil); aynı alarm anahtarını paylaşan iki izleme her dönem birer kez sayıldığından paylaşılan alarm klasikten erken
  kapanabilir; anahtar açılıp kapanırken bekleyen bir iş klasik kontrolle birkaç saniye arayla iki kontrol yapılmasına yol
  açabilir.
- **Sürüm geçişi / geri alma:** yalnız 3-3 lider iş gönderir ve gönderim klasik taramayla AYNI vade anahtarını harcar — sürümler
  karışıkken de bir dönem iki kez kontrol edilmez. 20.169.0 lider + 3-3 takipçiler (anahtar açık): iş gönderilmez, takipçiler
  yalnız nabız yazar ve boş kuyruğu yoklar; 3-3 lider + yalnız eski takipçiler: başka canlı işçi yok → klasik (= kapalı).
  3-3 lider ölür ya da eski bir pod kirayı alırsa kuyruktaki sonuçlar değerlendirilmez (izleme başına en çok bir değerlendirme
  kaybı); eski lider bir sonraki dönemi kontrol eder. **Geri alma (20.169.0'a): önce ana anahtarı kapatın**, sonra imajı geri
  alın; iki tablo, ayar anahtarları ve kendi kendini izlemenin `check_queue` satırı kalır, eski kod okumaz (silmeyin).

### Parçalı sertifika taraması (çok pod Sürüm 3-4)

Ayar: Ayarlar → Genel → Zamanlayıcı → **"Parçalı sertifika taraması (çok pod)"** (`site.monitor.checks.cert-chunks.enabled`)
— yalnız GLOBAL admin, canlı (~10 sn içinde tüm pod'lar), varsayılan **kapalı** (kalıcı varsayılan env ile
`CERT_CHUNKS_ENABLED`). Dağıtık kontrollerin (3-3) anahtarından ve 3-2'nin devirde okuma ayarından bağımsızdır. **Kapalıyken
her şey 20.170.0 ile birebir aynıdır** (sertifika taraması, alarm ve kesinti kararları, bildirimler, SQL ifadeleri, iş
parçacıkları, günlük satırları, kapanış); fark yalnız açılışta şema yamasıyla kurulan iki boş tablo (`cert_sweep_runs`,
`cert_sweep_chunks`), bir ayar anahtarı, Küme kartında "Parçalı sertifika taraması: Kapalı" ve — 3-3 tabloları gibi —
saklama yönetimi listesinde iki satır ile `/metrics`'te `db.table.rows|bytes{table=cert_sweep_*}` göstergeleri.

- **Ne yapar:** bugün saatlik, bayat ve tam sertifika taramasını `cert-check` kilidini kazanan TEK pod koşar: bütün alan
  adlarını kendi görev havuzunda ölçer, sonuçları kaydeder, toplu ağ kesintisi kuralını uygular ve alarmları işler. Anahtar
  açıkken:
  - Kilidi kazanan pod (tetik, kilit ve tur satırları bugünküyle aynı) turun **koordinatörü** olur: alan adlarını sertifika
    yayıncısına göre sıralayıp **20'lik parçalara** böler, bir koşu satırı ve parça satırları yazar.
  - Her 3-4 pod'un **parça işçisi** (koordinatörün kendi pod'u dahil) parçaları alır ve yalnız **ölçer** — bugünkü kontrolle,
    kendi görev havuzunda; hiçbir satır yazmaz, alarm vermez.
  - Koordinatör bütün sonuçlar gelince onları bugünkü sırayla dizer ve **bugünkü kodu tek kez** koşar: kayıt, önbellek
    boşaltma, toplu ağ kesintisi kuralı (bütün tur üzerinden), alarm işleme, tarama durumu (`scan_runs`). Alarm, kesinti ve
    bildirim kararları tek pod'da, tur bitince verilir.
  - Kaybolan parçayı (işçisi iki kez öldü, kirası dolup kimse almadı, sonucu okunamadı) ve kullanılamayan sonucu koordinatör
    kendisi ölçer — koordinatör yaşadıkça ve kilidi tuttukça her alan adı tur başına tam bir kez kaydedilir.
  - Tarama lideri, başka canlı pod varken başka pod'un koordine ettiği turun parçalarını ancak 10 sn bekledikten sonra ve
    sınırlı güçle (varsayılanda bir parça) alır — izleme taramaları ve erişilebilirlik turu için görev havuzunu korur; KENDİ
    koordine ettiği turun ve ikinci görüş parçalarını hemen, tam bütçeyle alır. Son aldığı parça 30 sn'den uzun beklemiş VE o
    turda başka hiçbir işçi 30 sn'dir parça almamış / tutmuyorsa (işi kimse yapmıyor) bir "rahatlama" bütçesine geçer; bu
    durumda bile görev havuzunda çekirdek sayısından fazla sertifika kontrolü biriktirmez. Liderde başka pod'un turunun bir
    parçası, görev havuzu çekirdeğinin yarısı kadar alan adlık alt gruplarla ölçülür; liderin kendi turunun parçaları
    bölünmeden ölçülür.
  - Tek pod'da, başka canlı pod yokken ya da turda 40'tan az alan adı varken tur bugünkü gibi klasik koşar (anahtar açık
    olsa da).
  - Değişmeyenler: elle yüklenen sertifikalar adımı, envantere ekleme kontrolü, "Şimdi kontrol et" ve envanter erişilebilirlik
    (HTTP) turu (liderde kalır).
- **Ne kazandırır (dürüstçe):** sertifika kontrollerinin ağ beklemesi ve TLS işlemci yükü pod'lara yayılır, büyük envanterde
  tur kısalır, bir İŞÇİ pod'un düşmesi turu kaybettirmez (parçası başka pod'da yeniden ölçülür), pod başına görev kuyruğu küçük
  kalır. **Koordinatörün** ölmesi turu yine kaybettirir (bugünkü gibi hiçbir sonuç kaydedilmez; bayat tarama ≈ 10 dk içinde
  telafi eder). Sonuçların kaydı koordinatörde sırayla yapılır (bugünkü gibi).
- **Açmadan önce (ön koşullar):**
  1. **Her pod 3-4 sürümünde** — rollout bitti, eski ReplicaSet'in pod'u kalmadı: `kubectl get pods -n "$NS" -l
     app.kubernetes.io/instance="$REL" -o jsonpath='{range .items[*]}{.metadata.name}{"\t"}{.spec.containers[0].image}{"\n"}{end}'`
     hepsinde aynı imaj. Güvenlik için şart değil (eski pod parça almaz, eski bir koordinatör tablolara hiç dokunmaz, iki tur
     hiçbir zaman aynı anda koşmaz), hız için şart: yalnız eski pod'larla çevrili bir 3-4 koordinatörü parçaların hepsini
     kendisi ölçer. Anahtarı sürüm yükseltmesiyle AYNI adımda açmayın.
  2. **P1 çıkış eşitliği her node'da** ([Ön koşullar](#ön-koşullar--1--n-geçişinden-önce)): anahtar açıkken HER sertifika turu
     HER pod'dan çıkar. `scripts/multipod-egress-check.sh`'in `TLS_TARGETS`'ına envanterden temsilî alan adları (`host:443`;
     vekil üzerinden kontrol edilen — `use_proxy` — kayıtlardan da) ekleyin: her TLS hedefi her node'da `TLS OK` ve AYNI
     `veren`. Çıkışı bozuk bir pod'un parçaları ağ hatasıyla döner; koordinatör o pod'un hatalarını başka pod'dan bir kez
     yeniden ölçtürür (aşağıda "Aykırı pod / ikinci görüş") — bu bir emniyettir, ön koşulun yerini tutmaz.
  3. **Önce staging, duman testiyle:** `SMOKE_IMAGE=<imaj> SMOKE_CERT_CHUNKS=1 bash scripts/multipod-smoke.sh` (Docker, iki pod,
     yerelde `openssl` gerekir): kendinden imzalı bir TLS hedefi `SMOKE_CC_DOMAINS` (60, 40–99) ağ adıyla açılır ve o kadar
     envanter satırı eklenir, anahtar açılır; 8f-1 tarama liderinde "Şimdi çalıştır" → koşu DONE / DECIDED, `workers_json`
     iki pod'u da adlar, her alan adı bir kez kaydedilir; 8f-2 öbür pod parça tutarken SIGKILL → koşu yine DONE (yeniden
     sahiplenme / devralma, ≤ `SMOKE_CC_RUN_WAIT_S` 180 sn), çift ve kayıp yok; 8f-3 koordinatöre SIGTERM → koşu ABANDONED /
     SHUTDOWN, o koşu kimliğiyle hiç kayıt yok, sonraki tur bırakılan koşunun parçalarını siler; 8f-4 anahtar kapatılınca
     sonraki tur klasik (`cert_sweep_runs`'a satır eklenmez). Dedektörün bölüm 10'u bu koşuda sayılır.
  4. 3-3 (dağıtık kontroller) şart değildir; iki anahtar birbirinden bağımsızdır, hangisi önce hazırsa o açılır. İkisini aynı
     anda açmayın — bir sorunda kaynağı ayırmak zorlaşır.
- **Açmak:** Ayarlar → Genel → Zamanlayıcı → "Parçalı sertifika taraması (çok pod)" → aç, kaydet. ~10 sn içinde her pod'un
  günlüğünde bir kez `Parçalı sertifika taraması açık görüldü — 1 başlatıcı çalıştırılıyor` ve `Parçalı sertifika taraması
  işçisi başladı (en çok 8 parça, kira 60 sn, yoklama 250 / 5000 ms)`. İlk parçalı tur, en az 40 alan adı kontrol eden bir
  sonraki sertifika turudur (çoğunlukla saat başındaki saatlik tur; bayat tarama çoğu zaman 40'tan az alan adı içerir ve
  klasik kalır) ya da Sistem Sağlığı → "Şimdi çalıştır" (tam tur; isteği alan pod koordinatördür). Koordinatörün günlüğü: `Sertifika taraması parçalı — runId=…, N alan
  adı, K parça (boyut 20)` ve tur sonunda `Parçalı tarama toplandı — runId=…, pod başına {…}, devralınan 0, ikinci görüş 0,
  S sn`; bugünkü `Certificate check started — runId=…` ve `Check complete — runId=…` satırları da koordinatörde yazılır.
- **İzleyin:**
  - **Küme kartı → Parçalı sertifika taraması** (Sistem Sağlığı → Zamanlayıcı ve yürütücüler; "Küme" etiketli): anahtar, son
    turun kipi (parçalı / klasik), açık tur (tür · koordinatör · yaş; karar aşamasında "ölçüm bitti, koordinatör sonuçları
    kaydedip karar veriyor"), ölçülen parçalar, kutucuklar (bekleyen parça, en eski bekleyen, devralınan parça, ikinci görüş),
    pod payı (parça, ölçülen / alınan alan adı, ağ hatası oranı; "aykırı" rozeti) ve son 5 parçalı tur (sonucuyla).
    "Yanıtlayan pod" → **Sertifika parça işçisi**: uçuştaki parça / alan adı, bütçe, tarama lideriyse "başka pod koordine
    ederken yalnız bekleyen parçaları sınırlı güçle alır", tamamlanan / geç / bırakılan / atılan, son alma; koordinatör sayaçları (parçalı tur, kural
    gereği klasik, klasiğe düştü, devralınan parça, yeniden ölçülen, ikinci görüş, bırakılan tur). Bölümün durum rozeti hiç
    yeşil olmaz (açık = bilgi); yeşil yalnız "karar verildi" ile biten tur satırıdır.
  - **Tarama kartı** ("Sertifika taraması"): "Tur kipi" (parçalı / klasik (tek pod) / kip bilinmiyor) ve tur sürerken "Parçalı
    tur" (`n / N parça · m / M alan adı ölçüldü`). Kartın son tur, süre ve 2 saatlik tarama alarmı bugünkü gibi bütün tur
    üzerinden.
  - **Grafana (pano revizyonu 9)** → "SiteMonitor sağlığı" bölümünün sonu (dağıtık kontrol panellerinden sonra): Bekleyen
    sertifika parçası, Parçalı tur ilerlemesi, **Son saatlik sertifika taraması** (kayıt ve karar dahil toplam süre; 2 dk
    altı yeşil, 2–5 dk sarı, üstü kırmızı), Devralınan parça (24 sa), İkinci görüş (24 sa), Geç tamamlanan parça (24 sa) ve
    "Parçalı tur parçaları (durum)", "Sertifika taraması süresi (tür, kip)", "Parça işçileri (pod başına, 1 sa)" grafikleri.
    Anahtar kapalıyken hepsi "veri yok" der (0 değil). Yük yayılıyorsa "Parça işçileri"nde her pod'un tamamlanan parçası artar.
    Ölçüler (yalnız `/metrics/sitemonitor`): `sitemonitor_cert_sweep_chunks{state}`,
    `sitemonitor_cert_sweep_last_run_seconds{kind,mode}`, `sitemonitor_cert_sweep_worker_chunks{outcome}`.
  - **Kendi kendini izleme → Sertifika taraması:** yeni kontrol YOK. Anahtar açıkken mevcut kontrolün ayrıntısına "Parçalı
    tarama açık: açık tur N sn'dir sürüyor, en eski bekleyen parça M sn; son 24 saatte terk edilen tur: K." eklenir. Takılan
    ya da ölen bir parçalı tur hiçbir şey kaydetmez; sertifika verisinin tazeliği (4 sa) ve tarama kartının 2 saatlik alarmı
    bugünkü gibi uyarır.
  - **Günlükler — TÜM pod'lar:**
    ```bash
    L="-n $NS -l app.kubernetes.io/instance=$REL --prefix --tail=-1"
    kubectl logs $L | grep -E "Sertifika taraması parçalı|Parçalı tarama toplandı" | tail -20   # tur başı / sonu (koordinatör), pod başına alan adı
    kubectl logs $L | grep -cE "Parçalı tarama (başlatılamadı|iç hatası|deposu [0-9]+ sn okunamadı|[0-9]+ sn ilerlemesiz)|hiçbir parça sahiplenilmedi"   # 0 olmalı
    kubectl logs $L | grep -E "İkinci görüş|pod'unun parçalarında ağ hatası oranı" | tail -20   # aykırı pod (çıkış eşliği)
    kubectl logs $L | grep -E "Parça [0-9]+ (kayboldu|kirası doldu|sonucu|iptal edilemedi)|Sahipsiz parçalı tarama" | tail -20   # devralınan parça / sahipsiz tur
    ```
  - **Çift iş dedektörü** (günde bir): `PGHOST=… PGDATABASE=… PGUSER=… PGPASSWORD=… bash scripts/multipod-smoke.sh dup-check`
    → **bölüm 10** (`cert_sweep_runs` yoksa atlanır): (a) bir parçalı koşuda aynı alan adının birden çok kaydı ve (b) birden
    çok açık (RUNNING / DECIDING) koşu → `DUP_TOTAL`; (c) DONE bir koşuda kayıtlı alan adı sayısı ≠ koşunun alan adı sayısı
    (kaybolan alan adı; yalnız pencere başından ≥ 10 dk sonra başlayan koşular) ve (d) açık olmayan koşunun 1 saatten eski
    parça satırları (yalnız anahtar AÇIKKEN sayılır) → `STUCK_TOTAL`; (e) penceredeki ABANDONED koşular (bilgi — dağıtımda /
    pod öldürmede beklenir). Bölüm ayrıca koşuları durum × sonuç × tür olarak listeler (ortalama süre, devralınan, ikinci
    görüş).
- **Geçme ölçütü (öneri, en az 3 gün; önce staging iki pod, sonra prod — 1 → 2 replika adımından sonra):** dedektör bölüm 10
  (a)–(d) boş; her saatlik parçalı tur DONE (ABANDONED yalnız dağıtım / pod öldürme anlarında); "Son saatlik sertifika
  taraması" klasik turdan uzun değil (anahtar açılmadan önceki günlerin tarama kartı / `scan_runs` süreleriyle karşılaştırın);
  devralınan parça ve ikinci görüş pod öldürmeleri dışında ≈ 0; alarm gürültüsü görünümünde yeni bir alarm sınıfı farkı yok
  (özellikle "erişilemiyor" sertifika uyarıları). Biri tutmazsa anahtarı kapatın, sonra inceleyin.
- **Kapatmak (anında güvenli):** anahtarı kapatın (≤ 10 sn tüm pod'larda) — bir sonraki tur klasik koşar. Sürmekte olan parçalı
  tur normal biter: işçiler 2 × kira (120 sn) boyunca boşta aralığıyla parça almayı sürdürür, koordinatör durumu 30 sn
  değişmeyen parçaları kendisi ölçer. Kapatıldığı an Küme kartı, ölçüler ve izleyici ayrıntısı "kapalı" gösterir — sürmekte
  olan turu (en çok bir tur) göstermez. Anahtar kapalı kalırsa yarım kalmış bir koşunun satırı bir sonraki AÇIK tura dek durur
  (zararsız).
- **Pod ayarları** (açılışta okunur, Helm `config.extraEnv`, pod yeniden başlatılır; değerler sessizce sınırlanır):
  - **Bir pod parça almasın:** `CERT_CHUNK_WORKER_ENABLED=false` — pod parça almaz (Küme kartı "Bu pod parça almıyor"); kilidi
    kazanırsa turu yine koordine eder. Çıkışı bozuk bir node'daki pod için geçici çare.
  - **Parça boyutu:** `CERT_CHUNK_SIZE` (20, 5–200; bir tur en çok 500 parçadır — çok büyük envanterde boyut kendiliğinden
    büyür). Küçük parça yükü daha dengeli dağıtır ama veritabanı işi artar; büyük parça, pod düşünce daha çok yeniden ölçüm
    demektir.
  - **Bütçe:** `CERT_CHUNK_MAX_INFLIGHT_DOMAINS` (0 = 6 × görev havuzu çekirdeği → 120 alan adı) ve aynı anda en çok parça
    `CERT_CHUNK_MAX_CHUNKS` (8, 1–16 — ikisi birlikte sınırlar: 8 × 20 = 160 alan adının üstü için parça sayısını da artırın).
    Varsayılan bütçede tarama lideri başka pod'un turuna en çok bir parça (çekirdek kadar alan adı) ayırır; açık bir bütçe
    girilirse liderin payı onun `CERT_CHUNK_LEADER_SHARE_PCT` kadarıdır. Ölçüm (3 kat envanter, 3 pod): varsayılanlarla tur
    ≈ 76 sn, klasik ≈ 145 sn.
    Bir parça en yavaş kontrolü (ör. zaman aşımına düşen bir ağ hatası) bitene dek bütçeyi tutar; tur uzun sürüyor ve
    pod'ların işlemcisi boştaysa bütçeyi ve parça sayısını artırmak ya da görev havuzu çekirdeğini (Ayarlar → Genel → Görev
    Havuzu, canlı — bütçe onunla büyür) büyütmek turu kısaltır.
  - **Diğer:** `CERT_CHUNK_MIN_DOMAINS` (40 — bundan az alan adlı tur klasik), `CERT_CHUNK_LEASE_MS` (60 000; kira dörtte birinde
    yenilenir), `CERT_CHUNK_STEAL_AFTER_MS` (10 000) ve `CERT_CHUNK_LEADER_SHARE_PCT` (50 — tarama liderinin payı; 0 = lider,
    başka pod varken hiç parça almaz), `CERT_CHUNK_POLL_MS` (250), `CERT_CHUNK_IDLE_POLL_MS` (5 000).
- **Sorun giderme:**
  - **Aykırı pod / ikinci görüş:** Küme kartında "aykırı" rozeti, "İkinci görüş" kutucuğu > 0 ya da günlükte `İkinci görüş:
    <pod> pod'unun parçalarında ağ hatası oranı %x (diğerleri %y) — n alan adı başka pod'dan yeniden ölçülüyor`. Kural: bir
    pod'un ağ hatası (+ çözülemeyen ad) sayısı en az `min-errors` (3), oranı toplu kesinti eşiğinin (0,50) üstünde, öteki
    pod'ların birleşik oranı eşiğin yarısının altında ve onların en az 2 × `min-errors` sonucu var → o pod'un hatalı alan
    adları başka pod'dan bir kez yeniden ölçülür, yeni sonuç eskisinin yerine geçer. Sonuç satırı ne olduğunu söyler:
    - WARN `Sertifika taraması: <pod> pod'unun parçalarında ağ hatası oranı %x (diğerleri %y) — n alan adı başka pod'dan
      yeniden ölçüldü: N başarılı, M yine hatalı; çıkış eşliğini (P1) doğrulayın` (pod başına saatte bir) = o pod'un çıkışı
      farklı: o node'da P1'i `multipod-egress-check.sh` ile denetleyin; düzelene dek o pod'a `CERT_CHUNK_WORKER_ENABLED=false`.
    - INFO `… hatalar başka pod'dan da görülüyor (gerçek kesinti olası), sonuçlar geçerli` = o hedefler gerçekten
      erişilemiyor; pod'da yapılacak bir şey yok.
    - INFO `İkinci görüş kısmen uygulandı …` = aykırı pod koordinatörün kendisiydi, yeniden ölçüm yarıda kaldı ama toplu
      kesinti kararı kısmi sonuçla da aynı çıktı — yapılan düzeltmeler kullanıldı (gereksiz "erişilemiyor" alarmı yok).
    - INFO `İkinci görüş eksik kaldı … kararını değiştirirdi (evet → hayır)` ya da `İkinci görüş tamamlanamadı …` = kısmi sonuç
      toplu kesinti kararını değiştirecekti ya da hiçbir alan adı yeniden ölçülemedi — özgün sonuçların HEPSİ kullanıldı (o
      pod'daki klasik bir turla aynı karar; kısmi değişim turu eşiğin iki yönünde de karşıya geçiremez). Tek yardımcı pod
      kapanırken parçasını bırakırsa ve yarım dakikadır hiçbir ikinci görüş parçası ilerlemiyorsa koordinatör beklemeyi bırakır
      (eskiden 15 dk kilit tutuyordu).
    - Başka bir pod aykırıyken o pod'dan gelen kullanılamayan sonuç (hata, kesik sonuç, yanlış alan adı) koordinatörde yeniden
      ölçülür; bozuk özgün sonuç kullanılmaz.
    Sonuç turla birlikte saklanır (`cert_sweep_runs.second_opinion_ok|second_opinion_failed`): Küme kartı P1 (çıkış eşliği)
    uyarısını yalnız yeniden ölçümlerin çoğu başka pod'da başarılı olduysa verir; hatalar başka pod'dan da görüldüyse sessiz
    bir bilgi satırı gösterir (kart uyarıya çıkmaz); hiçbir alan adı yeniden ölçülemediyse ayrı bir uyarı gösterir.
    İkinci görüş yalnız hataların yerine yeni ölçüm koyar; sahte kesinti üretemez.
  - **Terk edilmiş / sahipsiz tur:** Küme kartında "Terk edilmiş tur" ya da tarama kartında "terk edilmiş tur — koordinatör X
    tarama kilidini artık tutmuyor": o turun koordinatör pod'u öldü (SIGKILL, OOM, düğüm kaybı); o turdan hiçbir sonuç
    kaydedilmedi. Anahtar açıkken bir sonraki sertifika turu (bayat tarama ≤ 5 dk — klasik koşsa da) onu ORPHANED kapatır
    (WARN `Sahipsiz parçalı tarama kapatıldı (runId=…, koordinatör=<pod>) — sonuçları kaydedilmemişti, bayat tarama telafi
    eder`) ve bayat tarama alan adlarını yeniden kontrol eder. ~10 dk'dan uzun sürüyorsa önce sertifika turlarının koştuğuna
    bakın (tarama kartı, `cert-check` kilidi). Elle kapatma (yalnız `cert-check` kilidi boştayken):
    ```sql
    UPDATE cert_sweep_runs SET state = 'ABANDONED', outcome = 'ORPHANED',
           finished_ms = (extract(epoch from clock_timestamp()) * 1000)::bigint
     WHERE state IN ('RUNNING', 'DECIDING');
    DELETE FROM cert_sweep_chunks
     WHERE run_id NOT IN (SELECT run_id FROM cert_sweep_runs WHERE state IN ('RUNNING', 'DECIDING'));
    ```
  - **Kuyruk duruyor:** "Bekleyen parçalar 30 saniyeden uzun süredir duruyor ve hiçbir pod parça ölçmüyor" = hiçbir işçi parça
    almıyor: her pod'da `CERT_CHUNK_WORKER_ENABLED=false`, öteki pod'lar eski sürüm (20.170.0) ya da işçiler başlamadı
    ("Yanıtlayan pod" → "işçi henüz başlamadı"). 60 sn içinde hiçbir parça alınmazsa koordinatör hepsini kendisi ölçer (WARN
    `Parçalı taramada 60 sn içinde hiçbir parça sahiplenilmedi (çalışan işçi yok) …`) — tur o kadar geç ama yine biter. Pod'lar
    parça ölçerken bekleyen parçaların uzun kuyruğu olağandır, uyarı vermez.
  - **Koordinatörün nabzı 60 saniyeden eski:** koordinatör pod'u takıldı ya da öldü; işçiler o turun parçalarını almaz. Pod
    öldüyse sonraki tur koşuyu sahipsiz kapatır. Kilidi hâlâ tutan koordinatör için bu uyarı çıkmaz (yerel ölçüm sırasında
    ayrı bir `cert-run-heartbeat` iş parçacığı nabzı taze tutar).
  - **Tur yavaş** (Grafana "Son saatlik sertifika taraması" 5 dk üstü): "Parça işçileri"nde yük her pod'a yayılıyor mu? Yalnız
    koordinatör çalışıyorsa öteki pod'ların işçisi kapalı ya da eski sürüm. Devralınan / geç tamamlanan parça çoksa işçiler
    ölüyor ya da kira kaybediyor. Kötü bir saatte (çok sayıda ağ hatası, her biri zaman aşımına dek bekler) tur uzar —
    klasikte de öyle. Kalıcıysa yukarıdaki bütçe ayarları ya da görev havuzu çekirdeği.
  - **Diğer günlük satırları (tur her durumda koordinatörde biter):** `Parça N kayboldu (n deneme)` (işçisi iki kez öldü ya da
    kira kaybetti), `Parça N kirası doldu, kimse yeniden almadı`, `Parça N sonucu 3 kez okunamadı`, `Parça N iptal edilemedi
    (3 deneme)`, `Parçalı tarama N sn ilerlemesiz` (`sweep-max-wait-seconds`, 900 sn), `Parçalı tarama deposu 60 sn okunamadı`
    (veritabanı sorunu — koşu DONE / STORE_FAILED biter), `Parçalı tarama anahtarı tur sürerken kapatıldı`, `Parçalı tarama
    başlatılamadı — tur klasik koşuyor` (koşu yazılamadı; tablolar: `SELECT to_regclass('cert_sweep_runs'),
    to_regclass('cert_sweep_chunks');` — boşsa açılış günlüğünde `Parçalı sertifika taraması şeması uygulanamadı` /
    `Parçalı tarama: … kurulamadı`, sonraki açılışta yeniden denenir), `Parçalı tarama iç hatası — tur klasik toplamaya
    dönüyor` (Küme kartında "klasik toplamaya döndü": sonuçlar yine kaydedildi ve karar verildi; tekrarlıyorsa o pod'un
    günlüğüyle bildirin). İş parçacıkları (thread dump): `cert-chunk-poll`, `cert-chunk-N`, `cert-chunk-release`,
    `cert-run-heartbeat` (yalnız koordinatör yerelde ölçerken).
  - **Teşhis SQL:**
    ```sql
    SELECT run_id, kind, state, outcome, coordinator, domains_total, chunks_total,
           to_timestamp(created_ms / 1000.0) AS basladi, (finished_ms - created_ms) / 1000 AS sure_sn,
           takeovers AS devralinan, reclaims AS yeniden_alinan, second_opinions AS ikinci_gorus, workers_json
      FROM cert_sweep_runs ORDER BY created_ms DESC LIMIT 10;
    SELECT run_id, state, COALESCE(worker, claimed_by) AS pod, COUNT(*) AS parca, SUM(domain_count) AS alan_adi,
           MAX(attempts) AS en_cok_deneme
      FROM cert_sweep_chunks GROUP BY 1, 2, 3 ORDER BY 1, 2, 3;
    ```
    `state`: RUNNING = ölçülüyor, DECIDING = ölçüm bitti, koordinatör kaydedip karar veriyor; parçalarda PENDING = alınmadı,
    CLAIMED = bir işçide, DONE = sonuç koordinatörü bekliyor, CANCELLED = koordinatör devraldı. `results_json` sütununu seçmeyin
    (büyük JSON). Ham değer: `GET /api/admin/system` → `data.cert_chunks` (`run`, `last_runs`, `this_pod`, `last_mode`).
- **Bilinen sınırlar (kabul edildi):** koordinatör ölürse tur kaybolur (hiçbir sonuç kaydedilmez — bugünkü gibi; bayat tarama
  telafi eder); kayıt adımı koordinatörde sıralı kalır; yeniden sahiplenme, devralma ve ikinci görüş aynı alan adını ikinci kez
  ölçer (yalnız ağ isteği, satır yok); askıda kalan bir kontrol klasikte bütün turda, parçalıda kendi parçasında son
  tamamlanmadan 900 sn sonra bırakılır (aynı zaman aşımı sonucu, belki daha erken); CRL indirmeleri pod sayısıyla çoğalabilir
  (pod başına 1 sa önbellek; parçalar yayıncıya göre gruplanır); boş bir sahiplenmeden sonra işçi bir sonrakini 5 sn sonra
  dener (bırakılan / kirası dolan parçalar ≤ 5 sn geç alınır); ayar yenilemesi pod'lar arasında ≤ 10 sn kayabilir (CA paketi,
  SSRF — bugün de var); anahtar tur sürerken kapatılırsa Küme kartı, ölçüler ve izleyici açık turu hemen göstermez (en çok bir
  tur); anahtar açık ama tablolar yoksa takipçinin ölçü turu `cert_sweep` kaynağını okuyamaz ve kurum ölçülerini lider yaymaya
  devam eder; tarama lideri görev havuzunu klasik izleme taramaları (3-3 kapalıyken) ve erişilebilirlik turuyla paylaşır (yarı
  bütçe, yarım çekirdeklik alt gruplar).
- **Sürüm geçişi / geri alma:** iki sürüm de aynı `cert-check` kilidini ve aynı `round:cert-hourly` / `round:cert-stale` /
  `round:cert-startup` satırlarını kullanır — sürümler karışıkken de iki tur aynı anda koşmaz, çift kayıt ya da çift alarm
  olmaz. 20.170.0 koordinatör: klasik tur, tablolara dokunmaz (anahtar açıkken 3-4 işçileri boş tabloyu 5 sn'de bir yoklar).
  3-4 koordinatör + yalnız 20.170.0 öteki pod'lar (anahtar açık): tur yine parçalıdır, parçaları koordinatörün kendi işçisi
  hemen alır (işçisi kapalıysa 60 sn sonra koordinatör hepsini ölçer) — yavaş ama doğru. 3-4 koordinatör tur ortasında ölür ve
  sonraki turu 20.170.0 bir pod alırsa: tur klasik; sahipsiz koşu satırı bir 3-4 pod'un sonraki AÇIK turuna dek durur (zararsız,
  o tur için hiçbir şey kaydedilmemişti). **Geri alma (20.170.0'a): önce anahtarı kapatın**, sonra imajı geri alın; iki tablo
  ve ayar satırı kalır, eski kod okumaz (silmeyin); eski sürümün ayar sayfası anahtarı listelemez.

### Kapanış ve süre bütçesi

`terminationGracePeriodSeconds` kubelet preStop'u başlattığı an sayılır; aşılırsa SIGKILL gelir ve kira dolana dek
(180 sn) izleme duraklar:

| Adım | Süre | Ayar |
|---|---|---|
| preStop `sleep` (pod Service / ingress uç noktalarından düşer) | 10 sn | Helm `preStopSleepSeconds` (0 = kanca yok) |
| SIGTERM → (Sürüm 3-2: devirde okuma ayarı açık ve kaydedici hazırsa önce süren değerlendirmeler durulur, kalıcı durum boşaltılır ve devir işareti yazılır) liderlik kirası bırakılır, yeni kilit / tur / liderlik alınmaz (`ContextClosedEvent`, ilk dinleyici); Sürüm 3-3: dağıtık kontrol işçisi yeni iş almaz, başlamamış işlerini beklemeden kuyruğa geri bırakır; Sürüm 3-4: sertifika parça işçisi yeni parça almaz, tuttuğu parçaları beklemeden geri bırakır (başka pod hemen alır), parçalı turun koordinatörü ≤ 0,5 sn içinde turu bırakır (hiçbir sonuç kaydetmez) | anında (devirle ≤ 1 sn) | `EvalStateSink.HANDOVER_BUDGET_MS` |
| Push işçisi durdurulur (yeni tur / batch yok, kalan batch'lerin kirası bırakılır) ve süren push biter; bildirim havuzları boşaltılır (çözüm postaları, yeniden gönderimler, giriş sorunu postaları) — hepsi AYNI süre içinde | ≤ 20 sn | `WebConfig.NOTIFY_AWAIT_SECONDS` |
| Web zarif aşaması (süren istekler biter) | ≤ 20 sn | `SHUTDOWN_PHASE_TIMEOUT` (`spring.lifecycle.timeout-per-shutdown-phase`) |
| Yürütücü aşaması (süren kontroller / bildirimler biter) | ≤ 20 sn | aynı |
| Zamanlanmış işler havuzu (süren işler biter, kesilmez) | ≤ 20 sn | `SCHEDULING_AWAIT_TERMINATION` |
| Geri kalan bütün yok etme beklemeleri (e-posta 421 kuyruğu, push, kod girişi, olay bildirimi, elle kontrol havuzu, bildirim havuzlarının kendisi, önbellek yolunun son yayını; Sürüm 3-1'den beri yan iş koşucusu — süren uzun iş ≤ 5 sn, kesmeden sonra ≤ 1 sn — ve kalıcı değerlendirme yazıcısı ≤ 1 sn; Sürüm 3-3'ten beri dağıtık kontrol işçisi — koşan kontroller ≤ 3 sn + son tamamlama yazımı ≤ 1 sn — ve sonuç boşaltıcısı ≤ 0,5 sn, hiç başlamadılarsa süreye dokunmadan; Sürüm 3-4'ten beri parça işçisinin yoklama iş parçacığı ≤ 0,5 sn, işçi hiç başlamadıysa süreye dokunmadan) | birlikte ≤ 10 sn | `config/ShutdownDeadline.DESTROY_BUDGET_MS` |
| **Toplam** | **≈ 101 sn < 120 sn** (uygulama payı 91 sn = `SPRING_BUDGET_S`) | Helm `terminationGracePeriodSeconds` (120) |

Birini büyütürseniz grace'i de büyütün: `preStop + boşaltma + 2 × aşama + zamanlanmış bekleme + 10 + 1 (devir) < grace` (yeni bir
havuzun `awaitTermination`'ı `ShutdownDeadline.waitMs` kullanmak zorundadır — `ShutdownBudgetGateTest`). İş kilitleri
`@PreDestroy`'da (zamanlayıcı durduktan sonra) bırakılır — Sürüm 3-1'den beri yan iş koşucusu durdurulduktan SONRA (süren
uzun işin kilidi o iş bitmeden / kesilmeden bırakılmaz). `helm template`
preStop ≥ grace'i reddeder; CI (`scripts/helm-template-check.sh`) ve `ShutdownBudgetGateTest` varsayılanları denetler.

### Kilitler

```sql
SELECT name, locked_by, locked_until FROM scheduler_lock ORDER BY name;   -- locked_by = <pod adı>-<8 hane>, UTC
```
- İş kilidini tutan pod onu 30 sn'de bir yeniler (`ClusterLockService`; yenilenen TTL en çok 3 dk, izleme taraması ve
  kendi-kendini-izleme kilitleri 2 dk; sert tavan 3 sa, gece temizliği / ping toparlama 4 sa). Yenileme satırı bulamazsa
  kilit KAYIP sayılır (tek WARN). Kapanışta pod kendi kilitlerini bırakır; ölen pod'un kilidi TTL dolunca düşer, yeni
  pod açılışta kendi ölü örneğinin kilitlerini temizler. Sistem Sağlığı → Zamanlayıcı → Küme kartı "Yanıtlayan pod" bölümü
  (`scheduler.held_locks`, `round_claim_failures`, `skipped_rounds`) YALNIZ sayfayı yanıtlayan pod'un kilitlerini ve
  sayaçlarını gösterir — diğer pod'lar kendi sayaçlarını tutar. Kümenin tamamı: yukarıdaki `scheduler_lock` sorgusu ve tüm
  pod'ların günlüğü (`kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep -E "Cron turu .* ATLANDI|tur kaydı"`).
  "Dağıtık Kilit" kartı (`cert-check`) satırın süresine de bakar: süresi dolmuş satır "Serbest" + "süresi dolmuş" görünür.
- **Takılı kilit:** Sistem Sağlığı → Zamanlayıcı → kilidi bırak (yalnız `cert-check`; `DELETE /api/admin/system/scheduler-lock`,
  denetimde `SCHEDULER_LOCK_RELEASE`). Diğerleri SQL ile: `DELETE FROM scheduler_lock WHERE name = '<ad>';` — kilidi
  tutan pod canlıysa bir sonraki yenilemede kilidi kaybettiğini görür (WARN) ve sertifika taraması sonuçlarını işlemez.
  Önce sahibinin gerçekten ölü ya da takılı olduğundan emin olun (günlükte o işin son satırları).
- **Takılı ağ kesintisi kaydı:** sertifika taramasının "ağ kesintisi" durumu pod belleğinde değil `network_outage_events`
  satırındadır (kaynak başına tek ONGOING satır); kesinti açıkken taramalar alarm işlemez. Gerçekten bitmiş ama kapanmamış
  bir kesintiyi kapatmak (pano bütün pod'larda ≤ 10 sn'de izler; çözüm postası gitmez):
  ```sql
  UPDATE network_outage_events SET status = 'RESOLVED', resolved_at = to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS'),
         resolved_mail_status = 'SKIPPED',
         alert_mail_status = CASE WHEN alert_mail_status IN ('PENDING', 'RETRY', 'SENDING') THEN 'SUPERSEDED' ELSE alert_mail_status END
   WHERE status = 'ONGOING' AND (source IS NULL OR source = 'CERT');
  ```
  Çoğu zaman gerekmez: açık bir kesinti, ağ hatası oranı eşiğin altındaki küçük turlarla 24 saat sonra, bütün etkin
  ağ envanterini kapsayan bir turla hemen kendiliğinden kapanır. Yönetici kesinti postasının her kararı (gönderildi,
  atlandı, başarısız, vazgeçildi, geçersiz kaldı, bilinmiyor) SMTP günlüğünde tetik `NETWORK_OUTAGE` ile görünür.
- **Takılı fırtına kapanışı:** fırtına iki aşamada kapanır (`alert_storms.close_state` `CLOSING` → `DONE`, kurtarma
  postası `recovery_state` ile tek kez). Yarıda kalan (`CLOSING`, sahiplenmesi 5 dk'dan eski) bir kapanışı herhangi bir pod
  bir sonraki fırtına turunda tamamlar; 5 denemede olmazsa yine `DONE` yazılır ve üyelere iz düşer. `recovery_state =
  'UNKNOWN'` = kurtarma postası gitmiş de olabilir, gitmemiş de — `notification_logs`'ta tetik `STORM_RESOLVE`'a bakın;
  yeniden gönderilmez.

### Sistem Sağlığı çok podda — ne küme, ne bu pod

- **"Küme" etiketli kartlar (veritabanı; hangi pod yanıtlarsa aynı):** Zamanlayıcı (çalışıyor mu = canlı `cert-check` kilidi,
  koşturan pod, son koşu ve koşturan pod), Dağıtık kilit, Sertifika taraması (`scan_runs`: saatlik / tam / bayat turun son
  koşusu, pod'u, sayıları, son hata), Heartbeat Sinyali, "Pod'lar" kartı, Alan Adı Süre Kaynağı (RDAP — kümedeki en yeni gözlem
  + gözlemleyen pod), Küme kartının "Tarama lideri" ve (Sürüm 3-1) "Kalıcı değerlendirme durumu" bölümleri; üstteki
  KPI'lardan Zamanlayıcı ve Entegrasyonlar.
- **Etiketsiz ama veritabanından okunan kartlar:** SMTP, webhook push, haftalık erişilebilirlik e-postası, ağ erişimi, gece
  temizliği (gönderim / koşu kayıtlarından — hangi pod yanıtlarsa aynı).
- **"Bu pod" etiketli (sayfayı yanıtlayan pod'un belleği):** JVM belleği ve grafikleri, görev yürütücüsü, DB bağlantı havuzu,
  HTTP özeti, Küme kartının "Yanıtlayan pod" bölümü (Sürüm 3-1'den beri "Değerlendirme kaydı" ve "Yan işler" satırlarıyla); üstteki KPI'lardan çalışma süresi, yürütücü, DB bağlantıları, HTTP süre /
  hata ve bellek (KPI'ların altındaki satır pod'un adını söyler; HTTP isteği başka pod'a düştüyse onu da). Genel banttaki bellek /
  yürütücü / havuz / HTTP sebepleri "(pod: <ad>)" taşır. JVM grafikleri ayrı istekle gelir, kendi "Bu pod: <ad>" etiketi vardır;
  bellek KPI'sının kıvılcımı yalnız aynı pod'un grafiğinden çizilir. Pod başına geçmiş: Sistem Sağlığı → Metrikler.
- **Heartbeat "sessiz" pod:** kapanış işareti yazmadan heartbeat göndermeyi bıraktı ve yerine yeni pod gelmedi (çöktü ve
  dönmedi, ya da zamanlayıcısı takıldı) — genel bant uyarı verir. Pod hâlâ çalışıyorsa günlüğüne ve `kubectl describe pod`
  çıktısına bakın. "Yerine yenisi geldi" (sustuktan sonra YENİ adla bir pod açıldı — tahliye / node kaybı), "yeniden başladı"
  (aynı pod adının yeni süreci canlı) ve "durdu" (dağıtım, kapanış işareti) uyarı değildir; satırlar 24 saat sonra düşer.
  Hiç canlı pod yoksa (ör. 20.166.0'dan geçişin ilk dakikaları) "Pod'lar" kartı yeşil değil, nötrdür.
- Tablo okunamazsa (açılışın ilk saniyeleri, yama düştü) tarama kartı "Bilinmiyor" ve "Bu pod" etiketiyle, RDAP kartı "yalnız
  bu pod" notuyla bu pod'un belleğini gösterir; Zamanlayıcı KPI'sı "bilinmiyor".
- Küme kartında bu pod'un "kaybedildi" durumundaki kilidi (başka pod aldı / zorla bırakıldı) ve son başarılı yoklaması 30 sn'den
  eski önbellek yolu kartı uyarıya çeker.

### Önbellek yolu (cache_bus)

Bir pod'daki yazma öteki pod'ların önbelleğini ~2 sn içinde boşaltır (tablo `cache_bus`, iş parçacığı `cache-bus`; çok pod
Sürüm 2a). Sertifika panosu, kart ekleri, nöbet, sessiz saatler, 7/24 ekibi, erişim paylaşımı, bakım pencereleri, sistem
bakımı, pasif / silinmiş hesap kapısı ve bildirim alıcı süzgeci bu yoldan boşalır; kaydeden sekmenin bir sonraki okuması
(`X-Cache-Min-Gen` başlığı) geride kalan pod'u en çok 0,5 sn bekletip tazeler. Açılışta her pod'un günlüğünde bir kez
`Önbellek yolu çalışıyor (yoklama 2000 ms, …)` görünmeli.

- **Belirti:** "kaydettim ama öteki sekmede / pod'da eski görünüyor" 2 sn'den uzun sürüyorsa tüm pod'ların günlüğünde
  `Önbellek yolu` satırlarına bakın:
  ```bash
  kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1 | grep "Önbellek yolu"
  ```
  `yoklanamadı` / `yayını başarısız` / `denemede yayınlanamadı` = veritabanı sorunu (en çok dakikada bir WARN; o arada
  önbellekler TTL ile tazelenir). Tablonun henüz olmaması yalnız ilk açılışın ilk saniyelerinde normaldir (DEBUG düzeyinde
  yazılır; tablo yoksa pod 30 sn'de bir yeniden bakar, açılış yaması kurunca hemen devreye girer).
- **Yayın kilidi:** her yayın önce `_global` satırını kilitler; PostgreSQL'de en çok 0,5 sn bekler (`lock_timeout`), sonra
  geri çekilip yeniden dener. "yayını başarısız … lock timeout" sürekli görünüyorsa o satırı tutan ölü bir oturum vardır:
  ```sql
  SELECT pid, state, xact_start, application_name, left(query, 80) FROM pg_stat_activity
   WHERE state LIKE 'idle in transaction%' ORDER BY xact_start;      -- uzun süredir açık işlemi bulun, gerekirse:
  -- SELECT pg_terminate_backend(<pid>);
  ```
- İstek, yayının yeni kuşağını en çok 0,25 sn bekler; veritabanı yavaşsa yanıt `X-Cache-Gen` başlığı olmadan gider (yayın
  yine yapılır, yalnız "kaydettiğim veriyi öteki pod'da hemen gör" garantisi o istek için düşer — TTL / sonraki yoklama).
  İstek iş parçacığı veritabanına hiç dokunmaz.
- Öteki pod'un boşaltması ucuzdur (veritabanı okumaz; ör. bakım pencereleri yalnız "bayat" işaretlenir, bir sonraki okuma
  bir kez yeniden yükler) ve önceki görüntüyü silmez, yalnız bayat işaretler: yeniden yükleme veritabanı hatasına düşerse pod
  önceki veriyle devam eder (hiçbir pod "7/24 ekibi yok / sessiz saat yok / pasif süzgeci yok" durumuna düşmez). Hata
  veren bir boşaltma o adı uygulanmamış bırakır ve her yoklamada yeniden denenir (günlükte
  `Önbellek yolu: yerel boşaltma başarısız (<ad>)`).
- **Durum:** `SELECT name, generation, updated_at FROM cache_bus ORDER BY updated_at DESC;` — `_global` her yayında artar.
- **Tabloya elle dokunmayın.** `DROP TABLE cache_bus` tabloyu yalnız pod'ların YENİDEN BAŞLATILMASIYLA geri getirir (yama
  yalnız açılışta koşar): o zamana dek yol kapalıdır (önbellekler TTL ile, her pod 30 sn'de bir yeniden bakar) — geri getirmek
  için `kubectl rollout restart deploy/<ad> -n "$NS"`. `TRUNCATE` / satır silme yolu bozmaz (satırlar ilk yayında yeniden
  kurulur, silinen ad her pod'da bir kez boşaltılır), ama kuşak sıfırlandığı için son 30 sn içinde yazan kullanıcıların
  tarayıcıları daha yüksek bir kuşakla gelir: o kullanıcıların GET'leri ≤ 30 sn boyunca pod başına en çok 500 ms bekler
  (sonra sunulur) — kendiliğinden geçer, ek adım gerekmez.
- **Kapatmak:** `site.monitor.cache-bus.enabled=false` (önbellekler yine TTL ile; tek pod davranışı aynı). Yoklama aralığı
  `site.monitor.cache-bus.poll-ms` (2000), okuma bekleme üst sınırı `site.monitor.cache-bus.min-gen-wait-ms` (500) — ikisi
  de yalnız açılışta okunur.
- Ekip üyeliği değişiklikleri (7/24 ekibine / paylaşılan takıma üye ekleme / çıkarma) yine TTL ile (≤ 30 sn) yansır.

### Takılı kayıtlar ve sınırlar (çok pod Sürüm 2a)

- **Bir IP'nin giriş bloğunu elle kaldırma (2026-10-23).** Giriş IP sınırı artık veritabanında, tüm pod'larda ortak:
  ```sql
  SELECT * FROM rate_limit_counters ORDER BY updated_at DESC LIMIT 20;
  DELETE FROM rate_limit_counters WHERE limit_key = 'login-ip:<ip>';   -- uzun değerler login-ip:#<sha256> biçimindedir
  ```
  Satır kendiliğinden en geç 60 sn (pencere) / blok süresi sonra etkisizleşir ve saatlik temizlikte silinir. Veritabanı
  yazılamazken pod kendi belleğindeki eski sınıra döner (WARN `Oran sınırı sayacı yazılamadı — bellek yedeği`). Hesap
  kilidi (kademeli `lockout_until`) ayrı konudur: [Kilitli admin hesabı](#kilitli-admin-hesabı).
- **Takılı yönetici özeti (SENDING).** Çok pod Sürüm 2a'dan itibaren gönderen pod ilk BCC diliminden ÖNCE kayda "gönderim
  başladı" işareti yazar; saatlik telafi, talebi 1 saatten eski SENDING kaydını bu işaret ve dilim izlerine (SMTP günlüğünde
  tetik `EXECUTIVE_SUMMARY`) göre kendisi kapatır: işaret de iz de yoksa hiçbir şey gitmemiştir → FAILED yazılır ve yeniden
  gönderilir; işaret var ve planlanan HER dilimin izi varsa sonuç izlerden yazılır (`SKIPPED: Gönderen pod sonucu yazamadan
  durdu …`); geri kalan her durumda (işaret var ama iz eksik, ya da işaretsiz iz — eski pod) sonuç BİLİNMİYOR: PARTIAL +
  `FAILED: Sonuç bilinmiyor … yeniden gönderilmedi`, yeniden gönderilmez. Telafi penceresi (72 sa) geçmişse, iz
  okunamıyorsa ya da sonuç bilinmiyorsa karar sizin: Yönetici Özeti → Alıcılar ve gönderim → "Şimdi gönder" (1 saatten eski
  talebi devralır; alıcıların bir kısmı postayı ikinci kez alabilir).
- **Alan adı hatırlatması "yarıda kaldı" (INTERRUPTED).** Gönderen pod e-posta / push sırasında durdu; posta gitmiş olabilir,
  yeniden gönderilmez. Gerekirse takıma elle haber verin. (`ux_der_mon_exp_thr` yalnız `claim_token` dolu satırları kapsar —
  eski sürümlerin satırları kurulumu düşüremez.)
- **Elle saklama temizliği 409 "Temizlik şu an çalışıyor".** Gece temizliği ya da başka bir elle koşu `nightly-cleanup`
  kilidini tutuyor; birkaç dakika sonra yeniden deneyin (kilidi tutan pod:
  `SELECT * FROM scheduler_lock WHERE name = 'nightly-cleanup';`). Elle koşu gece işinin başladığı saate (03:00 Istanbul, `site.monitor.scheduler.cleanup-cron` `0 0 3 * * *`)
  denk gelirse gece işi kilidi 30 sn'de bir, en çok 15 dk yeniden dener ve elle koşu bitince çalışır (toparlama, temizlik,
  budama); 15 dk'da kilit boşalmazsa o gece atlanır (WARN "bu gece atlandı"). **503 `DB_UNAVAILABLE`** = kilit alınamadı ve
  tutan bir satır da yok / okunamadı (geçici veritabanı hatası): hiçbir şey silinmedi; veritabanı düzelince yeniden deneyin.
- **Kanal teknik hata raporu 409 "Önceki gönderim hâlâ posta kuyruğunda" (`SEND_QUEUED`).** Önceki gönderim posta
  sunucusunun yeniden deneme kuyruğunda; sonucu 20 dk içinde gelir (5 dk'da bir arka planda sonuçlandırılır). Bu sürede
  yeniden gönderim reddedilir — iki farklı içerikli kopya gitmesin diye. Gönder penceresi açık kalır, "Gönder" kilitlenir ve
  ekran mevcut kuyruğun sonucunu bekler: teslim edildiyse pencere kapanır (ikinci gönderim yok), gitmediyse "yeniden
  gönderebilirsiniz" bandı çıkar, 10 dk'da sonuç gelmezse yeniden deneme bandı. Sonuç kanalın gönderim günlüğünde de görünür.

### Ön koşullar — 1 → N geçişinden ÖNCE

Ayrıntılı komutlar ve onay kutuları: [`PROD_DEPLOY_CHECKLIST.md` → Çok pod](PROD_DEPLOY_CHECKLIST.md#çok-pod-1--2-replika).

1. **P1 — Her node'dan aynı çıkış (en büyük risk).** Liderlik her rollout'ta node değiştirir ve bütün izlemeyi kira
   sahibi pod koşar. Vekil ACL'i, firewall izin listeleri (doğrudan kontrol edilen iç hedefler), SMTP aktarıcısı,
   LDAP / AD, push ağ geçidi ve RDAP, pod'ların koşabileceği **her** node'dan aynı sonucu vermeli. Node IP'sine bağlı
   bir izin listesi varsa ilk devirde toplu "kesinti" ya da sessiz posta kaybı yaşanır (2026-10-02 node / egress olayı).
   Denetim: uygulamanın kendi imajı ve ConfigMap'iyle (vekil, SMTP) her node'a sabitlenmiş tek kullanımlık bir pod
   (`scripts/multipod-egress-check.sh`; restricted PodSecurity ile uyumlu, iş bitince pod silinir):
   ```bash
   # Ek hedefler: LDAP / AD, push ağ geçidi ve doğrudan (vekilsiz) kontrol edilen birkaç iç hedef (host:port).
   # SMTP ve vekil ConfigMap'ten gelir. Node verilmezse kümedeki bütün node'lar denenir — pod'ların koşabileceği
   # node'ları verin (nodeSelector / taint'ler). TLS_TARGETS verilmezse TARGETS kullanılır; düz metin bir hedefi
   # (ör. SMTP 25) TLS_TARGETS'a koymayın.
   NS="$NS" REL="$REL" TARGETS="<ldap-host>:636 <push-host>:443 <iç-hedef-1>:443" \
     TLS_TARGETS="<ldap-host>:636 <push-host>:443 <envanter-alanı-1>:443 <envanter-alanı-2>:443" \
     bash scripts/multipod-egress-check.sh <node-1> <node-2> <node-3>
   ```
   Beklenen: her node'da `rdap 200` (vekil üzerinden), bütün hedefler `OK`, bütün TLS hedefleri `TLS OK` ve her TLS
   hedefinin `veren` değeri node'dan node'a AYNI; çıkış kodu 0. Bir node başarısızsa ya
   kural düzeltilir ya da pod'lar sağlam node'lara sabitlenir (Helm `nodeSelector` / `affinity`). Node havuzu her
   değiştiğinde (yeni node, yükseltme) yeniden koşun. Sürüm 3-1'den beri TLS profili yoklaması da (sertifika taramaları
   gibi) herhangi bir pod'dan — iki pod'da çoğunlukla takipçiden — çıkar: `TLS_TARGETS`'a envanterden birkaç doğrudan
   kontrol edilen alan adı (`host:443`) ekleyin. Sürüm 3-4'ün parçalı sertifika taraması açıkken her sertifika turu HER
   pod'dan çıkar — vekil üzerinden kontrol edilen (`use_proxy`) kayıtlardan da hedef ekleyin. TCP açık ama `TLS FAIL` ya da node'a göre farklı `veren` = o node'da
   TLS'i kesen / değiştiren bir ara kutu (TLS sonlandıran vekil, SSL denetimi) var: o node'dan sertifika taramaları ağ
   hatası, TLS profili "başarısız" ya da farklı sürüm desteği görür (A'ya sınırlı not, sahte düşüş bildirimi). Turları
   normal tamamlayan ama farklı sonuç gören bir node'u liderin "bırakma" kuralı yakalamaz (ağ hatası bir sonuçtur) — bunu
   yalnız bu TLS denetimi yakalar.
2. **P2 — Saat (NTP).** Kira ve kilitler pod saatiyle karşılaştırılır; ~120 sn'den büyük kayma iki lider üretir. Egress
   betiğinin her node için yazdığı `saat <epoch>` değerleri birbirinden ve yerel `date -u +%s` /
   `SELECT extract(epoch from now())` (DB) değerinden en çok 1-2 sn farklı olmalı; fazlası platform ekibine (chrony / NTP).
3. **P3 — Veritabanı bağlantıları.** Rollout'ta `replika + 1` pod birlikte açıktır:
   `max_connections ≥ (replika + 1) × dbPoolMax + 25`. `SHOW max_connections;` — 2 replikada `dbPoolMax` 30 için ≥ 115
   (pratikte 120), `max_connections` 100 ise `dbPoolMax: "25"`. Formül ve PgBouncer: [`db-scaling.md`](db-scaling.md) §3.
   **PgBouncer yalnız `session` kipinde** (şema yaması / ertelenmiş indeks oturum düzeyi advisory lock ve
   `SET lock_timeout … RESET` kullanır; `transaction` kipi bunları bozar).
4. **P4 — Kota.** Namespace kotası ve LimitRange `replika + 1` pod'u kabul etmeli (prod: 3 × 1.5Gi / 500m request,
   3 × 3Gi / 2 CPU limit) ve bir node'da yeni pod'a yer olmalı: `kubectl describe resourcequota -n "$NS"`.
5. **P5 — Prometheus pod keşfi.** Kazıma `role: pod` ile her pod'u ayrı hedef olarak okumalı (bkz. "Grafana panosu ve
   Prometheus"); Service üzerinden kazıma pod'a özgü serileri (`sitemonitor_sweep_leader`, JVM) karıştırır. Kontrol:
   `up{job="site-monitor"}` pod başına bir seri. Sürüm 3-1'den beri iş ölçümleri (`/metrics/sitemonitor`) için de ŞART:
   kurum aileleri tek pod'da (takipçi) yayılır.

### 1 → 2 geçişi (ve geri)

- **Kendi `helm upgrade`'i olarak:** önce yeni sürüm `replicaCount: 1` ile dağıtılır ve doğrulanır; sonra AYNI imajla,
  yalnız `environments/master.yaml`'da `replicaCount: 2` + `podDisruptionBudget.enabled: true` (`minAvailable: 1`) +
  P3'e göre `dbPoolMax` değiştirilerek ikinci bir commit / `helm upgrade`. Sürüm değişikliği ile replika artışı aynı
  upgrade'de yapılmaz (iki yeni sürüm pod'u aynı anda açılır). Spread (`topologySpreadConstraints`) yalnız ≥ 3
  zamanlanabilir node varsa, `matchLabelKeys: ["pod-template-hash"]` ile (Kubernetes ≥ 1.27; staging bunu taşır). Çok
  bölgeli kümede ek olarak `topologySpreadConstraints.zone.enabled: true` (tercih — `ScheduleAnyway`, tek bölgede de
  zamanlar). Düğüm baskısında önce başka iş yükleri tahliye edilsin istenirse `priorityClassName` (sınıf kümede olmalı).
  PDB için tek kural: `minAvailable` replika sayısından KÜÇÜK olmalı (2 replika → 1) ya da yerine `maxUnavailable: 1`
  (`minAvailable: null` ile); aksi `helm template` reddeder (node drain süresiz bloke olurdu).
- Bellek oturum deposuyla (`config.sessionStoreType` ≠ `jdbc`) birden çok pod `helm template`'te reddedilir.
- **Doğrulama:** Sistem Sağlığı → `session_store` = `jdbc`, Küme kartında tek tarama lideri ("Pod'lar" kartında iki canlı
  pod); Grafana
  `sum(sitemonitor_sweep_leader) == 1`; Metrikler sayfasında iki canlı pod; iki pod'un günlüğü de okunur (aşağıdaki
  kanaryalar); bir hafta her gün çift-iş dedektörü.
- **Geri (2 → 1):** aynı komut `replicaCount: 1` ve `podDisruptionBudget.enabled: false` ile (tek replikada
  `minAvailable: 1` bir PDB node drain'i süresiz bloke eder) ya da `helm rollback`. Veri / şema değişmez.

### Kanaryalar — her zaman tüm pod'lar

```bash
L="-n $NS -l app.kubernetes.io/instance=$REL --prefix --tail=-1"
kubectl logs $L | grep -c "decrypt failed"                                   # 0 olmalı
kubectl logs $L | grep -cE "Denetim izinde BOŞLUK|AUDIT fallback"            # 0 olmalı
kubectl logs $L | grep "Tarama liderliği" | tail -20                         # liderlik geçişleri / bırakma (pod adıyla)
kubectl logs $L | grep -c "Kalıcı değerlendirme doğrulaması"                 # 0 olmalı (Sürüm 3-1: bellek ↔ tablo uyuşmazlığı, karar etkilenmez)
kubectl logs $L | grep "Yan iş .* başarısız" | tail -5                       # boş olmalı (Sürüm 3-1: yan iş koşucusundaki hata)
kubectl logs $L | grep -E "devirde yüklen|Devir öncesi kalıcı durum" | tail -10  # Sürüm 3-2, ayar açıkken: her devirde "yüklendi (tam)" + eski liderde "boşaltıldı ve işaretlendi"
kubectl logs $L | grep "Dağıtık kontroller:" | tail -10                        # Sürüm 3-3, anahtar açıkken: tür kipi geçişleri (lider, nedeniyle)
kubectl logs $L | grep -cE "Kontrol işleri (art arda [0-9]+ kez )?gönderilemedi|Kontrol işi [0-9]+ kez sahiplenildi"  # 0 olmalı (Sürüm 3-3)
kubectl logs $L | grep -E "Sertifika taraması parçalı|Parçalı tarama toplandı" | tail -5   # Sürüm 3-4, anahtar açıkken: parçalı turlar (koordinatör), pod başına alan adı
kubectl logs $L | grep -cE "Parçalı tarama (başlatılamadı|iç hatası)|pod'unun parçalarında ağ hatası oranı"  # 0 olmalı (Sürüm 3-4: tur klasiğe düştü / aykırı pod)
kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" \
  -o custom-columns=POD:.metadata.name,NODE:.spec.nodeName,RESTART:.status.containerStatuses[0].restartCount,SEBEP:.status.containerStatuses[0].lastState.terminated.reason
```

### Geçici disk (ephemeral-storage) ve günlük birimi

Pod `/var/log` emptyDir'ine (logback ≤ ~1,25 GB) ve `/tmp`'ye yazar; chart 2026-10-23'ten beri `ephemeral-storage`
request 1Gi / limit 4Gi ve `/var/log` için `sizeLimit: 2Gi` koyar. Aşılırsa kubelet pod'u TAHLİYE eder (düğüm diski dolmaz):
`kubectl get pod -n "$NS" -l app.kubernetes.io/instance="$REL" -o custom-columns=POD:.metadata.name,SEBEP:.status.reason,ILETI:.status.message`
→ `Evicted` + "ephemeral-storage" / "emptyDir usage exceeds". Neden: `kubectl exec <pod> -- du -sh /var/log /tmp`. Çözüm:
günlük seviyesi (DEBUG hacmi), `storage.varLogSizeLimit` / `resources.limits.ephemeral-storage` yükseltme (kota da kabul etmeli).

### Çift iş / kaybolan bildirim denetimi

```bash
psql -h <db-host> -U <kullanıcı> -d <db> -X -f scripts/multipod-dup-check.sql     # salt okur, son 24 saat
PGHOST=… PGDATABASE=… PGUSER=… PGPASSWORD=… bash scripts/multipod-smoke.sh dup-check  # aynısı; > 0 ise çıkış 1
```
`DUP_TOTAL` aynı izlemenin aynı saniyelerde iki kontrolünü, aynı alarm bildiriminin aynı alıcıya 10 dk içinde iki kez
gitmesini, aynı push'un iki SENT satırını, kaynak başına birden çok ONGOING kesinti satırını, aynı hedef + tür için birden
çok açık alarmı, aynı kapsamda birden çok açık fırtınayı ve aynı alan adlarını kontrol eden iki sertifika taramasının
zamanda çakışmasını sayar; `STUCK_TOTAL` 25 dk'dan eski `QUEUED_RETRY` satırlarını. Tek pod'da da birkaç kontrol çifti
görülür (hatadan sonraki doğrulama kontrolü zamanlanmış kontrolle aynı saniyeye düşer) — iki lider ise HER izlemenin
HER kontrolünü ikiler; ayrıntıdaki `cift / toplam_satir` oranına bakın. Docker'lı iki pod duman testi (yeni imaj, staging
öncesi): `SMOKE_IMAGE=<imaj> bash scripts/multipod-smoke.sh` — Sürüm 3-1'den beri her liderlik devrinden (lidere SIGTERM,
sonra eski pod yeniden açılıp geri devir; `SMOKE_FLIP_BACK=0` geri devri atlar) sonra yeni liderin kalıcı değerlendirme
durumunu da denetler: kayıt yazıyor, kümenin doğrulaması yeni kuşakta "uyuşuyor" (0 uyuşmazlık; devirden hemen sonraki
"eşitleniyor" turları beklenir) ve "devralınan" satırlar önceki kuşağı sayıyor. Dedektörün 0b / 0c bölümleri bilgi verir
(sayılmaz): turların son sahiplenen pod'u (yan işler takipçide mi) ve kalıcı durumun kuşak satırı (yazan = lider mi, nabız
yaşı). "TLS turu dönem başına bir kez" sayılamaz — tur satırı yalnız son sahiplenmeyi tutar; teklik tur kaydının kendisi
(CAS) + kilitle sağlanır. Bölüm 9 (Sürüm 3-3, dağıtık kontroller; `monitor_check_jobs` yoksa atlanır) izleme başına
birden çok açık işi, ana anahtar açıkken sağlıklı bir izlemenin aralığının yarısından yakın iki zamanlanmış satırını ve
5 dk'dan eski değerlendirilmemiş sonucu (STUCK) sayar — [Dağıtık kontroller](#dağıtık-kontroller-çok-pod-sürüm-3-3);
duman testinde `SMOKE_DISTRIBUTED=1`. Bölüm 10 (Sürüm 3-4, parçalı sertifika taraması; `cert_sweep_runs` yoksa atlanır) bir
parçalı koşuda aynı alan adının birden çok kaydını ve birden çok açık koşuyu (DUP), kaydı eksik DONE koşuyu ve anahtar açıkken
açık olmayan koşunun 1 saatten eski parçalarını (STUCK) sayar — [Parçalı sertifika taraması](#parçalı-sertifika-taraması-çok-pod-sürüm-3-4);
duman testinde `SMOKE_CERT_CHUNKS=1`.

### Sürüm geçişi sırasında (eski + yeni pod birlikte)

Rollout'ta (`maxSurge: 1`) tek replikada da bir an eski ve yeni sürüm birlikte koşar; eski pod sürüm 1'in sahiplenmelerini
bilmez. Son eski pod gidene kadar şunlar görülebilir (sonra kendiliğinden biter):

- Eski pod yönetici "ağ kesintisi" / "düzeldi" postasını belleğinden gönderebilir (yinelenen yönetici postası; DB
  indeksi ikinci ONGOING satırı engeller, WARN).
- Eski (20.164.0) lider `monitor_eval_inbox`'u boşaltmaz ve kendini boşaltıcı olarak duyurmaz: yeni takipçiler
  `lease:eval-inbox-drainer` satırının şu anki tarama liderine ait olmadığını görür ve "Şimdi kontrol et"i eskisi gibi
  yerel değerlendirir (geçiş penceresi kalmaz).
- Eski pod fırtınayı eski tek aşamalı yolla kapatabilir: yinelenen bir kurtarma postası mümkün.
- Eski pod'da push kuyruğu, haftalık rapor geçişleri ve haftalık erişilebilirlik postası sahiplenmesizdir: çift tık /
  yarışta yinelenen push ya da posta mümkün (eski davranış).
- **Haftalık erişilebilirlik penceresinde dağıtmayın** (tetik günü, Pazartesi ~10:00–12:00 Istanbul) — bir 20.164.0 pod'u
  hâlâ koşabildiği sürece: eski pod bütün takımları TEK işlemde gönderir; gönderirken öldürülürse kayıtları geri sarılır, yeni
  sürümün telafi turu kaydı olmayan takımları gönderir → o takımlar ikinci posta alır.
- Eski saatlik tarama önce turu alır: kilidi yeni pod'un bayat taraması tutuyorsa o saat atlanır (bir sonraki saat tarar).
- Eski lider DNS / alan adı değişikliğini taban yapar ama PENDING yazmaz; yeni lider 2 sa (DNS) / 6 sa (alan adı) içinde
  yeni-sürüm satırlarını yeniden kuyruğa alır.
- **Denetim zinciri (2026-10-23 düzeltmesi):** eski (20.168.0) pod geçiş süresince `seq = 1 / GENESIS` yazmaya devam
  eder; bu satırlar doğrulanan bölümün dışındadır ve "doğrulanamaz" sayısına girer. Yeniden başlatma satırı ilk yeni
  pod'un açılışından ~10 dk sonra yazılır — o ana dek bütünlük denetimi kırık göstermeye devam eder. Eski pod yazdığı
  sürece `ux_audit_seq` kurulmaz (açılış kurulumu da, iş de 10 sessiz dakika bekler).

**Çok pod Sürüm 2a'ya geçişte (20.165.x pod'u + yeni pod):**

- **Önbellek yolu:** eski pod ne yayınlar ne yoklar ve `X-Cache-Min-Gen` başlığını yok sayar. Eski pod'un sunduğu yazma
  yeni pod'a TTL ile ulaşır (sertifika panosu ≤ 5 dk), yeni pod'un yazması eski pod'un önbelleğine hiç ulaşmaz (TTL). Bir
  şey bozulmaz; silinen kart tarayıcıda yine 10 dk gizli kalır.
- **Giriş IP sınırı:** eski pod kendi belleğinde sayar — en kötü durumda eski pod başına 10 + yeni pod'larda küme geneli 10
  deneme. Eski pod'daki başarılı giriş veritabanı sayacını, yeni pod'daki başarılı giriş eski pod'un sayacını temizlemez
  (≤ 60 sn / blok ≤ 30 sn). Onay bağlantısının sınırı eski pod'da hâlâ ingress adresine göredir.
- **Kullanıcı kayıtları:** eski pod ayrık `app_users` varlığını hâlâ birleştirerek kaydeder — eşzamanlı bir pasifleştirmeyi
  geri açabilir. Geçiş bitene kadar (toplu) pasifleştirme yapmayın; yaptıysanız sonra pasif hesapları kontrol edin.
- **Denetim zinciri:** eski pod işlem içindeki denetim kaydını eski yolla yazar; eski ve yeni pod arasında zincir çatallanması
  hâlâ mümkündür (bütünlük denetimi bu pencere için yanlış "kurcalama" diyebilir). Yeni pod'ların satırları korunur.
- **Kanal teknik hata raporu:** eski pod kuyruktaki gönderimin üzerine yeniden göndermeye izin verir (409 `SEND_QUEUED`
  yok) ve kuyrukları arka planda sonuçlandırmaz — geçiş sırasında "Gönder"e ikinci kez basmayın.
- **Kapatılan türler:** eski pod her ayar olayında kilitsiz uzlaştırır ve alarmı tüm varlıkla kaydeder — yeni pod'un
  kapattığı alarmın `resolved_by` değeri yeniden yazılabilir; ikinci ÇÖZÜLDÜ push'unu indeks engeller.
- **Alan adı hatırlatması:** eski pod "var mı → posta → kaydet" sırasıyla çalışır; eski pod postayı gönderip henüz
  kaydetmemişken yeni pod da gönderebilir (bugünkü yarış, daha dar). Yeni pod'un `SENDING` satırı eski pod'u durdurur.
- **Yönetici özeti / envanter raporu:** eski pod küme turu ve planlı tetik denetimi olmadan tetikler; ay satırının tekil
  sahiplenmesi ikinci yönetici özeti postasını yine önler. Eski pod "gönderim başladı" işaretini yazmaz: yeni pod'lar eski
  pod'un yarıda bıraktığı SENDING kaydını, izi VARSA PARTIAL yazıp göndermeden kapatır, izi YOKSA yeniden gönderir (eski pod
  SMTP kabulüyle izi arasında öldüyse ikinci posta mümkün — yalnız geçiş penceresinde).
- **Geri alma:** yeni tablolar (`cache_bus`, `rate_limit_counters`), sütunlar (`audit_log.seq_locked`,
  `tech_error_reminders.inflight_at`, `tls_grade_changes.notify_attempts`, `domain_expiry_reminders.claim_token`,
  `executive_summary_reports` / `executive_summary_team_reports.send_started_claim|send_trace_name`) ve
  indeksler (`ux_audit_seq`, `ux_der_mon_exp_thr`, `idx_lir_ip_reported`) kalır, eski kod yok sayar. Eski arayüz alan adı
  hatırlatmasının `INTERRUPTED` durumunu ham anahtar (`dreg.remStatus_INTERRUPTED`) olarak gösterir.

**Çok pod Sürüm 2b'ye geçişte (20.166.0 pod'u + yeni pod):**

- **Sayfa dosyaları:** bu ilk geçişte bir kullanıcı bir kez boş sayfa görebilir (F5 düzeltir) — ayrıntı ve sonraki
  dağıtımlar: aşağıdaki "Yuvarlanan dağıtımda sayfa dosyaları".
- **Sistem Sağlığı:** eski pod `scan_runs` / `cluster_observations` yazmaz, heartbeat'i pod adı olmadan yazar (şeritte
  sayılır, "Pod'lar" listesinde görünmez); eski pod saatlik taramayı koştuysa tarama kartı daha eski bir koşuyu gösterebilir
  (yeni pod'un açılıştaki tam taraması genellikle ~1 dk içinde satır yazar). Yeni arayüzü eski pod yanıtlarsa "Bu pod"
  etiketleri adsız, Küme kartında önbellek yolu satırı yok — bozulan bir şey yok.
- **Alarm yazımları:** eski pod alarmı hâlâ bütün varlıkla kaydeder — yeni pod'un kapattığı bir alarmı yeniden açabilir,
  `resolved_by`'ı yeniden yazabilir, bir onayı geri alabilir (ikinci ÇÖZÜLDÜ push'unu indeks engeller). Son eski pod gidince biter.
- **Sürüm bildirimi:** iki yeni pod aynı sürümü tek kez duyurur (`schema_patch_markers` `deploy-notice:…`); eski pod kendi
  bildirimini işaretsiz gönderebilir.
- **Geri alma:** yeni tablolar (`scan_runs`, `cluster_observations`) ve sütunlar (`system_heartbeat.instance_id|shutdown_marker`,
  `system_metric_samples.clock_skew_ms`) kalır, eski kod yok sayar; chart değerleri eklemelidir (eski chart yok sayar); eski
  imajda yeni sürümün sayfa dosyaları yoktur — açık sekmeler bir kez yenilenir.

**Çok pod Sürüm 3-1'e geçişte (20.167.0 pod'u + yeni pod):**

- **Yan işler:** yeni lider, eski (20.167.0) takipçinin heartbeat'ini görür ve cron yan işlerini 20 sn erteler; eski takipçi
  tetikte işi alır (kilit + tur), liderin ertelenen denemesi turu alınmış bulur — çift iş yok. Eski pod `round:tls-profile`
  turunu hiç almaz → TLS profilini yeni lider koşar. Eski lider + yeni takipçi: kimse ertelemez; yeni takipçi TLS profilini
  tur kaydıyla, eski lider kilit-yalnız tıklarıyla koşar → geçişte dönem başına en çok bir fazla TLS tıkı (uçların vadesi
  veritabanında, kilit sıralar — aynı uç iki kez üst üste yoklanmaz). Eski pod tamamlanma damgası (`round:<tur>:done`)
  yazmaz → yeni lider bayat sertifika taramasını ve yönetici özeti telafisini ona bırakmaz (20.167.0'daki gibi yarışırlar;
  tur ikinci koşuyu önler). Eski pod `round:incident-action-reminder` turunu almaz → eski takipçi 09:00'da koştuysa liderin
  ertelenen denemesi gövdeyi yeniden koşar: öğe başına sahiplenme ikinci postayı önler, sistem bakımı susturmasının olduğu
  günde sahip başına bir fazla `SKIPPED: sistem bakımı` satırı olabilir (yalnız geçiş penceresinde).
- **Kalıcı değerlendirme durumu:** eski lider yazmaz (yeni takipçiler lider değildir → o sırada kimse yazmaz); yeni lider
  yazar ve doğrular. Yeni → eski → yeni liderlikte ikinci yeni lider YENİ kuşak alır, öncekinin satırları "devralınan"
  sayılır (karara girmez).
- **Kurum ölçüleri (Grafana):** eski pod `metrics-org` gözlemini yazmaz → yeni lider kurum ailelerini de yayar (bugünkü
  gibi; pano `max by` ile birleştirir).
- **Geri alma:** dört tablo (`monitor_eval_state`, `monitor_last_status`, `monitor_eval_type_state`,
  `monitor_confirmations`), `round:tls-profile`, `round:incident-action-reminder` ve `round:<tur>:done` satırları kalır,
  eski kod yok sayar (eski pod'un budaması `round:` satırlarına dokunmaz); `cluster_observations` satırları
  `eval-state-verify` / `metrics-org` okunmaz; iki ayar anahtarı kalır, yok sayılır. Eski sürümde TLS profili yine yalnız
  liderde koşar.

**Çok pod Sürüm 3-2'ye geçişte (20.168.x pod'u + yeni pod):**

- **Varsayılan kapalı:** ayar açılmadıkça hiçbir şey yüklenmez; ilk yeni pod'un şema yaması `monitor_eval_type_state`'e üç
  boş sütun ekler (o ana dek yeni pod 3-1 ifadeleriyle yazar, devirde yükleme `columns_missing`). Ayarı geçiş bitmeden
  AÇMAYIN.
- **Ayar açıksa bile karışık sürüm güvenli:** eski (20.168.x) lider devir işareti yazmaz → yeni halef hiçbir şey yüklemez
  ("Önceki lider tam durum işareti yazmadı"); eski halef hiç yüklemez, kuşak CAS'ı işareti geçersiz kılar. Her birleşim
  bugünkü yeniden başlatma semantiği ya da daha iyisidir — tek istisna eski TAKİPÇİ: devir aralığında gelen "Şimdi kontrol
  et" sonucunu yerel değerlendirir (yeni pod'lar ayar açıkken gelen kutusuna iletir), DOWN'un sayaç sıfırlaması yeni lidere
  ulaşmaz (R-6) — bu yüzden ayarı geçiş bitmeden açmayın. Ayar açıkken yeni takipçi, eski liderin teyit zincirlerini (aynı
  tablo biçimi) listeler; eski takipçi boş liste verir.
- **Kapanış:** yeni pod ayar açık ve hazırken kirayı en çok 1 sn geç bırakır (bütçe 101 < 120 sn); eski pod'da devir adımı
  yoktur.
- **Geri alma:** ayar anahtarı, üç sütun ve `eval-state-load` satırı kalır, eski kod yok sayar.

**Çok pod Sürüm 3-3'e geçişte (20.169.0 pod'u + yeni pod):**

- **Varsayılan kapalı:** ana anahtar açılmadıkça hiçbir şey değişmez; ilk yeni pod'un şema yaması iki boş tablo kurar
  (`monitor_check_jobs`, `monitor_check_workers`). Anahtarı geçiş bitmeden AÇMAYIN (açık olsa da güvenlidir — aşağıda —
  ama işler dağılmaz).
- **Anahtar açıksa bile çift kontrol yok:** yalnız 3-3 lider iş gönderir ve gönderim klasik taramayla aynı vade anahtarını
  harcar. Eski lider + yeni takipçiler: hiç iş yok, takipçiler nabız yazar ve boş kuyruğu yoklar (en çok 5 sn'de bir
  sahiplenme + 10 sn'de bir nabız). Yeni lider + yalnız eski takipçiler: başka canlı işçi yok → klasik (= kapalı). Liderlik
  eski bir pod'a geçerse kuyruktaki sonuçlar değerlendirilmez (izleme başına en çok bir değerlendirme kaybı), eski lider bir
  sonraki dönemi kontrol eder. Eski pod "Dağıtık kontrol kuyruğu" kendi kendini izleme kontrolünü değerlendirmez (satırı son
  3-3 değerlendirmesini tutar).
- **Geri alma:** önce ana anahtarı kapatın; iki tablo, iki ayar anahtarı ve `watchdog_state` satırı `check_queue` kalır,
  eski kod yok sayar (eski ayar sayfası anahtarları göstermez).

### Yuvarlanan dağıtımda sayfa dosyaları (çok pod Sürüm 2b)

Eski ve yeni pod birlikte sunarken bir sayfa yüklemesi iki sürümün dosyalarını karıştırabilir (index.html bir poddan,
`/assets/<ad>-<hash>.js` öbüründen). Önlemler, yapışkan oturum (sticky session) OLMADAN:

- **İmaj son 5 sürümün sayfa dosyalarını da taşır** (her sürümün KENDİ dosyaları; prod sürüm atlasa da 5 sürüme kadar geriye;
  yalnız arka uç değişen bir sürüm paketi aynı olduğu için hiçbir şey taşımaz ama geçmişi taşır). Kontrol (yeni pod):
  `kubectl exec -n "$NS" <pod> -- cat /app/frontend/carry-report.json` → `included` dağıtımdan ÖNCE çalışan sürümü
  içermeli (Sistem Sağlığı → Sürüm & Dağıtım) ya da o sürümden beri arayüz değişmemiş olmalı (`carried: 0` o zaman
  doğrudur — hata değil); `reason` `ok` (ya da ilk derlemede `no-previous`; `cap` = en eski sürümler sığmadı). Önceki imaj
  okunamadıysa derleme günlüğünde `::warning::önceki sürüm imajı okunamadı` (taşınan 0).
  Bir taşınan dosya (varsa): `kubectl exec -n "$NS" <pod> -- sh -c 'f=$(head -1 /app/frontend/carried-assets.txt); [ -z "$f" ] || curl -sI http://localhost:8080/assets/$f'`
  → `200` + `Cache-Control: public, max-age=31536000, immutable`. Prod 5'ten çok sürüm atlarsa eski index → yeni pod
  yönü de açılış korumasına (bir yenileme) düşer.
- **Sayfa paketi yüklenemezse sayfa kendini BİR KEZ yeniler** (`/boot-guard.js`, önbelleksiz). İkinci kez de yüklenemezse
  boş sayfa yerine "SiteMonitor güncelleniyor … Yeniden yükle" uyarısı çıkar; dağıtım bitince "Yeniden yükle" düzeltir.
  Sayaç oturum başına: paket başına bir otomatik yenileme, herhangi bir otomatik yenilemeden sonra 60 sn bekleme — döngü olmaz.
  İngilizce sözlük açılışta inmezse de önce bir yenileme; yine inmezse eskisi gibi Türkçe + "dil yüklenemedi" bildirimi.
- **Bilinen sınır:** bu sürümün İLK dağıtımı 20.166.0 pod'larıyla karışır — onlarda `boot-guard.js` ve taşınan dosyalar
  yoktur; o pencerede bir kullanıcı bir kez boş sayfa görebilir (F5 düzeltir). Sonraki dağıtımlarda: eski index → yeni pod
  yönü son 5 sürüm için taşınan dosyalarla çalışır; yeni index → ESKİ pod yönü taşımayla çözülemez — sayfa bir kez
  kendiliğinden yenilenir, yine olmazsa uyarı + "Yeniden yükle" (1 yeni + 2 eski pod'lu pencerede yeni index'li açılışların
  çoğu bu bir yenilemeyi yaşar).
  Geri alma (`helm rollback` önceki imaja): yeni sürümün sayfa dosyaları eski imajda yoktur; açık sekmeler bir kez yenilenir.

### Sürüm 2'ye kadar bilinen pod farkları (zararsız ama kafa karıştırır)

- Sistem Sağlığı kartları çok pod Sürüm 2b'den beri "Küme" ya da "Bu pod: <ad>" etiketi taşır
  ([Sistem Sağlığı çok podda](#sistem-sağlığı-çok-podda--ne-küme-ne-bu-pod)); bellek / yürütücü / havuz / HTTP kartları ve
  Küme kartının "Yanıtlayan pod" bölümü sayfayı yanıtlayan pod'undur, yenilemede başka pod'a geçebilir.
- Önbellekler (sertifika panosu, nöbet, erişim paylaşımı, 7/24 ekibi, bakım pencereleri …) çok pod Sürüm 2a'dan beri
  [önbellek yolu](#önbellek-yolu-cache_bus) ile ~2 sn içinde bütün pod'larda boşalır; yalnız TTL'li ezberler pod başınadır
  (ör. İzleme Panosu / durum sayfası 30 sn, sertifika ağ kesintisi durumu 10 sn).
- Güvenlik sınırları (giriş IP sınırı, k6 gizli değer gösterimi, oturumsuz giriş yardımı / hata bildirimi) Sürüm 2a'dan
  beri küme genelidir; yük sınırları ve eşzamanlılık izinleri (tanılama, PDF, test postası, onay bağlantısı) pod
  başınadır: N pod = N kat.
- Çevrimiçi göstergesi sayfa yenilemesinde ≤ ~15 sn "çevrimdışı" görünebilir.
