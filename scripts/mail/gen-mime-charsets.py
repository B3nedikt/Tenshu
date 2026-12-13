#!/usr/bin/env python3
"""Writes MailMimeCharsets.kt, the charset tables of Mail's MIME reader, from the WHATWG
Encoding Standard's indexes and labels (https://encoding.spec.whatwg.org/, from the
github.com/whatwg/encoding repository). The tables are WHATWG's, used under the BSD 3-Clause
License that the standard grants to portions incorporated into source code; NOTICE credits them.

Also writes MailMimeCjkIndexes.kt, the East Asian indexes, each as a string in a run-length
form that MailMimeCjk.expand reads back:
- U+FFFE then a length n: n pointers with no code point;
- U+FFFF then a length n: n more pointers, each one past the previous pointer's code point;
- U+0000: one pointer with no code point;
- any other character, or surrogate pair: the next pointer's code point.

Usage: gen-mime-charsets.py INDEX_DIR [--raw]
INDEX_DIR holds encodings.json and the index-*.txt files; any that is missing is downloaded
into it first. --raw writes the indexes one character per pointer, without runs: only to measure
what the run-length form saves. The output paths are fixed, relative to this script.
"""
import json
import pathlib
import re
import sys
import urllib.request

SOURCE = "https://raw.githubusercontent.com/whatwg/encoding/main/"
MIME = pathlib.Path(__file__).resolve().parents[2] / "services/mail/mail-service/src/commonMain/kotlin/org/tenshu/mail/mime"
OUT = MIME / "MailMimeCharsets.kt"
CJK_OUT = MIME / "MailMimeCjkIndexes.kt"

# The multi-byte charsets the reader decodes, by WHATWG name, and the indexes each needs.
MULTI_BYTE = ["Shift_JIS", "EUC-JP", "ISO-2022-JP", "GBK", "gb18030", "Big5", "EUC-KR"]
CJK_INDEXES = ["jis0208", "jis0212", "gb18030", "big5", "euc-kr"]

# The single-byte charsets the reader decodes, by WHATWG name. ISO-8859-1 and ISO-8859-9 are
# labels of windows-1252 and windows-1254 there, and ISO-8859-11 of windows-874.
SINGLE_BYTE = [
    "windows-874", "windows-1250", "windows-1251", "windows-1252", "windows-1253", "windows-1254",
    "windows-1255", "windows-1256", "windows-1257", "windows-1258",
    "ISO-8859-2", "ISO-8859-3", "ISO-8859-4", "ISO-8859-5", "ISO-8859-6", "ISO-8859-7", "ISO-8859-8",
    "ISO-8859-8-I", "ISO-8859-10", "ISO-8859-13", "ISO-8859-14", "ISO-8859-15", "ISO-8859-16",
    "KOI8-R", "KOI8-U", "IBM866", "macintosh", "x-mac-cyrillic",
]
# ISO-8859-8-I differs from ISO-8859-8 only in text direction, which a decoder does not see.
SAME_TABLE = {"ISO-8859-8-I": "ISO-8859-8"}

# Labels mail uses that WHATWG does not list: Microsoft's code page numbers and spellings
# that mail programs write.
EXTRA_LABELS = {
    "UTF-8": [],
    "windows-874": ["cp874", "x-cp874"],
    "windows-1250": ["win-1250", "cp-1250", "ms-ee"],
    "windows-1251": ["win-1251", "cp-1251", "ms-cyrl"],
    "windows-1252": ["win-1252", "cp-1252", "ms-ansi"],
    "windows-1253": ["win-1253", "cp-1253", "ms-greek"],
    "windows-1254": ["win-1254", "cp-1254", "ms-turk"],
    "windows-1255": ["win-1255", "cp-1255", "ms-hebr"],
    "windows-1256": ["win-1256", "cp-1256", "ms-arab"],
    "windows-1257": ["win-1257", "cp-1257", "winbaltrim"],
    "windows-1258": ["win-1258", "cp-1258"],
    "ISO-8859-16": ["iso_8859-16", "iso8859-16", "iso-ir-226", "latin10", "l10"],
    "ISO-8859-13": ["iso_8859-13", "latin7", "l7"],
    "ISO-8859-14": ["iso_8859-14", "latin8", "l8", "iso-celtic"],
    "ISO-8859-15": ["latin-9", "latin9"],
    "KOI8-R": ["cp20866", "koi8r"],
    "KOI8-U": ["cp21866", "koi8u"],
    "macintosh": ["macroman", "cp10000"],
    "x-mac-cyrillic": ["maccyrillic", "cp10007"],
    "Shift_JIS": ["cp932", "windows-932", "x-ms-cp932", "shift_jisx0213"],
    "EUC-JP": ["eucjp", "x-eucjp"],
    "GBK": ["cp936", "ms936", "windows-936", "euc-cn", "x-euc-cn", "gb2312-80"],
    "Big5": ["cp950", "ms950", "windows-950", "big5hkscs"],
    "EUC-KR": ["cp949", "ms949", "uhc", "ks_c_5601", "ksc5601-1987"],
}

def fetch(directory, name):
    path = directory / name
    if not path.exists():
        with urllib.request.urlopen(SOURCE + name) as response:
            path.write_bytes(response.read())
    return path.read_text(encoding="utf-8")

def index(directory, name):
    """Pointer to code point, and the index's identifier line."""
    table, ident = {}, ""
    for line in fetch(directory, f"index-{name.lower()}.txt").split("\n"):
        if line.startswith("# Identifier:"):
            ident = line[len("# Identifier:"):].strip()
        if line.startswith("#") or not line.strip():
            continue
        pointer, code = line.split("\t")[:2]
        table[int(pointer)] = int(code, 16)
    return table, ident

def compact(label):
    return re.sub(r"[^a-z0-9]", "", label.lower())

def const(name):
    return re.sub(r"[^A-Z0-9]", "_", name.upper())

def escape(code):
    return f"\\u{code:04X}"

def main():
    directory = pathlib.Path(sys.argv[1])
    directory.mkdir(parents=True, exist_ok=True)
    groups = json.loads(fetch(directory, "encodings.json"))
    decoded = ["UTF-8"] + SINGLE_BYTE + MULTI_BYTE
    labels = {}
    for group in groups:
        for encoding in group["encodings"]:
            if encoding["name"] in decoded:
                for label in encoding["labels"] + EXTRA_LABELS.get(encoding["name"], []):
                    key = compact(label)
                    if labels.get(key, encoding["name"]) != encoding["name"]:
                        sys.exit(f"label {label} names both {labels[key]} and {encoding['name']}")
                    labels[key] = encoding["name"]

    out = []
    w = out.append
    w("package org.tenshu.mail.mime")
    w("")
    w("// Generated by scripts/mail/gen-mime-charsets.py; do not edit by hand. The tables and labels")
    w("// are the WHATWG Encoding Standard's (https://encoding.spec.whatwg.org/), Copyright © WHATWG")
    w("// (Apple, Google, Mozilla, Microsoft), under the BSD 3-Clause License; see NOTICE.")
    w("")
    w("/** A charset the MIME reader decodes, by the name the WHATWG Encoding Standard gives it. */")
    w("internal enum class MailCharset {")
    for name in decoded:
        w(f"    {const(name)},")
    w("}")
    w("")
    w("internal object MailMimeCharsets {")
    w("")
    w("    /**")
    w("     * The charset each label names. A key is the label lowercased with everything but letters")
    w("     * and digits removed (see [key]), so `ISO_8859-2`, `iso-8859-2` and `iso88592` are one label.")
    w("     */")
    w("    private val LABELS: Map<String, MailCharset> = hashMapOf(")
    for key in sorted(labels):
        w(f"        \"{key}\" to MailCharset.{const(labels[key])},")
    w("    )")
    w("")
    w("    /** The charset [label] names, or `null` if it is not one this reader decodes. */")
    w("    fun of(label: String): MailCharset? = LABELS[key(label)]")
    w("")
    w("    private fun key(label: String): String {")
    w("        val out = StringBuilder(label.length)")
    w("        for (c in label) {")
    w("            when (c) {")
    w("                in 'a'..'z', in '0'..'9' -> out.append(c)")
    w("                in 'A'..'Z' -> out.append(c + ('a' - 'A'))")
    w("                else -> {}")
    w("            }")
    w("        }")
    w("        return out.toString()")
    w("    }")
    w("")
    w("    /**")
    w("     * Bytes 0x80 to 0xFF of a single-byte [charset], one character each, U+FFFD where the")
    w("     * charset has none; `null` for a charset that is not single-byte.")
    w("     */")
    w("    fun highHalf(charset: MailCharset): String? = when (charset) {")
    for name in SINGLE_BYTE:
        w(f"        MailCharset.{const(name)} -> {const(SAME_TABLE.get(name, name))}")
    w("        else -> null")
    w("    }")
    for name in SINGLE_BYTE:
        if name in SAME_TABLE:
            continue
        table, ident = index(directory, name)
        codes = [table.get(i, 0xFFFD) for i in range(128)]
        # Every character is an escape, as in the East Asian indexes below, so NFC, the
        # normalisation editors apply, cannot alter a table, and macintosh's private-use U+F8FF
        # and ligatures U+FB01 and U+FB02 cannot be lost to a tool that rewrites them.
        w("")
        w(f"    /** {name}; WHATWG index {ident[:16]}. */")
        w(f"    private const val {const(name)}: String =")
        for row in range(0, 128, 16):
            chunk = "".join(escape(c) for c in codes[row:row + 16])
            end = " +" if row < 112 else ""
            w(f"        \"{chunk}\"{end}")
    w("}")
    OUT.write_text("\n".join(out) + "\n", encoding="utf-8")
    write_cjk(directory, "--raw" in sys.argv)

# Characters written as themselves in the generated source: ideographs, hangul syllables and kana,
# none of which NFC, the normalisation editors apply, changes (NFD would split the syllables and
# voiced kana). Everything else is an escape, so that no editor or
# tool can alter a table by normalising it, and no invisible character sits in the source.
LITERAL = [(0x3041, 0x3096), (0x30A1, 0x30FA), (0x3400, 0x4DBF), (0x4E00, 0x9FFF), (0xAC00, 0xD7A3)]

def runs(table, raw):
    """The run-length form of [table] (pointer to code point), as UTF-16 code units."""
    codes = [table.get(i, 0) for i in range(max(table) + 1)]
    # A length is one character, so it must not be a surrogate.
    assert len(codes) < 0xD800
    out = []
    i = 0
    while i < len(codes):
        j = i + 1
        if codes[i] == 0:
            while j < len(codes) and codes[j] == 0:
                j += 1
            if j - i >= 3 and not raw:
                out += [0xFFFE, j - i]
            else:
                out += [0] * (j - i)
            i = j
            continue
        while j < len(codes) and codes[j] != 0 and codes[j] == codes[j - 1] + 1:
            j += 1
        # A run costs three characters, so it pays from four code points on.
        if j - i >= 4 and not raw:
            out += units(codes[i]) + [0xFFFF, j - i - 1]
            i = j
            continue
        out += units(codes[i])
        i += 1
    return out

def units(code):
    if code < 0x10000:
        assert code not in (0, 0xFFFE, 0xFFFF)
        return [code]
    code -= 0x10000
    return [0xD800 + (code >> 10), 0xDC00 + (code & 0x3FF)]

def pieces(units, size):
    """units cut into runs of about size, never between the two halves of a surrogate pair.
    On Kotlin/JS each piece can be a string constant of its own, and half a pair alone is not
    text: written out, it becomes U+FFFD, and every pointer after it in the table shifts."""
    out, start = [], 0
    while start < len(units):
        end = min(start + size, len(units))
        if end < len(units) and 0xD800 <= units[end - 1] <= 0xDBFF:
            end += 1
        out.append(units[start:end])
        start = end
    for piece in out:
        assert not 0xD800 <= piece[-1] <= 0xDBFF and not 0xDC00 <= piece[0] <= 0xDFFF
    return out

def literal(unit):
    if any(a <= unit <= b for a, b in LITERAL):
        return chr(unit)
    return escape(unit)

def write_cjk(directory, raw):
    out = []
    w = out.append
    w("package org.tenshu.mail.mime")
    w("")
    w("// Generated by scripts/mail/gen-mime-charsets.py; do not edit by hand. The indexes are the")
    w("// WHATWG Encoding Standard's (https://encoding.spec.whatwg.org/), Copyright © WHATWG")
    w("// (Apple, Google, Mozilla, Microsoft), under the BSD 3-Clause License; see NOTICE.")
    w("")
    w("/**")
    w(" * The WHATWG indexes the East Asian decoders read, each a string in the run-length form")
    w(" * [MailMimeCjk.expand] reads: U+FFFE and a length is that many pointers with no code point,")
    w(" * U+FFFF and a length that many more each one past the previous code point, U+0000 one pointer")
    w(" * with no code point, and any other character (or surrogate pair) the next pointer's code point.")
    w(" * Each is a function, so that a table takes memory only once a message needs it.")
    w(" */")
    w("internal object MailMimeCjkIndexes {")
    for name in CJK_INDEXES:
        table, ident = index(directory, name)
        encoded = runs(table, raw)
        w("")
        w(f"    /** Pointers in index {name}, WHATWG index {ident[:16]}. */")
        w(f"    const val {const(name)}_SIZE: Int = {max(table) + 1}")
        w("")
        w(f"    /** Index {name}, {len(table)} code points in {len(encoded)} characters. */")
        w(f"    fun {name.replace('-', '')}(): String = StringBuilder({len(encoded)})")
        # One append per 1024 units keeps each string constant well under the JVM's 64 KiB limit;
        # a source line holds 32.
        for chunk in pieces(encoded, 1024):
            lines = ["".join(literal(u) for u in line) for line in pieces(chunk, 32)]
            w("        .append(")
            for k, line in enumerate(lines):
                w(f"            \"{line}\"" + (" +" if k < len(lines) - 1 else ""))
            w("        )")
        w("        .toString()")
    ranges, _ = index(directory, "gb18030-ranges")
    w("")
    w("    /** Index gb18030 ranges: each pointer, then its code point. */")
    w("    val GB18030_RANGES: IntArray = intArrayOf(")
    items = [f"{p}, 0x{c:X}" for p, c in sorted(ranges.items())]
    for k in range(0, len(items), 6):
        w("        " + ", ".join(items[k:k + 6]) + ",")
    w("    )")
    w("}")
    CJK_OUT.write_text("\n".join(out) + "\n", encoding="utf-8")

main()
