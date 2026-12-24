// SPDX-License-Identifier: Apache-2.0

// Must be imported before '@excalidraw/excalidraw', which reads this global when it registers its
// fonts. The files come from scripts/copy-excalidraw-fonts.mjs.
declare global {
  interface Window {
    EXCALIDRAW_ASSET_PATH?: string | string[]
  }
}

if (typeof window !== 'undefined') window.EXCALIDRAW_ASSET_PATH = '/excalidraw/'

export {}
