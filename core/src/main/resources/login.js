// QQ Games asks browsers without Flash Player to go elsewhere, instead of letting players log in and opening the game. Nothing here needs
// that, so this says that it's there.
"use strict";
(() => {
  const plugin = { name: "Shockwave Flash", description: "Shockwave Flash 32.0 r0", filename: "pepflashplayer.dll", length: 1 };
  const type = { type: "application/x-shockwave-flash", suffixes: "swf", description: "Shockwave Flash", enabledPlugin: plugin };
  try {
    if (!navigator.plugins[plugin.name]) Object.defineProperty(navigator.plugins, plugin.name, { value: plugin });
    if (!navigator.mimeTypes[type.type]) Object.defineProperty(navigator.mimeTypes, type.type, { value: type });
  } catch (e) {
    console.warn(e);
  }
})();
