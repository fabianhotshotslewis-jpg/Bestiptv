// Rewind buffer for live TV on Windows.
// Owns the single connection to the provider, cuts the channel's MPEG-TS stream into short
// pieces on disk and lists them in a local HLS playlist, served on 127.0.0.1 for the player.
const fs = require('fs'), path = require('path'), http = require('http'), https = require('https');

const TARGET = 4, MIN_CUT = 1.8, MAX_CUT = 3.9;

function ptsDiff(a, b){ let d = a - b; if(d < -(2 ** 32)) d += 2 ** 33; return d / 90000; }

class Rewind {
  constructor(url, dir, minutes, onReady, onFail){
    this.url = url; this.dir = dir; this.windowSec = Math.max(5, minutes) * 60;
    this.onReady = onReady; this.onFail = onFail;
    this.stopped = false; this.segs = []; this.nextSeq = 0; this.discSeq = 0; this.pendingDisc = false; this.readySent = false;
    this.resetTs(); this.out = null; this.req = null; this.fails = 0;
  }
  resetTs(){ this.pmtPid = -1; this.videoPid = -1; this.audioPid = -1; this.videoType = 0; this.pat = null; this.pmt = null; this.rest = null; this.curStartPts = -1; this.lastPts = -1; }
  start(){ wipe(this.dir); fs.mkdirSync(this.dir, { recursive: true }); this.connect(this.url, 0); }
  stop(){ this.stopped = true; try{ this.req && this.req.destroy(); }catch(e){} this.closeSeg(); setTimeout(() => wipe(this.dir), 500); }

  connect(u, hops){
    if(this.stopped) return;
    const mod = u.startsWith('https') ? https : http;
    const req = this.req = mod.get(u, { headers: { 'User-Agent': 'IslandView/1.0' }, timeout: 20000 }, res => {
      if(res.statusCode >= 300 && res.statusCode < 400 && res.headers.location && hops < 6){ res.resume(); return this.connect(new URL(res.headers.location, u).toString(), hops + 1); }
      if(res.statusCode !== 200){ res.resume(); return this.dropped('Server replied ' + res.statusCode); }
      res.on('data', chunk => { this.fails = 0; try{ this.feed(chunk); }catch(e){ this.dropped(e.message); } });
      res.on('end', () => this.dropped('Stream ended'));
      res.on('error', e => this.dropped(e.message));
    });
    req.on('timeout', () => req.destroy(new Error('timed out')));
    req.on('error', e => this.dropped(e.message));
  }
  dropped(why){
    if(this.stopped || this._retrying) return;
    try{ this.req && this.req.destroy(); }catch(e){}
    this.fails++;
    if(!this.readySent && this.fails >= 3){ this.stopped = true; this.closeSeg(); return this.onFail(why); }
    this.closeSeg();
    this.pendingDisc = this.readySent;
    this.resetTs();
    this._retrying = true;
    setTimeout(() => { this._retrying = false; this.connect(this.url, 0); }, Math.min(8000, 1200 * this.fails));
  }

  feed(chunk){
    let buf = this.rest ? Buffer.concat([this.rest, chunk]) : chunk, i = 0;
    while(i + 188 <= buf.length){
      if(buf[i] !== 0x47){ i++; continue; }
      this.packet(buf.subarray(i, i + 188)); i += 188;
    }
    this.rest = i < buf.length ? Buffer.from(buf.subarray(i)) : null;
  }
  packet(p){
    const pid = ((p[1] & 0x1f) << 8) | p[2], pusi = (p[1] & 0x40) !== 0, afc = (p[3] >> 4) & 3;
    let off = 4, rai = false;
    if(afc & 2){ const al = p[4]; if(al > 0) rai = (p[5] & 0x40) !== 0; off = 5 + al; }
    const hasPayload = (afc & 1) !== 0 && off < 188;
    if(pid === 0 && pusi && hasPayload){ this.pat = Buffer.from(p); this.parsePat(p, off); }
    else if(pid === this.pmtPid && pusi && hasPayload){ this.pmt = Buffer.from(p); this.parsePmt(p, off); }
    const main = this.videoPid >= 0 ? this.videoPid : this.audioPid;
    if(pid === main && pusi && hasPayload){
      const pts = pesPts(p, off);
      if(pts >= 0){
        const key = this.videoPid < 0 || rai || this.isKey(p, off);
        const len = this.curStartPts < 0 ? 0 : ptsDiff(pts, this.curStartPts);
        if(!this.out){ if(key) this.openSeg(pts); }
        else if((key && len >= MIN_CUT) || len >= MAX_CUT || len < 0){ if(len > 0) this.lastPts = pts; this.closeSeg(); this.openSeg(pts); }
        this.lastPts = pts;
      }
    }
    if(this.out && pid !== 0 && pid !== this.pmtPid){ this.out.parts.push(Buffer.from(p)); this.out.size += 188; this.out.media = true; if(this.out.size >= 512 * 1024) this.flush(); }
  }
  parsePat(p, off){
    const ptr = off + 1 + p[off]; if(ptr + 8 >= 188) return;
    const secLen = ((p[ptr + 1] & 0x0f) << 8) | p[ptr + 2], end = Math.min(184, ptr + 3 + secLen - 4);
    for(let i = ptr + 8; i + 4 <= end; i += 4){ const prog = (p[i] << 8) | p[i + 1]; if(prog !== 0){ this.pmtPid = ((p[i + 2] & 0x1f) << 8) | p[i + 3]; return; } }
  }
  parsePmt(p, off){
    const ptr = off + 1 + p[off]; if(ptr + 12 >= 188) return;
    const secLen = ((p[ptr + 1] & 0x0f) << 8) | p[ptr + 2], end = Math.min(184, ptr + 3 + secLen - 4);
    const info = ((p[ptr + 10] & 0x0f) << 8) | p[ptr + 11];
    let v = -1, a = -1, vt = 0;
    for(let i = ptr + 12 + info; i + 5 <= end; ){
      const type = p[i], pid = ((p[i + 1] & 0x1f) << 8) | p[i + 2], es = ((p[i + 3] & 0x0f) << 8) | p[i + 4];
      if(v < 0 && [0x1b, 0x24, 0x02, 0x01, 0x10].includes(type)){ v = pid; vt = type; }
      else if(a < 0 && [0x03, 0x04, 0x0f, 0x11, 0x81, 0x87].includes(type)) a = pid;
      i += 5 + es;
    }
    if(v >= 0 || a >= 0){ this.videoPid = v; this.audioPid = a; this.videoType = vt; }
  }
  isKey(p, off){
    for(let i = off + 9 + p[off + 8]; i + 3 < 188; i++){
      if(p[i] === 0 && p[i + 1] === 0 && p[i + 2] === 1){
        const h = p[i + 3];
        if(this.videoType === 0x24){ const t = (h >> 1) & 0x3f; if((t >= 16 && t <= 21) || t === 32 || t === 33) return true; }
        else if(this.videoType === 0x1b){ const t = h & 0x1f; if(t === 5 || t === 7) return true; }
        else if(h === 0xb3) return true;
      }
    }
    return false;
  }

  openSeg(pts){
    const name = 's' + this.nextSeq + '.ts';
    this.out = { name, file: path.join(this.dir, name), fd: fs.openSync(path.join(this.dir, name), 'w'), parts: [], size: 0, data: false, wall: Date.now() };
    if(this.pat) this.out.parts.push(this.pat);
    if(this.pmt) this.out.parts.push(this.pmt);
    this.curStartPts = pts;
  }
  flush(){
    const o = this.out; if(!o || !o.parts.length) return;
    fs.writeSync(o.fd, Buffer.concat(o.parts)); o.parts = []; o.size = 0; o.data = true;
  }
  closeSeg(){
    const o = this.out; if(!o) return;
    this.flush(); try{ fs.closeSync(o.fd); }catch(e){}
    this.out = null;
    let dur = this.lastPts >= 0 && this.curStartPts >= 0 ? ptsDiff(this.lastPts, this.curStartPts) : 0;
    if(dur <= 0.05 || dur > TARGET + 4) dur = Math.min((Date.now() - o.wall) / 1000, TARGET);
    this.curStartPts = -1;
    if(!o.media || dur < 0.3){ try{ fs.unlinkSync(o.file); }catch(e){} return; }
    this.segs.push({ seq: this.nextSeq++, dur: Math.min(dur, TARGET), disc: this.pendingDisc, name: o.name, file: o.file });
    this.pendingDisc = false;
    this.trim(); this.writePlaylist();
    if(!this.readySent && this.segs.length >= 2){ this.readySent = true; this.onReady(); }
  }
  trim(){
    let total = this.segs.reduce((t, s) => t + s.dur, 0);
    while(this.segs.length > 3 && total > this.windowSec){
      const s = this.segs.shift(); total -= s.dur;
      try{ fs.unlinkSync(s.file); }catch(e){}
      if(s.disc) this.discSeq++;
    }
  }
  writePlaylist(){
    if(!this.segs.length) return;
    let b = `#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:${TARGET}\n#EXT-X-MEDIA-SEQUENCE:${this.segs[0].seq}\n#EXT-X-DISCONTINUITY-SEQUENCE:${this.discSeq}\n`;
    for(const s of this.segs){ if(s.disc) b += '#EXT-X-DISCONTINUITY\n'; b += `#EXTINF:${s.dur.toFixed(3)},\n${s.name}\n`; }
    const tmp = path.join(this.dir, 'live.m3u8.tmp');
    try{ fs.writeFileSync(tmp, b); fs.renameSync(tmp, path.join(this.dir, 'live.m3u8')); }catch(e){}
  }
}

function pesPts(p, off){
  if(off + 14 > 188 || p[off] !== 0 || p[off + 1] !== 0 || p[off + 2] !== 1 || !(p[off + 7] & 0x80)) return -1;
  const b = off + 9;
  return (p[b] & 0x0e) * 2 ** 29 + p[b + 1] * 2 ** 22 + (p[b + 2] & 0xfe) * 2 ** 14 + p[b + 3] * 2 ** 7 + (p[b + 4] >> 1);
}
function wipe(dir){ try{ for(const f of fs.readdirSync(dir)) try{ fs.unlinkSync(path.join(dir, f)); }catch(e){} }catch(e){} }

// Local web server for the buffer, so the player can read it like any live channel
let server = null, port = 0, current = null;
function serve(dir){
  return new Promise(resolve => {
    if(server){ server.dir = dir; return resolve(port); }
    server = http.createServer((req, res) => {
      const name = decodeURIComponent(req.url.split('?')[0]).replace(/^\/+/, '');
      if(!/^[\w.-]+$/.test(name)){ res.writeHead(404); return res.end(); }
      const f = path.join(server.dir, name);
      fs.readFile(f, (err, data) => {
        if(err){ res.writeHead(404); return res.end(); }
        res.writeHead(200, { 'Content-Type': name.endsWith('.m3u8') ? 'application/vnd.apple.mpegurl' : 'video/mp2t', 'Cache-Control': 'no-store', 'Access-Control-Allow-Origin': '*' });
        res.end(data);
      });
    });
    server.dir = dir;
    server.listen(0, '127.0.0.1', () => { port = server.address().port; resolve(port); });
  });
}

async function startRewind(url, dir, minutes){
  stopRewind();
  const p = await serve(dir);
  return new Promise(resolve => {
    let done = false;
    const finish = r => { if(done) return; done = true; clearTimeout(t); resolve(r); };
    const r = current = new Rewind(url, dir, minutes,
      () => finish({ ok: true, url: `http://127.0.0.1:${p}/live.m3u8` }),
      why => { if(current === r) current = null; finish({ ok: false, error: why }); });
    const t = setTimeout(() => { if(current === r){ r.stop(); current = null; } finish({ ok: false, error: 'took too long' }); }, 15000);
    r.start();
  });
}
function stopRewind(){ if(current){ current.stop(); current = null; } }

module.exports = { startRewind, stopRewind, Rewind };
