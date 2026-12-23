import { AppWindow, Globe, Monitor, ScreenShare } from 'lucide-react'
import { friendlyTrackLabel } from './captureModel.js'

/*
 * Paylaşım kaynağının adı, türü ve simgesi — paylaşım çubuğu (CaptureParts) ile kırpma penceresinin kaynak seçicisi
 * (CaptureCropDialog, tembel yüklenir) ortak kullanır. Küçük ve bağımlılıksız: pencerenin parçası CaptureParts'ı
 * (ve onunla yuva kancasını) çekmez.
 */

/** Paylaşılan yüzeyin okunur adı: tarayıcının iz etiketi, yoksa yüzey türü (sekme / pencere / ekran). */
export function sourceName(share, t) {
  const label = friendlyTrackLabel(share?.label)
  if (label) return label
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
