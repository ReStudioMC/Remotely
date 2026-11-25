//go:build linux || darwin || windows

package main

import (
	"bytes"
	"context"
	"crypto/md5"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

var controllerActivationPattern = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

var controllerPhases = struct {
	sync.Mutex
	nanos map[string]int64
}{nanos: make(map[string]int64)}

func controllerPhase(name string) func() {
	started := time.Now()
	var once sync.Once
	return func() {
		once.Do(func() {
			controllerPhases.Lock()
			controllerPhases.nanos[name] += time.Since(started).Nanoseconds()
			controllerPhases.Unlock()
		})
	}
}

func writeControllerResult(result any) error {
	raw, err := json.Marshal(result)
	if err != nil { return err }
	var response map[string]json.RawMessage
	if err := json.Unmarshal(raw, &response); err != nil { return err }
	phases := make(map[string]float64)
	controllerPhases.Lock()
	for name, nanos := range controllerPhases.nanos { phases[name] = float64(nanos)/float64(time.Millisecond) }
	controllerPhases.Unlock()
	raw, err = json.Marshal(phases)
	if err != nil { return err }
	response["timingsMs"] = raw
	return json.NewEncoder(os.Stdout).Encode(response)
}

type controllerDiscovery struct {
	LaunchID   string
	PID        int64
	Port       int
	StreamPort int
	Token      string
	ServiceID  string
	Epoch      string
	Build      string
	Protocol   int
}

type controllerRemoteInfo struct {
	ServiceID              string `json:"serviceId"`
	Epoch                  string `json:"epoch"`
	ProtocolVersion        int    `json:"protocolVersion"`
	MinimumProtocolVersion int    `json:"minimumProtocolVersion"`
	Build                  string `json:"build"`
	Ready                  string `json:"ready"`
	Detail                 string `json:"detail"`
}

func cmdControllerLaunch(args []string) {
	flags := flag.NewFlagSet("controller-launch", flag.ContinueOnError)
	digest := flags.String("manifest-sha256", "", "Installed manifest SHA-256")
	javaPath := flags.String("java", "", "Explicit existing Java executable")
	javaDigest := flags.String("java-sha256", "", "Explicit existing Java SHA-256")
	javaBytes := flags.Int64("java-bytes", 0, "Explicit existing Java bytes")
	if err := flags.Parse(args); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	result, err := launchInstalledController(*digest, *javaPath, *javaDigest, *javaBytes)
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err, &unavailable) {
			_ = writeControllerResult(map[string]string{"state": "UNAVAILABLE", "capability": unavailable.Capability, "detail": unavailable.Detail})
			return
		}
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if err := writeControllerResult(result); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

type controllerOwnerResume struct{ Selection controllerSelection }

func (resume *controllerOwnerResume) Error() string {
	return "Previous Controller Must Resume Before Its Effects Can Retire"
}

func launchInstalledController(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64) (map[string]string, error) {
	defer controllerPhase("launch.total")()
	result, err := launchControllerRelease(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
	var resume *controllerOwnerResume
	if !errors.As(err, &resume) {
		return result, err
	}
	previous := resume.Selection
	ready, err := launchControllerRelease(previous.ManifestSHA256, previous.JavaPath, previous.JavaSHA256, previous.JavaBytes)
	if err != nil {
		return nil, fmt.Errorf("Previous Controller Could Not Resume For Retirement: %w", err)
	}
	if ready["state"] != "READY" {
		return ready, nil
	}
	if ready["serviceId"] != previous.ServiceID || ready["buildId"] != previous.BuildID || ready["epoch"] == "" {
		return nil, errors.New("Resumed Controller Identity Changed Before Retirement")
	}
	inspected, err := controllerLegacyAction("inspect", digest, "", 0, "")
	if err != nil {
		return nil, err
	}
	inspection, valid := inspected.(map[string]any)
	if !valid || inspection["state"] != "LEGACY" {
		return nil, errors.New("Resumed Controller Retirement Observation Is Unavailable")
	}
	observation, valid := inspection["observation"].(controllerLegacyInspection)
	if !valid || observation.Modern == nil || observation.Modern.ManifestSHA256 != previous.ManifestSHA256 || observation.Modern.ServiceID != previous.ServiceID || observation.Epoch != ready["epoch"] || observation.BuildID != previous.BuildID {
		return nil, errors.New("Resumed Controller Owner Changed Before Retirement")
	}
	hash, valid := inspection["observationSha256"].(string)
	if !valid {
		return nil, errors.New("Resumed Controller Retirement Identity Is Missing")
	}
	serverTime, valid := inspection["serverTimeMillis"].(int64)
	if !valid {
		return nil, errors.New("Resumed Controller Retirement Deadline Is Missing")
	}
	retired, err := controllerLegacyAction("retire", digest, hash, serverTime+120000, "")
	if err != nil {
		return nil, err
	}
	if pending, valid := retired.(map[string]any); valid && pending["state"] == "UPDATE_PENDING" {
		return map[string]string{"state": "UPDATE_PENDING", "phase": "PREPARED", "operationId": observation.OperationID, "observationSha256": hash, "ownerRunning": "true", "detail": fmt.Sprint(pending["detail"])}, nil
	}
	return launchControllerRelease(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
}

func launchControllerRelease(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64) (map[string]string, error) {
	result, err := launchControllerReleaseLocked(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
	var missing *controllerJavaRequired
	if !errors.As(err, &missing) {
		return result, err
	}
	if err := missing.provision(); err != nil {
		return nil, err
	}
	return launchControllerReleaseLocked(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
}

func launchControllerReleaseLocked(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64) (map[string]string, error) {
	if !controllerDigest(digest) {
		return nil, errors.New("Installed Controller Identity Is Required")
	}
	root, err := controllerInstallRoot()
	if err != nil {
		return nil, err
	}
	account, err := controllerAccount()
	if err != nil {
		return nil, err
	}
	if root != filepath.Join(account.LocatorDirectory, "installation") {
		return nil, errors.New("Controller Installation Does Not Match The Account Locator")
	}
	locked := controllerPhase("launch.lock")
	defer locked()
	accountUnlock, err := controllerAccountLock(account)
	if err != nil {
		return nil, err
	}
	accountHeld := true
	defer func() {
		if accountHeld {
			accountUnlock()
		}
	}()
	unlock, err := controllerFileLock(filepath.Join(root, "install.lock"))
	if err != nil {
		return nil, err
	}
	defer unlock()
	locked()
	if err := recoverControllerPublications(root, account, func() {
		accountUnlock()
		accountHeld = false
	}, func() error {
		var failure error
		accountUnlock, failure = controllerAccountLock(account)
		accountHeld = failure == nil
		return failure
	}); err != nil {
		return nil, err
	}
	retirement, err := readControllerLegacyRetirement(root)
	if err != nil {
		return nil, err
	}
	if retirement != nil && retirement.State != "TERMINAL" {
		return nil, errors.New("Original Owner Retirement Requires Recovery Before Controller Launch")
	}
	release := filepath.Join(root, "releases", digest)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), digest)
	if err != nil {
		return nil, err
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return nil, err
	}
	laidOut := controllerPhase("launch.layout")
	defer laidOut()
	layout, err := ensureControllerAccountLayout(root, account)
	if err != nil {
		return nil, err
	}
	laidOut()
	runtimeDir := layout.RuntimePath
	if err := controllerPrivateDirectory(runtimeDir); err != nil {
		return nil, err
	}
	selected, err := readControllerSelection(root)
	if err != nil {
		return nil, err
	}
	javaChosen := controllerPhase("launch.java")
	defer javaChosen()
	java, javaDigest, javaBytes, err := controllerReleaseJava(release, manifest, selected, selectedJava, selectedJavaDigest, selectedJavaBytes)
	if err != nil {
		return nil, err
	}
	javaChosen()
	if result, handled, err := resumeControllerActivation(root, layout, selected, func() {
		if accountHeld {
			accountUnlock()
			accountHeld = false
		}
	}); err != nil || handled {
		if err != nil {
			return nil, err
		}
		if result["state"] == "READY" {
			current, err := readControllerSelection(root)
			if err != nil {
				return nil, err
			}
			if current == nil {
				return nil, errors.New("Resumed Controller Selection Is Missing")
			}
			if current.ManifestSHA256 != digest || current.JavaPath != java || current.JavaSHA256 != javaDigest || current.JavaBytes != javaBytes {
				return nil, &controllerOwnerResume{Selection: *current}
			}
		}
		return result, nil
	}
	selected, err = readControllerSelection(root)
	if err != nil {
		return nil, err
	}
	oldEpoch := ""
	if discovery, err := readControllerDiscovery(runtimeDir); err == nil {
		info, probeErr := inspectControllerOwner(discovery)
		if probeErr == nil {
			if !controllerAttachable(info.Ready) {
				return nil, fmt.Errorf("Original Controller Is %s: %s", info.Ready, info.Detail)
			}
			if selected == nil || selected.ManifestSHA256 != digest || info.Build != manifest.BuildID || info.ProtocolVersion != manifest.ProtocolVersion || info.MinimumProtocolVersion != manifest.MinimumProtocolVersion || selected.ServiceID != "" && selected.ServiceID != info.ServiceID {
				return nil, errors.New("Existing Controller Must Drain And Shut Down Before Selecting Another Release")
			}
			if selected.JavaPath != java || selected.JavaSHA256 != javaDigest || selected.JavaBytes != javaBytes {
				return nil, errors.New("Active Controller Must Drain And Shut Down Before Changing Java")
			}
			selected.ServiceID = info.ServiceID
			selected.Epoch = info.Epoch
			broker, err := confirmControllerBroker(root, selected, discovery)
			if err != nil {
				return nil, err
			}
			if err := writeControllerJSON(root, "selected.json", selected); err != nil {
				return nil, err
			}
			if err := writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion": 1, "state": "READY", "next": selected, "epoch": info.Epoch}); err != nil {
				return nil, err
			}
			return map[string]string{"state": "READY", "serviceId": info.ServiceID, "epoch": info.Epoch, "buildId": info.Build, "lifetime": "SSH_INDEPENDENT", "broker": broker, "features": info.Ready}, nil
		}
		if selected == nil || discovery.Build != selected.BuildID || selected.ServiceID != "" && discovery.ServiceID != selected.ServiceID {
			return nil, errors.New("Existing Controller Discovery Requires Owner Recovery")
		}
		oldEpoch = discovery.Epoch
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	ownerUnlock, err := controllerFileLock(filepath.Join(runtimeDir, "service.lock"))
	if err != nil {
		return nil, err
	}
	ownerHeld := true
	defer func() {
		if ownerHeld {
			ownerUnlock()
		}
	}()
	selected, err = recoverControllerSelection(root, runtimeDir, selected, oldEpoch)
	if err != nil {
		return nil, err
	}
	if selected != nil && (selected.ManifestSHA256 != digest || selected.JavaPath != java || selected.JavaSHA256 != javaDigest || selected.JavaBytes != javaBytes) {
		unstarted := false
		if selected.ServiceID == "" && selected.Epoch == "" && oldEpoch == "" {
			stamp, err := controllerRetirementStamp(runtimeDir)
			if err != nil {
				return nil, err
			}
			if stamp == "ABSENT" {
				unstarted, err = controllerUnstartedBroker(root, selected)
				if err != nil {
					return nil, err
				}
			}
		}
		if !unstarted {
			if err := requireControllerRetirement(runtimeDir, selected, oldEpoch); err != nil {
				active, _, readErr := readControllerRetirement(runtimeDir)
				if readErr != nil {
					return nil, readErr
				}
				if active != nil && active.State == "ACTIVE" && active.ServiceID != "" && active.ServiceID == selected.ServiceID && active.Epoch != "" && active.Epoch == selected.Epoch && (oldEpoch == "" || active.Epoch == oldEpoch) && active.BuildID == selected.BuildID && active.ReleaseID == selected.ReleaseID && active.ManifestSHA256 == selected.ManifestSHA256 && active.OperationID == "" {
					return nil, &controllerOwnerResume{Selection: *selected}
				}
				return nil, err
			}
		}
	}
	adoptedServiceID := ""
	if selected == nil {
		adoptedServiceID, err = controllerAdoptRuntime(root, runtimeDir)
		if err != nil {
			return nil, err
		}
	}
	retirementStamp, err := controllerRetirementStamp(runtimeDir)
	if err != nil {
		return nil, err
	}
	previous := ""
	serviceID := adoptedServiceID
	if selected != nil {
		previous = selected.ManifestSHA256
		serviceID = selected.ServiceID
	}
	launchID, err := controllerUUID()
	if err != nil {
		return nil, err
	}
	next := controllerSelection{LaunchID: launchID, SchemaVersion: 1, ManifestSHA256: digest, ReleaseID: manifest.ReleaseID, BuildID: manifest.BuildID, ServiceID: serviceID, Previous: previous, CommittedAt: controllerNow(), JavaPath: java, JavaSHA256: javaDigest, JavaBytes: javaBytes}
	next.Storage, err = controllerSelectionStorage(root, java, release, layout)
	if err != nil {
		return nil, err
	}
	next.JavaMode = "EXISTING"
	if strings.HasPrefix(java, filepath.Join(root, "runtimes")+string(os.PathSeparator)) {
		next.JavaMode = "PRIVATE"
	}
	lockIdentity, err := controllerFileIdentity(filepath.Join(runtimeDir, "service.lock"))
	if err != nil {
		return nil, err
	}
	pending := &controllerActivation{SchemaVersion: 1, State: "PREPARED", Previous: selected, Next: &next, Prior: retirementStamp, LockIdentity: lockIdentity}
	if err := archiveControllerActivation(root); err != nil {
		return nil, err
	}
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, err
	}
	if err := writeControllerJSON(root, "selected.json", next); err != nil {
		return nil, err
	}
	pending.State = "SELECTED"
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, err
	}
	arguments := controllerArguments(release, layout, manifest, next.LaunchID)
	logPath := controllerBrokerLog(runtimeDir)
	if _, err := os.Lstat(logPath); os.IsNotExist(err) {
		if err := writeControllerFile(logPath, []byte{}, 0600); err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	}
	if err := controllerSecretPath(logPath); err != nil {
		return nil, err
	}
	ownerUnlock()
	ownerHeld = false
	accountUnlock()
	accountHeld = false
	if err := startControllerHostBroker(root, &next, java, arguments, release); err != nil {
		if rollbackErr := rollbackControllerActivation(root, runtimeDir, selected, &next, retirementStamp); rollbackErr != nil {
			detail := controllerBrokerFailure(err).Error() + ". " + rollbackErr.Error()
			pending.Error = detail
			if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
				return nil, err
			}
			return controllerActivationPending(&next, "SELECTED", detail), nil
		}
		return nil, err
	}
	defer controllerPhase("launch.ready")()
	deadline := time.Now().Add(90 * time.Second)
	for time.Now().Before(deadline) {
		discovery, err := readControllerDiscovery(runtimeDir)
		if err == nil && discovery.LaunchID == next.LaunchID {
			if info, err := inspectControllerOwner(discovery); err == nil {
				if info.Epoch == oldEpoch {
					return nil, errors.New("Launched Controller Epoch Did Not Advance")
				}
				admitted, broker, err := controllerActivationOwner(root, layout, pending, discovery)
				if err != nil {
					return nil, err
				}
				if !controllerAttachable(admitted.Ready) {
					return controllerActivationPending(pending.Next, "SELECTED", "Controller Is "+admitted.Ready), nil
				}
				return map[string]string{"state": "READY", "serviceId": admitted.ServiceID, "epoch": admitted.Epoch, "buildId": admitted.Build, "lifetime": "SSH_INDEPENDENT", "broker": broker, "features": admitted.Ready}, nil
			}
		}
		time.Sleep(100 * time.Millisecond)
	}
	pending.Error = "Controller Readiness Is Unconfirmed"
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, err
	}
	return controllerActivationPending(pending.Next, "SELECTED", pending.Error), nil
}

func recoverControllerSelection(root, runtimeDir string, selected *controllerSelection, oldEpoch string) (*controllerSelection, error) {
	if selected == nil || selected.Epoch != "" || oldEpoch != "" {
		return selected, nil
	}
	receipt, stamp, err := readControllerRetirement(runtimeDir)
	if err != nil {
		return nil, err
	}
	if receipt == nil || receipt.State != "SETTLED" && receipt.State != "PARKED" || receipt.ManifestSHA256 == selected.ManifestSHA256 {
		return selected, nil
	}
	path := filepath.Join(root, "activation.pending.json")
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil {
		return nil, err
	}
	previous, err := controllerPreviousSelection(raw, selected, receipt, stamp)
	if err != nil {
		return nil, err
	}
	history := filepath.Join(root, "activation-history")
	if err := controllerPrivateDirectory(history); err != nil {
		return nil, err
	}
	retained := filepath.Join(history, controllerBytesDigest(raw)+".json")
	if prior, err := readControllerBytes(retained, 65536); err == nil {
		if !bytes.Equal(prior, raw) {
			return nil, errors.New("Interrupted Controller Evidence Changed")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	} else if err := writeControllerFile(retained, raw, 0600); err != nil {
		return nil, err
	}
	if err := syncControllerDirectory(history); err != nil {
		return nil, err
	}
	return previous, nil
}

func controllerPreviousSelection(raw []byte, selected *controllerSelection, receipt *controllerRetirement, stamp string) (*controllerSelection, error) {
	var journal struct {
		SchemaVersion int                  `json:"schemaVersion"`
		State         string               `json:"state"`
		Previous      *controllerSelection `json:"previous"`
		Next          *controllerSelection `json:"next"`
		Prior         string               `json:"priorRetirementSha256,omitempty"`
		Error         string               `json:"error,omitempty"`
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(raw, &fields); err != nil {
		return nil, err
	}
	names := []string{"schemaVersion", "state", "previous", "next"}
	if _, exists := fields["priorRetirementSha256"]; exists {
		names = append(names, "priorRetirementSha256")
	}
	if _, exists := fields["error"]; exists {
		names = append(names, "error")
	}
	if err := decodeControllerRecord(raw, &journal, names); err != nil {
		return nil, err
	}
	if journal.SchemaVersion != 1 || journal.State != "PREPARED" && journal.State != "SELECTED" && journal.State != "RECOVERY" || journal.Previous == nil || !reflect.DeepEqual(journal.Next, selected) || selected.Previous != journal.Previous.ManifestSHA256 || journal.Prior != "" && journal.Prior != stamp {
		return nil, errors.New("Interrupted Controller Selection Does Not Match Its Original Handoff")
	}
	if err := matchControllerRetirement(receipt, journal.Previous, journal.Previous.Epoch); err != nil {
		return nil, err
	}
	if journal.Previous.ServiceID != selected.ServiceID {
		return nil, errors.New("Interrupted Controller Service Identity Changed")
	}
	return journal.Previous, nil
}

func controllerReleaseJava(release string, manifest *controllerManifest, previous *controllerSelection, selected, digest string, size int64) (string, string, int64, error) {
	if selected == "" && previous != nil && (previous.ManifestSHA256 == filepath.Base(release) || previous.JavaMode == "EXISTING") && previous.JavaPath != "" {
		selected, digest, size = previous.JavaPath, previous.JavaSHA256, previous.JavaBytes
	}
	root := filepath.Dir(filepath.Dir(release))
	if manifest.Payload.Format == "jar" {
		if selected == controllerPinnedJavaPath(controllerJavaHome(root, manifest)) {
			java, actualDigest, bytes, err := verifyControllerPinnedJava(root, manifest)
			if err != nil {
				var missing *controllerJavaRequired
				if errors.As(err, &missing) {
					return "", "", 0, errors.New("Selected Controller Java Is Missing. Preserve Owner Recovery")
				}
				return "", "", 0, err
			}
			if digest != actualDigest || size != bytes {
				return "", "", 0, errors.New("Selected Controller Java Identity Changed")
			}
			return java, actualDigest, bytes, nil
		}
		if selected != "" {
			if previous != nil && previous.JavaMode == "PRIVATE" && previous.JavaPath == selected && previous.JavaSHA256 == digest && previous.JavaBytes == size && controllerLegacyJavaHome(root, selected) != "" {
				if err := controllerPayloadMode(selected, true, false); err != nil {
					return "", "", 0, err
				}
				return selected, digest, size, verifyControllerFile(selected, digest, size)
			}
			return verifyExistingControllerJava(selected, digest, size)
		}
		if java, digest, size := findControllerHostJava(manifest.javaSource.JavaModules); java != "" {
			return java, digest, size, nil
		}
		if previous != nil && previous.JavaMode == "PRIVATE" && reuseControllerLegacyJava(root, previous, manifest.javaSource.JavaModules) {
			return previous.JavaPath, previous.JavaSHA256, previous.JavaBytes, nil
		}
		return verifyControllerPinnedJava(root, manifest)
	}
	privatePath := filepath.Join(controllerRuntimePath(root, manifest), filepath.FromSlash(strings.TrimPrefix(manifest.Java.Executable, "runtime/")))
	if selected == "" || selected == privatePath {
		selected = privatePath
		for _, file := range manifest.Payload.Files {
			if file.Path == manifest.Java.Executable {
				digest, size = file.SHA256, file.Bytes
			}
		}
		if err := controllerSecurePath(selected, false); err != nil { return "", "", 0, err }
		if err := verifyControllerFile(selected, digest, size); err != nil { return "", "", 0, err }
		return selected, digest, size, nil
	}
	return verifyExistingControllerJava(selected, digest, size)
}

func verifyExistingControllerJava(selected, digest string, size int64) (string, string, int64, error) {
	return verifyControllerJava(selected, digest, size, nil, nil)
}

func verifyControllerJava(selected, digest string, size int64, environment, modules []string) (string, string, int64, error) {
	if !filepath.IsAbs(selected) || !controllerDigest(digest) || size < 1 || size > controllerJavaExecutableLimit {
		return "", "", 0, errors.New("Explicit Controller Java Identity Is Invalid")
	}
	canonical, err := filepath.EvalSymlinks(selected)
	if err != nil {
		return "", "", 0, err
	}
	name := strings.ToLower(filepath.Base(canonical))
	if name != "java" && name != "java.exe" {
		return "", "", 0, errors.New("Select A Java Executable")
	}
	if err := controllerSecurePath(canonical, false); err != nil {
		return "", "", 0, err
	}
	if err := verifyControllerFile(canonical, digest, size); err != nil {
		return "", "", 0, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	arguments := []string{"-version"}
	if len(modules) != 0 {
		arguments = []string{"--add-modules", strings.Join(modules, ","), "-version"}
	}
	command := exec.CommandContext(ctx, canonical, arguments...)
	command.Env = environment
	var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	if err := command.Run(); err != nil {
		return "", "", 0, errors.New("Selected Controller Java Could Not Be Verified")
	}
	version := output.String()
	if !regexp.MustCompile(`(?m)^(openjdk|java)( version ")? ?21([. +"-]|$)`).MatchString(version) {
		return "", "", 0, errors.New("Controller Requires Verified Java 21")
	}
	if err := verifyControllerFile(canonical, digest, size); err != nil {
		return "", "", 0, err
	}
	return canonical, digest, size, nil
}

func cmdControllerJava(args []string) {
	flags := flag.NewFlagSet("controller-java", flag.ContinueOnError)
	path := flags.String("path", "", "Explicit Java executable")
	if err := flags.Parse(args); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	if !filepath.IsAbs(*path) {
		fmt.Fprintln(os.Stderr, "Select An Absolute Java Executable")
		os.Exit(2)
	}
	canonical, err := filepath.EvalSymlinks(*path)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if err := controllerSecurePath(canonical, false); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	raw, err := readControllerBytes(canonical, 134217728)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	digest := controllerBytesDigest(raw)
	verified, _, size, err := verifyExistingControllerJava(canonical, digest, int64(len(raw)))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if err := json.NewEncoder(os.Stdout).Encode(map[string]any{"state": "VERIFIED", "java": verified, "javaSha256": digest, "javaBytes": size, "major": 21}); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func cmdControllerDiscover(args []string) {
	if len(args) != 0 {
		fmt.Fprintln(os.Stderr, "Controller Discovery Does Not Accept Paths")
		os.Exit(2)
	}
	root, err := controllerInstallRoot()
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	runtimeDir, err := controllerRuntimeDirectory(root)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	discovery, err := readControllerDiscovery(runtimeDir)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if _, err := inspectInstalledController(discovery); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	selected, err := readControllerSelection(root)
	if err != nil || selected == nil {
		fmt.Fprintln(os.Stderr, "Controller Selection Requires Recovery")
		os.Exit(1)
	}
	broker, err := confirmControllerBroker(root, selected, discovery)
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err, &unavailable) {
			_ = json.NewEncoder(os.Stdout).Encode(map[string]string{"state": "UNAVAILABLE", "capability": unavailable.Capability, "detail": unavailable.Detail})
			return
		}
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	response := map[string]any{"state": "READY", "lifetime": "SSH_INDEPENDENT", "broker": broker, "port": discovery.Port, "streamPort": discovery.StreamPort, "token": discovery.Token, "serviceId": discovery.ServiceID, "epoch": discovery.Epoch, "build": discovery.Build, "protocol": discovery.Protocol}
	if err := json.NewEncoder(os.Stdout).Encode(response); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func controllerJavaLibraryPath(root, java string) string {
	if runtime.GOOS != "linux" || !strings.HasPrefix(java, filepath.Join(root, "runtimes")+string(os.PathSeparator)) {
		return ""
	}
	home := filepath.Dir(filepath.Dir(java))
	return filepath.Join(home, "lib") + ":" + filepath.Join(home, "lib", "server")
}

func controllerArguments(release string, layout *controllerAccountLayout, manifest *controllerManifest, launchID string) []string {
	identity := []string{}
	if launchID != "" {
		identity = append(identity, "-Drestudio.controller.launchId="+launchID)
	}
	if controllerDefaultJVM() {
		identity = append(identity, "-XX:MinHeapFreeRatio=20", "-XX:MaxHeapFreeRatio=40", "-XX:G1PeriodicGCInterval=60000", "-Djdk.nio.maxCachedBufferSize=262144")
	}
	return append(identity, []string{"-Xms32m", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Drestudio.userDataDir=" + layout.UserDataPath, "-Drestudio.controller.releaseId=" + manifest.ReleaseID, "-Drestudio.controller.manifestSha256=" + filepath.Base(release), "-Drestudio.controller.selectionFile=" + filepath.Join(filepath.Dir(filepath.Dir(release)), "selected.json"), "-cp", controllerClasspath(release, manifest), manifest.MainClass, layout.RuntimePath}...)
}

func controllerDefaultJVM() bool {
	for _, entry := range os.Environ() {
		key, value, found := strings.Cut(entry, "=")
		if !found || strings.TrimSpace(value) == "" {
			continue
		}
		for _, name := range []string{"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"} {
			if key == name || runtime.GOOS == "windows" && strings.EqualFold(key, name) {
				return false
			}
		}
	}
	return true
}

func readControllerSelection(root string) (*controllerSelection, error) {
	path := filepath.Join(root, "selected.json")
	raw, err := readControllerBytes(path, 65536)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	return parseControllerSelection(raw)
}

func parseControllerSelection(raw []byte) (*controllerSelection, error) {
	var selected controllerSelection
	fields := []string{"schemaVersion", "manifestSha256", "releaseId", "buildId", "serviceId", "epoch", "previous", "committedAt", "javaPath", "javaSha256", "javaBytes", "javaMode", "launchId"}
	if runtime.GOOS == "windows" {
		fields = append(fields, "storage")
	}
	if err := decodeControllerRecord(raw, &selected, fields); err != nil {
		return nil, err
	}
	if !filepath.IsAbs(selected.JavaPath) || !controllerDigest(selected.JavaSHA256) || selected.JavaBytes < 1 || selected.JavaBytes > 134217728 || selected.JavaMode != "PRIVATE" && selected.JavaMode != "EXISTING" {
		return nil, errors.New("Selected Controller Java Identity Is Invalid")
	}
	if !controllerActivationPattern.MatchString(selected.LaunchID) {
		return nil, errors.New("Selected Controller Launch Identity Is Missing")
	}
	if runtime.GOOS == "windows" {
		if len(selected.Storage) != 5 {
			return nil, errors.New("Selected Controller Storage Roles Are Missing")
		}
		roles := map[string]bool{"install": false, "runtime": false, "java": false, "release": false, "userData": false}
		for _, storage := range selected.Storage {
			if seen, exists := roles[storage.Role]; !exists || seen {
				return nil, errors.New("Selected Controller Storage Roles Changed")
			}
			roles[storage.Role] = true
		}
	}
	if selected.SchemaVersion != 1 || !controllerDigest(selected.ManifestSHA256) || !controllerToken(selected.ReleaseID) || !controllerToken(selected.BuildID) {
		return nil, errors.New("Installed Controller Selection Is Invalid")
	}
	return &selected, nil
}

type controllerPublication struct {
	paths   [4]string
	mutex   sync.Mutex
	cleanup [5]string
}

var controllerPublications sync.Map

func controllerDocumentPublication(path string) (*controllerPublication, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path || !utf8.ValidString(path) || strings.ContainsAny(path, "\x00\r\n") {
		return nil, errors.New("Original Document Publication Path Is Invalid")
	}
	if resident, exists := controllerPublications.Load(path); exists {
		return resident.(*controllerPublication), nil
	}
	journal := filepath.Join(filepath.Dir(path), "."+filepath.Base(path)+".publication")
	publication := &controllerPublication{paths: [4]string{path, journal}}
	for index, suffix := range []string{":checkpoint", ":retired"} {
		digest := md5.Sum([]byte(journal + suffix))
		digest[6] = digest[6]&0x0f | 0x30
		digest[8] = digest[8]&0x3f | 0x80
		name := fmt.Sprintf(".controller-%x-%x-%x-%x-%x.tmp", digest[:4], digest[4:6], digest[6:8], digest[8:10], digest[10:])
		publication.paths[index+2] = filepath.Join(filepath.Dir(path), name)
	}
	resident, _ := controllerPublications.LoadOrStore(path, publication)
	return resident.(*controllerPublication), nil
}

func (publication *controllerPublication) snapshot() ([5]string, error) {
	var stamp [5]string
	count := 0
	for index := 1; index < len(publication.paths); index++ {
		path := publication.paths[index]
		if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
			continue
		} else if err != nil {
			return stamp, err
		}
		if err := controllerSecretPath(path); err != nil { return stamp, err }
		identity, err := controllerFileIdentity(path)
		if err != nil { return stamp, err }
		stamp[index] = identity
		count++
	}
	if count == 0 { return stamp, nil }
	if count != 1 { return stamp, errors.New("Original Document Publication Evidence Is Ambiguous") }
	parent, err := controllerLayoutRootIdentity(filepath.Dir(publication.paths[0]))
	if err != nil { return stamp, err }
	stamp[4] = parent
	if _, err := os.Lstat(publication.paths[0]); errors.Is(err, os.ErrNotExist) {
		return stamp, nil
	} else if err != nil {
		return stamp, err
	}
	if err := controllerSecretPath(publication.paths[0]); err != nil { return stamp, err }
	stamp[0], err = controllerFileIdentity(publication.paths[0])
	return stamp, err
}

func (publication *controllerPublication) pending() (bool, error) {
	publication.mutex.Lock()
	defer publication.mutex.Unlock()
	stamp, err := publication.snapshot()
	if err != nil { publication.cleanup = [5]string{}; return false, err }
	if stamp[1] == "" && stamp[2] == "" && stamp[3] == "" {
		publication.cleanup = [5]string{}
		return false, nil
	}
	if stamp[1] == "" && stamp[2] == "" && stamp[3] != "" && stamp == publication.cleanup {
		return false, nil
	}
	publication.cleanup = [5]string{}
	return true, nil
}

func (publication *controllerPublication) evidence(stamp [5]string) (string, error) {
	for index := 1; index < len(publication.paths); index++ {
		if stamp[index] == "" { continue }
		raw, err := readControllerBytes(publication.paths[index], 1048576)
		if err != nil { return "", err }
		decoder := json.NewDecoder(bytes.NewReader(raw))
		decoder.UseNumber()
		var entry map[string]any
		if err := decoder.Decode(&entry); err != nil { return "", err }
		if err := decoder.Decode(new(any)); err != io.EOF { return "", errors.New("Original Document Publication Evidence Has Trailing Data") }
		if entry["target"] != publication.paths[0] || entry["intent"] == nil { return "", errors.New("Original Document Publication Evidence Does Not Own This Document") }
		delete(entry, "settled")
		raw, err = json.Marshal(entry)
		if err != nil { return "", err }
		after, err := publication.snapshot()
		if err != nil { return "", err }
		if after != stamp { return "", errors.New("Original Document Publication Evidence Changed During Read") }
		return controllerBytesDigest(raw), nil
	}
	return "", nil
}

func recoverControllerPublications(root string, account *controllerAccountIdentity, releaseAccount func(), acquireAccount func() error) error {
	layout, err := readControllerAccountLayout(root)
	if errors.Is(err, os.ErrNotExist) { return nil }
	if err != nil { return err }
	pending := false
	publications := make([]*controllerPublication, 0, 3)
	for _, path := range []string{filepath.Join(layout.RuntimePath, "retirement.json"), filepath.Join(layout.RuntimePath, "controller-state", "registry.identity"), filepath.Join(layout.RuntimePath, "controller-state", "registry.json")} {
		publication, err := controllerDocumentPublication(path)
		if err != nil { return err }
		unresolved, err := publication.pending()
		if err != nil { return err }
		pending = pending || unresolved
		publications = append(publications, publication)
	}
	if !pending { return nil }
	stamps := make([][5]string, 0, len(publications))
	evidence := make([]string, 0, len(publications))
	for _, publication := range publications {
		stamp, err := publication.snapshot()
		if err != nil { return err }
		original, err := publication.evidence(stamp)
		if err != nil { return err }
		stamps = append(stamps, stamp)
		evidence = append(evidence, original)
	}
	if layout.AccountID != account.ID { return errors.New("Original Publication Account Changed") }
	selected, err := readControllerSelection(root)
	if err != nil { return err }
	if selected == nil || !controllerActivationPattern.MatchString(selected.LaunchID) { return errors.New("Original Publication Selection Is Required") }
	release := filepath.Join(root, "releases", selected.ManifestSHA256)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), selected.ManifestSHA256)
	if err != nil { return err }
	if err := verifyControllerRelease(release, manifest, raw); err != nil { return err }
	java, digest, size, err := controllerReleaseJava(release, manifest, selected, selected.JavaPath, selected.JavaSHA256, selected.JavaBytes)
	if err != nil { return err }
	if java != selected.JavaPath || digest != selected.JavaSHA256 || size != selected.JavaBytes { return errors.New("Original Publication Java Changed") }
	environment, err := controllerHostEnvironment(java)
	if err != nil { return err }
	if libraries := controllerJavaLibraryPath(root, java); libraries != "" { environment = append(environment, "LD_LIBRARY_PATH="+libraries) }
	arguments := controllerArguments(release, layout, manifest, selected.LaunchID)
	arguments = append(arguments[:len(arguments)-1], "--recover-publications", layout.RuntimePath)
	releaseAccount()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	command := exec.CommandContext(ctx, java, arguments...)
	command.Dir = layout.RuntimePath
	command.Env = environment
	var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	runErr := command.Run()
	cancel()
	if err := acquireAccount(); err != nil { return err }
	if runErr != nil { return errors.New("Original Controller Publication Recovery Is Still Pending") }
	current, err := readControllerAccountLayout(root)
	if err != nil { return err }
	if !reflect.DeepEqual(current, layout) { return errors.New("Original Publication Layout Changed") }
	actual, err := readControllerSelection(root)
	if err != nil { return err }
	if !reflect.DeepEqual(actual, selected) { return errors.New("Original Publication Selection Changed") }
	for index, publication := range publications {
		stamp, err := publication.snapshot()
		if err != nil { return err }
		if stamp[1] != "" || stamp[2] != "" { return errors.New("Original Controller Publication Recovery Is Still Pending") }
		if stamp[3] == "" { continue }
		original, err := publication.evidence(stamp)
		if err != nil { return err }
		if evidence[index] == "" || original != evidence[index] || stamp[4] != stamps[index][4] || stamps[index][3] != "" && stamp[3] == stamps[index][3] {
			return errors.New("Original Document Publication Cleanup Changed")
		}
		publication.mutex.Lock()
		publication.cleanup = stamp
		publication.mutex.Unlock()
	}
	return nil
}

func readControllerRetirement(runtimeDir string) (*controllerRetirement, string, error) {
	publication, err := controllerDocumentPublication(filepath.Join(runtimeDir, "retirement.json"))
	if err != nil { return nil, "", err }
	if pending, err := publication.pending(); err != nil {
		return nil, "", err
	} else if pending {
		return nil, "", errors.New("Original Controller Retirement Publication Is Still Pending")
	}
	path := filepath.Join(runtimeDir, "retirement.json")
	if _, err := os.Lstat(path); os.IsNotExist(err) {
		if pending, err := publication.pending(); err != nil {
			return nil, "", err
		} else if pending {
			return nil, "", errors.New("Original Controller Retirement Publication Is Still Pending")
		}
		return nil, "ABSENT", nil
	} else if err != nil {
		return nil, "", err
	}
	if err := controllerSecretPath(path); err != nil {
		return nil, "", err
	}
	raw, err := readControllerBytes(path, 8192)
	if err != nil {
		return nil, "", err
	}
	var receipt controllerRetirement
	reader := json.NewDecoder(bytes.NewReader(raw))
	token, err := reader.Token()
	if err != nil || token != json.Delim('{') {
		return nil, "", errors.New("Controller Retirement Record Is Not An Object")
	}
	values := make(map[string]json.RawMessage)
	for reader.More() {
		token, err := reader.Token()
		if err != nil {
			return nil, "", err
		}
		name, valid := token.(string)
		if !valid {
			return nil, "", errors.New("Controller Retirement Field Is Invalid")
		}
		if _, exists := values[name]; exists {
			return nil, "", errors.New("Controller Retirement Record Contains Duplicate Fields")
		}
		var value json.RawMessage
		if err := reader.Decode(&value); err != nil {
			return nil, "", err
		}
		values[name] = value
	}
	if token, err := reader.Token(); err != nil || token != json.Delim('}') {
		return nil, "", errors.New("Controller Retirement Record Is Incomplete")
	}
	if err := reader.Decode(new(any)); err != io.EOF {
		return nil, "", errors.New("Controller Retirement Record Has Trailing Data")
	}
	fields := []string{"schemaVersion", "activationId", "serviceId", "epoch", "buildId", "releaseId", "manifestSha256", "operationId", "state", "pendingEffects", "recoveryRequired", "recordSha256"}
	if len(values) != len(fields) {
		return nil, "", errors.New("Controller Retirement Record Requires Owner Recovery")
	}
	for _, field := range fields {
		if value, exists := values[field]; !exists || string(value) == "null" {
			return nil, "", errors.New("Controller Retirement Field Is Missing")
		}
	}
	canonical, err := json.Marshal(values)
	if err != nil {
		return nil, "", err
	}
	decoder := json.NewDecoder(bytes.NewReader(canonical))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&receipt); err != nil {
		return nil, "", err
	}
	if !controllerRetirementChecksum(&receipt) {
		return nil, "", errors.New("Controller Retirement Record Is Partial Or Unconfirmed")
	}
	if receipt.State == "PARKED" {
		if err := verifyControllerParkedRecovery(runtimeDir, &receipt); err != nil {
			return nil, "", err
		}
	} else if receipt.State != "ACTIVE" && receipt.State != "SETTLED" || receipt.PendingEffects != 0 || receipt.State == "ACTIVE" && !receipt.RecoveryRequired || receipt.State == "SETTLED" && receipt.RecoveryRequired {
		return nil, "", errors.New("Controller Retirement State Requires Owner Recovery")
	}
	if pending, err := publication.pending(); err != nil {
		return nil, "", err
	} else if pending {
		return nil, "", errors.New("Original Controller Retirement Publication Is Still Pending")
	}
	return &receipt, receipt.State + ":" + receipt.ActivationID + ":" + controllerBytesDigest(raw), nil
}

func controllerRetirementOperation(receipt *controllerRetirement) (string, string, error) {
	if receipt.State != "PARKED" {
		return receipt.OperationID, "", nil
	}
	parts := strings.Split(receipt.OperationID, ":recovery:")
	if len(parts) != 2 || !controllerActivationPattern.MatchString(parts[0]) || !controllerDigest(parts[1]) || receipt.PendingEffects < 1 || receipt.PendingEffects > 4096 || !receipt.RecoveryRequired {
		return "", "", errors.New("Parked Controller Recovery Identity Is Invalid")
	}
	return parts[0], parts[1], nil
}

func verifyControllerParkedRecovery(runtimeDir string, receipt *controllerRetirement) error {
	_, digest, err := controllerRetirementOperation(receipt)
	if err != nil {
		return err
	}
	if receipt.State != "PARKED" {
		return errors.New("Parked Controller Recovery Is Required")
	}
	raw, serviceID, err := readControllerRegistryIdentity(runtimeDir)
	if err != nil {
		return err
	}
	if serviceID != receipt.ServiceID {
		return errors.New("Original Modern Registry Identity Changed")
	}
	if controllerBytesDigest(raw) != digest {
		return errors.New("Parked Controller Recovery Changed Before Handoff")
	}
	return nil
}

func controllerRetirementChecksum(receipt *controllerRetirement) bool {
	if receipt == nil || receipt.SchemaVersion != 2 || !controllerActivationPattern.MatchString(receipt.ActivationID) || !controllerDigest(receipt.RecordSHA256) {
		return false
	}
	identity := []string{strconv.Itoa(receipt.SchemaVersion), receipt.ActivationID, receipt.ServiceID, receipt.Epoch, receipt.BuildID, receipt.ReleaseID, receipt.ManifestSHA256, receipt.OperationID, receipt.State, strconv.Itoa(receipt.PendingEffects), strconv.FormatBool(receipt.RecoveryRequired)}
	return controllerBytesDigest([]byte(strings.Join(identity, "\n")+"\n")) == receipt.RecordSHA256
}

func requireControllerRetirement(runtimeDir string, selected *controllerSelection, expectedEpoch string) error {
	receipt, _, err := readControllerRetirement(runtimeDir)
	if err != nil {
		return err
	}
	return matchControllerRetirement(receipt, selected, expectedEpoch)
}

func matchControllerRetirement(receipt *controllerRetirement, selected *controllerSelection, expectedEpoch string) error {
	if receipt == nil || receipt.State != "SETTLED" && receipt.State != "PARKED" || receipt.ServiceID == "" || receipt.ServiceID != selected.ServiceID || receipt.BuildID != selected.BuildID || receipt.ReleaseID != selected.ReleaseID || receipt.ManifestSHA256 != selected.ManifestSHA256 || receipt.Epoch == "" || expectedEpoch != "" && receipt.Epoch != expectedEpoch || receipt.OperationID == "" {
		return errors.New("Previous Controller Effects Or Retirement Are Unconfirmed")
	}
	return nil
}

func writeControllerJSON(root, name string, value any) error {
	raw, err := json.Marshal(value)
	if err != nil {
		return err
	}
	stage, err := controllerCreateTemporary(root, ".commit-")
	if err != nil {
		return err
	}
	path := stage.Name()
	defer os.Remove(path)
	_, writeErr := stage.Write(append(raw, '\n'))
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
	if err := controllerProtectNewPath(path, false); err != nil {
		return err
	}
	return replaceControllerFile(path, filepath.Join(root, name))
}

func readControllerDiscovery(runtimeDir string) (*controllerDiscovery, error) {
	path := filepath.Join(runtimeDir, "controller.properties")
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 16384)
	if err != nil {
		return nil, err
	}
	values := make(map[string]string)
	for _, line := range strings.Split(strings.ReplaceAll(string(raw), "\r\n", "\n"), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, "!") {
			continue
		}
		parts := strings.SplitN(line, "=", 2)
		if len(parts) != 2 || values[parts[0]] != "" {
			return nil, errors.New("Controller Discovery Is Invalid")
		}
		values[parts[0]] = parts[1]
	}
	port, err := strconv.Atoi(values["port"])
	if err != nil {
		return nil, err
	}
	stream, err := strconv.Atoi(values["streamPort"])
	if err != nil {
		return nil, err
	}
	pid, err := strconv.ParseInt(values["pid"], 10, 64)
	if err != nil || pid < 1 {
		return nil, errors.New("Controller Process Identity Is Invalid")
	}
	protocol, err := strconv.Atoi(values["protocolVersion"])
	if err != nil {
		return nil, err
	}
	if port < 1 || port > 65535 || stream < 1 || stream > 65535 || values["token"] == "" || values["serviceId"] == "" || values["epoch"] == "" || values["buildId"] == "" || protocol < 1 {
		return nil, errors.New("Controller Discovery Is Incomplete")
	}
	return &controllerDiscovery{LaunchID: values["launchId"], PID: pid, Port: port, StreamPort: stream, Token: values["token"], ServiceID: values["serviceId"], Epoch: values["epoch"], Build: values["buildId"], Protocol: protocol}, nil
}

func controllerGET(discovery *controllerDiscovery, path string, result any) error {
	if !strings.HasPrefix(path, "/controller/") || strings.ContainsAny(path, "\r\n\\") {
		return errors.New("Controller Request Path Is Invalid")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://127.0.0.1:"+strconv.Itoa(discovery.Port)+path, nil)
	if err != nil {
		return err
	}
	request.Header.Set("Authorization", "Bearer "+discovery.Token)
	transport := &http.Transport{Proxy: nil, DisableKeepAlives: true}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, Timeout: 10 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return errors.New("Controller Redirect Was Refused") }}
	response, err := client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return errors.New("Controller Owner Request Was Refused")
	}
	if response.Header.Get("X-ReStudio-Controller-Epoch") != discovery.Epoch || response.Header.Get("X-ReStudio-Controller-Id") != discovery.ServiceID || discovery.LaunchID != "" && response.Header.Get("X-ReStudio-Controller-Launch") != discovery.LaunchID {
		return errors.New("Controller Owner Identity Changed During Request")
	}
	raw, err := io.ReadAll(io.LimitReader(response.Body, 4194305))
	if err != nil {
		return err
	}
	if len(raw) > 4194304 {
		return errors.New("Controller Response Is Too Large")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	if err := decoder.Decode(result); err != nil {
		return err
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return errors.New("Controller Response Has Trailing Data")
	}
	return nil
}

func controllerAttachable(ready string) bool {
	return ready == "READY" || ready == "STARTING" || ready == "RECOVERY"
}

func inspectInstalledController(discovery *controllerDiscovery) (*controllerRemoteInfo, error) {
	info, err := inspectControllerOwner(discovery)
	if err != nil {
		return nil, err
	}
	if info.ProtocolVersion != 7 || info.MinimumProtocolVersion != 6 {
		return nil, errors.New("Installed Controller Requires Protocol7 Minimum6. Preserve The Original Owner For Retirement")
	}
	if !controllerAttachable(info.Ready) {
		if info.Detail == "" {
			return nil, errors.New("Controller Is Not Ready: " + info.Ready)
		}
		return nil, errors.New("Controller Is Not Ready: " + info.Detail)
	}
	return info, nil
}

func inspectControllerOwner(discovery *controllerDiscovery) (*controllerRemoteInfo, error) {
	var info controllerRemoteInfo
	if err := controllerGET(discovery, "/controller/info", &info); err != nil {
		return nil, err
	}
	if info.ServiceID != discovery.ServiceID || info.Epoch != discovery.Epoch || info.Build != discovery.Build || info.ProtocolVersion != discovery.Protocol {
		return nil, errors.New("Controller Identity Changed")
	}
	return &info, nil
}

func rollbackControllerActivation(root, runtimeDir string, previous, next *controllerSelection, expectedRetirement string) error {
	unlock, err := controllerFileLock(filepath.Join(runtimeDir, "service.lock"))
	if err != nil {
		return err
	}
	defer unlock()
	pending, _, err := readControllerActivation(root)
	if err != nil {
		return err
	}
	if pending == nil || !reflect.DeepEqual(pending.Next, next) || !reflect.DeepEqual(pending.Previous, previous) {
		return errors.New("Controller Activation Changed Before Rollback")
	}
	identity, err := controllerFileIdentity(filepath.Join(runtimeDir, "service.lock"))
	if err != nil {
		return err
	}
	if pending.LockIdentity == "" || pending.LockIdentity != identity {
		return errors.New("Controller Activation Runtime Lock Changed Before Rollback")
	}
	idle, err := controllerActivationBrokerIdle(root, next)
	if err != nil {
		return err
	}
	if !idle {
		return errors.New("Controller Broker Start May Still Complete. Preserve Its Activation")
	}
	if expectedRetirement != "ABSENT" && !strings.HasPrefix(expectedRetirement, "SETTLED:") && !strings.HasPrefix(expectedRetirement, "PARKED:") {
		return errors.New("Previous Controller Activation Was Not Terminal. Preserve Owner Recovery")
	}
	if expectedRetirement == "ABSENT" && previous != nil {
		return errors.New("Previous Controller Retirement Is Missing. Preserve Owner Recovery")
	}
	stamp, err := controllerRetirementStamp(runtimeDir)
	if err != nil || stamp != expectedRetirement {
		return errors.New("Controller Activation May Have Admitted Effects. Preserve Owner Recovery")
	}
	current, err := readControllerSelection(root)
	if err != nil {
		return err
	}
	if current == nil || !reflect.DeepEqual(current, next) {
		return errors.New("Controller Selection Changed Before Rollback")
	}
	if previous == nil {
		if err := os.Remove(filepath.Join(root, "selected.json")); err != nil {
			return err
		}
		if err := syncControllerDirectory(root); err != nil {
			return err
		}
	} else if err := writeControllerJSON(root, "selected.json", previous); err != nil {
		return err
	}
	return writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion": 1, "state": "ROLLED_BACK", "previous": previous, "next": next})
}

func controllerRetirementStamp(runtimeDir string) (string, error) {
	_, stamp, err := readControllerRetirement(runtimeDir)
	return stamp, err
}

func controllerEmptyRuntime(runtimeDir string) error {
	entries, err := os.ReadDir(runtimeDir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if entry.Name() == "service.lock" {
			continue
		}
		if entry.Name() == "controller-launch.log" {
			info, err := entry.Info()
			if err != nil {
				return err
			}
			if info.Mode().IsRegular() && info.Size() == 0 {
				continue
			}
		}
		return errors.New("Controller Selection Is Missing But Runtime Authority Exists. Preserve Owner Recovery")
	}
	return nil
}
