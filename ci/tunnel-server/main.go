// WireGuard-Gegenstelle für den Gerätetest des VPN-Tunnels, ohne Rechte auf dem Rechner (das ganze Netz dahinter läuft im Programm).
//
// Hinter dem Tunnel: ein Namensdienst (10.2.0.1), ein Webserver (203.0.113.50) und ein SOCKS5-Proxy (203.0.113.51:1080). Von außen
// gibt es sie nicht: Wer sie erreicht, kam durch den Tunnel. Auf Port 8090 dieses Rechners liegen die WireGuard-Datei für die App
// (/client.conf, Schlüssel jedes Mal neu) und was ankam (/seen).
package main

import (
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

var (
	mu   sync.Mutex
	seen []string
)

func note(format string, a ...any) {
	mu.Lock()
	defer mu.Unlock()
	seen = append(seen, fmt.Sprintf(format, a...))
}

// line ist die Leitung zum Server: Ist sie unterbrochen ([cut]), kommt nichts an und nichts zurück, wie bei einem Server, der weg ist.
type line struct{ conn.Bind }

var cut atomic.Bool

func (l *line) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	fns, actual, err := l.Bind.Open(port)
	for i, receive := range fns {
		fns[i] = func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
			n, err := receive(packets, sizes, eps)
			if cut.Load() {
				for j := range sizes[:n] {
					sizes[j] = 0
				}
			}
			return n, err
		}
	}
	return fns, actual, err
}

func (l *line) Send(bufs [][]byte, ep conn.Endpoint) error {
	if cut.Load() {
		return nil
	}
	return l.Bind.Send(bufs, ep)
}

func must[T any](v T, err error) T {
	if err != nil {
		log.Fatal(err)
	}
	return v
}

func main() {
	server := must(ecdh.X25519().GenerateKey(rand.Reader))
	client := must(ecdh.X25519().GenerateKey(rand.Reader))
	address := func(s string) netip.Addr { return netip.MustParseAddr(s) }
	tun, inside, err := netstack.CreateNetTUN([]netip.Addr{address("10.2.0.1"), address("203.0.113.50"), address("203.0.113.51")}, nil, 1280)
	if err != nil {
		log.Fatal(err)
	}
	dev := device.NewDevice(tun, &line{Bind: conn.NewDefaultBind()}, device.NewLogger(device.LogLevelError, "wg "))
	if err := dev.IpcSet(fmt.Sprintf("private_key=%s\nlisten_port=51820\npublic_key=%s\nallowed_ip=10.2.0.2/32\n",
		hex.EncodeToString(server.Bytes()), hex.EncodeToString(client.PublicKey().Bytes()))); err != nil {
		log.Fatal(err)
	}
	if err := dev.Up(); err != nil {
		log.Fatal(err)
	}

	go dns(must(inside.ListenUDPAddrPort(netip.MustParseAddrPort("10.2.0.1:53"))))
	go socks(must(inside.ListenTCPAddrPort(netip.MustParseAddrPort("203.0.113.51:1080"))), inside)
	go http.Serve(must(inside.ListenTCPAddrPort(netip.MustParseAddrPort("203.0.113.50:80"))), http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		from, _, _ := net.SplitHostPort(r.RemoteAddr)
		note("web %s %s%s", from, r.Host, r.URL.Path)
		if r.URL.Path == "/big" {
			block := make([]byte, 1<<16)
			for i := 0; i < 80; i++ {
				if _, err := w.Write(block); err != nil {
					return
				}
			}
			return
		}
		fmt.Fprint(w, from)
	}))

	b64 := base64.StdEncoding.EncodeToString
	conf := fmt.Sprintf("[Interface]\nPrivateKey = %s\nAddress = 10.2.0.2/32\nDNS = 10.2.0.1\n\n[Peer]\nPublicKey = %s\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = 10.0.2.2:51820\n",
		b64(client.Bytes()), b64(server.PublicKey().Bytes()))
	http.HandleFunc("/client.conf", func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, conf) })
	http.HandleFunc("/seen", func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		io.WriteString(w, strings.Join(seen, "\n"))
		seen = nil
	})
	// Server weg und wieder da.
	http.HandleFunc("/down", func(w http.ResponseWriter, r *http.Request) { cut.Store(true) })
	http.HandleFunc("/up", func(w http.ResponseWriter, r *http.Request) { cut.Store(false) })
	log.Println("bereit")
	log.Fatal(http.ListenAndServe(":8090", nil))
}

// Jeder Name führt zum Webserver.
func dns(c net.PacketConn) {
	buf := make([]byte, 1500)
	for {
		n, from, err := c.ReadFrom(buf)
		if err != nil {
			return
		}
		q := buf[:n]
		end := 12
		for end < n && q[end] != 0 {
			end += int(q[end]) + 1
		}
		if end+5 > n {
			continue
		}
		note("dns %s", strings.ToLower(string(name(q[12:end]))))
		answer := append([]byte{q[0], q[1], 0x81, 0x80, 0, 1, 0, 0, 0, 0, 0, 0}, q[12:end+5]...)
		if binary.BigEndian.Uint16(q[end+1:]) == 1 {
			answer[7] = 1
			answer = append(answer, 0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 203, 0, 113, 50)
		}
		c.WriteTo(answer, from)
	}
}

func name(q []byte) (out []byte) {
	for i := 0; i < len(q); i += int(q[i]) + 1 {
		if i > 0 {
			out = append(out, '.')
		}
		out = append(out, q[i+1:i+1+int(q[i])]...)
	}
	return
}

func socks(l net.Listener, inside *netstack.Net) {
	for {
		c, err := l.Accept()
		if err != nil {
			return
		}
		go func() {
			defer c.Close()
			b := make([]byte, 300)
			if _, err := io.ReadFull(c, b[:2]); err != nil {
				return
			}
			io.ReadFull(c, b[2:2+int(b[1])])
			c.Write([]byte{5, 0})
			io.ReadFull(c, b[:5])
			if b[3] != 3 {
				note("socks ohne Namen")
				return
			}
			n := int(b[4])
			io.ReadFull(c, b[5:5+n+2])
			from, _, _ := net.SplitHostPort(c.RemoteAddr().String())
			note("socks %s %s", from, b[5:5+n])
			out, err := inside.DialTCPAddrPort(netip.MustParseAddrPort("203.0.113.50:80"))
			if err != nil {
				return
			}
			defer out.Close()
			c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
			go func() { io.Copy(out, c); out.CloseWrite() }()
			io.Copy(c, out)
		}()
	}
}
