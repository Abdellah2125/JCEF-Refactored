"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const source = fs.readFileSync(
  path.join(__dirname, "../../main/resources/web/js/services/analysisService.js"),
  "utf8"
);

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function createHarness(invoke) {
  const nativeListeners = new Map();
  const pageEvents = new Map();
  const calls = [];
  const events = {
    on(name, callback) {
      const listeners = pageEvents.get(name) || [];
      listeners.push(callback);
      pageEvents.set(name, listeners);
    },
    emit(name, payload) {
      for (const callback of pageEvents.get(name) || []) callback(payload);
    }
  };
  const api = {
    core: {
      invoke(command, args) {
        calls.push({ command, args });
        return invoke(command, args);
      }
    },
    event: {
      listen(name, callback) {
        nativeListeners.set(name, callback);
        return Promise.resolve(() => nativeListeners.delete(name));
      }
    }
  };
  const window = {
    __TAURI__: api,
    TD: { config: { backend: "tauri" }, events }
  };
  const context = vm.createContext({ window, TD: window.TD });
  vm.runInContext(source, context, { filename: "analysisService.js" });
  return {
    analysis: window.TD.services.analysis,
    calls,
    emitNative(name, payload) {
      const callback = nativeListeners.get(name);
      assert.equal(typeof callback, "function", "native listener registered: " + name);
      callback({ payload });
    }
  };
}

async function testCancelBeforeBatchIdArrives() {
  const pending = deferred();
  const harness = createHarness((command) => {
    if (command === "analyze_csv") return pending.promise;
    if (command === "cancel_batch") return Promise.resolve(true);
    return Promise.resolve(null);
  });

  const started = harness.analysis.analyzeCsvFile("slow-parse.csv", {});
  assert.equal(await harness.analysis.cancelBatch(), true,
    "a not-yet-identified batch should accept a deferred cancellation");

  pending.resolve({ batchId: "batch-before-id", total: 3 });
  const info = await started;
  assert.equal(info.batchId, "batch-before-id");
  assert.deepEqual(
    harness.calls.filter((call) => call.command === "cancel_batch").map((call) => call.args.batchId),
    ["batch-before-id"],
    "the adapter must cancel as soon as the backend returns the batch ID"
  );
}

async function testOldCancelledStartCannotOverwriteNewBatch() {
  const oldStart = deferred();
  const newStart = deferred();
  const starts = [oldStart, newStart];
  const harness = createHarness((command) => {
    if (command === "analyze_csv") return starts.shift().promise;
    if (command === "cancel_batch") return Promise.resolve(true);
    return Promise.resolve(null);
  });

  const oldPromise = harness.analysis.analyzeCsvFile("old.csv", {});
  assert.equal(await harness.analysis.cancelBatch(), true);
  const newPromise = harness.analysis.analyzeCsvFile("new.csv", {});

  oldStart.resolve({ batchId: "old-batch", total: 2 });
  await oldPromise;
  newStart.resolve({ batchId: "new-batch", total: 4 });
  await newPromise;

  harness.emitNative("analysis:batch-done", { batchId: "old-batch", count: 0 });
  assert.equal(await harness.analysis.cancelBatch(), true);
  assert.deepEqual(
    harness.calls.filter((call) => call.command === "cancel_batch").map((call) => call.args.batchId),
    ["old-batch", "new-batch"],
    "a late old start/done event must not replace or clear the newer batch ID"
  );
}

async function testFastBatchDoneIsNotResurrectedByStartReply() {
  const pending = deferred();
  const harness = createHarness((command) => {
    if (command === "analyze_csv") return pending.promise;
    if (command === "cancel_batch") return Promise.resolve(true);
    return Promise.resolve(null);
  });

  const started = harness.analysis.analyzeCsvFile("empty.csv", {});
  harness.emitNative("analysis:batch-done", { batchId: "fast-batch", count: 0 });
  pending.resolve({ batchId: "fast-batch", total: 0 });
  await started;

  assert.equal(await harness.analysis.cancelBatch(), false,
    "a terminal event that arrives before the start reply must not resurrect a finished batch");
  assert.equal(
    harness.calls.filter((call) => call.command === "cancel_batch").length,
    0
  );
}

(async function main() {
  await testCancelBeforeBatchIdArrives();
  await testOldCancelledStartCannotOverwriteNewBatch();
  await testFastBatchDoneIsNotResurrectedByStartReply();
  process.stdout.write("PASS: 3 CSV batch adapter cancellation race tests\n");
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
