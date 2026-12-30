// Runs the lyric translator the way the app does, in a bare engine (node's vm: ECMAScript and WebAssembly only) where all
// code is strict, as in Android's, with the app's own files. For trying a new model list or a new Bergamot build without a phone:
//
//   node tools/lyrics-translation/try.cjs es-en "Te espero junto al mar" "No quiero volver a casa"
//   node tools/lyrics-translation/try.cjs --all        every pair in models.txt, one line each
//   node tools/lyrics-translation/try.cjs --lines      lines.txt in every language, as JSON, for languages.py
//
// It downloads the models (15 to 50 MB each) into the system's temporary folder.
const crypto = require('crypto'), fs = require('fs'), os = require('os'), path = require('path'), vm = require('vm'), zlib = require('zlib');
const ASSETS = path.join(__dirname, '../../data/lyrics/src/main/assets/translate');
const CACHE = path.join(os.tmpdir(), 'stash-translate');

function models() {
  const [head, ...rows] = fs.readFileSync(path.join(ASSETS, 'models.txt'), 'utf8').split('\n').filter((l) => l && !l.startsWith('#'));
  const pairs = {};
  for (const row of rows) {
    const [pair, file, gz, raw, sha256, where] = row.split('\t');
    (pairs[pair] ||= []).push({ file, gz: +gz, raw: +raw, sha256, url: head + where });
  }
  return pairs;
}

async function fetched(pair, f) {
  const at = path.join(CACHE, pair, f.file);
  if (!fs.existsSync(at)) {
    const packed = Buffer.from(await (await fetch(f.url)).arrayBuffer());
    if (packed.length !== f.gz) throw new Error(`${f.url}: ${packed.length} bytes, not ${f.gz}`);
    fs.mkdirSync(path.dirname(at), { recursive: true });
    fs.writeFileSync(at, zlib.gunzipSync(packed));
  }
  const bytes = fs.readFileSync(at);
  if (crypto.createHash('sha256').update(bytes).digest('hex') !== f.sha256) throw new Error(`${pair} ${f.file}: another hash than models.txt has`);
  return bytes;
}

/** The engine as the app starts it, with no model yet: `run` evaluates code in it, `named` is what it can ask the app for. */
async function engine() {
  const named = {};
  const context = vm.createContext({
    android: { consumeNamedDataAsArrayBuffer: async (name) => { const b = named[name]; delete named[name]; return b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength); } },
  });
  const run = (code) => vm.runInContext(`'use strict';${code}`, context);
  named.wasm = fs.readFileSync(path.join(ASSETS, 'bergamot-translator-worker.wasm'));
  run(fs.readFileSync(path.join(ASSETS, 'engine.js'), 'utf8'));
  run(fs.readFileSync(path.join(ASSETS, 'bergamot-translator-worker.js'), 'utf8'));
  await run('stash.start()');
  return { run, named };
}

async function open(pair) {
  const { run, named } = await engine();
  let n = 0;
  for (const f of models()[pair]) {
    const bytes = await fetched(pair, f);
    run(`stash.file('${f.file}', ${bytes.length}, ${f.file === 'model' ? 256 : 64})`);
    for (let at = 0; at < bytes.length; at += 4 << 20) {
      const name = `piece${n++}`;
      named[name] = bytes.subarray(at, at + (4 << 20));
      await run(`stash.piece('${f.file}', ${at}, '${name}')`);
    }
  }
  run('stash.open()');
  return (lines) => JSON.parse(run(`stash.translate(${JSON.stringify(lines)})`));
}

async function main() {
  const [first, ...lines] = process.argv.slice(2);
  const all = first === '--all';
  if (first === '--lines') {
    const text = fs.readFileSync(path.join(__dirname, 'lines.txt'), 'utf8').trim().split('\n');
    const out = {};
    for (const pair of Object.keys(models()).filter((p) => p.startsWith('en-'))) out[pair.slice(3)] = (await open(pair))(text);
    return console.log(JSON.stringify(out));
  }
  if (!all && !lines.length) return console.log('usage: try.cjs <pair, as es-en> <line>...  |  try.cjs --all  |  try.cjs --lines');
  for (const pair of all ? Object.keys(models()) : [first]) {
    let t = Date.now();
    const translate = await open(pair);
    const opened = Date.now() - t;
    t = Date.now();
    const out = translate(all ? ['Hello, my love'] : lines);
    console.log(`${pair}: opened in ${opened} ms, ${out.length} lines in ${Date.now() - t} ms, ${Math.round(process.memoryUsage().rss / 1e6)} MB\n  ${out.join('\n  ')}`);
  }
}
if (require.main === module) main().catch((e) => { console.error(e); process.exit(1); });
module.exports = { engine };
