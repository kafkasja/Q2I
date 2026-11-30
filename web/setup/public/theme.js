// Theme preference: follows system light/dark by default, with a manual toggle persisted in localStorage.
(function () {
  'use strict';

  var KEY = 'kaf-theme';
  var root = document.documentElement;
  var mq = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;

  function saved() {
    try {
      var v = localStorage.getItem(KEY);
      return v === 'light' || v === 'dark' ? v : null;
    } catch (e) {
      return null;
    }
  }

  function effective() {
    return saved() || (mq && mq.matches ? 'dark' : 'light');
  }

  function syncMeta(mode) {
    var metas = document.querySelectorAll('meta[name="theme-color"]');
    var color = mode === 'dark' ? '#0b0c0e' : '#f8f8f6';
    for (var i = 0; i < metas.length; i++) {
      metas[i].setAttribute('content', color);
    }
  }

  function apply(pref) {
    if (pref === 'light' || pref === 'dark') {
      root.setAttribute('data-theme', pref);
    } else {
      root.removeAttribute('data-theme');
    }
    var mode = pref || (mq && mq.matches ? 'dark' : 'light');
    syncMeta(mode);
    updateButtons(mode);
  }

  function updateButtons(mode) {
    var btns = document.querySelectorAll('[data-theme-toggle]');
    var next = mode === 'dark' ? 'light' : 'dark';
    for (var i = 0; i < btns.length; i++) {
      var b = btns[i];
      b.setAttribute('aria-label', 'Switch to ' + next + ' mode');
      b.setAttribute('title', 'Switch to ' + next + ' mode');
      b.setAttribute('data-mode', mode);
      var lbl = b.querySelector('[data-theme-label]');
      if (lbl) lbl.textContent = mode === 'dark' ? 'Dark' : 'Light';
    }
  }

  var initial = saved();
  if (initial) root.setAttribute('data-theme', initial);

  function bind() {
    var mode = effective();
    syncMeta(mode);
    updateButtons(mode);

    var btns = document.querySelectorAll('[data-theme-toggle]');
    for (var i = 0; i < btns.length; i++) {
      btns[i].addEventListener('click', function () {
        var next = effective() === 'dark' ? 'light' : 'dark';
        try { localStorage.setItem(KEY, next); } catch (e) { /* private mode */ }
        apply(next);
      });
    }

    if (mq && mq.addEventListener) {
      mq.addEventListener('change', function () {
        if (!saved()) apply(null);
      });
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', bind);
  } else {
    bind();
  }
})();
