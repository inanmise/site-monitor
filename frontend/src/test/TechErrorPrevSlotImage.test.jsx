import { describe, it, expect, vi } from 'vitest'
import { renderHook, act } from '@testing-library/react'
import { usePrevSlotImage } from '../components/techerror/ImageFill.jsx'

/**
 * Yuvanın "Geçen ay" görünümü (C3) — inceleme 2026-12-25: geçen ayın kaynağı (rapor) değişirken süren ESKİ okuma geç
 * gelirse sonucu yazılmaz; yeni kaynak açılınca kendi raporunu okur (eski raporun görseli "geçen ay" diye gösterilmez).
 */
function deferred() {
  let resolve
  const promise = new Promise((r) => { resolve = r })
  return { promise, resolve }
}

describe('usePrevSlotImage', () => {
  it('kaynak değişince süren eski okumanın geç yanıtı yazılmaz; açılınca yeni kaynak okunur', async () => {
    const oldRead = deferred()
    const prevA = { id: 7, load: vi.fn(() => oldRead.promise) }
    const prevB = { id: 8, load: vi.fn(async () => ({ images: [{ id: 81, slot_id: 'monthly-tx', file_name: 'b.png' }] })) }
    const { result, rerender } = renderHook(({ prev }) => usePrevSlotImage(prev, 'monthly-tx'), { initialProps: { prev: prevA } })

    act(() => { result.current.toggle() })
    expect(prevA.load).toHaveBeenCalledTimes(1)
    expect(result.current.state.status).toBe('loading')

    // Kaynak değişti (ör. arada geçen ayın raporu açıldı): görünüm kapanır, sonuç bırakılır
    rerender({ prev: prevB })
    expect(result.current.on).toBe(false)
    expect(result.current.state.status).toBe('idle')

    // Eski okuma ŞİMDİ gelir: yazılmaz
    await act(async () => { oldRead.resolve({ images: [{ id: 71, slot_id: 'monthly-tx', file_name: 'a.png' }] }) })
    expect(result.current.state.status).toBe('idle')
    expect(result.current.state.image).toBeNull()

    // Açılınca yeni kaynağın raporu okunur ve onun görseli gösterilir
    await act(async () => { result.current.toggle() })
    expect(prevB.load).toHaveBeenCalledTimes(1)
    expect(result.current.on).toBe(true)
    expect(result.current.state.status).toBe('ok')
    expect(result.current.state.image?.id).toBe(81)
  })
})
