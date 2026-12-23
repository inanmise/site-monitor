import { useEffect, useRef } from 'react'
import { AppWindow, Globe, Monitor, ScreenShare } from 'lucide-react'
import { cn } from '@/lib/utils'
import { friendlyTrackLabel } from './captureModel.js'
import { captureSession } from './captureSession.js'

/*
 * Paylaşım kaynağının adı, türü ve simgesi — paylaşım çubuğu (CaptureParts) ile kırpma penceresinin kaynak seçicisi
 * (CaptureCropDialog, tembel yüklenir) ortak kullanır. Küçük ve bağımlılıksız: pencerenin parçası CaptureParts'ı
 * (ve onunla yuva kancasını) çekmez.
 */

/** Yüzey türü → numaralı adın anahtarı ("Sekme 2"). */
const NAME_KEYS = { browser: 'te.cap.nameTab', window: 'te.cap.nameWindow', monitor: 'te.cap.nameScreen' }

/**
 * Paylaşılan yüzeyin okunur adı: tarayıcının iz etiketi (pencere başlığı); yoksa paylaşımın KALICI numaralı adı
 * ("Sekme 1", "Sekme 2", "Pencere 1" — oturum yüzey türüne göre başlama sırasıyla verir; Chrome sekme paylaşımının
 * etiketi makine kimliğidir, iki sekme başka türlü ayırt edilemezdi); numara da yoksa yüzey türü ("Paylaşılan sekme").
 * Ad kesilmez.
 */
export function sourceName(share, t) {
  const label = friendlyTrackLabel(share?.label)
  if (label) return label
  const n = Number(share?.ordinal) || 0
  if (n > 0) return t(NAME_KEYS[share?.surface] || 'te.cap.nameShare', n)
  if (share?.surface === 'browser') return t('te.cap.surfaceTab')
  if (share?.surface === 'window') return t('te.cap.surfaceWindow')
  if (share?.surface === 'monitor') return t('te.cap.surfaceScreen')
  return t('te.cap.surfaceUnknown')
}

/** Yüzey türünün kısa adı (satırın alt satırı, kırpma penceresinin kaynak seçici ipucu). */
export function surfaceKind(surface, t) {
  if (surface === 'browser') return t('te.cap.kindTab')
  if (surface === 'window') return t('te.cap.kindWindow')
  if (surface === 'monitor') return t('te.cap.kindScreen')
  return t('te.cap.kindUnknown')
}

/** Yüzey türünün simgesi: sekme küre, pencere uygulama penceresi, tüm ekran monitör. */
export function SurfaceIcon({ surface, className = '' }) {
  const Icon = surface === 'browser' ? Globe : surface === 'window' ? AppWindow : surface === 'monitor' ? Monitor : ScreenShare
  return <Icon aria-hidden="true" className={className} />
}

/**
 * Paylaşımın KÜÇÜK CANLI ÖNİZLEMESİ (inceleme 2026-12-24): paylaşımın kendi akışı bir video öğesine bağlanır — yeni
 * akış AÇILMAZ (aynı MediaStream). Sessiz, satır içi, ekran okuyucudan gizli (adı yanında yazar). Paylaşım durunca ya da
 * öğe kalkınca `srcObject` boşaltılır.
 */
export function SharePreview({ shareId, session = captureSession, className = '' }) {
  const ref = useRef(null)
  useEffect(() => {
    const v = ref.current
    if (!v || shareId == null) return undefined
    const sync = () => {
      const s = session.streamOf?.(shareId) || null
      try { if (v.srcObject !== s) v.srcObject = s } catch { /* yok */ }
    }
    sync()
    const off = session.subscribe?.(sync)
    return () => {
      try { off?.() } catch { /* yok */ }
      try { v.srcObject = null } catch { /* yok */ }
    }
  }, [shareId, session])
  return (
    <video ref={ref} muted playsInline autoPlay disablePictureInPicture aria-hidden="true" tabIndex={-1}
      data-slot="te-cap-preview" data-share={shareId}
      className={cn('shrink-0 rounded-sm border bg-muted object-cover', className)} />
  )
}
