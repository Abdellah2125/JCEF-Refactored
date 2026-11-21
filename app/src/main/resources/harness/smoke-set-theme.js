(function () {
  try {
    if (!window.DAC || !DAC.settings) {
      window.__tdSmokeBridge.themeError('DAC.settings unavailable');
      return;
    }
    DAC.settings.set('theme', __THEME__);
  } catch (e) {
    window.__tdSmokeBridge.themeError(String(e && e.message || e));
  }
})();
