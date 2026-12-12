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

type controllerRemoteCapability struct {
	ID    string `json:"id"`
	Ready string `json:"ready"`
}

type controllerRemoteInfo struct {
	ServiceID              string                       `json:"serviceId"`
	Epoch                  string                       `json:"epoch"`
	ProtocolVersion        int                          `json:"protocolVersion"`
	MinimumProtocolVersion int                          `json:"minimumProtocolVersion"`
	Build                  string                       `json:"build"`
	Ready                  string                       `json:"ready"`
	Detail                 string                       `json:"detail"`
	Capabilities           []controllerRemoteCapability `json:"capabilities"`
}

func (info *controllerRemoteInfo) supportsNativeRecovery() bool {
	if info == nil {
		return false
	}
	for _, capability := range info.Capabilities {
		if capability.ID == "native-execution-recovery-v1" {
			return true
		}
	}
	return false
}

func (info *controllerRemoteInfo) legacyNativeRecovery() bool {
	return !info.supportsNativeRecovery() && info.nativeRecoveryState() != ""
}

func (info *controllerRemoteInfo) nativeRecoveryState() string {
	if info == nil || info.Ready != "RECOVERY" {
		return ""
	}
	for _, capability := range info.Capabilities {
		if capability.ID == "native-execution-recovery-v1" && capability.Ready != "READY" && capability.Ready != "" {
			return capability.Ready
		}
	}
	if strings.HasPrefix(info.Detail, "Original Native Execution Requires Recovery") ||
		strings.HasPrefix(info.Detail, "Original Native Execution Start Requires Recovery") {
		return "RECOVERY"
	}
	if info.Detail == "Original Native Execution Is Being Recovered" {
		return "STARTING"
	}
	return ""
}

func cmdControllerLaunch(args []string) {
	flags := flag.NewFlagSet("controller-launch", flag.ContinueOnError)
	digest := flags.String("manifest-sha256", "", "Installed manifest SHA-256")
	javaPath := flags.String("java", "", "Explicit existing Java executable")
	javaDigest := flags.String("java-sha256", "", "Explicit existing Java SHA-256")
	javaBytes := flags.Int64("java-bytes", 0, "Explicit existing Java bytes")
	resume := flags.String("resume-selected", "", "Resume The Committed Launch Identity")
	preserve := flags.Bool("preserve-existing", false, "Preserve Any Existing Controller")
	if err := flags.Parse(args); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	var result map[string]string
	var err error
	if *preserve && *resume == "" {
		result, err = launchControllerSelection(*digest, *javaPath, *javaDigest, *javaBytes, "", true, nil)
	} else if *resume == "" {
		result, err = launchInstalledController(*digest, *javaPath, *javaDigest, *javaBytes)
	} else if *preserve || !controllerActivationPattern.MatchString(*resume) || *javaPath != "" || *javaDigest != "" || *javaBytes != 0 {
		err = errors.New("Committed Controller Resume Identity Is Invalid")
	} else {
		result, err = launchControllerSelection(*digest, "", "", 0, *resume, false, nil)
	}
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

type controllerActiveOwner struct {
	Selection controllerSelection
	Ready     map[string]string
}

func (owner *controllerActiveOwner) Error() string {
	return "Existing Controller Must Retire Before Another Release Can Be Selected"
}

func launchInstalledController(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64) (map[string]string, error) {
	defer controllerPhase("launch.total")()
	result, err := launchControllerRelease(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
	var owner *controllerActiveOwner
	if !errors.As(err, &owner) {
		return result, err
	}
	previous, ready := owner.Selection, owner.Ready
	if ready["state"] != "READY" || ready["serviceId"] != previous.ServiceID || ready["buildId"] != previous.BuildID || ready["epoch"] == "" {
		return nil, errors.New("Existing Controller Identity Changed Before Retirement")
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
	return launchControllerSelection(digest, selectedJava, selectedJavaDigest, selectedJavaBytes, "", false, nil)
}

func launchControllerSelection(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64, resume string, preserve bool, prepared *controllerSelection) (map[string]string, error) {
	result, err := launchControllerSelectionLocked(digest, selectedJava, selectedJavaDigest, selectedJavaBytes, resume, preserve, prepared)
	var missing *controllerJavaRequired
	if !errors.As(err, &missing) {
		return result, err
	}
	if err := missing.provision(); err != nil {
		return nil, err
	}
	return launchControllerSelectionLocked(digest, selectedJava, selectedJavaDigest, selectedJavaBytes, resume, preserve, prepared)
}

func launchControllerSelectionLocked(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64, resume string, preserve bool, prepared *controllerSelection) (map[string]string, error) {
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
	accountUnlock, unlock, err := lockControllerInstallation(account, root)
	if err != nil {
		return nil, err
	}
	accountHeld := true
	defer func() {
		if accountHeld {
			accountUnlock()
		}
	}()
	defer func() {
		if unlock != nil {
			unlock()
		}
	}()
	handoffRecovery := func(work func() error) error {
		unlock()
		unlock = nil
		accountUnlock()
		accountHeld = false
		result := work()
		var lockErr error
		accountUnlock, unlock, lockErr = lockControllerInstallation(account, root)
		if lockErr != nil {
			return lockErr
		}
		accountHeld = true
		return result
	}
	locked()
	if preserve {
		if err := requireUnstartedController(root, account, ""); err != nil {
			return nil, err
		}
	}
	if resume != "" {
		selected, err := readControllerSelection(root)
		if err != nil {
			return nil, err
		}
		if err := requireControllerResumeSelection(selected, digest, resume); err != nil {
			return nil, err
		}
	}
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
	layout, err := ensureControllerAccountLayout(root, account, preserve)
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
	if prepared != nil {
		pending, _, err := readControllerActivation(root)
		if err != nil {
			return nil, err
		}
		if pending != nil && !sameControllerActivationSelection(prepared, pending.Next) ||
			selected != nil && selected.ManifestSHA256 == digest && !sameControllerActivationSelection(prepared, selected) {
			return nil, errors.New("Prepared SSH Controller Selection Changed Before Activation")
		}
	}
	if err := requireControllerResumeSelection(selected, digest, resume); err != nil {
		return nil, err
	}
	if err := preflightControllerHostBroker(account.Home); err != nil {
		return nil, err
	}
	if retirement != nil && retirement.State != "TERMINAL" {
		original := &retirement.Original
		if original.Modern == nil || original.Layout != *layout || selected == nil || original.Modern.ServiceID != selected.ServiceID ||
			original.Modern.ManifestSHA256 != selected.ManifestSHA256 || original.Modern.Epoch != selected.Epoch {
			return nil, errors.New("Original Owner Retirement Requires Recovery Before Controller Launch")
		}
		preparedHandoff := func(work func() error) error {
			if err := handoffRecovery(work); err != nil {
				return err
			}
			current, err := readControllerSelection(root)
			if err != nil {
				return err
			}
			currentLayout, err := readControllerAccountLayout(root)
			if err != nil {
				return err
			}
			retained, err := readControllerLegacyRetirement(root)
			if err != nil {
				return err
			}
			if retained == nil || retained.State != "RECOVERY_REQUESTED" || !reflect.DeepEqual(retained.Original, *original) ||
				!reflect.DeepEqual(current, selected) || *currentLayout != *layout {
				return errors.New("Stopped Controller Recovery Authority Changed During Handoff")
			}
			return nil
		}
		if err := retireControllerLegacy(root, original.ManifestSHA256, account, original, 0, retirement, true, preparedHandoff, ""); err != nil {
			var pending *controllerLegacyPending
			if errors.As(err, &pending) {
				return map[string]string{"state": "UPDATE_PENDING", "detail": pending.Detail}, nil
			}
			return nil, err
		}
		current, err := readControllerSelection(root)
		if err != nil {
			return nil, err
		}
		if !reflect.DeepEqual(current, selected) {
			return nil, errors.New("Stopped Controller Selection Changed During Retirement")
		}
	}
	if resume != "" {
		pending, _, err := readControllerActivation(root)
		if err != nil {
			return nil, err
		}
		if pending != nil && !sameControllerActivationSelection(pending.Next, selected) {
			return nil, errors.New("Another Controller Selection Requires Recovery")
		}
	}
	javaChosen := controllerPhase("launch.java")
	defer javaChosen()
	if selected.claims() && selectedJava != "" && (selected.JavaPath != selectedJava || selected.JavaSHA256 != selectedJavaDigest || selected.JavaBytes != selectedJavaBytes) {
		return nil, errors.New("Claim-Capable Controller Java Must Match The Committed Selection")
	}
	java, javaDigest, javaBytes, err := controllerReleaseJava(release, manifest, selected, selectedJava, selectedJavaDigest, selectedJavaBytes)
	if err != nil {
		return nil, err
	}
	if selected.claims() && (selected.JavaPath != java || selected.JavaSHA256 != javaDigest || selected.JavaBytes != javaBytes) {
		return nil, errors.New("Claim-Capable Controller Java Must Match The Committed Selection")
	}
	javaChosen()
	superseded := false
	if runtime.GOOS == "linux" && retirement == nil && resume == "" && (selected == nil || selected.ManifestSHA256 != digest) {
		superseded, err = supersedeControllerActivation(root, runtimeDir, account.Home, digest, selected)
		if err != nil {
			return nil, err
		}
	}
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
				return nil, &controllerActiveOwner{Selection: *current, Ready: result}
			}
		}
		return result, nil
	}
	selected, err = readControllerSelection(root)
	if err != nil {
		return nil, err
	}
	if err := requireControllerResumeSelection(selected, digest, resume); err != nil {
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
			if err := requireControllerActiveSelection(runtimeDir, selected, discovery, info); err != nil {
				return nil, err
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
	if err := requireControllerResumeSelection(selected, digest, resume); err != nil {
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
					lockPath := filepath.Join(runtimeDir, "service.lock")
					lockIdentity, err := controllerFileIdentity(lockPath)
					if err != nil {
						return nil, err
					}
					discovery, err := stoppedControllerDiscovery(root, layout, selected)
					if err != nil {
						return nil, err
					}
					operation, err := controllerUUID()
					if err != nil {
						return nil, err
					}
					ownerUnlock()
					ownerHeld = false
					if err := parkStoppedController(root, digest, layout, active, operation, handoffRecovery, false); err != nil {
						return nil, err
					}
					ownerUnlock, err = controllerFileLockWait(lockPath, false)
					if err != nil {
						return nil, err
					}
					ownerHeld = true
					current, err := readControllerSelection(root)
					if err != nil {
						return nil, err
					}
					currentLayout, err := readControllerAccountLayout(root)
					if err != nil {
						return nil, err
					}
					currentLock, err := controllerFileIdentity(lockPath)
					if err != nil {
						return nil, err
					}
					currentDiscovery, err := stoppedControllerDiscovery(root, layout, selected)
					if err != nil {
						return nil, err
					}
					if !reflect.DeepEqual(current, selected) || *currentLayout != *layout || currentLock != lockIdentity || discovery.SHA256 != currentDiscovery.SHA256 {
						return nil, errors.New("Stopped Controller Identity Changed During Retirement")
					}
					settled, _, err := readControllerRetirement(runtimeDir)
					if err != nil {
						return nil, err
					}
					original := &controllerLegacyInspection{Modern: active, Epoch: active.Epoch, BuildID: active.BuildID, OperationID: operation}
					if err := verifyControllerModernSettlement(original, settled); err != nil {
						return nil, err
					}
				} else {
					return nil, err
				}
			}
		}
	}
	adoptedServiceID := ""
	if selected == nil {
		if superseded {
			err = controllerRuntimeWithoutOwner(runtimeDir, true)
		} else {
			adoptedServiceID, err = controllerAdoptRuntimeForLaunch(root, runtimeDir, account, preserve)
		}
		if err != nil {
			return nil, err
		}
	}
	retired, retirementStamp, err := readControllerRetirement(runtimeDir)
	if err != nil {
		return nil, err
	}
	if err := requireControllerRetirementFloor(selected, retired); err != nil {
		return nil, err
	}
	next, err := prepareControllerSelection(release, layout, manifest, selected, adoptedServiceID, java, javaDigest, javaBytes, prepared)
	if err != nil {
		return nil, err
	}
	lockIdentity, err := controllerFileIdentity(filepath.Join(runtimeDir, "service.lock"))
	if err != nil {
		return nil, err
	}
	pending := &controllerActivation{SchemaVersion: 1, State: "PREPARED", Previous: selected, Next: next, Prior: retirementStamp, LockIdentity: lockIdentity}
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
	if err := startControllerHostBroker(root, next, java, arguments, release); err != nil {
		var rollbackErr error
		if !superseded {
			rollbackErr = rollbackControllerActivation(root, runtimeDir, selected, next, retirementStamp)
		}
		if superseded || rollbackErr != nil {
			detail := controllerBrokerFailure(err).Error()
			if rollbackErr != nil {
				detail += ". " + rollbackErr.Error()
			}
			pending.Error = detail
			if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
				return nil, err
			}
			return controllerActivationPending(next, "SELECTED", detail), nil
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
	pending.Error = controllerReadinessFailure(root, runtimeDir)
	if err := writeControllerJSON(root, "activation.pending.json", pending); err != nil {
		return nil, err
	}
	return controllerActivationPending(pending.Next, "SELECTED", pending.Error), nil
}

func prepareControllerSelection(release string, layout *controllerAccountLayout, manifest *controllerManifest, selected *controllerSelection,
	serviceID, java, javaDigest string, javaBytes int64, prepared *controllerSelection) (*controllerSelection, error) {
	previous := ""
	schema := 1
	if selected != nil {
		previous, serviceID, schema = selected.ManifestSHA256, selected.ServiceID, selected.SchemaVersion
	}
	var launchID, committedAt string
	if prepared != nil {
		launchID, committedAt = prepared.LaunchID, prepared.CommittedAt
	} else {
		var err error
		launchID, err = controllerUUID()
		if err != nil {
			return nil, err
		}
		committedAt = controllerNow()
	}
	storage, err := controllerSelectionStorage(layout.InstallPath, java, release, layout)
	if err != nil {
		return nil, err
	}
	mode := "EXISTING"
	if strings.HasPrefix(java, filepath.Join(layout.InstallPath, "runtimes")+string(os.PathSeparator)) {
		mode = "PRIVATE"
	}
	next := &controllerSelection{LaunchID: launchID, SchemaVersion: schema, ManifestSHA256: filepath.Base(release), ReleaseID: manifest.ReleaseID,
		BuildID: manifest.BuildID, ServiceID: serviceID, Previous: previous, CommittedAt: committedAt, JavaPath: java, JavaSHA256: javaDigest,
		JavaBytes: javaBytes, JavaMode: mode, Storage: storage}
	if err := requireControllerSelectionFloor(selected, next); err != nil {
		return nil, err
	}
	if prepared != nil && !reflect.DeepEqual(prepared, next) {
		return nil, errors.New("Prepared SSH Controller Selection Changed")
	}
	return next, nil
}

func requireControllerResumeSelection(selected *controllerSelection, digest, launchID string) error {
	if launchID != "" && (selected == nil || selected.ManifestSHA256 != digest || selected.LaunchID != launchID) {
		return errors.New("Committed Controller Selection Changed Before Restart")
	}
	if selected.claims() && selected.ManifestSHA256 != digest {
		return errors.New("Controller Release Is Outside The Committed Claim-Capable Selection")
	}
	return nil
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
	if err := requireControllerRetirementFloor(journal.Previous, receipt); err != nil {
		return nil, err
	}
	if err := requireControllerSelectionFloor(selected, journal.Previous); err != nil {
		return nil, err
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
	capability := len(args) == 1 && args[0] == "--direct-enrollment-capability"
	setup := len(args) == 1 && args[0] == "--setup"
	direct := len(args) == 1 && args[0] == "--configure-direct"
	proof := len(args) == 2 && args[0] == "--setup-proof" && controllerSetupEnvironment(args[1])
	enroll := (len(args) == 3 || len(args) == 4 && args[3] == "--approve-default-root") && args[0] == "--configure-direct-enroll" && controllerActivationPattern.MatchString(args[1]) && controllerSetupEnvironment(args[2])
	renew := len(args) == 2 && args[0] == "--renew-direct" && controllerSetupEnvironment(args[1])
	approve := len(args) == 2 && args[0] == "--approve-direct-root" && controllerSetupEnvironment(args[1])
	if len(args) != 0 && !setup && !direct && !proof && !enroll && !renew && !approve && !capability {
		fmt.Fprintln(os.Stderr, "Controller Discovery Does Not Accept Paths")
		os.Exit(2)
	}
	owner, err := discoverController()
	result := map[string]any{"state": "SETUP_PENDING"}
	if err != nil {
		var unavailable *controllerHostUnavailable
		if !errors.As(err, &unavailable) {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		result = map[string]any{"state": "UNAVAILABLE", "capability": unavailable.Capability, "detail": unavailable.Detail}
	} else if owner != nil {
		result = owner.response()
	}
	if setup && result["state"] == "READY" {
		result = map[string]any{"state": result["state"], "lifetime": result["lifetime"], "build": result["build"], "protocol": result["protocol"], "minimumProtocol": result["minimumProtocol"]}
	}
	if direct || proof || enroll || renew || approve || capability {
		if result["state"] != "READY" {
			fmt.Fprintln(os.Stderr, "Controller Must Be Ready To Configure Direct Access")
			os.Exit(1)
		}
		configured, err := setupDirectController(owner, args)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		if err := json.NewEncoder(os.Stdout).Encode(configured); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	if err := json.NewEncoder(os.Stdout).Encode(result); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

type controllerDirectRegistration struct {
	DeviceID         string `json:"deviceId"`
	DeviceRevision   string `json:"deviceRevision"`
	Endpoint         string `json:"endpoint"`
	EndpointRevision string `json:"endpointRevision"`
}

func controllerSetupEnvironment(environment string) bool {
	return environment == "PRODUCTION" || environment == "DEVELOPMENT"
}

type controllerAttachment struct {
	discovery       *controllerDiscovery
	discoveryFile   string
	lifetime        string
	broker          string
	minimumProtocol int
}

func (owner *controllerAttachment) response() map[string]any {
	d := owner.discovery
	return map[string]any{"state": "READY", "lifetime": owner.lifetime, "broker": owner.broker, "port": d.Port, "streamPort": d.StreamPort,
		"token": d.Token, "serviceId": d.ServiceID, "epoch": d.Epoch, "build": d.Build, "protocol": d.Protocol, "minimumProtocol": owner.minimumProtocol}
}

func setupDirectController(owner *controllerAttachment, args []string) (any, error) {
	runtimeDir := filepath.Dir(owner.discoveryFile)
	discovery, err := readControllerEndpoint(owner.discoveryFile)
	if err != nil {
		return nil, err
	}
	if *discovery != *owner.discovery {
		return nil, errors.New("Controller Owner Changed Before Direct Configuration")
	}
	capability := args[0] == "--direct-enrollment-capability"
	if args[0] == "--configure-direct-enroll" || capability {
		service := os.Getenv("RESTUDIO_DIRECT_EXPECTED_SERVICE")
		epoch := os.Getenv("RESTUDIO_DIRECT_EXPECTED_EPOCH")
		build := os.Getenv("RESTUDIO_DIRECT_EXPECTED_BUILD")
		if (service != "" || epoch != "" || build != "") && (service != discovery.ServiceID || epoch != discovery.Epoch || build != discovery.Build) {
			return nil, errors.New("Controller Owner Changed Before Direct Configuration")
		}
	}
	if capability {
		operator, err := operatorDirectTLS(runtimeDir)
		if err != nil {
			return nil, err
		}
		return map[string]any{"directEnrollmentVersion": "1", "managedCertificate": !operator}, nil
	}
	if args[0] == "--setup-proof" {
		var proof struct {
			DeviceID  string `json:"deviceId"`
			PublicKey string `json:"publicKey"`
		}
		err = controllerGET(discovery, "/controller/direct/setup-proof?environment="+args[1], &proof)
		return proof, err
	}
	if args[0] == "--renew-direct" {
		changed, err := provisionDirectCertificate(discovery, runtimeDir, args[1], nil)
		return map[string]bool{"renewed": changed}, err
	}
	if args[0] == "--approve-direct-root" {
		var approved struct {
			ProfileID string `json:"profileId"`
		}
		body := strings.NewReader(`{"environment":"` + args[1] + `"}`)
		err := controllerOwnerRequest(discovery, http.MethodPost, "/controller/direct/approve-root", body, &approved)
		return approved, err
	}
	var registered controllerDirectRegistration
	body := []byte("{}")
	if args[0] == "--configure-direct-enroll" {
		ticket, readErr := io.ReadAll(io.LimitReader(os.Stdin, 257))
		defer clear(ticket)
		if readErr != nil || len(ticket) < 32 || len(ticket) > 256 || !setupTicketCharacters(ticket) {
			return nil, errors.New("Controller Enrollment Ticket Is Invalid")
		}
		body = append([]byte(`{"attemptId":"`+args[1]+`","environment":"`+args[2]+`","ticket":"`), ticket...)
		body = append(body, '"')
		if len(args) == 4 {
			body = append(body, `,"approveDefaultRoot":true`...)
		}
		body = append(body, '}')
		defer clear(body)
		managed, err := provisionDirectCertificate(discovery, runtimeDir, args[2], body)
		if err != nil {
			return nil, err
		}
		if managed {
			body = []byte("{}")
		}
	}
	err = controllerOwnerRequest(discovery, http.MethodPost, "/controller/direct/configure", bytes.NewReader(body), &registered)
	return registered, err
}

func setupTicketCharacters(ticket []byte) bool {
	for _, character := range ticket {
		if !(character >= 'A' && character <= 'Z' || character >= 'a' && character <= 'z' || character >= '0' && character <= '9' || character == '-' || character == '_') {
			return false
		}
	}
	return true
}

func discoverController() (*controllerAttachment, error) {
	if desktop, err := discoverDesktopController(); err != nil || desktop != nil {
		return desktop, err
	}
	root, err := controllerInstallRoot()
	if err != nil {
		return nil, err
	}
	runtimeDir, err := controllerRuntimeDirectory(root)
	if err != nil {
		if runtime.GOOS == "linux" && errors.Is(err, os.ErrNotExist) {
			return discoverUnstartedController(root)
		}
		return nil, err
	}
	discovery, err := readControllerDiscovery(runtimeDir)
	if err != nil {
		if runtime.GOOS == "linux" && errors.Is(err, os.ErrNotExist) {
			return discoverUnstartedController(root)
		}
		return nil, err
	}
	info, err := inspectInstalledController(discovery)
	if err != nil {
		return nil, err
	}
	selected, err := readControllerSelection(root)
	if err != nil {
		return nil, controllerSelectionRecovery(root)
	}
	if selected == nil {
		selected, err = restoreControllerDiscoverySelection(root, runtimeDir, discovery, info)
		if err != nil {
			return nil, err
		}
	}
	if err := requireControllerActiveSelection(runtimeDir, selected, discovery, info); err != nil {
		return nil, err
	}
	broker, err := confirmControllerBroker(root, selected, discovery)
	if err != nil {
		return nil, err
	}
	return &controllerAttachment{discovery, filepath.Join(runtimeDir, "controller.properties"), "SSH_INDEPENDENT", broker, info.MinimumProtocolVersion}, nil
}

func discoverUnstartedController(root string) (*controllerAttachment, error) {
	account, err := controllerAccount()
	if err != nil {
		return nil, err
	}
	unlock, err := controllerAccountLock(account)
	if err != nil {
		return nil, err
	}
	defer unlock()
	if err := requireUnstartedController(root, account, ""); err != nil {
		return nil, err
	}
	return nil, nil
}

func requireUnstartedController(root string, account *controllerAccountIdentity, lockedRuntime string) error {
	recovery := controllerRuntimeRecovery("Controller Discovery Is Missing And Owner Records Require Recovery")
	if root != filepath.Join(account.LocatorDirectory, "installation") {
		return recovery
	}
	selected, err := readControllerSelection(root)
	if err != nil {
		return err
	}
	if selected != nil {
		return recovery
	}
	_, activation, err := readControllerActivation(root)
	if err != nil {
		return err
	}
	if len(activation) != 0 {
		var record controllerActivation
		if err := json.Unmarshal(activation, &record); err != nil || record.State != "ROLLED_BACK" || record.Previous != nil {
			return recovery
		}
	}
	legacy := controllerLegacyEvidence(root)
	for _, path := range []string{filepath.Join(root, "startup.json"), filepath.Join(root, "startup.pending.json"), filepath.Join(legacy, "legacy-inspection.json"), filepath.Join(legacy, "legacy-retirement.json")} {
		if _, err := os.Lstat(path); err == nil {
			return recovery
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	claim, err := readControllerLayoutClaim(root)
	if err != nil {
		return err
	}
	var runtimes []string
	allowMissing := false
	if _, err := os.Lstat(filepath.Join(account.LocatorDirectory, "layout.json")); errors.Is(err, os.ErrNotExist) {
		if claim != nil || len(activation) != 0 {
			return recovery
		}
		runtimes, err = controllerKnownRuntimes(account)
		if err != nil {
			return err
		}
		allowMissing = true
	} else if err != nil {
		return err
	} else {
		layout, err := readControllerAccountLayout(root)
		if err != nil {
			return controllerRuntimeRecovery("The Controller Account Layout Could Not Be Verified")
		}
		if claim != nil && (claim.Layout != *layout || len(claim.ObservedProcesses) != 0) {
			return recovery
		}
		runtimes = []string{layout.RuntimePath}
	}
	for _, runtimeDir := range runtimes {
		if err := requireControllerUnclaimedRuntime(runtimeDir, allowMissing, runtimeDir == lockedRuntime); err != nil {
			return err
		}
	}
	if allowMissing {
		if _, err := controllerKnownRuntimeCandidate(runtimes); err != nil {
			return controllerRuntimeRecovery("The Existing Controller Runtime Layout Could Not Be Selected")
		}
	}
	if err := preflightControllerHostBroker(account.Home); err != nil {
		return err
	}
	idle, err := controllerActivationBrokerIdle(root, nil)
	if err != nil {
		return err
	}
	if !idle {
		return controllerRuntimeRecovery("Controller Discovery Is Missing And The User Service Could Not Be Ruled Out")
	}
	return nil
}

func controllerRuntimeRecovery(detail string) error {
	return controllerUnavailable("CONTROLLER_RUNTIME_RECOVERY", detail+". Preserve Owner Recovery")
}

func requireControllerUnclaimedRuntime(runtimeDir string, allowMissing, locked bool) error {
	if _, err := os.Lstat(runtimeDir); allowMissing && errors.Is(err, os.ErrNotExist) {
		return nil
	} else if err != nil {
		return controllerRuntimeRecovery("The Controller Runtime Directory Could Not Be Inspected")
	}
	if err := controllerSecurePath(runtimeDir, true); err != nil {
		return controllerRuntimeRecovery("The Controller Runtime Directory Is Unsafe")
	}
	if !locked {
		path := filepath.Join(runtimeDir, "service.lock")
		if _, err := os.Lstat(path); err == nil {
			identity, err := controllerFileIdentity(path)
			if err != nil {
				return controllerRuntimeRecovery("The Controller Runtime Lock Could Not Be Verified")
			}
			lock, err := retainControllerRuntimeLock(path, identity)
			if err != nil {
				return controllerRuntimeRecovery("The Controller Runtime Lock Could Not Be Verified")
			}
			defer lock.close()
			if err := lock.acquire(); err != nil {
				return controllerRuntimeRecovery("The Controller Runtime Lock Could Not Be Acquired")
			}
		} else if !errors.Is(err, os.ErrNotExist) {
			return controllerRuntimeRecovery("The Controller Runtime Lock Could Not Be Verified")
		}
	}
	switch err := controllerRuntimeWithoutOwner(runtimeDir, runtime.GOOS == "linux"); err {
	case nil:
		return nil
	case errControllerRuntimeAuthority:
		return controllerRuntimeRecovery("The Controller Runtime Contains Owner Evidence")
	case errControllerRuntimeUnsafeLog:
		return controllerRuntimeRecovery("The Controller Runtime Startup Log Is Unsafe")
	default:
		return controllerRuntimeRecovery("The Controller Runtime Contents Could Not Be Verified")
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
		if controllerSSHExecutionPlatform(layout.InstallPath) {
			identity = append(identity, "-Drestudio.controller.sshExecutionBootstrap="+controllerBootstrapPath(layout.InstallPath, manifest))
		}
	}
	if controllerDefaultJVM() {
		identity = append(identity, "-Xmx1536m", "-XX:ParallelGCThreads=4", "-XX:ConcGCThreads=2", "-XX:CICompilerCount=4", "-XX:MinHeapFreeRatio=20", "-XX:MaxHeapFreeRatio=40", "-XX:G1PeriodicGCInterval=60000", "-Djdk.nio.maxCachedBufferSize=262144")
	}
	if nmt := strings.ToLower(strings.TrimSpace(os.Getenv("RESTUDIO_CONTROLLER_NMT"))); nmt == "summary" || nmt == "detail" {
		identity = append(identity, "-XX:NativeMemoryTracking="+nmt)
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
	if desktopControllerSelection(raw) {
		return nil, desktopControllerUpdate()
	}
	return parseControllerSelection(raw)
}

func desktopControllerSelection(raw []byte) bool {
	var header struct {
		SchemaVersion int    `json:"schemaVersion"`
		Kind          string `json:"kind"`
	}
	return json.Unmarshal(raw, &header) == nil && header.Kind == "LOCAL_JAVA" && (header.SchemaVersion == 2 || header.SchemaVersion == 4)
}

func desktopControllerUpdate() error {
	return controllerUnavailable("CONTROLLER_SELECTION_LOCAL_OWNER", "This Controller Is Managed By Its Desktop App. Use That App To Start Or Update It")
}

func controllerSelectionRecovery(root string) error {
	path := filepath.Join(root, "selected.json")
	if err := controllerSecretPath(path); err != nil {
		return controllerUnavailable("CONTROLLER_SELECTION_UNSAFE", "The Controller Selection Could Not Be Verified As A Private File. Recover Its Original Ownership On The SSH Host")
	}
	raw, err := readControllerBytes(path, 65536)
	if err == nil && desktopControllerSelection(raw) {
		return desktopControllerUpdate()
	}
	return controllerUnavailable("CONTROLLER_SELECTION_INVALID", "The Controller Selection Is Invalid Or Unsupported. Recover The Original Selection On The SSH Host")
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
	if selected.SchemaVersion != 1 && !selected.claims() || !controllerDigest(selected.ManifestSHA256) || !controllerToken(selected.ReleaseID) || !controllerToken(selected.BuildID) || selected.claims() && !controllerActivationPattern.MatchString(selected.ServiceID) {
		return nil, errors.New("Installed Controller Selection Is Invalid")
	}
	return &selected, nil
}

const controllerClaimSelection = 3
const controllerClaimRetirement = 3

func (selected *controllerSelection) claims() bool {
	return selected != nil && selected.SchemaVersion == controllerClaimSelection
}

func requireControllerSelectionFloor(current, next *controllerSelection) error {
	if !current.claims() && !next.claims() {
		return nil
	}
	if !current.claims() || !next.claims() || current.ServiceID != next.ServiceID || current.ManifestSHA256 != next.ManifestSHA256 ||
		current.ReleaseID != next.ReleaseID || current.BuildID != next.BuildID || current.JavaPath != next.JavaPath ||
		current.JavaSHA256 != next.JavaSHA256 || current.JavaBytes != next.JavaBytes || current.JavaMode != next.JavaMode ||
		!reflect.DeepEqual(current.Storage, next.Storage) {
		return errors.New("Controller Selection Is Outside The Committed Claim-Capable Owner")
	}
	return nil
}

func requireControllerRetirementFloor(selected *controllerSelection, receipt *controllerRetirement) error {
	if !selected.claims() {
		if receipt != nil && receipt.SchemaVersion == controllerClaimRetirement {
			return errors.New("Claim-Capable Controller Runtime Requires Its Committed Selection")
		}
		return nil
	}
	if receipt == nil || receipt.ManifestSHA256 != selected.ManifestSHA256 || receipt.ServiceID != selected.ServiceID ||
		receipt.BuildID != selected.BuildID || receipt.ReleaseID != selected.ReleaseID {
		return errors.New("Claim-Capable Controller Retirement Does Not Match Its Committed Selection")
	}
	return nil
}

func requireControllerActiveSelection(runtimeDir string, selected *controllerSelection, discovery *controllerDiscovery, info *controllerRemoteInfo) error {
	receipt, _, err := readControllerRetirement(runtimeDir)
	if err != nil {
		return err
	}
	if err := requireControllerRetirementFloor(selected, receipt); err != nil {
		return err
	}
	if selected.claims() && (receipt.SchemaVersion != controllerClaimRetirement || receipt.State != "ACTIVE" ||
		receipt.Epoch != info.Epoch || info.ServiceID != selected.ServiceID || info.Build != selected.BuildID ||
		discovery.LaunchID != selected.LaunchID) {
		return errors.New("Claim-Capable Controller Has No Matching Active Owner Receipt")
	}
	return nil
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
	if receipt == nil || receipt.SchemaVersion != 2 && receipt.SchemaVersion != controllerClaimRetirement || !controllerActivationPattern.MatchString(receipt.ActivationID) || !controllerDigest(receipt.RecordSHA256) {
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
	return readControllerEndpoint(filepath.Join(runtimeDir, "controller.properties"))
}

func readControllerEndpoint(path string) (*controllerDiscovery, error) {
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
	return controllerOwnerRequest(discovery, http.MethodGet, path, nil, result)
}

func controllerOwnerRequest(discovery *controllerDiscovery, method, path string, body io.Reader, result any) error {
	return controllerOwnerRequestContext(context.Background(), discovery, method, path, body, result)
}

func controllerOwnerRequestContext(parent context.Context, discovery *controllerDiscovery, method, path string, body io.Reader, result any) error {
	if !strings.HasPrefix(path, "/controller/") || strings.ContainsAny(path, "\r\n\\") {
		return errors.New("Controller Request Path Is Invalid")
	}
	timeout := 10 * time.Second
	direct := method == http.MethodPost && path == "/controller/direct/configure"
	certificate := method == http.MethodPost && (path == "/controller/direct/certificate-plan" || path == "/controller/direct/certificate-challenge")
	approval := method == http.MethodPost && path == "/controller/direct/approve-root"
	setup := direct || certificate || approval || method == http.MethodGet && strings.HasPrefix(path, "/controller/direct/setup-proof?")
	if direct {
		timeout = 180 * time.Second
	} else if certificate {
		timeout = 25 * time.Second
	}
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, method, "http://127.0.0.1:"+strconv.Itoa(discovery.Port)+path, body)
	if err != nil {
		return err
	}
	request.Header.Set("Authorization", "Bearer "+discovery.Token)
	if body != nil {
		request.Header.Set("Content-Type", "application/json")
	}
	transport := &http.Transport{Proxy: nil, DisableKeepAlives: true}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, Timeout: timeout, CheckRedirect: func(*http.Request, []*http.Request) error { return errors.New("Controller Redirect Was Refused") }}
	response, err := client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK && !setup {
		return errors.New("Controller Owner Request Was Refused")
	}
	if response.Header.Get("X-ReStudio-Controller-Epoch") != discovery.Epoch || response.Header.Get("X-ReStudio-Controller-Id") != discovery.ServiceID || discovery.LaunchID != "" && response.Header.Get("X-ReStudio-Controller-Launch") != discovery.LaunchID {
		return errors.New("Controller Owner Identity Changed During Request")
	}
	if response.StatusCode != http.StatusOK {
		var failed struct {
			Error string `json:"error"`
		}
		if json.NewDecoder(io.LimitReader(response.Body, 4096)).Decode(&failed) == nil {
			switch failed.Error {
			case "Direct Controller Configuration Or TLS Files Are Missing",
				"Direct Controller Configuration Is Invalid",
				"Direct Controller Endpoint Could Not Start",
				"Direct Controller Enrollment Was Rejected",
				"Direct Controller Environment Changed",
				"Managed Controller Certificates Are Unavailable",
				"Controller Certificate Challenge Is Invalid",
				"Controller Storage Approval Is Invalid",
				"The Default Server Folder Is Already Approved For A Different Account",
				"The Approved Server Folder Or Profile Is Unavailable",
				"A Direct Controller Workspace Is Unavailable":
				return errors.New(failed.Error)
			}
		}
		return errors.New("The Controller Does Not Provide Direct Setup")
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
	if info.MinimumProtocolVersion < 1 || info.MinimumProtocolVersion > info.ProtocolVersion || info.ProtocolVersion < 6 || info.MinimumProtocolVersion > 7 {
		return nil, errors.New("Installed Controller Has No Compatible Protocol. Preserve The Original Owner For Retirement")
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
	return rollbackControllerActivationLocked(root, runtimeDir, previous, next, expectedRetirement, nil, nil, "")
}

func rollbackControllerActivationLocked(root, runtimeDir string, previous, next *controllerSelection, expectedRetirement string, superseded *controllerActivation, expected []byte, home string) error {
	pending, raw, err := readControllerActivation(root)
	if err != nil {
		return err
	}
	if superseded != nil {
		if !bytes.Equal(raw, expected) {
			return errors.New("Controller Activation Changed Before Replacement")
		}
		pending = superseded
	}
	if pending == nil || !reflect.DeepEqual(pending.Next, next) || !reflect.DeepEqual(pending.Previous, previous) {
		return errors.New("Controller Activation Changed Before Rollback")
	}
	if err := requireControllerSelectionFloor(next, previous); err != nil {
		return err
	}
	identity, err := controllerFileIdentity(filepath.Join(runtimeDir, "service.lock"))
	if err != nil {
		return err
	}
	if pending.LockIdentity == "" || pending.LockIdentity != identity {
		return errors.New("Controller Activation Runtime Lock Changed Before Rollback")
	}
	if superseded != nil {
		if err := controllerRuntimeWithoutOwner(runtimeDir, true); err != nil {
			return err
		}
	}
	var idle bool
	if superseded == nil {
		idle, err = controllerActivationBrokerIdle(root, next)
	} else {
		idle, err = controllerUnenrolledBrokerIdle(root, home, next)
	}
	if err != nil {
		return err
	}
	if !idle {
		if superseded != nil {
			return errors.New("Stop The Existing Controller User Service Before Replacing This Build. On The SSH Host, Run systemctl --user stop " + controllerStartupName(root) + ".service")
		}
		return errors.New("Controller Broker Start May Still Complete. Preserve Its Activation")
	}
	if expectedRetirement != "ABSENT" && !strings.HasPrefix(expectedRetirement, "SETTLED:") && !strings.HasPrefix(expectedRetirement, "PARKED:") {
		return errors.New("Previous Controller Activation Was Not Terminal. Preserve Owner Recovery")
	}
	if expectedRetirement == "ABSENT" && previous != nil {
		return errors.New("Previous Controller Retirement Is Missing. Preserve Owner Recovery")
	}
	retired, stamp, err := readControllerRetirement(runtimeDir)
	if err != nil || stamp != expectedRetirement {
		return errors.New("Controller Activation May Have Admitted Effects. Preserve Owner Recovery")
	}
	if err := requireControllerRetirementFloor(previous, retired); err != nil {
		return err
	}
	current, err := readControllerSelection(root)
	if err != nil {
		return err
	}
	if superseded != nil && pending.State == "ROLLED_BACK" && current == nil {
		return nil
	}
	if current == nil || !reflect.DeepEqual(current, next) {
		return errors.New("Controller Selection Changed Before Rollback")
	}
	if superseded != nil && pending.State != "ROLLED_BACK" {
		if err := retainControllerActivation(root, raw); err != nil {
			return err
		}
		if err := writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion": 1, "state": "ROLLED_BACK", "previous": previous, "next": next, "lockIdentity": identity}); err != nil {
			return err
		}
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
	if superseded != nil {
		return nil
	}
	return writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion": 1, "state": "ROLLED_BACK", "previous": previous, "next": next})
}

func controllerRetirementStamp(runtimeDir string) (string, error) {
	_, stamp, err := readControllerRetirement(runtimeDir)
	return stamp, err
}

func controllerEmptyRuntime(runtimeDir string) error {
	return controllerRuntimeWithoutOwner(runtimeDir, false)
}

var errControllerRuntimeAuthority = errors.New("Controller Selection Is Missing But Runtime Authority Exists. Preserve Owner Recovery")
var errControllerRuntimeLaunchLog = errors.New("The Controller Runtime Retains A Startup Log. Verify Owner Recovery Before Launch")
var errControllerRuntimeUnsafeLog = errors.New("The Controller Runtime Startup Log Is Unsafe. Preserve Owner Recovery")

func controllerRuntimeWithoutOwner(runtimeDir string, allowLaunchLog bool) error {
	entries, err := os.ReadDir(runtimeDir)
	if err != nil {
		return err
	}
	hasOutput := false
	for _, entry := range entries {
		switch entry.Name() {
		case "service.lock":
		case "controller-launch.log":
			info, err := entry.Info()
			if err != nil || !info.Mode().IsRegular() || controllerSecretPath(controllerBrokerLog(runtimeDir)) != nil {
				return errControllerRuntimeUnsafeLog
			}
			hasOutput = info.Size() != 0
		default:
			return errControllerRuntimeAuthority
		}
	}
	if hasOutput && !allowLaunchLog {
		return errControllerRuntimeLaunchLog
	}
	return nil
}
