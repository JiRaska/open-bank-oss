# Scoped EKS add-on and node-image maintenance

Use this exceptional procedure when the substrate root has unrelated pending changes.
The normal substrate workflow replans and applies the entire root, so do not dispatch it
until every change in its current plan is acceptable. Merge and review the maintenance
PR before applying; do not use a plan made from an unmerged commit.

1. Confirm the cluster and node group are healthy, the maintenance window is open,
   the bootstrap pool has capacity to replace a node, and workloads can tolerate
   an eviction. Check the actual pods on both bootstrap nodes, their PDBs, replica
   health, spare capacity, and storage/network health. Single-replica controllers
   and services can briefly become unavailable. Stop if health or capacity is degraded.
2. In `openbank-infra/aws/envs/sandbox-substrate`, initialize the backend and fetch
   the live enabled control-plane logging types. Pass those exact types through
   `eks_cluster_log_types` for this maintenance only; audit logging must be enabled.
   Do not save an override in a `.tfvars` file or change the default. If logging
   differs from the intended preservation set, stop and investigate.
3. Plan and review **one** add-on at a time in this order: VPC CNI, kube-proxy,
   CoreDNS, Pod Identity, EBS CSI, node monitoring. Use its resource address as
   `-target`, preserve live logging with `-var`, and save the plan. Inspect the
   JSON plan: the only non-no-op managed resource must be that add-on, the action
   must be an in-place update, and the versions and configuration must match the
   reviewed PR. If anything else changes, stop. Apply only the inspected saved plan.
   Wait for the EKS add-on update to finish successfully and its workloads to be
   Ready before planning the next add-on. Check network connectivity and policy,
   DNS, volume attachment and Pod Identity as relevant. Stop on any regression.
4. After the VPC CNI is healthy and all add-ons are finished, plan the bootstrap
   node group alone with the same logging override. Its dependencies must be no-ops;
   the only non-no-op managed resource must be an in-place node group update to the
   reviewed AMI release. Inspect and apply that saved plan. Do not force evictions.
   Observe each replacement, PDBs, pod readiness and node group health; stop and
   investigate failures rather than bypassing a PDB. Verify the EKS-reported
   release and the AMI of every bootstrap node after completion.
5. Run a fresh **full, read-only** plan with default variables. Scoped targeting
   intentionally leaves unrelated drift untouched; reconcile it separately. The
   control-plane logging default remains the desired state and must be applied in
   its own reviewed change. Do not assume a targeted apply cleared the full plan.

The managed resource addresses for the sequential plans are:

```text
module.eks.aws_eks_addon.vpc_cni
module.eks.aws_eks_addon.kube_proxy
module.eks.aws_eks_addon.coredns
module.eks.aws_eks_addon.pod_identity
module.eks.aws_eks_addon.ebs_csi
module.eks.aws_eks_addon.node_monitoring_agent
module.eks.aws_eks_node_group.bootstrap
```

For each resource, set `RESOURCE` to its address and create a fresh plan with the
actual cluster name and region. Example (the AWS profile must be selected first):

```sh
export AWS_PROFILE=openbank
export AWS_REGION=eu-north-1
CLUSTER_NAME=$(tofu output -raw cluster_name)
LOG_TYPES=$(aws eks describe-cluster --name "$CLUSTER_NAME" --region "$AWS_REGION" \
  --query 'cluster.logging.clusterLogging[?enabled==`true`].types[]' --output json | \
  python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin), separators=(",", ":")))')
tofu plan -input=false -lock-timeout=60s -target="$RESOURCE" \
  -var="eks_cluster_log_types=$LOG_TYPES" -out=/private/tmp/eks-maintenance.tfplan
tofu show /private/tmp/eks-maintenance.tfplan
```

Check that `LOG_TYPES` exactly matches the current enabled types and includes audit;
stop if the AWS query fails. Review the saved plan before applying and confirm the
current node and workload health again. Run `tofu apply /private/tmp/eks-maintenance.tfplan`
only for the approved plan, then wait for the corresponding rollout to complete.
Regenerate the plan and repeat the checks for each subsequent resource.

A saved plan may be stale if state changes; regenerate and re-review it. Plan files
can contain sensitive information: store them outside the repository, restrict
access, and remove them after the window. Never commit plan files.
