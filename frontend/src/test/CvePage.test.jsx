import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen } from './test-utils'
import CvePage from '../components/CvePage.jsx'
import { api } from '../api/client'

vi.mock('../api/client', async (orig) => {
  const real = await orig()
  return { ...real, api: { ...real.api, cve: { overview: vi.fn(), addProduct: vi.fn(), deleteProduct: vi.fn() } } }
})

const base = {
  success: true, can_manage: false, sync_failed: false, synced_until: null,
  products: [{ id: 1, name: 'nginx' }],
  alerts: [{ id: 7, cve_id: 'CVE-2026-0001', product: 'nginx', score: 9.8, description: 'RCE', email_status: 'SENT', published_at: null }],
}

describe('CvePage', () => {
  beforeEach(() => { api.cve.overview.mockResolvedValue(base) })

  it('lists matching CVEs with score and NVD link', async () => {
    render(<CvePage />)
    expect(await screen.findByRole('link', { name: 'CVE-2026-0001' }))
      .toHaveAttribute('href', 'https://nvd.nist.gov/vuln/detail/CVE-2026-0001')
    expect(screen.getByText('CVSS 9.8')).toBeInTheDocument()
  })

  it('hides product management from non-admins', async () => {
    render(<CvePage />)
    await screen.findByRole('link')
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
  })

  it('does not show an empty state when loading fails', async () => {
    api.cve.overview.mockRejectedValue(new Error('x'))
    render(<CvePage />)
    expect(await screen.findByText(/Could not load the CVE list|CVE listesi yüklenemedi/)).toBeInTheDocument()
    expect(screen.queryByText(/No matching|No product/)).not.toBeInTheDocument()
  })
})
