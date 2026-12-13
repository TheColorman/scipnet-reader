(() => {
    'use strict';

    // These transports are not ordinary URLLoader requests. The page has no use for them.
    for (const name of ['RTCPeerConnection', 'webkitRTCPeerConnection', 'WebTransport']) {
        Object.defineProperty(globalThis, name, {value: undefined, configurable: false, writable: false});
    }

    const direct = (element, selector) => [...element.children].find(child => child.matches(selector));
    const setHidden = (element, hidden) => element.toggleAttribute('data-scipnet-hidden', hidden);

    const tabParts = block => {
        const nav = direct(block, '.yui-nav');
        const content = direct(block, '.yui-content');
        if (!nav || !content) return null;
        const tabs = [...nav.children].map(item => direct(item, 'a'));
        const panels = [...content.children];
        if (!tabs.length || tabs.length !== panels.length || tabs.some(tab => !tab)) return null;
        return {nav, tabs, panels};
    };

    const activateTab = (parts, active) => {
        parts.nav.setAttribute('role', 'tablist');
        parts.tabs.forEach((tab, index) => {
            const selected = index === active;
            tab.parentElement.classList.toggle('selected', selected);
            tab.parentElement.setAttribute('role', 'presentation');
            tab.setAttribute('role', 'tab');
            tab.setAttribute('aria-selected', String(selected));
            tab.tabIndex = selected ? 0 : -1;
            const panel = parts.panels[index];
            panel.setAttribute('role', 'tabpanel');
            if (panel.id) tab.setAttribute('aria-controls', panel.id);
            if (selected && panel.style.display === 'none') panel.style.removeProperty('display');
            setHidden(panel, !selected);
        });
    };

    const getCollapseParts = block => ({
        folded: direct(block, '.collapsible-block-folded'),
        unfolded: direct(block, '.collapsible-block-unfolded'),
    });

    const collapse = (block, expanded) => {
        const {folded, unfolded} = getCollapseParts(block);
        if (!folded || !unfolded) return false;
        const visible = expanded ? unfolded : folded;
        if (visible.style.display === 'none') visible.style.removeProperty('display');
        setHidden(folded, expanded);
        setHidden(unfolded, !expanded);
        for (const part of [folded, unfolded]) {
            const link = part.querySelector('.collapsible-block-link');
            if (link) {
                link.setAttribute('role', 'button');
                link.setAttribute('aria-expanded', String(expanded));
            }
        }
        return true;
    };

    document.addEventListener('DOMContentLoaded', () => {
        document.querySelectorAll('audio').forEach(audio => {
            const showFallback = () => {
                const fallback = audio.nextElementSibling;
                if (fallback?.hasAttribute('data-scipnet-audio-fallback')) fallback.hidden = false;
            };
            audio.addEventListener('error', showFallback);
            const sources = [...audio.querySelectorAll(':scope > source')];
            let failed = 0;
            sources.forEach(source => {
                source.addEventListener('error', () => {
                    if (++failed === sources.length) showFallback();
                }, {once: true});
            });
        });
        if (!globalThis.YAHOO?.widget?.TabView) {
            document.querySelectorAll('.yui-navset, .yui-navset-top, .yui-navset-bottom').forEach(block => {
                const parts = tabParts(block);
                if (parts) activateTab(parts, Math.max(0, parts.tabs.findIndex(tab => tab.parentElement.matches('.selected'))));
            });
        }
        document.querySelectorAll('.collapsible-block').forEach(block => {
            const {folded, unfolded} = getCollapseParts(block);
            if (folded && unfolded) collapse(block, getComputedStyle(folded).display === 'none');
        });
    });

    document.addEventListener('click', event => {
        const proceed = event.target instanceof Element
            && event.target.closest('button[data-scipnet-continue]');
        if (proceed) {
            const notice = proceed.closest('[data-scipnet-warning]');
            const article = notice?.nextElementSibling;
            if (article?.matches('[data-scipnet-gated]')) {
                setHidden(article, false);
                setHidden(notice, true);
                article.tabIndex = -1;
                article.focus({preventScroll: true});
                const restoredY = Number(article.dataset.scipnetRestoreY);
                let anchor;
                try {
                    if (location.hash) anchor = document.getElementById(decodeURIComponent(location.hash.slice(1)));
                } catch {
                    // A malformed fragment shouldn't prevent opening the article.
                }
                if (restoredY > 0) window.scrollTo(0, restoredY / window.devicePixelRatio);
                else if (anchor && article.contains(anchor)) anchor.scrollIntoView();
                else window.scrollTo(0, 0);
                event.preventDefault();
                return;
            }
        }
        const anchor = event.target instanceof Element && event.target.closest('a');
        if (!anchor) return;
        if (anchor.classList.contains('collapsible-block-link')) {
            const block = anchor.closest('.collapsible-block');
            if (block && collapse(block, !!anchor.closest('.collapsible-block-folded'))) {
                event.preventDefault();
                event.stopImmediatePropagation();
                const {folded, unfolded} = getCollapseParts(block);
                (folded.hasAttribute('data-scipnet-hidden') ? unfolded : folded)
                    .querySelector('.collapsible-block-link')?.focus({preventScroll: true});
            }
        } else if (!globalThis.YAHOO?.widget?.TabView && anchor.closest('.yui-nav')) {
            const block = anchor.closest('.yui-navset, .yui-navset-top, .yui-navset-bottom');
            const parts = block && tabParts(block);
            const index = parts ? parts.tabs.indexOf(anchor) : -1;
            if (index >= 0) {
                event.preventDefault();
                event.stopImmediatePropagation();
                activateTab(parts, index);
            }
        }
    }, true);

    document.addEventListener('keydown', event => {
        const anchor = event.target instanceof Element && event.target.closest('a');
        if (!anchor) return;
        if (event.key === ' ' && anchor.classList.contains('collapsible-block-link')) {
            event.preventDefault();
            anchor.click();
            return;
        }
        if (anchor.getAttribute('role') !== 'tab') return;
        const block = anchor.closest('.yui-navset, .yui-navset-top, .yui-navset-bottom');
        const parts = block && tabParts(block);
        if (!parts) return;
        const index = parts.tabs.indexOf(anchor);
        let next;
        if (event.key === 'ArrowRight') next = (index + 1) % parts.tabs.length;
        else if (event.key === 'ArrowLeft') next = (index + parts.tabs.length - 1) % parts.tabs.length;
        else if (event.key === 'Home') next = 0;
        else if (event.key === 'End') next = parts.tabs.length - 1;
        else return;
        event.preventDefault();
        activateTab(parts, next);
        parts.tabs[next].focus();
    });
})();
