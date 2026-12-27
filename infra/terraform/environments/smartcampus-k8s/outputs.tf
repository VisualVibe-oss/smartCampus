output "namespace_name" {
  description = "Nom du namespace Kubernetes provisionne par Terraform."
  value       = kubernetes_namespace_v1.smartcampus.metadata[0].name
  sensitive   = false
}

output "postgres_pvc_name" {
  description = "Nom du PersistentVolumeClaim PostgreSQL provisionne par Terraform."
  value       = kubernetes_persistent_volume_claim_v1.postgres_data.metadata[0].name
  sensitive   = false
}

output "storage_class_name" {
  description = "StorageClass associee au PersistentVolumeClaim PostgreSQL."
  value       = kubernetes_persistent_volume_claim_v1.postgres_data.spec[0].storage_class_name
  sensitive   = false
}

output "environment" {
  description = "Environnement logique du laboratoire SmartCampus."
  value       = var.environment
  sensitive   = false
}

output "kubernetes_context" {
  description = "Contexte Kubernetes cible explicitement par Terraform."
  value       = var.kubernetes_context
  sensitive   = false
}
