package tsnet

import (
	"net/netip"
	"strings"

	"golang.org/x/net/dns/dnsmessage"
)

// [merge-1.16] MagicDNS fallback from the netmap.
//
// On Android the node gets no OS base config ("getting OS base config is
// not supported"), so unless the tailnet policy carries global
// nameservers the DNS manager has no upstream at all and answers even
// MagicDNS names with an instant SERVFAIL (dns-forward-failing). The
// data plane is fine; only name resolution is dead.
//
// MagicDNS data is the netmap itself, which the route cache already
// holds. When the node's resolver SERVFAILs (or is not up yet), answer
// names under the MagicDNS suffix from that snapshot instead: known
// peers and this node get their Tailscale IPs, unknown names under the
// suffix get NXDOMAIN. Anything else is not ours to answer - public
// names belong to the guest's resolver (or the exit node), and a
// working node resolver is never second-guessed: only SERVFAIL and
// resolver errors reach this fallback, so a tailnet with global
// nameservers configured sees no change.

// dnsServfail reports whether answer is a SERVFAIL response.
func dnsServfail(answer []byte) bool {
	var p dnsmessage.Parser
	h, err := p.Start(answer)
	return err == nil && h.Response && h.RCode == dnsmessage.RCodeServerFailure
}

// tailnetFallbackAnswer answers query from hosts (full MagicDNS name,
// lower case without the final dot, to Tailscale IPs) when the asked
// name is under suffix. handled is false for names outside the suffix
// and for anything that is not a single-question query.
func tailnetFallbackAnswer(query []byte, suffix string, hosts map[string][]netip.Addr) (answer []byte, handled bool) {
	if suffix == "" {
		return nil, false
	}
	var p dnsmessage.Parser
	h, err := p.Start(query)
	if err != nil || h.Response {
		return nil, false
	}
	q, err := p.Question()
	if err != nil {
		return nil, false
	}
	name := strings.ToLower(strings.TrimSuffix(q.Name.String(), "."))
	if name != suffix && !strings.HasSuffix(name, "."+suffix) {
		return nil, false
	}
	ips, known := hosts[name]
	rcode := dnsmessage.RCodeSuccess
	if !known {
		rcode = dnsmessage.RCodeNameError
	}
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{
		ID: h.ID, Response: true, OpCode: h.OpCode,
		RecursionDesired: h.RecursionDesired, RecursionAvailable: true,
		Authoritative: true, RCode: rcode,
	})
	b.EnableCompression()
	if b.StartQuestions() != nil || b.Question(q) != nil {
		return nil, false
	}
	if known && b.StartAnswers() == nil {
		for _, ip := range ips {
			hdr := dnsmessage.ResourceHeader{
				Name: q.Name, Class: dnsmessage.ClassINET, TTL: 60,
			}
			switch {
			case q.Type == dnsmessage.TypeA && ip.Is4():
				hdr.Type = dnsmessage.TypeA
				_ = b.AResource(hdr, dnsmessage.AResource{A: ip.As4()})
			case q.Type == dnsmessage.TypeAAAA && ip.Is6():
				hdr.Type = dnsmessage.TypeAAAA
				_ = b.AAAAResource(hdr, dnsmessage.AAAAResource{AAAA: ip.As16()})
			}
		}
	}
	msg, err := b.Finish()
	if err != nil {
		return nil, false
	}
	return msg, true
}
