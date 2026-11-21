(function () {
  var out = {};
  var reported = false;
  /* ---- navigation guard ----
     A measurement is only valid for the document it started on. Every
     phase boundary records location.href; the run fails if it ever
     differs from the first value, so a silent jump to another page
     can never be reported as a perf result. */
  var hrefAtStart = String(location.href);
  var phaseLog = [];
  function phaseMark(name) {
    phaseLog.push({ phase: name, href: String(location.href),
                    t: Math.round(performance.now()) });
    try {
      var pb = window.__tdPerfBridge;
      if (pb && pb.phase) pb.phase(name);
    } catch (eP) {}
  }
  phaseMark('start');
  /* Diagnostic only: if a navigation happens anyway, the report (or
     the Java-side failure) shows which input triggered it. */
  var inputLog = [];
  ['pointerdown', 'keydown', 'click', 'focusin'].forEach(function (type) {
    document.addEventListener(type, function (ev) {
      if (inputLog.length >= 40) return;
      var t = ev.target;
      inputLog.push({
        type: type,
        t: Math.round(performance.now()),
        tag: t && t.tagName ? String(t.tagName).toLowerCase() : String(t),
        id: (t && t.id) ? String(t.id) : '',
        cls: (t && t.className && typeof t.className === 'string')
          ? t.className.slice(0, 40) : '',
        key: ev.key ? String(ev.key) : '',
        href: (t && t.getAttribute) ? String(t.getAttribute('href') || '') : ''
      });
    }, true);
  });
  /* If the document is replaced mid-run, leave the phase and the last
     input events in localStorage: the Java guard reads them after the
     new page settles and logs them with the failure. */
  function writeNavEvidence() {
    try {
      localStorage.setItem('__tdPerfLastNav', JSON.stringify({
        from: hrefAtStart,
        to: String(location.href),
        phase: phaseLog.length ? phaseLog[phaseLog.length - 1].phase : 'none',
        phases: phaseLog,
        inputs: inputLog
      }));
    } catch (eV) {}
  }
  window.addEventListener('pagehide', writeNavEvidence);
  window.addEventListener('unload', writeNavEvidence);

  function stats(frames) {
    if (!frames.length) return null;
    var sorted = frames.slice().sort(function (a, b) { return a - b; });
    var total = 0, longFrames = 0, max = 0;
    for (var i = 0; i < frames.length; i++) {
      total += frames[i];
      if (frames[i] > 32) longFrames++;
      if (frames[i] > max) max = frames[i];
    }
    return { frames: frames.length,
             avgMs: Math.round(total / frames.length * 100) / 100,
             p95Ms: sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * 0.95))],
             maxMs: Math.round(max * 100) / 100,
             longFramesOver32ms: longFrames };
  }
  function sampleFor(ms, cb) {
    var frames = [], prev = 0, start = 0;
    function tick(t) {
      if (!start) start = t;
      if (prev) frames.push(t - prev);
      prev = t;
      if (t - start < ms) { requestAnimationFrame(tick); return; }
      cb(frames);
    }
    requestAnimationFrame(tick);
  }
  var originalTheme = 'system';
  try {
    originalTheme = (DAC.settings && DAC.settings.get)
      ? (DAC.settings.get('theme') || 'system') : 'system';
  } catch (e0) {}
  /* --perf-reduced: measure the front-end's own reduced-motion path
     (A/B comparison; restored before reporting). */
  var forceReduced = %1$s;
  var originalReduced = false;
  try { originalReduced = !!DAC.settings.get('reduceAnimations'); } catch (e6) {}
  if (forceReduced) {
    try { DAC.settings.set('reduceAnimations', true); } catch (e7) {}
  }
  function report() {
    if (reported) return;
    reported = true;
    phaseMark('report');
    /* Never leave the user's appearance changed by a measurement. */
    try { DAC.settings.set('theme', originalTheme); } catch (e1) {}
    if (forceReduced) {
      try { DAC.settings.set('reduceAnimations', originalReduced); } catch (e8) {}
    }
    out.forcedReduced = forceReduced;
    out.motionAttribute = document.documentElement.getAttribute('data-motion');
    out.visibility = document.visibilityState;
    var mismatched = [];
    for (var pi = 0; pi < phaseLog.length; pi++) {
      if (phaseLog[pi].href !== hrefAtStart) mismatched.push(phaseLog[pi]);
    }
    out.navChanged = mismatched.length > 0;
    out.pageIsIndex = String(location.pathname).slice(-11) === '/index.html';
    out.navigation = {
      initial: hrefAtStart,
      final: String(location.href),
      changed: out.navChanged,
      mismatched: mismatched,
      phases: phaseLog
    };
    out.inputs = inputLog;
    window.__tdPerfBridge.report(JSON.stringify(out));
  }
  setTimeout(function () { out.timeout = true; report(); }, 90000);

  /* Phase 1: idle baseline, after a warm-up so page boot work is
     not counted as steady-state idle. */
  setTimeout(function () {
    phaseMark('idle-start');
    sampleFor(2500, function (frames) {
      phaseMark('idle-end');
      out.idle = stats(frames);
      /* Phase 2: theme switch (the front-end's own animated switch). */
      phaseMark('theme-start');
      var tframes = [], tprev = 0, tcount = 0;
      function themeTick(t) {
        var dt = tprev ? Math.round((t - tprev) * 10) / 10 : 0;
        if (tprev) tframes.push(t - tprev);
        tprev = t;
        if (++tcount < 120) { requestAnimationFrame(themeTick); return; }
        phaseMark('theme-end');
        out.themeSwitch = stats(tframes);
        try { DAC.settings.set('theme', originalTheme); } catch (e2) {}
        setTimeout(startBatch, 500);
      }
      try {
        var current = document.documentElement.getAttribute('data-theme');
        var target = current === 'dark' ? 'light' : 'dark';
        DAC.settings.set('theme', target);
        if (window.TDTheme) {
          document.documentElement.setAttribute('data-theme', current);
          window.TDTheme.apply(target, { clientX: Math.round(window.innerWidth / 2), clientY: 60 });
        }
      } catch (e) { out.themeSwitchError = String(e); }
      requestAnimationFrame(themeTick);
    });
  }, 1500);

  /* Phase 3: 500-row batch through the page's own file-selection
     path, so the real batch UI (progress, tally, row list) is
     active exactly as it is for a user. The page's fastest preset
     (15 ms/item) is kept: the number reflects what a user sees. */
  function startBatch() {
    phaseMark('batch-start');
    out.startDiagnostics = {
      href: String(location.href),
      title: document.title,
      readyState: document.readyState,
      hasDropZone: !!document.getElementById('csv-drop'),
      hasBatchList: !!document.getElementById('batch-list'),
      pagedMode: /[?&]paged=1\b/.test(String(location.search)),
      javaBridge: typeof window.__tdJavaBridge,
      shim: typeof window.__tdShim,
      diagErrors: (window.__tdDiag && window.__tdDiag.errors) ? window.__tdDiag.errors.slice() : null,
      virtDisabled: /[?&]novirt=1\b/.test(String(location.search)),
      scripts: document.scripts.length,
      bodyChildren: document.body ? document.body.children.length : -1
    };
    var frames = [], prev = 0, running = true;
    function batchTick(t) {
      if (prev) frames.push(t - prev);
      prev = t;
      if (running) requestAnimationFrame(batchTick);
    }
    requestAnimationFrame(batchTick);
    var progressEvents = 0, itemEvents = 0;
    var beginAt = performance.now();
    TD.events.on('analysis:progress', function () { progressEvents++; });
    TD.events.on('analysis:item-done', function () { itemEvents++; });
    TD.events.on('analysis:batch-done', function () {
      phaseMark('batch-done');
      /* Split the sample: streaming frames vs the chunked row
         render that happens after batch-done. */
      var runFrames = frames.slice();
      out.batch500Run = stats(runFrames);
      out.batch500Run.durationMs = Math.round(performance.now() - beginAt);
      out.batch500Run.progressEvents = progressEvents;
      out.batch500Run.itemEvents = itemEvents;
      var runFrameCount = frames.length;
      var begin = performance.now();
      function waitRows() {
        var list = document.getElementById('batch-list');
        var logical = list ? parseInt(list.getAttribute('data-row-count') || '0', 10) : 0;
        var domRows = document.querySelectorAll('#batch-list .batch-row').length;
        if (logical < 500 && performance.now() - begin < 15000) {
          setTimeout(waitRows, 50);
          return;
        }
        running = false;
        phaseMark('render-done');
        var batchStats = stats(frames);
        batchStats.durationMs = Math.round(performance.now() - beginAt);
        batchStats.renderWaitMs = Math.round(performance.now() - begin);
        batchStats.progressEvents = progressEvents;
        batchStats.itemEvents = itemEvents;
        batchStats.renderedRows = logical || domRows;
        batchStats.domRows = domRows;
        out.batch500 = batchStats;
        out.batch500Render = stats(frames);
        out.batch500Render.rows = logical || domRows;
        out.batch500Render.domRows = domRows;
        out.batch500Render.durationMs = batchStats.renderWaitMs;
        out.batch500Render.domHtml = list ? String(list.innerHTML || '').slice(0, 220) : null;
        out.diagErrors = (window.__tdDiag && window.__tdDiag.errors) ? window.__tdDiag.errors.slice() : null;
        setTimeout(scrollPhase, 300);
      }
      waitRows();
    });
    try {
      /* DataTransfer cannot be constructed in this WebKit, so hand
         the page's drop handler a plain Event carrying a stand-in
         dataTransfer object: the handler only reads .files[0]. */
      var csv = %2$s;
      var file = new File([csv], 'stress_500.csv',
        { type: 'text/csv', lastModified: Date.now() });
      var zone = document.getElementById('csv-drop');
      var dropEvent = new Event('drop', { bubbles: true, cancelable: true });
      dropEvent.dataTransfer = { files: [file] };
      zone.dispatchEvent(dropEvent);
      out.fileInjectedVia = 'drop(csv-drop)';
    } catch (e5) {
      running = false;
      out.fileInjectError = String(e5);
      report();
    }
  }

  /* Phase 4: scroll the 500-row verdict list, down then up. */
  function scrollPhase() {
    phaseMark('scroll-start');
    var list = document.getElementById('batch-list');
    if (!list) { out.scroll500Error = 'batch list not found'; report(); return; }
    var total = list.scrollHeight - list.clientHeight;
    if (total <= 0) {
      out.scroll500Error = 'list not scrollable (dom rows=' +
        document.querySelectorAll('#batch-list .batch-row').length + ')';
      report();
      return;
    }
    var chunk = Math.max(300, Math.round(total / 40));
    var positions = [];
    for (var p = 0; p <= total; p += chunk) positions.push(p);
    for (var q = positions.length - 2; q > 0; q--) positions.push(positions[q]);
    var frames = [], prev = 0, step = 0;
    function scrollTick(t) {
      if (prev) frames.push(t - prev);
      prev = t;
      if (step < positions.length) {
        list.scrollTop = positions[step++];
        requestAnimationFrame(scrollTick);
      } else {
        phaseMark('scroll-end');
        var scrollStats = stats(frames) || {};
        scrollStats.scrollRangePx = total;
        scrollStats.rows = parseInt(list.getAttribute('data-row-count') || '0', 10);
        scrollStats.domRows = document.querySelectorAll('#batch-list .batch-row').length;
        out.scroll500 = scrollStats;
        /* [perf] look-preservation: rows that enter a virtualized
           window must keep the full row markup shape, risk mapping
           and ARIA position (rows 0/1 top, 250 mid, 499 bottom). */
        function lookCheck(idx) {
          var row = list.querySelector('.batch-row[data-index="' + idx + '"]');
          var ok = !!row && row.classList.contains('batch-row')
            && !!row.getAttribute('data-risk')
            && row.getAttribute('aria-posinset') === String(idx + 1)
            && row.getAttribute('aria-setsize') === String(list.getAttribute('data-row-count') || '0');
          out.batch500Look = out.batch500Look || {};
          out.batch500Look[idx] = ok;
        }
        function lookRun() {
          function stride() {
            var first = list.querySelector('.batch-row');
            var h = first ? first.getBoundingClientRect().height : 28;
            var gap = parseFloat(window.getComputedStyle(list).rowGap) || 8;
            return h + gap;
          }
          function scrollToTop(cb) {
            list.scrollTop = 0;
            requestAnimationFrame(function () {
              requestAnimationFrame(function () { cb(); });
            });
          }
          scrollToTop(function () {
            lookCheck(0);
            lookCheck(1);
            list.scrollTop = stride() * 250;
            requestAnimationFrame(function () {
              requestAnimationFrame(function () {
                lookCheck(250);
                list.scrollTop = stride() * 499;
                requestAnimationFrame(function () {
                  requestAnimationFrame(function () {
                    lookCheck(499);
                    report();
                  });
                });
              });
            });
          });
        }
        lookRun();
      }
    }
    requestAnimationFrame(scrollTick);
  }
})();
