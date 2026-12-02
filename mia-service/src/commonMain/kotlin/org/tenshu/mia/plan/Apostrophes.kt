package org.tenshu.mia.plan

/**
 * This set plus each member's twin spelled with the curly apostrophe (U+2019), which is what iOS's
 * smart punctuation types for `'` (`mia-query-layer.md` §28).
 *
 * ⚠⚠ **The rule words learn both spellings; the user's words are never rewritten.** Straightening
 * the utterance instead also rewrote every search needle and title built from it, so "turn off
 * Anna’s lamp" stopped finding a lamp named with the curly form iOS stores, and "Anna’s birthday"
 * was saved as "Anna's" (review of §28). Any new rule word with an apostrophe goes through here.
 */
internal fun Set<String>.withCurlyApostrophes(): Set<String> =
    this + filter { '\'' in it }.map { it.replace('\'', '’') }
