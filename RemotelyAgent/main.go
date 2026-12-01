package main

import (
	"flag"
	"fmt"
	"os"
)

const agentVersion = "1.4.0"
const deviceSupervisorCommand = "device-supervise"

var controllerBootstrapOnly string
var controllerExecutionHostCommand func([]string) error

func main() {
	if len(os.Args) < 2 {
		usage()
		os.Exit(2)
	}
	switch os.Args[1] {
	case "controller-install":
		cmdControllerInstall(os.Args[2:])
	case "controller-plan":
		cmdControllerPlan(os.Args[2:])
	case "controller-java":
		cmdControllerJava(os.Args[2:])
	case "controller-launch":
		cmdControllerLaunch(os.Args[2:])
	case "controller-update":
		cmdControllerUpdate(os.Args[2:])
	case "controller-legacy":
		cmdControllerLegacy(os.Args[2:])
	case "controller-discover":
		cmdControllerDiscover(os.Args[2:])
	case "controller-startup":
		cmdControllerStartup(os.Args[2:])
	case "controller-webrtc":
		if err := controllerPeer(os.Args[2:]); err != nil {
			os.Exit(1)
		}
	case "controller-execution-host":
		if controllerExecutionHostCommand == nil {
			fmt.Fprintln(os.Stderr, "The Native Execution Host Is Unavailable")
			os.Exit(2)
		}
		if err := controllerExecutionHostCommand(os.Args[2:]); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	default:
		if controllerBootstrap || controllerBootstrapOnly == "1" {
			fmt.Fprintln(os.Stderr, "Controller Bootstrap Accepts Install Operations Only")
			os.Exit(2)
			return
		}
		switch os.Args[1] {
		case "--version", "version":
			fmt.Println(agentVersion)
		case "serve":
			cmdServe(os.Args[2:])
		case "relay":
			cmdRelay(os.Args[2:])
		case deviceSupervisorCommand:
			cmdDeviceSupervisor(os.Args[2:])
		default:
			usage()
			os.Exit(2)
		}
	}
}

func usage() {
	fmt.Print(`remotely-agent ` + agentVersion + `
Usage:
  remotely-agent version
  remotely-agent serve --root <id=path> [--write-root <id>] [--execute-root <id>] [--archive-root <id>] [--origin <origin>] [--token-file <path>]
  remotely-agent relay --endpoint <wss://...> [--pairing-code <code>] --root <id=path> [--write-root <id>] [--execute-root <id>] [--archive-root <id>] [--credential-file <path>]
`)
}

func cmdDeviceSupervisor(args []string) {
	flags := flag.NewFlagSet(deviceSupervisorCommand, flag.ExitOnError)
	directory := flags.String("dir", "", "Instance directory")
	command := flags.String("command", "", "Startup command")
	_ = flags.Parse(args)
	if *directory == "" || *command == "" {
		os.Exit(2)
	}
	os.Exit(lifecycleSupervise(*directory, *command))
}
