//go:build linux || windows

package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

func discoverDesktopController() (*controllerAttachment, error) {
	authority, err := desktopControllerAuthority()
	if err != nil || authority == nil {
		return nil, err
	}
	return authority.attachment()
}

func requireControllerInstallerOwner() error {
	authority, err := desktopControllerAuthority()
	if err != nil {
		return err
	}
	if authority != nil {
		return desktopControllerUpdate()
	}
	return nil
}

func desktopControllerAuthority() (*scopedExecutionAuthority, error) {
	account, err := controllerAccount()
	if err != nil {
		return nil, err
	}
	unlock, err := controllerAccountLock(account)
	if err != nil {
		return nil, err
	}
	defer unlock()
	locator := account.LocatorDirectory
	root := filepath.Join(locator, "installation")
	layoutPath := filepath.Join(locator, "layout.json")
	selectionPath := filepath.Join(root, "selected.json")
	if _, err := os.Lstat(layoutPath); errors.Is(err, os.ErrNotExist) {
		var desktop bool
		if _, err := os.Lstat(selectionPath); err == nil {
			selected, _, err := readScopedExecutionDocument(selectionPath)
			if err != nil {
				return nil, err
			}
			desktop = desktopControllerSelection(selected)
		} else if !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		if _, claimErr := os.Lstat(filepath.Join(root, "layout-claim.json")); errors.Is(claimErr, os.ErrNotExist) {
			if desktop {
				return nil, controllerUnavailable("CONTROLLER_LAYOUT_MISSING", "The Saved Controller Layout Is Missing. Restore The Original Controller Layout And Folder Together, Then Reconnect")
			}
			return nil, nil
		} else if claimErr != nil {
			return nil, claimErr
		}
		var prove func(*controllerAccountLayout) error
		if desktop {
			prove = func(layout *controllerAccountLayout) error {
				_, err := sharedDesktopAuthority(account, layout).attachment()
				return err
			}
		}
		if err := resumeClaimedControllerLayout(root, account, prove); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	}
	raw, stamp, err := readScopedExecutionDocument(layoutPath)
	if err != nil {
		return nil, err
	}
	var header struct {
		Schema int `json:"schemaVersion"`
	}
	if err := json.Unmarshal(raw, &header); err != nil {
		return nil, err
	}
	if header.Schema == 2 {
		enrolled, err := parseScopedExecutionEnrollment(raw, account.ID)
		if err != nil {
			return nil, err
		}
		var scope string
		for _, candidate := range []string{"remotely/stable", "remotely/development"} {
			path := filepath.Join(locator, "scopes", candidate)
			if candidate != enrolled.adoptedScope() {
				if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
					continue
				} else if err != nil {
					return nil, err
				}
			}
			if scope != "" {
				return nil, controllerUnavailable("CONTROLLER_DESKTOP_SCOPE", "This Account Has Multiple Remotely Desktop Controller Channels. Connect Directly To The Intended Controller")
			}
			scope = candidate
		}
		if scope == "" {
			return nil, controllerUnavailable("CONTROLLER_DESKTOP_SCOPE", "This Account Has No Enrolled Remotely Desktop Controller. Open Remotely On The Host To Enroll It")
		}
		authority, err := openDesktopAuthority(account, scope, false)
		if err != nil {
			return nil, err
		}
		if err := authority.seal(account); err != nil {
			return nil, err
		}
		return authority, nil
	}
	if _, err := os.Lstat(selectionPath); errors.Is(err, os.ErrNotExist) {
		return nil, nil
	} else if err != nil {
		return nil, err
	}
	raw, _, err = readScopedExecutionDocument(selectionPath)
	if err != nil {
		return nil, err
	}
	if !desktopControllerSelection(raw) {
		return nil, nil
	}
	if err := resumeControllerAccountLayout(root, account); err != nil {
		return nil, err
	}
	layout, err := readControllerAccountLayout(root)
	if err != nil {
		return nil, err
	}
	authority := sharedDesktopAuthority(account, layout)
	authority.metadata = map[string]string{layoutPath: stamp}
	return authority, nil
}

func sharedDesktopAuthority(account *controllerAccountIdentity, layout *controllerAccountLayout) *scopedExecutionAuthority {
	return &scopedExecutionAuthority{account: layout.AccountID, layout: layout.LayoutID, locator: account.LocatorDirectory,
		install: layout.InstallPath, runtime: layout.RuntimePath, data: layout.UserDataPath, discovery: "controller.properties"}
}

func (authority *scopedExecutionAuthority) attachment() (*controllerAttachment, error) {
	path := filepath.Join(authority.runtime, authority.discovery)
	discovery, err := readControllerDiscoveryFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, desktopControllerUpdate()
	} else if err != nil {
		return nil, err
	}
	var attachment *controllerAttachment
	owner, err := authority.observeOwner(int(discovery.PID), func(endpoint *controllerDiscovery) error {
		info, err := inspectInstalledController(endpoint)
		if err != nil {
			return err
		}
		if err := controllerModernRegistry(authority.runtime, endpoint.ServiceID); err != nil {
			return err
		}
		attachment = &controllerAttachment{endpoint, path, "DESKTOP_MANAGED", "LOCAL_JAVA", info.MinimumProtocolVersion}
		return nil
	})
	if err != nil {
		return nil, controllerUnavailable("CONTROLLER_DESKTOP_OWNER", fmt.Sprintf("The Desktop Controller Could Not Be Verified. Open Its Original Desktop App And Reconnect. %v", err))
	}
	defer owner.close()
	if owner.scoped.discovery != discovery.SHA256 {
		return nil, errors.New("Desktop Controller Discovery Changed During Attachment")
	}
	return attachment, nil
}
