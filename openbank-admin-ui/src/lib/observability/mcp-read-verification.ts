// SPDX-License-Identifier: Apache-2.0
import { prometheusBase, query, type PromVector } from './mcp-prometheus'

const namespace = 'mcp-synthetic-sandbox'
const runner = 'mcp-synthetic-runner'
const job = `namespace="${namespace}",cronjob="${runner}"`
// Only jobs rendered for a balance read followed by revocation can attest to this check.
const joinJob = ' and on(namespace,job_name) '
const readJobs = `kube_job_owner{namespace="${namespace}",owner_kind="CronJob",owner_name="${runner}",owner_is_controller="true"}` +
  joinJob + `kube_job_labels{namespace="${namespace}",label_openbank_tech_mcp_journey="read-revoke"}`
const inputs = {
  identity: 'mcp-synthetic-fixture',
  trust: 'mcp-synthetic-read-issuer-client-trust',
  realm: 'sandbox-keycloak-realm-import',
} as const

type Availability = 'ready' | 'pending' | 'unknown'
export interface ReadVerification {
  schedule: 'paused' | 'enabled' | 'unknown'
  lastSuccess: string | null
  run: 'no-success-recorded' | 'succeeded' | 'failed' | 'unknown'
  inputs: Record<keyof typeof inputs, Availability>
}

function one(vector: PromVector | null): number | undefined {
  return vector?.length === 1 ? Number(vector[0].value[1]) : undefined
}

function readiness(vector: PromVector | null, name: string): Availability {
  const value = one(vector?.filter(sample => sample.metric.name === name) ?? null)
  return value === 1 ? 'ready' : value === 0 ? 'pending' : 'unknown'
}

export async function readVerification(): Promise<ReadVerification> {
  const base = prometheusBase()
  const [schedule, success, failure, prerequisites] = await Promise.all([
    query(base, `max(kube_cronjob_spec_suspend{${job}})`),
    query(base, `max(kube_job_status_completion_time{namespace="${namespace}"}${joinJob}${readJobs})`),
    // Count only a terminal failure owned by this CronJob. A restarted container may still succeed.
    query(base, `max(kube_job_created{namespace="${namespace}"} and on(namespace,job_name) ` +
      `(kube_job_failed{namespace="${namespace}",condition="true"} == 1) and on(namespace,job_name) ` +
      `${readJobs})`),
    query(base, `min by (name) (externalsecret_status_condition{namespace="${namespace}",` +
      `name=~"${Object.values(inputs).join('|')}",condition="Ready",status="True"})`),
  ])
  const suspended = one(schedule)
  const last = one(success)
  const failed = one(failure)
  const recorded = last !== undefined && last > 0 ? new Date(last * 1000) : null
  const lastSuccess = recorded && Number.isFinite(recorded.getTime()) ? recorded.toISOString() : null
  let run: ReadVerification['run'] = 'unknown'
  if ((suspended === 0 || suspended === 1) && success !== null && failure !== null) {
    if (failed !== undefined && failed > (last ?? 0)) run = 'failed'
    else if (lastSuccess) run = 'succeeded'
    else if (!success.length || last === 0) run = 'no-success-recorded'
  }
  return {
    schedule: suspended === 1 ? 'paused' : suspended === 0 ? 'enabled' : 'unknown',
    run, lastSuccess,
    inputs: {
      identity: readiness(prerequisites, inputs.identity),
      trust: readiness(prerequisites, inputs.trust),
      realm: readiness(prerequisites, inputs.realm),
    },
  }
}
