import React, { lazy, Suspense } from 'react'
import ReactDOM from 'react-dom/client'
import App from './App.jsx'
import { isKnownAppPath } from './utils/appRoutes.js'
import { isPublicCheckPath } from './pages/publicTlsCheckModel.js'
import ErrorBoundary from './components/ErrorBoundary.jsx'
import { DialogProvider } from './components/ui/Dialog.jsx'
import { ToastProvider } from './components/ui/Toast.jsx'
import { LangProvider, preloadStoredLanguage } from './i18n/index.jsx'
import { LanguageBootFailure, LanguageBootSplash, LanguageLoadNotice } from './components/LanguageStatus.jsx'
import { ThemeProvider } from './i18n/theme.jsx'
import { BrandingProvider } from './contexts/BrandingProvider.jsx'
import { migrateStorageKeys } from './utils/migrateStorageKeys.js'
import { startBootPrefetch } from './utils/bootPrefetch.js'
import { isLogoutPending } from './utils/pendingLogout.js'
import './styles/mdEditorStyles.js'   // Markdown editörü CSS'i — editör JS'i lazy olsa da kaskadda ESKİ yerinde (öneri 22)
import './styles/globals.css'   // shadcn/ui + Tailwind (önce: App.css katmansız, üstüne biner)
import './App.css'
import './styles/themes.css'   // ek temalar (2026-10-05): YALNIZ jetonlar, şema kurallarından SONRA — sıra kaskadın parçası

// Rename storage göçü — render'dan ÖNCE senkron: Theme/Lang provider'ları localStorage'ı
// initializer'da okur; göç sonraya kalırsa kullanıcı tercihleri varsayılana dönmüş görünür.
migrateStorageKeys()
// Sözlükler ayrı (lazy) parça (İngilizce 2026-10-02, öneri 22; Türkçe 2026-11-06, performans): saklı dilin (hiç tercih
// yoksa storedLang varsayılanı 'en') sözlük isteğini ilk render'ı beklemeden başlat (göç SONRASI — eski anahtardaki
// tercih de okunur). Açılış parçası yalnız etkin dilin sözlüğünü indirir.
preloadStoredLanguage()

// Markalı 404 (2026-10-08): uygulama yalnız `/` (ve `/index.html`) yolunda açılır; sunucu bilinmeyen bir yola da aynı
// kabuğu HTTP 404 ile döndürür. O durumda App (ve oturum açılışı /api/me) HİÇ başlamaz — herkese açık 404 sayfası çizilir.
// Sayfa tembel parça: normal açılışta indirilmez.
const NotFoundPage = lazy(() => import('./pages/NotFoundPage.jsx'))
// Herkese açık SSL / TLS / PQC denetleyicisi (/check): oturum İSTEMEZ, uygulama kabuğu (App) ve /me hiç yüklenmez.
const PublicTlsCheckPage = lazy(() => import('./pages/PublicTlsCheckPage.jsx'))
const publicCheck = isPublicCheckPath(window.location.pathname)
const unknownPath = !publicCheck && !isKnownAppPath(window.location.pathname)

// Açılış ön isteği (2026-11-06, performans — PF4 Y3a): `/api/branding` ve (bilinen yolda, bekleyen çıkış yoksa) `/api/me` ilk
// çizimden ÖNCE başlar — sözlük parçası inerken bekleme yapmasınlar. BrandingProvider ve App aynı sözü alır (tek istek).
startBootPrefetch({ me: !publicCheck && !unknownPath && !isLogoutPending() })

ReactDOM.createRoot(document.getElementById('root')).render(
  <React.StrictMode>
    <ThemeProvider>
      {/* fallback: saklı dilin sözlüğü henüz inmemişken (genellikle bir an) uygulama yerine açılış ekranı;
          failure: açılışta iki dilin sözlüğü de inmezse sözlüksüz, sabit metinli hata ekranı (yeniden yükle düğmesi) */}
      <LangProvider fallback={<LanguageBootSplash />} failure={<LanguageBootFailure />}>
        {/* Branding App'in ÜSTÜNDE: login sayfası da markalanır (public /api/branding, auth öncesi). */}
        <BrandingProvider>
          <ToastProvider>
            {/* Dil sözlüğü indirilemezse (arayüz öbür / mevcut dilde kalır) bildirim — ToastProvider'ın içinde olmalı */}
            <LanguageLoadNotice />
            <DialogProvider>
              {/* Duyuru şeridi App'in İÇİNDE (içerik kolonunda) render edilir — burada olduğunda
                  tüm viewport'u kaplayıp sol menüdeki logonun üstüne çıkıyordu. */}
              <ErrorBoundary>
                {publicCheck
                  ? <Suspense fallback={null}><PublicTlsCheckPage /></Suspense>
                  : unknownPath
                    ? <Suspense fallback={null}><NotFoundPage /></Suspense>
                    : <App />}
              </ErrorBoundary>
            </DialogProvider>
          </ToastProvider>
        </BrandingProvider>
      </LangProvider>
    </ThemeProvider>
  </React.StrictMode>
)
