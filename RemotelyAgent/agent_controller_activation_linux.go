package main

import "strings"

func controllerActivationBrokerIdle(root string, next *controllerSelection) (bool, error) {
	unit, err := controllerLinuxUnit(root)
	if err != nil {
		return false, nil
	}
	if unit["LoadState"] == "not-found" {
		return true, nil
	}
	receipt, err := readControllerStartupReceipt(root)
	if err != nil {
		return false, err
	}
	if receipt == nil || receipt.Kind != "systemd-user" || receipt.ManifestSHA256 != next.ManifestSHA256 || unit["FragmentPath"] != receipt.Target {
		return false, nil
	}
	if unit["MainPID"] != "0" || unit["ActiveState"] != "inactive" && unit["ActiveState"] != "failed" {
		return false, nil
	}
	raw, err := readControllerBytes(receipt.Target, 65536)
	if err != nil {
		return false, err
	}
	if controllerBytesDigest(raw) != receipt.SHA256 {
		return false, nil
	}
	job, err := runControllerHostCommand("/usr/bin/systemctl", "--user", "show", controllerStartupName(root)+".service", "--property=Job", "--value")
	if err != nil {
		return false, nil
	}
	value := strings.TrimSpace(string(job))
	return value == "0" || value == "[0 /]", nil
}
