package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	corenet "github.com/xtls/xray-core/common/net"
	corefilesystem "github.com/xtls/xray-core/common/platform/filesystem"
	"github.com/xtls/xray-core/common/serial"
	core "github.com/xtls/xray-core/core"
	corestats "github.com/xtls/xray-core/app/stats"
	coreserial "github.com/xtls/xray-core/infra/conf/serial"
	_ "github.com/xtls/xray-core/main/distro/all"
)

const (
	envCoreAsset = "xray.location.asset"
	envCoreCert  = "xray.location.cert"
)

type HotaruManager struct {
	mu           sync.Mutex
	instance     *core.Instance
	statsManager *corestats.Instance
	sbCmd        *exec.Cmd
	sbCfgPath    string
	sbProxyAddr  string
	assetDir     string
	lastErr      string
	running      bool
	totalUp      uint64
	totalDown    uint64
}

var (
	manager           = &HotaruManager{}
	fileReaderOnce    sync.Once
	atomicAssetFolder atomic.Value
)

func (m *HotaruManager) SetLastError(err error) {
	if err == nil {
		return
	}
	m.mu.Lock()
	m.lastErr = err.Error()
	m.mu.Unlock()
}

func (m *HotaruManager) InitEnv(assetDir string) error {
	m.mu.Lock()
	defer m.mu.Unlock()

	if assetDir != "" {
		absDir, err := filepath.Abs(assetDir)
		if err == nil {
			assetDir = absDir
		}
		m.assetDir = assetDir
		_ = os.Setenv(envCoreAsset, assetDir)
		_ = os.Setenv(envCoreCert, assetDir)
		atomicAssetFolder.Store(assetDir)
		fileReaderOnce.Do(func() {
			corefilesystem.NewFileReader = func(path string) (io.ReadCloser, error) {
				if _, err := os.Stat(path); os.IsNotExist(err) {
					if dir, _ := atomicAssetFolder.Load().(string); dir != "" {
						_, base := filepath.Split(path)
						candidate := filepath.Join(dir, base)
						if _, err2 := os.Stat(candidate); err2 == nil {
							return os.Open(candidate)
						}
					}
				}
				return os.Open(path)
			}
		})
	}
	return nil
}

func (m *HotaruManager) stopActiveCoresLocked() {
	if m.instance != nil {
		m.drainStatsLocked()
		_ = m.instance.Close()
		m.instance = nil
		m.statsManager = nil
	}
	if m.sbCmd != nil && m.sbCmd.Process != nil {
		_ = m.sbCmd.Process.Kill()
		_, _ = m.sbCmd.Process.Wait()
		m.sbCmd = nil
	}
	if m.sbCfgPath != "" {
		_ = os.Remove(m.sbCfgPath)
		m.sbCfgPath = ""
	}
	m.sbProxyAddr = ""
	m.running = false
}

func (m *HotaruManager) startCoreLocked(configJSON string, baseUp uint64, baseDown uint64) error {
	m.stopActiveCoresLocked()

	m.totalUp = baseUp
	m.totalDown = baseDown
	m.lastErr = ""

	if isSingboxConfig(configJSON) {
		sbBin := findSingboxBinary(m.assetDir)
		if sbBin == "" {
			m.lastErr = "sing-box engine binary not available"
			return errors.New(m.lastErr)
		}
		cleaned, proxyAddr, err := sanitizeSingboxConfig(configJSON)
		if err != nil {
			m.lastErr = err.Error()
			return err
		}
		tf, err := os.CreateTemp("", "hotaru-sb-live-*.json")
		if err != nil {
			m.lastErr = fmt.Sprintf("sing-box temp config error: %v", err)
			return errors.New(m.lastErr)
		}
		cfgPath := tf.Name()
		if _, err := tf.Write(cleaned); err != nil {
			_ = tf.Close()
			_ = os.Remove(cfgPath)
			m.lastErr = fmt.Sprintf("sing-box write config error: %v", err)
			return errors.New(m.lastErr)
		}
		_ = tf.Close()

		cmd := exec.Command(sbBin, "run", "-c", cfgPath)
		cmd.Stdout = io.Discard
		cmd.Stderr = io.Discard
		hideSubprocessWindow(cmd)
		if err := cmd.Start(); err != nil {
			_ = os.Remove(cfgPath)
			m.lastErr = fmt.Sprintf("sing-box start error: %v", err)
			return errors.New(m.lastErr)
		}
		if proxyAddr != "" {
			hostPort := strings.TrimPrefix(proxyAddr, "http://")
			if err := waitTCPReady(hostPort, 2200*time.Millisecond); err != nil {
				_ = cmd.Process.Kill()
				_, _ = cmd.Process.Wait()
				_ = os.Remove(cfgPath)
				m.lastErr = err.Error()
				return err
			}
		}
		m.sbCmd = cmd
		m.sbCfgPath = cfgPath
		m.sbProxyAddr = proxyAddr
		m.running = true
		return nil
	}

	cfg, err := coreserial.LoadJSONConfig(strings.NewReader(configJSON))
	if err != nil {
		m.lastErr = fmt.Sprintf("config parse error: %v", err)
		return errors.New(m.lastErr)
	}

	inst, err := core.New(cfg)
	if err != nil {
		m.lastErr = fmt.Sprintf("core init error: %v", err)
		return errors.New(m.lastErr)
	}

	if err := inst.Start(); err != nil {
		_ = inst.Close()
		m.lastErr = fmt.Sprintf("core start error: %v", err)
		return errors.New(m.lastErr)
	}

	m.statsManager = inst.Stats
	m.instance = inst
	m.running = true
	return nil
}

func (m *HotaruManager) StartCore(configJSON string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.startCoreLocked(configJSON, 0, 0)
}

func (m *HotaruManager) ReloadCore(configJSON string) error {
	// Validate the replacement config before tearing down an active core instance
	// so malformed JSON or missing engine cannot interrupt an otherwise healthy tunnel.
	if isSingboxConfig(configJSON) {
		m.mu.Lock()
		assetDir := m.assetDir
		m.mu.Unlock()
		if findSingboxBinary(assetDir) == "" {
			errMsg := "sing-box engine binary not available"
			m.mu.Lock()
			m.lastErr = errMsg
			m.mu.Unlock()
			return errors.New(errMsg)
		}
		if _, _, parseErr := sanitizeSingboxConfig(configJSON); parseErr != nil {
			m.mu.Lock()
			m.lastErr = parseErr.Error()
			m.mu.Unlock()
			return parseErr
		}
	} else if _, parseErr := coreserial.LoadJSONConfig(strings.NewReader(configJSON)); parseErr != nil {
		errMsg := fmt.Sprintf("config parse error: %v", parseErr)
		m.mu.Lock()
		m.lastErr = errMsg
		m.mu.Unlock()
		return errors.New(errMsg)
	}

	m.mu.Lock()
	defer m.mu.Unlock()
	if m.instance != nil {
		m.drainStatsLocked()
	}
	prevUp := m.totalUp
	prevDown := m.totalDown
	return m.startCoreLocked(configJSON, prevUp, prevDown)
}

func (m *HotaruManager) StopCore() {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.stopActiveCoresLocked()
}

func (m *HotaruManager) drainStatsLocked() {
	if m.statsManager == nil {
		return
	}
	m.statsManager.VisitCounters(func(name string, counter corestats.Counter) bool {
		parts := strings.Split(name, ">>>")
		if len(parts) != 4 || parts[0] != "outbound" || parts[2] != "traffic" {
			return true
		}
		if parts[1] != "proxy" {
			return true
		}
		val := counter.Set(0)
		if val <= 0 {
			return true
		}
		switch parts[3] {
		case "uplink":
			m.totalUp += uint64(val)
		case "downlink":
			m.totalDown += uint64(val)
		}
		return true
	})
}

func (m *HotaruManager) QueryTraffic() (uint64, uint64, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.running {
		m.drainStatsLocked()
	}
	return m.totalUp, m.totalDown, m.running
}

func (m *HotaruManager) LastError() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.lastErr
}

type probeOutcome struct {
	Code         int
	Bytes        int
	LatencyMs    int64
	ElapsedMs    int64
	ValidPayload bool
	Restricted   bool
}

func isValidPayloadType(contentType string) bool {
	mime := strings.ToLower(strings.TrimSpace(strings.Split(contentType, ";")[0]))
	switch mime {
	case "application/octet-stream",
		"application/javascript",
		"text/javascript",
		"application/x-javascript",
		"text/plain":
		return true
	default:
		return false
	}
}

func probePayloadWithClient(ctx context.Context, client *http.Client, targetURL string, maxBytes int, closeConn bool) (probeOutcome, error) {
	if maxBytes <= 0 {
		return probeOutcome{}, errors.New("maxBytes must be positive")
	}
	// Payload throughput probe: trace from GET wire write through complete body download
	// so pre-buffered response headers do not distort speed to fake multi-MB/s values.
	var wroteReqAt time.Time
	var firstByteAt time.Time
	trace := &httptrace.ClientTrace{
		WroteRequest: func(_ httptrace.WroteRequestInfo) {
			if wroteReqAt.IsZero() {
				wroteReqAt = time.Now()
			}
		},
		GotFirstResponseByte: func() {
			if firstByteAt.IsZero() {
				firstByteAt = time.Now()
			}
		},
	}

	req, err := http.NewRequestWithContext(httptrace.WithClientTrace(ctx, trace), http.MethodGet, targetURL, nil)
	if err != nil {
		return probeOutcome{}, err
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
	req.Header.Set("Accept", "*/*")
	req.Header.Set("Accept-Encoding", "identity")
	if closeConn {
		req.Header.Set("Connection", "close")
	}
	req.Header.Set("Range", fmt.Sprintf("bytes=0-%d", maxBytes-1))

	totalStart := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		return probeOutcome{}, err
	}
	defer resp.Body.Close()

	var ttfbMs int64
	if !firstByteAt.IsZero() && !wroteReqAt.IsZero() && firstByteAt.After(wroteReqAt) {
		// Measure true 1x in-tunnel HTTP RTT after cold TCP/TLS handshake completes
		ttfbMs = firstByteAt.Sub(wroteReqAt).Milliseconds()
	} else if !firstByteAt.IsZero() {
		ttfbMs = firstByteAt.Sub(totalStart).Milliseconds()
	} else {
		ttfbMs = time.Since(totalStart).Milliseconds()
	}
	if ttfbMs <= 0 {
		ttfbMs = 1
	}

	out := probeOutcome{
		Code:      resp.StatusCode,
		LatencyMs: ttfbMs,
	}

	if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusForbidden {
		out.Restricted = true
	}
	if loc := resp.Header.Get("Location"); strings.Contains(strings.ToLower(loc), "/sorry/") {
		out.Restricted = true
	}

	buf := make([]byte, maxBytes)
	totalRead := 0
	var readErr error
	// 3.5s mid-body stall guard: fail promptly if DPI cuts/freezes the stream mid-transfer
	const stallTimeout = 3500 * time.Millisecond
	stallTimer := time.AfterFunc(stallTimeout, func() {
		_ = resp.Body.Close()
	})
	for totalRead < maxBytes {
		stallTimer.Reset(stallTimeout)
		n, rErr := resp.Body.Read(buf[totalRead:])
		if n > 0 {
			totalRead += n
		}
		if rErr != nil {
			readErr = rErr
			break
		}
	}
	stallTimer.Stop()

	endTime := time.Now()
	incompleteStream := (readErr != nil && readErr != io.EOF) ||
		(resp.ContentLength > 0 && int64(totalRead) < resp.ContentLength && totalRead < maxBytes) ||
		(readErr == nil && totalRead < maxBytes)

	// If keeping the HTTP/1.1 connection alive for Phase 2, drain any tiny trailing chunked EOF marker
	// (only after stopping the speed timer) so net/http returns the TLS connection to its idle pool.
	if !closeConn && !incompleteStream && (resp.ContentLength < 0 || resp.ContentLength == int64(totalRead)) {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	}

	var transferElapsed int64
	if !wroteReqAt.IsZero() {
		transferElapsed = endTime.Sub(wroteReqAt).Milliseconds()
	} else {
		transferElapsed = endTime.Sub(totalStart).Milliseconds()
	}
	if transferElapsed <= 0 {
		transferElapsed = 1
	}

	prefixLen := 256
	if totalRead < prefixLen {
		prefixLen = totalRead
	}
	prefix := strings.ToLower(string(buf[:prefixLen]))
	if strings.Contains(prefix, "unusual traffic") || strings.Contains(prefix, "/sorry/") || strings.Contains(prefix, "g-recaptcha") {
		out.Restricted = true
	}

	trimmedPrefix := strings.TrimSpace(prefix)
	validType := isValidPayloadType(resp.Header.Get("Content-Type"))
	okStatus := resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusPartialContent

	out.Bytes = totalRead
	out.ElapsedMs = transferElapsed
	out.ValidPayload = okStatus && !incompleteStream && totalRead >= maxBytes && validType && !strings.HasPrefix(trimmedPrefix, "<") && !out.Restricted
	return out, nil
}

func probeViaInstance(ctx context.Context, inst *core.Instance, targetURL string, maxBytes int, isPayload bool) (probeOutcome, error) {
	if inst == nil {
		return probeOutcome{}, errors.New("core instance is nil")
	}

	tr := &http.Transport{
		TLSHandshakeTimeout: 5 * time.Second,
		DisableKeepAlives:   false,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
		},
		DialContext: func(dCtx context.Context, network, addr string) (net.Conn, error) {
			dest, err := corenet.ParseDestination(fmt.Sprintf("%s:%s", network, addr))
			if err != nil {
				return nil, err
			}
			return core.Dial(dCtx, inst, dest)
		},
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{
		Transport: tr,
	}

	// Non-payload health ping: 2-attempt keep-alive reuse matching Android libv2ray_utils.go.
	if !isPayload || maxBytes <= 0 {
		var best outcomeResult
		var lastErr error
		const attempts = 2
		for i := 0; i < attempts; i++ {
			select {
			case <-ctx.Done():
				if best.ok {
					return best.out, nil
				}
				return probeOutcome{}, ctx.Err()
			default:
			}

			req, err := http.NewRequestWithContext(ctx, http.MethodGet, targetURL, nil)
			if err != nil {
				lastErr = err
				continue
			}
			req.Header.Set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
			req.Header.Set("Accept", "*/*")

			start := time.Now()
			resp, err := client.Do(req)
			if err != nil {
				lastErr = err
				continue
			}
			_, readErr := io.CopyN(io.Discard, resp.Body, 4096)
			resp.Body.Close()

			loc := resp.Header.Get("Location")
			restricted := resp.StatusCode == http.StatusTooManyRequests ||
				resp.StatusCode == http.StatusForbidden ||
				strings.Contains(strings.ToLower(loc), "/sorry/")

			if readErr != nil && readErr != io.EOF {
				lastErr = readErr
				continue
			}
			rtt := time.Since(start).Milliseconds()
			if rtt <= 0 {
				rtt = 1
			}
			cur := probeOutcome{
				Code:       resp.StatusCode,
				LatencyMs:  rtt,
				ElapsedMs:  rtt,
				Restricted: restricted,
			}
			if !restricted && (resp.StatusCode == http.StatusNoContent || resp.StatusCode == http.StatusOK) {
				if !best.ok || rtt < best.out.ElapsedMs {
					best = outcomeResult{ok: true, out: cur}
				}
				// Second attempt measures keep-alive connection reuse latency accurately.
				continue
			}
			lastErr = fmt.Errorf("unexpected status %d (restricted=%v)", resp.StatusCode, restricted)
		}
		if best.ok {
			return best.out, nil
		}
		if lastErr == nil {
			lastErr = errors.New("probe attempts exhausted")
		}
		return probeOutcome{}, lastErr
	}

	return probePayloadWithClient(ctx, client, targetURL, maxBytes, true)
}

type outcomeResult struct {
	ok  bool
	out probeOutcome
}

func (m *HotaruManager) ProbeLive(targetURL string, maxBytes int, timeoutMs int) (probeOutcome, error) {
	m.mu.Lock()
	inst := m.instance
	sbProxy := m.sbProxyAddr
	running := m.running
	m.mu.Unlock()
	if !running {
		return probeOutcome{}, errors.New("core not running")
	}
	if timeoutMs <= 0 {
		timeoutMs = 5000
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	if inst != nil {
		return probeViaInstance(ctx, inst, targetURL, maxBytes, maxBytes > 0)
	}
	if sbProxy != "" {
		tr, err := buildSingboxProbeTransport(sbProxy, true)
		if err != nil {
			return probeOutcome{}, err
		}
		defer tr.CloseIdleConnections()
		client := &http.Client{Transport: tr}
		if maxBytes <= 0 {
			return probeHeadless204WithClient(ctx, client, targetURL)
		}
		return probePayloadWithClient(ctx, client, targetURL, maxBytes, true)
	}
	return probeOutcome{}, errors.New("core not running")
}

func startProbeCoreInstance(configJSON string) (*core.Instance, error) {
	cfg, err := coreserial.LoadJSONConfig(strings.NewReader(configJSON))
	if err != nil {
		return nil, err
	}
	cfg.Inbound = nil
	var essential []*serial.TypedMessage
	for _, app := range cfg.App {
		if app.Type == "xray.app.proxyman.OutboundConfig" ||
			app.Type == "xray.app.dispatcher.Config" ||
			app.Type == "xray.app.dns.Config" ||
			app.Type == "xray.app.log.Config" {
			essential = append(essential, app)
		}
	}
	cfg.App = essential

	inst, err := core.New(cfg)
	if err != nil {
		return nil, err
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return nil, err
	}
	return inst, nil
}

func ProbeOutbound(configJSON string, targetURL string, maxBytes int, timeoutMs int) (probeOutcome, error) {
	if isSingboxConfig(configJSON) {
		return probeSingboxOutbound(configJSON, targetURL, maxBytes, timeoutMs)
	}
	inst, err := startProbeCoreInstance(configJSON)
	if err != nil {
		return probeOutcome{}, err
	}
	defer inst.Close()

	if timeoutMs <= 0 {
		timeoutMs = 6500
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	return probeViaInstance(ctx, inst, targetURL, maxBytes, maxBytes > 0)
}

// ProbeOutboundTwoPhase runs Wave 1 (small payload) and immediately promotes passing nodes to
// Phase 2 (sustained payload) over the exact same Xray core.Instance and warm HTTP keep-alive TLS transport,
// eliminating the second core startup and second cold TLS handshake.
func ProbeOutboundTwoPhase(
	configJSON string,
	waveURL string,
	waveBytes int,
	waveTimeoutMs int,
	sustainedURL string,
	sustainedBytes int,
	sustainedTimeoutMs int,
) (probeOutcome, probeOutcome, error) {
	if isSingboxConfig(configJSON) {
		return probeSingboxOutboundTwoPhase(configJSON, waveURL, waveBytes, waveTimeoutMs, sustainedURL, sustainedBytes, sustainedTimeoutMs)
	}
	inst, err := startProbeCoreInstance(configJSON)
	if err != nil {
		return probeOutcome{}, probeOutcome{}, err
	}
	defer inst.Close()

	tr := &http.Transport{
		TLSHandshakeTimeout: 5 * time.Second,
		DisableKeepAlives:   false,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
		},
		DialContext: func(dCtx context.Context, network, addr string) (net.Conn, error) {
			dest, err := corenet.ParseDestination(fmt.Sprintf("%s:%s", network, addr))
			if err != nil {
				return nil, err
			}
			return core.Dial(dCtx, inst, dest)
		},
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

func ProbeOutboundGaming(configJSON string, targetURL string, durationMs int, intervalMs int, maxSamples int) ([]int64, int, error) {
	cfg, err := coreserial.LoadJSONConfig(strings.NewReader(configJSON))
	if err != nil {
		return nil, 0, err
	}
	cfg.Inbound = nil
	var essential []*serial.TypedMessage
	for _, app := range cfg.App {
		if app.Type == "xray.app.proxyman.OutboundConfig" ||
			app.Type == "xray.app.dispatcher.Config" ||
			app.Type == "xray.app.dns.Config" ||
			app.Type == "xray.app.log.Config" {
			essential = append(essential, app)
		}
	}
	cfg.App = essential

	inst, err := core.New(cfg)
	if err != nil {
		return nil, 0, err
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return nil, 0, err
	}
	defer inst.Close()

	if targetURL == "" {
		targetURL = "https://cp.cloudflare.com/generate_204"
	}
	if durationMs <= 0 {
		durationMs = 10000
	}
	if intervalMs <= 0 {
		intervalMs = 500
	}
	if maxSamples <= 0 {
		maxSamples = 32
	}

	tr := &http.Transport{
		TLSHandshakeTimeout: 4 * time.Second,
		DisableKeepAlives:   false,
		MaxIdleConns:        4,
		MaxIdleConnsPerHost: 4,
		IdleConnTimeout:     30 * time.Second,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
		},
		DialContext: func(dCtx context.Context, network, addr string) (net.Conn, error) {
			dest, err := corenet.ParseDestination(fmt.Sprintf("%s:%s", network, addr))
			if err != nil {
				return nil, err
			}
			return core.Dial(dCtx, inst, dest)
		},
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{Transport: tr}

	// Warm up Xray outbound + TLS 1.3 Keep-Alive session once before starting the 10s jitter clock.
	{
		wCtx, wCancel := context.WithTimeout(context.Background(), 4*time.Second)
		if wReq, wErr := http.NewRequestWithContext(wCtx, http.MethodGet, targetURL, nil); wErr == nil {
			wReq.Header.Set("User-Agent", "HotaruNet-Gaming/2.3")
			if wResp, doErr := client.Do(wReq); doErr == nil {
				_, _ = io.CopyN(io.Discard, wResp.Body, 1024)
				_ = wResp.Body.Close()
			}
		}
		wCancel()
	}

	rtts := make([]int64, 0, maxSamples)
	sent := 0
	consecutiveLosses := 0
	started := time.Now()
	deadline := started.Add(time.Duration(durationMs) * time.Millisecond)

	for time.Now().Before(deadline) && sent < maxSamples {
		tickStart := time.Now()
		sent++
		pCtx, pCancel := context.WithTimeout(context.Background(), 4*time.Second)
		req, rErr := http.NewRequestWithContext(pCtx, http.MethodGet, targetURL, nil)
		sampleOk := false
		if rErr == nil {
			req.Header.Set("User-Agent", "HotaruNet-Gaming/2.3")
			t0 := time.Now()
			resp, doErr := client.Do(req)
			if doErr == nil {
				_, copyErr := io.CopyN(io.Discard, resp.Body, 1024)
				_ = resp.Body.Close()
				if (copyErr == nil || copyErr == io.EOF) && (resp.StatusCode == http.StatusNoContent || resp.StatusCode == http.StatusOK) {
					rtt := time.Since(t0).Milliseconds()
					if rtt <= 0 {
						rtt = 1
					}
					rtts = append(rtts, rtt)
					sampleOk = true
				}
			}
		}
		pCancel()

		if sampleOk {
			consecutiveLosses = 0
		} else {
			consecutiveLosses++
			if consecutiveLosses >= 4 && len(rtts) == 0 {
				break
			}
		}

		now := time.Now()
		if !now.Before(deadline) {
			break
		}
		nextTick := tickStart.Add(time.Duration(intervalMs) * time.Millisecond)
		if nextTick.After(deadline) {
			nextTick = deadline
		}
		if sleepDur := nextTick.Sub(now); sleepDur > 15*time.Millisecond {
			time.Sleep(sleepDur)
		}
	}

	return rtts, sent, nil
}
