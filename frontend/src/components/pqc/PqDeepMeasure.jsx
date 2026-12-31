import { useEffect, useId, useRef, useState } from 'react'
import { Radar } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import AlertBanner from '../ui/AlertBanner.jsx'
import { isUnsureResult } from '../../utils/unsureResult.js'
import SslCheckGroups from '../certmodal/SslCheckGroups.jsx'
import { pqDeepRows } from '../certmodal/sslModel.js'
import { mergeDeep } from './pqDeepModel.js'

/**
 * Sertifika penceresi → SSL sekmesi → Kuantum geçişi bölümündeki "Grupları ölç" (paket K-A, 2026-12-25). Elle tetiklenir
 * (kendiliğinden ASLA ölçmez): hangi PQ gruplarının kabul edildiği (grup matrisi, eski Kyber taslağı, HRR) ve istenirse
 * yük dengeleyici düğümleri. Sonuç kalıcı olur (`latest_checks`), bu bölümde hemen gösterilir; SSL satırları bir sonraki
 * kontrolde / pencere yeniden açılınca güncellenir. Görünür olması için sunucu önizlemesinin `pq_deep_can_measure` alanı
 * true olmalı (tanılama izni + takım yetkisi + ağ kaydı).
 *
 * <p>Test kancaları: `pqc-cert-deep` (+ `data-state` idle | busy | done | error), `pqc-cert-deep-run`,
 * `pqc-cert-deep-nodes`, `pqc-cert-deep-error` (+ `data-kind`).
 */
export default function PqDeepMeasure({ domain, data }) {
  const t = useT()
  const nodesId = useId()
  const [nodes, setNodes] = useState(true)
  const [state, setState] = useState('idle')
  const [result, setResult] = useState(null)
  const [error, setError] = useState(null)
  const seqRef = useRef(0)
  useEffect(() => () => { seqRef.current += 1 }, [])
  useEffect(() => { seqRef.current += 1; setState('idle'); setResult(null); setError(null) }, [domain])

  async function run() {
    if (state === 'busy') return
    const seq = ++seqRef.current
    setState('busy')
    setError(null)
    try {
      const res = await api.measurePqDeep(domain, { nodes })
      if (seq !== seqRef.current) return
      if (res?.success && res.data) {
        setResult({ ...mergeDeep(data || {}, res.data), stored: res.data.stored })
        setState('done')
        return
      }
      setState('error')
      if (isUnsureResult(res)) setError({ kind: 'unsure', text: t('pqc.deep.err.unsure') })
      else if (res?.status === 405) setError({ kind: 'unsupported', text: t('pqc.deep.err.unsupported') })
      else if (res?.status === 429) setError({ kind: 'busy', text: res?.error || t('pqc.deep.err.busy') })
      else setError({ kind: 'failed', text: res?.error || t('pqc.deep.err.failed') })
    } catch (e) {
      if (seq !== seqRef.current) return
      setState('error')
      setError(isUnsureResult(e)
        ? { kind: 'unsure', text: t('pqc.deep.err.unsure') }
        : { kind: 'failed', text: e?.message || t('pqc.deep.err.failed') })
    }
  }

  const rows = result ? pqDeepRows(result) : []
  return (
    <div data-slot="pqc-cert-deep" data-state={state} className="flex min-w-0 flex-col gap-2 rounded-md border px-3 py-2.5">
      <div className="flex min-w-0 flex-col gap-0.5">
        <span className="text-xs font-semibold">{t('pqc.deep.title')}</span>
        <span className="text-xs leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.deep.desc')}</span>
      </div>
      <div className="flex min-w-0 flex-wrap items-center gap-x-4 gap-y-2">
        <div className="flex min-w-0 items-center gap-2">
          <Checkbox id={nodesId} data-slot="pqc-cert-deep-nodes" checked={nodes} disabled={state === 'busy'}
            onCheckedChange={(v) => setNodes(v === true)} />
          <Label htmlFor={nodesId} className="text-xs font-normal [overflow-wrap:anywhere]">{t('pqc.deep.nodes')}</Label>
        </div>
        <Button type="button" size="sm" variant="outline" data-slot="pqc-cert-deep-run" disabled={state === 'busy'}
          className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10" onClick={run}>
          <Radar aria-hidden="true" />{state === 'busy' ? t('pqc.deep.running') : t('pqc.deep.run')}
        </Button>
      </div>
      <p className="m-0 text-[11px] leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.deep.note')}</p>
      <div aria-live="polite" className="min-w-0">
        {state === 'error' && error && (
          <AlertBanner tone={error.kind === 'busy' || error.kind === 'unsupported' ? 'warning' : 'danger'}>
            <span data-slot="pqc-cert-deep-error" data-kind={error.kind}>{error.text}</span>
          </AlertBanner>
        )}
        {state === 'done' && (
          <div className="flex min-w-0 flex-col gap-2">
            <p data-slot="pqc-cert-deep-done" className="m-0 text-xs font-medium [overflow-wrap:anywhere]">
              {result?.stored === false ? t('pqc.deep.doneNotStored') : t('pqc.deep.done')}
            </p>
            {rows.length > 0 && <SslCheckGroups groups={[{ key: 'pq', rows }]} />}
          </div>
        )}
      </div>
    </div>
  )
}
