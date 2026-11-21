(function () {
  var results = [];
  var finished = false;
  var backend = (window.TD && TD.services && TD.services.analysis)
    ? TD.services.analysis.backend : "unavailable";
  function finish(obj) {
    if (finished) return;
    finished = true;
    window.__tdSmokeBridge.done(JSON.stringify(obj));
  }
  TD.events.on('analysis:item-done', function (e) {
    results.push(e.result);
  });
  TD.events.on('analysis:batch-done', function (e) {
    finish({ ok: true, count: e.count, batchId: e.batchId,
             results: results, backend: backend });
  });
  TD.services.analysis.analyzeCsvFile(__PATH__, {
    minItemDurationMs: 0, concurrency: 4
  }).then(function (info) {
    window.__smokeBatch = info;
  }).catch(function (err) {
    finish({ ok: false, error: String(err), results: results, backend: backend });
  });
  setTimeout(function () {
    finish({ ok: false, error: 'timeout', results: results, backend: backend });
  }, 25000);
})();
