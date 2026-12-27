# Provider officiel HashiCorp Kubernetes ciblant explicitement un contexte autorise
# via un fichier kubeconfig externalise, sans modifier le contexte global de kubectl.
provider "kubernetes" {
  config_path    = var.kubeconfig_path
  config_context = var.kubernetes_context
}
