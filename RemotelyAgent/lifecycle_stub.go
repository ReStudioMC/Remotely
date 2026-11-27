//go:build !linux && !darwin && !freebsd && !windows

package main

import (
	"fmt"
	"os"
)

func lifecycleSupervise(dir, command string) int {
	fmt.Fprintln(os.Stderr, "Device Lifecycle Is Unavailable On This Platform")
	return 1
}
