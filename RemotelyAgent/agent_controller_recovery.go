package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

func controllerLegacyRecoverySupported(original *controllerLegacyInspection) bool {
	return original.Modern != nil && original.BuildID == "managed-process-controller-d968922bb4aba72e73c0" && original.Modern.ManifestSHA256 == "ee3f97321624ed3792b04d6d24be458c4fe6723a723c9d3cb3e26c510f9bd2ed"
}

func controllerLegacyRecoveryPending(root string) (bool, error) {
	raw, err := readControllerBytes(filepath.Join(controllerLegacyEvidence(root), "legacy-retirement.json"), 65536)
	if errors.Is(err, os.ErrNotExist) { return false, nil }
	if err != nil { return false, err }
	var header struct {
		State string `json:"state"`
		Recovery bool `json:"recovery"`
	}
	if err := json.Unmarshal(raw, &header); err != nil { return false, err }
	return header.Recovery && header.State == "RECOVERY_REQUESTED", nil
}

func controllerLegacyRecoveryReady(original *controllerLegacyInspection) error {
	if !controllerLegacyRecoverySupported(original) { return errors.New("Original Controller Has No Qualified Recovery Handoff") }
	state := filepath.Join(original.Layout.RuntimePath, "controller-state")
	processes := filepath.Join(state, "processes")
	if err := controllerPrivateRoot(processes); err != nil { return err }
	entries, err := os.ReadDir(processes)
	if err != nil { return err }
	if len(entries) > 1024 { return errors.New("Original Process Recovery Inventory Is Too Large") }
	for _, entry := range entries {
		if strings.HasSuffix(entry.Name(), ".json") { return &controllerLegacyPending{Detail: "Original Managed Processes Must Finish Stopping Before The Update"} }
	}
	raw, err := readControllerBytes(filepath.Join(state, "registry.json"), 16777216)
	if err != nil { return err }
	var registry struct {
		Version int `json:"version"`
		ServiceID string `json:"serviceId"`
		Receipts map[string]struct {
			ClientMutation *struct { State string `json:"state"` } `json:"clientMutation"`
		} `json:"receipts"`
	}
	if err := json.Unmarshal(raw, &registry); err != nil { return err }
	if registry.Version != 2 || registry.ServiceID != original.Modern.ServiceID || registry.Receipts == nil { return errors.New("Original Recovery Registry Identity Changed") }
	for _, receipt := range registry.Receipts {
		if receipt.ClientMutation != nil && receipt.ClientMutation.State != "SETTLED" && receipt.ClientMutation.State != "REJECTED" {
			return &controllerLegacyPending{Detail: "Original Client Work Must Finish Before The Update"}
		}
	}
	return nil
}

func recoverControllerLegacy(root, helperDigest string, original *controllerLegacyInspection, watch controllerProcessWatch, lock *controllerRuntimeLock, handoff func(func() error) error) error {
	if !controllerLegacyRecoverySupported(original) { return errors.New("Original Controller Has No Qualified Recovery Handoff") }
	if !controllerDigest(helperDigest) { return errors.New("Controller Recovery Release Identity Is Invalid") }
	release := filepath.Join(root, "releases", helperDigest)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), helperDigest)
	if err != nil { return err }
	if err := verifyControllerRelease(release, manifest, raw); err != nil { return err }
	java, _, _, err := controllerReleaseJava(release, manifest, nil, "", "", 0)
	if err != nil { return err }
	environment, err := controllerHostEnvironment(java)
	if err != nil { return err }
	if libraries := controllerJavaLibraryPath(root, java); libraries != "" { environment = append(environment, "LD_LIBRARY_PATH="+libraries) }
	if watch != nil {
		terminal, err := watch.terminal()
		if err != nil { return err }
		if !terminal {
			if err := watch.current(); err != nil { return err }
			if err := lock.current(); err != nil { return err }
			if err := controllerLegacyRecoveryReady(original); err != nil { return err }
			active, _, err := readControllerRetirement(original.Layout.RuntimePath)
			if err != nil { return err }
			if !sameControllerModernActivation(original.Modern, active) { return errors.New("Original Recovery Activation Changed") }
			if err := watch.terminate(); err != nil { return err }
			deadline := time.Now().Add(10*time.Second)
			for {
				ended, err := watch.terminal()
				if err != nil { return err }
				if ended { break }
				if time.Now().After(deadline) { return errors.New("Original Controller Exit Is Still Pending") }
				time.Sleep(25*time.Millisecond)
			}
		}
	}
	gone, err := controllerOriginalProcessGone(original.Process)
	if err != nil { return err }
	if !gone { return errors.New("Original Controller Is Still Running") }
	if err := lock.current(); err != nil { return err }
	launch, err := controllerUUID()
	if err != nil { return err }
	arguments := controllerArguments(release, &original.Layout, manifest, launch)
	arguments = append(arguments[:len(arguments)-1], "--park-recovery", original.Layout.RuntimePath, original.Modern.RecordSHA256, original.OperationID)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	command := exec.CommandContext(ctx, java, arguments...)
	command.Dir = original.Layout.RuntimePath
	command.Env = environment
	var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	if err := handoff(func() error {
		if err := command.Run(); err != nil {
			if ctx.Err() != nil { return errors.New("Controller Recovery Timed Out") }
			detail := err.Error()
			for _, line := range strings.Split(output.String(), "\n") {
				line = strings.TrimSpace(line)
				if strings.HasPrefix(line, "Caused by: ") { detail = strings.TrimPrefix(line, "Caused by: ")
				} else if strings.HasPrefix(line, "Exception in thread ") || strings.HasPrefix(line, "Error: ") { detail = line }
			}
			detail = strings.ReplaceAll(detail, "\r", " ")
			if len(detail) > 200 { detail = detail[:200] }
			return errors.New("Controller Recovery Failed: " + detail)
		}
		return nil
	}); err != nil { return err }
	settled, _, err := readControllerRetirement(original.Layout.RuntimePath)
	if err != nil { return err }
	return verifyControllerModernSettlement(original, settled)
}
