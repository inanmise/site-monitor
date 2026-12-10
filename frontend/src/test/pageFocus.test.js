import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import {
  FOCUS_DEADLINE_MS, FOCUS_POLL_MS, KEYBOARD_RECENT_MS, MAIN_CONTENT_ID, cameFromKeyboard, findPageHeading,
  focusMainContent, focusPageHeadingAfterTabChange, focusProgrammatically, installInputModality, resetPageFocusForTests,
} from '../utils/pageFocus.js'

/**
 * Erişilebilir sayfa geçişi (D3 paketi, 2026-12-03, öneri 14): klavyeyle sekme değişince odak yeni sayfanın başlığına,
 * fareyle gelince hiç oynamaz; "İçeriğe geç" odağı <main>'e taşır; geçici tabindex odaktan çıkınca silinir.
 */
let uninstall = () => {}

function shell() {
  document.body.innerHTML = `
    <nav id="side"><button id="menu-item">Menü</button></nav>
    <main id="${MAIN_CONTENT_ID}"><div class="app-body"><div id="page"></div></div></main>`
  return {
    menu: document.getElementById('menu-item'),
    main: document.getElementById(MAIN_CONTENT_ID),
    page: document.getElementById('page'),
  }
}

const key = (k = 'Enter') => document.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true }))
const pointer = () => document.dispatchEvent(new Event('pointerdown', { bubbles: true }))

beforeEach(() => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-12-03T10:00:00Z'))
  resetPageFocusForTests()
  uninstall = installInputModality(document)
})
afterEach(() => {
  uninstall()
  resetPageFocusForTests()
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('giriş türü izleyicisi', () => {
  it('klavye son girişse ve yakın zamandaysa true; fare daha yeniyse ya da süre geçtiyse false', () => {
    expect(cameFromKeyboard()).toBe(false)
    key()
    expect(cameFromKeyboard()).toBe(true)
    vi.advanceTimersByTime(KEYBOARD_RECENT_MS + 1)
    expect(cameFromKeyboard()).toBe(false)
    key()
    vi.advanceTimersByTime(10)
    pointer()
    expect(cameFromKeyboard()).toBe(false)
  })

  it('yalnız değiştirici tuş (Shift / Ctrl / Alt / Meta) klavye sayılmaz', () => {
    key('Shift'); key('Control'); key('Alt'); key('Meta')
    expect(cameFromKeyboard()).toBe(false)
  })
})

describe('focusPageHeadingAfterTabChange', () => {
  it('klavyeyle gelindi: tembel yüklenen yeni sayfanın başlığı (page-title) odak alır; geçici tabindex odaktan çıkınca silinir', () => {
    const { menu, page } = shell()
    menu.focus()
    key()
    expect(focusPageHeadingAfterTabChange('http')).toBe(true)
    vi.advanceTimersByTime(FOCUS_POLL_MS * 3)
    expect(document.activeElement).toBe(menu)   // başlık henüz yok — bekler
    page.innerHTML = '<h1 data-slot="page-title">HTTP İzleme</h1>'
    vi.advanceTimersByTime(FOCUS_POLL_MS)
    const h = page.querySelector('h1')
    expect(document.activeElement).toBe(h)
    expect(h.getAttribute('tabindex')).toBe('-1')
    menu.focus()
    expect(h.hasAttribute('tabindex')).toBe(false)
    expect(h.hasAttribute('data-focus-temp')).toBe(false)
  })

  it('fareyle gelindi: odak hiç oynamaz (istek kurulmaz)', () => {
    const { menu, page } = shell()
    page.innerHTML = '<h1 data-slot="page-title">Başlık</h1>'
    menu.focus()
    pointer()
    expect(focusPageHeadingAfterTabChange('http')).toBe(false)
    vi.advanceTimersByTime(FOCUS_DEADLINE_MS + 100)
    expect(document.activeElement).toBe(menu)
  })

  it('beklerken fare gelirse durur', () => {
    const { menu, page } = shell()
    menu.focus()
    key()
    focusPageHeadingAfterTabChange('http')
    vi.advanceTimersByTime(FOCUS_POLL_MS)
    vi.advanceTimersByTime(5)
    pointer()
    page.innerHTML = '<h1 data-slot="page-title">Başlık</h1>'
    vi.advanceTimersByTime(FOCUS_POLL_MS * 2)
    expect(document.activeElement).toBe(menu)
  })

  it('değişimden önce ekranda olan eski başlık sayılmaz; yenisi gelince ona odaklanır', () => {
    const { menu, page } = shell()
    page.innerHTML = '<h1 data-slot="page-title" id="old">Eski</h1>'
    menu.focus()
    key()
    focusPageHeadingAfterTabChange('ping')
    vi.advanceTimersByTime(FOCUS_POLL_MS * 2)
    expect(document.activeElement).toBe(menu)
    page.innerHTML = '<h1 data-slot="page-title" id="new">Yeni</h1>'
    vi.advanceTimersByTime(FOCUS_POLL_MS)
    expect(document.activeElement.id).toBe('new')
  })

  it('başlık süre içinde gelmezse odak <main>e taşınır (sınırlı bekleme)', () => {
    const { menu, main } = shell()
    menu.focus()
    key()
    focusPageHeadingAfterTabChange('x')
    vi.advanceTimersByTime(FOCUS_DEADLINE_MS + FOCUS_POLL_MS)
    expect(document.activeElement).toBe(main)
  })

  it('açık pencere varken bekler, kapanınca başlığa odaklanır', () => {
    const { menu, page } = shell()
    const dlg = document.createElement('div')
    dlg.setAttribute('role', 'dialog')
    document.body.appendChild(dlg)
    menu.focus()
    key()
    focusPageHeadingAfterTabChange('x')
    page.innerHTML = '<h2>Sayfa</h2>'   // yeni sayfa pencere açıkken çizildi
    vi.advanceTimersByTime(FOCUS_POLL_MS * 4)
    expect(document.activeElement).toBe(menu)
    dlg.remove()
    vi.advanceTimersByTime(FOCUS_POLL_MS)
    expect(document.activeElement).toBe(page.querySelector('h2'))
  })

  it('sayfa odağı kendisi aldıysa (alan odağı) dokunulmaz', () => {
    const { menu, page } = shell()
    menu.focus()
    key()
    focusPageHeadingAfterTabChange('x')
    page.innerHTML = '<input id="f" /><h1 data-slot="page-title">Başlık</h1>'
    document.getElementById('f').focus()
    vi.advanceTimersByTime(FOCUS_POLL_MS)
    expect(document.activeElement.id).toBe('f')
  })

  it('sekme bu arada değiştiyse (isCurrent false) durur', () => {
    const { menu, page } = shell()
    menu.focus()
    key()
    focusPageHeadingAfterTabChange('a', { isCurrent: () => false })
    page.innerHTML = '<h1 data-slot="page-title">Başlık</h1>'
    vi.advanceTimersByTime(FOCUS_POLL_MS * 2)
    expect(document.activeElement).toBe(menu)
  })
})

describe('findPageHeading / focusMainContent / focusProgrammatically', () => {
  it('önce page-title, yoksa h1, yoksa h2; gizli olan atlanır', () => {
    const { page } = shell()
    page.innerHTML = '<div hidden><h1 data-slot="page-title">Gizli</h1></div><h2 id="b">İkinci</h2><h1 id="a">Bir</h1>'
    expect(findPageHeading(page).id).toBe('a')
    page.innerHTML = '<h2 id="b">İkinci</h2>'
    expect(findPageHeading(page).id).toBe('b')
  })

  it('İçeriğe geç: odak <main> içindeki sayfa gövdesine gelir (üst çubuk atlanır), adres değişmez, geçici tabindex kalıcı olmaz', () => {
    const { main, menu } = shell()
    const body = main.querySelector('.app-body')
    const before = window.location.href
    expect(focusMainContent()).toBe(true)
    expect(document.activeElement).toBe(body)
    expect(window.location.href).toBe(before)
    menu.focus()
    expect(body.hasAttribute('tabindex')).toBe(false)
  })

  it('İçeriğe geç: sayfa gövdesi yoksa <main>e odaklanır', () => {
    document.body.innerHTML = `<main id="${MAIN_CONTENT_ID}"><p>x</p></main>`
    expect(focusMainContent()).toBe(true)
    expect(document.activeElement.id).toBe(MAIN_CONTENT_ID)
  })

  it('kendi tabindex\'i olan öğeye dokunulmaz', () => {
    const { page } = shell()
    page.innerHTML = '<div id="t" tabindex="0">x</div>'
    const el = document.getElementById('t')
    expect(focusProgrammatically(el)).toBe(true)
    expect(el.getAttribute('tabindex')).toBe('0')
    expect(el.hasAttribute('data-focus-temp')).toBe(false)
  })
})
