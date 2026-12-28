// Runs Ruffle in the page. FlashSupport injects this into every frame, with ruffle.js in place of the marker below.
"use strict";
(() => {
  const RUFFLE = "https://appassets.androidplatform.net/ruffle/";
  const SOCKETS = "wss://appassets.androidplatform.net/socket/";
  const app = window.flashSockets;

  /** The game goes on while the app is in the background, where all else pauses. */
  const isGame = location.host === "tankstorm-qqgame.sincetimes.com";

  /** Whether that is the case at the moment. The browser isn't aware of it, since it would freeze the page then. */
  let inBackground = false;
  const actuallyHidden = Object.getOwnPropertyDescriptor(Document.prototype, "hidden").get;
  Object.defineProperty(document, "hidden", { get: () => inBackground || actuallyHidden.call(document), configurable: true });

  window.RufflePlayer = {
    config: {
      autoplay: "on",
      backgroundExecutionMode: isGame ? "mainThread" : "none",
      // It would open on a long press.
      contextMenu: isGame ? "off" : "on",
      // The fonts that come with Ruffle lack Chinese, so use those of the system.
      deviceFontRenderer: "canvas",
      defaultFonts: { sans: ["sans-serif"], serif: ["serif"], typewriter: ["monospace"] },
      // Scripts run much slower than they did in Flash Player, so allow for more than its 15 seconds.
      maxExecutionDuration: 300,
      socketProxy: [{ host: "*", port: 0, proxyUrl: SOCKETS + "{host}/{port}" }],
    },
  };

  const sockets = new Map();

  /** A TCP connection made by the app (see FlashSockets), in the form of the WebSocket that Ruffle expects. */
  class FlashSocket extends EventTarget {
    readyState = WebSocket.CONNECTING;
    #id = Math.random().toString(36).slice(2);
    #sending = Promise.resolve();

    constructor(url) {
      super();
      sockets.set(this.#id, this);
      this.#post("open", url.slice(SOCKETS.length));
    }

    send(blob) {
      // Blobs are read asynchronously. Chaining the reads keeps them in order.
      this.#sending = this.#sending.then(async () => {
        const bytes = new Uint8Array(await blob.arrayBuffer());
        this.#post("send", Array.from(bytes, (byte) => String.fromCharCode(byte)).join(""));
      });
    }

    close() {
      this.readyState = WebSocket.CLOSING;
      this.#sending.then(() => this.#post("close"));
    }

    receive(type, payload) {
      if (type === "open") {
        this.readyState = WebSocket.OPEN;
        this.dispatchEvent(new Event("open"));
      } else if (type === "data") {
        const bytes = Uint8Array.from(payload, (char) => char.charCodeAt(0));
        this.dispatchEvent(new MessageEvent("message", { data: bytes.buffer }));
      } else if (type === "close") {
        this.readyState = WebSocket.CLOSED;
        sockets.delete(this.#id);
        this.dispatchEvent(new CloseEvent("close", { wasClean: true }));
      }
    }

    #post(type, payload = "") {
      app.postMessage(`${type} ${this.#id} ${payload}`);
    }
  }

  app.onmessage = ({ data }) => {
    const [, type, id, payload] = data.match(/^(\S+) (\S+) (.*)$/s);
    sockets.get(id)?.receive(type, payload);
  };
  window.addEventListener("pagehide", () => sockets.forEach((socket) => socket.close()));

  const findPlayer = () => document.querySelector("ruffle-embed, ruffle-object");
  const findCanvas = () => findPlayer()?.shadowRoot.querySelector("canvas");

  function setVolume(volume) {
    const player = findPlayer()?.ruffle();
    if (player) player.volume = volume;
  }

  /** Called by the app when it goes to the background, or comes back from there. */
  let mouseTimer = null;
  window.flashBackground = (value) => {
    if (value === inBackground) return;
    inBackground = value;
    document.dispatchEvent(new Event("visibilitychange"));
    setVolume(value ? 0 : 1);
    clearInterval(mouseTimer);
    if (value) mouseTimer = setInterval(moveMouse, 60_000);
  };
  // The app can be left before there is anything to mute.
  document.addEventListener("loadedmetadata", () => inBackground && setVolume(0), true);

  /**
   * The game disconnects players who haven't moved the mouse for ten minutes, which those in another app can't do. This
   * moves it back and forth, too far away from the game to point at anything.
   */
  let mouseX = 0;
  function moveMouse() {
    mouseX = mouseX === -10_000 ? -20_000 : -10_000;
    findCanvas()?.dispatchEvent(new PointerEvent("pointermove", { clientX: mouseX, clientY: -10_000 }));
  }

  /** Called by the app when it shows a mouse pointer of its own, or no longer does so. */
  let hasMouse = false;
  window.flashMouse = (value) => {
    hasMouse = value;
    if (!value) findCanvas()?.dispatchEvent(new PointerEvent("pointerleave"));
  };
  window.addEventListener("pointerdown", (event) => {
    if (!hasMouse || event.pointerType !== "touch") return;
    // That mouse clicks with touches. When one ends, Ruffle would take it for the mouse leaving.
    const root = event.composedPath()[0].getRootNode();
    root.addEventListener("pointerleave", (leave) => leave.stopImmediatePropagation(), { capture: true, once: true });
  }, true);

  /** How much time frames have taken in total, and how long it took until the last touch or click led to a new one. */
  let frameTime = 0;
  let reactionTime = null;
  let touch = null;
  const performanceOf = (player) => player?.ruffle().performance;
  for (const type of ["pointerdown", "pointerup"]) {
    window.addEventListener(type, ({ timeStamp }) => {
      touch = { timeStamp, framesDrawn: performanceOf(findPlayer())?.framesDrawn };
    }, true);
  }

  /** Called by the app while it shows how well the content runs. */
  window.flashPerformance = () => {
    const figures = performanceOf(findPlayer());
    return figures ? { ...figures, time: performance.now(), frameTime, reactionTime } : null;
  };

  const requestFrame = window.requestAnimationFrame.bind(window);
  window.requestAnimationFrame = (callback) =>
    requestFrame((time) => {
      // Browsers go on with the next frame ahead of what has arrived while a script ran for long. But the game gives up on
      // a connection that it doesn't hear of within ten seconds, even if that has long been open.
      if (wasBusy) setTimeout(() => runFrame(callback, performance.now()));
      else runFrame(callback, time);
    });

  let wasBusy = false;
  function runFrame(callback, time) {
    const start = performance.now();
    // After a script that ran for long, browsers first pass on the time from before it. When Ruffle gets the right time with
    // the next frame, timers that it has started in between would all be due at once.
    callback(start - time > 100 ? start : time);
    const end = performance.now();
    wasBusy = end - start > 200;
    frameTime += end - start;
    if (touch && performanceOf(findPlayer())?.framesDrawn !== touch.framesDrawn) {
      reactionTime = end - touch.timeStamp;
      touch = null;
    }
  }

  // Ruffle looks for its .wasm files next to `document.currentScript`, which injected scripts don't have.
  const script = document.createElement("script");
  script.src = RUFFLE + "ruffle.js";
  Object.defineProperty(document, "currentScript", { value: script, configurable: true });
  try {
    ((WebSocket) => {
      /* ruffle.js */
    })(function (url) {
      return url.startsWith(SOCKETS) ? new FlashSocket(url) : new window.WebSocket(url);
    });
  } finally {
    delete document.currentScript;
  }
})();
