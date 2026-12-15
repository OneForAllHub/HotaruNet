package main

/*
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
*/
import "C"
import (
	"fmt"
	"unsafe"
)

func recoverFFI(rc *C.int) {
	if r := recover(); r != nil {
		manager.SetLastError(fmt.Errorf("core panic recovered: %v", r))
		*rc = -1
	}
}

//export HotaruInitEnv
func HotaruInitEnv(assetDir *C.char) C.int {
	dir := ""
	if assetDir != nil {
		dir = C.GoString(assetDir)
	}
	if err := manager.InitEnv(dir); err != nil {
		return -1
	}
	return 0
}

//export HotaruStartCore
func HotaruStartCore(configJSON *C.char) (rc C.int) {
	defer recoverFFI(&rc)
	if configJSON == nil {
		return -1
	}
	cfg := C.GoString(configJSON)
	if err := manager.StartCore(cfg); err != nil {
		return -1
	}
	return 0
}

//export HotaruReloadCore
func HotaruReloadCore(configJSON *C.char) (rc C.int) {
	defer recoverFFI(&rc)
	if configJSON == nil {
		return -1
	}
	cfg := C.GoString(configJSON)
	if err := manager.ReloadCore(cfg); err != nil {
		return -1
	}
	return 0
}

//export HotaruStopCore
func HotaruStopCore() C.int {
	manager.StopCore()
	return 0
}

//export HotaruQueryTraffic
func HotaruQueryTraffic(outUp *C.uint64_t, outDown *C.uint64_t, outRunning *C.int32_t) C.int {
	up, down, running := manager.QueryTraffic()
	if outUp != nil {
		*outUp = C.uint64_t(up)
	}
	if outDown != nil {
		*outDown = C.uint64_t(down)
	}
	if outRunning != nil {
		if running {
			*outRunning = 1
		} else {
			*outRunning = 0
		}
	}
	return 0
}

//export HotaruProbeLive
func HotaruProbeLive(
	targetURL *C.char,
	maxBytes C.int32_t,
	timeoutMs C.int32_t,
	outCode *C.int32_t,
	outBytes *C.int32_t,
	outElapsedMs *C.int64_t,
	outValid *C.int32_t,
	outRestricted *C.int32_t,
) (rc C.int) {
	defer recoverFFI(&rc)
	if targetURL == nil {
		return -1
	}
	res, err := manager.ProbeLive(C.GoString(targetURL), int(maxBytes), int(timeoutMs))
	if err != nil {
		return -1
	}
	if outCode != nil {
		*outCode = C.int32_t(res.Code)
	}
	if outBytes != nil {
		*outBytes = C.int32_t(res.Bytes)
	}
	if outElapsedMs != nil {
		*outElapsedMs = C.int64_t(res.ElapsedMs)
	}
	if outValid != nil {
		if res.ValidPayload {
			*outValid = 1
		} else {
			*outValid = 0
		}
	}
	if outRestricted != nil {
		if res.Restricted {
			*outRestricted = 1
		} else {
			*outRestricted = 0
		}
	}
	return 0
}

//export HotaruProbeOutbound
func HotaruProbeOutbound(
	configJSON *C.char,
	targetURL *C.char,
	maxBytes C.int32_t,
	timeoutMs C.int32_t,
	outLatencyMs *C.int64_t,
	outBytes *C.int32_t,
	outElapsedMs *C.int64_t,
	outValid *C.int32_t,
) (rc C.int) {
	defer recoverFFI(&rc)
	if configJSON == nil || targetURL == nil {
		return -1
	}
	cfg := C.GoString(configJSON)
	res, err := ProbeOutbound(cfg, C.GoString(targetURL), int(maxBytes), int(timeoutMs))
	if err != nil {
		return -1
	}
	if outLatencyMs != nil {
		*outLatencyMs = C.int64_t(res.LatencyMs)
	}
	if outBytes != nil {
		*outBytes = C.int32_t(res.Bytes)
	}
	if outElapsedMs != nil {
		*outElapsedMs = C.int64_t(res.ElapsedMs)
	}
	if outValid != nil {
		if res.ValidPayload {
			*outValid = 1
		} else {
			*outValid = 0
		}
	}
	return 0
}

//export HotaruProbeOutboundTwoPhase
func HotaruProbeOutboundTwoPhase(
	configJSON *C.char,
	waveURL *C.char,
	waveBytes C.int32_t,
	waveTimeoutMs C.int32_t,
	sustainedURL *C.char,
	sustainedBytes C.int32_t,
	sustainedTimeoutMs C.int32_t,
	outWaveLatencyMs *C.int64_t,
	outWaveBytes *C.int32_t,
	outWaveElapsedMs *C.int64_t,
	outWaveValid *C.int32_t,
	outSustLatencyMs *C.int64_t,
	outSustBytes *C.int32_t,
	outSustElapsedMs *C.int64_t,
	outSustValid *C.int32_t,
) (rc C.int) {
	defer recoverFFI(&rc)
	if configJSON == nil || waveURL == nil {
		return -1
	}
	sURL := ""
	if sustainedURL != nil {
		sURL = C.GoString(sustainedURL)
	}
	wOut, sOut, err := ProbeOutboundTwoPhase(
		C.GoString(configJSON),
		C.GoString(waveURL),
		int(waveBytes),
		int(waveTimeoutMs),
		sURL,
		int(sustainedBytes),
		int(sustainedTimeoutMs),
	)
	if err != nil {
		return -1
	}
	if outWaveLatencyMs != nil {
		*outWaveLatencyMs = C.int64_t(wOut.LatencyMs)
	}
	if outWaveBytes != nil {
		*outWaveBytes = C.int32_t(wOut.Bytes)
	}
	if outWaveElapsedMs != nil {
		*outWaveElapsedMs = C.int64_t(wOut.ElapsedMs)
	}
	if outWaveValid != nil {
		if wOut.ValidPayload {
			*outWaveValid = 1
		} else {
			*outWaveValid = 0
		}
	}
	if outSustLatencyMs != nil {
		*outSustLatencyMs = C.int64_t(sOut.LatencyMs)
	}
	if outSustBytes != nil {
		*outSustBytes = C.int32_t(sOut.Bytes)
	}
	if outSustElapsedMs != nil {
		*outSustElapsedMs = C.int64_t(sOut.ElapsedMs)
	}
	if outSustValid != nil {
		if sOut.ValidPayload {
			*outSustValid = 1
		} else {
			*outSustValid = 0
		}
	}
	return 0
}

//export HotaruProbeGaming
func HotaruProbeGaming(
	configJSON *C.char,
	targetURL *C.char,
	durationMs C.int32_t,
	intervalMs C.int32_t,
	outRtts *C.int64_t,
	maxRtts C.int32_t,
	outSent *C.int32_t,
	outReceived *C.int32_t,
) (rc C.int) {
	defer recoverFFI(&rc)
	if configJSON == nil || outRtts == nil || maxRtts <= 0 {
		return -1
	}
	u := ""
	if targetURL != nil {
		u = C.GoString(targetURL)
	}
	rtts, sent, err := ProbeOutboundGaming(C.GoString(configJSON), u, int(durationMs), int(intervalMs), int(maxRtts))
	if err != nil {
		return -1
	}
	if outSent != nil {
		*outSent = C.int32_t(sent)
	}
	n := len(rtts)
	if n > int(maxRtts) {
		n = int(maxRtts)
	}
	if outReceived != nil {
		*outReceived = C.int32_t(n)
	}
	if n > 0 {
		dst := unsafe.Slice((*C.int64_t)(unsafe.Pointer(outRtts)), int(maxRtts))
		for i := 0; i < n; i++ {
			dst[i] = C.int64_t(rtts[i])
		}
	}
	return 0
}

//export HotaruLastError
func HotaruLastError(buf *C.char, bufLen C.int32_t) C.int {
	if buf == nil || bufLen <= 0 {
		return 0
	}
	msg := manager.LastError()
	raw := []byte(msg)
	maxCopy := int(bufLen) - 1
	if len(raw) > maxCopy {
		raw = raw[:maxCopy]
	}
	dst := unsafe.Slice((*byte)(unsafe.Pointer(buf)), int(bufLen))
	copy(dst, raw)
	dst[len(raw)] = 0
	return C.int(len(raw))
}

func main() {}
