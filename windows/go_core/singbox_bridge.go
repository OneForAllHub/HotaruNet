package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

const hotaruEngineKey = "_hotaru_engine"

// isSingboxConfig returns true when the JSON config targets the sing-box core.
func isSingboxConfig(configJSON string) bool {
	if !strings.Contains(configJSON, hotaruEngineKey) {
		return false
	}
	var envelope map[string]json.RawMessage
	if err := json.Unmarshal([]byte(configJSON), &envelope); err != nil {
		return false
	}
	raw, ok := envelope[hotaruEngineKey]
	if !ok {
		return false
	}
	var engine string
	if err := json.Unmarshal(raw, &engine); err != nil {
		return false
	}
	return strings.EqualFold(strings.TrimSpace(engine), "sing-box")
}

// sanitizeSingboxConfig validates the JSON, strips `_hotaru_engine`, and returns clean sing-box JSON
// plus the detected local HTTP proxy address (if an http/mixed inbound is present).
func sanitizeSingboxConfig(configJSON string) ([]byte, string, error) {
	var obj map[string]any
	if err := json.Unmarshal([]byte(configJSON), &obj); err != nil {
		return nil, "", fmt.Errorf("sing-box config parse error: %w", err)
	}
	delete(obj, hotaruEngineKey)

	proxyAddr := ""
	if inbounds, ok := obj["inbounds"].([]any); ok {
		for _, rawIn := range inbounds {
			inMap, ok := rawIn.(map[string]any)
			if !ok {
				continue
			}
			inType, _ := inMap["type"].(string)
			if inType == "http" || inType == "mixed" {
				listen, _ := inMap["listen"].(string)
				if listen == "" || listen == "0.0.0.0" {
					listen = "127.0.0.1"
				}
				if portFloat, ok := inMap["listen_port"].(float64); ok && portFloat > 0 {
					proxyAddr = fmt.Sprintf("http://%s:%d", listen, int(portFloat))
					break
				}
			}
		}
	}

	cleaned, err := json.Marshal(obj)
	if err != nil {
		return nil, "", err
	}
	return cleaned, proxyAddr, nil
}

func findSingboxBinary(assetDir string) string {
	if explicit := strings.TrimSpace(os.Getenv("HOTARU_SINGBOX_BIN")); explicit != "" {
		if st, err := os.Stat(explicit); err == nil && !st.IsDir() {
			return explicit
		}
	}
	binName := "sing-box"
	if runtime.GOOS == "windows" {
		binName = "sing-box.exe"
	}
	if p, err := exec.LookPath(binName); err == nil && p != "" {
		return p
	}
	candidates := make([]string, 0, 8)
	if assetDir != "" {
		candidates = append(candidates,
			filepath.Join(assetDir, binName),
			filepath.Join(filepath.Dir(assetDir), binName),
		)
	}
	if exe, err := os.Executable(); err == nil {
		dir := filepath.Dir(exe)
		candidates = append(candidates,
			filepath.Join(dir, binName),
			filepath.Join(dir, "bin", binName),
		)
	}
	candidates = append(candidates,
		filepath.Join("bin", binName),
		filepath.Join("..", "..", "bin", binName),
		filepath.Join(".cache", "sing-box", binName),
	)
	for _, c := range candidates {
		if st, err := os.Stat(c); err == nil && !st.IsDir() {
			return c
		}
	}
	return ""
}

func pickFreeLoopbackPort() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	defer ln.Close()
	addr, ok := ln.Addr().(*net.TCPAddr)
	if !ok || addr.Port <= 0 {
		return 0, errors.New("failed to allocate loopback port")
	}
	return addr.Port, nil
}

func waitTCPReady(addr string, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		conn, err := net.DialTimeout("tcp", addr, 120*time.Millisecond)
		if err == nil {
			_ = conn.Close()
			return nil
		}
		time.Sleep(35 * time.Millisecond)
	}
	return fmt.Errorf("sing-box listener %s did not become ready", addr)
}

func buildSingboxProbeTransport(proxyURL string, disableKeepAlives bool) (*http.Transport, error) {
	u, err := url.Parse(proxyURL)
	if err != nil {
		return nil, err
	}
	return &http.Transport{
		Proxy:               http.ProxyURL(u),
		TLSHandshakeTimeout: 5 * time.Second,
		DisableKeepAlives:   disableKeepAlives,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
		},
	}, nil
}

type singboxEphemeral struct {
	cmd       *exec.Cmd
	cfgPath   string
	proxyURL  string
	listenStr string
}

func (e *singboxEphemeral) Close() {
	if e == nil {
		return
	}
	if e.cmd != nil && e.cmd.Process != nil {
		_ = e.cmd.Process.Kill()
		_, _ = e.cmd.Process.Wait()
	}
	if e.cfgPath != "" {
		_ = os.Remove(e.cfgPath)
	}
}

func startSingboxEphemeralProbe(configJSON string) (*singboxEphemeral, error) {
	manager.mu.Lock()
	assetDir := manager.assetDir
	manager.mu.Unlock()
	sbBin := findSingboxBinary(assetDir)
	if sbBin == "" {
		return nil, errors.New("sing-box engine binary not available")
	}

	var obj map[string]any
	if err := json.Unmarshal([]byte(configJSON), &obj); err != nil {
		return nil, fmt.Errorf("sing-box probe config parse error: %w", err)
	}
	delete(obj, hotaruEngineKey)

	port, err := pickFreeLoopbackPort()
	if err != nil {
		return nil, err
	}
	obj["log"] = map[string]any{"level": "error"}
	obj["inbounds"] = []any{
		map[string]any{
			"type":        "http",
			"tag":         "probe-http",
			"listen":      "127.0.0.1",
			"listen_port": port,
		},
	}
	if _, hasRoute := obj["route"]; !hasRoute {
		obj["route"] = map[string]any{"final": "proxy"}
	}

	raw, err := json.Marshal(obj)
	if err != nil {
		return nil, err
	}

	tf, err := os.CreateTemp("", "hotaru-sb-probe-*.json")
	if err != nil {
		return nil, err
	}
	cfgPath := tf.Name()
	if _, err := tf.Write(raw); err != nil {
		_ = tf.Close()
		_ = os.Remove(cfgPath)
		return nil, err
	}
	_ = tf.Close()

	cmd := exec.Command(sbBin, "run", "-c", cfgPath)
	cmd.Stdout = io.Discard
	cmd.Stderr = io.Discard
	hideSubprocessWindow(cmd)
	if err := cmd.Start(); err != nil {
		_ = os.Remove(cfgPath)
		return nil, fmt.Errorf("sing-box probe start failed: %w", err)
	}

	listenStr := fmt.Sprintf("127.0.0.1:%d", port)
	if err := waitTCPReady(listenStr, 1800*time.Millisecond); err != nil {
		_ = cmd.Process.Kill()
		_, _ = cmd.Process.Wait()
		_ = os.Remove(cfgPath)
		return nil, err
	}

	return &singboxEphemeral{
		cmd:       cmd,
		cfgPath:   cfgPath,
		proxyURL:  "http://" + listenStr,
		listenStr: listenStr,
	}, nil
}

func probeSingboxOutbound(configJSON string, targetURL string, maxBytes int, timeoutMs int) (probeOutcome, error) {
	ep, err := startSingboxEphemeralProbe(configJSON)
	if err != nil {
		return probeOutcome{}, err
	}
	defer ep.Close()

	if timeoutMs <= 0 {
		timeoutMs = 6500
	}
	tr, err := buildSingboxProbeTransport(ep.proxyURL, true)
	if err != nil {
		return probeOutcome{}, err
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	if maxBytes <= 0 {
		return probeHeadless204WithClient(ctx, client, targetURL)
	}
	return probePayloadWithClient(ctx, client, targetURL, maxBytes, true)
}

func probeHeadless204WithClient(ctx context.Context, client *http.Client, targetURL string) (probeOutcome, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, targetURL, nil)
	if err != nil {
		return probeOutcome{}, err
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
	req.Header.Set("Connection", "close")
	t0 := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		return probeOutcome{}, err
	}
	defer resp.Body.Close()
	_, _ = io.CopyN(io.Discard, resp.Body, 4096)
	elapsed := time.Since(t0).Milliseconds()
	if elapsed <= 0 {
		elapsed = 1
	}
	out := probeOutcome{
		Code:         resp.StatusCode,
		Bytes:        0,
		LatencyMs:    elapsed,
		ElapsedMs:    elapsed,
		ValidPayload: resp.StatusCode == http.StatusNoContent || resp.StatusCode == http.StatusOK,
	}
	if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusForbidden {
		out.Restricted = true
	}
	return out, nil
}

func probeSingboxOutboundTwoPhase(
	configJSON string,
	waveURL string,
	waveBytes int,
	waveTimeoutMs int,
	sustainedURL string,
	sustainedBytes int,
	sustainedTimeoutMs int,
) (probeOutcome, probeOutcome, error) {
	ep, err := startSingboxEphemeralProbe(configJSON)
	if err != nil {
		return probeOutcome{}, probeOutcome{}, err
	}
	defer ep.Close()

	tr, err := buildSingboxProbeTransport(ep.proxyURL, false)
	if err != nil {
		return probeOutcome{}, probeOutcome{}, err
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr}

	if waveTimeoutMs <= 0 {
		waveTimeoutMs = 5000
	}
	if waveBytes <= 0 {
		waveBytes = 32768
	}
	ctx1, cancel1 := context.WithTimeout(context.Background(), time.Duration(waveTimeoutMs)*time.Millisecond)
	waveOut, err := probePayloadWithClient(ctx1, client, waveURL, waveBytes, sustainedBytes <= 0 || sustainedURL == "")
	cancel1()
	if err != nil {
		return probeOutcome{}, probeOutcome{}, err
	}
	if !waveOut.ValidPayload || waveOut.Restricted || sustainedBytes <= 0 || sustainedURL == "" {
		return waveOut, probeOutcome{}, nil
	}

	if sustainedTimeoutMs <= 0 {
		sustainedTimeoutMs = 5500
	}
	ctx2, cancel2 := context.WithTimeout(context.Background(), time.Duration(sustainedTimeoutMs)*time.Millisecond)
	sustOut, err2 := probePayloadWithClient(ctx2, client, sustainedURL, sustainedBytes, true)
	cancel2()
	if err2 != nil {
		return waveOut, probeOutcome{}, nil
	}
	return waveOut, sustOut, nil
}
