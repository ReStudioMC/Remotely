package main

import "regexp"

func controllerUnenrolledBrokerIdle(string, string, *controllerSelection) (bool, error) {
	return false, nil
}

func quiesceUnstartedControllerUpdate(root string, next *controllerSelection) bool {
	idle, err := controllerActivationBrokerIdle(root, next)
	return err == nil && idle
}

func controllerActivationBrokerIdle(root string, next *controllerSelection) (bool, error) {
	receipt, err := requireControllerBrokerReceipt(root, next)
	if err != nil || receipt.Kind != "launch-agent" {
		return false, err
	}
	current, err := readControllerBytes(receipt.Target, 65536)
	if err != nil || controllerBytesDigest(current) != receipt.SHA256 {
		return false, err
	}
	loaded := receipt.LoadedTarget
	if loaded == "" {
		loaded = receipt.Target
	}
	status, err := runControllerHostCommand("/bin/launchctl", "print", controllerDarwinJob(root))
	if err != nil {
		return false, err
	}
	path := regexp.MustCompile(`(?m)^\s*path = (.+?)\s*$`).FindSubmatch(status)
	return len(path) == 2 && string(path[1]) == loaded && regexp.MustCompile(`(?m)^\s*state = not running\s*$`).Match(status) &&
		!regexp.MustCompile(`(?m)^\s*pid = [1-9][0-9]*\s*$`).Match(status), nil
}
