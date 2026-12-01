package main

import (
	"golang.org/x/sys/windows"
	"path/filepath"
)

func controllerUnenrolledBrokerIdle(string, string, *controllerSelection) (bool, error) {
	return false, nil
}

func quiesceUnstartedControllerUpdate(root string, next *controllerSelection) bool {
	idle, err := controllerActivationBrokerIdle(root, next)
	return err == nil && idle
}

func controllerActivationBrokerIdle(root string, next *controllerSelection) (bool, error) {
	task, err := inspectControllerWindowsTask(root, 0, "")
	if err != nil {
		return false, err
	}
	if !task.Exists {
		return true, nil
	}
	if task.State == 2 || task.State == 4 {
		return false, nil
	}
	receipt, err := readControllerStartupReceipt(root)
	if err != nil {
		return false, err
	}
	if receipt == nil || receipt.Kind != "windows-user-task" || receipt.ManifestSHA256 != next.ManifestSHA256 || receipt.Target != "\\"+controllerStartupName(root) {
		return false, nil
	}
	directory, err := windows.GetSystemDirectory()
	if err != nil {
		return false, err
	}
	raw, err := runControllerHostCommand(filepath.Join(directory, "schtasks.exe"), "/Query", "/TN", receipt.Target, "/XML")
	if err != nil {
		return false, err
	}
	return controllerBytesDigest(raw) == receipt.SHA256, nil
}
