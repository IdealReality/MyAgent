// 面板脚本：MyAgentHost 桥只有 theme() / toast(msg) / close() / plugin()，没有 call()——
// 面板页故意不给动作通道（见 PluginPanelPage.PanelBridge），改档走 br_* 工具。
(function () {
  function bridge() {
    return typeof MyAgentHost === 'undefined' ? null : MyAgentHost;
  }

  function compact(value) {
    var text = String(value).trim();
    var m = /^rgba?\(\s*([\d.]+)[,\s]+([\d.]+)[,\s]+([\d.]+)(?:[,/\s]+([\d.]+))?\s*\)$/.exec(text);
    if (!m) return text || '—';
    return '#' + [m[1], m[2], m[3]].map(function (part) {
      var n = Math.max(0, Math.min(255, Math.round(Number(part))));
      return ('0' + n.toString(16)).slice(-2);
    }).join('');
  }

  function setMeta() {
    var host = bridge();
    var out = document.getElementById('meta');
    if (!out) return;
    out.textContent = host ? ('plugin: ' + host.plugin()) : 'plugin: —（无桥，页面被外部打开）';
  }

  function probe() {
    var host = bridge();
    var out = document.getElementById('out');
    if (!out) return;
    if (!host) {
      out.textContent = '桥不可用：这份页面是被插件外部打开的。';
      return;
    }
    try {
      var theme = JSON.parse(host.theme());
      out.textContent = [
        'dark         ' + theme.dark,
        'foreground   ' + compact(theme.foreground),
        'muted        ' + compact(theme.muted),
        'surface      ' + compact(theme.surface),
        'border       ' + compact(theme.border),
        'primary      ' + compact(theme.primary),
        'background   ' + compact(theme.background),
      ].join('\n');
    } catch (err) {
      out.textContent = '读主题失败：' + err;
    }
  }

  function on(id, handler) {
    var el = document.getElementById(id);
    if (el) el.addEventListener('click', handler);
  }

  function init() {
    setMeta();
    on('probe', probe);
    on('close', function () {
      var host = bridge();
      if (host) host.close();
    });
  }

  document.addEventListener('DOMContentLoaded', init);
  if (document.readyState !== 'loading') init();
})();
