import { useCallback, useEffect, useRef, useState } from 'react'
import { FlaskConical, RefreshCcw } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import Field from '../../ui/Field.jsx'
import StatusBlock from '../../ui/StatusBlock.jsx'
import { LoadingBlock } from '../../ui/Progress.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/shadcn/dialog'
import { Input } from '@/components/shadcn/input'
import { cn } from '@/lib/utils'
import { candidateBody, deltaTone, durationParts, failureKind, LIMITS } from './noiseBacktestModel.js'

const WRAP = 'min-w-0 [overflow-wrap:anywhere]'
const TOUCH = 'pointer-coarse:h-10'

/** Saniye → metin (bilinmeyen "—"). */
function Duration({ seconds, t, signed = false }) {
  const p = durationParts(seconds)
  if (!p) return <>—</>
  const sign = signed && seconds > 0 ? '+' : signed && seconds < 0 ? '−' : ''
  const abs = { ...p, n: Math.abs(p.n), m: p.m == null ? null : Math.abs(p.m) }
  return <>{sign}{t(abs.key, abs.n, abs.m)}</>
}

/** Bir sonuç kutucuğu: başlık, değer, alt satır. Ton yalnız bilinen değerden; bilinmeyen nötr. */
function Tile({ slot, label, value, sub, tone = 'neutral' }) {
  return (
    <div data-slot={slot} data-tone={tone}
      className={cn('flex min-w-0 flex-col gap-0.5 rounded-lg border p-3',
        tone === 'worse' && 'border-warning/60 bg-warning/5',
        tone === 'better' && 'border-primary/40 bg-primary/5')}>
      <span className={cn('text-xs text-muted-foreground', WRAP)}>{label}</span>
      <span className="text-xl font-semibold tabular-nums">{value}</span>
      {sub && <span className={cn('text-xs text-muted-foreground', WRAP)}>{sub}</span>}
    </div>
  )
}

/** Alarm sayısı + belirsiz kısmı. */
function alarmsText(r, t) {
  if (!r || typeof r.alarms !== 'number') return '—'
  return String(r.alarms)
}
function uncertainText(r, t) {
  if (!r || typeof r.uncertain !== 'number' || r.uncertain === 0) return null
  return t('noise.bt.uncertain', r.uncertain)
}

/**
 * Gürültü önerisi geri-test penceresi (R3 Öneri 12). Açılışta şimdiki ayarla bir kez koşar; aday teyit sayısı / aralığı /
 * yavaşlık eşiği girilip yeniden koşulur. Hiçbir ayarı DEĞİŞTİRMEZ. Sonuç YAKLAŞIK (rozet + yöntem notu).
 */
export default function NoiseBacktestDialog({ open, onOpenChange, suggestion }) {
  const t = useT()
  const [form, setForm] = useState({ attempts: '', interval: '', slow: '' })
  const [errors, setErrors] = useState({})
  const [state, setState] = useState({ phase: 'idle', data: null, kind: null, message: null })
  const seq = useRef(0)
  const ctrl = useRef(null)
  const s = suggestion || {}
  const slowSupported = s.monitor_type !== 'ping'

  const run = useCallback(async (values) => {
    const { errors: errs, body } = candidateBody(values, { slowSupported })
    setErrors(errs)
    if (Object.keys(errs).length) return
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = typeof AbortController !== 'undefined' ? new AbortController() : null
    ctrl.current = ac
    setState((p) => ({ ...p, phase: 'loading', kind: null, message: null }))
    let res
    try {
      res = await api.admin.noiseBacktest({ monitor_type: s.monitor_type, target: s.target, ...body }, { signal: ac?.signal })
    } catch (e) {
      res = { success: false, status: 0, error: e?.message || null }
    }
    if (my !== seq.current) return
    if (res?.success && res.data) {
      setState({ phase: 'ok', data: res.data, kind: null, message: null })
      return
    }
    const kind = failureKind(res) || 'failed'
    if (kind === 'invalid' && res?.fields && typeof res.fields === 'object') {
      setErrors(Object.fromEntries(Object.entries(res.fields).map(([k, v]) => [k, String(v)])))
    }
    setState((p) => ({ phase: 'error', data: kind === 'busy' || kind === 'invalid' ? p.data : null, kind, message: res?.error || res?.message || null }))
  }, [s.monitor_type, s.target, slowSupported])

  useEffect(() => {
    if (!open) {
      seq.current++
      ctrl.current?.abort()
      return undefined
    }
    setForm({ attempts: '', interval: '', slow: '' })
    setErrors({})
    setState({ phase: 'idle', data: null, kind: null, message: null })
    run({})
    return () => { seq.current++; ctrl.current?.abort() }
  }, [open, run])

  const d = state.data
  const confirm = d?.confirm
  const slow = d?.slow
  const ERR_PARAMS = {
    'noise.bt.err.attempts': [LIMITS.maxAttempts],
    'noise.bt.err.interval': [LIMITS.minInterval, LIMITS.maxInterval],
    'noise.bt.err.slow': [LIMITS.maxSlow],
  }
  const errText = (k) => (errors[k] ? (ERR_PARAMS[errors[k]] ? t(errors[k], ...ERR_PARAMS[errors[k]]) : errors[k]) : null)
  const placeholderOf = (v) => (v == null ? t('noise.bt.current') : t('noise.bt.currentValue', v))
  const loading = state.phase === 'loading'

  const onSubmit = (e) => {
    e.preventDefault()
    if (loading) return
    run(form)
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent data-slot="noise-bt-dialog" data-phase={state.phase}
        className={cn('flex max-h-[92dvh] flex-col gap-3 overflow-hidden sm:max-w-2xl', PHONE_FULLSCREEN)}>
        <DialogHeader>
          <DialogTitle className="flex flex-wrap items-center gap-2">
            <FlaskConical aria-hidden="true" className="size-5 shrink-0" />
            <span className={WRAP}>{t('noise.bt.title')}</span>
            <Badge variant="warning" data-slot="noise-bt-approx" className="rounded-md">{t('noise.bt.approx')}</Badge>
          </DialogTitle>
          <DialogDescription className={WRAP}>
            <span className="font-semibold text-foreground" data-slot="noise-bt-target">{s.target}</span>
            {s.type ? <> · <span className="font-mono text-[0.9em]">{s.type}</span></> : null}
          </DialogDescription>
        </DialogHeader>
        <div className="min-h-0 flex-1 overflow-y-auto pr-1" data-slot="noise-bt-body">
          <p className={cn('mb-3 text-[0.85em] text-muted-foreground', WRAP)} data-slot="noise-bt-method">{t('noise.bt.method')}</p>
          <form onSubmit={onSubmit} noValidate className="grid gap-x-3 sm:grid-cols-3" data-slot="noise-bt-form">
            <Field label={t('noise.bt.attempts')} name="confirm_attempts" error={errText('confirm_attempts')}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} inputMode="numeric" aria-describedby={describedBy} aria-invalid={invalid} className={TOUCH}
                  data-slot="noise-bt-attempts" value={form.attempts}
                  placeholder={placeholderOf(confirm?.current?.attempts)}
                  onChange={(e) => setForm((f) => ({ ...f, attempts: e.target.value }))} />
              )}
            </Field>
            <Field label={t('noise.bt.interval')} name="confirm_interval_seconds" error={errText('confirm_interval_seconds')}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} inputMode="numeric" aria-describedby={describedBy} aria-invalid={invalid} className={TOUCH}
                  data-slot="noise-bt-interval" value={form.interval}
                  placeholder={placeholderOf(confirm?.current?.interval_seconds)}
                  onChange={(e) => setForm((f) => ({ ...f, interval: e.target.value }))} />
              )}
            </Field>
            {slowSupported && (
              <Field label={t('noise.bt.slow')} name="slow_threshold_ms" error={errText('slow_threshold_ms')}>
                {({ id, describedBy, invalid }) => (
                  <Input id={id} inputMode="numeric" aria-describedby={describedBy} aria-invalid={invalid} className={TOUCH}
                    data-slot="noise-bt-slow" value={form.slow}
                    placeholder={slow?.current_threshold_ms == null ? t('noise.bt.slowOff') : t('noise.bt.currentValue', slow.current_threshold_ms)}
                    onChange={(e) => setForm((f) => ({ ...f, slow: e.target.value }))} />
                )}
              </Field>
            )}
            <div className="sm:col-span-3">
              <Button type="submit" size="sm" className={cn('w-full sm:w-auto', TOUCH)} disabled={loading} data-slot="noise-bt-run">
                <RefreshCcw aria-hidden="true" />{t('noise.bt.run')}
              </Button>
            </div>
          </form>

          <div className="mt-3" aria-live="polite">
            {loading && <LoadingBlock label={t('noise.bt.loading')} />}
            {state.phase === 'error' && state.kind === 'not_found' && (
              <StatusBlock tone="neutral" title={t('noise.bt.notFound')} description={state.message || undefined} />
            )}
            {state.phase === 'error' && state.kind === 'unsupported' && (
              <StatusBlock tone="neutral" title={t('noise.bt.unsupported')} />
            )}
            {state.phase === 'error' && state.kind === 'busy' && (
              <StatusBlock tone="info" title={t('noise.bt.busy')} description={state.message || undefined} />
            )}
            {state.phase === 'error' && state.kind === 'failed' && (
              <StatusBlock tone="danger" title={t('noise.bt.failed')} description={state.message || undefined}
                actions={<Button type="button" size="sm" variant="secondary" className={TOUCH} onClick={() => run(form)}>{t('noise.bt.retry')}</Button>} />
            )}
            {d && state.phase !== 'loading' && (
              <Results d={d} t={t} />
            )}
          </div>
        </div>
        <DialogFooter>
          <Button type="button" variant="outline" className={TOUCH} onClick={() => onOpenChange(false)}>{t('noise.bt.close')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function Results({ d, t }) {
  const c = d.confirm || {}
  const cur = c.current, cand = c.candidate
  const missed = c.missed_short
  const slow = d.slow || {}
  const tone = deltaTone(cur?.alarms, cand?.alarms)
  return (
    <div className="flex flex-col gap-3" data-slot="noise-bt-results">
      <p className={cn('text-[0.82em] text-muted-foreground', WRAP)} data-slot="noise-bt-rows">
        {t('noise.bt.rows', d.rows ?? 0, d.days ?? 30)}
        {d.truncated ? <> · <span data-slot="noise-bt-truncated">{t('noise.bt.truncated', (d.covered_from || '').replace('T', ' '))}</span></> : null}
      </p>
      <section className="flex flex-col gap-2" aria-labelledby="noise-bt-confirm-h">
        <h3 id="noise-bt-confirm-h" className="text-sm font-semibold">{t('noise.bt.confirmTitle')}</h3>
        <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
          <Tile slot="noise-bt-cur" label={t('noise.bt.curAlarms', cur?.attempts ?? '—', cur?.interval_seconds ?? '—')}
            value={alarmsText(cur, t)} sub={uncertainText(cur, t)} />
          <Tile slot="noise-bt-cand" label={t('noise.bt.candAlarms', cand?.attempts ?? '—', cand?.interval_seconds ?? '—')}
            value={alarmsText(cand, t)} sub={uncertainText(cand, t)} tone={tone === 'better' ? 'better' : tone === 'worse' ? 'worse' : 'neutral'} />
          <Tile slot="noise-bt-delay" label={t('noise.bt.delay')}
            value={<Duration seconds={c.extra_delay_seconds} t={t} signed />}
            tone={typeof c.extra_delay_seconds === 'number' && c.extra_delay_seconds > 0 ? 'worse' : 'neutral'} />
          <Tile slot="noise-bt-missed" label={t('noise.bt.missed')}
            value={typeof missed?.count === 'number' ? String(missed.count) : '—'}
            sub={missed?.count > 0 ? <>{t('noise.bt.longest')} <Duration seconds={missed.longest_seconds} t={t} /></> : uncertainText(missed, t)}
            tone={missed?.count > 0 ? 'worse' : 'neutral'} />
        </div>
        {c.episodes === 0 && <p className="text-[0.82em] text-muted-foreground" data-slot="noise-bt-no-episodes">{t('noise.bt.noEpisodes')}</p>}
      </section>
      <section className="flex flex-col gap-2" aria-labelledby="noise-bt-slow-h">
        <h3 id="noise-bt-slow-h" className="text-sm font-semibold">{t('noise.bt.slowTitle')}</h3>
        {slow.supported === false ? (
          <p className={cn('text-[0.82em] text-muted-foreground', WRAP)} data-slot="noise-bt-slow-unsupported">{t('noise.bt.slowUnsupported')}</p>
        ) : (
          <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
            <Tile slot="noise-bt-slow-cur"
              label={slow.current_threshold_ms == null ? t('noise.bt.slowCurOff') : t('noise.bt.slowCur', slow.current_threshold_ms)}
              value={slow.current ? alarmsText(slow.current, t) : '—'} sub={slow.current ? uncertainText(slow.current, t) : null} />
            <Tile slot="noise-bt-slow-cand"
              label={slow.candidate_threshold_ms == null ? t('noise.bt.slowCandOff') : t('noise.bt.slowCand', slow.candidate_threshold_ms)}
              value={slow.candidate ? alarmsText(slow.candidate, t) : '—'} sub={slow.candidate ? uncertainText(slow.candidate, t) : null}
              tone={(() => { const x = deltaTone(slow.current?.alarms, slow.candidate?.alarms); return x === 'better' ? 'better' : x === 'worse' ? 'worse' : 'neutral' })()} />
          </div>
        )}
      </section>
    </div>
  )
}
