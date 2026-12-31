// Tarih yereli i18n'den CANLI okunur: bu dosyadaki formatlayicilar duz fonksiyon,
// hook degil — sabit 'tr-TR' yazdiklari icin Ingilizce arayuzde ayni ekranda iki
// farkli tarih bicimi goruluyordu (bkz. i18n/dateLocale.js).
import { dateLocale, LANG_STORAGE_KEY, sessionLangOverride } from '../i18n/dateLocale.js'
import { toUtc, localDayKey } from '../utils/localDay.js'
import { announceNocCoverageChange, isNocCoverageWrite } from '../utils/nocCoverageEvent.js'
import { announceInventoryAdded, inventoryAddedDomain } from '../utils/inventoryEvent.js'
import { assignLocation, isAccountInactivePayload, signalAccountInactive } from '../utils/accountInactive.js'
import { claimExpiredRedirect, signalSessionExpired } from '../utils/sessionExpiry.js'
import { rememberResume } from '../utils/sessionResume.js'
import { isMaintenancePayload, signalMaintenance } from '../utils/systemMaintenance.js'
import { isUsernamePrefixPayload, prefixesOf, signalUsernamePrefix } from '../utils/usernamePrefix.js'
import { downloadBlob } from '../utils/csvExport.js'
import { isAbortish, raceSignal, timedFetch, deadlineSignal } from '../utils/timedFetch.js'
import { clearLogoutPending, holdLoginStart, pendingLogoutKeepsRemember, settleLogoutsBeforeLogin } from '../utils/pendingLogout.js'
import {
  ApiError, attachErrorInfo, errorInfoOf, networkMessage, nonJsonMessage, normalizeErrorBody, parseRetryAfter, rememberErrorInfo,
} from '../utils/errorMessages.js'

/** Arayüz dili (tr|en) — i18n/index.jsx'teki storedLang ile aynı anahtar; i18n modülünü
 *  import etmemek için (React bağımlılığı, dairesel import riski) burada yalın okunur.
 *  Oturumluk zorlama yalnız açılışta saklı dilin sözlüğü inemeyip öbür dile düşüldüğünde kurulur (dateLocale.setSessionLang). */
function uiLang() {
  const forced = sessionLangOverride()
  if (forced) return forced
  try { return localStorage.getItem(LANG_STORAGE_KEY) || 'en' } catch { return 'en' }
}

const BASE = import.meta.env.VITE_API_BASE ?? '/api'

/** Yanıt başlığı — test sahtelerinde `headers` olmayabilir. */
function headerOf(res, name) {
  try { return res?.headers?.get?.(name) ?? null } catch { return null }
}

/**
 * Kanal teknik hata raporunun PDF'ini Blob olarak okur (e-posta ekinin aynısı) — "PDF indir" ve kanalın yıl arşivi (ZIP,
 * 2026-10-17) aynı uçtan geçer. `name` sunucunun Content-Disposition adı (yoksa null). `signal` ile iptal edilir: iptal
 * `{ aborted: true }` döner (hata değil). HTTP hatası JSON gövdesinin `error` / `code`'unu taşır (429 = PDF sırası dolu ya da
 * kişi başı sınır). Ağ hatası ve JSON olmayan hata yanıtı (proxy sayfası) çevrilmiş açıklayıcı metinle döner (inceleme
 * 2026-10-18: tarayıcının ham "Failed to fetch"i ya da "NETWORK" kullanıcıya gösteriliyordu); künye `errorInfo`'da.
 */
async function fetchTechErrorPdf(id, signal = null, timeoutMs = REPORT_TIMEOUT_MS) {
  // Süre sınırı (2026-11-15, "zaman aşımsız istek yok"): istek VE gövde tek son tarihle sınırlı ({@link timedFetch});
  // çağıranın sinyali (yıl arşivi) korunur ve son tarihle bağlanır. Süre dolması `REQUEST_TIMEOUT` yüküdür (iptal değil).
  let res
  try {
    res = await timedFetch(`${BASE}/tech-error-reports/reports/${id}/pdf`,
      { credentials: 'include', headers: { 'X-Lang': uiLang() }, ...(signal ? { signal } : {}) }, timeoutMs)
  } catch (e) {
    // Son tarih dolması TimeoutError'dur (timedFetch); kaynağı bilinmeyen AbortError eskisi gibi iptal sayılır
    if (signal?.aborted || e?.name === 'AbortError') return { success: false, status: 0, aborted: true, error: null }
    if (isAbortish(e)) return { ...noResponsePayload('timeout'), timedOut: true }
    return networkFailurePayload()
  }
  try {
    if (!res.ok) {
      let body = null
      try { body = await res.json() } catch { body = null }
      // Sunucunun bekleme önerisi (sn; 429 kişi başı sınır — inceleme 2026-10-18, 3. tur): yıl arşivi buna uyar
      const retryAfter = parseRetryAfter(headerOf(res, 'Retry-After')) ?? parseRetryAfter(body?.retry_after_seconds)
      if (!body || typeof body !== 'object') {
        const raw = nonJsonErrorPayload(res.status, res)
        if (retryAfter != null) raw.retryAfter = retryAfter
        return raw
      }
      const out = { success: false, status: res.status, error: body.error || null, code: body.code || null }
      attachErrorInfo(out, errorInfoOf({ ...out, requestId: body.request_id || headerOf(res, 'X-Request-Id') }))
      if (retryAfter != null) out.retryAfter = retryAfter
      return out
    }
    const blob = await res.blob()
    const disp = headerOf(res, 'Content-Disposition') || ''
    const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
    const plain = /filename="?([^";]+)"?/.exec(disp)
    let name = null
    try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : null) } catch { name = plain ? plain[1] : null }
    return { success: true, blob, name }
  } catch (e) {
    // Son tarih dolması TimeoutError'dur (timedFetch); kaynağı bilinmeyen AbortError eskisi gibi iptal sayılır
    if (signal?.aborted || e?.name === 'AbortError') return { success: false, status: 0, aborted: true, error: null }
    if (isAbortish(e)) return { ...noResponsePayload('timeout'), timedOut: true }
    return networkFailurePayload()
  } finally {
    res.done()
  }
}

/**
 * Kaynak analizinin bulduğu TEK görselin özgün baytları (2026-11-14, "Görsel aracı" — sözleşme §1.1): POST gövdesi
 * `{ url }` (taramanın `items[].url` değeri AYNEN). Başarıda İKİLİ gövde döner (`blob`), tür / ölçü / ad yanıt
 * başlıklarından (`X-Image-Type|Width|Height`, Content-Disposition). Hata gövdesi proje hata sözleşmesidir: `status`,
 * `code`, çevrilmiş `error`, `retryAfter` (sn — 429), sunucunun ek alanları (`max_bytes`, `reason`, `http_status`) korunur.
 * `signal` ile iptal `{ aborted: true }` döner (hata değil). 401 oturum yolunu çalıştırır.
 */
/**
 * Görsel indirmenin istemci süre sınırı (2026-11-14 inceleme): sunucunun kendi tavanı ≈ 130 sn (2 × istek süresi + 10 sn);
 * istemci 3 dakikadan sonra bırakır — asılı bir yanıt kuyruğu / toplu indirmeyi sonsuza dek bekletmez. Süre dolması
 * `REQUEST_TIMEOUT` (kendi metni), çağıranın iptali `aborted` (hata değil).
 */
export const IMAGE_FETCH_TIMEOUT_MS = 180_000

async function fetchResourceScanImage(id, scanId, url, signal = null, timeoutMs = IMAGE_FETCH_TIMEOUT_MS) {
  const path = `/monitoring/page/${id}/resource-scans/${encodeURIComponent(scanId)}/image`
  const dl = deadlineSignal(signal, timeoutMs)
  try {
    return await readResourceScanImage(path, url, signal, dl.signal)
  } finally {
    dl.done()
  }
}

/**
 * Sayfa Hızı → görsel aracı köprüsü (2026-11-15): kaynak analizi görseliyle aynı okuma (süre sınırı, hata gövdesi, başlıklar).
 * `checkId` (2026-11-17, performans): gösterilen ölçümün kimliği — sunucu adresi yalnız o ölçümün saklanan görselleri arasında
 * arar (izlemenin tüm satırlarını taramaz). Yoksa / geçersizse gönderilmez (eski davranış; eski pod alanı yok sayar).
 */
async function fetchPageSpeedImage(id, url, signal = null, timeoutMs = IMAGE_FETCH_TIMEOUT_MS, checkId = null) {
  const path = `/monitoring/pagespeed/${encodeURIComponent(id)}/image`
  const dl = deadlineSignal(signal, timeoutMs)
  const extra = Number.isSafeInteger(checkId) && checkId > 0 ? { check_id: checkId } : null
  try {
    return await readResourceScanImage(path, url, signal, dl.signal, extra)
  } finally {
    dl.done()
  }
}

async function readResourceScanImage(path, url, signal, sig, extra = null) {
  // Çağıranın iptali mi, süre mi: sinyal kesildiyse çağıranınki kesik değilse süre dolmuştur
  const ended = () => (signal?.aborted ? { success: false, status: 0, aborted: true, error: null } : { ...noResponsePayload('timeout'), timedOut: true })
  let res
  try {
    // Yarış (2026-11-15): sinyali dinlemeyen taşıyıcı da son tarihte bırakılır
    res = await raceSignal(fetch(`${BASE}${path}`, {
      method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json', 'X-Lang': uiLang() },
      body: JSON.stringify(extra ? { url, ...extra } : { url }), ...(sig ? { signal: sig } : {}),
    }), sig)
  } catch (e) {
    if (e?.name === 'AbortError' || e?.name === 'TimeoutError' || sig?.aborted) return ended()
    return networkFailurePayload()
  }
  if (!res.ok) {
    recordFailure(path, res.status)
    if (res.status === 401) pingSessionPath()
    let body = null
    try { body = await raceSignal(res.json(), sig) } catch { body = null }
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      const raw = nonJsonErrorPayload(res.status, res)
      const wait = parseRetryAfter(headerOf(res, 'Retry-After'))
      if (wait != null) raw.retryAfter = wait
      return raw
    }
    const normalized = normalizeErrorBody(body, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false   // künye (`errorInfo`) sayılamaz özellik: yayma (spread) onu düşürürdü — yerinde yaz
    normalized.status = res.status
    const ra = parseRetryAfter(headerOf(res, 'Retry-After')) ?? parseRetryAfter(body?.retry_after_seconds)
    if (ra != null) normalized.retryAfter = ra
    return normalized
  }
  let blob
  try {
    blob = await raceSignal(res.blob(), sig)
  } catch (e) {
    if (e?.name === 'AbortError' || e?.name === 'TimeoutError' || sig?.aborted) return ended()
    return networkFailurePayload()
  }
  const disp = headerOf(res, 'Content-Disposition') || ''
  const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
  const plain = /filename="?([^";]+)"?/.exec(disp)
  let name = null
  try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : null) } catch { name = plain ? plain[1] : null }
  const dim = (h) => { const n = Number(headerOf(res, h)); return Number.isInteger(n) && n > 0 ? n : null }
  const type = String(headerOf(res, 'X-Image-Type') || '').trim().toLowerCase() || null
  // Son atlama https ise sunucu sertifika zincirini değerlendirir: true / false; http ya da değerlendirilemediyse başlık YOK → null
  const tls = String(headerOf(res, 'X-Image-Tls-Verified') || '').trim().toLowerCase()
  const tlsVerified = tls === 'true' ? true : tls === 'false' ? false : null
  return { success: true, blob, name, type, width: dim('X-Image-Width'), height: dim('X-Image-Height'), tlsVerified }
}

/**
 * Alarm akışı çağrı günlüğünün CSV dışa aktarımı (2026-10-30): ham `fetch` + Blob + ortak indirme (`downloadBlob` — bağlantı
 * DOM'da, adres 60 sn tutulur; Safari / iPad). Sonuç `request()` sözleşmesinde: `{ success: true, name }` ya da
 * `{ success: false, status, code, error }`. 401 oturum yolunu çalıştırır; JSON olmayan hata (proxy sayfası) ve ağ hatası
 * çevrilmiş metinle döner; tarayıcı indirmeyi başlatamadıysa `DOWNLOAD_FAILED` (başarı sayılmaz).
 */
async function downloadAlarmFeedExport(qs, timeoutMs = EXPORT_FETCH_TIMEOUT_MS) {
  // Süre sınırı (2026-11-15, "zaman aşımsız istek yok"): istek VE gövde tek son tarihle ({@link timedFetch}); süre
  // dolunca çevrilmiş "zaman aşımı" yükü döner, meşgul durum kalkar.
  let res
  try {
    res = await timedFetch(`${BASE}/admin/alarm-feed/requests/export${qs ? `?${qs}` : ''}`,
      { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    return await finishAlarmFeedExport(res)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

async function finishAlarmFeedExport(res) {
  if (!res.ok) {
    recordFailure('/admin/alarm-feed/requests/export', res.status)
    if (res.status === 401) pingSessionPath()
    const body = await errorBodyOf(res)
    if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
    const normalized = normalizeErrorBody(body, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false   // künye (`errorInfo`) sayılamaz özellik: yayma (spread) onu düşürürdü — yerinde yaz
    normalized.status = res.status
    return normalized
  }
  const blob = await res.blob()   // ağ hatası / süre → çağıranın catch'i
  const disp = headerOf(res, 'Content-Disposition') || ''
  const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
  const plain = /filename="?([^";]+)"?/.exec(disp)
  let name = null
  try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : null) } catch { name = plain ? plain[1] : null }
  const p = (n) => String(n).padStart(2, '0')
  const d = new Date()
  const fallback = `alarm-akisi-cagrilari-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}.csv`
  if (!downloadBlob(name || fallback, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
  return { success: true, name: name || fallback }
}

/**
 * Yıl Özeti e-postasının `.eml` dosyası (2026-12-31, yalnız genel yönetici): sunucu tam e-postayı (gövde + gömülü
 * logo) `message/rfc822` olarak verir; tarayıcı indirir. Sözleşme {@link downloadAlarmFeedExport} ile aynı: istek VE gövde
 * tek son tarihle, 401 oturum yolu, JSON olmayan / ağ hatası çevrilmiş metinle, indirme başlamadıysa `DOWNLOAD_FAILED`.
 */
async function downloadYearReviewEml(year, lang, timeoutMs = EXPORT_FETCH_TIMEOUT_MS) {
  const path = `/year-review/${encodeURIComponent(year)}/eml`
  const qs = lang ? `?lang=${encodeURIComponent(lang)}` : ''
  let res
  try {
    res = await timedFetch(`${BASE}${path}${qs}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    if (!res.ok) {
      recordFailure(path, res.status)
      if (res.status === 401) pingSessionPath()
      const body = await errorBodyOf(res)
      if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
      const normalized = normalizeErrorBody(body, {
        status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
      })
      normalized.success = false
      normalized.status = res.status
      return normalized
    }
    const blob = await res.blob()
    const disp = headerOf(res, 'Content-Disposition') || ''
    const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
    const plain = /filename="?([^";]+)"?/.exec(disp)
    let name = null
    try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : null) } catch { name = plain ? plain[1] : null }
    const fallback = lang === 'en' ? `site-monitor-year-in-review-${year}.eml` : `site-monitor-yil-ozeti-${year}.eml`
    if (!downloadBlob(name || fallback, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
    return { success: true, name: name || fallback }
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

/**
 * Sayfa Hızı kaynak listesinin TAM CSV'si (2026-11-14, madde 6): seçili ölçümün (son ölçüm ya da bir ihlal anı) bütün satırları,
 * süzgeçlerle — sunucu akıtır. Sözleşme {@link downloadAlarmFeedExport} ile aynı: 401 oturum yolu, JSON olmayan / ağ hatası
 * çevrilmiş metin, tarayıcı indirmeyi başlatamadıysa `DOWNLOAD_FAILED`.
 */
export const EXPORT_FETCH_TIMEOUT_MS = 180_000

async function downloadPageSpeedResourcesCsv(id, qs, timeoutMs = EXPORT_FETCH_TIMEOUT_MS) {
  // Süre sınırı (2026-11-15, zaman aşımı kuralı): istek VE gövde okuması tek son tarihle sınırlı — asılı bir bağlantı
  // indirmeyi sonsuza dek bekletmez; süre dolunca çevrilmiş "zaman aşımı" metni döner.
  const dl = deadlineSignal(null, timeoutMs)
  try {
    return await readPageSpeedResourcesCsv(id, qs, dl.signal)
  } finally {
    dl.done()
  }
}

async function readPageSpeedResourcesCsv(id, qs, sig) {
  const path = `/monitoring/pagespeed/${encodeURIComponent(id)}/resources/export`
  let res
  try {
    // Yarış (2026-11-15): sinyali dinlemeyen taşıyıcı da son tarihte bırakılır
    res = await raceSignal(fetch(`${BASE}${path}${qs ? `?${qs}` : ''}`, { credentials: 'include', headers: { 'X-Lang': uiLang() }, ...(sig ? { signal: sig } : {}) }), sig)
  } catch (e) {
    if (e?.name === 'AbortError' || e?.name === 'TimeoutError' || sig?.aborted) return noResponsePayload('timeout')
    return networkFailurePayload()
  }
  if (!res.ok) {
    recordFailure(path, res.status)
    if (res.status === 401) pingSessionPath()
    let body = null
    try {
      body = await raceSignal(res.json(), sig)
    } catch (e) {
      if (isAbortish(e) || sig?.aborted) return noResponsePayload('timeout')
      body = null
    }
    if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
    const normalized = normalizeErrorBody(body, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false
    normalized.status = res.status
    return normalized
  }
  let blob
  try {
    blob = await raceSignal(res.blob(), sig)
  } catch (e) {
    if (e?.name === 'AbortError' || e?.name === 'TimeoutError' || sig?.aborted) return noResponsePayload('timeout')
    return networkFailurePayload()
  }
  const disp = headerOf(res, 'Content-Disposition') || ''
  const plain = /filename="?([^";]+)"?/.exec(disp)
  const name = plain ? plain[1] : `pagespeed-resources-${id}.csv`
  if (!downloadBlob(name, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
  return { success: true, name }
}

/** Aktivite uçlarının sorgu metni: boş / null değerler yazılmaz (getActivity ile aynı kural). */
function activityQuery(params = {}) {
  const qs = new URLSearchParams()
  Object.entries(params || {}).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '') qs.append(k, v) })
  return qs.toString()
}

/**
 * Aktivite akışının TAM CSV dışa aktarımı (2026-11-05, E): ham `fetch` + Blob + ortak indirme (`downloadBlob` — Safari /
 * iPad). Sunucu tavanı aşıldıysa `X-Export-Truncated: true` başlığı → `truncated: true`. Hata yolu alarm akışı
 * dışa aktarımıyla aynı (`downloadAlarmFeedExport`): 401 oturum yolu, 429 bekleme önerisi, JSON olmayan / ağ hatası
 * çevrilmiş metinle; tarayıcı indirmeyi başlatamadıysa `DOWNLOAD_FAILED` (başarı sayılmaz).
 */
async function downloadActivityCsv(qs, timeoutMs = EXPORT_FETCH_TIMEOUT_MS) {
  // Süre sınırı (2026-11-15): istek VE gövde tek son tarihle ({@link timedFetch}); süre dolunca "zaman aşımı" yükü
  let res
  try {
    res = await timedFetch(`${BASE}/activity/export${qs ? `?${qs}` : ''}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    return await finishActivityCsv(res)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

async function finishActivityCsv(res) {
  if (!res.ok) {
    recordFailure('/activity/export', res.status)
    if (res.status === 401) pingSessionPath()
    const body = await errorBodyOf(res)
    if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
    const normalized = normalizeErrorBody(body, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false
    normalized.status = res.status
    const ra = parseRetryAfter(headerOf(res, 'Retry-After')) ?? parseRetryAfter(body?.retry_after_seconds)
    if (ra != null) normalized.retryAfter = ra
    return normalized
  }
  const blob = await res.blob()   // ağ hatası / süre → çağıranın catch'i
  const disp = headerOf(res, 'Content-Disposition') || ''
  const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
  const plain = /filename="?([^";]+)"?/.exec(disp)
  let name = null
  try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : null) } catch { name = plain ? plain[1] : null }
  const p = (n) => String(n).padStart(2, '0')
  const d = new Date()
  const fallback = `aktivite-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}.csv`
  const truncated = String(headerOf(res, 'X-Export-Truncated') || '').toLowerCase() === 'true'
  const maxRows = Number(headerOf(res, 'X-Export-Max-Rows'))
  // be2: aralık seçilmediyse sunucu son 30 günü verdi; etkin uçlar UTC "…Z" (eski sunucu başlığı yollamaz → false / null)
  const rangeDefaulted = String(headerOf(res, 'X-Export-Range-Defaulted') || '').toLowerCase() === 'true'
  const exportFrom = headerOf(res, 'X-Export-From') || null
  const exportTo = headerOf(res, 'X-Export-To') || null
  if (!downloadBlob(name || fallback, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
  return {
    success: true, name: name || fallback, truncated, maxRows: Number.isFinite(maxRows) && maxRows > 0 ? maxRows : null,
    rangeDefaulted, from: exportFrom, to: exportTo,
  }
}

/** Olaylar liste / dışa aktarım sorgu dizesi — yalnız tanınan, boş olmayan anahtarlar (2026-11-13). */
const INCIDENT_QUERY_KEYS = ['status', 'rootCause', 'q', 'since', 'until', 'sort', 'dir', 'page', 'size', 'scope',
  'level', 'teamId', 'acknowledged', 'teamless', 'mine', 'resolvedSince', 'recurring', 'format']
function incidentsQuery(params = {}) {
  const q = new URLSearchParams()
  for (const k of INCIDENT_QUERY_KEYS) {
    if (params[k] != null && params[k] !== '') q.set(k, params[k])
  }
  const qs = q.toString()
  return qs ? `?${qs}` : ''
}

/**
 * Olaylar CSV dışa aktarımı (2026-11-13) — aktivite CSV'siyle aynı yol: ham `fetch` + Blob + ortak indirme
 * (`downloadBlob` — Safari / iPad). 401 oturum yolu, 429 bekleme önerisi, JSON olmayan / ağ hatası çevrilmiş metinle;
 * tarayıcı indirmeyi başlatamadıysa `DOWNLOAD_FAILED`. `X-Export-Truncated` → `truncated`.
 */
async function downloadIncidentsCsv(qs, timeoutMs = EXPORT_FETCH_TIMEOUT_MS, path = '/monitoring/incidents/export', fallbackPrefix = 'olaylar') {
  // Süre sınırı (2026-11-15): istek VE gövde tek son tarihle ({@link timedFetch}); süre dolunca "zaman aşımı" yükü
  // path / fallbackPrefix (2026-11-26, "Bul ve Raporla"): Olay ve Hata Geçmişi listesi (`/incidents/export`) aynı yolu kullanır
  let res
  try {
    res = await timedFetch(`${BASE}${path}${qs}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    return await finishIncidentsCsv(res, path, fallbackPrefix)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

/**
 * Nöbet rutini denetim izi PDF'i (2026-12-11, Paket D): ham `fetch` + Blob + ortak indirme (`downloadBlob`). 401 oturum yolu,
 * 429 bekleme önerisi, JSON olmayan / ağ hatası çevrilmiş metinle; tarayıcı indirmeyi başlatamadıysa `DOWNLOAD_FAILED`.
 * Yanıt başlıkları `X-Report-Uid` / `X-Report-Data-Sha256` → `uid` / `dataSha256` (ekranda gösterilir).
 */
async function downloadRoutineAuditPdf(path, timeoutMs = REPORT_TIMEOUT_MS) {
  let res
  try {
    res = await timedFetch(`${BASE}${path}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    if (!res.ok) {
      recordFailure(path, res.status)
      if (res.status === 401) pingSessionPath()
      const body = await errorBodyOf(res)
      if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
      const normalized = normalizeErrorBody(body, {
        status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
      })
      normalized.success = false
      normalized.status = res.status
      return normalized
    }
    const blob = await res.blob()
    const disp = headerOf(res, 'Content-Disposition') || ''
    const plain = /filename="?([^";]+)"?/.exec(disp)
    const uid = headerOf(res, 'X-Report-Uid') || null
    const dataSha256 = headerOf(res, 'X-Report-Data-Sha256') || null
    const name = plain ? plain[1] : `nobet-rutini-denetim-izi${uid ? `-${uid}` : ''}.pdf`
    if (!downloadBlob(name, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null, uid, dataSha256 }
    return { success: true, name, uid, dataSha256 }
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

/**
 * Olay ve Hata Geçmişi sorgu dizesi (2026-11-26, "Bul ve Raporla"): liste / dışa aktarım / eğilim aynı süzgeç anahtarlarını
 * paylaşır. Yalnız tanınan, boş olmayan anahtarlar — eklenmeyen süzgeç sunucuda koşul eklemez (bugünkü sonuç).
 */
export const INCIDENT_HISTORY_QUERY_KEYS = ['q', 'severity', 'category', 'status', 'service', 'channel', 'since', 'until',
  'team_id', 'service_exact', 'channel_exact', 'problem_type', 'error_code', 'tag', 'created_by', 'postmortem', 'sort',
  'page', 'size', 'fields', 'format', 'view']
function incidentHistoryQuery(params = {}) {
  const q = new URLSearchParams()
  for (const k of INCIDENT_HISTORY_QUERY_KEYS) {
    if (params[k] != null && params[k] !== '') q.set(k, params[k])
  }
  if (params.slaBreached != null) q.set('sla_breached', params.slaBreached)
  if (params.open != null) q.set('open', params.open)
  const qs = q.toString()
  return qs ? `?${qs}` : ''
}

async function finishIncidentsCsv(res, path = '/monitoring/incidents/export', fallbackPrefix = 'olaylar') {
  if (!res.ok) {
    recordFailure(path, res.status)
    if (res.status === 401) pingSessionPath()
    const body = await errorBodyOf(res)
    if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
    const normalized = normalizeErrorBody(body, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false
    normalized.status = res.status
    return normalized
  }
  const blob = await res.blob()   // ağ hatası / süre → çağıranın catch'i
  const disp = headerOf(res, 'Content-Disposition') || ''
  const plain = /filename="?([^";]+)"?/.exec(disp)
  const p = (n) => String(n).padStart(2, '0')
  const d = new Date()
  const name = plain ? plain[1] : `${fallbackPrefix}-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}.csv`
  const truncated = String(headerOf(res, 'X-Export-Truncated') || '').toLowerCase() === 'true'
  const textTruncated = String(headerOf(res, 'X-Export-Text-Truncated') || '').toLowerCase() === 'true'
  const maxRows = Number(headerOf(res, 'X-Export-Max-Rows'))
  if (!downloadBlob(name, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
  return { success: true, name, truncated, textTruncated, maxRows: Number.isFinite(maxRows) && maxRows > 0 ? maxRows : null }
}

/**
 * İzleme CSV dışa aktarımı (2026-11-19): türün GÖRÜNEN izlemeleri sabit sütunlarla (sırlar YOK). Olaylar CSV'siyle aynı yol:
 * ham `fetch` + Blob + ortak indirme (`downloadBlob` — Safari / iPad). 401 oturum yolu, 429 bekleme önerisi
 * (`retryAfter`), JSON olmayan / ağ hatası çevrilmiş metinle; tarayıcı indirmeyi başlatamadıysa `DOWNLOAD_FAILED`.
 * Başlıklar: `X-Export-Rows`, `X-Export-Truncated`, `X-Export-Max-Rows`.
 */
async function downloadMonitorCsv(type, qs = '', timeoutMs = EXPORT_FETCH_TIMEOUT_MS) {
  const path = `/monitoring/csv/${encodeURIComponent(type)}/export`
  let res
  try {
    res = await timedFetch(`${BASE}${path}${qs ? `?${qs}` : ''}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    return await finishMonitorCsv(path, type, res)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

async function finishMonitorCsv(path, type, res) {
  if (!res.ok) {
    recordFailure(path, res.status)
    if (res.status === 401) pingSessionPath()
    const body = await errorBodyOf(res)
    if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
    const normalized = normalizeErrorBody(body, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false
    normalized.status = res.status
    const ra = parseRetryAfter(headerOf(res, 'Retry-After')) ?? parseRetryAfter(body?.retry_after_seconds)
    if (ra != null) normalized.retryAfter = ra
    return normalized
  }
  const blob = await res.blob()   // ağ hatası / süre → çağıranın catch'i
  const disp = headerOf(res, 'Content-Disposition') || ''
  const plain = /filename="?([^";]+)"?/.exec(disp)
  const p = (n) => String(n).padStart(2, '0')
  const d = new Date()
  const name = plain ? plain[1] : `${type}-izlemeler-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}.csv`
  const rows = Number(headerOf(res, 'X-Export-Rows'))
  const truncated = String(headerOf(res, 'X-Export-Truncated') || '').toLowerCase() === 'true'
  const maxRows = Number(headerOf(res, 'X-Export-Max-Rows'))
  if (!downloadBlob(name, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
  return {
    success: true, name, rows: Number.isFinite(rows) && rows >= 0 ? rows : null, truncated,
    maxRows: Number.isFinite(maxRows) && maxRows > 0 ? maxRows : null,
  }
}

/**
 * Kuantum geçişi CBOM'u (paket F3, 2026-12-12): CycloneDX 1.6 JSON. İzleme CSV'siyle aynı yol (ham `fetch` + Blob + ortak
 * indirme `downloadBlob`); 401 oturum yolu, 429 bekleme önerisi, eski pod 404 / 405 (`status` ile). Başlıklar:
 * `X-Export-Truncated`, `X-Cbom-Certificates`.
 */
async function downloadPqcCbom(scope = 'mine', timeoutMs = EXPORT_FETCH_TIMEOUT_MS) {
  const path = '/pqc/cbom'
  const qs = scope === 'all' ? '?scope=all' : ''
  let res
  try {
    res = await timedFetch(`${BASE}${path}${qs}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, timeoutMs)
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  try {
    if (!res.ok) {
      recordFailure(path, res.status)
      if (res.status === 401) pingSessionPath()
      const body = await errorBodyOf(res)
      if (!body || typeof body !== 'object' || Array.isArray(body)) return nonJsonErrorPayload(res.status, res)
      const normalized = normalizeErrorBody(body, {
        status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
      })
      normalized.success = false
      normalized.status = res.status
      const ra = parseRetryAfter(headerOf(res, 'Retry-After')) ?? parseRetryAfter(body?.retry_after_seconds)
      if (ra != null) normalized.retryAfter = ra
      return normalized
    }
    const blob = await res.blob()   // ağ hatası / süre → aşağıdaki catch
    const disp = headerOf(res, 'Content-Disposition') || ''
    const plain = /filename="?([^";]+)"?/.exec(disp)
    const name = plain ? plain[1] : 'sitemonitor-cbom.cdx.json'
    const truncated = String(headerOf(res, 'X-Export-Truncated') || '').toLowerCase() === 'true'
    const certs = Number(headerOf(res, 'X-Cbom-Certificates'))
    if (!downloadBlob(name, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
    return { success: true, name, truncated, certificates: Number.isFinite(certs) && certs >= 0 ? certs : null }
  } catch (e) {
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  } finally {
    res.done()
  }
}

/**
 * SQL Playground istek gövdesi (2026-11-13): eski çağrı `{ sql }` aynen; çalıştırma kimliği / parametreler / ANALYZE /
 * biçim yalnız verilirse eklenir (eski sunucu tanımadığı alanları yok sayar).
 */
function sqlRunBody(sql, opts = {}) {
  const body = { sql }
  if (opts.runId) body.run_id = opts.runId
  if (opts.params && Object.keys(opts.params).length) body.params = opts.params
  if (opts.analyze) body.analyze = true
  if (opts.format) body.format = opts.format
  return body
}

/**
 * SQL Playground büyük dışa aktarma (2026-11-13, C3): ham `fetch` (gövde akışla gelir). CSV → ortak indirme (`downloadBlob`);
 * JSON → gövde çağırana (Excel istemcide üretilir). 401 oturum yolu, 429 bekleme önerisi (`Retry-After`), JSON olmayan /
 * ağ hatası çevrilmiş metinle; `status` yanıtta (eski sunucu 404 / 405 ayırt edilsin). Başlıklar: `X-Export-Rows`,
 * `X-Export-Truncated`, `X-Export-Max-Rows`, `X-Masked-Columns`.
 */
/**
 * `X-Masked-Columns` başlığı: virgüllü liste, her ad UTF-8 yüzde kodlu (sunucu `headerList`: harf / rakam / `_-.` dışı her bayt
 * `%XX`; ad içindeki virgül de kodlu) → önce virgülle ayrılır, sonra her ad çözülür. Bozuk kodlama → ad olduğu gibi.
 */
export function maskedColumnsHeader(value) {
  return String(value || '').split(',').map((part) => {
    const p = part.trim()
    try { return decodeURIComponent(p) } catch { return p }
  }).filter(Boolean)
}

async function sqlExportFile(body, { signal, timeoutMs = SQL_EXPORT_TIMEOUT_MS } = {}) {
  // Süre sınırı (2026-11-15, "zaman aşımsız istek yok"): istek VE gövde tek son tarihle ({@link timedFetch}); çağıranın
  // "Durdur" sinyali korunur (`ABORTED`), süre dolması çevrilmiş "zaman aşımı" yüküdür.
  const ended = (e) => {
    if (signal?.aborted) return { success: false, status: 0, code: 'ABORTED', error: null }
    return isAbortish(e) ? noResponsePayload('timeout') : networkFailurePayload()
  }
  let res
  try {
    res = await timedFetch(`${BASE}/admin/sql/export`, {
      method: 'POST', credentials: 'include', ...(signal ? { signal } : {}),
      headers: { 'Content-Type': 'application/json', 'X-Lang': uiLang() }, body: JSON.stringify(body),
    }, timeoutMs)
  } catch (e) {
    return ended(e)
  }
  try {
    return await finishSqlExport(res, body)
  } catch (e) {
    return ended(e)
  } finally {
    res.done()
  }
}

async function finishSqlExport(res, body) {
  if (!res.ok) {
    recordFailure('/admin/sql/export', res.status)
    if (res.status === 401) pingSessionPath()
    const errBody = await errorBodyOf(res)
    if (!errBody || typeof errBody !== 'object' || Array.isArray(errBody)) {
      const p = nonJsonErrorPayload(res.status, res)
      p.status = res.status
      return p
    }
    const normalized = normalizeErrorBody(errBody, {
      status: res.status, requestId: headerOf(res, 'X-Request-Id'), retryAfter: headerOf(res, 'Retry-After'), lang: uiLang(), exposeStatus: false,
    })
    normalized.success = false
    normalized.status = res.status
    const ra = Number(headerOf(res, 'Retry-After'))
    if (Number.isFinite(ra) && ra > 0) normalized.retryAfter = ra
    return normalized
  }
  const rows = Number(headerOf(res, 'X-Export-Rows'))
  const maxRows = Number(headerOf(res, 'X-Export-Max-Rows'))
  const meta = {
    rows: Number.isFinite(rows) ? rows : null,
    truncated: String(headerOf(res, 'X-Export-Truncated') || '').toLowerCase() === 'true',
    maxRows: Number.isFinite(maxRows) && maxRows > 0 ? maxRows : null,
    masked: maskedColumnsHeader(headerOf(res, 'X-Masked-Columns')),
  }
  if (body?.format === 'json') {
    let json
    try {
      json = await res.json()
    } catch (e) {
      if (isAbortish(e)) throw e
      return nonJsonErrorPayload(res.status, res)
    }
    return { success: true, json, ...meta }
  }
  const blob = await res.blob()   // ağ hatası / süre → çağıranın catch'i
  const disp = headerOf(res, 'Content-Disposition') || ''
  const plain = /filename="?([^";]+)"?/.exec(disp)
  const p = (n) => String(n).padStart(2, '0')
  const d = new Date()
  const name = plain ? plain[1] : `sql-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}.csv`
  if (!downloadBlob(name, blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null }
  return { success: true, name, ...meta }
}

/**
 * Ham `fetch` ile inen dosya (PDF) 401 aldıysa oturum yolunu çalıştırır (2026-10-22, UIM-27): tek bir yoklama
 * `request()`'in 401 dalından geçer — oturum düştüyse kullanıcı `/?session=expired`'a gider, sessizce "indirilemedi" kalmaz.
 */
function pingSessionPath() {
  Promise.resolve().then(() => request('/session/ping', { timeoutMs: DEFAULT_TIMEOUT_MS })).catch(() => { /* ağ yok: sonraki yoklama */ })
}

/**
 * Hata yanıtının JSON gövdesi (dışa aktarım yardımcıları): okunamayan / JSON olmayan gövde → null; süre ya da iptal
 * (son tarih) ise hata FIRLATILIR — çağıranın `catch`'i onu "zaman aşımı" yüküne çevirir (2026-11-15).
 */
async function errorBodyOf(res) {
  try {
    return await res.json()
  } catch (e) {
    if (isAbortish(e)) throw e
    return null
  }
}

/** Ağ hatası (sunucuya ulaşılamadı) → çevrilmiş metinli yumuşak yük; `code` NETWORK_ERROR | OFFLINE (künyede de). */
function networkFailurePayload() {
  const offline = typeof navigator !== 'undefined' && navigator.onLine === false
  const body = {
    success: false,
    status: 0,
    error: networkMessage({ lang: uiLang(), kind: 'network', offline }),
    code: offline ? 'OFFLINE' : 'NETWORK_ERROR',
  }
  const info = { status: 0, code: body.code }
  attachErrorInfo(body, info)
  rememberErrorInfo(body.error, info)
  return body
}

/**
 * JSON olmayan yanıt (proxy HTML hata sayfası / boş gövde) → açıklayıcı yük (2026-10-08: eskiden "Hata (HTTP 502)",
 * "Geçersiz yanıt" gibi ne olduğunu da ne yapılacağını da söylemeyen ve İngilizce arayüzde de Türkçe çıkan metinler).
 */
function nonJsonErrorPayload(status, res) {
  const body = {
    success: false,
    status,
    error: nonJsonMessage(status, { lang: uiLang(), retryAfter: headerOf(res, 'Retry-After') }),
    code: status >= 400 ? `HTTP_${status}` : 'NON_JSON_RESPONSE',
  }
  const info = errorInfoOf({ ...body, requestId: headerOf(res, 'X-Request-Id') })
  attachErrorInfo(body, info)
  rememberErrorInfo(body.error, info)
  return body
}

/** Yanıt gelmedi (zaman aşımı / iptal) → yumuşak yük; `kind` 'timeout' | 'aborted'. */
function noResponsePayload(kind) {
  const body = {
    success: false,
    status: 0,
    error: networkMessage({ lang: uiLang(), kind }),
    code: kind === 'aborted' ? 'REQUEST_ABORTED' : 'REQUEST_TIMEOUT',
  }
  const info = { status: 0, code: body.code }
  attachErrorInfo(body, info)
  rememberErrorInfo(body.error, info)
  return body
}

/** Ağ hatası (sunucuya hiç ulaşılamadı) → kullanıcıya hazır metinli `ApiError` (eskiden ham "Failed to fetch"). */
function networkError(cause) {
  const offline = typeof navigator !== 'undefined' && navigator.onLine === false
  const err = new ApiError(networkMessage({ lang: uiLang(), kind: 'network', offline }), {
    status: 0, code: offline ? 'OFFLINE' : 'NETWORK_ERROR', kind: 'network', cause,
  })
  rememberErrorInfo(err.message, { status: 0, code: err.code })
  return err
}

/**
 * Geçici ağ kopmasında TEK yeniden deneme (2026-10-09, kullanıcı bildirimi: kurumsal yük dengeleyici arkasında açılışta
 * `GET /api/alerts/silent-domains` → `net::ERR_CONNECTION_RESET`). Yalnız güvenle tekrarlanabilen okumalar (GET / HEAD),
 * yalnız fetch'in REDDETTİĞİ ağ hatası (bugün `NETWORK_ERROR` olan) ve yalnız BİR kez, kısa bir beklemeden sonra.
 * Denenmez: yazma istekleri, çağıranın iptali, zaman aşımı, çevrimdışı (`OFFLINE`), her HTTP durumu, `transport`
 * (XHR yükleme) yolu. İkinci deneme de düşerse hata bugünkü yoldan aynen döner. Sınırlı: döngü değil, tek ek deneme.
 */
export const NETWORK_RETRY_DELAY_MS = 400

export function isRetryableNetworkFailure(e, method, signal) {
  if (method !== 'GET' && method !== 'HEAD') return false
  if (e?.name === 'AbortError' || e?.name === 'TimeoutError') return false   // iptal ya da süre sınırı
  if (signal?.aborted) return false
  if (typeof navigator !== 'undefined' && navigator.onLine === false) return false
  return true
}

/** Yeniden deneme beklemesi; çağıranın iptali beklemeyi keser (AbortError → request'in "iptal edildi" yükü). */
export function retryDelay(ms, signal) {
  return new Promise((resolve, reject) => {
    const abortError = () => {
      try { return new DOMException('aborted', 'AbortError') } catch { return Object.assign(new Error('aborted'), { name: 'AbortError' }) }
    }
    if (signal?.aborted) { reject(abortError()); return }
    const onAbort = () => { clearTimeout(timer); reject(abortError()) }
    const timer = setTimeout(() => { signal?.removeEventListener?.('abort', onAbort); resolve() }, ms)
    signal?.addEventListener?.('abort', onAbort, { once: true })
  })
}

/** İptal sinyalinin nedeni zaman sınırı mı (deadlineSignal) yoksa çağıranın kendisi mi? */
function abortKind(signal) {
  if (!signal?.aborted) return 'timeout'          // fetchWithTimeout'un kendi zamanlayıcısı
  return signal.reason?.name === 'TimeoutError' ? 'timeout' : 'aborted'
}

/** HTTP hata yanıtı mı (≥ 400)? Test sahteleri `ok` taşımayabilir; durum kodu esastır. */
function isHttpError(res) {
  return typeof res?.status === 'number' ? res.status >= 400 : res?.ok === false
}

/**
 * Bağlantı açılıp hiç yanıt vermezse (OpenShift pod restart / HAProxy bağlantıyı
 * RST'siz düşürürse oluşan yarı-açık socket) `fetch` süresiz asılı kalır. AbortController
 * + timeout ile bunu sınırlandırırız; özellikle açılış akışında (getMe/login) sonsuz
 * "Yükleniyor…" ekranını (pratikte beyaz ekran) önler. timeoutMs ≤ 0 da bu varsayılana düşer (sınırsız istek yok, 2026-11-15).
 */
const DEFAULT_TIMEOUT_MS = 15000
/**
 * Okuma isteklerinin (GET / HEAD) varsayılan üst süresi (2026-10-08, "zaman aşımı olmayan servis çağrısı" denetimi):
 * önceden `request()` varsayılanı 0'dı — yarı açık bir bağlantı (pod yeniden başladı, vekil RST göndermeden bıraktı)
 * döner simgeyi, kart kilidini ve uçuştaki-istek tekilleştirmesi olan yoklamaları (çevrimiçi sayısı, bakım rozeti, 7/24
 * durumu) SONSUZA dek dondurabiliyordu. Cömert seçildi; açıkça pozitif `timeoutMs` veren çağrı kendi değerini korur.
 * Yazma istekleri 2026-11-15'ten beri {@link DEFAULT_WRITE_TIMEOUT_MS} alır; sıfır `timeoutMs` artık "sınırsız" DEĞİL,
 * yönteme göre varsayılan demektir (kaynak kapısı `clientTimeoutGate.test.js` sıfırı reddeder). Süre dolunca istek
 * yumuşak `timeout` yüküyle döner — son tarih yanıt gövdesi okunana dek sürer ({@link timedFetch}).
 */
export const DEFAULT_READ_TIMEOUT_MS = 90_000

/**
 * Yazma isteklerinin (POST / PUT / PATCH / DELETE) varsayılan üst süresi (2026-11-15, kullanıcı kuralı "zaman aşımı
 * olmayan istek yok" — 2026-10-08'deki "yazmalar sınırsız" kuralının yerini alır). Sunucuda meşru olarak uzun süren
 * yazmalar aşağıdaki daha büyük, AÇIK değerlerden birini taşır. Süre dolunca istek yumuşak `timeout` yüküyle döner
 * (`code: REQUEST_TIMEOUT`); metni "işlem arka planda tamamlanmış olabilir — sayfayı yenileyip sonucu kontrol edin" der,
 * kör bir yeniden tıklamaya çağırmaz.
 */
export const DEFAULT_WRITE_TIMEOUT_MS = 120_000
/** Dosya yükleme (FormData gövdesi): yavaş bağlantıda büyük görsel / sertifika / logo. */
export const UPLOAD_TIMEOUT_MS = 300_000
/**
 * Canlı kontrol / deneme ("Şimdi kontrol et", formun "Test"i, canlı sertifika kontrolü, sertifika hiyerarşisi, veritabanı
 * sorgusu denemesi): hedef başına süre 120 sn'ye dek ayarlanabilir, yönlendirme / yeniden deneme zinciri bunun katlarına
 * çıkar (port HTTP 3 × 120 sn = 360 sn; k6 denemesi ≈ 210 sn; dbquery denemesi plan ile ≈ 180 sn).
 */
export const LIVE_CHECK_TIMEOUT_MS = 420_000
/** Rapor üreten ya da çok kayıtlı yazma: PDF çizimi (izin bekleme 15 sn + küçültme merdiveni) + SMTP, toplu işlem (≤ 2000 kayıt). */
export const REPORT_TIMEOUT_MS = 300_000
/**
 * Sunucuda kendi zaman bütçesi olmayan toplu işler: elle saklama çalıştırma / kuru çalıştırma / saatlik geri doldurma,
 * gizli değer yeniden şifreleme (bütçe 8 dk), toplu pasifleştirme (≤ 5000), envanter içe aktarma (≤ 5000 satır), yönetici
 * özeti gönderimi (taze ay hesabı + PDF + BCC parçaları), haftalık rapor hatırlatması, LDAP yeniden eşitleme.
 */
export const LONG_JOB_TIMEOUT_MS = 900_000
/** SQL Playground büyük dışa aktarımı: yuva bekleme 5 sn + sorgu 120 sn + 256 MB'a dek akış. */
export const SQL_EXPORT_TIMEOUT_MS = 600_000

/**
 * Geriye uyumlu dış ad: artık {@link timedFetch} — son tarih gövde okunana dek sürer; `timeoutMs` ≤ 0 sınırsız DEĞİL,
 * {@link DEFAULT_TIMEOUT_MS} demektir. Çağıranın iptal sinyali korunur (2026-10-08).
 */
export async function fetchWithTimeout(url, options = {}, timeoutMs = DEFAULT_TIMEOUT_MS) {
  return timedFetch(url, options, timeoutMs)
}

/** `request()`'in etkin süresi: açık pozitif değer kazanır; yoksa okuma 90 sn, yükleme 5 dk, öteki yazmalar 120 sn. */
function effectiveTimeoutMs(explicit, method, isForm) {
  if (explicit > 0) return explicit
  if (method === 'GET' || method === 'HEAD') return DEFAULT_READ_TIMEOUT_MS
  return isForm ? UPLOAD_TIMEOUT_MS : DEFAULT_WRITE_TIMEOUT_MS
}

/**
 * Yazdığını oku — önbellek kuşağı (2026-10-22, çok pod R2-A, MP-30). Yazma yanıtı sunucunun önbellek veri yolu kuşağını
 * `X-Cache-Gen` başlığında döner; istemci gördüğü EN YÜKSEK değeri {@link CACHE_GEN_TTL_MS} boyunca saklar ve GET / HEAD
 * isteklerinde `X-Cache-Min-Gen` olarak gönderir. İstek öteki pod'a düşerse o pod önce o kuşağa kadar önbelleklerini
 * boşaltır (en çok ~500 ms), sonra sunar — "Şimdi kontrol et" / kaydet sonrası liste yeniden yüklemesi eski veriyi göstermez.
 * Başlığı tanımayan eski pod onu yok sayar (bugünkü davranış). Bozuk / sayı olmayan başlık yok sayılır. Yalnız bu sekmenin
 * belleğinde (tarayıcı deposu yok); süre dolunca gönderilmez (veritabanı geri yüklenip sayaç küçüldüyse sonsuza dek
 * beklenmesin).
 */
const CACHE_GEN_HEADER = 'X-Cache-Gen'
const CACHE_MIN_GEN_HEADER = 'X-Cache-Min-Gen'
export const CACHE_GEN_TTL_MS = 30_000
let cacheGen = { gen: 0, at: 0 }

/** Yanıt başlığındaki kuşağı saklar (en yüksek kazanır; süresi dolmuşsa yenisi her koşulda). */
export function rememberCacheGen(raw, now = Date.now()) {
  const s = raw == null ? '' : String(raw).trim()
  if (!/^\d{1,15}$/.test(s)) return
  const g = Number(s)
  if (!Number.isSafeInteger(g) || g <= 0) return
  if (g > cacheGen.gen || now - cacheGen.at >= CACHE_GEN_TTL_MS) cacheGen = { gen: g, at: now }
}

/** GET / HEAD için gönderilecek başlık (yoksa boş nesne). */
export function cacheMinGenHeaders(method, now = Date.now()) {
  if (method !== 'GET' && method !== 'HEAD') return {}
  if (!(cacheGen.gen > 0) || now - cacheGen.at >= CACHE_GEN_TTL_MS) return {}
  return { [CACHE_MIN_GEN_HEADER]: String(cacheGen.gen) }
}

/** Test kancası. */
export function __resetCacheGenForTests() { cacheGen = { gen: 0, at: 0 } }

// Son başarısız API çağrıları (Sorun Bildir otomatik bağlamı) — yalnız yol + durum kodu + zaman.
// Gövde/başlık ASLA saklanmaz; query string de atılır (gizlilik). Halka tampon: en yeni 5 kayıt.
const FAILED_RING_MAX = 5
const failedRequests = []
function recordFailure(path, status) {
  try {
    failedRequests.push({ path: String(path).split('?')[0], status, at: new Date().toISOString().slice(0, 19) })
    if (failedRequests.length > FAILED_RING_MAX) failedRequests.shift()
  } catch { /* yoksay */ }
}
export function getRecentFailures() { return [...failedRequests] }

/** Kontrol Geçmişi v2 yol eşlemesi — uptime türleri domain-anahtarlıdır. */
function historyPath(kind, id) {
  if (kind === 'uptime-http') return `/monitoring/uptime/${encodeURIComponent(id)}/http-history`
  if (kind === 'uptime-ssl')  return `/monitoring/uptime/${encodeURIComponent(id)}/ssl-history`
  return `/monitoring/${kind}/${id}/history`
}

/**
 * `request()`'in fetch seçenekleri. X-Lang: sunucu tost/hata metinlerini arayüz dilinde döner (backend Msg.t; eskiden her
 * ayar sayfası İngilizce arayüzde Türkçe "Ayarlar kaydedildi…" basıyordu, QA ISSUE-001). X-Cache-Min-Gen (2026-10-22, çok
 * pod): son yazmanın önbellek kuşağı — öteki pod önce boşaltır ({@link cacheMinGenHeaders}). Başlıklar `...opts`'tan SONRA
 * birleştirilir: çağıranın kendi `headers`'ı varsayılanları silmez, yalnız aynı adlıyı ezer (eskiden `...opts` bütün başlık
 * nesnesinin yerine geçiyordu).
 */
export function requestInit(opts = {}, method = String(opts.method || 'GET').toUpperCase(), isForm = opts.body instanceof FormData) {
  const headers = {
    ...(isForm ? {} : { 'Content-Type': 'application/json' }), 'X-Lang': uiLang(), ...cacheMinGenHeaders(method),
    ...opts.headers,
  }
  // Çağıranın `undefined` / `null` verdiği başlık GÖNDERİLMEZ (fetch onu "undefined" metni olarak yollardı) — açılış ön isteği
  // dil başlığını böyle kaldırır (2026-11-06)
  for (const k of Object.keys(headers)) if (headers[k] == null) delete headers[k]
  return { credentials: 'include', ...opts, headers }
}

/** Boş/null paramları atarak query string üretir (mevcut get*ResponseSeries deseniyle aynı). */
function historyQuery(params) {
  return new URLSearchParams(
    Object.fromEntries(Object.entries(params).filter(([, v]) => v != null && v !== '')),
  ).toString()
}

/** Haftalık rapor onay / geri çekme gövdesi: yalnız geçerli sürüm varsa `{version}` (yoksa gövde yok — eski davranış). */
function versionBody(version) {
  return Number.isInteger(version) && version >= 0 ? { body: JSON.stringify({ version }) } : {}
}

async function request(path, options = {}) {
  // FormData gönderiminde Content-Type'ı tarayıcı belirler (multipart boundary)
  const isForm = options.body instanceof FormData
  // timeoutMs (isteğe bağlı, 2026-11-15 — kullanıcı kuralı "zaman aşımsız istek yok"): HER istek sonlu bir süre taşır.
  // Açık pozitif değer kazanır; yoksa okuma 90 sn (DEFAULT_READ_TIMEOUT_MS), yükleme 5 dk (UPLOAD_TIMEOUT_MS), öteki
  // yazmalar 120 sn (DEFAULT_WRITE_TIMEOUT_MS). Sunucuda uzun süren uçlar açık değer verir (LIVE_CHECK / REPORT /
  // LONG_JOB). Son tarih yanıt GÖVDESİ okunana dek sürer ({@link timedFetch}); `0` sınırsız değil, varsayılandır.
  // withStatus (isteğe bağlı): hata gövdesine HTTP durumu eklenir (`status`) — yalnız 403'ü ayırması gereken çağıranlar
  // için (7/24 arama listesi: 403 → salt okunur). Genel davranış DEĞİŞMEZ.
  // transport (isteğe bağlı, 2026-10-08): fetch yerine aynı sözleşmeli taşıyıcı (`xhrTransport` — yükleme ilerlemesi).
  // Yanıtın işlenişi (401 / bakım / pasif hesap / JSON / withStatus / başarısız çağrı halkası) AYNEN aşağıdaki yoldan geçer.
  const { timeoutMs: timeoutOpt, withStatus = false, transport = null, ...opts } = options
  const method = String(opts.method || 'GET').toUpperCase()
  const timeoutMs = effectiveTimeoutMs(timeoutOpt, method, isForm)
  let res
  try {
    const init = requestInit(opts, method, isForm)
    try {
      res = await timedFetch(`${BASE}${path}`, init, timeoutMs, { transport })
    } catch (first) {
      // Taşıyıcı (XHR yükleme) yolu yeniden denenmez (2026-10-08 kuralı)
      if (transport || !isRetryableNetworkFailure(first, method, opts.signal)) throw first
      await retryDelay(NETWORK_RETRY_DELAY_MS, opts.signal)   // TEK ek deneme (sınırlı; bkz. NETWORK_RETRY_DELAY_MS)
      res = await timedFetch(`${BASE}${path}`, init, timeoutMs)
    }
  } catch (e) {
    // Timeout (abort) → asılı kalmak yerine yumuşak hata payload'ı döndür; böylece
    // çağıran (örn. App.jsx getMe.then) authChecked'i true yapıp login'i gösterir.
    // Diğer ağ hataları reject olmaya devam eder (çağıranın .catch'i) — ama ham "Failed to fetch" yerine kullanıcıya
    // hazır metinli ApiError ile (status 0, code NETWORK_ERROR / OFFLINE; özgün hata `cause`ta).
    if (e?.name === 'AbortError' || e?.name === 'TimeoutError') {
      recordFailure(path, 0)
      return noResponsePayload(e?.name === 'TimeoutError' ? 'timeout' : abortKind(opts.signal))
    }
    recordFailure(path, 0)
    throw e instanceof ApiError ? e : networkError(e)
  }
  try {
    return await handleResponse(path, res, opts, withStatus)
  } finally {
    res.done()   // gövde okunmayan yolda da son tarih zamanlayıcısı söker
  }
}

/** `request()`'in yanıt işleyişi (2026-11-15'te ayrıldı: son tarih zamanlayıcısı her yolda `finally` ile söksün). */
async function handleResponse(path, res, opts, withStatus) {
  rememberCacheGen(headerOf(res, CACHE_GEN_HEADER))
  if (!res.ok) recordFailure(path, res.status)
  if (res.status === 401) {
    // PASİF HESAP (2026-10-02, kullanıcı kararı): gövde ACCOUNT_INACTIVE taşıyorsa YÖNLENDİRME YOK — uygulama bloklayan
    // "Hesabınız pasife alındı" penceresini açar (utils/accountInactive.js). Bayrak hemen silinir: aynı anda düşen öteki
    // 401'ler pencerenin önüne geçip /?session=expired'a götüremez. Açılıştaki /me (bayrak yok) aynı sinyali verir; App
    // o durumda pencere değil giriş sayfası + pasif bildirimi gösterir.
    let body401 = null
    try { body401 = typeof res.json === 'function' ? await res.json() : null } catch { body401 = null }
    if (isAccountInactivePayload(body401)) {
      try { sessionStorage.removeItem('sm.session.active') } catch { /* sessionStorage yok */ }
      signalAccountInactive()
      return null
    }
    // SİSTEM BAKIMI (2026-10-02, kullanıcı kararı): bakım başladı ve oturum sunucuda kesildi (MAINTENANCE) — pasif hesap
    // deseninin aynısı: YÖNLENDİRME YOK, uygulama kısa geri sayımlı bakım penceresini açar, sonra /?session=maintenance.
    if (isMaintenancePayload(body401)) {
      try { sessionStorage.removeItem('sm.session.active') } catch { /* sessionStorage yok */ }
      signalMaintenance(body401.maintenance)
      return null
    }
    // KULLANICI ADI ÖN EKİ (2026-10-21): kural açıldı / değişti ve oturum (ya da remember-me çerezi) kurala uymuyor — pasif
    // hesap deseninin aynısı: YÖNLENDİRME YOK, uygulama kapatılamaz geri sayımlı pencereyi açar, sonra /?session=prefix.
    if (isUsernamePrefixPayload(body401)) {
      try { sessionStorage.removeItem('sm.session.active') } catch { /* sessionStorage yok */ }
      signalUsernamePrefix(prefixesOf(body401))
      return null
    }
    // Session expired or invalidated (typically: pod restart wiped in-memory
    // sessions). Don't redirect during the initial auth bootstrap or from the
    // login endpoint itself — App.jsx already handles user=null by rendering
    // the login form. Only force a hard reload when we previously had an
    // authenticated session (flag set by api.login on success).
    if (typeof window !== 'undefined' &&
        sessionStorage.getItem('sm.session.active') === '1') {
      try { sessionStorage.removeItem('sm.session.active') } catch {}
      // "Kaldığınız yere dönün" (2026-12-03, D1): bulunulan sayfa (yalnız göreli yol) bu sekmeye, sahibin özetiyle yazılır
      rememberResume()
      // Döngü sigortası (2026-10-09): 60 sn içinde 2 yönlendirme olduysa sayfa yeniden YÜKLENMEZ; giriş formu yerinde
      // açılır (utils/sessionExpiry.js — çok kopyalı yanlış kurulumda yükle → 401 → yükle döngüsü olmasın)
      if (claimExpiredRedirect()) assignLocation('/?session=expired')
      else signalSessionExpired()
    }
    return null
  }
  let json
  try {
    json = await res.json()
  } catch (e) {
    // Gövde süre içinde gelmedi (başlıklardan sonra duran bağlantı) ya da çağıran iptal etti → yumuşak "timeout" /
    // "iptal" yükü (2026-11-15: eskiden gövde okuması sonsuza dek bekleyebiliyordu)
    if (isAbortish(e)) {
      recordFailure(path, 0)
      return noResponsePayload(e?.name === 'TimeoutError' ? 'timeout' : abortKind(opts.signal))
    }
    // Non-JSON response (HTML error page from proxy / empty body) — graceful fallback
    return nonJsonErrorPayload(res.status, res)
  }
  let plain = json != null && typeof json === 'object' && !Array.isArray(json)
  if (withStatus && !res.ok && plain && json.status === undefined) json.status = res.status
  // HTTP hata gövdesi (2026-10-08): anlamlı sunucu metni korunur; teknik/jenerik/eksik metin duruma göre açıklayıcı
  // metne çevrilir; künye (durum · kod · istek kimliği) sayılamaz `errorInfo`da ve ortak bildirimin "Teknik ayrıntı"sında.
  // Gövdeye sayılabilir `status` YİNE yalnız withStatus ile eklenir (yukarıda) — diğer uçların gövde şekli değişmez.
  if (isHttpError(res)) {
    json = normalizeErrorBody(json, {
      status: res.status,
      requestId: headerOf(res, 'X-Request-Id'),
      retryAfter: headerOf(res, 'Retry-After'),
      lang: uiLang(),
      exposeStatus: false,
    })
    plain = true
  }
  // 7/24 kapsamını değiştiren başarılı yazma → önbellekli yüzeyler (Pano şeridi, form seçenekleri) tazelensin
  if (res.ok && !(plain && json.success === false) && isNocCoverageWrite(path, opts)) announceNocCoverageChange()
  // Yeni kart doğuran başarılı yazma (ekle/aktar/geri yükle) → Genel Bakış o alan adının verisi gelene dek kısa aralıklarla tazelesin
  if (res.ok && !(plain && json.success === false)) announceInventoryAdded(inventoryAddedDomain(path, opts, json))
  return json
}

/**
 * Kodla giriş uçları için ham POST (2026-10-02) — 401 / 403 / 409 / 423 / 429 gövdeleri çağırana AYNEN döner (+ `status`).
 * Kod gövdede taşınır; bu yardımcı hiçbir şeyi saklamaz ve loglamaz (başarısız çağrı halkasına yalnız yol + durum düşer).
 */
async function otpPost(path, payload) {
  let r
  try {
    r = await fetchWithTimeout(`${BASE}${path}`, {
      method: 'POST',
      credentials: 'include',
      headers: { 'Content-Type': 'application/json', 'X-Lang': uiLang() },
      body: JSON.stringify(payload),
    })
  } catch (e) {
    recordFailure(path, 0)
    const timeout = isAbortish(e)
    return {
      success: false, status: 0, networkError: true, timeout,
      error: networkMessage({ lang: uiLang(), kind: timeout ? 'timeout' : 'network' }),
    }
  }
  if (!r.ok) recordFailure(path, r.status)
  let body
  try {
    body = await r.json()
  } catch (e) {
    // Gövde süre içinde gelmedi → zaman aşımı yükü (2026-11-15; son tarih gövde okunana dek sürer)
    if (isAbortish(e)) return { success: false, status: 0, networkError: false, timeout: true, error: networkMessage({ lang: uiLang(), kind: 'timeout' }) }
    body = nonJsonErrorPayload(r.status, r)
  }
  if (body == null || typeof body !== 'object' || Array.isArray(body)) body = nonJsonErrorPayload(r.status, r)
  return { ...body, status: r.status }
}

/**
 * XMLHttpRequest taşıyıcısı (2026-10-08, manuel sertifika yükleme durumu): fetch'in veremediği GERÇEK yükleme ilerlemesi
 * (`upload.onprogress`). `request()`'in `transport` kancasıyla kullanılır — 401 (oturum bitti / bakım / pasif hesap), JSON,
 * withStatus, başarısız çağrı halkası işleyişi fetch yoluyla AYNIDIR. Dönen nesne Response'un request()'in kullandığı yüzü
 * (`ok`, `status`, `headers.get`, `json()`). Ağ hatası TypeError, iptal (signal) AbortError olarak reddedilir (fetch gibi).
 * İlerleme yalnız BAYT SAYISI taşır — gövde (sertifikalar) hiçbir yere yazılmaz.
 *
 * @param {{ onProgress?: Function, signal?: AbortSignal }} opts `onProgress({ phase: 'upload', loaded, total })` gövde
 *   giderken, `onProgress({ phase: 'sent' })` gövde tamamen gönderildiğinde (artık sunucu işliyor)
 */
function xhrTransport({ onProgress, signal } = {}) {
  return (url, init = {}) => new Promise((resolve, reject) => {
    const abortError = () => { const e = new Error('aborted'); e.name = 'AbortError'; return e }
    // İki sinyal (2026-11-15): kurucunun "Vazgeç"i ve request()'in son tarihi (`init.signal`, timedFetch) — hangisi önce
    // gelirse yükleme kesilir; XHR artık sonsuza dek bekleyemez
    const signals = [signal, init.signal].filter((s, i, all) => s && all.indexOf(s) === i)
    if (signals.some((s) => s.aborted)) { reject(abortError()); return }
    const xhr = new XMLHttpRequest()
    const onAbortSignal = () => { try { xhr.abort() } catch { /* yok */ } }
    const cleanup = () => { for (const s of signals) { try { s.removeEventListener?.('abort', onAbortSignal) } catch { /* yok */ } } }
    const report = (p) => { if (typeof onProgress === 'function') { try { onProgress(p) } catch { /* yok say */ } } }
    xhr.open(init.method || 'GET', url, true)
    xhr.withCredentials = init.credentials === 'include'
    for (const [k, v] of Object.entries(init.headers || {})) { if (v != null) xhr.setRequestHeader(k, String(v)) }
    // Yükleme dinleyicileri send()'den ÖNCE bağlanmalı (yoksa tarayıcı upload olaylarını hiç üretmez)
    if (xhr.upload) {
      xhr.upload.onprogress = (e) => report({ phase: 'upload', loaded: e.loaded, total: e.lengthComputable ? e.total : null })
      xhr.upload.onload = () => report({ phase: 'sent' })
    }
    xhr.onload = () => {
      cleanup()
      const status = xhr.status
      const text = xhr.responseText
      resolve({
        ok: status >= 200 && status < 300,
        status,
        headers: { get: (n) => { try { return xhr.getResponseHeader(n) } catch { return null } } },
        json: async () => JSON.parse(text),
      })
    }
    xhr.onerror = () => { cleanup(); reject(new TypeError('Network request failed')) }
    xhr.ontimeout = () => { cleanup(); reject(abortError()) }
    xhr.onabort = () => { cleanup(); reject(abortError()) }
    for (const s of signals) s.addEventListener?.('abort', onAbortSignal, { once: true })
    xhr.send(init.body ?? null)
  })
}

/**
 * Manuel sertifika yükleme uçları (analiz / oluştur / toplu / yeni sürüm; 2026-10-08 yükleme durumu). `opts.onProgress`
 * verilirse (sihirbaz) istek XMLHttpRequest ile gider — gerçek yükleme yüzdesi ({@link xhrTransport}); verilmezse fetch
 * (aynı sonuç). `opts.signal` iptal eder → `{ success: false, status: 0, code: 'CANCELLED', cancelled: true }`. Sonuç
 * biçimi iki yolda da `request()`'inki (`withStatus`: `{ success, status, code, error, errors, data }`; 401'de null).
 */
async function manualUpload(path, formData, { onProgress, signal } = {}) {
  const useXhr = typeof onProgress === 'function' && typeof XMLHttpRequest !== 'undefined'
  const res = await request(path, {
    method: 'POST', body: formData, withStatus: true,
    ...(useXhr ? { transport: xhrTransport({ onProgress, signal }) } : signal ? { signal } : {}),
  })
  if (signal?.aborted && res && res.success !== true) return { success: false, status: 0, code: 'CANCELLED', cancelled: true }
  return res
}

/**
 * Sunucu çıkışı (iptal edilebilir) — `api.logout` ve girişten önceki bekleyen çıkış denemesi aynı isteği kullanır.
 * `keepRemember` (2026-12-12, kullanıcı kararı): boşta otomatik çıkış — "beni hatırla" belirteci ve çerezi silinmez.
 */
function logoutRequest(signal, keepRemember = false) {
  return request(keepRemember ? '/logout?keep_remember=1' : '/logout', { method: 'POST', ...(signal ? { signal } : {}) })
}
/** Bekleyen çıkışı girişten önce kapatan istek: işaret boşta çıkıştansa hatırlama çerezi korunur. */
const pendingLogoutRequest = (signal) => logoutRequest(signal, pendingLogoutKeepsRemember())

/** `/login` isteği — `api.login` bekleyen çıkışları kapattıktan SONRA çağırır. */
async function loginRequest(username, password, rememberMe, forceLogin) {
  let r
  try {
    r = await fetchWithTimeout(`${BASE}/login`, {
      method: 'POST',
      credentials: 'include',
      // X-Lang (2026-10-08): giriş hata metni de arayüz dilinde gelsin — başlık yokken sunucu tarayıcının
      // Accept-Language'ına düşüyor, İngilizce arayüzde Türkçe "hatalı parola" çıkabiliyordu.
      headers: { 'Content-Type': 'application/json', 'X-Lang': uiLang() },
      body: JSON.stringify({
        username, password,
        remember_me: String(rememberMe),
        force_login: String(forceLogin),
      }),
    })
  } catch (e) {
    // Login isteği asılır/başarısız olursa buton sonsuz "bekliyor"da kalmasın
    const kind = isAbortish(e) ? 'timeout' : 'network'
    return {
      success: false,
      status: 0,
      networkError: kind === 'network',
      error: networkMessage({ lang: uiLang(), kind }),
    }
  }
  let body
  try {
    body = await r.json()
  } catch (e) {
    // Gövde süre içinde gelmedi (2026-11-15) → zaman aşımı yükü; oturum bayrağı yazılmaz
    if (isAbortish(e)) return { success: false, status: 0, networkError: false, error: networkMessage({ lang: uiLang(), kind: 'timeout' }) }
    body = nonJsonErrorPayload(r.status, r)
  }
  // Flag a successful login so the 401 handler in request() knows that any
  // subsequent 401 is a *lost* session (worth a hard reload to /?session=
  // expired), not the initial unauthenticated bootstrap.
  if (r.ok && body?.success && typeof window !== 'undefined') {
    try { sessionStorage.setItem('sm.session.active', '1') } catch {}
  }
  // Oturum kuruldu: bekleyen çıkış işareti HEMEN düşer (öteki sekmelerin yeniden denemesi durur; App.handleLogin'i beklemez)
  if (r.ok && body?.success) clearLogoutPending()
  return body
}

export const api = {
  /** Komut paleti (2026-09-12, #1): alan / izleme / takım — takım kapsamlı. */
  search: (q) => request(`/search?q=${encodeURIComponent(q)}`),
  // Hafif kullanıcı dizini (her authenticated kullanıcı) — UserDirectory bağlamı bununla beslenir.
  /** Kurum-geneli takım rehberi (oturum açmış herkes) — ad→id ve üye listesi (beyaz-listeli). */
  teams: {
    directory: () => request('/teams/directory'),
    members: (id) => request(`/teams/${id}/members`),
  },
  // Nöbet çizelgesi (2026-10-11): takım çizelgesi, kayıt, yer değiştirme, şu anki nöbetçiler
  oncall: {
    get: (teamId) => request(`/oncall/teams/${teamId}`),
    save: (teamId, body) => request(`/oncall/teams/${teamId}`, { method: 'PUT', body: JSON.stringify(body) }),
    addOverride: (teamId, body) => request(`/oncall/teams/${teamId}/overrides`, { method: 'POST', body: JSON.stringify(body) }),
    deleteOverride: (id) => request(`/oncall/overrides/${id}`, { method: 'DELETE' }),
    current: (teamIds) => request(`/oncall/current?teamIds=${(teamIds || []).join(',')}`),
  },
  users: {
    directory: () => request('/users/directory'),
  },
  /**
   * Takım × izleme ailesi çalışma kılavuzu (İ3 §13, 2026-12-03). save: boş metin kaydı siler; `version` okunan sürüm
   * (0 = kayıt yok) — eskiyse 409 CONCURRENT_MODIFICATION + current_version. Alan hatası (`field`) alanın altına yazılsın
   * diye withStatus.
   */
  teamGuides: {
    list: (teamId) => request(`/teams/${encodeURIComponent(teamId)}/guides`, { withStatus: true }),
    save: (teamId, family, guide, version) => request(`/teams/${encodeURIComponent(teamId)}/guides/${encodeURIComponent(family)}`,
      { method: 'PUT', body: JSON.stringify({ guide, version }), withStatus: true }),
  },
  // Takım erişim paylaşımı (2026-10-12): yönettiği takımların paylaşımları + kendisiyle paylaşılanlar. Hata gövdesi
  // (`field` / `code`) form alanına yazılabilsin diye withStatus.
  teamAccess: {
    list: (team) => request(`/admin/team-access${team ? `?team=${encodeURIComponent(team)}` : ''}`, { withStatus: true }),
    create: (body) => request('/admin/team-access', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    update: (id, body) => request(`/admin/team-access/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    remove: (id) => request(`/admin/team-access/${encodeURIComponent(id)}`, { method: 'DELETE', withStatus: true }),
    sharedWithMe: () => request('/me/shared-with-me'),
    // Geçerli paylaşım düzeyleri (/me access_grants ile aynı) — pano veri dalgasında tazelenir (2026-10-12)
    myGrants: () => request('/me/access-grants'),
  },
  /**
   * Alarm iletimi (2026-11-05) — sahip takımın alarmlarını başka takıma / üyelerine ek alıcı olarak iletmek.
   * list: sahip olunan (items) + bize iletilen (incoming); monitors: sahip takımın izlemeleri (seçici); forMonitor: bir izlemeye
   * uygulanan iletimler (detay penceresi rozeti).
   */
  alertForwards: {
    list: (team) => request(`/alert-forwards${team ? `?team=${encodeURIComponent(team)}` : ''}`, { withStatus: true }),
    create: (body) => request('/alert-forwards', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    update: (id, body) => request(`/alert-forwards/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    remove: (id) => request(`/alert-forwards/${encodeURIComponent(id)}`, { method: 'DELETE', withStatus: true }),
    monitors: (team) => request(`/alert-forwards/monitors?team=${encodeURIComponent(team)}`, { withStatus: true }),
    // cert (envanter kaydı) için kimlik yerine alan adı da verilebilir: forMonitor('cert', null, 'ornek.com')
    forMonitor: (type, id, domain) => request(`/alert-forwards/for-monitor?type=${encodeURIComponent(type)}${
      id != null ? `&id=${encodeURIComponent(id)}` : ''}${domain ? `&domain=${encodeURIComponent(domain)}` : ''}`, { withStatus: true }),
  },
  /** Çevrimiçi kullanıcı özeti (2026-10-02) — oturum açmış HERKES; yalnız sayılar (toplam + birincil takıma göre). */
  presence: {
    online: () => request('/presence/online'),
  },
  /** Kurum içi Durum Sayfası (2026-10-01) — oturum açmış HERKES; sunucu 30 sn paylaşır, `fresh=true` (Yenile) belleği atlar. */
  statusPage: {
    get: (fresh = false) => request(fresh === true ? '/status-page?fresh=1' : '/status-page'),
  },
  /** Takım veri kalitesi puanı (2026-10-10) — data_quality.view; kapsam sunucuda, 60 sn paylaşılan bellek (`fresh` Yenile). */
  dataQuality: {
    summary: (fresh = false) => request(fresh === true ? '/data-quality?fresh=1' : '/data-quality'),
    // `opts.timeoutMs`: çağıranın süre sınırı (eksikler penceresi 20 sn; yoksa okuma varsayılanı)
    team: (key, fresh = false, opts = {}) => request(`/data-quality/teams/${encodeURIComponent(key)}${fresh === true ? '?fresh=1' : ''}`, opts),
  },
  // Kişisel Panom takım panoları (P-A, 2026-12-25): yönetici kendi panolarından birini takımına yayımlar; üyeler
  // salt okunur sekme görür. Eski pod 404 / 405 döner (sekme hiç çizilmez) — `withStatus` ile ayrılır.
  mydash: {
    teamDashboards: (opts = {}) => request('/mydash/team-dashboards', { withStatus: true, timeoutMs: 20000, ...opts }),
    publishTeamDashboard: (teamId, body) => request(`/mydash/team-dashboards/${encodeURIComponent(teamId)}`,
      { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    unpublishTeamDashboard: (teamId, version) => request(
      `/mydash/team-dashboards/${encodeURIComponent(teamId)}${version != null ? `?version=${encodeURIComponent(version)}` : ''}`,
      { method: 'DELETE', withStatus: true }),
  },
  /**
   * Kripto envanteri / PQC hazırlık (2026-10-10) — Zayıf Algoritma sayfasının sekmesi; `weak_algo.read` + görüş kapsamı.
   * Sunucu 120 sn paylaşır, `fresh=true` (Yenile) belleği en fazla 5 sn'de bir atlar. `auditExport` dışa aktarım
   * sonrası denetim izi (CRYPTO_INVENTORY_EXPORT) — dosya istemcide üretilir.
   */
  // Kuantum geçişi analiz sayfası (paket D, 2026-12-11): kapsam Tüm Sertifikalar tablosuyla aynı (mine | all).
  pqc: {
    // Paket H (2026-12-24): hata gövdesi HTTP durumunu taşır (403 / eski pod 404 / 405 ayrılır), açık zaman aşımı,
    // isteğe bağlı `signal` (sayfa eski isteği iptal eder).
    overview: ({ scope = 'mine', fresh = false } = {}, opts = {}) => {
      const q = new URLSearchParams()
      if (scope === 'all') q.set('scope', 'all')
      if (fresh) q.set('fresh', '1')
      const s = q.toString()
      return request(s ? `/pqc/overview?${s}` : '/pqc/overview', { withStatus: true, timeoutMs: 45000, ...opts })
    },
    // CBOM (paket F3): CycloneDX 1.6 JSON indirme; eski pod 404 / 405
    cbom: ({ scope = 'mine' } = {}) => downloadPqcCbom(scope),
    // Günlük eğilim (paket D2): gün 7–365; eski pod 404 / 405 döner (kart "bu sürümde yok" der)
    // Takım eğilimi (paket F2): team = takım kimliği ya da 'none' (takımsız). Görünmeyen takım 403, eski pod team'i yok sayar.
    series: ({ scope = 'mine', days = 90, team = null } = {}, opts = {}) => {
      const q = new URLSearchParams({ days: String(days) })
      if (scope === 'all') q.set('scope', 'all')
      if (team != null && team !== '') q.set('team', String(team))
      return request(`/pqc/series?${q.toString()}`, { withStatus: true, ...opts })
    },
    // Takım hazırlık puanı eğilimi (paket H): days 30 | 90; ilk 8 takım (özetin sırası). Eski pod 404 / 405 döner.
    teamScores: ({ scope = 'mine', days = 30 } = {}, opts = {}) => {
      const q = new URLSearchParams({ days: String(days) })
      if (scope === 'all') q.set('scope', 'all')
      return request(`/pqc/team-scores?${q.toString()}`, { withStatus: true, timeoutMs: 30000, ...opts })
    },
    // "Ne olursa" simülasyonu (paket F2): SALT OKUMA. Tam bir seçici (ca | team | domains). Eski pod 404 / 405 döner.
    simulate: ({ scope = 'mine', target = 'chain', ca, team, domains } = {}, opts = {}) => {
      const q = new URLSearchParams({ target })
      if (scope === 'all') q.set('scope', 'all')
      if (ca) q.set('ca', ca)
      if (team != null && team !== '') q.set('team', String(team))
      if (domains) q.set('domains', domains)
      return request(`/pqc/simulate?${q.toString()}`, { withStatus: true, timeoutMs: 30000, ...opts })
    },
    // Seviye değişiklik geçmişi (2026-12-24): kötüleşme / düzelme satırları + bildirim sonucu (kod). Kapsam özetle aynı;
    // domain = tam eşleşme (sertifika penceresinin son değişiklik satırı size=1 ile okur). Eski pod 404 / 405 döner.
    levelChanges: ({ scope = 'mine', domain = null, kind = 'all', days = null, page = 0, size = 25 } = {}, opts = {}) => {
      const q = new URLSearchParams()
      if (scope === 'all') q.set('scope', 'all')
      if (domain) q.set('domain', String(domain))
      if (kind && kind !== 'all') q.set('kind', String(kind))
      if (days != null) q.set('days', String(days))
      if (page) q.set('page', String(page))
      q.set('size', String(size))
      return request(`/pqc/level-changes?${q.toString()}`, { withStatus: true, timeoutMs: 20000, ...opts })
    },
    // Paket K-C (2026-12-24): tek sertifikanın yenileme tuzağı + ömür bilgisi (sertifika penceresi). Kapsam özetle aynı;
    // bulunamayan / kapsam dışı sertifika 404 PQC_CERT_NOT_FOUND, eski pod 404 NOT_FOUND / 405 döner.
    certInsight: ({ scope = 'all', domain, port = null } = {}, opts = {}) => {
      const q = new URLSearchParams()
      if (scope === 'all') q.set('scope', 'all')
      q.set('domain', String(domain || ''))
      if (port != null) q.set('port', String(port))
      return request(`/pqc/cert-insight?${q.toString()}`, { withStatus: true, timeoutMs: 20000, ...opts })
    },
    // Paket B (2026-12-11): toplu tarama (kişisel) + tedarikçi izleme listesi (takım). Eski pod 404 / 405 döner.
    bulkList: (opts = {}) => request('/pqc/bulk-scans', { withStatus: true, timeoutMs: 20000, ...opts }),
    bulkStart: (body) => request('/pqc/bulk-scans', { method: 'POST', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 30000 }),
    bulkGet: (id, after = 0, opts = {}) =>
      request(`/pqc/bulk-scans/${encodeURIComponent(id)}?after=${encodeURIComponent(after || 0)}`, { withStatus: true, timeoutMs: 20000, ...opts }),
    bulkCancel: (id) => request(`/pqc/bulk-scans/${encodeURIComponent(id)}/cancel`, { method: 'POST', withStatus: true, timeoutMs: 20000 }),
    watchList: (team = null, opts = {}) =>
      request(team ? `/pqc/watch?team=${encodeURIComponent(team)}` : '/pqc/watch', { withStatus: true, timeoutMs: 20000, ...opts }),
    watchAdd: (body) => request('/pqc/watch', { method: 'POST', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 20000 }),
    watchUpdate: (id, body) => request(`/pqc/watch/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 20000 }),
    watchDelete: (id) => request(`/pqc/watch/${encodeURIComponent(id)}`, { method: 'DELETE', withStatus: true, timeoutMs: 20000 }),
    // Paket G1 (2026-12-12): haftalık takım özeti ayarları. Eski pod 404 / 405 döner.
    weekly: (opts = {}) => request('/pqc/weekly', { withStatus: true, timeoutMs: 20000, ...opts }),
    weeklySave: (teamId, body) =>
      request(`/pqc/weekly/${encodeURIComponent(teamId)}`, { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 20000 }),
    // Paket G2 (2026-12-12): tedarikçi / dış taraf takibi. Eski pod 404 / 405 döner (görünüm "bu sürümde yok" der).
    vendorList: ({ scope = 'mine' } = {}, opts = {}) =>
      request(scope === 'all' ? '/pqc/vendors?scope=all' : '/pqc/vendors', { withStatus: true, timeoutMs: 20000, ...opts }),
    vendorSave: (inventoryId, body) => request(`/pqc/vendors/${encodeURIComponent(inventoryId)}`,
      { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 20000 }),
    // Paket K-D (2026-12-24): etkin hedef gün (iç hedef yoksa Chrome kural günü). Eski pod 404 / 405 döner.
    target: (opts = {}) => request('/pqc/target', { withStatus: true, timeoutMs: 15000, ...opts }),
    // Paket K-D (2026-12-24): kabul edilmiş risk / istisna kaydı. Eski pod 404 / 405 döner ("bu sürümde yok").
    exceptions: ({ scope = 'mine' } = {}, opts = {}) =>
      request(scope === 'all' ? '/pqc/exceptions?scope=all' : '/pqc/exceptions', { withStatus: true, timeoutMs: 20000, ...opts }),
    exceptionCreate: (body) => request('/pqc/exceptions',
      { method: 'POST', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 20000 }),
    exceptionSave: (inventoryId, body) => request(`/pqc/exceptions/${encodeURIComponent(inventoryId)}`,
      { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: 20000 }),
    exceptionDelete: (inventoryId, version) =>
      request(`/pqc/exceptions/${encodeURIComponent(inventoryId)}?version=${encodeURIComponent(version ?? '')}`,
        { method: 'DELETE', withStatus: true, timeoutMs: 20000 }),
  },
  cryptoInventory: {
    get: (fresh = false) => request(fresh === true ? '/crypto-inventory?fresh=1' : '/crypto-inventory'),
    auditExport: (body) => request('/crypto-inventory/export-audit', { method: 'POST', body: JSON.stringify(body) }),
  },
  /**
   * Alarm akışı (2026-10-30): merkezi izleme ekibinin dakikada bir çektiği herkese açık `GET /api/public/alarm-feed`
   * ucunun yönetimi — ayarlar, önizleme (kayıtlı ayarlarla, günlüğe yazılmaz), çağıranlar ve çağrı günlüğü. YALNIZ global
   * yönetici (sunucu her uçta 403). Hata gövdesi `withStatus` ile HTTP durumunu da taşır (400 VALIDATION_FAILED + `field`).
   * `requests(params)`: `{ page (0 tabanlı), size, outcome?, ip?, from?, to? }` (`from` / `to` = yyyy-MM-dd İstanbul günü).
   * `exportRequests(params)`: aynı süzgeçlerle CSV indirir (≤ 10 000 satır) → `{ success, name }` ya da hata yükü.
   */
  alarmFeed: {
    get: () => request('/admin/alarm-feed', { withStatus: true }),
    save: (body) => request('/admin/alarm-feed/settings', { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true }),
    preview: () => request('/admin/alarm-feed/preview', { withStatus: true }),
    requests: (params = {}) => {
      const qs = new URLSearchParams()
      for (const k of ['page', 'size', 'outcome', 'ip', 'from', 'to']) {
        const v = params[k]
        if (v !== undefined && v !== null && v !== '') qs.set(k, String(v))
      }
      const s = qs.toString()
      return request(`/admin/alarm-feed/requests${s ? `?${s}` : ''}`, { withStatus: true })
    },
    request: (id) => request(`/admin/alarm-feed/requests/${encodeURIComponent(id)}`, { withStatus: true }),
    /** Otomatik IP engelleri (2026-10-31): liste (`{ blocks, active_blocks }`) ve elle kaldırma (404 = süren engel yok). */
    blocks: () => request('/admin/alarm-feed/blocks', { withStatus: true }),
    unblock: (ip) => request('/admin/alarm-feed/blocks/unblock', { method: 'POST', body: JSON.stringify({ ip }), withStatus: true }),
    exportRequests: (params = {}) => {
      const qs = new URLSearchParams()
      for (const k of ['outcome', 'ip', 'from', 'to']) {
        const v = params[k]
        if (v !== undefined && v !== null && v !== '') qs.set(k, String(v))
      }
      return downloadAlarmFeedExport(qs.toString())
    },
  },
  /**
   * Aylık Yönetici Özeti (2026-10-10) — okuma: global yönetici + AUDIT (`executive_summary.view`); ayar/test/gönderim:
   * global yönetici. `withStatus`: 403 → "erişim yok" ekranı, 429 → test sınırı.
   */
  executiveSummary: {
    /** `team`: takım kimliği ya da `org`; boş = sunucunun varsayılan kapsamı (kurum ya da müdürün ilk takımı). */
    get: ({ month, team = null, live = false, fresh = false } = {}) => {
      const qs = new URLSearchParams()
      if (month) qs.set('month', month)
      if (team != null && team !== '') qs.set('team', String(team))
      if (live) qs.set('live', '1')
      if (fresh) qs.set('fresh', '1')
      const s = qs.toString()
      // Süre sınırı DAİMA 5 dk (2026-11-15, prod kapısı incelemesi): sunucu `live` OLMADAN da canlı hesaplar — gönderilmemiş
      // her ay ve içinde bulunulan ay için (ExecutiveSummaryService.get: kayıt yalnız gönderilmiş geçmiş ayda okunur); o hesap
      // sunucuda süre bütçesizdir. Okuma varsayılanı (90 sn) gönderilmemiş bir ayı ekranda yarıda bırakırdı.
      return request(`/executive-summary${s ? `?${s}` : ''}`, { withStatus: true, timeoutMs: REPORT_TIMEOUT_MS })
    },
    // Takım özeti alıcıları (2026-10-10): global yönetici her takım, takım müdürü yönettiği takımlar.
    teams: () => request('/executive-summary/teams', { withStatus: true }),
    team: (teamId) => request(`/executive-summary/teams/${encodeURIComponent(teamId)}`, { withStatus: true }),
    saveTeam: (teamId, body) => request(`/executive-summary/teams/${encodeURIComponent(teamId)}`,
      { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    // Gönderimler (2026-11-15): taze ay hesabı + PDF + BCC parçaları — sunucuda süre bütçesi yok → LONG_JOB
    sendTeamTest: (teamId, month) => request(`/executive-summary/teams/${encodeURIComponent(teamId)}/send-test`,
      { method: 'POST', body: JSON.stringify({ month }), withStatus: true, timeoutMs: LONG_JOB_TIMEOUT_MS }),
    runTeamNow: (teamId, month) => request(`/executive-summary/teams/${encodeURIComponent(teamId)}/run`,
      { method: 'POST', body: JSON.stringify({ month }), withStatus: true, timeoutMs: LONG_JOB_TIMEOUT_MS }),
    getSettings: () => request('/executive-summary/settings', { withStatus: true }),
    /** Ayın notu (R2, 2026-12-10) — yalnız kapsamın yapılandırıcısı; {@code team} boş = kurum. */
    note: ({ month, team = null } = {}) => {
      const qs = new URLSearchParams()
      if (month) qs.set('month', month)
      if (team != null && team !== '') qs.set('team', String(team))
      return request(`/executive-summary/note?${qs.toString()}`, { withStatus: true })
    },
    /** Notu yazar: {@code {month, team, text, version}} — boş metin siler; eski sürüm 409. */
    saveNote: (body) => request('/executive-summary/note', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    /** "Onayla ve gönder": gözden geçirme bekleyen ayı gönderir (posta + PDF üretimi uzun sürebilir). */
    approveReview: (body) => request('/executive-summary/review/approve', { method: 'POST', body: JSON.stringify(body),
      withStatus: true, timeoutMs: LONG_JOB_TIMEOUT_MS }),
    /** 12 aylık eğilim + çeyrekler (özetle aynı erişim). */
    trend: ({ month, team = null } = {}) => {
      const qs = new URLSearchParams()
      if (month) qs.set('month', month)
      if (team != null && team !== '') qs.set('team', String(team))
      return request(`/executive-summary/trend?${qs.toString()}`, { withStatus: true, timeoutMs: REPORT_TIMEOUT_MS })
    },
    saveSettings: (body) => request('/executive-summary/settings', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    sendTest: (month) => request('/executive-summary/send-test', { method: 'POST', body: JSON.stringify({ month }), withStatus: true, timeoutMs: LONG_JOB_TIMEOUT_MS }),
    runNow: (month) => request('/executive-summary/run', { method: 'POST', body: JSON.stringify({ month }), withStatus: true, timeoutMs: LONG_JOB_TIMEOUT_MS }),
    /**
     * PDF'i indirir (e-posta ekinin aynısı). Düz `<a href>` yerine blob: üretim hatası (503) ya da yetki (403) tarayıcıyı
     * JSON sayfasına götürmesin, kullanıcıya söylenebilsin.
     */
    downloadPdf: async ({ month, team = null, live = false } = {}) => {
      const qs = new URLSearchParams()
      if (month) qs.set('month', month)
      if (team != null && team !== '') qs.set('team', String(team))
      if (live) qs.set('live', '1')
      // Süre sınırı (2026-11-15): canlı hesap (`live`) sunucuda süre bütçesizdir → LONG_JOB; saklı anlık görüntü REPORT
      let res
      try {
        res = await timedFetch(`${BASE}/executive-summary/pdf?${qs.toString()}`, { credentials: 'include', headers: { 'X-Lang': uiLang() } },
          live ? LONG_JOB_TIMEOUT_MS : REPORT_TIMEOUT_MS)
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, status: 0, error: e?.message || 'NETWORK' }
      }
      try {
        if (!res.ok) { if (res.status === 401) pingSessionPath(); return { success: false, status: res.status } }
        const blob = await res.blob()
        const disp = headerOf(res, 'Content-Disposition') || ''
        const match = /filename="?([^";]+)"?/.exec(disp)
        // Ortak indirme (2026-10-22, UIM-27): bağlantı DOM'da, adres 60 sn tutulur — Safari / iPad DOM dışı bağlantıda ya da
        // hemen iptal edilen adreste indirmeyi başlatmıyordu. Başlatılamadıysa başarı DEĞİL.
        if (!downloadBlob(match ? match[1] : `site-monitor-yonetici-ozeti-${month || ''}.pdf`, blob)) {
          return { success: false, status: 0, code: 'DOWNLOAD_FAILED' }
        }
        return { success: true }
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, status: 0, error: e?.message || 'NETWORK' }
      } finally {
        res.done()
      }
    },
  },
  /**
   * Kanal teknik hata raporu (2026-10-13): takımın kanalları, kanal başına şablon, aylık rapor (değerler + grafik
   * görselleri), PDF indirme ve takım e-postasına gönderim. Kapsam sunucuda (üyelik / yönetim / görüş).
   */
  techErrors: {
    overview: (team = null) => request(`/tech-error-reports/overview${team ? `?team=${encodeURIComponent(team)}` : ''}`, { withStatus: true }),
    // Kanallar arası analiz (2026-10-18, R22): { team?, months (6|12|24), fields? ("error-rate,total-tx") } — yalnız okuma
    analytics: (params = {}) => {
      const q = new URLSearchParams()
      for (const [k, v] of Object.entries(params || {})) if (v != null && v !== '') q.set(k, String(v))
      const s = q.toString()
      return request(`/tech-error-reports/analytics${s ? `?${s}` : ''}`, { withStatus: true })
    },
    createChannel: (body) => request('/tech-error-reports/channels', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    updateChannel: (id, body) => request(`/tech-error-reports/channels/${id}`, { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    deleteChannel: (id) => request(`/tech-error-reports/channels/${id}`, { method: 'DELETE', withStatus: true }),
    // Kanal sırası tek istekte (R14 inceleme 2026-10-17): takımın TÜM kanal kimlikleri istenen dizilimde; sunucu 1…n yazar.
    // Eski pod (uç yok) 404 NOT_FOUND / 405 döner — çağıran kanal başına PUT'a düşer; görülemeyen takım 404 TEAM_NOT_FOUND.
    reorderChannels: (teamId, ids) => request(`/tech-error-reports/teams/${encodeURIComponent(teamId)}/channel-order`,
      { method: 'PUT', body: JSON.stringify({ ids }), withStatus: true }),
    // Dönem özeti (Kişisel Panom paneli): yalnız sayılar, sunucuda kapsam başına 30 sn önbellek
    periodSummary: () => request('/tech-error-reports/period-summary', { withStatus: true }),
    // Değer dışa aktarımı (E23): rapor × alan satırları {columns, rows, notes, reports}; kişi verisi yok. Kanal Excel'i
    // (C14) `channel` + `status: 'all'` + JSON ile çağırır; yıl yoksa tek kanalın tüm yılları. 429 RATE_LIMITED / 400 EXPORT_TOO_LARGE.
    exportValues: (params = {}) => {
      const qs = new URLSearchParams()
      for (const k of ['team', 'channel', 'year', 'month', 'status', 'format']) {
        const v = params[k]
        if (v !== undefined && v !== null && v !== '') qs.set(k, String(v))
      }
      const s = qs.toString()
      return request(`/tech-error-reports/export${s ? `?${s}` : ''}`, { withStatus: true })
    },
    // `strict` (inceleme 2026-10-18): başka kanalı KAYNAK olarak okurken — bozuk şablon 409 TEMPLATE_UNREADABLE (sistem
    // şablonuna düşmez). Kanalın kendi şablon ekranı parametresiz okur (bozuk şablon onarılabilsin). Eski pod parametreyi yok sayar.
    template: (id, { strict = false } = {}) => request(`/tech-error-reports/channels/${id}/template${strict ? '?strict=1' : ''}`, { withStatus: true }),
    saveTemplate: (id, template, version) => request(`/tech-error-reports/channels/${id}/template`,
      { method: 'PUT', body: JSON.stringify({ template, version }), withStatus: true }),
    defaultTemplate: (lang) => request(`/tech-error-reports/templates/default?lang=${encodeURIComponent(lang || 'tr')}`, { withStatus: true }),
    // Takım şablon kütüphanesi (2026-10-18, D17): takımın KENDİ kapsamı (paylaşım açmaz); liste gövdesiz, tek kayıt gövdeli.
    // Güncelleme yalnız gönderilen alanlar + okunan `version` (eskiyse 409 CONCURRENT_MODIFICATION)
    teamTemplates: (teamId) => request(`/tech-error-reports/teams/${encodeURIComponent(teamId)}/templates`, { withStatus: true }),
    teamTemplate: (teamId, id) => request(`/tech-error-reports/teams/${encodeURIComponent(teamId)}/templates/${encodeURIComponent(id)}`, { withStatus: true }),
    createTeamTemplate: (teamId, body) => request(`/tech-error-reports/teams/${encodeURIComponent(teamId)}/templates`,
      { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    updateTeamTemplate: (teamId, id, body) => request(`/tech-error-reports/teams/${encodeURIComponent(teamId)}/templates/${encodeURIComponent(id)}`,
      { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    deleteTeamTemplate: (teamId, id) => request(`/tech-error-reports/teams/${encodeURIComponent(teamId)}/templates/${encodeURIComponent(id)}`,
      { method: 'DELETE', withStatus: true }),
    // Değişiklik ve sürüm geçmişi (2026-10-14): geçmiş anahtar kümesi sayfalı (before = son görülen olayın kimliği)
    reportHistory: (id, before = null, limit = 50) => request(`/tech-error-reports/reports/${id}/history?limit=${limit}${before ? `&before=${encodeURIComponent(before)}` : ''}`, { withStatus: true }),
    templateVersions: (channelId) => request(`/tech-error-reports/channels/${channelId}/template/versions`, { withStatus: true }),
    templateVersion: (channelId, version) => request(`/tech-error-reports/channels/${channelId}/template/versions/${encodeURIComponent(version)}`, { withStatus: true }),
    reports: (channelId) => request(`/tech-error-reports/channels/${channelId}/reports`, { withStatus: true }),
    createReport: (channelId, year, month) => request('/tech-error-reports/reports',
      { method: 'POST', body: JSON.stringify({ channel_id: channelId, year, month }), withStatus: true }),
    // `timeoutMs` (2026-11-20, A5): kayıt çakışmasından sonraki kısa yeniden okuma — kaydı uzun süre bekletmesin
    report: (id, { timeoutMs } = {}) => request(`/tech-error-reports/reports/${id}`, { withStatus: true, ...(timeoutMs ? { timeoutMs } : {}) }),
    // `auto`: 30 sn'lik otomatik kayıt — geçmişte aynı kişinin 15 dk içindeki otomatik kayıtları tek satırda birleşir
    saveReport: (id, values, version, { auto = false, timeoutMs } = {}) => request(`/tech-error-reports/reports/${id}`,
      { method: 'PUT', body: JSON.stringify(auto ? { values, version, auto: true } : { values, version }), withStatus: true,
        ...(timeoutMs ? { timeoutMs } : {}) }),
    refreshTemplate: (id, version) => request(`/tech-error-reports/reports/${id}/refresh-template`,
      { method: 'POST', body: JSON.stringify({ version }), withStatus: true }),
    deleteReport: (id) => request(`/tech-error-reports/reports/${id}`, { method: 'DELETE', withStatus: true }),
    uploadImage: (id, slotId, file) => {
      const form = new FormData()
      form.append('file', file)
      return request(`/tech-error-reports/reports/${id}/images/${encodeURIComponent(slotId)}`, { method: 'POST', body: form, withStatus: true })
    },
    deleteImage: (id, imageId) => request(`/tech-error-reports/reports/${id}/images/${imageId}`, { method: 'DELETE', withStatus: true }),
    imageUrl: (imageId) => `${BASE}/tech-error-reports/images/${imageId}`,
    // R18 / C13: `body` = { extra_cc } yalnız ek Bilgi (CC) yazıldıysa — yoksa gövdesiz (eski çağrı aynen)
    send: (id, body = null) => request(`/tech-error-reports/reports/${id}/send`,
      { method: 'POST', ...(body ? { body: JSON.stringify(body) } : {}), withStatus: true, timeoutMs: REPORT_TIMEOUT_MS }),
    // Kanal gönderim günlüğü (R18 / E22): sunucu sayfalı (page 0 tabanlı, size ≤ 100), tür / durum süzgeçli
    sendLog: (channelId, { page = 0, size = 25, kind = 'all', status = 'all' } = {}) => {
      const qs = new URLSearchParams({ page: String(page), size: String(size) })
      if (kind && kind !== 'all') qs.set('kind', kind)
      if (status && status !== 'all') qs.set('status', status)
      return request(`/tech-error-reports/channels/${channelId}/send-log?${qs.toString()}`, { withStatus: true })
    },
    // E-posta önizlemesi (10. sürüm): gönderimle aynı gövde, gönderim yok; görseller yüklendiği için uzun sürebilir.
    // Pencere `techerror/mailPreviewFetch.js` üzerinden çağırır (süren isteğe katılır, `signal` ile iptal — 3. tur)
    mailPreview: (id, { signal } = {}) => request(`/tech-error-reports/reports/${id}/mail-preview`,
      { withStatus: true, timeoutMs: REPORT_TIMEOUT_MS, ...(signal ? { signal } : {}) }),
    // Önizlenen postayı YALNIZ kendine gönderir (R13): sunucu PDF'i yeniden üretir — uzun sürebilir; 409 NO_EMAIL / 429 RATE_LIMITED
    mailPreviewTest: (id) => request(`/tech-error-reports/reports/${id}/mail-preview/test`, { method: 'POST', withStatus: true, timeoutMs: REPORT_TIMEOUT_MS }),
    // PO onayı (2026-10-17, S6): istek PDF üretip onaylayıcılara posta atar, karar yöneticilere gönderir — uzun sürebilir
    approval: (id) => request(`/tech-error-reports/reports/${id}/approval`, { withStatus: true }),
    requestApproval: (id) => request(`/tech-error-reports/reports/${id}/approval/request`, { method: 'POST', withStatus: true, timeoutMs: REPORT_TIMEOUT_MS }),
    decideApproval: (id, body) => request(`/tech-error-reports/reports/${id}/approval/decide`,
      { method: 'POST', body: JSON.stringify(body), withStatus: true, timeoutMs: REPORT_TIMEOUT_MS }),
    // Karşılaştırma ve gözden geçirme (UX paket B, 2026-12-25): alan başına son değiştiren + PO bölüm notları.
    // Eski pod 404 / 405 döner → arayüz bu parçaları gizler. `signal` ile iptal edilebilir.
    fieldAuthors: (id, { signal } = {}) => request(`/tech-error-reports/reports/${id}/field-authors`,
      { withStatus: true, timeoutMs: 30_000, ...(signal ? { signal } : {}) }),
    reviewNotes: (id, { signal } = {}) => request(`/tech-error-reports/reports/${id}/review-notes`,
      { withStatus: true, timeoutMs: 30_000, ...(signal ? { signal } : {}) }),
    addReviewNote: (id, body) => request(`/tech-error-reports/reports/${id}/review-notes`,
      { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    deleteReviewNote: (id, noteId) => request(`/tech-error-reports/reports/${id}/review-notes/${noteId}`,
      { method: 'DELETE', withStatus: true }),
    resolveReviewNote: (id, noteId) => request(`/tech-error-reports/reports/${id}/review-notes/${noteId}/resolve`,
      { method: 'POST', withStatus: true }),
    // "Değişiklik iste" = ret yolu + taslak notlar; karar e-postası gider — uzun sürebilir
    requestChanges: (id, body) => request(`/tech-error-reports/reports/${id}/approval/request-changes`,
      { method: 'POST', body: JSON.stringify(body || {}), withStatus: true, timeoutMs: REPORT_TIMEOUT_MS }),
    /**
     * PDF'i indirir (e-posta ekinin aynısı); blob — hata JSON sayfasına götürmesin, kullanıcıya söylensin. İndirme
     * `utils/csvExport.downloadBlob` ile (inceleme 2026-10-18): bağlantı DOM'a eklenip tıklanır, adres 60 sn tutulur —
     * Safari / iPad DOM dışı bağlantıda ya da tıklamadan hemen sonra iptal edilen adreste indirmeyi başlatmıyordu.
     * Tarayıcı indirmeyi başlatamadıysa (3. tur) başarı DEĞİL: `{ success: false, status: 0, code: 'DOWNLOAD_FAILED' }` —
     * çağıran çevrilmiş metni gösterir (`te.pdfDownloadFailed`).
     */
    downloadPdf: async (id) => {
      const res = await fetchTechErrorPdf(id)
      if (!res.success) return res
      const name = res.name || 'teknik-hata-raporu.pdf'
      if (!downloadBlob(name, res.blob)) return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: null, name }
      return { success: true, name }
    },
    /**
     * Şablon önizleme PDF'i (R19): düzenleyicideki GÜNCEL taslak (kaydedilmemiş olabilir) örnek değerlerle; hiçbir şey
     * yazılmaz. Blob döner — açma / indirme çağıranda (yeni sekme). PDF üretimi uzun sürebilir; istek ve gövde yine de
     * sonlu bir son tarihle sınırlıdır (`timeoutMs`, varsayılan REPORT_TIMEOUT_MS = 5 dk).
     * Hata: sunucu metni + kod + alan (400 VALIDATION_FAILED → `field: 'template'`); ağ hatasında metin yok (çağıran söyler).
     */
    templatePreviewPdf: async (channelId, template, { timeoutMs = REPORT_TIMEOUT_MS } = {}) => {
      // Süre sınırı (2026-11-15, "zaman aşımsız istek yok"): PDF üretimi uzun sürebilir ama SONLUDUR — istek VE gövde tek
      // son tarihle; süre dolması çevrilmiş "zaman aşımı" metniyle döner (yalnız okuma: yeniden denemek zararsız)
      let res
      try {
        res = await timedFetch(`${BASE}/tech-error-reports/channels/${channelId}/template/preview-pdf`, {
          method: 'POST',
          credentials: 'include',
          headers: { 'Content-Type': 'application/json', 'X-Lang': uiLang() },
          body: JSON.stringify({ template }),
        }, timeoutMs)
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, status: 0, error: null, code: 'NETWORK_ERROR' }
      }
      try {
        if (!res.ok) {
          const body = await errorBodyOf(res)
          return { success: false, status: res.status, error: body?.error || null, code: body?.code || null, field: body?.field || null }
        }
        const blob = await res.blob()
        const disp = headerOf(res, 'Content-Disposition') || ''
        const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
        const plain = /filename="?([^";]+)"?/.exec(disp)
        let name = 'sablon-onizleme.pdf'
        try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : name) } catch { /* ham ad */ }
        return { success: true, blob, name }
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, status: 0, error: null, code: 'NETWORK_ERROR' }
      } finally {
        res.done()
      }
    },
    /** PDF'i indirmeden Blob olarak okur (kanalın yıl arşivi — ZIP, 2026-10-17): `{ success, blob, name }`; iptal `{ aborted }`. */
    pdfBlob: (id, { signal } = {}) => fetchTechErrorPdf(id, signal),
    /**
     * Kanal notları (2026-11-20): kanal başına TEK zengin metin belgesi ("bu kanalın verisini nereden / nasıl alırım") +
     * görselleri. Okuma = takımın kendi kapsamı ya da EDIT / DELETE paylaşımı; yazma = takımın kendi kapsamı (sunucuda).
     * Her istek süre sınırlıdır (okuma 90 sn, yazma 120 sn, yükleme 5 dk — `request()` varsayılanları). Eski pod bu
     * yollara KODSUZ 404 / 405 döner; kanal görülemiyorsa 404 `CHANNEL_NOT_FOUND` (kodlu) — çağıran ikisini ayırır.
     */
    channelNote: (channelId, { signal } = {}) => request(`/tech-error-reports/channel-notes/${encodeURIComponent(channelId)}`,
      { withStatus: true, ...(signal ? { signal } : {}) }),
    // Kaydet: okunan `version` (not yokken 0) + gövde; eskiyse 409 CONCURRENT_MODIFICATION (+ current_version, updated_by_name, updated_at)
    saveChannelNote: (channelId, { version, body }, { signal } = {}) => request(`/tech-error-reports/channel-notes/${encodeURIComponent(channelId)}`,
      { method: 'PUT', body: JSON.stringify({ version, body }), withStatus: true, ...(signal ? { signal } : {}) }),
    // Görsel yükle (çok parçalı `file`): { image, ref: "te-note-img:<id>" }; 409 NOTE_IMAGE_LIMIT / NOTE_IMAGE_TOTAL_LIMIT, 429 RATE_LIMITED
    uploadChannelNoteImage: (channelId, file, { signal } = {}) => {
      const form = new FormData()
      form.append('file', file)
      return request(`/tech-error-reports/channel-notes/${encodeURIComponent(channelId)}/images`,
        { method: 'POST', body: form, withStatus: true, ...(signal ? { signal } : {}) })
    },
    // Yalnız KAYITLI metinde kullanılmayan görsel silinir (kullanılıyorsa 409 NOTE_IMAGE_IN_USE)
    deleteChannelNoteImage: (channelId, imageId) => request(
      `/tech-error-reports/channel-notes/${encodeURIComponent(channelId)}/images/${encodeURIComponent(imageId)}`,
      { method: 'DELETE', withStatus: true }),
    channelNoteVersions: (channelId) => request(`/tech-error-reports/channel-notes/${encodeURIComponent(channelId)}/versions`, { withStatus: true }),
    channelNoteVersion: (channelId, version) => request(
      `/tech-error-reports/channel-notes/${encodeURIComponent(channelId)}/versions/${encodeURIComponent(version)}`, { withStatus: true }),
    // <img src> için aynı kökenli adres (CSP'de `blob:` yok); oturum çerezi tarayıcıdan gider
    channelNoteImageUrl: (imageId) => `${BASE}/tech-error-reports/channel-notes/images/${encodeURIComponent(imageId)}`,
    /**
     * Olay kaydından anomali konusu (2026-11-20, CANLI bağ). Okumalar 30 sn, yazmalar 60 sn ile sınırlı (asılı istek pencereyi
     * kilitlemesin); `page` 0 tabanlı. Eski pod bu yollara 405 ya da kodsuz / genel (`NOT_FOUND`) 404 döner — çağıran "bu
     * sürümde yok" der; KODLU 404 (`INCIDENT_NOT_FOUND`, `INCIDENT_LINK_NOT_FOUND`) eski pod değildir (incidentImportModel).
     */
    // `channel` (2026-12-25): olay kanalı süzgeci (bütün CSV öğesi, Türkçe harf katlamalı); boş = tümü. Eski pod yok sayar.
    incidentCandidates: (reportId, { q = '', page = 0, size = 10, overlap = false, channel = '' } = {}, { signal } = {}) => {
      const qs = new URLSearchParams({ page: String(page), size: String(size) })
      if (q) qs.set('q', q)
      if (overlap) qs.set('overlap', 'true')
      if (channel) qs.set('channel', channel)
      return request(`/tech-error-reports/reports/${encodeURIComponent(reportId)}/incident-candidates?${qs.toString()}`,
        { withStatus: true, timeoutMs: 30_000, ...(signal ? { signal } : {}) })
    },
    // Önizleme: hiçbir şey yazmaz — { proposals: [...] }
    incidentImportPreview: (reportId, body, { signal } = {}) => request(
      `/tech-error-reports/reports/${encodeURIComponent(reportId)}/incident-imports/preview`,
      { method: 'POST', body: JSON.stringify(body), withStatus: true, timeoutMs: 30_000, ...(signal ? { signal } : {}) }),
    // İçe al (hepsi ya da hiçbiri): rapor ayrıntısının şekli + imported; 409 CONCURRENT_MODIFICATION / INCIDENT_ALREADY_IMPORTED,
    // 400 SECTION_FULL / INCIDENT_NOT_FOUND / INCIDENT_OTHER_TEAM / REPORT_TOO_LARGE (alan incident_ids)
    importIncidents: (reportId, body) => request(`/tech-error-reports/reports/${encodeURIComponent(reportId)}/incident-imports`,
      { method: 'POST', body: JSON.stringify(body), withStatus: true, timeoutMs: 60_000 }),
    // Bayat bağları eşitle (dondurulmuş raporda yazmaz): rapor ayrıntısının şekli
    syncIncidentLinks: (reportId) => request(`/tech-error-reports/reports/${encodeURIComponent(reportId)}/incident-links/sync`,
      { method: 'POST', body: '{}', withStatus: true, timeoutMs: 60_000 }),
    // Tek bağı güncelle (dondurulmuşta da yazar): { version, unpin: [grup…] | "all" } → rapor ayrıntısının şekli
    refreshIncidentLink: (reportId, sectionId, issueId, body) => request(
      `/tech-error-reports/reports/${encodeURIComponent(reportId)}/incident-links/${encodeURIComponent(sectionId)}/${encodeURIComponent(issueId)}/refresh`,
      { method: 'POST', body: JSON.stringify(body), withStatus: true, timeoutMs: 60_000 }),
    // Bağı kopar: konu sıradan konu olarak kalır (içerik değişmez) → { incident_links }
    unlinkIncident: (reportId, sectionId, issueId) => request(
      `/tech-error-reports/reports/${encodeURIComponent(reportId)}/incident-links/${encodeURIComponent(sectionId)}/${encodeURIComponent(issueId)}`,
      { method: 'DELETE', withStatus: true, timeoutMs: 60_000 }),
    // Olay kaydının kullanıldığı raporlar (≤ 100; yalnız okunabilen raporlar)
    incidentUsage: (incidentId, { signal } = {}) => request(
      `/tech-error-reports/incident-usage?incident_id=${encodeURIComponent(incidentId)}`,
      { withStatus: true, timeoutMs: 30_000, ...(signal ? { signal } : {}) }),
  },
  /** Sürüm & yayın yüzeyi — kimlikli HERKES (K9). Nav çipi popover'ı + Yardım → Yenilikler. */
  system: {
    getVersion: () => request('/system/version'),
    getReleases: (params = {}) => {
      const qs = new URLSearchParams()
      for (const [k, v] of Object.entries(params)) if (v != null && v !== '' && v !== false) qs.set(k, String(v))
      const s = qs.toString()
      return request(`/system/releases${s ? `?${s}` : ''}`)
    },
    getReleaseNotes: (since) => request(`/system/releases/notes${since ? `?since=${encodeURIComponent(since)}` : ''}`),
  },
  me: {
    /** "Sizin için — bugün" paneli (2026-09-12, #3) */
    today: (opts = {}) => request(opts.full ? '/me/today?full=true' : '/me/today'),
    /** Bildirim kutusu (2026-09-12, #2) */
    inbox: () => request('/me/inbox'),
    /** İzleme menüsü rozetleri (2026-09-30): görüş kapsamındaki açık alarmların izleme türü başına özeti.
     *  Sunucu sonucu kapsam başına ~15 sn paylaşır (2026-10-01); `fresh=true` (alarm eylemi sonrası) belleği atlar. */
    openAlerts: (fresh = false, opts = {}) => {
      // `team` (R3, 2026-12-10): Panom kutusunun takım kapsamı (virgüllü kimlikler) — sunucu yalnız DARALTIR
      const q = new URLSearchParams()
      if (fresh === true) q.set('fresh', '1')
      if (opts.team) q.set('team', String(opts.team))
      const qs = q.toString()
      return request(qs ? `/me/open-alerts?${qs}` : '/me/open-alerts')
    },
    /** Kişisel Panom "Alarm eğilimi" (2026-11-14): görüş kapsamındaki alarmların açılan / kapanan sayısı — `24h` (saatlik
     *  kovalar) ya da `7d` (İstanbul günleri). Yetki yoksa `{visible:false}`; sunucuda kurum geneli 30 sn bellek. */
    alertTrend: (range = '24h', opts = {}) => request(`/me/alert-trend?range=${encodeURIComponent(range)}${opts.team ? `&team=${encodeURIComponent(opts.team)}` : ''}`),
    /** Geçmiş (2026-09-20): çözülmüş alarmlar 30 gün, sayfalı. */
    inboxHistory: (page = 0, size = 25) => request(`/me/inbox?view=history&page=${page}&size=${size}`),
    // 2026-09-10: yol '/auth/me/push-opt-out' idi — AuthController '/api' tabanlı, uç '/api/me/push-opt-out'
    // → 404; sunucu onayı gelmediği için "Webhook push istemiyorum" kutusu HİÇ işaretlenmiyordu.
    setPushOptOut: (optOut) => request('/me/push-opt-out', { method: 'POST', body: JSON.stringify({ opt_out: optOut }) }),
    // 2026-10-01: kişisel push sessiz saati — gövde { start, end, days[], min_level }; start+end boş = kaldır.
    setPushQuietHours: (body) => request('/me/push-quiet-hours', { method: 'POST', body: JSON.stringify(body) }),
    // 2026-10-04: kişisel push tercihleri (seviye / aileler / dil), susturma, kendine test, push geçmişim — yalnız kendi
    // kaydı (kimlik oturumdan). withStatus: 400 (alan hatası, `field`) ve 429 (test sınırı) ağ hatasından ayrılsın.
    getPushPreferences: () => request('/me/push-preferences'),
    savePushPreferences: (body) => request('/me/push-preferences', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    pushSnooze: (body) => request('/me/push-snooze', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    pushSelfTest: () => request('/me/push-test', { method: 'POST', withStatus: true }),
    // Nöbetlerim (İ3 §12, 2026-12-03): kişinin KENDİ nöbet dilimleri + başlangıç hatırlatması tercihi (varsayılan kapalı)
    myOnCall: (days) => request(`/me/oncall${days ? `?days=${encodeURIComponent(days)}` : ''}`, { withStatus: true }),
    saveOnCallReminder: (body) => request('/me/oncall/reminder', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    // Kişisel Panom sabah özeti aboneliği (P-D, 2026-12-25): yalnız oturumdaki kullanıcının kaydı; PUT yalnız değişen alanlar + version
    getMydashMail: () => request('/me/mydash-mail', { withStatus: true, timeoutMs: 20000 }),
    saveMydashMail: (body) => request('/me/mydash-mail', { method: 'PUT', body: JSON.stringify(body), withStatus: true, timeoutMs: 30000 }),
    getPushHistory: (params = {}) => {
      const qs = new URLSearchParams()
      Object.entries(params).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '') qs.append(k, v) })
      const s = qs.toString()
      return request(`/me/push-history${s ? `?${s}` : ''}`)
    },
    // 2026-10-02 (öneri 23): kişisel tercihler — yalnız oturumdaki kullanıcının belgesi. PUT kısmi: üst düzey anahtar
    // değiştirilir, `local` girdi bazında birleşir. withStatus: 4xx (doğrulama) ile ağ hatası ayrılsın (hooks/useUserPrefs).
    getPreferences: () => request('/me/preferences'),
    // keepalive: sayfa gizlenirken / kapanırken gönderilen son toplu yazım tarayıcı gezinmesiyle iptal olmasın.
    savePreferences: (patch, opts = {}) => request('/me/preferences', {
      method: 'PUT', body: JSON.stringify(patch), withStatus: true, ...(opts.keepalive ? { keepalive: true } : {}),
    }),
    changePassword: (currentPwd, newPwd) => request('/me/change-password', {
      method: 'POST',
      body: JSON.stringify({ current_password: currentPwd, new_password: newPwd }),
    }),
    // ── Cihaz Gecmisi / Oturum Guvenligi (self-scope) ────────────────────────
    // Hicbirinde KULLANICI parametresi YOKTUR — kimlik sunucuda oturumdan okunur.
    getMyDevices: () => request('/me/devices'),
    getMyDeviceLogins: (params = {}) => {
      const qs = new URLSearchParams()
      Object.entries(params).forEach(([k, v]) => {
        if (v !== undefined && v !== null && v !== '') qs.append(k, v)
      })
      const s = qs.toString()
      return request(`/me/devices/logins${s ? `?${s}` : ''}`)
    },
    revokeRememberedDevice: (id) => request(`/me/devices/remembered/${id}`, { method: 'DELETE' }),
    logoutOtherDevices: () => request('/me/devices/logout-others', { method: 'POST' }),
    reportSuspiciousLogin: (auditId) => request('/me/devices/report-login', {
      method: 'POST',
      body: JSON.stringify({ auditId }),
    }),

    getMyAudit: (params = {}) => {
      const qs = new URLSearchParams()
      Object.entries(params).forEach(([k, v]) => {
        if (v !== undefined && v !== null && v !== '') qs.append(k, v)
      })
      const s = qs.toString()
      return request(`/me/audit${s ? `?${s}` : ''}`)
    },
    getPermissions: () => request('/me/permissions'),
  },

  login: async (username, password, rememberMe = false, forceLogin = false) => {
    // Önceki çıkış sunucuya ulaşamadıysa (UIM-1, 2026-10-22) o oturum ÖNCE kapatılır; uçuştaki her çıkış isteği bitirilir ya da
    // İPTAL edilir, öteki sekmelerinki beklenir (D1) — geç biten bir /logout yanıtı yeni oturumun çerezini silemez.
    const releaseHold = holdLoginStart()
    try {
      await settleLogoutsBeforeLogin(pendingLogoutRequest)
      return await loginRequest(username, password, rememberMe, forceLogin)
    } finally {
      releaseHold()
    }
  },

  logout: async ({ signal, keepRemember = false } = {}) => {
    if (typeof window !== 'undefined') {
      try { sessionStorage.removeItem('sm.session.active') } catch {}
    }
    return logoutRequest(signal, keepRemember)
  },

  getMe: (opts = {}) => request('/me', { timeoutMs: DEFAULT_TIMEOUT_MS, ...opts }),

  // Branding (beyaz etiket) — PUBLIC, auth gerekmez (login sayfası açılışta çeker).
  // fresh=true: kaydet sonrası çağrı — 60 sn'lik Cache-Control'ü query ile bust'la (anında yansıma).
  getBranding: (fresh = false, opts = {}) => request('/branding' + (fresh ? `?_=${Date.now()}` : ''), opts),

  // Login hero istatistikleri — PUBLIC (izlenen hedef adedi + 7g erişilebilirlik %).
  getPublicStats: () => request('/public-stats'),

  // Sistem Bakım Modu (2026-10-02) — giriş sayfasının bakım kartı. PUBLIC: yalnız durum, pencere saatleri, TR/EN mesaj ve
  // iletişim (kimlik/sayaç yok). Yanıt `no-store` — paylaşımlı önbellek bayat tutmaz.
  getSystemMaintenanceStatus: () => request('/public/system-maintenance', { timeoutMs: DEFAULT_TIMEOUT_MS }),

  // Giriş Yöntemleri (2026-10-02) — giriş sayfası hangi yöntemlerin açık olduğunu oturumsuz okur: { ldap, otp_push,
  // otp_email, push_ttl, email_ttl, resend_cooldown, push_requires_phone, email_requires_email (2026-10-03) }. Yalnız
  // yapılandırma (kişi bilgisi yok); yanıt `no-store`.
  getLoginMethods: () => request('/public/login-methods', { timeoutMs: DEFAULT_TIMEOUT_MS }),

  /**
   * Kodla giriş (push / e-posta tek kullanımlık kod, 2026-10-02). `request()` KULLANILMAZ: doğrulama hatası 401 döner
   * (OTP_INVALID / OTP_EXPIRED / OTP_LOCKED) ve request() 401 gövdesini yutar. Dönen nesne sunucu gövdesi + `status`
   * (HTTP durumu); ağ hatası `{ success:false, status:0, networkError:true }`. Başarılı doğrulama /api/login ile AYNI
   * gövdeyi döner ve oturum bayrağını kurar (sonraki 401'ler "oturum düştü" sayılsın).
   */
  loginOtp: {
    // 2026-10-03: `contact` = { phone } (push) / { email } (e-posta) — yalnız ayar o kanalda kişi bilgisi istiyorsa.
    // Eşleşmeme de AYNI 200'dür; boşsa 400 PHONE_REQUIRED / EMAIL_REQUIRED (+ field). Gövde hiçbir yerde loglanmaz.
    request: (username, channel, contact) => otpPost('/login/otp/request', { username, channel, ...(contact || {}) }),
    verify: async (challengeId, code, rememberMe = false, forceLogin = false) => {
      const releaseHold = holdLoginStart()   // bkz. login (UIM-1, D1)
      try {
        await settleLogoutsBeforeLogin(pendingLogoutRequest)
        const body = await otpPost('/login/otp/verify', {
          challenge_id: challengeId, code, remember_me: !!rememberMe, forceLogin: !!forceLogin,
        })
        if (body?.success && typeof window !== 'undefined') {
          try { sessionStorage.setItem('sm.session.active', '1') } catch { /* sessionStorage yok */ }
        }
        if (body?.success) clearLogoutPending()   // oturum kuruldu — bekleyen çıkış işareti hemen düşer
        return body
      } finally {
        releaseHold()
      }
    },
  },

  /**
   * Ayarlar → Görünüm → Temalar (2026-10-05): açık temalar + varsayılan. Okuma Ayarlar'a giren herkese (kapsamlı müdür
   * `read_only: true`), kayıt YALNIZ global yönetici (403). Doğrulama hatası 400 + `field` (`enabled` / `default`).
   */
  themesAdmin: {
    get: () => request('/admin/themes'),
    save: (body) => request('/admin/themes', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
  },

  /** Ayarlar → Güvenlik → Giriş Yöntemleri — YALNIZ global yönetici (sunucu 403). Kayıt hatası 400 + `field`. */
  loginMethodsAdmin: {
    get: () => request('/admin/login-methods'),
    save: (settings) => request('/admin/login-methods', { method: 'PUT', body: JSON.stringify({ settings }), withStatus: true }),
    /** Push metni taslağını YALNIZ oturumdaki yöneticiye gönderir (2026-10-03): 400 + field, 429 dakikalık tavan. */
    pushTest: (body) => request('/admin/login-methods/push-test', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    /** Giriş istatistikleri (2026-10-03): days 1|7|30|90; fresh → 30 sn önbelleği atla (sunucu en sık 5 sn'de bir). */
    stats: (days, fresh = false) => request(`/admin/login-methods/stats?${historyQuery({ days, fresh: fresh ? 1 : null })}`),
    /** Kullanıcı bazlı giriş satırları: { days, q, channel, sort, page (1-tabanlı), size, fresh }. */
    statsUsers: (params = {}) => request(`/admin/login-methods/stats/users?${historyQuery(params)}`),
    /** Tek kullanıcının giriş istatistiği + son olaylar. */
    statsUser: (username, days) => request(`/admin/login-methods/stats/users/${encodeURIComponent(username)}?${historyQuery({ days })}`),
    /**
     * Kullanıcı adı ön eki önizlemesi (2026-10-21): kaydetmeden, verilen ön ek / muaf listesiyle kural açık olsaydı hangi
     * aktif kullanıcılar giremezdi. 400 + field (geçersiz değer), global yönetici dışı 403. `signal` geç yanıtı iptal eder.
     */
    prefixPreview: (allowed, exempt, signal) => request(`/admin/login-methods/username-prefix/preview?${historyQuery({
      allowed: (allowed || []).join(','), exempt: (exempt || []).join(','),
    })}`, { withStatus: true, ...(signal ? { signal } : {}) }),
  },

  /**
   * Sistem Bakım Modu yönetimi (Ayarlar → Platform → Sistem Bakımı) — YALNIZ global yönetici (sunucu 403). Yazma uçları
   * doğrulama hatasında 400 + `field` döner (alanın altında gösterilir); `withStatus` 409'u (durum çakışması) ayırır.
   */
  systemMaintenance: {
    overview: () => request('/admin/system-maintenance'),
    history: (page = 1, size = 25) => request(`/admin/system-maintenance/history?page=${page}&size=${size}`),
    detail: (id) => request(`/admin/system-maintenance/${id}`),
    schedule: (body) => request('/admin/system-maintenance', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    startNow: (body) => request('/admin/system-maintenance/start-now', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    update: (id, body) => request(`/admin/system-maintenance/${id}`, { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    extend: (id, body) => request(`/admin/system-maintenance/${id}/extend`, { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    endNow: (id) => request(`/admin/system-maintenance/${id}/end-now`, { method: 'POST', withStatus: true }),
    cancel: (id) => request(`/admin/system-maintenance/${id}/cancel`, { method: 'POST', withStatus: true }),
  },

  // Login "sorun bildir" — PUBLIC; sistem yöneticisi e-postasına iletilir (IP rate-limit'li).
  // Zengin sonuç döner: {success, status, reference?, error?, networkError?} — modal, sebebi +
  // "Detay gör" ile teknik hatayı (HTTP kodu/sunucu mesajı/ağ istisnası) gösterebilsin.
  sendLoginHelp: async (dto) => {
    // Süre sınırı (2026-11-15): istek VE gövde tek son tarihle. Süre dolması ağ hatası DEĞİL: bildirim iletilmiş olabilir —
    // `timeout: true` + çevrilmiş "arka planda tamamlanmış olabilir" metni (kör yeniden gönderime çağırmaz)
    const timedOut = () => ({ success: false, status: 0, timeout: true, error: networkMessage({ lang: uiLang(), kind: 'timeout' }) })
    let res
    try {
      res = await timedFetch(`${BASE}/login-help`, {
        method: 'POST', credentials: 'include',
        headers: { 'Content-Type': 'application/json', 'X-Lang': uiLang() },
        body: JSON.stringify(dto),
      }, DEFAULT_WRITE_TIMEOUT_MS)
    } catch (e) {
      if (isAbortish(e)) return timedOut()
      // Ağ hatası (sunucuya ulaşılamadı / yeniden başlatma / CORS) — status yok.
      return { success: false, status: 0, networkError: true, error: String(e?.message || e?.name || e) }
    }
    try {
      let data = null
      try {
        data = await res.json()
      } catch (e) {
        if (isAbortish(e)) return timedOut()
        /* gövde JSON değil (proxy HTML hata sayfası vb.) */
      }
      return {
        success: !!(data && data.success),
        status: res.status,
        reference: data?.reference,
        error: data?.error,
      }
    } finally {
      res.done()
    }
  },

  // Oturum içi "Sorun Bildir" (USER_REPORT) — kayıt sorun-bildirimleri ekranına düşer + admin maili.
  // Kimlik sunucuda OTURUMDAN okunur; dto yalnız kullanıcının bilebileceklerini + otomatik bağlamı taşır.
  sendIssueReport: (dto) => request('/issue-reports', { method: 'POST', body: JSON.stringify(dto) }),

  // "Bildirimlerim" (2026-09-26): kullanıcının KENDİ sorun bildirimleri — kimlik sunucuda oturumdan;
  // başkasının kaydı 404. Yorum: çözülmüş rapora yazınca sunucu raporu yeniden açar (yanıt: reopened).
  issueReports: {
    mine: (params = {}) => {
      const qs = new URLSearchParams()
      if (params.status) qs.set('status', params.status)
      if (params.page != null) qs.set('page', params.page)
      if (params.size != null) qs.set('size', params.size)
      const q = qs.toString()
      return request(`/issue-reports/mine${q ? '?' + q : ''}`)
    },
    mineDetail: (id) => request(`/issue-reports/mine/${id}`),
    addComment: (id, body) => request(`/issue-reports/mine/${id}/comments`, { method: 'POST', body: JSON.stringify({ body }) }),
  },

  // Hafif oturum geçerlilik yoklaması — süpersede ise 401 → request() otomatik /?session=expired.
  // Sayfa kullanımı (System Health #1): görünür sekme anahtarı ping'e eklenir — yalnız `tab`, URL parametreleri değil
  sessionPing: (tab) => request(`/session/ping${tab ? '?tab=' + encodeURIComponent(tab) : ''}`, { timeoutMs: DEFAULT_TIMEOUT_MS }),

  getCertificates: () => request('/certificates'),
  /** İzlemesi durdurulmuş (pasif) sertifikalar — yalnız Pano kartları (2026-10-08); her satır `paused: true`. */
  getPausedCertificates: () => request('/certificates/paused'),

  // Paylaşılan sertifika ayrıntısı (2026-09-22): kart çipi → pencere
  getSharedCertificate: (domain) => request('/certificates/shared?domain=' + encodeURIComponent(domain)),
  getCertificatesPaginated: (params) => {
    const q = new URLSearchParams(params).toString()
    return request(`/certificates/list?${q}`)
  },
  /** Ürün turu durumu (2026-09-13): yalnız kendi kaydı; {status, version, last_step, seen_page, checklist, checklist_hidden, reset} */
  setTourState: (patch) => request('/me/tour', { method: 'POST', body: JSON.stringify(patch || {}) }),
  /** Tüm Sertifikalar CSV (2026-09-13): aynı süzgeç, tüm sayfalar; tarayıcı indirir, sunucu CERT_LIST_EXPORT yazar. */
  certExportUrl: (params, cols) => {
    const q = new URLSearchParams(Object.fromEntries(Object.entries({ ...params, cols: (cols || []).join(',') })
      .filter(([k, v]) => v !== '' && v != null && v !== false && k !== 'page' && k !== 'per_page'))).toString()
    return `${BASE}/certificates/export.csv?${q}`
  },

  getWarnings: () => request('/warnings'),

  // `limit` (isteğe bağlı, 2026-11-06 PF4 D4): sertifika penceresi yalnız son kaydı kullanır → `{ limit: 1 }`. Eski sunucu
  // parametreyi yok sayar (30 satır döner, ilk satır aynı).
  getHistory: (domain, { limit } = {}) => request(`/history/${encodeURIComponent(domain)}${limit ? `?limit=${encodeURIComponent(limit)}` : ''}`),

  getDomainAlerts: (domain) => request(`/history/${encodeURIComponent(domain)}/alerts`),

  // Canlı TLS kontrolü (OCSP/CRL/HSTS dahil): sunucuda tek bir toplam sınır yok (deneme başına 6–60 sn, OCSP 20 sn, CRL
  // ≤ 3 × 60 sn, HSTS sekmeleri) — istemci 7 dk sonra bırakır (2026-11-15, "zaman aşımsız istek yok").
  checkDomain: (domain) => request(`/check/${encodeURIComponent(domain)}`, { timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
  checkDomainPreview: (domain) => request(`/check-preview/${encodeURIComponent(domain)}`, { timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
  // Ağ sertifikasının tarayıcı gibi hiyerarşisi (2026-10-12): canlı el sıkışma (sunucu tarafı süre sınırlı), kök güven
  // deposundan; salt okuma. 429 RATE_LIMITED / 502 HIERARCHY_UNREACHABLE / 409 MANUAL_CERT gövdeyle döner.
  // `route` (isteğe bağlı): SSL sekmesinin başarılı önizlemesinin yolu {tlsMode, via} — sunucu yalnız browser|default ve proxy|direct kabul eder.
  certHierarchy: (domain, route) => {
    const q = new URLSearchParams()
    if (route?.tlsMode) q.set('tls_mode', route.tlsMode)
    if (route?.via) q.set('via', route.via)
    const qs = q.toString()
    return request(`/certificates/${encodeURIComponent(domain)}/hierarchy${qs ? `?${qs}` : ''}`, { timeoutMs: LIVE_CHECK_TIMEOUT_MS, withStatus: true })
  },
  // Envanter formundaki "Test et": YAZILAN degerlerle canli el sikismasi, KAYIT YOK.
  // check-preview'dan farki portu/TLS modunu/proxy'yi envanterden degil GOVDEDEN almasi —
  // henuz kaydedilmemis bir kayitta formdaki 8443 ancak boyle test edilebiliyor.
  testCertificate: (body) => request('/certificates/test', { method: 'POST', body: JSON.stringify(body), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
  // Sertifika sağlık kontrol listesi: KALICI son kontrolden anında gelir (ağ beklemez).
  getCertificateHealth: (domain) => request(`/certificates/${encodeURIComponent(domain)}/health`),
  // "Şimdi kontrol et" — canlı el sıkışması koşar, sonucu kalıcılaştırır, listeyi tazeler.
  refreshCertificateHealth: (domain) =>
    request(`/certificates/${encodeURIComponent(domain)}/health/refresh`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
  // "Planlı yenilemeydi" onayı: sabitlenen parmak izi için kalıcı onay yazar, satır yeşile döner.
  confirmCertificateRenewal: (domain) =>
    request(`/certificates/${encodeURIComponent(domain)}/health/confirm-renewal`, { method: 'POST' }),
  // TLS yapılandırma notu (2026-10-10): not + nedenler + TLS profili (kalıcı veriden, ağ beklemez).
  getTlsGrade: (domain) => request(`/certificates/${encodeURIComponent(domain)}/tls-grade`),
  // TLS profilini ŞİMDİ yeniden tarar (protokol sürümleri, OCSP stapling) — uç başına ≤ 30 sn; sunucu süre sınırlı.
  // Paket K-A (2026-12-25): elle derin kuantum ölçümü — grup matrisi (+ istenirse yük dengeleyici düğümleri).
  // Sunucu en çok ~60 sn ölçer (grup 30 sn + düğüm 30 sn); istemci 90 sn bekler.
  measurePqDeep: (domain, { nodes = true } = {}) =>
    request(`/certificates/${encodeURIComponent(domain)}/pq-deep?nodes=${nodes ? 'true' : 'false'}`,
      { method: 'POST', withStatus: true, timeoutMs: 90000 }),
  rescanTlsProfile: (domain) =>
    request(`/certificates/${encodeURIComponent(domain)}/tls-grade/rescan`, { method: 'POST' }),
  // Son not düşüşleri + profil kapsaması (kullanıcının izleme kapsamında).
  getTlsGradeDrops: (days = 30) => request(`/tls-grade/drops?days=${encodeURIComponent(days)}`),

  // Manuel (dosyadan yüklenen) sertifikalar (2026-10-06): ağ üzerinden erişilemeyen sertifika dosyadan yüklenir, süresi
  // ağdakilerle AYNI kurallarla izlenir. Yükleme uçları çok parçalı (FormData: yalnız `extracted` — tarayıcıda ayıklanan
  // AÇIK sertifikalar — + ek alanlar) — Content-Type'ı tarayıcı belirler, X-Lang yine gider. Özel anahtar ve şifre gövdede
  // YOKTUR (2026-10-08). withStatus: 400 alan hataları / 409 kodları / 429 sınırı ayırt edilsin. Yükleme uçlarının son
  // argümanı `{ onProgress, signal }` (isteğe bağlı): gerçek yükleme yüzdesi (XMLHttpRequest) + "Vazgeç" ({@link manualUpload}).
  manualCerts: {
    /** Dosyayı çözümler — kayıt YAZMAZ (dakikada 30 sınırı). */
    analyze: (formData, opts) => manualUpload('/manual-certs/analyze', formData, opts),
    /** Tek kayıt: yükleme alanları + ref + domain (takip adı) + inventory (JSON) + note. */
    create: (formData, opts) => manualUpload('/manual-certs', formData, opts),
    /** Toplu (truststore): yükleme alanları + items [{ref, domain}] (en çok 20) + ortak inventory — hep ya da hiç. */
    createBatch: (formData, opts) => manualUpload('/manual-certs/batch', formData, opts),
    /** Yeni sürüm: yükleme alanları + ref + note + confirm (daha eski bitişli sürüm için). */
    renew: (inventoryId, formData, opts) =>
      manualUpload(`/manual-certs/${encodeURIComponent(inventoryId)}/versions`, formData, opts),
    list: () => request('/manual-certs', { withStatus: true }),
    get: (inventoryId) => request(`/manual-certs/${encodeURIComponent(inventoryId)}`, { withStatus: true }),
    /** Şimdi yeniden değerlendir — ağsız; yalnız toparlanma (yeni alarm açmaz). */
    evaluate: (inventoryId) => request(`/manual-certs/${encodeURIComponent(inventoryId)}/evaluate`, { method: 'POST' }),
    /** ESKİ (güncel olmayan) bir sürümü kalıcı siler (2026-10-07) — güncel sürümde 409 CURRENT_VERSION. */
    deleteVersion: (inventoryId, versionId) =>
      request(`/manual-certs/${encodeURIComponent(inventoryId)}/versions/${encodeURIComponent(versionId)}`, { method: 'DELETE', withStatus: true }),
    /**
     * Sürümün sertifika HİYERARŞİSİ (2026-10-07) — tarayıcı gibi kök → ara → yaprak düğümleri (kök ilk), çevrim-dışı;
     * düğüm başına tek açık sertifika PEM'i. 404: kapsam dışı / başka kaydın sürümü; 422 CHAIN_UNREADABLE.
     */
    versionChain: (inventoryId, versionId) =>
      request(`/manual-certs/${encodeURIComponent(inventoryId)}/versions/${encodeURIComponent(versionId)}/chain`, { withStatus: true }),
    /** Sürümün PUBLIC zinciri (PEM) — indirme bağlantısı; özel anahtar hiçbir zaman saklanmaz. */
    pemUrl: (inventoryId, versionId) =>
      `${BASE}/manual-certs/${encodeURIComponent(inventoryId)}/versions/${encodeURIComponent(versionId)}/pem`,
  },

  getStats: () => request('/stats'),
  // yönetici özeti (2026-09-12, #20); `fresh` (2026-11-13, İstatistikler Yenile): sunucu belleği en fazla 5 sn'de bir atlanır
  getExecutiveStats: (fresh = false) => request(fresh === true ? '/stats/executive?fresh=1' : '/stats/executive'),
  // İstatistikler (2026-11-13): zamanında yenileme oranı (3 / 6 / 12 ay) ve 90 günlük sağlık serisi (takım = tek takım)
  getRenewalTimeliness: () => request('/stats/renewal-timeliness'),
  getHealthSeries: (days = 90, team = null) =>
    request(`/stats/health-series?days=${encodeURIComponent(days)}${team != null && team !== '' ? `&team=${encodeURIComponent(team)}` : ''}`),
  getRecentChanges: (days = 7) => request(`/stats/changes?days=${days}`),   // "ne değişti" satırı (2026-09-12, #7)

  // `lean` (2026-11-13): yalnız takımların SY / UG alan listeleri (`mode: domains`); eski sunucu parametreyi yok sayar
  getTeamStats: (opts = {}) => request(opts?.lean ? '/stats/teams?view=domains' : '/stats/teams'),

  runScheduler: () => request('/scheduler/run', { method: 'POST' }),

  getSchedulerStatus: () => request('/scheduler/status'),

  getRenewalAdvice: () => request('/renewal-advice'),
  // Vade takvimi (2026-09-12): tek gövde + planlanan yenileme
  getForecast: () => request('/forecast'),
  forecastPlan: (domain, date, note) => request(`/forecast/${encodeURIComponent(domain)}/plan`, { method: 'POST', body: JSON.stringify({ date, note }) }),
  forecastUnplan: (domain) => request(`/forecast/${encodeURIComponent(domain)}/plan`, { method: 'DELETE' }),

  // Birleşik aktivite akışı (Kayıtlar → Aktivite) — sayfalı/filtreli/takım-izole. Boş filtreler düşürülür.
  getActivity: (params = {}) => {
    const qs = new URLSearchParams()
    Object.entries(params).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '') qs.append(k, v) })
    const s = qs.toString()
    return request(`/activity${s ? `?${s}` : ''}`)
  },
  getActivityDetail: (id) => request(`/activity/${id}`),
  // Aktivite AYRINTI SAYFASI (2026-11-05, act fe1): kontrol sonucu + önceki/sonraki + ±24 sa seri + alarm + değişiklik tek
  // uçtan. `withStatus`: 404/405 gövdeye `status` yazılır — "uç yok (eski sunucu)" ile "kayıt yok / yetki yok" ayrımını
  // çağıran temel uçla (`getActivityDetail`) yapar (detail/loadActivityDetail.js).
  getActivityFullDetail: (id) => request(`/activity/${encodeURIComponent(id)}/detail`, { withStatus: true }),
  getActivitySummary: (params = {}) => {
    const qs = new URLSearchParams()
    Object.entries(params).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '') qs.append(k, v) })
    const s = qs.toString()
    return request(`/activity/summary${s ? `?${s}` : ''}`)
  },
  // ── fe2 (2026-11-05, D + E + F) ──
  // İzleme zaman çizelgesi: { monitor: 'TYPE:id', from?, to? } (aralık sunucuda en çok 90 gün; varsayılan son 7 gün)
  getActivityTimeline: (params = {}) => request(`/activity/timeline?${activityQuery(params)}`, { withStatus: true }),
  // "Aynı anda ne oldu?" — satırın ± window sn içindeki hatalı kontroller + şüpheli neden / olgu kodları
  getActivityRelated: (id, windowS) => request(`/activity/${encodeURIComponent(id)}/related${windowS ? `?window=${encodeURIComponent(windowS)}` : ''}`, { withStatus: true }),
  // Tam dışa aktarım (liste süzgeçleriyle, TÜM sayfalar): `csv` sunucunun dosyası indirilir ({success, name, truncated});
  // `json` en çok 20 000 satır döner (ön yüz Excel'i kurar). Uzun sürebilir — dışa aktarım süresi (3 dk, 2026-11-15).
  exportActivity: (params = {}, format = 'csv') => (format === 'json'
    ? request(`/activity/export?${activityQuery({ ...params, format: 'json' })}`, { timeoutMs: EXPORT_FETCH_TIMEOUT_MS })
    : downloadActivityCsv(activityQuery({ ...params, format: 'csv' }))),

  getSilentAlertDomains: () => request('/alerts/silent-domains'),

  getMailFailureDomains: () => request('/notifications/failure-domains'),
  // Genel Bakış kartı zenginleştirmeleri (2026-09-19): alan adı → {health, alerts, uptime, change, renewal, shared, maintenance, contacts}
  getCardExtras: () => request('/certificates/card-extras'),

  getNetworkStatus: () => request('/system/network-status'),

  getNetworkOutageHistory: (limit = 50) => request(`/system/network-outage-history?limit=${limit}`),

  // ── Guide links (Sertifika Değişim Rehberi) ──────────────────────────────

  guideLinks: {
    list:   () => request('/guide-links'),
    create: (data) => request('/guide-links', { method: 'POST', body: JSON.stringify(data) }),
    update: (id, data) => request(`/guide-links/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    delete: (id) => request(`/guide-links/${id}`, { method: 'DELETE' }),
  },

  // ── Haftalık Raporlar ────────────────────────────────────────────────────

  /**
   * Nöbet Rutinleri (2026-11-26): takımın nöbet kontrol listesi — gün sayfası, işaretler, notlar, sorunlar, devir, şablon.
   * Sözleşme: sunucu `/api/oncall-routines`. Hepsi `withStatus` (409 / 404 kodları `errorInfoOf(res)` ile okunur). Okumalar
   * `opts.signal` alır (takım / gün değişince eski istek iptal). Bağlantı adresleri gövdelerde gider; kayıt günlüğüne yazılmaz.
   */
  /**
   * Hatırlatmalar (2026-12-11): takım / kişisel hatırlatmalar, listeler, alt görevler, görseller. Sözleşme: sunucu
   * `/api/reminders`. Hepsi `withStatus` (409 / 404 kodları `errorInfoOf(res)` ile). Okumalar `opts.signal` alır.
   */
  reminders: (() => {
    const base = '/reminders'
    const one = (id) => `${base}/${encodeURIComponent(id)}`
    const read = (path, opts = {}) => request(path, { withStatus: true, ...(opts.signal ? { signal: opts.signal } : {}) })
    const write = (path, method, body) => request(path, {
      method, withStatus: true, ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    })
    return {
      list: (opts) => read(base, opts),
      get: (id, opts) => read(one(id), opts),
      create: (body) => write(base, 'POST', body),
      update: (id, body) => write(one(id), 'PUT', body),
      remove: (id) => write(one(id), 'DELETE'),
      complete: (id, body = {}) => write(`${one(id)}/complete`, 'POST', body),
      reopen: (id, body = {}) => write(`${one(id)}/reopen`, 'POST', body),
      validity: (id, action) => write(`${one(id)}/validity`, 'POST', { action }),
      toggleSubtask: (id, sid, done) => write(`${one(id)}/subtasks/${encodeURIComponent(sid)}/toggle`, 'POST', { done: !!done }),
      teamMembers: (teamId, opts) => read(`${base}/team-members?team=${encodeURIComponent(teamId)}`, opts),
      createList: (body) => write(`${base}/lists`, 'POST', body),
      updateList: (id, body) => write(`${base}/lists/${encodeURIComponent(id)}`, 'PUT', body),
      deleteList: (id) => write(`${base}/lists/${encodeURIComponent(id)}`, 'DELETE'),
      // Görsel yükleme: `onProgress` verilirse XMLHttpRequest (gerçek yüzde), değilse fetch; `signal` iptal eder.
      uploadImage: async (id, file, { onProgress, signal } = {}) => {
        const form = new FormData()
        form.append('file', file)
        const useXhr = typeof onProgress === 'function' && typeof XMLHttpRequest !== 'undefined'
        const res = await request(`${one(id)}/images`, {
          method: 'POST', body: form, withStatus: true,
          ...(useXhr ? { transport: xhrTransport({ onProgress, signal }) } : signal ? { signal } : {}),
        })
        if (signal?.aborted && res && res.success !== true) return { success: false, status: 0, code: 'CANCELLED', cancelled: true }
        return res
      },
      deleteImage: (id, imageId) => write(`${one(id)}/images/${encodeURIComponent(imageId)}`, 'DELETE'),
      imageUrl: (imageId) => `${BASE}${base}/images/${encodeURIComponent(imageId)}`,
    }
  })(),

  /**
   * Yıl Özeti (2026-12-31): yılın kullanım / izleme / süreç / ürün özeti. Sözleşme: sunucu `/api/year-review`.
   * Hepsi `withStatus` (403 / 404 / 409 / 429 / 503 kodları `errorInfoOf(res)` ile). Okumalar `opts.signal` alır;
   * özet ve yeniden hesap uzun sürebilir (`REPORT_TIMEOUT_MS`).
   */
  yearReview: (() => {
    const base = '/year-review'
    const one = (year) => `${base}/${encodeURIComponent(year)}`
    const langQs = (lang) => (lang ? `lang=${encodeURIComponent(lang)}` : '')
    const sig = (opts) => (opts?.signal ? { signal: opts.signal } : {})
    return {
      years: (opts = {}) => request(`${base}/years`, { withStatus: true, ...sig(opts) }),
      get: (year, { fresh = false, lang } = {}, opts = {}) => {
        const qs = [fresh ? 'fresh=1' : '', langQs(lang)].filter(Boolean).join('&')
        return request(`${one(year)}${qs ? `?${qs}` : ''}`, { withStatus: true, timeoutMs: REPORT_TIMEOUT_MS, ...sig(opts) })
      },
      texts: (year, lang, opts = {}) => request(`${one(year)}/texts${lang ? `?${langQs(lang)}` : ''}`, { withStatus: true, ...sig(opts) }),
      saveTexts: (year, lang, body) => request(`${one(year)}/texts${lang ? `?${langQs(lang)}` : ''}`, {
        method: 'PUT', withStatus: true, body: JSON.stringify(body || {}),
      }),
      recompute: (year, lang) => request(`${one(year)}/recompute${lang ? `?${langQs(lang)}` : ''}`, {
        method: 'POST', withStatus: true, timeoutMs: REPORT_TIMEOUT_MS,
      }),
      testMail: (year, lang) => request(`${one(year)}/test-mail${lang ? `?${langQs(lang)}` : ''}`, {
        method: 'POST', withStatus: true, timeoutMs: REPORT_TIMEOUT_MS,
      }),
      downloadEml: (year, lang) => downloadYearReviewEml(year, lang),
    }
  })(),
  oncallRoutines: (() => {
    const base = '/oncall-routines'
    const team = (id) => `${base}/teams/${encodeURIComponent(id)}`
    const qs = (params) => {
      const q = new URLSearchParams()
      for (const [k, v] of Object.entries(params || {})) if (v != null && v !== '') q.set(k, String(v))
      const s = q.toString()
      return s ? `?${s}` : ''
    }
    const read = (path, opts = {}) => request(path, { withStatus: true, ...(opts.signal ? { signal: opts.signal } : {}) })
    const write = (path, method, body) => request(path, {
      method, withStatus: true, ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    })
    return {
      overview: (opts) => read(`${base}/overview`, opts),
      me: (opts) => read(`${base}/me`, opts),
      day: (teamId, date, opts) => read(`${team(teamId)}/day${qs({ date })}`, opts),
      week: (teamId, week, opts) => read(`${team(teamId)}/week${qs({ week })}`, opts),
      template: (teamId, opts) => read(`${team(teamId)}/template`, opts),
      saveTemplate: (teamId, body) => write(`${team(teamId)}/template`, 'PUT', body),
      templateVersions: (teamId, opts) => read(`${team(teamId)}/template/versions`, opts),
      templateVersion: (teamId, v, opts) => read(`${team(teamId)}/template/versions/${encodeURIComponent(v)}`, opts),
      sampleTemplate: (lang, opts) => read(`${base}/sample-template${qs({ lang })}`, opts),
      saveSettings: (teamId, body) => write(`${team(teamId)}/settings`, 'PUT', body),
      // Yumuşak silme (2026-12-02): takım yöneticisi / global admin. Silinmiş ise `changed: false`. Eski sunucu → 404 / 405.
      deleteRoutine: (teamId) => write(`${team(teamId)}/delete`, 'POST'),
      restoreRoutine: (teamId) => write(`${team(teamId)}/restore`, 'POST'),
      startFresh: (teamId) => write(`${team(teamId)}/start-fresh`, 'POST'),
      // Kalıcı silme (2026-12-12): yalnız silinmiş rutin; `confirm_name` = takımın adı. Eski sunucu → 404 / 405.
      purgeRoutine: (teamId, confirmName) => write(`${team(teamId)}/purge`, 'POST', { confirm_name: confirmName }),
      people: (teamId, opts) => read(`${team(teamId)}/people`, opts),
      signals: (teamId, { fresh = false, signal } = {}) => read(`${team(teamId)}/signals${fresh ? '?fresh=1' : ''}`, { signal }),
      setItemState: (teamId, body) => write(`${team(teamId)}/items/state`, 'POST', body),
      bulkItemState: (teamId, body) => write(`${team(teamId)}/items/bulk-state`, 'POST', body),
      // Paket A (2026-12-11): alt adım, dört göz onayı, kanıt görseli. Eski sunucu → 404 / 405.
      setItemStep: (teamId, body) => write(`${team(teamId)}/items/step`, 'POST', body),
      approveItem: (teamId, body) => write(`${team(teamId)}/items/approve`, 'POST', body),
      // N-B (2026-12-25): görevin bağlı izlemesinde "Şimdi kontrol et" + sonucu kanıt olarak ekler. İzlemenin kendi elle
      // kontrolü kadar sürebilir (k6 / sayfa) → canlı kontrol süresi. Eski sunucu → 404 / 405.
      checkItemMonitor: (teamId, body) => request(`${team(teamId)}/items/check`, {
        method: 'POST', withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS, body: JSON.stringify(body),
      }),
      uploadItemImage: (teamId, file, ref = {}) => {
        const form = new FormData()
        form.append('file', file)
        for (const k of ['date', 'task_id', 'period_kind', 'period_key']) if (ref[k] != null) form.append(k, String(ref[k]))
        return request(`${team(teamId)}/items/images`, { method: 'POST', body: form, withStatus: true })
      },
      deleteItemImage: (teamId, itemId, imageId, date) =>
        write(`${team(teamId)}/items/${encodeURIComponent(itemId)}/images/${encodeURIComponent(imageId)}${qs({ date })}`, 'DELETE'),
      itemImageUrl: (teamId, itemId, imageId) =>
        `${BASE}${team(teamId)}/items/${encodeURIComponent(itemId)}/images/${encodeURIComponent(imageId)}`,
      saveItemNote: (teamId, body) => write(`${team(teamId)}/items/note`, 'PUT', body),
      createProblem: (teamId, body) => write(`${team(teamId)}/problems`, 'POST', body),
      updateProblem: (id, body) => write(`${base}/problems/${encodeURIComponent(id)}`, 'PATCH', body),
      deleteProblem: (id) => write(`${base}/problems/${encodeURIComponent(id)}`, 'DELETE'),
      // Görsel yükleme: `onProgress` verilirse XMLHttpRequest (gerçek yüzde), değilse fetch; `signal` iptal eder.
      uploadProblemImage: async (id, file, { onProgress, signal } = {}) => {
        const form = new FormData()
        form.append('file', file)
        const useXhr = typeof onProgress === 'function' && typeof XMLHttpRequest !== 'undefined'
        const res = await request(`${base}/problems/${encodeURIComponent(id)}/images`, {
          method: 'POST', body: form, withStatus: true,
          ...(useXhr ? { transport: xhrTransport({ onProgress, signal }) } : signal ? { signal } : {}),
        })
        if (signal?.aborted && res && res.success !== true) return { success: false, status: 0, code: 'CANCELLED', cancelled: true }
        return res
      },
      deleteProblemImage: (id, imageId) => write(`${base}/problems/${encodeURIComponent(id)}/images/${encodeURIComponent(imageId)}`, 'DELETE'),
      problemImageUrl: (id, imageId) => `${BASE}${base}/problems/${encodeURIComponent(id)}/images/${encodeURIComponent(imageId)}`,
      linkIncident: (id, body) => write(`${base}/problems/${encodeURIComponent(id)}/incident`, 'PUT', body),
      /** Sorunu bir izlemeye / alarma bağlar (`{version, link: {kind, type, id} | null}`; paket B, 2026-12-11). */
      linkProblem: (id, body) => write(`${base}/problems/${encodeURIComponent(id)}/link`, 'PUT', body),
      /** Bağ seçicisi araması (`kind=monitor|alert`, `q`); yalnız okuyanın görebildiği kayıtlar. 20 sn sınırlı. */
      linkSearch: (teamId, { kind, q, scope } = {}, opts = {}) => request(`${team(teamId)}/link-search${qs({ kind, q, scope })}`, {
        withStatus: true, timeoutMs: 20_000, ...(opts.signal ? { signal: opts.signal } : {}),
      }),
      problems: (teamId, { status = 'open', page = 0, size = 25, signal } = {}) =>
        read(`${team(teamId)}/problems${qs({ status, page, size })}`, { signal }),
      events: (teamId, { date, before, limit = 100, signal } = {}) =>
        read(`${team(teamId)}/events${qs({ date, before, limit })}`, { signal }),
      completeDay: (teamId, date, body) => write(`${team(teamId)}/days/${encodeURIComponent(date)}/complete`, 'POST', body),
      reopenDay: (teamId, date, body) => write(`${team(teamId)}/days/${encodeURIComponent(date)}/reopen`, 'POST', body),
      saveDayNote: (teamId, date, body) => write(`${team(teamId)}/days/${encodeURIComponent(date)}/note`, 'PUT', body),
      saveHandoverNote: (teamId, periodKey, body) =>
        write(`${team(teamId)}/handovers/${encodeURIComponent(periodKey)}/note`, 'PUT', body),
      ackHandover: (teamId, periodKey) => write(`${team(teamId)}/handovers/${encodeURIComponent(periodKey)}/ack`, 'POST'),
      assign: (teamId, body) => write(`${team(teamId)}/assignments`, 'POST', body),
      clearAssignment: (teamId, scope, key) =>
        write(`${team(teamId)}/assignments/${encodeURIComponent(scope)}/${encodeURIComponent(key)}`, 'DELETE'),
      // N-C (2026-12-24): vardiya devir notu `{note, note_version}` ve göreve kişi atama `{date, task_id, period_kind, period_key,
      // user_id (opak; boş = kimse) | reset: true}`. Eski sunucu → 404 / 405.
      saveShiftNote: (teamId, date, shiftId, body) =>
        write(`${team(teamId)}/days/${encodeURIComponent(date)}/shifts/${encodeURIComponent(shiftId)}/note`, 'PUT', body),
      assignTask: (teamId, body) => write(`${team(teamId)}/items/assignee`, 'PUT', body),
      calendar: (teamId, { from, to, signal } = {}) => read(`${team(teamId)}/calendar${qs({ from, to })}`, { signal }),
      // "Sorunlar ve notlar" paneli (2026-12-10): seçili gün ya da en çok 7 günlük aralığın notları ve sorunları (salt okunur)
      notes: (teamId, { from, to, signal } = {}) => read(`${team(teamId)}/notes${qs({ from, to })}`, { signal }),
      stats: (teamId, { from, to, signal } = {}) => read(`${team(teamId)}/stats${qs({ from, to })}`, { signal }),
      // "Kişiye bildir" (2026-12-02): kaynak PROBLEM | ITEM_NOTE | DAY_NOTE, user_ids opak kimlik, ≤ 20. Eski sunucu → 404 / 405.
      share: (teamId, body) => write(`${team(teamId)}/shares`, 'POST', body),
      shareOptions: (teamId, { taskId, signal } = {}) => read(`${team(teamId)}/share-options${qs({ task_id: taskId })}`, { signal }),
      shareSearch: (teamId, q, { signal } = {}) => read(`${team(teamId)}/share-search${qs({ q })}`, { signal }),
      inbox: ({ status, signal } = {}) => read(`${base}/inbox${qs({ status })}`, { signal }),
      markSeen: (body) => write(`${base}/shares/seen`, 'POST', body),
      comments: (problemId, { signal } = {}) => read(`${base}/problems/${encodeURIComponent(problemId)}/comments`, { signal }),
      addComment: (problemId, body) => write(`${base}/problems/${encodeURIComponent(problemId)}/comments`, 'POST', body),
      deleteComment: (problemId, commentId) =>
        write(`${base}/problems/${encodeURIComponent(problemId)}/comments/${encodeURIComponent(commentId)}`, 'DELETE'),
      setProblemAssignee: (problemId, body) => write(`${base}/problems/${encodeURIComponent(problemId)}/assignee`, 'PUT', body),
      // Excel dışa aktarımının verisi (≤ 20 000 satır) — dışa aktarım uçlarının ortak süresi (EXPORT_FETCH_TIMEOUT_MS)
      exportRows: (teamId, { from, to, signal } = {}) => request(`${team(teamId)}/export${qs({ from, to })}`, {
        withStatus: true, timeoutMs: EXPORT_FETCH_TIMEOUT_MS, ...(signal ? { signal } : {}),
      }),
      // Paket D (2026-12-11): yönetim, aylık uyum raporu, denetim izi. Eski sunucu → 404 / 405 (UI "bu sürümde yok").
      manager: ({ fresh = false, signal } = {}) => read(`${base}/manager${fresh ? '?fresh=1' : ''}`, { signal }),
      taskEffectiveness: (teamId, { days, signal } = {}) => read(`${team(teamId)}/task-effectiveness${qs({ days })}`, { signal }),
      reportSettings: (teamId, opts) => read(`${team(teamId)}/report-settings`, opts),
      saveReportSettings: (teamId, body) => write(`${team(teamId)}/report-settings`, 'PUT', body),
      auditReports: (teamId, opts) => read(`${team(teamId)}/audit-reports`, opts),
      // Denetim izi PDF'i: ham fetch + Blob + ortak indirme (downloadBlob); istek + gövde tek son tarihle (REPORT_TIMEOUT_MS)
      downloadAuditTrail: (teamId, { from, to } = {}) =>
        downloadRoutineAuditPdf(`${team(teamId)}/audit-trail.pdf${qs({ from, to })}`),
      // "PDF doğrula": dosya (multipart) ya da özet (JSON). Dosya istemcide okunmaz, sunucu karşılaştırır.
      verifyAuditFile: (file) => {
        const form = new FormData()
        form.append('file', file)
        return request(`${base}/audit-reports/verify`, { method: 'POST', body: form, withStatus: true, timeoutMs: UPLOAD_TIMEOUT_MS })
      },
      verifyAuditDigest: (digest) => write(`${base}/audit-reports/verify`, 'POST', { digest }),
    }
  })(),
  incidents: {
    // fields=summary (2026-11-20, "Hızlı Giriş"): liste satırları dört uzun markdown metni olmadan gelir (markdown_omitted)
    // 2026-11-26 ("Bul ve Raporla"): gelişmiş süzgeçler + sort; `opts` = { timeoutMs, signal }
    list: (params = {}, opts) => request(`/incidents${incidentHistoryQuery({ ...params, format: undefined })}`, opts),
    /** Dışa aktarım (2026-11-26): JSON satırları (istemci Excel'i kurar) — liste süzgeçleriyle aynı, en çok 10 000 satır. */
    exportJson: (params = {}) => request(`/incidents/export${incidentHistoryQuery({ ...params, page: undefined, size: undefined, fields: undefined, format: 'json' })}`,
      { timeoutMs: EXPORT_FETCH_TIMEOUT_MS, withStatus: true }),
    /** Dışa aktarım CSV — sunucunun dosyası indirilir ({ success, name, truncated, textTruncated }). */
    exportCsv: (params = {}) => downloadIncidentsCsv(
      incidentHistoryQuery({ ...params, page: undefined, size: undefined, fields: undefined, format: 'csv' }),
      EXPORT_FETCH_TIMEOUT_MS, '/incidents/export', 'olay-gecmisi'),
    /** Süzgeçte seçilebilecek takımlar (2026-11-26) — okuma kapsamı; satırda `can_manage_options`. Eski sunucu → 400 / 404. */
    teams: () => request('/incidents/teams', { withStatus: true, timeoutMs: 20_000 }),
    /** Seçenek kullanımı (2026-11-26): takımın kayıtlarında bir türün değerleri ve kaç kayıtta geçtikleri. */
    optionUsage: (type, teamId, opts) => request(
      `/incidents/options/usage?type=${encodeURIComponent(type)}&team_id=${encodeURIComponent(teamId)}`,
      { withStatus: true, ...(opts || {}) }),
    /** Seçenek yeniden adlandır / birleştir (2026-11-26): body { type, team_id, from: [..], to }. */
    renameOptions: (body) => request('/incidents/options', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    /**
     * Tek kayıt. `opts` (2026-11-20, "Sağlam Kayıt"): `{ timeoutMs, signal }` — ayrıntı / düzenleme penceresi kaydı açılınca
     * taze hâlini sınırlı süre ve iptal edilebilir okur. HTTP durumu `errorInfoOf(res).status` ile okunur (404 = silinmiş).
     */
    get: (id, opts) => request(`/incidents/${id}`, opts),
    /** Bir alarmdan açılmış (takım kapsamında görünen) olay kayıtları — yalnız alarm DETAYI çağırır. */
    byAlert: (alertId) => request(`/incidents/by-alert/${encodeURIComponent(alertId)}`),
    options: (type) => request(`/incidents/options?type=${encodeURIComponent(type)}`),
    addOption: (type, value) =>
      request('/incidents/options', { method: 'POST', body: JSON.stringify({ type, value }) }),
    deleteOption: (type, value) =>
      request(`/incidents/options?type=${encodeURIComponent(type)}&value=${encodeURIComponent(value)}`, { method: 'DELETE' }),
    /**
     * Eğilimler. Eski çağrı `trends(since, until)` aynen; 2026-11-26 ("Bul ve Raporla"): ilk bağımsız değişken nesneyse liste
     * süzgeçleri (`incidentHistoryQuery`) gider — süzgeçsiz sayılar bugünküyle aynı. `opts` = { timeoutMs, signal, view }.
     * `view: 'daily'` (nesnede ya da iki tarihli çağrının `opts`'unda — inceleme 2026-11-26): yalnız günlük seri; eski sunucu
     * yok sayar (tam yanıt).
     */
    trends: (since, until, opts) => {
      if (since && typeof since === 'object') {
        const p = { ...since, page: undefined, size: undefined, fields: undefined, format: undefined, sort: undefined }
        return request(`/incidents/trends${incidentHistoryQuery(p)}`, until && typeof until === 'object' ? until : undefined)
      }
      const q = new URLSearchParams()
      if (since) q.set('since', since)
      if (until) q.set('until', until)
      const { view, ...reqOpts } = opts || {}
      if (view) q.set('view', view)
      const qs = q.toString()
      return request(`/incidents/trends${qs ? '?' + qs : ''}`, opts ? reqOpts : undefined)
    },
    create: (payload) => request('/incidents', { method: 'POST', body: JSON.stringify(payload) }),
    update: (id, payload) => request(`/incidents/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
    previewNotification: (payload) => request('/incidents/preview-notification', { method: 'POST', body: JSON.stringify(payload) }),
    remove: (id) => request(`/incidents/${id}`, { method: 'DELETE' }),
    transfer: (ids, teamId, teamName) => request('/incidents/transfer', {
      method: 'POST', body: JSON.stringify({ ids, team_id: teamId, team_name: teamName }),
    }),
    uploadImage: (id, file, caption) => {
      const form = new FormData()
      form.append('file', file)
      if (caption) form.append('caption', caption)
      // id yoksa (create modu) taslak yükleme; kaydedince backend markdown'daki görseli olaya bağlar
      const path = id ? `/incidents/${id}/images` : '/incidents/images'
      return request(path, { method: 'POST', body: form })
    },
    // Postmortem şablonu + aksiyon takibi (2026-10-11): rapor + aksiyonlar + otomatik zaman çizelgesi tek okumada
    postmortem: (id) => request(`/incidents/${id}/postmortem`),
    savePostmortem: (id, body) => request(`/incidents/${id}/postmortem`, { method: 'PUT', body: JSON.stringify(body) }),
    addAction: (id, body) => request(`/incidents/${id}/actions`, { method: 'POST', body: JSON.stringify(body) }),
    updateAction: (actionId, body) => request(`/incidents/actions/${actionId}`, { method: 'PUT', body: JSON.stringify(body) }),
    deleteAction: (actionId) => request(`/incidents/actions/${actionId}`, { method: 'DELETE' }),
    /** Olaylar arası aksiyon listesi: status open|done|all, mine, overdue, q, page, size. */
    actions: (params = {}) => {
      const q = new URLSearchParams()
      for (const k of ['status', 'q', 'page', 'size']) if (params[k] != null && params[k] !== '') q.set(k, params[k])
      if (params.mine) q.set('mine', 'true')
      if (params.overdue) q.set('overdue', 'true')
      const qs = q.toString()
      return request(`/incidents/actions${qs ? '?' + qs : ''}`)
    },
    /**
     * Açık aksiyon serisi (2026-12-24): `months` 3|6|12, `team` takım id | 'none' | 'all', `days_over` 30|50|90,
     * `fresh` → sunucu belleği en çok 5 sn. `withStatus`: eski sunucu (404 / 405) ve yetki (403) ayırt edilir.
     * `opts` = { timeoutMs, signal } — geç gelen yanıt çağıranın sıra korumasıyla düşürülür.
     */
    actionsOpenSeries: ({ months, team, days_over: daysOver, fresh } = {}, opts = {}) => {
      const q = new URLSearchParams()
      if (months != null && months !== '') q.set('months', String(months))
      if (team != null && team !== '') q.set('team', String(team))
      if (daysOver != null && daysOver !== '') q.set('days_over', String(daysOver))
      if (fresh) q.set('fresh', '1')
      const qs = q.toString()
      return request(`/incidents/actions/open-series${qs ? '?' + qs : ''}`, { withStatus: true, timeoutMs: 30000, ...opts })
    },
  },

  weeklyReports: {
    list: (params = {}) => {
      const q = new URLSearchParams()
      if (params.teamId) q.set('teamId', params.teamId)
      if (params.year) q.set('year', params.year)
      const qs = q.toString()
      return request(`/weekly-reports${qs ? '?' + qs : ''}`)
    },
    get: (id) => request(`/weekly-reports/${id}`),
    kpis: (id) => request(`/weekly-reports/${id}/kpis`),
    monitoringStats: (id) => request(`/weekly-reports/${id}/monitoring-stats`),
    years: (teamId) => request(`/weekly-reports/years${teamId ? '?teamId=' + teamId : ''}`),
    deadline: () => request('/weekly-reports/deadline'),   // son giriş günü/saati — canlı ayar (2026-09-12)
    completion: (year) => request(`/weekly-reports/completion${year ? '?year=' + year : ''}`),   // takım × hafta panosu (2026-09-12, #21)
    thisWeek: () => request('/weekly-reports/this-week'),                    // "bu hafta" şeridi (2026-09-13)
    suggestions: (id) => request(`/weekly-reports/${id}/suggestions`),       // sistemden öneriler (2026-09-13)
    previous: (id) => request(`/weekly-reports/${id}/previous`),             // önceki hafta (Δ + not paneli) (2026-09-13)
    mails: (id) => request(`/weekly-reports/${id}/mails`),
    comments: (id) => request(`/weekly-reports/${id}/comments`),             // yorum dizisi (2026-09-13, ikinci tur)
    addComment: (id, text) => request(`/weekly-reports/${id}/comments`, {
      method: 'POST', body: JSON.stringify({ text }),
    }),
    remindersStatus: () => request('/weekly-reports/reminders/status'),      // hatırlatma görünürlüğü (admin/AUDIT)
    accessTeams: () => request('/weekly-reports/access/teams'),              // modül görünürlüğü: takım listesi (2026-09-16)
    setAccess: (teamId, enabled) => request(`/weekly-reports/access/teams/${teamId}`, {
      method: 'PUT', body: JSON.stringify({ enabled }),
    }),
    create: (payload) => request('/weekly-reports', {
      method: 'POST', body: JSON.stringify(payload),
    }),
    // withStatus (inceleme 2026-11-26, L11): 403 (düzenleme süresi doldu) otomatik kaydı durdursun — gövde şekli aynı
    save: (id, contentJson, version) => request(`/weekly-reports/${id}`, {
      method: 'PUT', body: JSON.stringify({ content_json: contentJson, version }), withStatus: true,
    }),
    lock: (id, force = false) => request(`/weekly-reports/${id}/lock${force ? '?force=true' : ''}`, { method: 'POST' }),
    unlock: (id) => request(`/weekly-reports/${id}/unlock`, { method: 'POST' }),
    remove: (id) => request(`/weekly-reports/${id}`, { method: 'DELETE' }),
    submit: (id) => request(`/weekly-reports/${id}/submit`, { method: 'POST' }),
    triggerReminder: () => request('/weekly-reports/reminders/trigger', { method: 'POST', timeoutMs: LONG_JOB_TIMEOUT_MS }),
    reopen: (id) => request(`/weekly-reports/${id}/reopen`, { method: 'POST' }),
    // Onaydan geri çek (2026-11-26, P3): PENDING_APPROVAL → DRAFT; kaybeden 409 WEEKLY_REPORT_STATE_CHANGED. Eski pod 404/405.
    // `version` (inceleme O1 / D1): raporun açıldığı sürüm — bu arada değiştiyse 409; tam sayı değilse gönderilmez (eski davranış).
    withdraw: (id, version) => request(`/weekly-reports/${id}/withdraw`, { method: 'POST', withStatus: true, ...versionBody(version) }),
    // Alıcı önizlemesi (P12): hiçbir şey yazmaz. Eski pod 404/405 → "bu sürümde yok".
    recipients: (id, { signal } = {}) => request(`/weekly-reports/${id}/recipients`, { timeoutMs: 20000, signal, withStatus: true }),
    // Sistemden ekle (P15): raporun takımı + ISO haftası; kind = incidents | outages | maintenance | renewals
    facts: (id, kind, { signal } = {}) => request(`/weekly-reports/${id}/facts?kind=${encodeURIComponent(kind)}`, { timeoutMs: 30000, signal, withStatus: true }),
    resend: (id) => request(`/weekly-reports/${id}/resend`, { method: 'POST' }),
    // Onay / iade gövdesinde isteğe bağlı `version` (inceleme O1): rapor PO açtıktan sonra değiştiyse 409
    // WEEKLY_REPORT_STATE_CHANGED (karar verilmez, posta gitmez). Eski pod alanı yok sayar.
    approve: (id, version) => request(`/weekly-reports/${id}/approve`, { method: 'POST', ...versionBody(version) }),
    reject: (id, note, version) => request(`/weekly-reports/${id}/reject`, {
      method: 'POST', body: JSON.stringify(Number.isInteger(version) && version >= 0 ? { note, version } : { note }),
    }),
    preview: (id) => request(`/weekly-reports/${id}/preview`),
    transfer: (ids, targetTeamId) => request('/weekly-reports/transfer', {
      method: 'POST', body: JSON.stringify({ ids, target_team_id: targetTeamId }),
    }),
    uploadImage: (id, file, caption) => {
      const form = new FormData()
      form.append('file', file)
      if (caption) form.append('caption', caption)
      return request(`/weekly-reports/${id}/images`, { method: 'POST', body: form })
    },
    deleteImage: (imageId) => request(`/weekly-reports/images/${imageId}`, { method: 'DELETE' }),
  },

  // ── Admin ────────────────────────────────────────────────────────────────

  /**
   * Takim Bildirim Gruplari (/api/notification-groups).
   *
   * admin blogunun DISINDA: uc admin-only degil -- takimin her uyesi kendi takiminin
   * alici listesini yonetir (K2). api.admin altina konsaydi cagri yerlerinde yanlis
   * bir yetki cagrisimi yaratirdi.
   */
  notificationGroups: {
    /** teamId verilirse yalniz o takim; includeInactive silinmisleri de getirir (rozet icin). */
    list: (teamId, includeInactive = false) => {
      const qs = new URLSearchParams()
      if (teamId != null && teamId !== '') qs.set('teamId', String(teamId))
      if (includeInactive) qs.set('includeInactive', 'true')
      const q = qs.toString()
      return request(`/notification-groups${q ? `?${q}` : ''}`)
    },
    create: (body) => request('/notification-groups', { method: 'POST', body: JSON.stringify(body) }),
    update: (id, body) => request(`/notification-groups/${id}`, { method: 'PUT', body: JSON.stringify(body) }),
    remove: (id) => request(`/notification-groups/${id}`, { method: 'DELETE' }),
    makeDefault: (id) => request(`/notification-groups/${id}/make-default`, { method: 'POST' }),
    /** Grup nerede kullaniliyor — silme onayindan ONCE gosterilen ozet. */
    usage: (id) => request(`/notification-groups/${id}/usage`),
    /** TUM gruplarin referans sayisi (grup id -> adet) — kullanilmayan grup tespiti (2026-11-12). */
    usageCounts: () => request('/notification-groups/usage-counts'),
    /** Degisiklik gecmisi (kim/ne zaman/ne degisti) — SILINMIS gruplar dahil. Kaynak audit_log;
     *  denetim uclarindan ayri, cunku bu ekran notification.groups yetkisiyle acilir. */
    history: (groupId, { page = 0, size = 25 } = {}) => {   // sayfalı (2026-09-20)
      const qs = new URLSearchParams({ page: String(page), size: String(size) })
      if (groupId != null) qs.set('groupId', String(groupId))
      return request(`/notification-groups/history?${qs.toString()}`)
    },
    /** Tum referanslari baska gruba tasi; targetGroupId null => takim varsayilani. */
    reassign: (id, targetGroupId) => request(`/notification-groups/${id}/reassign`, {
      method: 'POST', body: JSON.stringify({ target_group_id: targetGroupId ?? null }),
    }),
    /** Toplu işlem (2026-11-13): { action: delete | set_team | make_default, ids, team_id? } → satır satır sonuç. */
    bulk: (body) => request('/notification-groups/bulk', { method: 'POST', body: JSON.stringify(body) }),
    /** Test postası (Y2, 2026-12-03): adres başına sonuç sınıfı (accepted / queued / rejected / inactive / disabled / invalid). */
    testMail: (id) => request(`/notification-groups/${id}/test-mail`, { method: 'POST', withStatus: true }),
    /** Son test damgaları: `{ team }` → takımın grupları + takım adresi, `{ ids }` → yalnız o gruplar (≤ 500). */
    testStamps: ({ team = null, ids = null } = {}) => {
      const qs = new URLSearchParams()
      if (team != null && team !== '') qs.set('team', String(team))
      if (Array.isArray(ids) && ids.length) qs.set('ids', ids.slice(0, 500).join(','))
      return request(`/notification-groups/test-stamps?${qs.toString()}`, { withStatus: true })
    },
  },

  /**
   * 7/24 İzleme Ekibi (NOC) — kimliği doğrulanmış HERKES (2026-09-27; `.migration/noc/CONTRACT.md`).
   * Kapsam görüş kapsamıyla sınırlı (viewTeamIds); yazma uçları izlemeyi düzenleyebilene / takım yöneticisine açık.
   * Yanıtlar snake_case, istek gövdeleri camelCase.
   */
  noc: {
    /** İzleme formu seçicisi — sunucu `{ groups: [{ id, name, is_default, active }], disabled_types }` döner
     *  (sözleşmedeki düz dizi DEĞİL; NocController.groupOptions). E-posta YOK. */
    groupOptions: () => request('/noc/groups/options'),
    /** { summary: { total, covered, not_covered, paused, by_type, active_groups, disabled_types }, items: [...] } */
    coverage: ({ teamId, type, summary, byTeam } = {}) => {
      const qs = new URLSearchParams()
      if (teamId != null && teamId !== '') qs.set('team_id', String(teamId))
      if (type) qs.set('type', String(type))
      if (summary) qs.set('summary', '1')   // yalnız sayılar (Genel Bakış şeridi) — items gelmez
      if (byTeam) qs.set('by_team', '1')    // özete takım başına {total, covered, paused} (Takımlar → kapsam panosu, 2026-11-13)
      const q = qs.toString()
      return request(`/noc/coverage${q ? `?${q}` : ''}`)
    },
    /** Tek izlemenin 7/24 bildirimi — güncel satırı döner. groupIds verilmezse gövdeye yazılmaz (sunucu korur). */
    setMonitor: (type, id, { enabled, groupIds } = {}) => request(`/noc/monitors/${encodeURIComponent(type)}/${encodeURIComponent(id)}`, {
      method: 'PUT', body: JSON.stringify({ enabled: !!enabled, ...(groupIds !== undefined ? { groupIds } : {}) }),
    }),
    /** Toplu: items = [{ type, id }] → { updated, skipped: [{ type, id, reason }] } */
    bulk: (items, enabled) => request('/noc/monitors/bulk', {
      method: 'POST', body: JSON.stringify({ items: (items || []).map(({ type, id }) => ({ type, id })), enabled: !!enabled }),
    }),
    /** Takım arama listesi (sıralı): [{ user_id, display_name, title, has_phone }] — telefon UI'ye DÖNMEZ. */
    getCallList: (teamId) => request(`/noc/teams/${encodeURIComponent(teamId)}/call-list`, { withStatus: true }),
    saveCallList: (teamId, userIds) => request(`/noc/teams/${encodeURIComponent(teamId)}/call-list`, {
      method: 'PUT', body: JSON.stringify({ userIds: userIds || [] }), withStatus: true,
    }),
    /** Arama listesi seçicisi: takım üyeleri [{ user_id, display_name, title, has_phone }]. */
    teamMembers: (teamId) => request(`/noc/teams/${encodeURIComponent(teamId)}/members`),
    /**
     * 7/24 KONSOLU (2026-10-04) — yalnız TÜM alarmları görebilene (7/24 operatörü / global görücü; diğerleri 403).
     * params: { window: 1h|24h|7d, team_id, level, type, noc: sent|not_sent, called: yes|no, state: open|resolved, q,
     * page (0 tabanlı), size, fresh } → { kpis, facets, items, total, page, size, window, generated_at, truncated, can_write }.
     */
    console: (params = {}) => {
      const qs = new URLSearchParams()
      Object.entries(params).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '' && v !== false) qs.append(k, String(v)) })
      const s = qs.toString()
      return request(`/noc/console${s ? `?${s}` : ''}`)
    },
    /** "Ara" kartı: alarmın sahibi takımının arama listesi TELEFONLA + müdür + eskalasyon + talimat (yalnız arama kaydı girebilene). */
    callSheet: (alertId) => request(`/noc/console/alerts/${encodeURIComponent(alertId)}/call-sheet`),
  },

  /**
   * 7/24 ARAMA KAYDI (2026-09-27; CONTRACT.md "Arama kaydı") — uyarının üzerinden "kim, ne zaman arandı, sonuç, not".
   * Okuma: uyarıyı görebilen herkes. Yazma/seçici: `noc_calls.write` (global yönetici her zaman; kapsamlı müdür hayır).
   * Silme: kaydı giren 15 dk içinde ya da global yönetici. Yanıtlar snake_case, gövde camelCase; telefon HİÇ dönmez.
   */
  nocCalls: {
    /** [{ id, contacted_user_id, contacted_name, contacted_at, channel, outcome, note, created_by_name, created_at, can_delete, delete_until }] — en yeni önce */
    list: (alertId) => request(`/alerts/${encodeURIComponent(alertId)}/noc-calls`),
    /** body: { contactedUserId?, contactedName?, contactedAt?, channel?, outcome, note? } → oluşan satır */
    create: (alertId, body) => request(`/alerts/${encodeURIComponent(alertId)}/noc-calls`, {
      method: 'POST', body: JSON.stringify(body || {}),
    }),
    remove: (alertId, id) => request(`/alerts/${encodeURIComponent(alertId)}/noc-calls/${encodeURIComponent(id)}`, { method: 'DELETE' }),
    /** Arama seçicisi: [{ user_id, display_name, title, has_phone, source: CALL_LIST|MANAGER|MEMBER, is_manager }] */
    contacts: (alertId) => request(`/alerts/${encodeURIComponent(alertId)}/noc-contacts`),
  },

  admin: {
    // Nöbet Rutinleri yönetimi (2026-11-26): modül görünürlüğü + bildirim anahtarları (yalnız global yönetici yazar) ve
    // takımların rutin durumu. Ayarlar → Platform → Nöbet rutinleri.
    oncallRoutines: {
      settings: () => request('/admin/oncall-routines/settings', { withStatus: true }),
      saveSettings: (body) => request('/admin/oncall-routines/settings', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
      overview: () => request('/admin/oncall-routines/overview', { withStatus: true }),
      /** Silinen rutinler (2026-12-02): satırda `can_restore`. Eski sunucu → 404 / 405 ("bu sürümde yok"). */
      deleted: () => request('/admin/oncall-routines/deleted', { withStatus: true }),
    },
    // 7/24 İzleme Ekibi (NOC) yönetimi — YALNIZ global yönetici yazar; kapsamlı müdür okur (e-postalar 403/maskeli).
    noc: {
      getConfig:   () => request('/admin/noc/config'),
      saveConfig:  (body) => request('/admin/noc/config', { method: 'PUT', body: JSON.stringify(body) }),
      listGroups:  () => request('/admin/noc/groups'),
      createGroup: (body) => request('/admin/noc/groups', { method: 'POST', body: JSON.stringify(body) }),
      updateGroup: (id, body) => request(`/admin/noc/groups/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(body) }),
      /** → { affected_monitors }: bu grubu seçen izlemeler varsayılan gruplara düşer. */
      deleteGroup: (id) => request(`/admin/noc/groups/${encodeURIComponent(id)}`, { method: 'DELETE' }),
      /** → { sent, failed: [...] } */
      testGroup:   (id) => request(`/admin/noc/groups/${encodeURIComponent(id)}/test`, { method: 'POST', timeoutMs: REPORT_TIMEOUT_MS }),
      /** 7/24 izleme ekibi takımları (2026-10-04) → { team_ids, teams, operator_count, updated_at, updated_by_name, max_teams } */
      getOperatorTeams: () => request('/admin/noc/operator-teams'),
      /** Kaydetmeden önizleme → { teams: [{id, name, active, member_count}], user_count, users: [...], truncated } */
      previewOperatorTeams: (ids) => request(`/admin/noc/operator-teams/preview?teamIds=${encodeURIComponent((ids || []).join(','))}`),
      /** Seçimi baştan yazar (yalnız global yönetici) → güncel ayar görüntüsü */
      saveOperatorTeams: (ids) => request('/admin/noc/operator-teams', { method: 'PUT', body: JSON.stringify({ teamIds: ids || [] }) }),
    },
    // Kişi-webhook (push) bildirim kanalı — yalnız admin
    userPush: {
      getSettings:  () => request('/admin/user-push/settings'),
      saveSettings: (data) => request('/admin/user-push/settings', { method: 'POST', body: JSON.stringify(data) }),
      saveScopes:   (rows) => request('/admin/user-push/scopes', { method: 'POST', body: JSON.stringify(rows) }),
      sendTest:     (data) => request('/admin/user-push/test', { method: 'POST', body: JSON.stringify(data) }),
      getDeliveries: (params) => request(`/admin/user-push/deliveries?${new URLSearchParams(params)}`),
      getStats:     () => request('/admin/user-push/stats'),
      explain:      (teamId, level) => request(`/admin/user-push/explain?teamId=${encodeURIComponent(teamId)}&level=${encodeURIComponent(level || 'HIGH')}`),
      exportUrl:    (params) => `/api/admin/user-push/deliveries/export?${new URLSearchParams(params)}`,
    },
    // Inventory
    // scope 'mine' (varsayılan) | 'all' (org geneli görünürlük, 2026-09-26): yanıt `scope` + `visible_to_all` taşır.
    // 2026-10-07: silme KALICI — çöp kutusu yok, `showDeleted` parametresi kalktı.
    getInventory: (scope = 'mine') =>
      request(`/admin/inventory${scope === 'all' ? '?scope=all' : ''}`),
    // Envanter zenginleştirme (2026-09-12): hijyen bandı + CSV içe aktarma (dry_run varsayılan true)
    getInventoryHygiene: () => request('/admin/inventory/hygiene'),
    // Kayıt alanı (registrar) kapsaması (2026-12-03, S1 madde 3): envanterin kayıtlı alanları + alan adı izlemesi var mı.
    // withStatus: eski sürüm (404/405) ile yetkisizliği (403) ayırmak için.
    getRegistrableCoverage: (fresh = false) =>
      request(`/inventory/registrable-coverage${fresh ? '?fresh=true' : ''}`, { withStatus: true }),
    importInventory: (rows, dryRun = true) =>
      request('/admin/inventory/import', { method: 'POST', body: JSON.stringify({ rows, dry_run: dryRun }), timeoutMs: LONG_JOB_TIMEOUT_MS }),
    getInventoryByDomain: (domain) => request(`/admin/inventory/by-domain?domain=${encodeURIComponent(domain)}`),
    // Platform kataloğu (2026-09-22): aktifler her oturuma (form seçicisi); all=true + yazma Ayarlar yetkisi
    listPlatforms: (all = false) => request('/admin/platforms' + (all ? '?all=true' : '')),
    createPlatform: (body) => request('/admin/platforms', { method: 'POST', body: JSON.stringify(body) }),
    updatePlatform: (id, body) => request('/admin/platforms/' + id, { method: 'PUT', body: JSON.stringify(body) }),
    deletePlatform: (id) => request('/admin/platforms/' + id, { method: 'DELETE' }),
    // withStatus (2026-09-28): hata gövdesi HTTP durumunu taşır — form 409'u satır içi gösterir (DOMAIN_EXISTS ayrıca `code` ile)
    addInventory: (item) => request('/admin/inventory', { method: 'POST', body: JSON.stringify(item), withStatus: true }),
    updateInventory: (id, item) => request(`/admin/inventory/${id}`, { method: 'PUT', body: JSON.stringify(item), withStatus: true }),
    // KALICI silme (2026-10-07): kayıt + kontrol geçmişi + notlar + sürümler + türev Port/DNS izlemeleri gider; çöp kutusu,
    // geri yükleme ve "kalıcı sil" uçları kaldırıldı.
    deleteInventory: (id) => request(`/admin/inventory/${id}`, { method: 'DELETE' }),
    /** extra: yalniz set-contacts icin — GONDERILEN alanlar yazilir, otekilere dokunulmaz. */
    bulkInventory: (ids, action, extra) => request('/admin/inventory/bulk', {
      method: 'POST', body: JSON.stringify({ ids, action, ...(extra ?? {}) }), timeoutMs: REPORT_TIMEOUT_MS,
    }),
    runDiagnostics: (domain, port = 443) => request('/admin/diagnostics', {
      method: 'POST', body: JSON.stringify({ domain, port }),
    }),
    runOpensslDiagnostics: (domain, port = 443) => request('/admin/diagnostics/openssl', {
      method: 'POST', body: JSON.stringify({ domain, port }),
    }),
    runNetworkDiagnostics: (domain, port = 443) => request('/admin/diagnostics/network', {
      method: 'POST', body: JSON.stringify({ domain, port }),
    }),
    runHstsDiagnostics: (domain, port = 443) => request('/admin/diagnostics/hsts', {
      method: 'POST', body: JSON.stringify({ domain, port }),
    }),
    // Alan adı (registrar) süre bitişi tanılaması — adım adım RDAP/WHOIS trace.
    runDomainExpiryDiagnostics: (domain) => request('/admin/diagnostics/domain-expiry', {
      method: 'POST', body: JSON.stringify({ domain }),
    }),
    // Proxy'nin sunduğu CA zincirini yakala → yapıştırılmaya hazır PEM (varsayılan host: data.iana.org).
    captureProxyCaChain: (host) => request('/admin/diagnostics/proxy-ca-chain', {
      method: 'POST', body: JSON.stringify(host ? { host } : {}),
    }),
    diagHistory: (domain) => request(`/admin/diagnostics/history?domain=${encodeURIComponent(domain)}`),
    diagHistoryDetail: (id) => request(`/admin/diagnostics/history/${id}`),
    clientIpDebug: () => request('/admin/client-ip-debug'),

    // Genel Ayarlar — küratörlü runtime config (admin-only Settings page)
    getGeneralSettings: () => request('/admin/general/settings'),
    saveGeneralSettings: (dto) => request('/admin/general/settings', { method: 'PUT', body: JSON.stringify(dto) }),
    // Teknik hata raporu modülü (2026-10-17, S6): gören takımlar + kanalların onay akışı özeti
    techErrorSettings: () => request('/admin/tech-error-reports/settings', { withStatus: true }),
    saveTechErrorSettings: (body) => request('/admin/tech-error-reports/settings', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    // Grafana panosu (2026-10-18): ayarlar + aktarıcı durumu, yalnız değişen alanların kaydı, ön izleme ve JSON indirme
    grafanaSettings: () => request('/admin/grafana/settings', { withStatus: true }),
    saveGrafanaSettings: (body) => request('/admin/grafana/settings', { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    // k6 motoru (2026-10-29, k6 0.49 → 2.3 geçişi): etkin / yedek / aday ikili, ayarlar, geçiş / geri dönüş, uyumluluk taraması
    // — YALNIZ global yönetici (sunucu her uçta 403). Hata gövdesi `withStatus` ile HTTP durumunu da taşır.
    k6Engine: () => request('/admin/k6-engine', { withStatus: true }),
    k6EngineReprobe: () => request('/admin/k6-engine/reprobe', { method: 'POST', body: '{}', withStatus: true }),
    saveK6EngineSettings: (body) => request('/admin/k6-engine/settings', { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true }),
    k6EngineSwitch: () => request('/admin/k6-engine/switch', { method: 'POST', body: JSON.stringify({ confirm: true }), withStatus: true }),
    k6EngineRollback: () => request('/admin/k6-engine/rollback', { method: 'POST', body: JSON.stringify({ confirm: true }), withStatus: true }),
    k6ScanStart: (body) => request('/admin/k6-engine/scans', { method: 'POST', body: JSON.stringify(body || {}), withStatus: true }),
    k6Scans: () => request('/admin/k6-engine/scans', { withStatus: true }),
    k6Scan: (id) => request(`/admin/k6-engine/scans/${encodeURIComponent(id)}`, { withStatus: true }),
    k6ScanCancel: (id) => request(`/admin/k6-engine/scans/${encodeURIComponent(id)}/cancel`, { method: 'POST', body: '{}', withStatus: true }),
    grafanaPreview: (body, { signal } = {}) => request('/admin/grafana/dashboard/preview',
      { method: 'POST', body: JSON.stringify(body || {}), withStatus: true, ...(signal ? { signal } : {}) }),
    /** Kayıtlı ayarlarla pano JSON'u (Blob + sunucunun dosya adı). HTTP hatası JSON gövdesinin `error` / `code`'unu taşır. */
    downloadGrafanaDashboard: async () => {
      // Süre sınırı (2026-11-15): istek VE gövde tek son tarihle (okuma varsayılanı); süre dolması "zaman aşımı" yükü
      let res
      try {
        res = await timedFetch(`${BASE}/admin/grafana/dashboard`, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, DEFAULT_READ_TIMEOUT_MS)
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, status: 0, error: null, code: 'NETWORK_ERROR' }
      }
      try {
        if (res.status === 401) {
          // Oturum bitti / pasif / bakım: ortak oturum yolu (request() 401 dalı → /?session=expired, pasif ya da bakım
          // penceresi) bir oturum yoklamasıyla tetiklenir — ham fetch bu ayrımı yapamaz
          try { await request('/session/ping', { timeoutMs: DEFAULT_TIMEOUT_MS }) } catch { /* yoklama düştü — bildirim yine söyler */ }
          return { success: false, status: 401, error: null, code: 'SESSION_EXPIRED' }
        }
        if (!res.ok) {
          const body = await errorBodyOf(res)
          return { success: false, status: res.status, error: body?.error || null, code: body?.code || null }
        }
        const blob = await res.blob()
        const disp = headerOf(res, 'Content-Disposition') || ''
        const star = /filename\*=UTF-8''([^;]+)/i.exec(disp)
        const plain = /filename="?([^";]+)"?/.exec(disp)
        let name = null
        try { name = star ? decodeURIComponent(star[1]) : (plain ? plain[1] : null) } catch { name = plain ? plain[1] : null }
        return { success: true, blob, name }
      } catch (e) {
        if (isAbortish(e)) return noResponsePayload('timeout')
        // Ağ hatası: teknik metin ("Failed to fetch") kullanıcıya gösterilmez — sayfa kendi açıklayıcı iletisini kullanır
        return { success: false, status: 0, error: null, code: 'NETWORK_ERROR' }
      } finally {
        res.done()
      }
    },
    // Hatırlatmalar + posta sınırları (12. sürüm) AYRI uçta: eski pod bu yolu tanımaz (404 / 405) ve görünürlüğe dokunmaz
    techErrorReminderSettings: () => request('/admin/tech-error-reports/settings/reminders', { withStatus: true }),
    saveTechErrorReminderSettings: (body) => request('/admin/tech-error-reports/settings/reminders',
      { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    // Push bildirimleri (2026-10-18) AYRI uçta: eski pod 404 / 405 döner ve hiçbir şey yazmaz (kart "desteklenmiyor" der)
    techErrorPushSettings: () => request('/admin/tech-error-reports/settings/push', { withStatus: true }),
    saveTechErrorPushSettings: (body) => request('/admin/tech-error-reports/settings/push',
      { method: 'PUT', body: JSON.stringify(body), withStatus: true }),

    // Branding (beyaz etiket) — login/uygulama kimliği + duyuru şeridi
    // Veri Saklama (retention) — politika matrisi, dry-run, elle temizlik, çalışma geçmişi.
    getRetentionOverview: (estimate = false) =>
      request(`/admin/retention/overview${estimate ? '?estimate=true' : ''}`),
    saveRetentionSettings: (values) =>
      request('/admin/retention/settings', { method: 'PUT', body: JSON.stringify({ values }) }),
    retentionDryRun: () => request('/admin/retention/dry-run', { method: 'POST', timeoutMs: LONG_JOB_TIMEOUT_MS }),
    retentionRunNow: () => request('/admin/retention/run', { method: 'POST', timeoutMs: LONG_JOB_TIMEOUT_MS }),
    /** Koşum listesi — sayı verilirse eski `limit` biçimi; nesne verilirse sunucu-taraflı süzgeç/sayfa param'ları. */
    getRetentionRuns: (params = 10) => {
      if (typeof params === 'number') return request(`/admin/retention/runs?limit=${params}`)
      const qs = new URLSearchParams()
      for (const [k, v] of Object.entries(params)) if (v != null && v !== '' && v !== false) qs.set(k, String(v))
      const s = qs.toString()
      return request(`/admin/retention/runs${s ? `?${s}` : ''}`)
    },
    getRetentionRunsCsvUrl: (params = {}) => {
      const qs = new URLSearchParams()
      for (const [k, v] of Object.entries(params)) if (v != null && v !== '' && v !== false) qs.set(k, String(v))
      const s = qs.toString()
      return `/api/admin/retention/runs/export${s ? `?${s}` : ''}`
    },
    // ── Sürüm & Dağıtım geçmişi (release_history.read / .edit) ── (aynı nesnede iki kez tanımlıydı; birebir kopya 2026-09-26'da silindi)
    getDeployments: (params = {}) => {
      const qs = new URLSearchParams()
      for (const [k, v] of Object.entries(params)) if (v != null && v !== '' && v !== false) qs.set(k, String(v))
      const s = qs.toString()
      return request(`/admin/deployments${s ? `?${s}` : ''}`)
    },
    getDeploymentsCsvUrl: (params = {}) => {
      const qs = new URLSearchParams()
      for (const [k, v] of Object.entries(params)) if (v != null && v !== '' && v !== false) qs.set(k, String(v))
      const s = qs.toString()
      return `/api/admin/deployments/export${s ? `?${s}` : ''}`
    },
    getDeploymentTimeline: (env) => request(`/admin/deployments/timeline${env ? `?env=${encodeURIComponent(env)}` : ''}`),
    getDeploymentMatrix: (all = false) => request(`/admin/deployments/matrix${all ? '?all=true' : ''}`),
    createDeployment: (body) => request('/admin/deployments', { method: 'POST', body: JSON.stringify(body) }),
    backfillDeployments: (environment) => request('/admin/deployments/backfill', { method: 'POST', body: JSON.stringify({ environment }) }),
    deleteDeployment: (id) => request(`/admin/deployments/${id}`, { method: 'DELETE' }),
    /** Saklama süresi değişiklik geçmişi (kim/ne zaman/eski→yeni) — audit_log kaynaklı. */
    getRetentionChanges: (limit = 25, policyId) =>
      request(`/admin/retention/changes?limit=${limit}${policyId ? `&policyId=${encodeURIComponent(policyId)}` : ''}`),
    // Saatlik özeti geriye doldur — ham seri kısaltılmadan ÖNCE çalıştırılır (yalnız yazar, silmez).
    retentionBackfillHourly: (days = 0) =>
      request(`/admin/retention/backfill-hourly${days > 0 ? `?days=${days}` : ''}`, { method: 'POST', timeoutMs: LONG_JOB_TIMEOUT_MS }),
    saveRetentionApproval: (policyId, note) =>
      request('/admin/retention/approval', { method: 'PUT', body: JSON.stringify({ policy_id: policyId, note }) }),

    // Cihaz Gecmisi — ADMIN salt-okunur gorunumu (K8). Eylem ucu YOKTUR ve olmamalidir:
    // iptal/cikis yalniz kullanicinin KENDI self-scope ucundadir (sunucu tarafinda da oyle).
    getUserDevices: (userId) => request(`/admin/users/${userId}/devices`),
    getUserDeviceLogins: (userId, params = {}) => {
      const qs = new URLSearchParams()
      Object.entries(params).forEach(([k, v]) => {
        if (v !== undefined && v !== null && v !== '') qs.append(k, v)
      })
      const s = qs.toString()
      return request(`/admin/users/${userId}/devices/logins${s ? `?${s}` : ''}`)
    },

    getBrandingSettings: () => request('/admin/branding/settings'),
    saveBrandingSettings: (dto) => request('/admin/branding/settings', { method: 'PUT', body: JSON.stringify(dto) }),

    // Login Sorun Bildirimleri — admin triyaj (listele/detay/durum)
    getLoginIssues: (params = {}) => {
      const qs = new URLSearchParams()
      if (params.status) qs.set('status', params.status)
      if (params.source) qs.set('source', params.source)
      if (params.category) qs.set('category', params.category)
      if (params.impact) qs.set('impact', params.impact)   // "Ne yaşıyorsunuz?" etki süzgeci (2026-09-28)
      if (params.q) qs.set('q', params.q)
      if (params.since) qs.set('since', params.since)
      if (params.until) qs.set('until', params.until)
      if (params.page != null) qs.set('page', params.page)
      if (params.size != null) qs.set('size', params.size)
      const q = qs.toString()
      return request(`/admin/login-issues${q ? '?' + q : ''}`)
    },
    getLoginIssue: (id) => request(`/admin/login-issues/${id}`),
    updateLoginIssueStatus: (id, dto) =>
      request(`/admin/login-issues/${id}/status`, { method: 'PUT', body: JSON.stringify(dto) }),
    // KALICI silme: kayit + gorselleri + giden maillerin saklanan kopyalari. Ayri ve
    // "hassas" bir yetki ister (issues.login-reports.purge).
    purgeLoginIssue: (id) => request(`/admin/login-issues/${id}`, { method: 'DELETE' }),
    // Konuşma dizisi (2026-09-26): iç notlar dâhil; internal=true → bildiren görmez, bildirim/mail yok.
    getLoginIssueComments: (id) => request(`/admin/login-issues/${id}/comments`),
    addLoginIssueComment: (id, dto) =>
      request(`/admin/login-issues/${id}/comments`, { method: 'POST', body: JSON.stringify(dto) }),

    // Anahtar çözümleme aracı — verilen SITE_MONITOR_SECRET_KEY ile şifreli alanları çöz
    secretToolsInfo: () => request('/admin/secret-tools/info'),
    decryptSecrets: (key) => request('/admin/secret-tools/decrypt', { method: 'POST', body: JSON.stringify({ key }) }),
    // Gizli anahtar döndürme (2026-10-11): konum başına güncel / önceki / okunamayan sayıları + önceki anahtardakileri yeniden şifrele
    secretRotationStatus: () => request('/admin/secret-tools/rotation'),
    reencryptSecrets: () => request('/admin/secret-tools/rotation/reencrypt', { method: 'POST', body: JSON.stringify({ confirm: true }), timeoutMs: LONG_JOB_TIMEOUT_MS }),

    // Veritabanı bilgileri (admin-only Settings sayfası) — bağlı PostgreSQL meta verisi
    getDatabaseInfo: () => request('/admin/database/info'),

    // LDAP / Active Directory settings (admin-only Settings page)
    getLdapSettings: () => request('/admin/ldap/settings'),
    saveLdapSettings: (dto) => request('/admin/ldap/settings', { method: 'PUT', body: JSON.stringify(dto) }),
    // verify=true: kayıtlı "doğrulamayı atla" ayarı DEĞİŞMEDEN sertifika doğrulaması açık denenir
    testLdap: (verify = false) => request(`/admin/ldap/test${verify ? '?verify=true' : ''}`, { method: 'POST' }),
    // LDAP grup → rol eşlemesi "kim ne olacak" önizlemesi (2026-10-11) — formdaki kurallarla, hiçbir şey yazmaz
    previewLdapRoleMapping: (dto) => request('/admin/ldap/role-mapping/preview', { method: 'POST', body: JSON.stringify(dto) }),
    queryLdapUser: (value, attr) => request('/admin/ldap/query-user', {
      method: 'POST', body: JSON.stringify({ value, attr }),
    }),

    // SMTP / outbound mail settings (admin-only Settings page)
    getSmtpSettings: () => request('/admin/smtp/settings'),
    saveSmtpSettings: (dto) => request('/admin/smtp/settings', { method: 'PUT', body: JSON.stringify(dto) }),
    testSmtp: () => request('/admin/smtp/test', { method: 'POST' }),
    sendSmtpTest: (recipient) => request('/admin/smtp/test-email', {
      method: 'POST', body: JSON.stringify({ recipient }),
    }),

    // Başarısız-login anomali uyarısı (Ayarlar → Login Anomali sayfası)
    getLoginAnomalySettings: () => request('/admin/login-anomaly/settings'),
    saveLoginAnomalySettings: (dto) => request('/admin/login-anomaly/settings', {
      method: 'PUT', body: JSON.stringify(dto),
    }),
    testLoginAnomalyEmail: (recipient) => request('/admin/login-anomaly/test-email', {
      method: 'POST', body: JSON.stringify({ recipient }),
    }),
    getLoginAnomalyIncidents: (page = 0, size = 20) =>
      request(`/admin/login-anomaly/incidents?page=${page}&size=${size}`),

    // Aylık sertifika envanteri raporu (Ayarlar → Envanter Raporu) — ayın son cuması 10:00
    getCertInvReportStatus:  () => request('/admin/system/cert-inventory-report/status'),
    getCertInvReportPreview: () => request('/admin/system/cert-inventory-report/preview'),
    runCertInvReport:        () => request('/admin/system/cert-inventory-report/run', { method: 'POST' }),
    sendCertInvReportTest:   (email) => request('/admin/system/cert-inventory-report/send-test', {
      method: 'POST', body: JSON.stringify({ email }),
    }),
    getCertInvReportHistory: (limit = 24) => request(`/admin/system/cert-inventory-report/history?limit=${limit}`),
    // Tatil / özel gün takvimi (veritabanı sorgu izlemesi "tatillerde çalışma"; global admin yazar)
    getHolidays:  () => request('/admin/holidays', { withStatus: true }),
    saveHolidays: (days) => request('/admin/holidays', { method: 'PUT', body: JSON.stringify({ days }), withStatus: true }),
    // Sabit tarihli resmî tatilleri ekle (1 Ocak … 29 Ekim; dini bayramlar elle) — global admin; var olan güne dokunmaz
    addFixedHolidays: (year) => request('/admin/holidays/add-fixed?year=' + encodeURIComponent(year), { method: 'POST', withStatus: true }),
    saveCertInvReportSettings: (values) => request('/admin/system/cert-inventory-report/settings', {
      method: 'PUT', body: JSON.stringify(values),
    }),

    // Haftalık erişilebilirlik e-postası (Ayarlar → Haftalık E-posta sayfası)
    getWeeklyAvailStatus: () => request('/admin/system/weekly-availability/status'),
    getWeeklyAvailPreview: (teamId, weekOffset) =>
      request(`/admin/system/weekly-availability/preview?teamId=${encodeURIComponent(teamId)}`
        + (weekOffset != null ? `&weekOffset=${encodeURIComponent(weekOffset)}` : '')),
    /**
     * Haftalık kesinti PDF'ini indirir — mail ekinin BİREBİR aynısı.
     *
     * <p>Düz `<a href>` yerine blob: uç PDF üretilemediğinde 503 döner ve bağlantı olsaydı
     * tarayıcı boş/bozuk bir sayfaya giderdi. Burada hata yakalanıp kullanıcıya söylenebiliyor.
     * Dosya küçük (tipik 30 KB – birkaç MB), belleğe almak sorun değil.
     *
     * @returns {Promise<{success: boolean, error?: string}>}
     */
    downloadWeeklyOutagePdf: async (teamId, weekOffset) => {
      const url = `${BASE}/admin/system/weekly-availability/outage-pdf`
        + `?teamId=${encodeURIComponent(teamId)}`
        + (weekOffset != null ? `&weekOffset=${encodeURIComponent(weekOffset)}` : '')
      // Süre sınırı (2026-11-15): istek VE gövde tek son tarihle (PDF üretimi → REPORT)
      let res
      try {
        res = await timedFetch(url, { credentials: 'include', headers: { 'X-Lang': uiLang() } }, REPORT_TIMEOUT_MS)
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, error: e?.message || 'NETWORK' }
      }
      try {
        if (!res.ok) {
          if (res.status === 401) pingSessionPath()
          return { success: false, status: res.status,
            error: res.status === 503 ? 'PDF_GENERATION_FAILED' : `HTTP_${res.status}` }
        }
        const blob = await res.blob()
        // Dosya adını sunucunun Content-Disposition'ından al — mailde giden adla aynı olsun.
        const disp = headerOf(res, 'Content-Disposition') || ''
        const match = /filename="?([^";]+)"?/.exec(disp)
        // Ortak indirme (2026-10-22, UIM-27): bağlantı DOM'da, adres 60 sn tutulur (Safari / iPad); başlatılamadıysa başarı DEĞİL
        if (!downloadBlob(match ? match[1] : 'haftalik-kesinti-raporu.pdf', blob)) {
          return { success: false, status: 0, code: 'DOWNLOAD_FAILED', error: 'DOWNLOAD_FAILED' }
        }
        return { success: true }
      } catch (e) {
        return isAbortish(e) ? noResponsePayload('timeout') : { success: false, error: e?.message || 'NETWORK' }
      } finally {
        res.done()
      }
    },
    sendWeeklyAvailTest: (teamId, email) => request('/admin/system/weekly-availability/send-test', {
      method: 'POST', body: JSON.stringify({ teamId, email }),
    }),
    setWeeklyAvailEnabled: (enabled) => request('/admin/system/weekly-availability/enabled', {
      method: 'PUT', body: JSON.stringify({ enabled }),
    }),
    getWeeklyAvailHistory: (limit = 50, includeTest = false) =>
      request(`/admin/system/weekly-availability/history?limit=${limit}&includeTest=${includeTest}`),
    getWeeklyAvailHistoryItem: (id) =>
      request(`/admin/system/weekly-availability/history/${encodeURIComponent(id)}`),
    // 2026-10-07: silme KALICI — çöp kutusu yok, "geri yükle + aktar" (`restore`) seçeneği kalktı.
    transferCertSy: (id, teamId) => request(`/admin/inventory/${id}/transfer`, {
      method: 'POST', body: JSON.stringify({ team_id: teamId }),
    }),
    transferCertUg: (id, ugTeamId) => request(`/admin/inventory/${id}/transfer-ug`, {
      method: 'POST', body: JSON.stringify({ ug_team_id: ugTeamId }),
    }),

    // Thresholds
    getThresholds: () => request('/admin/thresholds'),
    updateThreshold: (id, data) => request(`/admin/thresholds/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    // "Kim bilgilendirilir?" simülatörü + eskalasyon webhook testi / son teslimat (2026-09-20)
    simulateRecipients: ({ teamId, level = 'HIGH', kind = 'CERT', groupId = null, ugTeamId = null }) => {
      const qs = new URLSearchParams({ teamId: String(teamId), level, kind })
      if (groupId != null) qs.set('groupId', String(groupId))
      // Sertifika senaryosunda envanterin UG takımı (2026-09-28): UG adresi + UG'nin KENDİ eskalasyon kişileri.
      if (ugTeamId != null) qs.set('ugTeamId', String(ugTeamId))
      return request(`/admin/recipients/simulate?${qs.toString()}`)
    },
    testContactWebhook: (id) => request(`/admin/contacts/${id}/webhook-test`, { method: 'POST' }),
    contactWebhookStatus: () => request('/admin/contacts/webhook-status'),
    // Yönetim Paneli değişiklik geçmişi (2026-09-20): resource = ALERT_THRESHOLD | ESCALATION_CONTACT | TEAM | USER
    history: (resource, resourceId = null, { page = 0, size = 25, types = [] } = {}) => {
      const qs = new URLSearchParams({ resource, page: String(page), size: String(size) })
      if (resourceId != null) qs.set('resourceId', String(resourceId))
      for (const ty of types || []) qs.append('types', ty)
      return request(`/admin/history?${qs.toString()}`)
    },
    // Çapraz yönetim değişiklik akışı (2026-11-13): areas = teams|users|contacts|thresholds|groups|forwards|sharing|oncall
    historyFeed: ({ areas = [], actor = '', days = 30, page = 0, size = 25 } = {}) => {
      const qs = new URLSearchParams({ days: String(days), page: String(page), size: String(size) })
      if (areas.length) qs.set('areas', areas.join(','))
      if (actor && actor.trim()) qs.set('actor', actor.trim())
      return request(`/admin/history/feed?${qs.toString()}`)
    },
    // Tier bazlı eşikler + etki önizleme (2026-09-20)
    createThreshold: (data) => request('/admin/thresholds', { method: 'POST', body: JSON.stringify(data) }),
    deleteThreshold: (id) => request(`/admin/thresholds/${id}`, { method: 'DELETE' }),
    previewThreshold: ({ tier, warning, high, critical }) => {
      const p = new URLSearchParams({ warning: String(warning), high: String(high), critical: String(critical) })
      if (tier != null) p.set('tier', String(tier))
      return request(`/admin/thresholds/preview?${p.toString()}`)
    },

    // Contacts
    getContacts: () => request('/admin/contacts/all'),
    addContact: (contact) => request('/admin/contacts', { method: 'POST', body: JSON.stringify(contact) }),
    updateContact: (id, contact) => request(`/admin/contacts/${id}`, { method: 'PUT', body: JSON.stringify(contact) }),
    deleteContact: (id) => request(`/admin/contacts/${id}`, { method: 'DELETE' }),
    /** Toplu işlem (2026-11-13): { action: activate | deactivate | set_level | set_team, ids, min_alert_level?, team_id? }. */
    bulkContacts: (body) => request('/admin/contacts/bulk', { method: 'POST', body: JSON.stringify(body) }),
    /** Bir kullanıcıyı seçili takımlara eskalasyon kişisi ekler: { team_ids, user_id, role, min_alert_level }. */
    bulkCreateContacts: (body) => request('/admin/contacts/bulk-create', { method: 'POST', body: JSON.stringify(body) }),

    // Alert Events
    /**
     * Alarm Geçmişi CSV bağlantısı — indirme <a href> ile yapılır, fetch ile DEĞİL.
     *
     * <p>Sunucu dosyayı Content-Disposition ile akıtıyor; tarayıcının indirme akışını kullanmak
     * hem büyük dosyayı belleğe almamayı hem de oturum çerezinin kendiliğinden gitmesini sağlar
     * (Kontrol Geçmişi CSV'siyle aynı desen).
     */
    getAlertsCsvUrl: (params = {}) => {
      const qs = new URLSearchParams()
      Object.entries(params).forEach(([k, v]) => {
        if (v !== undefined && v !== null && v !== '') qs.append(k, v)
      })
      const s = qs.toString()
      return `${BASE}/admin/alerts/export${s ? `?${s}` : ''}`
    },

    /**
     * İzleme sayfasının Alarmlar görünümü özeti (2026-11-19): sayfanın alarm tiplerinde açık sayılar + son N günde en çok
     * alarm üreten izlemeler. Eski sunucu 404 / 405 / 400 (`/alerts/{id}` sayısal kimlik) döner — çağıran "desteklenmiyor"
     * der, görünümün listesi yine çalışır.
     */
    getAlertTypeSummary: ({ alertTypes, days = 7, limit = 5, fresh = false } = {}, opts = {}) => {
      const qs = new URLSearchParams({ alertTypes: (alertTypes || []).join(','), days: String(days), limit: String(limit) })
      if (fresh) qs.set('fresh', 'true')   // sunucu belleğini (15 sn) atlar — elle yenile / alarm değişti
      return request(`/admin/alerts/type-summary?${qs.toString()}`, opts)
    },

    /**
     * Takım kesinti takvimi (2026-11-19): takımın bir ayındaki gün gün kesinti dakikaları (İstanbul günü). Eski sunucu
     * `/alerts/{id}` sayısal kimliğine düşer (400 INVALID_PARAMETER) — çağıran "bu sürümde yok" der (outageCalendarModel).
     */
    getOutageCalendar: ({ team, month } = {}, opts = {}) => {
      const qs = new URLSearchParams({ team: String(team ?? ''), month: String(month ?? '') })
      return request(`/admin/alerts/outage-calendar?${qs.toString()}`, opts)
    },

    getAlerts: (params = {}) => {
      const opts = typeof params === 'object' && params !== null ? params : { onlyOpen: params }
      const qs = new URLSearchParams()
      Object.entries(opts).forEach(([k, v]) => {
        if (v !== undefined && v !== null && v !== '') qs.append(k, v)
      })
      const s = qs.toString()
      return request(`/admin/alerts${s ? `?${s}` : ''}`)
    },
    // note = zorunlu gerekçe (en az 3 kelime). Sunucu da doğruluyor; geçersizse 400 döner.
    // durationMinutes (2026-11-19, süreli onay): yalnız seçilince gönderilir — yoksa gövde bugünküyle aynı (süresiz)
    acknowledgeAlert: (id, note, durationMinutes) => request(`/admin/alerts/${id}/acknowledge`, {
      method: 'POST',
      body: JSON.stringify({ note, ...(durationMinutes ? { duration_minutes: durationMinutes } : {}) }),
    }),
    resolveAlert: (id, note) => request(`/admin/alerts/${id}/resolve`, {
      method: 'POST',
      body: JSON.stringify({ note }),
    }),
    reNotifyAlert: (id, body) => request(`/admin/alerts/${id}/re-notify`, {
      method: 'POST', ...(body ? { body: JSON.stringify(body) } : {}),
    }),
    // "Tekrar Bildir" onay pop-up'ı: gönderim yapmadan alıcı listesini döner
    previewReNotify: (id) => request(`/admin/alerts/${id}/re-notify/preview`),
    // Toplu işlem: action ∈ {acknowledge, resolve, re-notify}, ids = alarm id listesi
    // note yalnız acknowledge/resolve için gerekli; re-notify'da null geçilir (sunucu da aramaz).
    // durationMinutes (2026-11-19): yalnız toplu onayda ve seçilince — süreli onay her alarma aynı yazılır
    bulkAlertAction: (action, ids, note, durationMinutes) => request('/admin/alerts/bulk', {
      method: 'POST',
      body: JSON.stringify({ action, ids, ...(note ? { note } : {}),
        ...(action === 'acknowledge' && durationMinutes ? { duration_minutes: durationMinutes } : {}) }),
      timeoutMs: REPORT_TIMEOUT_MS,
    }),
    getAlertNotifications: (id) => request(`/admin/alerts/${id}/notifications`),
    getAlertNoise: (days = 7, teamId) => request(`/admin/alerts/noise?days=${days}${teamId ? `&team=${encodeURIComponent(teamId)}` : ''}`),
    // Gürültü önerisi geri-testi (R3 Öneri 12, 2026-12-10): salt okunur, POST yalnız aday değerleri taşır. withStatus: eski pod
    // (404 / 405) ile "izleme bulunamadı" (404 NOISE_BACKTEST_MONITOR_NOT_FOUND) ayrılsın; sunucu sorgusu ≤ 10 sn.
    noiseBacktest: (body, { signal } = {}) => request('/monitoring/noise-backtest', {
      method: 'POST', body: JSON.stringify(body), withStatus: true, timeoutMs: 60_000, ...(signal ? { signal } : {}),
    }),
    // Isı haritası hücresi (gün × saat, İstanbul) ayrıntısı — 2026-10-01
    getAlertNoiseSlot: (days, dow, hour, teamId) => request(`/admin/alerts/noise/slot?days=${encodeURIComponent(days)}&dow=${encodeURIComponent(dow)}&hour=${encodeURIComponent(hour)}${teamId ? `&team=${encodeURIComponent(teamId)}` : ''}`),   // gürültü analizi (2026-09-12, #18); takım süzgeci (2026-10-01)
    // takım kırılımı (2026-09-16); fresh (2026-11-17): Yenile / panel açılışı sunucu belleğini atlar (en çok 5 sn'de bir okur)
    getAlertTeamStats: (fresh = false) => request(fresh === true ? '/admin/alerts/team-stats?fresh=1' : '/admin/alerts/team-stats'),
    getAlertPushDeliveries: (id) => request(`/admin/alerts/${id}/push-deliveries`),
    /** Alarmı KAPSAYAN toplu fırtına push'ları + alıcı durumları + "henüz gitmedi" (2026-10-04, fırtına push'u ↔ alarm bağı). */
    getAlertStormPush: (id) => request(`/admin/alerts/${encodeURIComponent(id)}/storm-push`),
    /** Tekil uyarı (listeyle aynı zenginleştirme + 7/24 arama özeti + noc_can_write) — derin bağlantı yedeği (2026-09-27). */
    getAlert: (id) => request(`/admin/alerts/${encodeURIComponent(id)}`),
    // İ1 madde 2 (2026-12-03): alarm penceresinin canlı bağlamı — son kontrol, "Şimdi kontrol et" kapısı, aynı anahtardaki
    // açık alarmlar, teyit bilgisi, arıza sınıfı. Eski sunucuda 404 → kartlar çizilmez.
    getAlertLiveContext: (id) => request(`/admin/alerts/${encodeURIComponent(id)}/live-context`, { timeoutMs: 20_000 }),

    // Teams
    getTeams: () => request('/admin/teams'),
    /** Ürün turunu sıfırla (2026-09-13): kullanıcı bir sonraki girişte karşılama kartını yeniden görür. */
    resetUserTour: (id) => request(`/admin/users/${id}/tour-reset`, { method: 'POST' }),
    createTeam: (data) => request('/admin/teams', { method: 'POST', body: JSON.stringify(data) }),
    updateTeam: (id, data) => request(`/admin/teams/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteTeam: (id) => request(`/admin/teams/${id}`, { method: 'DELETE' }),
    // Haftalık e-posta anahtarları — takım ÜYELERİNE açık dar uç (ad/e-posta/aktifliğe dokunmaz).
    updateTeamWeeklyNotifications: (id, data) =>
      request(`/admin/teams/${id}/weekly-notifications`, { method: 'PUT', body: JSON.stringify(data) }),
    getTeamUsers: (id) => request(`/admin/teams/${id}/users`),
    // Yönetim Paneli özet şeridi (2026-09-20)
    overview: () => request('/admin/overview'),
    // Toplu kullanıcı işlemi (2026-09-20): action = activate | deactivate | assign_team | set_org_role
    bulkUsers: (body) => request('/admin/users/bulk', { method: 'POST', body: JSON.stringify(body) }),
    // Sistem geneli toplu pasife alma (2026-10-02, yalnız global yönetici): önizleme → uygula (409 BULK_LIST_CHANGED) → geri al
    bulkDeactivatePreview: (criteria) => request('/admin/users/bulk-deactivate/preview', { method: 'POST', body: JSON.stringify({ criteria }) }),
    bulkDeactivate: (body) => request('/admin/users/bulk-deactivate', { method: 'POST', body: JSON.stringify(body), timeoutMs: LONG_JOB_TIMEOUT_MS }),
    bulkDeactivateUndo: (opId) => request(`/admin/users/bulk-deactivate/${opId}/undo`, { method: 'POST', timeoutMs: LONG_JOB_TIMEOUT_MS }),
    bulkOperations: () => request('/admin/users/bulk-operations'),
    // Kişi yaşam döngüsü (Y2, 2026-12-03): ayrılma etkisi, etkin erişim, ayrıcalıklı erişim panosu, AD eşitlemesi
    userImpact: (id) => request(`/admin/users/${id}/impact`, { withStatus: true }),
    userEffectiveAccess: (id) => request(`/admin/users/${id}/effective-access`, { withStatus: true }),
    privilegedAccess: ({ fresh = false } = {}) => request(`/admin/privileged-access${fresh ? '?fresh=1' : ''}`, { withStatus: true }),
    /** CSV dosyası indirir (denetlenir); `format=json` Excel için satırları döner. */
    privilegedAccessCsv: () => downloadIncidentsCsv('?format=csv', EXPORT_FETCH_TIMEOUT_MS, '/admin/privileged-access/export', 'ayricalikli-erisim'),
    privilegedAccessJson: () => request('/admin/privileged-access/export?format=json', { withStatus: true, timeoutMs: EXPORT_FETCH_TIMEOUT_MS }),
    adSync: () => request('/admin/ad-sync', { withStatus: true }),
    adSyncRun: (dryRun) => request('/admin/ad-sync/run', { method: 'POST', body: JSON.stringify({ dry_run: !!dryRun }), withStatus: true }),
    adSyncDrift: () => request('/admin/ad-sync/drift', { withStatus: true }),
    /** Takım adresine test postası (Y2): adres başına sonuç sınıfı; kişi başı dakikada 3. */
    teamTestMail: (id) => request(`/admin/teams/${id}/test-mail`, { method: 'POST', withStatus: true }),
    // Takım sayaçları / etki / taşıma / üyelik (2026-09-20)
    teamStats: () => request('/admin/teams/stats'),
    bulkTeams: (body) => request('/admin/teams/bulk', { method: 'POST', body: JSON.stringify(body) }),   // toplu takım işlemi (2026-09-20)
    teamImpact: (id) => request(`/admin/teams/${id}/impact`),
    teamMove: (id, targetTeamId) => request(`/admin/teams/${id}/move`, { method: 'POST', body: JSON.stringify({ target_team_id: targetTeamId }) }),
    addTeamMember: (id, userId) => request(`/admin/teams/${id}/members`, { method: 'POST', body: JSON.stringify({ user_id: userId }) }),
    removeTeamMember: (id, userId) => request(`/admin/teams/${id}/members/${userId}`, { method: 'DELETE' }),
    // Üyelik kaynağı + AD ile karşılaştır / yeniden eşitle (2026-09-26, prod hatası: üye olmayan kullanıcı takımda)
    userTeamMembership: (id) => request(`/admin/users/${id}/team-membership`),
    userLdapCheck: (id) => request(`/admin/users/${id}/ldap-check`),
    userLdapResync: (id) => request(`/admin/users/${id}/ldap-resync`, { method: 'POST' }),
    // Takım AD karşılaştırması: üye başına bir LDAP araması (≤ 200), yeniden eşitleme sınırsız üye → uzun süreler (2026-11-15)
    teamLdapCheck: (id) => request(`/admin/teams/${id}/ldap-check`, { timeoutMs: REPORT_TIMEOUT_MS }),
    teamLdapResync: (id) => request(`/admin/teams/${id}/ldap-resync`, { method: 'POST', timeoutMs: LONG_JOB_TIMEOUT_MS }),

    // Users
    getUsers: () => request('/admin/users'),
    // Filtreli + sayfalı liste (Admin Users ekranı). Boş/null filtreler atlanır.
    searchUsers: (params) => {
      const q = new URLSearchParams(
        Object.fromEntries(
          Object.entries(params || {}).filter(([, v]) => v !== '' && v != null && v !== false),
        ),
      ).toString()
      return request(`/admin/users/search?${q}`)
    },
    createUser: (data) => request('/admin/users', { method: 'POST', body: JSON.stringify(data) }),
    // AD'den kullanıcı arama / görüntüleme / çekme (2026-11-11) — global admin; kişi giriş yapmadan eklenir.
    adUserSearch: (query, limit) => request('/admin/ad-users/search', { method: 'POST', body: JSON.stringify({ query, limit }) }),
    adUserDetail: (username) => request('/admin/ad-users/detail', { method: 'POST', body: JSON.stringify({ username }) }),
    adUserProvision: (data) => request('/admin/ad-users/provision', { method: 'POST', body: JSON.stringify(data) }),
    updateUser: (id, data) => request(`/admin/users/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteUser: (id) => request(`/admin/users/${id}`, { method: 'DELETE' }),
    autoResetPassword: (id, adminPassword) => request(`/admin/users/${id}/auto-reset-password`, {
      method: 'POST', body: JSON.stringify({ admin_password: adminPassword }),
    }),
    unlockUser: (id) => request(`/admin/users/${id}/unlock`, { method: 'POST' }),
    unlockUserRole: (id) => request(`/admin/users/${id}/role-unlock`, { method: 'POST' }),
    unlockUserOrgRole: (id) => request(`/admin/users/${id}/org-role-unlock`, { method: 'POST' }),
    unlockUserTeams: (id) => request(`/admin/users/${id}/team-unlock`, { method: 'POST' }),   // takım kilidi (2026-09-18)
    // LDAP alan kilidi (2026-09-30): elle düzenlenen AD alanını AD yönetimine geri ver — yalnız global yönetici
    unlockUserField: (id, field) => request(`/admin/users/${id}/field-unlock`, { method: 'POST', body: JSON.stringify({ field }) }),
    // 2026-10-04: kişinin etkin push susturmasını kaldır (kullanıcı detayı → Bildirimler; PUSH_SNOOZE_CLEAR denetimi)
    clearUserPushSnooze: (id) => request(`/admin/users/${id}/push-snooze/clear`, { method: 'POST' }),

    // Cert transfer
    transferCert: (id, teamId) => request(`/admin/inventory/${id}/transfer`, {
      method: 'POST', body: JSON.stringify({ team_id: teamId }),
    }),

    // Certificate notes
    getNotes: (domain) => request(`/admin/notes/${encodeURIComponent(domain)}`),
    addNote: (domain, note, category = 'NOTE') => request(`/admin/notes/${encodeURIComponent(domain)}`, {
      method: 'POST', body: JSON.stringify({ note, category }),
    }),
    updateNote: (domain, noteId, note) => request(`/admin/notes/${encodeURIComponent(domain)}/${noteId}`, {
      method: 'PUT', body: JSON.stringify({ note }),
    }),
    deleteNote: (domain, noteId) => request(`/admin/notes/${encodeURIComponent(domain)}/${noteId}`, {
      method: 'DELETE',
    }),
    getNoteRevisions: (domain, noteId) =>
      request(`/admin/notes/${encodeURIComponent(domain)}/${noteId}/revisions`),
    restoreNote: (domain, noteId) =>
      request(`/admin/notes/${encodeURIComponent(domain)}/${noteId}/restore`, { method: 'POST' }),

    // Weak algorithm report
    // Yapılandırma sağlığı kartı (2026-09-12, #25)
    getConfigHealth: () => request('/admin/config-health'),
    getWeakAlgorithms: () => request('/admin/audit/weak-algorithms'),
    // 2026-09-12 zenginleştirme: CSV indirme <a href> ile (same-origin cookie), istisna ve takıma bildir uçları
    weakAlgorithmsExportUrl: () => `${BASE}/admin/audit/weak-algorithms/export`,
    setWeakAlgorithmException: (domain, body) =>
      request(`/admin/audit/weak-algorithms/${encodeURIComponent(domain)}/exception`, { method: 'POST', body: JSON.stringify(body) }),
    clearWeakAlgorithmException: (domain) =>
      request(`/admin/audit/weak-algorithms/${encodeURIComponent(domain)}/exception`, { method: 'DELETE' }),
    notifyWeakAlgorithm: (domain) =>
      request(`/admin/audit/weak-algorithms/${encodeURIComponent(domain)}/notify`, { method: 'POST' }),

    // Audit log
    getAuditLogs: (params) => {
      const q = new URLSearchParams(
        Object.fromEntries(
          Object.entries(params).filter(([, v]) => v !== '' && v != null && v !== false)
        )
      ).toString()
      return request(`/admin/audit?${q}`)
    },
    getAuditStats: () => request('/admin/audit/stats'),
    getAuditIntegrity: () => request('/admin/audit/integrity'),
    // Olay türü kataloğu (tür + kategori + son 90 günün sayısı). Filtre listesi buradan gelir;
    // elle tutulan liste 162 türün yalnız 32'sini tanıyacak kadar sürüklenmişti.
    getAuditEventTypes: () => request('/admin/audit/event-types'),
    getAuditEntry: (id) => request(`/admin/audit/${id}`),
    getAuditResourceHistory: (type, id, limit = 100) =>
      request(`/admin/audit/resource/${encodeURIComponent(type)}/${encodeURIComponent(id)}?limit=${limit}`),
    getAuditActorHistory: (actorId, limit = 100) => request(`/admin/audit/actor/${actorId}?limit=${limit}`),
    getAuditCorrelated: (cid) => request(`/admin/audit/correlation/${encodeURIComponent(cid)}`),
    // Filtreli dışa aktarma URL'i (tarayıcı indirir; işlem sunucuda AUDIT_EXPORT olarak denetlenir).
    auditExportUrl: (format, params) => {
      const q = new URLSearchParams(
        Object.fromEntries(
          Object.entries({ ...params, format }).filter(([, v]) => v !== '' && v != null && v !== false)
        )
      ).toString()
      return `${BASE}/admin/audit/export?${q}`
    },

    // Permission matrix
    getPermissionMatrix: () => request('/admin/permissions'),
    updatePermissionGrant: (body) => request('/admin/permissions', {
      method: 'PUT', body: JSON.stringify(body),
    }),
    resetPermissionsToDefaults: () => request('/admin/permissions/reset-to-defaults', {
      method: 'POST',
    }),

    // SQL Playground
    sqlListTables:  () => request('/admin/sql/tables'),
    sqlListColumns: (table) => request(`/admin/sql/tables/${encodeURIComponent(table)}/columns`),
    sqlTableDetails: (table) => request(`/admin/sql/tables/${encodeURIComponent(table)}/details`),
    sqlRelations:   () => request('/admin/sql/relationships'),
    // `opts` (2026-11-13): { runId, params } — çalıştırma kimliği (Durdur) ve `:ad` parametreleri; verilmezse gövde eskisi gibi { sql }
    sqlExecute:     (sql, opts) => request('/admin/sql/execute', { method: 'POST', body: JSON.stringify(sqlRunBody(sql, opts)) }),
    sqlHistory:     () => request('/admin/sql/history'),
    sqlSamples:     () => request('/admin/sql/samples'),
    // SQL Playground zenginleştirme (2026-11-13). withStatus: eski sunucu (uç yok) 404 / 405 → çağıran "bu sürümde yok" der
    sqlCancel:      (runId) => request('/admin/sql/cancel', { method: 'POST', body: JSON.stringify({ run_id: runId }), withStatus: true, timeoutMs: 20000 }),
    sqlExplain:     (sql, opts) => request('/admin/sql/explain', { method: 'POST', body: JSON.stringify(sqlRunBody(sql, opts)), withStatus: true }),
    sqlExport:      (sql, opts = {}) => sqlExportFile(sqlRunBody(sql, opts), { signal: opts.signal }),
    sqlHistoryPage: (qs) => request(`/admin/sql/history?${qs}`, { withStatus: true }),
    sqlSavedList:   (qs) => request(`/admin/sql/saved?${qs}`, { withStatus: true }),
    sqlSavedGet:    (id) => request(`/admin/sql/saved/${encodeURIComponent(id)}`, { withStatus: true }),
    sqlSavedCreate: (body) => request('/admin/sql/saved', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    sqlSavedUpdate: (id, body) => request(`/admin/sql/saved/${encodeURIComponent(id)}`, { method: 'PUT', body: JSON.stringify(body), withStatus: true }),
    sqlSavedDelete: (id) => request(`/admin/sql/saved/${encodeURIComponent(id)}`, { method: 'DELETE', withStatus: true }),
    sqlDictionary:  () => request('/admin/sql/dictionary', { withStatus: true }),

    // System health
    getSystemHealth: () => request('/admin/system'),
    // Kendi kendini izleme (2026-10-11): durum, şimdi değerlendir, test bildirimi
    getWatchdog: () => request('/admin/system/watchdog'),
    evaluateWatchdog: () => request('/admin/system/watchdog/evaluate', { method: 'POST' }),
    testWatchdog: () => request('/admin/system/watchdog/test', { method: 'POST' }),
    forceReleaseLock: () => request('/admin/system/scheduler-lock', { method: 'DELETE' }),
    getMetrics: () => request('/admin/system/metrics'),
    // Sistem Sağlığı → Metrikler (2026-10-13): pod başına dakikalık kalıcı örnekler
    systemMetrics: {
      overview: () => request('/admin/system/metrics/overview'),
      series: (range = '6h', instance = null) => request(`/admin/system/metrics/series?range=${encodeURIComponent(range)}`
        + (instance ? `&instance=${encodeURIComponent(instance)}` : '')),
    },
    getHttpMetrics: () => request('/admin/system/http-metrics'),
    getHttpMetricsEndpoints: (from, to) =>
      request(`/admin/system/http-metrics/endpoints?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`),
    getHttpMetricsSeries: (from, to, endpoint, granularity) => {
      const q = new URLSearchParams({ from, to })
      if (endpoint) q.set('endpoint', endpoint)
      if (granularity) q.set('granularity', granularity)
      return request(`/admin/system/http-metrics/series?${q.toString()}`)
    },
    // İstek Gezgini (2026-09-28): tek çağrıda uç tablosu + süzülmüş seri/özet/durum kodları.
    // { from, to, endpoint?, methods?: string[], granularity? } — boşlar atılır.
    getHttpMetricsOverview: ({ from, to, endpoint, methods, granularity } = {}) => {
      const q = new URLSearchParams({ from, to })
      if (endpoint) q.set('endpoint', endpoint)
      if (Array.isArray(methods) && methods.length) q.set('method', methods.join(','))
      if (granularity) q.set('granularity', granularity)
      return request(`/admin/system/http-metrics/overview?${q.toString()}`)
    },
    getDbStats: () => request('/admin/system/db-stats'),
    getDbAnalytics: (days = 7) => request(`/admin/system/db-analytics?days=${days}`),
    // Veritabanı büyümesi (2026-11-13): günlük boyut geçmişi + tahmin, tablo önerileri, istek üzerine sağlık analizi.
    dbGrowth: {
      get: (range = 90, fresh = false) =>
        request(`/admin/system/db-growth?range=${range}${fresh ? '&fresh=1' : ''}`),
      whatIf: (policy, days) => request(
        `/admin/system/db-growth/what-if?policy=${encodeURIComponent(policy)}&days=${encodeURIComponent(days)}`),
      saveCapacity: (capacityGb) => request('/admin/system/db-growth/capacity',
        { method: 'PUT', body: JSON.stringify({ capacity_gb: capacityGb }) }),
      runAnalysis: () => request('/admin/system/db-growth/analysis', { method: 'POST' }),
      latestAnalysis: () => request('/admin/system/db-growth/analysis/latest'),
    },
    // SMTP Gönderim Logu v2 (2026-09-19): sunucu taraflı arama/özet/dışa aktarma/detay/yeniden gönderim.
    // params: { from, to, status, trigger, teamId, domain, recipient, errorClass, q, sort, page, size } — boşlar atılır.
    smtpLog: {
      _qs: (params = {}) => {
        const q = new URLSearchParams()
        Object.entries(params).forEach(([k, v]) => { if (v != null && v !== '') q.set(k, String(v)) })
        const s = q.toString()
        return s ? `?${s}` : ''
      },
      search: (params) => request(`/admin/smtp-log/search${api.admin.smtpLog._qs(params)}`),
      summary: (params) => request(`/admin/smtp-log/summary${api.admin.smtpLog._qs(params)}`),
      export: (params) => request(`/admin/smtp-log/export${api.admin.smtpLog._qs(params)}`),
      detail: (id) => request(`/admin/smtp-log/${id}`),
      resend: (id) => request(`/admin/smtp-log/${id}/resend`, { method: 'POST' }),
    },
    // Webhook Push Gönderim Logu (2026-09-19): SMTP'nin push karşılığı — aynı sözleşme (+ username/monitorType/level).
    pushLog: {
      search: (params) => request(`/admin/push-log/search${api.admin.smtpLog._qs(params)}`),
      summary: (params) => request(`/admin/push-log/summary${api.admin.smtpLog._qs(params)}`),
      export: (params) => request(`/admin/push-log/export${api.admin.smtpLog._qs(params)}`),
      detail: (id) => request(`/admin/push-log/${id}`),
      requeue: (id) => request(`/admin/push-log/${id}/requeue`, { method: 'POST' }),
    },
    triggerHeartbeat: () => request('/admin/system/heartbeat', { method: 'POST' }),
    getHeartbeatTimeline: (days = 1) => request(`/admin/system/heartbeat-timeline?days=${days}`),
    // Kullanıcı / oturum izleme
    getUserActivity: () => request('/admin/system/user-activity'),
    // Atıl hesaplar TAM listesi (≤ 5000; yoklanan özet ilk 500'ü taşır) — yalnız pencere açılınca / Yenile ile, yoklanmaz
    getDormantAccounts: () => request('/admin/system/user-activity/dormant'),
    // Esnek login serisi — aralık seçimi (1g/7g/30g), gün-navigasyonu, zoom
    getLoginSeries: (from, to, granularity = 'day') =>
      request(`/admin/system/user-activity/series?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}&granularity=${granularity}`),
    terminateUserSession: (username, reason) => request('/admin/system/terminate-session', {
      method: 'POST', body: JSON.stringify(reason ? { username, reason } : { username }),
    }),
    // Kullanıcı etkinliği zenginleştirmesi (2026-09-13): kullanıcı zaman çizelgesi + anomali onayı
    getUserTimeline: (username, limit = 20) => request(`/admin/system/user-activity/user/${encodeURIComponent(username)}?limit=${limit}`),
    ackAnomaly: (auditId, acknowledge = true, note) => request(`/admin/system/user-activity/anomalies/${auditId}/ack`, {
      method: 'POST', body: JSON.stringify({ acknowledge, note: note || null }),
    }),
  },

  // ── Monitoring ───────────────────────────────────────────────────────────

  monitoring: {
    /** Genişletilmiş toplu düzenleme (2026-11-19): aralık / alarm seviyesi / kanallar + grup / etiketler — TEK istek, satır satır sonuç. */
    bulkEdit: (body) => request('/monitoring/bulk-edit', { method: 'POST', body: JSON.stringify(body) }),
    /**
     * İzleme CSV'si (2026-11-19): `csvExport` türün görünen izlemelerini indirir (`team` = yalnız o takım); `csvImport`
     * CSV METNİNİ ham gövdeyle yollar — `dryRun` true → önizleme (hiçbir şey yazılmaz), false → gerçek koşum (satır satır
     * izleme uçları). Sunucu en çok 2000 satırı / 5 MB'ı işler; uzun bir koşum için sonlu uzun süre (LONG_JOB). Gerçek koşum
     * önizlemenin `planToken`'ını yollar (arada veri değiştiyse 409 `CSV_PLAN_CHANGED`, hiçbir satır yazılmaz).
     */
    csvExport: (type, { team } = {}) => {
      const q = new URLSearchParams()
      if (team != null && team !== '') q.set('team', team)
      return downloadMonitorCsv(type, q.toString())
    },
    csvImport: (type, text, { dryRun = true, signal, planToken } = {}) =>
      request(`/monitoring/csv/${encodeURIComponent(type)}/import?dry_run=${dryRun ? 'true' : 'false'}`
        + (!dryRun && planToken ? `&plan=${encodeURIComponent(planToken)}` : ''), {
        method: 'POST', body: text, headers: { 'Content-Type': 'text/csv; charset=utf-8' }, signal,
        withStatus: true, timeoutMs: LONG_JOB_TIMEOUT_MS,
      }),
    /** İzleme Panosu (2026-09-30): 9 türün tek ekranda özeti + izleme satırları; pencere saat (24 | 168).
     *  `fresh` (2026-10-01, sayfanın Yenile düğmesi): sunucunun 30 sn'lik belleğini atlar (sunucu en fazla 5 sn'de bir izin verir). */
    getOverview: (hours = 24, fresh = false) =>
      request(`/monitoring/overview?hours=${encodeURIComponent(hours)}${fresh ? '&fresh=1' : ''}`),
    // İzleme Grupları (TAKIM + izleme TÜRÜ bazlı) — autocomplete + yeniden adlandırma; server-side takım filtresi
    listGroups: (teamId, type) => {
      const p = new URLSearchParams()
      if (teamId != null && teamId !== '') p.set('teamId', teamId)
      if (type) p.set('type', type)
      const q = p.toString()
      return request('/monitoring/groups' + (q ? '?' + q : ''))
    },
    renameGroup: (id, newName) => request('/monitoring/groups/' + id, { method: 'PUT', body: JSON.stringify({ new_name: newName }) }),
    // Takımın kullanımdaki etiketleri (tüm türler + envanter) → form autocomplete (2026-09-22)
    listTags: (teamId) => request('/monitoring/tags?teamId=' + encodeURIComponent(teamId)),
    // Monitor guide + notes (hedef-bazlı: type = KEYWORD|PING, target = url/host)
    // teamId: pencerenin izlemesinin takımı — devralınan takım kılavuzu YALNIZ o takımdan (İ3 inceleme #1)
    getMonitorNotes: (type, target, teamId) =>
      request(`/monitoring/notes?type=${encodeURIComponent(type)}&target=${encodeURIComponent(target)}`
        + (teamId != null && teamId !== '' ? `&team_id=${encodeURIComponent(teamId)}` : '')),
    saveMonitorGuide: (type, target, guide) =>
      request('/monitoring/notes/guide', { method: 'PUT', body: JSON.stringify({ type, target, guide }) }),
    addMonitorNote: (data) => request('/monitoring/notes', { method: 'POST', body: JSON.stringify(data) }),
    updateMonitorNote: (id, data) => request(`/monitoring/notes/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteMonitorNote: (id) => request(`/monitoring/notes/${id}`, { method: 'DELETE' }),

    // Incidents Overview (AlertEvent tabanlı — tüm monitörlerin olayları)
    incidents: {
      // scope: mine | others | all (2026-09-28, org geneli salt okunur olaylar; varsayılan mine gönderilmez)
      // 2026-11-13: sunucu süzgeçleri (level CSV, teamId, acknowledged, teamless, mine, resolvedSince, recurring)
      list: (params = {}) => request(`/monitoring/incidents${incidentsQuery(params)}`),
      /** Kesin özet (2026-11-13): sayılar + MTTA/MTTR + en uzun açık + takım seçenekleri. Eski sunucu → 404 / {status}. */
      summary: (params = {}) => {
        const q = new URLSearchParams()
        if (params.scope) q.set('scope', params.scope)
        if (params.fresh) q.set('fresh', 'true')
        const qs = q.toString()
        return request(`/monitoring/incidents/summary${qs ? '?' + qs : ''}`, { withStatus: true })
      },
      /** Dışa aktarım (2026-11-13): JSON satırları (istemci Excel'i kurar) — liste süzgeçleriyle aynı, en çok 10 000 satır. */
      exportJson: (params = {}) => request(`/monitoring/incidents/export${incidentsQuery({ ...params, format: 'json' })}`, { timeoutMs: EXPORT_FETCH_TIMEOUT_MS, withStatus: true }),
      /** Dışa aktarım CSV — sunucunun dosyası indirilir ({ success, name, truncated }). */
      exportCsv: (params = {}) => downloadIncidentsCsv(incidentsQuery({ ...params, format: 'csv' })),
      // Tekil olay — e-posta derin linki (?incident=<id>) sayfalı listede olmayan olayı da açabilsin.
      get:           (id) => request(`/monitoring/incidents/${id}`),
      comments:      (id) => request(`/monitoring/incidents/${id}/comments`),
      addComment:    (id, body) => request(`/monitoring/incidents/${id}/comments`, { method: 'POST', body: JSON.stringify({ body }) }),
      deleteComment: (commentId) => request(`/monitoring/incidents/comments/${commentId}`, { method: 'DELETE' }),
      remove:        (id) => request(`/monitoring/incidents/${id}`, { method: 'DELETE' }),
    },

    // Maintenance Windows (bakım penceresi)
    maintenance: {
      list:   () => request('/monitoring/maintenance'),
      active: () => request('/monitoring/maintenance/active'),
      create: (data) => request('/monitoring/maintenance', { method: 'POST', body: JSON.stringify(data) }),
      update: (id, data) => request(`/monitoring/maintenance/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
      remove: (id) => request(`/monitoring/maintenance/${id}`, { method: 'DELETE' }),
      pause:  (id) => request(`/monitoring/maintenance/${id}/pause`, { method: 'POST' }),
      resume: (id) => request(`/monitoring/maintenance/${id}/resume`, { method: 'POST' }),
      quick:  (data) => request('/monitoring/maintenance/quick', { method: 'POST', body: JSON.stringify(data) }),
      // İ1 madde 1 (2026-12-03): tek tıkla bakımın salt okunur önizlemesi — başlatılabilir mi, etkilenen izlemeler, hedefi
      // şu an susturan pencereler. Eski sunucu 404 / 405 → withStatus ile ayırt edilir ("bu sürümde yok").
      quickPreview: (data, { signal } = {}) => request('/monitoring/maintenance/quick/preview',
        { method: 'POST', body: JSON.stringify(data), withStatus: true, timeoutMs: 20_000, signal }),
    },

    // Süreli duraklatma (İ2 §7, 2026-12-03): izlemeyi duraklatır ve kendiliğinden devam edeceği anı planlar. Eski sunucu
    // 404 / 405 → withStatus ile ayırt edilir ("bu sürümde yok").
    pausePlans: {
      list:     (type, { signal } = {}) => request(`/monitoring/pause-plans?type=${encodeURIComponent(type)}`,
        { withStatus: true, timeoutMs: 20_000, signal }),
      schedule: (type, id, data) => request(`/monitoring/pause-plans/${encodeURIComponent(type)}/${encodeURIComponent(id)}`,
        { method: 'POST', body: JSON.stringify(data), withStatus: true }),
      cancel:   (type, id) => request(`/monitoring/pause-plans/${encodeURIComponent(type)}/${encodeURIComponent(id)}`,
        { method: 'DELETE', withStatus: true }),
    },

    // Alarm fırtınası (alert storm) ayarları — "Alert Settings" bölümü
    storm: {
      // Takım bazlı fırtına gözlemi (2026-09-30): alerts.read kapısı, görüş kapsamı sunucuda
      status:    (fresh = false) => request('/monitoring/storm/status' + (fresh ? '?fresh=1' : '')),
      history:   (p = {}) => { const q = new URLSearchParams(); for (const [k, v] of Object.entries(p)) if (v !== undefined && v !== null && v !== '') q.set(k, v); const s = q.toString(); return request('/monitoring/storm/history' + (s ? '?' + s : '')) },
      analytics: (p = {}) => { const q = new URLSearchParams(); for (const [k, v] of Object.entries(p)) if (v !== undefined && v !== null && v !== '') q.set(k, v); const s = q.toString(); return request('/monitoring/storm/analytics' + (s ? '?' + s : '')) },
      detail:    (id) => request(`/monitoring/storm/${encodeURIComponent(id)}`),
      getSettings:  () => request('/monitoring/storm/settings'),
      saveSettings: (data) => request('/monitoring/storm/settings', { method: 'PUT', body: JSON.stringify(data) }),
    },

    // Uptime
    // scope 'mine' (varsayılan) | 'all' (org geneli görünürlük, 2026-09-26): kartlar `can_manage` + `team_id` taşır
    getUptimeOverview:    (scope = 'mine') => request(`/monitoring/uptime/overview${scope === 'all' ? '?scope=all' : ''}`),
    getUptimeHistory:     (domain, hours = 24) => request(`/monitoring/uptime/${encodeURIComponent(domain)}/history?hours=${hours}`),

    // ── Kontrol Geçmişi v2 — TÜM türlerin tek history istemcisi (CheckHistoryTab kullanır) ──
    // kind: keyword|ping|port|http|domain|page|scripted|dns|uptime-http|uptime-ssl
    // (uptime türlerinde id = domain, params.port yalnız uptime-http'de anlamlı)
    // params: { from, to, days, status, changedOnly, page (0-tabanlı), size, port }
    getCheckHistory: (kind, id, params = {}) => {
      const q = historyQuery(params)
      return request(`${historyPath(kind, id)}${q ? `?${q}` : ''}`)
    },
    // CSV indirme <a href download> ile yapılır (session cookie same-origin) — fetch değil.
    getCheckHistoryCsvUrl: (kind, id, params = {}) => {
      const q = historyQuery({ ...params, format: 'csv' })
      return `${BASE}${historyPath(kind, id)}${q ? `?${q}` : ''}`
    },

    // Port
    getPortMonitors:   () => request('/monitoring/port'),
    createPortMonitor: (data) => request('/monitoring/port', { method: 'POST', body: JSON.stringify(data) }),
    updatePortMonitor: (id, data) => request(`/monitoring/port/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deletePortMonitor: (id) => request(`/monitoring/port/${id}`, { method: 'DELETE' }),
    triggerPortCheck:  (id) => request(`/monitoring/port/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testPortMonitor:   (data) => request('/monitoring/port/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // Vekil bilgisi (2026-09-24): tanımlı mı + CONNECT tüneline izin verilen portlar (form notları)
    getPortProxyInfo:  () => request('/monitoring/port/proxy-info'),
    getPortResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/port/${id}/response-series${q ? `?${q}` : ''}`)
    },
    // Port uçtan uca tanılama (2026-10-05) — gövdesiz POST; vekil tanımlıysa sunucu iki yolu da dener. 75 sn tavan, withStatus.
    diagnosePort: async (id, _body, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/port/${id}/diagnose`, {
          method: 'POST', withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    // Kuantum paket K-B (2026-12-24): port 22 izlemesinde istenince SSH PQ anahtar değişimi denetimi. Kimlik doğrulama YOK,
    // hiçbir şey saklanmaz, alarm üretmez. Sunucu en çok 2 × zaman aşımı + 10 sn (≤ 130 sn) bekler; istemci 150 sn.
    portSshPq: async (id, { signal } = {}) => {
      const dl = deadlineSignal(signal, 150000)
      try {
        return await request(`/monitoring/port/${id}/ssh-pq`, {
          method: 'POST', withStatus: true, timeoutMs: 150000, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    portDiagnoseHistory: (id) => request(`/monitoring/port/${id}/diagnose/history`, { withStatus: true }),
    portDiagnoseRun: (id, runId) => request(`/monitoring/port/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),

    // DNS
    // Canlı teyit zincirleri ("Teyit denemesi X/N") — detay modalları 30sn'de bir poll eder
    getConfirmations:  (domain) => request(`/monitoring/confirmations${domain ? `?domain=${encodeURIComponent(domain)}` : ''}`),
    getDnsMonitors:    () => request('/monitoring/dns'),
    createDnsMonitor:  (data) => request('/monitoring/dns', { method: 'POST', body: JSON.stringify(data) }),
    updateDnsMonitor:  (id, data) => request(`/monitoring/dns/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteDnsMonitor:  (id) => request(`/monitoring/dns/${id}`, { method: 'DELETE' }),
    triggerDnsCheck:   (id) => request(`/monitoring/dns/${id}/check`, { method: 'POST' }),
    getDnsResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/dns/${id}/response-series${q ? `?${q}` : ''}`)
    },
    getDnsDetails:     (id) => request(`/monitoring/dns/${id}/details`),
    testDnsMonitor:    (data) => request('/monitoring/dns/test', { method: 'POST', body: JSON.stringify(data) }),
    // DNS uçtan uca tanılama (2026-10-05) — gövdesiz POST; çözücüler + yetkili ad sunucuları. 75 sn tavan, withStatus.
    diagnoseDns: async (id, _body, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/dns/${id}/diagnose`, {
          method: 'POST', withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    dnsDiagnoseHistory: (id) => request(`/monitoring/dns/${id}/diagnose/history`, { withStatus: true }),
    dnsDiagnoseRun: (id, runId) => request(`/monitoring/dns/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),

    // Keyword
    getKeywordMonitors:   () => request('/monitoring/keyword'),
    createKeywordMonitor: (data) => request('/monitoring/keyword', { method: 'POST', body: JSON.stringify(data) }),
    updateKeywordMonitor: (id, data) => request(`/monitoring/keyword/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteKeywordMonitor: (id) => request(`/monitoring/keyword/${id}`, { method: 'DELETE' }),
    triggerKeywordCheck:  (id) => request(`/monitoring/keyword/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testKeyword:          (data) => request('/monitoring/keyword/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // Aynı URL'yi izleyen diğer keyword izlemeleri (kw 2026-11-05): görebildikleri (≤ 20, ad + takım + kelime) + göremediği
    // takımlardaki SAYI. `withStatus`: 404 / 405 = eski sunucu (uyarı gösterilmez, "yok" denmez).
    keywordSameUrl: (url, excludeId) => {
      const q = historyQuery({ url, excludeId })
      return request(`/monitoring/keyword/same-url${q ? `?${q}` : ''}`, { withStatus: true })
    },
    // Keyword uçtan uca tanılama (2026-10-04) — HTTP tanılamasının aynası: 60 sn sunucu tavanı → istemci 75 sn bekler;
    // withStatus: 429 / 403 / 404 pencerede ayırt edilsin.
    diagnoseKeyword: async (id, { compare = true } = {}, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/keyword/${id}/diagnose`, {
          method: 'POST', body: JSON.stringify({ compare: compare !== false }), withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    keywordDiagnoseHistory: (id) => request(`/monitoring/keyword/${id}/diagnose/history`, { withStatus: true }),
    keywordDiagnoseRun: (id, runId) => request(`/monitoring/keyword/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),
    // Keyword içerik değişimi / grafik / canlı eşleşmeler (kw paket D + E2, 2026-11-05) — withStatus: 404 / 405 (eski sunucu =
    // "desteklenmiyor"), 409 (değişim kapalı / sayfa okunamadı), 429 (eşleşme kotası) ayırt edilsin.
    keywordChange: (id) => request(`/monitoring/keyword/${id}/change`, { withStatus: true }),
    takeKeywordBaseline: (id) => request(`/monitoring/keyword/${id}/change/baseline`, { method: 'POST', withStatus: true }),
    clearKeywordBaseline: (id) => request(`/monitoring/keyword/${id}/change/baseline`, { method: 'DELETE', withStatus: true }),
    keywordContentSeries: (id, { days, from, to } = {}) => {
      const q = historyQuery({ days, from, to })
      return request(`/monitoring/keyword/${id}/content-series${q ? `?${q}` : ''}`, { withStatus: true })
    },
    keywordMatches: async (id, { signal } = {}) => {
      // Canlı ölçüm (sunucu toplam bütçesi ≤ 120 sn) — istemci 130 sn bekler
      const dl = deadlineSignal(signal, 130000)
      try {
        return await request(`/monitoring/keyword/${id}/matches`, { method: 'POST', withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}) })
      } finally {
        dl.done()
      }
    },
    getKeywordResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/keyword/${id}/response-series${q ? `?${q}` : ''}`)
    },

    // Page Integrity (Sayfa Bütünlüğü) — 9. tür
    getPageMonitors:   () => request('/monitoring/page'),
    createPageMonitor: (data) => request('/monitoring/page', { method: 'POST', body: JSON.stringify(data) }),
    updatePageMonitor: (id, data) => request(`/monitoring/page/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deletePageMonitor: (id) => request(`/monitoring/page/${id}`, { method: 'DELETE' }),
    triggerPageCheck:  (id) => request(`/monitoring/page/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testPage:          (data) => request('/monitoring/page/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    getPageResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/page/${id}/response-series${q ? `?${q}` : ''}`)
    },
    // checkId (2026-11-13): yalnız o kontrolün sorunları (eski sunucu yok sayar → pencere listesi döner, istemci süzer)
    getPageIssues:     (id, { issueType, days, limit, checkId } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ issueType, days, limit, checkId }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/page/${id}/issues${q ? `?${q}` : ''}`)
    },
    // Sayfa Bütünlüğü uçtan uca tanılama (2026-10-05) — keyword tanılamasının aynası: 60 sn sunucu tavanı → istemci 75 sn
    // bekler; withStatus: 429 / 403 / 404 pencerede ayırt edilsin.
    diagnosePage: async (id, { compare = true } = {}, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/page/${id}/diagnose`, {
          method: 'POST', body: JSON.stringify({ compare: compare !== false }), withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    pageDiagnoseHistory: (id) => request(`/monitoring/page/${id}/diagnose/history`, { withStatus: true }),
    pageDiagnoseRun: (id, runId) => request(`/monitoring/page/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),
    // Sayfa Bütünlüğü → "Kaynak analizi" (2026-10-31): kullanıcı isteyince başlar, sunucuda arka planda koşar. withStatus:
    // 409 RESOURCE_SCAN_RUNNING (gövdede süren koşu — izlenir), 429 RATE_LIMITED / RESOURCE_SCAN_BUSY, 403 / 404 ayırt edilsin.
    // Çok sayfalı analiz (prs3 G): `body` = { scope: 'site', max_pages: N }; gövdesiz = bugünkü tek sayfa analizi (eski
    // sunucu gövdeyi bilmez → tek sayfa döner; ekran yanıttaki `scope`'tan anlar).
    startResourceScan: (id, body) => request(`/monitoring/page/${id}/resource-scans`, body
      ? { method: 'POST', body: JSON.stringify(body), withStatus: true } : { method: 'POST', withStatus: true }),
    resourceScans: (id, limit = 200) => request(`/monitoring/page/${id}/resource-scans?limit=${encodeURIComponent(limit)}`, { withStatus: true }),
    resourceScan: (id, scanId) => request(`/monitoring/page/${id}/resource-scans/${encodeURIComponent(scanId)}`, { withStatus: true }),
    // İptal (r177): yalnız RUNNING (409 RESOURCE_SCAN_NOT_RUNNING); 404 / 405 kodsuz = eski sunucu → ekran düğmeyi gizler.
    cancelResourceScan: (id, scanId) => request(`/monitoring/page/${id}/resource-scans/${encodeURIComponent(scanId)}/cancel`,
      { method: 'POST', withStatus: true }),
    // Görsel aracı (2026-11-14): taramanın bulduğu bir görselin özgün baytları (ikili yanıt; kapı = "Şimdi kontrol et") ve
    // "not ne olurdu?" projeksiyonu (kapı = analizi okuma; sunucu dışarı istek atmaz, bir şey yazmaz). 404 / 405 kodsuz =
    // eski sunucu → ekran "bu sürümde desteklenmiyor" der (isEndpointUnsupported).
    resourceScanImage: (id, scanId, url, { signal, timeoutMs } = {}) => fetchResourceScanImage(id, scanId, url, signal, timeoutMs),
    resourceScanImageProjection: (id, scanId, body) => request(
      `/monitoring/page/${id}/resource-scans/${encodeURIComponent(scanId)}/image-projection`,
      { method: 'POST', body: JSON.stringify(body || {}), withStatus: true }),
    // Performans bütçesi (prs3 F1): okuma = analiz listesiyle aynı kapı; yazma = izlemeyi düzenleme kapısı. PUT gövdesi
    // YALNIZ değişen alanlar (null = sınır kaldırılır). withStatus: 404 / 405 = eski sunucu (uç yok) → "desteklemiyor".
    resourceBudget: (id) => request(`/monitoring/page/${id}/resource-budget`, { withStatus: true }),
    saveResourceBudget: (id, body) => request(`/monitoring/page/${id}/resource-budget`,
      { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true }),
    // Eğilim (prs3 F2): tamamlanmış analizlerin özet noktaları (≤ 200) + en çok büyüyen nesneler. `days` 30 / 90 / 365.
    resourceScanTrend: (id, days = 90) => request(`/monitoring/page/${id}/resource-scans/trend?days=${encodeURIComponent(days)}`,
      { withStatus: true }),

    // Sayfa Hızı (Page Speed)
    getPageSpeedMonitors:   () => request('/monitoring/pagespeed'),
    createPageSpeedMonitor: (data) => request('/monitoring/pagespeed', { method: 'POST', body: JSON.stringify(data) }),
    updatePageSpeedMonitor: (id, data) => request(`/monitoring/pagespeed/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deletePageSpeedMonitor: (id) => request(`/monitoring/pagespeed/${id}`, { method: 'DELETE' }),
    triggerPageSpeedCheck:  (id) => request(`/monitoring/pagespeed/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testPageSpeed:          (data) => request('/monitoring/pagespeed/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    getPageSpeedSeries: (id, { from, to, days, metric } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days, metric }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/pagespeed/${id}/response-series${q ? `?${q}` : ''}`)
    },
    // Sunucu sayfalaması + süzgeç (2026-11-14, madde 6): page / size (≤ 200), type (js|css|img|font|other),
    // party (first|third), failed. Yanıt: resources, total, filtered_total, page, size, facets, breaches.
    getPageSpeedResources: (id, { checkId, limit, page, size, type, party, failed } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ checkId, limit, page, size, type, party, failed: failed ? 'true' : undefined })
          .filter(([, v]) => v != null && v !== '' && v !== 'all')),
      ).toString()
      return request(`/monitoring/pagespeed/${id}/resources${q ? `?${q}` : ''}`)
    },
    // Şelale (2026-11-15, Sayfa Hızı 2. sürüm): ölçümün ana HTML fazları + kaynakları başlangıç anına göre (≤ 2000).
    // Yanıt: {check_id, check: {…fazlar}|null, resources: [{url, type, bytes, duration_ms, start_ms, http_status, …}],
    // total, truncated, has_start}. checkId yoksa son ölçüm. Süre sınırlı (varsayılan okuma zaman aşımı).
    getPageSpeedWaterfall: (id, { checkId } = {}) => request(
      `/monitoring/pagespeed/${encodeURIComponent(id)}/waterfall${checkId != null ? `?checkId=${encodeURIComponent(checkId)}` : ''}`),
    // Sayfa Hızı → görsel aracı köprüsü: ölçümün SAKLADIĞI görselin özgün baytları (kaynak analizi görseliyle aynı yanıt biçimi,
    // aynı süre sınırı ve hata kodları). Adres saklı değilse 404 RESOURCE_IMAGE_NOT_FOUND.
    pageSpeedImage: (id, url, { signal, timeoutMs, checkId } = {}) => fetchPageSpeedImage(id, url, signal, timeoutMs, checkId),
    // Seçili ölçümün TÜM kaynakları CSV (sunucu akıtır) — tavan: ölçümün kaynak tavanı.
    downloadPageSpeedResourcesCsv: (id, { checkId, type, party, failed } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ checkId, type, party, failed: failed ? 'true' : undefined })
          .filter(([, v]) => v != null && v !== '' && v !== 'all')),
      ).toString()
      return downloadPageSpeedResourcesCsv(id, q)
    },
    // Tür kırılımı zaman serisi (madde 15): {points:[{ts, html, js, css, img, font, other, n}]} — kırılımsız kova null.
    getPageSpeedTypeSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/pagespeed/${id}/type-series${q ? `?${q}` : ''}`, { withStatus: true })
    },
    // Sayfa Hızı uçtan uca tanılama (2026-10-05) — Sayfa Bütünlüğü ile aynı sözleşme.
    diagnosePageSpeed: async (id, { compare = true } = {}, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/pagespeed/${id}/diagnose`, {
          method: 'POST', body: JSON.stringify({ compare: compare !== false }), withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    pageSpeedDiagnoseHistory: (id) => request(`/monitoring/pagespeed/${id}/diagnose/history`, { withStatus: true }),
    pageSpeedDiagnoseRun: (id, runId) => request(`/monitoring/pagespeed/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),

    // Veritabanı Sorgu İzleme (11. tür, 2026-10-31). withStatus: alan hataları (400 VALIDATION_FAILED / DBQUERY_SQL_REJECTED …),
    // 409 / 429 ve sunucu iletisi çağırana gövdeyle döner — form hatayı alanın altına yazar.
    getDbQueryMonitors:   () => request('/monitoring/dbquery'),
    createDbQueryMonitor: (data) => request('/monitoring/dbquery', { method: 'POST', body: JSON.stringify(data), withStatus: true }),
    updateDbQueryMonitor: (id, data) => request(`/monitoring/dbquery/${id}`, { method: 'PUT', body: JSON.stringify(data), withStatus: true }),
    deleteDbQueryMonitor: (id) => request(`/monitoring/dbquery/${id}`, { method: 'DELETE' }),
    triggerDbQueryCheck:  (id) => request(`/monitoring/dbquery/${id}/check`, { method: 'POST', withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testDbQuery:          (data) => request('/monitoring/dbquery/test', { method: 'POST', body: JSON.stringify(data), withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    dbQuerySqlCheck:      (sql, dbType, { signal } = {}) => request('/monitoring/dbquery/sql-check', {
      method: 'POST', body: JSON.stringify({ sql, db_type: dbType }), withStatus: true, ...(signal ? { signal } : {}),
    }),
    // Güvenli düzeltme önerileri (SQL Server NOLOCK / satır sınırı) — veritabanına gitmez, deneme kotası harcamaz; önerilen
    // SQL sunucuda güvenlik denetiminden geçmiştir. 404 / 405 = sunucu desteklemiyor (eski sürüm).
    dbQuerySqlFix:        (body) => request('/monitoring/dbquery/sql-fix', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    dbQueryPlanCheck:     (profileId, sql) => request('/monitoring/dbquery/plan-check', {
      method: 'POST', body: JSON.stringify({ profile_id: profileId, sql }), withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS,
    }),
    dbQuerySchedulePreview: (schedule, { signal } = {}) => request('/monitoring/dbquery/schedule-preview', {
      method: 'POST', body: JSON.stringify(schedule), withStatus: true, ...(signal ? { signal } : {}),
    }),
    getDbQuerySeries: (id, { from, to, days, metric } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days, metric }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/dbquery/${id}/response-series${q ? `?${q}` : ''}`)
    },
    // Geriye dönük eşik denemesi: saklı zamanlanmış ölçümler yeni eşiklerle (DB'ye sorgu GİTMEZ; satır verisi yok)
    dbQueryBacktest: (id, body) => request('/monitoring/dbquery/' + id + '/backtest', { method: 'POST', body: JSON.stringify(body), withStatus: true }),
    // Kayıtlı bağlantılar (takım belgesi; paylaşımla açılmaz) — parola asla dönmez (password_set).
    dbConnections:        (teamId) => request(`/monitoring/dbquery/connections${teamId != null ? `?team_id=${encodeURIComponent(teamId)}` : ''}`, { withStatus: true }),
    createDbConnection:   (data) => request('/monitoring/dbquery/connections', { method: 'POST', body: JSON.stringify(data), withStatus: true }),
    updateDbConnection:   (id, data) => request(`/monitoring/dbquery/connections/${id}`, { method: 'PUT', body: JSON.stringify(data), withStatus: true }),
    deleteDbConnection:   (id) => request(`/monitoring/dbquery/connections/${id}`, { method: 'DELETE', withStatus: true }),
    testDbConnection:     (id) => request(`/monitoring/dbquery/connections/${id}/test`, { method: 'POST', withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testDbConnectionDraft: (data) => request('/monitoring/dbquery/connections/test', { method: 'POST', body: JSON.stringify(data), withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // Bağlantı sağlık özeti (son 24 sa: çalışma / hata sayısı, kullanan izlemeler) — takım belgesi, paylaşımla açılmaz.
    // 404 / 405 = sunucu desteklemiyor (eski sürüm).
    dbConnectionHealth:   (id) => request(`/monitoring/dbquery/connections/${id}/health`, { withStatus: true }),
    // Takım sorgu şablonları
    dbQueryTemplates:      (teamId) => request(`/monitoring/dbquery/templates${teamId != null ? `?team_id=${encodeURIComponent(teamId)}` : ''}`, { withStatus: true }),
    createDbQueryTemplate: (data) => request('/monitoring/dbquery/templates', { method: 'POST', body: JSON.stringify(data), withStatus: true }),
    updateDbQueryTemplate: (id, data) => request(`/monitoring/dbquery/templates/${id}`, { method: 'PUT', body: JSON.stringify(data), withStatus: true }),
    deleteDbQueryTemplate: (id) => request(`/monitoring/dbquery/templates/${id}`, { method: 'DELETE', withStatus: true }),
    // Alarm anındaki sorgu sonucu (paylaşımla okuyana satır yok: hidden)
    dbQueryAlertRows:      (alertId) => request(`/monitoring/dbquery/alerts/${encodeURIComponent(alertId)}/rows`, { withStatus: true }),

    // Nabız İzleme (12. tür, 2026-11-26) — pasif tür: işler SiteMonitor'e sinyal gönderir, "Şimdi kontrol et" yok.
    // withStatus: alan hataları (400 VALIDATION_FAILED), 403 HEARTBEAT_KEY_OWN_TEAM, 409 HEARTBEAT_KEY_CHANGED / DUPLICATE_RECORD
    // ve sunucu iletisi çağırana gövdeyle döner. Anahtar (`key`) YALNIZ oluşturma / yenileme yanıtında bir kez gelir —
    // çağıran onu yalnız açılış penceresinin ref'inde tutar (hiçbir depoya, tosta, URL'ye yazılmaz).
    getHeartbeatMonitors:    () => request('/monitoring/heartbeat', { withStatus: true }),
    createHeartbeatMonitor:  (data) => request('/monitoring/heartbeat', { method: 'POST', body: JSON.stringify(data), withStatus: true }),
    updateHeartbeatMonitor:  (id, data) => request(`/monitoring/heartbeat/${id}`, { method: 'PUT', body: JSON.stringify(data), withStatus: true }),
    deleteHeartbeatMonitor:  (id) => request(`/monitoring/heartbeat/${id}`, { method: 'DELETE', withStatus: true }),
    // Anahtar yenileme: { overlap_minutes: 0 | 60 | 1440, expected_hint? } → { key, key_hint, key_created_at, prev_key_expires_at, data }
    rotateHeartbeatKey:      (id, { overlap_minutes = 0, expected_hint } = {}) => request(`/monitoring/heartbeat/${id}/key`, {
      method: 'POST', withStatus: true,
      body: JSON.stringify(expected_hint !== undefined ? { overlap_minutes, expected_hint } : { overlap_minutes }),
    }),
    // Yenileme sonrası örtüşmeyi (eski anahtarın geçerlilik süresini) hemen bitirir
    revokePreviousHeartbeatKey: (id) => request(`/monitoring/heartbeat/${id}/key/previous`, { method: 'DELETE', withStatus: true }),
    // Anahtarı YENİDEN göster (2026-12-25): yenileme yetkisi (kendi takım). POST + no-store; { key, key_hint, created_at }
    // yalnız çağıranın bileşen durumunda yaşar. 404 HEARTBEAT_NO_KEY, 409 HEARTBEAT_KEY_NOT_STORED | _UNREADABLE, 429.
    revealHeartbeatKey:      (id, { signal } = {}) => request(`/monitoring/heartbeat/${id}/key/reveal`, {
      method: 'POST', withStatus: true, timeoutMs: 20_000, ...(signal ? { signal } : {}),
    }),
    // Zamanlama önizlemesi (dbquery gövdesi + grace_seconds) → next[] + deadlines[]; 20 sn'de yanıt yoksa "bilinmiyor"
    heartbeatSchedulePreview: (schedule, { signal } = {}) => request('/monitoring/heartbeat/schedule-preview', {
      method: 'POST', body: JSON.stringify(schedule), withStatus: true, timeoutMs: 20_000, ...(signal ? { signal } : {}),
    }),
    // { signal, timeoutMs } (H1, 2026-12-25): ilk sinyal bekleyicisi her yoklamayı iptal edebilsin / sınırlayabilsin
    getHeartbeatHistory: (id, q = {}, { signal, timeoutMs } = {}) => {
      const qs = new URLSearchParams(
        Object.fromEntries(Object.entries(q || {}).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/heartbeat/${id}/history${qs ? `?${qs}` : ''}`, {
        withStatus: true, ...(signal ? { signal } : {}), ...(timeoutMs ? { timeoutMs } : {}),
      })
    },
    getHeartbeatSeries: (id, { from, to, days, metric } = {}) => {
      const qs = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days, metric }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/heartbeat/${id}/response-series${qs ? `?${qs}` : ''}`)
    },
    // Beklenen anlar ve sonuçları (zamanında / geç / kaçırıldı / başarısız / sürüyor / bekleniyor) — 1 / 7 / 30 gün
    getHeartbeatTimeline: (id, days = 7) => request(`/monitoring/heartbeat/${id}/timeline?days=${encodeURIComponent(days)}`, { withStatus: true }),
    // Son reddedilen istekler (H1 A3, 2026-12-25): { items[{id, at, reason, signal, source_ip?, user_agent?}], keep, reasons }.
    // IP / UA kimlik izidir — yalnız genel yönetici + AUDIT görür (sunucu maskeler). 404 / 405 eski pod = "bu sürümde yok".
    getHeartbeatRejections: (id, { signal } = {}) => request(`/monitoring/heartbeat/${id}/rejections`, {
      withStatus: true, timeoutMs: 20_000, ...(signal ? { signal } : {}),
    }),

    // Senaryo İzleme (Scripted Check / k6) — 10. tür
    getScriptedMonitors:   () => request('/monitoring/scripted'),
    createScriptedMonitor: (data) => request('/monitoring/scripted', { method: 'POST', body: JSON.stringify(data) }),
    updateScriptedMonitor: (id, data) => request(`/monitoring/scripted/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteScriptedMonitor: (id) => request(`/monitoring/scripted/${id}`, { method: 'DELETE' }),
    // withStatus: kayıt sonrası doğrulama bandı bekleme süresini (429) hata tostundan AYIRIR (ScriptedMonitorPage.runSmokeCheck)
    triggerScriptedCheck:  (id) => request(`/monitoring/scripted/${id}/check`, { method: 'POST', withStatus: true }),
    // withStatus (2026-10-31): 403 / 404 / 409 SECRET_UNREADABLE / 429 ret gövdeleri (`field`, `file_reads`, `code`)
    // test panelinde ayrı anlatılır. Gövde: script, timeoutSeconds, useProxy, env [{name, value, secret, keep?}],
    // monitorId (düzenlemede — `keep` satırları izlemenin kayıtlı şifreli değeriyle koşar).
    testScripted:          (data) => request('/monitoring/scripted/test', { method: 'POST', body: JSON.stringify(data), withStatus: true, timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // Zamanlama önizlemesi (dbquery ile aynı gövde / yanıt; en kısa aralık sentetik izlemeninki)
    scriptedSchedulePreview: (schedule, { signal } = {}) => request('/monitoring/scripted/schedule-preview', {
      method: 'POST', body: JSON.stringify(schedule), withStatus: true, ...(signal ? { signal } : {}),
    }),
    // Sayfa Hızı zamanlama önizlemesi (2026-11-15, 2. sürüm madde 14): aynı gövde / yanıt; en kısa aralık 5 dk
    // Süre sınırı (zaman aşımsız istek yok): önizleme salt okunur bir hesaptır, 20 sn'de yanıt yoksa "bilinmiyor"
    pageSpeedSchedulePreview: (schedule, { signal } = {}) => request('/monitoring/pagespeed/schedule-preview', {
      method: 'POST', body: JSON.stringify(schedule), withStatus: true, timeoutMs: 20_000, ...(signal ? { signal } : {}),
    }),
    // Bağlantı teşhisi: aynı hedefe vekil/CA kombinasyonlarıyla k6 sondası — "Java çekiyor,
    // k6 çekmiyor" ayrımını ÖLÇER. İzleme havuzunu tüketmez (ayrı semafor), bacaklar sırayla koşar.
    diagnoseScripted:      (id, url) => request(`/monitoring/scripted/${id}/diagnose`,
                             { method: 'POST', body: JSON.stringify(url ? { url } : {}), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // Gizli env değerini GÖSTER (2026-10-19): yalnız global yönetici / takımı yöneten yönetici (satırın `can_reveal`).
    // POST + no-store; yanıt { name, value } yalnız çağıranın bileşen durumunda yaşar — hiçbir depoya yazılmaz.
    revealScriptedSecret:  (id, name) => request(`/monitoring/scripted/${id}/env/${encodeURIComponent(name)}/reveal`,
                             { method: 'POST' }),
    // Sürüm geçmişi: liste gövde taşımaz (yüzlerce sürümde yanıt şişmesin), önizleme ayrı çağrı.
    getScriptedVersions:   (id) => request(`/monitoring/scripted/${id}/versions`),
    getScriptedVersion:    (id, versionId) => request(`/monitoring/scripted/${id}/versions/${versionId}`),
    // ── Yapılandırma değişiklik geçmişi (kim/ne zaman/hangi IP/neyi değiştirdi) ──
    // Script SÜRÜMLERİYLE karıştırmayın: orası script gövdesinin sürümleri, burası ayarların geçmişi.
    getChanges: (kind, id, params = {}) => {
      const q = new URLSearchParams()
      Object.keys(params).forEach(k => { if (params[k] != null && params[k] !== '') q.set(k, params[k]) })
      const qs = q.toString()
      return request(`/monitoring/changes/${kind}/${id}${qs ? '?' + qs : ''}`)
    },
    getChangeDetail: (kind, id, seq) => request(`/monitoring/changes/${kind}/${id}/${seq}`),
    // R3 öneri 8 (2026-12-10): bir güncellemenin etkisi (önce / sonra alarm, erişilebilirlik, yanıt). withStatus: eski pod 404 / 405.
    getChangeImpact: (kind, id, seq, opts = {}) => request(`/monitoring/changes/${kind}/${id}/${seq}/impact`,
      { withStatus: true, timeoutMs: 20000, signal: opts.signal }),
    getRecentChanges: (params = {}) => {
      const q = new URLSearchParams()
      Object.keys(params).forEach(k => { if (params[k] != null && params[k] !== '') q.set(k, params[k]) })
      const qs = q.toString()
      return request(`/monitoring/changes/recent${qs ? '?' + qs : ''}`)
    },
    // İzleme Değişiklikleri özet kartları (2026-09-28): pencere + takım için olay dağılımı, günlük eğri (tz = istemcinin
    // IANA saat dilimi), en çok değişen izlemeler, kişiler. Liste ucundan AYRI — sayfa çevirmek bunu yeniden istemez.
    getChangeSummary: (params = {}) => {
      const q = new URLSearchParams()
      Object.keys(params).forEach(k => { if (params[k] != null && params[k] !== '') q.set(k, params[k]) })
      const qs = q.toString()
      return request(`/monitoring/changes/summary${qs ? '?' + qs : ''}`)
    },
    // Geri döndürme: geçmişi EZMEZ, RESTORE olaylı yeni bir satır üretir (sunucu tarafında).
    restoreChange: (kind, id, seq, note) => request(`/monitoring/changes/${kind}/${id}/${seq}/restore`,
      { method: 'POST', body: JSON.stringify(note ? { changeNote: note } : {}) }),
    // Otomatik taslak — DOĞRULAMA YAPMAYAN ayrı uç (PUT /scripted/{id} her çağrıda k6 çalıştırıyor).
    saveScriptedDraft:     (data) => request('/monitoring/scripted/draft', { method: 'PUT', body: JSON.stringify(data) }),
    getScriptedDrafts:     () => request('/monitoring/scripted/drafts'),
    deleteScriptedDraft:   (monitorKey) => request(`/monitoring/scripted/draft/${monitorKey}`, { method: 'DELETE' }),
    getScriptedResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/scripted/${id}/response-series${q ? `?${q}` : ''}`)
    },
    // Adım (k6 group) süre trendi (2026-10-31, k6r D4): yalnız zamanlanmış koşumlar, en sık ≤ 15 adım.
    // withStatus: eski sunucunun 404/405'i "bu sürüm desteklemiyor" diye ayrılır (okuma hatasından AYRI durum).
    scriptedStepSeries:    (id, days = 7) => request(`/monitoring/scripted/${id}/step-series?days=${encodeURIComponent(days)}`,
                             { withStatus: true }),

    // Şablon kütüphanesi — Genel (teamId null) + Takım katmanları.
    // Yanıt satır başına can_edit/can_delete/can_promote/... taşır; UI yetkiyi YENİDEN HESAPLAMAZ.
    getScriptedTemplates:   (scope) => request(`/monitoring/scripted/templates${scope ? `?scope=${scope}` : ''}`),
    getScriptedTemplate:    (id) => request(`/monitoring/scripted/templates/${id}`),
    createScriptedTemplate: (data) => request('/monitoring/scripted/templates', { method: 'POST', body: JSON.stringify(data) }),
    updateScriptedTemplate: (id, data) => request(`/monitoring/scripted/templates/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    // permanent=true yalnız admin'e ve yerleşik OLMAYAN şablona açık (yerleşiği seeder diriltir).
    deleteScriptedTemplate: (id, permanent) => request(`/monitoring/scripted/templates/${id}${permanent ? '?permanent=true' : ''}`, { method: 'DELETE' }),
    // Çöpten geri alma. Adı bilinçli `undelete`: bu ailede "restore" SÜRÜM geri yüklemedir.
    undeleteScriptedTemplate: (id) => request(`/monitoring/scripted/templates/${id}/undelete`, { method: 'POST' }),
    promoteScriptedTemplate:  (id) => request(`/monitoring/scripted/templates/${id}/promote`, { method: 'POST' }),
    demoteScriptedTemplate:   (id, teamId) => request(`/monitoring/scripted/templates/${id}/demote`, { method: 'POST', body: JSON.stringify({ teamId }) }),
    getScriptedTemplateVersions: (id) => request(`/monitoring/scripted/templates/${id}/versions`),
    getScriptedTemplateVersion:  (id, versionId) => request(`/monitoring/scripted/templates/${id}/versions/${versionId}`),

    // HTTP / Website
    getHttpMonitors:   () => request('/monitoring/http'),
    // Kart mini trendi (2026-09-12): tür başına tek toplu istek — saatlik kovalar + son 5 kontrol
    /** `ids` (2026-11-14, Kişisel Panom favorileri): virgüllü kimlik listesi — yanıt yalnız bu izlemeleri taşır (kapsamı
     *  genişletmez; eski sunucu parametreyi yok sayar ve türün tüm görünür izlemelerini döndürür). */
    getSparklines: (type, hours = 24, ids = null) => request(
      `/monitoring/sparklines?type=${encodeURIComponent(type)}&hours=${hours}`
      + (Array.isArray(ids) && ids.length ? `&ids=${encodeURIComponent(ids.join(','))}` : '')),
    /** Kişisel Panom "7 günlük erişilebilirlik" (2026-11-14): görüş kapsamındaki izlemelerin son 7 günde ölçülen
     *  erişilebilirliği, SLA hedefi ve hedefin altındaki izlemeler. Sunucuda kurum geneli 60 sn bellek. */
    getAvailabilityWeek: (opts = {}) => request(opts.team ? `/monitoring/availability-week?team=${encodeURIComponent(opts.team)}` : '/monitoring/availability-week'),
    // Kullanılabilirlik / SLA (2026-09-12, #11): 30 günlük oran + hedef
    getSla: (type, days = 30) => request(`/monitoring/sla?type=${encodeURIComponent(type)}&days=${days}`),
    createHttpMonitor: (data) => request('/monitoring/http', { method: 'POST', body: JSON.stringify(data) }),
    updateHttpMonitor: (id, data) => request(`/monitoring/http/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteHttpMonitor: (id) => request(`/monitoring/http/${id}`, { method: 'DELETE' }),
    triggerHttpCheck:  (id) => request(`/monitoring/http/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testHttp:          (data) => request('/monitoring/http/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // HTTP uçtan uca tanılama (2026-10-02): izlemenin kendi yolu + vekil tanımlıysa öteki yol, adım adım. Sunucu tüm
    // çalıştırmayı 60 sn'de keser → istemci 75 sn bekler (çağıranın `signal`'i İptal için; ikisi tek sinyalde birleşir).
    // withStatus: 429 / 403 / 404 hata gövdesinde ayırt edilsin (pencere hız sınırı şeridini buna göre çizer).
    diagnoseHttp: async (id, { compare = true } = {}, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/http/${id}/diagnose`, {
          method: 'POST', body: JSON.stringify({ compare: compare !== false }), withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    getBaseline: (type, id) => request(`/monitoring/baseline/${type}/${id}`, { withStatus: true }),
    saveBaseline: (type, id, body) => request(`/monitoring/baseline/${type}/${id}`, { method: 'PUT', body: JSON.stringify(body || {}), withStatus: true }),
    httpDiagnoseHistory: (id) => request(`/monitoring/http/${id}/diagnose/history`, { withStatus: true }),
    httpDiagnoseRun: (id, runId) => request(`/monitoring/http/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),
    getHttpResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/http/${id}/response-series${q ? `?${q}` : ''}`)
    },

    // Domain (alan adı süre bitişi)
    getDomainMonitors:   () => request('/monitoring/domain'),
    // Hafif liste (Kişisel Panom "yakında bitecek alan adları" kutusu, 2026-11-17): yalnız bitiş alanları; eski pod parametreyi
    // yok sayıp tam listeyi döner — aynı anahtarlar, kutu yine çalışır
    getDomainExpiryList: () => request('/monitoring/domain?view=expiry'),
    createDomainMonitor: (data) => request('/monitoring/domain', { method: 'POST', body: JSON.stringify(data) }),
    updateDomainMonitor: (id, data) => request(`/monitoring/domain/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deleteDomainMonitor: (id) => request(`/monitoring/domain/${id}`, { method: 'DELETE' }),
    triggerDomainCheck:  (id) => request(`/monitoring/domain/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testDomain:          (data) => request('/monitoring/domain/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    // Domain Kaydı (registration) — DB'deki son bilgi; live=true → anlık RDAP sorgusu.
    getDomainRegistration: (id, { live } = {}) =>
      request(`/monitoring/domain/${id}/registration${live ? '?live=true' : ''}`, live ? { timeoutMs: LIVE_CHECK_TIMEOUT_MS } : {}),
    // Kalan-gün trendi (2026-09-22): günlük seri + değişiklik işaretleri
    getDomainTrend: (id, days = 90) => request(`/monitoring/domain/${id}/trend?days=${days}`),
    // Gönderilen süre-bitişi hatırlatmaları (2026-09-22): eşikler + kayıtlar
    getDomainReminders: (id) => request(`/monitoring/domain/${id}/reminders`),
    // Yenileme planı (2026-09-22, H) — sertifikadaki forecastPlan/forecastUnplan eşi, izleme kimliğiyle
    domainRenewalPlan:   (id, date, note) => request(`/monitoring/domain/${id}/renewal-plan`, { method: 'POST', body: JSON.stringify({ date, note }) }),
    domainRenewalUnplan: (id) => request(`/monitoring/domain/${id}/renewal-plan`, { method: 'DELETE' }),
    // Toplu yenileme planı (2026-11-15, D1): { action: 'set'|'clear', ids, date?, note? } → satır satır sonuç
    // Toplu yenileme planı (2026-11-15, D1): ≤ 200 satır; süre sınırlı (sunucu satırları yeniden okur — tekrar güvenli)
    domainRenewalPlanBulk: (body) => request('/monitoring/domain/renewal-plan/bulk', { method: 'POST', body: JSON.stringify(body), timeoutMs: 120_000 }),

    // Ping
    getPingMonitors:   () => request('/monitoring/ping'),
    monitorDefaults: () => request('/monitoring/defaults'),
    createPingMonitor: (data) => request('/monitoring/ping', { method: 'POST', body: JSON.stringify(data) }),
    updatePingMonitor: (id, data) => request(`/monitoring/ping/${id}`, { method: 'PUT', body: JSON.stringify(data) }),
    deletePingMonitor: (id) => request(`/monitoring/ping/${id}`, { method: 'DELETE' }),
    triggerPingCheck:  (id) => request(`/monitoring/ping/${id}/check`, { method: 'POST', timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    testPingMonitor:   (data) => request('/monitoring/ping/test', { method: 'POST', body: JSON.stringify(data), timeoutMs: LIVE_CHECK_TIMEOUT_MS }),
    getPingResponseSeries: (id, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/ping/${id}/response-series${q ? `?${q}` : ''}`)
    },
    // Ping uçtan uca tanılama (2026-10-05) — HTTP tanılamasının aynası: 60 sn sunucu tavanı → istemci 75 sn bekler;
    // `traceroute: true` yol üzerindeki atlamaları da listeler (~20 sn ekler). withStatus: 429 / 403 / 404 ayırt edilsin.
    diagnosePing: async (id, { traceroute = false } = {}, { signal } = {}) => {
      const dl = deadlineSignal(signal, 75000)
      try {
        return await request(`/monitoring/ping/${id}/diagnose`, {
          method: 'POST', body: JSON.stringify({ traceroute: traceroute === true }), withStatus: true, ...(dl.signal ? { signal: dl.signal } : {}),
        })
      } finally {
        dl.done()
      }
    },
    pingDiagnoseHistory: (id) => request(`/monitoring/ping/${id}/diagnose/history`, { withStatus: true }),
    pingDiagnoseRun: (id, runId) => request(`/monitoring/ping/${id}/diagnose/history/${encodeURIComponent(runId)}`, { withStatus: true }),

    // Sertifika serisi: id yerine DOMAIN (cert domain-anahtarlı) → nokta içerdiği için encodeURIComponent
    // şart (historyPath'teki uptime-ssl ile aynı kural). İki seri döner: avg/p95 = ms, days = kalan gün.
    getSslResponseSeries: (domain, { from, to, days } = {}) => {
      const q = new URLSearchParams(
        Object.fromEntries(Object.entries({ from, to, days }).filter(([, v]) => v != null && v !== '')),
      ).toString()
      return request(`/monitoring/uptime/${encodeURIComponent(domain)}/ssl/response-series${q ? `?${q}` : ''}`)
    },
  },
}

/**
 * Sunucu damgasını `new Date(...)`'ın UTC olarak okuyacağı biçime getirir.
 *
 * Backend damgaları saat dilimi eki OLMADAN gelir ("2026-09-07T10:00:00"); JS bunları YEREL
 * saat sayar, o yüzden sonuna `Z` eklenir. Eski hâli iki girdide bozuluyordu:
 *
 * 1. NEGATİF ofset — yalnız `'+'` aranıyordu, "2026-09-07T10:00:00-03:00" onu içermediği için
 *    sonuna `Z` ekleniyor ve "…-03:00Z" çıkıyordu → `Invalid Date`. `toLocaleString`
 *    FIRLATMADIĞI için catch dalı da çalışmıyor, ekrana düpedüz "Invalid Date" yazılıyordu.
 * 2. YALNIZ TARİH — "2026-09-07" + "Z" = "2026-09-07Z", yine `Invalid Date`
 *    (formatDateOnly tam da bu biçimi alıyor).
 *
 * Ayrıca dize olmayan girdide `.endsWith` FIRLATIYORDU; artık olduğu gibi geçiriliyor
 * (`new Date` zaten Date/number kabul eder).
 */
// toUtc / localDayKey: utils/localDay.js (yeniden dışa aktarılır — eski import yolları geçerli)
export { toUtc, localDayKey }

/*
 * Biçimleyici önbelleği (2026-11-06, performans): `toLocaleString(yerel, seçenek)` HER çağrıda yeni bir
 * Intl.DateTimeFormat kurar — bir sayfa yüzlerce tarih basıyor (kartlar, tablolar, geçmiş). Seçenekler hem tarih hem
 * saat alanlarını açıkça verdiği için `new Intl.DateTimeFormat(yerel, seçenek).format(d)` çıktısı birebir aynıdır;
 * yerel (dil) değişince anahtar değişir. Geçersiz tarih ESKİ yoldan biçimlenir (toLocaleString "Invalid Date" döner,
 * format() ise fırlatırdı — çıktı değişmesin).
 */
const DATE_FMT_OPTS = {
  dateTime: { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' },
  dateTimeSec: { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit' },
  time: { hour: '2-digit', minute: '2-digit', second: '2-digit' },
  date: { year: 'numeric', month: '2-digit', day: '2-digit' },
}
const DATE_FMT_LEGACY = { dateTime: 'toLocaleString', dateTimeSec: 'toLocaleString', time: 'toLocaleTimeString', date: 'toLocaleDateString' }
const dateFormatters = new Map()

function formatCached(d, kind) {
  const locale = dateLocale()
  if (Number.isNaN(d.getTime())) return d[DATE_FMT_LEGACY[kind]](locale, DATE_FMT_OPTS[kind])
  const key = `${kind}|${locale}`
  let f = dateFormatters.get(key)
  if (!f) {
    f = new Intl.DateTimeFormat(locale, DATE_FMT_OPTS[kind])
    dateFormatters.set(key, f)
  }
  return f.format(d)
}

export function formatDate(iso) {
  if (!iso) return 'N/A'
  try {
    return formatCached(new Date(toUtc(iso)), 'dateTime')
  } catch {
    return iso
  }
}

// formatDate gibi ama saniye dahil (login/oturum zamanları için — saniye hassasiyeti gerekir).
export function formatDateSec(iso) {
  if (!iso) return 'N/A'
  try {
    return formatCached(new Date(toUtc(iso)), 'dateTimeSec')
  } catch {
    return iso
  }
}

export function formatTime(iso) {
  if (!iso) return '—'
  try {
    return formatCached(new Date(toUtc(iso)), 'time')
  } catch {
    return iso.substring(11, 19)
  }
}

export function formatDateOnly(iso) {
  if (!iso) return '—'
  try {
    return formatCached(new Date(toUtc(iso)), 'date')
  } catch {
    return iso.substring(0, 10)
  }
}
