/**
 * Nöbet rutinini KALICI silme onayı (2026-12-12) — shadcn AlertDialog.
 *
 * Yalnız önce silinmiş (yumuşak) rutinde ve silme yetkisi olan kişiye (takım yöneticisi / genel yönetici — sunucunun
 * `can_restore`'u) sunulur: silinmiş rutin bandında ve Ayarlar → Platform → "Silinen rutinler" listesinde. Pencere neyin
 * kaldırılacağını listeler, geri alınamayacağını söyler ve takımın adını yazdırır; "Kalıcı olarak sil" yalnız yazılan ad
 * takımın adıyla eşleşince açılır (`routinePurgeModel.purgeNameMatches` = sunucu kuralı). Sunucu adı yine denetler
 * (400 alan `confirm_name` → metin alanın altında).
 *
 * Sonucu belirsiz istek (zaman aşımı / ağ / ağ geçidi) asla "silindi" denmez ve körlemesine yeniden denenmez: pencere
 * kapanır, "sonuç bilinmiyor, kontrol edin" denir, çağıran durumu yeniden okur (`onUnsure`).
 */
import { useCallback, useId, useRef, useState } from 'react'
import { Trash2 } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import {
  AlertDialog, AlertDialogContent, AlertDialogDescription, AlertDialogFooter, AlertDialogHeader, AlertDialogTitle,
} from '@/components/shadcn/alert-dialog'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { codeOf, thrownResult } from './routineModel.js'
import { serverText } from './routineUi.jsx'
import { PURGE_ITEMS, purgeNameMatches } from './routinePurgeModel.js'

const TOUCH = 'pointer-coarse:h-10'

export default function PurgeRoutineDialog({ teamId, teamName, onClose = () => {}, onPurged = () => {}, onUnsure = () => {} }) {
  const t = useT()
  const toast = useToast()
  const inputId = useId()
  const errorId = useId()
  const [typed, setTyped] = useState('')
  const [error, setError] = useState(null)
  const [busy, setBusy] = useState(false)
  const busyRef = useRef(false)
  const inputRef = useRef(null)
  const name = typeof teamName === 'string' ? teamName : ''
  const matches = purgeNameMatches(typed, name)

  const submit = useCallback(async () => {
    if (!matches || busyRef.current) return
    busyRef.current = true
    setBusy(true)
    setError(null)
    let res
    try {
      res = await api.oncallRoutines.purgeRoutine(teamId, typed)
    } catch (e) {
      res = thrownResult(e)
    } finally {
      busyRef.current = false
      setBusy(false)
    }
    if (res?.success) {
      toast.success(t('or.purge.done', name))
      onPurged(res.data || null)
      return
    }
    if (isUnsureResult(res)) {
      toast.info(t('or.purge.unsure'), 8000)
      onUnsure()
      return
    }
    const code = codeOf(res)
    if (code === 'VALIDATION_FAILED') {
      setError(serverText(res, t, 'or.purge.nameMismatch'))
      inputRef.current?.focus()
      return
    }
    if (code === 'ROUTINE_NOT_DELETED') {
      toast.info(t('or.purge.notDeleted'), 8000)
      onUnsure()
      return
    }
    if (code === 'ROUTINE_NOT_CONFIGURED') {
      toast.info(t('or.purge.alreadyGone'))
      onPurged(null)
      return
    }
    const status = Number(res?.status ?? res?.errorInfo?.status)
    if (status === 405 || (status === 404 && code !== 'TEAM_NOT_FOUND')) {
      toast.info(t('or.purge.unsupported'), 8000)
      onClose()
      return
    }
    toast.error(serverText(res, t, 'or.purge.failed'), { details: res })
  }, [matches, name, onPurged, onUnsure, t, teamId, toast, typed])

  return (
    <AlertDialog open onOpenChange={(open) => { if (!open && !busyRef.current) onClose() }}>
      <AlertDialogContent data-slot="or-purge-dialog" className="max-h-[calc(100dvh-2rem)] overflow-y-auto"
        overlayProps={{ onClick: () => { if (!busyRef.current) onClose() } }}>
        <AlertDialogHeader>
          <AlertDialogTitle>{t('or.purge.title')}</AlertDialogTitle>
          <AlertDialogDescription asChild>
            <div className="flex flex-col gap-2 text-sm text-muted-foreground">
              <p className="m-0 [overflow-wrap:anywhere]" data-slot="or-purge-body">{t('or.purge.body', name)}</p>
              <p className="m-0 font-medium text-destructive" data-slot="or-purge-irreversible">{t('or.purge.irreversible')}</p>
            </div>
          </AlertDialogDescription>
        </AlertDialogHeader>
        <ul className="m-0 flex list-disc flex-col gap-1 ps-5 text-sm text-muted-foreground" data-slot="or-purge-list">
          {PURGE_ITEMS.map((k) => <li key={k}>{t(`or.purge.item.${k}`)}</li>)}
        </ul>
        <p className="m-0 text-sm text-muted-foreground" data-slot="or-purge-keeps">{t('or.purge.keeps')}</p>
        <form className="flex min-w-0 flex-col gap-2" onSubmit={(e) => { e.preventDefault(); submit() }}>
          <Label htmlFor={inputId} className="block leading-snug [overflow-wrap:anywhere]">
            {t('or.purge.nameLabel')} <span className="font-semibold text-foreground" data-slot="or-purge-team">{name}</span>
          </Label>
          <Input id={inputId} ref={inputRef} value={typed} autoComplete="off" spellCheck={false} disabled={busy}
            data-slot="or-purge-name" aria-invalid={error ? 'true' : undefined}
            aria-describedby={error ? errorId : undefined}
            onChange={(e) => { setTyped(e.target.value); if (error) setError(null) }} />
          {error && (
            <p id={errorId} role="alert" className="m-0 text-sm text-destructive [overflow-wrap:anywhere]" data-slot="or-purge-error">{error}</p>
          )}
        </form>
        <AlertDialogFooter>
          <Button type="button" variant="outline" className={TOUCH} disabled={busy} onClick={onClose} data-slot="or-purge-cancel">
            {t('or.purge.cancel')}
          </Button>
          <Button type="button" variant="destructive" className={TOUCH} disabled={!matches || busy} onClick={submit}
            data-slot="or-purge-confirm" data-ready={matches ? 'true' : 'false'}>
            <Trash2 aria-hidden="true" />{busy ? t('or.purge.purging') : t('or.purge.confirm')}
          </Button>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  )
}
