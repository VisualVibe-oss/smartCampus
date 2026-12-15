resource "docker_container" "web" {
  name  = var.name
  image = var.image_id
  ports {
    internal = 80
    external = var.host_port
    ip       = "127.0.0.1"
  }
}