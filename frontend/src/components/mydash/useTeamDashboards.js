import { useCallback, useEffect, useMemo, useState } from 'react'
import { api } from '../../api/client'
import { TEAM_PREFIX, normalizeName } from './dashboardsModel.js'

/**
 * Takım panoları (P-A, 2026-12-25): `GET /api/mydash/team-dashboards` — kişinin kendi takımlarına yayımlanmış panolar
 * (salt okunur sekme) ve yayımlayabileceği takımlar. Durum:
 *   idle        — istenmedi (yetki yok ya da tercihler hazır değil)
 *   loading     — ilk okuma sürüyor
 *   ok          — okundu (`items` boş olabilir: takımına yayımlanmış pano yok)
 *   failed      — okunamadı (eski veri varsa korunur, yoksa sekmeler hiç çizilmez — "takım panosu yok" DENMEZ)
 *   unsupported — eski sürüm pod (404 / 405) → sekmeler yok
 *   forbidden   — 403 (izin yok) → sekmeler yok
 */
export function useTeamDashboards(enabled) {
  const [st, setSt] = useState({ state: 'idle', items: [], manageable: [], canPublish: false })
  const [nonce, setNonce] = useState(0)
  useEffect(() => {
    if (!enabled) return undefined
    let alive = true
    const ctrl = typeof AbortController === 'function' ? new AbortController() : null
    setSt((s) => (s.state === 'ok' ? s : { ...s, state: 'loading' }))
    Promise.resolve()
      .then(() => api.mydash.teamDashboards(ctrl ? { signal: ctrl.signal } : {}))
      .then((res) => {
        if (!alive) return
        if (res?.success) {
          const data = res.data && typeof res.data === 'object' ? res.data : {}
          setSt({
            state: 'ok',
            items: Array.isArray(data.items) ? data.items : [],
            manageable: Array.isArray(data.manageable) ? data.manageable : [],
            canPublish: data.can_publish === true,
          })
          return
        }
        const status = Number(res?.status)
        if (status === 405 || (status === 404 && res?.code !== 'TEAM_NOT_FOUND')) {
          setSt({ state: 'unsupported', items: [], manageable: [], canPublish: false })
        } else if (status === 403) {
          setSt({ state: 'forbidden', items: [], manageable: [], canPublish: false })
        } else {
          // Okunamadı: önceki okunmuş veri korunur (sekme kaybolmaz), durum "failed" olur
          setSt((s) => ({ ...s, state: 'failed' }))
        }
      })
      .catch(() => { if (alive) setSt((s) => ({ ...s, state: 'failed' })) })
    return () => { alive = false; try { ctrl?.abort() } catch { /* yoksay */ } }
  }, [enabled, nonce])
  const reload = useCallback(() => setNonce((n) => n + 1), [])
  return useMemo(() => {
    const boards = (st.items || []).map(teamBoardOf).filter(Boolean)
    return { state: st.state, boards, manageable: st.manageable || [], canPublish: st.canPublish, reload }
  }, [st, reload])
}

/** Sunucu satırı → sayfanın pano nesnesi; biçimi bozuk satır düşer. */
export function teamBoardOf(item) {
  if (!item || typeof item !== 'object') return null
  const teamId = Number(item.team_id)
  if (!Number.isInteger(teamId) || teamId <= 0) return null
  const layout = item.layout && typeof item.layout === 'object' && Array.isArray(item.layout.widgets) ? item.layout : null
  if (!layout) return null
  return {
    id: TEAM_PREFIX + teamId,
    kind: 'team',
    teamId,
    teamName: typeof item.team_name === 'string' && item.team_name.trim() ? item.team_name : null,
    name: normalizeName(item.name),
    body: layout,
    version: Number.isFinite(Number(item.version)) ? Number(item.version) : 0,
    publishedBy: typeof item.published_by_name === 'string' ? item.published_by_name : null,
    publishedAt: typeof item.published_at === 'string' ? item.published_at : null,
    canManage: item.can_manage === true,
  }
}
