#!/usr/bin/env python3
"""M7 for Pets (`photos-pets.md` §11.3): is PT-5a's "are these the same pet?" rule right on labelled animals?

Over directories laid out `<dir>/<animal>/<photo>`, where `<name>__<k>.jpg` is a crop of `<name>.jpg`
in `--originals`. Detect and embed with M2's pipeline, keep what `PetSelection` keeps, group with
`clusterFaces` at 0.85, then apply §11.2's rule over a grid of `ASK_CUT` and `JOIN_MARGIN` and score each
card against the folder labels.

⚠⚠ The pipeline runs on the ORIGINAL: a pre-cut crop has lost the neighbour the overlap rule looks for.

    python3 scripts/inference/m7-pet-candidates.py --set <dir> [--set <dir>] --originals <dir> \\
        --only <animal> ... --detector <rfdetr_nano_int8.onnx> --embedder <dinov2_small_cls_mean.onnx> --out <dir>

⚠⚠ Evaluation only, and none of the photographs, crops or vectors is ever committed. `--out` belongs
outside the repository. The report names animals by their folder and photographs by nothing.
"""

import argparse
import importlib.util
import json
import os
from collections import Counter

AUTO_CUT = 0.85
MARGIN = 1.15
FLOOR = 0.5
DUPLICATE_IOU = 0.5
OVERLAP_LIMIT = 0.10
LABEL_MATCH = 0.80
GRID = (0.80, 0.75, 0.70, 0.65, 0.60, 0.55, 0.50)
MARGINS = (None, 0.0, 0.05, 0.10)  # None: rule 2 off, nothing leaves the pool as a join


def m2_module():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "m2-pet-embedding.py")
    spec = importlib.util.spec_from_file_location("m2_pet_embedding", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def square(box, width, height):
    """`PetCropInput.square`, in pixels: the box's longer edge × 1.15, capped, slid inside, truncated."""
    l, t, r, b = box[0] * width, box[1] * height, box[2] * width, box[3] * height
    side = min(max(r - l, b - t) * MARGIN, min(width, height))
    cx, cy = (l + r) / 2, (t + b) / 2
    x0 = min(max(0.0, cx - side / 2), max(0.0, width - side))
    y0 = min(max(0.0, cy - side / 2), max(0.0, height - side))
    return int(x0), int(y0), int(x0 + side), int(y0 + side)


def share_inside(other, sq, width, height):
    """`PetSelection.shareInside`: the share of [other]'s pixel box that falls inside [sq]."""
    l, t, r, b = other[0] * width, other[1] * height, other[2] * width, other[3] * height
    area = (r - l) * (b - t)
    if area <= 0:
        return 0.0
    ix = max(0.0, min(r, sq[2]) - max(l, sq[0]))
    iy = max(0.0, min(b, sq[3]) - max(t, sq[1]))
    return ix * iy / area


def select(m2, found, width, height):
    """`PetSelection.select`: the floor, DETR duplicates, then crops holding too much of another animal."""
    kept = []
    for item in sorted((f for f in found if f[1] >= FLOOR), key=lambda f: -f[1]):
        if all(m2.iou(k[0], item[0]) <= DUPLICATE_IOU for k in kept):
            kept.append(item)
    return [a for a in kept
            if not any(o is not a and share_inside(o[0], square(a[0], width, height), width, height) > OVERLAP_LIMIT for o in kept)], len(kept)


def resemblance(image, box, labelled):
    """How alike this detection's pixels are to a labelled crop: normalised correlation at 48 × 48."""
    import numpy as np
    from PIL import Image

    W, H = image.size
    patch = image.crop((int(box[0] * W), int(box[1] * H), int(box[2] * W), int(box[3] * H)))
    a, b = (np.asarray(x.convert("L").resize((48, 48), Image.BILINEAR), np.float32).ravel() for x in (patch, labelled))
    a, b = a - a.mean(), b - b.mean()
    length = float(np.linalg.norm(a) * np.linalg.norm(b))
    return float(a @ b) / length if length else -1.0


def labelled_photographs(args):
    """`{original path: [(animal, crop path or None)]}`. A `<name>__<k>.jpg` is a crop of `<name>.jpg`."""
    originals = {}
    if args.originals:
        for root, _, names in os.walk(args.originals):
            for name in names:
                if "__" not in name and not name.startswith("."):
                    originals[os.path.splitext(name)[0]] = os.path.join(root, name)
    photos, unmatched = {}, 0
    for root in args.set:
        for animal in sorted(os.listdir(root)):
            folder = os.path.join(root, animal)
            if not os.path.isdir(folder) or (args.only and animal not in args.only):
                continue
            for name in sorted(n for n in os.listdir(folder) if not n.startswith(".")):
                stem = os.path.splitext(name)[0]
                path = os.path.join(folder, name)
                if "__" in stem:
                    original = originals.get(stem.rsplit("__", 1)[0])
                    if original is None:
                        unmatched += 1
                        continue
                    photos.setdefault(original, []).append((animal, path))
                else:
                    photos.setdefault(path, []).append((animal, None))
    return photos, unmatched


def embed_sets(args, m2):
    """What the app stores: every animal `PetSelection` keeps in each ORIGINAL, labelled from its crop."""
    import numpy as np
    import onnxruntime as ort
    from PIL import Image, ImageOps

    ex = m2.export_module()
    detector = ort.InferenceSession(args.detector, providers=["CPUExecutionProvider"])
    embedder = ort.InferenceSession(args.embedder, providers=["CPUExecutionProvider"])
    photos, unmatched = labelled_photographs(args)
    rows, tally = [], Counter(photographs=len(photos), labelsWithoutOriginal=unmatched)
    for number, path in enumerate(sorted(photos)):
        image = ImageOps.exif_transpose(Image.open(path)).convert("RGB")
        found = m2.detect_all(detector, ex, np.asarray(image))
        clear, kept = select(m2, found, image.width, image.height)
        tally["overlapSkipped"] += kept - len(clear)
        if not clear:
            tally["photographsNothingStored"] += 1
            continue
        names = {}
        crops = [(animal, crop) for animal, crop in photos[path] if crop]
        for animal, crop in crops:
            labelled = ImageOps.exif_transpose(Image.open(crop)).convert("RGB")
            scored = [(resemblance(image, a[0], labelled), i) for i, a in enumerate(clear)]
            score, i = max(scored)
            if score >= LABEL_MATCH and (i not in names or names[i][0] < score):
                names[i] = (score, animal)
        whole = [animal for animal, crop in photos[path] if crop is None]
        for i, animal in enumerate(clear):
            label = names[i][1] if i in names else (whole[0] if whole and len(clear) == 1 else None)
            if label is None:
                tally["storedButUnlabelled"] += 1
                label = f"?{number}.{i}"  # one unknown animal: never counted as anyone's
            v = embedder.run(None, {"input": m2.crop(image, animal[0])})[0][0]
            v = v[: len(v) // 2]
            rows.append((f"{number:04d}#{i}", label, v / np.linalg.norm(v), len(clear) == 1))
    rows.sort(key=lambda r: r[0])
    return rows, tally


def cluster(vectors):
    """`clusterFaces`: greedy, in path order, against re-normalised running centroids."""
    import numpy as np

    members, centroids = [], []
    for k, v in enumerate(vectors):
        best = max(range(len(centroids)), key=lambda c: float(centroids[c] @ v), default=None)
        if best is not None and float(centroids[best] @ v) >= AUTO_CUT:
            members[best].append(k)
            n = len(members[best])
            blended = (centroids[best] * (n - 1) + v) / n
            centroids[best] = blended / np.linalg.norm(blended)
        else:
            members.append([k])
            centroids.append(v / np.linalg.norm(v))
    return members, centroids


def candidates(sim, centroid_best, pool, ask, margin):
    """§11.2 rules 2 and 3: joins leave the pool, then anchor stars, largest first."""
    pool = set(pool)
    joins = set() if margin is None else {a for a in pool
             if centroid_best[a][0] >= ask
             and all(centroid_best[a][0] >= sim[a, b] - margin for b in pool if b != a)}
    left, cards = pool - joins, []
    while True:
        best = None
        for a in sorted(left):
            near = [x for x in sorted(left) if x != a and sim[a, x] >= ask]
            if best is None or len(near) > len(best[1]):
                best = (a, near)
        if best is None or not best[1]:
            break
        card = [best[0]] + best[1]
        cards.append(card)
        left -= set(card)
    return cards, joins, left


def score(rows):
    import numpy as np

    labels = [r[1] for r in rows]
    v = np.stack([r[2] for r in rows])
    sim = v @ v.T
    members, centroids = cluster(list(v))
    groups = [(m, c) for m, c in zip(members, centroids) if len(m) >= 2]
    # §11.2 rule 1: a photograph holding two animals never reaches a card.
    pool = [m[0] for m in members if len(m) == 1 and rows[m[0]][3]]
    centroid_best = {}
    for a in pool:
        pairs = [(float(c @ v[a]), g) for g, (_, c) in enumerate(groups)]
        centroid_best[a] = max(pairs) if pairs else (-1.0, None)
    report = {
        "crops": len(rows),
        "animals": dict(Counter(labels)),
        "autoGroups": [dict(Counter(labels[k] for k in m)) for m, _ in groups],
        "leftOut": dict(Counter(labels[k] for k in pool)),
        "grid": [],
    }
    findable = {a for a, n in Counter(labels[k] for k in pool).items() if n >= 2}
    for ask in GRID:
        for margin in MARGINS:
            cards, joins, alone = candidates(sim, centroid_best, pool, ask, margin)
            shapes = [Counter(labels[k] for k in c) for c in cards]
            mixed = [s for s in shapes if len(s) > 1]
            found = {next(iter(s)) for s in shapes if len(s) == 1}
            right_joins = sum(
                Counter(labels[k] for k in groups[centroid_best[a][1]][0]).most_common(1)[0][0] == labels[a]
                for a in joins)
            report["grid"].append({
                "askCut": ask, "joinMargin": margin, "cardShapes": [dict(x) for x in shapes], "cards": len(cards), "pureCards": len(cards) - len(mixed),
                "mixedCards": [dict(s) for s in mixed], "foreignCrops": sum(sum(s.values()) - max(s.values()) for s in mixed),
                "animalsFound": sorted(found & findable), "animalsFindable": sorted(findable),
                "joins": len(joins), "rightJoins": int(right_joins), "stillAlone": len(alone),
            })
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--set", action="append", required=True)
    parser.add_argument("--only", nargs="*")
    parser.add_argument("--originals", help="where the photographs behind `<name>__<k>.jpg` crops live")
    parser.add_argument("--detector", required=True)
    parser.add_argument("--embedder", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    rows, skipped = embed_sets(args, m2_module())
    report = score(rows)
    report["skippedPhotographs"] = dict(skipped)
    os.makedirs(args.out, exist_ok=True)
    with open(os.path.join(args.out, "m7-result.json"), "w") as f:
        json.dump(report, f, indent=1)
    print(f"crops {report['crops']} skipped {report['skippedPhotographs']}")
    print("animals", report["animals"])
    print("automatic groups", report["autoGroups"])
    print("left out", report["leftOut"])
    for g in report["grid"]:
        margin = "off " if g["joinMargin"] is None else f"{g['joinMargin']:.2f}"
        print(f"ask {g['askCut']:.2f} join {margin}: cards {[sum(c.values()) for c in g['cardShapes']]} pure {g['pureCards']}/{g['cards']} "
              f"mixed {g['mixedCards']} foreign {g['foreignCrops']} found {len(g['animalsFound'])}/{len(g['animalsFindable'])} "
              f"joins {g['rightJoins']}/{g['joins']} alone {g['stillAlone']}")


if __name__ == "__main__":
    main()
