import { createContext } from 'react'

/**
 * "Son değiştiren" bağlamı (B): `{ keys, uiLang }` ya da null (okunmadı / eski sunucu / erişim yok → hiçbir satır çizilmez).
 * Değer yalnız yazarlar yeniden okununca değişir — yazarken alan bileşenleri bu yüzden yeniden çizilmez.
 */
export const FieldAuthorsContext = createContext(null)

/**
 * PO bölüm notları bağlamı (B): `{ bySection, sectionKeys, template, resolve, uiLang, canResolve, canAdd, readOnly,
 * busyId, onResolve, onRemove, onAdd }` ya da null (sağlayıcı yok — şablon düzenleyicisi; eski sunucu).
 */
export const ReviewNotesContext = createContext(null)

/** Rapor düzeyi araçlar (özet bandı + PO araç çubuğu) bağlamı; ReportReviewTools okur. */
export const ReviewToolsContext = createContext(null)
