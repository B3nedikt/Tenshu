output "ipv4" {
  description = "The A record for MAIL_HOST (deploy/ovh-mail/stack/deploy.env.example) points here, and install.sh takes it as its host."
  value       = module.host.ipv4
}

output "ipv6" {
  value = module.host.ipv6
}

output "verify_hint" {
  value = <<-EOT
    ssh root@${module.host.ipv4} 'cloud-init status --long; cat /opt/tenshu-host/READY; findmnt /mnt/mail_data'
  EOT
}
