import { hasOpenDialog } from '../components/techerror/capture/panelWindow.js'

/**
 * Erişilebilir sayfa geçişi (D3 paketi, 2026-12-03, öneri 14): klavye / ekran okuyucu kullanıcısı menüden sekme
 * değiştirince odak menüde KALMAZ, yeni sayfanın başlığına gelir (WCAG 2.4.3 odak sırası). Fareyle / dokunarak gelen
 * kullanıcıda odak hiç oynatılmaz (görsel davranış birebir eski).
 *
 * <p>Kural (`App.handleTabChange` gerçek sekme değişiminde çağırır; aynı sekmede param değişimi ve tarayıcı Geri / İleri
 * ÇAĞIRMAZ):
 *  - Son kullanıcı girişi KLAVYE olmalı ve en çok {@link KEYBOARD_RECENT_MS} önce gelmiş olmalı (`installInputModality`
 *    belge düzeyinde keydown / pointerdown dinler). Fare / dokunma daha yeniyse hiçbir şey yapılmaz.
 *  - Yeni sayfa tembel parça olabilir: başlık {@link FOCUS_DEADLINE_MS} içinde {@link FOCUS_POLL_MS} aralıkla aranır
 *    (sınırlı döngü). Aranan: `<main>` içindeki sayfa gövdesinde (`.app-body`) `[data-slot="page-title"]`, yoksa ilk
 *    `h1`, yoksa ilk `h2`. Değişimden ÖNCE ekranda olan eski başlık sayılmaz.
 *  - Sayfa odağı KENDİSİ aldıysa (derin bağlantı penceresi, alan odağı — odak sayfa gövdesinde) dokunulmaz; açık bir
 *    pencere (dialog) varsa beklenir (telefon çekmecesi kapanırken, komut paleti kapanırken).
 *  - Bekleme sırasında fare / dokunma gelirse, başka bir sekme değişimi başlarsa ya da süre dolarsa durur. Süre dolup
 *    başlık hiç bulunamadıysa odak `<main>`'e taşınır (bölge okunur).
 *  - Odak alan öğe tabindex taşımıyorsa GEÇİCİ `tabindex="-1"` alır ve odaktan çıkınca geri silinir — kalıcı tabindex
 *    sayfadaki boş bir yere tıklayınca odağı o öğeye taşırdı ("odak serbest mi" kuralına bakan bileşenleri bozardı).
 */
export const KEYBOARD_RECENT_MS = 1500
export const FOCUS_POLL_MS = 50
export const FOCUS_DEADLINE_MS = 3000
export const MAIN_CONTENT_ID = 'main-content'

let lastKeyAt = 0
let lastPointerAt = 0
let pending = null
let installed = 0

const now = () => Date.now()

function onKey(e) {
  // Yalnız değiştirici tuş (Shift / Ctrl / Alt / Meta) "klavyeyle geldi" sayılmaz
  if (e?.key === 'Shift' || e?.key === 'Control' || e?.key === 'Alt' || e?.key === 'Meta') return
  lastKeyAt = now()
}
function onPointer() { lastPointerAt = now() }

/** Belge düzeyinde giriş türü izleyicisi; App açılışta bir kez kurar. Dönen işlev kaldırır (iç içe kurulum sayılır). */
export function installInputModality(doc = globalThis.document) {
  if (!doc?.addEventListener) return () => {}
  installed += 1
  if (installed === 1) {
    doc.addEventListener('keydown', onKey, true)
    doc.addEventListener('pointerdown', onPointer, true)
    doc.addEventListener('mousedown', onPointer, true)
    doc.addEventListener('touchstart', onPointer, true)
  }
  let done = false
  return () => {
    if (done) return
    done = true
    installed = Math.max(0, installed - 1)
    if (installed === 0) {
      doc.removeEventListener('keydown', onKey, true)
      doc.removeEventListener('pointerdown', onPointer, true)
      doc.removeEventListener('mousedown', onPointer, true)
      doc.removeEventListener('touchstart', onPointer, true)
    }
  }
}

/** Son giriş klavyeyle mi ve yakın zamanda mı geldi? (Test için zaman verilebilir.) */
export function cameFromKeyboard(at = now()) {
  return lastKeyAt > 0 && lastKeyAt >= lastPointerAt && at - lastKeyAt <= KEYBOARD_RECENT_MS
}

/** Test yardımcısı: izleyici durumunu sıfırlar ve bekleyen odak isteğini iptal eder. */
export function resetPageFocusForTests() {
  lastKeyAt = 0
  lastPointerAt = 0
  cancelPendingPageFocus()
}

export function cancelPendingPageFocus() {
  if (pending) { clearTimeout(pending.timer); pending = null }
}

/**
 * Öğeye programla odak: tabindex yoksa geçici `-1` verilir, odaktan çıkınca silinir. Kaydırma yapılmaz (sekme değişimi
 * sayfayı zaten başa aldı). Odak gerçekten geldiyse true.
 */
export function focusProgrammatically(el) {
  if (!el || typeof el.focus !== 'function') return false
  if (!el.hasAttribute('tabindex')) {
    el.setAttribute('tabindex', '-1')
    el.setAttribute('data-focus-temp', '')
    const cleanup = () => {
      el.removeAttribute('data-focus-temp')
      if (el.getAttribute('tabindex') === '-1') el.removeAttribute('tabindex')
    }
    el.addEventListener('blur', cleanup, { once: true })
  }
  try { el.focus({ preventScroll: true }) } catch { el.focus() }
  return el.ownerDocument?.activeElement === el
}

/** Ana bölge (`<main id="main-content">`) ve içindeki sayfa gövdesi. */
function regions(doc) {
  const main = doc.getElementById(MAIN_CONTENT_ID)
  if (!main) return { main: null, body: null }
  return { main, body: main.querySelector('.app-body') || main }
}

/** Sayfa gövdesindeki başlık: önce `page-title`, sonra ilk h1, sonra ilk h2 (eski başlık hariç). */
export function findPageHeading(body, exclude = null) {
  if (!body) return null
  const pick = (sel) => {
    for (const el of body.querySelectorAll(sel)) {
      if (el === exclude) continue
      if (el.hidden || el.closest('[hidden]')) continue
      return el
    }
    return null
  }
  return pick('[data-slot="page-title"]') || pick('h1') || pick('h2')
}

/**
 * Sekme değişiminden sonra (yalnız klavyeyle gelindiyse) odağı yeni sayfanın başlığına taşır. Dönen değer: istek
 * kuruldu mu (test ve teşhis için). `isCurrent(tab)` verilirse sekme bu arada değiştiyse durur.
 */
export function focusPageHeadingAfterTabChange(tab, { doc = globalThis.document, isCurrent = null } = {}) {
  cancelPendingPageFocus()
  if (!doc || !cameFromKeyboard()) return false
  const startedAt = now()
  const { body: oldBody } = regions(doc)
  const oldHeading = findPageHeading(oldBody)
  const req = { timer: null }
  pending = req
  const stop = () => { if (pending === req) pending = null }
  const tick = () => {
    if (pending !== req) return
    if (lastPointerAt > startedAt) { stop(); return }
    if (isCurrent && !isCurrent(tab)) { stop(); return }
    const { main, body } = regions(doc)
    if (!main) { stop(); return }
    const active = doc.activeElement
    // Sayfa odağı kendisi aldı (alan odağı, derin bağlantı): dokunma
    if (active && active !== body && body.contains(active)) { stop(); return }
    const expired = now() - startedAt >= FOCUS_DEADLINE_MS
    if (hasOpenDialog(doc)) {
      if (expired) { stop(); return }
      req.timer = setTimeout(tick, FOCUS_POLL_MS)
      return
    }
    const heading = findPageHeading(body, oldHeading && oldHeading.isConnected ? oldHeading : null)
    if (heading) { focusProgrammatically(heading); stop(); return }
    if (expired) { focusProgrammatically(main); stop(); return }
    req.timer = setTimeout(tick, FOCUS_POLL_MS)
  }
  req.timer = setTimeout(tick, FOCUS_POLL_MS)
  return true
}

/**
 * "İçeriğe geç" bağlantısının işi: odak `<main>` içindeki SAYFA GÖVDESİNE (`.app-body`; yoksa `<main>`) taşınır — adres
 * çubuğuna `#` yazılmaz. `<main>`'in kendisi değil: telefon üst çubuğu (menü düğmesi) ve yardım düğmesi `<main>` içinde
 * gövdeden önce gelir; odak `<main>`'de kalsaydı bir sonraki Tab yine menü düğmesine giderdi.
 */
export function focusMainContent(doc = globalThis.document) {
  cancelPendingPageFocus()
  const { body } = regions(doc)
  if (!body) return false
  return focusProgrammatically(body)
}
