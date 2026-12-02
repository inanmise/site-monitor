/**
 * Sorun kartının "Sorumlu" satırı (Kişiye bildir Z4, 2026-12-02). Sorumlu takımın etkin bir üyesidir; atanan kişiye push +
 * e-posta gider ("Bana iletilenler"de görünür). Yazma yetkisi olan "Sorumlu ata" ile seçer (üye listesi ilk açılışta
 * okunur), "Kendime ata" ve "Sorumluyu kaldır" tek tıktır. Silinmiş kişi adıyla kalır ("silinmiş hesap"), pasif kişi
 * "pasif" rozeti taşır. Sürüm denetimlidir: başkası arada değiştirdiyse güncel hâl gösterilir ve söylenir.
 *
 * Props: `{ teamId, problem, canWork, onChange(problem) }`.
 */
import { useEffect, useId, useRef, useState } from 'react'
import { UserCheck, UserMinus, UserPlus } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Spinner } from '@/components/shadcn/spinner'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { userRefValue } from '../../../utils/userRef.js'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import SearchableSelect from '../../ui/SearchableSelect.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { codeOf, thrownResult } from '../routineModel.js'
import { PersonName, serverText } from '../routineUi.jsx'
import { assigneeOf, conflictProblem, isOldServer } from './shareModel.js'

const ACTION = 'pointer-coarse:min-h-10'
/** Sunucu bu değeri oturumdaki kişi olarak çözer ("Kendime ata" — üye listesini okumadan). */
export const ME = '@me'

export default function ProblemAssignee({ teamId, problem, canWork = false, onChange = () => {} }) {
  const t = useT()
  const uid = useId()
  const toast = useToast()
  const [picking, setPicking] = useState(false)
  const [people, setPeople] = useState({ state: 'idle', items: [], res: null })
  const [choice, setChoice] = useState('')
  const [busy, setBusy] = useState(null)   // 'assign' | 'me' | 'clear'
  const alive = useRef(true)
  const problemRef = useRef(problem)
  problemRef.current = problem

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])

  // "assignee" alanı yoksa (eski sunucu) satır hiç çizilmez
  const has = problem && Object.prototype.hasOwnProperty.call(problem, 'assignee')
  const a = assigneeOf(problem)
  const resolved = problem?.status === 'RESOLVED'

  async function loadPeople() {
    setPeople({ state: 'loading', items: [], res: null })
    let res
    try { res = await api.oncallRoutines.shareOptions(teamId) } catch (e) { res = thrownResult(e) }
    if (!alive.current || res === null) return
    if (res?.success && Array.isArray(res.data?.people)) setPeople({ state: 'ok', items: res.data.people, res: null })
    else setPeople({ state: isOldServer(res) ? 'old' : 'failed', items: [], res })
  }

  function startPick() {
    setChoice(a?.userId != null ? String(a.userId) : '')
    setPicking(true)
    if (people.state !== 'ok' && people.state !== 'loading') loadPeople()
  }

  async function save(userId, kind) {
    if (busy) return
    const cur = problemRef.current
    setBusy(kind)
    let res
    try {
      res = await api.oncallRoutines.setProblemAssignee(cur.id, {
        version: cur.version, user_id: userId == null ? null : userId === ME ? ME : userRefValue(userId),
      })
    } catch (e) { res = thrownResult(e) }
    if (!alive.current) return
    setBusy(null)
    if (res === null) return
    if (res?.success && res.data?.problem?.id != null) {
      onChange(res.data.problem)
      setPicking(false)
      return
    }
    const code = codeOf(res)
    if (code === 'CONCURRENT_MODIFICATION') {
      const fresh = conflictProblem(cur, res)
      if (fresh) {
        // Sunucu güncel sorumluyu + sürümü döndü: kart yeniden okumadan güncellenir, kimin atandığı söylenir (seçim kutusu
        // açık kalır; yeni sürümle yeniden kaydedilebilir)
        onChange(fresh)
        const who = assigneeOf(fresh)
        toast.info(who ? t('or.assign.changedTo', who.name || t('or.assign.unnamed')) : t('or.assign.clearedMeanwhile'))
        return
      }
      // Eski sunucu (yalnız `current_version`): üst bileşen sorunu sessizce yeniden okur
      onChange(res.current?.id != null ? res.current : { ...cur })
      toast.info(t('or.assign.changedMeanwhile'))
      return
    }
    if (isUnsureResult(res)) { toast.error(t('or.assign.unsure'), { details: res }); return }
    toast.error(serverText(res, t, 'or.assign.failed'), { details: res })
  }

  if (!has) return null
  const options = people.items.filter((p) => p?.user_id != null)
    .map((p) => ({ value: String(p.user_id), label: p.is_me ? `${p.name} (${t('or.me')})` : (p.name || p.username) }))

  return (
    <div className="flex min-w-0 flex-col gap-1.5" data-slot="or-problem-assignee" data-assigned={a ? 'true' : 'false'}>
      <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 text-sm">
        <span className="text-xs font-medium text-muted-foreground">{t('or.assign.label')}</span>
        {a ? (
          <span className="inline-flex min-w-0 flex-wrap items-center gap-1.5" data-slot="or-problem-assignee-name">
            <PersonName name={a.name} isMe={a.isMe} />
            {a.deleted && <Badge variant="outline" className="rounded-md text-[11px]">{t('or.assign.deleted')}</Badge>}
            {!a.deleted && !a.active && <Badge variant="outline" className="rounded-md text-[11px]">{t('or.assign.passive')}</Badge>}
          </span>
        ) : (
          <span className="text-xs text-muted-foreground" data-slot="or-problem-assignee-none">{t('or.assign.none')}</span>
        )}
      </div>
      {canWork && !resolved && !picking && (
        <div className="flex min-w-0 flex-wrap items-center gap-2" data-slot="or-problem-assignee-actions">
          <Button type="button" size="sm" variant="ghost" className={ACTION} disabled={busy != null}
            data-slot="or-problem-assign" onClick={startPick}>
            <UserPlus aria-hidden="true" />{a ? t('or.assign.change') : t('or.assign.pick')}
          </Button>
          {!a?.isMe && (
            <Button type="button" size="sm" variant="ghost" className={ACTION} disabled={busy != null}
              data-slot="or-problem-assign-me" onClick={() => save(ME, 'me')}>
              {busy === 'me' ? <Spinner /> : <UserCheck aria-hidden="true" />}{t('or.assign.me')}
            </Button>
          )}
          {a && (
            <Button type="button" size="sm" variant="ghost" className={ACTION} disabled={busy != null}
              data-slot="or-problem-assign-clear" onClick={() => save(null, 'clear')}>
              {busy === 'clear' ? <Spinner /> : <UserMinus aria-hidden="true" />}{t('or.assign.clear')}
            </Button>
          )}
        </div>
      )}
      {picking && (
        <div className="flex min-w-0 flex-col gap-2 rounded-md border bg-muted/30 p-2.5" data-slot="or-problem-assign-form">
          <span id={`${uid}-lbl`} className="text-xs font-medium text-muted-foreground">{t('or.assign.pickLabel')}</span>
          {people.state === 'loading' && <p className="m-0 flex items-center gap-2 text-xs text-muted-foreground"><Spinner />{t('or.assign.loading')}</p>}
          {people.state === 'failed' && (
            <p className="m-0 text-xs text-destructive" role="alert">{serverText(people.res, t, 'or.assign.peopleFailed')}</p>
          )}
          {people.state === 'old' && <p className="m-0 text-xs text-muted-foreground">{t('or.share.unsupported')}</p>}
          {people.state === 'ok' && (
            <SearchableSelect value={choice} onChange={setChoice} options={options} wrapLabels ariaLabelledBy={`${uid}-lbl`}
              placeholder={t('or.assign.placeholder')} />
          )}
          <div className="flex flex-wrap justify-end gap-2">
            <Button type="button" size="sm" variant="ghost" className={ACTION} disabled={busy === 'assign'} onClick={() => setPicking(false)}>
              {t('or.cancel')}
            </Button>
            {people.state === 'failed' && (
              <Button type="button" size="sm" variant="outline" className={ACTION} onClick={loadPeople}>{t('or.retry')}</Button>
            )}
            <Button type="button" size="sm" className={ACTION} data-slot="or-problem-assign-save"
              disabled={busy === 'assign' || !choice || (a?.userId != null && String(a.userId) === choice)}
              onClick={() => save(choice, 'assign')}>
              {busy === 'assign' && <Spinner />}{t('or.assign.save')}
            </Button>
          </div>
        </div>
      )}
    </div>
  )
}
