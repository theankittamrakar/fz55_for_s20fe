"""Checks the look engine against figures measured on real FZ55 photos.

Usage: python tests/test_engine.py path/to/fzcli     (build line: tools/render.py)
Targets come from 20 ISO 100 originals and one ISO 637 original on Wikimedia Commons.
"""
import subprocess, sys, tempfile
import numpy as np
from PIL import Image
from scipy import ndimage as nd

W, H, OW, OH = 4032, 3024, 4608, 3456
LEVELS = [.012, .03, .07, .14, .26]


def target():
    a = np.zeros((H, W), np.float32)
    n = len(LEVELS)
    for i, v in enumerate(LEVELS):
        a[:H // 2, i * W // n:(i + 1) * W // n] = v
    yy, xx = np.mgrid[H // 2:H, 0:W]
    a[H // 2:] = np.where(((xx + yy * .06) // 130) % 2 > 0, .32, .05)
    a += np.random.RandomState(1).normal(size=a.shape) * np.sqrt(1.5e-5 * a + 1e-7)
    return np.clip(a * 959 + 64, 0, 1023).round().astype(np.uint16)


def run(cli, d, iso):
    subprocess.run([cli, d + "/r", d + "/p", d + "/o.ppm", "exposure=1", "falloff=0", f"iso={iso}"], check=True)
    Image.open(d + "/o.ppm").save(d + "/o.jpg", quality=92, subsampling="4:2:2")
    return np.asarray(Image.open(d + "/o.jpg")).astype(np.float32)


def noise(a):
    out = []
    for i in range(len(LEVELS)):
        x = int(OW / 2 + ((i + .5) / len(LEVELS) - .5) * OW * 28 / 26.8)
        q = a[300:1100, x - 200:x + 200]
        y = q @ np.array([.299, .587, .114], np.float32)
        hp = lambda z: z - nd.gaussian_filter(z, 5)
        n = hp(y)
        out.append((n.std(), (n[:, 1:] * n[:, :-1]).mean() / (n ** 2).mean(), hp((q[..., 0] - y) * .713).std(),
                    (n ** 4).mean() / (n ** 2).mean() ** 2))
    return np.array(out).mean(0)


def edge_width(region):
    y = region @ np.array([.299, .587, .114], np.float32)
    g = np.abs(nd.sobel(y, axis=1)); g[:, :16] = g[:, -16:] = 0
    widths = []
    for r, c in np.argwhere((g == nd.maximum_filter1d(g, 31, axis=1)) & (g > 60))[::7]:
        p = y[r, c - 12:c + 13]
        p = p if p[-1] > p[0] else p[::-1]
        p = (p - p[:5].mean()) / (p[-5:].mean() - p[:5].mean())
        x = np.linspace(0, 24, 481); e = np.interp(x, np.arange(25), p)
        widths.append(x[np.argmax(e > .9)] - x[np.argmax(e > .1)])
    return float(np.median(widths))


def main(cli):
    bad = []
    def check(name, value, low, high):
        ok = low <= value <= high
        print(f"{'ok  ' if ok else 'FAIL'} {name}: {value:.2f} (want {low}-{high})")
        if not ok: bad.append(name)
    with tempfile.TemporaryDirectory() as d:
        target().tofile(d + "/r")
        open(d + "/p", "w").write(f"{W} {H} 1 0 2 1 64 1023 1 1 1 1 0 0 0 1 0 0 0 1 0 0 100")
        a = run(cli, d, 100); s, ac, c, spiky = noise(a)
        check("ISO 100 noise", s, .8, 1.8)
        check("ISO 100 smear (neighbour correlation)", ac, .6, .8)
        check("ISO 100 colour noise", c, 0, .4)
        # Even grain scores 3. The FZ55 scores about 5: smooth areas with isolated specks.
        check("ISO 100 spikiness", spiky, 3.7, 7)
        check("centre edge width px", edge_width(a[1900:2300, 1600:3000]), 2.0, 4.2)
        check("corner edge width px", edge_width(a[3050:3440, 60:700]), 3.5, 5.6)
        s, ac, c, spiky = noise(run(cli, d, 637))
        check("ISO 637 noise", s, 2.0, 3.6)
        check("ISO 637 smear", ac, .6, .8)
        check("ISO 637 colour noise", c, 0, .7)
        check("ISO 637 spikiness", spiky, 4.5, 9)
    sys.exit(bool(bad))


if __name__ == "__main__":
    main(sys.argv[1])
