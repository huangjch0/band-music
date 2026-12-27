// transfer.js — phone -> band song transfer over @system.interconnect.
//
// Wire format: one JSON string per message, always carrying
//   { app: "bandmusic", v: 1, type: ... }
// Phone -> band:
//   {type:"hello"}
//   {type:"query", reqId}
//   {type:"begin", id,title,artist,album,ext,size,chunks,chunkSize,crc32,durationMs}
//   {type:"chunk", id, seq, data(base64 of <=6144 raw bytes), crc(chunk crc32)}
//   {type:"end", id}
//   {type:"abort", id}
//   {type:"delete", id}
// Band -> phone:
//   {type:"hello_ack", songs:[{id,title,size}], usedBytes}
//   {type:"state", reqId, songs, usedBytes}
//   {type:"ack", id, next}            next = next expected chunk seq
//   {type:"done", id, ok, error?}
//   {type:"nack", id, seq, error}
//
// Resume: begin stores <id>.meta.json next to <id>.<ext>.part. If a later
// begin matches the stored meta (size + whole-file crc32 + ext) and the
// .part length is chunk-aligned, ack.next = received chunk count and the
// phone continues from there. Otherwise the stale .part is discarded.
//
// Messages are processed strictly one at a time (queue below) because all
// file operations are async; the phone additionally waits for ack per
// chunk, so ordering is doubly guaranteed.

import interconnect from '@system.interconnect'
import { crc32, createCrc32, base64Decode } from './codec.js'
import {
  MUSIC_DIR, songUri, partUri, metaUri,
  ensureDir, readText, writeText, appendBuffer, writeBuffer, readBuffer,
  fileInfo, deleteQuiet, moveFile,
  loadIndex, saveIndex, usedBytes, findSong, deleteSong
} from './library.js'
import * as player from './player.js'

var APP_TAG = 'bandmusic'
var PROTOCOL_V = 1
var DEFAULT_CHUNK_SIZE = 6144
var VERIFY_READ_SIZE = 32768

var connect = null
var listeners = []
var queue = []
var processing = false

var state = {
  connected: false,
  diag: { msgCount: 0, lastType: '', sendOk: 0, sendFail: 0, readyState: -1, diagnosis: -1 },
  receiving: null,   // {id,title,size,receivedBytes,percent}
  lastError: ''
}

// Active transfer session (one at a time).
var session = null   // {id,title,artist,album,ext,size,chunks,chunkSize,crc32,durationMs,nextSeq,receivedBytes}

export function getState() { return state }

export function subscribe(fn) {
  listeners.push(fn)
  return function unsubscribe() {
    var i = listeners.indexOf(fn)
    if (i >= 0) listeners.splice(i, 1)
  }
}

function emit(kind) {
  var copy = listeners.slice()
  for (var i = 0; i < copy.length; i++) {
    try { copy[i](kind, state) } catch (e) { /* page gone */ }
  }
}

function send(obj) {
  if (!connect) return
  obj.app = APP_TAG
  obj.v = PROTOCOL_V
  // Official interconnect doc: connect.send data is an Object, and
  // community apps pass the object itself (runtime serialises it to
  // JSON for the phone). Passing a JSON *string* here was the prime
  // suspect for acks never reaching the phone on real hardware, so
  // send the object; only if the runtime rejects it, retry once with
  // the string form.
  var triedString = false
  var attempt = function (payload) {
    try {
      connect.send({
        data: payload,
        success: function () { state.diag.sendOk++; emit('diag') },
        fail: function (data, code) {
          if (!triedString) {
            triedString = true
            var text
            try { text = JSON.stringify(obj) } catch (e) { return }
            attempt(text)
            return
          }
          state.diag.sendFail++; emit('diag')
          state.lastError = '发送失败（连接已断开？）' +
            (code !== undefined ? ' code=' + code : '')
          emit('error')
        }
      })
    } catch (e) {
      if (!triedString) {
        triedString = true
        try { attempt(JSON.stringify(obj)) } catch (e2) { /* ignore */ }
      }
    }
  }
  attempt(obj)
}

function songSummaries(songs) {
  var out = []
  for (var i = 0; i < songs.length; i++) {
    out.push({ id: songs[i].id, title: songs[i].title, size: songs[i].size })
  }
  return out
}

function updateReceiving() {
  if (!session) {
    state.receiving = null
  } else {
    var percent = session.size > 0
      ? Math.floor(session.receivedBytes * 100 / session.size)
      : 0
    if (percent > 100) percent = 100
    state.receiving = {
      id: session.id,
      title: session.title,
      size: session.size,
      receivedBytes: session.receivedBytes,
      percent: percent
    }
  }
  emit('receiving')
}

// id/ext go into file names, so keep them strictly filename-safe.
function sanitizeId(id) {
  var s = String(id || '')
  return /^[A-Za-z0-9_-]{1,64}$/.test(s) ? s : ''
}

function sanitizeExt(ext) {
  var s = String(ext || '').toLowerCase().replace(/^\./, '')
  return /^[a-z0-9]{1,8}$/.test(s) ? s : ''
}

function expectedChunkLen(sess, seq) {
  var remaining = sess.size - seq * sess.chunkSize
  if (remaining <= 0) return 0
  return Math.min(sess.chunkSize, remaining)
}

// ---- message handlers (each must call done() exactly once) ------------

function handleHello(msg, done) {
  loadIndex(function (err, songs) {
    send({
      type: 'hello_ack',
      songs: songSummaries(songs),
      usedBytes: usedBytes(songs)
    })
    emit('library')
    done()
  })
}

function handleQuery(msg, done) {
  loadIndex(function (err, songs) {
    send({
      type: 'state',
      reqId: msg.reqId,
      songs: songSummaries(songs),
      usedBytes: usedBytes(songs)
    })
    done()
  })
}

function startFreshSession(sess, done) {
  // Discard any stale partial data, store meta, ack from chunk 0.
  deleteQuiet(partUri(sess.id, sess.ext), function () {
    var meta = {
      id: sess.id, title: sess.title, artist: sess.artist,
      album: sess.album, ext: sess.ext, size: sess.size,
      chunks: sess.chunks, chunkSize: sess.chunkSize,
      crc32: sess.crc32, durationMs: sess.durationMs
    }
    writeText(metaUri(sess.id), JSON.stringify(meta), function (err) {
      session = sess
      session.nextSeq = 0
      session.receivedBytes = 0
      updateReceiving()
      if (err) {
        send({ type: 'nack', id: sess.id, seq: 0, error: 'write meta failed: ' + err.message })
      } else {
        send({ type: 'ack', id: sess.id, next: 0 })
      }
      done()
    })
  })
}

function handleBegin(msg, done) {
  var id = sanitizeId(msg.id)
  var ext = sanitizeExt(msg.ext)
  var size = Number(msg.size) || 0
  var chunkSize = Number(msg.chunkSize) || DEFAULT_CHUNK_SIZE
  var chunks = Number(msg.chunks) || Math.ceil(size / chunkSize)
  var wholeCrc = (Number(msg.crc32) || 0) >>> 0
  if (!id || !ext || size <= 0 || chunkSize <= 0 || chunkSize > 65536 ||
      chunks !== Math.ceil(size / chunkSize)) {
    send({ type: 'nack', id: String(msg.id || ''), seq: 0, error: 'invalid begin' })
    done()
    return
  }
  var sess = {
    id: id,
    title: String(msg.title || id),
    artist: String(msg.artist || ''),
    album: String(msg.album || ''),
    ext: ext,
    size: size,
    chunks: chunks,
    chunkSize: chunkSize,
    crc32: wholeCrc,
    durationMs: Number(msg.durationMs) || 0,
    nextSeq: 0,
    receivedBytes: 0
  }
  ensureDir(function () {
    readText(metaUri(id), function (metaErr, metaText) {
      var meta = null
      if (!metaErr && metaText) {
        try { meta = JSON.parse(metaText) } catch (e) { meta = null }
      }
      var metaMatches = meta &&
        Number(meta.size) === size &&
        ((Number(meta.crc32) || 0) >>> 0) === wholeCrc &&
        String(meta.ext || '') === ext &&
        (Number(meta.chunkSize) || DEFAULT_CHUNK_SIZE) === chunkSize
      if (!metaMatches) {
        startFreshSession(sess, done)
        return
      }
      // Meta matches: resume from whatever complete chunks are on disk.
      fileInfo(partUri(id, ext), function (infoErr, info) {
        var partLen = (!infoErr && info && typeof info.length === 'number')
          ? info.length : 0
        var aligned = (partLen === size) || (partLen % chunkSize === 0)
        if (partLen > size || !aligned) {
          // Corrupt / torn write (append cannot truncate): start over.
          startFreshSession(sess, done)
          return
        }
        session = sess
        session.receivedBytes = partLen
        session.nextSeq = (partLen === size)
          ? chunks
          : Math.floor(partLen / chunkSize)
        updateReceiving()
        send({ type: 'ack', id: id, next: session.nextSeq })
        done()
      })
    })
  })
}

function handleChunk(msg, done) {
  var id = String(msg.id || '')
  var seq = Number(msg.seq)
  if (!session || session.id !== id) {
    send({ type: 'nack', id: id, seq: seq, error: 'no active transfer' })
    done()
    return
  }
  if (seq < session.nextSeq) {
    // Duplicate (phone retried after a lost ack): re-ack, do not rewrite.
    send({ type: 'ack', id: id, next: session.nextSeq })
    done()
    return
  }
  if (seq !== session.nextSeq) {
    send({
      type: 'nack', id: id, seq: seq,
      error: 'expected seq ' + session.nextSeq
    })
    done()
    return
  }
  var bytes = base64Decode(msg.data)
  if (!bytes) {
    send({ type: 'nack', id: id, seq: seq, error: 'bad base64' })
    done()
    return
  }
  var wantLen = expectedChunkLen(session, seq)
  if (bytes.length !== wantLen) {
    send({
      type: 'nack', id: id, seq: seq,
      error: 'bad chunk length ' + bytes.length + ' != ' + wantLen
    })
    done()
    return
  }
  var chunkCrc = crc32(bytes)
  if (chunkCrc !== ((Number(msg.crc) || 0) >>> 0)) {
    send({ type: 'nack', id: id, seq: seq, error: 'chunk crc mismatch' })
    done()
    return
  }
  writeBuffer(partUri(session.id, session.ext), bytes, seq !== 0, function (err) {
    if (err) {
      send({
        type: 'nack', id: id, seq: seq,
        error: 'write failed: ' + (err.message || err.code)
      })
      done()
      return
    }
    session.receivedBytes += bytes.length
    session.nextSeq = seq + 1
    updateReceiving()
    send({ type: 'ack', id: id, next: session.nextSeq })
    done()
  })
}

function verifyPart(sess, cb) {
  // Stream the .part file back in segments and check size + whole crc32.
  var uri = partUri(sess.id, sess.ext)
  fileInfo(uri, function (infoErr, info) {
    if (infoErr || !info) { cb('part file missing'); return }
    if (info.length !== sess.size) {
      cb('size mismatch ' + info.length + ' != ' + sess.size)
      return
    }
    var crc = createCrc32()
    var position = 0
    var step = function () {
      if (position >= sess.size) {
        if (crc.value() !== sess.crc32) cb('whole-file crc mismatch')
        else cb(null)
        return
      }
      var len = Math.min(VERIFY_READ_SIZE, sess.size - position)
      readBuffer(uri, position, len, function (err, buffer) {
        if (err || !buffer || buffer.length === 0) {
          cb('read back failed at ' + position)
          return
        }
        // buffer may be a Uint8Array view; normalise for crc update.
        var bytes = (buffer instanceof Uint8Array)
          ? buffer
          : new Uint8Array(buffer)
        crc.update(bytes)
        position += bytes.length
        step()
      })
    }
    step()
  })
}

function handleEnd(msg, done) {
  var id = String(msg.id || '')
  if (!session || session.id !== id) {
    send({ type: 'done', id: id, ok: false, error: 'no active transfer' })
    done()
    return
  }
  var sess = session
  if (sess.nextSeq < sess.chunks || sess.receivedBytes !== sess.size) {
    send({
      type: 'done', id: id, ok: false,
      error: 'incomplete: ' + sess.receivedBytes + '/' + sess.size
    })
    done()
    return
  }
  verifyPart(sess, function (verifyError) {
    if (verifyError) {
      // Keep .part + meta so the phone can resume / retry.
      state.lastError = '校验失败：' + verifyError
      emit('error')
      send({ type: 'done', id: id, ok: false, error: verifyError })
      done()
      return
    }
    var fileName = sess.id + '.' + sess.ext
    var dst = songUri(fileName)
    // move() may refuse to overwrite: remove an existing copy first.
    deleteQuiet(dst, function () {
      moveFile(partUri(sess.id, sess.ext), dst, function (moveErr) {
        if (moveErr) {
          send({
            type: 'done', id: id, ok: false,
            error: 'move failed: ' + (moveErr.message || moveErr.code)
          })
          done()
          return
        }
        deleteQuiet(metaUri(sess.id), function () {
          loadIndex(function (loadErr, songs) {
            var entry = {
              id: sess.id, title: sess.title, artist: sess.artist,
              album: sess.album, file: fileName, size: sess.size,
              durationMs: sess.durationMs, ext: sess.ext
            }
            var replaced = false
            for (var i = 0; i < songs.length; i++) {
              if (songs[i].id === sess.id) {
                // Old file may have a different extension: clean it up.
                if (songs[i].file !== fileName) {
                  deleteQuiet(songUri(songs[i].file), function () {})
                }
                songs[i] = entry
                replaced = true
                break
              }
            }
            if (!replaced) songs.push(entry)
            saveIndex(songs, function (saveErr, clean) {
              session = null
              updateReceiving()
              player.setSongs(clean)
              emit('library')
              if (saveErr) {
                send({
                  type: 'done', id: id, ok: false,
                  error: 'index save failed: ' + saveErr.message
                })
              } else {
                send({ type: 'done', id: id, ok: true })
              }
              done()
            })
          })
        })
      })
    })
  })
}

function handleAbort(msg, done) {
  // Keep .part + meta on disk so a later begin can resume.
  if (session && session.id === String(msg.id || '')) {
    session = null
    updateReceiving()
  }
  done()
}

function handleDelete(msg, done) {
  var id = sanitizeId(msg.id)
  if (!id) {
    send({ type: 'state', reqId: msg.reqId, songs: [], usedBytes: 0 })
    done()
    return
  }
  if (session && session.id === id) {
    session = null
    updateReceiving()
  }
  player.stopIfPlaying(id)
  deleteSong(id, function (err, songs) {
    player.setSongs(songs)
    emit('library')
    send({
      type: 'state',
      reqId: msg.reqId,
      songs: songSummaries(songs),
      usedBytes: usedBytes(songs)
    })
    done()
  })
}

function processMessage(msg, done) {
  switch (msg.type) {
    case 'ping': send({ type: 'pong', reqId: msg.reqId, msgCount: state.diag.msgCount }); done(); break
    case 'hello': handleHello(msg, done); break
    case 'query': handleQuery(msg, done); break
    case 'begin': handleBegin(msg, done); break
    case 'chunk': handleChunk(msg, done); break
    case 'end': handleEnd(msg, done); break
    case 'abort': handleAbort(msg, done); break
    case 'delete': handleDelete(msg, done); break
    default: done(); break
  }
}

function replyError(msg, error) {
  if (msg.type === 'begin' || msg.type === 'chunk') {
    send({ type: 'nack', id: String(msg.id || ''),
           seq: Number(msg.seq) || 0, error: error })
  } else if (msg.type === 'end') {
    send({ type: 'done', id: String(msg.id || ''), ok: false, error: error })
  } else if (msg.type === 'hello' || msg.type === 'query') {
    send({ type: 'state', reqId: msg.reqId, songs: [], usedBytes: 0,
           error: error })
  }
}

function pumpQueue() {
  if (processing) return
  var msg = queue.shift()
  if (!msg) return
  processing = true
  var finished = false
  var watchdog = setTimeout(function () {
    // A handler whose file callback never fired must not wedge the
    // queue (that is exactly how begin retries all went unanswered).
    // Report the failure to the phone and move on; a late ack from
    // the original handler is harmless (phone dedupes by seq).
    state.lastError = '处理 ' + msg.type + ' 超时'
    emit('error')
    replyError(msg, 'band handler timeout: ' + msg.type)
    done()
  }, 7000)
  var done = function () {
    if (finished) return
    finished = true
    clearTimeout(watchdog)
    processing = false
    pumpQueue()
  }
  try {
    processMessage(msg, done)
  } catch (e) {
    state.lastError = '处理消息失败：' + String(e)
    emit('error')
    replyError(msg, 'band exception: ' + String(e))
    done()
  }
}

function onRawMessage(data) {
  var msg = null
  if (data && typeof data === 'object' && data.type) {
    msg = data
  } else if (data && typeof data === 'object' &&
             data.data && typeof data.data === 'object' && data.data.type) {
    msg = data.data
  } else {
    var text = ''
    if (typeof data === 'string') text = data
    else if (data && typeof data.data === 'string') text = data.data
    else if (data) text = String(data)
    if (!text) return
    try { msg = JSON.parse(text) } catch (e) { return }
    // Tolerate a {data: "<json>"} / {data: {...}} wrapper.
    if (msg && !msg.type && msg.data !== undefined) {
      if (typeof msg.data === 'string') {
        try { msg = JSON.parse(msg.data) } catch (e) { return }
      } else if (msg.data && typeof msg.data === 'object') {
        msg = msg.data
      }
    }
  }
  if (!msg || typeof msg !== 'object' || !msg.type) return
  state.diag.msgCount++
  state.diag.lastType = msg.type
  emit('diag')
  // Tolerate a missing app tag, reject a mismatched one.
  if (msg.app !== undefined && msg.app !== APP_TAG) return
  queue.push(msg)
  pumpQueue()
}

// Idempotent: safe to call from app.ux onCreate and page onInit/onShow.
// onmessage etc. are property assignments, so the last init wins and no
// duplicate handling can occur.
export function init() {
  try {
    if (!connect) connect = interconnect.instance()
  } catch (e) {
    state.lastError = 'interconnect 不可用：' + String(e)
    emit('error')
    return
  }
  if (!connect) return
  connect.onmessage = function (data) { onRawMessage(data) }
  connect.onopen = function () {
    state.connected = true
    emit('connection')
  }
  connect.onclose = function () {
    state.connected = false
    emit('connection')
  }
  connect.onerror = function () {
    state.connected = false
    emit('connection')
  }
  try {
    connect.getReadyState({
      success: function (data) {
        state.connected = !!(data && data.status === 1)
        state.diag.readyState = data ? data.status : -1
        emit('connection')
      },
      fail: function () { /* keep previous state */ }
    })
  } catch (e) { /* ignore */ }
  try {
    if (connect.diagnosis) connect.diagnosis({
      timeout: 8000,
      success: function (data) {
        state.diag.diagnosis = data ? data.status : -1
        state.connected = state.diag.diagnosis === 0
        emit('diag'); emit('connection')
      },
      fail: function () { state.diag.diagnosis = 1000; emit('diag') }
    })
  } catch (e) { /* ignore */ }
  ensureDir(function () {})
}
