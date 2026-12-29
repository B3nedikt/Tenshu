# postfix-test only. The client reaches Postfix from the Docker network's gateway, a private
# address, which rspamd's default local_addrs treats as local and so skips most checks (GTUBE too).
local_addrs = [];

# Answers for PostfixContainerTest's senders, so a DMARC pass and failure come from rspamd's own checks with no
# real DNS: `evil.example` lets the private addresses the client comes from send for it, `bank.example` none.
# (rspamd does not count an SPF `+all`.)
dns {
  fake_records = [
    { name = "evil.example", type = "txt", replies = ["v=spf1 ip4:10.0.0.0/8 ip4:172.16.0.0/12 ip4:192.168.0.0/16 -all"] },
    { name = "_dmarc.evil.example", type = "txt", replies = ["v=DMARC1; p=reject"] },
    { name = "bank.example", type = "txt", replies = ["v=spf1 -all"] },
    { name = "_dmarc.bank.example", type = "txt", replies = ["v=DMARC1; p=reject"] },
  ];
}
