import jsQR from "jsqr";

/**
 * QQ 加好友链接与二维码解析（与前台 widget 同一套规则）。
 *
 * QQ 客户端导出的加好友二维码有两种官方形态：
 *   - https://qm.qq.com/q/<token>
 *   - https://qm.qq.com/cgi-bin/qm/qr?k=<token>&jump_from=webapi
 * 只按 /q/ 前缀判定会让后者被判成"不是 QQ 链接"，识别率因此偏低。
 */

const QQ_HOST = "qm.qq.com";
const SHORT_PATH_PREFIX = "/q/";
const QR_PATH = "/cgi-bin/qm/qr";
const QR_MAX_SIDE = 1600;
const SCALES = [1, 0.62, 0.4];

function isOfficialPath(path: string, query: string): boolean {
  if (path.startsWith(SHORT_PATH_PREFIX) && path.length > SHORT_PATH_PREFIX.length) {
    return true;
  }
  if (path !== QR_PATH && !path.startsWith(`${QR_PATH}/`)) return false;
  return query
    .split("&")
    .some((parameter) => parameter.startsWith("k=") && parameter.length > 2);
}

/** 归一化：合法返回规范 https 地址，非法返回空串 */
export function normalizeQqLink(raw?: string): string {
  const value = String(raw ?? "").trim().split(/\s+/)[0] || "";
  if (!value) return "";
  let url: URL;
  try {
    url = new URL(/^[a-z][a-z0-9+.-]*:/i.test(value) ? value : `https://${value}`);
  } catch {
    return "";
  }
  if (url.hostname.toLowerCase() !== QQ_HOST) return "";
  if (!isOfficialPath(url.pathname || "", url.search.replace(/^\?/, ""))) return "";
  url.protocol = "https:";
  return url.toString();
}

/** QQ 号 → QQ 头像地址 */
export function qqAvatar(qq?: string): string {
  const value = String(qq ?? "").trim();
  if (!value) return "";
  return `https://q1.qlogo.cn/g?b=qq&nk=${encodeURIComponent(value)}&s=640`;
}

/* ---- 解码 ----
   jsQR 只认「方方正正、黑白、带静区」的码。QQ 的码是蓝色的，圆点风格、
   截图缩放、深色反相都会让原图直接丢给 jsQR 返回 null。
   按「越轻越好」的顺序试，命中就停：原图 → 灰度拉伸 → 非白二值 → 色度二值
   → Otsu → 轻微模糊放大 → 圆点糊化。与前台 widget 同一套链路。 */

function qrBaseCanvas(img: HTMLImageElement): HTMLCanvasElement | null {
  const w = img.naturalWidth || img.width;
  const h = img.naturalHeight || img.height;
  if (!w || !h) return null;
  const k = Math.min(1, QR_MAX_SIDE / Math.max(w, h));
  const canvas = document.createElement("canvas");
  canvas.width = Math.max(1, Math.round(w * k));
  canvas.height = Math.max(1, Math.round(h * k));
  const ctx = canvas.getContext("2d");
  if (!ctx) return null;
  if (k < 1) ctx.imageSmoothingQuality = "high";
  ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
  return canvas;
}

function luma(r: number, g: number, b: number): number {
  return (r * 299 + g * 587 + b * 114) / 1000;
}

function qrGrayStretch(data: ImageData): ImageData {
  const a = data.data;
  let min = 255;
  let max = 0;
  for (let i = 0; i < a.length; i += 4) {
    const g = luma(a[i], a[i + 1], a[i + 2]);
    if (g < min) min = g;
    if (g > max) max = g;
  }
  const span = max - min || 1;
  for (let i = 0; i < a.length; i += 4) {
    const g = ((luma(a[i], a[i + 1], a[i + 2]) - min) * 255) / span;
    a[i] = a[i + 1] = a[i + 2] = g;
  }
  return data;
}

/** 只把接近纯白的当底，浅紫/浅蓝圆点都能保住 */
function qrNonWhite(data: ImageData): ImageData {
  const a = data.data;
  for (let i = 0; i < a.length; i += 4) {
    const value = a[i] > 230 && a[i + 1] > 230 && a[i + 2] > 230 ? 255 : 0;
    a[i] = a[i + 1] = a[i + 2] = value;
  }
  return data;
}

/** 按饱和度判模块，专治同一张码里渐变色模块 */
function qrChroma(data: ImageData): ImageData {
  const a = data.data;
  for (let i = 0; i < a.length; i += 4) {
    const max = Math.max(a[i], a[i + 1], a[i + 2]);
    const min = Math.min(a[i], a[i + 1], a[i + 2]);
    const value = max - min > 20 ? 0 : 255;
    a[i] = a[i + 1] = a[i + 2] = value;
  }
  return data;
}

/** Otsu：按直方图找类间方差最大的阈值，抗灰底与渐变 */
function qrOtsu(data: ImageData): ImageData {
  const a = data.data;
  const total = a.length / 4;
  const hist = new Array<number>(256).fill(0);
  for (let i = 0; i < a.length; i += 4) {
    const g = Math.round(luma(a[i], a[i + 1], a[i + 2]));
    a[i] = a[i + 1] = a[i + 2] = g;
    hist[g]++;
  }
  let sum = 0;
  for (let i = 0; i < 256; i++) sum += i * hist[i];
  let sumB = 0;
  let wB = 0;
  let maxVar = 0;
  let thr = 127;
  for (let i = 0; i < 256; i++) {
    wB += hist[i];
    if (!wB) continue;
    const wF = total - wB;
    if (!wF) break;
    sumB += i * hist[i];
    const mB = sumB / wB;
    const mF = (sum - sumB) / wF;
    const v = wB * wF * (mB - mF) * (mB - mF);
    if (v > maxVar) {
      maxVar = v;
      thr = i;
    }
  }
  for (let i = 0; i < a.length; i += 4) {
    const value = a[i] > thr ? 255 : 0;
    a[i] = a[i + 1] = a[i + 2] = value;
  }
  return data;
}

function qrDraw(canvas: HTMLCanvasElement, filter?: string): HTMLCanvasElement {
  const out = document.createElement("canvas");
  out.width = canvas.width;
  out.height = canvas.height;
  const ctx = out.getContext("2d");
  if (!ctx) return out;
  if (filter) ctx.filter = filter;
  ctx.drawImage(canvas, 0, 0);
  ctx.filter = "none";
  return out;
}

function qrScale(canvas: HTMLCanvasElement, k: number): HTMLCanvasElement {
  const out = document.createElement("canvas");
  out.width = Math.round(canvas.width * k);
  out.height = Math.round(canvas.height * k);
  const ctx = out.getContext("2d");
  if (!ctx) return out;
  // 放大要的是把方块撑大，不要插值糊出灰边
  ctx.imageSmoothingEnabled = false;
  ctx.drawImage(canvas, 0, 0, out.width, out.height);
  return out;
}

function qrResample(canvas: HTMLCanvasElement, k: number): HTMLCanvasElement {
  if (k === 1) return canvas;
  const out = document.createElement("canvas");
  out.width = Math.max(1, Math.round(canvas.width * k));
  out.height = Math.max(1, Math.round(canvas.height * k));
  const ctx = out.getContext("2d");
  if (!ctx) return out;
  ctx.imageSmoothingQuality = "high";
  ctx.drawImage(canvas, 0, 0, out.width, out.height);
  return out;
}

function qrWithData(canvas: HTMLCanvasElement, data: ImageData): HTMLCanvasElement {
  const out = document.createElement("canvas");
  out.width = canvas.width;
  out.height = canvas.height;
  out.getContext("2d")?.putImageData(data, 0, 0);
  return out;
}

function qrTry(canvas: HTMLCanvasElement): string {
  try {
    const ctx = canvas.getContext("2d");
    if (!ctx) return "";
    const data = ctx.getImageData(0, 0, canvas.width, canvas.height);
    const code = jsQR(data.data, data.width, data.height, {
      inversionAttempts: "attemptBoth",
    });
    return code?.data || "";
  } catch {
    return "";
  }
}

/** 图片 → 二维码文本；识别不到返回空串 */
export function decodeQrFromImage(img: HTMLImageElement): string {
  const base = qrBaseCanvas(img);
  if (!base) return "";

  for (let s = 0; s < SCALES.length; s++) {
    const view = qrResample(base, SCALES[s]);
    const code = qrTry(view);
    if (code) return code;

    const ctx = view.getContext("2d");
    if (!ctx) continue;
    const raw = ctx.getImageData(0, 0, view.width, view.height);
    const pixels = () =>
      new ImageData(new Uint8ClampedArray(raw.data), raw.width, raw.height);

    for (const transform of [qrGrayStretch, qrNonWhite, qrChroma]) {
      const hit = qrTry(qrWithData(view, transform(pixels())));
      if (hit) return hit;
    }
    // Otsu 很贵，只在最小那一档跑一次
    if (s === SCALES.length - 1) {
      const hit = qrTry(qrWithData(view, qrOtsu(pixels())));
      if (hit) return hit;
    }
  }

  const shortEdge = Math.min(base.width, base.height);
  if (shortEdge <= 800) {
    const soft = qrScale(qrDraw(base, "blur(1.2px)"), 3);
    const ctx = soft.getContext("2d");
    if (ctx) {
      const data = ctx.getImageData(0, 0, soft.width, soft.height);
      const hit = qrTry(qrWithData(soft, qrOtsu(data)));
      if (hit) return hit;
    }
  }
  if (shortEdge <= 300) {
    const dotted = qrScale(qrDraw(base, "blur(3px)"), 8);
    const ctx = dotted.getContext("2d");
    if (ctx) {
      const data = ctx.getImageData(0, 0, dotted.width, dotted.height);
      const hit = qrTry(qrWithData(dotted, qrOtsu(data)));
      if (hit) return hit;
    }
  }
  return "";
}
