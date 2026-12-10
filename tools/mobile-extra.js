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
