import { useEffect, useId, useState, useSyncExternalStore } from 'react'
import { BellDot, Info, ShieldAlert } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import {
  getNotifyPrefs, subscribeNotifyPrefs, setTitlePref, setDesktopPref, notificationSupport, requestNotificationPermission,
  NOTIFY_LEVELS,
} from '../../utils/notifyPrefs.js'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Label } from '@/components/shadcn/label'
import { Switch } from '@/components/shadcn/switch'
import { Button } from '@/components/shadcn/button'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'

/** Seviye seçenekleri — `t()` çağrıları literal (i18n-used-keys kapısı). */
function levelLabel(t, lvl) {
  if (lvl === 'HIGH') return t('dnotify.minHigh')
  if (lvl === 'WARNING') return t('dnotify.minWarning')
  return t('dnotify.minCritical')
}

/**
 * Tarayıcının bildirim izni — ilk çizimde okunur; sekmeye dönünce ve (destekleniyorsa) izin değişince yeniden okunur
 * (kişi tarayıcı ayarlarından izni değiştirebilir). Yoklama yok.
 */
function useNotificationPermission() {
  const [perm, setPerm] = useState(() => notificationSupport())
  useEffect(() => {
    const read = () => setPerm(notificationSupport())
    window.addEventListener('focus', read)
    document.addEventListener('visibilitychange', read)
    let status = null
    let alive = true
    try {
      navigator.permissions?.query?.({ name: 'notifications' })?.then((s) => {
        if (!alive || !s) return
        status = s
        s.onchange = read
      }).catch(() => { /* desteklenmiyor */ })
    } catch { /* desteklenmiyor */ }
    return () => {
      alive = false
      window.removeEventListener('focus', read)
      document.removeEventListener('visibilitychange', read)
      if (status) status.onchange = null
    }
  }, [])
  return [perm, setPerm]
}

/**
 * Sekme başlığı ve masaüstü bildirimi (D2, 2026-12-03 — öneri 5; "Tercihlerim" bölümü). İki AYRI kişisel tercih, ikisi
 * de varsayılan KAPALI (kapalıyken başlık ve bildirim davranışı bugünkü gibi):
 * - Başlıkta okunmamış sayı: "(3) Sertifika Panosu · SiteMonitor" (tek yazar usePageMeta).
 * - Masaüstü bildirimi: yalnız sekme arka plandayken, seçilen seviye ve üstündeki YENİ alarm açılışları; kişisel sessiz
 *   saate uyar; tıklanınca alarm açılır (useInboxSignals). Tarayıcı izni YALNIZ anahtar açılırken (kullanıcı hareketi)
 *   istenir; reddedildiyse ya da tarayıcı desteklemiyorsa bu açıkça söylenir, anahtar açılmaz.
 * Tercihler hesabınıza yansıtılır (kişisel tercih aynası); izin ise her tarayıcıda ayrıdır — durum satırı bunu söyler.
 *
 * Test kancaları: `data-slot="prefs-notify"`, `prefs-notify-title`, `prefs-notify-desktop`, `prefs-notify-level`,
 * durum `prefs-notify-permission` (`data-state` granted | default | denied | unsupported).
 */
export default function NotifyDisplayCard() {
  const t = useT()
  const toast = useToast()
  const prefs = useSyncExternalStore(subscribeNotifyPrefs, getNotifyPrefs, getNotifyPrefs)
  const [perm, setPerm] = useNotificationPermission()
  const [asking, setAsking] = useState(false)
  const titleId = useId()
  const titleHintId = useId()
  const deskId = useId()
  const deskHintId = useId()
  const levelId = useId()
  const unsupported = perm === 'unsupported'

  async function ask() {
    if (asking) return 'default'
    setAsking(true)
    try {
      const r = await requestNotificationPermission()
      setPerm(r)
      return r
    } finally { setAsking(false) }
  }

  async function toggleDesktop(on) {
    if (!on) { setDesktopPref({ on: false, minLevel: prefs.desktop.minLevel }); return }
    let p = notificationSupport()
    if (p === 'unsupported') { setPerm(p); return }
    if (p === 'default') p = await ask()
    if (p === 'granted') {
      setDesktopPref({ on: true, minLevel: prefs.desktop.minLevel })
      toast.success(t('dnotify.desktopOn'))
    } else if (p === 'denied') {
      toast.error(t('dnotify.permissionDeniedToast'))
    } else {
      toast.info(t('dnotify.permissionDismissed'))
    }
  }

  async function grant() {
    const r = await ask()
    if (r === 'granted') toast.success(t('dnotify.desktopOn'))
    else if (r === 'denied') toast.error(t('dnotify.permissionDeniedToast'))
  }

  // Durum satırı: izin tarayıcıya aittir — tercih başka cihazdan açılmış olabilir
  let status = null
  if (unsupported) {
    status = { icon: Info, tone: 'muted', text: t('dnotify.unsupported') }
  } else if (perm === 'denied') {
    status = { icon: ShieldAlert, tone: prefs.desktop.on ? 'warn' : 'muted', text: t('dnotify.permissionDenied') }
  } else if (prefs.desktop.on && perm === 'default') {
    status = { icon: Info, tone: 'warn', text: t('dnotify.permissionNeeded'), action: true }
  } else if (prefs.desktop.on && perm === 'granted') {
    status = { icon: Info, tone: 'muted', text: t('dnotify.permissionGranted') }
  }

  return (
    <Card data-slot="prefs-notify" className="min-w-0 gap-3 py-4 shadow-none">
      <CardHeader className="px-4">
        <CardTitle className="flex items-center gap-2 text-sm">
          <BellDot aria-hidden="true" className="size-4 text-primary" />
          {t('dnotify.cardTitle')}
        </CardTitle>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-4 px-4">
        <div className="flex items-start gap-3" data-slot="prefs-notify-title">
          <div className="flex min-w-0 flex-1 flex-col gap-0.5">
            <Label htmlFor={titleId} className="cursor-pointer leading-snug">{t('dnotify.titleLabel')}</Label>
            <span id={titleHintId} className="text-xs leading-snug text-muted-foreground">{t('dnotify.titleHint')}</span>
          </div>
          <Switch id={titleId} checked={prefs.title} aria-describedby={titleHintId} className="mt-0.5 shrink-0"
            onCheckedChange={(v) => setTitlePref(!!v)} />
        </div>

        <div className="flex min-w-0 flex-col gap-2" data-slot="prefs-notify-desktop" data-on={prefs.desktop.on || undefined}>
          <div className="flex items-start gap-3">
            <div className="flex min-w-0 flex-1 flex-col gap-0.5">
              <Label htmlFor={deskId} className="cursor-pointer leading-snug">{t('dnotify.desktopLabel')}</Label>
              <span id={deskHintId} className="text-xs leading-snug text-muted-foreground">{t('dnotify.desktopHint')}</span>
            </div>
            <Switch id={deskId} checked={prefs.desktop.on} disabled={(unsupported && !prefs.desktop.on) || asking}
              aria-describedby={deskHintId} className="mt-0.5 shrink-0" onCheckedChange={(v) => { toggleDesktop(!!v) }} />
          </div>
          {status && (
            <p data-slot="prefs-notify-permission" data-state={perm} role="status"
              className={'m-0 flex items-start gap-2 text-xs leading-snug ' + (status.tone === 'warn' ? 'text-warning' : 'text-muted-foreground')}>
              <status.icon aria-hidden="true" className="mt-px size-3.5 shrink-0" />
              <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">{status.text}</span>
            </p>
          )}
          {status?.action && (
            <Button type="button" variant="outline" size="sm" className="self-start pointer-coarse:h-10" disabled={asking}
              data-slot="prefs-notify-grant" onClick={grant}>{t('dnotify.grant')}</Button>
          )}
          {prefs.desktop.on && !unsupported && (
            <div className="flex min-w-0 flex-col gap-1">
              <Label htmlFor={levelId} className="leading-snug">{t('dnotify.minLevel')}</Label>
              <div className="min-w-0 [&>*]:w-full" data-slot="prefs-notify-level">
                <NativeSelect id={levelId} value={prefs.desktop.minLevel} className="w-full pointer-coarse:h-10"
                  onChange={(e) => setDesktopPref({ on: true, minLevel: e.target.value })}>
                  {NOTIFY_LEVELS.map((lvl) => <NativeSelectOption key={lvl} value={lvl}>{levelLabel(t, lvl)}</NativeSelectOption>)}
                </NativeSelect>
              </div>
            </div>
          )}
        </div>
      </CardContent>
    </Card>
  )
}
