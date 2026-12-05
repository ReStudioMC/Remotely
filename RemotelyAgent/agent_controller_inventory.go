//go:build linux || darwin || windows

package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
)

func controllerUUID() (string, error) {
	value := make([]byte, 16)
	if _, err := rand.Read(value); err != nil {
		return "", err
	}
	value[6] = value[6]&15 | 64
	value[8] = value[8]&63 | 128
	text := hex.EncodeToString(value)
	return text[:8] + "-" + text[8:12] + "-" + text[12:16] + "-" + text[16:20] + "-" + text[20:], nil
}

func controllerDefaultData(account *controllerAccountIdentity) (string, error) {
	return controllerAccountData(account)
}

func controllerKnownRuntimes(account *controllerAccountIdentity) ([]string, error) {
	data, err := controllerDefaultData(account)
	if err != nil {
		return nil, err
	}
	result := []string{filepath.Join(data, "shared", "runtime", "managed-process-controller"), filepath.Join(data, "shared", "runtime", "managed-process-controller-flatpak"), filepath.Join(data, "apps", "remotely", "runtime"), filepath.Join(account.Home, ".remotely", "controller", "runtime")}
	if runtime.GOOS == "linux" {
		base := filepath.Join(account.Home, ".var", "app")
		entries, err := os.ReadDir(base)
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		if len(entries) > 4096 {
			return nil, errors.New("Controller Sandbox Runtime Inventory Is Too Large")
		}
		for _, entry := range entries {
			if entry.Type()&os.ModeSymlink != 0 {
				return nil, errors.New("Controller Sandbox Inventory Has An Unproven Link")
			}
			if !entry.IsDir() {
				continue
			}
			result = append(result, filepath.Join(base, entry.Name(), "data", "restudio", "shared", "runtime", "managed-process-controller-flatpak"))
		}
	}
	return result, nil
}

func controllerCandidateLayout(root string, account *controllerAccountIdentity) (*controllerAccountLayout, []controllerProcessIdentity, error) {
	if err := resumeControllerAccountLayout(root, account); err != nil {
		return nil, nil, err
	}
	if _, err := os.Lstat(filepath.Join(account.LocatorDirectory, "layout.json")); err == nil {
		selected, err := readControllerAccountLayout(root)
		if err != nil {
			return nil, nil, err
		}
		processes, err := controllerRecordedProcesses(selected)
		return selected, processes, err
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, nil, err
	}
	known, err := controllerKnownRuntimes(account)
	if err != nil {
		return nil, nil, err
	}
	selected, err := controllerKnownRuntimeCandidate(known)
	if err != nil {
		return nil, nil, err
	}
	data, err := controllerDefaultData(account)
	if err != nil {
		return nil, nil, err
	}
	if selected == "" {
		selected = filepath.Join(data, "shared", "runtime", "managed-process-controller")
	} else {
		data = filepath.Dir(filepath.Dir(filepath.Dir(selected)))
	}
	id, err := controllerUUID()
	if err != nil {
		return nil, nil, err
	}
	layout := &controllerAccountLayout{SchemaVersion: 1, AccountID: account.ID, LayoutID: id, RuntimePath: selected, UserDataPath: data, InstallPath: root}
	processes, err := controllerRecordedProcesses(layout)
	return layout, processes, err
}

func controllerKnownRuntimeCandidate(known []string) (string, error) {
	selected := ""
	for _, path := range known {
		entries, err := os.ReadDir(path)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return "", errors.New("A Known Controller Runtime Cannot Be Inspected")
		}
		if err := controllerSecurePath(path, true); err != nil {
			return "", err
		}
		if len(entries) == 0 {
			continue
		}
		if selected != "" && selected != path {
			return "", errors.New("Multiple Existing Controller Runtimes Require Exact Owner Recovery")
		}
		selected = path
	}
	if selected != "" {
		parent := filepath.Dir(selected)
		if filepath.Base(parent) != "runtime" || filepath.Base(filepath.Dir(parent)) != "shared" || !strings.HasPrefix(filepath.Base(selected), "managed-process-controller") {
			return "", errors.New("Existing Controller User Data Requires Authenticated Local Layout Adoption")
		}
	}
	return selected, nil
}

func controllerRecordedProcesses(layout *controllerAccountLayout) ([]controllerProcessIdentity, error) {
	if _, err := os.Lstat(filepath.Join(layout.RuntimePath, "controller.properties")); errors.Is(err, os.ErrNotExist) {
		return nil, nil
	} else if err != nil {
		return nil, err
	}
	discovery, err := readControllerLegacyDiscovery(layout.RuntimePath)
	if err != nil {
		return nil, err
	}
	watch, err := observeControllerProcess(discovery.PID)
	if err != nil {
		if controllerRuntimeReleased(layout) {
			return nil, nil
		}
		return nil, err
	}
	defer watch.close()
	process := watch.identity()
	if process.RuntimePath != layout.RuntimePath || process.AccountID != layout.AccountID {
		if controllerRuntimeReleased(layout) {
			return nil, nil
		}
		return nil, errors.New("Recorded Controller Owner Does Not Match Its Layout")
	}
	return []controllerProcessIdentity{process}, nil
}

func controllerRuntimeReleased(layout *controllerAccountLayout) bool {
	unlock, err := controllerFileLockWait(filepath.Join(layout.RuntimePath, "service.lock"), false)
	if err != nil {
		return false
	}
	unlock()
	return true
}

func publishControllerAccountLayout(account *controllerAccountIdentity, layout *controllerAccountLayout, processes []controllerProcessIdentity) error {
	if layout.AccountID != account.ID || layout.InstallPath != filepath.Join(account.LocatorDirectory, "installation") {
		return errors.New("Controller Layout Claim Identity Changed")
	}
	if err := controllerCreateStartupParents(filepath.Join(layout.UserDataPath, ".controller-parent")); err != nil {
		return err
	}
	if err := controllerCreateStartupParents(filepath.Join(layout.RuntimePath, ".controller-parent")); err != nil {
		return err
	}
	for _, path := range []string{layout.UserDataPath, layout.RuntimePath} {
		if err := controllerSecurePath(path, true); err != nil {
			return err
		}
	}
	if claim, err := readControllerLayoutClaim(layout.InstallPath); err != nil {
		return err
	} else if claim != nil {
		if claim.Layout != *layout {
			return errors.New("Original Controller Layout Claim Must Remain Unchanged")
		}
		return resumeControllerAccountLayout(layout.InstallPath, account)
	}
	raw, err := json.Marshal(layout)
	if err != nil {
		return err
	}
	if _, err := parseControllerAccountLayout(layout.InstallPath, raw); err != nil {
		return err
	}
	roots, err := controllerLayoutRoots(layout)
	if err != nil {
		return err
	}
	observed := append([]controllerProcessIdentity{}, processes...)
	sort.Slice(observed, func(i, j int) bool { return observed[i].PID < observed[j].PID })
	claim := controllerLayoutClaim{SchemaVersion: 2, AccountID: account.ID, Layout: *layout, ObservedProcesses: observed, OwnershipScope: "SELECTED_RUNTIME", ClaimedAt: controllerNow(), LayoutBytes: raw, Roots: roots}
	if err := writeControllerJSON(layout.InstallPath, "layout-claim.json", claim); err != nil {
		return err
	}
	if err := resumeControllerAccountLayout(layout.InstallPath, account); err != nil {
		return err
	}
	return syncControllerDirectory(account.LocatorDirectory)
}

func ensureControllerAccountLayout(root string, account *controllerAccountIdentity, preserve bool) (*controllerAccountLayout, error) {
	if err := resumeControllerAccountLayout(root, account); err != nil {
		return nil, err
	}
	if _, err := os.Lstat(filepath.Join(account.LocatorDirectory, "layout.json")); err == nil {
		return readControllerAccountLayout(root)
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	candidate, processes, err := controllerCandidateLayout(root, account)
	if err != nil {
		return nil, err
	}
	if len(processes) != 0 {
		return nil, errors.New("The Existing Controller Requires Explicit Original Owner Retirement Approval")
	}
	if err := controllerCreateStartupParents(filepath.Join(candidate.UserDataPath, ".controller-parent")); err != nil {
		return nil, err
	}
	if err := controllerCreateStartupParents(filepath.Join(candidate.RuntimePath, ".controller-parent")); err != nil {
		return nil, err
	}
	owner, err := controllerFileLock(filepath.Join(candidate.RuntimePath, "service.lock"))
	if err != nil {
		return nil, err
	}
	defer owner()
	if _, err := controllerAdoptRuntimeForLaunch(root, candidate.RuntimePath, account, preserve); err != nil {
		return nil, err
	}
	if err := publishControllerAccountLayout(account, candidate, processes); err != nil {
		return nil, err
	}
	return candidate, nil
}

func controllerAdoptRuntimeForLaunch(root, runtimeDir string, account *controllerAccountIdentity, preserve bool) (string, error) {
	if preserve {
		return "", requireUnstartedController(root, account, runtimeDir)
	}
	serviceID, err := controllerAdoptRuntime(root, runtimeDir)
	if runtime.GOOS == "linux" && errors.Is(err, errControllerRuntimeLaunchLog) {
		return "", requireUnstartedController(root, account, runtimeDir)
	}
	return serviceID, err
}

func controllerAdoptRuntime(root, runtimeDir string) (string, error) {
	modern := filepath.Join(runtimeDir, "controller-state")
	if _, err := os.Lstat(modern); err == nil {
		if err := controllerPrivateRoot(modern); err != nil {
			return "", err
		}
		_, serviceID, err := readControllerRegistryIdentity(runtimeDir)
		if err != nil {
			return "", err
		}
		receipt, _, err := readControllerRetirement(runtimeDir)
		if err != nil {
			return "", err
		}
		if err := requireControllerRetirementFloor(nil, receipt); err != nil {
			return "", err
		}
		if receipt == nil || receipt.State != "SETTLED" && receipt.State != "PARKED" || receipt.ServiceID != serviceID || receipt.OperationID == "" || receipt.Epoch == "" {
			return "", errors.New("Existing Modern Controller Requires Its Original Settled Retirement And Registry Identity")
		}
		return serviceID, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	if _, err := os.Lstat(filepath.Join(runtimeDir, "retirement.json")); err == nil {
		return "", errors.New("Existing Controller Retirement Has No Matching Registry. Preserve Owner Recovery")
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	legacy, err := readControllerLegacyRetirement(root)
	if err != nil {
		return "", err
	}
	if legacy != nil {
		if legacy.State != "TERMINAL" || legacy.Original.Layout.RuntimePath != runtimeDir || legacy.Original.Layout.InstallPath != root || legacy.Original.Process.AccountID != controllerCurrentAccountID() {
			return "", errors.New("Original Legacy Owner Retirement Requires Recovery")
		}
		return "", nil
	}
	admitted, err := controllerAdoptStoppedRuntime(root, runtimeDir)
	if err != nil {
		return "", err
	}
	if admitted {
		return "", nil
	}
	return "", controllerEmptyRuntime(runtimeDir)
}
