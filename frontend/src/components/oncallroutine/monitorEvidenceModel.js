/**
 * Nöbet Rutinleri — izlemeye bağlı görev (N-B, 2026-12-25): görev satırındaki izleme çipi, "Şimdi kontrol et" sonucu
 * (kanıt) ve işaretleme anındaki sayaç değerleri. Saf yardımcılar; listeler sunucuyla aynı (kapı
 * `routineMonitorEvidence.test.js` Java kaynağını okur). Bilinmeyen hiçbir zaman yeşil değildir.
 */
import { istanbulParts } from './routineModel.js'

/** Görevin bağlanabileceği izleme türleri (sunucu `OnCallRoutineMonitorRef.TYPES` = `NocType` adları, küçük harf). */
export const MONITOR_TYPES = Object.freeze([
  'ssl', 'ping', 'http', 'keyword', 'page', 'pagespeed', 'scripted', 'dns', 'port', 'domain', 'dbquery', 'heartbeat',
])

/** Otomatik tamamlamaya uygun olmayan türler (sunucu `OnCallRoutineMonitorRef.NO_AUTO_COMPLETE_TYPES`). */
export const NO_AUTO_COMPLETE_TYPES = Object.freeze(['ssl'])

/** Kanıt durumları (sunucu `OnCallRoutineEvidence.STATUSES`). */
export const EVIDENCE_STATUSES = Object.freeze(['up', 'down', 'warn', 'unknown'])

/** "Şimdi kontrol et" taze sonuç getiremediğinde sunucunun `pending` nedenleri. */
export const CHECK_PENDING = Object.freeze(['unavailable', 'queued', 'skipped', 'no_result'])

/** Kanıt özeti üst sınırı (sunucu `OnCallRoutineEvidence.SUMMARY_MAX`). */
export const EVIDENCE_SUMMARY_MAX = 300

/** Kanıtın rozet tonu: up → ok, down → bad, warn → warn; bilinmeyen / okunamayan → neutral (asla yeşil değil). */
export function evidenceTone(ev) {
  const s = ev && typeof ev === 'object' ? ev.status : null
  if (s === 'up') return 'ok'
  if (s === 'down') return 'bad'
  if (s === 'warn') return 'warn'
  return 'neutral'
}

/** Kanıtın gösterilecek durumu (tanınmayan değer → unknown). */
export function evidenceStatus(ev) {
  const s = ev && typeof ev === 'object' ? ev.status : null
  return EVIDENCE_STATUSES.includes(s) ? s : 'unknown'
}

/** Görevin izleme bağının durumu: unavailable / missing / hidden / paused / visible; bağ yoksa null. */
export function monitorState(mon) {
  if (!mon || typeof mon !== 'object') return null
  if (mon.unavailable) return 'unavailable'
  if (mon.missing) return 'missing'
  if (mon.hidden) return 'hidden'
  if (mon.active === false) return 'paused'
  return 'visible'
}

/** Görünür izlemenin gideceği yer (`{tab, params}`); gizli / silinmiş / okunamayan → null. */
export function monitorTarget(mon) {
  const st = monitorState(mon)
  if (st !== 'visible' && st !== 'paused') return null
  if (!MONITOR_TYPES.includes(mon.type) || mon.id == null) return null
  if (mon.type === 'ssl') {
    const domain = mon.target || mon.name
    return domain ? { tab: 'dashboard', params: { domain: String(domain), open: 'cert' } } : null
  }
  return { tab: mon.type, params: { monitor: String(mon.id) } }
}

/** İzleme türünün okunur adı (Alarm Geçmişi adları; SSL = Sertifika). */
export function monitorTypeText(t, type) {
  if (!MONITOR_TYPES.includes(type)) return t('or.pm.monitorGeneric')
  return t(`alh.mtype.${type === 'ssl' ? 'cert' : type}`)
}

/** Tür otomatik tamamlamaya uygun mu. */
export function autoCompleteAllowed(type) {
  return MONITOR_TYPES.includes(type) && !NO_AUTO_COMPLETE_TYPES.includes(type)
}

/**
 * Şablon görevinin izleme bağı (sunucu `OnCallRoutineMonitorRef.parse` esnek okumasının aynası): `{type, id,
 * auto_complete?}` ya da bağ yoksa / bozuksa null. `auto_complete` yalnız açıkça true ve tür uygunsa taşınır.
 */
export function taskMonitorOf(t) {
  const m = t?.monitor
  if (!m || typeof m !== 'object') return null
  const type = typeof m.type === 'string' ? m.type.trim().toLowerCase() : ''
  if (!MONITOR_TYPES.includes(type)) return null
  let id = null
  if (typeof m.id === 'number' && Number.isInteger(m.id) && m.id > 0) id = m.id
  else if (typeof m.id === 'string' && /^\d{1,18}$/.test(m.id.trim()) && Number(m.id.trim()) > 0) id = Number(m.id.trim())
  if (id == null) return null
  const auto = m.auto_complete === true && autoCompleteAllowed(type)
  return auto ? { type, id, auto_complete: true } : { type, id }
}

/** İki bağ aynı izlemeyi mi gösteriyor (otomatik tamamlama seçimi hariç). */
export function sameMonitor(a, b) {
  return !!a && !!b && a.type === b.type && String(a.id) === String(b.id)
}

/** Şablon GET `monitor_refs` haritasının anahtarı (`type:id`). */
export const monitorRefKey = (m) => (m ? `${m.type}:${m.id}` : '')

const toMs = (iso) => (typeof iso === 'string' ? Date.parse(/[zZ]|[+-]\d\d:?\d\d$/.test(iso) ? iso : `${iso}Z`) : NaN)

/** Bir damganın İstanbul gösterimi: bugünse `HH:mm`, değilse `dd.MM HH:mm`; okunamazsa null. */
export function whenText(iso, today) {
  const ms = toMs(iso)
  if (!Number.isFinite(ms)) return null
  const p = istanbulParts(ms)
  if (p.date === today) return p.hm
  const [, m, d] = p.date.split('-')
  return `${d}.${m} ${p.hm}`
}

const num = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/**
 * Kanıtın ayrıntı parçaları (yalnız gelen alanlar): yanıt süresi, kalan gün, sorgu süresi, satır sayısı ("≥" sınırda),
 * geçen kural sayısı. Satır VERİSİ hiçbir zaman yoktur — yalnız sayılar.
 */
export function evidenceBits(ev, t) {
  if (!ev || typeof ev !== 'object' || ev.hidden) return []
  const out = []
  const ms = num(ev.response_ms)
  if (ms != null) out.push(t('or.mon.bit.responseMs', ms))
  const days = num(ev.days_left)
  if (days != null) out.push(days < 0 ? t('or.mon.bit.expiredDays', Math.abs(days)) : t('or.mon.bit.daysLeft', days))
  const dur = num(ev.duration_ms)
  if (dur != null) out.push(t('or.mon.bit.durationMs', dur))
  const rows = num(ev.row_count)
  if (rows != null) out.push(ev.row_count_capped ? t('or.mon.bit.rowsCapped', rows) : t('or.mon.bit.rows', rows))
  const rp = num(ev.rules_passed)
  const rt = num(ev.rules_total)
  if (rp != null && rt != null && rt > 0) out.push(t('or.mon.bit.rules', rp, rt))
  return out
}

/** Kanıtı kimin aldığı: otomatik tamamlama → "SiteMonitor (otomatik)", aksi halde kişinin adı (yoksa null). */
export function evidenceBy(ev, t) {
  if (!ev || typeof ev !== 'object') return null
  if (ev.auto) return t('or.mon.byAuto')
  return typeof ev.by_name === 'string' && ev.by_name.trim() ? ev.by_name.trim() : null
}

/**
 * İşaretleme anındaki sayaç değerleri → gösterim listesi `[{key, text, unknown}]`. Gizli sayaç listeye girmez;
 * okunamayan "—" (asla 0 değil); kısmi değer "≥ n".
 */
export function signalsAtTick(list) {
  if (!Array.isArray(list)) return []
  const out = []
  for (const s of list) {
    if (!s || typeof s !== 'object' || typeof s.key !== 'string' || s.hidden) continue
    const v = num(s.value)
    if (v == null || s.unknown) out.push({ key: s.key, text: '—', unknown: true })
    else out.push({ key: s.key, text: s.partial ? `≥ ${v}` : String(v), unknown: false })
  }
  return out
}

/** "Şimdi kontrol et" taze sonuç getirmediyse bilgi metninin anahtarı. */
export function pendingKey(reason) {
  return CHECK_PENDING.includes(reason) ? `or.mon.pending.${reason}` : 'or.mon.pending.no_result'
}
