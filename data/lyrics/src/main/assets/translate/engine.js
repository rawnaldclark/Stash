// Runs Mozilla's Bergamot translator (bergamot-translator-worker.js and .wasm beside this file, npm
// @browsermt/bergamot-translator 0.4.9, MPL-2.0; one line of the .js is changed, in exportAsmFunctions, and says so) in a
// bare JavaScript engine: androidx.javascriptengine has ECMAScript and WebAssembly, and no window, worker, network, timers
// or files. It runs every script as strict code, 'use strict' or not. The app hands over every byte
// (android.consumeNamedDataAsArrayBuffer) and reads every answer; nothing in here can reach anything else.
//
// The app evaluates this file, then bergamot-translator-worker.js, then calls, in order: stash.start(), stash.file() and
// stash.piece() for each file of a model, stash.open(), and stash.translate() as often as it likes. One model per engine:
// WebAssembly's memory never shrinks, so another language gets a new engine.

// What the loader looks for and a bare engine lacks. It takes its "web" branch, and calls nothing of it but the clock.
var window = globalThis;
if (typeof performance === 'undefined') globalThis.performance = { now: function () { return Date.now(); } };
if (typeof console === 'undefined') globalThis.console = { log: function () {}, warn: function () {}, error: function () {} };

var stash = (function () {
  // The matrix routines Firefox has built in; here the module's own, under the names it asks for.
  var GEMM = {
    int8_prepare_a: 'int8PrepareAFallback',
    int8_prepare_b: 'int8PrepareBFallback',
    int8_prepare_b_from_transposed: 'int8PrepareBFromTransposedFallback',
    int8_prepare_b_from_quantized_transposed: 'int8PrepareBFromQuantizedTransposedFallback',
    int8_prepare_bias: 'int8PrepareBiasFallback',
    int8_multiply_and_add_bias: 'int8MultiplyAndAddBiasFallback',
    int8_select_columns_of_b: 'int8SelectColumnsOfBFallback',
  };
  // As Firefox runs these models: greedy search, shifted 8-bit arithmetic.
  var CONFIG = [
    'beam-size: 1', 'normalize: 1.0', 'word-penalty: 0', 'cpu-threads: 0', 'gemm-precision: int8shiftAlphaAll',
    'skip-cost: true', 'alignment: soft', 'quiet: true', 'quiet-translation: true', 'max-length-break: 128',
    'mini-batch-words: 512', 'workspace: 64', 'max-length-factor: 2.0', '',
  ].join('\n');

  var started, failed;
  var ready = new Promise(function (resolve, reject) { started = resolve; failed = reject; });
  var files = {};
  var service, model;

  globalThis.Module = {
    print: function () {},
    printErr: function () {},
    onRuntimeInitialized: function () { started(); },
    onAbort: function (why) { failed(new Error('the translator stopped: ' + why)); },
    instantiateWasm: function (imports, accept) {
      var gemm = {};
      Object.keys(GEMM).forEach(function (name) {
        gemm[name] = function () { return Module.asm[GEMM[name]].apply(null, arguments); };
      });
      android.consumeNamedDataAsArrayBuffer('wasm')
        .then(function (bytes) { return WebAssembly.instantiate(bytes, Object.assign({}, imports, { wasm_gemm: gemm })); })
        .then(function (made) { accept(made.instance); })
        .catch(failed);
      return {};
    },
  };

  return {
    start: async function () {
      await ready;
      return 'ready';
    },

    // Room for one of a model's files; `align` is what the engine asks for (256 for the model, 64 for the rest).
    file: function (name, size, align) {
      files[name] = new Module.AlignedMemory(size, align);
      return 'ok';
    },

    // A file comes in pieces, so the app never holds a whole one in its own memory.
    piece: async function (name, at, data) {
      var bytes = new Int8Array(await android.consumeNamedDataAsArrayBuffer(data));
      files[name].getByteArrayView().set(bytes, at);
      return 'ok';
    },

    // Two vocabularies where a language is written differently from the other, one where they share it.
    open: function () {
      var vocabs = new Module.AlignedMemoryList();
      if (files.vocab) vocabs.push_back(files.vocab);
      else { vocabs.push_back(files.srcVocab); vocabs.push_back(files.trgVocab); }
      service = new Module.BlockingService({ cacheSize: 0 });
      model = new Module.TranslationModel(CONFIG, files.model, files.lexicalShortlist, vocabs, null);
      files = {};
      return 'open';
    },

    // A JSON list of lines in, a JSON list of as many out.
    translate: function (lines) {
      var input = new Module.VectorString();
      var options = new Module.VectorResponseOptions();
      lines.forEach(function (line) {
        input.push_back(line);
        options.push_back({ alignment: false, html: false, qualityScores: false });
      });
      var answers = service.translate(model, input, options);
      var out = lines.map(function (_, i) { return answers.get(i).getTranslatedText(); });
      answers.delete();
      options.delete();
      input.delete();
      return JSON.stringify(out);
    },
  };
})();
