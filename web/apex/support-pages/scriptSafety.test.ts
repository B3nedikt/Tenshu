// Values that reach an inline <script>, and markup that is read back out of a built page.
import { describe, expect, it } from 'vitest'
import { inlineScriptHashes } from '../csp/csp.ts'
import { classesOf, scriptJson } from './generate.ts'

describe('scriptJson', () => {
  it('cannot end the script element it is written into', () => {
    const literal = scriptJson({ note: '</script><img src=x onerror=alert(1)>' })
    expect(literal).not.toContain('<')
    expect(JSON.parse(literal)).toEqual({ note: '</script><img src=x onerror=alert(1)>' })
  })

  it('leaves a value with no "<" exactly as JSON.stringify writes it', () => {
    const value = { lang: 'de', platforms: { drive: ['android', 'ios'] } }
    expect(scriptJson(value)).toBe(JSON.stringify(value))
  })
})

describe('classesOf', () => {
  it('decodes an entity once, so an escaped entity stays text', () => {
    expect([...classesOf(['<p class="[&amp;&gt;a]:b &amp;lt;">'])]).toEqual(['[&>a]:b', '&lt;'])
  })
})

describe('inlineScriptHashes', () => {
  it('hashes a script whose end tag carries whitespace or attributes, as a browser would close it', () => {
    const plain = inlineScriptHashes('<script>a()</script>')
    expect(plain).toHaveLength(1)
    expect(inlineScriptHashes('<script>a()</script\t\n bar>')).toEqual(plain)
  })
})
