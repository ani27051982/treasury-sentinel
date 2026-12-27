<!-- Author: Animesh Kumar Dubey -->

# Treasury Sentinel on Azure

![What Terraform and the chart make](../../docs/architecture/deployment-azure.png)

AKS, a virtual network with NAT, Event Hubs with its Kafka endpoint, Azure Database for PostgreSQL, Azure Managed Redis, Blob Storage with immutable versions, Key Vault and Container Registry. The API writes audit files with its workload identity. Event Hubs, Redis and PostgreSQL still take a key or a password, which come from Key Vault.

- [terraform/](terraform): the cloud's own parts
- [helm/values.yaml](helm/values.yaml): the settings of the [chart](../chart) for this cloud
- [kubernetes/](kubernetes/treasury-sentinel.yaml): the manifests that the chart makes from them

The steps are in [clouds/README.md](../README.md). CI validates everything here on each push. It has not been
applied to a real account. [The target picture](../../docs/architecture/azure.png) shows more than this;
[the design](../../docs/design.md#what-is-not-in-it) says what is missing.
