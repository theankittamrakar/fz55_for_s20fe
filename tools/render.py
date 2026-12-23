"""Render phone DNGs through the look engine on a computer.

Build: g++ -std=c++17 -O3 -march=native -ffast-math -pthread tools/fzcli.cpp app/src/main/cpp/fzengine.cpp -o fzcli
Usage: render.py path/to/fzcli in.dng out.jpg [iso=400 nr=2 ...]     needs: rawpy numpy pillow; exiftool
"""
import json, os, subprocess, sys, tempfile
import numpy as np, rawpy
from PIL import Image

D50_TO_SRGB = np.array([[3.1338561, -1.6168667, -.4906146], [-.9787684, 1.9161415, .0334540], [.0719453, -.2289914, 1.4052427]])
WHITE = {21: (.95047, 1, 1.08883), 17: (1.09850, 1, .35585)}  # D65, standard light A


def camera_matrix(tags):
    """White-balanced camera -> linear sRGB, blended between the two calibration lights."""
    mat = lambda k: np.array([float(v) for v in tags[k].split()]).reshape(3, 3)
    neutral = np.array([float(v) for v in tags["AsShotNeutral"].split()])
    ratio = []
    for i in "12":
        n = mat("ColorMatrix" + i) @ np.array(WHITE[int(tags["CalibrationIlluminant" + i])])
        ratio.append(np.log(n[0] / n[2]))
    w = np.clip((np.log(neutral[0] / neutral[2]) - ratio[1]) / (ratio[0] - ratio[1]), 0, 1)
    m = D50_TO_SRGB @ (w * mat("ForwardMatrix1") + (1 - w) * mat("ForwardMatrix2"))
    return m / m.sum(1, keepdims=True), 1 / neutral  # rows sum to 1 so white stays white


def virtual_iso(tags):
    lens = 3.9 / float(tags["FNumber"])
    return min(3200, max(100, float(tags["ISO"]) * float(tags["ExposureTime"]) * 34 * lens * lens))


def render(cli, dng, out, extra=()):
    tags = json.loads(subprocess.check_output(["exiftool", "-j", "-n", dng]))[0]
    matrix, wb = camera_matrix(tags)
    s, o = (float(v) for v in str(tags["NoiseProfile"]).split()[:2])
    iso = virtual_iso(tags)
    with rawpy.imread(dng) as r:
        raw = r.raw_image_visible.copy()
        cfa = [{0: 0, 1: 1, 2: 2, 3: 1}[int(v)] for v in r.raw_pattern.flatten()]
        black, white = r.black_level_per_channel[0], r.white_level
    with tempfile.TemporaryDirectory() as d:
        raw.astype(np.uint16).tofile(d + "/r")
        with open(d + "/p", "w") as f:
            f.write(" ".join(map(str, [raw.shape[1], raw.shape[0], *cfa, black, white, *wb, *matrix.flatten(), s, o, iso])))
        subprocess.run([cli, d + "/r", d + "/p", d + "/o.ppm", *extra], check=True)
        im = Image.open(d + "/o.ppm")
        turn = {3: Image.ROTATE_180, 6: Image.ROTATE_270, 8: Image.ROTATE_90}.get(tags.get("Orientation"))
        if turn is not None:
            im = im.transpose(turn)
        im.save(out, quality=92, subsampling="4:2:2")
    print(f"{os.path.basename(dng)}: virtual ISO {iso:.0f} -> {out}")


if __name__ == "__main__":
    render(sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:])
