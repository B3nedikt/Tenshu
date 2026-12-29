variable "service_name" {
  description = "OVH Public Cloud project id."
  type        = string
}

variable "region" {
  description = "Instance region. GRA11, beside the relay and the edge (§3.10 *What to order*)."
  type        = string
  default     = "GRA11"
}

variable "flavor_name" {
  description = "Instance flavor. d2-2 = 1 vCPU / 2 GB: one JVM and Caddy, with a queue measured in MiB per user."
  type        = string
  default     = "d2-2"
}

variable "image_name" {
  description = "Base image (Ubuntu; the bootstrap uses Docker's Ubuntu apt repository)."
  type        = string
  default     = "Ubuntu 24.04"
}

variable "ssh_key_name" {
  description = "deploy/ovh-project's ssh_key_name output."
  type        = string
  default     = "tenshu-deploy"
}

variable "ssh_allowed_cidrs" {
  description = "Sources allowed to reach port 22. Narrow it if you can."
  type        = list(string)
  default     = ["0.0.0.0/0", "::/0"]
}

variable "data_volume_size_gb" {
  description = "Durable data volume, mounted at /mnt/mail_data: the SQLite database (registry and queues). A full inbox is 1 GiB (MAX_INBOX_MIB) until drained, so size it for the queue, not the registry."
  type        = number
  default     = 50
}

variable "security_group" {
  description = "false while the project's port-25 restriction blocks security groups; the host firewall (nftables, cloud-init) applies either way. See deploy/ovh-host/variables.tf."
  type        = bool
  default     = true
}
