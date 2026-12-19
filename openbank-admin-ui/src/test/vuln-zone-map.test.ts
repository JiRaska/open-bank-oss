// @vitest-environment node
// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Runs the script of the vuln-zones CronJob and reads its output with the admin-ui parser (ADR-0408).

import { execFileSync } from 'child_process'
import { readFileSync } from 'fs'
import { parseAllDocuments } from 'yaml'
import { describe, expect, it } from 'vitest'
import { parseZoneIndex, publicWorkloads } from '@/lib/security/vulnZones'

const data = parseAllDocuments(readFileSync('../openbank-infra/gitops/components/infra-vuln-scanner/vuln-zones.yaml', 'utf8'))
  .map(d => d.toJS()).find(d => d.metadata.name === 'vuln-zones-script').data as Record<string, string>
const KINDS = ['pods', 'services', 'namespaces', 'replicasets', 'statefulsets', 'daemonsets', 'jobs', 'netpols', 'ingresses', 'httproutes', 'grpcroutes', 'tcproutes', 'tlsroutes', 'policies', 'scaled']
type Obj = Record<string, unknown>
const NOW = '2026-12-19T00:00:00Z'

function build(cluster: Record<string, Obj[]>, audience: Record<string, string> = {}) {
  const all = Object.fromEntries(KINDS.map(k => [k, cluster[k] ?? []]))
  const out = execFileSync('python3', ['-c', `${data['build.py'].split('if __name__')[0]}\nc, a = json.load(sys.stdin)\nprint(json.dumps(build(c, a, "${NOW}")))`],
    { input: JSON.stringify([all, audience]), stdio: ['pipe', 'pipe', 'ignore'] }).toString()
  const [index, lost] = JSON.parse(out) as [unknown, string[]]
  return { ...parseZoneIndex(JSON.stringify(index), Date.parse(NOW))!, lost }
}

const meta = (name: string, namespace = 'a', rest: Obj = {}) => ({ metadata: { name, namespace, ...rest } })
const rs = (app: string, { ns = 'a', hash = '5d9f7c8b6d', replicas = 1, labels = {}, spec = {}, annotations = {} } = {}) =>
  ({ ...meta(`${app}-${hash}`, ns, { annotations }), spec: { replicas, template: { metadata: { labels: { app, ...labels } }, spec } } })
const svc = (name: string, { ns = 'a', type = 'ClusterIP', selector = { app: name } as Obj, ...rest } = {}) => ({ ...meta(name, ns), spec: { type, selector, ...rest } })
const route = (name: string, backend = name, ns = 'a') => ({ ...meta(name, ns), spec: { rules: [{ backendRefs: [{ name: backend }] }] } })
const policy = (app: string, ingress: Obj[], ns = 'a') => ({ ...meta(`p-${app}`, ns), spec: { podSelector: { matchLabels: { app } }, policyTypes: ['Ingress'], ingress } })
const gate = (target: Obj) => ({ ...meta('gate'), spec: { extAuth: {}, targetRefs: [{ kind: 'HTTPRoute', ...target }] } })
const namespaces = [{ metadata: { name: 'a' } }, { metadata: { name: 'b', labels: { team: 'b' } } }]
const web = { namespaces, replicasets: [rs('web')], services: [svc('web')], httproutes: [route('web')] }
const zoneOf = (cluster: Record<string, Obj[]>, key: string) =>
  build(Object.fromEntries([...new Set([...Object.keys(web), ...Object.keys(cluster)])].map(k => [k, [...((web as Record<string, Obj[]>)[k] ?? []), ...(cluster[k] ?? [])]]))).zones[key]

describe('zone map job', () => {
  it('a sign-in counts only when it covers every public door', () => {
    const tool = { replicasets: [rs('tool')], services: [svc('tool')], httproutes: [route('tool')] }
    const key = 'a/ReplicaSet/tool'
    expect(zoneOf(tool, key)).toBe('internet')
    expect(zoneOf({ ...tool, policies: [gate({ name: 'tool' })] }, key)).toBe('staff')
    expect(zoneOf({ ...tool, policies: [gate({ name: 'tool', sectionName: 'admin' })] }, key)).toBe('internet')
    expect(zoneOf({ ...tool, policies: [gate({ name: 'tool', kind: 'Gateway' })] }, key)).toBe('internet')
    expect(zoneOf({ ...tool, policies: [gate({ name: 'tool' })], httproutes: [route('tool'), route('side', 'tool')] }, key)).toBe('internet')
    expect(zoneOf({ ...tool, policies: [gate({ name: 'tool' })], httproutes: [route('side', 'tool'), route('tool')] }, key)).toBe('internet')
  })

  it('ingresses and load balancers are public doors too', () => {
    const app = { replicasets: [rs('old')] }
    const ingress = (annotations: Obj) => ({ ...meta('old', 'a', { annotations }), spec: { rules: [{ http: { paths: [{ backend: { service: { name: 'old' } } }] } }] } })
    expect(zoneOf({ ...app, services: [svc('old')], ingresses: [ingress({})] }, 'a/ReplicaSet/old')).toBe('internet')
    expect(zoneOf({ ...app, services: [svc('old')], ingresses: [ingress({ 'nginx.ingress.kubernetes.io/auth-url': 'x' })] }, 'a/ReplicaSet/old')).toBe('staff')
    expect(zoneOf({ ...app, services: [svc('old', { type: 'LoadBalancer' })] }, 'a/ReplicaSet/old')).toBe('internet')
  })

  it('vault needs a policy that lets no public workload in', () => {
    const at = (netpols: Obj[], spec = {}) => zoneOf({ replicasets: [rs('db', { spec })], netpols }, 'a/ReplicaSet/db')
    const from = (...peers: Obj[]) => [policy('db', [{ from: peers }])]
    expect(at([])).toBe('inside')
    expect(at([policy('db', [])])).toBe('vault')
    expect(at([policy('db', [{}])])).toBe('inside')
    expect(at(from({ podSelector: { matchLabels: { app: 'web' } } }))).toBe('inside')
    expect(at(from({ podSelector: { matchLabels: { app: 'other' } } }))).toBe('vault')
    expect(at(from({ namespaceSelector: { matchLabels: { team: 'b' } } }))).toBe('vault')
    expect(at(from({ namespaceSelector: {} }))).toBe('inside')
    // In a namespace with no public workload, so only the address range can let anyone in.
    expect(zoneOf({ replicasets: [rs('db', { ns: 'b' })], netpols: [policy('db', [{ from: [{ ipBlock: { cidr: '10.0.0.0/8' } }] }], 'b')] }, 'b/ReplicaSet/db')).toBe('inside')
    expect(at([policy('db', [])], { hostNetwork: true })).toBe('inside')
  })

  it('a public service stays public while it is scaled to zero or rolled to another revision', () => {
    const pinned = [svc('pay', { selector: { app: 'pay', 'rollouts-pod-template-hash': 'new' } })]
    const old = rs('pay', { hash: '6ffdb54599', replicas: 0, labels: { 'rollouts-pod-template-hash': 'old' } })
    expect(zoneOf({ replicasets: [old], services: pinned, httproutes: [route('pay')] }, 'a/ReplicaSet/pay')).toBe('internet')
    const keda = { services: [svc('lazy', { type: 'ExternalName', selector: undefined, externalName: 'proxy.keda.svc.cluster.local' }), svc('lazy-app', { selector: { app: 'lazy' } })],
      scaled: [{ ...meta('lazy'), spec: { hosts: ['lazy.a.svc'], scaleTargetRef: { service: 'lazy-app' } } }] }
    expect(zoneOf({ ...keda, replicasets: [rs('lazy', { replicas: 0 })], httproutes: [route('lazy')] }, 'a/ReplicaSet/lazy')).toBe('internet')
  })

  it('the newest revision decides, not one left over from before', () => {
    const revision = (n: string) => ({ 'deployment.kubernetes.io/revision': n })
    const sets = [rs('x', { hash: 'aaaaaaaaaa', replicas: 0, labels: { role: 'old' }, annotations: revision('9') }), rs('x', { hash: 'bbbbbbbbbb', annotations: revision('10') })]
    for (const replicasets of [sets, [...sets].reverse()]) {
      expect(zoneOf({ replicasets, services: [svc('x', { selector: { role: 'old' } })], httproutes: [route('x')] }, 'a/ReplicaSet/x')).toBe('inside')
    }
  })

  it('names every kind the findings use and leaves out CronJob runs', () => {
    const owner = (kind: string) => ({ ownerReferences: [{ controller: true, kind }] })
    const tpl = { template: { spec: {} } }
    const { zones } = build({ ...web, pods: [{ ...meta('db-1', 'a', owner('Cluster')), spec: {} }, { ...meta('web-5d9f7c8b6d-x', 'a', owner('ReplicaSet')), spec: {} }],
      statefulsets: [{ ...meta('s'), spec: tpl }], daemonsets: [{ ...meta('d'), spec: tpl }], jobs: [{ ...meta('once'), spec: tpl }, { ...meta('tick-29960605', 'a', owner('CronJob')), spec: tpl }] })
    expect(Object.keys(zones).sort()).toEqual(['a/DaemonSet/d', 'a/Job/once', 'a/Pod/db', 'a/ReplicaSet/web', 'a/StatefulSet/s'])
  })

  it('refuses a map without a public zone and reports a route that leads nowhere', () => {
    expect(() => build({ namespaces, replicasets: [rs('web')] })).toThrow()
    expect(build({ ...web, httproutes: [route('web'), route('gone')] }).lost).toEqual(['a/gone'])
  })

  it('assigns an audience only to public workloads on the list', () => {
    const ix = build({ ...web, replicasets: [rs('web'), rs('new'), rs('db')], services: [svc('web'), svc('new')], httproutes: [route('web'), route('new')] }, { 'a/web': 'customer', 'a/db': 'tool' })
    expect(ix.audience).toEqual({ 'a/ReplicaSet/web': 'customer' })
    expect(publicWorkloads(ix).sort()).toEqual(['a/new', 'a/web'])
    expect(Object.keys(JSON.parse(data['audience.json'])).sort()).toEqual(['customer', 'edge', 'tool'])
  })
})
