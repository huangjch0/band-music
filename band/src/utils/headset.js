// Bluetooth headset bridge: talks to the `canopus.btaudio` QuickApp Feature
// provided by our Canopus native module (fork of
// Searchstars/Canopus-Module-BluetoothAudio with a JS bridge). The native
// side exposes one synchronous method `call(op, arg)` returning a JSON
// snapshot string; this wrapper polls it once a second while subscribed.
// When the module is not installed/activated, everything degrades to
// `available: false` and the UI shows installation guidance.

var native = null
var loadTried = false
var listeners = []
var pollTimer = null

var state = {
  available: false,
  status: 'unavailable',
  devices: [],
  connectedName: '',
  connectedAddress: '',
  lastName: '',
  error: ''
}

function emit() {
  for (var i = 0; i < listeners.length; i++) {
    try { listeners[i](state) } catch (e) { /* listener gone */ }
  }
}

function loadNative() {
  if (loadTried) return native
  loadTried = true
  try {
    var req = typeof $app_require$ === 'function' ? $app_require$ : null
    if (req) native = req('@app-module/canopus.btaudio') || null
    if (native && typeof native.call !== 'function') native = null
  } catch (e) {
    native = null
  }
  state.available = !!native
  if (native) state.status = 'idle'
  return native
}

function applySnapshot(snapshot) {
  if (!snapshot) return
  if (snapshot.status) state.status = snapshot.status
  if (snapshot.devices) state.devices = snapshot.devices
  state.connectedName = snapshot.connectedName || ''
  state.connectedAddress = snapshot.connectedAddress || ''
  state.lastName = snapshot.lastName || state.lastName
  state.error = snapshot.error || ''
  if (snapshot.transfer) state.transfer = snapshot.transfer
  emit()
}

function call(op, arg) {
  var mod = loadNative()
  if (!mod) {
    state.available = false
    state.status = 'unavailable'
    emit()
    return false
  }
  try {
    var text = mod.call(op, arg || '')
    applySnapshot(JSON.parse(text))
    return true
  } catch (e) {
    state.status = 'error'
    state.error = String((e && e.message) || e)
    emit()
    return false
  }
}

function startPolling() {
  if (pollTimer || !loadNative()) return
  pollTimer = setInterval(function () { call('getState', '') }, 1000)
}

function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

export function init() {
  loadNative()
  emit()
  if (state.available) call('getState', '')
}

export function subscribe(listener) {
  listeners.push(listener)
  startPolling()
  return function () {
    var i = listeners.indexOf(listener)
    if (i >= 0) listeners.splice(i, 1)
    if (listeners.length === 0) stopPolling()
  }
}

export function getState() { return state }
export function refresh() { return call('getState', '') }
export function startScan() {
  state.devices = []
  state.status = 'scanning'
  state.error = ''
  emit()
  return call('startScan', '')
}
export function stopScan() { return call('stopScan', '') }
export function connect(address) {
  state.status = 'connecting'
  state.error = ''
  emit()
  return call('connect', address)
}
export function reconnectLast() {
  state.status = 'connecting'
  state.error = ''
  emit()
  return call('reconnectLast', '')
}
export function disconnect() { return call('disconnect', '') }
