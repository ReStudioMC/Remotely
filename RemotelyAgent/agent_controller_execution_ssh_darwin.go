package main

import "path/filepath"

func controllerSSHExecutionPlatform(string) bool { return false }

func discoverDesktopController() (*controllerAttachment, error) { return nil, nil }

func requireControllerInstallerOwner() error {
	account, err := controllerAccount()
	if err != nil {
		return err
	}
	_, err = readControllerSelection(filepath.Join(account.LocatorDirectory, "installation"))
	return err
}
