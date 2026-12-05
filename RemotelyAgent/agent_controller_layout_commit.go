//go:build linux || darwin || windows

package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
)

type controllerLayoutRoot struct {
	Path     string `json:"path"`
	Identity string `json:"identity"`
}

type controllerLayoutClaim struct {
	SchemaVersion     int                         `json:"schemaVersion"`
	AccountID         string                      `json:"accountId"`
	Layout            controllerAccountLayout     `json:"layout"`
	ObservedProcesses []controllerProcessIdentity `json:"observedProcesses"`
	OwnershipScope    string                      `json:"ownershipScope"`
	ClaimedAt         string                      `json:"claimedAt"`
	LayoutBytes       []byte                      `json:"layoutBytes,omitempty"`
	Roots             []controllerLayoutRoot      `json:"roots,omitempty"`
}

func controllerLayoutRoots(layout *controllerAccountLayout) ([]controllerLayoutRoot, error) {
	roots := []controllerLayoutRoot{}
	for _, path := range []string{filepath.Dir(layout.InstallPath), layout.InstallPath, layout.RuntimePath, layout.UserDataPath} {
		identity, err := controllerLayoutRootIdentity(path)
		if err != nil {
			return nil, err
		}
		roots = append(roots, controllerLayoutRoot{path, identity})
	}
	return roots, nil
}

func readControllerLayoutClaim(root string) (*controllerLayoutClaim, error) {
	path := filepath.Join(root, "layout-claim.json")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return nil, nil
	} else if err != nil {
		return nil, err
	}
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 1048576)
	if err != nil {
		return nil, err
	}
	var header struct {
		SchemaVersion int `json:"schemaVersion"`
	}
	if err := json.Unmarshal(raw, &header); err != nil {
		return nil, err
	}
	fields := []string{"schemaVersion", "accountId", "layout", "observedProcesses", "ownershipScope", "claimedAt"}
	if header.SchemaVersion == 2 {
		fields = append(fields, "layoutBytes", "roots")
	} else if header.SchemaVersion != 1 {
		return nil, errors.New("Controller Layout Claim Version Changed")
	}
	var claim controllerLayoutClaim
	if err := decodeControllerNullableRecord(raw, &claim, fields, []string{"observedProcesses"}); err != nil {
		return nil, err
	}
	if claim.AccountID != controllerCurrentAccountID() || claim.Layout.AccountID != claim.AccountID || claim.Layout.InstallPath != root || claim.OwnershipScope != "SELECTED_RUNTIME" || claim.ClaimedAt == "" {
		return nil, errors.New("Controller Layout Claim Identity Changed")
	}
	expected, err := json.Marshal(claim.Layout)
	if err != nil {
		return nil, err
	}
	if claim.SchemaVersion == 1 {
		claim.LayoutBytes = expected
	} else if !bytes.Equal(expected, claim.LayoutBytes) {
		return nil, errors.New("Controller Layout Claim Bytes Changed")
	}
	return &claim, nil
}

func resumeControllerAccountLayout(root string, account *controllerAccountIdentity) error {
	return resumeClaimedControllerLayout(root, account, nil)
}

func resumeClaimedControllerLayout(root string, account *controllerAccountIdentity, prove func(*controllerAccountLayout) error) error {
	claim, err := readControllerLayoutClaim(root)
	if err != nil || claim == nil {
		return err
	}
	if claim.AccountID != account.ID || filepath.Dir(root) != account.LocatorDirectory {
		return errors.New("Controller Layout Claim Account Changed")
	}
	if _, err := parseControllerAccountLayout(root, claim.LayoutBytes); err != nil {
		return err
	}
	if claim.SchemaVersion == 2 {
		roots, err := controllerLayoutRoots(&claim.Layout)
		if err != nil {
			return err
		}
		if !reflect.DeepEqual(roots, claim.Roots) {
			return errors.New("Controller Layout Claim Native Roots Changed")
		}
	}
	path := filepath.Join(account.LocatorDirectory, "layout.json")
	if _, err := os.Lstat(path); err == nil {
		if err := controllerSecretPath(path); err != nil {
			return err
		}
		raw, err := readControllerBytes(path, 65536)
		if err != nil {
			return err
		}
		if !bytes.Equal(raw, claim.LayoutBytes) {
			return errors.New("Original Controller Layout Claim Bytes Changed")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	} else {
		if claim.SchemaVersion != 2 {
			return errors.New("Original Controller Layout Claim Requires Its Published Layout")
		}
		if prove != nil {
			if err := prove(&claim.Layout); err != nil {
				return err
			}
		}
		if err := publishControllerNewFile(path, claim.LayoutBytes); err != nil {
			return err
		}
		if err := syncControllerDirectory(account.LocatorDirectory); err != nil {
			return err
		}
	}
	if err := controllerAccountPublishLayout(account, claim.LayoutBytes); err != nil {
		return err
	}
	return syncControllerDirectory(account.LocatorDirectory)
}

func publishControllerNewFile(path string, raw []byte) error {
	stage, err := controllerCreateTemporary(filepath.Dir(path), ".commit-")
	if err != nil {
		return err
	}
	temporary := stage.Name()
	defer os.Remove(temporary)
	_, writeErr := stage.Write(raw)
	syncErr := stage.Sync()
	closeErr := stage.Close()
	if writeErr != nil {
		return writeErr
	}
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	if err := controllerProtectNewPath(temporary, false); err != nil {
		return err
	}
	if err := controllerCommitNewFile(temporary, path); err != nil {
		return err
	}
	return syncControllerDirectory(filepath.Dir(path))
}
