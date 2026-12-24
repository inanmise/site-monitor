<img src="branding/assets/logo-ok-64.png" width="64" alt="SiteMonitor logosu">

# SiteMonitor — Hızlı Başlangıç

SiteMonitor; sertifikaları, web sitelerini ve servisleri izler (HTTP, anahtar kelime, ping, port,
DNS, alan adı, sayfa bütünlüğü, sayfa hızı, k6 sentetik senaryo, veritabanı sorgusu, nabız) ve
sorun olduğunda takımı uyarır. Bu sayfa uygulamayı yerelde birkaç dakikada açmak içindir; ayrıntılar
[README.md](README.md) dosyasındadır.

## Gereksinimler

Aşağıdaki iki yoldan birini seçin.

| Yol | Gerekenler |
|---|---|
| Docker ile deneme | Docker ve Docker Compose |
| Geliştirme | JDK 25, Maven 3.9+, Node.js 26 (npm ile), PostgreSQL |

---

## 1. Yapılandırma

```bash
cp .env.example .env
```

`.env` dosyası git'e girmez. Açın ve en azından şunları değiştirin:

```
SITE_MONITOR_USERNAME=admin
SITE_MONITOR_PASSWORD=<güçlü-bir-parola>
DB_PASSWORD=<veritabanı-parolası>
```

Paylaşılan bir ortamda `SITE_MONITOR_SECRET_KEY` değerini de verin: en az 32 rastgele karakter
(ör. `openssl rand -base64 32`). Veritabanındaki gizli değerleri şifreler; kurulduktan sonra
değiştirilmez, değişirse kayıtlı parolalar okunamaz.

---

## 2. Uygulamayı başlatma

### Seçenek A — Docker Compose (en hızlısı)

```bash
docker compose up -d --build
```

Compose, uygulamayı ve bir PostgreSQL 16 veritabanını birlikte başlatır. Veritabanı adı, kullanıcısı
ve parolası `.env` içindeki `DB_NAME`, `DB_USER`, `DB_PASSWORD` değerlerinden gelir. İlk derleme
birkaç dakika sürer.

Tarayıcıda açın: **http://localhost:8080**

Durdurmak için `docker compose down`. Veriler `pgdata` biriminde kalır; birimi de silmek için
`docker compose down --volumes`.

### Seçenek B — Geliştirme

1. Boş bir veritabanı oluşturun (adlar örnektir):

   ```sql
   CREATE USER certmonitor WITH PASSWORD '<yerel-parola>';
   CREATE DATABASE certmonitor OWNER certmonitor;
   ```

   Tablolar ilk açılışta kendiliğinden oluşur.

2. Arka uç (terminal 1). `local-pg` profili bağlantıyı `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`,
   `DB_PASSWORD` değişkenlerinden alır. `mvn spring-boot:run`, `.env` dosyasını okumaz; değerleri
   kabukta verin:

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

3. Ön yüz (terminal 2):

   ```bash
   cd frontend
   npm install
   npm run dev
   ```

Tarayıcıda açın: **http://localhost:5173** (Vite, `/api` isteklerini `:8080`'e yönlendirir).

### Seçenek C — Windows'ta tek port

[`start-local.ps1`](start-local.ps1), `.env` dosyasını okur, derlenmiş jar'ı başlatır ve `/health`
yanıt verene kadar bekler:

```powershell
mvn -f backend/pom.xml package -DskipTests
cd frontend; npm install; npm run build; cd ..
.\start-local.ps1
```

Tarayıcıda açın: **http://localhost:8080**

---

## 3. Giriş

| Alan | Değer |
|------|-------|
| Kullanıcı adı | `.env` içindeki `SITE_MONITOR_USERNAME` |
| Parola | `.env` içindeki `SITE_MONITOR_PASSWORD` |

- Bu değerler verilmezse `application.properties` içindeki yerel geliştirme varsayılanları
  kullanılır; paylaşılan hiçbir ortamda bunları bırakmayın.
- Parola boşsa ya da `.env.example` içindeki gibi bilinen bir yer tutucuysa ilk girişte parolayı
  değiştirmeniz istenir. Parola 6–64 karakter olmalıdır.
- Arayüz İngilizce açılır; dili arayüzden Türkçeye çevirebilirsiniz, seçim saklanır.

---

## 4. İlk izleme

- **Sertifika:** Sertifika Panosu'nda **Domain Ekle** ile alan adını (gerekirse portunu) girin.
  Sertifika taraması her saat başı çalışır; beklemeden görmek için **Şimdi Kontrol Et**'e basın.
- **Diğer izlemeler:** Soldaki menüden bir izleme türünü açın (ör. HTTP, Ping, Port) ve
  **İlk izlemeni ekle** ile başlayın. Her izleme kendi kontrol aralığıyla çalışır.
- **Uyarılar:** Alarmların kime gideceğini Yönetim bölümündeki takım e-postası, bildirim grupları ve
  eskalasyon kişileri belirler.

Her ekranın ayrıntılı anlatımı uygulamanın **Yardım** sayfasındaki kullanım kılavuzundadır.

---

## API'ye doğrudan erişim

API, HTTP Basic (`curl -u`) **desteklemez**; oturum çereziyle çalışır. Önce giriş yapıp çerezi
saklayın, sonraki isteklerde gönderin:

```bash
# Giriş — oturum çerezini cookies.txt dosyasına yazar
curl -c cookies.txt -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<parola>"}' http://localhost:8080/api/login

# Tüm sertifikalar
curl -b cookies.txt http://localhost:8080/api/certificates

# Uyarıdaki sertifikalar
curl -b cookies.txt http://localhost:8080/api/warnings

# Envanterdeki bir alan adını hemen kontrol et
curl -b cookies.txt http://localhost:8080/api/check/example.com

# Sertifika taramasını hemen başlat (yönetici)
curl -b cookies.txt -X POST http://localhost:8080/api/scheduler/run

# İstatistikler
curl -b cookies.txt http://localhost:8080/api/stats
```

- Bir kullanıcının aynı anda tek oturumu olur. Hesap başka yerde açıksa giriş 409 döner; diğer
  oturumu kapatıp girmek için gövdeye `"force_login":"true"` ekleyin.
- Parola değişikliği bekleyen bir hesap, parolasını değiştirene kadar diğer uçlara erişemez.

---

## Kontrol sıklığı

Sertifika taraması her saat başı tetiklenir (`SCHEDULER_CRON`, varsayılan `0 0 * * * *`). Her alan
adı, envanterdeki **kontrol sıklığına** (saatlik, 6 saat, 12 saat, günlük, haftalık) göre sıraya
girer. Diğer izleme türleri formdaki kontrol aralığını kullanır.

---

## Sorun giderme

| Sorun | Çözüm |
|-------|-------|
| `required variable DB_PASSWORD is missing a value` (Compose) | `.env` dosyasını oluşturup `DB_PASSWORD` verin |
| Port 8080 meşgul | Geliştirmede `SERVER_PORT=8081` verin; Compose'da `docker-compose.yml` içindeki port eşlemesini değiştirin |
| Arka uç veritabanına bağlanamıyor | `DB_*` değerlerini ve PostgreSQL'in çalıştığını kontrol edin |
| Pano boş | Önce bir alan adı ya da izleme ekleyin |
| E-posta gitmiyor | `SITE_MONITOR_EMAIL_ENABLED=true` verin ve SMTP ayarlarını Ayarlar'dan kontrol edin |
| Sertifika okunamıyor | Ağ, vekil sunucu (`HTTP_PROXY_HOST` / `HTTP_PROXY_PORT`) ve güvenlik duvarı erişimini kontrol edin |

---

Daha fazla bilgi için [README.md](README.md) dosyasına bakın.
