//go:build linux || darwin || windows

package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

const controllerUpdateRecord = "ssh-update.json"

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
}

func cmdControllerUpdate(args []string) {
	flags := flag.NewFlagSet("controller-update", flag.ExitOnError)
	mode := flags.String("mode", "", "Update action")
	digest := flags.String("manifest-sha256", "", "Installed manifest SHA-256")
	observation := flags.String("observation-sha256", "", "Approved original owner observation")
	expires := flags.Int64("expires-at", 0, "Approval expiry")
	client := flags.String("client-id", "", "Registered client identity")
	operation := flags.String("operation", "", "Host update operation")
	_ = flags.Parse(args)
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
	if update != nil && !update.closed() {
		if update.Manifest != digest {
			return nil, errors.New("Finish The Previous SSH Controller Update Before Installing Another Build")
		}
	} else if observation == "" {
		return controllerUpdateStatus(update, digest), nil
	} else {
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
	}
	native, err := controllerUpdateExecutable(root, update.Manifest)
	if err != nil {
		return nil, err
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
	if update.Version != 1 || !controllerDigest(update.Manifest) || !controllerDigest(update.Observation) || update.Build == "" || update.Client == "" || update.Original.Modern == nil || update.Original.Layout.InstallPath != root {
		return nil, errors.New("Stored SSH Controller Update Identity Changed")
	}
	if err := validateControllerOriginalObservation(&update.Original); err != nil {
		return nil, err
	}
	switch update.Phase {
	case "CHECKING", "DONE", "PAUSED":
	case "STOPPING", "ACTIVATING", "RESTARTING", "RESTORING":
		if update.Servers == nil || update.Servers.ClientID != update.Client || update.Servers.ServiceID != update.Original.Modern.ServiceID || update.Servers.Epoch != update.Original.Epoch || update.Servers.BuildID != update.Original.BuildID {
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
		return nil, errors.New("The Original Controller Cannot Restart Servers During An Update")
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
	return &controllerUpdate{Version: 1, Manifest: digest, Build: manifest.BuildID, Observation: observation, Original: original, Client: client, Phase: "CHECKING"}, nil
}

func controllerUpdateExecutable(root, digest string) (string, error) {
	manifest, _, err := readControllerModernManifest(filepath.Join(root, "releases", digest, "manifest.json"), digest)
	if err != nil {
		return "", err
	}
	name := "bootstrap-" + manifest.Bootstrap.SHA256
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	path := filepath.Join(root, "bootstrap", name)
	if err := controllerSecurePath(path, false); err != nil {
		return "", err
	}
	return path, verifyControllerFile(path, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes)
}

func runControllerUpdate(root string, update *controllerUpdate) error {
	persist := func() error { return writeControllerJSON(root, controllerUpdateRecord, update) }
	err := advanceControllerUpdate(root, update, persist)
	if err == nil {
		return nil
	}
	if update.Phase == "CHECKING" {
		update.Phase, update.Pause = "PAUSED", err.Error()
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
	if update.Phase == "RESTORING" {
		return restoreControllerUpdate(root, update, persist)
	}
	if update.Phase == "CHECKING" || update.Phase == "STOPPING" {
		original, err := controllerUpdateOriginal(root, update)
		if err != nil {
			return err
		}
		if update.Phase == "CHECKING" {
			if err := prepareControllerReleaseJava(root, update.Manifest); err != nil {
				return err
			}
		}
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
		defer cancel()
		if update.Phase == "CHECKING" {
			update.Servers, err = collectControllerUpdateServers(ctx, original, update.Client)
			if err != nil {
				return err
			}
			update.Phase = "STOPPING"
			if err := persist(); err != nil {
				return err
			}
		}
		if err := stopControllerUpdateServers(ctx, original, update.Servers, persist); err != nil {
			return err
		}
		update.Phase = "ACTIVATING"
		if err := persist(); err != nil {
			return err
		}
	}
	if update.Phase == "ACTIVATING" {
		if err := activateControllerUpdate(root, update); err != nil {
			return err
		}
		update.Phase = "RESTARTING"
		if err := persist(); err != nil {
			return err
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	selected, err := controllerUpdatePeer(root, update, update.Manifest, update.Build)
	if err != nil {
		return err
	}
	if err := resumeControllerUpdateServers(ctx, selected, update.Servers, persist); err != nil {
		return err
	}
	update.Phase = "DONE"
	return persist()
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

func activateControllerUpdate(root string, update *controllerUpdate) error {
	prior, err := readControllerLegacyRetirement(root)
	if err != nil {
		return err
	}
	if prior == nil || prior.State != "TERMINAL" || prior.Original.OperationID != update.Original.OperationID {
		result, err := controllerLegacyAction("retire", update.Manifest, update.Observation, time.Now().Add(2*time.Minute).UnixMilli(), "")
		if err != nil {
			return err
		}
		switch value := result.(type) {
		case map[string]any:
			if detail, ok := value["detail"].(string); ok && detail != "" {
				return errors.New(detail)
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
	result, err := launchControllerRelease(update.Manifest, "", "", 0)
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
	prior, err := readControllerLegacyRetirement(root)
	if err != nil {
		return nil, err
	}
	if prior != nil && prior.Original.OperationID == update.Original.OperationID && prior.State != "PREPARED" {
		return nil, errors.New("The Original SSH Controller Has Already Started Retiring")
	}
	peer, err := controllerUpdatePeer(root, update, update.Original.Modern.ManifestSHA256, update.Original.BuildID)
	if err != nil {
		return nil, err
	}
	if peer.Epoch != update.Original.Epoch || peer.SHA256 != update.Original.DiscoverySHA256 || peer.PID != update.Original.Process.PID {
		return nil, errors.New("The Original SSH Controller Changed Before Servers Could Stop")
	}
	return peer, nil
}

func controllerUpdateSelectionRolledBack(root string, update *controllerUpdate) bool {
	activation, _, err := readControllerActivation(root)
	if err != nil || activation == nil || activation.State != "ROLLED_BACK" || activation.Previous == nil || activation.Next == nil {
		return false
	}
	previous := activation.Previous
	return activation.Next.ManifestSHA256 == update.Manifest && previous.ManifestSHA256 == update.Original.Modern.ManifestSHA256 &&
		previous.ServiceID == update.Original.Modern.ServiceID && previous.BuildID == update.Original.BuildID && previous.Epoch == update.Original.Epoch
}

func launchOriginalControllerUpdate(root string, update *controllerUpdate) (*controllerLegacyDiscovery, error) {
	previous := update.Original.Modern
	result, err := launchControllerRelease(previous.ManifestSHA256, "", "", 0)
	if err != nil || result["state"] != "READY" || result["buildId"] != previous.BuildID || result["serviceId"] != previous.ServiceID {
		return nil, errors.New("The Original SSH Controller Could Not Resume After Rollback")
	}
	return controllerUpdatePeer(root, update, previous.ManifestSHA256, previous.BuildID)
}

func controllerUpdatePeer(root string, update *controllerUpdate, digest, build string) (*controllerLegacyDiscovery, error) {
	selected, err := readControllerSelection(root)
	if err != nil {
		return nil, err
	}
	if selected == nil || selected.ManifestSHA256 != digest || selected.BuildID != build || selected.ServiceID != update.Original.Modern.ServiceID {
		return nil, errors.New("The Selected SSH Controller Identity Changed")
	}
	peer, err := readControllerLegacyDiscovery(update.Original.Layout.RuntimePath)
	if err != nil {
		return nil, err
	}
	if peer.BuildID != build || peer.ServiceID != selected.ServiceID || peer.Epoch != selected.Epoch || peer.LaunchID != selected.LaunchID || peer.Protocol != 7 {
		return nil, errors.New("The SSH Controller Discovery Identity Changed")
	}
	verified, err := readControllerDiscovery(update.Original.Layout.RuntimePath)
	if err != nil || verified.PID != peer.PID || verified.Token != peer.Token || verified.Port != peer.Port {
		return nil, errors.New("The SSH Controller Connection Identity Changed")
	}
	info, err := inspectControllerOwner(verified)
	if err != nil || info.Ready != "READY" && info.Ready != "STARTING" {
		return nil, errors.New("The SSH Controller Is Not Ready To Manage Servers")
	}
	return peer, nil
}
