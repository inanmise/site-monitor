// Her izleme türü için "Yeni monitör formu nasıl doldurulur?" how-to dokümanı (TR/EN markdown).
// MonitorGuideButton bunu türe göre yükler. Yeni izleme türü eklenince buraya bir giriş ekle
// (aynı zamanda proje standardı gereği MonitorHowBox da eklenir).
// İçerik MarkdownEditor (read-only) ile render edilir → başlık (##/###), **kalın**, listeler, tablo çalışır.
// Alan adları/varsayılanları gerçek formlarla hizalıdır; form değişirse burayı da güncelle.

const HTTP_TR = `
## HTTP / Website izlemesi nasıl eklenir?

Sağ üstteki **+ Yeni Monitör** butonuna tıklayın ve formu doldurun.

### Zorunlu alanlar
- **İzlenecek URL** — Tam adres, şema dahil: \`https://www.example.com\`. \`http://\`/\`https://\` yoksa istek çalışmaz.
- **Takım** — İzlemenin sahibi ekip; alarm/rapor buraya gider (yönetici birden çok ekip seçebilir).

### Diğer alanlar
- **Metod** — GET / HEAD / POST (varsayılan **GET**).
- **Beklenen durum kodu** — Sağlıklı sayılacak kodlar: \`200\`, \`2xx\`, \`200-399\`, \`200,301,302\`. Boş → varsayılan **200–399**.
- **Yönlendirmeleri takip et** — Varsayılan açık; 301/302 zincirini izler.
- **TLS sertifikasını doğrula** — Varsayılan kapalı (yalnız erişilebilirlik; iç-CA/self-signed sorun olmaz). Açıkken geçersiz sertifika = alarm.
- **İsim** — Panolarda görünen ad. Boş bırakılırsa URL kullanılır.
- **Grup** — İzlemeleri gruplamak için etiket; mevcut gruptan seçin veya yeni yazın.
- **Etiketler** — Serbest etiketler (filtreleme/arama için).
- **Bildirimler** — E-posta (varsayılan açık). SMS / Sesli / Uygulama bildirimi şu an "yakında".
- **Kontrol aralığı** — 30 sn … 24 saat (varsayılan **5 dk**). Sık kontrol = hızlı tespit, daha çok yük.
- **SSL Kontrolleri** — "SSL hatalarını kontrol et"; "SSL bitiş hatırlatmaları" → **Hatırlatma günleri** (ör. \`30,14,7\`); "Domain bitiş hatırlatmaları" (aynı gün listesi).
- **Doğrulama denemesi** — Alarm öncesi ardışık başarısızlık sayısı (0–10, varsayılan 3) + **Deneme aralığı (sn)** (10–600, varsayılan 30).
- **Kurtarma** — "Düzeldi" demek için gereken ardışık başarılı kontrol (1–20, varsayılan 3) + yeniden deneme aralığı.
- **Zaman aşımı (ms)** — Yanıt için üst süre (varsayılan **10000**). Aşılırsa erişilemez sayılır.
- **Kurumsal vekil (proxy)** — Kontrolün pod'dan hangi yoldan çıkacağı. **Envanterle aynı** (varsayılan): URL'nin alan adı sertifika envanterinde "Proxy üzerinden kontrol et = Evet" ise vekil, değilse doğrudan — sertifika kontrolüyle aynı yol. **Her zaman vekil üzerinden**: kurumsal vekil (hedef NO_PROXY listesindeyse yine doğrudan). **Doğrudan**: vekil hiç kullanılmaz — iç ağ hedefleri için. Kartta **Proxy / Doğrudan** rozeti gerçekte kullanılan yolu gösterir.
- **Aktif** — Kapatılırsa izleme durur ama silinmez.

### İpuçları
- Sadece "ayakta mı" bakıyorsanız TLS doğrulamayı kapalı bırakın; **sertifika geçerliliği** için SSL kontrollerini açın.
- Sayfada belirli bir **metnin bulunup bulunmadığını** kontrol etmek istiyorsanız **Anahtar Kelime** izlemesini kullanın.
`

const HTTP_EN = `
## How to add an HTTP / Website monitor

Click **+ New Monitor** (top right) and fill the form.

### Required
- **URL to monitor** — Full address including scheme: \`https://www.example.com\`. Without \`http(s)://\` the request won't run.
- **Team** — The owning team; alerts/reports go to it (admins can pick multiple).

### Other fields
- **Method** — GET / HEAD / POST (default **GET**).
- **Expected status** — Codes treated as healthy: \`200\`, \`2xx\`, \`200-399\`, \`200,301,302\`. Blank → **200–399**.
- **Follow redirects** — On by default; follows the 301/302 chain.
- **Verify TLS certificate** — Off by default (reachability only; internal-CA/self-signed OK). On: invalid cert = alert.
- **Name** — Display name; if blank the URL is used.
- **Group** — A label to group monitors; pick an existing one or type a new one.
- **Tags** — Free tags (for filtering/search).
- **Notifications** — Email (on by default). SMS / Voice / Push are "coming soon".
- **Check interval** — 30s … 24h (default **5m**). More frequent = faster detection, more load.
- **SSL checks** — "Check SSL errors"; "SSL expiry reminders" → **Reminder days** (e.g. \`30,14,7\`); "Domain expiry reminders" (same day list).
- **Confirm attempts** — Consecutive failures before alerting (0–10, default 3) + **Attempt interval (s)** (10–600, default 30).
- **Recovery** — Consecutive successes to declare "recovered" (1–20, default 3) + retry interval.
- **Timeout (ms)** — Max wait for a response (default **10000**). Exceeded = unreachable.
- **Corporate proxy** — Which route the check leaves the pod by. **Same as inventory** (default): via the proxy when the URL's domain is marked "Check via proxy = Yes" in the certificate inventory, otherwise direct — the same route as the certificate check. **Always via proxy**: the corporate proxy (targets on the NO_PROXY list still go direct). **Direct**: never uses the proxy — for internal targets. The **Proxy / Direct** badge on the card shows the route actually taken.
- **Active** — When off the monitor pauses without being deleted.

### Tips
- For pure "is it up" checks leave Verify TLS off; enable SSL checks for **certificate validity**.
- To check whether specific **text is present** on the page, use the **Keyword** monitor.
`

const PORT_TR = `
## Port izlemesi nasıl eklenir?

**+ Yeni Monitör** ile formu açın.

### Zorunlu alanlar
- **Host** — Sunucu adı veya IP (ör. \`smtp.example.com\` / \`1.2.3.4\`). URL değil, yalnız host.
- **Port** — 1–65535 (ör. \`25\`, \`443\`, \`8443\`).
- **Takım** — İzlemenin sahibi ekip.

### Diğer alanlar
- **Kontrol Tipi** — **TCP** (Bağlantı: port açık mı), **TLS** (El sıkışması: sunucu sertifika sunuyor mu), **HTTP(S)** (Durum kodu), **BANNER** (Yanıt eşleştirme), **UDP** (Datagram). Varsayılan **TCP**.
- **İstek yolu / Gönderilecek veri** — HTTP'de istek yolu (ör. \`/health\`); diğer tiplerde bağlantı sonrası gönderilecek veri (opsiyonel).
- **Beklenen durum kodu / Beklenen yanıt** — HTTP'de kod (ör. \`200, 2xx\`); diğerlerinde yanıtta aranacak alt-dizge (ör. \`220\`, \`+OK\`, \`SSH-2.0\`).
- **İsim** — Boşsa host kullanılır. **Grup**, **Etiketler**, **Bildirimler (E-posta)** — HTTP'dekiyle aynı.
- **Kontrol Sıklığı** — 30 sn … 24 saat (varsayılan 5 dk).
- **IP sürümü** — Otomatik (IPv4 öncelikli) / IPv4 / IPv6.
- **Kurumsal vekil** — Varsayılan **Doğrudan (vekil kullanma)**: mevcut izlemelerin yolu değişmez. **Her zaman vekil üzerinden** ya da **Envanterle aynı** seçilirse TCP/TLS/HTTP/Banner kontrolleri vekilin CONNECT tüneliyle yapılır. Vekil yalnız izin verdiği portlara tünel açar — formda **"Vekil üzerinden denetlenebilen portlar"** satırında listelenir (varsayılan 443, 8443; Ayarlar → İzleme'den değişir). **UDP vekilden geçemez**; vekil seçilse de doğrudan yapılır ve form uyarır.
- **Gelişmiş ayarlar** (katlanır) — "Yavaş yanıt alarmı" → **Yavaşlık eşiği (ms)** (varsayılan 3000); **Doğrulama denemesi** (0–10, def 3) + aralık; **Kurtarma** (1–20, def 3) + aralık; **Aktif**.

### İpuçları
- Yalnız "port açık mı" için **TCP** yeterli. Sertifika sunumunu da görmek için **TLS** seçin.
- UDP bağlantısız olduğundan sonuçları daha az kesindir; mümkünse TCP/TLS tercih edin.
- Vekil üzerinden "açık" sonucu, hedefe **vekilin ağından** erişilebildiğini gösterir. İzinli olmayan bir portu vekilden denetlerseniz vekil tüneli reddeder ve kontrol "vekil tüneli reddetti" hatasıyla alarm üretir.
`

const PORT_EN = `
## How to add a Port monitor

Open the form with **+ New Monitor**.

### Required
- **Host** — Hostname or IP (e.g. \`smtp.example.com\` / \`1.2.3.4\`). Host only, not a URL.
- **Port** — 1–65535 (e.g. \`25\`, \`443\`, \`8443\`).
- **Team** — The owning team.

### Other fields
- **Check type** — **TCP** (Connect: is the port open), **TLS** (Handshake: does the server present a cert), **HTTP(S)** (Status code), **BANNER** (Response match), **UDP** (Datagram). Default **TCP**.
- **Request path / Data to send** — For HTTP the request path (e.g. \`/health\`); for other types an optional payload sent after connecting.
- **Expected status / Expected response** — For HTTP the code (e.g. \`200, 2xx\`); otherwise a substring to find in the response (e.g. \`220\`, \`+OK\`, \`SSH-2.0\`).
- **Name** — Falls back to host. **Group**, **Tags**, **Notifications (Email)** — same as HTTP.
- **Check interval** — 30s … 24h (default 5m).
- **IP version** — Auto (IPv4 first) / IPv4 / IPv6.
- **Corporate proxy** — **Direct (no proxy)** by default, so existing monitors keep their route. Choose **Always through the proxy** or **Same as inventory** and TCP/TLS/HTTP/Banner checks run through the proxy CONNECT tunnel. The proxy only opens tunnels to the ports it allows; the form lists them on the **"Ports that can be checked through the proxy"** line (443 and 8443 by default; change them under Settings → Monitoring). **UDP cannot use the proxy**: it runs directly even with the proxy selected, and the form warns you.
- **Advanced settings** (collapsible) — "Slow-response alert" → **Slow threshold (ms)** (default 3000); **Confirm attempts** (0–10, def 3) + interval; **Recovery** (1–20, def 3) + interval; **Active**.

### Tips
- For "is the port open" **TCP** is enough. To also see the certificate, pick **TLS**.
- UDP is connectionless so its results are less definitive; prefer TCP/TLS when possible.
- Through the proxy, "open" means the target is reachable **from the proxy network**. If you check a port the proxy does not allow, it refuses the tunnel and the check raises an alert with "proxy refused the tunnel".
`

const DNS_TR = `
## DNS izlemesi nasıl eklenir?

**+ Yeni Monitör** ile formu açın.

### Zorunlu alanlar
- **Domain** — Sorgulanacak ad (ör. \`www.example.com\`).
- **Takım** — İzlemenin sahibi ekip.
- **Kayıt Tipi** — Formda: A, AAAA, CNAME, MX, TXT, NS (varsayılan **A**).
- **Kontrol Sıklığı** — 30 sn … 24 saat (varsayılan 5 dk).

### Diğer alanlar
- **İsim** — Boşsa domain kullanılır. **Grup** — mevcut/yeni.
- **Maks. çözümleme süresi (ms)** — Yanıt bunu aşarsa "yavaş" sayılır (opsiyonel; 100–60000).
- **Beklenen değer (kilit)** — Her satıra bir değer (canlı yanıtta olmasını beklediğiniz IP/hedef). Girildiğinde, beklenen kümede OLMAYAN her canlı değer **DNS ele geçirme** olarak işaretlenir. Boş = kilit kapalı (rotasyon serbest). "Şu anki değeri sabitle" ile mevcut canlı değerleri tek tıkla doldurabilir, "Şu anki değeri listeye ekle" ile üzerine yazmadan ekleyebilirsiniz.
- **DNS değişikliği alarmı** — Açıkken kayıt değeri değişince "DNS Değişikliği" alarmı üretilir (otomatik kapanmaz, günlük hatırlatılır). Kapatırsanız değişiklikler yalnız kontrol geçmişine yazılır. Beklenen liste doluysa ve yeni değerlerin TAMAMI listedeyse (ör. iç ↔ dış IP geçişi) alarm üretilmez.
- **Propagation kontrolü (çoklu-resolver)** — Açıkken kayıt birden çok çözümleyicide karşılaştırılır; en az 2'si farklı değer verirse "tutarsız" işaretlenir.
- **Aktif** — Otomatik kontrolü aç/kapat.

### Sorgu nereden, nasıl yapılır?
- Sorgular **izleme sunucusundan (pod)** dnsjava ile doğrudan atılır; ara proxy yoktur.
- Varsayılan hedef, izleme sunucusunun **işletim sistemi DNS zinciridir**: sunucular sırayla denenir (birincil zaman aşımına uğrarsa yedeğe geçilir). Aktif zinciri detay modalındaki **"Çözümleyici Yapılandırması"** bölümünde görebilirsiniz.
- Her kontrol **önbelleksiz taze sorgudur** — yanıt süresi gerçek gidiş-dönüştür. Sorgu zaman aşımı ayarlanabilir (varsayılan 2000 ms, \`site.monitor.dns.query-timeout-ms\`).
- **Propagation kontrolü** açık monitörlerde ayrıca public çözümleyiciler (varsayılan \`8.8.8.8, 1.1.1.1, 9.9.9.9\` — \`site.monitor.dns.resolvers\` ayarı) tek tek doğrudan sorgulanır.
- Kurum içi (split-horizon) bölgelerde OS zinciri iç DNS'e işaret ediyorsa **iç IP**, dış çözümleyiciler **dış IP** dönebilir — iki değeri de beklenen listeye ekleyerek bu gidip-gelmeyi sessizleştirin.

### İpuçları
- **Beklenen değer** girmek, sessiz DNS değişikliği/ele geçirmeyi yakalamanın en güçlü yoludur.
- Round-robin'de tüm değerleri beklenen kümeye ekleyin; alt-küme sapma sayılmaz.
- İç/dış IP arasında bilinen bir geçiş varsa iki IP'yi de beklenen listeye ekleyin; "Değişti" satırları geçmişte **"beklenen değerler arasında"** rozetiyle görünür ama alarm üretmez.
`

const DNS_EN = `
## How to add a DNS monitor

Open the form with **+ New Monitor**.

### Required
- **Domain** — The name to query (e.g. \`www.example.com\`).
- **Team** — The owning team.
- **Record type** — In the form: A, AAAA, CNAME, MX, TXT, NS (default **A**).
- **Check interval** — 30s … 24h (default 5m).

### Other fields
- **Name** — Falls back to domain. **Group** — existing/new.
- **Max resolution time (ms)** — If the response exceeds this it counts as "slow" (optional; 100–60000).
- **Expected value (lock)** — One value per line (the IP/target you expect live). When set, any live value NOT in the set is flagged as **DNS hijack**. Blank = lock off (rotation allowed). Use "Pin current value" to fill the current live values in one click, or "Add current value to list" to append without overwriting.
- **DNS change alarm** — When on, a "DNS Change" alarm is raised when the record value changes (does not auto-close, re-alerts daily). When off, changes are only written to the check history. If the expected list is set and ALL new values are in it (e.g. internal ↔ external IP flip), no alarm is raised.
- **Propagation check (multi-resolver)** — On compares the record across multiple resolvers; if at least 2 differ it's marked "inconsistent".
- **Active** — Enable/disable automatic checks.

### Where and how are queries made?
- Queries are sent **directly from the monitoring server (pod)** via dnsjava; there is no intermediate proxy.
- The default target is the monitoring server's **OS DNS chain**: servers are tried in order (fallback on primary timeout). See the active chain in the **"Resolver Configuration"** section of the detail modal.
- Every check is a **cache-free fresh query** — the response time is a real round-trip. Query timeout is configurable (default 2000 ms, \`site.monitor.dns.query-timeout-ms\`).
- Monitors with **propagation check** also query public resolvers directly, one by one (default \`8.8.8.8, 1.1.1.1, 9.9.9.9\` — the \`site.monitor.dns.resolvers\` setting).
- In split-horizon zones, the OS chain may return the **internal IP** while public resolvers return the **external IP** — add both to the expected list to silence that flip.

### Tips
- Setting an **Expected value** is the strongest way to catch silent DNS changes/hijacks.
- For round-robin add all values to the expected set; a subset is not a deviation.
- If a known internal/external IP flip exists, add both IPs to the expected list; "Changed" rows still appear in history with the **"Within expected values"** badge but raise no alarm.
`

const KEYWORD_TR = `
## Anahtar Kelime (Keyword) izlemesi nasıl eklenir?

**+ Yeni Monitör** ile formu açın.

### Zorunlu alanlar
- **URL** — Tam adres, şema dahil (ör. \`https://www.example.com\`).
- **Anahtar Kelime** — Sayfa gövdesinde aranacak metin (ör. \`Bireysel\`).
- **Takım** — İzlemenin sahibi ekip.

### Diğer alanlar
- **Adet koşulu** — En az (≥) / En fazla (≤) / Tam olarak (=) / Şundan fazla (>) / Şundan az (<). Varsayılan **En az**.
- **Adet (kez)** — Koşulun karşılaştırılacağı beklenen eşleşme sayısı (varsayılan 1). Ör. "En az 1" = kelime bulunmalı; "Tam olarak 0" = bulunmamalı.
- **Büyük/küçük harf duyarlı** — Varsayılan kapalı (duyarsız).
- **Özel HTTP Header (cache busting)** — Her satıra bir başlık (ör. \`Cache-Control: no-cache\`). Ayrıca URL'ye \`{timestamp}\` koyarsanız her koşuda güncel saniyeyle değiştirilir.
- **İsim** — Boşsa URL kullanılır. **Grup**, **Etiketler**, **Bildirimler (E-posta)** — standart.
- **Kontrol Sıklığı** — Varsayılan **1 dk**.
- **SSL Kontrolleri** — HTTP izlemesindeki gibi (SSL/Domain bitiş hatırlatmaları).
- **Kurumsal vekil (proxy)** — Kontrolün pod'dan hangi yoldan çıkacağı. **Envanterle aynı** (varsayılan): URL'nin alan adı sertifika envanterinde "Proxy üzerinden kontrol et = Evet" ise vekil, değilse doğrudan — sertifika kontrolüyle aynı yol. **Her zaman vekil üzerinden**: kurumsal vekil (hedef NO_PROXY listesindeyse yine doğrudan). **Doğrudan**: vekil hiç kullanılmaz — iç ağ hedefleri için. Kartta **Proxy / Doğrudan** rozeti gerçekte kullanılan yolu gösterir.
- **Gelişmiş ayarlar** (katlanır) — Yavaşlık eşiği (ms), Doğrulama denemesi, Kurtarma, Aktif.

### İpuçları
- "Bakımdayız" gibi bir metnin **çıkmaması** gerekiyorsa **Tam olarak 0** kullanın.
- SSL doğrulaması bu türde kapalıdır; iç-CA/self-signed sayfalar da çalışır (sertifika ayrı izlenir).
`

const KEYWORD_EN = `
## How to add a Keyword monitor

Open the form with **+ New Monitor**.

### Required
- **URL** — Full address including scheme (e.g. \`https://www.example.com\`).
- **Keyword** — The text to search for in the page body (e.g. \`Personal\`).
- **Team** — The owning team.

### Other fields
- **Count condition** — At least (≥) / At most (≤) / Exactly (=) / More than (>) / Less than (<). Default **At least**.
- **Count** — The expected match count to compare against (default 1). E.g. "At least 1" = must be present; "Exactly 0" = must be absent.
- **Case sensitive** — Off by default.
- **Custom HTTP header (cache busting)** — One header per line (e.g. \`Cache-Control: no-cache\`). Also, \`{timestamp}\` in the URL is replaced with the current second each run.
- **Name** — Falls back to URL. **Group**, **Tags**, **Notifications (Email)** — standard.
- **Check interval** — Default **1m**.
- **SSL checks** — Same as the HTTP monitor (SSL/Domain expiry reminders).
- **Corporate proxy** — Which route the check leaves the pod by. **Same as inventory** (default): via the proxy when the URL's domain is marked "Check via proxy = Yes" in the certificate inventory, otherwise direct — the same route as the certificate check. **Always via proxy**: the corporate proxy (targets on the NO_PROXY list still go direct). **Direct**: never uses the proxy — for internal targets. The **Proxy / Direct** badge on the card shows the route actually taken.
- **Advanced settings** (collapsible) — Slow threshold (ms), Confirm attempts, Recovery, Active.

### Tips
- To ensure a string like "We're under maintenance" is **absent**, use **Exactly 0**.
- SSL verification is off here; internal-CA/self-signed pages work (certificate is monitored separately).
`

const PING_TR = `
## Ping izlemesi nasıl eklenir?

**+ Yeni Monitör** ile formu açın.

### Zorunlu alanlar
- **Host (IPv4/IPv6)** — Sunucu adı veya IP (ör. \`10.0.0.1\`). URL değil, yalnız host.
- **Takım** — İzlemenin sahibi ekip.

### Diğer alanlar
- **IP Sürümü** — Otomatik / IPv4 / IPv6.
- **Paket Sayısı** — Her kontrolde gönderilecek ICMP paketi (1–10, varsayılan 4).
- **İsim** — Boşsa host kullanılır. **Grup** — mevcut/yeni.
- **Kontrol Sıklığı** — Varsayılan **1 dk**.
- **Zaman Aşımı (ms)** — Varsayılan 5000.
- **Doğrulama denemesi** (0–10, def 3) + **Deneme aralığı (sn)**; **Kurtarma** (1–20, def 3) + aralık.
- **Yavaşlık alarmı** — Varsayılan KAPALI. Açılınca iki alan gelir: **Taban çizgisi penceresi (dk, def 10)** ve **Sapma eşiği (%, def 20)**. Eşik sabit bir ms değeri DEĞİL: host'un son N dakikadaki başarılı ping ortalaması taban çizgisidir, ölçüm bunun %X üstüne çıkarsa alarm üretilir. Doğrulama/kurtarma sayıları burada da geçerlidir; taban çizgisi için en az 3 ölçüm gerekir ve host erişilemezken yavaşlık alarmı üretilmez (o durum Ping alarmıdır).
- **Aktif** — Aç/kapat.

### İpuçları
- Ping ICMP echo ile çalışır. Bazı kurumsal ağlar/host'lar ICMP'yi engeller; böyle hedeflerde **Port** izlemesi (TCP) daha güvenilirdir.
- Kilitli ortamda ICMP yetkisi yoksa sonuç hata değil **N/A** olur.
`

const PING_EN = `
## How to add a Ping monitor

Open the form with **+ New Monitor**.

### Required
- **Host (IPv4/IPv6)** — Hostname or IP (e.g. \`10.0.0.1\`). Host only, not a URL.
- **Team** — The owning team.

### Other fields
- **IP version** — Auto / IPv4 / IPv6.
- **Packet count** — ICMP packets sent per check (1–10, default 4).
- **Name** — Falls back to host. **Group** — existing/new.
- **Check interval** — Default **1m**.
- **Timeout (ms)** — Default 5000.
- **Confirm attempts** (0–10, def 3) + **Attempt interval (s)**; **Recovery** (1–20, def 3) + interval.
- **Slowness alarm** — Off by default. Switching it on reveals two fields: **Baseline window (min, def 10)** and **Deviation threshold (%, def 20)**. The threshold is not a fixed millisecond figure: the baseline is the host's average over its successful pings in the last N minutes, and an alarm is raised when a measurement climbs more than X% above it. The confirm/recovery settings apply here too; the baseline needs at least 3 measurements, and no slowness alarm is raised while the host is unreachable (that is the Ping alarm's job).
- **Active** — Enable/disable.

### Tips
- Ping uses ICMP echo. Some networks/hosts block ICMP; for those a **Port** (TCP) monitor is more reliable.
- In locked-down environments without ICMP privilege the result is **N/A**, not a failure.
`

const PAGE_TR = `
## Sayfa Bütünlüğü izlemesi nasıl eklenir?

Bir sayfanın tüm kaynaklarının (görsel, CSS, JS, link, iframe, font) erişilebilirliğini izler.

**+ Yeni Monitör** ile formu açın.

### Zorunlu alanlar
- **URL** — İncelenecek sayfa/site adresi (ör. \`https://www.example.com/kampanya\`).
- **Takım** — İzlemenin sahibi ekip.

### Diğer alanlar
- **Ad** — Boşsa URL kullanılır. **Grup** — mevcut/yeni.
- **Mod** — **Tek Sayfa** (yalnız verilen URL) veya **Site Tarama** (linkleri gezerek birden çok sayfa). Varsayılan **Tek Sayfa**.
- **Tarama derinliği** — (Site Tarama) kaç seviye derine inileceği (0–5, varsayılan 2).
- **Azami sayfa** — (Site Tarama) taranacak en çok sayfa (1–500, varsayılan 50).
- **Hariç tutulan desenler** — Taramada atlanacak URL desenleri (her satıra bir desen).
- **Üçüncü-taraf kaynak kırıkları da alarm üretsin** — Varsayılan kapalı (dış CDN gürültüsünü azaltır).
- **Mixed content alarm üretsin** — HTTPS sayfada \`http://\` kaynak için alarm (varsayılan açık).
- **Zaman aşımlarını izle** — Açıkken (varsayılan) yanıt vermeyen kaynak KIRIK sayılır; kapalıysa yalnız "Zaman aşımı" olarak tabloda görünür.
- **Kurumsal vekil (proxy)** — Kontrolün pod'dan hangi yoldan çıkacağı. **Envanterle aynı** (varsayılan): URL'nin alan adı sertifika envanterinde "Proxy üzerinden kontrol et = Evet" ise vekil, değilse doğrudan — sertifika kontrolüyle aynı yol. **Her zaman vekil üzerinden**: kurumsal vekil (hedef NO_PROXY listesindeyse yine doğrudan). **Doğrudan**: vekil hiç kullanılmaz — iç ağ hedefleri için. Kartta **Proxy / Doğrudan** rozeti gerçekte kullanılan yolu gösterir.
- **Etiketler**, **E-posta bildirimi**, **Kontrol aralığı** (varsayılan 5 dk) — standart.
- **Gelişmiş ayarlar** (katlanır) — Yavaş kaynak eşiği (ms, def 2000), Kaynak eşzamanlılığı (1–20, def 5), Timeout (ms), Teyit/Kurtarma denemeleri, Aktif.

### "Kırık" nedir?
- **Kırık = sayfa açılıyor ama içindeki o parça yüklenemiyor** — erişim kesintisi (DOWN) DEĞİLDİR. Sayfanın HTML'inden çıkarılan her kaynak (görsel/CSS/JS/iframe/font/link) tek tek HTTP ile doğrulanır.
- Kırık sayılan durumlar: **404/410** (dosya kesin yok), **5xx — 503 hariç** (kaynağın sunucusu hatalı), **bağlantı hiç kurulamıyor** (DNS/TCP; süre aşımı ayrı "Zaman aşımı" etiketi alır).
- Yanlış alarm korumaları: HEAD başarısızsa GET ile teyit + tek retry; **401/403/429/503 gibi belirsiz kodlar "Belirsiz" sayılır ve alarm ÜRETMEZ** (WAF/bot-engeli tarayıcıda sorun olmayabilir); \`a[href]\` tıklama linkleri yalnız 404/410'da alarma girer.
- Tek kırık kaynak bile sayfayı **DEGRADED** yapar → "Sayfa Bütünlüğü Sorunu" alarmı (YÜKSEK); kaynak düzelince alarm otomatik kapanır.

### Kırık görünce ne yapmalı?
| HTTP kodu | Anlamı | Aksiyon |
|---|---|---|
| 404 / 410 | Dosya yok/taşınmış | Sayfadaki referansı güncelle/kaldır ya da dosyayı geri koy; deploy sonrası isim değiştiyse eski HTML cache'ini temizlet |
| 5xx | Kaynağın sunucusu/CDN'i hatalı | Sorun sayfada değil o serviste — servisin sahibine/ops'a ilet |
| Zaman aşımı / bağlantı yok | Sunucuya ulaşılamıyor | Ağ/firewall erişimini ve kaynak sunucusunun ayakta olduğunu kontrol ettir |

- **Öncelik:** kırık **CSS/JS** sayfanın görünümünü/işlevini bozar (yüksek); kırık **görsel** kozmetiktir; kırık **iç link** kullanıcıyı 404'e götürür.
- **Birinci/üçüncü taraf:** kendi alan adınızdaki kırık sizin deploy/CDN sorununuz; dış kaynak (·3P rozeti) sağlayıcı sorunudur — istemiyorsanız "üçüncü-taraf alarmı"nı kapalı tutun.

### İpuçları
- 404/5xx dönen veya hiç yanıtlamayan kaynaklar tespit edilir; sorunlu kaynak detay ekranında listelenir.
- Dış analytics/CDN kaynakları izleme noktasından erişilemeyip tarayıcıda çalışabilir; bu gürültüyü "üçüncü-taraf alarmı"nı kapalı ve "zaman aşımlarını izle"yi kapalı tutarak azaltın.
`

const PAGE_EN = `
## How to add a Page Integrity monitor

Monitors that all of a page's resources (images, CSS, JS, links, iframes, fonts) are reachable.

Open the form with **+ New Monitor**.

### Required
- **URL** — The page/site to inspect (e.g. \`https://www.example.com/campaign\`).
- **Team** — The owning team.

### Other fields
- **Name** — Falls back to URL. **Group** — existing/new.
- **Mode** — **Single Page** (just the given URL) or **Site Crawl** (follow links across pages). Default **Single Page**.
- **Crawl depth** — (Site Crawl) how many levels deep (0–5, default 2).
- **Max pages** — (Site Crawl) most pages to crawl (1–500, default 50).
- **Exclude patterns** — URL patterns to skip while crawling (one per line).
- **Alert on third-party resource breaks too** — Off by default (reduces external-CDN noise).
- **Alert on mixed content** — Alert on \`http://\` resources on an HTTPS page (default on).
- **Watch timeouts** — On (default) treats non-responding resources as BROKEN; off shows them only as "Timeout" in the table.
- **Corporate proxy** — Which route the check leaves the pod by. **Same as inventory** (default): via the proxy when the URL's domain is marked "Check via proxy = Yes" in the certificate inventory, otherwise direct — the same route as the certificate check. **Always via proxy**: the corporate proxy (targets on the NO_PROXY list still go direct). **Direct**: never uses the proxy — for internal targets. The **Proxy / Direct** badge on the card shows the route actually taken.
- **Tags**, **Email notification**, **Check interval** (default 5m) — standard.
- **Advanced settings** (collapsible) — Slow-resource threshold (ms, def 2000), Resource concurrency (1–20, def 5), Timeout (ms), Confirm/Recovery attempts, Active.

### What does "Broken" mean?
- **Broken = the page loads, but that piece inside it does not** — it is NOT an outage (DOWN). Every resource extracted from the page HTML (image/CSS/JS/iframe/font/link) is verified individually over HTTP.
- Counted as broken: **404/410** (file definitively gone), **5xx except 503** (the resource's server is failing), **connection cannot be established at all** (DNS/TCP; a slow-to-no answer gets the separate "Timeout" label).
- False-positive guards: failed HEAD is re-verified with GET + one retry; **ambiguous codes like 401/403/429/503 are marked "Inconclusive" and DO NOT alarm** (a WAF/bot block may work fine in a browser); \`a[href]\` hyperlinks only alarm on 404/410.
- Even one broken resource marks the page **DEGRADED** → "Page Integrity" alarm (HIGH); the alarm closes automatically once the resource recovers.

### What to do when you see Broken?
| HTTP code | Meaning | Action |
|---|---|---|
| 404 / 410 | File gone/moved | Update/remove the reference on the page or restore the file; invalidate stale HTML caches if the name changed after a deploy |
| 5xx | The resource's server/CDN is failing | The problem is in that service, not the page — escalate to its owner/ops |
| Timeout / no connection | Server unreachable | Have network/firewall access and the resource server checked |

- **Priority:** broken **CSS/JS** breaks the page's look/function (high); a broken **image** is cosmetic; a broken **internal link** sends users to a 404.
- **First vs third party:** breakage on your own domain is your deploy/CDN problem; an external resource (·3P badge) is the provider's — keep "third-party alert" off if you don't want those.

### Tips
- Resources returning 404/5xx or not responding are detected; the faulty resource is listed in the detail view.
- Third-party analytics/CDN resources may be unreachable from the monitor yet work in a browser; reduce this noise by keeping "third-party alert" off and "watch timeouts" off.
`

const DOMAIN_TR = `
## Alan Adı (Domain) izlemesi nasıl eklenir?

Bir alan adının **tescil süresinin (whois/RDAP)** bitişini izler ve yaklaşınca uyarır. (Süre seyrek değiştiği için otomatik kontrol günde birdir — ayrı bir sıklık alanı yoktur.)

**+ Yeni Monitör** ile formu açın.

### Zorunlu alanlar
- **Alan adı** — İzlenecek kayıtlı domain (ör. \`example.com\`). Alt alan/URL verseniz de kayıtlı domaine (eTLD+1) indirgenir (\`www.x.com.tr → x.com.tr\`).
- **Takım** — İzlemenin sahibi ekip.

### Diğer alanlar
- **İsim** — Boşsa domain kullanılır. **Grup** — mevcut/yeni.
- **Uyarı eşiği (gün)** — Bitişe bu kadar gün kala "uyarı" durumuna geçer (varsayılan 30).
- **Kritik eşiği (gün)** — Bu kadar gün kala "kritik" olur (varsayılan 7).
- **Hatırlatma eşikleri (gün, CSV)** — Hangi günlerde hatırlatma gideceği (varsayılan \`60,30,14,7,3,1\`). Her eşik için **bir kez** e-posta + push (bildirim grubu → takım zinciri); aynı anda birden çok eşik aşılmışsa yalnız en sıkısı gönderilir, alan adı yenilenince seri sıfırlanır. Gönderilenler detay penceresinin Domain Kaydı sekmesinde listelenir.
- **RDAP kontrol timeout (ms)** — RDAP sorgusu için üst süre (1000–30000; opsiyonel).
- **Aktif** — Aç/kapat.

### İpuçları
- Bitiş tarihi klasik gTLD'lerde RDAP'tan, \`.tr\` gibi TLD'lerde HTTPS web-whois'ten alınır; cevabın hangi kaynaktan geldiği detay/**Tanıla** kartında gösterilir.
- Eşikler ve hatırlatma günleri **her monitör için ayrı** ayarlanır; kritik domainlerde daha erken uyarı verecek şekilde büyütebilirsiniz.
`

const DOMAIN_EN = `
## How to add a Domain monitor

Monitors a domain's **registration expiry (whois/RDAP)** and warns as it approaches. (Expiry changes rarely, so the automatic check runs daily — there is no separate interval field.)

Open the form with **+ New Monitor**.

### Required
- **Domain** — The registrable domain to watch (e.g. \`example.com\`). A subdomain/URL is reduced to the registrable domain (eTLD+1): \`www.x.com.tr → x.com.tr\`.
- **Team** — The owning team.

### Other fields
- **Name** — Falls back to domain. **Group** — existing/new.
- **Warning threshold (days)** — Enters "warning" this many days before expiry (default 30).
- **Critical threshold (days)** — Becomes "critical" this many days before (default 7).
- **Reminder thresholds (days, CSV)** — Which days a reminder goes out (default \`60,30,14,7,3,1\`). One e-mail + push **per threshold** (notification group → team chain); when several thresholds are crossed at once only the tightest is sent, and the series restarts after a renewal. Sent reminders are listed on the Domain Record tab of the detail window.
- **RDAP lookup timeout (ms)** — Max time for the RDAP query (1000–30000; optional).
- **Active** — Enable/disable.

### Tips
- Expiry comes from RDAP for classic gTLDs and HTTPS web-whois for TLDs like \`.tr\`; which source answered is shown on the detail/**Diagnose** card.
- Thresholds and reminder days are **per monitor**; raise them for critical domains to get earlier warnings.
`

const SCRIPTED_TR = `
## Sentetik İzleme (k6) nasıl eklenir?

Çok adımlı akışları (OIDC/Keycloak login, API zincirleri) k6 script'i ile uçtan uca sentetik olarak izler.

Sağ üstteki **+ Yeni Monitör** ile formu açın (izleme yoksa boş ekrandaki **Şablondan başla** da olur). Form dört
bölümdür: **Genel** → **Senaryo** → **Zamanlama ve alarm** → **Bildirimler**. Asıl iş Senaryo'dadır; zamanlama ve
alarm ayarları varsayılanlarla kapalı gelir (özet satırı başlıkta) — hatalı bir alan varsa kaydederken kendiliğinden açılır.

### Genel (zorunlu alanlar)
- **Ad** — Tanınır bir ad (ör. "İnternet Şubesi login akışı"). Boş bırakıp şablon seçerseniz şablonun adı önerilir.
- **Takım** ve **Grup** — İzlemenin sahibi ekip ve grubu. **İkisi de zorunludur.** Grup için var olan gruptan seçin veya yeni ad yazın.
- **Açıklama**, **Etiketler** (zorunlu), **Aktif** — standart.

### Senaryo
- **Script kaynağı** — Bir **Şablon** seçerek başlamanız önerilir: smoke, JSON sağlık ucu (Actuator), OAuth2 client_credentials, API zinciri, çok adımlı kullanıcı yolculuğu, yanıt süresi SLA (threshold), SOAP/XML, OIDC/Keycloak, form login, mTLS, GraphQL. Listede her şablonun ne yaptığı ikinci satırda yazar; seçince **ne zaman kullanılacağı**, script ve gereken değişkenler gelir.
- Kaynağı değiştirmek **betiği** değiştirir ama **ortam değişkenlerinizi korur**: aynı adlı değişkenin değeri ve gizli işareti kalır, yalnız eksikler eklenir, hiçbiri silinmez. Betikte elle değişiklik yaptıysanız ya da kayıtlı izlemenin kendi betiğinden ayrılıyorsanız önce onay sorulur.
- **k6 Script** — Çalıştırılacak JavaScript. Kaydetmede ya da testte sözdizimi hatası satır numarasıyla gelir; **"N. satıra git"** düğmesi editörde o satırı seçer. Editörde Tab girinti ekler; editörden çıkmak için Esc, sonra Tab.
- **Ortam Değişkenleri** — Script'in \`__ENV\` ile okuduğu değerler. **Değişken Ekle** ile satır ekleyin: AD + değer + **Gizli**. Sırları (parola/secret) **script gövdesine YAZMAYIN**; "Gizli" işaretleyin — şifreli saklanır, çıktı/loglarda maskelenir, geri okunamaz. Şablonun değişken açıklaması satırın altında, \`BASE_URL\` / \`*_URL\` için "Hedef: host" önizlemesi görünür.
- **Betik ve değişkenler** denetimi yazarken çalışır: betiğin okuduğu ama tanımlı olmayan değişken (**Değişken ekle**), tanımlı ama okunmayan değişken ve gizli olması gerekirken işaretlenmemiş parola / belirteç adı (**Gizli yap**). Hiçbiri kaydı engellemez.
- **Test Çalıştır** — Kaydetmeden tek koşum yapar; sonuç düğmenin altında açılır: adım adım süre ve ✓/✗, senaryo yarıda kaldıysa **hangi adımdan sonra durduğu**, hata sınıfı ve koşum bağlamı (süreç bütçesi, istek zaman aşımı, çıkış yolu, kurumsal CA). Değeri boş değişkenler için uyarı çıkar (engellemez).
- **Kayıtlı izlemede test kayıtlı gizli değerleri kullanır**: değerini boş bıraktığınız gizli değişkenin yanında "Kayıtlı değerle" yazar ve test o değişkeni izlemenin kayıtlı (şifreli) değeriyle koşturur. Yeni izlemede ve kopyada gizli değerleri girmeniz gerekir.

### Zamanlama ve alarm
- **Zamanlama** — **Aralıkla** (en az 1 dk; hazır değerler ya da özel) ya da **Cron ifadesiyle** (ör. \`0 9 * * 1-5\` = iş günleri 09:00). **İzinli pencereler** (yalnız bu saatlerde), **yasak pencereler** (bu saatlerde hiç), **tatil takviminde çalışma** ve **ek tarihler**. Saat dilimi İstanbul; "Sonraki 10 çalışma" canlı önizlenir.
- **Süreç timeout (sn)** — k6 koşusunun üst süresi (5–180, varsayılan 60). Aşılırsa süreç sonlandırılır ⇒ TIMEOUT.
- **Ardışık başarısızlık eşiği** — Alarm için gereken üst üste başarısızlık (0–10, varsayılan 3).
- **Kurtarma kontrolü** — "Düzeldi" demek için gereken başarılı koşu (1–10, varsayılan 3).
- **Yavaş koşum alarmı** + **Yavaşlık eşiği (ms)** — Opsiyonel. Açılırsa senaryo GEÇTİĞİ hâlde toplam koşum süresi eşiği aşarsa ayrı bir “yavaş” alarmı açılır; kesinti alarmından bağımsızdır ve aynı doğrulama/kurtarma sayılarını kullanır. Login akışının çalışıyor ama yavaşlamış olması — sessiz bozulma — ancak böyle görünür olur.
- **Vekil (proxy)** — Kurumsal çıkış vekilinin kullanımı. **Otomatik**: vekil tanımlıysa kullanılır, ama NO_PROXY listesine **sonek** olarak uyan hedefler (ör. \`example.com\` ⇒ tüm alt alanlar) doğrudan çıkar. **Her zaman vekil üzerinden**: NO_PROXY yok sayılır, hedef ne olursa olsun vekile uğrar. **Doğrudan**: vekil hiç kullanılmaz — iç ağ hedefleri için bunu seçin.
- Sayı alanındaki hata alanın altında yazar; Kaydet'e basınca ilk hatalı alana gidilir.

### Bildirimler
- **E-posta / webhook bildirimi**, alarm seviyesi, bildirim grubu ve **7/24 izleme ekibi** — standart.

### Desteklenen JavaScript
Bu ortamdaki k6 (2.x) script'i **doğrudan modern JavaScript olarak** derler — eski transpiler (Babel) ve
ES2017 sınırı yok (2026-10-30'dan beri). Örneğin şunlar çalışır: \`?.\` (isteğe bağlı zincirleme), \`??\`,
nesne spread \`{ ...nesne }\` ve en üst düzey \`await\`; ayrıca \`let\`/\`const\`, arrow, \`class\`, template
literal, destructuring, \`async\`/\`await\`, \`for…of\`, \`import\`/\`export\` ve \`Object.entries\`, \`Array.flat\`,
\`padStart\`, \`Promise.allSettled\` gibi modern kütüphane fonksiyonları.

Modüller **ESM** ile yazılır (\`import\` / \`export\`). k6 eklentileri (\`k6/x/…\`) ve \`"use k6"\` yönergesi
kabul edilmez: bu ortamda eklenti indirilmez.

Örnek — iç içe alan okuma:
\`\`\`
const body = JSON.parse(r.body);
const content = body?.choices?.[0]?.message?.content ?? '';
\`\`\`
Kaydetme sırasında script derlenmeye çalışılır; sözdizimi hatası varsa satır ve sütun numarasıyla
birlikte engellenir — hatalı script'i saatlerce koşturmazsınız.

### İpuçları
- Kaydetmeden önce **Test Çalıştır** ile script'i anında deneyin; adım adım sonuç, geçen/başarısız check sayısı ve k6 çıktısı görünür. Kayıtlı izlemede test, değerini boş bıraktığınız gizli değişkenleri kayıtlı değerleriyle koşturur.
- İzleme için **ayrı bir servis hesabı** kullanın; gerçek kullanıcı hesabıyla otomatik login yapmayın.
- Sonuç: k6 check'i başarısız/exit 99 ⇒ FAIL, zaman aşımı ⇒ TIMEOUT, diğer hatalar ⇒ ERROR, aksi ⇒ PASS.
- Script hiç \`check()\` çalıştırmazsa sonuç **NO_CHECKS** olur (koştu ama hiçbir şey doğrulanmadı) —
  yalnız \`options.thresholds\` kullanan script'ler bunun dışındadır. İsteği \`try/catch\` içine alın ve
  **her koşulda en az bir \`check()\`** çalıştırın; böylece istek patlasa bile sebep metrik olarak kalır.
- Kontrol hiç çalıştırılamadıysa (eşzamanlı k6 tavanı dolu ya da k6 kurulu değil) sonuç **SKIPPED** olur:
  geçmişe kayıt yazılmaz ve alarm üretilmez — altyapı darlığı arıza gibi gösterilmez.
- Yavaşlama/timeout ararken **“Nerede takıldı?”** kırılımına bakın: DNS → TCP → TLS → gönderim →
  yanıt bekleme → alım. Hangi faza takıldığı doğrudan görünür (örn. TLS'te asılı kalma → CA/vekil).
- **Bağlantı Teşhisi** sekmesi aynı hedefe vekilli/vekilsiz ve kurumsal CA'lı/CA'sız sonda atar; hangi
  kombinasyonun çalıştığını gösterir.
- Script'in her kaydedilen hâli **sürümlenir**; her koşum hangi sürümle koştuğunu saklar, böylece
  “dün çalışıyordu” durumunda değişikliği geri alıp karşılaştırabilirsiniz.
`

const SCRIPTED_EN = `
## How to add a Synthetic (k6) monitor

Synthetically monitors multi-step flows (OIDC/Keycloak login, API chains) end to end via a k6 script.

Open the form with **+ New Monitor** (top right) — or with **Start from a template** on the empty screen. The form has
four sections: **General** → **Scenario** → **Schedule and alerting** → **Notifications**. The real work is in Scenario;
the schedule and alerting settings start collapsed with their defaults (a summary line in the header) and open by
themselves on save when a field there is invalid.

### General (required)
- **Name** — A recognizable name (e.g. "Online banking login flow"). Leave it empty and pick a template to get the template's name suggested.
- **Team** and **Group** — The owning team and group. **Both are required.** For Group pick an existing one or type a new name.
- **Description**, **Tags** (required), **Active** — standard.

### Scenario
- **Script source** — Starting from a **Template** is recommended: smoke, JSON health endpoint (Actuator), OAuth2 client_credentials, API chain, multi-step user journey, response-time SLA (threshold), SOAP/XML, OIDC/Keycloak, form login, mTLS, GraphQL. The list shows what each template does on a second line; picking one brings **when to use it**, the script and the variables it needs.
- Changing the source replaces the **script** but **keeps your environment variables**: a variable with the same name keeps its value and secret flag, only missing ones are added and none are removed. If you edited the script by hand, or you are leaving a saved monitor's own script, you are asked first.
- **k6 Script** — The JavaScript to run. A syntax error on save or in a test comes with its line number; the **"Go to line N"** button selects that line in the editor. In the editor Tab inserts an indent; to leave it press Esc, then Tab.
- **Environment variables** — Values the script reads via \`__ENV\`. Use **Add variable** for a row: NAME + value + **Secret**. Do **NOT** put secrets in the script body; mark them "Secret" — stored encrypted, masked in output/logs, never readable back. The template's description of a variable shows under its row, and \`BASE_URL\` / \`*_URL\` show a "Target: host" preview.
- The **Script and variables** check runs as you type: a variable the script reads but that is not defined (**Add variable**), a variable that is defined but never read, and a password / token name that is not marked secret (**Make secret**). None of them blocks saving.
- **Test Run** — Runs once without saving; the result opens under the button: duration and ✓/✗ per step, **the step it stopped after** when the scenario broke off, the failure class and the run context (process budget, request timeout, egress, corporate CA). Variables with no value get a warning (not blocking).
- **On a saved monitor the test uses the saved secret values**: a secret variable you left empty shows "Uses saved value" and the test runs it with the monitor's saved (encrypted) value. On a new monitor and on a copy you need to enter the secret values.

### Schedule and alerting
- **Schedule** — **Interval** (at least 1 min; presets or custom) or **Cron expression** (e.g. \`0 9 * * 1-5\` = weekdays 09:00). **Allowed windows** (only at these times), **blocked windows** (never at these times), **skip days in the holiday calendar** and **extra dates**. Time zone Istanbul; the "Next 10 runs" preview updates live.
- **Process timeout (s)** — Max k6 run time (5–180, default 60). Exceeded ⇒ the process is killed ⇒ TIMEOUT.
- **Consecutive-failure threshold** — Failures in a row before alerting (0–10, default 3).
- **Recovery checks** — Successful runs to declare "recovered" (1–10, default 3).
- **Slow-run alert** + **Slow threshold (ms)** — Optional. When enabled, a run that PASSES but exceeds the threshold raises a separate “slow” alert, independent of the outage alert and using the same confirm/recovery counts. A login flow that still works but got slower — silent degradation — only becomes visible this way.
- **Proxy** — Whether to use the corporate egress proxy. **Automatic**: used when a proxy is configured, but targets matching NO_PROXY as a **suffix** (e.g. \`example.com\` ⇒ all subdomains) still go direct. **Always via proxy**: NO_PROXY is ignored, every target goes through the proxy. **Direct**: never use the proxy — choose this for internal targets.
- An invalid number shows under its field; pressing Save takes you to the first invalid field.

### Notifications
- **Email / webhook notification**, alert level, notification group and the **24/7 monitoring team** — standard.

### Supported JavaScript
The k6 in this environment (2.x) compiles scripts **directly as modern JavaScript** — there is no old transpiler
(Babel) and no ES2017 limit any more (since 2026-10-30). For example these work: \`?.\` (optional chaining), \`??\`,
object spread \`{ ...object }\` and top-level \`await\`; plus \`let\`/\`const\`, arrows, \`class\`, template literals,
destructuring, \`async\`/\`await\`, \`for…of\`, \`import\`/\`export\` and modern library functions such as
\`Object.entries\`, \`Array.flat\`, \`padStart\`, \`Promise.allSettled\`.

Modules are written as **ESM** (\`import\` / \`export\`). k6 extensions (\`k6/x/…\`) and the \`"use k6"\` directive are
not accepted: extensions are never downloaded in this environment.

Example — reading a nested field:
\`\`\`
const body = JSON.parse(r.body);
const content = body?.choices?.[0]?.message?.content ?? '';
\`\`\`
The script is compiled at save time; a syntax error is rejected with its line and column — so you never
leave a broken script running for hours.

### Tips
- Use **Test Run** before saving to try the script instantly; the per-step result, passed/failed checks and k6 output are shown. On a saved monitor the test runs the secret variables you left empty with their saved values.
- Use a **dedicated service account**; don't automate login with a real user account.
- Result: failed k6 check / exit 99 ⇒ FAIL, timeout ⇒ TIMEOUT, other errors ⇒ ERROR, otherwise ⇒ PASS.
- If the script never runs a \`check()\`, the result is **NO_CHECKS** (it ran but verified nothing) —
  scripts that only use \`options.thresholds\` are exempt. Wrap the request in \`try/catch\` and run
  **at least one \`check()\` in every path**, so the reason survives as a metric even if the request throws.
- If the check could not be run at all (concurrent k6 limit reached, or k6 not installed) the result is
  **SKIPPED**: nothing is written to history and no alert is raised — infrastructure saturation is not
  shown as an outage.
- When chasing slowness/timeouts, read the **“Where did it get stuck?”** breakdown: DNS → TCP → TLS →
  send → wait → receive. The stalled phase is visible directly (e.g. hanging in TLS → CA/proxy).
- The **Connection Diagnostics** tab probes the same target with/without proxy and with/without the
  corporate CA bundle, showing which combination works.
- Every saved script state is **versioned**; each run records the version it used, so when “it worked
  yesterday” you can diff and roll back.
`

const PAGESPEED_TR = `
## Sayfa Hızı izlemesi nasıl eklenir?

Bir sayfanın **ne kadar sürede yüklendiğini** ve **ne kadar ağırlaştığını** düzenli aralıkla ölçer.

**+ İzleme Ekle** ile formu açın.

### Zorunlu alanlar
- **Sayfa URL'i** — Ölçülecek sayfanın tam adresi (ör. \`https://www.example.com/kampanya\`). Şema yazmazsanız \`https://\` eklenir.
- **Takım** — İzlemenin sahibi ekip. Alarmlar bu takıma gider.

### Alarm eşikleri (dördü de opsiyonel)
Boş bıraktığınız metrik **alarm üretmez**. Eşiğin tam değeri ihlal sayılmaz; yalnız üstü sayılır.
- **Azami yükleme süresi (ms)** — HTML + tüm alt kaynakların toplam süresi.
- **Azami TTFB (ms)** — İlk bayta kadar geçen süre. "Sunucu mu yavaş, sayfa mı ağır" sorusunu ayırır.
- **Azami sayfa boyutu (KB)** — Toplam transfer.
- **Azami istek sayısı** — Şişmenin en erken işareti: yeni bir script eklendiğinde bayt az, istek çok artar.

### Diğer alanlar
- **Ad** — Boşsa URL kullanılır. **Grup** — mevcut/yeni.
- **Etiketler**, **E-posta bildirimi** — standart.
- **Kontrol aralığı** — Varsayılan 30 dk, **taban 5 dk**. Bir ölçüm onlarca istek demektir; daha sık ölçmek hem bu sistemi hem izlenen sayfayı gereksiz yorar.

### Gelişmiş (katlanır)
- **Zaman aşımı**, **Eşzamanlı istek** (1–20), **Teyit/Toparlanma** ayarları — standart.
- **User-Agent** — Boşsa kendini tanıtan varsayılan gider. WAF/bot koruması olan sayfalarda değiştirmeniz gerekebilir.
- **DNT başlığı** — Ölçümün takip edilmemesini talep eder.
- **Kurumsal vekil (proxy)** — Varsayılan **Doğrudan**: ölçüm pod'dan gider, vekil gecikmesi rakama karışmaz. **Envanterle aynı** / **Her zaman vekil üzerinden** yalnız vekilsiz erişilemeyen sayfalar için; vekil yolunda DNS/TCP/TLS faz kırılımı ölçülmez (— kalır). Kartta Proxy / Doğrudan rozeti gerçekte kullanılan yolu gösterir.
- **Tracker'ları ölçüm dışı bırak** — Açıkken bilinen analytics/tracker kaynakları ne indirilir ne sayılır; "kendi sayfam ne kadar ağır" sorusu üçüncü-taraf gürültüsünden arınır. Altındaki alandan kendi desenlerinizi ekleyebilirsiniz.
- **Kimlikli istekler** — Basic auth kullanıcı/parola. Parola **şifreli** saklanır ve ekrana bir daha dönmez; boş bırakmak "değiştirme" demektir, "sil" değil.
- **Özel istek başlıkları** — Yalnız yöneticiler düzenleyebilir (serbest başlık iç servislere doğru bir yetki yüzeyi açar). Şifreli saklanır.

### Ölçümün dürüst sınırı
Gerçek bir tarayıcı çalıştırılmaz, **JavaScript çalışmaz**. Bu yüzden LCP/CLS gibi Core Web Vitals
metrikleri iddia edilmez ve JS ile sonradan yüklenen kaynaklar sayıma girmez. Ölçülen şey
"sunucu ne kadar sürede veriyor ve sayfa ne kadar ağır". \`a[href]\` linkleri de sayılmaz —
tarayıcı onları indirmez.

### "Eşik aşıldı" kesinti midir?
**Hayır.** Eşik aşımı bir **performans** olayıdır: sayfa çalışıyor ama hedeflenenden ağır/yavaş.
Uptime yüzdenizi düşürmez. Sayfa **hiç alınamazsa** ayrı bir kesinti alarmı açılır.

### Sonucu nasıl okurum?
- Karttaki dört metrik son ölçümü gösterir; aşılan eşikler sarı rozet olarak listelenir.
- **Kaynaklar** sekmesi son ölçümün kırılımını en ağırdan hafife sıralar — sayfayı neyin ağırlaştırdığı buradan görülür.
- Eşik aşıldığı anların kırılımı **kalıcı** saklanır: üstteki tarih düğmeleriyle o ana dönebilirsiniz.
- **Grafik** sekmesinde süre / TTFB / boyut / istek sayısı arasında geçiş yapılır.
`

const PAGESPEED_EN = `
## How do I add a Page Speed monitor?

Measures, at a regular interval, **how long a page takes to load** and **how heavy it has become**.

Open the form with **+ Add Monitor**.

### Required fields
- **Page URL** — The full address of the page to measure (e.g. \`https://www.example.com/campaign\`). Leave out the scheme and \`https://\` is added for you.
- **Team** — The team that owns the monitor. Alerts go to them.

### Alert thresholds (all four optional)
A metric you leave blank raises **no alerts**. The threshold value itself is allowed; only going above it counts.
- **Max load time (ms)** — Total time for the HTML plus every sub-resource.
- **Max TTFB (ms)** — Time to first byte. This is what separates "the server is slow" from "the page is heavy".
- **Max page size (KB)** — Total transfer.
- **Max requests** — The earliest sign of bloat: add one script and the byte count barely moves while the request count jumps.

### Other fields
- **Name** — Falls back to the URL. **Group** — existing or new.
- **Tags**, **Email notifications** — as elsewhere.
- **Check interval** — 30 minutes by default, with a **5-minute floor**. One measurement means dozens of requests, so checking more often puts needless load on both this system and the page itself.

### Advanced (collapsible)
- **Timeout**, **Concurrent requests** (1–20), **Confirmation/recovery** settings — as elsewhere.
- **User-Agent** — Left blank, a default that identifies itself is sent. You may need to change it for pages behind a WAF or bot protection.
- **DNT header** — Asks that the measurement not be tracked.
- **Corporate proxy** — Default **Direct**: the measurement leaves the pod directly, so proxy latency never pollutes the figure. **Same as inventory** / **Always via proxy** only for pages that are unreachable without the proxy; on the proxy route the DNS/TCP/TLS phase breakdown is not measured (shown as —). The Proxy / Direct badge on the card shows the route actually taken.
- **Leave trackers out of the measurement** — When on, known analytics and tracker resources are neither downloaded nor counted, so "how heavy is my own page?" is not drowned out by third-party noise. Add your own patterns in the field below it.
- **Authenticated requests** — Basic auth username and password. The password is stored **encrypted** and never comes back to the screen; leaving it blank means "don't change it", not "delete it".
- **Custom request headers** — Administrators only, since an arbitrary header opens a route into internal services. Stored encrypted.

### What the measurement honestly is
No real browser is involved, so **JavaScript does not run**. Core Web Vitals such as LCP and CLS
are therefore not claimed, and resources injected later by scripts are not counted. What is
measured is how fast the server responds and how heavy the page is. \`a[href]\` links are not
counted either — a browser does not download them.

### Is "over threshold" an outage?
**No.** A breach is a **performance** event: the page works, it is just heavier or slower than you
wanted, and your uptime figure is untouched. If the page cannot be fetched **at all**, a separate
outage alert is raised.

### How do I read the result?
- The four figures on the card show the latest measurement; any breached thresholds appear as amber badges.
- The **Resources** tab lists the latest breakdown heaviest first — this is where you see what is weighing the page down.
- Breakdowns from the moments a threshold was breached are kept **permanently**: the date buttons above the table take you back to them.
- The **Chart** tab switches between load time, TTFB, size and request count.
`

// 7/24 izleme ekibi alanı (2026-09-27) — dokuz formda AYNI ortak alan (noc/forms/NocNotifyField), bu yüzden tek metin her
// türün rehberinin sonuna eklenir. Alan değişirse burayı da güncelle.
const NOC_TR = `
### 7/24 izleme ekibine bildir
- **7/24 izleme ekibine bildir** — Varsayılan **kapalı**. Açıkken bu izlemenin kritik uyarıları takımın e-postasına ek olarak kurumun 7/24 izleme ekibine (NOC) de gider; ekip gece ya da hafta sonu takımınızı telefonla arar. Hangi seviyeden itibaren gideceğini yönetici belirler (varsayılan **Kritik**). Takımın sessiz saatleri ve kişisel susturmalar bu e-postayı etkilemez; bakım pencereleri etkiler.
- **Gönderilecek 7/24 grupları** — Birden çok aktif 7/24 grubu varsa anahtarın altında görünür; varsayılan gruplar önseçilidir. Seçimi değiştirirseniz e-posta yalnız işaretli gruplara gider (**Varsayılan gruplara dön** ile geri alınır). En az bir grup seçili kalır.
- Yönetici bu türün 7/24 bildirimlerini **Ayarlar → 7/24 İzleme Ekibi**'nden kapattıysa formda uyarı çıkar: anahtar açık olsa da e-posta gitmez. Hiç aktif grup yoksa da gönderim olmaz — grup tanımı için yöneticinize başvurun.
- Açık izlemelerin kartında (Zengin görünüm) ve detay penceresinde **7/24** rozeti görünür. Birden çok izlemeyi toplu işlem çubuğundaki **7/24'e bildir: Aç / Kapat** ile tek seferde değiştirebilirsiniz.
`

const NOC_EN = `
### Notify the 24/7 monitoring team
- **Notify the 24/7 monitoring team** — **Off** by default. When on, critical alerts for this monitor go to your organisation's 24/7 monitoring team (NOC) as well as to your team's email address; they will ring your team at night or at the weekend. An administrator decides the lowest level that is sent (**Critical** by default). Your team's quiet hours and personal mutes don't affect this email; maintenance windows do.
- **24/7 groups to email** — Appears under the switch when there is more than one active 24/7 group; the default groups are preselected. If you change the selection, emails go only to the ticked groups (**Use the default groups** undoes it). At least one group stays ticked.
- If an administrator has switched off 24/7 alerts for this type under **Settings → 24/7 Monitoring Team**, the form warns you: nothing is sent even with the switch on. Nothing is sent either while there is no active group — ask your administrator to set one up.
- Monitors with it switched on show a **24/7** badge on their card (Rich view) and in the detail window. To change several monitors at once, use **Notify 24/7 team: On / Off** in the bulk action bar.
`

const DBQUERY_TR = `
## Veritabanı sorgu izlemesi nasıl eklenir?

Bir veritabanında **yalnız okuma yapan bir SELECT sorgusunu** düzenli aralıkla (ya da cron ile) çalıştırır; dönen sayıyı / satır sayısını / metni **sizin kurallarınızla** değerlendirir ve kural ihlal edilince alarm açar. Örnek: "son 15 dakikada başarısız ödeme sayısı 20'yi geçerse", "dünkü mutabakat dosyası işlenmemişse".

**+ Yeni İzleme** ile formu açın. Form bölümlere ayrılmıştır; üstteki düğmelerle bölümler arasında atlayabilirsiniz.

### Temel
- **Ad** — Takım içinde tekildir; alarmın anahtarıdır. Adı değiştirirseniz açık alarmlar yeni ada taşınır.
- **Takım**, **Grup**, **Etiketler** — standart (grup ve en az bir etiket zorunlu).
- **Bu alarm ne için?** — Alarmı alan kişinin ilk okuyacağı açıklama (5–2000 karakter). Alarm mailinde ve ayrıntı penceresinde görünür.

### Bağlantı
- Takımınızın **kayıtlı bağlantılarından** birini seçin (PostgreSQL, SQL Server, Oracle). Bağlantıları sayfa başlığındaki **Bağlantılar** düğmesinden ya da seçicinin yanındaki **Bağlantıları yönet** ile ekleyip deneyebilirsiniz.
- Bağlantılar takımın belgesidir: başka takım göremez; parola şifreli saklanır ve ekrana **asla** geri dönmez. İzlemeyi düzenleyebilen takım üyesi bağlantıyı da yönetir.
- Takımı değiştirirseniz seçili bağlantı sıfırlanır.

### Sorgu — güvenlik kuralları (kesin)
- **Yalnız SELECT** (ya da \`WITH … SELECT\`). INSERT / UPDATE / DELETE / MERGE, tablo ya da yetki değiştiren her komut, işlem komutları (COMMIT, ROLLBACK …), \`SELECT … INTO\`, \`FOR UPDATE\` gibi kilit alan ifadeler ve tehlikeli fonksiyonlar (ör. \`pg_sleep\`, \`xp_*\`, \`DBMS_*\`) reddedilir.
- **Tek ifade**: yalnız sonda tek bir \`;\` olabilir.
- **SQL Server'da her tablo** \`WITH (NOLOCK)\` taşımalıdır; kilit ipuçları (UPDLOCK, TABLOCK, HOLDLOCK …) yasaktır.
- En çok 10.000 karakter; ayrıştırılamayan sorgu kaydedilmez. Düzenleyici yazarken denetler ve sorunu satır:sütun ile gösterir.
- Sorgu salt-okunur bir oturumda, zaman aşımı ve satır tavanıyla çalışır; bekçi süre dolunca sorguyu iptal eder.
- **Şablondan başla** takımınızın kayıtlı sorgu şablonlarını getirir; **Şablon olarak kaydet** bu sorguyu, amacını ve kurallarını takımla paylaşır.

### Sorguyu dene — sonuç satırları GÖSTERİLMEZ
**Sorguyu dene** sorguyu kaydetmeden çalıştırır ve yalnız **durum, süre, satır sayısı, kolon adları ve türleri ve kural sonuçlarını** gösterir. Sorgunun döndürdüğü **satırlar hiçbir ekranda gösterilmez** — bu araç veri çekmek için değildir. Alarm anındaki satırlar yalnız alarm mailinde ve alarm ayrıntısında görünür (maskeleyeceğiniz kolonlar \`••••\` olur). **Maliyeti denetle** sorguyu çalıştırmadan planını okur (PostgreSQL / SQL Server); çok pahalı sorgular yönetici ayarına göre uyarı alır ya da kaydedilmez.

### Değerlendirme
- **Kurallar** (en çok 10): satır sayısı, bir kolonun değeri (ilk / en büyük / en küçük / toplam / ortalama), metin eşleşmesi ya da önceki çalıştırmaya göre değişim. Her kuralda **Uyarı** ve **Kritik** eşiği ayrı verilebilir.
- **Herhangi biri / Hepsi** — kurallardan biri mi yoksa hepsi mi ihlal edilince alarm açılsın.
- **Yavaş sorgu eşiği (ms)** — Boş = kapalı. Süre bu değeri aşınca ayrı bir "yavaş sorgu" uyarısı açılır.
- Eşik aşımı bir **iş alarmıdır**, kesinti değildir: kullanılabilirlik yüzdenizi düşürmez. Bağlantı ya da sorgu hatası ise kesinti alarmıdır.

### Zamanlama
- **Aralık** (en az 1 dk) ya da **cron** (İstanbul saati; iki çalışma arası en az 1 dk).
- **İzinli pencereler** / **yasak pencereler** (gün + saat aralığı), **resmî tatillerde çalışma**, **ek tarihler**. Pencere dışında beklemek gecikme sayılmaz.
- Düzenleyici sonraki 10 çalışmayı gösterir; hiç çalışmayacak bir zamanlama kaydedilmez.

### Sınırlar
- **Zaman aşımı** (5–60 sn) ve **en çok satır** — tavanları yönetici belirler. Satır tavanı aşılırsa sayı "≥ N" diye gösterilir.

### Alarm ve bildirim
- **Alarm seviyesi** bağlantı / sorgu hatası alarmının seviyesidir; eşik alarmlarının seviyesi kurallardan (Uyarı / Kritik) gelir.
- **Teyit** ve **kurtarma** — varsayılan 1 / 1.
- **Mail konusu şablonu** — Boşsa standart konu. Yer tutucular: \`{ad}\` \`{amac}\` \`{satir}\` \`{deger}\` \`{seviye}\` \`{baglanti}\` \`{zaman}\`.
- **Satırları maile ekle**, **mail kolonları** (boş = ilk 20 kolon) ve **maskelenecek kolonlar** (ör. TCKN, kart numarası).
- "Şimdi kontrol et" sonucu kaydeder ama **alarm açmaz** (standart kural); açık bir alarmı sağlıklı sonuçla kapatabilir.
`

const DBQUERY_EN = `
## How do I add a database query monitor?

Runs a **read-only SELECT query** against a database at a regular interval (or on a cron schedule), evaluates the returned number / row count / text against **your rules** and opens an alert when a rule is breached. Examples: "more than 20 failed payments in the last 15 minutes", "yesterday's reconciliation file has not been processed".

Open the form with **+ New Monitor**. The form is split into sections; the buttons at the top jump between them.

### Basics
- **Name** — Unique within the team; it is the alert key. If you rename the monitor, open alerts move to the new name.
- **Team**, **Group**, **Tags** — standard (a group and at least one tag are required).
- **What is this alert for?** — The first thing the person who receives the alert reads (5–2000 characters). Shown in the alert email and in the detail window.

### Connection
- Pick one of your team's **saved connections** (PostgreSQL, SQL Server, Oracle). Add and test connections with **Connections** in the page header or **Manage connections** next to the picker.
- Connections belong to the team: other teams can't see them; the password is stored encrypted and is **never** shown again. Anyone who can edit the monitor can manage the connection.
- Changing the team clears the selected connection.

### Query — safety rules (strict)
- **SELECT only** (or \`WITH … SELECT\`). INSERT / UPDATE / DELETE / MERGE, anything that changes tables or permissions, transaction commands (COMMIT, ROLLBACK …), \`SELECT … INTO\`, locking clauses such as \`FOR UPDATE\` and dangerous functions (e.g. \`pg_sleep\`, \`xp_*\`, \`DBMS_*\`) are rejected.
- **One statement**: only a single trailing \`;\` is allowed.
- **On SQL Server every table** must carry \`WITH (NOLOCK)\`; locking hints (UPDLOCK, TABLOCK, HOLDLOCK …) are not allowed.
- At most 10,000 characters; a query that can't be parsed is not saved. The editor checks as you type and points at the problem with line:column.
- The query runs in a read-only session with a timeout and a row cap; a watchdog cancels it when time runs out.
- **Start from a template** loads your team's saved query templates; **Save as template** shares this query, its purpose and its rules with the team.

### Try the query — result rows are NOT shown
**Try the query** runs the query without saving and shows only the **status, duration, row count, column names and types and the rule results**. The rows the query returns are **never shown on any screen** — this is not a data extraction tool. The rows at the moment of an alert appear only in the alert email and the alert details (columns you mask show as \`••••\`). **Check the cost** reads the query plan without running it (PostgreSQL / SQL Server); very expensive queries get a warning or are refused, depending on an administrator setting.

### Evaluation
- **Rules** (up to 10): row count, a column value (first / max / min / sum / average), a text match or a change compared with the previous run. Each rule can have separate **Warning** and **Critical** thresholds.
- **Any / All** — open the alert when any rule is breached or only when all of them are.
- **Slow query threshold (ms)** — Empty = off. A separate "slow query" warning opens when the duration exceeds it.
- A threshold breach is a **business alert**, not an outage: it doesn't lower your availability. A connection or query error is an outage alert.

### Schedule
- **Interval** (at least 1 min) or **cron** (Istanbul time; at least 1 min between runs).
- **Allowed windows** / **blackout windows** (days + time range), **skip public holidays**, **extra dates**. Waiting outside a window doesn't count as late.
- The editor shows the next 10 runs; a schedule that would never run is not saved.

### Limits
- **Timeout** (5–60 s) and **maximum rows** — an administrator sets the caps. When the row cap is hit the count shows as "≥ N".

### Alerting
- The **alert level** is the level of the connection / query error alert; threshold alerts take their level from the rules (Warning / Critical).
- **Confirmation** and **recovery** — 1 / 1 by default.
- **Email subject template** — Empty means the standard subject. Placeholders: \`{ad}\` (name) \`{amac}\` (purpose) \`{satir}\` (rows) \`{deger}\` (value) \`{seviye}\` (level) \`{baglanti}\` (connection) \`{zaman}\` (time).
- **Include rows in the email**, **email columns** (empty = the first 20 columns) and **masked columns** (e.g. national ID, card number).
- "Check now" records the result but **never opens an alert** (standard rule); a healthy result can close an open alert.
`

const HEARTBEAT_TR = `
## Nabız izlemesi nasıl eklenir?

Nabız izlemesi **pasiftir**: SiteMonitor hiçbir yere bağlanmaz. Zamanlanmış işiniz (cron, Windows Görev Zamanlayıcı, toplu iş, yedekleme) her çalıştığında SiteMonitor'e küçük bir **sinyal** (HTTP POST) gönderir. Beklenen sinyal **tolerans** süresi içinde gelmezse, iş **başarısız** sinyali gönderirse ya da **en uzun çalışma süresini** aşarsa alarm açılır. Bu alarmlar bir **iş alarmıdır**, kesinti değildir: kullanılabilirlik yüzdenizi düşürmez.

**+ Yeni İzleme** ile formu açın.

### Temel
- **Ad** — Tüm takımlarda tekildir; alarmın anahtarıdır.
- **Takım**, **Grup**, **Etiketler** — standart.
- **Bu iş ne yapar?** — İsteğe bağlı kısa açıklama (en çok 2000 karakter); alarm mailinde görünür.

### Beklenen sinyal zamanı
- **Aralık** (en az 1 dk) ya da **cron** (İstanbul saati). Örnek: her gün 02:00 çalışan yedek için \`0 2 * * *\`.
- **İzinli pencereler**, **yasak pencereler**, **resmî tatilleri atla** ve **ek tarihler** — bu dönemlerde sinyal beklenmez, gecikme sayılmaz.
- Önizleme sonraki 10 beklenen anı ve her birinin **en geç** saatini (beklenen an + tolerans) gösterir.

### Tolerans ve çalışma süresi
- **Tolerans** — Beklenen andan sonra sinyalin gelmesi için tanınan süre (30 sn – 24 sa; varsayılan 5 dk). Süre dolunca **Gecikti** alarmı açılır.
- **En uzun çalışma süresi** — İsteğe bağlı. İş başlarken \`/start\` gönderiyorsa ve bu süre içinde bitiş sinyali gelmezse **Süre aşımı** alarmı açılır.

### Anahtar
- Kaydettiğinizde SiteMonitor işe özel bir **anahtar** üretir ve gösterir. Kopyalayın ve işin çalıştığı sunucuda saklayın (ör. izinleri 600 olan bir dosyada ya da \`SM_HEARTBEAT_KEY\` ortam değişkeninde).
- Yeni anahtarlar şifreli saklanır: izlemenin **kendi takımında** izlemeyi yönetebilenler anahtarı **Bağlantı** sekmesindeki **Anahtarı göster** ile yeniden görebilir (30 sn sonra kendiliğinden gizlenir; her görüntüleme denetim kaydına yazılır ve dakika / saat başına sınırlıdır). Bu özellikten önce üretilen bir anahtar gösterilemez — bir kez yenileyin.
- Anahtar \`X-Heartbeat-Key\` başlığıyla gönderilir; **adrese yazılmaz** (adreste anahtar olan istek reddedilir).
- Anahtar sızdıysa **Anahtarı yenile**: yenisi üretilir, eskisi hemen ya da seçtiğiniz süre (1 saat / 1 gün) sonra geçersiz olur. Yalnız izlemenin kendi takımı yenileyebilir.

### Sinyal gönderme
- **Başarı**: \`POST <adres>\` (ya da \`<adres>/success\`) — **Başarısız**: \`POST <adres>/fail\` (gövdeye kısa bir hata metni ekleyebilirsiniz; en çok 8 KB) — **Başladı**: \`POST <adres>/start\`. Yalnız POST kabul edilir.
- İsteğe bağlı başlıklar: \`X-Heartbeat-Exit-Code\` (çıkış kodu; başarı adresinde 0 dışındaki değer hata sayılır), \`X-Heartbeat-Run-Id\` (aynı çalışmanın başlangıç ve bitişini eşler). Aynı alanlar JSON gövdede de (\`message\`, \`run_id\`, \`exit_code\`) gönderilebilir.
- **Bağlantı** sekmesinde kabuk (curl, wget, sarmalayıcı), Windows (PowerShell, CMD, Görev Zamanlayıcı), programlama dilleri (Python, Node.js, Java, C#, Go, PHP, Ruby) ve zamanlayıcı / CI (cron, systemd, Kubernetes, Jenkins, GitLab, GitHub Actions, Ansible, Docker) örnekleri hazırdır. Sayfa başlığındaki **Nasıl kullanılır?** tüm istek / yanıt başvurusunu ve sorun gidermeyi açar.
- **İzinli kaynaklar** — İsteğe bağlı IP / CIDR listesi (en çok 20). Doluysa yalnız bu adreslerden gelen sinyal kabul edilir.

### Durumlar
- **Zamanında** — son sinyal beklenen sürede geldi. **Çalışıyor** — iş başladı, bitiş bekleniyor. **İlk sinyal bekleniyor** — henüz hiç sinyal gelmedi.
- **Gecikti**, **Başarısız**, **Süre aşımı** — sorun durumları; alarm açılır.
- **Anahtar yok** — anahtar üretilmemiş; iş sinyal gönderemez, alarm açılmaz. Kart **Anahtar oluştur** önerir.

### Alarm ve bildirim
- Standart: alarm seviyesi, e-posta / push kanalları, bildirim grubu, 7/24 ekibi. "Şimdi kontrol et" yoktur — durum yalnız işin sinyalleriyle değişir.
- Gecikme alarmı ilk zamanında başarı sinyaliyle, başarısızlık alarmı ilk başarı sinyaliyle kendiliğinden kapanır.
`

const HEARTBEAT_EN = `
## How do I add a heartbeat monitor?

A heartbeat monitor is **passive**: SiteMonitor connects to nothing. Each time your scheduled job (cron, Windows Task Scheduler, batch job, backup) runs, it sends SiteMonitor a small **signal** (HTTP POST). An alert opens when the expected signal does not arrive within the **grace** period, when the job sends a **failure** signal, or when it runs longer than its **maximum runtime**. These are **business alerts**, not outages: they don't lower your availability.

Open the form with **+ New Monitor**.

### Basics
- **Name** — Unique across all teams; it is the alert key.
- **Team**, **Group**, **Tags** — standard.
- **What does this job do?** — An optional short description (up to 2000 characters); shown in the alert email.

### Expected signal time
- **Interval** (at least 1 min) or **cron** (Istanbul time). Example: \`0 2 * * *\` for a backup that runs every day at 02:00.
- **Allowed windows**, **blackout windows**, **skip public holidays** and **extra dates** — no signal is expected then, so nothing counts as late.
- The preview shows the next 10 expected moments and the **latest** time for each (expected moment + grace).

### Grace and runtime
- **Grace** — How long after the expected moment the signal may still arrive (30 s – 24 h; 5 min by default). When it runs out, a **Late** alert opens.
- **Maximum runtime** — Optional. When the job sends \`/start\` and no end signal arrives within this time, an **Overrun** alert opens.

### Key
- When you save, SiteMonitor generates a **key** for the job and shows it. Copy it and keep it on the server that runs the job (e.g. in a file with permissions 600, or in the \`SM_HEARTBEAT_KEY\` environment variable).
- New keys are stored encrypted: people of the monitor's **own team** who can manage it can view the key again with **Show key** on the **Connection** tab (it hides itself after 30 s; every view is written to the audit log and limited per minute / hour). A key generated before this feature can't be shown — rotate it once.
- The key is sent in the \`X-Heartbeat-Key\` header; it is **never put in the address** (a request with the key in the address is refused).
- If the key leaked, use **Rotate key**: a new one is generated and the old one stops working at once or after the period you choose (1 hour / 1 day). Only the monitor's own team can rotate it.

### Sending signals
- **Success**: \`POST <address>\` (or \`<address>/success\`) — **Failure**: \`POST <address>/fail\` (you may put a short error text in the body; up to 8 KB) — **Started**: \`POST <address>/start\`. Only POST is accepted.
- Optional headers: \`X-Heartbeat-Exit-Code\` (exit code; on the success address any value other than 0 counts as a failure), \`X-Heartbeat-Run-Id\` (pairs the start and the end of one run). The same fields can go in a JSON body (\`message\`, \`run_id\`, \`exit_code\`).
- The **Connection** tab has ready-made examples for the shell (curl, wget, a wrapper), Windows (PowerShell, CMD, Task Scheduler), languages (Python, Node.js, Java, C#, Go, PHP, Ruby) and schedulers / CI (cron, systemd, Kubernetes, Jenkins, GitLab, GitHub Actions, Ansible, Docker). **How to use** in the page header opens the full request / response reference and troubleshooting.
- **Allowed sources** — An optional list of IP addresses / CIDR ranges (up to 20). When set, only signals from these addresses are accepted.

### States
- **On time** — the last signal arrived in time. **Running** — the job started, its end is awaited. **Waiting for the first signal** — no signal has arrived yet.
- **Late**, **Failed**, **Overrun** — problem states; an alert opens.
- **No key** — no key was generated; the job can't send signals and no alert opens. The card offers **Create key**.

### Alerting
- Standard: alert level, email / push channels, notification group, 24/7 team. There is no "Check now" — the state changes only with the job's signals.
- A late alert closes by itself with the next on-time success signal, a failure alert with the next success signal.
`

export const MONITOR_GUIDES = {
  http:     { tr: HTTP_TR + NOC_TR,     en: HTTP_EN + NOC_EN },
  port:     { tr: PORT_TR + NOC_TR,     en: PORT_EN + NOC_EN },
  dns:      { tr: DNS_TR + NOC_TR,      en: DNS_EN + NOC_EN },
  keyword:  { tr: KEYWORD_TR + NOC_TR,  en: KEYWORD_EN + NOC_EN },
  ping:     { tr: PING_TR + NOC_TR,     en: PING_EN + NOC_EN },
  page:     { tr: PAGE_TR + NOC_TR,     en: PAGE_EN + NOC_EN },
  domain:   { tr: DOMAIN_TR + NOC_TR,   en: DOMAIN_EN + NOC_EN },
  pagespeed: { tr: PAGESPEED_TR + NOC_TR, en: PAGESPEED_EN + NOC_EN },
  scripted: { tr: SCRIPTED_TR + NOC_TR, en: SCRIPTED_EN + NOC_EN },
  dbquery:  { tr: DBQUERY_TR + NOC_TR,  en: DBQUERY_EN + NOC_EN },
  heartbeat: { tr: HEARTBEAT_TR + NOC_TR, en: HEARTBEAT_EN + NOC_EN },
}
