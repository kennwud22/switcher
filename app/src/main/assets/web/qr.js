'use strict';
/** Kode QR (ISO 18004) mode byte, koreksi tingkat M, versi 1-10. Mengembalikan matriks true/false. */
const QR = {
  // per versi: [byte koreksi per blok, jumlah blok]
  EC: [, [10, 1], [16, 1], [26, 1], [18, 2], [24, 2], [16, 4], [18, 4], [22, 4], [22, 5], [26, 5]],
  ALIGN: [, [], [6, 18], [6, 22], [6, 26], [6, 30], [6, 34], [6, 22, 38], [6, 24, 42], [6, 26, 46], [6, 28, 50]],
  total(v) { // byte yang muat pada versi ini
    let n = (16 * v + 128) * v + 64;
    if (v > 1) { const a = Math.floor(v / 7) + 2; n -= (25 * a - 10) * a - 55; if (v > 6) n -= 36; }
    return n >> 3;
  },
  mul(a, b) { let r = 0; for (let i = 7; i >= 0; i--) { r = (r << 1) ^ ((r >> 7) * 0x11d); if ((b >> i) & 1) r ^= a; } return r; },
  ecc(data, n) {
    const g = new Array(n).fill(0);
    g[n - 1] = 1;
    for (let i = 0, root = 1; i < n; i++, root = QR.mul(root, 2))
      for (let j = 0; j < n; j++) g[j] = QR.mul(g[j], root) ^ (j + 1 < n ? g[j + 1] : 0);
    const r = new Array(n).fill(0);
    for (const b of data) { const f = b ^ r.shift(); r.push(0); g.forEach((c, i) => { r[i] ^= QR.mul(c, f); }); }
    return r;
  },
  make(text) {
    const bytes = [...new TextEncoder().encode(text)];
    let v = 1;
    const room = x => QR.total(x) - QR.EC[x][0] * QR.EC[x][1];
    while (v <= 10 && bytes.length + (v < 10 ? 2 : 3) > room(v)) v++;
    if (v > 10) throw new Error('terlalu panjang');
    const bits = [], put = (x, n) => { for (let i = n - 1; i >= 0; i--) bits.push((x >> i) & 1); };
    put(4, 4); put(bytes.length, v < 10 ? 8 : 16);
    bytes.forEach(b => put(b, 8));
    const cap = room(v) * 8;
    put(0, Math.min(4, cap - bits.length));
    while (bits.length % 8) bits.push(0);
    const data = [];
    for (let i = 0; i < bits.length; i += 8) data.push(parseInt(bits.slice(i, i + 8).join(''), 2));
    for (let p = 0xec; data.length < cap / 8; p ^= 0xfd) data.push(p);

    const [en, blocks] = QR.EC[v], short = Math.floor(data.length / blocks), long = data.length % blocks, D = [], E = [];
    for (let i = 0, k = 0; i < blocks; i++) { const n = short + (i >= blocks - long ? 1 : 0); D.push(data.slice(k, k + n)); E.push(QR.ecc(D[i], en)); k += n; }
    const all = [];
    for (let i = 0; i <= short; i++) for (const d of D) if (i < d.length) all.push(d[i]);
    for (let i = 0; i < en; i++) for (const e of E) all.push(e[i]);

    const n = 17 + 4 * v, m = [], fixed = [];
    for (let i = 0; i < n; i++) { m.push(new Array(n).fill(false)); fixed.push(new Array(n).fill(false)); }
    const set = (x, y, d) => { if (x >= 0 && y >= 0 && x < n && y < n) { m[y][x] = !!d; fixed[y][x] = true; } };
    for (let i = 0; i < n; i++) { set(6, i, i % 2 === 0); set(i, 6, i % 2 === 0); }
    for (const [cx, cy] of [[3, 3], [n - 4, 3], [3, n - 4]])
      for (let y = -4; y <= 4; y++) for (let x = -4; x <= 4; x++) { const d = Math.max(Math.abs(x), Math.abs(y)); set(cx + x, cy + y, d !== 2 && d !== 4); }
    const A = QR.ALIGN[v], last = A.length - 1;
    A.forEach((cy, i) => A.forEach((cx, j) => {
      if ((!i && !j) || (!i && j === last) || (i === last && !j)) return;
      for (let y = -2; y <= 2; y++) for (let x = -2; x <= 2; x++) set(cx + x, cy + y, Math.max(Math.abs(x), Math.abs(y)) !== 1);
    }));
    if (v > 6) {
      let r = v;
      for (let i = 0; i < 12; i++) r = (r << 1) ^ ((r >> 11) * 0x1f25);
      const b = v << 12 | r;
      for (let i = 0; i < 18; i++) { const a = n - 11 + i % 3, c = Math.floor(i / 3), d = (b >> i) & 1; set(a, c, d); set(c, a, d); }
    }
    const format = mask => {
      let r = mask; // tingkat M = 00
      for (let i = 0; i < 10; i++) r = (r << 1) ^ ((r >> 9) * 0x537);
      const b = (mask << 10 | r) ^ 0x5412, bit = i => (b >> i) & 1;
      for (let i = 0; i < 6; i++) set(8, i, bit(i));
      set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8));
      for (let i = 9; i < 15; i++) set(14 - i, 8, bit(i));
      for (let i = 0; i < 8; i++) set(n - 1 - i, 8, bit(i));
      for (let i = 8; i < 15; i++) set(8, n - 15 + i, bit(i));
      set(8, n - 8, 1);
    };
    format(0);
    let k = 0;
    for (let right = n - 1; right > 0; right -= 2) {
      if (right === 6) right = 5;
      for (let i = 0; i < n; i++) for (let j = 0; j < 2; j++) {
        const x = right - j, y = ((right + 1) & 2) === 0 ? n - 1 - i : i;
        if (!fixed[y][x] && k < all.length * 8) { m[y][x] = !!((all[k >> 3] >> (7 - (k & 7))) & 1); k++; }
      }
    }
    // topeng tetap (x + y) genap: alamat pendek selalu terbaca tanpa perlu menilai kedelapan topeng
    for (let y = 0; y < n; y++) for (let x = 0; x < n; x++) if (!fixed[y][x] && (x + y) % 2 === 0) m[y][x] = !m[y][x];
    format(0);
    return m;
  },
  draw(canvas, text) {
    const m = QR.make(text), n = m.length + 8, k = Math.max(4, Math.floor(480 / n)), c = canvas.getContext('2d');
    canvas.width = canvas.height = n * k;
    c.fillStyle = '#fff'; c.fillRect(0, 0, n * k, n * k);
    c.fillStyle = '#000';
    m.forEach((r, y) => r.forEach((d, x) => { if (d) c.fillRect((x + 4) * k, (y + 4) * k, k, k); }));
  }
};
