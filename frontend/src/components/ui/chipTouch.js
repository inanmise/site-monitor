/**
 * Küçük tıklanabilir çiplerin (grup / etiket) dokunmatik vuruş alanı — 2026-12-25 mweb incelemesi.
 *
 * Çip dokunmatikte en az 28 px boyundadır; görünmez `::after` onu ORTALANMIŞ 40 px'e büyütür (üstte ve altta 6'şar px
 * taşar). Eski `after:-inset-y-2.5` ~19 px'lik çipte 39 px'te kalıyor, ~22 px'lik çipte 10 px taşıp sarılan ikinci çip
 * satırına, üstteki alan adı bağlantısına ya da kart başlığına biniyordu (bağlantının alt kenarına dokunan kullanıcı
 * etiket süzgecini açıyordu).
 *
 * Kurallar (gate `e2e/mweb-touch-review.spec.js` "çip vuruş alanı"):
 *  - Sarılan çip satırları arasında dokunmatikte 12 px boşluk: `CHIP_ROW_TOUCH_GAP` → satır adımı 28 + 12 = 40 px,
 *    vuruş alanları birbirine değer, binmez.
 *  - Komşu hedef (bağlantı, başlık, düğme) çip satırından en az 6 px uzakta durmalı (dokunmatikte açılan boşluk).
 *  - İnce imleçte (fare) hiçbiri uygulanmaz — masaüstü düzeni aynen kalır.
 */
export const CHIP_TOUCH_HIT = 'relative pointer-coarse:min-h-7 pointer-coarse:after:absolute pointer-coarse:after:inset-x-0 pointer-coarse:after:top-1/2 pointer-coarse:after:-mt-5 pointer-coarse:after:h-10'

/** Çiplerin sarıldığı satırın dokunmatik satır aralığı (`CHIP_TOUCH_HIT` ile birlikte kullanılır). */
export const CHIP_ROW_TOUCH_GAP = 'pointer-coarse:gap-y-3'
