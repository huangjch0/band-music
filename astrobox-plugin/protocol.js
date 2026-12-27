'use strict';
/**
 * BandMusic wire protocol — JS mirror of the phone app's Protocol.java.
 * Same JSON string messages, so the band quick-app cannot tell whether the
 * sender is the Android app or this AstroBox plugin.
 *
 *   {"app":"bandmusic","v":1,"type":<type>, ...}
 * Phone/plugin -> band: hello / query{reqId} /
 *   begin{id,title,artist,album,ext,size,chunks,chunkSize:6144,crc32,durationMs} /
 *   chunk{id,seq,data(base64),crc} / end{id} / abort{id} / delete{id}
 * Band -> phone/plugin: hello_ack{songs,usedBytes} / state{reqId,songs,usedBytes} /
 *   ack{id,next} / done{id,ok,error} / nack{id,seq,error}
 */

const APP = 'bandmusic';
const VERSION = 1;
const CHUNK_SIZE = 6144;
const ACK_TIMEOUT_MS = 8000;
const MAX_ATTEMPTS = 5;

// --- CRC32 (IEEE, same polynomial as java.util.zip.CRC32) -------------------
const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();

function crc32(bytes) {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) {
    crc = CRC_TABLE[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

/** Stable song id: hex(crc32(file)) + "-" + size (resume matching). */
function songId(fileCrc32, size) {
  return fileCrc32.toString(16).padStart(8, '0') + '-' + size;
}

function chunkCount(size) {
  return size <= 0 ? 0 : Math.ceil(size / CHUNK_SIZE);
}

function base64Encode(bytes) {
  // Chunk is at most 6144 bytes, so a plain binary string is fine.
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  if (typeof btoa === 'function') return btoa(bin);
  // Node fallback (local tests).
  return Buffer.from(bytes).toString('base64');
}

function msg(type, fields) {
  return JSON.stringify(Object.assign({ app: APP, v: VERSION, type }, fields || {}));
}

function parseMessage(json) {
  try {
    const o = typeof json === 'string' ? JSON.parse(json) : json;
    if (!o || o.app !== APP || o.v !== VERSION || !o.type) return null;
    return o;
  } catch (e) {
    return null;
  }
}

/**
 * Serial sender with the same semantics as the Android TransferEngine:
 * one chunk at a time, wait for ack{next}, 8s timeout / nack -> resend
 * (max 5 attempts), begin's ack.next is the resume point.
 *
 * `transport` is injected by index.js once the AstroBox host API is wired:
 *   transport.send(jsonString)
 *   transport.onMessage = (jsonString) => {}   // assigned by this class
 */
class BandMusicSender {
  constructor(transport, hooks) {
    this.transport = transport;
    this.hooks = hooks || {}; // {onLog, onProgress, onBandState}
    this.waiter = null;       // single in-flight wait (serial protocol)
    this.reqCounter = 0;
    transport.onMessage = (json) => this._onMessage(json);
  }

  _log(line) { if (this.hooks.onLog) this.hooks.onLog(line); }

  _onMessage(json) {
    const m = parseMessage(json);
    if (!m) return;
    if (m.type === 'hello_ack' || m.type === 'state') {
      if (this.hooks.onBandState) {
        this.hooks.onBandState(m.songs || [], m.usedBytes == null ? -1 : m.usedBytes);
      }
      return;
    }
    if (this.waiter) this.waiter(m);
  }

  /** Wait for ack(next>afterSeq) / nack(seq) / done for `id`, or timeout. */
  _wait(id, afterSeq, nackSeq) {
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        if (this.waiter === handler) this.waiter = null;
        resolve({ kind: 'timeout' });
      }, ACK_TIMEOUT_MS);
      const handler = (m) => {
        if (m.id !== id) return;
        let result = null;
        if (m.type === 'done') result = { kind: 'done', ok: !!m.ok, error: m.error || '' };
        else if (m.type === 'nack' && nackSeq >= 0 && m.seq === nackSeq)
          result = { kind: 'nack', error: m.error || '' };
        else if (m.type === 'ack' && m.next > afterSeq)
          result = { kind: 'ack', next: m.next };
        if (result) {
          clearTimeout(timer);
          if (this.waiter === handler) this.waiter = null;
          resolve(result);
        }
      };
      this.waiter = handler;
    });
  }

  hello() { this.transport.send(msg('hello')); }

  query() { this.transport.send(msg('query', { reqId: 'q' + (++this.reqCounter) })); }

  deleteFromBand(id) {
    this.transport.send(msg('delete', { id }));
    this.query();
  }

  abort(id) { this.transport.send(msg('abort', { id })); }

  /**
   * Send one song. `song`: {title,artist,album,ext,durationMs,bytes:Uint8Array}
   * Resolves {ok,error}; never rejects for protocol-level failures.
   */
  async sendSong(song) {
    const bytes = song.bytes;
    const size = bytes.length;
    const fileCrc = crc32(bytes);
    const id = songId(fileCrc, size);
    const chunks = chunkCount(size);
    if (chunks === 0) return { ok: false, error: '文件为空' };

    let seq = -1;
    for (let attempt = 1; attempt <= MAX_ATTEMPTS && seq < 0; attempt++) {
      const wait = this._wait(id, -1, -1);
      this.transport.send(msg('begin', {
        id,
        title: song.title || '',
        artist: song.artist || '',
        album: song.album || '',
        ext: song.ext || '',
        size,
        chunks,
        chunkSize: CHUNK_SIZE,
        crc32: fileCrc,
        durationMs: song.durationMs || 0,
      }));
      const r = await wait;
      if (r.kind === 'ack') seq = Math.min(r.next, chunks);
      else if (r.kind === 'done') return { ok: r.ok, error: r.error };
      else this._log(`begin 无 ack（第 ${attempt}/${MAX_ATTEMPTS} 次）`);
    }
    if (seq < 0) return { ok: false, error: 'begin 多次无响应' };
    if (seq > 0) this._log(`断点续传：从第 ${seq}/${chunks} 片继续`);

    while (seq < chunks) {
      const slice = bytes.subarray(seq * CHUNK_SIZE, Math.min(size, (seq + 1) * CHUNK_SIZE));
      const data = base64Encode(slice);
      const crc = crc32(slice);
      let acked = false;
      for (let attempt = 1; attempt <= MAX_ATTEMPTS && !acked; attempt++) {
        const wait = this._wait(id, seq, seq);
        this.transport.send(msg('chunk', { id, seq, data, crc }));
        const r = await wait;
        if (r.kind === 'ack') {
          seq = Math.max(seq + 1, Math.min(r.next, chunks));
          acked = true;
        } else if (r.kind === 'done') {
          return { ok: r.ok, error: r.error };
        } else {
          this._log(`第 ${seq} 片 ${r.kind === 'nack' ? '被拒: ' + r.error : 'ack 超时'}，`
            + `重发 ${attempt}/${MAX_ATTEMPTS}`);
        }
      }
      if (!acked) return { ok: false, error: `第 ${seq} 片重发 ${MAX_ATTEMPTS} 次仍失败` };
      if (this.hooks.onProgress) this.hooks.onProgress(seq, chunks);
    }

    for (let attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      const wait = this._wait(id, Number.MAX_SAFE_INTEGER, -1);
      this.transport.send(msg('end', { id }));
      const r = await wait;
      if (r.kind === 'done') return { ok: r.ok, error: r.error };
      this._log(`end 无 done（第 ${attempt}/${MAX_ATTEMPTS} 次）`);
    }
    return { ok: false, error: 'end 多次无响应，未收到 done' };
  }

  /** Send a queue serially; stops reporting per-song results via hooks. */
  async sendQueue(songs) {
    const results = [];
    for (const song of songs) {
      const r = await this.sendSong(song);
      results.push(r);
      if (this.hooks.onSongDone) this.hooks.onSongDone(song, r);
      this.query();
    }
    return results;
  }
}

if (typeof module !== 'undefined' && module.exports) {
  module.exports = {
    APP, VERSION, CHUNK_SIZE, ACK_TIMEOUT_MS, MAX_ATTEMPTS,
    crc32, songId, chunkCount, base64Encode, msg, parseMessage, BandMusicSender,
  };
}
