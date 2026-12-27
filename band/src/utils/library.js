// library.js — song index + file helpers (singleton state lives in the
// files themselves; index.json is the source of truth).
//
// Layout under internal://files/music/:
//   index.json          [{id,title,artist,album,file,size,durationMs,ext}]
//   <id>.<ext>          finished song file
//   <id>.<ext>.part     partially received song (resume support)
//   <id>.meta.json      begin-message metadata for the .part file
//
// All file APIs are callback based (@system.file). Every helper here takes
// cb(err, data); err is null on success. fail callbacks in the quickapp
// runtime receive (data, code), so both are folded into one Error-ish
// object {code, message}.

import file from '@system.file'

export var MUSIC_DIR = 'internal://files/music'
export var INDEX_URI = MUSIC_DIR + '/index.json'

// Vela file callbacks are not guaranteed to fire on every firmware
// path (observed: a hung callback wedges the transfer queue forever,
// so begin never gets its ack). Every helper therefore races its
// callback against a timeout and reports an error instead of hanging.
var FILE_CB_TIMEOUT_MS = 4000
function guardCb(cb, makeErr) {
  var fired = false
  var timer = setTimeout(function () {
    if (fired) return
    fired = true
    cb(makeErr())
  }, FILE_CB_TIMEOUT_MS)
  return function () {
    if (fired) return
    fired = true
    clearTimeout(timer)
    cb.apply(null, arguments)
  }
}
function timeoutErr(what) {
  return { code: -2, message: what + ' timeout (no file callback)' }
}

function failErr(data, code) {
  var message = ''
  if (typeof data === 'string') message = data
  else if (data && data.message) message = data.message
  else if (data !== undefined && data !== null) message = String(data)
  return { code: (code === undefined || code === null) ? -1 : code, message: message }
}

export function songUri(fileName) {
  return MUSIC_DIR + '/' + fileName
}

export function partUri(id, ext) {
  return MUSIC_DIR + '/' + id + '.' + ext + '.part'
}

export function metaUri(id) {
  return MUSIC_DIR + '/' + id + '.meta.json'
}

// Create the music directory. file.mkdir is documented in the official
// file API; it fails when the directory already exists, which is fine.
// As a belt-and-braces fallback (in case mkdir behaves differently on a
// real Band 10 Pro), a failed first write is retried after writing a
// placeholder file — see writeText/writeArrayBuffer below.
// TODO(real-device): verify mkdir on internal://files/music.
var dirReady = false
export function ensureDir(cb0) {
  if (dirReady) { cb0(null); return }
  var cb = guardCb(cb0, function () { dirReady = true; return null })
  try {
    file.mkdir({
      uri: MUSIC_DIR,
      recursive: true,
      success: function () { dirReady = true; cb(null) },
      fail: function () {
        // Most likely "already exists". Proceed; the write retry path
        // below covers the case where the directory really is missing.
        dirReady = true
        cb(null)
      }
    })
  } catch (e) {
    dirReady = true
    cb(null)
  }
}

function writePlaceholder(cb) {
  // Writing any file inside the directory may create the directory on
  // firmwares where mkdir is unavailable/quirky.
  try {
    file.writeText({
      uri: MUSIC_DIR + '/.keep',
      text: 'bandmusic',
      success: function () { cb(null) },
      fail: function (data, code) { cb(failErr(data, code)) }
    })
  } catch (e) {
    cb({ code: -1, message: String(e) })
  }
}

export function readText(uri, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('readText') })
  try {
    file.readText({
      uri: uri,
      success: function (data) { cb(null, data && data.text ? data.text : '') },
      fail: function (data, code) { cb(failErr(data, code)) }
    })
  } catch (e) { cb({ code: -1, message: String(e) }) }
}

export function writeText(uri, text, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('writeText') })
  ensureDir(function () {
    var attempt = function (isRetry) {
      try {
        file.writeText({
          uri: uri,
          text: text,
          success: function () { cb(null) },
          fail: function (data, code) {
            if (!isRetry) {
              dirReady = false
              ensureDir(function () {
                writePlaceholder(function () { attempt(true) })
              })
            } else {
              cb(failErr(data, code))
            }
          }
        })
      } catch (e) { cb({ code: -1, message: String(e) }) }
    }
    attempt(false)
  })
}

export function appendBuffer(uri, buffer, cb) {
  writeBuffer(uri, buffer, true, cb)
}

// append=false truncates/creates: used for chunk 0 so a stale .part
// from an earlier transfer can never pollute a fresh one.
export function writeBuffer(uri, buffer, append, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('writeArrayBuffer') })
  ensureDir(function () {
    var attempt = function (isRetry) {
      try {
        file.writeArrayBuffer({
          uri: uri,
          buffer: buffer,
          append: append,
          success: function () { cb(null) },
          fail: function (data, code) {
            // Never placeholder-retry an append: if the first append
            // actually landed but reported failure (lost callback),
            // retrying appends the chunk twice and corrupts the
            // .part file. The transfer layer length-checks on retry.
            if (!isRetry && !append) {
              dirReady = false
              ensureDir(function () {
                writePlaceholder(function () { attempt(true) })
              })
            } else {
              cb(failErr(data, code))
            }
          }
        })
      } catch (e) { cb({ code: -1, message: String(e) }) }
    }
    attempt(false)
  })
}

export function readBuffer(uri, position, length, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('readArrayBuffer') })
  try {
    file.readArrayBuffer({
      uri: uri,
      position: position,
      length: length,
      success: function (data) { cb(null, data ? data.buffer : null) },
      fail: function (data, code) { cb(failErr(data, code)) }
    })
  } catch (e) { cb({ code: -1, message: String(e) }) }
}

export function fileInfo(uri, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('file.get') })
  try {
    file.get({
      uri: uri,
      success: function (data) { cb(null, data) },
      fail: function (data, code) { cb(failErr(data, code)) }
    })
  } catch (e) { cb({ code: -1, message: String(e) }) }
}

export function deleteFile(uri, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('file.delete') })
  try {
    file.delete({
      uri: uri,
      success: function () { cb(null) },
      fail: function (data, code) { cb(failErr(data, code)) }
    })
  } catch (e) { cb({ code: -1, message: String(e) }) }
}

// Delete and ignore any error (missing file etc.).
export function deleteQuiet(uri, cb) {
  deleteFile(uri, function () { if (cb) cb(null) })
}

export function moveFile(srcUri, dstUri, cb0) {
  var cb = guardCb(cb0, function () { return timeoutErr('file.move') })
  try {
    file.move({
      srcUri: srcUri,
      dstUri: dstUri,
      success: function (data) { cb(null, data) },
      fail: function (data, code) { cb(failErr(data, code)) }
    })
  } catch (e) { cb({ code: -1, message: String(e) }) }
}

// ---- index.json -------------------------------------------------------

function normalizeSong(raw) {
  if (!raw || typeof raw !== 'object') return null
  var id = String(raw.id || '')
  if (!id) return null
  var ext = String(raw.ext || 'mp3').toLowerCase()
  return {
    id: id,
    title: String(raw.title || id),
    artist: String(raw.artist || ''),
    album: String(raw.album || ''),
    file: String(raw.file || (id + '.' + ext)),
    size: Number(raw.size) || 0,
    durationMs: Number(raw.durationMs) || 0,
    ext: ext
  }
}

export function loadIndex(cb) {
  ensureDir(function () {
    readText(INDEX_URI, function (err, text) {
      if (err) {
        // No index yet (first run) — treat as empty library and try to
        // create the file so later writes have a directory to land in.
        writeText(INDEX_URI, '[]', function () { cb(null, []) })
        return
      }
      var songs = []
      try {
        var parsed = JSON.parse(text || '[]')
        if (parsed && parsed.length !== undefined) {
          for (var i = 0; i < parsed.length; i++) {
            var song = normalizeSong(parsed[i])
            if (song) songs.push(song)
          }
        }
      } catch (e) {
        songs = []
      }
      cb(null, songs)
    })
  })
}

export function saveIndex(songs, cb) {
  var clean = []
  for (var i = 0; i < songs.length; i++) {
    var s = normalizeSong(songs[i])
    if (s) clean.push(s)
  }
  writeText(INDEX_URI, JSON.stringify(clean), function (err) {
    cb(err, clean)
  })
}

// ---- carrier watchface import -----------------------------------------
// The Lua carrier watchface drops song files plus bandmusic-import.json
// ([{id,title,artist,album,file,size,durationMs,ext}]) into this
// directory. Merge entries whose file actually exists into index.json.
// Idempotent: ids already indexed are skipped, so re-running the
// carrier or reopening the app never duplicates songs.
export var IMPORT_URI = MUSIC_DIR + '/bandmusic-import.json'
var importing = false
export function importCarrier(cb) {
  if (importing) { cb(null, 0); return }
  importing = true
  var done = function (err, added) { importing = false; cb(err, added || 0) }
  readText(IMPORT_URI, function (err, text) {
    if (err || !text) { done(null, 0); return }
    var entries = []
    try {
      var parsed = JSON.parse(text)
      if (parsed && parsed.length !== undefined) {
        for (var i = 0; i < parsed.length; i++) {
          var s = normalizeSong(parsed[i])
          if (s) entries.push(s)
        }
      }
    } catch (e) { done(null, 0); return }
    if (!entries.length) { done(null, 0); return }
    loadIndex(function (loadErr, songs) {
      var idx = 0
      var added = 0
      var next = function () {
        if (idx >= entries.length) {
          if (!added) { done(null, 0); return }
          saveIndex(songs, function (saveErr) { done(saveErr, added) })
          return
        }
        var entry = entries[idx++]
        if (findSong(songs, entry.id)) { next(); return }
        fileInfo(songUri(entry.file), function (infoErr, info) {
          var len = info ? Number(info.length || info.size) || 0 : 0
          if (!infoErr && len > 0) {
            if (!entry.size) entry.size = len
            songs.push(entry)
            added++
          }
          next()
        })
      }
      next()
    })
  })
}

export function usedBytes(songs) {
  var total = 0
  for (var i = 0; i < songs.length; i++) total += Number(songs[i].size) || 0
  return total
}

export function findSong(songs, id) {
  for (var i = 0; i < songs.length; i++) {
    if (songs[i].id === id) return songs[i]
  }
  return null
}

// Remove a song file + its .part/.meta leftovers + index entry.
// cb(err, songs) with the updated index.
export function deleteSong(id, cb) {
  loadIndex(function (err, songs) {
    var target = findSong(songs, id)
    var remaining = []
    for (var i = 0; i < songs.length; i++) {
      if (songs[i].id !== id) remaining.push(songs[i])
    }
    var uris = []
    if (target) {
      uris.push(songUri(target.file))
      uris.push(partUri(target.id, target.ext))
    }
    uris.push(metaUri(id))
    var idx = 0
    var next = function () {
      if (idx >= uris.length) {
        saveIndex(remaining, function (saveErr, clean) {
          cb(saveErr, clean)
        })
        return
      }
      deleteQuiet(uris[idx++], next)
    }
    next()
  })
}

// ---- display formatting ----------------------------------------------

export function formatBytes(bytes) {
  var n = Number(bytes) || 0
  if (n < 1024) return n + ' B'
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB'
  if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + ' MB'
  return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB'
}

export function formatTime(seconds) {
  var s = Math.floor(Number(seconds) || 0)
  if (s < 0 || isNaN(s)) s = 0
  var m = Math.floor(s / 60)
  var r = s % 60
  return m + ':' + (r < 10 ? '0' : '') + r
}
