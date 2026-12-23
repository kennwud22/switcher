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

/** Menyusun gambar semua sumber yang tayang ke satu canvas. */
class Player {
  constructor(canvas) {
    this.canvas = canvas;
    this.ctx = canvas.getContext('2d', { alpha: false });
    this.frames = new Map();   // id -> {bmp, rot}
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
    for (const id of [...this.frames.keys()]) {
      const src = s.sources.find(x => x.id === id);
      if (!src || src.video === 'none') { this.frames.get(id).bmp.close(); this.frames.delete(id); }
    }
    this.paint();
  }
  hasVideo(id) { const s = this.state.sources.find(x => x.id === id); return !!s && s.video !== 'none'; }
  push(buf) {
    const id = new Uint8Array(buf, 1, 1)[0];
    this.waiting.set(id, buf);
    if (!this.busy.has(id)) this.decode(id);
  }
  async decode(id) {
    this.busy.add(id);
    while (this.waiting.has(id)) {
      const buf = this.waiting.get(id);
      this.waiting.delete(id);
      try {
        const bmp = await createImageBitmap(new Blob([new Uint8Array(buf, 4)], { type: 'image/jpeg' }));
        if (!this.hasVideo(id)) { bmp.close(); continue; }
        const prev = this.frames.get(id);
        this.frames.set(id, { bmp, rot: new Uint8Array(buf, 2, 1)[0] & 3 });
        if (prev) prev.bmp.close();
        if (this.onframe) this.onframe(id);
        if (this.state.slots.includes(id)) this.paint();
      } catch (e) { /* frame rusak: tunggu berikutnya */ }
    }
    this.busy.delete(id);
  }
  paint() {
    if (this.queued) return;
    this.queued = true;
    requestAnimationFrame(() => { this.queued = false; this.draw(); });
  }
  static size(f) { return f.rot & 1 ? [f.bmp.height, f.bmp.width] : [f.bmp.width, f.bmp.height]; }
  /** Gambar utuh di dalam kotak, tidak terpotong, sudah diputar tegak. */
  static fit(ctx, f, x, y, w, h) {
    const [fw, fh] = Player.size(f), k = Math.min(w / fw, h / fh);
    ctx.save();
    ctx.translate(x + w / 2, y + h / 2);
    ctx.rotate(f.rot * Math.PI / 2);
    ctx.scale(k, k);
    ctx.drawImage(f.bmp, -f.bmp.width / 2, -f.bmp.height / 2);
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
      return [[0, 0, W, H], [W - m - fw * k, H - m - fh * k, fw * k, fh * k]];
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
    if (this.fadeFrom) {
      const a = 1 - (performance.now() - this.fadeFrom) / 400;
      if (a <= 0) this.fadeFrom = 0;
      else { c.globalAlpha = a; c.drawImage(this.old, 0, 0, W, H); c.globalAlpha = 1; this.paint(); }
    }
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
