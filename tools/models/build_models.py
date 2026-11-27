"""Builds and tests the on-device AI models used by ESMO-Scanner.

1. DocAligner (Apache-2.0, DocsaidLab): document corner heatmap model, ONNX from the authors.
2. UVDoc (MIT, Tanguy Magne): document unwarping grid model, exported here from PyTorch to ONNX.
Each model is run on a test image and its output checked before it is published.
"""
import os, subprocess, sys, json
import numpy as np, cv2, onnxruntime as ort

out = "dist"; os.makedirs(out, exist_ok=True)
report = {}

# ---------------- DocAligner
import gdown
models = {"fastvit_t8": "1W88oOkHjMza6xXbDxrG8k_C-Tf2aYKJ4", "lcnet100": "1IlbLPkCv-TdaBLOPh_4J97P1_KHYYJ7a"}
for name, fid in models.items():
    p = f"{out}/docaligner_{name}.onnx"
    gdown.download(id=fid, output=p, quiet=False)
    s = ort.InferenceSession(p)
    i, o = s.get_inputs()[0], s.get_outputs()
    img = cv2.imread("tools/models/test_card.jpg")  # BGR, as the authors feed it
    h, w = img.shape[:2]
    x = cv2.resize(img, (256, 256)).transpose(2, 0, 1)[None].astype(np.float32) / 255.0
    res = s.run(None, {i.name: x})
    heat = res[[k for k, oo in enumerate(o) if oo.name == "heatmap"][0]] if any(oo.name == "heatmap" for oo in o) else res[0]
    pts = []
    for c in range(4):
        hm = cv2.resize(heat[0, c], (w, h))
        m = (hm >= 0.3).astype(np.uint8)
        n, lab, st, cen = cv2.connectedComponentsWithStats(m)
        if n > 1:
            k = 1 + int(np.argmax(st[1:, cv2.CC_STAT_AREA])); pts.append([float(cen[k][0]), float(cen[k][1])])
    report[f"docaligner_{name}"] = {
        "bytes": os.path.getsize(p), "input": [i.name, i.shape], "outputs": [[oo.name, oo.shape] for oo in o],
        "heatmap_shape": list(heat.shape), "corners": pts,
    }
    print(name, json.dumps(report[f"docaligner_{name}"]))

# ---------------- UVDoc
sys.path.insert(0, "UVDoc")
import torch
from utils import IMG_SIZE
from model import UVDocnet
model = UVDocnet(num_filter=32, kernel_size=5)
model.load_state_dict(torch.load("UVDoc/model/best_model.pkl", map_location="cpu")["model_state"])
model.eval()
W, H = IMG_SIZE  # cv2.resize size = (488, 712)
dummy = torch.zeros(1, 3, H, W)
p = f"{out}/uvdoc.onnx"
torch.onnx.export(model, dummy, p, input_names=["image"], output_names=["grid2d", "grid3d"], opset_version=17)
s = ort.InferenceSession(p)
img = cv2.imread("tools/models/test_book.jpg")
rgb = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32) / 255
x = cv2.resize(rgb, (W, H)).transpose(2, 0, 1)[None]
g2, g3 = s.run(None, {"image": x})
with torch.no_grad():
    t2, _ = model(torch.from_numpy(x))
diff = float(np.abs(t2.numpy() - g2).max())
# unwarp with OpenCV remap from the grid (values in [-1, 1])
gh, gw = g2.shape[2], g2.shape[3]
hh, ww = img.shape[:2]
gx = cv2.resize(g2[0, 0], (ww, hh), interpolation=cv2.INTER_LINEAR)
gy = cv2.resize(g2[0, 1], (ww, hh), interpolation=cv2.INTER_LINEAR)
mx = ((gx + 1) / 2 * (ww - 1)).astype(np.float32); my = ((gy + 1) / 2 * (hh - 1)).astype(np.float32)
un = cv2.remap(img, mx, my, cv2.INTER_LINEAR)
cv2.imwrite(f"{out}/test_book_unwarped.jpg", un)
report["uvdoc"] = {"bytes": os.path.getsize(p), "grid2d_shape": list(g2.shape), "grid_range": [float(g2.min()), float(g2.max())], "max_diff_vs_torch": diff}
print("uvdoc", json.dumps(report["uvdoc"]))
assert diff < 1e-3, "ONNX export mismatch"
json.dump(report, open(f"{out}/report.json", "w"), indent=1)
