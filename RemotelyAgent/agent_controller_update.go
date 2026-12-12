//go:build linux || darwin || windows

package main

import (
	"archive/zip"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const controllerUpdateRecord = "ssh-update.json"
const controllerSSHExecutionVersion = "restudio-controller-ssh-execution/1"

type controllerUpdate struct {
	Version     int                         `json:"version"`
	Manifest    string                      `json:"manifest"`
	Build       string                      `json:"build"`
	Observation string                      `json:"observation"`
	Original    controllerLegacyInspection  `json:"original"`
	Client      string                      `json:"client"`
	Phase       string                      `json:"phase"`
	Failure     string                      `json:"failure,omitempty"`
	Pause       string                      `json:"pause,omitempty"`
	Rollback    bool                        `json:"rollback,omitempty"`
	Servers     *controllerUpdateServerPlan `json:"servers,omitempty"`
	Next           *controllerSelection        `json:"next,omitempty"`
	Live           bool                        `json:"live,omitempty"`
	LegacyRecovery bool                        `json:"legacyRecovery,omitempty"`
}

func cmdControllerUpdate(args []string) {
	flags := flag.NewFlagSet("controller-update", flag.ExitOnError)
	mode := flags.String("mode", "", "Update action")
	digest := flags.String("manifest-sha256", "", "Installed manifest SHA-256")
	observation := flags.String("observation-sha256", "", "Approved original owner observation")
	expires := flags.Int64("expires-at", 0, "Approval expiry")
	client := flags.String("client-id", "", "Registered client identity")
	operation := flags.String("operation", "", "Host update operation")
	flags.Bool("require-live", false, "Require a workload-preserving update")
	_ = flags.Parse(args)
	if *mode == "capability" {
		_ = writeControllerResult(map[string]string{"liveUpdateVersion": "1"})
		return
	}
	result, err := controllerUpdateAction(*mode, *digest, *observation, *expires, *client, *operation)
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err, &unavailable) && *mode != "worker" {
			_ = writeControllerResult(map[string]string{"state": "UNAVAILABLE", "capability": unavailable.Capability, "detail": unavailable.Detail})
			return
		}
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if *mode != "worker" {
		if err := writeControllerResult(result); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
}

func controllerUpdateAction(mode, digest, observation string, expires int64, client, operation string) (map[string]string, error) {
	if !controllerDigest(digest) || mode != "start" && mode != "status" && mode != "worker" {
		return nil, errors.New("Controller Update Identity Is Invalid")
	}
	account, err := controllerAccount()
	if err != nil {
		return nil, err
	}
	root := filepath.Join(account.LocatorDirectory, "installation")
	if err := controllerPrivateRoot(root); err != nil {
		return nil, err
	}
	if mode == "status" {
		update, err := readControllerUpdate(root)
		if err != nil {
			return nil, err
		}
		return controllerUpdateStatus(update, digest), nil
	}
	unlock, err := controllerFileLockWait(filepath.Join(root, "ssh-update.lock"), mode == "worker")
	if err != nil {
		if !controllerFileLockBusy(err) {
			return nil, err
		}
		if mode == "worker" {
			return nil, nil
		}
		update, err := readControllerUpdate(root)
		if err != nil {
			return nil, err
		}
		if update != nil && update.Manifest == digest {
			return controllerUpdateStatus(update, digest), nil
		}
		return nil, errors.New("Another SSH Controller Update Is In Progress")
	}
	defer unlock()
	update, err := readControllerUpdate(root)
	if err != nil {
		return nil, err
	}
	if mode == "worker" {
		if update == nil || update.Manifest != digest || update.Original.OperationID != operation || update.closed() {
			return nil, nil
		}
		return nil, runControllerUpdate(root, update)
	}
	resume := update != nil && !update.closed()
	if resume && update.Observation != observation && update.Version == 2 && !update.Rollback {
		prior, err := readControllerLegacyRetirement(root)
		if err != nil {
			return nil, err
		}
		resume = prior != nil && prior.Original.OperationID == update.Original.OperationID
	}
	if resume {
		if update.Manifest != digest {
			return nil, errors.New("Finish The Previous SSH Controller Update Before Installing Another Build")
		}
	} else if observation == "" {
		return controllerUpdateStatus(nil, digest), nil
	} else {
		previous := update
		update, err = admitControllerUpdate(root, digest, observation, expires, client)
		if err != nil {
			return nil, err
		}
		if update.Original.Modern.ManifestSHA256 == digest && update.Original.BuildID == update.Build {
			if _, err := controllerUpdateOriginal(root, update); err != nil {
				return nil, err
			}
			update.Phase = "DONE"
			return controllerUpdateStatus(update, digest), nil
		}
		if previous != nil && previous.Phase == "PAUSED" && previous.Observation == update.Observation &&
			previous.Manifest == digest && previous.Next != nil && !previous.Rollback {
			update.Next, update.Live, update.LegacyRecovery, update.Phase = previous.Next, previous.Live, previous.LegacyRecovery, "SWITCHING"
		}
	}
	native, err := controllerUpdateExecutable(root, update.Manifest)
	if err != nil {
		return nil, err
	}
	if update.Phase == "CHECKING" || update.Version == 2 {
		output, err := runControllerHostCommand(native, "controller-update", "--mode", "capability")
		var capability struct {
			LiveUpdateVersion string `json:"liveUpdateVersion"`
		}
		if err != nil || json.Unmarshal(output, &capability) != nil || capability.LiveUpdateVersion != "1" {
			detail := "The Selected SSH Bootstrap Does Not Support Workload-Preserving Updates"
			if update.Phase == "CHECKING" {
				update.Phase, update.Pause, update.Failure = "PAUSED", detail, ""
			} else {
				update.Failure = detail
			}
			return controllerUpdateStatus(update, digest), writeControllerJSON(root, controllerUpdateRecord, update)
		}
	}
	update.Failure = ""
	if err := writeControllerJSON(root, controllerUpdateRecord, update); err != nil {
		return nil, err
	}
	args := []string{"controller-update", "--mode", "worker", "--manifest-sha256", update.Manifest, "--operation", update.Original.OperationID}
	if err := startControllerUpdateWorker(root, native, update.Original.OperationID, args); err != nil {
		update.Failure = err.Error()
		if update.Phase == "CHECKING" {
			update.Phase = "PAUSED"
		}
		return nil, errors.Join(err, writeControllerJSON(root, controllerUpdateRecord, update))
	}
	return controllerUpdateStatus(update, digest), nil
}

func controllerUpdateStatus(update *controllerUpdate, digest string) map[string]string {
	if update == nil || update.Manifest != digest {
		return map[string]string{"state": "NONE"}
	}
	state := "RUNNING"
	detail := "Checking Running Servers"
	switch update.Phase {
	case "STOPPING":
		detail = "Stopping Running Servers"
	case "ACTIVATING":
		detail = "Switching SSH Controller"
	case "SWITCHING":
		detail = "Transferring SSH Controller Ownership"
	case "RESTARTING":
		detail = "Restarting Servers"
	case "RESTORING":
		detail = "Restarting Servers On The Original Controller"
	case "DONE":
		state, detail = "READY", ""
	case "PAUSED":
		state, detail = "UPDATE_PENDING", update.Pause
	}
	if update.Failure != "" {
		state, detail = "RECOVERY", update.Failure
	}
	return map[string]string{"state": state, "detail": detail, "buildId": update.Build, "operationId": update.Original.OperationID}
}

func (update *controllerUpdate) closed() bool {
	return update.Phase == "DONE" || update.Phase == "PAUSED"
}

func readControllerUpdate(root string) (*controllerUpdate, error) {
	path := filepath.Join(root, controllerUpdateRecord)
	for range 4 {
		before, err := os.Lstat(path)
		if os.IsNotExist(err) {
			return nil, nil
		}
		if err != nil {
			return nil, err
		}
		update, readErr := readControllerUpdateRecord(root, path)
		if readErr == nil {
			return update, nil
		}
		after, err := os.Lstat(path)
		if err != nil || os.SameFile(before, after) {
			return nil, readErr
		}
	}
	return nil, errors.New("The SSH Controller Update Is Publishing Progress. Retry To Check Its State")
}

func readControllerUpdateRecord(root, path string) (*controllerUpdate, error) {
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 4*1024*1024)
	if err != nil {
		return nil, err
	}
	var update controllerUpdate
	if err := json.Unmarshal(raw, &update); err != nil {
		return nil, err
	}
	if update.Version != 1 && update.Version != 2 || !controllerDigest(update.Manifest) || !controllerDigest(update.Observation) || update.Build == "" || update.Client == "" || update.Original.Modern == nil || update.Original.Layout.InstallPath != root {
		return nil, errors.New("Stored SSH Controller Update Identity Changed")
	}
	if err := validateControllerOriginalObservation(&update.Original); err != nil {
		return nil, err
	}
	switch update.Phase {
	case "CHECKING", "DONE", "PAUSED":
	case "SWITCHING":
		if update.Version != 2 || update.Next == nil || update.Next.ManifestSHA256 != update.Manifest || update.Next.BuildID != update.Build ||
			update.Next.ServiceID != update.Original.Modern.ServiceID || update.Next.Previous != update.Original.Modern.ManifestSHA256 || update.Next.Epoch != "" {
			return nil, errors.New("Stored SSH Controller Handoff Identity Changed")
		}
		raw, err := json.Marshal(update.Next)
		if err != nil {
			return nil, err
		}
		if _, err := parseControllerSelection(raw); err != nil {
			return nil, err
		}
	case "STOPPING", "ACTIVATING", "RESTARTING", "RESTORING":
		if update.Version != 1 || update.Servers == nil || update.Servers.ClientID != update.Client || update.Servers.ServiceID != update.Original.Modern.ServiceID || update.Servers.Epoch != update.Original.Epoch || update.Servers.BuildID != update.Original.BuildID {
			return nil, errors.New("Stored SSH Server Restart Plan Changed")
		}
	default:
		return nil, errors.New("Stored SSH Controller Update Phase Is Invalid")
	}
	return &update, nil
}

func admitControllerUpdate(root, digest, observation string, expires int64, client string) (*controllerUpdate, error) {
	if !controllerDigest(observation) || expires <= time.Now().UnixMilli() || expires > time.Now().Add(5*time.Minute).UnixMilli() || client == "" || len(client) > 256 || strings.ContainsAny(client, "\r\n\x00") {
		return nil, errors.New("SSH Controller Update Approval Expired Or Changed")
	}
	path := filepath.Join(root, "legacy-inspection.json")
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil || controllerBytesDigest(raw) != observation {
		return nil, errors.New("Approved SSH Controller Observation Changed")
	}
	var original controllerLegacyInspection
	if err := json.Unmarshal(raw, &original); err != nil {
		return nil, err
	}
	if err := validateControllerOriginalObservation(&original); err != nil {
		return nil, err
	}
	if original.Modern == nil || original.Layout.InstallPath != root {
		return nil, errors.New("The Original Controller Does Not Support A Verified SSH Update")
	}
	if original.ManifestSHA256 != digest {
		prior, err := readControllerLegacyRetirement(root)
		if err != nil || prior == nil || prior.State != "PREPARED" || prior.Original.OperationID != original.OperationID {
			return nil, errors.New("Approved SSH Controller Package Changed")
		}
	}
	manifest, _, err := readControllerModernManifest(filepath.Join(root, "releases", digest, "manifest.json"), digest)
	if err != nil {
		return nil, err
	}
	return &controllerUpdate{Version: 2, Manifest: digest, Build: manifest.BuildID, Observation: observation, Original: original, Client: client, Phase: "CHECKING"}, nil
}

func controllerUpdateExecutable(root, digest string) (string, error) {
	manifest, _, err := readControllerModernManifest(filepath.Join(root, "releases", digest, "manifest.json"), digest)
	if err != nil {
		return "", err
	}
	path := controllerBootstrapPath(root, manifest)
	if err := controllerSecurePath(path, false); err != nil {
		return "", err
	}
	return path, verifyControllerFile(path, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes)
}

func controllerBootstrapPath(root string, manifest *controllerManifest) string {
	name := "bootstrap-" + manifest.Bootstrap.SHA256
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	return filepath.Join(root, "bootstrap", name)
}

func runControllerUpdate(root string, update *controllerUpdate) error {
	persist := func() error { return writeControllerJSON(root, controllerUpdateRecord, update) }
	err := advanceControllerUpdate(root, update, persist)
	if err == nil {
		return nil
	}
	if update.Phase == "CHECKING" {
		update.Phase, update.Pause = "PAUSED", err.Error()
	} else if update.Phase == "SWITCHING" {
		var pending *controllerLegacyPending
		switch {
		case errors.As(err, &pending):
			update.Phase, update.Pause = "PAUSED", pending.Detail
		case update.Rollback || controllerUpdateSelectionRolledBack(root, update) || rollbackUnstartedControllerUpdate(root, update):
			update.Rollback, update.Pause = true, err.Error()
			if persistErr := persist(); persistErr != nil {
				return errors.Join(err, persistErr)
			}
			if restored := restoreLiveControllerUpdate(root, update, persist); restored == nil {
				return nil
			} else {
				err = restored
			}
		}
	} else if update.Phase == "STOPPING" || update.Phase == "ACTIVATING" {
		_, originalErr := controllerUpdateOriginal(root, update)
		rollback := update.Phase == "ACTIVATING" && controllerUpdateSelectionRolledBack(root, update)
		if originalErr == nil || rollback {
			update.Phase, update.Pause = "RESTORING", err.Error()
			update.Rollback = rollback
			if err := persist(); err != nil {
				return err
			}
			if restored := restoreControllerUpdate(root, update, persist); restored == nil {
				return nil
			} else {
				err = restored
			}
		}
	}
	if update.Phase != "PAUSED" {
		update.Failure = "Retry To Finish The SSH Controller Update. " + err.Error()
	}
	return errors.Join(err, persist())
}

func advanceControllerUpdate(root string, update *controllerUpdate, persist func() error) error {
	if update.Phase == "CHECKING" || update.Phase == "SWITCHING" {
		return advanceLiveControllerUpdate(root, update, persist)
	}
	if update.Phase == "RESTORING" {
		return restoreControllerUpdate(root, update, persist)
	}
	if update.Phase == "STOPPING" {
		original, err := controllerUpdateOriginal(root, update)
		if err != nil {
			return err
		}
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
		defer cancel()
		if err := stopControllerUpdateServers(ctx, original, update.Servers, persist); err != nil {
			return err
		}
		update.Phase = "ACTIVATING"
		if err := persist(); err != nil {
			return err
		}
	}
	if update.Phase == "ACTIVATING" {
		if err := activateControllerUpdate(root, update, ""); err != nil {
			return err
		}
		update.Phase = "RESTARTING"
		if err := persist(); err != nil {
			return err
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	selected, err := controllerUpdatePeer(root, update, update.Manifest, update.Build, false)
	if err != nil {
		return err
	}
	if err := resumeControllerUpdateServers(ctx, selected, update.Servers, persist); err != nil {
		return err
	}
	update.Phase = "DONE"
	return persist()
}

func advanceLiveControllerUpdate(root string, update *controllerUpdate, persist func() error) error {
	if update.Phase == "CHECKING" {
		if err := prepareLiveControllerUpdate(root, update); err != nil {
			return err
		}
		update.Version, update.Phase, update.Servers = 2, "SWITCHING", nil
		if err := persist(); err != nil {
			return err
		}
	}
	if update.Rollback {
		return restoreLiveControllerUpdate(root, update, persist)
	}
	live := ""
	if update.Live {
		raw, err := json.Marshal(update.Next)
		if err != nil {
			return err
		}
		live = controllerBytesDigest(append(raw, '\n'))
	}
	if err := activateControllerUpdate(root, update, live); err != nil {
		return err
	}
	if err := awaitControllerUpdateReady(update, update.Manifest, update.Build, update.Next.LaunchID, update.LegacyRecovery && !update.Rollback); err != nil {
		return err
	}
	update.Phase, update.Pause = "DONE", ""
	return persist()
}

func prepareLiveControllerUpdate(root string, update *controllerUpdate) error {
	original, info, err := controllerUpdateOriginalInfo(root, update)
	if err != nil {
		return err
	}
	var features controllerLegacyFeatures
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := controllerLegacyRequest(ctx, original, http.MethodGet, "/features", nil, &features); err != nil {
		return err
	}
	if !features.OK || features.Error != "" || !features.UpgradeDrain || !features.IdleUpgradeDrain || features.Protocol != 7 ||
		features.MinimumProtocol != 6 || features.BuildID != original.BuildID || features.ActiveProcesses < 0 {
		return errors.New("The Running Controller Does Not Support A Safe SSH Update")
	}
	release := filepath.Join(root, "releases", update.Manifest)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), update.Manifest)
	if err != nil || manifest.BuildID != update.Build {
		return errors.New("The Approved SSH Controller Package Changed")
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return err
	}
	hasSSHExecution, err := inspectControllerUpdatePackage(release, manifest)
	if err != nil {
		return err
	}
	live := features.LiveExecutionRetirement && hasSSHExecution && controllerSSHExecutionPlatform(root)
	if live {
		native, err := controllerUpdateExecutable(root, update.Manifest)
		if err != nil {
			return err
		}
		output, err := runControllerHostCommand(native, "controller-execution-host", "--ssh-capability")
		live = err == nil && strings.TrimSpace(string(output)) == controllerSSHExecutionVersion
	}
	selected, err := readControllerSelection(root)
	if err != nil || selected == nil || selected.ManifestSHA256 != update.Original.Modern.ManifestSHA256 ||
		selected.LaunchID != original.LaunchID || selected.Epoch != original.Epoch || selected.ServiceID != original.ServiceID {
		return errors.New("The Approved SSH Controller Selection Changed Before Preparing The Update")
	}
	if live {
		previous := filepath.Join(root, "releases", selected.ManifestSHA256)
		source, raw, err := readControllerModernManifest(filepath.Join(previous, "manifest.json"), selected.ManifestSHA256)
		if err != nil || source.BuildID != selected.BuildID || source.ReleaseID != selected.ReleaseID {
			return errors.New("The Running SSH Controller Package Cannot Be Verified For Rollback")
		}
		if err := verifyControllerRelease(previous, source, raw); err != nil {
			return err
		}
		if _, err := controllerUpdateExecutable(root, selected.ManifestSHA256); err != nil {
			return err
		}
		if err := verifyControllerFile(selected.JavaPath, selected.JavaSHA256, selected.JavaBytes); err != nil {
			return err
		}
	}
	account, err := controllerAccount()
	if err != nil {
		return err
	}
	if err := preflightControllerHostBroker(account.Home); err != nil {
		return err
	}
	java, digest, size, err := controllerReleaseJava(release, manifest, selected, "", "", 0)
	var missing *controllerJavaRequired
	if errors.As(err, &missing) {
		if err := missing.provision(); err != nil {
			return err
		}
		java, digest, size, err = controllerReleaseJava(release, manifest, selected, "", "", 0)
	}
	if err != nil {
		return err
	}
	next, err := prepareControllerSelection(release, &update.Original.Layout, manifest, selected, "", java, digest, size, nil)
	if err != nil {
		return err
	}
	update.Next, update.Live, update.LegacyRecovery = next, live, info.legacyNativeRecovery()
	return nil
}

func inspectControllerUpdatePackage(release string, manifest *controllerManifest) (bool, error) {
	const marker = "restudio/rebase/process/ManagedControllerExecutionHost$Ssh.class"
	const identity = "META-INF/restudio/controller-build.properties"
	foundSSH, foundIdentity := false, false
	for _, path := range filepath.SplitList(controllerClasspath(release, manifest)) {
		archive, err := zip.OpenReader(path)
		if err != nil {
			return false, err
		}
		for _, entry := range archive.File {
			if entry.Name == marker && entry.UncompressedSize64 > 0 {
				foundSSH = true
			}
			if entry.Name == identity {
				if foundIdentity {
					archive.Close()
					return false, errors.New("The Selected SSH Controller Contains Multiple Build Identities")
				}
				if err := verifyControllerUpdateBuild(entry, manifest); err != nil {
					archive.Close()
					return false, err
				}
				foundIdentity = true
			}
		}
		if err := archive.Close(); err != nil {
			return false, err
		}
	}
	if !foundIdentity {
		return false, errors.New("The Selected SSH Controller Package Is Missing Its Build Identity")
	}
	return foundSSH, nil
}

func verifyControllerUpdateBuild(entry *zip.File, manifest *controllerManifest) error {
	changed := errors.New("The Selected SSH Controller Build Does Not Match Its Package")
	if entry.FileInfo().IsDir() || entry.UncompressedSize64 == 0 || entry.UncompressedSize64 > 4096 {
		return changed
	}
	input, err := entry.Open()
	if err != nil {
		return err
	}
	defer input.Close()
	raw, err := io.ReadAll(io.LimitReader(input, 4097))
	if err != nil || uint64(len(raw)) != entry.UncompressedSize64 {
		return changed
	}
	expected := map[string]string{"buildId": manifest.BuildID, "closureSha256": manifest.Closure.SHA256,
		"protocolVersion": strconv.Itoa(manifest.ProtocolVersion), "minimumProtocolVersion": strconv.Itoa(manifest.MinimumProtocolVersion)}
	for _, line := range strings.Split(strings.TrimSuffix(strings.ReplaceAll(string(raw), "\r\n", "\n"), "\n"), "\n") {
		key, value, ok := strings.Cut(line, "=")
		if !ok || value == "" || expected[key] != value {
			return changed
		}
		delete(expected, key)
	}
	if len(expected) != 0 {
		return changed
	}
	return nil
}

func rollbackUnstartedControllerUpdate(root string, update *controllerUpdate) bool {
	account, err := controllerAccount()
	if err != nil {
		return false
	}
	gate, installation, err := lockControllerInstallation(account, root)
	if err != nil {
		return false
	}
	defer gate()
	defer installation()
	pending, _, err := readControllerActivation(root)
	if err != nil || pending == nil || pending.Previous == nil || pending.Owner != nil ||
		!sameControllerActivationSelection(update.Next, pending.Next) || pending.Previous.Epoch != update.Original.Epoch ||
		pending.Previous.ServiceID != update.Original.Modern.ServiceID || pending.Previous.ManifestSHA256 != update.Original.Modern.ManifestSHA256 {
		return false
	}
	runtimeDir := update.Original.Layout.RuntimePath
	lock, err := retainControllerRuntimeLock(filepath.Join(runtimeDir, "service.lock"), pending.LockIdentity)
	if err != nil {
		return false
	}
	defer lock.close()
	if err := lock.acquire(); err != nil {
		return false
	}
	receipt, stamp, err := readControllerRetirement(runtimeDir)
	if err != nil || stamp != pending.Prior || verifyControllerModernSettlement(&update.Original, receipt) != nil {
		return false
	}
	if !quiesceUnstartedControllerUpdate(root, pending.Next) {
		return false
	}
	return rollbackControllerActivationLocked(root, runtimeDir, pending.Previous, pending.Next, pending.Prior, nil, nil, "") == nil
}

func restoreLiveControllerUpdate(root string, update *controllerUpdate, persist func() error) error {
	previous := update.Original.Modern
	result, err := launchControllerRelease(previous.ManifestSHA256, "", "", 0)
	if err != nil {
		return err
	}
	if result["state"] != "READY" || result["buildId"] != previous.BuildID || result["serviceId"] != previous.ServiceID ||
		result["epoch"] == update.Original.Epoch {
		return errors.New("The Original SSH Controller Could Not Reattach After Rollback")
	}
	if err := awaitControllerUpdateReady(update, previous.ManifestSHA256, previous.BuildID, "", false); err != nil {
		return err
	}
	update.Phase, update.Failure = "PAUSED", ""
	update.Pause += ". The Original Controller Reattached After Rollback"
	return persist()
}

func awaitControllerUpdateReady(update *controllerUpdate, digest, build, launchID string, allowRecovery bool) error {
	runtimeDir := update.Original.Layout.RuntimePath
	started := time.Now()
	deadline := started.Add(30 * time.Second)
	for {
		discovery, err := readControllerDiscovery(runtimeDir)
		if err != nil {
			return err
		}
		selected, err := readControllerSelection(update.Original.Layout.InstallPath)
		if err != nil || selected == nil || selected.ManifestSHA256 != digest || selected.BuildID != build ||
			selected.ServiceID != update.Original.Modern.ServiceID || discovery.ServiceID != selected.ServiceID ||
			discovery.LaunchID != selected.LaunchID || launchID != "" && discovery.LaunchID != launchID ||
			discovery.Epoch != selected.Epoch || discovery.Epoch == update.Original.Epoch {
			return errors.New("SSH Controller Ownership Changed During Verification")
		}
		info, err := inspectControllerOwner(discovery)
		if err != nil {
			return err
		}
		if info.Ready == "READY" {
			return nil
		}
		if allowRecovery && info.supportsNativeRecovery() && info.nativeRecoveryState() == "RECOVERY" && time.Since(started) >= 3*time.Second {
			return nil
		}
		if time.Now().After(deadline) {
			return errors.New("The Selected SSH Controller Did Not Finish Recovering Its Workload. " + info.Detail)
		}
		time.Sleep(200 * time.Millisecond)
	}
}

func restoreControllerUpdate(root string, update *controllerUpdate, persist func() error) error {
	var original *controllerLegacyDiscovery
	var err error
	if update.Rollback {
		original, err = launchOriginalControllerUpdate(root, update)
	} else {
		original, err = controllerUpdateOriginal(root, update)
	}
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	if err := resumeControllerUpdateServers(ctx, original, update.Servers, persist); err != nil {
		return err
	}
	for _, server := range update.Servers.Servers {
		if server.Phase == updateServerStarted {
			update.Pause += ". Servers Restarted On The Original Controller."
			break
		}
	}
	update.Phase, update.Failure = "PAUSED", ""
	return persist()
}

func activateControllerUpdate(root string, update *controllerUpdate, live string) error {
	prior, err := readControllerLegacyRetirement(root)
	if err != nil {
		return err
	}
	if prior == nil || prior.State != "TERMINAL" || prior.Original.OperationID != update.Original.OperationID {
		result, err := controllerLegacyActionWithHandoff("retire", update.Manifest, update.Observation, time.Now().Add(2*time.Minute).UnixMilli(), "", live, update.Next)
		if err != nil {
			return err
		}
		switch value := result.(type) {
		case map[string]any:
			if detail, ok := value["detail"].(string); ok && detail != "" {
				return &controllerLegacyPending{Detail: detail}
			}
			return errors.New("Original SSH Controller Retirement Is Unconfirmed")
		case map[string]string:
			if value["state"] == "TERMINAL" && value["operationId"] == update.Original.OperationID && value["observationSha256"] == update.Observation {
				break
			}
			return errors.New("Original SSH Controller Retirement Is Unconfirmed")
		default:
			return errors.New("Original SSH Controller Retirement Is Unconfirmed")
		}
	}
	var result map[string]string
	if update.Next == nil {
		result, err = launchControllerRelease(update.Manifest, "", "", 0)
	} else {
		result, err = launchControllerSelection(update.Manifest, update.Next.JavaPath, update.Next.JavaSHA256, update.Next.JavaBytes, "", false, update.Next)
	}
	if err != nil {
		return err
	}
	if result["state"] != "READY" || result["buildId"] != update.Build || result["serviceId"] != update.Original.Modern.ServiceID {
		if detail := result["detail"]; detail != "" {
			return errors.New(detail)
		}
		return errors.New("The Selected SSH Controller Build Is Not Ready")
	}
	return nil
}

func controllerUpdateOriginal(root string, update *controllerUpdate) (*controllerLegacyDiscovery, error) {
	peer, _, err := controllerUpdateOriginalInfo(root, update)
	return peer, err
}

func controllerUpdateOriginalInfo(root string, update *controllerUpdate) (*controllerLegacyDiscovery, *controllerRemoteInfo, error) {
	prior, err := readControllerLegacyRetirement(root)
	if err != nil {
		return nil, nil, err
	}
	if prior != nil && prior.Original.OperationID == update.Original.OperationID && prior.State != "PREPARED" {
		return nil, nil, errors.New("The Original SSH Controller Has Already Started Retiring")
	}
	peer, info, err := controllerUpdatePeerInfo(root, update, update.Original.Modern.ManifestSHA256, update.Original.BuildID, true)
	if err != nil {
		return nil, nil, err
	}
	if peer.Epoch != update.Original.Epoch || peer.SHA256 != update.Original.DiscoverySHA256 || peer.PID != update.Original.Process.PID {
		return nil, nil, errors.New("The Original SSH Controller Changed Before The Update")
	}
	return peer, info, nil
}

func controllerUpdateSelectionRolledBack(root string, update *controllerUpdate) bool {
	_, raw, err := readControllerActivation(root)
	var activation controllerActivation
	if err != nil || json.Unmarshal(raw, &activation) != nil || activation.State != "ROLLED_BACK" || activation.Previous == nil || activation.Next == nil {
		return false
	}
	previous := activation.Previous
	return activation.Next.ManifestSHA256 == update.Manifest && (update.Next == nil || sameControllerActivationSelection(update.Next, activation.Next)) &&
		previous.ManifestSHA256 == update.Original.Modern.ManifestSHA256 &&
		previous.ServiceID == update.Original.Modern.ServiceID && previous.BuildID == update.Original.BuildID && previous.Epoch == update.Original.Epoch
}

func launchOriginalControllerUpdate(root string, update *controllerUpdate) (*controllerLegacyDiscovery, error) {
	previous := update.Original.Modern
	result, err := launchControllerRelease(previous.ManifestSHA256, "", "", 0)
	if err != nil || result["state"] != "READY" || result["buildId"] != previous.BuildID || result["serviceId"] != previous.ServiceID {
		return nil, errors.New("The Original SSH Controller Could Not Resume After Rollback")
	}
	return controllerUpdatePeer(root, update, previous.ManifestSHA256, previous.BuildID, false)
}

func controllerUpdatePeer(root string, update *controllerUpdate, digest, build string, allowLegacyRecovery bool) (*controllerLegacyDiscovery, error) {
	peer, _, err := controllerUpdatePeerInfo(root, update, digest, build, allowLegacyRecovery)
	return peer, err
}

func controllerUpdatePeerInfo(root string, update *controllerUpdate, digest, build string, allowLegacyRecovery bool) (*controllerLegacyDiscovery, *controllerRemoteInfo, error) {
	selected, err := readControllerSelection(root)
	if err != nil {
		return nil, nil, err
	}
	if selected == nil || selected.ManifestSHA256 != digest || selected.BuildID != build || selected.ServiceID != update.Original.Modern.ServiceID {
		return nil, nil, errors.New("The Selected SSH Controller Identity Changed")
	}
	peer, err := readControllerLegacyDiscovery(update.Original.Layout.RuntimePath)
	if err != nil {
		return nil, nil, err
	}
	if peer.BuildID != build || peer.ServiceID != selected.ServiceID || peer.Epoch != selected.Epoch || peer.LaunchID != selected.LaunchID || peer.Protocol != 7 {
		return nil, nil, errors.New("The SSH Controller Discovery Identity Changed")
	}
	verified, err := readControllerDiscovery(update.Original.Layout.RuntimePath)
	if err != nil || verified.PID != peer.PID || verified.Token != peer.Token || verified.Port != peer.Port {
		return nil, nil, errors.New("The SSH Controller Connection Identity Changed")
	}
	info, err := inspectControllerOwner(verified)
	if err != nil || info.Ready != "READY" && info.Ready != "STARTING" && !(allowLegacyRecovery && info.legacyNativeRecovery()) {
		return nil, nil, errors.New("The SSH Controller Is Not Ready To Manage Servers")
	}
	return peer, info, nil
}
