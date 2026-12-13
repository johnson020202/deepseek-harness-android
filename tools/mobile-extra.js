(function () {
    if (window.__dshAndroidExtra) return;
    window.__dshAndroidExtra = true;

    function haptic(kind) {
        try {
            if (window.DSHNative && typeof window.DSHNative.haptic === 'function') {
                window.DSHNative.haptic(kind || 'tick');
            }
        } catch (e) { }
    }
    window.__dshHaptic = haptic;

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
 * 实时动态开关（整合进侧栏底部操作区，与 Settings 视觉一致）。
 * 状态存原生 SharedPreferences；页面只负责展示与翻转。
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
        if (label) label.textContent = on ? '实时动态' : '实时动态已关';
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
            btn.innerHTML =
                '<span class="dsh-live-left">' +
                '  <span class="dsh-live-dot" aria-hidden="true"></span>' +
                '  <span class="dsh-live-label">实时动态</span>' +
                '</span>' +
                '<span class="dsh-live-switch" aria-hidden="true"></span>';
            btn.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                var next = btn.getAttribute('aria-pressed') !== 'true';
                try { Native.setLiveUpdates(next); } catch (err) { }
                if (window.__dshHaptic) window.__dshHaptic('tick');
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
   observer mirrors that to the window bar icon appearance & container bg. */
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


/* Mobile full-width navigation chrome + smooth off-canvas drawer.
   - Reclaims the 56px left rail on <= 768px by injecting crisp header menu
     & quick new-session triggers wired straight to DSH's native controls.
   - Adds swipe-left-to-dismiss on the open drawer (never hijacking screen-edge
     system Predictive Back).
   - Provides a top nav bar with Menu + Back-to-Chat on full-page views like Plugins. */
(function () {
    if (window.__dshSidebarDrawer) return;
    window.__dshSidebarDrawer = true;
    var mq = window.matchMedia('(max-width: 768px)');
    var scrim = null;
    var scheduled = false;

    var ICON_MENU =
        '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round">' +
        '<line x1="4" y1="7" x2="20" y2="7"/>' +
        '<line x1="4" y1="12" x2="16" y2="12"/>' +
        '<line x1="4" y1="17" x2="20" y2="17"/>' +
        '</svg>';

    var ICON_NEW_CHAT =
        '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="M12 5v14M5 12h14"/>' +
        '</svg>';

    var ICON_BACK =
        '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="M15 18l-6-6 6-6"/>' +
        '</svg>';

    function sidebar() { return document.querySelector('.hHd-Xa_root'); }
    function isOpen() {
        var s = sidebar();
        return !!(s && !s.classList.contains('hHd-Xa_collapsed')
            && !s.classList.contains('hHd-Xa_fading'));
    }

    function openSidebar() {
        if (isOpen()) return true;
        var toggle = document.querySelector('.hHd-Xa_toggle');
        if (toggle) {
            toggle.click();
            if (window.__dshHaptic) window.__dshHaptic('tick');
            setTimeout(sync, 0);
            setTimeout(sync, 120);
            return true;
        }
        return false;
    }

    function closeSidebar() {
        if (!isOpen()) {
            document.documentElement.classList.remove('dsh-sidebar-open');
            removeScrim();
            return false;
        }
        var s = sidebar();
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

    function triggerNewSession() {
        var btn = document.querySelector('.hHd-Xa_newSession');
        if (btn) {
            btn.click();
            if (window.__dshHaptic) window.__dshHaptic('tick');
            return true;
        }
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

    function makeMenuButton() {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'dsh-mobile-nav-btn dsh-mobile-menu-btn';
        btn.setAttribute('aria-label', '打开侧边栏');
        btn.title = '打开侧边栏';
        btn.innerHTML = ICON_MENU;
        btn.addEventListener('click', function (e) {
            e.preventDefault();
            e.stopPropagation();
            openSidebar();
        });
        return btn;
    }

    function ensureHeaderControls() {
        // 1. Conversation / Empty Session header
        var header = document.querySelector('.wSkVaW_header');
        if (header) {
            var leading = header.querySelector('.wSkVaW_headerLeading');
            var host = leading || header;
            if (!header.querySelector('.dsh-mobile-menu-btn')) {
                var menuBtn = makeMenuButton();
                if (leading) {
                    leading.insertBefore(menuBtn, leading.firstChild);
                } else {
                    var wrap = document.createElement('div');
                    wrap.className = 'wSkVaW_headerLeading dsh-injected-leading';
                    wrap.appendChild(menuBtn);
                    header.insertBefore(wrap, header.firstChild);
                }
            }
            // Quick "New Session" button inside active conversations (not empty hero)
            var isBlank = header.classList.contains('wSkVaW_headerBlank');
            var corner = header.querySelector('.wSkVaW_headerCorner');
            var existingNew = header.querySelector('.dsh-mobile-new-btn');
            if (!isBlank && corner && !existingNew) {
                var newBtn = document.createElement('button');
                newBtn.type = 'button';
                newBtn.className = 'dsh-mobile-nav-btn dsh-mobile-new-btn';
                newBtn.setAttribute('aria-label', '新建会话');
                newBtn.title = '新建会话';
                newBtn.innerHTML = ICON_NEW_CHAT;
                newBtn.addEventListener('click', function (e) {
                    e.preventDefault();
                    e.stopPropagation();
                    triggerNewSession();
                });
                corner.insertBefore(newBtn, corner.firstChild);
            } else if (isBlank && existingNew) {
                existingNew.remove();
            }
        }

        // 2. Full-page Plugins view: provide top bar with Menu + Back to Chat
        var pluginsPage = document.querySelector('.X_2TxG_page');
        if (pluginsPage && !pluginsPage.querySelector('.dsh-plugins-nav-bar')) {
            var bar = document.createElement('div');
            bar.className = 'dsh-plugins-nav-bar';

            var leftMenu = makeMenuButton();
            var backBtn = document.createElement('button');
            backBtn.type = 'button';
            backBtn.className = 'dsh-plugins-back-pill';
            backBtn.setAttribute('aria-label', '返回对话');
            backBtn.innerHTML = ICON_BACK + '<span>返回对话</span>';
            backBtn.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                if (window.__dshHaptic) window.__dshHaptic('tick');
                if (window.__dshReturnToChat) window.__dshReturnToChat();
            });

            bar.appendChild(leftMenu);
            bar.appendChild(backBtn);
            pluginsPage.insertBefore(bar, pluginsPage.firstChild);
        }
    }

    function sync() {
        var open = mq.matches && isOpen();
        document.documentElement.classList.toggle('dsh-sidebar-open', open);
        if (open) ensureScrim(); else removeScrim();
        ensureHeaderControls();
    }

    function schedule() {
        if (scheduled) return;
        scheduled = true;
        setTimeout(function () { scheduled = false; sync(); }, 16);
    }

    // Swipe-left to dismiss the open drawer smoothly (does NOT interfere with
    // vertical scroll or Android's screen-edge Predictive Back).
    var touchStart = null;
    document.addEventListener('touchstart', function (e) {
        if (!mq.matches || !isOpen() || !e.touches || e.touches.length !== 1) {
            touchStart = null;
            return;
        }
        var t = e.touches[0];
        touchStart = { x: t.clientX, y: t.clientY, time: Date.now() };
    }, { passive: true });

    document.addEventListener('touchend', function (e) {
        if (!touchStart || !mq.matches || !isOpen()) { touchStart = null; return; }
        var t = e.changedTouches && e.changedTouches[0];
        if (!t) { touchStart = null; return; }
        var dx = t.clientX - touchStart.x;
        var dy = Math.abs(t.clientY - touchStart.y);
        var dt = Date.now() - touchStart.time;
        touchStart = null;
        if (dx < -56 && Math.abs(dx) > dy * 1.4 && dt < 600) {
            closeSidebar();
        }
    }, { passive: true });

    var sidebarObserver = null;
    function watchSidebar() {
        var s = sidebar();
        if (sidebarObserver) sidebarObserver.disconnect();
        if (!s) return;
        sidebarObserver = new MutationObserver(schedule);
        sidebarObserver.observe(s, { attributes: true, attributeFilter: ['class'] });
    }

    // Auto-close drawer when tapping a session, panel item, or settings trigger
    document.addEventListener('click', function (e) {
        if (!mq.matches || !isOpen()) return;
        var s = sidebar();
        if (!s || !s.contains(e.target)) return;
        if (e.target.closest('.hHd-Xa_toggle,.dsh-live-toggle,.bhn1Oq_search,.bhn1Oq_searchButton,.bhn1Oq_clearButton')) return;
        if (e.target.closest('button,a,[role="button"],[data-row-key],[role="treeitem"]')) {
            setTimeout(closeSidebar, 140);
        }
    }, true);

    if (mq.addEventListener) mq.addEventListener('change', schedule);
    new MutationObserver(function () { watchSidebar(); schedule(); })
        .observe(document.body, { childList: true, subtree: true });
    watchSidebar();
    sync();
    setInterval(sync, 400);
    document.addEventListener('click', function () { setTimeout(sync, 0); }, true);

    window.__dshSidebarOpen = openSidebar;
    window.__dshSidebarClose = closeSidebar;
    window.__dshSidebarIsOpen = isOpen;
    window.__dshSidebarSync = sync;
})();


/* Android back stack. Native calls __dshAndroidBack() and only backgrounds the
   app when it returns "0":
   1. Menus / dialogs / popovers
   2. Left sidebar drawer
   3. Right sidebar overlay sheet (Files / Terminal / Preview / Browser)
   4. Full-page views (Plugins / workspace) -> return to active conversation
   5. Settings / plugin panels */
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
            'button[aria-label*="关闭"],button[aria-label*="Collapse"],' +
            '[data-dshp-close],.dshp-close,.VOzbGW_close'
        );
        if (button) { button.click(); return true; }
        return false;
    }
    function closeRightSidebar() {
        var panel = document.querySelector('.P3OORG_panel[data-sidebar-right-open]');
        if (!panel) return false;
        var collapse = panel.querySelector('.P3OORG_iconButton')
            || panel.querySelector('button[aria-label*="Close"],button[aria-label*="Hide"],button[aria-label*="Collapse"]');
        if (collapse) { collapse.click(); return true; }
        var cornerToggle = document.querySelector('.wSkVaW_headerCorner button:not(.dsh-mobile-new-btn)');
        if (cornerToggle) { cornerToggle.click(); return true; }
        pressEscape();
        return true;
    }
    function returnToChat() {
        var row = document.querySelector('[data-row-key^="session:"][aria-selected="true"]')
            || document.querySelector('[data-row-key^="session:"]');
        if (row) { row.click(); return true; }
        var toggle = document.querySelector('.hHd-Xa_toggle');
        if (toggle) {
            toggle.click();
            setTimeout(function () {
                var target = document.querySelector('[data-row-key^="session:"][aria-selected="true"]')
                    || document.querySelector('[data-row-key^="session:"]');
                if (target) {
                    target.click();
                    if (window.__dshSidebarClose) setTimeout(window.__dshSidebarClose, 180);
                }
            }, 140);
            return true;
        }
        return false;
    }
    window.__dshReturnToChat = returnToChat;

    window.__dshAndroidBack = function () {
        try {
            var menus = Array.prototype.slice.call(document.querySelectorAll(
                '[role="menu"],[role="listbox"],[role="dialog"]'
            )).filter(visible);
            if (menus.length > 0) { pressEscape(); return '1'; }

            var sidebar = document.querySelector('.hHd-Xa_root');
            if (sidebar && !sidebar.classList.contains('hHd-Xa_collapsed')
                && window.__dshSidebarClose) {
                window.__dshSidebarClose();
                return '1';
            }

            if (closeRightSidebar()) return '1';

            if (!document.querySelector('.wSkVaW_root')) {
                if (returnToChat()) return '1';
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
        var button = document.querySelector('button[aria-label^="Select model"]');
        if (!button) return '';
        var title = (button.getAttribute('title') || '').trim();
        if (title) return title;
        var match = (button.getAttribute('aria-label') || '').match(/current\s+(.+)$/i);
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
            warning.setAttribute('role', 'status');
            warning.textContent = '⚠ 当前模型不支持图片，请切换到支持视觉的模型（如 GLM 5.4）后再发送。';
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
   add a direct "打开" action that hands workspace files to the system viewer
   or share sheet through DSHNative.openPath. */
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
            if (window.__dshHaptic) window.__dshHaptic('tick');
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
