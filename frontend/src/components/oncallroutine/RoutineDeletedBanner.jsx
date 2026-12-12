/**
 * Silinmiş nöbet rutini bandı (2026-12-02) — Nöbet Rutinleri sayfasının üstünde, takımın rutini silindiyse görünür.
 *
 * Silme rutini (şablon + ayarlar) kapatır: hatırlatma, gün / dönem kapanışı, tamamlama ve devir bildirimleri durur; gün
 * kayıtları, işaretler, sorunlar, devir notları ve istatistik KORUNUR ve görünür. Bant ne olduğunu ve kimin ne zaman sildiğini
 * söyler; takım yöneticisi (ya da genel yönetici — sunucunun `can_restore`'u) için ilk seçenek "Geri getir" (kaldığı yerden
 * sürer), ikincisi "Sıfırdan başla" (boş şablon yeni sürüm olur, eski şablon sürüm geçmişinde kalır, ayarlar ve geçmiş korunur).
 * Diğerleri yalnız bilgi görür ("takım yöneticiniz geri getirebilir"). Üçüncü seçenek (2026-12-12) "Kalıcı olarak sil": aynı
 * yetki; takım adını yazdıran onay penceresi (`PurgeRoutineDialog`) rutinin tüm kayıtlarını geri dönüşsüz siler.
 *
 * Sonucu belirsiz istek (zaman aşımı / ağ) asla "oldu" denmez: sayfa yeniden okunur ve kullanıcıya söylenir.
 */
import { useCallback, useRef, useState } from 'react'
import { ArchiveRestore, Eraser, Trash2 } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Button } from '@/components/shadcn/button'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { codeOf, thrownResult } from './routineModel.js'
import { serverText } from './routineUi.jsx'
import { istanbulStamp } from './templateEditorModel.js'
import PurgeRoutineDialog from './PurgeRoutineDialog.jsx'

/** Silinme cümlesi: kim + ne zaman (biri / ikisi bilinmiyorsa kısa biçim — asla "undefined"). */
export function deletedLine(t, deleted) {
  const st = istanbulStamp(deleted?.at)
  const by = typeof deleted?.by_name === 'string' && deleted.by_name.trim() ? deleted.by_name.trim() : null
  if (by && st) return t('or.del.bannerBy', by, `${st.date} ${st.hm}`)
  if (st) return t('or.del.bannerAt', `${st.date} ${st.hm}`)
  return t('or.del.bannerPlain')
}

export default function RoutineDeletedBanner({ teamId, teamName, deleted, onChanged = () => {}, onStartedFresh = () => {}, onPurged }) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [busy, setBusy] = useState(null)   // null | 'restore' | 'fresh'
  const [purgeOpen, setPurgeOpen] = useState(false)
  const busyRef = useRef(false)

  const run = useCallback(async (kind) => {
    if (busyRef.current) return
    if (kind === 'fresh') {
      const ok = await showConfirm({
        title: t('or.del.freshTitle'),
        message: t('or.del.freshBody', teamName || ''),
        body: (
          <ul className="m-0 flex list-disc flex-col gap-1 ps-5 text-sm text-muted-foreground" data-slot="or-del-fresh-list">
            <li>{t('or.del.freshPoint1')}</li>
            <li>{t('or.del.freshPoint2')}</li>
            <li>{t('or.del.freshPoint3')}</li>
          </ul>
        ),
        confirmText: t('or.del.freshConfirm'),
        variant: 'warning',
      })
      if (!ok) return
    }
    busyRef.current = true
    setBusy(kind)
    let res
    try {
      res = kind === 'fresh' ? await api.oncallRoutines.startFresh(teamId) : await api.oncallRoutines.restoreRoutine(teamId)
    } catch (e) {
      res = thrownResult(e)
    } finally {
      busyRef.current = false
      setBusy(null)
    }
    if (res === null) return
    if (res?.success) {
      const changed = res.data?.changed !== false
      if (kind === 'fresh') {
        toast.success(t('or.del.freshDone'))
        onChanged(res.data || null)
        onStartedFresh()
        return
      }
      if (changed) toast.success(t('or.del.restored'))
      else toast.info(t('or.del.alreadyRestored'))
      onChanged(res.data || null)
      return
    }
    const code = codeOf(res)
    if (code === 'ROUTINE_NOT_DELETED') {
      toast.info(t('or.del.alreadyRestored'))
      onChanged(null)
      return
    }
    if (isUnsureResult(res)) {
      toast.info(t('or.del.unsure'), 8000)
      onChanged(null)
      return
    }
    toast.error(serverText(res, t, kind === 'fresh' ? 'or.del.freshFailed' : 'or.del.restoreFailed'), { details: res })
  }, [onChanged, onStartedFresh, showConfirm, t, teamId, teamName, toast])

  if (!deleted || typeof deleted !== 'object') return null
  const canRestore = deleted.can_restore === true
  return (
    <div data-slot="or-deleted" data-can-restore={canRestore ? 'true' : 'false'}>
      <AlertBanner tone="warning" icon={Trash2} className="mb-0" title={t('or.del.bannerTitle')}
        actions={canRestore ? (
          <div className="flex w-full flex-wrap gap-2 sm:w-auto">
            <Button type="button" size="sm" className="pointer-coarse:h-10" data-slot="or-deleted-restore"
              disabled={!!busy} onClick={() => run('restore')}>
              <ArchiveRestore aria-hidden="true" />{busy === 'restore' ? t('or.del.restoring') : t('or.del.restore')}
            </Button>
            <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" data-slot="or-deleted-fresh"
              disabled={!!busy} onClick={() => run('fresh')}>
              <Eraser aria-hidden="true" />{busy === 'fresh' ? t('or.del.freshing') : t('or.del.fresh')}
            </Button>
            <Button type="button" size="sm" variant="destructive" className="pointer-coarse:h-10" data-slot="or-deleted-purge"
              disabled={!!busy || purgeOpen} onClick={() => setPurgeOpen(true)}>
              <Trash2 aria-hidden="true" />{t('or.purge.open')}
            </Button>
          </div>
        ) : null}>
        <span className="flex min-w-0 flex-col gap-1 [overflow-wrap:anywhere]">
          <span data-slot="or-deleted-by">{deletedLine(t, deleted)}</span>
          <span>{t('or.del.bannerBody')}</span>
          {!canRestore && <span data-slot="or-deleted-ask">{t('or.del.askManager')}</span>}
        </span>
      </AlertBanner>
      {canRestore && purgeOpen && (
        <PurgeRoutineDialog teamId={teamId} teamName={teamName} onClose={() => setPurgeOpen(false)}
          onPurged={(data) => { setPurgeOpen(false); (onPurged || onChanged)(data) }}
          onUnsure={() => { setPurgeOpen(false); onChanged(null) }} />
      )}
    </div>
  )
}
