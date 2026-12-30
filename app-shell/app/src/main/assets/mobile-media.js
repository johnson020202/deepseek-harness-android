/* Use Android's document picker, never page-supplied content URIs. The returned
   workspace path is draft text: importing does not submit or send anything. */
(function () {
    'use strict';
    if (window.__dshMediaResult || window.top !== window) return;
    const composer = '[data-composer-card]', card = '[data-presented-file]';
    const media = /\.(?:png|jpe?g|webp|gif|heic|heif|avif|mp4|m4v|webm|mov|mkv|3gp|avi)$/i;
    const local = (zh, en) => (/^zh/i.test(document.documentElement.lang || navigator.language) ? zh : en);
    let pending = null;
    function link(text) {
        const a = document.createElement('a');
        a.className = 'dsh-media-action';
        a.textContent = text;
        a.addEventListener('click', e => e.stopPropagation());
        return a;
    }
    function preview(a, path) {
        const href = 'dsh-media://preview?path=' + encodeURIComponent(path);
        if (a.getAttribute('href') !== href) a.setAttribute('href', href);
    }
    function updateCard(el) {
        const output = el.querySelector('.nyYjTG_cardPreview[title]');
        const path = output && output.title;
        let a = el.querySelector('[data-media-preview]');
        if (!path || !media.test(path)) { if (a) a.remove(); return; }
        if (!a) {
            a = link(local('预览', 'Preview'));
            a.setAttribute('data-media-preview', '');
            (el.querySelector('.nyYjTG_actions') || el).appendChild(a);
        }
        preview(a, path);
    }
    function mount(el) {
        if (el.querySelector('.dsh-media-tools')) return;
        const editor = el.querySelector('[contenteditable="true"]');
        if (!editor) return;
        const bar = document.createElement('div');
        bar.className = 'dsh-media-tools';
        const choose = link(local('导入照片或视频', 'Import photo or video'));
        const status = document.createElement('span');
        status.setAttribute('role', 'status');
        const last = link(local('预览已导入媒体', 'Preview imported media'));
        last.hidden = true;
        const id = crypto.randomUUID();
        choose.href = 'dsh-media://import?id=' + id;
        choose.addEventListener('click', e => {
            if (!e.isTrusted || pending) { e.preventDefault(); return; }
            pending = { id, el, editor, location: location.href, status, last, choose };
            choose.setAttribute('aria-disabled', 'true');
            status.textContent = local('等待读取所选媒体…', 'Waiting for selected media…');
        });
        bar.append(choose, last, status);
        el.appendChild(bar);
    }
    window.__dshMediaResult = function (id, path, error) {
        const p = pending;
        if (!p || p.id !== id) return false;
        pending = null;
        p.choose.removeAttribute('aria-disabled');
        p.status.textContent = '';
        if (p.location !== location.href || !p.el.isConnected || !p.el.contains(p.editor)) return false;
        if (!path) {
            if (error) p.status.textContent = local('导入失败：请选择可读取且不超过 256 MiB 的照片或视频。', 'Import failed. Choose a readable photo or video up to 256 MiB.');
            return true;
        }
        preview(p.last, path);
        p.last.hidden = false;
        p.editor.focus();
        const sel = window.getSelection();
        if (!sel || !sel.rangeCount || !p.editor.contains(sel.anchorNode) || !p.editor.contains(sel.focusNode)) {
            const range = document.createRange();
            range.selectNodeContents(p.editor); range.collapse(false);
            sel.removeAllRanges(); sel.addRange(range);
        } else sel.collapseToEnd();
        const ok = document.execCommand('insertText', false, ' ' + path + ' ');
        p.status.textContent = ok ? local('已加入草稿', 'Added to draft') : local('请复制文件路径加入草稿', 'Copy the path into your draft');
        return ok;
    };
    function visit(node) {
        if (node.nodeType !== 1) return;
        const c = node.closest(composer), f = node.closest(card);
        if (c) mount(c);
        if (f) updateCard(f);
        node.querySelectorAll(composer).forEach(mount);
        node.querySelectorAll(card).forEach(updateCard);
    }
    visit(document.body);
    new MutationObserver(entries => {
        for (const entry of entries) {
            if (entry.type === 'attributes') {
                const f = entry.target.closest(card); if (f) updateCard(f);
            } else entry.addedNodes.forEach(visit);
        }
    }).observe(document.body, {childList:true, subtree:true, attributes:true, attributeFilter:['title']});
})();
