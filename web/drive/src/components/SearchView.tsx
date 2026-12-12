import { useEffect, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { documentSearchStatus, filesContaining, searchFiles, type FilesContainingResult } from '../lib/proxy'
import { queryKeys } from '../lib/queryKeys'
import { basename, formatBytes, formatDate, isFolder, parentDir } from '../lib/paths'
import { FileThumbnail } from './FileThumbnail'

// W4: search, as native has it.
//
// ⚠ Debounced rather than searched-per-keystroke: each query is a full `traverse()` of the drive
// proxy-side (the same trade native made — an index only pays above ~10k–50k files). 250ms is
// below the threshold where typing feels laggy and well above a keystroke.
const DEBOUNCE_MS = 250

export function SearchView({ onOpenFolder }: { onOpenFolder: (path: string) => void }) {
  const { t } = useTranslation()
  const [input, setInput] = useState('')
  const [needle, setNeedle] = useState('')

  // Debounce without a library: a timer per keystroke, cleared by the next.
  useDebounced(input, DEBOUNCE_MS, setNeedle)

  const trimmed = needle.trim()
  const { data, isFetching } = useQuery({
    queryKey: queryKeys.search(trimmed),
    queryFn: () => searchFiles(trimmed),
    // ⚠ Skipped entirely for an empty needle rather than relying on the SDK's empty-array
    // short-circuit — no query, no request, no spinner.
    enabled: trimmed.length > 0,
  })

  const results = data ?? []
  const byName = new Set(results.map((entry) => entry.path))

  return (
    <div>
      <input
        type="search"
        value={input}
        onChange={(e) => setInput(e.target.value)}
        placeholder={t('search.placeholder')}
        aria-label={t('search.placeholder')}
        className="w-full rounded-lg border border-line px-3 py-2 text-sm outline-none focus:border-line-strong"
      />

      {trimmed.length === 0 ? (
        <p className="mt-6 text-center text-sm text-text-3">{t('search.prompt')}</p>
      ) : isFetching && results.length === 0 ? (
        <p className="mt-6 text-center text-sm text-text-3">{t('search.searching')}</p>
      ) : results.length === 0 ? (
        // ⚠ Names the query. "No results" alone reads as "your drive is empty" — native's
        // zero states make the same distinction.
        <p className="mt-6 text-center text-sm text-text-3">
          {t('search.noMatches', { query: trimmed })}
        </p>
      ) : (
        <ul className="mt-3 divide-y divide-line rounded-xl border border-line">
          {results.map((entry) => (
            <li key={entry.path}>
              <button
                type="button"
                onClick={() => onOpenFolder(isFolder(entry) ? entry.path : parentDir(entry.path))}
                className="flex w-full min-w-0 items-center gap-3 px-3 py-3 text-left hover:bg-surface"
              >
                <FileThumbnail path={entry.path} name={basename(entry.path)} />
                <span className="min-w-0 flex-1">
                  <span className="block truncate text-sm text-text">{basename(entry.path)}</span>
                  {/* The folder is the point of a search result — without it two files with the
                      same name are indistinguishable. */}
                  <span className="block truncate text-xs text-text-3">
                    {parentDir(entry.path)}
                    {!isFolder(entry) &&
                      ` · ${[formatBytes(entry.size), formatDate(entry.lastModified)]
                        .filter(Boolean)
                        .join(' · ')}`}
                  </span>
                </span>
              </button>
            </li>
          ))}
        </ul>
      )}

      {/* ⚠ After the name search settles: a file it lists is left out below, so earlier a hit
          would show here and then vanish. */}
      {searchableInsideDocuments(trimmed) && data !== undefined && (
        <DocumentsSection query={trimmed} shownByName={byName} onOpenFolder={onOpenFolder} />
      )}
    </div>
  )
}

// Native's `MIN_TERM_CHARS`: the index keeps no shorter word, so a shorter query would only ever
// read "queryTooShort". ⚠ Code points, not UTF-16 units.
const MIN_TERM_CHARS = 3

function searchableInsideDocuments(query: string): boolean {
  return query.split(/\s+/).some((word) => [...word].length >= MIN_TERM_CHARS)
}

// How often the loading line is re-read while the browser's index fills (drive-content-search.md
// §27, CS6-D4). ⚠ Only while it says it is loading: an idle page asks nothing.
const STATUS_POLL_MS = 1500

// "Documents that mention this" (drive-content-search.md §27, CS-6a): the files whose text holds
// the words, found in the text the realm's other devices published. ⚠⚠ Every reason it cannot
// answer is said as that reason, never as "nothing matched" (native's rule).
function DocumentsSection({
  query,
  shownByName,
  onOpenFolder,
}: {
  query: string
  shownByName: ReadonlySet<string>
  onOpenFolder: (path: string) => void
}) {
  const { t } = useTranslation()
  const queryClient = useQueryClient()
  const status = useQuery({
    queryKey: queryKeys.documentStatus(),
    queryFn: () => documentSearchStatus(),
    refetchInterval: (q) => (q.state.data?.ok && q.state.data.loading ? STATUS_POLL_MS : false),
  })
  const loading = status.data?.ok && status.data.loading ? Math.max(0, status.data.total - status.data.done) : 0
  const found = useQuery({
    // ⚠ The loading count is part of the key: each batch the index takes in asks again, so a
    // search typed while it loads fills in as the documents arrive.
    queryKey: [...queryKeys.filesContaining(query), loading],
    queryFn: async () => {
      const result = await filesContaining(query)
      // ⚠ The search asks the index to load what is new: read whether it is loading now.
      void queryClient.invalidateQueries({ queryKey: queryKeys.documentStatus() })
      return result
    },
    // Keeps the hits on screen while the same search is asked again; never another query's.
    placeholderData: (previous, previousQuery) => (previousQuery?.queryKey[1] === query ? previous : undefined),
  })
  const line = unavailableLine(found.data, found.isError)
  // ⚠ A file already listed by its name is not listed twice.
  const hits = found.data?.ok ? found.data.hits.filter((hit) => !shownByName.has(hit.path)) : []
  // ⚠⚠ An index that holds less than the library is said, never left to read as "nothing matched".
  const incomplete = loading === 0 && status.data?.ok ? incompleteLine(status.data) : null
  if (!line && hits.length === 0 && loading === 0 && !incomplete) return null

  return (
    <section className="mt-6" aria-label={t('search.documentsHeader')}>
      <h2 className="mb-2 text-xs font-semibold uppercase tracking-wide text-text-3">{t('search.documentsHeader')}</h2>
      {line ? (
        <p className="text-sm text-text-3">{t(line)}</p>
      ) : (
        <>
          {hits.length > 0 && (
            <ul className="divide-y divide-line rounded-xl border border-line">
              {hits.map((hit) => (
                <li key={hit.path}>
                  <button
                    type="button"
                    onClick={() => onOpenFolder(parentDir(hit.path))}
                    className="flex w-full min-w-0 items-center gap-3 px-3 py-3 text-left hover:bg-surface"
                  >
                    <FileThumbnail path={hit.path} name={basename(hit.path)} />
                    <span className="min-w-0 flex-1">
                      <span className="block truncate text-sm text-text">{basename(hit.path)}</span>
                      {/* The passage is the point: it says why this file was found. */}
                      <span className="block truncate text-xs text-text-3">{hit.snippet}</span>
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          )}
          {loading > 0 && <p className="mt-2 text-xs text-text-3">{t('search.documentsLoading', { count: loading })}</p>}
          {incomplete && <p className="mt-2 text-xs text-text-3">{t(incomplete.key, incomplete.values)}</p>}
        </>
      )}
    </section>
  )
}

function incompleteLine(status: {
  readonly failed: boolean
  readonly awaiting: number
  readonly completed: boolean
}): { key: string; values?: Record<string, number> } | null {
  if (status.failed) return { key: 'search.documentsLoadFailed' }
  if (status.awaiting > 0) return { key: 'search.documentsAwaiting', values: { count: status.awaiting } }
  if (!status.completed) return { key: 'search.documentsIncomplete' }
  return null
}

function unavailableLine(result: FilesContainingResult | undefined, failed: boolean): string | null {
  if (failed) return 'search.documentsFailed'
  if (!result || result.ok) return null
  if (result.error.kind !== 'unavailable') return 'search.documentsFailed'
  switch (result.error.reason) {
    case 'noConsent':
      return 'search.documentsOff'
    case 'notIndexed':
      return 'search.documentsNotIndexed'
    // ⚠ A query of short words alone is no failure: there is simply nothing to say.
    case 'queryTooShort':
      return null
    default:
      return 'search.documentsUnavailable'
  }
}

// ⚠ The cleanup is the point: the timer must be torn down on every keystroke, or a burst of
// typing fires one full drive traverse per character.
function useDebounced(value: string, ms: number, onSettled: (v: string) => void) {
  useEffect(() => {
    const t = setTimeout(() => onSettled(value), ms)
    return () => clearTimeout(t)
  }, [value, ms, onSettled])
}
