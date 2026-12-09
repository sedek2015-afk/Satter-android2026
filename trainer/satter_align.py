"""Face alignment shared by the training tools — identical to the extension/app engines:
crop centred on the face box, side = 1.5 x max(w, h), rotated so the eyes are level, resized to 96 x 96 (RGB)."""
import cv2, numpy as np

G = 96

def align(img_bgr, box, kps):
    x1, y1, x2, y2 = box[:4]
    cx, cy = (x1 + x2) / 2, (y1 + y2) / 2
    s = G / (max(x2 - x1, y2 - y1) * 1.5)
    ang = np.degrees(np.arctan2(kps[1][1] - kps[0][1], kps[1][0] - kps[0][0]))
    M = cv2.getRotationMatrix2D((cx, cy), ang, s)
    M[0, 2] += G / 2 - cx; M[1, 2] += G / 2 - cy
    return cv2.warpAffine(img_bgr, M, (G, G), flags=cv2.INTER_LINEAR, borderValue=(0, 0, 0))

class FaceDetector:
    """SCRFD (det_500m / det_10g) with the same decoding as the engines."""
    def __init__(self, path, thr=0.5):
        import onnxruntime as ort
        self.s = ort.InferenceSession(path, providers=["CPUExecutionProvider"]); self.thr = thr
        self.inp = self.s.get_inputs()[0].name

    def __call__(self, img_bgr):
        S = 640; H, W = img_bgr.shape[:2]; sc = min(S / W, S / H)
        canvas = np.zeros((S, S, 3), np.uint8)
        canvas[:int(round(H * sc)), :int(round(W * sc))] = cv2.resize(img_bgr, (int(round(W * sc)), int(round(H * sc))))
        x = ((canvas[:, :, ::-1].astype(np.float32) - 127.5) / 128).transpose(2, 0, 1)[None]
        outs = [o.reshape(-1, o.shape[-1]) for o in self.s.run(None, {self.inp: x})]
        faces = []
        for si, st in enumerate((8, 16, 32)):
            sc_, bb, kp = outs[si][:, 0], outs[si + 3], outs[si + 6]; fw = S // st
            for j in np.where(sc_ >= self.thr)[0]:
                loc = j >> 1; cx = (loc % fw) * st; cy = (loc // fw) * st
                box = np.array([cx - bb[j, 0] * st, cy - bb[j, 1] * st, cx + bb[j, 2] * st, cy + bb[j, 3] * st]) / sc
                k = np.array([[cx + kp[j, 2 * i] * st, cy + kp[j, 2 * i + 1] * st] for i in range(5)]) / sc
                faces.append((float(sc_[j]), box, k))
        faces.sort(key=lambda f: -f[0]); keep = []
        for f in faces:   # NMS
            if all(_iou(f[1], k[1]) < 0.4 for k in keep): keep.append(f)
        return keep

def _iou(a, b):
    x1, y1 = max(a[0], b[0]), max(a[1], b[1]); x2, y2 = min(a[2], b[2]), min(a[3], b[3])
    i = max(0, x2 - x1) * max(0, y2 - y1)
    u = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - i
    return i / u if u > 0 else 0
