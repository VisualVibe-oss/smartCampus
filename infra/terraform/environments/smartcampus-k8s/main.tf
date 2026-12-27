# ==============================================================================
# Infrastructure Kubernetes SmartCampus — Provisionnement Terraform (SC-50)
#
# Perimetre strict de responsabilite :
#   - Terraform gere le socle d'infrastructure : Namespace dedie + PVC PostgreSQL.
#   - Les manifestes Kubernetes applicatifs (infra/k8s/terraform-lab + k8s/) gerent :
#     ConfigMap, reference au Secret, Deployments et Services PostgreSQL & Spring Boot.
#   - Aucun mot de passe PostgreSQL ni aucune cle privee n'est stocke dans Terraform.
# ==============================================================================

resource "kubernetes_namespace_v1" "smartcampus" {
  metadata {
    name   = var.namespace_name
    labels = local.common_labels
  }
}

resource "kubernetes_persistent_volume_claim_v1" "postgres_data" {
  metadata {
    name      = var.postgres_pvc_name
    namespace = kubernetes_namespace_v1.smartcampus.metadata[0].name
    labels    = local.postgres_pvc_labels
  }

  wait_until_bound = true

  spec {
    access_modes       = [var.postgres_access_mode]
    storage_class_name = var.postgres_storage_class_name

    resources {
      requests = {
        storage = var.postgres_storage_size
      }
    }
  }
}
