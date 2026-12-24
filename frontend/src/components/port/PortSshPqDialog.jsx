import { useEffect, useRef, useState } from 'react'
import { Atom, Play, RefreshCw } from 'lucide-react'
import { api, formatDateSec } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { PHONE_FULLSCREEN } from '../ui/modalClasses.js'
import { Spinner } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { VerdictBadge } from '../pqc/bulk/PqcProtocolParts.jsx'
import { failureKey, failureOf, normalizeVerdict, sshPqOutcome } from '../pqc/bulk/pqcProtocolModel.js'

function list(l) {
  return Array.isArray(l) ? l.filter((x) => typeof x === 'string' && x) : []
}

function Row({ label, slot, children }) {
  return (
    <div className="grid gap-0.5 sm:grid-cols-[12rem_1fr] sm:gap-3" data-slot={slot}>
      <dt className="text-xs text-muted-foreground sm:text-sm">{label}</dt>
      <dd className="m-0 min-w-0 text-sm [overflow-wrap:anywhere]">{children}</dd>
    </div>
  )
}

/**
 * Kuantum geçişi paket K-B (2026-12-24) — port 22 izlemesinin detayında İSTENİNCE çalışan SSH PQ anahtar değişimi
 * denetimi. Kimlik doğrulama YOK: sunucunun tanıtım satırı ve ilk anahtar değişimi önerisi okunur, bağlantı kimlik
 * doğrulamadan önce kapanır (hedef bunu bir günlük satırı olarak yazar). Sonuç saklanmaz, alarm / geçmiş satırı üretmez,
 * PQC sertifika seviyesini değiştirmez. Kendiliğinden koşmaz — kullanıcı "Denetimi başlat"a basar.
 */
export default function PortSshPqDialog({ monitor, onClose }) {
  const t = useT()
  const [st, setSt] = useState({ phase: 'idle' })   // idle | running | ok | problem
  const seq = useRef(0)
  const ctl = useRef(null)

  useEffect(() => () => { seq.current += 1; ctl.current?.abort() }, [])

  const run = async () => {
    if (st.phase === 'running') return
    const my = ++seq.current
    ctl.current?.abort()
    const c = new AbortController()
    ctl.current = c
    setSt({ phase: 'running' })
    let res
    try { res = await api.monitoring.portSshPq(monitor.id, { signal: c.signal }) } catch { res = null }
    if (my !== seq.current) return
    const outcome = sshPqOutcome(res)
    if (outcome === 'ok') { setSt({ phase: 'ok', data: res.data || {} }); return }
    const retry = res?.retry_after_seconds ?? res?.errorInfo?.retryAfter ?? null
    setSt({ phase: 'problem', outcome, retry, message: res?.error || res?.message || null })
  }

  const name = monitor?.name || `${monitor?.host}:${monitor?.port}`
  return (
    <ModalShell open onClose={onClose} icon={Atom} size="lg" scrollBody closeLabel={t('sshpq.close')} className={PHONE_FULLSCREEN}
      title={<span data-slot="sshpq-title" className="min-w-0 [overflow-wrap:anywhere]">{t('sshpq.title')}</span>}>
      <div className="flex min-w-0 flex-col gap-4" data-slot="sshpq-dialog" data-phase={st.phase}>
        <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]" data-slot="sshpq-target">{name}</p>
        <div data-slot="sshpq-intro">
          <AlertBanner tone="info" title={t('sshpq.introTitle')}>
            <ul className="m-0 flex list-disc flex-col gap-1 ps-5 text-sm">
              <li>{t('sshpq.introNoAuth')}</li>
              <li>{t('sshpq.introLog')}</li>
              <li>{t('sshpq.introNothingStored')}</li>
              <li>{t('sshpq.introProxy')}</li>
            </ul>
          </AlertBanner>
        </div>
        <div className="flex flex-wrap items-center gap-3">
          <Button type="button" data-slot="sshpq-run" onClick={run} disabled={st.phase === 'running'}
            aria-busy={st.phase === 'running' || undefined}>
            {st.phase === 'idle' ? <Play aria-hidden="true" /> : <RefreshCw aria-hidden="true" />}
            {st.phase === 'idle' ? t('sshpq.run') : t('sshpq.again')}
          </Button>
          {st.phase === 'running' && (
            <span role="status" className="inline-flex items-center gap-2 text-sm text-muted-foreground" data-slot="sshpq-running">
              <Spinner size={14} decorative />{t('sshpq.running')}
            </span>
          )}
        </div>
        {st.phase === 'problem' && <Problem st={st} t={t} />}
        {st.phase === 'ok' && <Result data={st.data} t={t} />}
      </div>
    </ModalShell>
  )
}

function Problem({ st, t }) {
  const known = ['limited', 'busy', 'unavailable', 'gone', 'unsupported', 'notSsh', 'denied', 'unsure']
  const key = known.includes(st.outcome) ? `sshpq.${st.outcome}` : null
  const text = st.outcome === 'limited' && st.retry != null ? t('sshpq.limitedIn', st.retry)
    : key ? t(key) : (st.message || t('sshpq.problemGeneric'))
  const tone = st.outcome === 'unsupported' || st.outcome === 'unsure' || st.outcome === 'busy' || st.outcome === 'limited' ? 'warning' : 'danger'
  return (
    <div data-slot="sshpq-problem" data-outcome={st.outcome}>
      <AlertBanner tone={tone}>{text}</AlertBanner>
    </div>
  )
}

function Result({ data, t }) {
  const r = { ...data, kind: 'ssh' }
  const verdict = normalizeVerdict(data.ssh_verdict)
  const f = failureOf(r)
  const pq = list(data.pq_kex)
  const kex = list(data.kex)
  const keys = list(data.host_keys)
  const weak = list(data.weak)
  const measured = data.status === 'ok' && !f
  return (
    <section aria-labelledby="sshpq-result-title" className="flex min-w-0 flex-col gap-3 rounded-lg border bg-card p-3"
      data-slot="sshpq-result" data-verdict={verdict} data-status={data.status}>
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <h3 id="sshpq-result-title" className="m-0 text-base font-semibold">{t('sshpq.resultTitle')}</h3>
        <VerdictBadge verdict={verdict} t={t} />
      </div>
      <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="sshpq-verdict-text">
        {t(`sshpq.verdict.${verdict}`)}
      </p>
      {f && (
        <p className="m-0 text-sm [overflow-wrap:anywhere]" data-slot="sshpq-failure" data-failure={f}>{t(failureKey(f))}</p>
      )}
      <dl className="m-0 flex flex-col gap-2">
        {measured && (
          <Row label={t('sshpq.f.pqKex')} slot="sshpq-pq">
            {pq.length ? pq.join(', ') : <span className="text-warning">{t('pqp.proto.noPq')}</span>}
          </Row>
        )}
        {data.software && <Row label={t('sshpq.f.software')} slot="sshpq-software">{data.software}</Row>}
        {data.proto_version && <Row label={t('sshpq.f.protoVersion')} slot="sshpq-proto">{data.proto_version}</Row>}
        {kex.length > 0 && <Row label={t('sshpq.f.kex')} slot="sshpq-kex">{kex.join(', ')}</Row>}
        {keys.length > 0 && <Row label={t('sshpq.f.hostKeys')} slot="sshpq-hostkeys">{keys.join(', ')}</Row>}
        {measured && (
          <Row label={t('sshpq.f.weak')} slot="sshpq-weak">
            {weak.length ? weak.join(', ') : <span className="text-muted-foreground">{t('sshpq.noWeak')}</span>}
          </Row>
        )}
        {Number.isFinite(data.elapsed_ms) && <Row label={t('sshpq.f.elapsed')} slot="sshpq-elapsed">{t('sshpq.ms', data.elapsed_ms)}</Row>}
        {data.checked_at && <Row label={t('sshpq.f.checkedAt')} slot="sshpq-checked">{formatDateSec(data.checked_at)}</Row>}
      </dl>
      {measured && weak.length > 0 && (
        <p className="m-0 text-xs text-muted-foreground" data-slot="sshpq-weak-note">{t('sshpq.weakNote')}</p>
      )}
    </section>
  )
}
