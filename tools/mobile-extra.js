(function () {
    if (window.__dshAndroidExtra) return;
    window.__dshAndroidExtra = true;

    // Track the visual viewport so the composer stays above the keyboard.
    var viewport = window.visualViewport;
    if (viewport) {
        var apply = function () {
            document.documentElement.style.setProperty('--dsh-vv-height', viewport.height + 'px');
            document.documentElement.style.setProperty(
                '--dsh-keyboard-inset',
                Math.max(0, window.innerHeight - viewport.height) + 'px'
            );
        };
        viewport.addEventListener('resize', apply);
        viewport.addEventListener('scroll', apply);
        apply();
    }

    // Dismiss the one-time preview notice without blocking the first run.
    var attempts = 0;
    var timer = setInterval(function () {
        var buttons = document.querySelectorAll('button');
        for (var i = 0; i < buttons.length; i++) {
            var text = (buttons[i].textContent || '').trim();
            if (text === 'Continue' || text === '继续' || text === '继续使用'
                || text === 'Got it' || text === '我知道了') {
                buttons[i].click();
                clearInterval(timer);
                return;
            }
        }
        if (++attempts > 40) clearInterval(timer);
    }, 500);
})();

/**
 * v2 实时动态开关（注入侧栏底部）。
 * 状态存原生 SharedPreferences；页面只负责展示与翻转。
 * 侧栏由 React 管理，节点被重渲染移除时用 MutationObserver 补回。
 */
(function () {
    if (window.__dshLiveToggle) return;
    window.__dshLiveToggle = true;
    var Native = window.DSHNative;
    if (!Native || typeof Native.setLiveUpdates !== 'function') return;

    var btn = null;
    var ensureQueued = false;

    function enabled() {
        try { return Native.liveUpdatesEnabled() !== false; } catch (e) { return true; }
    }

    function render(on) {
        if (!btn) return;
        btn.setAttribute('aria-pressed', on ? 'true' : 'false');
        var label = btn.querySelector('.dsh-live-label');
        if (label) label.textContent = on ? '实时动态' : '动态已关';
    }

    function mount() {
        if (btn && document.body.contains(btn)) return;
        var footer = document.querySelector('.hHd-Xa_footerActions');
        if (!footer) {
            var settings = document.querySelector('button[aria-label="Settings"]');
            if (settings && settings.parentElement) footer = settings.parentElement;
        }
        if (!footer) return;
        if (!btn) {
            btn = document.createElement('button');
            btn.type = 'button';
            btn.className = 'dsh-live-toggle';
            btn.title = '实时动态通知';
            btn.innerHTML = '<span class="dsh-live-dot"></span><span class="dsh-live-label">实时动态</span>';
            btn.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                var next = btn.getAttribute('aria-pressed') !== 'true';
                try { Native.setLiveUpdates(next); } catch (err) { }
                render(next);
            });
        }
        footer.appendChild(btn);
        render(enabled());
    }

    function schedule() {
        if (ensureQueued) return;
        ensureQueued = true;
        var raf = window.requestAnimationFrame || function (f) { return setTimeout(f, 16); };
        raf(function () { ensureQueued = false; mount(); });
    }

    mount();
    var observer = new MutationObserver(schedule);
    observer.observe(document.body, { childList: true, subtree: true });
    window.addEventListener('pageshow', schedule);
})();


/* Edge-to-edge theme sync: tell Android which palette is actually applied.
   ThemePresenter writes style.colorScheme and body[data-ds-dark-theme]; the
   observer mirrors that to the window bar icon appearance. */
(function () {
    if (window.__dshThemeBridge) return;
    window.__dshThemeBridge = true;
    var last = null;
    function isDark() {
        var b = document.body;
        if (!b) return false;
        if (b.hasAttribute('data-ds-dark-theme')) return true;
        var cs = (getComputedStyle(document.documentElement).colorScheme || '').toLowerCase();
        return cs.indexOf('dark') >= 0;
    }
    function push() {
        var dark = isDark();
        if (dark === last) return;
        last = dark;
        try {
            if (window.DSHNative && window.DSHNative.setDarkMode) window.DSHNative.setDarkMode(dark);
        } catch (e) {}
    }
    new MutationObserver(push).observe(document.documentElement, {
        attributes: true, attributeFilter: ['style', 'data-ds-dark-theme']
    });
    if (document.body) {
        new MutationObserver(push).observe(document.body, {
            attributes: true, attributeFilter: ['style', 'class', 'data-ds-dark-theme']
        });
    }
    var mq = window.matchMedia('(prefers-color-scheme: dark)');
    if (mq.addEventListener) mq.addEventListener('change', push);
    push();
})();
