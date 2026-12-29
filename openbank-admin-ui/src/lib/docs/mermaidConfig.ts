// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/**
 * The single mermaid config shared by every diagram renderer in the console
 * (`MermaidEnhancer` for docs pages, `Mermaid` for ProcessView).
 *
 * Use native SVG labels. The SVG sanitizer removes foreignObject and all its
 * children, including any label rendered as HTML. Mermaid 13 emits native
 * flowchart text by default. Keep the explicit setting for other renderers
 * and verify the sanitized result in mermaid-labels.test.ts.
 */
export const MERMAID_CONFIG = {
  startOnLoad: false,
  theme: 'neutral',
  fontFamily: 'inherit',
  htmlLabels: false,
  flowchart: { useMaxWidth: true },
  sequence: { useMaxWidth: true },
} as const
