import "@testing-library/jest-dom/vitest";
import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";

// Sur Node >= 26, les getters natifs `localStorage`/`sessionStorage` de Node
// sont detectes par populateGlobal de Vitest 3 et masquent ceux de jsdom.
// On re-expose les stockages de la fenetre jsdom sur le global de test afin
// que window.localStorage / window.sessionStorage restent disponibles.
type JsdomGlobal = typeof globalThis & {
  jsdom?: { window: Window & typeof globalThis };
};
const jsdomWindow = (globalThis as JsdomGlobal).jsdom?.window;
if (jsdomWindow) {
  Object.defineProperty(globalThis, "localStorage", {
    configurable: true,
    get: () => jsdomWindow.localStorage,
  });
  Object.defineProperty(globalThis, "sessionStorage", {
    configurable: true,
    get: () => jsdomWindow.sessionStorage,
  });
}

afterEach(() => {
  cleanup();
  window.sessionStorage.clear();
});
