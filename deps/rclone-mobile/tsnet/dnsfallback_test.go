package tsnet

import (
	"net/netip"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func dnsQueryType(t *testing.T, name string, typ dnsmessage.Type) []byte {
	t.Helper()
	m := dnsmessage.Message{Header: dnsmessage.Header{ID: 0x4321, RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: dnsmessage.MustNewName(name), Type: typ, Class: dnsmessage.ClassINET}}}
	b, err := m.Pack()
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestTailnetFallbackAnswer(t *testing.T) {
	const suffix = "tail1234.ts.net"
	hosts := map[string][]netip.Addr{
		"nas.tail1234.ts.net": {
			netip.MustParseAddr("100.64.0.7"),
			netip.MustParseAddr("fd7a:115c:a1e0::7"),
		},
	}

	// Known peer, A: answered from the netmap, ID and question kept.
	ans, handled := tailnetFallbackAnswer(dnsQueryType(t, "nas.tail1234.ts.net.", dnsmessage.TypeA), suffix, hosts)
	if !handled {
		t.Fatal("known tailnet name not handled")
	}
	var m dnsmessage.Message
	if err := m.Unpack(ans); err != nil {
		t.Fatal(err)
	}
	if m.Header.ID != 0x4321 || m.Header.RCode != dnsmessage.RCodeSuccess || len(m.Answers) != 1 {
		t.Fatalf("answer header/answers: %+v %v", m.Header, m.Answers)
	}
	if ip := m.Answers[0].Body.(*dnsmessage.AResource).A; ip != [4]byte{100, 64, 0, 7} {
		t.Fatalf("A = %v", ip)
	}

	// Known peer, AAAA: only the v6 address.
	ans, handled = tailnetFallbackAnswer(dnsQueryType(t, "NAS.tail1234.ts.net.", dnsmessage.TypeAAAA), suffix, hosts)
	if !handled {
		t.Fatal("AAAA not handled")
	}
	if err := m.Unpack(ans); err != nil || len(m.Answers) != 1 {
		t.Fatalf("AAAA answer: %v %v", err, m.Answers)
	}
	if _, ok := m.Answers[0].Body.(*dnsmessage.AAAAResource); !ok {
		t.Fatalf("AAAA body = %T", m.Answers[0].Body)
	}

	// Known peer, other type: NODATA, not an error.
	ans, handled = tailnetFallbackAnswer(dnsQueryType(t, "nas.tail1234.ts.net.", dnsmessage.TypeTXT), suffix, hosts)
	if !handled {
		t.Fatal("TXT not handled")
	}
	if err := m.Unpack(ans); err != nil || m.Header.RCode != dnsmessage.RCodeSuccess || len(m.Answers) != 0 {
		t.Fatalf("TXT answer: %+v %v", m.Header, m.Answers)
	}

	// Unknown name under the suffix: NXDOMAIN.
	ans, handled = tailnetFallbackAnswer(dnsQueryType(t, "ghost.tail1234.ts.net.", dnsmessage.TypeA), suffix, hosts)
	if !handled {
		t.Fatal("unknown tailnet name not handled")
	}
	if err := m.Unpack(ans); err != nil || m.Header.RCode != dnsmessage.RCodeNameError {
		t.Fatalf("NXDOMAIN answer: %+v", m.Header)
	}

	// Public names and lookalikes are not ours.
	for _, name := range []string{"example.com.", "nas.tail1234.ts.net.evil.com.", "nottail1234.ts.net."} {
		if _, handled := tailnetFallbackAnswer(dnsQueryType(t, name, dnsmessage.TypeA), suffix, hosts); handled {
			t.Fatalf("%s handled, want not", name)
		}
	}

	// No suffix (node not up / no MagicDNS): never handled.
	if _, handled := tailnetFallbackAnswer(dnsQueryType(t, "nas.tail1234.ts.net.", dnsmessage.TypeA), "", hosts); handled {
		t.Fatal("handled with empty suffix")
	}
}

func TestDNSServfail(t *testing.T) {
	m := dnsmessage.Message{Header: dnsmessage.Header{ID: 1, Response: true, RCode: dnsmessage.RCodeServerFailure}}
	b, err := m.Pack()
	if err != nil {
		t.Fatal(err)
	}
	if !dnsServfail(b) {
		t.Fatal("SERVFAIL not detected")
	}
	m.Header.RCode = dnsmessage.RCodeSuccess
	b, _ = m.Pack()
	if dnsServfail(b) {
		t.Fatal("NOERROR taken for SERVFAIL")
	}
	if dnsServfail(dnsQuery(t, "nas.")) {
		t.Fatal("query taken for SERVFAIL")
	}
	if dnsServfail([]byte{0x00}) {
		t.Fatal("garbage taken for SERVFAIL")
	}
}
