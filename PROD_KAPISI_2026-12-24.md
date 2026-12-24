# PROD KAPISI — v20.269.1 · 2026-12-24

> ## HÜKÜM: **KOŞULLU GO**
>
> v20.269.1 prod'a çıkabilir. Kod seviyesinde açık KRİTİK ya da YÜKSEK bulgu yok. Bu kapıda bulunan 26 bulgunun
> (6 YÜKSEK, 15 ORTA, 5 DÜŞÜK) hepsi düzeltildi ve testle sabitlendi; düzeltmeler bağımsız incelemeden geçti, inceleme
> bulgularından üçü de düzeltildi. Test, kapsam, derleme, e2e, yük, Helm ve bağımlılık kapıları yeşil.
>
> "Koşullu" olmasının üç nedeni var; üçü de kod hatası değil, dağıtım ve işletim kararı:
>
> 1. **Varsayılanı açık gelen üç özellik için prod kararı** (§5): herkese açık `/check` sayfası iç adresleri de
>    denetler; gece AD eşitlemesi kapalı hesapları otomatik pasife alır; beni hatırla en çok 30 gün yaşar. Dağıtımdan
>    önce bu kararlar verilmeli, AD eşitlemesi için kuru çalıştırma yapılmalı.
> 2. **k6 2.4.0 ikilisinde gerekçeli Trivy istisnası** (§4-A1, son tarih 2027-01-31). Düzeltmeli Go ile derlenmiş bir k6
>    sürümü henüz yok; çıkınca istisna kaldırılır (kullanıcı kararı).
> 3. **Prod'daki sürüm bilinmiyor.** Hangi bir kerelik adımların geçerli olduğu buna bağlı (§5 madde 0).

| | |
|---|---|
| Denetlenen | main `bb4cc7b4f` = **v20.269.1** |
| Kapı başlangıcı | 20.269.0 (`4c359a15f`) |
| Önceki kapı | 20.211.0 (2026-11-15) |
| Prod'daki sürüm | **Bilinmiyor.** Dağıtımdan önce okunmalı (§5 madde 0) |
| Yöntem | `/prod-kapisi` tam kapı |
| Değişim (önceki kapıdan beri) | 20.211.0 → 20.269.1: 2 298 dosya, +446 118 / −94 031 satır; **622 yeni test dosyası** |
| Bu kapının düzeltmeleri | 78 dosya, +2 450 / −174 satır (PR #316) |

**Yöntem:**
- mekanik kapılar (G1–G12);
- eksenlerin paralel taranması;
- her YÜKSEK / ORTA bulgunun kaynakta doğrulanması;
- düzeltme + her düzeltmeye yeni test;
- düzeltmelerin bağımsız incelemesi ve inceleme bulgularının düzeltilmesi;
- tam test takımları PR CI'da (yerelde hedefli testler).

**Ayrı tutulan iş:** kapı sırasında gelen "Olay ve Hata Geçmişi görünürlük" isteği (aylık trend, alan ipuçları, açık
madde grafiği, müdürlük grafikleri, 50 gün üzeri liste) ayrı PR'da (#317) kendi CI'ı ve incelemesiyle ilerliyor; bu
kapının hükmünü etkilemez. Main'e girince 20.270.0 olarak çıkar.

---

## 1. Mekanik kapılar

| Kapı | Sonuç (v20.269.1, PR #316 CI) | |
|---|---|---|
| G1 Backend `mvn verify` | **16 515 test, 0 hata** (5 bilinçli atlanan) | 🟢 |
| G1b PostgreSQL IT (gerçek PG 16) | **281 test, 0 hata** | 🟢 |
| G1c k6 sözleşmesi (gerçek k6 ikilisi) | **20 test, 0 hata** (1 atlanan: eski ikili yok) | 🟢 |
| G2 Backend kapsam (JaCoCo) | **All coverage checks have been met** | 🟢 |
| G3 Frontend lint + derleme | yeşil; `dist/`'te kaynak haritası yok | 🟢 |
| G4 Frontend birim + kapsam | **1 315 dosya / 17 352 test** (1 todo); satır kapsamı %91,35, kapsam kapısı + taban geçti | 🟢 |
| G5 Prod derlemesi | yeşil (bilinen büyük parça uyarısı, tembel yüklenen modüller) | 🟢 |
| G6 Bağımlılık CVE — npm | `npm audit --omit=dev` ve tam `npm audit`: **0 bulgu** (dompurify 3.5.2'ye yükseltildi) | 🟢 |
| G6b Trivy (imaj) | yayın kapısında yalnız k6 2.4.0'ın gerekçeli istisnası (§4-A1); `app.jar` ve Alpine 0 | 🟡 gerekçeli |
| G6c OWASP Dependency-Check | haftalık iş akışı yeşil; bastırmalar paket + CPE kapsamlı ve gerekçeli | 🟢 |
| G7 E2E (Playwright, 4 parça) | **2 280 geçti** (telefon 390 / tablet 768 dokunmatik / masaüstü 1280) | 🟢 |
| G8 Yük dumanı | 50 kullanıcı × 30 sn: 5 752 istek, hata **%0**, p50 7,6 ms, p95 **22,7 ms** (eşik 500 ms), kontroller %100 | 🟢 |
| G9 Repo hijyeni | izlenen log / arşiv / `.env` / `hs_err` yok | 🟢 |
| G10 Gizli bilgi taraması | izlenen kodda gerçek parola / belirteç yok (yalnız test sabitleri ve örnek değerler) | 🟢 |
| G11 Docker imajı | çok aşamalı, digest sabit, `USER appuser`, HEALTHCHECK | 🟢 |
| G12 Sürüm paritesi | `VERSION` = `Chart.yaml appVersion`; CHANGELOG `release.yml` ile yazılır | 🟢 |
| Helm lint + şablon denetimi | 3 ortam + çıplak değerler yeşil | 🟢 |

**G8 notu:** k6 makinede kurulu değil. `perf/k6-smoke.js`'in aynısı Node ile koşturuldu: aynı uçlar (`/health`,
`/api/system/network-status`), aynı eşikler, istek başına 5 sn zaman aşımı. Hedef, yerel paketli jar'dı (PostgreSQL).

**G4 notu:** satır kapsamı önceki kapıdan (%95,7) bu yana %91,35'e indi; birim test sayısı 13 115'ten 17 352'ye çıktı.
Düşüş, kapsamı ölçülen dosya kümesinin sabitlenmesinden (Vitest 5 geçişi: yüklenmeyen dosyalar da %0 sayılır) ve yeni
büyük modüllerden geliyor. Küresel eşik ve dosya tabanı geçti.

## 2. Eksen karnesi

| Eksen | Bulunan (doğrulanmış) | Durum |
|---|---|---|
| E1 Eşzamanlılık / zamanlayıcı | 1 YÜKSEK (nöbet rutini yönetici panosunda sınırsız kilit beklemesi), 1 ORTA (PQ prob bekçisi kuyruğu) | ✔ düzeltildi |
| E2 Güvenlik — oturum / IDOR | 1 YÜKSEK (beni hatırla ile oturum sabitleme), 2 ORTA (olay önizlemesinde başka takım, takımsız izlemenin geri testi), 1 DÜŞÜK (varlık kehaneti) | ✔ düzeltildi |
| E2b Güvenlik — sızıntı | 3 ORTA (HTTP kural metninde gizli başlık, alarm akışında parolalı adres, hatırlatma gövdesi günlükte) | ✔ düzeltildi |
| E2c Güvenlik — bağımlılık | dompurify 2 GHSA (HIGH) | ✔ 3.5.2 |
| E3 Veri katmanı | 1 ORTA (ara sertifika bildiriminde yarım kalan sahiplenme) | ✔ düzeltildi |
| E4 Sayı / zaman | 2 ORTA (saklama dışı ay sıfır sayılıyordu; bilinmeyen bitiş "temiz") | ✔ düzeltildi |
| E5 Alarm / bildirim | 3 YÜKSEK (kayıp titreşim özeti, bir daha denenmeyen yönetici özeti, sınırsız `/check` çözümlemesi), 5 ORTA | ✔ düzeltildi |
| E6 / P7 Ön yüz | 1 DÜŞÜK ("Özeti kopyala" takımsız uyduruyordu) | ✔ düzeltildi |
| P1 Performans | yük dumanı p95 22,7 ms; yeni bulgu yok | ✔ |
| P2 Dayanıklılık / zaman aşımı | 3 ORTA (PQC toplu tarama, nabız taraması, CBOM sınırlayıcısı) | ✔ düzeltildi |
| P3 Konfig / deploy | varsayılanı açık üç özellik belgelenmemişti | ✔ kontrol listesine eklendi |
| P4 Gözlemlenebilirlik | 1 ORTA (`/api/reminders` gövdesi TRACE günlüğüne düşebiliyordu) | ✔ düzeltildi |
| P5 Girdi / HTTP güvenliği | 1 ORTA (`/check` sırası ve IPv6 Teredo / ORCHID), 1 DÜŞÜK (yer tutucu parola listesi eksik varyant) | ✔ düzeltildi |
| P6 Veri yaşam döngüsü | yeni tablolar saklama kataloğunda | ✔ |
| P8 Test boşluğu | her düzeltmeye yeni test (25+ test yöntemi); eksik akış bulunmadı | ✔ |
| P9 Bağımlılık / lisans | yeni bağımlılık yok | ✔ |
| P10 Belge paritesi | CLAUDE.md, RUNBOOK, PROD_DEPLOY_CHECKLIST güncellendi | ✔ |

## 3. Kapı sırasında bulunan ve DÜZELTİLEN bulgular

**YÜKSEK (6) — hepsi düzeltildi, her biri testle sabit:**
1. **Beni hatırla ile oturum sabitleme.** Çerezden geri yüklenen oturum, istekte zaten var olan anonim oturumun kimliğini
   koruyordu. Oturum çerezi yerleştirebilen biri (kardeş alt alan, düz http) kurbanın kimlik doğrulanmış oturumunu
   alabilirdi. Düzeltme: geri yüklemede `req.changeSessionId()`. Test: `AuthInterceptorRememberSlideTest.restoreChangesExistingAnonymousSessionId`.
2. **Herkese açık `/check` sınırsız DNS çözümlemesi.** Kişi başı yuva ve pod izni çözümlemeden SONRA alınıyordu; yavaş
   bir ad sunucusu istek iş parçacıklarını tutabiliyordu. Düzeltme: izinler önce alınır, çözümleme 16 iş parçacıklı
   sınırlı havuzda ≤ 4 sn; IPv6 Teredo ve ORCHID genel sayılmaz. Test: `PublicTlsCheckControllerTest.gatesAreCheckedBeforeResolve|blockingResolverIsBoundedAndReleased|teredoAndOrchidRejected`.
3. **Titreşim özeti kayboluyordu.** Saatin alarmlarının sahip takımları okunamazsa saat "bitti" sayılıyor, hiçbir şey
   gönderilmiyordu. Düzeltme: saat açık kalır ve yeniden denenir; 6 başarısız turdan sonra her alarm bir `FAILED` iz alır.
4. **Gözden geçirilmiş yönetici özeti bir daha denenmiyordu.** Kendiliğinden bırakma çoğunlukla telafi penceresinden
   sonra olduğu için başarısız (FAILED) ay kalıcı başarısız kalıyor, yarıda kalan gönderim hiç kapanmıyordu. Düzeltme:
   pencereden bağımsız kurtarma (`retryReviewed`), saklı özetle, deneme sınırıyla.
5. **Nöbet rutini yönetici panosu istek iş parçacıklarını tutabiliyordu.** Hesap kilidi sınırsız bekleniyordu. Düzeltme:
   ≤ 2,5 sn bekleme, başarısız hesap 10 sn hatırlanır, gösterecek görüntü yoksa 503 + `Retry-After`; inceleme sonrası
   eski görüntü yalnız süre + 60 sn içinde verilir. Test: `managerStaleWhileComputingIsBounded`, `managerRecentOrNullRule`.
6. **dompurify 2 HIGH (GHSA-qm7q-q8h9-jg8q, GHSA-hrxw-jjj6-2g2j).** 3.5.2'ye yükseltildi (yalnız kilit dosyası).

**ORTA (15):**
- Beni hatırla 30 günlük üst sınırı, `created_at`'i okunamayan satırda hiç bitmiyordu → bu satırlar uzatılmaz.
- Olay bildirim önizlemesi başka takımın `team_id`'sini kabul ediyordu → yok sayılır; kişi başı dakikada 20.
- Gürültü geri testi takımsız izlemeyi kapsamlı kullanıcıya da çözüyordu → yalnız tüm izlemeyi görenler.
- HTTP API kuralının hata metninde gizli başlık değeri (cookie, authorization, api key …) görünüyordu → maskelenir.
- Alarm akışında parolasında `?` / `#` olan adres parolanın başını sızdırabiliyordu (önceki kapının A3'ü) → önce userinfo atılır.
- `/api/reminders` istek / yanıt gövdeleri TRACE günlüğüne düşebiliyordu → hiç yazılmaz.
- PQ prob bekçisi iptal edilen zamanlayıcıları kuyrukta bırakıyordu → remove-on-cancel.
- PQC toplu tarama sorgularında zaman aşımı yoktu → 15 sn.
- CBOM sınırlayıcısı dolunca canlı sayaçları da siliyordu (sınır aşılabilirdi) → yalnız süresi dolanlar budanır.
- Nabız taraması okumalarında zaman aşımı yoktu → 10 sn.
- Ara sertifika bildirimi: sahiplenmeden sonraki hata satırları SENDING'de bırakıyordu → geri bırakılır.
- Teams Workflows 202 yanıtı "kimseye ulaşmadı" sayılıyordu (güvenlik ağı + çözüm kontrolü) → teslime verildi sayılır.
- Nöbet başlangıç hatırlatması ilk 1 000 tercihten sonrakileri hiç okumuyordu → sayfalı imleç; takımlar okunamazsa imleç ilerlemez.
- Yönetici özeti: saklama süresi dışındaki ay sıfır alarm sayılıyordu; bilinmeyen bitiş tarihi "temiz" sayılıyordu → `NO_DATA` / `UNKNOWN`.
- Hatırlatmanın doğrudan push'u kişisel push kurallarını (erteleme, seviye) uygulamıyordu; e-postası olmayan ve push'u
  atlanacak sorumlu ulaşılamaz sayılmıyordu → kurallar uygulanır, bildirim takıma düşer.

**DÜŞÜK (5):** kişi etki ucunda varlık kehaneti (görünmeyen hedef 404); yer tutucu parola listesi tek kaynaktan
türetildi; push önekli kopyalarda son kırpma etiketi düşürüyordu; tamamlama bildirimi yeniden açılan günü atlar;
"Özeti kopyala" takım adı okunamayınca "Takımsız" uydurmaz.

## 4. Bilerek açık bırakılanlar (kabul edilmiş riskler)

| # | Konu | Neden kabul | Ne zaman |
|---|---|---|---|
| A1 | k6 2.4.0 ikilisinde 4 CVE (Go stdlib + `golang.org/x/net`, düzeltmesi go 1.26.12 / x/net 0.64.0'da) | k6 burada kısa ömürlü, süre ve bellek sınırlı bir istemci süreci; sunucu rolü yok, vekili sistemin `http://` adresi. Düzeltmeli Go ile derlenmiş k6 sürümü yok. `.trivyignore.yaml`'da yol kapsamlı, son tarih 2027-01-31 | k6 yeni sürüm çıkarınca Dockerfile ARG'ları güncellenir, istisna silinir |
| A2 | Titreşim özeti, yönetici özetinde kapsamı kapatılmış ayın yarım kalan gönderimi, gürültü bölümünde yasal saklama durumu — üç dar kenar durumu (bağımsız inceleme bulgusu, DÜŞÜK) | Üçü de güvenli tarafta kalıyor (fazla bildirim değil, en kötü durumda bir iz eksik); biri bu kapıdan önce de vardı | Sonraki tur |
| A3 | Bitiş tarihi bilinmeyen sertifikalar yönetici özetinde "dikkat" sayılır | Ürün kararı: bilinmeyen hiçbir zaman "temiz" değildir | — |
| A4 | Beni hatırla geri yüklemesindeki yeni oturum kimliği değişimi, eşzamanlı geri yüklemelerde fazladan bir kimlik değişimi / oturum yazımı yapabilir (bağımsız inceleme bulgusu, DÜŞÜK) | Testlerde ve e2e'de işlevsel kayıp görülmedi; oturum sabitleme düzeltmesinin bilinen yan etkisi | Gözlenirse sonraki tur |

## 5. Dağıtım

Tek geçerli kaynak: **[`docs/PROD_DEPLOY_CHECKLIST.md`](docs/PROD_DEPLOY_CHECKLIST.md)** (tag v20.269.1'den okuyun). Bu kapıya
özgü vurgular:

**Öncesi [ENGEL]**
0. **Prod sürümünü okuyun:**
   ```bash
   helm list -A | grep -i monitor
   kubectl exec -n "$NS" deploy/"$REL" -- cat /app/VERSION
   ```
   Listedeki bir kerelik bölümler buna göre seçilir.
1. **Yayın sağlığı.** v20.269.1 Release koşusunda `image-boot-test` yeşil olmalı; Trivy kapısı yalnız k6 istisnasıyla geçmiş olmalı.
2. **Yedek.** DB yedeği + `helm get values` dökümü.
3. **`SITE_MONITOR_SECRET_KEY` aynen taşınır.** `--reuse-values` YOK.
4. **Varsayılanı açık gelen özellikler** (kontrol listesi → "Varsayılanı açık gelen özellikler — prod kararı"):
   - **Herkese açık `/check`:** Route / NetScaler internetten erişilebiliyorsa en az `PUBLIC_CHECK_ALLOW_INTERNAL=false`;
     sayfa istenmiyorsa `PUBLIC_CHECK_ENABLED=false`.
   - **Gece AD eşitlemesi:** ilk geceden önce Kullanıcılar → "AD eşitlemesi" kartında **kuru çalıştırma** yapın ve
     listeyi okuyun; istenmiyorsa `AD_SYNC_ENABLED=false`.
   - **Beni hatırla:** en çok 30 gün (`REMEMBER_MAX_LIFETIME_SECONDS`).
5. **NetScaler:** gövde ≥ 12 MB, zaman aşımı ≥ 960 sn; kendi CSP'si varsa `script-src`'de `'wasm-unsafe-eval'`.
6. **Çok pod anahtarları kapalı, `replicaCount: 1`.**
7. **Uzun işlem kontrolü:** dağıtımdan hemen önce `pg_stat_activity`'de 30 sn'den uzun işlem olmamalı.

**Sonrası**
- **İlk 15 dk:** readiness 200; `Şema yamaları: … 0 başarısız`; `decrypt failed` 0; `[K6] ✅ k6 bulundu — sürüm v2.4.0`.
- Günlükleri BÜTÜN pod'lardan okuyun (`-l app.kubernetes.io/instance=$REL --prefix`).
- **Grafana panosu revizyon 25:** Ayarlar'dan indirip içe aktarın.
- **~1 saat sonra:** açık alarm sayılarını ve bildirim günlüğünü karşılaştırın.

## 6. Geri alma

- **Yöntem:** yalnız `helm rollback <REL> <önceki revizyon> -n <NS>` (`kubectl rollout undo` YOK).
- **Ne zaman:** 15 dk içinde readiness yok; e-posta / LDAP / şifre çözme kırmızı; açıklanamayan alarm sıçraması.
- **Bu kapının düzeltmeleri** şema değiştirmez; geri almada veri kaybı yoktur.
- Kontrol listesinin geri alma bölümündeki sürüme bağlı [ENGEL] adımları (indeks nişanı, `ux_audit_seq`) hedef
  sürüme göre uygulanır.

## 7. Yol haritası

**İlk yama sürümü:**
1. Olay ve Hata Geçmişi görünürlük paketi (PR #317, 20.270.0).
2. k6 yeni sürümü çıkınca istisnanın kaldırılması (A1).
3. A2'deki üç dar kenar durumu.

**Orta vade:**
- Bağımlılık PR'larının tek tek değerlendirilmesi; ana sürüm geçişleri ayrı iş.
- İki küme (OCPA + OCPB) aynı PostgreSQL'e bağlanacaksa küme kimliği (isteğe bağlı iş; bugün engel yok).

**Uzun vade:**
- Çok pod 1 → 2 geçişi (ayrı commit + `helm upgrade`, ön koşullar P1–P5).
- k6 için sırsız ayrı çalıştırıcı.

## 8. Zaman aşımı / sonsuz döngü denetimi

Kullanıcı kuralı: "zaman aşımsız istek ve sonsuz döngü olmamalı." Bu kapıda değişen kod bu gözle ayrıca tarandı.

- **Bu kapıda eklenen sınırlar:**
  - `/check` DNS çözümlemesi ≤ 4 sn, sınırlı havuz (16), dolu → 503;
  - nöbet rutini yönetici panosu kilit beklemesi ≤ 2,5 sn, başarısız hesap 10 sn geri çekilme;
  - PQC toplu tarama sorguları 15 sn, nabız taraması okumaları 10 sn;
  - PQ prob bekçisi iptal edilen işleri kuyruktan atar;
  - titreşim özeti yeniden denemesi 6 turla, nöbet hatırlatması imleci sayfalı.
- **Arka uç:** bütün dış çağrılarda bağlantı ve okuma zaman aşımı + bayt tavanı var; kapanışta ortak `ShutdownDeadline`.
- **İstemci:** her istek sınırlı (okuma 90 sn, yazma 120 sn, yükleme 300 sn; uzun uçlar adlandırılmış sabitlerle);
  `timeoutMs: 0` yasak, kaynak kapısı (`clientTimeoutGate`) yeşil.
- **Yük altında (G8):** 30 sn boyunca 5 752 istekte zaman aşımı 0.
- **Sonuç:** bilinen zaman aşımsız istek ya da sınırsız döngü yok.
