import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { renderHook, act } from '@testing-library/react'
import { useServerNow } from '../components/oncallroutine/routineUi.jsx'
import { restoreRealTimers } from './helpers/fakeTimers.js'

/**
 * Nöbet Rutinleri — `useServerNow`: canlı sunucu saati yalnız sekme görünürken tıklar (gizli sekmede gün sayfasının
 * tamamı her turda boşa yeniden çiziliyordu); görünür olunca saat hemen güncellenir ve tıklama yeniden başlar.
 */
let hidden = false
const setHidden = (v) => {
  hidden = v
  act(() => { document.dispatchEvent(new Event('visibilitychange')) })
}

beforeEach(() => {
  hidden = false
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2026-11-26T10:00:00Z'))
})
afterEach(() => {
  restoreRealTimers()
  delete document.hidden
})

const CLOCK = { offsetMs: 0, known: true }

describe('useServerNow', () => {
  it('görünür sekmede her tickMs\'de güncellenir', () => {
    const { result } = renderHook(() => useServerNow(CLOCK, 1000))
    const first = result.current
    act(() => { vi.advanceTimersByTime(1000) })
    expect(result.current).toBe(first + 1000)
    act(() => { vi.advanceTimersByTime(3000) })
    expect(result.current).toBe(first + 4000)
    expect(vi.getTimerCount()).toBe(1)
  })

  it('gizli sekmede tıklamaz (yeniden çizim yok); görünür olunca hemen güncellenir ve yeniden tıklar', () => {
    let renders = 0
    const { result } = renderHook(() => { renders++; return useServerNow(CLOCK, 1000) })
    const first = result.current
    setHidden(true)
    const rendersHidden = renders
    act(() => { vi.advanceTimersByTime(10_000) })
    expect(renders).toBe(rendersHidden)          // gizliyken hiç yeniden çizim yok
    expect(result.current).toBe(first)
    expect(vi.getTimerCount()).toBe(0)           // zamanlayıcı kurulu değil
    setHidden(false)
    expect(result.current).toBe(first + 10_000)  // dönüşte saat hemen güncel
    act(() => { vi.advanceTimersByTime(1000) })
    expect(result.current).toBe(first + 11_000)
  })

  it('gizli sekmede açılırsa tıklama görünür olana dek başlamaz; kaldırılınca dinleyici ve zamanlayıcı temizlenir', () => {
    hidden = true
    const add = vi.spyOn(document, 'addEventListener')
    const remove = vi.spyOn(document, 'removeEventListener')
    let renders = 0
    const { result, unmount } = renderHook(() => { renders++; return useServerNow(CLOCK, 1000) })
    const settled = renders
    act(() => { vi.advanceTimersByTime(5000) })
    expect(renders).toBe(settled)
    expect(vi.getTimerCount()).toBe(0)
    setHidden(false)
    expect(result.current).toBe(Date.parse('2026-11-26T10:00:05Z'))
    expect(vi.getTimerCount()).toBe(1)
    unmount()
    expect(vi.getTimerCount()).toBe(0)
    const handler = add.mock.calls.find(([type]) => type === 'visibilitychange')?.[1]
    expect(handler).toBeTypeOf('function')
    expect(remove).toHaveBeenCalledWith('visibilitychange', handler)
    add.mockRestore()
    remove.mockRestore()
  })
})
