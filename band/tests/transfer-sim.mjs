// Protocol simulation: real transfer.js/library.js/codec.js with mocked
// @system.file / @system.interconnect / @system.audio.
// Run: node band/tests/transfer-sim.mjs
import fs from 'fs'; import os from 'os'; import path from 'path'
import { fileURLToPath } from 'url'
const srcDir = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'src', 'utils')
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'bm-sim-'))
const read = f => fs.readFileSync(path.join(srcDir, f), 'utf8')
fs.writeFileSync(path.join(tmp, 'codec.js'), read('codec.js'))
fs.writeFileSync(path.join(tmp, 'library.js'),
  read('library.js').replace("from '@system.file'", "from './mock-file.js'")
    .replace('var FILE_CB_TIMEOUT_MS = 4000', 'var FILE_CB_TIMEOUT_MS = 300'))
fs.writeFileSync(path.join(tmp, 'player.js'),
  read('player.js').replace("from '@system.audio'", "from './mock-audio.js'"))
fs.writeFileSync(path.join(tmp, 'transfer.js'),
  read('transfer.js').replace("from '@system.interconnect'", "from './mock-ic.js'")
    .replace('}, 7000)', '}, 900)'))
fs.writeFileSync(path.join(tmp, 'mock-audio.js'), 'export default {}\n')
fs.writeFileSync(path.join(tmp, 'mock-ic.js'), `
export const sent = []
export const connect = { onmessage:null, onopen:null, onclose:null, onerror:null,
  send(o){ sent.push(o.data); if(o.success) o.success() },
  getReadyState(o){ o.success({status:1}) } }
export default { instance: () => connect }
`)
fs.writeFileSync(path.join(tmp, 'mock-file.js'), `
export const files = new Map(); export const hang = { writeText:false }
const ok=(o,v)=>setTimeout(()=>o.success&&o.success(v),1)
const fail=(o,m,c)=>setTimeout(()=>o.fail&&o.fail(m,c||404),1)
export default {
  mkdir(o){ ok(o) },
  writeText(o){ if(hang.writeText) return; files.set(o.uri, Buffer.from(o.text)); ok(o) },
  readText(o){ const b=files.get(o.uri); b?ok(o,{text:b.toString()}):fail(o,'not found') },
  writeArrayBuffer(o){ const b=Buffer.from(o.buffer);
    files.set(o.uri, o.append&&files.has(o.uri)?Buffer.concat([files.get(o.uri),b]):b); ok(o) },
  readArrayBuffer(o){ const b=files.get(o.uri); if(!b) return fail(o,'nf');
    const s=b.subarray(o.position,o.position+o.length);
    ok(o,{buffer:s.buffer.slice(s.byteOffset,s.byteOffset+s.byteLength)}) },
  get(o){ const b=files.get(o.uri); b?ok(o,{length:b.length,uri:o.uri}):fail(o,'nf') },
  delete(o){ files.delete(o.uri); ok(o) },
  move(o){ const b=files.get(o.srcUri); if(!b) return fail(o,'nf');
    files.set(o.dstUri,b); files.delete(o.srcUri); ok(o,{uri:o.dstUri}) },
}
`)
const ic = await import(path.join(tmp, 'mock-ic.js'))
const mf = await import(path.join(tmp, 'mock-file.js'))
const codec = await import(path.join(tmp, 'codec.js'))
const transfer = await import(path.join(tmp, 'transfer.js'))
transfer.init()
const sleep = ms => new Promise(r => setTimeout(r, ms))
async function waitFor(pred, what, ms=3000){ const t0=Date.now()
  while(Date.now()-t0<ms){ const m=ic.sent.find(pred); if(m) return m; await sleep(10) }
  throw new Error('timeout waiting '+what+'; sent='+JSON.stringify(ic.sent)) }
let failures=0
const check=(name,cond)=>{ console.log((cond?'PASS ':'FAIL ')+name); if(!cond) failures++ }

// Full flow with Chinese title (the reported song)
const data = Buffer.alloc(10000); for(let i=0;i<data.length;i++) data[i]=i%251
const id='abcd1234-10000', chunkSize=6144, chunks=2
ic.connect.onmessage(JSON.stringify({app:'bandmusic',v:1,type:'begin',id,
  title:'End(超燃)',artist:'',album:'',ext:'mp3',size:data.length,chunks,
  chunkSize,crc32:codec.crc32(new Uint8Array(data)),durationMs:1000}))
let ack=await waitFor(m=>m.type==='ack'&&m.id===id,'begin ack')
check('begin ack next=0, sent as Object', ack.next===0 && typeof ack==='object')
for(let seq=0;seq<chunks;seq++){ const part=data.subarray(seq*chunkSize,(seq+1)*chunkSize)
  ic.connect.onmessage(JSON.stringify({app:'bandmusic',v:1,type:'chunk',id,seq,
    data:part.toString('base64'),crc:codec.crc32(new Uint8Array(part))}))
  ack=await waitFor(m=>m.type==='ack'&&m.next===seq+1,'chunk ack '+seq) }
check('chunk acks', true)
ic.connect.onmessage(JSON.stringify({app:'bandmusic',v:1,type:'end',id}))
const done=await waitFor(m=>m.type==='done'&&m.id===id,'done')
check('done ok + file bytes match', done.ok===true &&
  mf.files.get('internal://files/music/'+id+'.mp3').equals(data))

// Invalid begin -> nack with reason (phone now surfaces it)
ic.sent.length=0
ic.connect.onmessage(JSON.stringify({app:'bandmusic',v:1,type:'begin',id:'bad id!',
  ext:'mp3',size:10,chunks:1,chunkSize:6144,crc32:0}))
const nack=await waitFor(m=>m.type==='nack','invalid nack')
check('invalid begin nack seq=0', nack.seq===0 && /invalid/.test(nack.error))

// Hung file callback during begin -> nack, queue not wedged
ic.sent.length=0; mf.hang.writeText=true
ic.connect.onmessage(JSON.stringify({app:'bandmusic',v:1,type:'begin',id:'beef0000-10',
  title:'x',ext:'mp3',size:10,chunks:1,chunkSize:6144,crc32:123}))
const hnack=await waitFor(m=>m.type==='nack'&&m.id==='beef0000-10','hang nack',4000)
check('hung writeText -> nack with reason', /timeout/.test(hnack.error))
mf.hang.writeText=false; ic.sent.length=0
ic.connect.onmessage(JSON.stringify({app:'bandmusic',v:1,type:'query',reqId:'q1'}))
const st=await waitFor(m=>m.type==='state'&&m.reqId==='q1','query after hang')
check('queue alive after hang', Array.isArray(st.songs))
console.log(failures? failures+' FAILURES':'ALL PASS'); process.exit(failures?1:0)
