// SPDX-License-Identifier: Apache-2.0
import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { GET as proxyRead } from '@/app/api/svc/[service]/[...path]/route'

type Context = { params: Promise<{ partyId: string }> }
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const headers = { 'Cache-Control': 'private, no-store' }

const failure = (status: number) => NextResponse.json({ available: false }, { status, headers })

// Forward the session through the existing service proxy. No incoming bearer, query, operator
// override or caller-supplied service name may be mixed into this two-service read.
async function read(service: string, path: string[]) {
  const request = new NextRequest('https://admin.invalid/api/svc/' + service + '/' + path.join('/'))
  return proxyRead(request, { params: Promise.resolve({ service, path }) })
}

export async function GET(_request: NextRequest, { params }: Context) {
  const session = await auth()
  if (!session?.user || session.user.error || !session.user.accessToken) return failure(401)
  const roles = session.user.roles ?? []
  if (!hasPermission(roles, 'parties:view-detail') || !hasPermission(roles, 'factoring:company')) return failure(403)
  const { partyId } = await params
  if (!uuid.test(partyId)) return failure(400)
  try {
    const party = await read('party-service', ['api', 'v1', 'parties', partyId])
    if (!party.ok) return failure(party.status)
    const evidence = await party.json()
    if (evidence?.id !== partyId || !['COMPANY', 'SOLE_TRADER'].includes(evidence.partyType) || evidence.mergedIntoPartyId) {
      return failure(403)
    }
    const result = await read('factoring-service', ['api', 'v1', 'factoring', 'companies', partyId])
    if (!result.ok) return failure(result.status)
    const usage = await result.json()
    if (usage?.partyId !== partyId || usage.facility === undefined || usage.debtor === undefined) return failure(502)
    const { facility, debtor } = usage
    return NextResponse.json({
      partyId,
      facility: facility === null ? null : { id: facility.id, creditLimit: facility.creditLimit, used: facility.used },
      debtor: debtor === null ? null : { debtorIco: debtor.debtorIco, creditLimit: debtor.creditLimit, used: debtor.used },
    }, { headers })
  } catch {
    return failure(502)
  }
}
