//go:build !windows

package main

import "os/exec"

func hideSubprocessWindow(_ *exec.Cmd) {}
