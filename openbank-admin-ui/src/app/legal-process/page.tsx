// SPDX-License-Identifier: Apache-2.0

import { redirect } from 'next/navigation'

/** The legal area has no overview yet; its only live queue is the inbox. */
export default function LegalProcessIndex() {
  redirect('/legal-process/inbox')
}
