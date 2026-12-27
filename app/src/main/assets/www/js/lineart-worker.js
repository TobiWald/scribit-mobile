import { lineArt } from './lineart.js';
self.onmessage = (e) => {
  const { id, mode, lum, w, h, opt } = e.data;
  try {
    const r = lineArt(mode, lum, w, h, opt);
    self.postMessage({ id, r }, r.strokes.map(s => s.buffer));
  } catch (err) { self.postMessage({ id, error: String(err && err.message || err) }); }
};
