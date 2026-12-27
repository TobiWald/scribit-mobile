#!/usr/bin/env python3
"""Baut die Schriftdaten der App (assets/www/fonts/*.json) aus freien Schriften.
  python3 tools/build-fonts.py <node_modules>
Drei Quellen: fertige Einstrich-Schriften (EMS/Hershey), Mittellinien von Schreibschriften
(Skelettierung) und normale Schriften als reiner Umriss."""
import sys, os, re, json, html, glob, math
import numpy as np
from io import BytesIO
from fontTools.ttLib import TTFont
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.recordingPen import DecomposingRecordingPen
from fontTools.pens.transformPen import TransformPen
import uharfbuzz as hb, pathops, cairocffi as cairo
from skimage.morphology import skeletonize
from scipy.ndimage import distance_transform_edt, gaussian_filter1d, convolve

NM = sys.argv[1]
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app/src/main/assets/www/fonts')
CHARS = ''.join(map(chr, range(33, 127))) + 'äöüÄÖÜßéèêáàçñ€§°–…„“”’·'
only = set(sys.argv[2:])

def rdp(p, tol):
    if len(p) < 3: return p
    a, b = p[0], p[-1]; d = b - a; L = np.hypot(*d)
    q = p[1:-1] - a
    dist = np.abs(q[:, 0] * d[1] - q[:, 1] * d[0]) / L if L > 1e-9 else np.hypot(q[:, 0], q[:, 1])
    i = int(dist.argmax())
    if dist[i] <= tol: return np.array([a, b])
    return np.vstack([rdp(p[:i + 2], tol)[:-1], rdp(p[i + 1:], tol)])

def save(id, name, group, note, glyphs, kern, asc, extra=None):
    o = {'id': id, 'name': name, 'group': group, 'note': note, 'cap': asc, 'glyphs': glyphs, 'kern': kern}
    o.update(extra or {})
    s = json.dumps(o, ensure_ascii=False, separators=(',', ':'))
    open(os.path.join(OUT, id + '.json'), 'w').write(s)
    print(id, len(glyphs), 'Zeichen', len(s) // 1024, 'KB')

# ---------- fertige Einstrich-Schriften ----------
def flat_svg(d):
    toks = re.findall(r'[A-Za-z]|-?\d*\.?\d+(?:e-?\d+)?', d); i = 0; out = []; cur = None; c = 'M'; x = y = 0
    def n():
        nonlocal i; v = float(toks[i]); i += 1; return v
    while i < len(toks):
        if toks[i].isalpha(): c = toks[i]; i += 1
        if c == 'M': x, y = n(), n(); cur = [[x, y]]; out.append(cur); c = 'L'
        elif c == 'L': x, y = n(), n(); cur.append([x, y])
        elif c == 'C':
            p = [n() for _ in range(6)]
            for k in range(1, 9):
                t = k / 8; u = 1 - t
                cur.append([u**3*x + 3*u*u*t*p[0] + 3*u*t*t*p[2] + t**3*p[4], u**3*y + 3*u*u*t*p[1] + 3*u*t*t*p[3] + t**3*p[5]])
            x, y = p[4], p[5]
        else: raise SystemExit('Pfadbefehl ' + c)
    return [np.array(s) for s in out if len(s) > 1]

def enc(strokes, tol=1.5):
    return [[int(round(v)) for p in rdp(np.asarray(s, float), tol) for v in p] for s in strokes]

def single(file, id, name, group, note):
    if only and id not in only: return
    t = open(f'{NM}/hersheytext/svg_fonts/{file}.svg', encoding='utf8').read(); g = {}
    for m in re.finditer(r'<glyph\s([^>]*?)/?>', t, re.S):
        a = m[1]; u = re.search(r'unicode="([^"]*)"', a)
        if not u: continue
        ch = html.unescape(u[1])
        if ch != ' ' and ch not in CHARS: continue
        w = re.search(r'horiz-adv-x="([^"]*)"', a); d = re.search(r'\sd="([^"]*)"', a)
        g[ch] = [round(float(w[1])) if w else 378, enc(flat_svg(d[1])) if d else []]
    cap = max(s[1::2][k] for s in g['H'][1] for k in range(len(s) // 2))
    save(id, name, group, note, g, {}, cap)

# ---------- Webfont laden ----------
def load(pkg, weight):
    f = f'{NM}/@fontsource/{pkg}/files/{pkg}-latin-{weight}-normal.woff2'
    ft = TTFont(f); ft.flavor = None; b = BytesIO(); ft.save(b)
    return ft, hb.Font(hb.Face(b.getvalue()))

def shape(font, text):
    b = hb.Buffer(); b.add_str(text); b.guess_segment_properties(); hb.shape(font, b, {'liga': False, 'dlig': False})
    return list(zip(b.glyph_infos, b.glyph_positions))

def kerning(font, adv, k):
    out = {}; L = [c for c in adv if c.isalpha() or c in '.,-']
    for a in L:
        for c in L:
            r = shape(font, a + c)
            if len(r) != 2: continue
            v = round((r[0][1].x_advance * k) - adv[a])
            if abs(v) >= 8: out[a + c] = v
    return out

def context(ft, font, gs, order, chars, k):
    """Schulschriften: Buchstabenform und Verbinder hängen von den Nachbarn ab."""
    forms = []; ids = {}
    def fid(sel):
        key = tuple((order[i.codepoint], round(p.x_offset), round(p.y_offset)) for i, p in sel)
        if key not in ids:
            st = []; x = 0
            for i, p in sel:
                st += [q + [(x + p.x_offset) * k, p.y_offset * k] for q in centerline(ft, gs, order[i.codepoint], k)]; x += p.x_advance
            ids[key] = len(forms); forms.append(enc(st, 1.3))
        return ids[key]
    def split(t, at):
        r = [z for z in shape(font, t) if z[0].cluster == at]
        main = [z for z in r if z[1].x_advance > 0 or order[z[0].codepoint].startswith('uni')]
        return main, [z for z in r if z not in main], round(sum(p.x_advance for _, p in r) * k)
    L = [c for c in chars if c.isalpha()]; low = [c for c in L if not c.isupper()]
    ini = {}; fin = {}; pair = {}
    for c in L:
        m, _, w = split(c + 'n', 0); ini[c] = fid(m)
        pre = '' if c.isupper() else 'n'
        m, _, w = split(pre + c, len(pre)); fin[c] = [fid(m), w]
    for a in L:
        for b in low:
            pre = '' if a.isupper() else 'n'; n = len(pre)
            _, con, w = split(pre + a + b + 'n', n); m, _, _ = split(pre + a + b + 'n', n + 1)
            pair[a + b] = [fid(m), w, fid(con) if con else -1]
    return {'forms': forms, 'ini': ini, 'fin': fin, 'pair': pair}

# ---------- Mittellinie ----------
SC = 0.6  # Pixel je Einheit (1000er Geviert)
def centerline(ft, gs, gname, k):
    rec = DecomposingRecordingPen(gs); gs[gname].draw(TransformPen(rec, (k, 0, 0, k, 0, 0)))
    if not rec.value: return []
    W, H, ox, oy = int(2200 * SC), int(2200 * SC), 500 * SC, 1500 * SC
    surf = cairo.ImageSurface(cairo.FORMAT_A8, W, H); c = cairo.Context(surf)
    c.translate(ox, oy); c.scale(SC, -SC); cur = (0, 0)
    def q(p1, p2):
        nonlocal cur
        c.curve_to(cur[0] + 2/3*(p1[0]-cur[0]), cur[1] + 2/3*(p1[1]-cur[1]), p2[0] + 2/3*(p1[0]-p2[0]), p2[1] + 2/3*(p1[1]-p2[1]), *p2); cur = p2
    for op, a in rec.value:
        if op == 'moveTo': c.move_to(*a[0]); cur = a[0]
        elif op == 'lineTo': c.line_to(*a[0]); cur = a[0]
        elif op == 'curveTo': c.curve_to(*a[0], *a[1], *a[2]); cur = a[2]
        elif op == 'qCurveTo':
            pts = list(a)
            if pts[-1] is None:  # Kontur nur aus Kontrollpunkten
                pts = pts[:-1]; m = ((pts[-1][0]+pts[0][0])/2, (pts[-1][1]+pts[0][1])/2)
                c.move_to(*m); cur = m; pts.append(m)
            for j in range(len(pts) - 2): q(pts[j], ((pts[j][0]+pts[j+1][0])/2, (pts[j][1]+pts[j+1][1])/2))
            q(pts[-2], pts[-1]) if len(pts) > 1 else c.line_to(*pts[0])
            cur = pts[-1]
        elif op == 'closePath': c.close_path()
    c.fill(); surf.flush()
    im = np.frombuffer(surf.get_data(), np.uint8).reshape(H, surf.get_stride())[:, :W] > 127
    if not im.any(): return []
    ys, xs = np.where(im); y0, x0 = ys.min() - 3, xs.min() - 3
    im = im[y0:ys.max() + 4, x0:xs.max() + 4]
    dt = distance_transform_edt(im); sk = skeletonize(im)
    P = trace_graph(sk, dt)
    return [np.column_stack([(p[:, 0] + x0 + .5 - ox) / SC, (oy - p[:, 1] - y0 - .5) / SC]) for p in P]

def trace_graph(sk, dt):
    pts = {(x, y) for y, x in zip(*np.where(sk))}
    N8 = [(1,0),(0,1),(-1,0),(0,-1),(1,1),(-1,1),(-1,-1),(1,-1)]
    def nb(p):
        r = []
        for dx, dy in N8:
            q = (p[0]+dx, p[1]+dy)
            if q not in pts: continue
            if dx and dy and ((p[0]+dx, p[1]) in pts or (p[0], p[1]+dy) in pts): continue
            r.append(q)
        return r
    nbs = {p: nb(p) for p in pts}
    nodes = {p for p in pts if len(nbs[p]) != 2}
    edges = []; seen = set()
    def walk(a, b):
        path = [a, b]
        while path[-1] not in nodes:
            n = [q for q in nbs[path[-1]] if q != path[-2]]
            if not n: break
            path.append(n[0])
            if path[-1] == a: break
        return path
    for a in nodes:
        for b in nbs[a]:
            if (a, b) in seen: continue
            p = walk(a, b); seen.add((p[0], p[1])); seen.add((p[-1], p[-2])); edges.append(p)
        if not nbs[a]: edges.append([a, a])
    cov = {q for e in edges for q in e}
    for p in pts:
        if p not in cov:
            path = walk(p, nbs[p][0]); cov.update(path); edges.append(path)
    # Knoten zusammenfassen: kurze Kanten zwischen Kreuzungen verschwinden
    parent = {q: q for e in edges for q in (e[0], e[-1])}
    def find(p):
        while parent.setdefault(p, p) != p: p = parent[p]
        return p
    R = lambda p: dt[p[1], p[0]]
    deg = {}
    for e in edges:
        for q in (e[0], e[-1]): deg[q] = deg.get(q, 0) + 1
    kept = []
    for e in edges:
        a, b = e[0], e[-1]; L = len(e)
        if deg[a] > 2 and deg[b] > 2 and a != b and L < 1.7 * max(R(a), R(b)): parent[find(a)] = find(b); continue
        if (deg[a] > 2) != (deg[b] > 2):  # Sporn am Rand der dicken Linie
            j = a if deg[a] > 2 else b
            if L < 1.35 * R(j) + 2: continue
        kept.append(e)
    groups = {}
    for p in list(parent): groups.setdefault(find(p), []).append(p)
    cen = {r: np.mean(g, 0) for r, g in groups.items()}
    E = []
    for e in kept:
        a, b = find(e[0]), find(e[-1]); q = np.array(e, float)
        ra, rb = R(e[0]), R(e[-1])
        if a == b and len(e) < 2.5 * ra and deg[e[0]] > 2: continue
        # Enden nahe der Kreuzung verwerfen und gerade zum Mittelpunkt ziehen
        ca = int(min(ra * .9, len(q) * .3)) if deg[e[0]] > 2 else 0
        cb = int(min(rb * .9, len(q) * .3)) if deg[e[-1]] > 2 else 0
        q = q[ca:len(q) - cb]
        ends = [deg[e[0]] == 1, deg[e[-1]] == 1]
        q = np.vstack([cen[a], q, cen[b]])
        E.append([a, b, q, ends, (ra, rb)])
    # an Knoten geradeaus weiterfahren
    inc = {}
    for i, e in enumerate(E): inc.setdefault(e[0], []).append((i, 0)); inc.setdefault(e[1], []).append((i, 1))
    link = {}
    for n, L in inc.items():
        def tan(i, s):
            q = E[i][2]; q = q if s == 0 else q[::-1]; m = min(len(q) - 1, 22); v = q[m] - q[0]; return v / (np.hypot(*v) + 1e-9)
        c = sorted((float(tan(*a) @ tan(*b)), a, b) for ia, a in enumerate(L) for b in L[ia+1:])
        for d, a, b in c:
            if (d < -.35 or len(L) == 2) and a not in link and b not in link: link[a] = b; link[b] = a
    used = set(); out = []
    order = sorted(range(len(E)), key=lambda i: 0 if ((i, 0) not in link or (i, 1) not in link) else 1)
    for i in order:
        if i in used: continue
        s = 0 if (i, 0) not in link else (1 if (i, 1) not in link else 0)
        chain = []; closed = False; cur = (i, s); st = E[i][3][s], E[i][4][s]
        while True:
            j, sd = cur
            if j in used: closed = True; break
            used.add(j); q = E[j][2]; chain.append(q if sd == 0 else q[::-1]); end = E[j][3][1 - sd], E[j][4][1 - sd]
            nx = link.get((j, 1 - sd))
            if nx is None: break
            cur = nx
        p = np.vstack([chain[0]] + [c[1:] for c in chain[1:]])
        p = p[np.r_[True, np.hypot(*np.diff(p, axis=0).T) > 1e-6]]
        if len(p) < 2:
            r = max(3, dt.max() * .35); p = np.array([[p[0][0] + r*math.cos(t), p[0][1] + r*math.sin(t)] for t in np.linspace(0, 2*math.pi, 9)]); out.append(p); continue
        # gleichmäßig abtasten und glätten
        L = np.r_[0, np.cumsum(np.hypot(*np.diff(p, axis=0).T))]; n = max(4, int(L[-1] / 2)); u = np.linspace(0, L[-1], n)
        p = np.column_stack([np.interp(u, L, p[:, 0]), np.interp(u, L, p[:, 1])])
        sg = min(5.0, n / 8)
        if closed or np.hypot(*(p[0] - p[-1])) < 1.5: p = np.column_stack([gaussian_filter1d(p[:-1, d], sg, mode='wrap') for d in (0, 1)]); p = np.vstack([p, p[0]])
        else:
            a, b = p[0].copy(), p[-1].copy(); q = np.column_stack([gaussian_filter1d(np.r_[2*p[0,d]-p[1:30][::-1,d], p[:,d], 2*p[-1,d]-p[-30:-1][::-1,d]], sg) for d in (0, 1)])
            k0 = len(p[1:30]); p = q[k0:k0 + n]; p[0], p[-1] = a, b
            m = min(8, n - 1)
            if st[0]: v = p[0] - p[m]; p = np.vstack([p[0] + v/(np.hypot(*v)+1e-9)*st[1]*.7, p])
            if end[0]: v = p[-1] - p[-1-m]; p = np.vstack([p, p[-1] + v/(np.hypot(*v)+1e-9)*end[1]*.7])
        out.append(p)
    # winzige Reste
    big = max((np.hypot(*np.diff(p, axis=0).T).sum() for p in out), default=0)
    return [p for p in out if len(out) == 1 or np.hypot(*np.diff(p, axis=0).T).sum() > 6]

def script(pkg, weight, id, name, note, ctx=False):
    if only and id not in only: return
    ft, font = load(pkg, weight); gs = ft.getGlyphSet(); order = ft.getGlyphOrder(); k = 1000 / ft['head'].unitsPerEm
    cmap = ft.getBestCmap(); g = {}; adv = {}
    for ch in ' ' + CHARS:
        if ord(ch) not in cmap: continue
        if ctx and ch.isalpha():
            r = shape(font, ('n' if ch.islower() else '') + ch + 'n'); lo = 1 if ch.islower() else 0
            # nur der Buchstabe; die eigenen Verbinder (Breite 0) zeichnet die App selbst
            sel = [z for z in r if z[0].cluster == lo and (z[1].x_advance > 0 or order[z[0].codepoint].startswith('uni'))]
        else: sel = shape(font, ch)
        x = 0; st = []
        for info, pos in sel:
            for p in centerline(ft, gs, order[info.codepoint], k): st.append(p + [x + pos.x_offset * k, pos.y_offset * k])
            x += pos.x_advance * k
        adv[ch] = x; g[ch] = [round(x), enc(st, 1.3)]
    cap = max(max(s[1::2]) for s in g['H'][1])
    save(id, name, 'script', note, g, {} if ctx else kerning(font, adv, k), cap, {'ctx': context(ft, font, gs, order, adv, k)} if ctx else None)

def outline(pkg, weight, id, name, note):
    if only and id not in only: return
    ft, font = load(pkg, weight); gs = ft.getGlyphSet(); order = ft.getGlyphOrder(); k = 1000 / ft['head'].unitsPerEm
    cmap = ft.getBestCmap(); g = {}; adv = {}
    for ch in ' ' + CHARS:
        if ord(ch) not in cmap: continue
        r = shape(font, ch)[0]; path = pathops.Path()
        gs[order[r[0].codepoint]].draw(TransformPen(path.getPen(glyphSet=gs), (k, 0, 0, k, 0, 0))); path.simplify()
        pen = SVGPathPen(None, ntos=lambda v: str(round(v))); path.draw(pen)
        adv[ch] = r[1].x_advance * k; g[ch] = [round(adv[ch]), pen.getCommands()]
    cap = round((getattr(ft['OS/2'], 'sCapHeight', 0) or 700) * k)
    save(id, name, 'outline', note, g, kerning(font, adv, k), cap)

os.makedirs(OUT, exist_ok=True)
script('playwrite-de-la', 100, 'lateinisch', 'Lateinisch', 'Klassische Schulschrift', True)
script('playwrite-de-va', 100, 'schulheft', 'Schulheft', 'Vereinfachte Ausgangsschrift', True)
script('playwrite-de-sas', 100, 'fueller', 'Füller', 'Schulausgangsschrift', True)
script('sacramento', 400, 'boulevard', 'Boulevard', 'Elegant, weite Bögen')
script('meow-script', 400, 'schleife', 'Schleife', 'Verspielt mit Schwüngen')
script('dancing-script', 400, 'tanz', 'Tanz', 'Locker und lebendig')
script('yellowtail', 400, 'neonreklame', 'Neonreklame', 'Retro, schräg')
script('pacifico', 400, 'surfer', 'Surfer', 'Rund und freundlich')
single('EMSAllure', 'einladung', 'Einladung', 'script', 'Feine Kalligrafie')
single('HersheyScript1', 'gravur', 'Gravur', 'script', 'Historische Gravurschrift')
single('EMSReadability', 'klar', 'Klar', 'single', 'Schlicht, gut lesbar')
single('EMSTech', 'architekt', 'Architekt', 'single', 'Wie auf dem Bauplan')
single('EMSOsmotron', 'raumschiff', 'Raumschiff', 'single', 'Technisch, eckig')
single('EMSElfin', 'maerchen', 'Märchen', 'single', 'Verschnörkelt')
single('EMSNixish', 'schreibmaschine', 'Schreibmaschine', 'single', 'Mit Serifen')
outline('sora', 700, 'o-modern', 'Modern', 'Klar und breit')
outline('bebas-neue', 400, 'o-plakat', 'Plakat', 'Schmale Großbuchstaben')
outline('playfair-display', 800, 'o-magazin', 'Magazin', 'Edle Serifen')
outline('orbitron', 800, 'o-scifi', 'Sci-Fi', 'Futuristisch')
outline('fredoka', 600, 'o-rund', 'Rund', 'Weich, für Kinder')
outline('rye', 400, 'o-western', 'Western', 'Saloon')
outline('unifrakturcook', 700, 'o-fraktur', 'Fraktur', 'Altdeutsch')
outline('bungee', 400, 'o-schild', 'Schild', 'Fett wie ein Ladenschild')
