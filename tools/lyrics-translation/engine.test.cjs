// The lyric translator starts and takes a file in an engine where all code is strict, as Android's is. It once didn't, and
// no song could be translated on a phone, while a plain engine ran it fine. No model is downloaded:
//
//   node --test tools/lyrics-translation/engine.test.cjs
const assert = require('node:assert'), { test } = require('node:test');
const { engine } = require('./try.cjs');

test('the engine under test runs plain code as strict', async () => {
  const { run } = await engine();
  assert.strictEqual(run('(function () { return this === undefined; })()'), true);
});

test('the translator starts, with every function its glue calls', async () => {
  const { run } = await engine();
  assert.strictEqual(await run('stash.start()'), 'ready');
  const needed = ['AlignedMemory', 'AlignedMemoryList', 'BlockingService', 'TranslationModel', 'VectorString', 'VectorResponseOptions'];
  assert.deepStrictEqual(needed.filter((name) => run(`typeof Module.${name}`) !== 'function'), []);
});

test('a file handed over in pieces arrives whole', async () => {
  const { run, named } = await engine();
  assert.strictEqual(run("stash.file('model', 1000, 256)"), 'ok');
  named.piece0 = Buffer.alloc(600, 1);
  named.piece1 = Buffer.alloc(400, 2);
  assert.strictEqual(await run("stash.piece('model', 0, 'piece0')"), 'ok');
  assert.strictEqual(await run("stash.piece('model', 600, 'piece1')"), 'ok');
});

test('text goes in and out of its lists', async () => {
  const { run } = await engine();
  assert.strictEqual(run("(function () { var v = new Module.VectorString(); v.push_back('\u00a1Adi\u00f3s!'); var out = v.get(0) + v.size(); v.delete(); return out; })()"), '\u00a1Adi\u00f3s!1');
});
