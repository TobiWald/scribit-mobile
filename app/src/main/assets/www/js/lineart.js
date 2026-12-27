// Bildstile aus durchgehenden Linien. Reine Rechenfunktionen ohne DOM, laufen im Worker.
// Eingabe: Helligkeit lum (0 = schwarz, 1 = weiß), Breite w, Höhe h.
// Ausgabe: { strokes: [Float32Array(x0,y0,x1,y1,…)], width, height }, lange Seite = 1000 Einheiten.

import { marchingSquares } from './trace.js';
import { simplify, ringArea, hatchRings } from './geometry.js';

export const LINE_DEFAULTS = {
  rows: 64,          // Zeilen bzw. Spiralwindungen
  angle: 0,          // Winkel der Zeilen in Grad
  amp: 1,            // Ausschlag
  freq: 0.6,         // wie eng der Ausschlag im Dunkeln wird
  skipWhite: false,  // helle Stellen auslassen (Stift hebt ab)
  round: true,       // Spirale als runde Schallplatte
  points: 4000,      // Stützpunkte des Fadens
  curl: 0.6,         // wie rund der Faden läuft
  sketch: 0.5,       // Strichmenge der Skizze
  flow: 3,           // Glätte der Skizze
  shade: true,       // dunkle Flächen locker schraffieren
  inkLines: 0.45,    // Comic: Menge der Linien
  bold: 0.6,         // Comic: Pinselstärke
  black: 0.45,       // Comic: Anteil schwarzer Flächen
  half: true,        // Comic: Halbschatten als Raster aus Strichen
  contrast: 0.5, bright: 0.5, inverted: false,
};

export function blur(src, w, h, sigma) {
  if (sigma < 0.3) return Float32Array.from(src);
  const r = Math.ceil(sigma * 2.6), k = new Float32Array(2 * r + 1);
  let s = 0;
  for (let i = -r; i <= r; i++) s += (k[i + r] = Math.exp(-i * i / (2 * sigma * sigma)));
  for (let i = 0; i < k.length; i++) k[i] /= s;
  const t = new Float32Array(w * h), o = new Float32Array(w * h);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let a = 0;
    for (let i = -r; i <= r; i++) { const q = x + i; a += k[i + r] * src[y * w + (q < 0 ? 0 : q >= w ? w - 1 : q)]; }
    t[y * w + x] = a;
  }
  for (let y = 0; y < h; y++) for (let i = -r; i <= r; i++) {
    const q = y + i, yy = (q < 0 ? 0 : q >= h ? h - 1 : q) * w, kk = k[i + r], yo = y * w;
    for (let x = 0; x < w; x++) o[yo + x] += kk * t[yy + x];
  }
  return o;
}

// Automatischer Tonwertumfang, dann Helligkeit und Kontrast
export function tone(lum, o) {
  const s = Float32Array.from(lum).sort(), n = s.length;
  const lo = s[Math.floor(n * 0.01)], hi = Math.max(lo + 0.05, s[Math.floor(n * 0.985)]);
  const g = Math.pow(2, (0.5 - o.bright) * 2.4), c = 0.5 + o.contrast * 1.6;
  const out = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    let v = Math.min(1, Math.max(0, (lum[i] - lo) / (hi - lo)));
    if (o.inverted) v = 1 - v;
    v = Math.pow(v, g);
    v = Math.min(1, Math.max(0, (v - 0.5) * c + 0.5));
    out[i] = 1 - v; // Dunkelheit
  }
  return out;
}

function sampler(d, w, h) {
  return (x, y) => {
    if (x < 0 || y < 0 || x > w - 1 || y > h - 1) return 0;
    const a = x | 0, b = y | 0, fx = x - a, fy = y - b, i = b * w + a;
    const r = a < w - 1 ? 1 : 0, u = b < h - 1 ? w : 0;
    return (d[i] * (1 - fx) + d[i + r] * fx) * (1 - fy) + (d[i + u] * (1 - fx) + d[i + u + r] * fx) * fy;
  };
}

// Läuft eine Leitlinie ab und schlägt je nach Dunkelheit nach links und rechts aus
class Wobble {
  constructor(S, pitch, o) { this.S = S; this.p = pitch; this.o = o; this.sign = 1; this.next = 0; this.out = []; this.cur = []; this.white = 0; }
  // Position (x,y), Normale (nx,ny), Weg s
  at(x, y, nx, ny, s, skip) {
    if (s < this.next) return;
    const d = this.S(x, y), p = this.p, o = this.o;
    if (skip || (o.skipWhite && d < 0.05)) {
      this.white += 1;
      if (skip || this.white > 2) { this.cut(); this.next = s + p * 0.5; return; }
    } else this.white = 0;
    const a = d < 0.03 ? 0 : d * p * 0.5 * o.amp;
    this.cur.push(x + nx * a * this.sign, y + ny * a * this.sign);
    this.sign = -this.sign;
    const lam = a === 0 ? p * 0.9 : p * (0.95 - 0.8 * o.freq * d);
    this.next = s + Math.max(p * 0.16, lam * 0.62);
  }
  cut() { if (this.cur.length > 4) this.out.push(Float32Array.from(this.cur)); this.cur = []; this.white = 0; }
}

function spiral(S, W, H, o) {
  const cx = W / 2, cy = H / 2;
  const R = o.round ? Math.min(W, H) / 2 : Math.hypot(W, H) / 2;
  const p = Math.min(W, H) / 2 / o.rows, b = p / (2 * Math.PI);
  const wb = new Wobble(S, p, o);
  let th = 1.2, s = 0;
  const max = R / b;
  while (th < max) {
    const r = b * th, c = Math.cos(th), q = Math.sin(th);
    const x = cx + r * c, y = cy + r * q;
    wb.at(x, y, c, q, s, !o.round && (x < 0 || y < 0 || x > W || y > H));
    const ds = p * 0.05;
    th += ds / Math.sqrt(r * r + b * b); s += ds;
  }
  wb.cut();
  return wb.out;
}

function rows(S, W, H, o) {
  const a = o.angle * Math.PI / 180, ux = Math.cos(a), uy = Math.sin(a), vx = -uy, vy = ux;
  const p = Math.max(W, H) / o.rows;
  const ext = (Math.abs(vx) * W + Math.abs(vy) * H) / 2;
  const wb = new Wobble(S, p, o);
  let s = 0, dir = 1;
  const n = Math.max(1, Math.round(2 * ext / p));
  for (let k = 0; k < n; k++) {
    const t = -ext + (k + 0.5) * 2 * ext / n;
    const ox = W / 2 + vx * t, oy = H / 2 + vy * t;
    // Zeile auf das Bildrechteck beschneiden
    let t0 = -1e9, t1 = 1e9;
    for (const [o0, u, m] of [[ox, ux, W], [oy, uy, H]]) {
      if (Math.abs(u) < 1e-9) continue;
      const q0 = -o0 / u, q1 = (m - o0) / u;
      t0 = Math.max(t0, Math.min(q0, q1)); t1 = Math.min(t1, Math.max(q0, q1));
    }
    if (t1 - t0 < p * 0.5) continue;
    const L = t1 - t0, st = p * 0.05;
    for (let q = 0; q <= L; q += st) {
      const z = dir > 0 ? t0 + q : t1 - q;
      wb.at(ox + ux * z, oy + uy * z, vx, vy, s, false);
      s += st;
    }
    dir = -dir;
  }
  wb.cut();
  return wb.out;
}

// Ein Faden durchs ganze Bild: Punkte nach Dunkelheit verteilen (gewichtete Voronoi-Entspannung),
// kürzeste Rundreise suchen, als weiche Kurve zeichnen.
function thread(d, w, h, W, H, o) {
  let seed = 7;
  const rnd = () => { seed = (seed * 1664525 + 1013904223) >>> 0; return seed / 4294967296; };
  const D = new Float32Array(w * h);
  let sum = 0;
  for (let i = 0; i < D.length; i++) { const v = d[i] < 0.06 ? 0 : Math.pow(d[i], 1.35); D[i] = v; sum += v; }
  if (sum < 1) return [];
  const N = Math.max(50, Math.min(o.points, Math.floor(sum * 1.5)));
  const X = new Float32Array(N), Y = new Float32Array(N);
  let acc = 0, k = 0;
  const step = sum / N;
  for (let y = 0; y < h && k < N; y++) for (let q = 0; q < w && k < N; q++) {
    const x = y & 1 ? w - 1 - q : q;
    acc += D[y * w + x];
    while (acc >= step && k < N) { acc -= step; X[k] = x + rnd(); Y[k] = y + rnd(); k++; }
  }
  for (; k < N; k++) { X[k] = rnd() * w; Y[k] = rnd() * h; }
  const cell = Math.max(1.5, Math.sqrt(w * h / N)), gw = Math.ceil(w / cell) + 1, gh = Math.ceil(h / cell) + 1;
  const head = new Int32Array(gw * gh), nxt = new Int32Array(N);
  const build = () => {
    head.fill(-1);
    for (let i = 0; i < N; i++) { const c = Math.min(gh - 1, Y[i] / cell | 0) * gw + Math.min(gw - 1, X[i] / cell | 0); nxt[i] = head[c]; head[c] = i; }
  };
  const mx = new Float64Array(N), my = new Float64Array(N), mw = new Float64Array(N);
  for (let it = 0; it < 14; it++) {
    build(); mx.fill(0); my.fill(0); mw.fill(0);
    for (let y = 0; y < h; y++) {
      for (let x = 0; x < w; x++) {
        const v = D[y * w + x];
        if (!v) continue;
        const px = x + 0.5, py = y + 0.5, gx = px / cell | 0, gy = py / cell | 0;
        let b = -1, bd = 1e18;
        for (let r = 0; r < 12; r++) {
          if (b >= 0 && (r - 1) * cell * (r - 1) * cell > bd) break;
          for (let yy = Math.max(0, gy - r); yy <= gy + r && yy < gh; yy++) for (let xx = Math.max(0, gx - r); xx <= gx + r && xx < gw; xx++) {
            if (r && yy !== gy - r && yy !== gy + r && xx !== gx - r && xx !== gx + r) continue;
            for (let i = head[yy * gw + xx]; i >= 0; i = nxt[i]) { const dx = X[i] - px, dy = Y[i] - py, q = dx * dx + dy * dy; if (q < bd) { bd = q; b = i; } }
          }
        }
        if (b >= 0) { mx[b] += v * px; my[b] += v * py; mw[b] += v; }
      }
    }
    for (let i = 0; i < N; i++) if (mw[i]) { X[i] = mx[i] / mw[i]; Y[i] = my[i] / mw[i]; }
  }
  // Startreihenfolge: Hilbertkurve, danach 2-opt und Or-opt mit Nachbarlisten
  const hil = (x, y) => { let r = 0; for (let s = 512; s > 0; s >>= 1) { const rx = x & s ? 1 : 0, ry = y & s ? 1 : 0; r += s * s * ((3 * rx) ^ ry); if (!ry) { if (rx) { x = 1023 - x; y = 1023 - y; } const t = x; x = y; y = t; } } return r; };
  const m = 1023 / Math.max(w, h);
  const key = Float64Array.from({ length: N }, (_, i) => hil(X[i] * m | 0, Y[i] * m | 0));
  const T = Int32Array.from({ length: N }, (_, i) => i).sort((a, b) => key[a] - key[b]);
  build();
  const K = 8, NB = new Int32Array(N * K).fill(-1);
  for (let i = 0; i < N; i++) {
    const c = [], gx = X[i] / cell | 0, gy = Y[i] / cell | 0;
    for (let r = 2; r < 9 && c.length < K; r += 2) {
      c.length = 0;
      for (let yy = Math.max(0, gy - r); yy <= gy + r && yy < gh; yy++) for (let xx = Math.max(0, gx - r); xx <= gx + r && xx < gw; xx++)
        for (let j = head[yy * gw + xx]; j >= 0; j = nxt[j]) if (j !== i) c.push([(X[i] - X[j]) ** 2 + (Y[i] - Y[j]) ** 2, j]);
    }
    c.sort((a, b) => a[0] - b[0]);
    for (let j = 0; j < Math.min(K, c.length); j++) NB[i * K + j] = c[j][1];
  }
  const P = new Int32Array(N); for (let i = 0; i < N; i++) P[T[i]] = i;
  const dd = (a, b) => Math.hypot(X[a] - X[b], Y[a] - Y[b]);
  const reverse = (i, j) => { // offener Weg: Stück i..j umdrehen
    while (i < j) { const a = T[i], b = T[j]; T[i] = b; P[b] = i; T[j] = a; P[a] = j; i++; j--; }
  };
  const t0 = Date.now();
  for (let pass = 0, better = true; better && pass < 60 && Date.now() - t0 < 6000; pass++) {
    better = false;
    for (let i = 0; i < N - 1; i++) {
      const a = T[i], b = T[i + 1], dab = dd(a, b);
      for (let q = 0; q < K; q++) {
        const c = NB[a * K + q]; if (c < 0) break;
        const dac = dd(a, c); if (dac >= dab) break;
        const j = P[c]; if (j >= N - 1) continue;
        const e = T[j + 1];
        if (dac + dd(b, e) < dab + dd(c, e) - 1e-6) { if (i < j) reverse(i + 1, j); else reverse(j + 1, i); better = true; break; }
      }
    }
    // Or-opt: kurze Stücke an bessere Stelle setzen
    for (let len = 1; len <= 3; len++) for (let i = 1; i + len < N; i++) {
      const a = T[i - 1], b = T[i], c = T[i + len - 1], e = T[i + len];
      const gain = dd(a, b) + dd(c, e) - dd(a, e);
      if (gain < 1e-6) continue;
      for (let q = 0; q < K; q++) {
        const f = NB[b * K + q]; if (f < 0) break;
        if (dd(b, f) >= gain) break;
        const j = P[f]; if (j >= i - 1 && j < i + len) continue;
        if (j + 1 >= N) continue;
        const g = T[j + 1];
        // f - c..b - g  oder  f - b..c - g
        const o1 = dd(f, b) + dd(c, g) - dd(f, g), o2 = dd(f, c) + dd(b, g) - dd(f, g);
        if (Math.min(o1, o2) < gain - 1e-6) {
          // Verschieben = zwei Umkehrungen, bei o2 bleibt das Stück gedreht
          if (j > i) { reverse(i, j); reverse(i, j - len); if (o1 <= o2) reverse(j - len + 1, j); }
          else { reverse(j + 1, i + len - 1); reverse(j + 1 + len, i + len - 1); if (o1 <= o2) reverse(j + 1, j + len); }
          better = true; break;
        }
      }
    }
  }
  // sehr lange Sprünge am Ende nicht zeichnen
  const kx = W / w, ky = H / h, c = o.curl / 6;
  const pts = [];
  for (let i = 0; i < N - 1; i++) {
    const g = (j) => { const t = T[Math.max(0, Math.min(N - 1, j))]; return [X[t] * kx, Y[t] * ky]; };
    const [a, b, e, f] = [g(i - 1), g(i), g(i + 1), g(i + 2)];
    const L = Math.hypot(e[0] - b[0], e[1] - b[1]), n = o.curl > 0.05 ? Math.max(2, Math.min(6, Math.round(L / 3))) : 1;
    // Tangenten begrenzen, damit lange Nachbarkanten keine Schlaufen werfen
    const lim = (v) => { const l = Math.hypot(v[0], v[1]), z = l > 2.2 * L ? 2.2 * L / l : 1; return [v[0] * z * c, v[1] * z * c]; };
    const u = lim([e[0] - a[0], e[1] - a[1]]), v = lim([f[0] - b[0], f[1] - b[1]]);
    for (let z = 0; z < n; z++) {
      const t = z / n, q = 1 - t, A = q * q * q, B = 3 * q * q * t, C = 3 * q * t * t, E = t * t * t;
      pts.push(A * b[0] + B * (b[0] + u[0] * 1.6) + C * (e[0] - v[0] * 1.6) + E * e[0], A * b[1] + B * (b[1] + u[1] * 1.6) + C * (e[1] - v[1] * 1.6) + E * e[1]);
    }
  }
  pts.push(X[T[N - 1]] * kx, Y[T[N - 1]] * ky);
  return [Float32Array.from(pts)];
}

// Kanten entlang ihrer Laufrichtung geglättet (flussgeführte Gauß-Differenz), dann Mittellinien
function edgeLines(lum, w, h, o, s1 = 1.0) {
  const N = w * h;
  // örtlicher Kontrastausgleich, damit auch Gesichter im Schatten Linien bekommen
  const mean = blur(lum, w, h, w * 0.06), sq = blur(lum.map((v, i) => (v - mean[i]) ** 2), w, h, w * 0.06);
  const I0 = new Float32Array(N);
  for (let i = 0; i < N; i++) I0[i] = 0.5 + (lum[i] - mean[i]) / (Math.sqrt(sq[i]) + 0.09) * 0.22 + (mean[i] - 0.5) * 0.35;
  const I = blur(I0, w, h, 0.9);
  // Strukturtensor
  const A = new Float32Array(N), B = new Float32Array(N), C = new Float32Array(N);
  for (let y = 1; y < h - 1; y++) for (let x = 1; x < w - 1; x++) {
    const i = y * w + x;
    const gx = (I[i + 1] - I[i - 1]) * 2 + I[i + 1 - w] - I[i - 1 - w] + I[i + 1 + w] - I[i - 1 + w];
    const gy = (I[i + w] - I[i - w]) * 2 + I[i + w - 1] - I[i - w - 1] + I[i + w + 1] - I[i - w + 1];
    A[i] = gx * gx; B[i] = gx * gy; C[i] = gy * gy;
  }
  const a = blur(A, w, h, 2.4), b = blur(B, w, h, 2.4), c = blur(C, w, h, 2.4);
  const tx = new Float32Array(N), ty = new Float32Array(N);
  for (let i = 0; i < N; i++) {
    const th = 0.5 * Math.atan2(2 * b[i], a[i] - c[i]); // Richtung des Gradienten
    tx[i] = -Math.sin(th); ty[i] = Math.cos(th);
  }
  const S = sampler(I, w, h);
  const s2 = 1.6 * s1, r = Math.ceil(5 * s1);
  const D = new Float32Array(N);
  const k1 = [], k2 = []; let z1 = 0, z2 = 0;
  for (let q = -r; q <= r; q++) { const u = Math.exp(-q * q / 2 / s1 / s1), v = Math.exp(-q * q / 2 / s2 / s2); k1.push(u); k2.push(v); z1 += u; z2 += v; }
  for (let y = r + 1; y < h - r - 1; y++) for (let x = r + 1; x < w - r - 1; x++) {
    const i = y * w + x, nx = ty[i], ny = -tx[i];
    let u = 0, v = 0;
    for (let q = -r; q <= r; q++) { const g = S(x + nx * q, y + ny * q); u += k1[q + r] * g; v += k2[q + r] * g; }
    D[i] = u / z1 - 0.985 * v / z2 - 0.0075;
  }
  // entlang der Linie mitteln
  const F = new Float32Array(N), len = Math.max(2, Math.round(o.flow * 2.5));
  for (let y = 1; y < h - 1; y++) for (let x = 1; x < w - 1; x++) {
    let v = D[y * w + x], n = 1;
    for (const dir of [1, -1]) {
      let px = x, py = y, vx = tx[y * w + x] * dir, vy = ty[y * w + x] * dir;
      for (let q = 1; q <= len; q++) {
        px += vx; py += vy;
        const xi = px + 0.5 | 0, yi = py + 0.5 | 0;
        if (xi < 1 || yi < 1 || xi >= w - 1 || yi >= h - 1) break;
        const j = yi * w + xi, g = Math.exp(-q * q / (len * len * 0.5));
        v += D[j] * g; n += g;
        const f = tx[j] * vx + ty[j] * vy < 0 ? -1 : 1;
        vx = tx[j] * f; vy = ty[j] * f;
      }
    }
    F[y * w + x] = v / n;
  }
  // Schwelle über Anteil: die stärksten x % werden Linie, schwache nur im Anschluss an starke
  const neg = []; for (let i = 0; i < N; i++) if (F[i] < 0) neg.push(-F[i]);
  neg.sort((p, q) => q - p);
  const hiT = neg[Math.min(neg.length - 1, Math.floor(N * (0.012 + 0.05 * o.sketch)))] || 1;
  const loT = neg[Math.min(neg.length - 1, Math.floor(N * (0.03 + 0.12 * o.sketch)))] || 1;
  const M = new Uint8Array(N), st = [];
  for (let y = 3; y < h - 3; y++) for (let x = 3; x < w - 3; x++) { const i = y * w + x; if (-F[i] > hiT) { M[i] = 1; st.push(i); } }
  while (st.length) { const i = st.pop(); for (const q of [1, -1, w, -w, w + 1, w - 1, -w + 1, -w - 1]) { const j = i + q; if (j > w && j < N - w && !M[j] && -F[j] > loT) { const x = j % w; if (x < 3 || x > w - 4) continue; M[j] = 1; st.push(j); } } }
  // Lücken schließen
  const mf = blur(Float32Array.from(M), w, h, 0.8);
  for (let i = 0; i < N; i++) M[i] = mf[i] > 0.42 ? 1 : 0;
  for (let i = 0; i < w; i++) M[i] = M[N - 1 - i] = 0;
  for (let y = 0; y < h; y++) M[y * w] = M[y * w + w - 1] = 0;
  thin(M, w, h);
  return skeletonLines(M, w, h);
}

function sketch(lum, w, h, W, H, o) {
  const lines = edgeLines(lum, w, h, o), out = [];
  const minL = 0.028 * Math.max(w, h) * (1.5 - o.sketch), kx = W / w;
  for (const l of lines) {
    if (l.length / 2 < minL) continue;
    out.push(smoothLine(l, 2 + o.flow * 0.5).map(v => v * kx + kx * 0.5));
  }
  if (o.shade) {
    // dunkle Flächen: lockere Schräglinien, weich ausgefranst
    const dark = blur(lum, w, h, w * 0.008), g = w / 95, dx = Math.SQRT1_2;
    for (let t = -h; t < w; t += g * Math.SQRT2) {
      let cur = [];
      const end = () => { const n = cur.length; if (n >= 4 && Math.hypot(cur[n - 2] - cur[0], cur[n - 1] - cur[1]) > g * 2.2) out.push(Float32Array.from([cur[0], cur[1], cur[n - 2], cur[n - 1]].map(v => v * kx))); cur = []; };
      for (let q = 0; q < h * Math.SQRT2; q += 1.2) {
        const x = t + q * dx, y = h - 1 - q * dx; // steigt nach rechts
        if (x < 3 || x > w - 4 || y < 3 || y > h - 4) { end(); continue; }
        if (dark[(y | 0) * w + (x | 0)] < 0.2) cur.push(x, y); else end();
      }
      end();
    }
  }
  return out;
}

// Kuwahara-Filter: glättet zu ruhigen Flächen mit scharfen Kanten, der typische Comic-Look
function flatten(src, w, h, r) {
  const I = new Float64Array((w + 1) * (h + 1)), Q = new Float64Array((w + 1) * (h + 1)), W1 = w + 1;
  for (let y = 0; y < h; y++) for (let x = 0, a = 0, b = 0; x < w; x++) {
    const v = src[y * w + x]; a += v; b += v * v;
    I[(y + 1) * W1 + x + 1] = I[y * W1 + x + 1] + a; Q[(y + 1) * W1 + x + 1] = Q[y * W1 + x + 1] + b;
  }
  const out = new Float32Array(w * h);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let best = 1e9, m = 0;
    for (let q = 0; q < 4; q++) {
      const x0 = Math.max(0, q & 1 ? x : x - r), x1 = Math.min(w, (q & 1 ? x + r : x) + 1);
      const y0 = Math.max(0, q & 2 ? y : y - r), y1 = Math.min(h, (q & 2 ? y + r : y) + 1), n = (x1 - x0) * (y1 - y0);
      const f = (T) => T[y1 * W1 + x1] - T[y0 * W1 + x1] - T[y1 * W1 + x0] + T[y0 * W1 + x0];
      const a = f(I) / n, v = f(Q) / n - a * a;
      if (v < best) { best = v; m = a; }
    }
    out[y * w + x] = m;
  }
  return out;
}

// Pinselstrich: hin auf der einen, zurück auf der anderen Seite, zu den Enden hin spitz
function brush(p, half) {
  const n = p.length / 2, L = [0];
  for (let i = 1; i < n; i++) L.push(L[i - 1] + Math.hypot(p[2 * i] - p[2 * i - 2], p[2 * i + 1] - p[2 * i - 1]));
  const T = L[n - 1], a = [], b = [], hw = Math.min(half, T * 0.05);
  const step = Math.max(1, Math.round(n / Math.max(4, T / 5)));
  for (let i = 0; i < n; i += (i + step >= n && i < n - 1) ? n - 1 - i : step) {
    const u = Math.max(0, i - 3), v = Math.min(n - 1, i + 3);
    const dx = p[2 * v] - p[2 * u], dy = p[2 * v + 1] - p[2 * u + 1], l = Math.hypot(dx, dy) || 1;
    const t = L[i] / T, z = hw * Math.pow(Math.sin(Math.PI * Math.min(1, Math.max(0, t))), 0.6);
    a.push(p[2 * i] - dy / l * z, p[2 * i + 1] + dx / l * z);
    b.push([p[2 * i] + dy / l * z, p[2 * i + 1] - dx / l * z]);
  }
  for (let i = b.length - 1; i >= 0; i--) a.push(b[i][0], b[i][1]);
  // breite Striche in der Mitte noch einmal nachfahren, sonst bleibt ein weißer Spalt
  if (hw > 1.8) for (let i = 0; i < n; i += step) a.push(p[2 * i], p[2 * i + 1]);
  return Float32Array.from(a);
}

// Fläche -> Umriss und Zickzack-Füllung in möglichst wenigen Zügen
function fillMask(field, w, h, k, iso, minArea, spacing, angle, edge, out) {
  const rings = [];
  for (const l of marchingSquares(field, w, h, iso, 1)) {
    if (!l.closed || l.pts.length < 8) continue;
    if (Math.abs(ringArea(l.pts)) < minArea) continue;
    const f = new Float32Array(l.pts.length * 2 + 2);
    l.pts.concat([l.pts[0]]).forEach((q, i) => { f[2 * i] = q[0]; f[2 * i + 1] = q[1]; });
    const g = smoothLine(f, 2.2), ring = [];
    for (let i = 0; i < g.length; i += 2) ring.push([(g[i] + 0.5) * k, (g[i + 1] + 0.5) * k]);
    const s = simplify(ring, 0.5);
    if (s.length < 4) continue;
    rings.push(s);
    if (edge) out.push(Float32Array.from(s.concat([s[0]]).flat()));
  }
  if (!rings.length) return;
  let cur = null;
  const end = () => { if (cur) out.push(Float32Array.from(cur)); cur = null; };
  for (const [a, b] of hatchRings(rings, angle, spacing)) {
    if (edge && cur && Math.hypot(cur[cur.length - 2] - a[0], cur[cur.length - 1] - a[1]) < spacing * 2.4) cur.push(a[0], a[1], b[0], b[1]);
    else { end(); if (edge || Math.hypot(a[0] - b[0], a[1] - b[1]) > spacing * 2) cur = [a[0], a[1], b[0], b[1]]; }
  }
  end();
}

// Comic in Schwarz-Weiß: beruhigte Flächen, tiefes Schwarz, Halbschatten als Strichraster, Pinsellinien
function comic(lum, w, h, W, H, o) {
  const k = W / w, out = [], big = Math.max(w, h);
  const flat = blur(flatten(flatten(lum, w, h, Math.round(big / 130)), w, h, Math.round(big / 180)), w, h, 1.3);
  const sorted = Float32Array.from(flat).sort(), at = (q) => sorted[Math.min(sorted.length - 1, Math.max(0, Math.floor(q * sorted.length)))];
  // Schwarz nur, wo es auch wirklich dunkel ist
  const tb = o.black < 0.03 ? -1 : Math.min(at(0.05 + 0.5 * o.black), 0.1 + 0.42 * o.black);
  if (o.half) {
    const tm = Math.min(0.62, Math.max(tb, 0) + 0.2), m = flat.map(v => (v < tb ? 1 : v));
    fillMask(m, w, h, k, tm, big * big * 0.0009, 9.5, -45, false, out);
  }
  if (tb > 0) fillMask(flat, w, h, k, tb, big * big * 0.00016, 3.3, 45, true, out);
  const minL = big * 0.04 * (1.5 - o.inkLines);
  for (const l of edgeLines(flat, w, h, { sketch: o.inkLines, flow: 5 }, 1.5)) {
    const n = l.length / 2;
    if (n < minL) continue;
    // Linien tief im Schwarz sieht man nicht
    let hid = 0;
    for (let i = 0; i < n; i++) if (flat[(l[2 * i + 1] | 0) * w + (l[2 * i] | 0)] < tb) hid++;
    if (hid > n * 0.75) continue;
    const p = smoothLine(l, 5).map(v => v * k + k * 0.5);
    out.push(o.bold < 0.05 ? p : brush(p, 0.8 + 3 * o.bold));
  }
  return out;
}

function thin(M, w, h) { // Zhang-Suen
  let list = []; for (let i = 0; i < M.length; i++) if (M[i]) list.push(i);
  for (let ch = true; ch;) {
    ch = false;
    for (let s = 0; s < 2; s++) {
      const del = [];
      for (const i of list) {
        if (!M[i]) continue;
        const p2 = M[i - w], p3 = M[i - w + 1], p4 = M[i + 1], p5 = M[i + w + 1], p6 = M[i + w], p7 = M[i + w - 1], p8 = M[i - 1], p9 = M[i - w - 1];
        const n = p2 + p3 + p4 + p5 + p6 + p7 + p8 + p9;
        if (n < 2 || n > 6) continue;
        const t = (!p2 && p3) + (!p3 && p4) + (!p4 && p5) + (!p5 && p6) + (!p6 && p7) + (!p7 && p8) + (!p8 && p9) + (!p9 && p2);
        if (t !== 1) continue;
        if (s === 0 ? (p2 * p4 * p6 || p4 * p6 * p8) : (p2 * p4 * p8 || p2 * p6 * p8)) continue;
        del.push(i);
      }
      if (del.length) { ch = true; for (const i of del) M[i] = 0; }
    }
    list = list.filter(i => M[i]);
  }
}

// Pixelskelett -> Linienzüge; an Kreuzungen wird möglichst geradeaus weitergefahren
function skeletonLines(M, w, h) {
  const O = [1, w, -1, -w, w + 1, w - 1, -w - 1, -w + 1];
  const deg = (i) => { let n = 0; for (const o of O) n += M[i + o]; return n; };
  const V = Uint8Array.from(M), out = [], starts = [], all = [];
  for (let i = 0; i < M.length; i++) if (M[i]) { all.push(i); if (deg(i) === 1) starts.push(i); }
  const walk = (i) => {
    const l = [i]; V[i] = 0;
    for (;;) {
      const c = l[l.length - 1], b = l[Math.max(0, l.length - 7)];
      const dx = c % w - b % w, dy = (c / w | 0) - (b / w | 0), L = Math.hypot(dx, dy) || 1;
      let best = -1, bs = -9;
      for (const o of O) {
        const j = c + o; if (!V[j]) continue;
        const ex = j % w - c % w, ey = (j / w | 0) - (c / w | 0);
        const s = l.length < 2 ? 1 : (dx * ex + dy * ey) / L / Math.hypot(ex, ey);
        if (s > bs) { bs = s; best = j; }
      }
      if (best < 0 || (l.length > 6 && bs < -0.25)) break;
      // Nachbarpixel im Treppenmuster mit abhaken
      for (const o of [1, -1, w, -w]) { const j = c + o; if (j !== best && V[j] && Math.abs(j % w - best % w) <= 1 && Math.abs((j / w | 0) - (best / w | 0)) <= 1 && deg(j) < 3) V[j] = 0; }
      V[best] = 0; l.push(best);
    }
    return l;
  };
  const push = (l) => { const p = new Float32Array(l.length * 2); l.forEach((i, k) => { p[k * 2] = i % w; p[k * 2 + 1] = i / w | 0; }); out.push(p); };
  for (const i of starts) if (V[i]) push(walk(i));
  for (const i of all) if (V[i]) { const a = walk(i), b = walk(i); push(b.length > 1 ? b.reverse().concat(a.slice(1)) : a); }
  return out;
}

function smoothLine(p, sigma) {
  const n = p.length / 2, r = Math.min(Math.ceil(sigma * 2.5), n - 1), o = new Float32Array(p.length);
  const closed = n > 12 && Math.hypot(p[0] - p[2 * n - 2], p[1] - p[2 * n - 1]) < 2.5;
  for (let i = 0; i < n; i++) {
    const m = closed ? r : Math.min(r, i, n - 1 - i);
    let x = 0, y = 0, s = 0;
    for (let k = -m; k <= m; k++) { const j = closed ? (i + k + n) % n : i + k, g = Math.exp(-k * k / (2 * sigma * sigma)); x += g * p[2 * j]; y += g * p[2 * j + 1]; s += g; }
    o[2 * i] = x / s; o[2 * i + 1] = y / s;
  }
  return o;
}

export function lineArt(mode, lum, w, h, opt) {
  const o = { ...LINE_DEFAULTS, ...opt };
  const k = 1000 / Math.max(w, h), W = w * k, H = h * k;
  let strokes;
  if (mode === 'sketch') {
    const d = tone(lum, { ...o, contrast: 0.32 });
    strokes = sketch(d.map(v => 1 - v), w, h, W, H, o);
  } else if (mode === 'comic') {
    const d = tone(lum, { ...o, contrast: 0.42 });
    strokes = comic(d.map(v => 1 - v), w, h, W, H, o);
  } else {
    const d = tone(lum, o);
    if (mode === 'thread') strokes = thread(d, w, h, W, H, o);
    else {
      const p = Math.max(w, h) / (mode === 'spiral' ? o.rows * 2 : o.rows);
      const s0 = sampler(blur(d, w, h, p * 0.35), w, h), S = (x, y) => s0(x / k - 0.5, y / k - 0.5);
      strokes = mode === 'spiral' ? spiral(S, W, H, o) : rows(S, W, H, o);
    }
  }
  return { strokes, width: W, height: H };
}
