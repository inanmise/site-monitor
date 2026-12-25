/**
 * TV modu "yeni kritik alarm" şeridi — saf model (P-D, 2026-12-25).
 *
 * Kaynak: `/api/me/open-alerts` özeti (menünün zaten yaptığı yoklama — `useOpenAlertsFeed`). Her izleme türünün en yeni
 * 5 açık alarmı listelenir (`items`: id, domain, alert_type, alert_level, created_at, acknowledged).
 *
 * Kurallar:
 *  - Bilinmeyen yanıt (null, `visible !== true`, `tabs` yok) hiçbir şeyi değiştirmez — okunamayan veri şerit açmaz.
 *  - İLK bilinen yanıt taban çizgisidir: o an listede olan hiçbir alarm "yeni" sayılmaz; taban işareti = listedeki en yeni
 *    alarmın (created_at, id) ikilisi. Sayfa açılırken asla uyarmaz.
 *  - Sonra bir alarm YENİ sayılır: düzeyi CRITICAL ya da HIGH, sahiplenilmemiş, daha önce şeride girmemiş ve tabandan sonra
 *    açılmış (taban boşsa — o an hiç açık alarm yoktu — her biri). Tabandan sonra WARNING açılıp sonra HIGH'a yükselen alarm
 *    da yükseldiği an girer (taban öncesi alarmlar hiçbir zaman girmez).
 *  - Şeritten çıkma: sahiplenildi (listede `acknowledged`), çözüldü (o türün listesi TAM — `items.length >= count` ya da tür
 *    hiç yok — ve alarm listede değil) ya da kullanıcı kapattı. Liste kırpılmışsa ve alarm görünmüyorsa durum bilinmez,
 *    kalır. Kişi adı hiçbir zaman tutulmaz.
 */

/** Şeritte aynı anda gösterilen en çok alarm (fazlası "+N"). */
export const TV_ALARM_MAX = 3
/** Hatırlanan alarm kimliği sınırı (uzun açık TV — bellek sınırlı). */
export const TV_ALARM_REMEMBER_MAX = 2000
/** Şeritte tutulan en çok kayıt (gösterilmeyenler "+N" sayılır). */
export const TV_ALARM_ENTRIES_MAX = 50

const SEVERE = new Set(['CRITICAL', 'HIGH'])

export function emptyAlarmState() {
  return Object.freeze({ ready: false, mark: null, alerted: Object.freeze([]), entries: Object.freeze([]) })
}

/** Yanıt bilinen bir kapsam özeti mi? (görünmeyen, okunamayan, biçimsiz → hayır) */
export function knownAnswer(data) {
  return !!data && typeof data === 'object' && data.visible === true && !!data.tabs && typeof data.tabs === 'object'
}

function keyOf(it) {
  return { at: String(it?.created_at || ''), id: Number(it?.id) || 0 }
}
function newer(a, b) {
  if (!b) return true
  if (a.at !== b.at) return a.at > b.at
  return a.id > b.id
}

/** Listelenen alarmlar `[{item, family}]` (kimliğe göre tekil) ve türlerin liste durumu. */
export function listed(data) {
  const out = []
  const ids = new Set()
  const families = {}
  for (const [family, tab] of Object.entries(data?.tabs || {})) {
    const items = Array.isArray(tab?.items) ? tab.items : []
    const count = Number(tab?.count || 0)
    families[family] = { complete: items.length >= count }
    for (const it of items) {
      const id = Number(it?.id)
      if (!Number.isFinite(id) || ids.has(id)) continue
      ids.add(id)
      out.push({ item: it, family })
    }
  }
  return { items: out, families }
}

function remember(list, ids) {
  const next = [...list, ...ids]
  return next.length > TV_ALARM_REMEMBER_MAX ? next.slice(next.length - TV_ALARM_REMEMBER_MAX) : next
}

function entryOf(it, family) {
  return Object.freeze({
    id: Number(it.id),
    family,
    domain: String(it.domain || ''),
    alertType: String(it.alert_type || ''),
    level: String(it.alert_level || '').toUpperCase(),
    createdAt: it.created_at || null,
  })
}

/**
 * Bir yanıtı işler.
 * @returns {{ state, fresh: number[] }} — `fresh` bu adımda şeride YENİ giren alarm kimlikleri (yanıp sönme / ses için)
 */
export function stepAlarms(state, data) {
  const s = state || emptyAlarmState()
  if (!knownAnswer(data)) return { state: s, fresh: [] }
  const { items, families } = listed(data)

  if (!s.ready) {
    let mark = null
    for (const { item } of items) {
      const k = keyOf(item)
      if (newer(k, mark)) mark = k
    }
    return {
      state: Object.freeze({ ready: true, mark, alerted: Object.freeze(remember([], items.map(({ item }) => Number(item.id)))), entries: Object.freeze([]) }),
      fresh: [],
    }
  }

  const byId = new Map(items.map((x) => [Number(x.item.id), x]))
  const alertedSet = new Set(s.alerted)
  // Mevcut kayıtlar: sahiplenilen / çözülen çıkar
  const kept = []
  for (const e of s.entries) {
    const hit = byId.get(e.id)
    if (hit) {
      if (hit.item.acknowledged) continue
      kept.push(e)
      continue
    }
    const fam = families[e.family]
    if (!fam || fam.complete) continue // tür listesi tam ve alarm yok → çözüldü
    kept.push(e) // liste kırpılmış: bilinmez, kalır
  }
  const fresh = []
  const added = []
  for (const { item, family } of items) {
    const id = Number(item.id)
    if (alertedSet.has(id)) continue
    if (!SEVERE.has(String(item.alert_level || '').toUpperCase()) || item.acknowledged) continue
    if (s.mark && !newer(keyOf(item), s.mark)) continue
    fresh.push(id)
    added.push(entryOf(item, family))
  }
  // En yeni üstte
  added.sort((a, b) => (newer(keyOf({ created_at: a.createdAt, id: a.id }), keyOf({ created_at: b.createdAt, id: b.id })) ? -1 : 1))
  const entries = [...added, ...kept].slice(0, TV_ALARM_ENTRIES_MAX)
  return {
    state: Object.freeze({ ready: true, mark: s.mark, alerted: Object.freeze(remember(s.alerted, fresh)), entries: Object.freeze(entries) }),
    fresh,
  }
}

/** Kullanıcı bir kaydı (ya da `null` → hepsini) kapattı. Kimlik hatırlanır — aynı alarm tekrar girmez. */
export function dismissAlarm(state, id) {
  const s = state || emptyAlarmState()
  const entries = id == null ? [] : s.entries.filter((e) => e.id !== id)
  return Object.freeze({ ...s, entries: Object.freeze(entries) })
}

/** Gösterilecek kayıtlar ve "+N". */
export function visibleAlarms(state, max = TV_ALARM_MAX) {
  const all = state?.entries || []
  return { shown: all.slice(0, max), more: Math.max(0, all.length - max) }
}
