// codec.js — CRC32 (IEEE, poly 0xEDB88320) + base64 decode, implemented
// by hand: the Vela JS runtime does not guarantee atob/btoa.
//
// CRC values are handled as unsigned 32-bit numbers. JavaScript bitwise
// operators produce signed 32-bit values, so every result is normalised
// with `>>> 0` before comparison with the values sent by the phone.

var CRC_TABLE = null

function buildTable() {
  var table = new Array(256)
  for (var n = 0; n < 256; n++) {
    var c = n
    for (var k = 0; k < 8; k++) {
      c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1)
    }
    table[n] = c >>> 0
  }
  return table
}

// Incremental CRC32. Usage:
//   var crc = createCrc32()
//   crc.update(uint8array)   // any number of times
//   crc.value()              // unsigned 32-bit result
export function createCrc32() {
  if (!CRC_TABLE) CRC_TABLE = buildTable()
  var table = CRC_TABLE
  var state = 0xFFFFFFFF
  return {
    update: function (bytes) {
      var c = state
      for (var i = 0; i < bytes.length; i++) {
        c = table[(c ^ bytes[i]) & 0xFF] ^ (c >>> 8)
      }
      state = c
    },
    value: function () {
      return (state ^ 0xFFFFFFFF) >>> 0
    }
  }
}

export function crc32(bytes) {
  var crc = createCrc32()
  crc.update(bytes)
  return crc.value()
}

var B64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
var B64_LOOKUP = null

function buildLookup() {
  var lookup = {}
  for (var i = 0; i < B64_CHARS.length; i++) {
    lookup[B64_CHARS.charAt(i)] = i
  }
  return lookup
}

// Decode a base64 string into a Uint8Array.
// Returns null on invalid input (bad character / bad length).
// Whitespace is ignored; padding '=' is optional.
export function base64Decode(input) {
  if (typeof input !== 'string') return null
  if (!B64_LOOKUP) B64_LOOKUP = buildLookup()
  var lookup = B64_LOOKUP

  // Strip whitespace and padding, validate characters.
  var clean = ''
  for (var i = 0; i < input.length; i++) {
    var ch = input.charAt(i)
    if (ch === '=' || ch === ' ' || ch === '\n' || ch === '\r' || ch === '\t') continue
    if (lookup[ch] === undefined) return null
    clean += ch
  }
  if (clean.length % 4 === 1) return null

  var outLen = Math.floor(clean.length * 6 / 8)
  var out = new Uint8Array(outLen)
  var buffer = 0
  var bits = 0
  var pos = 0
  for (var j = 0; j < clean.length; j++) {
    buffer = (buffer << 6) | lookup[clean.charAt(j)]
    bits += 6
    if (bits >= 8) {
      bits -= 8
      out[pos++] = (buffer >>> bits) & 0xFF
    }
  }
  // pos should equal outLen; guard anyway.
  if (pos !== outLen) {
    var trimmed = new Uint8Array(pos)
    for (var k = 0; k < pos; k++) trimmed[k] = out[k]
    return trimmed
  }
  return out
}
