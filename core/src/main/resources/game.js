// Leaves the Flash content of the game's page to the program that shows the page, which has it on top of that. The rest of the
// page still does its part: it has the content's variables, functions that the content calls, and dialogs. Only those for paying are
// somewhere else.
//
// This also has to run in browsers from 2017, which don't know "?." for example.
"use strict";
(() => {
  if (window.parent !== window) return;
  const app = window.nativeGame;

  /** The content. Browsers without Flash Player show nothing in its place. */
  let element = null;

  function find() {
    const found = document.querySelector("embed[src*='.swf'][flashvars]");
    if (!found || found === element) return;
    element = found;
    const name = found.getAttribute("name") || found.id;
    const size = (attribute) => parseInt(found.getAttribute(attribute)) || 0;
    // Scripts of the page call the content by this name. An object around it would have the same.
    const outer = found.parentElement.closest("object");
    if (outer) outer.removeAttribute("id");
    found.id = name;
    send("movie", {
      url: found.src, variables: found.getAttribute("flashvars"), name, page: document.baseURI,
      width: size("width") || 950, height: size("height") || 730,
    });
  }

  /** What the app hasn't got yet, if the browser can't pass it on. */
  let messages = [];

  function send(type, message) {
    const text = JSON.stringify(Object.assign({ type }, message));
    if (app) app.postMessage(text);
    else messages.push(text);
  }

  window.takeGameMessages = () => {
    const taken = messages;
    messages = [];
    return taken;
  };

  /** Called by the app once the content can be called by this name. */
  window.onGameCallback = (name) => {
    element[name] = (...args) => send("call", { name, args: JSON.stringify(args) });
  };

  /** Whether the page has hidden its content, or has a dialog in front of it. The app then shows the page instead. */
  function isCovered() {
    const { left, top, right, bottom } = element.getBoundingClientRect();
    const x = [Math.max(left, 0), Math.min(right, window.innerWidth)];
    const y = [Math.max(top, 0), Math.min(bottom, window.innerHeight)];
    if (x[1] - x[0] < 10 || y[1] - y[0] < 10) return true;
    // Dialogs are near the middle. In front of the edges, there can be things that were hidden behind Flash content.
    return [[0.5, 0.5], [0.4, 0.4], [0.6, 0.6]].some(([across, down]) => {
      const hit = document.elementFromPoint(x[0] + (x[1] - x[0]) * across, y[0] + (y[1] - y[0]) * down);
      return hit && !hit.contains(element) && !element.contains(hit);
    });
  }

  /**
   * On QQ Games, players pay in dialogs of the page around this one. That one isn't there, so the app opens pages of Tencent's instead that
   * do the same on their own. They are made for computers and need at least this much room. For some, there's another one for phones.
   */
  function payElsewhere() {
    const api = window.GameAPI;
    if (!api || api.paysElsewhere) return;
    api.paysElsewhere = true;
    const login = new URLSearchParams(location.search);
    const address = (path, values) =>
      "https://pay.qq.com/" + path + "?" + Object.keys(values).map((name) => name + "=" + encodeURIComponent(values[name])).join("&");
    api.BuyBox.show = (appid, goodstokenurl, sandbox) => send("pay", {
      url: address("midas/minipay_v2/views/cpay/cpay-proxy.shtml", {
        buyType: "goods", appid, goodstokenurl, sandbox, pf: login.get("pf"), timestamp: Date.now(),
        openid: login.get("openid"), openkey: login.get("openkey"), session_id: "openid", session_type: "openkey",
      }),
      width: 740, height: 620,
    });
    // Blue diamonds belong to the player and not to the game, so it's the browser that has to know who they are
    api.NewOpenGameVIPService.show = (appid, onClose, aid) => send("pay", {
      url: address("ipay/index.shtml", { c: "xxqgame", aid }), width: 1060, height: 700,
      phoneUrl: address("h5/index.shtml", { m: "buy", c: "xxqgame", aid }),
    });
  }

  let wasCovered = false;
  let changes = 0;
  setInterval(() => {
    payElsewhere();
    find();
    if (!element) return;
    // Pages can be about to move things around.
    changes = isCovered() === wasCovered ? 0 : changes + 1;
    if (changes < 2) return;
    changes = 0;
    wasCovered = !wasCovered;
    send("covered", { covered: wasCovered });
  }, 200);
  document.addEventListener("DOMContentLoaded", find);
})();
