// Bühne im Motiv-Tab: Der Roboter hängt an zwei Fäden an der Oberkante und malt das Motiv im Zeitraffer.

import { InkLayer, drawRobot } from './preview.js';
import { stepAt } from './timeline.js';

const DUR = 4200, OUT = 700;

export class Stage {
  constructor(canvas) {
    this.c = canvas; this.x = canvas.getContext('2d');
    this.ink = new InkLayer(); this.t0 = 0; this.raf = 0;
    new ResizeObserver(() => { this.size(); this.draw(1, 1); }).observe(canvas);
    canvas.addEventListener('click', () => this.play());
  }
  size() {
    const r = this.c.getBoundingClientRect(), d = Math.min(2.5, window.devicePixelRatio || 1);
    if (r.width < 2) return;
    this.d = d; this.c.width = Math.round(r.width * d); this.c.height = Math.round(r.height * d);
  }
  set(plan, tl, penW, animate) {
    this.plan = plan; this.tl = tl; this.penW = penW;
    this.ink = new InkLayer();
    if (plan) { this.ink.sx = plan.start.x; this.ink.sy = plan.start.y; }
    let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
    if (tl) for (let i = 0; i < tl.n; i++) if (tl.draw[i]) { x0 = Math.min(x0, tl.xs[i]); x1 = Math.max(x1, tl.xs[i]); y0 = Math.min(y0, tl.ys[i]); y1 = Math.max(y1, tl.ys[i]); }
    this.bb = isFinite(x0) ? [x0, y0, x1, y1] : null;
    if (animate) this.play(); else { cancelAnimationFrame(this.raf); this.draw(1, 1); }
  }
  play() {
    cancelAnimationFrame(this.raf);
    if (!this.bb || matchMedia('(prefers-reduced-motion: reduce)').matches) { this.draw(1, 1); return; }
    const t0 = performance.now();
    const f = (now) => {
      const e = now - t0, a = Math.min(1, Math.max(0, e / DUR)), b = Math.min(1, Math.max(0, (e - DUR) / OUT));
      this.draw(a, b);
      if (b < 1 && this.c.offsetParent) this.raf = requestAnimationFrame(f); else this.draw(1, 1);
    };
    this.raf = requestAnimationFrame(f);
  }
  // a = Fortschritt der Zeichnung, b = Roboter zieht sich nach oben zurück
  draw(a, b) {
    if (!this.d) this.size();
    if (!this.d) return;
    const x = this.x, W = this.c.width, H = this.c.height, d = this.d;
    x.setTransform(1, 0, 0, 1, 0, 0); x.clearRect(0, 0, W, H);
    let rx = W / 2, ry = H * 0.34, pen = null, home = !this.bb;
    if (this.bb) {
      const [x0, y0, x1, y1] = this.bb, pw = Math.max(1, x1 - x0), ph = Math.max(1, y1 - y0);
      const top = 26 * d, bot = 74 * d, side = 26 * d;
      const s = Math.min((W - 2 * side) / pw, (H - top - bot) / ph);
      const m = { s, ox: (W - pw * s) / 2 - x0 * s, oy: top + (H - top - bot - ph * s) / 2 - y0 * s };
      x.setTransform(s, 0, 0, s, m.ox, m.oy);
      const colors = this.plan.passes.map(p => p.color);
      const at = this.ink.render(x, this.tl, colors, m, a >= 1 ? this.tl.n : stepAt(this.tl, a * this.tl.total), Math.max(this.penW, 1.05 * d / s));
      rx = at.x * s + m.ox; ry = at.y * s + m.oy; pen = at.color;
      if (a >= 1) { this.last = this.last || [rx, ry]; const e = b * b; rx = this.last[0] + (W / 2 - this.last[0]) * e; ry = this.last[1] + (-60 * d - this.last[1]) * e; } else this.last = [rx, ry];
      if (b >= 1) return;
    }
    x.setTransform(1, 0, 0, 1, 0, 0);
    const r = (home ? 34 : 19) * d;
    x.strokeStyle = 'rgba(45,41,36,.75)'; x.lineWidth = 1.2 * d;
    x.beginPath(); x.moveTo(0, 0); x.lineTo(rx - r * 0.5, ry - r * 0.7); x.moveTo(W, 0); x.lineTo(rx + r * 0.5, ry - r * 0.7); x.stroke();
    drawRobot(x, rx, ry, r, home ? '#ff5b2e' : pen);
  }
}
