// player.js — @system.audio singleton.
//
// Initialised from app.ux (so background playback / ended handling is not
// tied to a page lifecycle) and re-initialised idempotently from the page
// (onInit/onShow) so the audio event handlers always point at the live
// module instance. Handlers are plain property assignments
// (audio.onplay = ...), so re-binding simply overwrites the old handler.
//
// Modes: 'sequence' 顺序播放（播完停止） / 'loopAll' 列表循环 /
//        'loopOne' 单曲循环 (audio.loop = true) / 'shuffle' 随机播放

import audio from '@system.audio'
import { songUri } from './library.js'

export var MODES = ['sequence', 'loopAll', 'loopOne', 'shuffle']
export var MODE_LABELS = {
  sequence: '顺序',
  loopAll: '列表循环',
  loopOne: '单曲循环',
  shuffle: '随机'
}

var state = {
  songs: [],
  currentIndex: -1,
  currentId: '',
  loadedId: '',        // id currently loaded into audio.src
  playing: false,
  currentTime: 0,      // seconds
  duration: 0,         // seconds, 0 = unknown
  volume: 0.7,
  mode: 'loopAll',
  lastError: ''
}

var listeners = []
var pollTimer = null
var lastPolledSecond = -1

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

export function currentSong() {
  if (state.currentIndex >= 0 && state.currentIndex < state.songs.length) {
    return state.songs[state.currentIndex]
  }
  return null
}

// Replace the playlist (after index reload / transfer / delete) while
// keeping the current song selected when it still exists.
export function setSongs(songs) {
  state.songs = songs || []
  var idx = -1
  for (var i = 0; i < state.songs.length; i++) {
    if (state.songs[i].id === state.currentId) { idx = i; break }
  }
  if (idx >= 0) {
    state.currentIndex = idx
  } else if (state.currentId) {
    // Current song was deleted.
    state.currentIndex = -1
    state.currentId = ''
    state.loadedId = ''
    state.playing = false
    state.currentTime = 0
    state.duration = 0
  }
  emit('songs')
}

function readVolume() {
  try {
    var v = audio.volume
    if (typeof v === 'number' && !isNaN(v) && v >= 0 && v <= 1) {
      state.volume = v
    }
  } catch (e) { /* keep default */ }
}

function poll() {
  if (!state.loadedId) return
  try {
    var ct = audio.currentTime
    var dur = audio.duration
    if (typeof ct === 'number' && !isNaN(ct) && ct >= 0) state.currentTime = ct
    if (typeof dur === 'number' && !isNaN(dur) && dur > 0) state.duration = dur
  } catch (e) { /* ignore */ }
  var sec = Math.floor(state.currentTime)
  if (sec !== lastPolledSecond) {
    lastPolledSecond = sec
    emit('progress')
  }
}

function startPolling() {
  if (pollTimer !== null) return
  if (typeof setInterval !== 'function') return
  pollTimer = setInterval(poll, 500)
}

export function init() {
  readVolume()
  // Event handlers: these also fire for passive triggers such as
  // Bluetooth-earbud play/pause buttons and audio-focus loss, which is
  // exactly what keeps the UI in sync with the earbuds.
  audio.onplay = function () {
    state.playing = true
    state.lastError = ''
    poll()
    emit('state')
  }
  audio.onpause = function () {
    state.playing = false
    poll()
    emit('state')
  }
  audio.onstop = function () {
    state.playing = false
    emit('state')
  }
  audio.onloadeddata = function () {
    poll()
    emit('progress')
  }
  audio.onended = function () {
    handleEnded()
  }
  audio.onerror = function () {
    state.playing = false
    state.lastError = '播放出错，请检查文件或蓝牙耳机连接'
    emit('error')
  }
  startPolling()
}

function loadAndPlay(song) {
  state.loadedId = song.id
  state.currentTime = 0
  state.duration = song.durationMs ? song.durationMs / 1000 : 0
  lastPolledSecond = -1
  try {
    audio.loop = (state.mode === 'loopOne')
    audio.meta = {
      title: song.title || '',
      artist: song.artist || '',
      album: song.album || ''
    }
    audio.src = songUri(song.file)
    audio.play()
  } catch (e) {
    state.lastError = '播放失败：' + String(e)
    emit('error')
    return
  }
  state.playing = true
  emit('state')
}

export function playAt(index) {
  if (index < 0 || index >= state.songs.length) return
  var song = state.songs[index]
  state.currentIndex = index
  state.currentId = song.id
  if (state.loadedId === song.id) {
    // Same song already loaded: resume instead of restarting.
    try { audio.play() } catch (e) { /* ignore */ }
    state.playing = true
    emit('state')
    return
  }
  loadAndPlay(song)
}

export function toggle() {
  var song = currentSong()
  if (!song) {
    if (state.songs.length > 0) playAt(0)
    return
  }
  if (state.playing) {
    try { audio.pause() } catch (e) { /* ignore */ }
    state.playing = false
    emit('state')
  } else if (state.loadedId === song.id) {
    try { audio.play() } catch (e) { /* ignore */ }
    state.playing = true
    emit('state')
  } else {
    loadAndPlay(song)
  }
}

export function pause() {
  try { audio.pause() } catch (e) { /* ignore */ }
  state.playing = false
  emit('state')
}

export function stop() {
  try { audio.stop() } catch (e) { /* ignore */ }
  state.playing = false
  state.loadedId = ''
  state.currentTime = 0
  emit('state')
}

// Stop playback if the given song is the one loaded (used on delete).
// Also checks audio.src directly, in case this module instance is not the
// one that started playback (app vs page bundle) — audio itself is a
// system singleton either way.
export function stopIfPlaying(id) {
  var srcMatch = false
  try {
    var src = audio.src || ''
    srcMatch = src.indexOf('/' + id + '.') >= 0
  } catch (e) { /* ignore */ }
  if (state.loadedId === id || state.currentId === id || srcMatch) {
    stop()
    if (state.currentId === id) {
      state.currentId = ''
      state.currentIndex = -1
      state.duration = 0
    }
    emit('songs')
  }
}

function randomIndex() {
  var n = state.songs.length
  if (n <= 1) return 0
  var idx = state.currentIndex
  while (idx === state.currentIndex) {
    idx = Math.floor(Math.random() * n)
  }
  return idx
}

// Manual next/prev always wraps around the list (except shuffle picks a
// random other song). Auto-advance on 'ended' follows the mode.
export function next() {
  if (state.songs.length === 0) return
  if (state.mode === 'shuffle') { playAt(randomIndex()); return }
  var idx = state.currentIndex + 1
  if (idx >= state.songs.length) idx = 0
  playAt(idx)
}

export function prev() {
  if (state.songs.length === 0) return
  if (state.mode === 'shuffle') { playAt(randomIndex()); return }
  var idx = state.currentIndex - 1
  if (idx < 0) idx = state.songs.length - 1
  playAt(idx)
}

function handleEnded() {
  state.playing = false
  if (state.songs.length === 0) { emit('state'); return }
  if (state.mode === 'loopOne') {
    // audio.loop should already repeat the track; if 'ended' still fired
    // (firmware quirk), replay manually.
    var song = currentSong()
    if (song) {
      state.loadedId = ''
      loadAndPlay(song)
      return
    }
    emit('state')
    return
  }
  if (state.mode === 'shuffle') { playAt(randomIndex()); return }
  if (state.mode === 'loopAll') { next(); return }
  // sequence: advance until the last song, then stop.
  if (state.currentIndex < state.songs.length - 1) {
    playAt(state.currentIndex + 1)
  } else {
    state.currentTime = state.duration
    emit('state')
  }
}

export function cycleMode() {
  var i = MODES.indexOf(state.mode)
  state.mode = MODES[(i + 1) % MODES.length]
  try { audio.loop = (state.mode === 'loopOne') } catch (e) { /* ignore */ }
  emit('state')
  return state.mode
}

export function setVolume(v) {
  var value = Math.max(0, Math.min(1, v))
  state.volume = value
  try { audio.volume = value } catch (e) { /* ignore */ }
  emit('state')
}

export function volumeUp() { setVolume(state.volume + 0.1) }
export function volumeDown() { setVolume(state.volume - 0.1) }

export function seekBy(deltaSeconds) {
  if (!state.loadedId) return
  var target = state.currentTime + deltaSeconds
  if (target < 0) target = 0
  if (state.duration > 0 && target > state.duration) target = state.duration
  try {
    audio.currentTime = target
    state.currentTime = target
  } catch (e) { /* ignore */ }
  emit('progress')
}

// Refresh playing/progress from the system (page onShow).
export function syncFromSystem() {
  readVolume()
  poll()
  try {
    audio.getPlayState({
      success: function (data) {
        if (data) {
          state.playing = (data.state === 'play')
          if (typeof data.currentTime === 'number' && data.currentTime >= 0) {
            state.currentTime = data.currentTime
          }
          if (typeof data.duration === 'number' && !isNaN(data.duration) && data.duration > 0) {
            state.duration = data.duration
          }
          if (typeof data.volume === 'number' && !isNaN(data.volume)) {
            state.volume = data.volume
          }
        }
        emit('state')
      },
      fail: function () { emit('state') }
    })
  } catch (e) {
    emit('state')
  }
}
