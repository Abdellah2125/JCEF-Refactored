(function () {
  var checks = {};
  function css(prop, value) {
    try { return !!(window.CSS && CSS.supports(prop, value)); } catch (e) { return false; }
  }
  checks['css-color-mix'] = css('color', 'color-mix(in srgb, red 50%, blue)');
  checks['css-has'] = css('selector(:has(*))', '');
  checks['css-container'] = css('container-type', 'inline-size');
  checks['css-subgrid'] = css('grid-template-columns', 'subgrid');
  checks['css-content-visibility'] = css('content-visibility', 'auto');
  checks['css-aspect-ratio'] = css('aspect-ratio', '16 / 9');
  checks['css-backdrop-filter'] = css('backdrop-filter', 'blur(2px)');
  checks['css-dvh'] = css('height', '100dvh');
  checks['css-svh'] = css('height', '100svh');
  function evalCheck(source) {
    try { return eval(source) === true; } catch (e) { return false; }
  }
  checks['js-optional-chaining'] = evalCheck('(function(){return ({a:{b:1}}).a?.b===1})()');
  checks['js-nullish'] = evalCheck('(function(){var x=null;return (x ?? 2)===2})()');
  checks['js-class-fields'] = evalCheck('(function(){class A{x=1}return new A().x===1})()');
  checks['js-structured-clone'] = typeof structuredClone === 'function';
  checks['js-intersection-observer'] = typeof IntersectionObserver === 'function';
  checks['js-resize-observer'] = typeof ResizeObserver === 'function';
  checks['js-pointer-events'] = typeof PointerEvent === 'function';
  checks['js-random-uuid'] = !!(window.crypto && typeof crypto.randomUUID === 'function');
  var storage = false;
  try {
    localStorage.setItem('__td_probe', '1');
    storage = localStorage.getItem('__td_probe') === '1';
    localStorage.removeItem('__td_probe');
  } catch (e) { storage = false; }
  var frames = [];
  var previous = 0;
  var count = 0;
  function tick(t) {
    if (previous) frames.push(t - previous);
    previous = t;
    count++;
    if (count < 60) { requestAnimationFrame(tick); return; }
    var total = 0, max = 0;
    for (var i = 0; i < frames.length; i++) {
      total += frames[i];
      if (frames[i] > max) max = frames[i];
    }
    var avg = frames.length ? total / frames.length : 0;
    window.__tdCompatBridge.done(JSON.stringify({
      checks: checks,
      localStorage: storage,
      frameTiming: { frames: frames.length, avgMs: avg, maxMs: max }
    }));
  }
  requestAnimationFrame(tick);
})();
