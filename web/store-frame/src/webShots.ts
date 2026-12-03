/**
 * The web story round's capture driver (store-screenshot-stories.md §5g): one visible Chromium window
 * on a saved profile, driven over a localhost-only HTTP port, writing the web app's page as a story
 * frame.
 *
 *   pnpm -C web --filter @tenshu/store-frame web-shots            # port 9333, profile ~/.tenshu-web-shots
 *   T="x-web-shots-token: $(cat ~/.tenshu-web-shots.token)"       # written at start, mode 0600
 *   curl -s -H "$T" localhost:9333/open  -d '{"locale":"en-US","colorScheme":"light"}'
 *   curl -s -H "$T" localhost:9333/goto  -d '{"url":"https://drive.tenshu.app/"}'
 *   curl -s -H "$T" localhost:9333/text                           # what the page says, to check the state
 *   curl -s -H "$T" localhost:9333/click -d '{"text":"Share"}'    # or {"selector":"…"} / {"role":"button","name":"Share"}
 *   curl -s -H "$T" localhost:9333/buttons                        # visible buttons' accessible names
 *   curl -s -H "$T" localhost:9333/move  -d '{"x":0,"y":0}'       # mouse out of the frame before a shot
 *   curl -s -H "$T" localhost:9333/shot  -d '{"app":"drive","lang":"en","appearance":"light","name":"01-files"}'
 *
 * Why a driver and not a walk: the web apps open only inside a realm, and a browser joins one the way any
 * new device does, by a code the maintainer approves in Control. That happens once, by hand, in this
 * window; the profile keeps the session, and every frame after it is a few commands.
 *
 * ⚠⚠ The profile holds a device of the capture realm (its keys in IndexedDB). It lives outside the repo,
 * mode 0700, and the port listens on 127.0.0.1 only. Remove the device from Realm Devices and delete the
 * profile when the round is done (§5g).
 * ⚠⚠ Loopback is not enough: any page in an everyday browser can POST to 127.0.0.1 without a preflight,
 * and a DNS-rebinding page can read the answers. So every request must carry the token written at start
 * (a page cannot read that file or guess it), and its Host must be 127.0.0.1 or localhost.
 * ⚠ A frame is exactly 2560 × 1600: the page at 1280 × 800 CSS px and device scale 2, no browser chrome.
 * The language and appearance are the browser's (locale, prefers-color-scheme), so changing either
 * reopens the window on the same profile (`/open`); the web apps follow both.
 */
import { chromium, type BrowserContext, type Page } from 'playwright-core'
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import { randomBytes, timingSafeEqual } from 'node:crypto'
import { chmodSync, mkdirSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const PORT = Number(process.env.WEB_SHOTS_PORT ?? 9333)
const PROFILE = process.env.WEB_SHOTS_PROFILE ?? join(homedir(), '.tenshu-web-shots')
/** `chrome` drives the installed Google Chrome (its own profile, never the everyday one) instead of
 *  playwright-core's Chromium download; unset, the downloaded Chromium. */
const CHANNEL = process.env.WEB_SHOTS_CHANNEL || undefined
const TOKEN_FILE = `${PROFILE}.token`
const TOKEN = randomBytes(24).toString('hex')
const REPO = resolve(dirname(fileURLToPath(import.meta.url)), '../../..')
const VIEWPORT = { width: 1280, height: 800 }
const SCALE = 2

/** Where a frame goes: the published key form, `web/webhero/<lang>/[dark/]NN-screen`. */
export function framePath(repo: string, app: string, lang: string, appearance: string, name: string): string {
  if (!/^[a-z]+$/.test(app)) throw new Error(`app '${app}' is not an app id`)
  if (!/^[a-z]{2}$/.test(lang)) throw new Error(`lang '${lang}' is not a language code`)
  if (appearance !== 'light' && appearance !== 'dark') throw new Error(`appearance '${appearance}' is neither light nor dark`)
  if (!/^\d\d-[a-z0-9-]+$/.test(name)) throw new Error(`name '${name}' is not NN-screen`)
  return join(repo, 'store', app, 'screenshots', 'web', 'webhero', lang, ...(appearance === 'dark' ? ['dark'] : []), `${name}.png`)
}

/** Whether a request may drive the window: the start token, and a loopback Host (no DNS rebinding). */
export function allowed(headers: Record<string, string | string[] | undefined>, port: number, token: string): boolean {
  const host = headers.host
  if (host !== `127.0.0.1:${port}` && host !== `localhost:${port}`) return false
  const given = headers['x-web-shots-token']
  if (typeof given !== 'string' || given.length !== token.length) return false
  return timingSafeEqual(Buffer.from(given), Buffer.from(token))
}

let context: BrowserContext | null = null
let page: Page | null = null
/** The page's recent console lines, for /console: a failed flow often says why only there. */
const consoleLines: string[] = []

async function open(locale: string, colorScheme: 'light' | 'dark'): Promise<void> {
  const url = page?.url()
  await context?.close()
  mkdirSync(PROFILE, { recursive: true, mode: 0o700 })
  chmodSync(PROFILE, 0o700)
  context = await chromium.launchPersistentContext(PROFILE, {
    headless: false,
    ...(CHANNEL ? { channel: CHANNEL } : {}),
    viewport: VIEWPORT,
    deviceScaleFactor: SCALE,
    locale,
    colorScheme,
  })
  page = context.pages()[0] ?? (await context.newPage())
  page.on('console', (m) => {
    consoleLines.push(`${m.type()}: ${m.text()}`.slice(0, 500))
    if (consoleLines.length > 200) consoleLines.shift()
  })
  if (url && url !== 'about:blank') await page.goto(url)
}

function need(): Page {
  if (!page) throw new Error('no window: POST /open first')
  return page
}

async function body(req: IncomingMessage): Promise<Record<string, unknown>> {
  const chunks: Buffer[] = []
  for await (const c of req) chunks.push(c as Buffer)
  const text = Buffer.concat(chunks).toString('utf8')
  return text ? (JSON.parse(text) as Record<string, unknown>) : {}
}

const str = (b: Record<string, unknown>, k: string): string => {
  const v = b[k]
  if (typeof v !== 'string' || !v) throw new Error(`'${k}' is missing`)
  return v
}

async function handle(path: string, b: Record<string, unknown>): Promise<unknown> {
  switch (path) {
    case '/open': {
      const scheme = (b.colorScheme as string) ?? 'light'
      if (scheme !== 'light' && scheme !== 'dark') throw new Error('colorScheme is light or dark')
      await open((b.locale as string) ?? 'en-US', scheme)
      return { url: page!.url() }
    }
    case '/goto':
      await need().goto(str(b, 'url'), { waitUntil: 'networkidle' })
      return { url: need().url() }
    case '/click': {
      const p = need()
      const target = b.selector
        ? p.locator(str(b, 'selector'))
        : b.role
          ? p.getByRole(str(b, 'role') as Parameters<Page['getByRole']>[0], { name: str(b, 'name'), exact: true })
          : p.getByText(str(b, 'text'), { exact: true })
      await target.first().click()
      return { url: p.url() }
    }
    case '/fill':
      await need().locator(str(b, 'selector')).first().fill(str(b, 'value'))
      return {}
    case '/select':
      // A native <select> (getByText cannot click an <option>): {"selector":"select","value":"de"}.
      await need().locator(str(b, 'selector')).first().selectOption(str(b, 'value'))
      return {}
    case '/move':
      // Out of the frame before a shot, so no row carries a hover highlight.
      await need().mouse.move(Number(b.x ?? 0), Number(b.y ?? 0))
      return {}
    case '/buttons':
      // Read-only: every visible button's accessible name, to aim /click {"role":"button","name":…}.
      return {
        names: await need()
          .getByRole('button')
          .evaluateAll((els) => els.filter((e) => (e as HTMLElement).offsetParent !== null).map((e) => e.getAttribute('aria-label') ?? (e as HTMLElement).innerText.trim())),
      }
    case '/console':
      // Read-only: the last console lines since the window opened (at most 200).
      return { lines: consoleLines.slice(-Number(b.last ?? 40)) }
    case '/value':
      // Read-only: an input's current value, which /text (innerText) never includes.
      return { value: await need().locator(str(b, 'selector')).first().inputValue() }
    case '/style':
      // A stylesheet for this page only, e.g. to hide a dev server's own overlay
      // ({"css":".fixed.bottom-3.z-50{display:none!important}"}). Never for product UI.
      await need().addStyleTag({ content: str(b, 'css') })
      return {}
    case '/key':
      await need().keyboard.press(str(b, 'key'))
      return {}
    case '/wait':
      await need().waitForTimeout(Math.min(Number(b.ms ?? 1000), 30_000))
      return {}
    case '/text':
      return { url: need().url(), text: await need().locator('body').innerText() }
    case '/shot': {
      const p = need()
      const out = framePath(REPO, str(b, 'app'), str(b, 'lang'), str(b, 'appearance'), str(b, 'name'))
      // Settled first: fonts and every image in view, so a frame never catches a placeholder.
      await p.evaluate(async () => {
        await document.fonts.ready
        for (const img of Array.from(document.images)) if (!img.complete) await img.decode().catch(() => undefined)
      })
      const png = await p.screenshot({ type: 'png', fullPage: false })
      const w = png.readUInt32BE(16)
      const h = png.readUInt32BE(20)
      if (w !== VIEWPORT.width * SCALE || h !== VIEWPORT.height * SCALE) throw new Error(`frame is ${w} × ${h}, not 2560 × 1600: the window was resized`)
      mkdirSync(dirname(out), { recursive: true })
      writeFileSync(out, png)
      return { wrote: out, width: w, height: h }
    }
    case '/close':
      await context?.close()
      context = null
      page = null
      return {}
    default:
      throw new Error(`no route ${path}`)
  }
}

const server = createServer((req: IncomingMessage, res: ServerResponse) => {
  const path = (req.url ?? '/').split('?')[0]!
  if (!allowed(req.headers, PORT, TOKEN)) {
    res.writeHead(403, { 'content-type': 'application/json' })
    res.end(JSON.stringify({ error: 'no token, or not a loopback Host' }))
    req.resume()
    return
  }
  body(req)
    .then((b) => handle(path, b))
    .then((out) => {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify(out))
    })
    .catch((e: Error) => {
      res.writeHead(400, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ error: e.message.split('\n')[0] }))
    })
})

if (import.meta.url === `file://${process.argv[1]}`) {
  writeFileSync(TOKEN_FILE, TOKEN, { mode: 0o600 })
  chmodSync(TOKEN_FILE, 0o600)
  server.listen(PORT, '127.0.0.1', () => console.log(`web-shots: listening on 127.0.0.1:${PORT}, profile ${PROFILE}, token in ${TOKEN_FILE}`))
}
