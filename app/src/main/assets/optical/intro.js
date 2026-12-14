(() => {
  'use strict';

  // Both the room and the finished logo use the same projected prism. Keep
  // the glass, the beam joints and the moving logo in one coordinate system.
  function mount(container, {lit, onLight, onIlluminated, onReady, next}) {
    const root = document.createElement('div');
    root.className = 'prism-intro';
    root.dataset.stage = 'dark';
    root.innerHTML = `
      <div class="pi-day"></div>
      <div class="pi-inset">
        <div class="pi-logo" role="img" aria-label="Prism">
          <div class="pi-track">
            <div class="pi-mark">
              <svg class="pi-glass" viewBox="0 0 212 136" aria-hidden="true">
                <defs>
                  <linearGradient id="pi-facet" x1="1" x2=".34" y1=".44" y2=".6">
                    <stop stop-color="#87d4f1" stop-opacity=".34"/>
                    <stop offset=".41" stop-color="#888fff" stop-opacity=".21"/>
                    <stop offset="1" stop-color="#779afa" stop-opacity="0"/>
                  </linearGradient>
                  <linearGradient id="pi-edge" gradientUnits="userSpaceOnUse" x1="82" y1="21" x2="119" y2="115">
                    <stop stop-color="#e6fbff"/>
                    <stop offset=".6" stop-color="#969bdc" stop-opacity=".05"/>
                    <stop offset="1" stop-color="#cff7ff"/>
                  </linearGradient>
                  <radialGradient id="pi-floor">
                    <stop stop-color="#7cbaef" stop-opacity=".24"/>
                    <stop offset="1" stop-color="#797de6" stop-opacity="0"/>
                  </radialGradient>
                </defs>
                <ellipse cx="108" cy="112" rx="99" ry="17" fill="url(#pi-floor)"/>
                <path fill="#101928" opacity=".5" d="M99.55 20 54.55 96.5 110.35 112.7 148.15 88.4Z"/>
                <use href="#brand-prism-mark" opacity=".12"/>
                <path fill="url(#pi-facet)" d="M99.55 20 54.55 96.5 110.35 112.7Z"/>
                <path fill="none" stroke="url(#pi-edge)" stroke-width=".77"
                      d="M99.55 20 54.55 96.5 110.35 112.7 148.15 88.4 99.55 20 110.35 112.7"/>
              </svg>
              <svg class="pi-seal" viewBox="0 0 212 136" aria-hidden="true"><use href="#brand-prism-mark"/></svg>
              <div class="pi-beam"><div></div></div>
              <div class="pi-path"></div>
              <div class="pi-fan"></div>
              <div class="pi-flare"></div>
            </div>
            <div class="pi-word">
              <svg viewBox="-1 -1 191 47" fill="url(#p04-word-ink)" aria-hidden="true"><use href="#brand-wordmark"/></svg>
            </div>
          </div>
        </div>
        <span class="pi-tap" aria-hidden="true">轻触屏幕以开始</span>
        <p class="pi-message" hidden>完成三项基础配置，即可开启 Prism</p>
        <div class="pi-footer" hidden>
          <button class="pi-next" type="button" aria-label="下一步，个性化设置">
            <svg width="41" height="16" viewBox="0 0 41 16" fill="none" aria-hidden="true">
              <circle cx="38" cy="8" r="2" fill="currentColor"/>
              <path d="M32 8H7M13 2L7 8L13 14" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="1.5"/>
            </svg>向左滑动
          </button>
        </div>
      </div>
      <button class="pi-start" type="button" aria-label="轻触屏幕以开始"></button>`;
    container.appendChild(root);
    const start = root.querySelector('.pi-start');
    const forward = root.querySelector('.pi-next');
    const footer = forward.parentNode;
    const message = root.querySelector('.pi-message');
    let timer;
    forward.disabled = true;

    function finish() {
      if (root.dataset.stage === 'ready') return;
      clearTimeout(timer);
      const transferFocus = document.activeElement === start;
      root.dataset.stage = 'ready';
      start.hidden = true;
      message.hidden = footer.hidden = false;
      forward.disabled = false;
      if (transferFocus) forward.focus({preventScroll:true});
      onReady();
    }

    start.onclick = () => {
      if (root.dataset.stage !== 'dark') return finish();
      onLight();
      if (document.documentElement.hasAttribute('data-reduce-motion') ||
          matchMedia('(prefers-reduced-motion: reduce)').matches) return finish();
      root.dataset.stage = 'playing';
      start.setAttribute('aria-label', '跳过开场动画');
      message.hidden = footer.hidden = false;
      // WebView may cancel CSS animations when the activity is hidden.
      timer = setTimeout(finish, 3100);
    };
    root.onanimationend = event => {
      if (root.dataset.stage !== 'playing') return;
      if (event.animationName === 'pi-daylight') onIlluminated?.();
      if (event.target === footer) finish();
    };
    forward.onclick = next;
    if (lit) finish();
    return () => {
      clearTimeout(timer);
      root.onanimationend = start.onclick = forward.onclick = null;
      root.remove();
    };
  }

  window.PrismIntro = {mount};
})();
