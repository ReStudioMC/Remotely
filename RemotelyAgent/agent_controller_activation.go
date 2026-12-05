//go:build linux || darwin || windows

package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strconv"
	"strings"
	"time"
)

type controllerActivation struct {
	SchemaVersion int                        `json:"schemaVersion"`
	State         string                     `json:"state"`
	Epoch         string                     `json:"epoch,omitempty"`
	Previous      *controllerSelection       `json:"previous"`
	Next          *controllerSelection       `json:"next"`
	Prior         string                     `json:"priorRetirementSha256,omitempty"`
	Error         string                     `json:"error,omitempty"`
	Owner         *controllerProcessIdentity `json:"owner,omitempty"`
	LockIdentity  string                     `json:"lockIdentity,omitempty"`
}

func readControllerActivation(root string) (*controllerActivation, []byte, error) {
	activation, raw, err := readControllerActivationRecord(root)
	if err != nil || activation == nil {
		return nil, raw, err
	}
	switch activation.State {
	case "READY", "ROLLED_BACK", "RETIRED":
		return nil, raw, nil
	default:
		return activation, raw, nil
	}
}

func readControllerActivationRecord(root string) (*controllerActivation, []byte, error) {
	path := filepath.Join(root, "activation.pending.json")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return nil, nil, nil
	} else if err != nil {
		return nil, nil, err
	}
	if err := controllerSecretPath(path); err != nil {
		return nil, nil, err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil {
		return nil, nil, err
	}
	var header struct {
		State string `json:"state"`
	}
	if err := json.Unmarshal(raw, &header); err != nil {
		return nil, nil, err
	}
	var values map[string]json.RawMessage
	if err := json.Unmarshal(raw, &values); err != nil {
		return nil, nil, err
	}
	terminal := header.State == "READY" || header.State == "ROLLED_BACK" || header.State == "RETIRED"
	fields := []string{"schemaVersion", "state", "previous", "next"}
	if header.State == "READY" {
		fields = []string{"schemaVersion", "state", "next", "epoch"}
	} else if header.State == "ROLLED_BACK" && values["lockIdentity"] != nil {
		fields = append(fields, "lockIdentity")
	} else if !terminal {
		for _, optional := range []string{"priorRetirementSha256", "error", "owner", "lockIdentity"} {
			if _, exists := values[optional]; exists {
				fields = append(fields, optional)
			}
		}
	}
	var pending controllerActivation
	if err := decodeControllerNullableRecord(raw, &pending, fields, []string{"previous"}); err != nil {
		return nil, nil, err
	}
	if pending.SchemaVersion != 1 || pending.State != "PREPARED" && pending.State != "SELECTED" && pending.State != "RECOVERY" && !terminal || pending.Next == nil {
		return nil, nil, errors.New("Controller Activation Phase Changed")
	}
	for _, selected := range []*controllerSelection{pending.Next, pending.Previous} {
		if selected == nil {
			continue
		}
		encoded, err := json.Marshal(selected)
		if err != nil {
			return nil, nil, err
		}
		if _, err := parseControllerSelection(encoded); err != nil {
			return nil, nil, err
		}
	}
	if pending.State == "READY" {
		if pending.Epoch == "" || pending.Epoch != pending.Next.Epoch {
			return nil, nil, errors.New("Controller Ready Activation Epoch Changed")
		}
		return &pending, raw, nil
	}
	if pending.Previous == nil && pending.Next.Previous != "" || pending.Previous != nil && (pending.Next.Previous != pending.Previous.ManifestSHA256 || pending.Previous.ServiceID != "" && pending.Next.ServiceID != pending.Previous.ServiceID) {
		return nil, nil, errors.New("Controller Activation Handoff Identity Changed")
	}
	return &pending, raw, nil
}

func restoreControllerDiscoverySelection(root, runtimeDir string, observed *controllerDiscovery, info *controllerRemoteInfo) (*controllerSelection, error) {
	missing := controllerUnavailable("CONTROLLER_SELECTION_MISSING", "The Running Controller Has No Selection And Its Original Owner Could Not Be Verified. Recover The Original Selection On The SSH Host")
	if runtime.GOOS != "linux" || info.Ready != "READY" {
		return nil, missing
	}
	account, err := controllerAccount()
	if err != nil || root != filepath.Join(account.LocatorDirectory, "installation") {
		return nil, missing
	}
	busy := controllerUnavailable("CONTROLLER_SELECTION_BUSY", "The Controller Selection Could Not Be Rechecked While An Owner Operation Holds The Installation. Retry Discovery")
	updateUnlock, err := controllerFileLock(filepath.Join(root, "ssh-update.lock"))
	if err != nil {
		return nil, busy
	}
	defer updateUnlock()
	accountUnlock, installUnlock, err := lockControllerInstallation(account, root)
	if err != nil {
		return nil, busy
	}
	defer accountUnlock()
	defer installUnlock()
	selected, err := readControllerSelection(root)
	if err != nil {
		return nil, controllerSelectionRecovery(root)
	}
	if selected != nil {
		return selected, nil
	}
	path := filepath.Join(root, "selected.json")
	publication := controllerUnavailable("CONTROLLER_SELECTION_PUBLICATION", "The Missing Controller Selection Has An Unsettled Publication. Complete The Original Owner Recovery Before SSH Setup")
	document, err := controllerDocumentPublication(path)
	if err != nil {
		return nil, publication
	}
	if stamp, err := document.snapshot(); err != nil || stamp != ([5]string{}) {
		return nil, publication
	}
	update, err := readControllerUpdate(root)
	if err != nil || update != nil && update.Phase != "DONE" {
		return nil, publication
	}
	retirement, err := readControllerLegacyRetirement(root)
	if err != nil || retirement != nil && retirement.State != "TERMINAL" {
		return nil, publication
	}
	layout, err := readControllerAccountLayout(root)
	if err != nil || layout.AccountID != account.ID || layout.RuntimePath != runtimeDir {
		return nil, missing
	}
	discovery, err := readControllerDiscovery(runtimeDir)
	if err != nil || *discovery != *observed {
		return nil, missing
	}
	activation, _, err := readControllerActivationRecord(root)
	if err != nil || activation == nil || activation.State != "READY" {
		return nil, missing
	}
	selected = activation.Next
	if selected.ServiceID != discovery.ServiceID || selected.Epoch != discovery.Epoch || selected.LaunchID != discovery.LaunchID || selected.BuildID != discovery.Build {
		return nil, missing
	}
	active, activeStamp, err := readControllerRetirement(runtimeDir)
	if err != nil || active == nil || active.State != "ACTIVE" || active.OperationID != "" ||
		active.ManifestSHA256 != selected.ManifestSHA256 || active.ReleaseID != selected.ReleaseID || active.BuildID != selected.BuildID ||
		active.ServiceID != selected.ServiceID || active.Epoch != selected.Epoch || selected.claims() != (active.SchemaVersion == controllerClaimRetirement) {
		return nil, missing
	}
	if err := controllerModernRegistry(runtimeDir, selected.ServiceID); err != nil {
		return nil, missing
	}
	release := filepath.Join(root, "releases", selected.ManifestSHA256)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), selected.ManifestSHA256)
	if err != nil || manifest.BuildID != selected.BuildID || manifest.ReleaseID != selected.ReleaseID ||
		manifest.ProtocolVersion != info.ProtocolVersion || manifest.MinimumProtocolVersion != info.MinimumProtocolVersion {
		return nil, missing
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return nil, missing
	}
	if err := verifyControllerFile(selected.JavaPath, selected.JavaSHA256, selected.JavaBytes); err != nil {
		return nil, missing
	}
	receipt, err := requireControllerBrokerReceipt(root, selected)
	if err != nil || receipt.Kind != "systemd-user" || receipt.ServiceID != selected.ServiceID || controllerSecretPath(receipt.Target) != nil {
		return nil, missing
	}
	if !controllerStartupPublicationSettled(root, receipt) {
		return nil, publication
	}
	arguments := controllerArguments(release, layout, manifest, selected.LaunchID)
	if receipt.CommandSHA256 != controllerCommandIdentity(selected.JavaPath, arguments, release) {
		return nil, missing
	}
	watch, err := observeControllerProcess(discovery.PID)
	if err != nil {
		return nil, missing
	}
	defer watch.close()
	process := watch.identity()
	command, err := json.Marshal(append([]string{selected.JavaPath}, arguments...))
	if err != nil || process.Kind != "PROCESS_CONTROLLER" || process.AccountID != account.ID || process.RuntimePath != runtimeDir ||
		process.LaunchID != selected.LaunchID || process.Executable != selected.JavaPath || process.CommandSHA256 != controllerBytesDigest(command) {
		return nil, missing
	}
	if err := verifyControllerHostBroker(root, receipt, discovery); err != nil {
		return nil, missing
	}
	confirmed, err := inspectInstalledController(discovery)
	if err != nil || confirmed.Ready != "READY" || confirmed.MinimumProtocolVersion != manifest.MinimumProtocolVersion || watch.current() != nil {
		return nil, missing
	}
	if _, stamp, err := readControllerRetirement(runtimeDir); err != nil || stamp != activeStamp {
		return nil, missing
	}
	if stamp, err := document.snapshot(); err != nil || stamp != ([5]string{}) {
		return nil, publication
	}
	restored, err := json.Marshal(selected)
	if err != nil || publishControllerNewFile(path, append(restored, '\n')) != nil {
		return nil, controllerUnavailable("CONTROLLER_SELECTION_WRITE", "The Verified Controller Selection Could Not Be Restored. Retry Discovery Or Recover The Original Selection On The SSH Host")
	}
	return selected, nil
}

func controllerStartupPublicationSettled(root string, receipt *controllerStartupReceipt) bool {
	path := filepath.Join(root, "startup.pending.json")
	if err := controllerSecretPath(path); err != nil {
		return errors.Is(err, os.ErrNotExist)
	}
	raw, err := readControllerBytes(path, 131072)
	if err != nil {
		return false
	}
	var settled struct {
		SchemaVersion int    `json:"schemaVersion"`
		State         string `json:"state"`
		ServiceID     string `json:"serviceId"`
		Target        string `json:"target"`
		SHA256        string `json:"sha256"`
	}
	return decodeControllerRecord(raw, &settled, []string{"schemaVersion", "state", "serviceId", "target", "sha256"}) == nil &&
		settled.SchemaVersion == 1 && settled.State == "SETTLED" && settled.Target == receipt.Target && settled.SHA256 == receipt.SHA256 &&
		(settled.ServiceID == "" || settled.ServiceID == receipt.ServiceID)
}

func sameControllerActivationSelection(expected, current *controllerSelection) bool {
	if expected == nil || current == nil {
		return expected == nil && current == nil
	}
	left, right := *expected, *current
	if left.ServiceID != "" && right.ServiceID != "" && left.ServiceID != right.ServiceID {
		return false
	}
	left.ServiceID, right.ServiceID, left.Epoch, right.Epoch = "", "", "", ""
	return reflect.DeepEqual(left, right)
}

func retainControllerActivation(root string, raw []byte) error {
	if len(raw) == 0 {
		return nil
	}
	history := filepath.Join(root, "activation-history")
	if err := controllerPrivateDirectory(history); err != nil {
		return err
	}
	path := filepath.Join(history, controllerBytesDigest(raw)+".json")
	if existing, err := readControllerBytes(path, 65536); err == nil {
		if !bytes.Equal(existing, raw) {
			return errors.New("Interrupted Controller Evidence Changed")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	} else if err := publishControllerNewFile(path, raw); err != nil {
		return err
	}
	return syncControllerDirectory(history)
}

func archiveControllerActivation(root string) error {
	pending, raw, err := readControllerActivation(root)
	if err != nil {
		return err
	}
	if pending != nil {
		return errors.New("Original Controller Activation Must Resume Before Replacement")
	}
	return retainControllerActivation(root, raw)
}

func controllerActivationPending(next *controllerSelection, phase, detail string) map[string]string {
	return map[string]string{"state": "ACTIVATION_PENDING", "phase": phase, "launchId": next.LaunchID, "manifestSha256": next.ManifestSHA256, "buildId": next.BuildID, "serviceId": next.ServiceID, "epoch": next.Epoch, "detail": detail}
}

func supersedeControllerActivation(root, runtimeDir, home, digest string, selected *controllerSelection) (bool, error) {
	pending, raw, err := readControllerActivation(root)
	if err != nil {
		return false, err
	}
	if pending == nil && len(raw) != 0 {
		pending = new(controllerActivation)
		if err := json.Unmarshal(raw, pending); err != nil {
			return false, err
		}
	}
	if pending == nil || pending.LockIdentity == "" || pending.Previous != nil || pending.Owner != nil {
		return false, nil
	}
	next := pending.Next
	if next.ManifestSHA256 == digest || next.SchemaVersion != 1 || next.ServiceID != "" || next.Epoch != "" {
		return false, nil
	}
	switch pending.State {
	case "SELECTED":
		if pending.Prior != "ABSENT" || !reflect.DeepEqual(next, selected) {
			return false, nil
		}
	case "ROLLED_BACK":
		if selected != nil && !reflect.DeepEqual(next, selected) {
			return false, nil
		}
	default:
		return false, nil
	}
	lock, err := retainControllerRuntimeLock(filepath.Join(runtimeDir, "service.lock"), pending.LockIdentity)
	if err != nil {
		return false, err
	}
	defer lock.close()
	if err := lock.acquire(); err != nil {
		return false, err
	}
	if err := rollbackControllerActivationLocked(root, runtimeDir, nil, next, "ABSENT", pending, raw, home); err != nil {
		return false, err
	}
	return true, nil
}

func controllerActivationOwner(root string, layout *controllerAccountLayout, pending *controllerActivation, discovery *controllerDiscovery) (*controllerRemoteInfo, string, error) {
	next := pending.Next
	if discovery.LaunchID != next.LaunchID || discovery.Build != next.BuildID || next.ServiceID != "" && discovery.ServiceID != next.ServiceID {
		return nil, "", errors.New("Launched Controller Identity Does Not Match The Selected Release")
	}
	if err := verifyControllerFile(next.JavaPath, next.JavaSHA256, next.JavaBytes); err != nil {
		return nil, "", err
	}
	identity, err := controllerFileIdentity(filepath.Join(layout.RuntimePath, "service.lock"))
	if err != nil {
		return nil, "", err
	}
	if pending.LockIdentity != "" && pending.LockIdentity != identity {
		return nil, "", errors.New("Controller Activation Runtime Lock Changed")
	}
	pending.LockIdentity = identity
	watch, err := observeControllerProcess(discovery.PID)
	if err != nil {
		return nil, "", err
	}
	defer watch.close()
	process := watch.identity()
	executable := process.Executable == next.JavaPath
	if runtime.GOOS == "windows" {
		executable = strings.EqualFold(process.Executable, next.JavaPath)
	}
	if process.Kind != "PROCESS_CONTROLLER" || process.AccountID != layout.AccountID || process.RuntimePath != layout.RuntimePath || process.LaunchID != next.LaunchID || !executable {
		return nil, "", errors.New("Launched Controller Native Owner Changed")
	}
	if pending.Owner != nil && !sameControllerProcess(*pending.Owner, process) {
		gone, err := controllerOriginalProcessGone(*pending.Owner)
		if err != nil {
			return nil, "", err
		}
		if !gone {
			return nil, "", errors.New("Original Controller Activation Owner Is Still Running")
		}
	}
	info, err := inspectControllerOwner(discovery)
	if err != nil {
		return nil, "", err
	}
	if pending.Owner != nil && sameControllerProcess(*pending.Owner, process) && next.Epoch != "" && next.Epoch != info.Epoch {
		return nil, "", errors.New("Controller Activation Owner Epoch Changed")
	}
	manifest, _, err := readControllerModernManifest(filepath.Join(root, "releases", next.ManifestSHA256, "manifest.json"), next.ManifestSHA256)
	if err != nil {
		return nil, "", err
	}
	if manifest.BuildID != info.Build || manifest.ReleaseID != next.ReleaseID || info.ProtocolVersion != manifest.ProtocolVersion || info.MinimumProtocolVersion != manifest.MinimumProtocolVersion {
		return nil, "", errors.New("Launched Controller Protocol Or Release Changed")
	}
	active, _, err := readControllerRetirement(layout.RuntimePath)
	if err != nil {
		return nil, "", err
	}
	if active == nil || active.State != "ACTIVE" || active.ServiceID != info.ServiceID || active.Epoch != info.Epoch || active.BuildID != next.BuildID || active.ReleaseID != next.ReleaseID || active.ManifestSHA256 != next.ManifestSHA256 || active.OperationID != "" {
		return nil, "", errors.New("Launched Controller Has No Matching Active Owner Receipt")
	}
	if err := requireControllerRetirementFloor(next, active); err != nil {
		return nil, "", err
	}
	if next.claims() && active.SchemaVersion != controllerClaimRetirement {
		return nil, "", errors.New("Claim-Capable Controller Has No Matching Active Owner Receipt")
	}
	admitted := *next
	admitted.ServiceID, admitted.Epoch = info.ServiceID, info.Epoch
	broker, err := confirmControllerBroker(root, &admitted, discovery)
	if err != nil {
		return nil, "", err
	}
	if err := watch.current(); err != nil {
		return nil, "", err
	}
	if pending.Owner != nil && !sameControllerProcess(*pending.Owner, process) {
		_, raw, err := readControllerActivation(root)
		if err != nil {
			return nil, "", err
		}
		if err := retainControllerActivation(root, raw); err != nil {
			return nil, "", err
		}
	}
	pending.Next, pending.Owner, pending.State = &admitted, &process, "SELECTED"
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, "", err
	}
	if err := writeControllerJSON(root, "selected.json", admitted); err != nil {
		return nil, "", err
	}
	if controllerAttachable(info.Ready) {
		if err := writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion": 1, "state": "READY", "next": admitted, "epoch": info.Epoch}); err != nil {
			return nil, "", err
		}
	}
	return info, broker, nil
}

func resumeControllerActivation(root string, layout *controllerAccountLayout, selected *controllerSelection, releaseAccount func()) (map[string]string, bool, error) {
	pending, raw, err := readControllerActivation(root)
	if err != nil || pending == nil {
		return nil, false, err
	}
	if err := requireControllerSelectionFloor(selected, pending.Next); err != nil {
		return nil, true, err
	}
	if err := requireControllerSelectionFloor(pending.Next, pending.Previous); err != nil {
		return nil, true, err
	}
	if !sameControllerActivationSelection(pending.Next, selected) {
		if pending.Owner != nil || !reflect.DeepEqual(pending.Previous, selected) {
			return nil, true, errors.New("Interrupted Controller Selection Changed")
		}
	}
	observe := func() (map[string]string, bool, error) {
		discovery, err := readControllerDiscovery(layout.RuntimePath)
		if errors.Is(err, os.ErrNotExist) {
			return nil, false, nil
		}
		if err != nil {
			return nil, false, err
		}
		if discovery.LaunchID != pending.Next.LaunchID {
			return nil, false, nil
		}
		if _, err := inspectControllerOwner(discovery); err != nil {
			return nil, false, nil
		}
		info, broker, err := controllerActivationOwner(root, layout, pending, discovery)
		if err != nil {
			return nil, false, err
		}
		if !controllerAttachable(info.Ready) {
			return controllerActivationPending(pending.Next, "SELECTED", "Controller Is "+info.Ready), true, nil
		}
		return map[string]string{"state": "READY", "serviceId": info.ServiceID, "epoch": info.Epoch, "buildId": info.Build, "lifetime": "SSH_INDEPENDENT", "broker": broker, "features": info.Ready}, true, nil
	}
	if sameControllerActivationSelection(pending.Next, selected) {
		if result, handled, err := observe(); err != nil || handled {
			return result, true, err
		}
	}
	identity, err := controllerFileIdentity(filepath.Join(layout.RuntimePath, "service.lock"))
	if err != nil {
		return nil, true, err
	}
	if pending.LockIdentity != "" && pending.LockIdentity != identity {
		return nil, true, errors.New("Controller Activation Runtime Lock Changed")
	}
	pending.LockIdentity = identity
	lock, err := retainControllerRuntimeLock(filepath.Join(layout.RuntimePath, "service.lock"), identity)
	if err != nil {
		return nil, true, err
	}
	if err := lock.acquire(); err != nil {
		currentErr := lock.current()
		lock.close()
		if currentErr != nil {
			return nil, true, currentErr
		}
		return controllerActivationPending(pending.Next, pending.State, "Controller Owner Is Still Starting Or Running"), true, nil
	}
	ownerHeld := true
	defer func() {
		if ownerHeld {
			lock.close()
		}
	}()
	if pending.Owner != nil {
		gone, err := controllerOriginalProcessGone(*pending.Owner)
		if err != nil {
			return nil, true, err
		}
		if !gone {
			return controllerActivationPending(pending.Next, pending.State, "Original Controller Owner Is Still Running"), true, nil
		}
	}
	receipt, stamp, err := readControllerRetirement(layout.RuntimePath)
	if err != nil {
		return nil, true, err
	}
	if err := requireControllerRetirementFloor(pending.Next, receipt); err != nil {
		return nil, true, err
	}
	discovery, discoveryErr := readControllerDiscovery(layout.RuntimePath)
	if discoveryErr != nil && !errors.Is(discoveryErr, os.ErrNotExist) {
		return nil, true, discoveryErr
	}
	discovered := discoveryErr == nil && discovery.LaunchID == pending.Next.LaunchID && receipt != nil && discovery.ServiceID == receipt.ServiceID && discovery.Epoch == receipt.Epoch && discovery.Build == pending.Next.BuildID
	nextOwner := receipt != nil && receipt.ServiceID != "" && (pending.Next.ServiceID == "" || receipt.ServiceID == pending.Next.ServiceID) && receipt.BuildID == pending.Next.BuildID && receipt.ReleaseID == pending.Next.ReleaseID && receipt.ManifestSHA256 == pending.Next.ManifestSHA256 && (discovered || pending.Next.Epoch != "" && receipt.Epoch == pending.Next.Epoch)
	if nextOwner {
		if err := controllerModernRegistry(layout.RuntimePath, receipt.ServiceID); err != nil {
			return nil, true, err
		}
		pending.Next.ServiceID, pending.Next.Epoch = receipt.ServiceID, receipt.Epoch
	}
	if nextOwner && (receipt.State == "SETTLED" || receipt.State == "PARKED") {
		if err := retainControllerActivation(root, raw); err != nil {
			return nil, true, err
		}
		if err := writeControllerJSON(root, "selected.json", pending.Next); err != nil {
			return nil, true, err
		}
		if err := writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion": 1, "state": "RETIRED", "previous": pending.Previous, "next": pending.Next}); err != nil {
			return nil, true, err
		}
		return nil, false, nil
	}
	if !nextOwner || receipt.State != "ACTIVE" {
		if pending.Prior != "" && pending.Prior != stamp {
			return nil, true, errors.New("Controller Activation Retirement Fence Changed")
		}
		if pending.Previous == nil {
			if stamp != "ABSENT" {
				adopted, err := controllerAdoptRuntime(root, layout.RuntimePath)
				if err != nil {
					return nil, true, err
				}
				if adopted == "" || adopted != pending.Next.ServiceID {
					return nil, true, errors.New("Controller Activation Has Unexpected Runtime Authority")
				}
			} else if discoveryErr == nil && discovery.LaunchID != pending.Next.LaunchID {
				return nil, true, errors.New("Controller Activation Has Unexpected Original Discovery")
			}
		} else {
			previous := pending.Previous
			restarting := receipt != nil && receipt.State == "ACTIVE" && receipt.OperationID == "" && receipt.ServiceID == previous.ServiceID && receipt.Epoch == previous.Epoch && receipt.BuildID == previous.BuildID && receipt.ReleaseID == previous.ReleaseID && receipt.ManifestSHA256 == previous.ManifestSHA256 && pending.Next.ManifestSHA256 == previous.ManifestSHA256 && pending.Next.JavaPath == previous.JavaPath && pending.Next.JavaSHA256 == previous.JavaSHA256 && pending.Next.JavaBytes == previous.JavaBytes
			if !restarting {
				if err := matchControllerRetirement(receipt, previous, previous.Epoch); err != nil {
					return nil, true, err
				}
			}
		}
		pending.Prior = stamp
	}
	next := pending.Next
	release := filepath.Join(root, "releases", next.ManifestSHA256)
	manifest, manifestRaw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), next.ManifestSHA256)
	if err != nil {
		return nil, true, err
	}
	if manifest.ReleaseID != next.ReleaseID || manifest.BuildID != next.BuildID {
		return nil, true, errors.New("Controller Activation Release Changed")
	}
	if err := verifyControllerRelease(release, manifest, manifestRaw); err != nil {
		return nil, true, err
	}
	java, digest, size, err := controllerReleaseJava(release, manifest, next, next.JavaPath, next.JavaSHA256, next.JavaBytes)
	if err != nil {
		return nil, true, err
	}
	if java != next.JavaPath || digest != next.JavaSHA256 || size != next.JavaBytes {
		return nil, true, errors.New("Controller Activation Java Changed")
	}
	storage, err := controllerSelectionStorage(root, java, release, layout)
	if err != nil {
		return nil, true, err
	}
	if !reflect.DeepEqual(storage, next.Storage) {
		return nil, true, errors.New("Controller Activation Native Storage Changed")
	}
	if err := writeControllerJSON(root, "selected.json", next); err != nil {
		return nil, true, err
	}
	pending.State = "SELECTED"
	if err := retainControllerActivation(root, raw); err != nil {
		return nil, true, err
	}
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, true, err
	}
	logPath := controllerBrokerLog(layout.RuntimePath)
	if _, err := os.Lstat(logPath); errors.Is(err, os.ErrNotExist) {
		if err := writeControllerFile(logPath, []byte{}, 0600); err != nil {
			return nil, true, err
		}
	} else if err != nil {
		return nil, true, err
	}
	if err := controllerSecretPath(logPath); err != nil {
		return nil, true, err
	}
	lock.close()
	ownerHeld = false
	releaseAccount()
	if err := startControllerHostBroker(root, next, java, controllerArguments(release, layout, manifest, next.LaunchID), release); err != nil {
		if result, handled, observeErr := observe(); observeErr != nil || handled {
			return result, true, observeErr
		}
		pending.Error = controllerBrokerFailure(err).Error()
		if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
			return nil, true, err
		}
		return controllerActivationPending(next, "SELECTED", pending.Error), true, nil
	}
	deadline := time.Now().Add(90 * time.Second)
	for time.Now().Before(deadline) {
		if result, handled, err := observe(); err != nil || handled {
			return result, true, err
		}
		time.Sleep(100 * time.Millisecond)
	}
	pending.Error = controllerReadinessFailure(root, layout.RuntimePath)
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, true, err
	}
	return controllerActivationPending(next, "SELECTED", pending.Error), true, nil
}

func controllerReadinessFailure(root, runtimeDir string) string {
	detail := "Controller Did Not Report Ready"
	if runtime.GOOS == "linux" {
		output, err := runControllerHostCommand("/usr/bin/systemctl", "--user", "show", controllerStartupName(root)+".service",
			"--property=Result", "--property=ExecMainStatus")
		if err == nil {
			var result, status string
			for _, line := range strings.Split(string(output), "\n") {
				if value, found := strings.CutPrefix(line, "Result="); found {
					result = value
				}
				if value, found := strings.CutPrefix(line, "ExecMainStatus="); found {
					status = value
				}
			}
			if code, err := strconv.Atoi(status); err == nil && code > 0 && result == "exit-code" {
				detail = fmt.Sprintf("Controller Exited With Status %d Before It Reported Ready", code)
			}
		}
	}
	return detail + ". See The Startup Log On The SSH Host At " + controllerBrokerLog(runtimeDir)
}
