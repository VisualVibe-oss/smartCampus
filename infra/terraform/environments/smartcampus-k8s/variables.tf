variable "kubeconfig_path" {
  description = "Chemin externalise vers le fichier kubeconfig (hors du depot Git). Par defaut ~/.kube/config."
  type        = string
  default     = "~/.kube/config"

  validation {
    condition     = length(trimspace(var.kubeconfig_path)) > 0
    error_message = "kubeconfig_path ne doit pas etre vide."
  }

  validation {
    condition     = can(regex("^(~[/\\\\]|[A-Za-z]:[/\\\\]|/)", var.kubeconfig_path))
    error_message = "kubeconfig_path doit etre un chemin absolu ou commencer par ~/ (jamais un chemin relatif dans le depot Git)."
  }
}

variable "kubernetes_context" {
  description = "Contexte Kubernetes cible explicitement par Terraform. Doit rester dans la liste blanche autorisee (docker-desktop)."
  type        = string
  default     = "docker-desktop"

  validation {
    condition     = var.kubernetes_context != "minikube"
    error_message = "SECURITE : le ciblage du contexte 'minikube' est strictement interdit pour ce laboratoire."
  }

  validation {
    condition     = contains(["docker-desktop"], var.kubernetes_context)
    error_message = "SECURITE : contexte Kubernetes non autorise. Seul le contexte local autorise ('docker-desktop') est accepte."
  }
}

variable "namespace_name" {
  description = "Nom du namespace Kubernetes dedie au laboratoire SmartCampus (prefixe 'smartcampus-' obligatoire)."
  type        = string
  default     = "smartcampus-test"

  validation {
    condition     = can(regex("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$", var.namespace_name))
    error_message = "namespace_name doit etre un identifiant Kubernetes DNS-1123 valide (minuscules, chiffres et tirets)."
  }

  validation {
    condition     = !contains(["default", "kube-system", "kube-public", "kube-node-lease", "kubernetes-dashboard"], var.namespace_name)
    error_message = "SECURITE : les namespaces systeme ou par defaut (default, kube-system, kube-public, kube-node-lease) sont strictement interdits."
  }

  validation {
    condition     = startswith(var.namespace_name, "smartcampus-")
    error_message = "SECURITE : namespace_name doit commencer par 'smartcampus-' afin d'empecher toute interference avec un namespace personnel ou preexistant."
  }
}

variable "environment" {
  description = "Nom logique de l'environnement de laboratoire (ex. test, lab)."
  type        = string
  default     = "test"

  validation {
    condition     = contains(["test", "lab"], var.environment)
    error_message = "environment doit etre 'test' ou 'lab' pour ce laboratoire local."
  }
}

variable "project_name" {
  description = "Nom du projet applique dans les labels Kubernetes."
  type        = string
  default     = "smartcampus"

  validation {
    condition     = can(regex("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$", var.project_name))
    error_message = "project_name doit etre un label Kubernetes valide (minuscules, chiffres et tirets)."
  }
}

variable "application_name" {
  description = "Nom de l'application applique dans les labels Kubernetes."
  type        = string
  default     = "smartcampus"

  validation {
    condition     = can(regex("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$", var.application_name))
    error_message = "application_name doit etre un label Kubernetes valide (minuscules, chiffres et tirets)."
  }
}

variable "postgres_pvc_name" {
  description = "Nom du PersistentVolumeClaim PostgreSQL provisionne par Terraform."
  type        = string
  default     = "postgres-data"

  validation {
    condition     = can(regex("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$", var.postgres_pvc_name))
    error_message = "postgres_pvc_name doit etre un identifiant Kubernetes DNS-1123 valide."
  }
}

variable "postgres_storage_class_name" {
  description = "StorageClass locale utilisee pour le PersistentVolumeClaim PostgreSQL (hostpath sur Docker Desktop)."
  type        = string
  default     = "hostpath"

  validation {
    condition     = contains(["hostpath"], var.postgres_storage_class_name)
    error_message = "postgres_storage_class_name doit etre 'hostpath' afin d'utiliser exclusivement le provisionnement local Docker Desktop sans ressource cloud."
  }
}

variable "postgres_storage_size" {
  description = "Capacite initiale demandee pour le PersistentVolumeClaim PostgreSQL (ex. 1Gi)."
  type        = string
  default     = "1Gi"

  validation {
    condition     = can(regex("^[1-9][0-9]*(Mi|Gi)$", var.postgres_storage_size))
    error_message = "postgres_storage_size doit respecter le format Kubernetes (ex. 512Mi, 1Gi, 2Gi)."
  }
}

variable "postgres_access_mode" {
  description = "Mode d'acces du PersistentVolumeClaim PostgreSQL."
  type        = string
  default     = "ReadWriteOnce"

  validation {
    condition     = contains(["ReadWriteOnce"], var.postgres_access_mode)
    error_message = "postgres_access_mode doit etre 'ReadWriteOnce' pour PostgreSQL avec hostpath."
  }
}
