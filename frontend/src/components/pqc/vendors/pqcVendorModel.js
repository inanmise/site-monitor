// Kuantum geçişi paket G2 (2026-12-12) — tedarikçi / dış taraf takibinin SAF kuralları: durumlar, sayımlar, süzgeç,
// yalnız-değişen-alan gövdesi, istemci alan kuralları (sunucunun aynısı) ve hazır talep mektubu (TR + EN).
// Mektup İSTEMCİDE üretilir; sunucu e-posta göndermez. Sürüm numarası UYDURULMAZ: hibrit anahtar değişimi desteği
// "sürüme bağlıdır — üreticinin güncel belgesine bakın" diye yazılır.

/** Java `PqcVendorService.STATUSES` ile AYNI sıra (adlar kalıcı). */
export const VENDOR_STATUSES = ['NOT_CONTACTED', 'CONTACTED', 'RESPONDED', 'PLANNED', 'DONE', 'NO_RESPONSE']
/** Java `PqcVendorService.FIELDS`. */
export const VENDOR_FIELDS = ['status', 'vendor_name', 'vendor_contact', 'last_contact_date', 'expected_date', 'note']
/** Java sınırları (`VENDOR_NAME_MAX`, `CONTACT_MAX`, `NOTE_MAX`). */
export const VENDOR_LIMITS = { vendor_name: 200, vendor_contact: 300, note: 1000 }
/** Chrome kuralının günü (Java `PqcOverviewService.DEADLINE`). */
export const CHROME_RULE_DAY = '2027-03-15'

/** Tablo ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const VENDOR_TABLE_MIN_PX = 760

/** Süzgeç seçenekleri: tümü, her durum, gecikmiş, çözülmüş (seviyesi düzelmiş). */
export const VENDOR_FILTERS = ['all', ...VENDOR_STATUSES, 'overdue', 'resolved']

/**
 * Durum tonu. Yalnız sorun gerçekten geçmişse yeşil: DONE + etkin sorun yok. DONE ama ölçüm hâlâ CRITICAL / RISK
 * diyorsa uyarı (tedarikçi "bitti" dedi, ölçüm doğrulamadı). Yanıt yok ve gecikme uyarı; diğerleri nötr / bilgi.
 */
export function statusTone(item, today) {
  const s = statusOf(item)
  if (s === 'DONE') return item?.active_issue === false ? 'success' : 'warning'
  if (s === 'NO_RESPONSE') return 'warning'
  if (isOverdue(item, today)) return 'warning'
  if (s === 'NOT_CONTACTED') return 'neutral'
  return 'info'
}

export function statusOf(item) {
  const s = item?.request?.status
  return VENDOR_STATUSES.includes(s) ? s : 'NOT_CONTACTED'
}

/** Beklenen tarih geçmiş, iş bitmemiş ve sorun sürüyorsa gecikmiş (bugün = sunucunun İstanbul günü). */
export function isOverdue(item, today) {
  const d = item?.request?.expected_date
  if (!d || !today || item?.active_issue !== true) return false
  if (statusOf(item) === 'DONE') return false
  return String(d) < String(today)
}

/** Kutucuk sayıları — her durum (sıfırlar dâhil) + gecikmiş + çözülmüş (yalnız active_issue === false) + bilinmeyen. */
export function vendorCounts(items, today) {
  const by = Object.fromEntries(VENDOR_STATUSES.map((s) => [s, 0]))
  let overdue = 0
  let resolved = 0
  let active = 0
  let unknown = 0
  for (const it of items || []) {
    by[statusOf(it)] += 1
    // Bilinmeyen (alan yok / okunamadı) asla "çözülmüş" sayılmaz — çözülmüş yeşil boyanır.
    if (it?.active_issue === true) active += 1
    else if (it?.active_issue === false) resolved += 1
    else unknown += 1
    if (isOverdue(it, today)) overdue += 1
  }
  return { total: (items || []).length, by_status: by, overdue, resolved, active, unknown }
}

/**
 * Sunucunun `counts` alanı (paket H, 2026-12-24): liste en çok `LIST_MAX` satır taşır, sunucu sayıları TÜM kayıtlar
 * üzerinden. Biçim bozuksa / yoksa (eski sunucu) null. `unknown` yoksa null (bilinmiyor — sıfır sayılmaz).
 */
export function serverCounts(data) {
  const c = data?.counts
  if (!c || typeof c !== 'object' || !Number.isFinite(c.total) || !c.by_status || typeof c.by_status !== 'object') return null
  const n = (v) => (Number.isFinite(v) && v >= 0 ? v : 0)
  return {
    total: n(c.total),
    by_status: Object.fromEntries(VENDOR_STATUSES.map((s) => [s, n(c.by_status[s])])),
    overdue: n(c.overdue),
    resolved: n(c.resolved),
    active: n(c.active),
    unknown: Number.isFinite(c.unknown) ? c.unknown : null,
  }
}

/** Kutucuk sayıları: sunucu sayıları varsa onlar, yoksa yüklenen satırların istemci sayımı. */
export function tileCounts(data, items, today) {
  const server = serverCounts(data)
  if (server) return server
  // Sunucu sayımı yokken liste kesikse yüklenen satırların sayımı alt sınırdır ("en az N")
  const own = vendorCounts(items, today)
  return data?.truncated === true ? { ...own, atLeast: true } : own
}

function fold(s) {
  return String(s ?? '').toLocaleLowerCase('tr-TR').replace(/ı/g, 'i').normalize('NFD').replace(/[̀-ͯ]/g, '')
}

/** Süz: `filter` VENDOR_FILTERS'tan; `q` alan adı, takım, tedarikçi adı / iletişiminde arar (Türkçe katlama). */
export function filterVendors(items, { filter = 'all', q = '', today } = {}) {
  const needle = fold(q).trim()
  return (items || []).filter((it) => {
    if (filter === 'overdue' && !isOverdue(it, today)) return false
    if (filter === 'resolved' && it?.active_issue !== false) return false
    if (VENDOR_STATUSES.includes(filter) && statusOf(it) !== filter) return false
    if (needle) {
      const hay = fold([it?.domain, it?.team_name, it?.request?.vendor_name, it?.request?.vendor_contact].filter(Boolean).join(' '))
      if (!hay.includes(needle)) return false
    }
    return true
  })
}

/** Düzenleme formunun ilk değerleri (talep yoksa boş + NOT_CONTACTED). */
export function vendorForm(item) {
  const r = item?.request || null
  return {
    status: statusOf(item),
    vendor_name: r?.vendor_name ?? '',
    vendor_contact: r?.vendor_contact ?? '',
    last_contact_date: r?.last_contact_date ?? '',
    expected_date: r?.expected_date ?? '',
    note: r?.note ?? '',
  }
}

function norm(field, v) {
  if (v == null) return null
  let s = String(v)
  if (field !== 'note') s = s.replace(/[\r\n\t]+/g, ' ')
  s = s.trim()
  return s === '' ? null : s
}

/** Yalnız değişen alanlar + okunan sürüm. Değişen yoksa null (istek gönderilmez). */
export function vendorSaveBody(form, item) {
  const base = vendorForm(item)
  const body = {}
  for (const f of VENDOR_FIELDS) {
    const a = norm(f, form?.[f])
    const b = norm(f, base[f])
    if (a !== b) body[f] = a
  }
  if (!Object.keys(body).length) return null
  body.version = Number(item?.request?.version) || 0
  return body
}

function codePoints(s) {
  return [...String(s ?? '')].length
}

function validDay(v) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(v)) return false
  const [y, m, d] = v.split('-').map(Number)
  if (y < 2000 || y > 2100) return false
  const dt = new Date(Date.UTC(y, m - 1, d))
  return dt.getUTCFullYear() === y && dt.getUTCMonth() === m - 1 && dt.getUTCDate() === d
}

/**
 * İstemci alan kuralları = sunucunun aynısı (uzunluk, gün biçimi, son temas gelecekte olamaz). Yalnız DEĞİŞEN alanlar
 * denetlenir — eski bir değer ilgisiz bir düzenlemeyi kilitlemez. Dönen değer: alan → i18n anahtarı (+ parametre).
 */
export function vendorFieldProblems(form, item, today) {
  const body = vendorSaveBody(form, item) || {}
  const out = {}
  for (const [f, max] of Object.entries(VENDOR_LIMITS)) {
    if (f in body && body[f] != null && codePoints(body[f]) > max) out[f] = { key: 'pqv.err.tooLong', arg: max }
  }
  for (const f of ['last_contact_date', 'expected_date']) {
    if (!(f in body) || body[f] == null) continue
    if (!validDay(body[f])) out[f] = { key: 'pqv.err.day' }
    else if (f === 'last_contact_date' && today && body[f] > today) out[f] = { key: 'pqv.err.future' }
  }
  return out
}

/** İlk e-posta biçimli parça (iletişim alanında ad + adres olabilir). */
export function emailOf(contact) {
  const m = String(contact ?? '').match(/[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,253}\.[A-Za-z]{2,24}/)
  return m ? m[0] : null
}

/** mailto bağlantısının üst sınırı — üstündeyse gövde konmaz (kullanıcı "Kopyala" ile yapıştırır). */
export const MAILTO_MAX = 1800

/** `mailto:` bağlantısı — adres yoksa null; çok uzunsa yalnız konu (`bodyOmitted`). */
export function mailtoHref(contact, subject, body) {
  const to = emailOf(contact)
  if (!to) return null
  const base = `mailto:${encodeURIComponent(to)}?subject=${encodeURIComponent(subject)}`
  const full = `${base}&body=${encodeURIComponent(body)}`
  return full.length <= MAILTO_MAX ? { href: full, bodyOmitted: false } : { href: base, bodyOmitted: true }
}

// ── Mektup metinleri (UI dilinden bağımsız seçilebilir; i18n sözlüğünde DEĞİL, çünkü mektup dili ayrı seçilir) ────────

const LEVEL_TEXT = {
  tr: { CRITICAL: 'Kritik', RISK: 'Riskli', PARTIAL: 'Kısmen hazır', READY: 'Hazır', UNKNOWN: 'Bilinmiyor', NOT_APPLICABLE: 'Uygulanmaz' },
  en: { CRITICAL: 'Critical', RISK: 'At risk', PARTIAL: 'Partly ready', READY: 'Ready', UNKNOWN: 'Unknown', NOT_APPLICABLE: 'Not applicable' },
}

/** Mektuptaki bulgu cümleleri — `PqcReadiness.REASONS` kodlarının her biri (bilinmeyen kod yazılmaz). */
export const LETTER_REASONS = {
  tr: {
    CHROME_P256_CA: 'Sertifika zincirinde Chrome Kök Deposu’na bağlı, anahtarı ECDSA P-256 olan bir CA sertifikası var.',
    NO_TLS13: 'Sunucu TLS 1.3 sunmuyor.',
    NO_PQ_KEX: 'Sunucu hibrit kuantum-sonrası anahtar değişimini (X25519MLKEM768) seçmiyor.',
    LEAF_P256: 'Sunucu sertifikasının kendi anahtarı ECDSA P-256 (zincir kuralını tek başına tetiklemez, bilgi amaçlı).',
    KEX_UNMEASURED: 'Anahtar değişimi ölçülemedi.',
    CHAIN_UNKNOWN: 'Sertifika zinciri doğrulanamadı.',
    PRIVATE_PKI: 'Zincir özel (kurumsal) bir kök sertifikaya bağlı.',
    LARGE_HELLO_DROPPED: 'Büyük (hibrit) ClientHello mesajı yanıtsız kalıyor; yoldaki bir ara cihaz onu düşürüyor olabilir.',
    PQ_DRAFT_GROUP: 'Sunucu standart hibrit grup yerine yalnız eski taslak grubu (X25519Kyber768Draft00) kabul ediyor; güncel tarayıcılar bu grubu artık sunmuyor.',
    PQ_NODE_NOT_READY: 'Adın arkasındaki sunuculardan (yük dengeleyici düğümleri) en az biri hazır değil.',
    PQ_NODE_UNMEASURED: 'Adın arkasındaki sunuculardan (yük dengeleyici düğümleri) en az biri ölçülemedi.',
  },
  en: {
    CHROME_P256_CA: 'The certificate chain contains a CA certificate with an ECDSA P-256 key that is anchored in the Chrome Root Store.',
    NO_TLS13: 'The server does not offer TLS 1.3.',
    NO_PQ_KEX: 'The server does not select the hybrid post-quantum key exchange (X25519MLKEM768).',
    LEAF_P256: 'The server certificate’s own key is ECDSA P-256 (this alone does not trigger the chain rule; for information).',
    KEX_UNMEASURED: 'The key exchange could not be measured.',
    CHAIN_UNKNOWN: 'The certificate chain could not be verified.',
    PRIVATE_PKI: 'The chain is anchored in a private (corporate) root.',
    LARGE_HELLO_DROPPED: 'A large (hybrid) ClientHello gets no answer; a middlebox on the path may be dropping it.',
    PQ_DRAFT_GROUP: 'Instead of the standard hybrid group the server only accepts the old draft group (X25519Kyber768Draft00); current browsers no longer offer it.',
    PQ_NODE_NOT_READY: 'At least one of the servers behind the name (load balancer nodes) is not ready.',
    PQ_NODE_UNMEASURED: 'At least one of the servers behind the name (load balancer nodes) could not be measured.',
  },
}

function longDay(iso, lang) {
  if (!iso || !validDay(iso)) return null
  const [y, m, d] = iso.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/**
 * Hazır talep mektubu. `requestDate` = istenen tamamlanma günü (yyyy-MM-dd; boşsa tarih istenir). Yalnız ölçümden gelen
 * bilgiler yazılır; sürüm numarası, ürün adı ya da sözleşme hükmü UYDURULMAZ.
 */
export function vendorLetter(item, { lang = 'tr', requestDate = null, vendorName = null } = {}) {
  const L = lang === 'en' ? 'en' : 'tr'
  const port = Number(item?.port) || 443
  const endpoint = `${item?.domain || '—'}${port !== 443 ? `:${port}` : ''}`
  const level = LEVEL_TEXT[L][item?.level] || LEVEL_TEXT[L].UNKNOWN
  const reasons = (item?.reasons || []).filter((r) => LETTER_REASONS[L][r]).map((r) => LETTER_REASONS[L][r])
  const rule = longDay(CHROME_RULE_DAY, L)
  const due = longDay(requestDate, L)
  const name = String(vendorName ?? '').trim()
  if (L === 'en') {
    const lines = [
      name ? `Dear ${name} team,` : 'Hello,',
      '',
      `The endpoint ${endpoint}, which we use and which you operate, was measured by our monitoring system (Site Monitor). Its quantum transition readiness level is: ${level}.`,
      '',
      'Findings:',
      ...(reasons.length ? reasons.map((r) => `- ${r}`) : ['- No detailed finding was recorded; please check the items below.']),
      '',
      `From ${rule}, Google Chrome will show a full-page warning for certificate chains that are anchored in the Chrome Root Store and contain a CA whose key is ECDSA P-256; users will not be able to reach the site without clicking through the warning.`,
      '',
      'We kindly ask you to:',
      '1. Reissue the certificate under a chain without an ECDSA P-256 CA (for example RSA or ECDSA P-384) and install the full chain on the server.',
      '2. Enable TLS 1.3.',
      '3. Enable the hybrid post-quantum key exchange X25519MLKEM768. Support depends on the version of the server, load balancer or appliance software; please check the vendor’s current documentation.',
      ...(item?.reasons?.includes('LARGE_HELLO_DROPPED')
        ? ['4. Make sure that firewalls, load balancers and TLS inspection devices on the path pass large ClientHello messages.'] : []),
      '',
      due ? `We would appreciate it if this work could be completed by ${due}. Please let us know your plan.`
        : 'Please let us know when you plan to complete this work.',
      '',
      'Kind regards,',
    ]
    return { subject: `Quantum transition: certificate / TLS update request for ${endpoint}`, body: lines.join('\n') }
  }
  const lines = [
    name ? `Sayın ${name} ekibi,` : 'Merhaba,',
    '',
    `Kurumumuzun kullandığı ve sizin işlettiğiniz ${endpoint} uç noktası izleme sistemimizde (Site Monitor) ölçüldü. Kuantum geçişine hazırlık seviyesi: ${level}.`,
    '',
    'Tespit edilenler:',
    ...(reasons.length ? reasons.map((r) => `- ${r}`) : ['- Ayrıntılı bulgu kaydedilmedi; aşağıdaki maddeleri gözden geçirmenizi rica ederiz.']),
    '',
    `Google Chrome, ${rule} tarihinden itibaren Chrome Kök Deposu’na bağlı olup bir CA anahtarı ECDSA P-256 olan sertifika zincirlerinde tam sayfa uyarı gösterecek; kullanıcılar uyarıyı geçmeden siteye ulaşamayacak.`,
    '',
    'Sizden ricamız:',
    '1. Sertifikanın ECDSA P-256 anahtarlı CA içermeyen bir zincirle (örneğin RSA ya da ECDSA P-384) yeniden düzenlenmesi ve tam zincirin sunucuya kurulması.',
    '2. TLS 1.3’ün açılması.',
    '3. Hibrit kuantum-sonrası anahtar değişiminin (X25519MLKEM768) etkinleştirilmesi. Destek, sunucu, yük dengeleyici ya da cihaz yazılımının sürümüne bağlıdır; üreticinin güncel belgesine bakınız.',
    ...(item?.reasons?.includes('LARGE_HELLO_DROPPED')
      ? ['4. Yoldaki güvenlik duvarı, yük dengeleyici ve TLS denetim cihazlarının büyük ClientHello mesajlarını geçirdiğinin doğrulanması.'] : []),
    '',
    due ? `Bu çalışmanın ${due} tarihine kadar tamamlanmasını rica eder, planınızı bizimle paylaşmanızı bekleriz.`
      : 'Çalışmayı ne zaman tamamlamayı planladığınızı bizimle paylaşmanızı rica ederiz.',
    '',
    'Saygılarımızla,',
  ]
  return { subject: `Kuantum geçişi: ${endpoint} için sertifika / TLS güncelleme talebi`, body: lines.join('\n') }
}
