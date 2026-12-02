/**
 * Rapor görselleri paneli (2026-11-26, P10) + görsel yapıştırma / sürükle-bırak (P8) + okunaklı görsel seçeneği (P9).
 * Saf modül.
 */

/** Görsel bağlantısı: `/api/weekly-reports/images/<id>` (MdField yüklemesinin eklediği biçim). */
const IMAGE_REF = /\/api\/weekly-reports\/images\/(\d{1,18})(?!\d)/g

/**
 * Metin(ler)de geçen görsel kimlikleri. Girdi: içerik nesnesi ya da JSON metni (sunucuda kayıtlı içerik); sınırlı —
 * içerik sunucuda 200 KB ile sınırlıdır, düzenli ifade doğrusal (iç içe niceleyici yok).
 */
export function referencedImageIds(...sources) {
  const out = new Set()
  for (const src of sources) {
    if (src == null) continue
    const text = typeof src === 'string' ? src : JSON.stringify(src)
    for (const m of text.matchAll(IMAGE_REF)) out.add(Number(m[1]))
  }
  return out
}

/**
 * Görsel listesi + kullanım: her görsel `{ ...meta, usedNow, usedSaved, used, deletable }`.
 *  - usedNow: şu anki (kaydedilmemiş olabilir) içerikte geçiyor;
 *  - usedSaved: sunucudaki son kayıtlı içerikte geçiyor (bilinmiyorsa — `savedJson` null — kullanılıyor sayılır);
 *  - deletable: ikisinde de geçmiyor. Metinden çıkarılıp HENÜZ KAYDEDİLMEMİŞ görsel silinemez — silinirse kayıtlı rapor
 *    kırık görsel taşırdı.
 * Sıra: kullanılmayanlar önce, sonra kimlik (yükleme) sırası.
 */
export function imageUsage(images, liveContent, savedJson) {
  return imageUsageFromIds(images, referencedImageIds(liveContent), savedJson == null ? null : referencedImageIds(savedJson))
}

/**
 * {@link imageUsage}'in kimlik kümelerinden hesaplanan biçimi (inceleme L4): panel kayıtlı içeriğin kümesini bir kez,
 * canlı içeriğinkini yazma durulunca hesaplar — her tuş vuruşunda iki kez tüm içeriği metne çevirip taramaz.
 * `saved` null = kayıtlı içerik bilinmiyor (her görsel kullanılıyor sayılır).
 */
export function imageUsageFromIds(images, now, saved) {
  const live = now instanceof Set ? now : new Set()
  return (Array.isArray(images) ? images : [])
    .filter((img) => img && Number.isFinite(Number(img.id)))
    .map((img) => {
      const id = Number(img.id)
      const usedNow = live.has(id)
      const usedSaved = saved == null ? true : saved.has(id)
      return { ...img, id, usedNow, usedSaved, used: usedNow || usedSaved, deletable: !usedNow && !usedSaved }
    })
    .sort((a, b) => Number(a.used) - Number(b.used) || a.id - b.id)
}

/** Bir yapıştırma / bırakmada en çok kaç görsel sıraya girer. */
export const MAX_FILES_PER_DROP = 10

/** Kabul edilen görsel türleri (sunucunun kabul ettikleriyle aynı). */
export const IMAGE_TYPES = ['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/bmp']

/**
 * Pano / sürükle-bırak verisinden görsel dosyaları: `{ files: File[], dropped: number }`. Yalnız kabul edilen türler;
 * en çok {@link MAX_FILES_PER_DROP}, fazlası `dropped`. Görsel olmayan dosyalar sayılmaz (yok sayılır).
 */
export function imageFilesFrom(dataTransfer) {
  const out = []
  let extra = 0
  const push = (f) => {
    if (!f || !IMAGE_TYPES.includes(String(f.type || '').toLowerCase())) return
    if (out.length >= MAX_FILES_PER_DROP) { extra++; return }
    out.push(f)
  }
  const files = dataTransfer?.files
  if (files && files.length) {
    for (let i = 0; i < files.length && i < 200; i++) push(files[i])
  } else {
    const items = dataTransfer?.items
    if (items && items.length) {
      for (let i = 0; i < items.length && i < 200; i++) {
        const it = items[i]
        if (it?.kind === 'file') push(it.getAsFile?.())
      }
    }
  }
  return { files: out, dropped: extra }
}

/** Panodan gelen adsız görsele ad: `ekran-goruntusu-<yyyyMMdd-HHmmss>.<uzantı>` (yerel saat). */
export function pastedImageName(file, now = new Date()) {
  const name = String(file?.name || '').trim()
  if (name && name !== 'image.png' && name !== 'image') return name
  const ext = ({ 'image/jpeg': 'jpg', 'image/gif': 'gif', 'image/webp': 'webp', 'image/bmp': 'bmp' })[file?.type] || 'png'
  const p = (n) => String(n).padStart(2, '0')
  const stamp = `${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}-${p(now.getHours())}${p(now.getMinutes())}${p(now.getSeconds())}`
  return `ekran-goruntusu-${stamp}.${ext}`
}

/**
 * Görsel küçültme seçenekleri (P9). `mail` = bugünkü varsayılan (≤ 1000 px, ~70 KB — e-posta dostu); `legible` =
 * okunaklı ekran görüntüsü (≤ 1600 px, ~250 KB). Sunucu sınırı (8 MiB) değişmez.
 */
export const IMAGE_QUALITY = {
  mail: { maxDim: 1000, targetBytes: 70 * 1024 },
  legible: { maxDim: 1600, targetBytes: 250 * 1024 },
}
export const DEFAULT_IMAGE_QUALITY = 'mail'

/**
 * Yazdırma (V1, inceleme 2026-11-26): tembel yüklenen (`loading="lazy"`) ve hiç görünür alana girmemiş görsel bazı
 * Chromium sürümlerinde baskıda boş kutu çıkar. Sayfada TEK dinleyici: `beforeprint` anında `data-wr-print-eager`
 * işaretli tembel görsellerin hepsi hemen yüklenir (`loading="eager"`). İkinci çağrı bir şey eklemez.
 * @returns {boolean} dinleyici bu çağrıda kuruldu mu
 */
let printEagerWindow = null
export function installPrintEagerImages(win = typeof window !== 'undefined' ? window : null) {
  if (!win?.addEventListener || printEagerWindow === win) return false
  printEagerWindow = win
  win.addEventListener('beforeprint', () => eagerLoadForPrint(win.document))
  return true
}

/** İşaretli tembel görselleri hemen yükletir; değiştirilen görsel sayısı döner. */
export function eagerLoadForPrint(doc) {
  if (!doc?.querySelectorAll) return 0
  let n = 0
  for (const img of doc.querySelectorAll('img[data-wr-print-eager][loading="lazy"]')) {
    img.setAttribute('loading', 'eager')
    n++
  }
  return n
}

/** Silme reddinde gösterilen kullanım listesinin üst sınırı (sunucu en çok 5 gönderir; fazlası "ve diğerleri"). */
export const MAX_USED_BY = 5

/**
 * Görsel silme reddinin türü (inceleme M2, 2026-12-02) — sunucu görseli SİLMEDİ, görsel listede kalır:
 *  - `in_use`: 409 `WEEKLY_IMAGE_IN_USE` — başka bir haftalık raporun KAYITLI içeriğinde geçiyor; `usedBy` (≤ 5) o raporlar
 *    (`{ reportId, label }`; hafta etiketi yoksa `#<kimlik>`), `usedMore` liste alt sınır mı;
 *  - `unknown`: 409 `WEEKLY_IMAGE_USE_UNKNOWN` — kullanım denetlenemedi (tarama tavanı), güvenli taraf: silinmedi;
 *  - `unavailable`: 503 (`DB_UNAVAILABLE`) — denetim sorgusu hata verdi, geçici: yeniden denenebilir.
 * Başka her yanıt null (çağıran bugünkü hata iletisini gösterir). `text` sunucunun metni (Msg.t, TR / EN).
 */
export function deleteRefusal(res, errorInfo) {
  if (res == null || typeof res !== 'object' || res.success === true) return null
  const code = typeof res.code === 'string' && res.code ? res.code : errorInfo?.code
  const text = typeof res.error === 'string' && res.error.trim() ? res.error.trim() : null
  if (code === 'WEEKLY_IMAGE_IN_USE') {
    const usedBy = []
    let extra = false
    const list = Array.isArray(res.used_by) ? res.used_by.slice(0, 50) : []
    for (const u of list) {
      const id = Number(u?.report_id)
      if (!Number.isSafeInteger(id) || id <= 0 || usedBy.some((x) => x.reportId === id)) continue
      if (usedBy.length >= MAX_USED_BY) { extra = true; break }
      const label = typeof u?.week_label === 'string' && u.week_label.trim() ? u.week_label.trim() : `#${id}`
      usedBy.push({ reportId: id, label })
    }
    return { kind: 'in_use', text, usedBy, usedMore: res.used_more === true || extra }
  }
  if (code === 'WEEKLY_IMAGE_USE_UNKNOWN') return { kind: 'unknown', text }
  // Sunucunun KENDİ 503'ü her zaman kod taşır (DB_UNAVAILABLE / LOCK_CONFLICT — silme yapılmadı). Kodsuz 503 araya giren
  // ağ geçidinden gelir: istek sunucuda tamamlanmış OLABİLİR → ret değil, "sonuç bilinmiyor" (çağıran listeyi yeniden okur).
  if (code === 'DB_UNAVAILABLE' || code === 'LOCK_CONFLICT') return { kind: 'unavailable', text }
  return null
}

/** Başka bir haftalık raporun derin bağlantısı (Ctrl / orta tık yeni sekmede açar). */
export function weeklyReportHref(reportId) {
  return `?tab=weeklyreports&w_id=${encodeURIComponent(reportId)}`
}
