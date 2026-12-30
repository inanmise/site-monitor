// Kuantum geçişi paket G2 (2026-12-12) — ESKİ İSTEMCİ UYUMLULUK KATALOĞU. Saf veri: istemci aileleri TLS 1.3, hibrit
// kuantum-sonrası anahtar değişimi (X25519MLKEM768) ve büyük ClientHello (paket F4 `pq_hello_compat`) açısından nerede
// durur. KESİN KURAL: emin olunmayan sürüm numarası ya da tarih YAZILMAZ — destek sürüme bağlıysa durum `version`
// ("Sürüme bağlı — üreticinin güncel belgesine bakın") olur. Bir girdide sürüm numarası geçecekse `sources` dolu olmak
// zorundadır (kapı: clientCompatCatalog.test.js). Katalog değiştikçe COMPILED_AT güncellenir.

/** Derlenme günü (yyyy-MM-dd) — sayfada gösterilir; bilgi bu günün bilgisidir. */
export const COMPILED_AT = '2026-12-26'

/** Destek durumları (anahtarlar kalıcı; metin i18n `pqcc.st.<code>`). */
export const SUPPORT = ['current', 'version', 'library', 'os', 'rare', 'none']
/** Büyük ClientHello satırı durumları (`pqcc.hello.<code>`). */
export const HELLO = ['sends', 'depends', 'drops', 'not_client']
/** Kategoriler (`pqcc.cat.<code>`). */
export const CATEGORIES = ['browser', 'runtime', 'library', 'os', 'tool', 'device']

/**
 * Girdi: `id`, `category`, `name` {tr, en}, `tls13`, `pq` (SUPPORT kodu), `hello` (HELLO kodu), `note` {tr, en},
 * isteğe bağlı `sources` (sürüm / tarih anan metin varsa ZORUNLU).
 */
export const CLIENT_CATALOG = [
  {
    id: 'chromium', category: 'browser',
    name: { tr: 'Chromium tabanlı tarayıcılar (Chrome, Edge)', en: 'Chromium-based browsers (Chrome, Edge)' },
    tls13: 'current', pq: 'current', hello: 'sends',
    note: {
      tr: 'Güncel sürümler hibrit anahtar değişimini varsayılan olarak sunar; bu yüzden ClientHello büyüktür. Yolda büyük ClientHello’yu düşüren bir cihaz varsa bağlantı kurulamayabilir. 15 Mart 2027 P-256 CA kuralı da bu tarayıcıların kuralıdır.',
      en: 'Current versions offer the hybrid key exchange by default, so the ClientHello is large. If a device on the path drops large ClientHello messages the connection may fail. The 15 March 2027 P-256 CA rule is also these browsers’ rule.',
    },
  },
  {
    id: 'firefox', category: 'browser',
    name: { tr: 'Mozilla Firefox', en: 'Mozilla Firefox' },
    tls13: 'current', pq: 'version', hello: 'depends',
    note: {
      tr: 'TLS 1.3 güncel sürümlerde vardır. Hibrit anahtar değişiminin varsayılan durumu sürüme ve platforma bağlıdır; üreticinin güncel belgesine bakın.',
      en: 'TLS 1.3 is available in current versions. Whether the hybrid key exchange is on by default depends on the version and platform; check the vendor’s current documentation.',
    },
  },
  {
    id: 'apple', category: 'os',
    name: { tr: 'Apple platformları (Safari, iOS, macOS uygulamaları)', en: 'Apple platforms (Safari, iOS, macOS apps)' },
    tls13: 'current', pq: 'os', hello: 'depends',
    note: {
      tr: 'Apple’a göre iOS, iPadOS, macOS ve visionOS 26 sistem TLS bileşeni (URLSession, Network.framework) hibrit X25519MLKEM768 anahtar değişimini varsayılan olarak sunar; bu sürümlerde ClientHello büyüktür. Uygulamanın kendi TLS kütüphanesini kullanıp kullanmadığı ayrıca önemlidir. Safari adı belgede ayrıca geçmez — üreticinin güncel belgesine bakın.',
      en: 'According to Apple, the system TLS component (URLSession, Network.framework) in iOS, iPadOS, macOS and visionOS 26 offers the hybrid X25519MLKEM768 key exchange by default, so the ClientHello is large on these versions. Whether an app uses its own TLS library also matters. Safari is not named separately in the document — check the vendor’s current documentation.',
    },
    sources: [
      'https://support.apple.com/en-us/122756',
      'https://support.apple.com/en-au/guide/security/secc7c82e533/web',
    ],
  },
  {
    id: 'android', category: 'os',
    name: { tr: 'Android uygulamaları ve WebView', en: 'Android apps and WebView' },
    tls13: 'version', pq: 'version', hello: 'depends',
    note: {
      tr: 'Uygulama sistemin TLS yığınını ya da kendi gömülü kütüphanesini kullanabilir; eski cihazlarda güncelleme gelmeyebilir. Destek sürüme bağlıdır — üreticinin güncel belgesine bakın.',
      en: 'An app may use the system TLS stack or its own embedded library; older devices may not get updates. Support depends on the version — check the vendor’s current documentation.',
    },
  },
  {
    id: 'windows', category: 'os',
    name: { tr: 'Windows (SChannel kullanan uygulamalar)', en: 'Windows (apps using SChannel)' },
    tls13: 'version', pq: 'version', hello: 'depends',
    note: {
      tr: 'Sistem TLS bileşenini kullanan uygulamaların desteği Windows sürümüne ve güncellemelerine bağlıdır; üreticinin güncel belgesine bakın.',
      en: 'Support for apps using the system TLS component depends on the Windows version and its updates; check the vendor’s current documentation.',
    },
  },
  {
    id: 'java', category: 'runtime',
    name: { tr: 'Java (JDK / JRE uygulamaları)', en: 'Java (JDK / JRE applications)' },
    tls13: 'version', pq: 'version', hello: 'depends',
    note: {
      tr: 'TLS 1.3 ve hibrit anahtar değişimi desteği Java sürümüne ve sağlayıcısına bağlıdır; eski sürümlerde yoktur. Üreticinin güncel belgesine bakın. Uygulama ayrı bir TLS kütüphanesi taşıyorsa o belirleyicidir.',
      en: 'TLS 1.3 and hybrid key exchange support depend on the Java version and provider; older versions lack them. Check the vendor’s current documentation. If the application bundles a separate TLS library, that library decides.',
    },
  },
  {
    id: 'dotnet', category: 'runtime',
    name: { tr: '.NET uygulamaları', en: '.NET applications' },
    tls13: 'os', pq: 'os', hello: 'depends',
    note: {
      tr: '.NET, TLS için çoğunlukla işletim sisteminin bileşenini kullanır (Windows’ta SChannel, Linux’ta OpenSSL); destek oradan gelir.',
      en: '.NET mostly uses the operating system’s TLS component (SChannel on Windows, OpenSSL on Linux); support comes from there.',
    },
  },
  {
    id: 'openssl', category: 'library',
    name: { tr: 'OpenSSL kullanan sunucu ve istemciler', en: 'Servers and clients using OpenSSL' },
    tls13: 'version', pq: 'version', hello: 'depends',
    note: {
      tr: 'TLS 1.3 ve hibrit grup desteği OpenSSL sürümüne ve derleme seçeneklerine bağlıdır; sistemdeki OpenSSL ile uygulamanın gömdüğü OpenSSL farklı olabilir. Üreticinin güncel belgesine bakın.',
      en: 'TLS 1.3 and hybrid group support depend on the OpenSSL version and build options; the system OpenSSL and the one an application bundles may differ. Check the vendor’s current documentation.',
    },
  },
  {
    id: 'go', category: 'runtime',
    name: { tr: 'Go uygulamaları (crypto/tls)', en: 'Go applications (crypto/tls)' },
    tls13: 'current', pq: 'version', hello: 'depends',
    note: {
      tr: 'TLS 1.3 güncel sürümlerde vardır. Hibrit anahtar değişiminin varsayılan durumu Go sürümüne ve uygulamanın ayarına bağlıdır; üreticinin güncel belgesine bakın.',
      en: 'TLS 1.3 is available in current versions. Whether the hybrid key exchange is on by default depends on the Go version and the application’s settings; check the vendor’s current documentation.',
    },
  },
  {
    id: 'python-node', category: 'runtime',
    name: { tr: 'Python ve Node.js uygulamaları', en: 'Python and Node.js applications' },
    tls13: 'library', pq: 'library', hello: 'depends',
    note: {
      tr: 'İkisi de TLS’i bağlı oldukları kütüphane (çoğunlukla OpenSSL) üzerinden yapar; destek o kütüphanenin sürümüne bağlıdır.',
      en: 'Both do TLS through the library they are linked against (usually OpenSSL); support depends on that library’s version.',
    },
  },
  {
    id: 'curl', category: 'tool',
    name: { tr: 'curl, wget ve betikler', en: 'curl, wget and scripts' },
    tls13: 'library', pq: 'library', hello: 'depends',
    note: {
      tr: 'Bu araçlar derlendikleri TLS kütüphanesini kullanır; aynı araç iki makinede farklı davranabilir. Otomasyon betiklerini hibrit anahtar değişimini açmadan önce deneyin.',
      en: 'These tools use the TLS library they were built with; the same tool can behave differently on two machines. Try automation scripts before enabling the hybrid key exchange.',
    },
  },
  {
    id: 'middlebox', category: 'device',
    name: { tr: 'Eski kurumsal cihazlar: güvenlik duvarı, IPS, yük dengeleyici, TLS denetim / proxy', en: 'Older enterprise devices: firewall, IPS, load balancer, TLS inspection / proxy' },
    tls13: 'rare', pq: 'none', hello: 'drops',
    note: {
      tr: 'Asıl risk burada: ClientHello’nun tek pakete sığdığını varsayan cihazlar büyük (hibrit) ClientHello’yu düşürebilir ya da bağlantıyı keser. İstemci ve sunucu hazır olsa bile yol başarısız olur. Cihaz yazılımını güncelleyin ya da yapılandırın; destek sürüme bağlıdır — üreticinin güncel belgesine bakın.',
      en: 'This is the main risk: devices that assume the ClientHello fits in one packet may drop a large (hybrid) ClientHello or reset the connection. The path fails even when client and server are ready. Update or configure the device software; support depends on the version — check the vendor’s current documentation.',
    },
  },
  {
    id: 'embedded', category: 'device',
    name: { tr: 'Gömülü ve eski cihazlar (POS, IoT, yazıcı, eski mobil uygulama)', en: 'Embedded and legacy devices (POS, IoT, printers, old mobile apps)' },
    tls13: 'rare', pq: 'none', hello: 'not_client',
    note: {
      tr: 'Çoğu güncelleme almaz; TLS 1.3 bile olmayabilir. Bu istemciler kullanılan bir uç noktada hibrit anahtar değişimi açıldığında klasik anahtar değişimine geri düşmelidir — sunucunun klasik grubu da sunmaya devam ettiğinden emin olun.',
      en: 'Most get no updates; even TLS 1.3 may be missing. When the hybrid key exchange is enabled on an endpoint they use, these clients must fall back to the classic key exchange — make sure the server keeps offering the classic group too.',
    },
  },
]

/** Arama için katlama (Türkçe İ / ı, aksan). */
export function foldText(s) {
  return String(s ?? '').toLocaleLowerCase('tr-TR').replace(/ı/g, 'i').normalize('NFD').replace(/[̀-ͯ]/g, '')
}

/** Kataloğu süz: `q` ad ve notta (her iki dil) Türkçe katlamayla, `category` 'all' ya da CATEGORIES'tan. */
export function filterCatalog(entries, { q = '', category = 'all' } = {}) {
  const needle = foldText(q).trim()
  return (entries || []).filter((e) => {
    if (category !== 'all' && e.category !== category) return false
    if (!needle) return true
    return foldText([e.name?.tr, e.name?.en, e.note?.tr, e.note?.en].join(' ')).includes(needle)
  })
}

/**
 * Katalog doğrulaması (kapı): kodlar listeden, iki dil dolu, sürüm / tarih anan metin varsa `sources` dolu.
 * Dönen değer: sorun listesi (boş = geçerli).
 */
export function catalogProblems(entries = CLIENT_CATALOG) {
  const out = []
  const ids = new Set()
  const versionLike = /\b\d+\.\d+(\.\d+)?\b|\b(19|20)\d{2}\b|\bv\d+\b/i
  for (const e of entries) {
    if (!e.id || ids.has(e.id)) out.push(`${e.id}: id`)
    ids.add(e.id)
    if (!CATEGORIES.includes(e.category)) out.push(`${e.id}: category`)
    for (const k of ['tls13', 'pq']) if (!SUPPORT.includes(e[k])) out.push(`${e.id}: ${k}`)
    if (!HELLO.includes(e.hello)) out.push(`${e.id}: hello`)
    for (const l of ['tr', 'en']) {
      if (!e.name?.[l] || !e.note?.[l]) out.push(`${e.id}: text ${l}`)
      // İzinli: Chrome kuralının günü (ürünün kendi kuralı) ve protokol adı "TLS 1.x". Başka sürüm / yıl kaynaksız yazılmaz.
      const text = `${e.name?.[l] || ''} ${e.note?.[l] || ''}`.replace(/15 (Mart|March) 2027/g, '').replace(/TLS 1\.[0-3]/g, '')
      if (versionLike.test(text) && !(Array.isArray(e.sources) && e.sources.length)) out.push(`${e.id}: version without source (${l})`)
    }
  }
  return out
}
