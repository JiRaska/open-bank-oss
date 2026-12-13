// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'fs'
import path from 'path'

const page = (name: string) => readFileSync(path.resolve(__dirname, `../app/${name}`), 'utf8')
const notificationPage = () => readFileSync(path.resolve(__dirname, '../components/notifications/NotificationsPage.tsx'), 'utf8')

describe('oversight form accessibility contract', () => {
  it('names operator decision and investigation inputs', () => {
    expect(notificationPage()).toContain("aria-label={t('ID schválení notifikace'")
    expect(page('approvals/page.tsx')).toContain("aria-label={t('Důvod rozhodnutí návrhu'")
    expect(page('system/agent/page.tsx')).toContain('aria-label={t(`${name} parametr`')
    expect(page('iaops/IAOpsDashboard.tsx')).toContain("aria-label={t('Popis alertu pro RCA'")
  })
})
