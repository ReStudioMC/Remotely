package main

import (
	"errors"
	"path/filepath"
	"strings"
)

func controllerActivationBrokerIdle(root string, next *controllerSelection) (bool, error) {
	unit, err := controllerLinuxUnit(root)
	if err != nil {
		return false, nil
	}
	if next == nil {
		return unit["LoadState"] == "not-found" && unit["ActiveState"] == "inactive" && (unit["MainPID"] == "" || unit["MainPID"] == "0"), nil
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
	return controllerLinuxActivationStopped(root, unit, receipt)
}

func controllerUnenrolledBrokerIdle(root, home string, next *controllerSelection) (bool, error) {
	receipt, err := readControllerStartupReceipt(root)
	if err != nil {
		return false, err
	}
	target := filepath.Join(controllerSystemdDirectory(home), controllerStartupName(root)+".service")
	if receipt == nil || receipt.Kind != "systemd-user" || receipt.Policy != "ON_DEMAND" || receipt.ServiceID != "" || receipt.ManifestSHA256 != next.ManifestSHA256 || receipt.Target != target {
		return false, errors.New("The Unstarted Controller User Service Receipt Requires Recovery")
	}
	if err := controllerSecretPath(target); err != nil {
		return false, err
	}
	contents, err := readControllerBytes(target, 65536)
	if err != nil {
		return false, err
	}
	if controllerBytesDigest(contents) != receipt.SHA256 {
		return false, errors.New("The Unstarted Controller User Service Definition Requires Recovery")
	}
	unit, err := controllerLinuxUnit(root)
	if err != nil {
		return false, err
	}
	if unit["LoadState"] != "loaded" || unit["FragmentPath"] != receipt.Target {
		return false, errors.New("The Unstarted Controller User Service Identity Requires Recovery")
	}
	return controllerLinuxActivationStopped(root, unit, receipt)
}

func controllerLinuxActivationStopped(root string, unit map[string]string, receipt *controllerStartupReceipt) (bool, error) {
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
	job, err := runControllerHostCommand("/usr/bin/systemctl", "--user", "show", controllerStartupName(root)+".service", "--property=Job")
	if err != nil {
		return false, nil
	}
	value := strings.TrimSpace(string(job))
	return value == "Job=" || value == "Job=0" || value == "Job=[0 /]", nil
}
