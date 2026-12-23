// SPDX-License-Identifier: Apache-2.0
//
// Copies Excalidraw's fonts into public/ so the sketch editor loads them from our own origin.
// Without this it falls back to a public CDN, which the console CSP (font-src 'self') blocks.
// Output is derived from node_modules and gitignored.
//
// Xiaolai is skipped: 12 MB of CJK glyphs, while every other family together is under 0.5 MB.
import { cpSync, existsSync, readdirSync, rmSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const SKIPPED_FAMILIES = new Set(['Xiaolai'])
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const source = path.join(root, 'node_modules/@excalidraw/excalidraw/dist/prod/fonts')
const target = path.join(root, 'public/excalidraw/fonts')

if (!existsSync(source)) {
  console.error(`copy-excalidraw-fonts: ${source} not found; run npm ci first`)
  process.exit(1)
}

rmSync(target, { recursive: true, force: true })
const families = readdirSync(source).filter(family => !SKIPPED_FAMILIES.has(family))
for (const family of families) {
  cpSync(path.join(source, family), path.join(target, family), { recursive: true })
}
console.log(`copy-excalidraw-fonts: ${families.length} families -> public/excalidraw/fonts`)
