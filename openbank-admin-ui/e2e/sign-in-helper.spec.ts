// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import { expect, test } from './helpers/test'
import { signInWithRoles } from './helpers/auth'

test('signing in again after a page has loaded is refused, not raced', async ({ page, context, baseURL }) => {
  await signInWithRoles(context, baseURL!, ['ROLE_OPERATOR'])
  await page.goto('/privacy')
  await expect(signInWithRoles(context, baseURL!, ['ROLE_CREDIT_RISK'])).rejects.toThrow(/separate test/)
})
