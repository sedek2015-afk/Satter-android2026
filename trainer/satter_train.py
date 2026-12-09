"""Fine-tune Satter's gender model on your own face crops and export a model the extension/app can load.

Dataset (exported from the extension / app, or made with satter_prepare.py):
    DATA/faces/woman/*.png|jpg     aligned 96x96 face crops of women
    DATA/faces/man/*.png|jpg       aligned 96x96 face crops of men

Usage:
    python satter_train.py DATA --out genderage_tuned.onnx [--base ../models/genderage.onnx]
                           [--name "my model"] [--epochs 25] [--lr 1e-4]

What it does
  1. Converts the base ONNX model (InsightFace genderage) to PyTorch (onnx2torch; exact to ~1e-6).
  2. Holds out 20% of the crops (stratified) to measure accuracy before and after.
  3. Fine-tunes all weights with a small learning rate, flips/brightness/rotation augmentation,
     BatchNorm statistics frozen, and an L2-SP penalty that keeps the weights close to the base model
     (a few hundred corrections should fix mistakes without forgetting everything else).
     The age output is kept close to the base model's (distillation) so the output format stays the same.
  4. Exports ONNX with the same input/output names and shapes as the base, checks it with onnxruntime,
     and embeds a "satter" metadata entry (slot, name, sample counts, accuracy before/after).
     The extension and the app read that entry when you import the file.
"""
import argparse, datetime, json, os, random, sys
import cv2, numpy as np, onnx, onnxruntime as ort, torch, torch.nn.functional as F
from onnx2torch import convert

def _find_model(name):
    """The model shipped with the project: models/ (browser extension) or app/src/main/assets/models/ (Android)."""
    here = os.path.dirname(os.path.abspath(__file__))
    for d in (os.path.join(here, "..", "models"), os.path.join(here, "..", "app", "src", "main", "assets", "models")):
        if os.path.exists(os.path.join(d, name)):
            return os.path.join(d, name)
    return os.path.join(here, "..", "models", name)

ap = argparse.ArgumentParser()
ap.add_argument("data")
ap.add_argument("--out", default="genderage_tuned.onnx")
ap.add_argument("--base", default=_find_model("genderage.onnx"))
ap.add_argument("--name", default=None)
ap.add_argument("--epochs", type=int, default=25)
ap.add_argument("--lr", type=float, default=1e-4)
ap.add_argument("--l2sp", type=float, default=1e-3)
ap.add_argument("--seed", type=int, default=0)
a = ap.parse_args()
random.seed(a.seed); np.random.seed(a.seed); torch.manual_seed(a.seed)

# ---------------------------------------------------------------- data
def load(label):
    d = os.path.join(a.data, "faces", label)
    if not os.path.isdir(d): return []
    out = []
    for n in sorted(os.listdir(d)):
        img = cv2.imread(os.path.join(d, n))
        if img is None: continue
        if img.shape[:2] != (96, 96): img = cv2.resize(img, (96, 96))
        out.append(img[:, :, ::-1].transpose(2, 0, 1).astype(np.float32))   # RGB, 0..255, CHW (model normalises inside)
    return out

women, men = load("woman"), load("man")
print(f"crops: {len(women)} women, {len(men)} men")
if len(women) + len(men) < 4 or not women or not men:
    sys.exit("need crops of both women and men (at least a few of each)")

def split(xs):
    xs = xs[:]; random.shuffle(xs)
    k = max(1, int(round(len(xs) * 0.2))) if len(xs) >= 5 else 0
    return xs[k:], xs[:k]
wt, wv = split(women); mt, mv = split(men)
Xtr = np.stack(wt + mt); Ytr = np.array([0] * len(wt) + [1] * len(mt))        # genderage: index 0 = female, 1 = male
Xva = np.stack(wv + mv) if wv or mv else Xtr; Yva = np.array([0] * len(wv) + [1] * len(mv)) if wv or mv else Ytr
held_out = bool(wv or mv)
print(f"train {len(Ytr)}, validation {len(Yva)}{'' if held_out else ' (too few crops: measuring on the training set)'}")

# ---------------------------------------------------------------- model
base_onnx = onnx.load(a.base)
in_name = base_onnx.graph.input[0].name; out_name = base_onnx.graph.output[0].name
model = convert(base_onnx)
ref = convert(base_onnx).eval()
for p in ref.parameters(): p.requires_grad_(False)
base_params = [p.detach().clone() for p in model.parameters()]

def freeze_bn(m):
    for mod in m.modules():
        if isinstance(mod, torch.nn.modules.batchnorm._BatchNorm): mod.eval()

@torch.no_grad()
def evaluate(m, X, Y):
    m.eval(); out = m(torch.from_numpy(X)); p = F.softmax(out[:, :2], 1)[:, 0]
    acc = float(((out[:, :2].argmax(1).numpy()) == Y).mean())
    return acc, p.numpy()

acc0, p0 = evaluate(model, Xva, Yva)
acc0_tr, _ = evaluate(model, Xtr, Ytr)
print(f"before: validation accuracy {acc0:.3f}   (train {acc0_tr:.3f})")

def augment(x):
    x = x.copy()
    if random.random() < 0.5: x = x[:, :, ::-1]
    img = x.transpose(1, 2, 0)
    ang = random.uniform(-10, 10); sc = random.uniform(0.93, 1.07)
    M = cv2.getRotationMatrix2D((48, 48), ang, sc); M[:, 2] += np.random.uniform(-4, 4, 2)
    img = cv2.warpAffine(img, M, (96, 96), borderMode=cv2.BORDER_REFLECT)
    img = img * random.uniform(0.8, 1.2) + random.uniform(-20, 20)
    return np.clip(img, 0, 255).transpose(2, 0, 1).astype(np.float32)

opt = torch.optim.Adam(model.parameters(), lr=a.lr)
best = (acc0, -1e9, [p.detach().clone() for p in model.parameters()])   # (val acc, -val loss, weights)
bs = min(32, len(Ytr))
for ep in range(a.epochs):
    model.train(); freeze_bn(model)
    idx = np.random.permutation(len(Ytr)); tot = 0.0
    for i in range(0, len(idx), bs):
        b = idx[i:i + bs]
        x = torch.from_numpy(np.stack([augment(Xtr[j]) for j in b])); y = torch.from_numpy(Ytr[b])
        out = model(x)
        with torch.no_grad(): r = ref(x)
        loss = F.cross_entropy(out[:, :2], y) + 0.1 * F.mse_loss(out[:, 2], r[:, 2])
        loss = loss + a.l2sp * sum(((p - p0_) ** 2).sum() for p, p0_ in zip(model.parameters(), base_params))
        opt.zero_grad(); loss.backward(); opt.step(); tot += float(loss) * len(b)
    acc, _ = evaluate(model, Xva, Yva)
    with torch.no_grad(): vloss = float(F.cross_entropy(model(torch.from_numpy(Xva))[:, :2], torch.from_numpy(Yva)))
    print(f"epoch {ep + 1:2d}: train loss {tot / len(Ytr):.4f}  val acc {acc:.3f}  val loss {vloss:.4f}")
    if (acc, -vloss) > best[:2]: best = (acc, -vloss, [p.detach().clone() for p in model.parameters()])

with torch.no_grad():
    for p, w in zip(model.parameters(), best[2]): p.copy_(w)
acc1, p1 = evaluate(model, Xva, Yva)
acc1_tr, _ = evaluate(model, Xtr, Ytr)
print(f"after:  validation accuracy {acc1:.3f}   (train {acc1_tr:.3f})")

# ---------------------------------------------------------------- export
model.eval()
tmp = a.out + ".tmp.onnx"
torch.onnx.export(model, torch.zeros(1, 3, 96, 96), tmp, input_names=[in_name], output_names=[out_name],
                  opset_version=17, dynamic_axes=None, dynamo=False)
m = onnx.load(tmp)
meta = {
    "satter_model": 1, "slot": "gender",
    "name": a.name or f"gender tuned {datetime.date.today().isoformat()}",
    "base": os.path.basename(a.base), "created": datetime.datetime.now().isoformat(timespec="seconds"),
    "samples": {"woman": len(women), "man": len(men)},
    "validation": {"held_out": held_out, "n": int(len(Yva)), "acc_before": round(acc0, 4), "acc_after": round(acc1, 4)},
}
m.metadata_props.add(key="satter", value=json.dumps(meta, ensure_ascii=False))
onnx.save(m, a.out); os.remove(tmp)

# check: same interface as the base, and identical to the PyTorch model
s = ort.InferenceSession(a.out, providers=["CPUExecutionProvider"])
assert s.get_inputs()[0].name == in_name and s.get_outputs()[0].name == out_name
o = s.run(None, {in_name: Xva[:1]})[0]
assert o.shape == (1, 3), o.shape
with torch.no_grad(): diff = float(np.abs(o - model(torch.from_numpy(Xva[:1])).numpy()).max())
print(f"exported {a.out} ({os.path.getsize(a.out) / 1e6:.1f} MB), onnxruntime check diff {diff:.2e}")
json.dump(meta, open(os.path.splitext(a.out)[0] + ".json", "w"), ensure_ascii=False, indent=1)
print(json.dumps(meta, ensure_ascii=False, indent=1))
