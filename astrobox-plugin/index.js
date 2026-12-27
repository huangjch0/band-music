'use strict';
/**
 * BandMusic AstroBox plugin entry — SKELETON, not packaged/verified.
 *
 * The protocol + chunked sender live in protocol.js (complete, and shared
 * semantics with the Android app). What is missing is the AstroBox V5 host
 * wiring, marked TODO(host) below: the exact host API surface must be taken
 * from the current AstroBox V5 plugin documentation rather than guessed.
 * Known anchors from that documentation:
 *   - permission: register_interconnect_recv (declared in manifest.json)
 *   - inbound band messages arrive as an "interconnect-message" event
 * The target band app package is com.firefly.bandmusic (interconnect requires
 * the same package on both ends).
 */

// TODO(host): confirm how a V5 plugin loads sibling modules (require/import/
// bundling) and adjust this line accordingly.
const { BandMusicSender } = require('./protocol.js');

const BAND_PACKAGE = 'com.firefly.bandmusic';

/**
 * Build the transport adapter expected by BandMusicSender.
 * TODO(host): replace the two stubs with the real AstroBox V5 calls:
 *   1. send: the host interconnect-send API, addressed to BAND_PACKAGE,
 *      payload = the JSON string.
 *   2. receive: subscribe to the "interconnect-message" event (requires the
 *      register_interconnect_recv permission) and forward each payload that
 *      belongs to BAND_PACKAGE to transport.onMessage(jsonString).
 */
function createHostTransport(host) {
  const transport = {
    onMessage: null,
    send(json) {
      // TODO(host): e.g. host.<interconnectSend>(BAND_PACKAGE, json)
      throw new Error('AstroBox 宿主 interconnect 发送 API 尚未接入（见 index.js TODO）');
    },
  };
  // TODO(host): e.g. host.on('interconnect-message', (evt) => {
  //   if (evt.package === BAND_PACKAGE && transport.onMessage) {
  //     transport.onMessage(typeof evt.data === 'string' ? evt.data : JSON.stringify(evt.data));
  //   }
  // });
  return transport;
}

/**
 * TODO(host): plugin lifecycle + UI wiring per AstroBox V5 docs:
 *   - register the entry point the host expects (export shape TBD)
 *   - file picker for MP3/AAC/M4A -> {title,artist,album,ext,durationMs,bytes}
 *     (metadata parsing: reuse a JS tag reader or fall back to filename)
 *   - queue UI, progress, band song list / usedBytes, delete, retry-failed
 * The sender below is ready to drive once transport + file picking exist.
 */
function createPlugin(host, hooks) {
  const transport = createHostTransport(host);
  const sender = new BandMusicSender(transport, hooks || {});
  return { sender, transport, bandPackage: BAND_PACKAGE };
}

if (typeof module !== 'undefined' && module.exports) {
  module.exports = { createPlugin, createHostTransport, BAND_PACKAGE };
}
