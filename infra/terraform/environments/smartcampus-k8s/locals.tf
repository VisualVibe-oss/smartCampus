locals {
  common_labels = {
    application = var.application_name
    environment = var.environment
    managed-by  = "terraform"
    project     = var.project_name
  }

  postgres_pvc_labels = merge(local.common_labels, {
    component = "database"
  })
}
