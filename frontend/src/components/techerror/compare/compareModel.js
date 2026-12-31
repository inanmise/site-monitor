/**
 * "Geçen ay | Bu ay" yan yana karşılaştırma (2026-12-25, B paketi) — saf kurallar.
 *
 * <p>Kaynaklar: geçen ay = rapor ayrıntısının `previous` alanı (sunucu yalnız AYNI kimlik + AYNI türdeki alanları gönderir —
 * `sameTypeFields`), bu ay = düzenleyicinin gösterdiği değerler (taslak + canlı otomatik hesap). Sayısal / yüzde / evet-hayır
 * alanları gösterge bölümü başına gruplanır (özet kartına gömülü bölümler de kendi başlıklarıyla). Bilinmeyen hiçbir zaman
 * "iyi" sayılmaz: yön tanımsız, değişim yok ya da bir taraf boşsa ton nötr; muaf alanda fark hesaplanmaz.
 */
import { allFields, deltaOf, effectiveBetter, fieldExempt } from '../techErrorModel.js'

/** Karşılaştırılan alan türleri — metin / uzun metin satır vermez. */
export const COMPARE_TYPES = Object.freeze(['number', 'percent', 'yesno'])

/** Tablo ↔ kart eşiği: karşılaştırma kabı bu genişliğin altındaysa kartlar (px, kap genişliği). */
export const COMPARE_TABLE_MIN_PX = 640

/**
 * Önceki raporun durumu: `none` = önceki rapor yok (sunucu `previous: null`), `unknown` = alan hiç gelmedi (eski sunucu /
 * okunamadı), `ok` = karşılaştırılabilir.
 */
export function previousState(data) {
  if (!data || typeof data !== 'object' || !Object.prototype.hasOwnProperty.call(data, 'previous')) return 'unknown'
  const p = data.previous
  if (p == null) return 'none'
  return typeof p === 'object' ? 'ok' : 'unknown'
}

/** Değer sayıya çevrilebilir mi (boş metin / null değil)? */
function present(v) {
  return v != null && v !== ''
}

/**
 * Bir satırın tonu: `better` / `worse` yalnız alan bir yön tanımlıyorsa (açık `better` ya da yüzde → lower) ve fark
 * yukarı / aşağıysa; aksi hâlde `neutral`.
 */
export function rowTone(field, delta) {
  if (!delta || delta.dir === 'flat') return 'neutral'
  const better = effectiveBetter(field)
  if (better === 'higher') return delta.dir === 'up' ? 'better' : 'worse'
  if (better === 'lower') return delta.dir === 'down' ? 'better' : 'worse'
  return 'neutral'
}

/**
 * Karşılaştırma satırları. `resolve(text)` başlık / etiketteki yer tutucuları çözer; `lang` sayı biçimi içindir.
 *
 * @returns {{ groups: Array<{ id: string, title: string, rows: Array<object> }>, counts: { rows: number, better: number,
 *   worse: number, changed: number, missingPrev: number } }}
 */
export function buildCompareRows(template, values, previous, lang, resolve = (x) => x) {
  const curFields = values?.fields || {}
  const curUnits = values?.units || {}
  const prevFields = previous?.fields || {}
  const prevUnits = previous?.units || {}
  const counts = { rows: 0, better: 0, worse: 0, changed: 0, missingPrev: 0 }
  const groups = []
  for (const s of template?.sections || []) {
    if (s?.kind !== 'metrics') continue
    const rows = []
    for (const f of s.fields || []) {
      if (!f || !COMPARE_TYPES.includes(f.type)) continue
      const cur = present(curFields[f.id]) ? curFields[f.id] : null
      const prev = present(prevFields[f.id]) ? prevFields[f.id] : null
      const curExempt = fieldExempt(f, curFields)
      const prevExempt = fieldExempt(f, prevFields)
      let delta = null
      let changed = false
      if (!curExempt && !prevExempt && cur != null && prev != null) {
        if (f.type === 'yesno') {
          changed = !!cur !== !!prev
        } else {
          delta = deltaOf(f, prev, cur, lang, curUnits[f.id] ?? null)
          changed = !!delta && delta.dir !== 'flat'
        }
      }
      const tone = f.type === 'yesno' ? 'neutral' : rowTone(f, delta)
      counts.rows++
      // Bu ay muaf olan alanın ("... hayır ise sorma") geçen ay değeri eksik sayılmaz — bu ay da sorulmuyor (inceleme 2026-12-25)
      if (prev == null && !prevExempt && !curExempt) counts.missingPrev++
      if (changed) counts.changed++
      if (tone === 'better') counts.better++
      if (tone === 'worse') counts.worse++
      rows.push({
        id: f.id,
        label: resolve(f.label || '') || f.id,
        type: f.type,
        computed: !!f.calc,
        prev,
        cur,
        prevUnit: prevUnits[f.id] ?? null,
        curUnit: curUnits[f.id] ?? null,
        prevExempt,
        curExempt,
        delta,
        changed,
        tone,
        better: effectiveBetter(f),
      })
    }
    if (rows.length) groups.push({ id: s.id, title: resolve(s.title || '') || '', rows })
  }
  return { groups, counts }
}

/** Şablonda karşılaştırılabilir alan var mı (düğmenin görünür olması için). */
export function hasComparableFields(template) {
  return allFields(template).some((f) => f && COMPARE_TYPES.includes(f.type))
}
