(function () {
  function lum(color) {
    var m = /rgba?\(([^)]+)\)/.exec(color || '');
    if (!m) return null;
    var p = m[1].split(',').map(function (s) { return parseFloat(s); });
    var r = p[0] / 255, g = p[1] / 255, b = p[2] / 255;
    var f = function (c) { return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4); };
    return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b);
  }
  var root = document.documentElement;
  var body = document.body;
  var card = document.querySelector('.card') || document.querySelector('#hero') || body;
  var out = {
    phase: __PHASE__,
    attr: root.getAttribute('data-theme'),
    storedTheme: null,
    bodyBg: getComputedStyle(body).backgroundColor,
    bodyLuminance: lum(getComputedStyle(body).backgroundColor),
    cardBg: card ? getComputedStyle(card).backgroundColor : null,
    colorScheme: getComputedStyle(root).colorScheme,
    matchMediaDark: !!(window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches),
    errors: (window.__tdDiag && window.__tdDiag.errors) ? window.__tdDiag.errors.slice(0, 10) : []
  };
  try {
    var raw = localStorage.getItem('dac_settings');
    if (raw) { out.storedTheme = (JSON.parse(raw) || {}).theme || null; }
  } catch (e) {}
  window.__tdSmokeBridge.themeChecked(JSON.stringify(out));
})();
