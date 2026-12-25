import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { claimPersonalStorage, personalKey } from '../utils/personalStorage.js'
import { SHORTCUTS_EVENT } from '../utils/keyboardShortcuts.js'
import RoutineGuide, { GUIDE_SECTIONS } from '../components/oncallroutine/RoutineGuide.jsx'
import { EDIT_WINDOW_DAYS, SKIP_REASON_MAX, SKIP_REASON_MIN } from '../components/oncallroutine/routineModel.js'
import { FREQUENCIES } from '../components/oncallroutine/templateEditorModel.js'
import { readJavaMain } from './helpers/javaTable.js'

/**
 * "Nöbet rutini nasıl yapılır?" rehberi (2026-12-02).
 *  - Sayfa her açıldığında KAPALI (kullanıcı kararı 2026-12-03): tek satırlık "Rehberi göster" açar, × kapatır; durum
 *    saklanmaz (açıp sayfadan çıkan kişi bir sonraki açılışta yine kapalı görür).
 *  - 11 bölüm (2026-12-02: "Kişiye bildir"; 2026-12-11: "Görev kalitesi" ve "Sorun yönetimi" eklendi); her maddenin TR + EN metni var, sözlükte artık madde yok.
 *  - Metindeki sayılar KODDAN: düzenleme penceresi, atlama nedeni sınırları (sunucuya bağlı ön yüz sabitleri), varsayılan
 *    hatırlatma saatleri ve gün kapanış saati (Java kaynağından), haftalık / aylık kapanış kuralı.
 */
const $ = (slot, root = document) => root.querySelector(`[data-slot="${slot}"]`)
const $$ = (slot, root = document) => [...root.querySelectorAll(`[data-slot="${slot}"]`)]
const SETTINGS_SRC = readJavaMain('service/oncallroutine/OnCallRoutineSettings.java')
const JOB_SRC = readJavaMain('service/oncallroutine/OnCallRoutineJob.java')

beforeEach(() => {
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
})

/** Rehberi çizip açar (her açılışta kapalı gelir). */
function renderOpen() {
  const r = render(<RoutineGuide />)
  fireEvent.click($('or-guide-show'))
  return r
}

describe('açık / kapalı', () => {
  it('her açılışta kapalı: yalnız tek satırlık "Rehberi göster" çizilir, bölüm yok', () => {
    render(<RoutineGuide />)
    expect($('or-guide').dataset.open).toBe('false')
    expect($('or-guide-show').getAttribute('aria-expanded')).toBe('false')
    expect($('or-guide-show').textContent).toContain(TR['or.guide.show'])
    expect($$('or-guide-section')).toHaveLength(0)
  })

  it('göster → açılır; 11 bölüm; ilk bölüm açık, diğerleri kapalı', () => {
    renderOpen()
    expect($('or-guide').dataset.open).toBe('true')
    expect($$('or-guide-section').map((s) => s.dataset.section)).toEqual(GUIDE_SECTIONS.map((s) => s.id))
    expect(GUIDE_SECTIONS).toHaveLength(13)
    expect($$('or-guide-trigger').map((b) => b.getAttribute('aria-expanded'))).toEqual(
      GUIDE_SECTIONS.map((_, i) => (i === 0 ? 'true' : 'false')))
    expect(screen.getByText(TR['or.guide.s.who.1'])).toBeInTheDocument()
  })

  it('açıp kapatmak hiçbir şey saklamaz; açık bırakılıp yeniden çizilince yine kapalı gelir', () => {
    claimPersonalStorage('zeynep.kaya')
    const before = { ...localStorage }
    const { unmount } = renderOpen()
    expect($('or-guide').dataset.open).toBe('true')
    fireEvent.click($('or-guide-hide'))
    expect($('or-guide').dataset.open).toBe('false')
    fireEvent.click($('or-guide-show'))
    expect($('or-guide').dataset.open).toBe('true')
    expect({ ...localStorage }).toEqual(before)
    unmount()
    render(<RoutineGuide />)
    expect($('or-guide').dataset.open).toBe('false')
  })

  it('eski sürümün "açık" kaydı (sm.or.guide yok) ya da "kapalı" kaydı fark etmez: her zaman kapalı gelir', () => {
    claimPersonalStorage('zeynep.kaya')
    localStorage.setItem(personalKey('sm.or.guide'), 'closed')
    const { unmount } = render(<RoutineGuide />)
    expect($('or-guide').dataset.open).toBe('false')
    unmount()
    localStorage.removeItem(personalKey('sm.or.guide'))
    render(<RoutineGuide />)
    expect($('or-guide').dataset.open).toBe('false')
  })

  it('bölüm başlığı tıklanınca açılır (haftalık görev örneği görünür)', async () => {
    renderOpen()
    const weekly = $$('or-guide-trigger')[2]
    fireEvent.click(weekly)
    await waitFor(() => expect(weekly.getAttribute('aria-expanded')).toBe('true'))
    expect($('or-guide-example').textContent).toContain(TR['or.guide.s.weekly.exampleTitle'])
  })

  it('"Klavye kısayolları" düğmesi kısayol listesini açar (sm:shortcuts)', () => {
    const seen = vi.fn()
    window.addEventListener(SHORTCUTS_EVENT, seen)
    renderOpen()
    fireEvent.click($('or-guide-shortcuts'))
    window.removeEventListener(SHORTCUTS_EVENT, seen)
    expect(seen).toHaveBeenCalledTimes(1)
  })
})

describe('metin', () => {
  it('her madde TR + EN sözlükte; sözlükte fazladan madde yok', () => {
    const wanted = new Set(['or.guide.title', 'or.guide.intro', 'or.guide.hide', 'or.guide.show', 'or.guide.shortcuts'])
    for (const s of GUIDE_SECTIONS) {
      wanted.add(`or.guide.s.${s.id}.title`)
      for (let i = 1; i <= s.items; i++) wanted.add(`or.guide.s.${s.id}.${i}`)
      if (s.example) { wanted.add(`or.guide.s.${s.id}.exampleTitle`); wanted.add(`or.guide.s.${s.id}.example`) }
    }
    for (const dict of [TR, EN]) {
      const have = Object.keys(dict).filter((k) => k.startsWith('or.guide.'))
      expect(new Set(have)).toEqual(wanted)
      for (const k of have) expect(dict[k].trim().length).toBeGreaterThan(3)
    }
  })

  it('düzenleme penceresi ve atlama nedeni sınırları koddaki değerler', () => {
    expect(TR['or.guide.s.daily.5']).toContain(`Son ${EDIT_WINDOW_DAYS} gün`)
    expect(EN['or.guide.s.daily.5']).toContain(`last ${EDIT_WINDOW_DAYS} days`)
    expect(TR['or.guide.s.daily.1']).toContain(`${SKIP_REASON_MIN}–${SKIP_REASON_MAX}`)
    expect(EN['or.guide.s.daily.1']).toContain(`${SKIP_REASON_MIN}–${SKIP_REASON_MAX}`)
  })

  it('varsayılan hatırlatma saatleri ve gün kapanış saati Java kaynağıyla aynı', () => {
    const times = SETTINGS_SRC.match(/new Reminders\(true, List\.of\("(\d\d:\d\d)", "(\d\d:\d\d)"\)/)
    expect(times).not.toBeNull()
    for (const dict of [TR, EN]) {
      expect(dict['or.guide.s.notify.1']).toContain(times[1])
      expect(dict['or.guide.s.notify.1']).toContain(times[2])
    }
    const close = JOB_SRC.match(/CLOSE_AFTER = LocalTime\.of\((\d+), (\d+)\)/)
    expect(close).not.toBeNull()
    const hm = `${close[1].padStart(2, '0')}:${close[2].padStart(2, '0')}`
    for (const dict of [TR, EN]) {
      expect(dict['or.guide.s.daily.6']).toContain(hm)
      expect(dict['or.tpl.freqHint.DAILY']).toContain(hm)
    }
  })

  it('sorun yönetimi: varsayılan çözüm süreleri, tekrar eşiği ve bildirim penceresi Java kaynağıyla aynı', () => {
    const codes = readJavaMain('service/oncallroutine/OnCallRoutineCodes.java')
    const num = (name) => {
      const m = codes.match(new RegExp(`\\b${name}\\s*=\\s*(\\d+)`))
      expect(m, name).not.toBeNull()
      return m[1]
    }
    for (const dict of [TR, EN]) {
      const s1 = dict['or.guide.s.problems.1']
      for (const n of [num('SLA_DEFAULT_HIGH_HOURS'), num('SLA_DEFAULT_MEDIUM_HOURS'), num('SLA_DEFAULT_LOW_HOURS')]) expect(s1).toContain(n)
      expect(dict['or.guide.s.problems.2']).toContain(num('SLA_NOTICE_WINDOW_HOURS'))
      expect(dict['or.guide.s.problems.3']).toContain(num('RECURRING_DEFAULT_COUNT'))
      expect(dict['or.guide.s.problems.3']).toContain(num('RECURRING_DEFAULT_DAYS'))
    }
  })

  it('vardiyalar: en çok vardiya, devir notu sınırı ve hatırlatma öne alması Java kaynağıyla aynı', () => {
    const codes = readJavaMain('service/oncallroutine/OnCallRoutineCodes.java')
    const tpl = readJavaMain('service/oncallroutine/OnCallRoutineTemplate.java')
    const maxShifts = tpl.match(/MAX_SHIFTS\s*=\s*(\d+)/)[1]
    const noteMax = codes.match(/SHIFT_NOTE_MAX\s*=\s*(\d+)/)[1]
    const lead = codes.match(/SHIFT_REMINDER_LEAD\s*=\s*java\.time\.Duration\.ofMinutes\((\d+)\)/)[1]
    const grace = codes.match(/SHIFT_CLOSE_GRACE\s*=\s*java\.time\.Duration\.ofMinutes\((\d+)\)/)[1]
    const close = JOB_SRC.match(/CLOSE_AFTER = LocalTime\.of\((\d+), (\d+)\)/)
    const hm = `${close[1].padStart(2, '0')}:${close[2].padStart(2, '0')}`
    for (const dict of [TR, EN]) {
      expect(dict['or.guide.s.shifts.1']).toContain(maxShifts)
      expect(dict['or.guide.s.shifts.4']).toContain(noteMax)
      expect(dict['or.guide.s.shifts.4']).toContain(lead)
      // gün kapanışı: max(ertesi gün CLOSE_AFTER, son vardiya bitişi + SHIFT_CLOSE_GRACE) — OnCallRoutineService.dayCloseAt
      expect(dict['or.guide.s.shifts.2']).toContain(hm)
      expect(dict['or.guide.s.shifts.2']).toContain(grace)
    }
  })

  it('hafta / ay kapanışı: iş "bittikten ≥ 1 gün sonra" kapatır → sonraki haftanın Salı’sı, sonraki ayın 2’si', () => {
    // Kural değişirse metin de değişmeli (OnCallRoutineJob.closePeriods)
    expect(JOB_SRC).toContain('if (!today.isAfter(sun.plusDays(1))) continue;')
    expect(JOB_SRC).toContain('if (!today.isAfter(last.plusDays(1))) continue;')
    expect(TR['or.guide.s.weekly.4']).toContain('Salı')
    expect(EN['or.guide.s.weekly.4']).toContain('Tuesday')
    expect(TR['or.guide.s.monthly.4']).toContain('2’sinden')
    expect(EN['or.guide.s.monthly.4']).toContain('2nd')
    expect(TR['or.tpl.freqHint.WEEKLY']).toContain('Salı')
    expect(TR['or.tpl.freqHint.MONTHLY']).toContain('2’sinden')
  })

  it('her sıklığın şablon ipucu var', () => {
    for (const f of FREQUENCIES) {
      expect(TR[`or.tpl.freqHint.${f}`]).toBeTruthy()
      expect(EN[`or.tpl.freqHint.${f}`]).toBeTruthy()
    }
  })
})
