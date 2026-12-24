import { useEffect, useId, useMemo, useRef, useState } from 'react'
import { FlaskConical, Info, Play } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { PQC_LEVELS, PQC_TONE } from './pqcModel.js'
import { num } from './pqcPageModel.js'
import { SIM_MAX_DOMAINS, SIM_TARGETS, simulateParams, simulateRows } from './pqcPlanModel.js'

const fmt = (v, lang) => { const n = num(v); return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR') }
const KINDS = ['ca', 'team', 'domains']
const TEAMLESS = 'none'
const teamValue = (r) => (r.team_id == null ? TEAMLESS : String(r.team_id))

/**
 * Paket H (2026-12-24): sayfa verisi yenilenince (Yenile, kapsam değişimi) seçili CA / takım / kayıtlar yeni listede
 * yoksa düşürülür — eski bir seçim, görünmeyen bir kapsamla simülasyon isteği gönderemez. Saf; değişmeyen alan aynı
 * değeri döner ({@code changed} yalnız bir şey düştüğünde true).
 */
export function reconcileSimulation({ ca, team, picked }, { cas, teams, rows }) {
  const caNames = new Set(cas.map((c) => c.name))
  const nextCa = caNames.has(ca) ? ca : (cas[0]?.name || '')
  const teamVals = teams.map(teamValue)
  const nextTeam = teamVals.includes(team) ? team : (teamVals[0] || '')
  const doms = new Set(rows.map((r) => r.domain))
  let dropped = 0
  const nextPicked = new Set()
  for (const d of picked) { if (doms.has(d)) nextPicked.add(d); else dropped++ }
  return {
    ca: nextCa,
    team: nextTeam,
    picked: dropped > 0 ? nextPicked : picked,
    changed: nextCa !== ca || nextTeam !== team || dropped > 0,
  }
}

/**
 * "Ne olursa" simülasyonu (2026-12-12, kuantum geçişi paket F2). SALT OKUMA: sunucu (`/api/pqc/simulate`) sayfanın aynı
 * listesinde seçilen kayıtları "P-256 olmayan bir zincirle yeniden düzenlenmiş" (isteğe bağlı + TLS 1.3 + PQ anahtar
 * değişimi) sayıp hazırlık kuralını yeniden çalıştırır; hiçbir şey yazmaz. Kapsam: etkilenen CA, takım ya da eylem
 * listesinden seçili kayıtlar (≤ 50). Sonuç önce → sonra seviye sayıları, hazırlık puanı ve kalan gün bağlamı; okunamayan
 * yanıt "hesaplanamadı" der, asla "değişiklik yok".
 *
 * <p>Test kancaları: `pqp-sim` (+ `data-state`), `pqp-sim-kind`, `pqp-sim-ca`, `pqp-sim-team`, `pqp-sim-domain`,
 * `pqp-sim-target` (+ `data-value`), `pqp-sim-run`, `pqp-sim-note`, `pqp-sim-result`, `pqp-sim-row` (+ `data-level`),
 * `pqp-sim-score`, `pqp-sim-error`.
 */
export default function PqcSimulateCard({ data, scope, lang }) {
  const t = useT()
  const id = useId()
  const cas = useMemo(() => (Array.isArray(data?.by_ca) ? data.by_ca : []), [data])
  const teams = useMemo(() => (Array.isArray(data?.by_team) ? data.by_team : []), [data])
  const rows = useMemo(() => (Array.isArray(data?.top) ? data.top : []), [data])
  const [kind, setKind] = useState(() => (cas.length > 0 ? 'ca' : 'team'))
  const [ca, setCa] = useState(() => cas[0]?.name || '')
  const [team, setTeam] = useState(() => (teams[0] ? teamValue(teams[0]) : ''))
  const [picked, setPicked] = useState(() => new Set())
  const [seenData, setSeenData] = useState(data)
  const [target, setTarget] = useState('chain')
  const [state, setState] = useState('idle')   // idle | running | ok | failed | unsupported | invalid
  const [result, setResult] = useState(null)
  const [error, setError] = useState(null)
  const [selGen, setSelGen] = useState(0)
  const seq = useRef(0)
  const ctl = useRef(null)

  // Veri yenilenince seçimler render sırasında uzlaştırılır (efekt değil — hızlı bir tıklamayı geri almaz). Seçim
  // değiştiyse gösterilen sonuç artık başka bir seçime aittir: temizlenir (etiketsiz eski sonuç kalmaz), süren istek düşer.
  if (seenData !== data) {
    setSeenData(data)
    const next = reconcileSimulation({ ca, team, picked }, { cas, teams, rows })
    if (next.changed) {
      if (next.ca !== ca) setCa(next.ca)
      if (next.team !== team) setTeam(next.team)
      if (next.picked !== picked) setPicked(next.picked)
      setResult(null); setState('idle'); setError(null)
      setSelGen((g) => g + 1)
    }
  }

  useEffect(() => () => { seq.current++; ctl.current?.abort() }, [])
  // Uzlaştırma seçimi değiştirdiyse süren simülasyon isteği eski seçime aittir: yanıtı yok sayılır
  useEffect(() => { if (selGen > 0) { seq.current++; ctl.current?.abort() } }, [selGen])
  // Kapsam (mine / all) değişince eski sonuç başka listeye aittir
  useEffect(() => { seq.current++; ctl.current?.abort(); setResult(null); setState('idle'); setError(null) }, [scope])

  const kindOptions = KINDS.map((k) => ({ value: k, label: t(`pqp.sim.kind.${k}`) }))
  const targetOptions = SIM_TARGETS.map((v) => ({ value: v, label: t(`pqp.sim.target.${v}`) }))
  // Seçim (tür, CA, takım, kayıt, hedef) değişince gösterilen sonuç ve süren istek artık ekrandaki seçime ait değildir:
  // sonuç temizlenir, süren isteğin yanıtı yok sayılır (geç dönen eski seçimin sonucu yeni seçimin altında görünmez).
  const invalidate = () => { seq.current++; ctl.current?.abort(); setResult(null); setState('idle'); setError(null) }
  const toggle = (d, on) => {
    invalidate()
    setPicked((s) => {
      const n = new Set(s)
      if (on) { if (n.size < SIM_MAX_DOMAINS) n.add(d) } else n.delete(d)
      return n
    })
  }

  const run = async () => {
    const p = simulateParams({ kind, ca, team, domains: [...picked], target })
    if (p.error) { setState('invalid'); setError(t(`pqp.sim.err.${p.error}`)); return }
    const my = ++seq.current
    ctl.current?.abort()
    const c = new AbortController()
    ctl.current = c
    setState('running'); setError(null)
    let res
    try { res = await api.pqc.simulate({ scope, ...p }, { signal: c.signal }) } catch { res = { success: false, status: 0 } }
    if (my !== seq.current) return
    if (res?.success && res.data && res.data.simulation === true) { setResult(res.data); setState('ok'); return }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    setResult(null)
    if (status === 404 || status === 405) { setState('unsupported'); return }
    setState(status === 400 ? 'invalid' : 'failed')
    setError(res?.error || res?.errorInfo?.message || t('pqp.sim.failed'))
  }

  const changeKind = (k) => { invalidate(); setKind(k) }
  const changeCa = (v) => { invalidate(); setCa(v) }
  const changeTeam = (v) => { invalidate(); setTeam(v) }
  const changeTarget = (v) => { invalidate(); setTarget(v) }

  return (
    <Card data-slot="pqp-sim" data-state={state} className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><FlaskConical className="size-4" aria-hidden="true" />{t('pqp.sim.title')}</CardTitle>
        <CardDescription>{t('pqp.sim.desc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-4">
        <p data-slot="pqp-sim-note" role="note"
          className="m-0 flex min-w-0 items-start gap-2 rounded-md border border-border bg-muted/50 px-3 py-2 text-xs">
          <Info aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
          <span className="[overflow-wrap:anywhere]">{t('pqp.sim.note')}</span>
        </p>

        <div className="flex min-w-0 flex-col gap-2">
          <span id={`${id}-kind`} className="text-sm font-medium">{t('pqp.sim.scopeLabel')}</span>
          <div data-slot="pqp-sim-kind" className="flex min-w-0">
            <SegmentedControl value={kind} onChange={changeKind} ariaLabel={t('pqp.sim.scopeLabel')}
              className="max-w-full flex-wrap" options={kindOptions} />
          </div>
          {kind === 'ca' && (cas.length === 0 ? (
            <p data-slot="pqp-sim-ca-none" className="m-0 text-sm text-muted-foreground">{t('pqp.sim.caNone')}</p>
          ) : (
            <NativeSelect data-slot="pqp-sim-ca" value={ca} onChange={(e) => changeCa(e.target.value)} aria-label={t('pqp.sim.caLabel')}
              className="h-10 w-full min-w-0 max-w-full">
              {cas.map((c) => <NativeSelectOption key={c.name} value={c.name}>{`${c.name} (${fmt(c.count, lang)})`}</NativeSelectOption>)}
            </NativeSelect>
          ))}
          {kind === 'team' && (teams.length === 0 ? (
            <p className="m-0 text-sm text-muted-foreground">{t('pqp.teamsNone')}</p>
          ) : (
            <NativeSelect data-slot="pqp-sim-team" value={team} onChange={(e) => changeTeam(e.target.value)} aria-label={t('pqp.sim.teamLabel')}
              className="h-10 w-full min-w-0 max-w-full">
              {teams.map((r) => {
                const v = teamValue(r)
                const name = r.team_id == null ? t('pqp.teamNone') : (r.team_name || t('pqp.teamUnnamed'))
                return <NativeSelectOption key={v} value={v}>{`${name} (${fmt(r.total, lang)})`}</NativeSelectOption>
              })}
            </NativeSelect>
          ))}
          {kind === 'domains' && (rows.length === 0 ? (
            <p className="m-0 text-sm text-muted-foreground">{t('pqp.sim.domainsNone')}</p>
          ) : (
            <div className="flex min-w-0 flex-col gap-1.5">
              <span className="text-xs text-muted-foreground">{t('pqp.sim.domainsHint', picked.size, SIM_MAX_DOMAINS)}</span>
              <ul className="m-0 flex max-h-64 list-none flex-col gap-0.5 overflow-y-auto rounded-md border p-1" aria-label={t('pqp.sim.domainsLabel')}>
                {rows.map((r) => {
                  const cid = `${id}-d-${r.domain}`
                  const on = picked.has(r.domain)
                  return (
                    <li key={`${r.domain}:${r.port ?? ''}`} className="flex min-w-0 items-center gap-2 rounded px-2 py-1.5 pointer-coarse:min-h-10">
                      <Checkbox id={cid} data-slot="pqp-sim-domain" checked={on}
                        disabled={!on && picked.size >= SIM_MAX_DOMAINS}
                        onCheckedChange={(v) => toggle(r.domain, v === true)} />
                      <Label htmlFor={cid} className="flex min-w-0 flex-1 cursor-pointer flex-wrap items-center gap-x-2 gap-y-0.5 text-sm font-normal">
                        <span className="min-w-0 font-mono text-xs [overflow-wrap:anywhere]">{r.domain}</span>
                        <Badge variant="outline" className={cn('h-auto rounded-md whitespace-normal text-[11px]', PQC_TONE[r.level])}>
                          {t(`pqc.short.${r.level}`)}
                        </Badge>
                      </Label>
                    </li>
                  )
                })}
              </ul>
            </div>
          ))}
        </div>

        <div className="flex min-w-0 flex-col gap-2">
          <p className="m-0 text-sm font-medium">{t('pqp.sim.targetLabel')}</p>
          <div className="flex min-w-0">
            <SegmentedControl value={target} onChange={changeTarget} ariaLabel={t('pqp.sim.targetLabel')}
              className="max-w-full flex-wrap" options={targetOptions} />
          </div>
          <p data-slot="pqp-sim-target" data-value={target}
            className="m-0 text-xs leading-snug text-muted-foreground [overflow-wrap:anywhere]">{t(`pqp.sim.target.${target}.hint`)}</p>
        </div>

        <div>
          <Button type="button" data-slot="pqp-sim-run" onClick={run} disabled={state === 'running'}
            aria-busy={state === 'running' || undefined} className="h-auto min-h-9 whitespace-normal pointer-coarse:min-h-10">
            <Play aria-hidden="true" />{t('pqp.sim.run')}
          </Button>
        </div>

        {state === 'running' && <Skeleton className="h-32 w-full" />}
        {(state === 'failed' || state === 'invalid') && error && (
          <p data-slot="pqp-sim-error" role="alert" className="m-0 text-sm text-destructive [overflow-wrap:anywhere]">{error}</p>
        )}
        {state === 'unsupported' && (
          <p data-slot="pqp-sim-error" className="m-0 text-sm text-muted-foreground">{t('pqp.sim.unsupported')}</p>
        )}
        {state === 'ok' && result && <SimResult result={result} lang={lang} t={t} />}
      </CardContent>
    </Card>
  )
}

function SimResult({ result, lang, t }) {
  const rows = simulateRows(result, PQC_LEVELS)
  const matched = num(result.matched) || 0
  const sb = result.score_before; const sa = result.score_after
  const days = num(result.days_left)
  const exp = result.critical_expiry || {}
  return (
    <div data-slot="pqp-sim-result" role="status" className="flex min-w-0 flex-col gap-3 rounded-lg border p-3">
      <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]">
        {matched === 0 ? t('pqp.sim.noMatch') : t('pqp.sim.summary', fmt(matched, lang), fmt(result.changed, lang))}
      </p>
      {matched > 0 && (
        <>
          <ul className="m-0 grid list-none grid-cols-2 gap-2 p-0 @2xl/pqp:grid-cols-3 @5xl/pqp:grid-cols-6">
            {rows.map((r) => (
              <li key={r.level} data-slot="pqp-sim-row" data-level={r.level} data-before={r.before} data-after={r.after}
                className={cn('flex min-w-0 flex-col gap-0.5 rounded-md border p-2', r.after > 0 ? PQC_TONE[r.level] : 'text-muted-foreground')}>
                <span className="text-xs font-medium [overflow-wrap:anywhere]">{t(`pqc.short.${r.level}`)}</span>
                <span className="text-sm tabular-nums">
                  {fmt(r.before, lang)} <span aria-hidden="true">→</span><span className="sr-only">{t('pqp.sim.to')}</span> <strong>{fmt(r.after, lang)}</strong>
                </span>
              </li>
            ))}
          </ul>
          <dl className="m-0 grid min-w-0 gap-x-4 gap-y-1 text-xs @2xl/pqp:grid-cols-2">
            <div data-slot="pqp-sim-score" className="flex min-w-0 flex-wrap gap-1">
              <dt className="text-muted-foreground">{t('pqp.sim.score')}:</dt>
              <dd className="m-0 tabular-nums">{sb?.score == null ? '—' : sb.score} → {sa?.score == null ? '—' : sa.score}</dd>
            </div>
            {num(result.unsimulated) > 0 && (
              <div data-slot="pqp-sim-unsim" className="flex min-w-0 flex-wrap gap-1">
                <dt className="text-muted-foreground">{t('pqp.sim.unsimulated')}:</dt>
                <dd className="m-0 tabular-nums">{fmt(result.unsimulated, lang)}</dd>
              </div>
            )}
            {num(rows.find((r) => r.level === 'CRITICAL')?.before) > 0 && (
              <div data-slot="pqp-sim-expiry" className="flex min-w-0 flex-wrap gap-1 @2xl/pqp:col-span-2">
                <dt className="text-muted-foreground">{t('pqp.sim.expiryLabel')}:</dt>
                <dd className="m-0 [overflow-wrap:anywhere]">
                  {t('pqp.sim.expiry', fmt(exp.before_deadline, lang), fmt(exp.after_deadline, lang), fmt(exp.unknown, lang))}
                </dd>
              </div>
            )}
          </dl>
          {days != null && (
            <p data-slot="pqp-sim-days" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
              {days > 0 ? t('pqp.sim.daysLeft', fmt(days, lang)) : t('pqp.sim.daysPassed')}
            </p>
          )}
        </>
      )}
    </div>
  )
}
