"""Fill a folder with N photo-like JPEGs whose bytes depend on SEED, for Drive's 03-backup frame.

  gen_holiday_photos.py DIR N SEED

Run inside the Linux VM by scripts/store-screenshots-linux.sh --backup. Drive dedupes by content, so
a batch whose bytes are already in the realm never starts a pass: each run takes a fresh SEED. The
images are never shown in the frame (only the folder name, its count and "Backing up X of N").
"""
import os, random, sys
from PIL import Image, ImageFilter
out, n, seed = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
os.makedirs(out, exist_ok=True)
rnd = random.Random(seed)
W, H = 3000, 2000
for i in range(n):
    sky = [rnd.randint(60, 200) for _ in range(3)]
    land = [rnd.randint(20, 120) for _ in range(3)]
    horizon = rnd.randint(H // 3, 2 * H // 3)
    small = Image.new("RGB", (60, 40))
    px = small.load()
    for y in range(40):
        for x in range(60):
            base = sky if y * 50 < horizon else land
            px[x, y] = tuple(max(0, min(255, c + rnd.randint(-40, 40))) for c in base)
    img = small.resize((W, H), Image.BICUBIC).filter(ImageFilter.GaussianBlur(6))
    noise = Image.effect_noise((W, H), 28).convert("RGB")
    img = Image.blend(img, noise, 0.12)
    img.save(os.path.join(out, f"IMG_{6000 + i:04d}.jpg"), quality=92)
