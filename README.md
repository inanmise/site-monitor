<img src="branding/assets/logo-ok-512.png" width="200" alt="SiteMonitor logosu">

# SiteMonitor

SiteMonitor; web sitelerini, sunucuları, sertifikaları, alan adlarını, DNS kayıtlarını, sentetik
senaryoları, veritabanı sorgularını ve zamanlanmış işleri tek yerden izleyen, sorun bulunduğunda
doğru takıma, doğru kanaldan ve doğru seviyede haber veren kurumsal bir izleme platformudur.

- **Tek dağıtım birimi:** Spring Boot (Java 25) arka ucu, React 19 tek sayfa uygulamasını (SPA)
  kendi jar'ı içinden sunar. Kayıt sistemi PostgreSQL'dir.
- **Takım odaklı:** Her izleme, alarm ve bildirim bir takıma aittir; kapsam, yetki ve alıcılar
  takıma göre belirlenir.
- **Çok replikaya hazır:** Aynı imaj birden çok pod'da koşabilir; alarm kararları tek pod'da
  verilir, işler tek sefer çalışır, bildirim çift gitmez.
- **İki dilli arayüz:** Türkçe / İngilizce (varsayılan İngilizce), sekiz tema, telefon ve tablette
  tam kullanılabilir.

Geçerli sürüm her zaman [`VERSION`](VERSION) dosyasındadır. Bu depo kuruma özel, dahili bir
projedir (bkz. [Lisans](#lisans)).

---

## İçindekiler

- [Özellikler](#özellikler)
  - [İzleme türleri](#i̇zleme-türleri)
  - [Sertifikalar ve kuantum geçişi](#sertifikalar-ve-kuantum-geçişi)
  - [Alarmlar, bildirimler, eskalasyon, nöbet ve 7/24](#alarmlar-bildirimler-eskalasyon-nöbet-ve-724)
  - [Olaylar, raporlar ve panolar](#olaylar-raporlar-ve-panolar)
  - [Yönetim ve güvenlik](#yönetim-ve-güvenlik)
  - [İşletim ve gözlemlenebilirlik](#i̇şletim-ve-gözlemlenebilirlik)
- [Mimari](#mimari)
- [Teknoloji yığını](#teknoloji-yığını)
- [Depo yapısı](#depo-yapısı)
- [Yerel geliştirme](#yerel-geliştirme)
- [Test](#test)
- [Yapılandırma](#yapılandırma)
- [Dağıtım](#dağıtım)
- [Gözlemlenebilirlik](#gözlemlenebilirlik)
- [Güvenlik](#güvenlik)
- [Sürümleme ve yayın](#sürümleme-ve-yayın)
- [Doküman dizini](#doküman-dizini)
- [Sorun giderme](#sorun-giderme)
- [Lisans](#lisans)

---

## Özellikler

### İzleme türleri

SiteMonitor on iki izleme türünü ve envantere bağlı bir erişilebilirlik taramasını destekler.
Her türün kendi sayfası, kartları, kontrol geçmişi, değişiklik geçmişi ve alarm görünümü vardır;
çoğunda uçtan uca tanılama penceresi de bulunur.

| Tür | Ne denetler |
|---|---|
| **Sertifika (SSL/TLS)** | Envanterdeki uç noktaların sertifikası: bitiş süresi, zincir, OCSP/CRL iptal durumu, ana bilgisayar adı, TLS sürümü ve şifre takımı, HSTS. Eşikler katmana (tier) göre ayarlanır. |
| **Alan adı** | RDAP (gerekirse WHOIS) ile kayıt bitiş tarihi, kayıt kuruluşu, EPP durumları, transfer kilidi, DNSSEC ve kara liste durumu. |
| **HTTP / Website** | Durum kodu, yanıt süresi, yönlendirmeler; isteğe bağlı POST gövdesi, Basic auth, özel başlıklar, JSON / başlık / son adres doğrulama kuralları ve yavaş yanıt alarmı. |
| **Ping** | ICMP erişilebilirlik ve gecikme (IPv4 / IPv6). |
| **Port** | TCP ya da HTTP üzerinden bir portun açık ve yanıt verir olması. |
| **DNS** | Kayıt değeri, beklenen değer (CIDR aralığı dahil), değişiklik / rotasyon tespiti, çözümleyiciler arası tutarlılık. |
| **Keyword** | Sayfa içeriğinde metin / düzenli ifade kuralları (VE / VEYA), CSS ya da JSON yolu kapsamı, sayfa boyutu ve içerik değişikliği. |
| **Sayfa bütünlüğü** | Sayfanın ve bağlı kaynaklarının (görsel, betik, stil, bağlantı) kırık olup olmadığı; istek üzerine ayrıntılı kaynak analizi (A–F notu, öneriler, bütçe, görsel optimizasyon aracı, tüm site taraması). |
| **Sayfa hızı** | Yük süresi, ilk bayta kadar geçen süre, sayfa ağırlığı, istek sayısı, tür bütçeleri, büyüme alarmı ve şelale görünümü. |
| **Sentetik (k6)** | k6 senaryoları (imajda k6 v2.4.0); hazır şablonlar, sürümlü betikler, şifreli gizli ortam değişkenleri. |
| **Veritabanı sorgusu** | PostgreSQL, SQL Server ve Oracle üzerinde salt okunur bir SELECT; eşikler, önceki çalıştırmaya göre değişim, anomali ve donmuş değer kuralları. |
| **Nabız (zamanlanmış iş)** | Zamanlanmış işlerin SiteMonitor'e sinyal göndermesi; geç kalan, hata veren ya da süresini aşan iş için alarm. |
| **Erişilebilirlik** | Envanterdeki uç noktalar için saatlik HTTP erişilebilirlik taraması. |

Ortak yetenekler:

- **Teyit ve iyileşme:** Bir hata, alarm açılmadan önce yapılandırılan sayıda yeniden denenir;
  iyileşme de art arda sağlıklı sonuçla doğrulanır.
- **Toplu ağ kesintisi algılama:** Bir taramanın büyük bölümü ağ hatasıyla düşerse tek tek
  alarmlar yerine tek bir kesinti kaydı ve yönetici bildirimi oluşturulur.
- **Dinamik taban:** Yanıt süresi için öğrenilen bant (isteğe bağlı, izleme başına).
- **Zamanlama:** Kontrol aralığı; sentetik, sayfa hızı, veritabanı sorgusu ve nabız türlerinde
  ayrıca cron, izinli / yasaklı zaman pencereleri ve resmî tatiller.
- **Diğer:** Bakım pencereleri, zamanlı duraklatma, toplu düzenleme, CSV içe / dışa aktarım,
  favoriler ve kaydedilmiş görünümler.
- **"Şimdi kontrol et"** hiçbir zaman yeni alarm açmaz; yalnızca açık bir alarmı kapatabilir.
- **İsteğe bağlı dağıtık kontroller:** Etkinleştirildiğinde kontroller tüm pod'lara dağıtılır,
  değerlendirme yine tek pod'da yapılır (varsayılan kapalı).

### Sertifikalar ve kuantum geçişi

- **Sertifika envanteri:** Katman (tier), birincil ve ikincil sorumlu takım, isteğe bağlı vekil
  sunucu (proxy) üzerinden kontrol, beklenen parmak izi, yenileme planı.
- **Yüklenen sertifikalar:** Ağ uç noktası olmayan sertifikalar (JKS, PKCS#12, PEM) dosyadan
  izlenir. **Özel anahtar ve keystore parolası tarayıcıdan çıkmaz;** sunucuya yalnızca açık
  sertifikalar gider. Sürüm geçmişi ve tarayıcı tarzı hiyerarşi görünümü vardır.
- **Yenileme tavsiyesi ve öngörü:** Bitiş takvimi, "bugün başlanması gereken" işler, yenileme
  planları, ara sertifika bitiş bildirimi.
- **Sağlık ve not:** Sertifika sağlık kontrol listesi, A+–F TLS yapılandırma notu (protokoller,
  şifre takımları, OCSP stapling, HSTS, anahtar boyu) ve not düşüşü bildirimi.
- **Kripto envanteri ve zayıf algoritmalar.**
- **Kuantum geçişi (PQC):** Chrome'un 15 Mart 2027 tarihli ECDSA P-256 CA kuralına göre etkilenen
  sertifikalar, TLS 1.3 ve hibrit kuantum dirençli anahtar değişimi ölçümü, hazırlık seviyesi,
  takım puanı, toplu tarama, tedarikçi sunucu takibi, CycloneDX 1.6 CBOM dışa aktarımı ve
  yönetici sunumu.
- **Herkese açık SSL denetleyici:** Oturum açmadan kullanılabilen `/check` sayfası (ayarla
  kapatılabilir).

### Alarmlar, bildirimler, eskalasyon, nöbet ve 7/24

- **Kanallar:** E-posta, Microsoft Teams (klasik ve Workflows) ve Slack webhook'u, kişisel push
  bildirimi (kurumsal bildirim API'si üzerinden). Her karar `notification_logs` tablosunda iz
  bırakır; gönderilmeyen bir bildirim nedenini söyler.
- **Yönlendirme:** Alarm yalnızca sahibi olan takım(lar)a gider: takım adresi ya da bildirim
  grubu, seviyeye göre eskalasyon kişileri, nöbetçi. Başka takımın kişileri asla eklenmez.
- **Eskalasyon:** Seviye tabanlı kişiler, onaylanmayan alarm için zamanlı eskalasyon adımları,
  sınırlı süreli onay (süre dolunca hatırlatma), otomatik seviye yükseltme ve kimseye ulaşmayan
  alarm için güvenlik ağı.
- **Gürültü kontrolü:** Takım bazlı alarm fırtınası gruplaması, sessiz saatler ve özet e-postası,
  çırpınma (flap) freni, gürültü analizi ve geri-test.
- **Nöbet:** Günlük / haftalık nöbet çizelgesi, istisnalar, haftalık nöbet bildirimi, kişisel nöbet
  takvimi (.ics) ve başlangıç hatırlatması.
- **Alarm iletimi:** Bir takım, seçtiği izlemelerin alarmlarını başka bir takıma ya da kişilere de
  iletebilir.
- **7/24 izleme ekibi:** Arama konsolu, arama kayıtları, kapsam görünümü ve ayrı 7/24 bildirim
  grupları.
- **Merkezi alarm akışı:** Kurumun merkezi izleme sistemi için kolon biçiminde (JSON / CSV) açık
  alarm akışı; IP izin listesi, hız sınırı ve tam çağrı günlüğü ile.

### Olaylar, raporlar ve panolar

- **Olaylar ve alarm geçmişi:** Açık alarmların anlık durumu, MTTA / MTTR, kesinti takvimi,
  toplu onay / kapatma, dışa aktarım.
- **Olay ve hata geçmişi:** Olay kayıtları, postmortem şablonu, aksiyon takibi ve hatırlatması,
  e-posta bildirimi.
- **Raporlar:** Haftalık takım raporları (e-posta bağlantısıyla onay), aylık yönetici özeti,
  kanal teknik hata raporları (PDF, PO onayı), haftalık erişilebilirlik e-postası, aylık sertifika
  envanter raporu.
- **Panolar:** Sertifika panosu, izleme panosu, kişisel pano ve TV / duvar ekranı kipi,
  istatistikler, durum sayfası, veri kalitesi puanı.
- **Takım işleri:** Nöbet rutinleri (günlük / haftalık / aylık kontrol listesi), takım ve kişisel
  hatırlatmalar, etkinlik günlüğü, gelen kutusu ve "Bana düşenler".

### Yönetim ve güvenlik

- Kendi kimlik doğrulama katmanı, tek aktif oturum, kademeli hesap kilitleme, "beni hatırla".
- LDAP / Active Directory ile giriş, rol eşleme ve gece AD hesap eşitlemesi; push ya da e-posta
  ile tek kullanımlık kodla giriş; kullanıcı adı ön eki kuralı; pasif hesaplar.
- Rol + kaynak bazlı izin matrisi, takım kapsamı, takımlar arası erişim paylaşımı, opak
  kullanıcı kimlikleri.
- Sistem bakım kipi, izleme değişiklik geçmişi, hash zincirli denetim günlüğü, gizli anahtar döndürme,
  veri saklama (retention) politikaları, salt okunur SQL Playground.

Ayrıntılar: [Güvenlik](#güvenlik).

### İşletim ve gözlemlenebilirlik

- Sistem Sağlığı ekranı (küme, zamanlayıcı, kilitler, veritabanı büyümesi, SMTP, push), sistem
  metrikleri sayfası ve uygulamanın kendini izlemesi (watchdog).
- Prometheus metrikleri ve Ayarlar'dan indirilebilen Grafana panosu.
- OpenTelemetry izleme, istek kimliği her log satırında, prod'da JSON log.
- Sürüm ve dağıtım geçmişi, yayın notları.

Ayrıntılar: [Gözlemlenebilirlik](#gözlemlenebilirlik).

---

## Mimari

```mermaid
flowchart LR
    B["Tarayıcı<br/>React SPA"] -->|"HTTPS /api"| APP

    subgraph APP["SiteMonitor pod'u (aynı imaj, 1..N replika)"]
        API["REST API<br/>kimlik doğrulama + yetki"]
        SCH["Zamanlayıcı<br/>tarama lideri, küme kilitleri"]
        CHK["Kontrol motorları<br/>TLS, HTTP, DNS, ping, k6, SQL"]
        NOT["Bildirim<br/>e-posta, webhook, push"]
    end

    APP <-->|"JDBC"| DB[("PostgreSQL")]
    CHK --> T["İzlenen hedefler"]
    NOT --> OUT["SMTP, Teams / Slack,<br/>push API"]
    PROM["Prometheus"] -->|"/metrics, /metrics/sitemonitor"| APP
    JOB["Zamanlanmış işler"] -->|"/api/public/heartbeat"| APP
```

**Temel kararlar**

- **Tek dağıtım birimi.** Frontend derlemesi (`frontend/dist`) imajda arka ucun yanında durur ve
  Spring Boot tarafından statik içerik olarak sunulur. Ayrı bir web sunucusu yoktur.
- **PostgreSQL kayıt sistemidir.** Testlerde H2 kullanılır; prod yalnızca PostgreSQL'dir.
- **Göç aracı (Flyway / Liquibase) yoktur.** Şema, Hibernate `ddl-auto=update` ve açılışta
  çalışan idempotent şema yamalarıyla ilerler. Büyük tablolara indeksler, trafik kabul edildikten
  sonra `CREATE INDEX CONCURRENTLY` ile arka planda kurulur.
- **Spring Security filtre zinciri yoktur.** `/api/**` özel bir interceptor ile korunur; Spring
  Security'den yalnızca BCrypt kullanılır.
- **Zaman:** Zaman damgaları UTC saklanır; gün ve ay sınırları Europe/Istanbul'a göre hesaplanır.

**Çok replika güvenliği (özet)**

Aynı imaj birden çok pod'da koşabilir. Bunu güvenli kılan mekanizmalar:

| Mekanizma | Ne sağlar |
|---|---|
| **Tarama lideri kirası** | İzleme taramaları ve tüm alarm kararları tek pod'da (kira sahibi) verilir. Kira kendi iş parçacığında yenilenir; lider düşerse başka pod devralır. Takipçi pod'a gelen "Şimdi kontrol et" sonucu lidere iletilir. |
| **Yenilenen zamanlayıcı kilitleri ve küme turları** | Raporlar, temizlik, sertifika taramaları gibi işler kümede tek kez çalışır; kilidini kaybeden iş sonuç yazmaz. |
| **Önce talep, sonra yan etki** | E-posta, push, webhook gibi her yan etkiden önce paylaşılan satır koşullu bir UPDATE ile talep edilir; çift gönderim olmaz, yarıda kalan talebin bir son durumu vardır. |
| **Önbellek veri yolu (cache bus)** | Bir pod'da temizlenen önbellek, `cache_bus` tablosu üzerinden ~2 sn içinde diğer pod'larda da geçersiz kılınır. |
| **JDBC oturumları** | Oturumlar Spring Session JDBC ile veritabanında tutulur; bir isteğin hangi pod'a düştüğü önemli değildir. Birden çok replikada zorunludur. |
| **Kümede ortak güvenlik sınırları** | Giriş ve kötüye kullanım sınırları veritabanında sayılır; pod sayısı sınırı katlamaz. |

Prod varsayılanı tek replikadır (`replicaCount: 1`); staging iki sabit replikayla koşar. Tek
replikadan ikiye geçiş, sürüm değişikliğinden ayrı, kendi adımıdır (bkz.
[Dağıtım](#dağıtım)). Ayrıntılı işletim notları: [`docs/RUNBOOK.md`](docs/RUNBOOK.md) "Çok pod"
bölümü.

---

## Teknoloji yığını

| Katman | Teknoloji | Sürüm |
|---|---|---|
| Dil / çalışma ortamı | Java (Temurin / Zulu) | 25 |
| Arka uç çatısı | Spring Boot (Web MVC, Data JPA, Validation, Actuator, Mail, Cache) | 4.2.0 |
| Oturum | Spring Session JDBC | Spring Boot ile |
| Veritabanı | PostgreSQL (CI'da 16) | — |
| Kriptografi | BouncyCastle (`bcprov` / `bcpkix`) | 1.87 |
| Önbellek | Caffeine | Spring Boot ile |
| PDF | Apache PDFBox | 3.0.8 |
| SQL ayrıştırma (DB sorgu izleme) | JSqlParser | 5.4 |
| DNS | dnsjava | 3.7.1 |
| HTML ayrıştırma | jsoup | 1.24.1 |
| Güvenli düzenli ifade | RE2/J | 1.9 |
| Markdown | commonmark-java | 0.33.0 |
| JDBC sürücüleri (DB sorgu izleme) | PostgreSQL, Oracle (ojdbc11), Microsoft SQL Server | Spring Boot ile |
| Metrik ve izleme | Micrometer + Prometheus, Micrometer Tracing + OpenTelemetry OTLP | Spring Boot ile |
| Kod üretimi | Lombok | 1.18.48 |
| Ön yüz | React / React DOM | ^19.3.1 |
| Derleme | Vite | ^8.4.1 |
| Stil / bileşenler | Tailwind CSS, shadcn/ui (Radix) | ^4.3.3 / radix-ui ^1.8.3 |
| Grafik | Recharts | ^3.11.3 |
| Simgeler | lucide-react | ^1.88.0 |
| PDF / Excel (tarayıcıda) | jsPDF, fflate | ^4.2.1 / ^0.8.4 |
| Birim test (ön yüz) | Vitest, Testing Library, jsdom | ^5.1.0 / — / ^31.0.1 |
| Uçtan uca test | Playwright (Chromium) | ^1.65.2 |
| Lint | ESLint | ^9.39.5 |
| Node.js | Node (Docker ve CI) | 26 |
| Sentetik izleme | k6 (imaja gömülü) | 2.4.0 |
| Paketleme | Docker (çok aşamalı, Temurin 25 JRE Alpine), Helm 3 | — |

Sürümler [`backend/pom.xml`](backend/pom.xml), [`frontend/package.json`](frontend/package.json) ve
[`Dockerfile`](Dockerfile)'dan alınmıştır; çelişki olursa bu dosyalar esastır.

---

## Depo yapısı

```text
.
├── backend/                  Spring Boot uygulaması (Maven, Java 25)
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/sitemonitor/
│       │   ├── config/       interceptor, filtreler, web / executor / oturum yapılandırması
│       │   ├── controller/   REST uçları
│       │   ├── service/      iş mantığı, kontrol motorları, zamanlayıcı, bildirim, raporlar
│       │   ├── model/  repository/  dto/  util/
│       ├── main/resources/   application*.properties, logback-spring.xml, e-posta ve rapor varlıkları
│       └── test/             JUnit testleri (H2; PostgreSQL ve k6 testleri ayrı profillerde)
├── frontend/                 React SPA (Vite)
│   ├── src/                  App.jsx, components/, pages/, api/client.js, i18n/ (tr.js, en.js), utils/
│   ├── src/test/             Vitest testleri
│   ├── e2e/                  Playwright testleri (e2e/live/ = gerçek arka uca karşı, isteğe bağlı)
│   ├── public/               statik dosyalar (favicon, boot-guard.js, kılavuz PDF'leri)
│   └── docs/                 SHADCN.md, RESPONSIVE.md
├── helm/site-monitor/        Helm chart; environments/ altında develop, release, master değerleri
├── k8s/                      ESKİ ham manifestler (bakımsız, yalnız başvuru için)
├── docs/                     RUNBOOK, prod dağıtım listesi, retention politikası, yayın dizini
├── scripts/                  imaj oluşturma, duman testi, Helm ve çok pod denetimleri, CI yardımcıları
├── perf/                     k6 duman yük testi
├── branding/                 logo ve marka varlıkları
├── Dockerfile                çok aşamalı imaj (frontend → backend → çalışma zamanı)
├── docker-compose.yml        yerel imaj denemesi (uygulama + PostgreSQL)
├── start-local.ps1           Windows: paketlenmiş jar'ı .env ile başlatır
├── VERSION                   tek sürüm kaynağı
└── CHANGELOG.md, TESTING.md, WHITEPAPER.md, WHITEPAPER.en.md, CLAUDE.md
```

---

## Yerel geliştirme

### Ön koşullar

| Araç | Not |
|---|---|
| JDK 25 | Temurin ya da Zulu |
| Maven 3.9+ | Arka uç derlemesi ve testleri |
| Node.js 26 ve npm | Docker ve CI ile aynı ana sürüm |
| PostgreSQL | Yerel ya da uzak, boş bir veritabanı |
| k6 2.x (isteğe bağlı) | Yalnızca sentetik izlemeleri yerelde koşturmak için; 2.0'dan eski sürümler desteklenmez |
| Docker (isteğe bağlı) | İmajı yerelde denemek için |

### 1. Veritabanı

Boş bir veritabanı ve kullanıcı oluşturun (adlar örnektir; yerel profilin varsayılanları
`certmonitor`dır):

```sql
CREATE USER certmonitor WITH PASSWORD '<yerel-parola>';
CREATE DATABASE certmonitor OWNER certmonitor;
```

Tablolar ilk açılışta otomatik oluşturulur; ayrıca göç adımı yoktur.

### 2. Ortam dosyası

```bash
cp .env.example .env
```

`.env` dosyasını düzenleyin. Bu dosya git'e girmez; gerçek parola ve anahtarları yalnızca orada
tutun. Yerel çalışma için en azından veritabanı (`DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`,
`DB_PASSWORD`) ve ilk yönetici (`SITE_MONITOR_USERNAME`, `SITE_MONITOR_PASSWORD`) değerlerine bakın.

`.env` dosyasını `start-local.ps1` ve `docker-compose` okur; `mvn spring-boot:run` okumaz. Maven ile
çalıştırırken değişkenleri kabukta (ya da IDE çalıştırma ayarında) verin.

### 3. Arka uç

`local-pg` profili, veritabanı bağlantısını `DB_*` değişkenlerinden alır ve derlenmiş
`frontend/dist` klasörünü de sunar:

```bash
cd backend
SPRING_PROFILES_ACTIVE=local-pg DB_PASSWORD='<yerel-parola>' mvn spring-boot:run
```

PowerShell'de:

```powershell
cd backend
$env:SPRING_PROFILES_ACTIVE = "local-pg"; $env:DB_PASSWORD = "<yerel-parola>"
mvn spring-boot:run
```

Arka uç **http://localhost:8080** adresinde açılır. Sağlık ucu: `http://localhost:8080/health`.

Profil seçilmezse varsayılan profil kullanılır; o profil veritabanını `DB_URL` ile alır ve
kullanıcı adı / parola için Spring'in standart `SPRING_DATASOURCE_USERNAME` /
`SPRING_DATASOURCE_PASSWORD` değişkenlerini bekler.

### 4. Ön yüz

```bash
cd frontend
npm install
npm run dev
```

Vite geliştirme sunucusu **http://localhost:5173** adresinde açılır ve `/api` ile `/metrics`
isteklerini `http://localhost:8080`'e yönlendirir. Arayüz kodunu değiştirirken bu adresi
kullanın.

Tek portta (8080) arka ucun sunduğu arayüzü görmek için önce ön yüzü derleyin:

```bash
cd frontend
npm run build      # frontend/dist üretir, VERSION dosyasını gömer
```

### 5. Tam yığın, Windows

[`start-local.ps1`](start-local.ps1), `.env` dosyasını okuyup değerleri JVM'e aktarır, `8080`
portunu tutan süreci durdurur, `backend/target` altındaki en yeni jar'ı başlatır ve
`/health` UP olana kadar bekler. Günlükler `backend\app.log` ve `backend\app-err.log` dosyalarına
yazılır. Betik Java yolunu sabit kullanır (`C:\Program Files\Zulu\zulu-25\bin\java.exe`); farklı
bir JDK kullanıyorsanız betiği uyarlayın.

```powershell
mvn -f backend/pom.xml package -DskipTests   # jar'ı üretir (betik eski jar'ı çalıştırmasın)
cd frontend; npm run build; cd ..
.\start-local.ps1
```

`start-backend.bat` ve `start-frontend.bat` daha basit, yerel yollara bağlı kısayollardır.

### 6. Docker ile deneme

```bash
docker compose up -d --build     # ya da: docker-compose up -d --build
```

[`docker-compose.yml`](docker-compose.yml) uygulamayı ve bir PostgreSQL 16 servisini birlikte
başlatır. Önce `.env` dosyasını oluşturun (`cp .env.example .env`) ve en azından `DB_PASSWORD` ile
yönetici parolasını değiştirin; `DB_PASSWORD` verilmezse Compose başlamaz.

- `DB_NAME`, `DB_USER` ve `DB_PASSWORD` hem veritabanını kurar hem de uygulamanın bağlantısını
  verir. `.env` içindeki `DB_HOST` / `DB_PORT` burada kullanılmaz; uygulama her zaman Compose'daki
  veritabanına bağlanır.
- Veritabanı portu ana makineye açılmaz, yerelde çalışan bir PostgreSQL ile çakışmaz.
- Veriler `pgdata` adlı Docker biriminde kalır; `docker compose down --volumes` birimi de siler.
- Kök dosya sistemi salt okunurdur; dosya günlükleri `/tmp/logs` altına yazılır.

Uygulama `http://localhost:8080` adresinden açılır. İlk derleme birkaç dakika sürer.

### 7. İlk giriş

- **Prod dışı profiller:** İlk yönetici hesabı `SITE_MONITOR_USERNAME` / `SITE_MONITOR_PASSWORD`
  değerlerinden oluşturulur. Ayarlanmazsa `application.properties` içindeki yerel geliştirme
  varsayılanları kullanılır; paylaşılan hiçbir ortamda bunları bırakmayın.
- **Prod profili:** İlk yönetici `ADMIN_USERNAME` (varsayılan `admin`) / `ADMIN_PASSWORD`
  değerlerinden gelir; Helm'de `secret.adminUsername` / `secret.adminPassword`.
- Parola boş ya da bilinen bir yer tutucu ise (ör. `.env.example` içindeki) ilk girişte parola
  değiştirilmesi zorunludur. Parola 6–64 karakter olmalıdır.
- Arayüzün varsayılan dili İngilizcedir; arayüzden Türkçeye geçilebilir ve seçim saklanır.

---

## Test

Ayrıntılı test stratejisi: [`TESTING.md`](TESTING.md).

### Arka uç

```bash
cd backend
mvn -B clean verify                              # CI'ın koştuğu tam doğrulama (testler + Jacoco)
mvn test                                         # yalnız testler; rapor target/site/jacoco/index.html
mvn -Dtest=SchedulerServiceTest test             # tek sınıf
mvn -Dtest=SchedulerServiceTest#methodName test  # tek metot
mvn package -DskipTests                          # yalnız jar (target/*.jar)
```

İsteğe bağlı profiller (varsayılan koşuda atlanır):

```bash
# Gerçek PostgreSQL entegrasyon testleri — BOŞ bir veritabanı gerekir
IT_DB_URL=jdbc:postgresql://localhost:5432/<bos-db> IT_DB_USER=<kullanici> IT_DB_PASSWORD=<parola> \
  mvn -B -Ppostgres-it test

# Gerçek k6 ikilisiyle sözleşme testleri
K6_BIN=/yol/k6 mvn -B -Pk6-real test

# OWASP bağımlılık taraması
mvn -B -Psecurity dependency-check:check
```

### Ön yüz

```bash
cd frontend
npm run test                                # Vitest, tek koşu (CI ile aynı)
npm run test:watch                          # izleme kipi
npm run test:coverage                       # kapsam raporu: coverage/index.html
npx vitest run src/test/Nav.test.jsx        # tek dosya
npm run lint                                # ESLint
```

Uçtan uca testler Playwright ile Chromium'da koşar. Testler kendi Vite sunucusunu
`127.0.0.1:5174`'te açar (5173'teki geliştirme sunucunuza dokunmaz) ve API'yi taklit eder:

```bash
cd frontend
npx playwright install chromium   # ilk kez
npm run test:e2e
npm run test:e2e:ui               # etkileşimli arayüz
```

Gerçek arka uca karşı koşan "canlı" testler isteğe bağlıdır ve ayrı bir yapılandırma kullanır
(`E2E_LIVE=1`, `playwright.live.config.js`, `e2e/live/`). CI bunları koşmaz.

### Duman ve performans

```bash
pwsh ./scripts/smoke.ps1 -BaseUrl http://localhost:8080
k6 run -e BASE_URL=http://localhost:8080 ./perf/k6-smoke.js     # 50 sanal kullanıcı × 30 sn
bash scripts/helm-template-check.sh                              # Helm render denetimleri
```

Çok pod duman testi (`scripts/multipod-smoke.sh`) ve çift iş dedektörü
(`scripts/multipod-dup-check.sql`) için kullanım: [`docs/RUNBOOK.md`](docs/RUNBOOK.md) "Çok pod".

### CI

[`.github/workflows/`](.github/workflows) altındaki iş akışları:

| İş akışı | Ne yapar |
|---|---|
| `ci.yml` | Arka uç `mvn -B clean verify` (Java 25); boş PostgreSQL 16'ya karşı `postgres-it`; gerçek k6 sözleşme testleri; ön yüz lint + derleme + `npm audit`; Vitest 4 parça + birleştirilmiş kapsam eşiği; Playwright 4 parça; Helm lint ve render denetimleri; imaj varlık denetimi. |
| `docker-build.yml` | `develop` ve `release/**` dallarında imaj derleme, Trivy güvenlik kapısı, imaj açılış testi. |
| `release.yml` | `main`'e gelen commit için CI'ı bekler, sürümü artırır, imajı derler ve tarar, yayımlar (bkz. [Sürümleme ve yayın](#sürümleme-ve-yayın)). |
| `image-boot-test.yml` | Yayımlanan imajı Helm'deki gibi (salt okunur kök, prod profili) PostgreSQL'e karşı açar ve denetler. |
| `dependency-check.yml` | Haftada iki kez OWASP bağımlılık taraması. |

---

## Yapılandırma

Tüm ayarlar `application*.properties` anahtarlarıdır ve ortam değişkenleriyle ezilir.

### Profiller

| Profil | Kullanım |
|---|---|
| (varsayılan) | Geliştirme eğilimli: bellek içi oturum, geliştirme CORS adresleri, metin log, `DB_URL`. |
| `local-pg` | Yerel PostgreSQL (`DB_*`), `../frontend/dist`'i 8080'den sunar. |
| `prod` | JDBC oturum, güvenli ve `SameSite=Strict` çerezler, JSON log, `/var/log/site-monitor`. Gizli anahtar yoksa açılmaz. |

### Ortam değişkenleri

Sık kullanılanlar aşağıdadır. Tam liste ve açıklamalar için
[`application.properties`](backend/src/main/resources/application.properties) ve
[`.env.example`](.env.example)'a bakın.

**Veritabanı**

| Değişken | Varsayılan | Açıklama |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | — | `local-pg` ya da `prod` |
| `DB_URL` | `jdbc:postgresql://localhost:5432/certmonitor` | Yalnız varsayılan profil |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | `certmonitor` adları | `local-pg` ve `prod` profilleri |
| `DB_POOL_MAX`, `DB_POOL_MIN` | 25 / 10 | Hikari havuzu (Helm'de 25 / 5) |
| `DB_SOCKET_TIMEOUT_SECONDS` | 1800 | JDBC soket zaman aşımı |

**Kimlik ve gizli değerler**

| Değişken | Açıklama |
|---|---|
| `SITE_MONITOR_USERNAME`, `SITE_MONITOR_PASSWORD` | İlk yönetici (prod dışı profiller) |
| `ADMIN_USERNAME`, `ADMIN_PASSWORD` | İlk yönetici (`prod` profili) |
| `SITE_MONITOR_SECRET_KEY` | Veritabanında saklanan gizli değerleri (SMTP / LDAP parolaları, izleme başlıkları, k6 gizli değişkenleri vb.) AES-GCM ile şifreler. Prod'da zorunludur; yeni kurulumda en az 32 rastgele karakter. **Kurulduktan sonra değiştirilmez** (bkz. döndürme). |
| `SITE_MONITOR_SECRET_KEY_PREVIOUS` | Anahtar döndürme sırasında yalnız çözme için eski anahtar |
| `SPRING_SESSION_STORE_TYPE` | `memory` (varsayılan) ya da `jdbc` (prod; birden çok replikada zorunlu) |

**E-posta ve adresler**

| Değişken | Varsayılan | Açıklama |
|---|---|---|
| `SITE_MONITOR_EMAIL_ENABLED` | `false` | E-posta gönderimini açar |
| `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT` | `smtp.gmail.com` / 587 | SMTP sunucusu (STARTTLS) |
| `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD` | — | SMTP kimlik bilgisi |
| `SITE_MONITOR_EMAIL_FROM` | `noreply@sitemonitor` | Gönderen adresi |
| `SYSTEM_ADMIN_EMAIL` | — | Sistem uyarılarının alıcısı |
| `APP_BASE_URL` | `http://localhost:5173` | E-postalardaki bağlantıların dış adresi |
| `CORS_ALLOWED_ORIGINS` | yerel geliştirme adresleri | İzin verilen kökenler (prod'da boş) |

**Ağ ve kontroller**

| Değişken | Açıklama |
|---|---|
| `HTTP_PROXY_HOST`, `HTTP_PROXY_PORT`, `HTTP_PROXY_USER`, `HTTP_PROXY_PASS` | Dışa giden vekil sunucu (OCSP / CRL / RDAP dahil) |
| `NO_PROXY` | Vekil sunucu kullanılmayacak sonekler |
| `TRUST_CA_BUNDLE_PEM` | Kurumsal kök sertifikalar (SSL denetimi yapan vekiller için) |
| `TLS_MODE` | `browser` (varsayılan, WAF dostu el sıkışma) ya da `default` |
| `SCHEDULER_CRON` | Saatlik sertifika taraması (`0 0 * * * *`) |
| `SCRIPTED_K6_BIN` | k6 ikilisinin yolu (varsayılan `k6`) |
| `PUBLIC_CHECK_ENABLED` | Herkese açık `/check` sayfası (varsayılan açık) |

**Kapasite ve kapanış**

| Değişken | Varsayılan | Açıklama |
|---|---|---|
| `SCHEDULING_POOL_SIZE` | 8 | Zamanlanmış işler havuzu |
| `EXECUTOR_CORE_SIZE`, `EXECUTOR_MAX_SIZE`, `EXECUTOR_QUEUE_CAPACITY` | 20 / 50 / 5000 | Kontrol iş havuzu (Ayarlar'dan canlı da değiştirilebilir) |
| `TOMCAT_MAX_THREADS` | 100 | HTTP iş parçacıkları |
| `JAVA_OPTS` | — | JVM seçenekleri |
| `SHUTDOWN_PHASE_TIMEOUT` | 20s | Zarif kapanış aşama süresi |

**Gözlemlenebilirlik**

| Değişken | Varsayılan | Açıklama |
|---|---|---|
| `LOG_FORMAT` | `text` (prod'da `json`) | Log biçimi |
| `LOG_JSON_FORMAT` | `ecs` | `ecs`, `logstash` ya da `gelf` |
| `LOG_LEVEL` | `DEBUG` (prod'da `INFO`) | Uygulama log seviyesi |
| `LOG_DIR` | `logs` (prod'da `/var/log/site-monitor`) | Dosya log klasörü |
| `LOG_TIMEZONE` | `Europe/Istanbul` | Log zaman damgası saat dilimi |
| `METRICS_EXPORT_TOKEN` | — | İş metrikleri ucunun Bearer belirteci (en az 32 karakter); boşsa uç kapalıdır |
| `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` | — | OTLP izleme adresi (tam `/v1/traces` URL'si); boşsa dışa aktarım yoktur |
| `MANAGEMENT_TRACING_SAMPLING_PROBABILITY` | 0.1 | İzleme örnekleme oranı |

### Çalışma zamanı ayarları

Çoğu ayar yeniden başlatma gerektirmeden arayüzden yönetilir: **Ayarlar** sekmesi (yönetici rolü).
Gruplar: Platform (genel, marka, izleme grupları, tatil takvimi, sistem bakımı, teknik hata
raporu, nöbet rutinleri, Grafana panosu, alarm akışı, k6 motoru), Görünüm (temalar), Bildirimler
(SMTP, haftalık raporlar, sertifika envanter raporu, fırtına, push, 7/24), Güvenlik (giriş
yöntemleri, giriş anomalisi, LDAP, gizli anahtar araçları), Veri (alan adı tanılama, veri saklama,
veritabanı). Gizli değer içeren bölümler ve kümeyi etkileyen anahtarlar yalnızca genel yöneticiye
açıktır.

Ortam değişkeni yalnızca açılış varsayılanıdır; arayüzden kaydedilen değer onun üzerine yazar.

---

## Dağıtım

### İmaj oluşturma

```powershell
./scripts/build-image.ps1                                  # yerel derleme
./scripts/build-image.ps1 -Registry ghcr.io/<owner> -Push  # derle ve gönder
```

```bash
./scripts/build-image.sh
./scripts/build-image.sh --registry ghcr.io/<owner> --push
```

Betikler dala göre etiket verir: `main` (ya da eski adıyla `master`) → `VERSION` + `latest`,
`release/*` → `VERSION-rc` + `staging`, `develop` → `develop-<sha>` + `develop`, diğer dallar →
`<dal>-<sha>`. Resmî prod imajı yerelde değil, `release.yml` tarafından üretilir.

İmaj; frontend derlemesi, Spring Boot jar'ı ve k6 ikilisini içerir, `appuser` (UID 1000) olarak
koşar, salt okunur kök dosya sistemiyle çalışacak biçimde hazırlanmıştır. Bir önceki sürümün
sayfa dosyaları imaja taşınır; böylece dağıtım sırasında eski ve yeni pod'lar birlikte koşarken
boş sayfa görülmez.

### Helm chart

Tek geçerli dağıtım yolu [`helm/site-monitor/`](helm/site-monitor)'dür (chart adı
`sitemonitor-chart`). Değerler katmanlıdır:

| Dosya (chart klasöründe) | Ortam |
|---|---|
| `values.yaml` | Ortak varsayılanlar |
| `environments/develop.yaml` | Geliştirme: 1 replika, e-posta kapalı, DEBUG log |
| `environments/release.yaml` | Staging: 2 sabit replika, HPA kapalı, PDB açık |
| `environments/master.yaml` | Prod: 1 replika |

Veritabanı chart'ın dışındadır (harici / yönetilen PostgreSQL); eski PostgreSQL alt chart'ı
kaldırılmıştır. Gizli değerler `secret.*` anahtarlarından ya da hazır bir Kubernetes Secret'ından
(`secret.existingSecret`) gelir. OpenShift kurulumu:
[`helm/site-monitor/docs/openshift-install.md`](helm/site-monitor/docs/openshift-install.md).

Genel biçim:

```bash
helm upgrade --install "$REL" ./helm/site-monitor --namespace "$NS" \
  -f helm/site-monitor/values.yaml \
  -f helm/site-monitor/environments/<ortam>.yaml \
  -f "$PRIVATE_VALUES" \
  --set image.tag="v${VERSION}" \
  --set secret.existingSecret="$SECRET" \
  --atomic --wait --timeout 10m
```

### Prod kuralları

Prod dağıtımının tek geçerli komutu, ön kontroller ve geri alma adımları
[`docs/PROD_DEPLOY_CHECKLIST.md`](docs/PROD_DEPLOY_CHECKLIST.md)'dedir. Öne çıkan kurallar:

- **`--reuse-values` kullanmayın.** Her değer bir dosyadan gelir; eski değerleri taşımak sapma
  yaratır.
- **`SITE_MONITOR_SECRET_KEY` değişmeden taşınmalıdır.** Değişirse veritabanındaki şifreli tüm
  değerler okunamaz hâle gelir. Anahtar döndürme yalnızca
  [`docs/RUNBOOK.md`](docs/RUNBOOK.md)'deki adımlarla, eski anahtar `secret.secretKeyPrevious`
  olarak verilerek yapılır.
- İmajı `v` önekli sürüm etiketiyle (isteğe bağlı digest ile) sabitleyin.
- Release adı değiştirilirken `--set` ile verilmiş değerler kaybolur; prod'un ihtiyaç duyduğu
  işletim değerleri (ör. vekil sunucu) ortam dosyasında olmalıdır.

### Birden çok replika

- Birden çok pod (`replicaCount > 1` ya da HPA) yalnızca JDBC oturum deposuyla mümkündür
  (`config.sessionStoreType: jdbc`); aksi hâlde `helm template` bilerek hata verir.
- Prod'da 1 → 2 replika geçişi, aynı imajla yapılan ayrı bir adımdır ve ön koşulları vardır
  (her düğümde aynı dışa erişim, veritabanı bağlantı bütçesi, PDB). Ayrıntı:
  [`docs/PROD_DEPLOY_CHECKLIST.md`](docs/PROD_DEPLOY_CHECKLIST.md) "Çok pod (1 → 2 replika)".
- Veritabanı bağlantıları: `max_connections ≥ (replika + 1) × dbPoolMax + 25`. Ayrıntı:
  [`docs/db-scaling.md`](docs/db-scaling.md).
- Birden çok pod'da `kubectl logs deploy/<ad>` yalnızca bir pod'un günlüğünü gösterir. Tüm
  pod'ları okuyun:

  ```bash
  kubectl logs -n "$NS" -l app.kubernetes.io/instance="$REL" --prefix --tail=-1
  ```

### Eski `k8s/` dizini

[`k8s/`](k8s) altındaki ham manifestler **bakımsızdır** ve yalnızca başvuru içindir; olduğu gibi
uygulandığında çalışan bir kurulum vermez. Bilinen uyumsuzluklar: [`k8s/README.md`](k8s/README.md).

---

## Gözlemlenebilirlik

| Uç / araç | Açıklama |
|---|---|
| `/health`, `/health/liveness`, `/health/readiness` | Actuator sağlık uçları (Kubernetes yoklamaları bunları kullanır). |
| `/api/public/health/db` | Dış izleyiciler için veritabanı sağlığı (bağlantı, sorgu, yazılabilirlik, havuz). DOWN'da 503 döner; ayrıntı sızdırmaz. |
| `/api/public/health/watchdog` | Uygulamanın kendini izleme durumu; doğrulanmış kritik sorunda ya da değerlendirme çok eskiyse 503. |
| `/metrics` | Prometheus biçiminde JVM, HTTP, veritabanı havuzu ve şema yama metrikleri. **Kimlik doğrulaması yoktur** — Ingress / NetScaler'da dışarıya kapatın, küme içinden kazıyın. |
| `/metrics/sitemonitor` | İş metrikleri (izlemeler, alarmlar, sertifikalar, bildirimler). `Authorization: Bearer <METRICS_EXPORT_TOKEN>` ister; belirteç tanımlı değilse 404 döner. |
| Grafana panosu | **Ayarlar → Platform → Grafana panosu** sayfasından JSON olarak indirilir (Grafana 12). Sayfa Prometheus kazıma yapılandırmasını da gösterir. |
| Sistem Sağlığı | Küme, zamanlayıcı ve kilitler, veritabanı analitiği ve büyüme öngörüsü, SMTP ve push durumu, kendini izleme (watchdog). |
| Günlükler | Her satırda istek kimliği (`X-Request-Id`); prod'da JSON (ECS), diğer profillerde metin. Dosyalar: `site-monitor.log`, `site-monitor-error.log`, `site-monitor-audit.log`. |
| İzleme (tracing) | OpenTelemetry; OTLP adresi verilirse dışa aktarılır. OpenTelemetry Java ajanı ile birlikte çalışabilir. |

Kurulum ve işletim ayrıntıları: [`docs/RUNBOOK.md`](docs/RUNBOOK.md) ("Grafana panosu ve
Prometheus", "Günlükler ve izleme", "Kendi kendini izleme") ve
[`docs/GRAFANA_SURUM_ANOTASYON.md`](docs/GRAFANA_SURUM_ANOTASYON.md).

İstek / yanıt izleme günlüğü varsayılan kapalıdır; gerektiğinde
`logging.level.com.sitemonitor.config.RequestLoggingFilter=TRACE` ile açılır ve gizli alanları
maskeler.

---

## Güvenlik

- **Kimlik doğrulama:** Oturum tabanlı (HttpOnly çerez), prod'da `Secure` ve `SameSite=Strict`.
  Parolalar BCrypt ile saklanır. Kullanıcı başına tek aktif oturum vardır; başka yerden yeni giriş
  eski oturumu sonlandırır.
- **Hesap koruması:** Kademeli geçici kilitleme, veritabanında sayılan (kümede ortak) IP başına
  giriş sınırı, bilinmeyen kullanıcı adları için aynı merdiven; kalıcı otomatik kilit yoktur.
- **Giriş yöntemleri:** Yerel hesap, LDAP / Active Directory, push ya da e-posta ile tek
  kullanımlık kod, "beni hatırla". Pasif hesaplar hiçbir yoldan giriş yapamaz.
- **Yetkilendirme:** Sistem rolleri (`USER`, `AUDIT`, `ADMIN`), kaynak bazlı izin matrisi, takım
  kapsamı ve süreli takım erişim paylaşımı. Genel yönetici dışındaki kullanıcılar diğer
  kullanıcıların sayısal kimliklerini görmez.
- **Gizli değerler:** Veritabanındaki tüm gizli değerler `SITE_MONITOR_SECRET_KEY` ile AES-GCM
  şifrelidir; anahtar döndürme desteklenir. Prod, anahtar olmadan açılmaz.
- **Dışa giden istekler:** Kontroller SSRF korumasından geçer; vekil sunucu ve kurumsal CA paketi
  desteklenir.
- **HTTP başlıkları:** Katı CSP (betiklerde `unsafe-inline` yok), `X-Frame-Options: DENY`, HSTS,
  `Referrer-Policy`, `Permissions-Policy`.
- **Sentetik betikler:** k6 betiklerinin dosya okuması varsayılan olarak engellenir; süreç
  sertleştirmesi diğer takımların gizli değerlerini korur.
- **SQL Playground:** Yalnızca genel yönetici; salt okunur işlem, hassas kolonlar maskelenir,
  her çalıştırma denetlenir.
- **Denetim izi:** Giriş, ayar ve veri değişiklikleri denetim günlüğüne (hash zinciriyle) yazılır;
  izleme değişiklik geçmişi alan bazında tutulur.
- **Tedarik zinciri:** Yayın öncesi Trivy güvenlik kapısı (düzeltmesi olan HIGH / CRITICAL bulgu
  yayını durdurur), haftada iki kez OWASP bağımlılık taraması, tüm temel imajlar digest ile
  sabitlenir.
- **Depo hijyeni:** `.env` ve gizli değer içeren dosyalar git'e girmez; `.env.example` ve
  `helm` değerlerindeki parolalar yalnızca yer tutucudur.

Güvenlik açığı bildirimi için bu depoyu yöneten takıma doğrudan başvurun; herkese açık bir kanal
kullanmayın.

---

## Sürümleme ve yayın

- **Tek sürüm kaynağı:** [`VERSION`](VERSION). Maven `${revision}` ile okur (yerel derleme
  `0.0.0-local` üretir, Docker derlemesi `VERSION`'ı geçirir); Vite derlemede gömer.
- **Otomatik artırma:** `main`'e gelen commit için `release.yml`, CI'ın aynı commit'te yeşil
  olmasını bekler ve geleneksel commit önekine göre sürümü artırır:
  `feat:` → minor, `fix:` ve diğerleri → patch, `!:` ya da `BREAKING CHANGE:` → major.
  Yalnızca `chore(release)`, `[skip ci]` ya da `ci:` commit'lerinden oluşan bir değişiklik sürüm
  çıkarmaz. `VERSION` ve `Chart.yaml` elle değiştirilmez; CI kendi `chore(release)` commit'iyle
  günceller.
- **Yayın çıktıları:** `v<VERSION>` ve `latest` imaj etiketleri (Trivy taramasından geçen imajın
  kendisi gönderilir), OCI deposuna Helm chart'ı, git etiketi ve GitHub Release.
- **Değişiklik günlüğü:** [`CHANGELOG.md`](CHANGELOG.md). Uygulama içi sürüm geçmişi
  [`docs/releases/index.json`](docs/releases/index.json)'dan gelir ve çalışma anında dış ağa
  çıkmaz.
- **Önerilen akış:** Özellik / düzeltme dalı → `main`'e PR (tam CI) → CI yeşilse aynı commit
  `main`'e alınır.

---

## Doküman dizini

| Doküman | İçerik |
|---|---|
| [`docs/RUNBOOK.md`](docs/RUNBOOK.md) | İşletim el kitabı: dağıtım, geri alma, alarm fırtınası, disk dolması, SMTP, kilitli yönetici, gizli anahtar, Grafana, günlükler, çok pod ve daha fazlası |
| [`docs/PROD_DEPLOY_CHECKLIST.md`](docs/PROD_DEPLOY_CHECKLIST.md) | Prod dağıtımının tek geçerli komutu, ön kontroller, geri alma |
| [`docs/RETENTION_POLITIKASI.md`](docs/RETENTION_POLITIKASI.md) | Veri saklama politikası (koddan üretilir) |
| [`docs/db-scaling.md`](docs/db-scaling.md) | Veritabanı büyümesi ve bağlantı bütçesi |
| [`docs/GRAFANA_SURUM_ANOTASYON.md`](docs/GRAFANA_SURUM_ANOTASYON.md) | Grafana sürüm anotasyonu |
| [`docs/DEPLOY_GECIS_PLANI.md`](docs/DEPLOY_GECIS_PLANI.md) | CertMonitor → Site Monitor ad değişikliği geçişinin tarihçesi |
| [`TESTING.md`](TESTING.md) | Test stratejisi |
| [`CHANGELOG.md`](CHANGELOG.md) | Sürüm değişiklikleri |
| [`WHITEPAPER.md`](WHITEPAPER.md) / [`WHITEPAPER.en.md`](WHITEPAPER.en.md) | Kullanıcı kılavuzu (Türkçe / İngilizce); uygulamada Yardım sekmesinde de açılır |
| [`frontend/docs/SHADCN.md`](frontend/docs/SHADCN.md) | Arayüz bileşen kuralları (shadcn/ui) |
| [`frontend/docs/RESPONSIVE.md`](frontend/docs/RESPONSIVE.md) | Telefon ve tablet yerleşim kuralları |
| [`branding/BRAND.md`](branding/BRAND.md) | Marka ve logo kuralları |
| [`helm/site-monitor/docs/openshift-install.md`](helm/site-monitor/docs/openshift-install.md) | OpenShift kurulum rehberi |
| [`k8s/README.md`](k8s/README.md) | Eski manifestlerin durumu |
| [`CLAUDE.md`](CLAUDE.md) | Mimari ve kod tabanı notları (ayrıntılı, geliştiriciler için) |

Kullanıcı kılavuzunun kaynakları `frontend/src/assets/whitepaper.md` ve
`frontend/src/assets/whitepaper.en.md`'dir; kökteki kopyalar `node scripts/sync-whitepaper.mjs`,
PDF'ler `frontend` klasöründe `npm run gen:guide-pdf` ile güncellenir.

---

## Sorun giderme

| Belirti | Olası neden ve çözüm |
|---|---|
| Arka uç kodu değişti ama uygulama eski davranıyor | `start-local.ps1` paketlenmiş jar'ı çalıştırır; `mvn test` jar'ı yeniden üretmez. Önce `mvn -f backend/pom.xml package -DskipTests`. |
| 8080'deki arayüz eski | Ön yüzü yeniden derleyin: `cd frontend && npm run build`. |
| 5173 portu meşgul | Eski bir Vite sürecini kapatıp `npm run dev`'i yeniden başlatın. |
| Prod pod'u açılırken hata verip duruyor | `SITE_MONITOR_SECRET_KEY` tanımlı değil ya da geliştirme anahtarı. Değeri Secret'a ekleyin. |
| Şifreli ayarlar (SMTP / LDAP parolası vb.) okunamıyor | Gizli anahtar değişmiş. Önceki anahtarı geri koyun ya da RUNBOOK'taki döndürme adımlarını izleyin. |
| Girişte "oturum başka yerde açık" uyarısı | Tek aktif oturum kuralı. Onaylarsanız eski oturum kapanır. |
| İki replikada kullanıcılar rastgele çıkış yapıyor | Oturum deposu `jdbc` değil. `SPRING_SESSION_STORE_TYPE=jdbc` (Helm'de varsayılan). |
| Alan adı (RDAP) kontrolleri sertifika hatasıyla düşüyor | Kurumsal SSL denetimi yapan vekil. Kök sertifikayı `TRUST_CA_BUNDLE_PEM` ya da Ayarlar'daki CA paketiyle ekleyin; `.tr` alan adları için WHOIS (port 43) erişimi gerekir. |
| Sentetik izlemeler "k6 bulunamadı" ya da "desteklenmiyor" | `SCRIPTED_K6_BIN` yolu yanlış ya da k6 2.0'dan eski. |
| `/metrics/sitemonitor` 404 dönüyor | `METRICS_EXPORT_TOKEN` tanımlı değil ya da 32 karakterden kısa. |
| Ping sonucu "ölçülemedi" | Ortam ICMP göndermeye izin vermiyor; bu sonuçlar kullanılabilirliğe sayılmaz. |
| `.properties` değerinde bozuk Türkçe karakter (`Ã¶`) | Dosyalar ISO-8859-1 okunur; ASCII dışı değerleri `\uXXXX` kaçışıyla yazın. |
| Birden çok pod'da hata log'da görünmüyor | Tüm pod'ların günlüğünü okuyun (bkz. [Birden çok replika](#birden-çok-replika)). |

Daha fazlası: [`docs/RUNBOOK.md`](docs/RUNBOOK.md).

---

## Lisans

Bu depoda bir lisans dosyası yoktur. SiteMonitor kuruma özel, dahili bir projedir; kaynak kodu
izin alınmadan kopyalanamaz, dağıtılamaz ya da kurum dışında kullanılamaz.

Üçüncü taraf bileşen notu: Veritabanı sorgu izlemenin MySQL / MariaDB bağlantıları için **MariaDB Connector/J**
(sürüm `backend/pom.xml`'de sabit) kullanılır; lisansı **LGPL-2.1**'dir. Sürücü değiştirilmeden, ayrı bir kütüphane olarak
kullanılır. GPL lisanslı MySQL Connector/J bilinçli olarak eklenmemiştir.
