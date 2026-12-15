

locals {
  prefix = "${var.naming}-${var.environment}"
}
resource "docker_image" "nginx" {
  name         = "nginx:alpine"
  keep_locally = true
}
module "front" {
  source    = "./modules/web"
  name      = "${local.prefix}-front"
  image_id  = docker_image.nginx.image_id
  host_port = 8082
}
module "demo" {
  source    = "./modules/web"
  name      = "${local.prefix}-demo"
  image_id  = docker_image.nginx.image_id
  host_port = 8083
}