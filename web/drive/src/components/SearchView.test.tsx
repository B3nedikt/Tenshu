import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const searchFiles = vi.fn()
const filesContaining = vi.fn()
const documentSearchStatus = vi.fn()
vi.mock('../lib/proxy', () => ({
  searchFiles: (q: string) => searchFiles(q),
  filesContaining: (q: string) => filesContaining(q),
  documentSearchStatus: () => documentSearchStatus(),
}))
vi.mock('./FileThumbnail', () => ({ FileThumbnail: () => null }))

const { SearchView } = await import('./SearchView')

function file(path: string) {
  return { path, size: 10, lastModified: 0, createdAt: 0, isFolder: false, itemCount: 0 }
}

function renderView(onOpenFolder = vi.fn()) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={client}>
      <SearchView onOpenFolder={onOpenFolder} />
    </QueryClientProvider>,
  )
  return onOpenFolder
}

beforeEach(() => {
  // ⚠ mockClear as well as mockResolvedValue: the fn is module-level and shared across tests,
  // so a call-count assertion otherwise counts its neighbours' calls.
  searchFiles.mockClear()
  searchFiles.mockResolvedValue([])
  filesContaining.mockReset()
  filesContaining.mockResolvedValue({ ok: true, hits: [] })
  documentSearchStatus.mockReset()
  documentSearchStatus.mockResolvedValue(idle)
})

const idle = { ok: true, loading: false, total: 0, done: 0, awaiting: 0, completed: true, failed: false, searchable: 3 }

describe('SearchView', () => {
  // ⚠ An empty query must not query at all. Each search is a full drive traverse proxy-side, so
  // "show everything until you type" would be the most expensive possible idle state.
  it('does not search until something is typed', async () => {
    renderView()
    expect(screen.getByText(/type to search/i)).toBeInTheDocument()
    await waitFor(() => expect(searchFiles).not.toHaveBeenCalled())
  })

  it('searches once typing settles and lists the hits', async () => {
    searchFiles.mockResolvedValue([file('/Photos/cat.jpg')])
    const user = userEvent.setup()
    renderView()
    await user.type(screen.getByRole('searchbox'), 'cat')
    expect(await screen.findByText('cat.jpg')).toBeInTheDocument()
    // The containing folder is what distinguishes two files of the same name.
    expect(screen.getByText(/\/Photos/)).toBeInTheDocument()
  })

  // ⚠ One traverse per burst of typing, not per keystroke.
  it('debounces — typing three characters searches once', async () => {
    const user = userEvent.setup()
    renderView()
    await user.type(screen.getByRole('searchbox'), 'abc')
    await waitFor(() => expect(searchFiles).toHaveBeenCalled())
    expect(searchFiles).toHaveBeenCalledTimes(1)
    expect(searchFiles).toHaveBeenCalledWith('abc')
  })

  // ⚠ Names the query. A bare "No results" reads as "your drive is empty" — the same correction
  // the native zero-state sweep made.
  it('says what found nothing', async () => {
    const user = userEvent.setup()
    renderView()
    await user.type(screen.getByRole('searchbox'), 'zzz')
    expect(await screen.findByText(/nothing matches/i)).toBeInTheDocument()
    expect(screen.getByText(/zzz/)).toBeInTheDocument()
  })

  it('opens the containing folder for a file hit', async () => {
    searchFiles.mockResolvedValue([file('/Photos/cat.jpg')])
    const user = userEvent.setup()
    const onOpenFolder = renderView()
    await user.type(screen.getByRole('searchbox'), 'cat')
    await user.click(await screen.findByRole('button', { name: /cat\.jpg/i }))
    expect(onOpenFolder).toHaveBeenCalledWith('/Photos')
  })

  // drive-content-search.md §27: the files whose TEXT holds the words, from what other devices published.
  describe('documents that mention this', () => {
    it('lists a file found by a word inside it, with the passage that matched', async () => {
      filesContaining.mockResolvedValue({
        ok: true,
        hits: [{ path: '/Letters/orders.pdf', snippet: 'confirm the marmalade order for Friday', source: 'textLayer' }],
      })
      const user = userEvent.setup()
      const onOpenFolder = renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText('Documents that mention this')).toBeInTheDocument()
      expect(screen.getByText('orders.pdf')).toBeInTheDocument()
      expect(screen.getByText(/marmalade order for Friday/)).toBeInTheDocument()
      await user.click(screen.getByRole('button', { name: /orders\.pdf/ }))
      expect(onOpenFolder).toHaveBeenCalledWith('/Letters')
    })

    // ⚠⚠ Switched off is said as switched off: read as "nothing matched", it lies.
    it('says the search is switched off, and where to turn it on', async () => {
      filesContaining.mockResolvedValue({ ok: false, error: { kind: 'unavailable', reason: 'noConsent' } })
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText(/switched off for this browser/)).toBeInTheDocument()
      expect(screen.getByText(/under Settings/)).toBeInTheDocument()
    })

    it('says nothing has reached this browser yet, rather than that nothing matched', async () => {
      filesContaining.mockResolvedValue({ ok: false, error: { kind: 'unavailable', reason: 'notIndexed' } })
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText(/No document text has reached this browser/)).toBeInTheDocument()
    })

    it('says a failed search failed', async () => {
      filesContaining.mockRejectedValue(new Error('gone'))
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText(/didn't work this time/)).toBeInTheDocument()
    })

    it('says how many documents are still loading', async () => {
      documentSearchStatus.mockResolvedValue({ ...idle, loading: true, total: 40, done: 15, completed: false })
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText(/25 documents are still loading/)).toBeInTheDocument()
    })

    // ⚠⚠ An index that holds less than the library must not read as "nothing matched".
    it.each<[string, object, RegExp]>([
      ['failed to load', { failed: true, completed: false }, /Not every document loaded into this browser/],
      ['text still awaited', { awaiting: 2 }, /The text of 2 documents couldn't be fetched right now/],
      ['a load that did not reach the end', { completed: false }, /Not every document has been read into this browser yet/],
    ])('says the index is incomplete when it %s', async (_what, status, line) => {
      documentSearchStatus.mockResolvedValue({ ...idle, ...status })
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText(line)).toBeInTheDocument()
      expect(screen.getByText('Documents that mention this')).toBeInTheDocument()
    })

    it('says nothing more for a complete index with no match', async () => {
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      await waitFor(() => expect(filesContaining).toHaveBeenCalled())
      await waitFor(() => expect(documentSearchStatus).toHaveBeenCalled())
      expect(screen.queryByText('Documents that mention this')).not.toBeInTheDocument()
    })

    // A file already listed by its name is not listed again below.
    it('does not list a file twice', async () => {
      searchFiles.mockResolvedValue([file('/marmalade.txt')])
      filesContaining.mockResolvedValue({ ok: true, hits: [{ path: '/marmalade.txt', snippet: 'marmalade', source: 'textLayer' }] })
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'marmalade')
      expect(await screen.findByText('marmalade.txt')).toBeInTheDocument()
      await waitFor(() => expect(filesContaining).toHaveBeenCalled())
      expect(screen.queryByText('Documents that mention this')).not.toBeInTheDocument()
    })

    // The index keeps no word shorter than three characters: a shorter query asks nothing.
    it('does not search inside documents for a query of short words', async () => {
      const user = userEvent.setup()
      renderView()
      await user.type(screen.getByRole('searchbox'), 'ab')
      await waitFor(() => expect(searchFiles).toHaveBeenCalledWith('ab'))
      expect(filesContaining).not.toHaveBeenCalled()
    })
  })
})
