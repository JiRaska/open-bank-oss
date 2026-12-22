// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

const generator = fileURLToPath(new URL('./generate-cluster-topology.mjs', import.meta.url))
const policy = `apiVersion: policies.kyverno.io/v1
kind: ImageValidatingPolicy
metadata:
  name: verify-openbank-image-sbom-attestation-cel
spec:
  validationActions: [Deny]
  attestations:
    - name: cyclonedx
      intoto:
        type: https://cyclonedx.org/bom
  validations:
    - expression: verifyImageSignatures(image, [attestors.kms]) > 0
    - expression: verifyAttestationSignatures(image, attestations.cyclonedx, [attestors.kms]) > 0
    - expression: extractPayload(image, attestations.cyclonedx).?predicate.bomFormat.orValue('') == 'CycloneDX'
`

function imageClaims(snapshot) {
  return [
    snapshot.securityLayers.find((layer) => layer.id === 'image').summary,
    snapshot.imageAnatomy.steps.find((step) => step.id === 'verify').detail,
    snapshot.planVsReality.find((row) => row.item.en === 'Image signing').reality,
  ]
}

test('image verification follows the specified policy, including Audit and absent states', () => {
  const root = mkdtempSync(path.join(tmpdir(), 'cluster-topology-policy-'))
  try {
    const policyDir = path.join(root, 'openbank-infra/gitops/components/kyverno')
    const policyFile = path.join(policyDir, 'cel-image-validating-sbom-attestation.yaml')
    const out = path.join(root, 'cluster-topology.json')
    mkdirSync(policyDir, { recursive: true })
    const run = () => {
      execFileSync(process.execPath, [generator, '--repo', root, '--out', out])
      return JSON.parse(readFileSync(out, 'utf8'))
    }
    writeFileSync(policyFile, policy)
    const deny = run()
    for (const claim of imageClaims(deny)) {
      for (const language of ['cs', 'en']) assert.match(claim[language], /validationActions: Deny/)
      assert.match(claim.en, /KMS signature, signed CycloneDX SBOM/)
      assert.match(claim.en, /does not verify admission state in the cluster/)
    }
    writeFileSync(policyFile, policy.replace('[Deny]', '\n    - Audit'))
    const audit = run()
    for (const claim of imageClaims(audit)) {
      assert.match(claim.en, /validationActions: Audit/)
      assert.doesNotMatch(claim.en, /validationActions: Deny/)
    }
    assert.notEqual(audit.inputFingerprint, deny.inputFingerprint)
    // CRLF YAML documents must keep metadata and spec from separate policies apart.
    const other = policy.replace('verify-openbank-image-sbom-attestation-cel', 'unrelated-policy').replace('[Deny]', '[Audit]')
    writeFileSync(policyFile, `${policy}---\n${other}`.replaceAll('\n', '\r\n'))
    const crlf = run()
    assert.equal(crlf.inputFingerprint, deny.inputFingerprint)

    // Same filename and kind, but a different policy must not supply the claim.
    writeFileSync(policyFile, policy.replace('verify-openbank-image-sbom-attestation-cel', 'unrelated-policy'))
    const unrelated = run()
    rmSync(policyFile)
    const absent = run()
    for (const claim of imageClaims(absent)) {
      assert.match(claim.en, /specific ImageValidatingPolicy was not found in GitOps/)
      assert.doesNotMatch(claim.en, /validationActions: Deny|validationActions: Audit|Declared checks:/)
    }
    assert.notEqual(absent.inputFingerprint, audit.inputFingerprint)
    assert.equal(unrelated.inputFingerprint, absent.inputFingerprint)
    // Long whitespace and many indented near-matches must not trigger regex
    // backtracking or let a nested/incorrect name create a policy claim.
    const hostileMetadata = Array.from({ length: 10_000 }, () => ' '.repeat(64) + 'name: verify-openbank-image-sbom-attestation-cel').join('\n')
    writeFileSync(policyFile, policy.replace('  name: verify-openbank-image-sbom-attestation-cel', `  labels:\n${hostileMetadata}`))
    execFileSync(process.execPath, [generator, '--repo', root, '--out', out], { timeout: 10_000 })
    const hostile = JSON.parse(readFileSync(out, 'utf8'))
    assert.equal(hostile.inputFingerprint, absent.inputFingerprint)

  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})
