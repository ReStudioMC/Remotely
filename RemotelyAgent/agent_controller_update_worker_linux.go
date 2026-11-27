package main

import "strings"

func startControllerUpdateWorker(root, executable, operation string, args []string) error {
	unlock, err := lockControllerUpdateWorkerLaunch(root, executable, operation, args)
	if err != nil {
		return err
	}
	defer unlock()
	if err := controllerLinuxLifetime(); err != nil {
		return err
	}
	environment, err := controllerHostEnvironment("/usr/bin/systemctl")
	if err != nil {
		return err
	}
	if err := controllerSecurePath("/usr/bin/systemd-run", false); err != nil {
		return err
	}
	unit := controllerUpdateWorkerName(root) + ".service"
	description := "Controller Update " + operation + " " + controllerCommandIdentity(executable, args, root)
	command := []string{"--user", "--quiet", "--collect", "--unit=" + unit, "--description=" + description,
		"--property=Type=exec", "--property=RuntimeMaxSec=30min", "--property=UMask=0077",
		"--property=UnsetEnvironment=LD_PRELOAD LD_LIBRARY_PATH", "--setenv=LANG=C", "--setenv=LC_ALL=C",
		"--working-directory=" + root, "--", executable}
	command = append(command, args...)
	if _, err := runControllerHostWithEnvironment("/usr/bin/systemd-run", environment, command...); err != nil {
		if controllerUpdateLinuxWorkerRunning(environment, unit, description) {
			return nil
		}
		return controllerBrokerFailure(err)
	}
	return nil
}

func controllerUpdateLinuxWorkerRunning(environment []string, unit, description string) bool {
	raw, err := runControllerHostWithEnvironment("/usr/bin/systemctl", environment, "--user", "show", unit,
		"--property=Transient,Description,ActiveState")
	if err != nil {
		return false
	}
	state := make(map[string]string)
	for _, line := range strings.Split(strings.TrimSpace(string(raw)), "\n") {
		key, value, ok := strings.Cut(line, "=")
		if !ok {
			return false
		}
		state[key] = value
	}
	return state["Transient"] == "yes" && state["Description"] == description &&
		(state["ActiveState"] == "active" || state["ActiveState"] == "activating")
}
