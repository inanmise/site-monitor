import { lazy, useState, useEffect } from 'react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useUrlQuerySync, readUrlParam } from '../../hooks/useUrlQuerySync.js'
import AdminOverviewStrip from './AdminOverviewStrip.jsx'
import LazySection from '../ui/LazySection.jsx'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/shadcn/tabs'
// Sekmeler TEMBEL (2026-11-06, performans PF4 O3): sekiz sekme tek parçaydı (~360 KB) ve Yönetim her açıldığında hepsi
// indiriliyordu; artık yalnız açılan sekme. Yedek iskelet + sekme başına hata sınırı: ui/LazySection.
const AlertThresholds = lazy(() => import('./AlertThresholds.jsx'))
const EscalationContacts = lazy(() => import('./EscalationContacts.jsx'))
const NotificationGroups = lazy(() => import('./NotificationGroups.jsx'))
const RecipientSimulator = lazy(() => import('./RecipientSimulator.jsx'))
const TeamManager = lazy(() => import('./TeamManager.jsx'))
const UserManager = lazy(() => import('./UserManager.jsx'))
const TeamAccessManager = lazy(() => import('./access/TeamAccessManager.jsx'))
const AlertForwardManager = lazy(() => import('./forwards/AlertForwardManager.jsx'))
const AdminChangeFeed = lazy(() => import('./AdminChangeFeed.jsx'))
const PrivilegedAccessPanel = lazy(() => import('./userlife/PrivilegedAccessPanel.jsx'))

const TAB_GROUPS = [
  {
    groupKey: 'admin.groupCert',
    tabs: [
      { id: 'thresholds', labelKey: 'admin.tabThresholds', adminOnly: true },
    ],
  },
  {
    groupKey: 'admin.groupNotify',
    tabs: [
      { id: 'contacts', labelKey: 'admin.tabContacts', adminOnly: false },
      // adminOnly: false — takimin her uyesi kendi takiminin alici listesini yonetir (K2).
      { id: 'notifyGroups', labelKey: 'admin.tabNotifyGroups', adminOnly: false },
      // Alarm iletimi (2026-11-05): takımın alarmlarını başka takıma / üyelerine de iletme. adminOnly DEĞİL — görünürlük
      // `alerts.forwards` görüntüleme izni (USER / AUDIT de "Bize iletilenler"i görür); ekleme sahip takımı yönetene açık.
      { id: 'forwards', labelKey: 'fwd.tab', adminOnly: false, perm: 'alerts.forwards' },
      // "Kim bilgilendirilir?" (2026-09-27, ayrı sekme): kurulan kişi + grup zincirinin DOĞRULAMASI — bu yüzden
      // ikisinin ARDINDAN (kur → doğrula). Görünürlük kişilerle aynı; takım kapsamını sunucu uygular.
      { id: 'whoNotified', labelKey: 'admin.tabWhoNotified', adminOnly: false },
    ],
  },
  {
    groupKey: 'admin.groupOrg',
    tabs: [
      { id: 'teams', labelKey: 'admin.tabTeams', adminOnly: false },
      { id: 'users', labelKey: 'admin.tabUsers', adminOnly: false },
      // Erişim paylaşımı (2026-10-12): herkes görür ("Sizinle paylaşılanlar"); paylaşım ekleme takımı yönetene açık
      { id: 'sharing', labelKey: 'admin.tabSharing', adminOnly: false },
      // Ayrıcalıklı erişim (Y2 §11, 2026-12-03): yalnız global yönetici + AUDIT (sunucu da 403 verir)
      { id: 'privileged', labelKey: 'admin.tabPrivileged', adminOnly: false, globalViewer: true },
    ],
  },
  {
    // Çapraz değişiklik akışı (2026-11-13): yönetim alanlarının değişiklikleri tek akışta. Herkes görür; hangi alanların
    // listeleneceğine (ve takım kapsamına) sunucu karar verir, hiç izinli alan yoksa ekran "yetki yok" der.
    groupKey: 'admin.groupAudit',
    tabs: [
      { id: 'changes', labelKey: 'admin.tabChanges', adminOnly: false },
    ],
  },
]

export default function AdminPanel({ systemRole, ownTeamId, myTeamIds, currentUsername, globalAdmin = false, manageTeamIds = null }) {
  const t = useT()
  const isAdmin = systemRole === 'ADMIN'
  const defaultTab = isAdmin ? 'thresholds' : 'contacts'
  // İzinli sekmeler (`perm`, 2026-11-05): izin snapshot'ı henüz gelmediyse (`loaded` false) URL'deki sekme REDDEDİLMEZ —
  // yenilemede / derin bağda (izleme penceresinden "iletim ekle") sekme kaybolmasın; snapshot gelince izin yoksa varsayılana
  // iner. Sekme şeridinde izinli sekme yalnız izin varken (ya da o an açıkken) görünür.
  const { canView, loaded: permsLoaded } = usePermissions()
  const globalViewer = !!globalAdmin || systemRole === 'AUDIT'
  const permitted = (tb) => (!tb.globalViewer || globalViewer) && (!tb.perm || canView(tb.perm) || !permsLoaded)
  // Alt sekme URL'de (`g_tab`): yenileme/derin bağlantı ilk sekmeye düşmesin (2026-09-20). Bilinmeyen
  // ya da yetkisiz sekme adı varsayılana iner (adminOnly sekmeyi TEAM_ADMIN URL'den açamaz).
  const [activeTab, setActiveTab] = useState(() => {
    const want = readUrlParam('g_tab', null)
    const known = TAB_GROUPS.flatMap(g => g.tabs).find(tb => tb.id === want)
    return known && (!known.adminOnly || isAdmin) && permitted(known) ? want : defaultTab
  })
  // İzin snapshot'ı geldi ve açık sekmenin izni yok → varsayılan sekme (URL'den gelen izinli sekme)
  const activeKnown = TAB_GROUPS.flatMap(g => g.tabs).find(tb => tb.id === activeTab)
  const activeAllowed = !activeKnown?.perm || canView(activeKnown.perm) || !permsLoaded
  useEffect(() => { if (!activeAllowed) setActiveTab(defaultTab) }, [activeAllowed, defaultTab])
  useUrlQuerySync({ g_tab: activeTab === defaultTab ? null : activeTab })
  const [teams, setTeams] = useState([])

  function loadTeams() {
    api.admin.getTeams().then((res) => { if (res?.success) setTeams(res.data) })
  }

  useEffect(() => { loadTeams() }, [])

  /** Özet şeridinden sekmeye SÜZGEÇLİ atla: g_* paramları URL'e yazılır, sonra sekme mount olup okur (2026-09-20). */
  function jump(id, params) {
    const known = TAB_GROUPS.flatMap(g => g.tabs).find(tb => tb.id === id)
    if (!known || (known.adminOnly && !isAdmin) || !permitted(known)) return
    try {
      const url = new URL(window.location.href)
      for (const k of Array.from(url.searchParams.keys())) if (k.startsWith('g_') && k !== 'g_tab') url.searchParams.delete(k)
      for (const [k, v] of Object.entries(params || {})) if (v != null && v !== '') url.searchParams.set(k, String(v))
      const qs = url.searchParams.toString()
      window.history.replaceState(window.history.state, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
    } catch { /* en iyi çaba */ }
    // Aynı sekmedeysek bileşen yeniden mount olsun ki süzgeci URL'den okusun.
    if (id === activeTab) { setRemountKey(k => k + 1); return }
    setActiveTab(id)
  }
  const [remountKey, setRemountKey] = useState(0)

  function handleTabChange(id) {
    if (id === activeTab) return
    // Önceki sekmenin süzgeçleri (g_q, g_role …) yeni sekmeye SIZMASIN: yalnız g_tab kalır.
    try {
      const url = new URL(window.location.href)
      let changed = false
      for (const k of Array.from(url.searchParams.keys())) {
        if (k.startsWith('g_') && k !== 'g_tab') { url.searchParams.delete(k); changed = true }
      }
      if (changed) {
        const qs = url.searchParams.toString()
        window.history.replaceState(window.history.state, '', url.pathname + (qs ? `?${qs}` : '') + url.hash)
      }
    } catch { /* en iyi çaba */ }
    setActiveTab(id)
  }

  // Görünür gruplar (adminOnly süzgeci) — hem sekme şeridi hem telefon seçicisi aynı listeden çizer.
  const groups = TAB_GROUPS
    .map((g) => ({ ...g, tabs: g.tabs.filter((tab) => (!tab.adminOnly || isAdmin) && (!tab.globalViewer || globalViewer)
      && (!tab.perm || canView(tab.perm) || tab.id === activeTab)) }))
    .filter((g) => g.tabs.length > 0)

  // Panel ve şerit tam içerik genişliğinde (kullanıcı 2026-09-26: "sayfanın yalnız bir kısmını kullanıyor"):
  // özet şeridi (KpiCard ızgarası), sekme şeridi ve içerik aynı genişlikte tek blok okunur.
  return (
    <div className="mt-1 w-full min-w-0">
      <AdminOverviewStrip isAdmin={isAdmin} onJump={jump} refreshKey={activeTab}
        usersListComplete={!!globalAdmin || systemRole === 'AUDIT'} />
      <Tabs value={activeTab} onValueChange={handleTabChange} className="w-full gap-4 sm:gap-5">
        <GroupedTabStrip groups={groups} t={t} />

        <TabsContent value={activeTab} key={remountKey} className="min-h-[300px] min-w-0">
          <LazySection sectionKey={activeTab}>
          {activeTab === 'thresholds' && isAdmin && <AlertThresholds />}
          {activeTab === 'contacts'   && <EscalationContacts teams={teams} systemRole={systemRole} onOpenSimulator={(params) => jump('whoNotified', params)}
            globalAdmin={globalAdmin} manageTeamIds={manageTeamIds} />}
          {activeTab === 'notifyGroups' && <NotificationGroups teams={teams} systemRole={systemRole} />}
          {activeTab === 'forwards'   && activeAllowed && <AlertForwardManager />}
          {activeTab === 'whoNotified' && (
            <RecipientSimulator teams={teams} isAdmin={isAdmin} onNavigate={jump}
              defaultTeamId={!isAdmin && teams.length === 1 ? teams[0].id : ''} />
          )}
          {activeTab === 'teams'      && <TeamManager systemRole={systemRole} ownTeamId={ownTeamId} myTeamIds={myTeamIds} onTeamsChange={loadTeams} globalAdmin={globalAdmin} currentUsername={currentUsername} onJump={jump}
            manageTeamIds={manageTeamIds} />}
          {activeTab === 'sharing'    && <TeamAccessManager />}
          {activeTab === 'privileged' && globalViewer && <PrivilegedAccessPanel />}
          {activeTab === 'changes'    && <AdminChangeFeed />}
          {activeTab === 'users'      && <UserManager systemRole={systemRole} ownTeamId={ownTeamId} currentUsername={currentUsername} teams={teams} globalAdmin={globalAdmin} />}
          </LazySection>
        </TabsContent>
      </Tabs>
    </div>
  )
}

/**
 * Gruplu sekme şeridi — TEK shadcn `TabsList` (role="tablist"; Radix ok tuşları gruplar ARASINDA da gezinir,
 * `aria-selected`, `g_tab` URL anahtarı ve adminOnly süzgeci değişmedi), tam içerik genişliğinde (2026-09-26,
 * kullanıcı: "sayfanın yalnız bir kısmını kullanıyor"). Her grup bir sütun: küçük büyük harf etiket
 * (`aria-hidden` — sekme listesinde yalnız sekmeler bulunur) + parçalı "hap" kabı (`bg-muted p-[3px]`,
 * ui/SegmentedControl ile aynı dil); etkin sekme dolgulu (`bg-background shadow-sm`, birincil renk, kalın).
 *
 * <p>Genişlik dağılımı sabit kırılma noktası DEĞİL, içerikten: gruplar sekme sayısıyla orantılı büyür
 * (`flexGrow`), doğal genişliklerinin altına inmez (`basis-auto`, sekmeler `flex-auto`) ve sığmayınca
 * SATIR ATLAR (`flex-wrap`) — 1024 px'te (kenar çubuğu açık, ~670 px) tek satır, tablette (~416 px) ve
 * telefonda her grup tam genişlik bir satır. Yatay taşma yok, kaydırma yok; telefonda ayrı seçim kutusu
 * (eski NativeSelect) YOK — dokunma hedefi 40 px (`min-h-10`), md+ 32 px.
 */
function GroupedTabStrip({ groups, t }) {
  return (
    <TabsList className="flex h-auto w-full flex-wrap items-stretch justify-start gap-x-4 gap-y-2.5 rounded-none bg-transparent p-0 group-data-[orientation=horizontal]/tabs:h-auto">
      {groups.map((group) => (
        <div key={group.groupKey} data-slot="admin-tab-group" data-group={group.groupKey}
          style={{ flexGrow: group.tabs.length }} className="flex min-w-0 basis-auto flex-col gap-1">
          <span aria-hidden="true"
            className="px-1 text-[11px] font-bold tracking-wider whitespace-nowrap text-muted-foreground uppercase max-sm:text-xs">
            {t(group.groupKey)}
          </span>
          <div className="flex flex-wrap gap-1 rounded-lg bg-muted p-[3px]">
            {group.tabs.map((tab) => (
              <TabsTrigger key={tab.id} value={tab.id} data-tab={tab.id}
                className="h-auto min-h-10 flex-auto px-3 py-1 md:min-h-8 pointer-coarse:min-h-10 data-[state=active]:font-semibold data-[state=active]:text-primary dark:data-[state=active]:bg-input/50 dark:data-[state=active]:text-primary">
                {t(tab.labelKey)}
              </TabsTrigger>
            ))}
          </div>
        </div>
      ))}
    </TabsList>
  )
}
