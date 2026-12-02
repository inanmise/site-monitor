import { useEffect, useRef, useState } from 'react'
import { Mail, Users } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { isEndpointUnsupported } from '../page/resourcescan/resourceScanReportModel.js'
import { KNOWN_PROBLEMS, personText, recipientsFor } from './weeklyRecipients.js'
import { acquireRequest, releaseRequest } from './weeklyJoin.js'

/**
 * Alıcı önizlemesi (2026-11-26, P12): "Onaya gönder", "Onayla", "Tekrar gönder" ve "İade et" pencerelerinde postanın
 * kime gideceği adlarıyla. Açılınca bir kez okur (`GET /{id}/recipients`, hiçbir şey yazmaz).
 * Durumlar (`data-state`): loading · ok · unreadable (okunamadı + yeniden dene — asla "alıcı yok") · unsupported (eski
 * sürüm). Kişi adları ve adresler KESİLMEZ, sarar. Test kancası: `data-slot="wr-recipients"`.
 */
export default function WeeklyRecipients({ reportId, kind }) {
  const t = useT()
  const [state, setState] = useState({ phase: 'loading' })
  const [nonce, setNonce] = useState(0)
  const reqRef = useRef(null)

  useEffect(() => {
    let alive = true
    setState({ phase: 'loading' })
    // StrictMode'un hemen ikinci koşusu aynı isteği paylaşır (geliştirmede iki çağrı olmaz); kapanınca istek iptal
    const entry = acquireRequest(reqRef, `${reportId}|${nonce}`, (signal) => api.weeklyReports.recipients(reportId, { signal }))
    ;(async () => {
      const res = await entry.promise
      if (!alive) return
      if (res?.success) {
        const view = recipientsFor(res.data, kind)
        setState(view.unreadable ? { phase: 'unreadable', problems: view.problems } : { phase: 'ok', view })
      } else if (isEndpointUnsupported(res)) {
        setState({ phase: 'unsupported' })
      } else {
        setState({ phase: 'unreadable', error: res })
      }
    })()
    return () => { alive = false; releaseRequest(reqRef, entry) }
  }, [reportId, kind, nonce])

  const wrap = (children) => (
    <div data-slot="wr-recipients" data-kind={kind} data-state={state.phase}
      className="flex min-w-0 flex-col gap-2 rounded-lg border bg-muted/30 p-3 text-sm">
      <p className="flex items-center gap-1.5 text-xs font-semibold text-muted-foreground">
        <Users aria-hidden="true" className="size-3.5 shrink-0" /> {t('wr.rcp.title')}
      </p>
      {children}
    </div>
  )

  if (state.phase === 'loading') {
    return wrap(<p role="status" className="flex items-center gap-1.5 text-muted-foreground"><Spinner decorative className="size-3.5" /> {t('wr.rcp.loading')}</p>)
  }
  if (state.phase === 'unsupported') {
    return wrap(<p className="text-muted-foreground">{t('wr.rcp.unsupported')}</p>)
  }
  const problemList = (codes) => codes?.length > 0 && (
    <ul data-slot="wr-recipients-problems" className="m-0 flex list-none flex-col gap-1 p-0">
      {codes.map((code) => (
        // Tanınmayan kod (yeni sunucu sürümü) ham gösterilmez (L5): genel metin, kod yalnız ipucunda (`title`)
        <li key={code} data-code={code} title={KNOWN_PROBLEMS.includes(code) ? undefined : String(code)}
          className="text-xs text-amber-700 dark:text-amber-400 [overflow-wrap:anywhere]">
          {KNOWN_PROBLEMS.includes(code) ? t(`wr.rcp.problem.${code}`) : t('wr.rcp.problemOther')}
        </li>
      ))}
    </ul>
  )
  if (state.phase === 'unreadable') {
    return wrap(<>
      <AlertBanner tone="warning" className="mb-0" details={state.error}
        actions={<Button type="button" variant="secondary" size="sm" className="pointer-coarse:h-10" onClick={() => setNonce((n) => n + 1)}>{t('wr.rcp.retry')}</Button>}>
        {t('wr.rcp.unreadable')}
      </AlertBanner>
      {problemList(state.problems)}
    </>)
  }
  const { to, cc, problems, passiveHidden } = state.view
  const list = (people, label, slot) => (
    <div data-slot={slot} className="flex min-w-0 flex-col gap-0.5">
      <span className="text-xs font-semibold">{label}</span>
      <ul className="m-0 flex list-none flex-col gap-0.5 p-0">
        {people.map((p) => (
          <li key={p.email || p.name} className="flex min-w-0 items-start gap-1.5 [overflow-wrap:anywhere]">
            <Mail aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 text-muted-foreground" />
            <span className="min-w-0">{personText(p)}</span>
          </li>
        ))}
      </ul>
    </div>
  )
  return wrap(
    <>
      {to.length
        ? list(to, t('wr.rcp.to'), 'wr-recipients-to')
        : <p data-slot="wr-recipients-none" className="font-medium text-amber-700 dark:text-amber-400">{t(`wr.rcp.none.${kind}`)}</p>}
      {cc.length > 0 && list(cc, t('wr.rcp.cc'), 'wr-recipients-cc')}
      {passiveHidden > 0 && (
        <p data-slot="wr-recipients-passive" className="text-xs text-muted-foreground">{t('wr.rcp.passiveHidden', passiveHidden)}</p>
      )}
      {problemList(problems)}
    </>,
  )
}
