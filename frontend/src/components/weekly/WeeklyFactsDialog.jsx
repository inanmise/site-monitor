import { useEffect, useMemo, useRef, useState } from 'react'
import { DatabaseZap, ListPlus, Lock } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { cn } from '@/lib/utils'
import { isEndpointUnsupported } from '../page/resourcescan/resourceScanReportModel.js'
import { FACT_KINDS, factRowKey, factSummary, factsToMarkdown, readFacts } from './weeklyFacts.js'
import { acquireRequest, releaseRequest } from './weeklyJoin.js'

/**
 * "Sistemden ekle" (2026-11-26, P15): raporun takımının bu ISO haftasındaki olay kayıtları, kesintiler (süreleriyle),
 * bakım pencereleri ve sertifika yenilemeleri. Tür seçilir → satırlar (yalnız tıklanınca okunur) → seçilenler bölüm
 * notuna imleç konumunda Markdown tablo olarak eklenir; yazar sonra düzenler. Okuma hatası "okunamadı + yeniden dene",
 * asla "kayıt yok"; eski sürüm (404 / 405) "bu sürümde yok".
 *
 * Test kancaları: `wr-facts-open` (tetik), `wr-facts` (pencere gövdesi, `data-kind` + `data-state`), `wr-facts-row`,
 * `wr-facts-insert`.
 */
export function WeeklyFactsButton({ reportId, weekLabel, onInsert, disabled, defaultKind }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  return (
    <>
      <Button type="button" variant="outline" size="sm" data-slot="wr-facts-open" disabled={disabled}
        className="pointer-coarse:h-10" onClick={() => setOpen(true)}>
        <DatabaseZap aria-hidden="true" /> {t('wr.facts.open')}
      </Button>
      {open && (
        <WeeklyFactsDialog reportId={reportId} weekLabel={weekLabel} defaultKind={defaultKind} onClose={() => setOpen(false)}
          onInsert={(md) => { onInsert(md); setOpen(false) }} />
      )}
    </>
  )
}

/** Henüz okunmamış türün durumu — sabit nesne (her çizimde yeni nesne useMemo bağımlılıklarını bozardı). */
const LOADING = Object.freeze({ phase: 'loading' })

export default function WeeklyFactsDialog({ reportId, weekLabel, onClose, onInsert, defaultKind }) {
  const t = useT()
  const [kind, setKind] = useState(() => (FACT_KINDS.includes(defaultKind) ? defaultKind : 'incidents'))
  const [byKind, setByKind] = useState({})          // kind → { phase, rows, truncated, error }
  const [selected, setSelected] = useState(() => new Set())
  const [nonce, setNonce] = useState(0)
  const reqRef = useRef(null)
  const cur = byKind[kind] || LOADING

  useEffect(() => {
    if (byKind[kind]?.phase === 'ok' || byKind[kind]?.phase === 'hidden') return undefined
    let alive = true
    setByKind((m) => ({ ...m, [kind]: { phase: 'loading' } }))
    // StrictMode'un hemen ikinci koşusu aynı isteği paylaşır; tür değişince ya da pencere kapanınca istek iptal edilir
    const entry = acquireRequest(reqRef, `${reportId}|${kind}|${nonce}`,
      (signal) => api.weeklyReports.facts(reportId, kind, { signal }))
    ;(async () => {
      const res = await entry.promise
      if (!alive || entry.ctrl.signal.aborted) return
      let next
      if (res?.success) {
        const read = readFacts(res.data)
        // Yetki yoksa ayrı, nötr durum (kayıt yok DEĞİL — bilgi var ama gösterilemez)
        next = !read ? { phase: 'unreadable' } : read.hidden ? { phase: 'hidden' } : { phase: 'ok', ...read }
      } else if (isEndpointUnsupported(res)) {
        next = { phase: 'unsupported' }
      } else {
        next = { phase: 'unreadable', error: res }
      }
      setByKind((m) => ({ ...m, [kind]: next }))
    })()
    return () => { alive = false; releaseRequest(reqRef, entry) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [kind, reportId, nonce])

  // Tür değişince seçim sıfırlanır (başka türün satırları başka sütunlar taşır)
  function pickKind(v) {
    if (!FACT_KINDS.includes(v) || v === kind) return
    setKind(v)
    setSelected(new Set())
  }

  const rows = useMemo(() => (cur.phase === 'ok' ? cur.rows : []), [cur])
  // Kimlik alanları aynı olan iki satır (aynı pencerenin iki oluşumu vb.) ayrı seçilsin: yinelenen anahtara sıra eklenir
  const keys = useMemo(() => {
    const seen = new Set()
    return rows.map((r, i) => {
      let k = factRowKey(r, i, kind)
      if (seen.has(k)) k = `${k}#${i}`
      seen.add(k)
      return k
    })
  }, [rows, kind])
  const allOn = keys.length > 0 && keys.every((k) => selected.has(k))
  const toggle = (k) => setSelected((s) => { const n = new Set(s); if (n.has(k)) n.delete(k); else n.add(k); return n })
  const toggleAll = () => setSelected(allOn ? new Set() : new Set(keys))

  function insert() {
    const chosen = rows.filter((r, i) => selected.has(keys[i]))
    const md = factsToMarkdown(kind, chosen, t, t(`wr.facts.heading.${kind}`, weekLabel || ''))
    if (md) onInsert(md)
  }

  const count = rows.filter((_, i) => selected.has(keys[i])).length
  return (
    <ModalShell open onClose={onClose} size="md" scrollBody icon={DatabaseZap} title={t('wr.facts.title')}
      footer={<>
        <Button variant="secondary" onClick={onClose}>{t('wr.cancel')}</Button>
        <Button data-slot="wr-facts-insert" disabled={count === 0} onClick={insert}>
          <ListPlus aria-hidden="true" /> {t('wr.facts.insert', count)}
        </Button>
      </>}>
      <div data-slot="wr-facts" data-kind={kind} data-state={cur.phase} className="flex min-w-0 flex-col gap-3">
        <p className="text-sm text-muted-foreground">{t('wr.facts.desc', weekLabel || '')}</p>
        <ToggleGroup type="single" value={kind} onValueChange={pickKind} spacing={1.5} aria-label={t('wr.facts.kind')}
          data-slot="wr-facts-kinds" className="flex w-auto flex-wrap">
          {FACT_KINDS.map((k) => (
            <ToggleGroupItem key={k} value={k} data-kind={k}
              className="h-9 flex-none rounded-full border px-3 text-xs font-medium data-[state=on]:border-primary data-[state=on]:bg-primary data-[state=on]:text-primary-foreground pointer-coarse:h-10">
              {t(`wr.facts.kind.${k}`)}
            </ToggleGroupItem>
          ))}
        </ToggleGroup>

        {cur.phase === 'loading' && (
          <p role="status" className="flex items-center gap-2 text-sm text-muted-foreground"><Spinner decorative className="size-4" /> {t('wr.facts.loading')}</p>
        )}
        {cur.phase === 'unsupported' && (
          <StatusBlock tone="neutral" icon={DatabaseZap} title={t('wr.facts.unsupported')} className="py-6" />
        )}
        {cur.phase === 'hidden' && (
          <div data-slot="wr-facts-hidden">
            <StatusBlock tone="neutral" icon={Lock} title={t('wr.facts.hidden')} className="py-6" />
          </div>
        )}
        {cur.phase === 'unreadable' && (
          <AlertBanner tone="danger" className="mb-0" details={cur.error}
            actions={<Button type="button" variant="secondary" size="sm" className="pointer-coarse:h-10"
              onClick={() => { setByKind((m) => ({ ...m, [kind]: undefined })); setNonce((n) => n + 1) }}>{t('wr.facts.retry')}</Button>}>
            {t('wr.facts.unreadable')}
          </AlertBanner>
        )}
        {cur.phase === 'ok' && cur.partial && (
          <p data-slot="wr-facts-partial" className="text-xs text-amber-700 dark:text-amber-400">{t('wr.facts.partial')}</p>
        )}
        {cur.phase === 'ok' && rows.length === 0 && (
          <StatusBlock tone="neutral" icon={DatabaseZap} title={t(`wr.facts.none.${kind}`)} className="py-6" />
        )}
        {cur.phase === 'ok' && rows.length > 0 && (
          <>
            <Label className="flex min-h-10 cursor-pointer items-center gap-3 border-b pb-2 text-sm font-semibold">
              <Checkbox checked={allOn} onCheckedChange={toggleAll} aria-label={t('wr.facts.selectAll')} />
              {t('wr.facts.selectAll')} <span className="font-normal text-muted-foreground tabular-nums">({rows.length})</span>
            </Label>
            <ul className="m-0 flex list-none flex-col gap-1 p-0">
              {rows.map((r, i) => {
                const k = keys[i]
                const s = factSummary(kind, r, t)
                const on = selected.has(k)
                return (
                  <li key={k}>
                    <Label data-slot="wr-facts-row" data-selected={on || undefined}
                      className={cn('flex min-h-10 cursor-pointer items-start gap-3 rounded-md border px-3 py-2 font-normal leading-snug',
                        on && 'border-primary bg-primary/5')}>
                      <Checkbox checked={on} onCheckedChange={() => toggle(k)} className="mt-0.5" aria-label={s.title} />
                      <span className="flex min-w-0 flex-col gap-0.5">
                        <span className="text-sm font-medium [overflow-wrap:anywhere]">{s.title}</span>
                        {s.detail && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{s.detail}</span>}
                      </span>
                    </Label>
                  </li>
                )
              })}
            </ul>
            {cur.truncated && (
              <p data-slot="wr-facts-truncated" className="text-xs text-amber-700 dark:text-amber-400">{t('wr.facts.truncated', rows.length)}</p>
            )}
          </>
        )}
      </div>
    </ModalShell>
  )
}
