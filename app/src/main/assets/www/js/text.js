// Text -> Linien. Drei Schriftarten-Gruppen:
//   script  = Schreibschrift, wird auf Wunsch zu einem einzigen Zug verbunden
//   single  = Einstrich-Schrift
//   outline = normale Schrift, nur der Umriss
// Schriftdaten: fonts/*.json, 1000er Geviert, y nach oben (gebaut mit tools/build-fonts.py).

import { designBBox } from './geometry.js';
import { parsePathD } from './svgimport.js';

export const FONTS = [
  ['lateinisch', 'Lateinisch', 'script'], ['schulheft', 'Schulheft', 'script'], ['fueller', 'Füller', 'script'],
  ['boulevard', 'Boulevard', 'script'], ['schleife', 'Schleife', 'script'], ['tanz', 'Tanz', 'script'],
  ['neonreklame', 'Neonreklame', 'script'], ['surfer', 'Surfer', 'script'], ['einladung', 'Einladung', 'script'], ['gravur', 'Gravur', 'script'],
  ['klar', 'Klar', 'single'], ['architekt', 'Architekt', 'single'], ['raumschiff', 'Raumschiff', 'single'],
  ['maerchen', 'Märchen', 'single'], ['schreibmaschine', 'Schreibmaschine', 'single'],
  ['o-modern', 'Modern', 'outline'], ['o-plakat', 'Plakat', 'outline'], ['o-magazin', 'Magazin', 'outline'], ['o-scifi', 'Sci-Fi', 'outline'],
  ['o-rund', 'Rund', 'outline'], ['o-western', 'Western', 'outline'], ['o-fraktur', 'Fraktur', 'outline'], ['o-schild', 'Schild', 'outline'],
].map(([id, name, group]) => ({ id, name, group }));

export const TEXT_DEFAULTS = {
  text: '', font: 'lateinisch', group: 'script',
  connect: true,        // Buchstaben verbinden
  connectSpaces: true,  // Schwung über Leerzeichen
  noLift: false,        // auch i-Punkte und Satzzeichen ohne Absetzen
  align: 'center', lineHeight: 1.5, tracking: 0,
};

const cache = new Map();
export function loadFont(id) {
  if (!cache.has(id)) cache.set(id, fetch(new URL(`../fonts/${id}.json`, import.meta.url)).then(r => r.json()).catch(e => { cache.delete(id); throw e; }));
  return cache.get(id);
}

const d2 = (a, b) => (a[0] - b[0]) ** 2 + (a[1] - b[1]) ** 2;
const dist = (a, b) => Math.sqrt(d2(a, b));
function length(p) { let l = 0; for (let i = 1; i < p.length; i++) l += dist(p[i], p[i - 1]); return l; }

function dense(p, step = 14) {
  const out = [p[0]];
  for (let i = 1; i < p.length; i++) {
    const a = p[i - 1], b = p[i], n = Math.ceil(dist(a, b) / step);
    for (let k = 1; k <= n; k++) out.push([a[0] + (b[0] - a[0]) * k / n, a[1] + (b[1] - a[1]) * k / n]);
  }
  return out;
}
const rev = (p) => p.slice().reverse();

function nearest(P, Q) {
  let bd = Infinity, bi = 0, bj = 0;
  for (let i = 0; i < P.length; i++) for (let j = 0; j < Q.length; j++) {
    const d = d2(P[i], Q[j]);
    if (d < bd) { bd = d; bi = i; bj = j; }
  }
  return { d: Math.sqrt(bd), i: bi, j: bj };
}

// Alle Striche eines Buchstabens zu einem Zug: Querstriche werden als Abstecher eingefügt,
// der auf der schon gezogenen Linie zurückläuft und deshalb unsichtbar bleibt.
function weave(strokes, reach, stems = false) {
  if (!strokes.length) return { main: null, loose: [] };
  const rest = strokes.map(s => dense(s));
  rest.sort((a, b) => length(b) - length(a));
  let main = rest.shift();
  if (dist(main[0], main[main.length - 1]) > 1 && main[0][0] > main[main.length - 1][0]) main = rev(main);
  for (;;) {
    let best = null, bk = -1;
    rest.forEach((s, k) => {
      const n = nearest(main, s);
      // lange Teile (Stamm von T, P, R) gehören immer zum Zug, nur Punkte dürfen lose bleiben
      if (n.d > (stems && length(s) > 220 ? 200 : reach)) return;
      if (!best || n.d < best.d) { best = n; bk = k; } });
    if (!best) break;
    let s = rest.splice(bk, 1)[0];
    const { i, j } = best, last = s.length - 1;
    const loop = dist(s[0], s[last]) < 2;
    const atEnd = i >= main.length - 2, atStart = i <= 1;
    if (loop) {
      const l = s.slice(j).concat(s.slice(1, j + 1));
      main = main.slice(0, i + 1).concat(l, main.slice(i));
    } else if (atEnd || atStart) {
      // Fortsetzung am Ende (oder Anfang): kurzer Rest zuerst, dann der lange Teil
      if (atEnd ? s[0][0] > s[last][0] : s[0][0] > s[last][0]) { s = rev(s); }
      const jj = nearest([main[i]], s).j;
      if (atEnd) main = main.slice(0, i + 1).concat(s.slice(0, jj + 1).reverse(), s);
      else main = s.concat(s.slice(jj).reverse(), main.slice(i));
    } else {
      const out = s.slice(j), back = s.slice(0, j + 1);
      const det = [].concat(out, rev(out), rev(back), back);
      main = main.slice(0, i + 1).concat(det, main.slice(i));
    }
  }
  return { main, loose: rest };
}

function bezier(a, b, c, d, n = 18) {
  const out = [];
  for (let k = 1; k < n; k++) {
    const t = k / n, u = 1 - t;
    out.push([0, 1].map(x => u ** 3 * a[x] + 3 * u * u * t * b[x] + 3 * u * t * t * c[x] + t ** 3 * d[x]));
  }
  return out;
}
function direction(p, i, step) {
  const q = p[Math.max(0, Math.min(p.length - 1, i + step))], a = p[i];
  const l = dist(a, q) || 1;
  return [(q[0] - a[0]) / l, (q[1] - a[1]) / l];
}

// Zurückfahren auf der eigenen Linie sieht man nicht, eine zusätzliche Verbindung schon.
const RE = 0.12;
const LOW = 110; // bis hier gilt ein Punkt als „auf der Grundlinie“

// Nächsten Buchstaben anhängen, wie bei einem Ein-Linien-Tattoo:
// 1. Berühren sich die Buchstaben, geht es dort unsichtbar weiter.
// 2. Sonst fährt der Stift auf dem Buchstaben zurück bis zur Grundlinie, läuft unten hinüber
//    und steigt am Fuß des nächsten Buchstabens ein. Nie von oben herunterfallen.
// base = Höhe der Grundlinie dieser Zeile
function link(path, tailFrom, next, space, base) {
  let bi = -1, bj = 0;
  const end = path.length - 1;
  if (!space) {
    let bc = Infinity;
    const cumB = [0]; for (let j = 1; j < next.length; j++) cumB.push(cumB[j - 1] + dist(next[j], next[j - 1]));
    let ca = 0;
    for (let i = end; i >= tailFrom; i--) {
      if (i < end) ca += dist(path[i], path[i + 1]);
      if (ca * RE > bc) break;
      const a = path[i];
      for (let j = 0; j < next.length; j++) {
        const c0 = (ca + cumB[j]) * RE;
        if (c0 > bc) break;
        const b = next[j], q = dist(a, b);
        // kleine Lücke zwischen auslaufendem und beginnendem Strich ist auch natürlich
        const near = i > end - 3 && j < 3 && b[0] > a[0] && q < 95 && Math.abs(b[1] - a[1]) < 70;
        if (q > 24 && !near) continue;
        const c = c0 + q * 0.5;
        if (c < bc) { bc = c; bi = i; bj = j; }
      }
    }
  }
  if (bi >= 0) {
    for (let i = end - 1; i >= bi; i--) path.push(path[i]);
    const a = path[path.length - 1], b = next[bj], d = dist(a, b);
    if (d > 24) {
      const e = direction(path, path.length - 1, -3), f = direction(next, bj, 3);
      path.push(...bezier(a, [a[0] - e[0] * d * 0.33, a[1] - e[1] * d * 0.33], [b[0] - f[0] * d * 0.3, b[1] - f[1] * d * 0.3], b, 10));
    }
  } else {
    // Ausstieg: läuft der Buchstabe rechts unten aus, von dort; sonst am rechten Fußpunkt
    let maxX = -Infinity, foot = -1, low = end;
    for (let i = tailFrom; i <= end; i++) {
      const p = path[i], y = p[1] - base;
      if (p[0] > maxX) maxX = p[0];
      if (p[1] < path[low][1]) low = i;
      if (y > -40 && y < LOW && (foot < 0 || p[0] >= path[foot][0])) foot = i;
    }
    const ye = path[end][1] - base;
    bi = ye > -60 && ye < 230 && path[end][0] > maxX - 40 ? end : foot >= 0 ? foot : low;
    for (let i = end - 1; i >= bi; i--) path.push(path[i]);
    // Einstieg: linker Fußpunkt des nächsten Buchstabens
    bj = -1; let lowJ = 0;
    next.forEach((p, j) => {
      const y = p[1] - base;
      if (p[1] < next[lowJ][1]) lowJ = j;
      if (y > -40 && y < LOW && (bj < 0 || p[0] < next[bj][0] - 0.5)) bj = j;
    });
    if (bj < 0) bj = lowJ;
    const a = path[path.length - 1], b = next[bj], d = Math.max(dist(a, b), 1);
    const e = direction(path, path.length - 1, -3), out = bi === end && -e[0] > 0.3 ? [-e[0], -e[1]] : [1, 0];
    const dip = space ? Math.min(45, d * 0.12) : 0, h = d * 0.42;
    path.push(...bezier(a, [a[0] + out[0] * h, a[1] + out[1] * h * 0.6 - dip], [b[0] - h, Math.min(b[1], base + 20) - dip], b, 24));
  }
  const from = path.length;
  for (let j = bj; j > 0; j--) path.push(next[j]);
  for (const p of next) path.push(p);
  return from;
}

const isLetter = (c) => /\p{L}/u.test(c);

export function layoutText(font, opt) {
  const o = { ...TEXT_DEFAULTS, ...opt };
  const G = font.glyphs, group = font.group;
  const strokes = [], missing = new Set();
  const lines = o.text.replace(/\r/g, '').split('\n');
  const lh = 1000 * o.lineHeight;
  const joined = group !== 'outline' && o.connect;
  const strict = joined && o.noLift;
  const rows = lines.map((line) => {
    let x = 0; const items = [];
    const cs = [...line.normalize('NFC')];
    cs.forEach((ch, i) => {
      if (ch === ' ' || ch === '\t') { x += (G[' '] ? G[' '][0] : 300) + o.tracking; items.push({ ch: ' ', x }); return; }
      let g = G[ch];
      if (!g) g = G[ch.toUpperCase()] || G[ch.normalize('NFD')[0]];
      if (!g) { missing.add(ch); return; }
      if (font.ctx && font.ctx.fin[ch]) {
        const c = font.ctx, prev = cs[i - 1], next = cs[i + 1];
        const a = c.pair[prev + ch], b = c.pair[ch + next];
        const form = !b && a ? c.fin[ch][0] : a ? a[0] : c.ini[ch];
        const st = c.forms[form].concat(b && b[2] >= 0 && joined ? c.forms[b[2]].map(s => s.map((v, k) => k % 2 ? v : v + b[1])) : []);
        items.push({ ch, x, g: [0, st] });
        x += (b ? b[1] : c.fin[ch][1]) + o.tracking;
        return;
      }
      items.push({ ch, x, g });
      x += g[0] + o.tracking + ((font.kern && font.kern[ch + (cs[i + 1] || '')]) || 0);
    });
    return { items, w: Math.max(0, x - o.tracking) };
  });
  const W = Math.max(1, ...rows.map(r => r.w));
  let carry = null, carryFrom = 0; // Zug über mehrere Zeilen (nur ganz ohne Absetzen)
  rows.forEach((row, ri) => {
    const ox = o.align === 'left' ? 0 : o.align === 'right' ? W - row.w : (W - row.w) / 2;
    const oy = -ri * lh;
    const put = (pts) => { if (pts && pts.length > 1) strokes.push({ pts: thin(pts).map(p => [p[0], -p[1]]), color: [27, 27, 31], closed: false, kind: 'line' }); };
    if (group === 'outline') {
      for (const it of row.items) {
        if (!it.g) continue;
        if (!it.g.polys) Object.defineProperty(it.g, 'polys', { value: parsePathD(it.g[1], 6).map(s => s.pts), enumerable: false });
        for (const p of it.g.polys) {
          const pts = p.map(q => [q[0] + it.x + ox, -(q[1] + oy)]);
          if (pts.length > 2) strokes.push({ pts, color: [27, 27, 31], closed: true, kind: 'line' });
        }
      }
      return;
    }
    let path = carry, from = carryFrom, pending = [], gap = !!carry;
    carry = null;
    const flush = () => { put(path); path = null; pending.forEach(put); pending = []; };
    for (const it of row.items) {
      if (it.ch === ' ') { if (!(joined && o.connectSpaces)) flush(); gap = true; continue; }
      const st = it.g[1].map(s => { const p = []; for (let i = 0; i < s.length; i += 2) p.push([s[i] + it.x + ox, s[i + 1] + oy]); return p; });
      if (!joined) { st.forEach(put); continue; }
      if (!isLetter(it.ch) && !strict) { const w = weave(st, 10); pending.push(w.main, ...w.loose); continue; }
      const { main, loose } = weave(st, strict ? Infinity : 45, true);
      pending.push(...loose);
      if (!main) continue;
      if (!path) { path = main.slice(); from = 0; } else from = link(path, from, main, gap, oy);
      gap = false;
    }
    if (strict && ri < rows.length - 1 && path) { carry = path; carryFrom = from; pending.forEach(put); } else flush();
  });
  if (carry) strokes.push({ pts: thin(carry).map(p => [p[0], -p[1]]), color: [27, 27, 31], closed: false, kind: 'line' });
  const design = { name: o.text.trim().split('\n')[0].slice(0, 32) || 'Text', source: 'text', strokes, fills: [], warnings: [] };
  if (missing.size) design.warnings.push('Diese Zeichen gibt es in der Schrift nicht: ' + [...missing].join(' '));
  design.bbox = designBBox(design);
  return design;
}

// Zwischenpunkte auf Geraden wieder entfernen, Umkehrpunkte behalten
function thin(p) {
  const out = [p[0]];
  for (let i = 1; i < p.length - 1; i++) {
    const a = out[out.length - 1], b = p[i], c = p[i + 1];
    if (dist(a, b) < 0.5) continue;
    const ux = b[0] - a[0], uy = b[1] - a[1], vx = c[0] - b[0], vy = c[1] - b[1];
    const cr = Math.abs(ux * vy - uy * vx), dt = ux * vx + uy * vy;
    if (dt > 0 && cr < 0.6 * Math.hypot(vx, vy) && Math.hypot(ux, uy) < 60) continue;
    out.push(b);
  }
  out.push(p[p.length - 1]);
  return out;
}
