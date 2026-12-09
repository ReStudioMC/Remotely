package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"
)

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

func recoverControllerLegacy(root, helperDigest string, original *controllerLegacyInspection, watch controllerProcessWatch, lock *controllerRuntimeLock, handoff func(func() error) error, preserveHosted bool) error {
	if original.Modern == nil {
		return errors.New("Original Controller Has No Qualified Recovery Handoff")
	}
	if watch != nil {
		terminal, err := watch.terminal()
		if err != nil {
			return err
		}
		if !terminal {
			return &controllerLegacyPending{Detail: "Original Recovery Requires A Stopped Controller. Finish Managed Work Before Stopping It And Retrying"}
		}
	}
	gone, err := controllerOriginalProcessGone(original.Process)
	if err != nil {
		return err
	}
	if !gone {
		return errors.New("Original Controller Is Still Running")
	}
	if err := lock.current(); err != nil {
		return err
	}
	if err := parkStoppedController(root, helperDigest, &original.Layout, original.Modern, original.OperationID, handoff, preserveHosted); err != nil {
		return err
	}
	settled, _, err := readControllerRetirement(original.Layout.RuntimePath)
	if err != nil {
		return err
	}
	return verifyControllerModernSettlement(original, settled)
}

func retireStuckLegacyNativeRecovery(ctx context.Context, root, helperDigest string, approved *controllerLegacyInspection, discovery *controllerLegacyDiscovery, features controllerLegacyFeatures, watch controllerProcessWatch, originalLock *controllerRuntimeLock, handoff func(func() error) error, live string) (bool, error) {
	modern := &controllerDiscovery{LaunchID: discovery.LaunchID, PID: discovery.PID, Port: discovery.Port, StreamPort: discovery.StreamPort, Token: discovery.Token, ServiceID: discovery.ServiceID, Epoch: discovery.Epoch, Build: discovery.BuildID, Protocol: 7}
	info, err := inspectControllerOwner(modern)
	if err != nil || !info.legacyNativeRecovery() {
		return false, nil
	}
	if err := watch.current(); err != nil {
		return true, err
	}
	if err := originalLock.current(); err != nil {
		return true, err
	}
	hostedCount, err := legacyHostedRecoveryOnly(approved.Layout.RuntimePath)
	if err != nil {
		return false, nil
	}
	if live == "" || hostedCount == 0 {
		if features.ActiveProcesses > 0 {
			return false, nil
		}
		free, err := executionHostLockFree(root)
		if err != nil || !free {
			return false, nil
		}
	}
	preserveHosted := hostedCount > 0
	record := map[string]any{"schemaVersion": 1, "state": "RECOVERY_REQUESTED", "original": approved, "recovery": true}
	if preserveHosted {
		record["preserveHosted"] = true
	}
	if err := writeControllerLegacyJSON(root, "legacy-retirement.json", record); err != nil {
		return true, err
	}
	if err := watch.terminate(); err != nil {
		return true, err
	}
	deadline := time.Now().Add(15 * time.Second)
	for {
		terminal, err := watch.terminal()
		if err != nil {
			return true, err
		}
		if terminal {
			break
		}
		if time.Now().After(deadline) || ctx.Err() != nil {
			return true, errors.New("Original Legacy Controller Process Did Not Exit For Recovery")
		}
		time.Sleep(50 * time.Millisecond)
	}
	if err := recoverControllerLegacy(root, helperDigest, approved, watch, originalLock, handoff, preserveHosted); err != nil {
		return true, err
	}
	return true, nil
}

func legacyHostedRecoveryOnly(runtimeDir string) (int, error) {
	directory := filepath.Join(runtimeDir, "controller-state", "processes")
	if err := controllerPrivateRoot(directory); err != nil {
		return 0, err
	}
	entries, err := os.ReadDir(directory)
	if err != nil {
		return 0, err
	}
	count := 0
	for _, item := range entries {
		if !strings.HasSuffix(item.Name(), ".json") {
			continue
		}
		path := filepath.Join(directory, item.Name())
		if err := controllerSecretPath(path); err != nil {
			return 0, err
		}
		raw, err := readControllerBytes(path, 65536)
		if err != nil {
			return 0, err
		}
		var record struct {
			Hosted json.RawMessage `json:"hosted"`
		}
		if err := json.Unmarshal(raw, &record); err != nil {
			return 0, err
		}
		trimmed := strings.TrimSpace(string(record.Hosted))
		if trimmed == "" || trimmed == "null" {
			return 0, errors.New("Non-Hosted Process Requires Recovery")
		}
		count++
	}
	return count, nil
}

func executionHostLockFree(root string) (bool, error) {
	path := filepath.Join(root, "execution.lock")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return true, nil
	} else if err != nil {
		return false, err
	}
	unlock, err := controllerFileLockWait(path, false)
	if err != nil {
		if controllerFileLockBusy(err) {
			return false, nil
		}
		return false, err
	}
	unlock()
	return true, nil
}

func stoppedControllerDiscovery(root string, layout *controllerAccountLayout, selected *controllerSelection) (*controllerLegacyDiscovery, error) {
	discovery, err := readControllerLegacyDiscovery(layout.RuntimePath)
	if err != nil {
		return nil, err
	}
	if discovery.Protocol != 7 || discovery.ServiceID != selected.ServiceID || discovery.Epoch != selected.Epoch ||
		discovery.BuildID != selected.BuildID || discovery.LaunchID != selected.LaunchID {
		return nil, errors.New("Stopped Controller Discovery Does Not Match Its Selected Owner")
	}
	idle, err := controllerActivationBrokerIdle(root, selected)
	if err != nil {
		return nil, err
	}
	if !idle {
		return nil, errors.New("Original Controller Broker Is Not Proven Stopped")
	}
	if runtime.GOOS == "windows" {
		start := discovery.ProcessStart
		if start == "" {
			path := filepath.Join(root, "broker-run.json")
			if err := controllerSecretPath(path); err != nil {
				return nil, err
			}
			raw, err := readControllerBytes(path, 8192)
			if err != nil {
				return nil, err
			}
			var prior struct {
				SchemaVersion  int    `json:"schemaVersion"`
				ManifestSHA256 string `json:"manifestSha256"`
				LaunchID       string `json:"launchId"`
				InstanceGUID   string `json:"instanceGuid"`
				PID            int64  `json:"pid"`
				Start          string `json:"start"`
				Epoch          string `json:"epoch"`
			}
			if err := decodeControllerRecord(raw, &prior, []string{"schemaVersion", "manifestSha256", "launchId", "instanceGuid", "pid", "start", "epoch"}); err != nil {
				return nil, err
			}
			if prior.SchemaVersion != 1 || prior.ManifestSHA256 != selected.ManifestSHA256 || prior.LaunchID != selected.LaunchID || prior.InstanceGUID == "" || prior.PID != discovery.PID || prior.Epoch != discovery.Epoch {
				return nil, errors.New("Stopped Controller Process Evidence Does Not Match Its Broker")
			}
			start = prior.Start
		}
		ticks, err := strconv.ParseUint(start, 10, 64)
		if err != nil || ticks == 0 || strconv.FormatUint(ticks, 10) != start {
			return nil, errors.New("Stopped Controller Process Creation Identity Is Invalid")
		}
		gone, err := controllerOriginalProcessGone(controllerProcessIdentity{PID: discovery.PID, Start: start})
		if err != nil {
			return nil, err
		}
		if !gone {
			return nil, errors.New("Original Controller Process Is Still Running")
		}
	} else {
		pid := int(discovery.PID)
		if int64(pid) != discovery.PID {
			return nil, errors.New("Original Controller Process ID Is Invalid")
		}
		process, err := os.FindProcess(pid)
		if err != nil {
			return nil, err
		}
		defer process.Release()
		err = process.Signal(syscall.Signal(0))
		if err == nil {
			return nil, errors.New("Recorded Controller PID Is Still Occupied")
		}
		if !errors.Is(err, os.ErrProcessDone) && !errors.Is(err, syscall.ESRCH) {
			return nil, err
		}
	}
	return discovery, nil
}

func parkStoppedController(root, helperDigest string, layout *controllerAccountLayout, active *controllerRetirement, operation string, handoff func(func() error) error, preserveHosted bool) error {
	if !controllerDigest(helperDigest) || !controllerActivationPattern.MatchString(operation) || active == nil || active.State != "ACTIVE" || !controllerRetirementChecksum(active) {
		return errors.New("Original Controller Recovery Identity Is Invalid")
	}
	if err := controllerModernRegistry(layout.RuntimePath, active.ServiceID); err != nil {
		return err
	}
	if err := controllerPrivateRoot(filepath.Join(layout.RuntimePath, "controller-state", "processes")); err != nil {
		return err
	}
	release := filepath.Join(root, "releases", helperDigest)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), helperDigest)
	if err != nil { return err }
	if err := verifyControllerRelease(release, manifest, raw); err != nil { return err }
	var selected *controllerSelection
	if manifest.Payload.Format == "jar" {
		selected, err = readControllerSelection(root)
		if err != nil { return err }
	}
	java, _, _, err := controllerReleaseJava(release, manifest, selected, "", "", 0)
	if err != nil { return err }
	environment, err := controllerHostEnvironment(java)
	if err != nil { return err }
	if libraries := controllerJavaLibraryPath(root, java); libraries != "" { environment = append(environment, "LD_LIBRARY_PATH="+libraries) }
	launch, err := controllerUUID()
	if err != nil { return err }
	arguments := controllerArguments(release, layout, manifest, launch)
	arguments = append(arguments[:len(arguments)-1], "--park-recovery", layout.RuntimePath, active.RecordSHA256, operation)
	if preserveHosted {
		arguments = append(arguments, "--preserve-hosted")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	command := exec.CommandContext(ctx, java, arguments...)
	command.Dir = layout.RuntimePath
	command.Env = environment
	var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	return handoff(func() error {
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
	})
}
