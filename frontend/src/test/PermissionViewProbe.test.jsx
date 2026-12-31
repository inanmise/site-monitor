import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render } from '@testing-library/react'

const perms = { loaded: false, canView: () => false }
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => perms,
}))

import PermissionViewProbe from '../components/PermissionViewProbe.jsx'

describe('PermissionViewProbe (F5 — açılış sekmesi menü kuralını izler)', () => {
  beforeEach(() => {
    perms.loaded = false
    perms.canView = () => false
  })

  it('izinler okunmadan null, okununca kaynağın görüntüleme izni bildirilir', () => {
    const onChange = vi.fn()
    const { rerender } = render(<PermissionViewProbe resource="year_review.read" onChange={onChange} />)
    expect(onChange).toHaveBeenLastCalledWith(null)

    perms.loaded = true
    perms.canView = (key) => key === 'year_review.read'
    rerender(<PermissionViewProbe resource="year_review.read" onChange={onChange} />)
    expect(onChange).toHaveBeenLastCalledWith(true)

    perms.canView = () => false
    rerender(<PermissionViewProbe resource="year_review.read" onChange={onChange} />)
    expect(onChange).toHaveBeenLastCalledWith(false)
  })

  it('değer değişmedikçe yeniden bildirmez', () => {
    const onChange = vi.fn()
    perms.loaded = true
    perms.canView = () => true
    const { rerender } = render(<PermissionViewProbe resource="year_review.read" onChange={onChange} />)
    rerender(<PermissionViewProbe resource="year_review.read" onChange={onChange} />)
    rerender(<PermissionViewProbe resource="year_review.read" onChange={onChange} />)
    expect(onChange).toHaveBeenCalledTimes(1)
  })
})
