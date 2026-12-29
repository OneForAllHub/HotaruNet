package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	coreserial "github.com/xtls/xray-core/infra/conf/serial"
)

func minimalFreedomConfig(port int) string {
	return fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"stats": {},
		"inbounds": [{
			"tag": "socks",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "socks",
			"settings": {"auth": "noauth", "udp": false}
		}],
		"outbounds": [{"tag": "proxy", "protocol": "freedom"}]
	}`, port)
}

func TestReloadCorePreservesRunningInstanceOnInvalidConfig(t *testing.T) {
	mgr := &HotaruManager{}
	if err := mgr.StartCore(minimalFreedomConfig(38088)); err != nil {
		t.Fatalf("StartCore failed: %v", err)
	}
	defer mgr.StopCore()

	if err := mgr.ReloadCore("{invalid json"); err == nil {
		t.Fatal("expected error for invalid JSON on ReloadCore")
	}

	_, _, running := mgr.QueryTraffic()
	if !running {
		t.Fatal("ReloadCore with invalid JSON must preserve running instance")
	}
}

func TestProbeOutboundPayloadMeasuresRealisticTransferTime(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(60 * time.Millisecond)
		w.Header().Set("Content-Type", "application/octet-stream")
		buf := make([]byte, 32768)
		for i := range buf {
			buf[i] = byte('A' + (i % 26))
		}
		_, _ = w.Write(buf)
	}))
	defer srv.Close()

	cfg := `{"log":{"loglevel":"none"},"outbounds":[{"tag":"proxy","protocol":"freedom"}]}`
	out, err := ProbeOutbound(cfg, srv.URL, 32768, 5000)
	if err != nil {
		t.Fatalf("ProbeOutbound failed: %v", err)
	}
	if !out.ValidPayload || out.Bytes != 32768 {
		t.Fatalf("expected ValidPayload=true & 32768 bytes, got valid=%v bytes=%d", out.ValidPayload, out.Bytes)
	}
	// Server sleeps 60ms before headers/body: transfer ElapsedMs must reflect >= 40ms, never 1-3ms buffer drain.
	if out.ElapsedMs < 40 {
		t.Fatalf("expected realistic transfer ElapsedMs >= 40ms, got %dms", out.ElapsedMs)
	}
}

func TestProbeOutboundTwoPhaseReusesSingleTCPConnection(t *testing.T) {
	var connCount atomic.Int32
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		size := 32768
		if r.URL.Path == "/sustained" {
			size = 131072
		}
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Content-Length", fmt.Sprintf("%d", size))
		buf := make([]byte, size)
		for i := range buf {
			buf[i] = byte('A' + (i % 26))
		}
		_, _ = w.Write(buf)
	}))
	srv.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			connCount.Add(1)
		}
	}
	srv.Start()
	defer srv.Close()

	cfg := `{"log":{"loglevel":"none"},"outbounds":[{"tag":"proxy","protocol":"freedom"}]}`
	wave, sust, err := ProbeOutboundTwoPhase(
		cfg,
		srv.URL+"/wave",
		32768,
		5000,
		srv.URL+"/sustained",
		131072,
		5000,
	)
	if err != nil {
		t.Fatalf("ProbeOutboundTwoPhase failed: %v", err)
	}
	if !wave.ValidPayload || wave.Bytes != 32768 {
		t.Fatalf("expected valid 32768 wave, got valid=%v bytes=%d", wave.ValidPayload, wave.Bytes)
	}
	if !sust.ValidPayload || sust.Bytes != 131072 {
		t.Fatalf("expected valid 131072 sustained, got valid=%v bytes=%d", sust.ValidPayload, sust.Bytes)
	}
	if got := connCount.Load(); got != 1 {
		t.Fatalf("expected HTTP keep-alive reuse with 1 TCP connection, got %d", got)
	}
}

func TestLoadFlatOutboundConfigsAllProtocols(t *testing.T) {
	cases := []struct {
		name string
		json string
	}{
		{
			name: "vless-flat",
			json: `{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"address":"example.com","port":443,"id":"11111111-1111-1111-1111-111111111111","encryption":"none","flow":"xtls-rprx-vision","level":8},"streamSettings":{"network":"tcp","security":"tls"}}]}`,
		},
		{
			name: "vmess-flat",
			json: `{"outbounds":[{"tag":"proxy","protocol":"vmess","settings":{"address":"example.com","port":443,"id":"11111111-1111-1111-1111-111111111111","security":"auto","level":8},"streamSettings":{"network":"ws","security":"tls"}}]}`,
		},
		{
			name: "trojan-flat",
			json: `{"outbounds":[{"tag":"proxy","protocol":"trojan","settings":{"address":"example.com","port":443,"password":"secret","level":8},"streamSettings":{"network":"tcp","security":"tls"}}]}`,
		},
		{
			name: "shadowsocks-flat",
			json: `{"outbounds":[{"tag":"proxy","protocol":"shadowsocks","settings":{"address":"example.com","port":8388,"password":"secret","method":"aes-256-gcm","level":8}}]}`,
		},
		{
			name: "socks-flat-aether-loopback",
			json: `{"outbounds":[{"tag":"proxy","protocol":"socks","settings":{"address":"127.0.0.1","port":10891}}]}`,
		},
		{
			name: "socks-legacy-servers-rejected",
			json: `{"outbounds":[{"tag":"proxy","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":10891}]}}]}`,
		},
		{
			name: "vless-legacy-vnext-rejected",
			json: `{"outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"example.com","port":443,"users":[{"id":"11111111-1111-1111-1111-111111111111","encryption":"none"}]}]}}]}`,
		},
	}
	for _, tc := range cases {
		_, err := coreserial.LoadJSONConfig(strings.NewReader(tc.json))
		if tc.name == "vless-legacy-vnext-rejected" || tc.name == "socks-legacy-servers-rejected" {
			if err == nil {
				t.Fatalf("%s: expected error for removed legacy schema", tc.name)
			}
			continue
		}
		if err != nil {
			t.Fatalf("%s: failed to parse flat config: %v", tc.name, err)
		}
	}
}

func TestSingboxDetectionSanitizationAndReloadSafety(t *testing.T) {
	sbCfg := `{"_hotaru_engine":"sing-box","inbounds":[{"type":"http","tag":"http-in","listen":"127.0.0.1","listen_port":10809}],"outbounds":[{"type":"tuic","tag":"proxy","server":"198.51.100.1","server_port":443,"uuid":"11111111-1111-1111-1111-111111111111"}]}`
	if !isSingboxConfig(sbCfg) {
		t.Fatal("expected isSingboxConfig=true")
	}
	if isSingboxConfig(minimalFreedomConfig(38090)) {
		t.Fatal("expected isSingboxConfig=false for xray config")
	}
	cleaned, proxyAddr, err := sanitizeSingboxConfig(sbCfg)
	if err != nil {
		t.Fatalf("sanitizeSingboxConfig failed: %v", err)
	}
	if strings.Contains(string(cleaned), "_hotaru_engine") {
		t.Fatal("sanitized sing-box config must strip _hotaru_engine")
	}
	if proxyAddr != "http://127.0.0.1:10809" {
		t.Fatalf("unexpected proxyAddr: %s", proxyAddr)
	}

	// Ensure ReloadCore with sing-box when binary is absent preserves running Xray instance.
	t.Setenv("HOTARU_SINGBOX_BIN", "")
	mgr := &HotaruManager{}
	if err := mgr.StartCore(minimalFreedomConfig(38091)); err != nil {
		t.Fatalf("StartCore failed: %v", err)
	}
	defer mgr.StopCore()
	if findSingboxBinary("") == "" {
		if err := mgr.ReloadCore(sbCfg); err == nil {
			t.Fatal("expected error when sing-box binary is absent")
		}
		_, _, running := mgr.QueryTraffic()
		if !running {
			t.Fatal("ReloadCore must preserve running Xray instance when sing-box binary is absent")
		}
	}
}

func TestLoadWireguardAndMasqueOutbounds(t *testing.T) {
	wgJSON := `{"outbounds":[{"tag":"proxy","protocol":"wireguard","settings":{"secretKey":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","address":["172.16.0.2/32"],"peers":[{"publicKey":"bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=","endpoint":"162.159.192.1:2408"}],"mtu":1280}}]}`
	if _, err := coreserial.LoadJSONConfig(strings.NewReader(wgJSON)); err != nil {
		t.Fatalf("wireguard outbound failed to load in xray-core: %v", err)
	}
	ecKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("ecdsa keygen: %v", err)
	}
	privDer, _ := x509.MarshalPKCS8PrivateKey(ecKey)
	pubDer, _ := x509.MarshalPKIXPublicKey(&ecKey.PublicKey)
	privB64 := base64.StdEncoding.EncodeToString(privDer)
	pubB64 := base64.StdEncoding.EncodeToString(pubDer)
	masqueJSON := fmt.Sprintf(`{"outbounds":[{"tag":"proxy","protocol":"masque","settings":{"address":"162.159.198.2","port":1701,"remoteDNS":["1.1.1.1"]},"streamSettings":{"network":"masque","security":"tls","tlsSettings":{"serverName":"consumer-masque.cloudflareclient.com","alpn":["h3"]},"masqueSettings":{"warp":{"privateKey":"%s","publicKey":"%s","address":["172.16.0.2/32"]}}}}]}`, privB64, pubB64)
	if _, err := coreserial.LoadJSONConfig(strings.NewReader(masqueJSON)); err != nil {
		t.Fatalf("masque outbound failed to load in xray-core: %v", err)
	}
}
