// Fits a page's main Flash content to the screen. FlashSupport injects this into every frame after flash.js.
//
// Flash pages show their content at a fixed size that was chosen for desktop monitors. This gives it the shape of the
// screen instead, but never less than the size it was made for, and has the browser zoom out as far as that takes.
// Content that adapts to its size makes use of the extra room, the rest is centred in it.
//
// The app can have content shown larger, since what is large enough on a monitor can be tiny on a phone.
"use strict";
(() => {
  const framed = window.parent !== window;

  /** What to fit: "auto" for content that makes up most of the page, "always" for any, or "off". */
  let mode = "/* mode */";

  /** How much larger than usual to show the content. That leaves it with less room than it was made for. */
  let scale = 1;

  /** Added to the content's width for a moment, to have it lay itself out again. */
  let extraWidth = 0;

  /** The content that currently fills the screen, along with its original style. */
  let fitted = null;

  /** Frames that have Flash content, by window: the size of that content and whether it makes up most of the frame. */
  const flashFrames = new WeakMap();

  let scheduled = false;

  /** In a frame, whether the page around it has made it fill the screen. */
  let frameFitted = false;

  /** Physical pixels per CSS pixel, if not the default. Ruffle would render too much when the browser zooms out. */
  let pixelRatio = null;
  const defaultPixelRatio = Object.getOwnPropertyDescriptor(window, "devicePixelRatio").get;
  Object.defineProperty(window, "devicePixelRatio", { get: () => pixelRatio ?? defaultPixelRatio.call(window), configurable: true });

  /** The room below the content. The game puts its list of friends there, as it's right below the screen. */
  let footer = { width: 0, height: 0 };

  /** Whether to put the content into fullscreen mode. The game only adapts to the screen in that. */
  const isGame = location.host === "/* game */";
  let wantsFullscreen = false;
  let simulatedFullscreen = null;
  const actualFullscreen = () => Object.getOwnPropertyDescriptor(Document.prototype, "fullscreenElement").get.call(document);
  Object.defineProperty(document, "fullscreenElement", { get: () => simulatedFullscreen ?? actualFullscreen(), configurable: true });
  document.exitFullscreen = () => {
    // Content leaves the mode when it opens certain windows, because Flash Player didn't allow typing in it.
    if (simulatedFullscreen) throw new DOMException("The app has put this into fullscreen mode.", "NotAllowedError");
    return Document.prototype.exitFullscreen.call(document);
  };

  /** The size that content was made for, or zero while that is unknown. */
  function sizeOf(element) {
    const movie = element.ruffle?.().metadata ?? flashFrames.get(element.contentWindow);
    const [width, height] = ["width", "height"].map((name) => {
      const attribute = element.getAttribute(name);
      return Math.max(movie?.[name] || 0, /^\d+$/.test(attribute) ? +attribute : 0);
    });
    return { width, height };
  }

  /** Notices when the page hides its content, for example to show something else in its place. */
  const resizes = new ResizeObserver(schedule);

  function findContent() {
    const found = [];
    for (const element of document.querySelectorAll("ruffle-embed, ruffle-object, ruffle-player, iframe, frame")) {
      const frame = flashFrames.get(element.contentWindow);
      if ("contentWindow" in element && !frame) continue;
      resizes.observe(element);
      found.push({ element, area: element.offsetWidth * element.offsetHeight, isMain: frame?.isMain ?? true });
    }
    found.sort((a, b) => b.area - a.area);
    const content = found.find(({ element }) => element === actualFullscreen()) ?? found[0];
    if (!content?.area) return null;
    const { element } = content, page = document.documentElement;
    content.isMain &&= element.offsetWidth >= page.scrollWidth / 2 && element.offsetHeight >= page.scrollHeight / 2;
    return content;
  }

  /** The on-screen keyboard takes away much of the height, but only for a moment. */
  function isTyping() {
    const focused = document.activeElement;
    return focused?.matches("input, textarea, [contenteditable]") || focused?.shadowRoot?.activeElement?.id === "virtual-keyboard";
  }

  function update() {
    if (fitted && !fitted.element.offsetWidth) release();
    if (fitted && isTyping()) return;
    // Content can seem more prominent than it is while the page is still loading.
    const content = fitted ?? (document.readyState === "complete" ? findContent() : null);
    if (!content) return;
    if (framed) report({ ...sizeOf(content.element), isMain: content.isMain });
    const wanted = framed ? frameFitted : mode === "always" || (mode === "auto" && content.isMain);
    if (wanted || content.element === actualFullscreen()) fit(content);
    else if (fitted) release();
    simulateFullscreen(wantsFullscreen ? fitted?.element : null);
  }

  function simulateFullscreen(element) {
    if (element && !element.ruffle?.().metadata) return;
    const changed = element ?? simulatedFullscreen;
    if ((element ?? null) === simulatedFullscreen) return;
    simulatedFullscreen = element ?? null;
    changed.dispatchEvent(new Event("fullscreenchange"));
  }

  function fit(content) {
    const { element } = content;
    if (!fitted) {
      fitted = { ...content, style: element.style.cssText };
      window.scrollTo(0, 0);
      document.documentElement.style.setProperty("overflow", "hidden", "important");
    }
    let width = window.innerWidth;
    let height = window.innerHeight;
    if (!framed) {
      // Unlike the window's size, this isn't affected by how large the content currently is.
      const view = window.visualViewport;
      const size = sizeOf(element);
      const usualWidth = Math.max(size.width, (size.height * view.width) / view.height);
      width = Math.max(Math.ceil(usualWidth / scale), footer.width) || width;
      height = Math.round((width * view.height) / view.width);
      const zoom = Math.ceil(((view.width * view.scale) / width) * 1000) / 1000;
      // With the width alone, the browser zooms out further if the rest of the page is wider than that.
      setViewport(`width=${width}, initial-scale=${zoom}, minimum-scale=${zoom}`);
      pixelRatio = defaultPixelRatio.call(window) * zoom;
      // Content opens windows where its original size has room for them. This stays on, so that those that had to be made
      // smaller get their size back.
      element.ruffle?.().setFitWindows(true);
      if (isGame) element.ruffle?.().setFooterHeight(footer.height);
    }
    const style = {
      position: "fixed", left: 0, top: 0, width: `${width + extraWidth}px`, height: `${height}px`,
      "max-width": "none", "max-height": "none", margin: 0, border: 0,
      // Dialogs that the page shows over its content have to stay on top.
      "z-index": 1,
    };
    for (const [name, value] of Object.entries(style)) element.style.setProperty(name, value, "important");
    element.contentWindow?.postMessage({ flashFit: pixelRatio }, "*");
  }

  // Content moves its parts to the edges when its size changes, but some that it adds afterwards stay where they would be
  // in the original size. A script that runs for long has usually built a new scene, so do it once more after that.
  let layoutTimers = [];
  let laidOutAt = 0;
  new PerformanceObserver((list) => {
    // This takes a while itself.
    const isBuilt = list.getEntries().some((task) => task.duration > 500 && task.startTime > laidOutAt + 1000);
    if (!isBuilt || !fitted) return;
    layoutTimers.forEach(clearTimeout);
    layoutTimers = [1500, 8000].map((delay) => setTimeout(layOutAgain, delay));
  }).observe({ entryTypes: ["longtask"] });

  function layOutAgain() {
    const resize = (extra) => {
      laidOutAt = performance.now();
      extraWidth = extra;
      update();
    };
    resize(2);
    // Ruffle notices with its next frame.
    requestAnimationFrame(() => requestAnimationFrame(() => resize(0)));
  }

  function release() {
    simulateFullscreen(null);
    fitted.element.style.cssText = fitted.style;
    fitted.element.contentWindow?.postMessage({ flashFit: null }, "*");
    fitted = null;
    pixelRatio = null;
    document.documentElement.style.removeProperty("overflow");
    if (!framed) setViewport(originalViewport);
  }

  let viewport = null;
  let originalViewport = null;

  function setViewport(content) {
    if (!viewport) {
      viewport = document.querySelector("meta[name=viewport]");
      // This is what browsers assume for pages that don't have one.
      originalViewport = viewport?.content ?? "width=980";
      viewport ??= document.head.appendChild(Object.assign(document.createElement("meta"), { name: "viewport" }));
    }
    if (viewport.content !== content) viewport.content = content;
  }

  let reported = "";

  function report(flashFrame) {
    const message = JSON.stringify(flashFrame);
    if (message !== reported) window.parent.postMessage({ flashFrame }, "*");
    reported = message;
  }

  function schedule() {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(() => {
      scheduled = false;
      update();
    });
  }

  window.addEventListener("load", schedule);
  window.addEventListener("resize", schedule);
  window.visualViewport.addEventListener("resize", schedule);
  document.addEventListener("fullscreenchange", schedule);
  document.addEventListener("loadedmetadata", schedule, true);
  new MutationObserver(schedule).observe(document, { childList: true, subtree: true });

  window.addEventListener("message", ({ source, data }) => {
    if (data?.flashFrame) {
      flashFrames.set(source, data.flashFrame);
      schedule();
    } else if (framed && source === window.parent && data?.flashFit !== undefined) {
      frameFitted = data.flashFit !== null;
      pixelRatio = data.flashFit;
      schedule();
    }
  });

  /** Called by the app. Returns the size of the content that fills the screen afterwards, if there is any. */
  window.flashFit = (newMode) => {
    mode = newMode;
    update();
    return fitted && sizeOf(fitted.element);
  };

  /** Called by the app to reserve some room below the content that fills the screen, or none so that it has all of it. */
  window.flashFooter = (width, height) => {
    footer = { width, height };
    wantsFullscreen = isGame || !height;
    update();
  };

  /** Called by the app to show content that fills the screen larger than usual. */
  window.flashScale = (value) => {
    scale = value;
    update();
  };
})();
