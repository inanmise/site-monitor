/**
 * Alıcı önizlemesi (2026-11-26, P12) — `GET /api/weekly-reports/{id}/recipients` yanıtının okunması. Saf modül.
 *
 * Sözleşme (haftalik-sapmalar.md):
 * ```
 * { submit:  {to:[{name,email}], cc:[], passive_hidden:n, unreadable?:true},
 *   approve: {to:[…], cc:[{name,email}], passive_hidden:n, unreadable?:true},
 *   reject:  {to:[{name,email}], passive_hidden:n, unreadable?:true},
 *   problems:[kod] }
 * ```
 * Pasif-yalnız adresler sunucuda LİSTELENMEZ (`passive_hidden` sayar). Bu modül YALNIZ okur: biçim bozuksa ya da blok
 * `unreadable` ise `{ unreadable: true }` döner — okunamayan önizleme asla "alıcı yok" olarak gösterilmez.
 */

export const RECIPIENT_KINDS = ['submit', 'approve', 'reject']
/** Bilinen sorun kodları — ön yüzde kendi metni var (`wr.rcp.problem.<KOD>`); bilinmeyen kod genel metinle gösterilir. */
export const KNOWN_PROBLEMS = [
  'PO_CONTACT_MISSING', 'PO_RECIPIENTS_PASSIVE', 'MANAGER_CONTACT_MISSING', 'MANAGER_RECIPIENTS_PASSIVE',
  'TEAM_EMAIL_MISSING', 'TEAM_EMAIL_PASSIVE', 'SUBMIT_UNREADABLE', 'APPROVE_UNREADABLE', 'REJECT_UNREADABLE',
]
/** Hangi kod hangi gönderimi ilgilendirir (bilinmeyen kod her pencerede gösterilir). */
export const PROBLEM_KINDS = {
  PO_CONTACT_MISSING: ['submit'], PO_RECIPIENTS_PASSIVE: ['submit'], SUBMIT_UNREADABLE: ['submit'],
  MANAGER_CONTACT_MISSING: ['approve'], MANAGER_RECIPIENTS_PASSIVE: ['approve'], APPROVE_UNREADABLE: ['approve'],
  TEAM_EMAIL_MISSING: ['approve', 'reject'], TEAM_EMAIL_PASSIVE: ['approve', 'reject'], REJECT_UNREADABLE: ['reject'],
}
const MAX_PEOPLE = 200

function person(p) {
  if (typeof p === 'string') {
    const email = p.trim()
    return email ? { name: '', email } : null
  }
  if (!p || typeof p !== 'object') return null
  const name = typeof p.name === 'string' ? p.name.trim() : ''
  const email = typeof p.email === 'string' ? p.email.trim() : ''
  if (!name && !email) return null
  return { name, email }
}

function people(list) {
  if (!Array.isArray(list)) return []
  const out = []
  const seen = new Set()
  for (const raw of list) {
    if (out.length >= MAX_PEOPLE) break
    const p = person(raw)
    if (!p) continue
    const key = (p.email || p.name).toLocaleLowerCase('tr')
    if (seen.has(key)) continue
    seen.add(key)
    out.push(p)
  }
  return out
}

/**
 * Yanıt verisi + tür → `{ to, cc, passiveHidden, problems }` ya da `{ unreadable: true, problems }` (biçim tanınmadı,
 * tür bloğu yok ya da sunucu `unreadable` dedi). `problems` bu türü ilgilendiren kodlar (yinelenenler düşer, en çok 10).
 */
export function recipientsFor(data, kind) {
  if (!RECIPIENT_KINDS.includes(kind)) return { unreadable: true, problems: [] }
  if (!data || typeof data !== 'object' || Array.isArray(data)) return { unreadable: true, problems: [] }
  const problems = [...new Set((Array.isArray(data.problems) ? data.problems : [])
    .filter((c) => typeof c === 'string' && /^[A-Z0-9_]{2,60}$/.test(c))
    .filter((c) => !PROBLEM_KINDS[c] || PROBLEM_KINDS[c].includes(kind)))].slice(0, 10)
  const block = data[kind]
  if (!block || typeof block !== 'object' || Array.isArray(block) || block.unreadable === true || !Array.isArray(block.to)) {
    return { unreadable: true, problems: problems.filter((c) => !c.endsWith('_UNREADABLE')) }
  }
  const ph = Number(block.passive_hidden)
  return {
    to: people(block.to),
    cc: people(block.cc),
    passiveHidden: Number.isInteger(ph) && ph > 0 ? ph : 0,
    problems,
  }
}

/** Kişi satırı metni: "Ad Soyad · e@posta" / yalnız biri varsa o. */
export function personText(p) {
  if (!p) return ''
  return p.name && p.email ? `${p.name} · ${p.email}` : (p.name || p.email)
}
