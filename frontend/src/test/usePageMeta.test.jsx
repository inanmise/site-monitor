import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const branding = { data: {} }
vi.mock('../api/client', () => ({
  api: withApiFallback({ getBranding: vi.fn(async () => ({ success: true, data: branding.data })) }),
  formatDate: (s) => s,
}))

import { usePageMeta } from '../hooks/usePageMeta.js'
import { useLanguage } from '../i18n/index.jsx'
import { BrandingProvider } from '../contexts/BrandingProvider.jsx'
import { VALID_TABS, NOT_FOUND_TAB } from '../utils/appRoutes.js'
import { appMetaKey, applyPageMeta, formatTitle, pageMetaKey, setSubPageMeta, tabMetaKey } from '../utils/pageMeta.js'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'
import { publishInboxUnread, setTitlePref } from '../utils/notifyPrefs.js'

const description = () => document.head.querySelector('meta[name="description"]')?.getAttribute('content')

function Probe({ metaKey }) {
  usePageMeta(metaKey)
  const { toggle } = useLanguage()
  return <button type="button" onClick={toggle}>lang</button>
}

beforeEach(() => {
  localStorage.clear()
  document.title = ''
  document.head.querySelectorAll('meta[name="description"]').forEach((m) => m.remove())
  branding.data = {}
})

describe('usePageMeta', () => {
  // D2 (2026-12-03, öneri 5): okunmamış sayı ön eki yalnız kişisel tercih AÇIKKEN; kapalıyken başlık bugünkü gibi
  it('okunmamış sayı ön eki: tercih kapalıyken yok; açıkken "(3) " ve sayı değişince güncellenir; 0 → ön ek yok', () => {
    render(<Probe metaKey={tabMetaKey('dashboard')} />)
    act(() => { publishInboxUnread('t', 3) })
    expect(document.title).toBe('Certificate dashboard · SiteMonitor')
    act(() => { setTitlePref(true) })
    expect(document.title).toBe('(3) Certificate dashboard · SiteMonitor')
    act(() => { publishInboxUnread('t', 120) })
    expect(document.title).toBe('(99+) Certificate dashboard · SiteMonitor')
    act(() => { publishInboxUnread('t', 0) })
    expect(document.title).toBe('Certificate dashboard · SiteMonitor')
    act(() => { publishInboxUnread('t', null); setTitlePref(false) })
  })

  it('başlık "<Sayfa> · SiteMonitor" + meta açıklaması yazılır (meta etiketi yoksa oluşturulur)', () => {
    render(<Probe metaKey={tabMetaKey('dashboard')} />)
    expect(document.title).toBe('Certificate dashboard · SiteMonitor')
    expect(description()).toBe(EN['meta.tab.dashboard.description'])
  })

  it('anahtar değişince (sekme geçişi) güncellenir', () => {
    const { rerender } = render(<Probe metaKey={tabMetaKey('dashboard')} />)
    rerender(<Probe metaKey={tabMetaKey('monitoring')} />)
    expect(document.title).toBe('Monitoring Overview · SiteMonitor')
    expect(description()).toBe(EN['meta.tab.monitoring.description'])
  })

  it('dil değişince başlık ve açıklama yeni dile geçer', async () => {
    render(<Probe metaKey={tabMetaKey('alerthistory')} />)
    expect(document.title).toBe('Alert History · SiteMonitor')
    fireEvent.click(screen.getByRole('button', { name: 'lang' }))
    await waitFor(() => expect(document.title).toBe('Alarm Geçmişi · SiteMonitor'))
    expect(description()).toBe(TR['meta.tab.alerthistory.description'])
  })

  it('beyaz-etiket tab_title marka kısmını değiştirir (BrandingProvider artık başlığı ezmez)', async () => {
    branding.data = { tab_title: 'ACME İzleme' }
    render(<BrandingProvider><Probe metaKey={pageMetaKey('login')} /></BrandingProvider>)
    await waitFor(() => expect(document.title).toBe('Sign in · ACME İzleme'))
  })

  it('alt sayfa isteği (setSubPageMeta): etkin sekmede o anahtar + ad; başka sekmede ve kaldırılınca sekmenin kendisi (tek yazar)', () => {
    render(<Probe metaKey={tabMetaKey('activity')} />)
    expect(document.title).toBe(`${EN['meta.tab.activity.title']} · SiteMonitor`)
    act(() => setSubPageMeta({ tab: 'activity', key: pageMetaKey('activityDetail'), name: 'Kart API' }))
    expect(document.title).toBe(`Kart API — ${EN['meta.page.activityDetail.title']} · SiteMonitor`)
    expect(description()).toBe(EN['meta.page.activityDetail.description'])
    act(() => setSubPageMeta({ tab: 'activity', key: pageMetaKey('activityTimeline'), name: null }))
    expect(document.title).toBe(`${EN['meta.page.activityTimeline.title']} · SiteMonitor`)
    act(() => setSubPageMeta(null))
    expect(document.title).toBe(`${EN['meta.tab.activity.title']} · SiteMonitor`)
  })

  it('alt sayfa isteği başka bir sekmeyi etkilemez', () => {
    act(() => setSubPageMeta({ tab: 'activity', key: pageMetaKey('activityDetail'), name: 'X' }))
    try {
      render(<Probe metaKey={tabMetaKey('dashboard')} />)
      expect(document.title).toBe('Certificate dashboard · SiteMonitor')
    } finally {
      act(() => setSubPageMeta(null))
    }
  })

  it('sözlükte olmayan anahtar ham basılmaz: yalnız marka, açıklamaya dokunulmaz', () => {
    applyPageMeta('Önceki', 'önceki açıklama')
    render(<Probe metaKey="meta.tab.yok-boyle-bir-sekme" />)
    expect(document.title).toBe('SiteMonitor')
    expect(description()).toBe('önceki açıklama')
  })
})

describe('pageMeta yardımcıları', () => {
  const base = { authChecked: true, user: 'u', mustChangePwd: false, tab: 'dashboard', validTabs: VALID_TABS }

  it('appMetaKey: açılış / giriş bildirimleri / parola / sekme / bulunamadı / erişim yok', () => {
    expect(appMetaKey({ ...base, authChecked: false })).toBe('meta.page.loading')
    expect(appMetaKey({ ...base, user: null })).toBe('meta.page.login')
    expect(appMetaKey({ ...base, user: null, sessionExpired: true })).toBe('meta.page.sessionExpired')
    expect(appMetaKey({ ...base, user: null, sessionExpired: true, maintenance: true })).toBe('meta.page.maintenance')
    expect(appMetaKey({ ...base, user: null, maintenance: true, accountInactive: true })).toBe('meta.page.accountInactive')
    expect(appMetaKey({ ...base, mustChangePwd: true })).toBe('meta.page.changePassword')
    expect(appMetaKey({ ...base, tab: 'storms' })).toBe('meta.tab.storms')
    expect(appMetaKey({ ...base, tab: NOT_FOUND_TAB })).toBe('meta.page.notFound')
    expect(appMetaKey({ ...base, tab: 'settings', restricted: true })).toBe('meta.page.restricted')
    // Görsel paneli penceresi (2026-10-18): oturum açıkken kendi başlığı; giriş / parola ekranı önce gelir
    expect(appMetaKey({ ...base, tab: 'channelreports', imagesPanel: true })).toBe('meta.page.imagesPanel')
    expect(appMetaKey({ ...base, user: null, imagesPanel: true })).toBe('meta.page.login')
    expect(appMetaKey({ ...base, mustChangePwd: true, imagesPanel: true })).toBe('meta.page.changePassword')
    // Nöbet rutini Görsel paneli (2026-12-03): kendi başlığı, aynı öncelik
    expect(appMetaKey({ ...base, tab: 'oncallroutines', routineImagesPanel: true })).toBe('meta.page.routineImagesPanel')
    expect(appMetaKey({ ...base, user: null, routineImagesPanel: true })).toBe('meta.page.login')
    expect(appMetaKey({ ...base, mustChangePwd: true, routineImagesPanel: true })).toBe('meta.page.changePassword')
  })

  it('formatTitle: boş marka → SiteMonitor; boş sayfa → yalnız marka', () => {
    expect(formatTitle('Yardım', '')).toBe('Yardım · SiteMonitor')
    expect(formatTitle('', 'ACME')).toBe('ACME')
    expect(formatTitle('  Help ', ' ACME ')).toBe('Help · ACME')
  })

  it('applyPageMeta aynı değeri yeniden yazmaz, tek meta etiketi kullanır', () => {
    act(() => { applyPageMeta('A · SiteMonitor', 'açıklama bir') })
    act(() => { applyPageMeta('B · SiteMonitor', 'açıklama iki') })
    expect(document.head.querySelectorAll('meta[name="description"]')).toHaveLength(1)
    expect(description()).toBe('açıklama iki')
    expect(document.title).toBe('B · SiteMonitor')
  })
})
