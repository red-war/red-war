// Makes Tencent's page for paying, which is made for the windows of computers, usable on phones.
"use strict";
(() => {
  if (window.parent !== window) return;

  // The screen is wider than those windows, but not as high. Without this, the page's dialog would be cut off.
  const size = document.createElement("meta");
  size.name = "viewport";
  size.content = "width=/* width */";
  document.documentElement.append(size);

  // Buying Q coins on the way would need the same codes that phones are refused. There's another page for phones, which the app opens.
  const timer = setInterval(() => {
    const pay = window.midas && midas.minipay;
    if (!pay || !pay.recharge) return;
    clearInterval(timer);
    pay.recharge = () => {
      // The page only looks at the balance while it loads
      window.onCoinsClosed = () => location.reload();
      location.href = "/* coins */";
      return { close() {} };
    };
  }, 100);
})();
