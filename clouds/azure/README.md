<!-- Author: Animesh Kumar Dubey -->

# AZURE deployment

This deployment variant follows the [project architecture](../../docs/architecture/azure.png).

## Cloud service mapping

AKS, VNet, App Gateway/WAF, Event Hubs Kafka API, Azure Database for PostgreSQL, Azure Cache for Redis, ADLS/Blob, Azure ML/Azure OpenAI, Key Vault, Azure Monitor; paired-region warm standby.

The directories below are the infrastructure-as-code and Kubernetes deployment boundaries for this cloud. They are being implemented and validated in stages; do not apply unreviewed configuration to a real account.

- [Terraform](terraform/README.md)
- [Kubernetes](kubernetes/README.md)
- [Helm](helm/README.md)
