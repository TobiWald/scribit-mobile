// Ablauf in echter Zeit: für jeden Planschritt Position, Zeitpunkt und Stift.
// Grundlage für Dauer, Wiedergabe in der App und die AR-Ansicht.

import { compileStep } from './gcode.js';

export const PACKET_GAP = 1.2; // s Lücke zwischen zwei Paketen

export function buildTimeline(plan, cfg, budget = 1300) {
  const n = plan.steps.length;
  const xs = new Float32Array(n), ys = new Float32Array(n), t = new Float64Array(n);
  const draw = new Uint8Array(n), pass = new Int16Array(n);
  const r = plan.robot || {};
  const st = { L: r.L, R: r.R, z: 0, slot: r.penSlot ?? 0, feed: cfg.feedDraw };
  let x = plan.start.x, y = plan.start.y, down = 0, ps = 0, time = 0, bytes = 0;
  for (let i = 0; i < n; i++) {
    const s = plan.steps[i];
    if (s.k === 'down') down = 1; else if (s.k === 'up') down = 0;
    if (s.pass !== undefined) ps = s.pass;
    const c = compileStep(s, st, plan, cfg);
    let b = 0;
    for (const l of c.lines) b += l.length + 1;
    bytes += b;
    time += c.time + b / budget * PACKET_GAP;
    if (s.k === 'move') { x = s.x; y = s.y; draw[i] = s.draw && down ? 1 : 0; }
    xs[i] = x; ys[i] = y; pass[i] = ps; t[i] = time;
  }
  return { n, xs, ys, t, draw, pass, total: time, bytes };
}

// Zeit -> Schrittposition mit Nachkommaanteil
export function stepAt(tl, time) {
  if (time <= 0) return 0;
  if (time >= tl.total) return tl.n;
  let a = 0, b = tl.n - 1;
  while (a < b) { const m = (a + b) >> 1; if (tl.t[m] < time) a = m + 1; else b = m; }
  const t0 = a ? tl.t[a - 1] : 0, d = tl.t[a] - t0;
  return a + (d > 0 ? (time - t0) / d : 0);
}

// Kompakt für die native AR-Ansicht: Float32 x, y, Zeit, Durchgang (-1 = Leerfahrt), Base64
export function packTimeline(tl, start) {
  const a = new Float32Array((tl.n + 1) * 4);
  a.set([start.x, start.y, 0, -1]);
  for (let i = 0; i < tl.n; i++) a.set([tl.xs[i], tl.ys[i], tl.t[i], tl.draw[i] ? tl.pass[i] : -1], (i + 1) * 4);
  const u = new Uint8Array(a.buffer);
  let s = '';
  for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000));
  return btoa(s);
}
