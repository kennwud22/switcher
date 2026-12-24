'use strict';
// Dipakai bersama oleh halaman penonton dan panel switcher.

/** Koneksi WebSocket yang menyambung ulang sendiri. */
class Link {
  constructor(role, getPin, on) {
    this.role = role; this.getPin = getPin; this.on = on;
    this.open();
  }
  open() {
    const ws = this.ws = new WebSocket('ws://' + location.host + '/ws');
    ws.binaryType = 'arraybuffer';
    let denied = false;
    ws.onopen = () => ws.send('hello ' + this.role + ' ' + (this.getPin() || '-'));
    ws.onmessage = e => {
      if (typeof e.data !== 'string') return this.on.binary(e.data);
      if (e.data === 'ok') return this.on.ready();
      if (e.data.startsWith('err ')) { denied = true; return this.on.denied(e.data.slice(4)); }
      this.on.json(JSON.parse(e.data));
    };
    ws.onclose = () => { if (!denied) { this.on.lost(); setTimeout(() => this.open(), 1500); } };
  }
  send(s) { if (this.ws.readyState === 1) this.ws.send(s); }
}

/** Membungkus H.264 Annex B menjadi potongan MP4 yang bisa diputar browser lewat MediaSource. */
const Mp4 = {
  box(type, ...parts) {
    const n = parts.reduce((s, p) => s + p.length, 8), b = new Uint8Array(n);
    new DataView(b.buffer).setUint32(0, n);
    for (let i = 0; i < 4; i++) b[4 + i] = type.charCodeAt(i);
    let o = 8;
    for (const p of parts) { b.set(p, o); o += p.length; }
    return b;
  },
  u32(...v) { const b = new Uint8Array(v.length * 4), d = new DataView(b.buffer); v.forEach((x, i) => d.setUint32(i * 4, x)); return b; },
  u16(...v) { const b = new Uint8Array(v.length * 2), d = new DataView(b.buffer); v.forEach((x, i) => d.setUint16(i * 2, x)); return b; },
  /** Potong Annex B menjadi NAL tanpa kode awal. */
  nals(d) {
    const out = [];
    let start = -1;
    for (let i = 0; i + 2 < d.length; i++) {
      if (d[i + 2] > 1) { i += 2; continue; }
      if (d[i] || d[i + 1] || d[i + 2] !== 1) continue;
      if (start >= 0) out.push(d.subarray(start, i > start && d[i - 1] === 0 ? i - 1 : i));
      start = i + 3;
      i += 2;
    }
    if (start >= 0) out.push(d.subarray(start));
    return out.filter(n => n.length);
  },
  /** Ukuran gambar dari SPS. */
  size(sps) {
    const r = [];
    for (let i = 1; i < sps.length; i++) if (!(sps[i] === 3 && sps[i - 1] === 0 && sps[i - 2] === 0)) r.push(sps[i]);
    let p = 0;
    const bit = () => { const v = (r[p >> 3] >> (7 - (p & 7))) & 1; p++; return v; };
    const bits = n => { let v = 0; while (n--) v = v * 2 + bit(); return v; };
    const ue = () => { let z = 0; while (!bit() && z < 32) z++; return 2 ** z - 1 + bits(z); };
    const se = () => { const v = ue(); return v & 1 ? (v + 1) / 2 : -v / 2; };
    const profile = bits(8);
    bits(16); ue();
    let chroma = 1;
    if ([100, 110, 122, 244, 44, 83, 86, 118, 128].includes(profile)) {
      chroma = ue();
      if (chroma === 3) bit();
      ue(); ue(); bit();
      if (bit()) for (let i = 0; i < (chroma === 3 ? 12 : 8); i++) if (bit()) {
        let last = 8, next = 8;
        for (let j = 0; j < (i < 6 ? 16 : 64); j++) { if (next) next = (last + se() + 256) % 256; last = next || last; }
      }
    }
    ue();
    const poc = ue();
    if (poc === 0) ue();
    else if (poc === 1) { bit(); se(); se(); for (let n = ue(); n > 0; n--) se(); }
    ue(); bit();
    const mw = ue() + 1, mh = ue() + 1, frame = bit();
    if (!frame) bit();
    bit();
    let w = mw * 16, h = mh * 16 * (2 - frame);
    if (bit()) {
      const l = ue(), rr = ue(), t = ue(), b = ue(), sx = chroma === 1 || chroma === 2 ? 2 : 1, sy = (chroma === 1 ? 2 : 1) * (2 - frame);
      w -= (l + rr) * sx; h -= (t + b) * sy;
    }
    return [w, h];
  },
  init(sps, pps, w, h) {
    const { box, u32, u16 } = Mp4, z = n => new Uint8Array(n), m = u32(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000);
    const avcC = box('avcC', Uint8Array.of(1, sps[1], sps[2], sps[3], 0xff, 0xe1), u16(sps.length), sps, Uint8Array.of(1), u16(pps.length), pps);
    const avc1 = box('avc1', z(6), u16(1), z(16), u16(w, h), u32(0x480000, 0x480000, 0), u16(1), z(32), u16(24, 0xffff), avcC);
    const stbl = box('stbl', box('stsd', u32(0, 1), avc1), box('stts', u32(0, 0)), box('stsc', u32(0, 0)), box('stsz', u32(0, 0, 0)), box('stco', u32(0, 0)));
    const minf = box('minf', box('vmhd', u32(1, 0, 0)), box('dinf', box('dref', u32(0, 1), box('url ', u32(1)))), stbl);
    const mdia = box('mdia', box('mdhd', u32(0, 0, 0, 1000, 0, 0x55c40000)), box('hdlr', u32(0, 0, 0x76696465, 0, 0, 0), z(1)), minf);
    const tkhd = box('tkhd', u32(3, 0, 0, 1, 0, 0, 0, 0, 0, 0), m, u32(w * 65536, h * 65536));
    return [box('ftyp', u32(0x69736f35, 0, 0x69736f35, 0x61766331)),
      box('moov', box('mvhd', u32(0, 0, 0, 1000, 0, 0x10000, 0x1000000, 0, 0), m, z(24), u32(2)),
        box('trak', tkhd, mdia), box('mvex', box('trex', u32(0, 1, 1, 0, 0, 0))))];
  },
  frame(seq, time, dur, key, nals) {
    const { box, u32 } = Mp4, body = [];
    let size = 0;
    for (const n of nals) { body.push(u32(n.length), n); size += 4 + n.length; }
    const moof = off => box('moof', box('mfhd', u32(0, seq)), box('traf', box('tfhd', u32(0x20000, 1)), box('tfdt', u32(0x1000000, 0, time)),
      box('trun', u32(0x701, 1, off, dur, size, key ? 0x2000000 : 0x1010000))));
    return [moof(moof(0).length + 8), box('mdat', ...body)];
  }
};

const MediaSrc = window.MediaSource || window.ManagedMediaSource;
const canH264 = !!MediaSrc && MediaSrc.isTypeSupported('video/mp4; codecs="avc1.42E01F"') && MediaSrc.isTypeSupported('video/mp4; codecs="avc1.4D401F"');

/** Satu aliran H.264 langsung. Mengejar gambar terbaru, bukan memutar semuanya. */
class Stream {
  constructor(sps, pps, onpicture) {
    this.sps = sps.slice(); this.seq = 0; this.time = 0; this.prev = null; this.queue = []; this.buf = null; this.dead = false;
    [this.w, this.h] = Mp4.size(sps);
    const v = this.video = document.createElement('video');
    v.muted = true; v.playsInline = true; v.autoplay = true; v.disableRemotePlayback = true;
    v.style.cssText = 'position:fixed;left:0;top:0;width:2px;height:2px;opacity:.01;pointer-events:none';
    v.setAttribute('aria-hidden', 'true');
    document.body.append(v);
    const ms = new MediaSrc();
    v.src = this.url = URL.createObjectURL(ms);
    ms.addEventListener('sourceopen', () => {
      if (this.dead || this.buf) return;
      const hex = [...sps.subarray(1, 4)].map(x => x.toString(16).padStart(2, '0')).join('');
      try { this.buf = ms.addSourceBuffer('video/mp4; codecs="avc1.' + hex + '"'); } catch (e) { this.dead = true; return; }
      this.buf.addEventListener('updateend', () => this.pump());
      this.pump();
    });
    v.addEventListener('error', () => { this.dead = true; });
    this.queue.push(...Mp4.init(this.sps, pps.slice(), this.w, this.h));
    const seen = () => { if (this.dead) return; onpicture(); next(); };
    const next = () => v.requestVideoFrameCallback ? v.requestVideoFrameCallback(seen) : setTimeout(() => v.readyState > 1 ? seen() : next(), 40);
    next();
  }
  same(sps) { return sps.length === this.sps.length && sps.every((x, i) => x === this.sps[i]); }
  push(ts, key, nals) {
    // garis waktu dibuat rapat: jeda saat layar diam tidak ikut menjadi jeda putar
    const dur = this.prev === null ? 33 : Math.max(5, Math.min(100, (ts - this.prev) >>> 0));
    this.prev = ts;
    this.queue.push(...Mp4.frame(++this.seq, this.time, dur, key, nals));
    this.time += dur;
    this.pump();
  }
  pump() {
    const b = this.buf, v = this.video;
    if (this.dead || !b || b.updating) return;
    try {
      if (b.buffered.length) {
        const end = b.buffered.end(b.buffered.length - 1), lag = end - v.currentTime;
        if (lag > .5 || v.currentTime < b.buffered.start(0)) v.currentTime = Math.max(b.buffered.start(0), end - .06);
        v.playbackRate = lag > .2 ? 1.15 : 1;
        if (v.paused) v.play().catch(() => {});
        if (v.currentTime - b.buffered.start(0) > 12) { b.remove(0, v.currentTime - 5); return; }
      }
      if (!this.queue.length) return;
      const n = this.queue.reduce((s, q) => s + q.length, 0), all = new Uint8Array(n);
      let o = 0;
      for (const q of this.queue) { all.set(q, o); o += q.length; }
      this.queue = [];
      b.appendBuffer(all);
    } catch (e) { this.dead = true; }
  }
  close() { this.dead = true; this.video.removeAttribute('src'); this.video.load(); this.video.remove(); URL.revokeObjectURL(this.url); }
}

/** Menyusun gambar semua sumber yang tayang ke satu canvas. */
class Player {
  /** main: Player lain yang gambarnya dipakai bersama, untuk pratinjau. */
  constructor(canvas, main) {
    this.canvas = canvas;
    this.main = main || null;
    this.twin = null;
    if (main) main.twin = this;
    this.ctx = canvas.getContext('2d', { alpha: false });
    this.frames = main ? main.frames : new Map();   // id -> {bmp, rot, w, h, close}
    this.streams = new Map();  // id -> Stream
    this.logo = null; this.logoV = 0;
    this.waiting = new Map();  // id -> buffer terbaru yang belum didekode
    this.busy = new Set();
    this.state = { layout: 'full', trans: 'cut', slots: [-1], sources: [] };
    this.old = document.createElement('canvas');
    this.fadeFrom = 0;
    this.queued = false;
    this.onframe = null;
    new ResizeObserver(() => this.resize()).observe(canvas);
    this.resize();
  }
  resize() {
    const r = this.canvas.getBoundingClientRect();
    const k = Math.min(window.devicePixelRatio || 1, 1920 / Math.max(r.width, r.height, 1));
    const w = Math.max(1, Math.round(r.width * k)), h = Math.max(1, Math.round(r.height * k));
    if (w !== this.canvas.width || h !== this.canvas.height) { this.canvas.width = w; this.canvas.height = h; }
    this.paint();
  }
  setState(s) {
    const look = x => x.layout + x.slots;
    if (s.trans === 'fade' && look(s) !== look(this.state)) {
      this.old.width = this.canvas.width; this.old.height = this.canvas.height;
      this.old.getContext('2d').drawImage(this.canvas, 0, 0);
      this.fadeFrom = performance.now();
    }
    this.state = s;
    this.clockAt = performance.now();
    if (s.ticker !== this.tickerText) { this.tickerText = s.ticker; this.tickerFrom = performance.now(); }
    if (this.main) return this.paint();
    if (s.logo && s.logo !== this.logoV) {
      const i = new Image();
      i.onload = () => { this.logo = i; this.paint(); };
      i.src = '/logo?v=' + s.logo;
      this.logoV = s.logo;
    }
    for (const id of [...this.frames.keys()]) {
      const src = s.sources.find(x => x.id === id);
      if (!src || src.video === 'none') { this.frames.get(id).close(); this.frames.delete(id); }
    }
    for (const id of [...this.streams.keys()]) if (!this.hasVideo(id)) this.endStream(id);
    this.paint();
  }
  hasVideo(id) { const s = this.state.sources.find(x => x.id === id); return !!s && s.video !== 'none'; }
  push(buf) {
    const h = new Uint8Array(buf, 0, 4), id = h[1];
    if (h[0] === 3) return this.h264(id, h[2] & 3, h[3] === 1, buf);
    this.waiting.set(id, buf);
    if (!this.busy.has(id)) this.decode(id);
  }
  h264(id, rot, key, buf) {
    if (!canH264 || !this.hasVideo(id)) return;
    this.waiting.delete(id);
    const nals = Mp4.nals(new Uint8Array(buf, 8)), kind = n => n[0] & 31;
    let s = this.streams.get(id);
    if (key) {
      const sps = nals.find(n => kind(n) === 7), pps = nals.find(n => kind(n) === 8);
      if (sps && pps && (!s || s.dead || !s.same(sps))) {
        if (s) this.endStream(id);
        // gambar lama tetap tampil sampai gambar pertama aliran ini siap
        s = new Stream(sps, pps, () => {
          const old = this.frames.get(id);
          if (old && old.bmp !== s.video) old.close();
          if (!old || old.bmp !== s.video) this.frames.set(id, { bmp: s.video, rot: s.rot, w: s.w, h: s.h, close() { } });
          this.shown(id);
        });
        this.streams.set(id, s);
      }
    }
    if (!s || s.dead) return;
    s.rot = rot;
    const f = this.frames.get(id);
    if (f && f.bmp === s.video) f.rot = rot;
    const pic = nals.filter(n => kind(n) >= 1 && kind(n) <= 5);
    if (pic.length) s.push(new DataView(buf).getUint32(4), key, pic);
  }
  endStream(id) {
    const s = this.streams.get(id), f = this.frames.get(id);
    if (!s) return;
    if (f && f.bmp === s.video) { // simpan gambar terakhir supaya tidak berkedip hitam
      const c = document.createElement('canvas');
      c.width = s.w; c.height = s.h;
      if (s.video.readyState > 1) c.getContext('2d').drawImage(s.video, 0, 0);
      this.frames.set(id, { bmp: c, rot: f.rot, w: s.w, h: s.h, close() { } });
    }
    s.close();
    this.streams.delete(id);
  }
  shown(id) {
    if (this.onframe) this.onframe(id);
    if (this.state.slots.includes(id)) this.paint();
    if (this.twin && this.twin.state.slots.includes(id)) this.twin.paint();
  }
  async decode(id) {
    this.busy.add(id);
    while (this.waiting.has(id)) {
      const buf = this.waiting.get(id);
      this.waiting.delete(id);
      try {
        const bmp = await createImageBitmap(new Blob([new Uint8Array(buf, 4)], { type: 'image/jpeg' }));
        if (!this.hasVideo(id)) { bmp.close(); continue; }
        if (this.streams.has(id)) this.endStream(id);
        const prev = this.frames.get(id);
        this.frames.set(id, { bmp, rot: new Uint8Array(buf, 2, 1)[0] & 3, w: bmp.width, h: bmp.height, close() { bmp.close(); } });
        if (prev) prev.close();
        this.shown(id);
      } catch (e) { /* frame rusak: tunggu berikutnya */ }
    }
    this.busy.delete(id);
  }
  paint() {
    if (this.queued) return;
    this.queued = true;
    requestAnimationFrame(() => { this.queued = false; this.draw(); });
  }
  static size(f) { return f.rot & 1 ? [f.h, f.w] : [f.w, f.h]; }
  /** Gambar utuh di dalam kotak, tidak terpotong, sudah diputar tegak. */
  static fit(ctx, f, x, y, w, h) {
    const [fw, fh] = Player.size(f), k = Math.min(w / fw, h / fh);
    ctx.save();
    ctx.translate(x + w / 2, y + h / 2);
    ctx.rotate(f.rot * Math.PI / 2);
    ctx.scale(k, k);
    ctx.drawImage(f.bmp, -f.w / 2, -f.h / 2, f.w, f.h);
    ctx.restore();
  }
  boxes(W, H) {
    const { layout, slots } = this.state, g = Math.round(Math.min(W, H) * .008), wide = W >= H;
    if (layout === 'split') return wide
      ? [[0, 0, (W - g) / 2, H], [(W + g) / 2, 0, (W - g) / 2, H]]
      : [[0, 0, W, (H - g) / 2], [0, (H + g) / 2, W, (H - g) / 2]];
    if (layout === 'grid') return [0, 1, 2, 3].map(i =>
      [(i % 2) * (W + g) / 2, (i >> 1) * (H + g) / 2, (W - g) / 2, (H - g) / 2]);
    if (layout === 'pip') {
      const f = this.frames.get(slots[1]), [fw, fh] = f ? Player.size(f) : [16, 9];
      const k = Math.min(W * .3 / fw, H * .38 / fh), m = Math.min(W, H) * .035;
      return [[0, 0, W, H], [W - m - fw * k, H - m - fh * k - this.band(W, H), fw * k, fh * k]];
    }
    return [[0, 0, W, H]];
  }
  draw() {
    const c = this.ctx, W = this.canvas.width, H = this.canvas.height;
    c.fillStyle = '#000';
    c.fillRect(0, 0, W, H);
    this.boxes(W, H).forEach(([x, y, w, h], i) => {
      const id = this.state.slots[i], f = this.frames.get(id);
      if (this.state.layout === 'pip' && i === 1) {
        if (!f) return;
        c.fillStyle = '#fff';
        const b = Math.max(1, Math.min(W, H) * .004);
        c.fillRect(x - b, y - b, w + 2 * b, h + 2 * b);
      }
      if (f) return Player.fit(c, f, x, y, w, h);
      if (id === undefined || id < 0) return;
      c.fillStyle = '#9aa0a6';
      c.textAlign = 'center';
      c.font = Math.round(Math.max(11, Math.min(w, h) * .05)) + 'px system-ui, sans-serif';
      c.fillText('Menunggu gambar…', x + w / 2, y + h / 2);
    });
    this.overlay(c, W, H);
    if (this.fadeFrom) {
      const a = 1 - (performance.now() - this.fadeFrom) / 400;
      if (a <= 0) this.fadeFrom = 0;
      else { c.globalAlpha = a; c.drawImage(this.old, 0, 0, W, H); c.globalAlpha = 1; this.paint(); }
    }
  }
  /** Teks dan logo. Ukuran dan letaknya sama dengan ProgramPainter di Android, supaya rekaman tampak sama. */
  overlay(c, W, H) {
    const s = this.state, u = Math.min(W, H), m = u * .04, band = this.band(W, H), logo = this.logo || (this.main && this.main.logo);
    c.textBaseline = 'middle';
    let top = 0;
    if (s.scoreOn) top = m + this.board(c, W, H, m, u);
    if (band) {
      const px = u * .05;
      c.font = '600 ' + px + 'px sans-serif';
      c.textAlign = 'left';
      c.fillStyle = 'rgba(0,0,0,.82)';
      c.fillRect(0, H - band, W, band);
      c.fillStyle = '#fff';
      const run = W + c.measureText(s.ticker).width, x = W - (performance.now() - this.tickerFrom) / 1000 * u * .16 % run;
      c.fillText(s.ticker, x, H - band / 2);
      this.paint();
    }
    if (s.logoOn && logo) {
      const k = Math.min(W * .2 / logo.width, H * .16 / logo.height), w = logo.width * k, h = logo.height * k;
      c.drawImage(logo, s.logoPos[1] === 'l' ? m : W - m - w, s.logoPos[0] === 't' ? m : H - m - h - band, w, h);
    }
    if (s.textOn && s.text) {
      let px = u * .06;
      c.textAlign = 'left';
      const font = () => { c.font = '600 ' + px + 'px sans-serif'; return c.measureText(s.text).width; };
      let tw = font();
      const room = W - 2 * m - px * 1.4;
      if (tw > room) { px *= room / tw; tw = font(); }
      const h = px * 1.8, y = s.textPos === 'top' ? top + m : H - m - h - band;
      c.fillStyle = 'rgba(0,0,0,.72)';
      c.fillRect(m, y, tw + px * 1.4, h);
      c.fillStyle = '#fff';
      c.fillText(s.text, m + px * .7, y + h / 2);
    }
    c.textBaseline = 'alphabetic';
  }
  /** Tinggi pita teks berjalan di bawah. */
  band(W, H) { return this.state.tickerOn && this.state.ticker ? Math.min(W, H) * .085 : 0; }
  /** Papan skor di tengah atas. @return tingginya */
  board(c, W, H, m, u) {
    const s = this.state, sec = Math.floor((s.clock + (s.clockRun ? performance.now() - this.clockAt : 0)) / 1000);
    const parts = [[s.teamA, '#14171c'], [String(s.pointA), '#b3201c'], [String(s.pointB), '#b3201c'], [s.teamB, '#14171c'],
      [Math.floor(sec / 60) + ':' + String(sec % 60).padStart(2, '0'), '#3a414a']];
    let px = u * .05;
    const widths = () => { c.font = '600 ' + px + 'px sans-serif'; return parts.map(p => Math.max(px * 1.8, c.measureText(p[0]).width + px * 1.1)); };
    let w = widths(), sum = w.reduce((a, b) => a + b, 0);
    if (sum > W - 2 * m) { px *= (W - 2 * m) / sum; w = widths(); sum = w.reduce((a, b) => a + b, 0); }
    const h = px * 1.7;
    let x = (W - sum) / 2;
    c.textAlign = 'center';
    parts.forEach((p, i) => {
      c.fillStyle = p[1]; c.fillRect(x, m, w[i], h);
      c.fillStyle = '#fff'; c.fillText(p[0], x + w[i] / 2, m + h / 2);
      x += w[i];
    });
    if (s.clockRun && !this.clockTimer) this.clockTimer = setTimeout(() => { this.clockTimer = 0; this.paint(); }, 250);
    return h;
  }
}

/** Memutar PCM 16-bit mono 44,1 kHz dengan jeda kecil dan stabil. */
class Speaker {
  constructor() {
    this.ac = new (window.AudioContext || window.webkitAudioContext)();
    this.out = this.ac.createGain();
    this.out.connect(this.ac.destination);
    this.next = 0;
  }
  resume() { return this.ac.resume(); }
  volume(v) { this.out.gain.value = v; }
  push(buf) {
    if (this.ac.state !== 'running') return;
    const now = this.ac.currentTime, pcm = new Int16Array(buf, 4);
    if (this.next < now + .01) this.next = now + .1;   // baru mulai atau sempat putus
    if (this.next > now + .4) return;                  // terlalu menumpuk: lewati
    const b = this.ac.createBuffer(1, pcm.length, 44100), d = b.getChannelData(0);
    for (let i = 0; i < pcm.length; i++) d[i] = pcm[i] / 32768;
    const s = this.ac.createBufferSource();
    s.buffer = b;
    s.connect(this.out);
    s.start(this.next);
    this.next += b.duration;
  }
}
