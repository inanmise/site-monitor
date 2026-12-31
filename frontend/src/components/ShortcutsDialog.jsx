import { Fragment, useMemo } from 'react'
import { Keyboard } from 'lucide-react'
import { useT } from '../i18n/index.jsx'
import ModalShell from './ui/ModalShell.jsx'
import { Kbd, KbdGroup } from '@/components/shadcn/kbd'
import { GO_SHORTCUTS, isMacPlatform } from '../utils/keyboardShortcuts.js'
import { TE_EDITOR_CONTEXT, INCIDENT_HISTORY_CONTEXT, OR_PAGE_CONTEXT, WEEKLY_EDITOR_CONTEXT, activeShortcutContexts } from '../utils/shortcutContexts.js'

/**
 * "Klavye kısayolları" listesi (2026-10-02, öneri 24) — KeyboardShortcuts'ın İLK AÇILIŞTA yüklenen penceresi
 * (2026-10-09, açılış paketi küçültme). Dinleyici açılışta kalır (KeyboardShortcuts); bu dosya yalnız listeyi çizer.
 * Pencere ModalShell (shadcn Dialog): telefonda tam yükseklik, gövde kayar; geniş ekranda iki sütun.
 *
 * Test kancaları: `data-slot="shortcuts-dialog"` (gövde), `shortcut-group` (`data-group`), `shortcut-row` (`data-shortcut`).
 */

// Telefonda (< 640 px) tam ekran; kabuk (ModalShell scrollBody) yalnız gövdeyi kaydırır.
const PHONE_FULLSCREEN = [
  'max-sm:top-0 max-sm:left-0 max-sm:h-dvh max-sm:max-h-dvh max-sm:w-full max-sm:max-w-full',
  'max-sm:translate-x-0 max-sm:translate-y-0 max-sm:rounded-none max-sm:border-0',
  'max-sm:pb-[max(1rem,env(safe-area-inset-bottom))]',
].join(' ')

/** Bir satırın tuşları: akorlar (ör. ['Ctrl','K']) `join` ile ('then' | 'or') ayrılır. */
function Keys({ chords, join, t }) {
  const sep = join === 'then' ? t('shortcuts.then') : t('shortcuts.or')
  return (
    <span className="flex shrink-0 flex-wrap items-center justify-end gap-1 text-xs text-muted-foreground">
      {chords.map((chord, i) => (
        <Fragment key={i}>
          {i > 0 && <span>{sep}</span>}
          <KbdGroup>{chord.map((k) => <Kbd key={k}>{k}</Kbd>)}</KbdGroup>
        </Fragment>
      ))}
    </span>
  )
}

export default function ShortcutsDialog({ open, onClose, tabs = [] }) {
  const t = useT()
  const tabIds = useMemo(() => new Set(tabs.map((tb) => tb.id)), [tabs])

  const mac = useMemo(() => isMacPlatform(), [])
  const groups = useMemo(() => {
    if (!open) return []
    const MOD = mac ? '⌘' : 'Ctrl'
    const ALT = mac ? '⌥' : 'Alt'
    const label = Object.fromEntries(tabs.map((tb) => [tb.id, tb.label]))
    // Ekrana özgü kısayollar (A4, 2026-11-20): yalnız o ekran kuruluyken (pencere açılırken okunur)
    const contexts = activeShortcutContexts()
    const go = GO_SHORTCUTS.filter((s) => tabIds.has(s.tab))
      .map((s) => ({ id: `go-${s.key}`, label: label[s.tab], chords: [['G'], [s.key.toUpperCase()]], join: 'then' }))
    return [
      {
        id: 'general', title: t('shortcuts.grp.general'), rows: [
          { id: 'help', label: t('shortcuts.help'), chords: [['?']] },
          { id: 'search', label: t('shortcuts.search'), chords: [['/']] },
          { id: 'palette', label: t('shortcuts.palette'), chords: [[MOD, 'K']] },
          { id: 'sidebar', label: t('shortcuts.sidebar'), chords: [[MOD, 'B']] },
          { id: 'escape', label: t('shortcuts.escape'), chords: [['Esc']] },
        ],
      },
      go.length > 0 && { id: 'go', title: t('shortcuts.grp.go'), hint: t('shortcuts.goHint'), rows: go },
      {
        id: 'forms', title: t('shortcuts.grp.forms'), rows: [
          { id: 'submit', label: t('shortcuts.submit'), chords: [[MOD, 'Enter']] },
          tabIds.has('sqlplayground') && { id: 'sql', label: t('shortcuts.sqlRun'), chords: [[MOD, 'Enter']] },
        ].filter(Boolean),
      },
      {
        id: 'palette', title: t('shortcuts.grp.palette'), rows: [
          { id: 'palette-move', label: t('shortcuts.paletteMove'), chords: [['↑'], ['↓']] },
          { id: 'palette-open', label: t('shortcuts.paletteOpen'), chords: [['↵']] },
        ],
      },
      {
        id: 'tour', title: t('shortcuts.grp.tour'), rows: [
          { id: 'tour-next', label: t('shortcuts.tourNext'), chords: [['→'], ['Enter']] },
          { id: 'tour-prev', label: t('shortcuts.tourPrev'), chords: [['←']] },
          { id: 'tour-close', label: t('tour.close'), chords: [['Esc']] },
        ],
      },
      {
        id: 'windows', title: t('shortcuts.grp.windows'), rows: [
          { id: 'drawer-step', label: t('shortcuts.drawerStep'), chords: [[ALT, '→'], [ALT, '←']] },
          { id: 'image-step', label: t('shortcuts.imageStep'), chords: [['→'], ['←']] },
        ],
      },
      // Olaylar sayfası (2026-11-13): yalnız sekme kullanıcıya açıkken — sayfa da aynı listeyi kendi içinde gösterir
      tabIds.has('incidents') && {
        id: 'incidents', title: t('shortcuts.grp.incidents'), hint: t('incov.kbd.hint'), rows: [
          { id: 'inc-move', label: t('incov.kbd.move'), chords: [['J'], ['K']] },
          { id: 'inc-open', label: t('incov.kbd.open'), chords: [['↵']] },
          { id: 'inc-ack', label: t('incov.kbd.ack'), chords: [['A']] },
          { id: 'inc-resolve', label: t('incov.kbd.resolve'), chords: [['R']] },
          { id: 'inc-comment', label: t('incov.kbd.comment'), chords: [['C']] },
        ],
      },
      // Kanal raporu düzenleyicisi (2026-11-20, A4): yalnız düzenleyici açıkken
      contexts.has(TE_EDITOR_CONTEXT) && {
        id: 'te-editor', title: t('shortcuts.grp.teEditor'), hint: t('shortcuts.teEditorHint'), rows: [
          { id: 'te-save', label: t('shortcuts.teSave'), chords: [[MOD, 'S']] },
          { id: 'te-section-next', label: t('shortcuts.teSectionNext'), chords: [[ALT, '↓']] },
          { id: 'te-section-prev', label: t('shortcuts.teSectionPrev'), chords: [[ALT, '↑']] },
          { id: 'te-next-empty', label: t('shortcuts.teNextEmpty'), chords: [[ALT, 'N']] },
        ],
      },
      // Haftalık rapor düzenleyicisi (2026-11-26, P11): yalnız rapor düzenlenebilirken
      contexts.has(WEEKLY_EDITOR_CONTEXT) && {
        id: 'weekly-editor', title: t('shortcuts.grp.weeklyEditor'), hint: t('shortcuts.weeklyEditorHint'), rows: [
          { id: 'wr-save', label: t('shortcuts.wrSave'), chords: [[MOD, 'S']] },
        ],
      },
      // Olay ve Hata Geçmişi (2026-11-20, "Hızlı Giriş"): yalnız sayfa açıkken
      contexts.has(INCIDENT_HISTORY_CONTEXT) && {
        id: 'incident-history', title: t('shortcuts.grp.incidentHistory'), hint: t('shortcuts.ihHint'), rows: [
          { id: 'ih-new', label: t('shortcuts.ihNew'), chords: [['N']] },
          { id: 'ih-edit', label: t('shortcuts.ihEdit'), chords: [['E']] },
        ],
      },
      // Nöbet Rutinleri (2026-11-26): yalnız sayfa açıkken; satır kimlikleri sözleşmede (§9.6) sabit
      contexts.has(OR_PAGE_CONTEXT) && {
        id: 'oncall-routine', title: t('shortcuts.grp.oncallRoutine'), hint: t('shortcuts.orHint'), rows: [
          { id: 'or-next', label: t('shortcuts.orNext'), chords: [['J']] },
          { id: 'or-prev', label: t('shortcuts.orPrev'), chords: [['K']] },
          { id: 'or-toggle', label: t('shortcuts.orToggle'), chords: [['X'], [t('shortcuts.orSpaceKey')]] },
          { id: 'or-note', label: t('shortcuts.orNote'), chords: [['N']] },
          { id: 'or-problem', label: t('shortcuts.orProblem'), chords: [['P']] },
          { id: 'or-skip', label: t('shortcuts.orSkip'), chords: [['S']] },
          { id: 'or-links', label: t('shortcuts.orLinks'), chords: [['O']] },
          { id: 'or-section', label: t('shortcuts.orSection'), chords: [['Shift', 'D']] },
          { id: 'or-complete', label: t('shortcuts.orComplete'), chords: [['C']] },
          { id: 'or-day-prev', label: t('shortcuts.orDayPrev'), chords: [['[']] },
          { id: 'or-day-next', label: t('shortcuts.orDayNext'), chords: [[']']] },
          { id: 'or-today', label: t('shortcuts.orToday'), chords: [['T']] },
          { id: 'or-calendar', label: t('shortcuts.orCalendar'), chords: [['M']] },
        ],
      },
    ].filter(Boolean)
  }, [open, mac, tabs, tabIds, t])

  return (
    <ModalShell open={open} onClose={onClose} title={t('shortcuts.title')} icon={Keyboard} size="lg"
      scrollBody className={PHONE_FULLSCREEN}>
      <div data-slot="shortcuts-dialog" className="flex flex-col gap-4">
        <p className="m-0 text-sm text-muted-foreground">{t('shortcuts.intro')}</p>
        <div className="grid grid-cols-1 gap-x-8 gap-y-5 md:grid-cols-2">
          {groups.map((g) => (
            <section key={g.id} data-slot="shortcut-group" data-group={g.id} aria-labelledby={`sc-grp-${g.id}`} className="min-w-0">
              <h3 id={`sc-grp-${g.id}`} className="m-0 text-xs font-semibold tracking-wide text-muted-foreground uppercase">{g.title}</h3>
              {g.hint && <p className="m-0 mt-1 text-xs text-muted-foreground">{g.hint}</p>}
              <ul className="m-0 mt-1.5 flex list-none flex-col p-0">
                {g.rows.map((r) => (
                  <li key={r.id} data-slot="shortcut-row" data-shortcut={r.id}
                    className="flex min-h-10 items-center justify-between gap-3 border-b py-1.5 text-sm last:border-b-0">
                    <span className="min-w-0">{r.label}</span>
                    <Keys chords={r.chords} join={r.join} t={t} />
                  </li>
                ))}
              </ul>
            </section>
          ))}
        </div>
      </div>
    </ModalShell>
  )
}
