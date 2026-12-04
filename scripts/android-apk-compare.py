#!/usr/bin/env python3
"""Are two APKs the same build, apart from who signed them?

    scripts/android-apk-compare.py A.apk B.apk    # exit 0: the same; 1: they differ; 2: bad input
    scripts/android-apk-compare.py --list A.apk   # one line per entry, then the digest compared

The test is on bytes: each file with its APK signing block cut out (and the one offset that points
past it zeroed) must have the same SHA-256. That covers every entry, header, padding and the
central directory. When it fails, the entries are compared one by one to say where.

Made for one question: does the APK from the `Android reproducible build` workflow (Debian, a
throwaway key) equal the one built here with the real key? docs/how-to/android-release.md
"Reproducible builds".

⚠ Exit 0 is what F-Droid needs to publish our signature, not proof that it will: F-Droid copies the
signature onto its own build and verifies the result on its own server.
⚠ An APK with a v1 (JAR) signature is refused: those files sit among the entries and differ by
key. No app here has one (minSdk 24).
"""
import hashlib
import re
import struct
import sys
import zipfile

SIGNATURE_FILE = re.compile(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$", re.IGNORECASE)
EOCD = b"PK\x05\x06"
BLOCK_MAGIC = b"APK Sig Block 42"


class Unusable(Exception):
    pass


def unsigned_digest(path):
    """SHA-256 of the file without its APK signing block."""
    with open(path, "rb") as f:
        d = f.read()
    e = d.rfind(EOCD)
    if e < 0:
        raise Unusable("%s: not a zip file" % path)
    cd = struct.unpack("<I", d[e + 16:e + 20])[0]
    start = cd
    if d[cd - 16:cd] == BLOCK_MAGIC:
        size = struct.unpack("<Q", d[cd - 24:cd - 16])[0]
        start = cd - size - 8
        if start < 0:
            raise Unusable("%s: a broken APK signing block" % path)
    # The end record's offset of the central directory moves with the block's size: zero it.
    rest = d[:start] + d[cd:e + 16] + b"\0\0\0\0" + d[e + 20:]
    return hashlib.sha256(rest).hexdigest()


def entries(path):
    """[(name, sha256 of the bytes, zip fields)] in archive order."""
    out = []
    with zipfile.ZipFile(path) as z:
        for i in z.infolist():
            if SIGNATURE_FILE.match(i.filename):
                raise Unusable("%s: has a v1 signature file (%s)" % (path, i.filename))
            fields = (i.compress_type, i.compress_size, i.date_time, i.external_attr, i.extra.hex())
            out.append((i.filename, hashlib.sha256(z.read(i)).hexdigest(), fields))
    return out


def lines(es):
    return ["%s  %s  %s" % (d, "/".join(str(f) for f in fields), name) for name, d, fields in es]


def compare(a, b):
    ea, eb = entries(a), entries(b)
    da, db = unsigned_digest(a), unsigned_digest(b)
    if da == db:
        print("✓ the same apart from the signature: %d entries, digest %s" % (len(ea), da))
        return 0
    found = False
    names_a, names_b = [e[0] for e in ea], [e[0] for e in eb]
    for name in sorted(set(names_a) - set(names_b)):
        found = True
        print("only in A: " + name)
    for name in sorted(set(names_b) - set(names_a)):
        found = True
        print("only in B: " + name)
    if len(ea) == len(eb) and names_a == names_b:
        for x, y in zip(ea, eb):
            if x[1] != y[1]:
                found = True
                print("different bytes: " + x[0])
            elif x[2] != y[2]:
                found = True
                print("same bytes, different zip fields (compression, time, attributes): " + x[0])
    elif sorted(names_a) == sorted(names_b):
        found = True
        print("the entries are in a different order")
    if not found:
        print("every entry agrees; the difference is between them (alignment, padding, headers)")
    print("✗ the two APKs differ")
    return 1


def main(argv):
    try:
        if len(argv) == 2 and argv[0] == "--list":
            print("\n".join(lines(entries(argv[1]))))
            print(unsigned_digest(argv[1]))
            return 0
        if len(argv) == 2 and not argv[0].startswith("-"):
            return compare(argv[0], argv[1])
    except Exception as e:  # a broken archive must not exit 1, which means "they differ"
        print("android-apk-compare.py: %s" % e, file=sys.stderr)
        return 2
    print(__doc__.strip().split("\n\n")[1], file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
