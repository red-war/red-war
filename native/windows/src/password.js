// Has QQ's page for logging in remember the password, if the player wants that. The window around the page takes care of it, see
// `password.rs`, and nothing is read before they have ticked the box. Should the page look different one day, they can still log in there.
"use strict";
(() => {
  const host = window.chrome?.webview;
  if (location.hostname !== "xui.ptlogin2.qq.com" || !host) return;

  // How often to look whether everything is still filled in, and until when. The page could be setting itself up in the meantime.
  const INTERVAL = 200;
  const FILLING_TIME = 10_000;
  const find = (id) => document.getElementById(id);

  // The page only takes notice of a new text along with these
  const put = (field, text) => {
    field.value = text;
    for (const type of ["change", "paste"]) field.dispatchEvent(new Event(type));
  };

  const addBox = (button, isOn) => {
    const box = document.createElement("input");
    box.type = "checkbox";
    box.id = "remember_password";
    box.checked = isOn;
    box.style.cssText = "margin:0 5px 0 0;vertical-align:-2px";
    box.addEventListener("change", () => host.postMessage({ type: "remember", on: box.checked }));
    const label = document.createElement("label");
    label.title = "加密后只保存在这台电脑上，取消勾选就会删掉";
    label.style.cssText = "position:absolute;top:46px;left:0;font-size:12px;color:#666;white-space:nowrap;cursor:pointer";
    label.append(box, "记住密码，下次自动填好");
    // It moves along with the button when the page needs room for a message
    (button.closest(".submit") ?? button.form).append(label);
    return box;
  };

  const begin = ({ on, login }) => {
    const [user, password, button] = [find("u"), find("p"), find("login_button")];
    if (!user || !password || !button?.form) return;
    const box = addBox(button, on);

    // Whether the player has begun to do something themselves
    let isUsed = false;
    for (const type of ["keydown", "paste"]) button.form.addEventListener(type, (event) => (isUsed ||= event.isTrusted));

    // This comes before what the page does about it. The Enter key also clicks on the button.
    window.addEventListener("click", ({ target }) => {
      const isSubmitted = button.contains(target);
      // They could be about to log in as somebody else there, without a password
      if (!isSubmitted && !target.closest?.("#switcher_qlogin")) return;
      isUsed = true;
      const typed = isSubmitted && box.checked && password.value ? { user: user.value.trim(), password: password.value } : null;
      host.postMessage({ type: "typed", login: typed });
    }, true);

    if (!login) return;
    const end = Date.now() + FILLING_TIME;
    const timer = setInterval(() => {
      if (isUsed || Date.now() > end) return clearInterval(timer);
      // At first, there's only a code to scan
      if (!password.offsetParent) return find("switcher_plogin")?.click();
      if (password.value === login.password) return;
      put(user, login.user);
      put(password, login.password);
    }, INTERVAL);
  };

  host.addEventListener("message", ({ data }) => begin(data), { once: true });
  document.addEventListener("DOMContentLoaded", () => host.postMessage({ type: "ready" }));
})();
