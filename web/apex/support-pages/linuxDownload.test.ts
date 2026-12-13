// @vitest-environment node
//
// The Linux download pages (linuxDownload.ts; desktop-linux-port.md §5.1, §13.5, §15). Pins: rendered from
// the committed store/linux-release.json at build time; "not available yet" (no commands, no key) without
// it or for an app it does not list; a malformed file fails the build; and the guide says what the design
// requires (the keyring under /etc/apt/keyrings/ and the source in sources.list.d, one block of commands,
// the fingerprint in groups of four, trusted for this repository only, the three uninstall steps).
//
// ⚠ Every build here uses its own temporary store directory, so these tests do not change meaning
// with each release the publish step commits.
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { APEX_DIR, buildSupportSite } from './generate.ts'
import { loadSupportChrome } from './loadChrome.ts'
import { LINUX_APPS, LINUX_DOWNLOAD, LINUX_RELEASE_FILE, loadLinuxRelease } from './linuxDownload.ts'
import { WINDOWS_APPS } from './windowsDownload.ts'

const chrome = await loadSupportChrome('test')

const HEX = (c: string) => c.repeat(64)
const FINGERPRINT = 'A234D3C4565D7FEB67AB52783DE63AE660075929'
const REPO = 'https://releases.tenshu.app/apt'
const pkg = (app: string, architecture = 'amd64', bytes = 142_000_000, extra: Record<string, unknown> = {}) => ({
  name: `tenshu-${app}`,
  architecture,
  version: '1.0.5',
  bytes,
  sha256: HEX('a'),
  ...extra,
})
// The shape the publish step writes (schema 1).
const release = (packages: unknown[], extra: Record<string, unknown> = {}) => ({
  schema: 1,
  version: '1.0.5',
  published: '2026-12-01',
  repository: REPO,
  suite: 'stable',
  component: 'main',
  architectures: ['amd64', 'arm64'],
  keyring: { url: `${REPO}/tenshu-archive-keyring.gpg`, sha256: HEX('b'), fingerprint: FINGERPRINT },
  sources: { url: `${REPO}/tenshu.sources`, sha256: HEX('c') },
  packages,
  ...extra,
})
const both = (app: string, amd = 142_000_000, arm = 130_000_000) => [pkg(app, 'amd64', amd), pkg(app, 'arm64', arm)]

async function withRelease<T>(content: unknown | undefined, run: (dir: string) => Promise<T> | T): Promise<T> {
  const dir = mkdtempSync(join(tmpdir(), 'linux-release-'))
  try {
    if (content !== undefined) writeFileSync(join(dir, LINUX_RELEASE_FILE), typeof content === 'string' ? content : JSON.stringify(content))
    return await run(dir)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
}

const fileOf = (files: readonly { file: string; content: string }[], name: string) => {
  const f = files.find((x) => x.file === name)
  if (!f) throw new Error(`no ${name}`)
  return f.content
}
const article = (html: string) => html.slice(html.indexOf('<article'), html.indexOf('</article>'))
const unescape = (html: string) => html.replaceAll('&gt;', '>').replaceAll('&lt;', '<').replaceAll('&quot;', '"').replaceAll('&amp;', '&')
const commandsOf = (body: string) => unescape(/<pre[^>]*data-install-commands><code>([\s\S]*?)<\/code><\/pre>/.exec(body)?.[1] ?? '')
const repositoryOf = (body: string) => unescape(/<pre[^>]*data-repository-commands><code>([\s\S]*?)<\/code><\/pre>/.exec(body)?.[1] ?? '')

describe('Linux download pages', () => {
  it('without a release file: every app and language is built, says "not available yet", and gives no commands or key', async () => {
    const site = await withRelease(undefined, (dir) => buildSupportSite({ chrome, storeDir: dir }))
    for (const app of LINUX_APPS) {
      for (const lang of ['en', 'de', 'fr']) {
        const html = fileOf(site.files, `apps/${app}/download/linux/${lang}/index.html`)
        const body = article(html)
        expect(html, `${app} ${lang}`).toContain(`<link rel="canonical" href="https://tenshu.app/apps/${app}/download/linux/${lang}">`)
        expect(html).toContain(`<link rel="alternate" hreflang="x-default" href="https://tenshu.app/apps/${app}/download/linux">`)
        expect(body, `${app} ${lang}`).toContain(`data-apt-unavailable="${app}"`)
        expect(body).toContain(LINUX_DOWNLOAD[lang]!.notYet)
        expect(body).toContain('data-commands-unavailable')
        expect(body).not.toMatch(/data-install-commands|data-fingerprint|releases\.tenshu\.app|apt install/)
        // How to uninstall stays: it is true whatever is published.
        expect(body).toContain('sudo apt remove tenshu-control')
      }
    }
    // The neutral URL lists the languages.
    expect(fileOf(site.files, 'apps/drive/download/linux/index.html')).toContain('href="/apps/drive/download/linux/de"')
  })

  it('with a release: the repository first, the key checked before anything is installed, then the install, the sizes with Control, and what to remove', async () => {
    const site = await withRelease(release([...both('control'), ...both('drive', 60_000_000, 55_000_000)]), (dir) =>
      buildSupportSite({ chrome, storeDir: dir }),
    )
    const drive = article(fileOf(site.files, 'apps/drive/download/linux/en/index.html'))
    expect(repositoryOf(drive)).toBe(
      [
        'sudo install -d -m 755 /etc/apt/keyrings',
        `sudo curl -fsSL -o /etc/apt/keyrings/tenshu-archive-keyring.gpg ${REPO}/tenshu-archive-keyring.gpg`,
        `sudo curl -fsSL -o /etc/apt/sources.list.d/tenshu.sources ${REPO}/tenshu.sources`,
        'sudo chmod 644 /etc/apt/keyrings/tenshu-archive-keyring.gpg /etc/apt/sources.list.d/tenshu.sources',
      ].join('\n'),
    )
    expect(commandsOf(drive)).toBe(['sudo apt update', 'sudo apt install tenshu-archive-keyring tenshu-drive'].join('\n'))
    expect(drive).toContain('This installs Tenshu Drive and Tenshu Control. Control holds your keys and connects your devices')
    expect(drive).toContain("Tenshu's own APT repository, which then keeps them up to date through your system's normal updates")
    expect(drive).toContain('Version 1.0.5 · Ubuntu 24.04 LTS or 26.04 LTS')
    // Drive plus Control, per architecture.
    expect(drive).toContain('Download with Control: 202 MB on amd64 and 185 MB on arm64')
    expect(drive).toContain('A 64-bit PC: Intel or AMD (amd64) and Arm (arm64).')
    // ⚠⚠ The key: the command that shows it, its fingerprint as gpg prints it, and that it is trusted for this repository only.
    expect(drive).toContain('<code>gpg --show-keys /etc/apt/keyrings/tenshu-archive-keyring.gpg</code>')
    expect(drive).toContain(`data-fingerprint>${FINGERPRINT}</code>`)
    expect(drive).toContain('trusted for this repository only, not system-wide')
    expect(drive).toContain(HEX('b'))
    // ⚠⚠ The repository, then the key check, then the install: nothing signed by the key runs before it is checked.
    expect(drive.indexOf('data-repository-commands')).toBeLessThan(drive.indexOf('gpg --show-keys'))
    expect(drive.indexOf('data-fingerprint>')).toBeLessThan(drive.indexOf('data-install-commands'))
    expect(drive.indexOf('stop here')).toBeLessThan(drive.indexOf('data-install-commands'))
    expect(repositoryOf(drive)).not.toContain('apt install')
    // Who has Control already skips the repository: told so first, before any command.
    expect(drive).toContain('Already have Tenshu Control on this PC? Then Tenshu\'s repository is set up already, and <code>sudo apt install tenshu-drive</code> is all you need.')
    expect(drive.indexOf('<h2 id="install">')).toBeLessThan(drive.indexOf('data-install-again'))
    expect(drive.indexOf('data-install-again')).toBeLessThan(drive.indexOf('data-repository-commands'))
    const uninstall = drive.slice(drive.indexOf('<h2 id="uninstall">'))
    expect(uninstall.indexOf('Forget this device')).toBeLessThan(uninstall.indexOf('sudo apt remove tenshu-control'))
    expect(uninstall.indexOf('sudo apt remove tenshu-control')).toBeLessThan(uninstall.indexOf('~/.tenshu'))
    // Once installed, the keyring package owns the key and the source: purging it stops the repository.
    expect(uninstall).toContain('<code>sudo apt purge tenshu-archive-keyring</code>')
    expect(uninstall).not.toContain('sudo rm /etc/apt')
    // Control's own page installs Control and counts only its own package.
    const control = article(fileOf(site.files, 'apps/control/download/linux/en/index.html'))
    expect(commandsOf(control).split('\n').at(-1)).toBe('sudo apt install tenshu-archive-keyring tenshu-control')
    expect(control).toContain('Download: 142 MB on amd64 and 130 MB on arm64')
    expect(control).not.toContain('data-install-again')
    // The list of all apps marks the unreleased ones.
    expect(control).toContain('<a href="/apps/drive/download/linux/en">Tenshu Drive</a></li>')
    expect(control).toContain('<a href="/apps/photos/download/linux/en">Tenshu Photos</a> · not available yet</li>')
  })

  it('an app the release does not list stays unavailable, and an app on one architecture names only that one', async () => {
    const site = await withRelease(release([...both('control'), pkg('fit', 'arm64', 40_000_000)]), (dir) => buildSupportSite({ chrome, storeDir: dir }))
    const photos = article(fileOf(site.files, 'apps/photos/download/linux/en/index.html'))
    expect(photos).toContain('data-apt-unavailable="photos"')
    expect(photos).not.toContain('data-install-commands')
    const fit = article(fileOf(site.files, 'apps/fit/download/linux/en/index.html'))
    expect(fit).toContain('Download with Control: 170 MB on arm64')
    expect(fit).toContain('A 64-bit PC: Arm (arm64).')
  })

  it('keeps every section and the em-dash rule in each language; the translations are unreviewed', async () => {
    const site = await withRelease(release([...both('control'), ...both('drive')]), (dir) => buildSupportSite({ chrome, storeDir: dir }))
    const ids = (html: string) => [...html.matchAll(/<h2 id="([^"]+)"/g)].map((m) => m[1])
    const en = ids(article(fileOf(site.files, 'apps/drive/download/linux/en/index.html')))
    expect(en).toEqual(['install', 'key', 'update', 'uninstall', 'requirements', 'all-apps'])
    for (const lang of ['de', 'fr']) {
      const body = article(fileOf(site.files, `apps/drive/download/linux/${lang}/index.html`))
      expect(ids(body), lang).toEqual(en)
      expect(body, lang).toContain(`data-fingerprint-raw="${FINGERPRINT}"`)
      expect(commandsOf(body), lang).toContain('sudo apt install tenshu-archive-keyring tenshu-drive')
    }
    for (const lang of ['en', 'de', 'fr']) {
      for (const app of ['control', 'drive', 'photos']) {
        const body = article(fileOf(site.files, `apps/${app}/download/linux/${lang}/index.html`))
        expect(body, `${app} ${lang}`).not.toContain('—')
      }
    }
    expect(Object.fromEntries(Object.entries(LINUX_DOWNLOAD).map(([l, p]) => [l, p.reviewed]))).toEqual({ en: true, de: false, fr: false })
  })

  it('lists the catalogue apps in catalogue order, the same as Windows (scripts/lib/app-catalogue.sh TENSHU_APP_KEYS)', () => {
    const sh = readFileSync(join(APEX_DIR, '..', '..', 'scripts', 'lib', 'app-catalogue.sh'), 'utf8')
    const keys = /^TENSHU_APP_KEYS="([^"]*)"/m.exec(sh)
    expect(keys, 'TENSHU_APP_KEYS in app-catalogue.sh').not.toBeNull()
    expect([...LINUX_APPS]).toEqual(keys![1]!.split(' '))
    expect([...LINUX_APPS]).toEqual([...WINDOWS_APPS])
  })

  it('a malformed release fails the build rather than publishing a wrong command or fingerprint', async () => {
    const good = release(both('control'))
    const bad: [unknown, RegExp][] = [
      ['{ nope', /not JSON/],
      ['[]', /not an object/],
      [release(both('control'), { schema: 2 }), /schema must be 1/],
      [release(both('control'), { version: '1.0' }), /version must be x\.y\.z/],
      [release(both('control'), { published: 'today' }), /published must be YYYY-MM-DD/],
      [release(both('control'), { repository: 'http://releases.tenshu.app/apt' }), /repository must be an https:\/\/releases\.tenshu\.app\//],
      [release(both('control'), { repository: 'https://example.com/apt' }), /repository must be/],
      [release(both('control'), { repository: `${REPO}/` }), /repository must not end in/],
      [release(both('control'), { suite: 'stable main' }), /suite must be/],
      [release(both('control'), { component: '' }), /component must be/],
      [release(both('control'), { architectures: [] }), /architectures must be a non-empty list/],
      [release(both('control'), { architectures: ['amd64', 'i386'] }), /unknown architecture "i386"/],
      [release(both('control'), { architectures: ['amd64', 'amd64'] }), /architectures must not repeat/],
      [release(both('control'), { keyring: { ...good.keyring, url: 'https://evil.example/k.gpg' } }), /keyring\.url must be/],
      // ⚠⚠ Pasted into a root shell: nothing but plain path characters.
      [release(both('control'), { keyring: { ...good.keyring, url: `${REPO}/k.gpg;rm -rf ~;.gpg` } }), /keyring\.url must be/],
      [release(both('control'), { keyring: { ...good.keyring, url: `${REPO}/../k.gpg` } }), /keyring\.url must be/],
      [release(both('control'), { keyring: { ...good.keyring, url: `${REPO}/tenshu.asc` } }), /keyring\.url must be .*"\.gpg"/],
      [release(both('control'), { keyring: { ...good.keyring, sha256: 'abc' } }), /keyring\.sha256/],
      [release(both('control'), { keyring: { ...good.keyring, fingerprint: FINGERPRINT.toLowerCase() } }), /keyring\.fingerprint must be 40 upper-case hex/],
      [release(both('control'), { keyring: { ...good.keyring, fingerprint: FINGERPRINT.slice(0, 16) } }), /keyring\.fingerprint/],
      [release(both('control'), { keyring: null }), /keyring must be an object/],
      [release(both('control'), { sources: { ...good.sources, url: `${REPO}/tenshu.list` } }), /sources\.url must be/],
      [release(both('control'), { sources: { ...good.sources, sha256: HEX('C') } }), /sources\.sha256/],
      [release([]), /packages must be a non-empty list/],
      [release([...both('control'), pkg('chess')]), /unknown app "tenshu-chess"/],
      [release([...both('control'), { ...pkg('drive'), name: 'drive' }]), /name must be tenshu-<app>/],
      [release([...both('control'), pkg('drive', 'amd64', 1, { version: '1.0.4' })]), /tenshu-drive: version must be the release's, 1\.0\.5/],
      [release([...both('control'), pkg('drive', 'i386')]), /tenshu-drive: architecture must be one of the release's/],
      [release([pkg('control', 'amd64'), pkg('control', 'arm64')], { architectures: ['amd64'] }), /tenshu-control: architecture must be one of the release's \(amd64\)/],
      [release([...both('control'), pkg('drive', 'amd64', 0)]), /tenshu-drive: bytes must be a positive integer/],
      [release([...both('control'), pkg('drive', 'amd64', 1, { sha256: 'xyz' })]), /tenshu-drive: sha256/],
      [release([...both('control'), pkg('drive'), pkg('drive')]), /tenshu-drive\/amd64 is listed twice/],
      [release([pkg('control', 'amd64'), pkg('drive', 'arm64')]), /tenshu-control is missing for arm64/],
    ]
    for (const [content, error] of bad) {
      await withRelease(content, (dir) => expect(() => loadLinuxRelease(dir), String(error)).toThrow(error))
    }
    await withRelease(good, (dir) => expect(loadLinuxRelease(dir)?.packages.length).toBe(2))
    await withRelease('{ nope', (dir) => expect(buildSupportSite({ chrome, storeDir: dir })).rejects.toThrow(/linux-release\.json: not JSON/))
  })
})
