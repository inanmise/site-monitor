import { createContext, useContext } from 'react'

/**
 * Pano düzeyi ayarların kutulara taşınması (P-C, 2026-12-24). Sağlayıcı Kişisel Panom sayfası (ızgara + TV); sağlayıcı
 * yoksa (kutu tek başına çizildiğinde, testlerde) bugünkü davranış: kutuya göre dönem, 60 sn yoklama.
 *
 * - `DashRangeContext`: pano zaman aralığı (`'24h'` | `'7d'`) ya da null (kutuya göre). Yalnız mevcut ucu aralık alan kutular
 *   okur (dashSettingsModel.RANGE_TYPES).
 * - `DashPollContext`: kutu yoklama aralığı (ms); useWidgetData ve kutunun "bayat veri" eşiği okur.
 */
export const DashRangeContext = createContext(null)
export const DashPollContext = createContext(null)

export function useDashRange() { return useContext(DashRangeContext) }
export function useDashPollMs() { return useContext(DashPollContext) }
