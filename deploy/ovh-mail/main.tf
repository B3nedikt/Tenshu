# The Tenshu mail server's box (docs/proposals/mail-private-email-service.md §3.10, M1b-1): the JVM
# behind Caddy, its SQLite on a data volume. Its own box, as the relay and commerce have theirs (§3.5).
#
# ⚠⚠ Terraform prepares an idle host, as for every box from deploy/ovh-host. Unlike the relay and
# commerce, nothing is copied onto it from an older box: this one is new, and deploy/ovh-mail/install.sh
# puts the stack on it (README.md).
#
# ⚠ This is the `mail` box, not the edge. The edge (Postfix on port 25, deploy/ovh-mail-edge) is the
# other box of M1b and the only one that ever sees plaintext.

module "host" {
  source = "../ovh-host"

  service_name        = var.service_name
  region              = var.region
  role                = "mail"
  flavor_name         = var.flavor_name
  image_name          = var.image_name
  ssh_key_name        = var.ssh_key_name
  ssh_allowed_cidrs   = var.ssh_allowed_cidrs
  security_group      = var.security_group
  data_volume_size_gb = var.data_volume_size_gb
  data_mount          = "/mnt/mail_data"
  data_owner          = "10001:10001" # the container's user (servers/mail-server/Dockerfile)
}
