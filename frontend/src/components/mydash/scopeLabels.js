import { TYPE_META, TYPE_ORDER } from '../monitoring/overviewMeta.js'

/**
 * Kutu kapsamı (R3, 2026-12-10) ekran adları: tür seçenekleri ve çip etiketleri. Açık alarm kutusu sertifika sayfasını da
 * süzebilir (alarm sekmeleri sayfa sırasıyla); diğer kapsamlı kutular İzleme Panosu türlerini.
 */
export function scopeTypeOptions(type) {
  return type === 'alerts_open' ? ['cert', ...TYPE_ORDER] : [...TYPE_ORDER]
}

export function scopeTypeLabel(t, key) {
  if (TYPE_META[key]) return t(TYPE_META[key].labelKey)
  if (key === 'cert') return t('alh.mtype.cert')
  return key
}

/**
 * Kutunun kapsam çipleri: önce takımlar (adıyla; ad okunamadıysa "adı okunamayan takım", takım listesi okunurken
 * "yükleniyor"; kişinin görmediği takım "görünmüyor"), sonra türler. Kimlik asla çıplak gösterilmez.
 */
export function scopeChipsOf(scope, { t, teamNames, teamsState, visibleIds = null }) {
  if (!scope) return []
  const chips = []
  for (const id of scope.team_ids || []) {
    const name = teamNames?.get(Number(id))
    const label = name || (teamsState === 'loading' ? t('mydash.wscope.teamLoading') : t('mydash.wscope.teamUnnamed'))
    // P-A (2026-12-25): içe alınan / takımdan kopyalanan panoda kişinin GÖRMEDİĞİ takım "görünmüyor" diye söylenir (kutu o
    // takımı göstermez — sunucu kapsamı görüş alanıyla keser). Yalnız takım listesi okunduysa (`visibleIds` verildiyse).
    if (visibleIds instanceof Set && !visibleIds.has(Number(id))) {
      chips.push({ key: 't' + id, kind: 'team', hidden: true, label: t('mydash.wscope.teamNotVisible', label) })
      continue
    }
    chips.push({ key: 't' + id, kind: 'team', label })
  }
  for (const k of scope.types || []) chips.push({ key: 'y' + k, kind: 'type', label: scopeTypeLabel(t, k) })
  return chips
}

/**
 * Seçicinin takım seçenekleri: kurum geneli görüş (`monitoringAll` true ya da `/me` görüş listesi göndermedi — global
 * görüntüleyici) → bütün etkin takımlar; kapsamlı kullanıcı → görüş takımları + paylaşımla görülen takımlar. Ad sıralı.
 */
export function scopeTeamOptions(directory, me, monitoringAll) {
  const teams = Array.isArray(directory) ? directory.filter((x) => x && x.id != null) : []
  const allowAll = monitoringAll === true || !me || !Array.isArray(me.view_team_ids)
  let allowed = null
  if (!allowAll) {
    allowed = new Set(me.view_team_ids.map(Number))
    for (const g of Array.isArray(me.access_grants) ? me.access_grants : []) if (g?.team_id != null) allowed.add(Number(g.team_id))
  }
  const coll = new Intl.Collator('tr', { sensitivity: 'base', numeric: true })
  return teams
    .filter((x) => (allowed ? allowed.has(Number(x.id)) : x.active !== false))
    .map((x) => ({ value: Number(x.id), label: String(x.name || '') }))
    .sort((a, b) => coll.compare(a.label, b.label))
}
