terraform {
  required_version = ">= 1.10, < 2.0"

  # Backend local independant du laboratoire Nginx historique.
  # Injecter un chemin d'etat prive et persistant hors du depot Git et hors workspace Jenkins :
  #   terraform init -input=false -lockfile=readonly -backend-config="path=<chemin-prive>/terraform.tfstate"
  backend "local" {}

  required_providers {
    kubernetes = {
      source  = "hashicorp/kubernetes"
      version = "~> 3.6.0"
    }
  }
}
