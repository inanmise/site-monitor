import { isUnsureResult } from '../../../utils/unsureResult.js'
import { errorInfoOf } from '../../../utils/errorMessages.js'
import { applyCarryOver, carrySource, planCarryOver } from '../carryOverModel.js'
import { canonicalValues, normalizeValues } from '../techErrorModel.js'

/**
 * "BU AYIN TÜM RAPORLARINI AÇ" (2026-12-25, A — hızlı ilerleme): kanal listesindeki (süzgeçten geçmiş) kanallar için dönem
 * raporlarını TEK TEK açan saf iş mantığı. Kurallar:
 *   - Açılacaklar: listelenen, ETKİN, dönem raporu HENÜZ OLMAYAN, kişinin rapor açabildiği (`can_report`; eski sunucuda
 *     `can_edit`) ve yalnız erişim paylaşımıyla görülmeyen kanallar. Diğerleri nedeniyle atlanır ({@link BULK_OPEN_SKIP_REASONS}).
 *   - Her kanal mevcut rapor açma ucundan (`createReport`) ayrı istekle açılır; aynı anda en çok {@link BULK_OPEN_CONCURRENCY}.
 *     409 `REPORT_EXISTS` (başkası az önce açtı) başarı sayılır ("zaten vardı"), içine yazılmaz. Yanıt alınamayan (zaman
 *     aşımı / ağ / 502-504) satır "sonuç bilinmiyor"dur — körlemesine yeniden DENENMEZ.
 *   - İstenirse geçen ayın METİNLERİ taşınır: mevcut "Geçen aydan getir" kuralları (`planCarryOver` / `applyCarryOver`) —
 *     yalnız boş metin bölümleri ile gösterge bölümlerinin kısa metin / açıklama alanları; sayılar, tablolar, görseller,
 *     özet ve anomali konuları TAŞINMAZ. Yalnız BU ÇALIŞMADA açılan rapora yazılır, mevcut değer kaydetme ucuyla
 *     (raporun okunan `version`'ıyla — araya giren kayıt 409 alır, ezilmez).
 *   - "Durdur": başlamamış satırlar başlatılmaz ("durduruldu"); süren istek biter.
 */

/** Aynı anda en çok kaç rapor açılır (sunucuyu ve PDF dışı yazma yolunu boğmamak için küçük). */
export const BULK_OPEN_CONCURRENCY = 2
/** Taşıma için rapor okuma süre sınırı (ms). */
export const BULK_OPEN_READ_TIMEOUT_MS = 20000
/** Atlama nedenleri (kalıcı; arayüz `te.bulkopen.skip.<kod>`). */
export const BULK_OPEN_SKIP_REASONS = Object.freeze(['inactive', 'exists', 'shared', 'no_permission'])
/** Satır sonuçları (kalıcı; arayüz `te.bulkopen.st.<kod>`). */
export const BULK_OPEN_STATUSES = Object.freeze(['pending', 'running', 'done', 'exists', 'denied', 'failed', 'unknown', 'stopped'])
/** Metin taşıma sonuçları (kalıcı; arayüz `te.bulkopen.carry.<kod>`). */
export const BULK_OPEN_CARRY_STATES = Object.freeze(['ok', 'nothing', 'nosource', 'failed', 'unknown', 'stopped'])

/** Kanal listesindeki kuralın eşi (ChannelsView `canReport`): yeni alan varsa o, eski sunucuda `can_edit`. */
function reportable(ch) {
  return ch?.can_report != null ? !!ch.can_report : !!ch?.can_edit
}

/**
 * Plan: hangi kanallar açılacak, hangileri neden atlanacak. Sıra listedeki sıradır. Dönem yoksa boş plan.
 * @returns {{ create: object[], skipped: { ch: object, reason: string }[] }}
 */
export function planBulkOpen(channels, period) {
  const create = []
  const skipped = []
  if (!period || period.year == null || period.month == null || !Array.isArray(channels)) return { create, skipped }
  for (const ch of channels) {
    if (!ch || ch.id == null) continue
    if (!ch.active) skipped.push({ ch, reason: 'inactive' })
    else if (ch.period_report?.id != null) skipped.push({ ch, reason: 'exists' })
    else if (ch.shared_access) skipped.push({ ch, reason: 'shared' })
    else if (!reportable(ch)) skipped.push({ ch, reason: 'no_permission' })
    else create.push(ch)
  }
  return { create, skipped }
}

/** Atlanan kanalların neden başına sayısı ({@link BULK_OPEN_SKIP_REASONS} sırasıyla, sıfırlar dahil). */
export function skipCounts(skipped) {
  const out = Object.fromEntries(BULK_OPEN_SKIP_REASONS.map((r) => [r, 0]))
  for (const s of skipped || []) if (out[s?.reason] != null) out[s.reason]++
  return out
}

/**
 * Rapor açma yanıtının sınıfı. `res` = `createReport` yanıtı ya da yakalanan istisna (`errorInfo` taşıyorsa); `null` =
 * bilinmeyen istisna → sonuç bilinmiyor.
 */
export function classifyCreate(res) {
  if (res && res.success === true) {
    const id = res.data?.id
    return id != null ? { status: 'done', reportId: id } : { status: 'unknown' }
  }
  if (res && res.code === 'REPORT_EXISTS') return { status: 'exists', reportId: res.report_id ?? null }
  if (isUnsureResult(res)) return { status: 'unknown' }
  const info = errorInfoOf(res)
  const message = typeof res.error === 'string' && res.error ? res.error : (typeof res.message === 'string' && res.message ? res.message : null)
  if (info?.status === 403) return { status: 'denied', message }
  return { status: 'failed', message, code: info?.code ?? null }
}

/** Yakalanan istisnayı sınıflanabilir biçime çevirir: `errorInfo` taşıyorsa kendisi, yoksa null (bilinmiyor). */
function thrown(e) {
  return e && typeof e === 'object' && errorInfoOf(e) ? e : null
}

/**
 * Yeni açılan rapora geçen ayın metinlerini taşır. Asla fırlatmaz. Yalnız boş metin bölümleri ve kısa metin / açıklama
 * alanları (konular seçilmez). Sonuç: `{ state, count?, from?, message? }`.
 */
export async function carryIntoReport({ api, reportId, channelName = '', readTimeoutMs = BULK_OPEN_READ_TIMEOUT_MS }) {
  try {
    const cur = await api.report(reportId, { timeoutMs: readTimeoutMs })
    if (!cur?.success || !cur.data?.template || !Array.isArray(cur.data.template.sections) || !cur.data.report) return { state: 'failed' }
    const src = carrySource(cur.data)
    if (src.state === 'none') return { state: 'nosource' }
    if (src.state !== 'ok') return { state: 'failed' }
    const prev = await api.report(src.id, { timeoutMs: readTimeoutMs })
    const p = prev?.data
    if (!prev?.success || !p?.template || !Array.isArray(p.template.sections)) return { state: 'failed' }
    const name = cur.data.channel?.name || channelName || ''
    const year = cur.data.report.year
    const month = cur.data.report.month
    const template = cur.data.template
    const values = normalizeValues(cur.data.values)
    const from = { year: p.report?.year ?? src.year, month: p.report?.month ?? src.month, exact: src.exact !== false }
    const plan = planCarryOver({
      prev: { template: p.template, values: normalizeValues(p.values), year: from.year, month: from.month },
      cur: { template, values, year, month },
      channelName: name,
    })
    const picks = { texts: new Set(plan.texts.map((x) => x.id)), fields: new Set(plan.fields.map((x) => x.id)), topics: new Set() }
    const applied = applyCarryOver(values, plan, picks, { template, ids: new Map(), year, month, channelName: name })
    const count = applied.counts.texts + applied.counts.fields
    if (applied.values === values || count === 0) return { state: 'nothing', from }
    let saved
    try {
      saved = await api.saveReport(reportId, canonicalValues(applied.values, template), cur.data.report.version)
    } catch (e) {
      saved = thrown(e)
    }
    if (saved?.success) return { state: 'ok', count, from }
    if (isUnsureResult(saved)) return { state: 'unknown', from }
    return { state: 'failed', from, message: typeof saved?.error === 'string' ? saved.error : null }
  } catch {
    return { state: 'failed' }
  }
}

/**
 * Çalıştırıcı. `items` = açılacak kanallar; `api` = `{ createReport, report, saveReport }`. `shouldStop()` her yeni satır
 * başlamadan (ve taşımadan önce) sorulur; `onUpdate(index, result)` her durum değişiminde çağrılır. Başlamamış satırlar
 * sonda "durduruldu" olur. Dönen dizi satır sonuçlarıdır.
 */
export async function runBulkOpen({
  items, api, period, carry = false, concurrency = BULK_OPEN_CONCURRENCY, shouldStop = () => false, onUpdate = () => {},
  readTimeoutMs = BULK_OPEN_READ_TIMEOUT_MS,
}) {
  const list = Array.isArray(items) ? items : []
  const results = list.map(() => ({ status: 'pending' }))
  const set = (i, r) => {
    results[i] = r
    try { onUpdate(i, r) } catch { /* çağıranın hatası çalışmayı durdurmaz */ }
  }
  let next = 0
  const workers = Math.max(1, Math.min(Number(concurrency) || 1, BULK_OPEN_CONCURRENCY, list.length || 1))
  async function worker() {
    for (;;) {
      if (shouldStop()) return
      const i = next++
      if (i >= list.length) return
      const ch = list[i]
      set(i, { status: 'running' })
      let res
      try {
        res = await api.createReport(ch.id, period.year, period.month)
      } catch (e) {
        res = thrown(e)
      }
      let r = classifyCreate(res)
      if (r.status === 'done' && carry) {
        if (shouldStop()) r = { ...r, carry: { state: 'stopped' } }
        else {
          set(i, { ...r, carrying: true })
          r = { ...r, carry: await carryIntoReport({ api, reportId: r.reportId, channelName: ch.name, readTimeoutMs }) }
        }
      }
      set(i, r)
    }
  }
  if (list.length > 0 && period) await Promise.all(Array.from({ length: workers }, () => worker()))
  for (let i = 0; i < results.length; i++) if (results[i].status === 'pending') set(i, { status: 'stopped' })
  return results
}

/** Son durum sayıları (özet satırı için). */
export function summarizeBulkOpen(results) {
  const c = { done: 0, exists: 0, denied: 0, failed: 0, unknown: 0, stopped: 0, carried: 0, carryProblems: 0 }
  for (const r of results || []) {
    if (c[r?.status] != null) c[r.status]++
    const cs = r?.carry?.state
    if (cs === 'ok') c.carried++
    else if (cs === 'failed' || cs === 'unknown') c.carryProblems++
  }
  return c
}

/** Bitmiş satır sayısı (ilerleme çubuğu için; süren ve bekleyen sayılmaz). */
export function finishedCount(results) {
  let n = 0
  for (const r of results || []) if (r && r.status !== 'pending' && r.status !== 'running' && !r.carrying) n++
  return n
}
