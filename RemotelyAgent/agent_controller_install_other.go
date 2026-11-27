//go:build !linux && !darwin && !windows

package main

import (
	"fmt"
	"os"
)

func unavailableControllerInstall() {
	fmt.Fprintln(os.Stderr,"Controller Installation Is Unavailable On This Platform")
	os.Exit(2)
}

func cmdControllerInstall(args []string) { unavailableControllerInstall() }
func cmdControllerPlan(args []string) { unavailableControllerInstall() }
func cmdControllerJava(args []string) { unavailableControllerInstall() }
func cmdControllerLaunch(args []string) { unavailableControllerInstall() }
func cmdControllerUpdate(args []string) { unavailableControllerInstall() }
func cmdControllerDiscover(args []string) { unavailableControllerInstall() }
func cmdControllerStartup(args []string) { unavailableControllerInstall() }

func cmdControllerLegacy(args []string) { unavailableControllerInstall() }
