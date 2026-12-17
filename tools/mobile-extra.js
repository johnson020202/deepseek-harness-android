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

    var btn = null, update = null;
    var ensureQueued = false;

    function refresh() {
        if (!btn) return;
        var state = 'off';
        try { state = Native.liveUpdatesState(); } catch (e) { }
        var label = btn.querySelector('.dsh-live-label');
        var caption = state === 'standard' ? '普通进度'
            : state === 'blocked' || state === 'channelBlocked' ? '通知受限' : '实时动态';
        btn.title = state === 'off' ? '开启实时动态' : '关闭任务通知 · ' + caption;
        btn.setAttribute('aria-label', btn.title);
        btn.setAttribute('aria-pressed', state === 'off' ? 'false' : 'true');
        if (label) label.textContent = caption;
    }
    window.__dshRefreshLive = refresh;

    function mount() {
        if (btn && document.body.contains(btn) && update && document.body.contains(update)) return;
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
            btn.innerHTML = '<span class="dsh-live-dot"></span><span class="dsh-live-label">实时动态</span>';
            btn.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                var next = btn.getAttribute('aria-pressed') !== 'true';
                // Native refreshes after persisting the choice and on return from Settings.
                try { Native.setLiveUpdates(next); } catch (err) { refresh(); }
            });
        }
        if (!update) {
            update = document.createElement('button');
            update.type = 'button';
            update.className = 'dsh-live-toggle dsh-update';
            update.title = '检查更新';
            update.setAttribute('aria-label', update.title);
            update.innerHTML = '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" ' +
                'stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" ' +
                'aria-hidden="true"><path d="M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4"/></svg>' +
                '<span class="dsh-live-label">检查更新</span>';
            update.addEventListener('click', function (event) {
                event.preventDefault();
                event.stopPropagation();
                Native.checkForUpdates();
            });
        }
        footer.appendChild(btn);
        footer.appendChild(update);
        refresh();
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


/* Mobile sidebar drawer: keep the 56px rail as layout, render the expanded
   sidebar as a fixed overlay with a scrim, and auto-close after navigation. */
(function () {
    if (window.__dshSidebarDrawer) return;
    window.__dshSidebarDrawer = true;
    var mq = window.matchMedia('(max-width: 768px)');
    var scrim = null;
    var scheduled = false;

    function sidebar() { return document.querySelector('.hHd-Xa_root'); }
    function isOpen() {
        var s = sidebar();
        return !!(s && !s.classList.contains('hHd-Xa_collapsed')
            && !s.classList.contains('hHd-Xa_fading'));
    }
    function closeSidebar() {
        if (!isOpen()) {
            document.documentElement.classList.remove('dsh-sidebar-open');
            removeScrim();
            return false;
        }
        var s = sidebar();
        // Drop the scrim immediately so a throttled WebView timer can never
        // leave a dark overlay after Back.
        document.documentElement.classList.remove('dsh-sidebar-open');
        removeScrim();
        var toggle = s && s.querySelector('.hHd-Xa_toggle');
        if (toggle) {
            toggle.click();
            setTimeout(sync, 0);
            setTimeout(sync, 150);
            return true;
        }
        if (s) { s.classList.add('hHd-Xa_collapsed'); setTimeout(sync, 0); return true; }
        return false;
    }
    function ensureScrim() {
        if (scrim) return;
        scrim = document.createElement('div');
        scrim.className = 'dsh-sidebar-scrim';
        scrim.setAttribute('aria-hidden', 'true');
        scrim.addEventListener('click', function (e) {
            e.preventDefault();
            e.stopPropagation();
            closeSidebar();
        });
        document.body.appendChild(scrim);
    }
    function removeScrim() {
        if (!scrim) return;
        scrim.remove();
        scrim = null;
    }
    function sync() {
        var open = mq.matches && isOpen();
        document.documentElement.classList.toggle('dsh-sidebar-open', open);
        if (open) ensureScrim(); else removeScrim();
    }
    function schedule() {
        if (scheduled) return;
        scheduled = true;
        setTimeout(function () { scheduled = false; sync(); }, 16);
    }

    var sidebarObserver = null;
    function watchSidebar() {
        var s = sidebar();
        if (sidebarObserver) sidebarObserver.disconnect();
        if (!s) return;
        sidebarObserver = new MutationObserver(schedule);
        sidebarObserver.observe(s, { attributes: true, attributeFilter: ['class'] });
    }

    document.addEventListener('click', function (e) {
        if (!mq.matches || !isOpen()) return;
        var s = sidebar();
        if (!s || !s.contains(e.target)) return;
        if (e.target.closest('.hHd-Xa_toggle')) return;
        if (e.target.closest('button,a,[role="button"],[data-row-key],[role="treeitem"]')) {
            setTimeout(closeSidebar, 160);
        }
    }, true);

    if (mq.addEventListener) mq.addEventListener('change', schedule);
    new MutationObserver(function () { watchSidebar(); schedule(); })
        .observe(document.body, { childList: true, subtree: true });
    watchSidebar();
    sync();
    // React can replace the sidebar node while keeping the same classes; poll
    // as a cheap fallback so the scrim/body lock never desync from the drawer.
    setInterval(sync, 350);
    document.addEventListener('click', function () { setTimeout(sync, 0); }, true);

    window.__dshSidebarClose = closeSidebar;
    window.__dshSidebarIsOpen = isOpen;
    window.__dshSidebarSync = sync;
})();


/* Android back stack. Native calls __dshAndroidBack() and only backgrounds the
   app when it returns "0": menus/dialogs close first, then the drawer, then
   settings/plugin panels; the conversation stays untouched. */
(function () {
    if (window.__dshAndroidBack) return;
    function visible(el) {
        if (!el) return false;
        var r = el.getBoundingClientRect();
        var s = getComputedStyle(el);
        return r.width > 0 && r.height > 0 && s.display !== 'none'
            && s.visibility !== 'hidden' && Number(s.opacity) > 0;
    }
    function pressEscape() {
        try {
            var target = document.activeElement || document.body;
            ['keydown', 'keyup'].forEach(function (type) {
                target.dispatchEvent(new KeyboardEvent(type, {
                    key: 'Escape', code: 'Escape', keyCode: 27, which: 27,
                    bubbles: true, cancelable: true
                }));
            });
        } catch (e) { }
    }
    function clickClose(panel) {
        var button = panel && panel.querySelector(
            'button[aria-label*="Close"],button[aria-label*="close"],' +
            'button[aria-label*="关闭"],[data-dshp-close],.dshp-close'
        );
        if (visible(button)) { button.click(); return true; }
        return false;
    }
    window.__dshAndroidBack = function () {
        try {
            var menus = Array.prototype.slice.call(document.querySelectorAll(
                '[role="menu"],[role="listbox"],[role="dialog"]'
            )).filter(visible);
            if (menus.length > 0) {
                var top = menus[menus.length - 1];
                if (top.getAttribute('role') !== 'dialog' || !clickClose(top)) pressEscape();
                return '1';
            }

            var sidebar = document.querySelector('.hHd-Xa_root');
            if (sidebar && !sidebar.classList.contains('hHd-Xa_collapsed')
                && window.__dshSidebarClose) {
                window.__dshSidebarClose();
                return '1';
            }

            var overlay = Array.prototype.slice.call(document.querySelectorAll(
                '.VOzbGW_panel,.dshp-panel,[aria-modal="true"],dialog[open]'
            )).filter(visible).pop();
            if (overlay && clickClose(overlay)) return '1';

            // Full-page views (Plugins, workspace, etc.) replace the chat shell
            // and have no visible Back button. Select the current session row to
            // restore the conversation instead of backgrounding the app.
            if (!document.querySelector('.wSkVaW_root')) {
                var row = document.querySelector(
                    '[data-row-key^="session:"][aria-selected="true"]'
                ) || document.querySelector('[data-row-key^="session:"]');
                if (row) { row.click(); return '1'; }
                // Collapsed rails may not render session rows. Open the drawer
                // and select the current row once it exists.
                var toggle = document.querySelector('.hHd-Xa_toggle');
                if (toggle) {
                    toggle.click();
                    setTimeout(function () {
                        var target = document.querySelector(
                            '[data-row-key^="session:"][aria-selected="true"]'
                        ) || document.querySelector('[data-row-key^="session:"]');
                        if (target) {
                            target.click();
                            if (window.__dshSidebarClose) setTimeout(window.__dshSidebarClose, 220);
                        }
                    }, 140);
                    return '1';
                }
            }

            var panels = Array.prototype.slice.call(document.querySelectorAll(
                '.VOzbGW_panel,.dshp-panel'
            )).filter(visible);
            if (panels.length > 0) {
                if (!clickClose(panels[0])) pressEscape();
                return '1';
            }
            return '0';
        } catch (e) {
            return '0';
        }
    };
})();


/* Model image capability warning. The Host settings describe contains the
   resolved provider models; explicit input:[text] means text-only. wbcn models
   with no explicit input inherit text+image from the android runtime patch. */
(function () {
    if (window.__dshImageCapability) return;
    window.__dshImageCapability = true;
    var capabilities = null;
    var loading = false;
    var queued = false;

    function currentModelName() {
        var button = document.querySelector('button[aria-label^="Select model"],button[aria-label^="选择模型"]');
        if (!button) return '';
        var label = button.getAttribute('aria-label') || '';
        var match = label.match(/^(?:Select model, current |选择模型，当前\s*)(.+?)(?:, reasoning effort .+|，推理等级\s*.+)?$/i);
        return match ? match[1].trim() : '';
    }
    function buildMap() {
        if (capabilities || loading) return;
        loading = true;
        fetch('/api/settings/describe', {
            method: 'POST',
            headers: { 'content-type': 'application/json' },
            body: JSON.stringify({
                type: 'client-request',
                rpcId: 'dsh-image-cap-' + Date.now(),
                method: 'settings/describe',
                payload: { args: {} }
            })
        }).then(function (response) { return response.json(); })
            .then(function (json) {
                var namespaces = (json.result && json.result.value && json.result.value.namespaces) || [];
                var ns = null;
                for (var i = 0; i < namespaces.length; i++) {
                    if (namespaces[i].ns === 'llm-pi-ai') { ns = namespaces[i]; break; }
                }
                var providers = (ns && ns.value && ns.value.providers) || {};
                var map = {};
                Object.keys(providers).forEach(function (providerId) {
                    var provider = providers[providerId] || {};
                    var defaultInput = provider.defaultInput;
                    (provider.models || []).forEach(function (model) {
                        var input = (model.input && model.input.length) ? model.input : defaultInput;
                        if (!input || !input.length) {
                            input = providerId === 'wbcn' ? ['text', 'image'] : ['text'];
                        }
                        var capable = input.indexOf('image') >= 0;
                        if (!(model.name in map)) map[model.name] = capable;
                        else if (map[model.name] !== capable) map[model.name] = false;
                        if (model.id) map[model.id] = capable;
                    });
                });
                capabilities = map;
                window.__dshImageCapabilityMap = map;
                schedule();
            })
            .catch(function () { })
            .then(function () { loading = false; });
    }
    function imageAttached(card) {
        return !!card.querySelector(
            'img[src^="blob:"],[class*="imageItem"],[class*="attachment"][class*="image"]'
        );
    }
    function apply() {
        var card = document.querySelector('.uV2eYG_card');
        if (!card) return;
        var name = currentModelName();
        var capable = true;
        if (capabilities && name && Object.prototype.hasOwnProperty.call(capabilities, name)) {
            capable = capabilities[name];
        }
        var show = !!capabilities && !!name && !capable && imageAttached(card);
        var warning = card.querySelector('.dsh-image-model-warning');
        if (show && !warning) {
            warning = document.createElement('div');
            warning.className = 'dsh-image-model-warning';
            warning.textContent = '当前模型不支持图片。请切换到 GLM 5.4 等支持视觉的模型后再发送。';
            card.insertBefore(warning, card.firstChild);
        } else if (!show && warning) {
            warning.remove();
        }
    }
    function schedule() {
        if (queued) return;
        queued = true;
        setTimeout(function () { queued = false; apply(); }, 16);
    }
    new MutationObserver(schedule).observe(document.body, {
        childList: true, subtree: true,
        attributes: true, attributeFilter: ['aria-label', 'title']
    });
    setTimeout(buildMap, 1200);
    schedule();
    window.__dshImageCapabilityApply = apply;
})();

/* Android deliverables bridge: the desktop host has no native open path, so
   add a direct "打开/分享" action that hands workspace files to the system
   viewer or share sheet through DSHNative.openPath. */
(function () {
    if (window.__dshDeliverableBridge) return;
    window.__dshDeliverableBridge = true;
    function nativeOpen(path) {
        var api = window.DSHNative;
        if (!api || typeof api.openPath !== 'function') return false;
        api.openPath(path);
        return true;
    }

    function ensureButton(card) {
        if (card.querySelector('.dsh-native-open')) return;
        var preview = card.querySelector('.nyYjTG_cardPreview');
        var path = preview && preview.getAttribute('title');
        if (!path) return;
        var actions = card.querySelector('.nyYjTG_actions');
        var host = actions || card;
        var button = document.createElement('button');
        button.type = 'button';
        button.className = 'dsh-native-open';
        button.textContent = '打开';
        button.title = '用系统应用打开或分享';
        button.setAttribute('aria-label', '用系统应用打开或分享 ' + path);
        button.addEventListener('click', function (event) {
            event.preventDefault();
            event.stopPropagation();
            try { nativeOpen(path); } catch (error) { }
        });
        host.appendChild(button);
    }

    function replaceNotice() {
        var nodes = document.querySelectorAll('.nyYjTG_hostStatus');
        for (var i = 0; i < nodes.length; i++) {
            var text = nodes[i].textContent || '';
            if (text.indexOf('没有可用的桌面') >= 0
                || text.indexOf('no desktop') >= 0
                || text.indexOf('no available desktop') >= 0) {
                nodes[i].textContent = 'Android 无桌面环境：点文件卡片右侧“打开”，用系统应用查看或分享。';
            }
        }
    }

    function scan() {
        if (typeof nativeOpen !== 'function') return;
        var cards = document.querySelectorAll('[data-presented-file]');
        for (var i = 0; i < cards.length; i++) ensureButton(cards[i]);
        replaceNotice();
    }

    var queued = false;
    function schedule() {
        if (queued) return;
        queued = true;
        var raf = window.requestAnimationFrame || function (fn) { return setTimeout(fn, 16); };
        raf(function () { queued = false; scan(); });
    }

    new MutationObserver(schedule).observe(document.body, { childList: true, subtree: true });
    window.addEventListener('pageshow', schedule);
    setTimeout(scan, 800);
    scan();
})();
