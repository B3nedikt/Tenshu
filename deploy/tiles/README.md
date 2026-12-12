# Offline tiles: the build home

This folder is `TILES_HOME` for the tile pipeline. It holds the region-definition file and, locally,
the build outputs. Nothing here is infrastructure: tiles are served from Cloudflare R2 by
[`deploy/cloudflare-tiles/`](../cloudflare-tiles/).

| File | Purpose |
|------|---------|
| `regions.json` | Region-definition file (build date, schema versions, per-region id/name/bbox). Consumed by `scripts/tiles-build.sh`, `scripts/transit-overlay-build.sh` and the `:tiles-signer` module. Checked in; the `.pmtiles` outputs it drives are **not**. |
| `build/` | Pipeline outputs (gitignored). Override with `BUILD_DIR`. |

> **There is no tile server.** Serving is static object storage + HTTP range requests + CDN, with
> zero serving compute ([`maps-region-delivery.md`](../../docs/proposals/maps-region-delivery.md)
> §3 D1, R5). Clients download whole region extracts once and render fully offline.

> **The gating gateway is not here either.** The `aud=tiles` voucher gateway (verify → S3-presign,
> §4 D4) is Phase 3. Phase-1 bundles and the catalog are **public** (D3): integrity comes from the
> Tenshu-signed manifest and the per-bundle sha256 (R4), not from the channel.

## Region granularity

Region boundaries are seeded from **Organic Maps' `.poly` set** (Apache-2.0, tuned for
whole-region offline download), vendored where used. Do **not** hand-maintain a boundary set
(D7). Phase-1 starter set: DACH + one city extract, to exercise the small→large size band
against real `pmtiles extract` output.

Full operator runbook (build → extract → sign → publish → verify, cadence, the do-not-commit-
`.pmtiles` rule): [`docs/how-to/tiles-pipeline.md`](../../docs/how-to/tiles-pipeline.md).
