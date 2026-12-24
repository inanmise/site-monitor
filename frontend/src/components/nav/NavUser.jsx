import { useRef, useState } from 'react'
import {
  ChevronsUpDown, Users, MonitorSmartphone, Settings, Bug, Lock, Compass, Sun, Moon, Languages, LogOut, BookOpenText,
  Clock, ShieldAlert, PanelLeftClose, PanelLeftOpen, Keyboard, Check, ClipboardList, SlidersHorizontal,
} from 'lucide-react'
import { openGapsDialog } from '../gaps/gapsBus.js'
import { gapsBadgeCount, sessionGapsCount, useGapsSummary } from '../gaps/useGapsSummary.js'
import { useT, useLanguage } from '../../i18n/index.jsx'
import { useTheme } from '../../i18n/theme.jsx'
import { formatDate } from '../../api/client'
import ThemeSwatch from '../theme/ThemeSwatch.jsx'
import { ThemeRadioItems } from '../theme/ThemePicker.jsx'
import { themeName } from '../theme/themeLabels.js'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { adSoyadInitials, avatarStyleFor } from '../ui/TeamMemberCards.jsx'
import { SystemRoleBadge } from '../admin/ToneBadge.jsx'
import TeamBadge from '../ui/TeamBadge.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { SidebarMenu, SidebarMenuButton, SidebarMenuItem, useSidebar } from '@/components/shadcn/sidebar'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuGroup, DropdownMenuItem, DropdownMenuLabel, DropdownMenuRadioGroup,
  DropdownMenuRadioItem, DropdownMenuSeparator, DropdownMenuShortcut, DropdownMenuSub, DropdownMenuSubContent,
  DropdownMenuSubTrigger, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from '@/components/shadcn/sheet'
import { Avatar, AvatarFallback, AvatarImage } from '@/components/shadcn/avatar'
import { Button } from '@/components/shadcn/button'
import { Separator } from '@/components/shadcn/separator'
import { cn } from '@/lib/utils'

/** Sistem rolü → rozet metni (USER rozetsiz). `t()` çağrıları literal (i18n-used-keys kapısı). */
function roleLabel(t, role) {
  if (role === 'ADMIN') return t('nav.roleAdmin')
  if (role === 'TEAM_ADMIN') return t('nav.roleTeamAdmin')
  if (role === 'AUDIT') return t('nav.roleAudit')
  return null
}

/** Dil adları kendi dillerinde yazılır (çevrilmez). */
const LANGS = [{ value: 'tr', label: 'Türkçe' }, { value: 'en', label: 'English' }]

/** Kullanıcının fotoğrafı (/api/me/photo) ya da AD baş harfleri; renk kimliği üye kartlarıyla aynı (TeamMemberCards). */
function UserAvatar({ username, profile, className }) {
  const [err, setErr] = useState(false)
  const m = { username, display_name: profile?.display_name, first_name: profile?.first_name, last_name: profile?.last_name }
  return (
    <Avatar className={cn('rounded-lg', className)}>
      {!err && <AvatarImage src="/api/me/photo" alt="" className="object-cover" onError={() => setErr(true)} />}
      <AvatarFallback className="rounded-lg font-semibold" style={avatarStyleFor(username)}>{adSoyadInitials(m)}</AvatarFallback>
    </Avatar>
  )
}

/** Menü satırı ikonu: kenar çubuğuyla aynı "kutucuk" dili (küçük yuvarlak zemin). */
function IconTile({ children, className }) {
  return (
    <span aria-hidden="true" data-slot="user-menu-icon"
      className={cn('flex size-7 shrink-0 items-center justify-center rounded-md bg-muted text-foreground/80 [&>svg]:size-4', className)}>
      {children}
    </span>
  )
}

// ── Masaüstü menü parçaları (modül düzeyinde: yeniden çizimde kimlik sabit, odak kaybolmaz) ──
function Item({ icon, children, shortcut, trailing, className, ...rest }) {
  return (
    <DropdownMenuItem className={cn('h-9 gap-2.5 rounded-md px-1.5', className)} {...rest}>
      <IconTile>{icon}</IconTile>
      <span className="min-w-0 flex-1 truncate">{children}</span>
      {trailing}
      {shortcut && <DropdownMenuShortcut className="mr-1 shrink-0">{shortcut}</DropdownMenuShortcut>}
    </DropdownMenuItem>
  )
}
function GroupLabel({ children }) {
  return <DropdownMenuLabel className="px-2 pt-1.5 pb-0.5 text-[10px] font-semibold tracking-wider text-muted-foreground uppercase">{children}</DropdownMenuLabel>
}
/**
 * Radyo seçeneği: etkin olan noktayla işaretli; seçim menüyü KAPATMAZ (değişiklik anında görülsün).
 * `busy`: seçilen dilin sözlüğü iniyor (İngilizce ayrı chunk, 2026-10-02 öneri 22) — satır sonunda kısa meşgul göstergesi.
 */
function Radio({ value, children, busy = false, busyLabel }) {
  return (
    <DropdownMenuRadioItem value={value} className="h-9 rounded-md" onSelect={(e) => e.preventDefault()}
      aria-busy={busy || undefined}>
      {children}
      {busy && <span className="ml-auto flex items-center"><Spinner size={14} label={busyLabel} /></span>}
    </DropdownMenuRadioItem>
  )
}
// ── Telefon sayfası parçaları ──
function Row({ icon, children, onSelect, trailing, className, ...rest }) {
  return (
    <Button type="button" variant="ghost" onClick={onSelect}
      className={cn('h-11 w-full justify-start gap-3 rounded-lg px-2 text-[15px] font-normal', className)} {...rest}>
      <IconTile className="size-8">{icon}</IconTile>
      <span className="min-w-0 flex-1 truncate text-left">{children}</span>
      {trailing}
    </Button>
  )
}
/**
 * "Eksiklerim" sayısı (2026-11-15): son okumadaki görünen eksik sayısı — ağ yok (GapsPrompt yayınlar; bu sekmede okunmadıysa
 * oturumdaki başka sekmenin sayısı). 0 / bilinmiyor → çizilmez. Ekran okuyucuya öğenin adıyla birlikte okunur.
 */
function GapsCount({ t }) {
  const summary = useGapsSummary()
  const n = gapsBadgeCount(summary, summary ? null : sessionGapsCount())
  if (n == null) return null
  return (
    <span data-slot="user-menu-gaps-count" className="shrink-0 rounded-md bg-amber-500/15 px-1.5 text-[11px] font-semibold tabular-nums text-amber-800 dark:text-amber-300">
      <span aria-hidden="true">{n}</span><span className="sr-only">{t(n === 1 ? 'gaps.menuCount.one' : 'gaps.menuCount', n)}</span>
    </span>
  )
}
function Caption({ children }) {
  return <div className="px-2 pt-2 pb-1 text-[10px] font-semibold tracking-wider text-muted-foreground uppercase">{children}</div>
}

/**
 * Kullanıcı menüsü (2026-09-27 yeniden tasarım — kullanıcı isteği: "profesyonel, okunaklı, mobil duyarlı").
 *
 * Tetik: alt bilgideki kullanıcı kartı (avatar + ad soyad + rol rozeti + takım). Masaüstü/tablet: shadcn DropdownMenu
 * (ikon kipinde de sağa açılır). Telefon: başparmağa yakın ALT Sheet (tutamaç, 40 px+ satırlar, güvenli alan dolgusu);
 * bir eylem seçilince önce bu sayfa kapanır, gezinme Nav'ın `go`'suyla çekmeceyi de kapatır.
 *
 * İçerik: başlık kartı ("Oturum açan" · büyük avatar · ad soyad · e-posta/kullanıcı adı · rol + takım rozeti ·
 * son giriş satırı — veri yalnız App'in /me yükünden, ek istek YOK) → Hesap (takımlarım, cihaz geçmişi, Ayarlar [ADMIN],
 * parola) → Yardım ve destek (kılavuz, ürün turu, [masaüstü] klavye kısayolları, sorun bildir) → Tercihler (Tema ve Dil
 * alt menüde radyo — etkin olan işaretli; kenar çubuğu Ctrl+B) → en altta Çıkış (yıkıcı). Sol şerit YOK.
 * Klavye kısayolları (öneri 24) yalnız masaüstü menüsünde — telefon sayfası dokunmatik içindir.
 */
export default function NavUser({
  username, profile = null, teamName, myTeams = [], systemRole, loginInfo, isMobile,
  onGo, onOpenTeams, onReportIssue, onChangePassword, onStartTour, onShowShortcuts, onLogout, onOpenGaps,
}) {
  const t = useT()
  // Eksiklerim (2026-11-15): Nav telefonda önce çekmeceyi kapatır (diğer pencere açan öğeler gibi); verilmezse doğrudan
  const openGaps = onOpenGaps || openGapsDialog
  // Kısayol listesi menüden açılınca Radix menünün odak iadesi (kapanış animasyonu sonunda tetiğe) pencerenin
  // odağını çalmasın — MonitorPageHeader / KebabMenu kalıbı; diğer öğelerin davranışı değişmez.
  const openedDialog = useRef(false)
  // langPending: seçilen dilin sözlüğü iniyor (İngilizce ayrı chunk) — dil denetiminde kısa meşgul göstergesi
  const { lang, toggle: toggleLang, pending: langPending } = useLanguage()
  // Tema (2026-10-05): yalnız yöneticinin AÇIK bıraktığı temalar; seçim kişinin tarayıcısında kalır.
  const { theme, isDark, themes, setTheme } = useTheme()
  const { state: sidebarState, toggleSidebar } = useSidebar()
  const [sheetOpen, setSheetOpen] = useState(false)
  const role = roleLabel(t, systemRole)
  const isAdmin = systemRole === 'ADMIN'
  // Çok takımlı kullanıcı (2026-09-18): tetikte "N takım", menüde "Dahil olduğum takımlar" → üye penceresi.
  const multiTeam = Array.isArray(myTeams) && myTeams.length > 1
  const primaryTeam = (Array.isArray(myTeams) && (myTeams.find((tm) => tm.name === teamName) || myTeams[0])) || null
  const fullName = (profile?.display_name || [profile?.first_name, profile?.last_name].filter(Boolean).join(' ') || username || '').trim() || username
  const secondary = profile?.email || (fullName !== username ? username : null)
  const prevLogin = loginInfo?.prev_login_at ? formatDate(loginInfo.prev_login_at) : null
  const failed = Number(loginInfo?.failed_before_login ?? 0)
  const collapsed = sidebarState === 'collapsed'

  const setLang = (v) => { if (v && v !== lang) toggleLang() }
  /** Telefon sayfasından eylem: önce sayfa kapanır, sonra eylem (gezinme çekmeceyi Nav'da kapatır). */
  const pick = (fn) => () => { setSheetOpen(false); fn?.() }

  // Ad ve takım adı KESİLMEZ, sarar (2026-12-24, mweb incelemesi: dokunmatikte `title` açılmaz, uzun AD adı kayboluyordu).
  const teamLine = multiTeam
    ? <span data-slot="user-menu-team-line" className="flex min-w-0 items-center gap-1 text-xs text-muted-foreground [overflow-wrap:anywhere]" title={myTeams.map((tm) => tm.name).join(', ')}><Users className="size-3 shrink-0" aria-hidden="true" /> {t('nav.teamsCount', myTeams.length)}</span>
    : teamName ? <span data-slot="user-menu-team-line" className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{teamName}</span> : null

  // ── Başlık kartı (iki yüzey de aynı) ──
  const header = (
    <div data-slot="user-menu-header" className="flex flex-col gap-2.5 px-3 py-3 text-left">
      <span className="text-[10px] font-semibold tracking-wider text-muted-foreground uppercase">{t('nav.signedInAs')}</span>
      <div className="flex items-center gap-3">
        <UserAvatar username={username} profile={profile} className="size-11 text-sm" />
        <div className="grid min-w-0 flex-1 leading-tight">
          <span data-slot="user-menu-name" className="min-w-0 text-[15px] font-semibold text-foreground [overflow-wrap:anywhere]">{fullName}</span>
          {secondary && <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{secondary}</span>}
        </div>
      </div>
      {(role || teamName) && (
        <div className="flex flex-wrap items-center gap-1.5">
          {role && <SystemRoleBadge role={systemRole} className="h-5 px-1.5 text-[10px]">{role}</SystemRoleBadge>}
          {teamName && <TeamBadge teamId={primaryTeam?.id} teamName={teamName} size={12} wrap className="max-w-full" />}
        </div>
      )}
      {prevLogin && (
        <div className="flex flex-col gap-0.5 text-xs text-muted-foreground">
          <span className="flex items-center gap-1.5"><Clock className="size-3.5 shrink-0" aria-hidden="true" />{t('nav.lastSignIn')}: <span className="font-medium text-foreground tabular-nums">{prevLogin}</span></span>
          {failed > 0 && <span className="flex items-center gap-1.5 font-semibold text-warning"><ShieldAlert className="size-3.5 shrink-0" aria-hidden="true" />{t('lastLogin.failedShort', failed)}</span>}
        </div>
      )}
    </div>
  )

  // ── Tetik: alt bilgideki kullanıcı kartı ──
  const trigger = (
    <SidebarMenuButton size="lg" data-tour="nav-user" data-slot="user-menu-trigger" tooltip={t('nav.userSettings')}
      aria-label={t('nav.userMenu')}
      onClick={isMobile ? () => setSheetOpen(true) : undefined}
      aria-haspopup={isMobile ? 'dialog' : undefined} aria-expanded={isMobile ? sheetOpen : undefined}
      className={cn('rounded-lg border border-sidebar-border/80 bg-background/60 hover:bg-sidebar-accent',
        'dark:bg-sidebar-accent/40 dark:hover:bg-sidebar-accent',
        'data-[state=open]:bg-sidebar-accent data-[state=open]:text-sidebar-accent-foreground',
        'group-data-[collapsible=icon]:border-0 group-data-[collapsible=icon]:bg-transparent',
        // Ad sarınca kart uzar (sabit 48 px değil); simge kipinde 32 px kare kalır
        'h-auto min-h-12 group-data-[collapsible=icon]:min-h-0')}>
      <UserAvatar username={username} profile={profile} className="size-8 text-xs" />
      <span className="grid min-w-0 flex-1 text-left leading-tight">
        <span className="flex min-w-0 flex-wrap items-center gap-x-1.5 gap-y-0.5">
          <span data-slot="user-menu-trigger-name" className="min-w-0 text-sm font-medium text-sidebar-accent-foreground [overflow-wrap:anywhere]">{fullName}</span>
          {role && <SystemRoleBadge role={systemRole} className="h-4 shrink-0 px-1.5 text-[10px]">{role}</SystemRoleBadge>}
        </span>
        {teamLine}
      </span>
      <ChevronsUpDown className="ml-auto size-4 text-sidebar-foreground/60" aria-hidden="true" />
    </SidebarMenuButton>
  )

  // ── Telefon: alt Sheet ──
  if (isMobile) {
    return (
      <SidebarMenu>
        <SidebarMenuItem>
          {trigger}
          <Sheet open={sheetOpen} onOpenChange={setSheetOpen}>
            <SheetContent side="bottom" data-slot="user-menu-sheet" showCloseButton={false}
              className="z-(--z-menu) max-h-[88dvh] gap-0 overflow-y-auto rounded-t-2xl p-0 pb-[max(env(safe-area-inset-bottom),0.5rem)]">
              {/* Tutamaç: sayfanın alttan açıldığını söyler; kapatma dış tıklama / Esc / eylem seçimi */}
              <div aria-hidden="true" className="mx-auto mt-2 h-1.5 w-10 shrink-0 rounded-full bg-muted-foreground/30" />
              <SheetHeader className="gap-0 p-0">
                <SheetTitle className="sr-only">{t('nav.userMenu')}</SheetTitle>
                <SheetDescription className="sr-only">{t('nav.userSettings')}</SheetDescription>
                {header}
              </SheetHeader>
              <Separator />
              <div className="flex flex-col px-2 pb-1">
                <div data-slot="user-menu-group" data-group="account">
                  <Caption>{t('nav.menuAccount')}</Caption>
                  {multiTeam && <Row icon={<Users />} onSelect={pick(onOpenTeams)}>{t('nav.myTeams', myTeams.length)}</Row>}
                  <Row icon={<MonitorSmartphone />} onSelect={pick(() => onGo('myactivity'))}>{t('dev.navLink')}</Row>
                  {isAdmin && <Row icon={<Settings />} onSelect={pick(() => onGo('settings'))}>{t('nav.settings')}</Row>}
                  <Row icon={<ClipboardList />} onSelect={pick(openGaps)} data-slot="user-menu-gaps" trailing={<GapsCount t={t} />}>{t('gaps.menu')}</Row>
                  <Row icon={<Lock />} onSelect={pick(onChangePassword)}>{t('nav.changePassword')}</Row>
                </div>
                <div data-slot="user-menu-group" data-group="help">
                  <Caption>{t('nav.menuHelp')}</Caption>
                  <Row icon={<BookOpenText />} onSelect={pick(() => onGo('help'))}>{t('nav.userGuide')}</Row>
                  <Row icon={<Compass />} onSelect={pick(onStartTour)}>{t('tour.restart')}</Row>
                  <Row icon={<Bug />} onSelect={pick(onReportIssue)}>{t('nav.reportIssue')}</Row>
                </div>
                <div data-slot="user-menu-group" data-group="preferences">
                  <Caption>{t('nav.menuPreferences')}</Caption>
                  {/* Tercihlerim (D2, 2026-12-03): tüm kişisel tercihler tek yerde (Etkinliklerim → Tercihlerim bölümü) */}
                  <Row icon={<SlidersHorizontal />} data-slot="user-menu-prefs" onSelect={pick(() => onGo('myactivity', { ma_sec: 'prefs' }))}>{t('nav.myPrefs')}</Row>
                  {/* Tema (2026-10-05): yalnız AÇIK temalar, renk örneği + ad; etkin olan işaretli. Dokunmatik 44 px hedef, iki
                      sütun (telefonda tek bakışta hepsi). Değişim anında uygulanır, sayfa açık kalır. */}
                  <div className="flex flex-col gap-1.5 px-2 py-1" data-slot="user-menu-themes">
                    <div className="flex min-h-11 items-center gap-3">
                      <IconTile className="size-8">{isDark ? <Moon /> : <Sun />}</IconTile>
                      <span className="min-w-0 flex-1 text-[15px]">{t('nav.theme')}</span>
                      <span className="truncate text-xs text-muted-foreground">{themeName(t, theme)}</span>
                    </div>
                    <ToggleGroup type="single" variant="outline" spacing={2} value={theme} aria-label={t('nav.theme')}
                      onValueChange={(v) => v && setTheme(v)} className="grid w-full grid-cols-2 gap-1.5">
                      {themes.map((th) => (
                        <ToggleGroupItem key={th.id} value={th.id} data-slot="theme-option" data-theme-id={th.id}
                          className="h-11 w-full justify-start gap-2 px-2 data-[state=on]:border-primary">
                          <ThemeSwatch id={th.id} className="size-5" />
                          <span className="min-w-0 flex-1 truncate text-left">{themeName(t, th.id)}</span>
                          {th.id === theme && <Check aria-hidden="true" className="size-4 shrink-0 text-primary" />}
                        </ToggleGroupItem>
                      ))}
                    </ToggleGroup>
                  </div>
                  <div className="flex min-h-11 items-center gap-3 px-2 py-1">
                    <IconTile className="size-8"><Languages /></IconTile>
                    <span className="flex min-w-0 flex-1 items-center gap-2 text-[15px]">
                      {t('nav.language')}
                      {langPending && <Spinner size={14} label={t('nav.langLoading')} />}
                    </span>
                    <SegmentedControl ariaLabel={t('nav.language')} value={lang} onChange={setLang} options={LANGS} />
                  </div>
                </div>
                <Separator className="my-1" />
                <Row icon={<LogOut />} onSelect={pick(onLogout)} data-slot="user-menu-logout" data-variant="destructive"
                  className="text-destructive hover:bg-destructive/10 hover:text-destructive [&_[data-slot=user-menu-icon]]:bg-destructive/10 [&_[data-slot=user-menu-icon]]:text-destructive">
                  {t('nav.logout')}
                </Row>
              </div>
            </SheetContent>
          </Sheet>
        </SidebarMenuItem>
      </SidebarMenu>
    )
  }

  // ── Masaüstü / tablet: DropdownMenu (ikon kipinde de sağa açılır) ──
  return (
    <SidebarMenu>
      <SidebarMenuItem>
        <DropdownMenu modal={false}>
          <DropdownMenuTrigger asChild>{trigger}</DropdownMenuTrigger>
          <DropdownMenuContent side="right" align="end" sideOffset={8} collisionPadding={8}
            onCloseAutoFocus={(e) => { if (openedDialog.current) { openedDialog.current = false; e.preventDefault() } }}
            className="z-(--z-menu) flex max-h-[calc(100vh-1rem)] w-72 flex-col overflow-y-auto rounded-xl p-0 shadow-lg">
            <DropdownMenuLabel className="p-0 font-normal">{header}</DropdownMenuLabel>
            <DropdownMenuSeparator className="my-0" />
            <div className="flex flex-col p-1">
              <DropdownMenuGroup data-slot="user-menu-group" data-group="account">
                <GroupLabel>{t('nav.menuAccount')}</GroupLabel>
                {multiTeam && <Item icon={<Users />} onSelect={onOpenTeams}>{t('nav.myTeams', myTeams.length)}</Item>}
                {/* Son giriş satırının doğal devamı: tüm cihaz geçmişi (Etkinliklerim) */}
                <Item icon={<MonitorSmartphone />} onSelect={() => onGo('myactivity')}>{t('dev.navLink')}</Item>
                {/* Ayarlar: rol ADMIN — global admin VE kapsamlı müdür (2026-09-10 ürün kararı; sır yüzeyleri AdminSettings
                    içinde kilitli, backend GLOBAL_ONLY/requireNotScopedAdmin uygular). */}
                {isAdmin && <Item icon={<Settings />} onSelect={() => onGo('settings')}>{t('nav.settings')}</Item>}
                <Item icon={<ClipboardList />} data-slot="user-menu-gaps" trailing={<GapsCount t={t} />}
                  onSelect={() => { openedDialog.current = true; openGaps() }}>{t('gaps.menu')}</Item>
                <Item icon={<Lock />} onSelect={onChangePassword}>{t('nav.changePassword')}</Item>
              </DropdownMenuGroup>
              <DropdownMenuSeparator />
              <DropdownMenuGroup data-slot="user-menu-group" data-group="help">
                <GroupLabel>{t('nav.menuHelp')}</GroupLabel>
                <Item icon={<BookOpenText />} onSelect={() => onGo('help')}>{t('nav.userGuide')}</Item>
                {/* Ürün turu (2026-09-13): kapatan kullanıcı istediğinde yeniden bulabilsin */}
                <Item icon={<Compass />} onSelect={onStartTour}>{t('tour.restart')}</Item>
                {/* Klavye kısayolları listesi (öneri 24) — `?` ile de açılır */}
                {onShowShortcuts && (
                  <Item icon={<Keyboard />} data-slot="user-menu-shortcuts"
                    onSelect={() => { openedDialog.current = true; onShowShortcuts() }}>{t('shortcuts.title')}</Item>
                )}
                {/* Kalıcı "Sorun Bildir" — çökme OLMAYAN sorunlar (yanlış veri, yavaşlık, görsel bozukluk) */}
                <Item icon={<Bug />} onSelect={onReportIssue}>{t('nav.reportIssue')}</Item>
              </DropdownMenuGroup>
              <DropdownMenuSeparator />
              <DropdownMenuGroup data-slot="user-menu-group" data-group="preferences">
                <GroupLabel>{t('nav.menuPreferences')}</GroupLabel>
                {/* Tercihlerim (D2, 2026-12-03): tema, dil, açılış sayfası ve bildirim tercihleri tek bölümde */}
                <Item icon={<SlidersHorizontal />} data-slot="user-menu-prefs" onSelect={() => onGo('myactivity', { ma_sec: 'prefs' })}>{t('nav.myPrefs')}</Item>
                {/* Tema / Dil: alt menüde radyo — etkin olan işaretli, geçerli değer satırda görünür. Tema listesi (2026-10-05)
                    yalnız yöneticinin AÇIK bıraktığı temalar: renk örneği + ad + şema (components/theme/ThemePicker). */}
                <DropdownMenuSub>
                  <DropdownMenuSubTrigger className="h-9 gap-2.5 rounded-md px-1.5" data-slot="user-menu-theme">
                    <IconTile>{isDark ? <Moon /> : <Sun />}</IconTile>
                    <span className="min-w-0 flex-1">{t('nav.theme')}</span>
                    <span className="mr-1 flex min-w-0 items-center gap-1.5 text-xs text-muted-foreground">
                      <ThemeSwatch id={theme} className="size-4 rounded" />
                      <span className="truncate">{themeName(t, theme)}</span>
                    </span>
                  </DropdownMenuSubTrigger>
                  <DropdownMenuSubContent className="z-(--z-menu) w-64 max-w-[calc(100vw-1rem)] p-1" sideOffset={6} data-slot="theme-picker">
                    <ThemeRadioItems />
                  </DropdownMenuSubContent>
                </DropdownMenuSub>
                <DropdownMenuSub>
                  <DropdownMenuSubTrigger className="h-9 gap-2.5 rounded-md px-1.5" data-slot="user-menu-language">
                    <IconTile><Languages /></IconTile>
                    <span className="min-w-0 flex-1">{t('nav.language')}</span>
                    <span className="mr-1 text-xs text-muted-foreground">{LANGS.find((l) => l.value === lang)?.label}</span>
                  </DropdownMenuSubTrigger>
                  <DropdownMenuSubContent className="z-(--z-menu) min-w-40" sideOffset={6}>
                    <DropdownMenuRadioGroup value={lang} onValueChange={setLang}>
                      {LANGS.map((l) => (
                        <Radio key={l.value} value={l.value} busy={langPending === l.value} busyLabel={t('nav.langLoading')}>{l.label}</Radio>
                      ))}
                    </DropdownMenuRadioGroup>
                  </DropdownMenuSubContent>
                </DropdownMenuSub>
                {/* Gerçek kısayol: Ctrl/⌘+B (sidebar.jsx) — uydurma kısayol yok */}
                <Item icon={collapsed ? <PanelLeftOpen /> : <PanelLeftClose />} onSelect={toggleSidebar} shortcut="Ctrl B">
                  {collapsed ? t('nav.expandSidebar') : t('nav.collapseSidebar')}
                </Item>
              </DropdownMenuGroup>
              <DropdownMenuSeparator />
              <Item icon={<LogOut />} onSelect={onLogout} variant="destructive" data-slot="user-menu-logout"
                className="[&_[data-slot=user-menu-icon]]:bg-destructive/10 [&_[data-slot=user-menu-icon]]:text-destructive">
                {t('nav.logout')}
              </Item>
            </div>
          </DropdownMenuContent>
        </DropdownMenu>
      </SidebarMenuItem>
    </SidebarMenu>
  )
}
