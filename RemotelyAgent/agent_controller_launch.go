//go:build linux || darwin || windows

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"reflect"
	"runtime"
	"strconv"
	"strings"
	"time"
)

var controllerActivationPattern = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

type controllerDiscovery struct {
    LaunchID string
	PID int64
	Port int
	StreamPort int
	Token string
	ServiceID string
	Epoch string
	Build string
	Protocol int
}

type controllerRemoteInfo struct {
	ServiceID string `json:"serviceId"`
	Epoch string `json:"epoch"`
	ProtocolVersion int `json:"protocolVersion"`
	MinimumProtocolVersion int `json:"minimumProtocolVersion"`
	Build string `json:"build"`
	Ready string `json:"ready"`
	Detail string `json:"detail"`
}

func cmdControllerLaunch(args []string) {
	flags := flag.NewFlagSet("controller-launch", flag.ContinueOnError)
	digest := flags.String("manifest-sha256", "", "Installed manifest SHA-256")
	javaPath := flags.String("java", "", "Explicit existing Java executable")
	javaDigest := flags.String("java-sha256", "", "Explicit existing Java SHA-256")
	javaBytes := flags.Int64("java-bytes", 0, "Explicit existing Java bytes")
	if err := flags.Parse(args); err != nil { fmt.Fprintln(os.Stderr, err); os.Exit(2) }
	result, err := launchInstalledController(*digest, *javaPath, *javaDigest, *javaBytes)
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err,&unavailable) { _ = json.NewEncoder(os.Stdout).Encode(map[string]string{"state":"UNAVAILABLE","capability":unavailable.Capability,"detail":unavailable.Detail}); return }
		fmt.Fprintln(os.Stderr,err); os.Exit(1)
	}
	if err := json.NewEncoder(os.Stdout).Encode(result); err != nil { fmt.Fprintln(os.Stderr, err); os.Exit(1) }
}

type controllerOwnerResume struct { Selection controllerSelection }

func (resume *controllerOwnerResume) Error() string { return "Previous Controller Must Resume Before Its Effects Can Retire" }

func launchInstalledController(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64) (map[string]string, error) {
    result, err := launchControllerRelease(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
    var resume *controllerOwnerResume
    if !errors.As(err, &resume) { return result, err }
    previous := resume.Selection
    ready, err := launchControllerRelease(previous.ManifestSHA256, previous.JavaPath, previous.JavaSHA256, previous.JavaBytes)
    if err != nil { return nil, fmt.Errorf("Previous Controller Could Not Resume For Retirement: %w", err) }
    if ready["serviceId"] != previous.ServiceID || ready["buildId"] != previous.BuildID || ready["epoch"] == "" { return nil, errors.New("Resumed Controller Identity Changed Before Retirement") }
    inspected, err := controllerLegacyAction("inspect", digest, "", 0, "")
    if err != nil { return nil, err }
    inspection, valid := inspected.(map[string]any)
    if !valid || inspection["state"] != "LEGACY" { return nil, errors.New("Resumed Controller Retirement Observation Is Unavailable") }
    observation, valid := inspection["observation"].(controllerLegacyInspection)
    if !valid || observation.Modern == nil || observation.Modern.ManifestSHA256 != previous.ManifestSHA256 || observation.Modern.ServiceID != previous.ServiceID || observation.Epoch != ready["epoch"] || observation.BuildID != previous.BuildID { return nil, errors.New("Resumed Controller Owner Changed Before Retirement") }
    hash, valid := inspection["observationSha256"].(string)
    if !valid { return nil, errors.New("Resumed Controller Retirement Identity Is Missing") }
    serverTime, valid := inspection["serverTimeMillis"].(int64)
    if !valid { return nil, errors.New("Resumed Controller Retirement Deadline Is Missing") }
    if _, err := controllerLegacyAction("retire", digest, hash, serverTime+120000, ""); err != nil { return nil, err }
    return launchControllerRelease(digest, selectedJava, selectedJavaDigest, selectedJavaBytes)
}

func launchControllerRelease(digest, selectedJava, selectedJavaDigest string, selectedJavaBytes int64) (map[string]string, error) {
	if !controllerDigest(digest) { return nil, errors.New("Installed Controller Identity Is Required") }
	root, err := controllerInstallRoot()
	if err != nil { return nil, err }
    account, err := controllerAccount()
    if err != nil { return nil,err }
    if root != filepath.Join(account.LocatorDirectory,"installation") { return nil,errors.New("Controller Installation Does Not Match The Account Locator") }
    accountUnlock, err := controllerAccountLock(account)
    if err != nil { return nil,err }
    accountHeld := true
    defer func() { if accountHeld { accountUnlock() } }()
	unlock, err := controllerFileLock(filepath.Join(root, "install.lock"))
	if err != nil { return nil, err }
	defer unlock()
    retirement, err := readControllerLegacyRetirement(root)
    if err != nil { return nil,err }
    if retirement != nil && retirement.State != "TERMINAL" { return nil,errors.New("Original Owner Retirement Requires Recovery Before Controller Launch") }
	release := filepath.Join(root, "releases", digest)
	manifest, raw, err := readControllerManifest(filepath.Join(release, "manifest.json"), digest)
	if err != nil { return nil, err }
	if err := verifyControllerRelease(release, manifest, raw); err != nil { return nil, err }
	layout, err := ensureControllerAccountLayout(root,account)
	if err != nil { return nil,err }
	runtimeDir := layout.RuntimePath
	if err := controllerPrivateDirectory(runtimeDir); err != nil { return nil, err }
	selected, err := readControllerSelection(root)
	if err != nil { return nil, err }
	java, javaDigest, javaBytes, err := controllerJavaChoice(release, manifest, selected, selectedJava, selectedJavaDigest, selectedJavaBytes)
	if err != nil { return nil, err }
	oldEpoch := ""
	if discovery, err := readControllerDiscovery(runtimeDir); err == nil {
		info, probeErr := inspectControllerOwner(discovery)
		if probeErr == nil {
        if !controllerAttachable(info.Ready) { return nil, fmt.Errorf("Original Controller Is %s: %s", info.Ready, info.Detail) }
		if selected == nil || selected.ManifestSHA256 != digest || info.Build != manifest.BuildID || info.ProtocolVersion < manifest.MinimumProtocolVersion || info.MinimumProtocolVersion > manifest.ProtocolVersion || selected.ServiceID != "" && selected.ServiceID != info.ServiceID {
			return nil, errors.New("Existing Controller Must Drain And Shut Down Before Selecting Another Release")
		}
		if selected.JavaPath != java || selected.JavaSHA256 != javaDigest || selected.JavaBytes != javaBytes {
			return nil,errors.New("Active Controller Must Drain And Shut Down Before Changing Java")
		}
		selected.ServiceID = info.ServiceID
		selected.Epoch = info.Epoch
		broker, err := confirmControllerBroker(root,selected,discovery)
		if err != nil { return nil,err }
		if err := writeControllerJSON(root, "selected.json", selected); err != nil { return nil, err }
		if err := writeControllerJSON(root,"activation.pending.json",map[string]any{"schemaVersion":1,"state":"READY","next":selected,"epoch":info.Epoch}); err != nil { return nil,err }
		return map[string]string{"state":"READY", "serviceId":info.ServiceID, "epoch":info.Epoch, "buildId":info.Build,"lifetime":"SSH_INDEPENDENT","broker":broker,"features":info.Ready}, nil
		}
		if selected == nil || discovery.Build != selected.BuildID || selected.ServiceID != "" && discovery.ServiceID != selected.ServiceID {
			return nil, errors.New("Existing Controller Discovery Requires Owner Recovery")
		}
		oldEpoch = discovery.Epoch
	} else if !errors.Is(err, os.ErrNotExist) { return nil, err }
	ownerUnlock, err := controllerFileLock(filepath.Join(runtimeDir, "service.lock"))
	if err != nil { return nil, err }
	ownerHeld := true
	defer func() { if ownerHeld { ownerUnlock() } }()
    selected, err = recoverControllerSelection(root, runtimeDir, selected, oldEpoch)
    if err != nil { return nil, err }
    if selected != nil && (selected.ManifestSHA256 != digest || selected.JavaPath != java || selected.JavaSHA256 != javaDigest || selected.JavaBytes != javaBytes) {
        unstarted := false
        if selected.ServiceID == "" && selected.Epoch == "" && oldEpoch == "" {
            stamp, err := controllerRetirementStamp(runtimeDir)
            if err != nil { return nil, err }
            if stamp == "ABSENT" {
                unstarted, err = controllerUnstartedBroker(root, selected)
                if err != nil { return nil, err }
            }
        }
        if !unstarted {
            if err := requireControllerRetirement(runtimeDir, selected, oldEpoch); err != nil {
                active, _, readErr := readControllerRetirement(runtimeDir)
                if readErr != nil { return nil, readErr }
                if active != nil && active.State == "ACTIVE" && active.ServiceID != "" && active.ServiceID == selected.ServiceID && active.Epoch != "" && active.Epoch == selected.Epoch && (oldEpoch == "" || active.Epoch == oldEpoch) && active.BuildID == selected.BuildID && active.ReleaseID == selected.ReleaseID && active.ManifestSHA256 == selected.ManifestSHA256 && active.OperationID == "" {
                    return nil, &controllerOwnerResume{Selection:*selected}
                }
                return nil, err
            }
        }
    }
	adoptedServiceID := ""
    if selected == nil {
        adoptedServiceID, err = controllerAdoptRuntime(root,runtimeDir)
        if err != nil { return nil,err }
    }
	retirementStamp, err := controllerRetirementStamp(runtimeDir)
	if err != nil { return nil,err }
	previous := ""
	serviceID := adoptedServiceID
	if selected != nil { previous = selected.ManifestSHA256; serviceID = selected.ServiceID }
	launchID, err := controllerUUID()
    if err != nil { return nil,err }
    next := controllerSelection{LaunchID:launchID,SchemaVersion:1, ManifestSHA256:digest, ReleaseID:manifest.ReleaseID, BuildID:manifest.BuildID, ServiceID:serviceID, Previous:previous, CommittedAt:controllerNow(), JavaPath:java, JavaSHA256:javaDigest, JavaBytes:javaBytes}
	next.Storage, err = controllerSelectionStorage(root,java,release,layout)
    if err != nil { return nil,err }
    next.JavaMode = "EXISTING"
	if strings.HasPrefix(java,filepath.Join(root,"runtimes")+string(os.PathSeparator)) { next.JavaMode = "PRIVATE" }
	if err := writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion":1,"state":"PREPARED","previous":selected,"next":next,"priorRetirementSha256":retirementStamp}); err != nil { return nil, err }
	if err := writeControllerJSON(root, "selected.json", next); err != nil { return nil, err }
	arguments := controllerArguments(release, layout, manifest, next.LaunchID)
	logPath := controllerBrokerLog(runtimeDir)
	if _, err := os.Lstat(logPath); os.IsNotExist(err) {
		if err := writeControllerFile(logPath,[]byte{},0600); err != nil { return nil,err }
	} else if err != nil { return nil,err }
	if err := controllerSecretPath(logPath); err != nil { return nil,err }
	ownerUnlock()
	ownerHeld = false
    accountUnlock()
    accountHeld = false
	if err := startControllerHostBroker(root,&next,java,arguments,release); err != nil {
		if rollbackErr := rollbackControllerActivation(root,runtimeDir,selected,&next,retirementStamp); rollbackErr != nil {
			_ = writeControllerJSON(root,"activation.pending.json",map[string]any{"schemaVersion":1,"state":"RECOVERY","previous":selected,"next":next,"error":"Controller Broker Launch Was Not Confirmed"})
			return nil,controllerBrokerFailure(err)
		}
		return nil,err
	}
	deadline := time.Now().Add(90*time.Second)
	for time.Now().Before(deadline) {
		discovery, err := readControllerDiscovery(runtimeDir)
		if err == nil {
			info, err := inspectControllerOwner(discovery)
			if err == nil && controllerAttachable(info.Ready) {
				if info.Epoch == oldEpoch || info.Build != manifest.BuildID || info.ProtocolVersion < manifest.MinimumProtocolVersion || info.MinimumProtocolVersion > manifest.ProtocolVersion || serviceID != "" && info.ServiceID != serviceID {
					return nil, errors.New("Launched Controller Identity Does Not Match The Selected Release")
				}
				next.ServiceID = info.ServiceID
					next.Epoch = info.Epoch
					broker, err := confirmControllerBroker(root,&next,discovery)
					if err != nil { return nil,err }
                if err := writeControllerJSON(root, "selected.json", next); err != nil { return nil, err }
                if err := writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion":1,"state":"READY","next":next,"epoch":info.Epoch}); err != nil { return nil, err }
				return map[string]string{"state":"READY", "serviceId":info.ServiceID, "epoch":info.Epoch, "buildId":info.Build,"lifetime":"SSH_INDEPENDENT","broker":broker,"features":info.Ready}, nil
			}
		}
		time.Sleep(100*time.Millisecond)
	}
	_ = writeControllerJSON(root, "activation.pending.json", map[string]any{"schemaVersion":1,"state":"RECOVERY","previous":selected,"next":next,"priorRetirementSha256":retirementStamp,"error":"Controller Readiness Is Unconfirmed"})
	return nil, errors.New("Controller Readiness Is Unconfirmed. Preserve The Selected Release And Recovery State")
}

func recoverControllerSelection(root, runtimeDir string, selected *controllerSelection, oldEpoch string) (*controllerSelection, error) {
    if selected == nil || selected.Epoch != "" || oldEpoch != "" { return selected, nil }
    receipt, stamp, err := readControllerRetirement(runtimeDir)
    if err != nil { return nil, err }
    if receipt == nil || receipt.State != "SETTLED" && receipt.State != "PARKED" || receipt.ManifestSHA256 == selected.ManifestSHA256 { return selected, nil }
    path := filepath.Join(root, "activation.pending.json")
    if err := controllerSecretPath(path); err != nil { return nil, err }
    raw, err := readControllerBytes(path, 65536)
    if err != nil { return nil, err }
    previous, err := controllerPreviousSelection(raw, selected, receipt, stamp)
    if err != nil { return nil, err }
    history := filepath.Join(root, "activation-history")
    if err := controllerPrivateDirectory(history); err != nil { return nil, err }
    retained := filepath.Join(history, controllerBytesDigest(raw)+".json")
    if prior, err := readControllerBytes(retained, 65536); err == nil {
        if !bytes.Equal(prior, raw) { return nil, errors.New("Interrupted Controller Evidence Changed") }
    } else if !errors.Is(err, os.ErrNotExist) { return nil, err
    } else if err := writeControllerFile(retained, raw, 0600); err != nil { return nil, err }
    if err := syncControllerDirectory(history); err != nil { return nil, err }
    return previous, nil
}

func controllerPreviousSelection(raw []byte, selected *controllerSelection, receipt *controllerRetirement, stamp string) (*controllerSelection, error) {
    var journal struct {
        SchemaVersion int `json:"schemaVersion"`
        State string `json:"state"`
        Previous *controllerSelection `json:"previous"`
        Next *controllerSelection `json:"next"`
        Prior string `json:"priorRetirementSha256,omitempty"`
        Error string `json:"error,omitempty"`
    }
    var fields map[string]json.RawMessage
    if err := json.Unmarshal(raw, &fields); err != nil { return nil, err }
    names := []string{"schemaVersion", "state", "previous", "next"}
    if _, exists := fields["priorRetirementSha256"]; exists { names = append(names, "priorRetirementSha256") }
    if _, exists := fields["error"]; exists { names = append(names, "error") }
    if err := decodeControllerRecord(raw, &journal, names); err != nil { return nil, err }
    if journal.SchemaVersion != 1 || journal.State != "PREPARED" && journal.State != "RECOVERY" || journal.Previous == nil || !reflect.DeepEqual(journal.Next, selected) || selected.Previous != journal.Previous.ManifestSHA256 || journal.Prior != "" && journal.Prior != stamp {
        return nil, errors.New("Interrupted Controller Selection Does Not Match Its Original Handoff")
    }
    if err := matchControllerRetirement(receipt, journal.Previous, journal.Previous.Epoch); err != nil { return nil, err }
    if journal.Previous.ServiceID != selected.ServiceID { return nil, errors.New("Interrupted Controller Service Identity Changed") }
    return journal.Previous, nil
}

func controllerJavaChoice(release string, manifest *controllerManifest, previous *controllerSelection, selected, digest string, size int64) (string, string, int64, error) {
	if selected == "" && previous != nil && (previous.ManifestSHA256 == filepath.Base(release) || previous.JavaMode == "EXISTING") && previous.JavaPath != "" {
		selected, digest, size = previous.JavaPath, previous.JavaSHA256, previous.JavaBytes
	}
	root := filepath.Dir(filepath.Dir(release))
	privatePath := filepath.Join(controllerRuntimePath(root,manifest),filepath.FromSlash(strings.TrimPrefix(manifest.Java.Executable,"runtime/")))
	if selected == "" || selected == privatePath {
		resident, err := verifyControllerRuntime(root,manifest)
		if err != nil { return "","",0,err }
		if !resident { return "","",0,errors.New("Controller Runtime Is Not Admitted") }
		selected = privatePath
		for _, file := range manifest.Payload.Files { if file.Path == manifest.Java.Executable { digest, size = file.SHA256, file.Bytes } }
		return selected,digest,size,nil
	}
	return verifyExistingControllerJava(selected,digest,size)
}

func verifyExistingControllerJava(selected,digest string,size int64) (string,string,int64,error) {
	if !filepath.IsAbs(selected) || !controllerDigest(digest) || size < 1 || size > 134217728 { return "", "", 0, errors.New("Explicit Controller Java Identity Is Invalid") }
	canonical, err := filepath.EvalSymlinks(selected)
	if err != nil { return "", "", 0, err }
	name := strings.ToLower(filepath.Base(canonical))
	if name != "java" && name != "java.exe" { return "", "", 0, errors.New("Select A Java Executable") }
	if err := controllerSecurePath(canonical, false); err != nil { return "", "", 0, err }
	if err := verifyControllerFile(canonical, digest, size); err != nil { return "", "", 0, err }
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	command := exec.CommandContext(ctx, canonical, "-version")
	var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	if err := command.Run(); err != nil { return "", "", 0, errors.New("Selected Controller Java Could Not Be Verified") }
	version := output.String()
	if !regexp.MustCompile(`(?m)^(openjdk|java)( version ")? ?21([. +"-]|$)`).MatchString(version) { return "", "", 0, errors.New("Controller Requires Verified Java 21") }
	if err := verifyControllerFile(canonical, digest, size); err != nil { return "", "", 0, err }
	return canonical, digest, size, nil
}

func cmdControllerJava(args []string) {
	flags := flag.NewFlagSet("controller-java",flag.ContinueOnError)
	path := flags.String("path","","Explicit Java executable")
	if err := flags.Parse(args); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(2) }
	if !filepath.IsAbs(*path) { fmt.Fprintln(os.Stderr,"Select An Absolute Java Executable"); os.Exit(2) }
	canonical, err := filepath.EvalSymlinks(*path)
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	if err := controllerSecurePath(canonical,false); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	raw, err := readControllerBytes(canonical,134217728)
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	digest := controllerBytesDigest(raw)
	verified, _, size, err := verifyExistingControllerJava(canonical,digest,int64(len(raw)))
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	if err := json.NewEncoder(os.Stdout).Encode(map[string]any{"state":"VERIFIED","java":verified,"javaSha256":digest,"javaBytes":size,"major":21}); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
}

func cmdControllerDiscover(args []string) {
	if len(args) != 0 { fmt.Fprintln(os.Stderr,"Controller Discovery Does Not Accept Paths"); os.Exit(2) }
	root, err := controllerInstallRoot()
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	runtimeDir, err := controllerRuntimeDirectory(root)
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	discovery, err := readControllerDiscovery(runtimeDir)
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	if _, err := inspectInstalledController(discovery); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	selected, err := readControllerSelection(root)
	if err != nil || selected == nil { fmt.Fprintln(os.Stderr,"Controller Selection Requires Recovery"); os.Exit(1) }
	broker, err := confirmControllerBroker(root,selected,discovery)
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err,&unavailable) { _ = json.NewEncoder(os.Stdout).Encode(map[string]string{"state":"UNAVAILABLE","capability":unavailable.Capability,"detail":unavailable.Detail}); return }
		fmt.Fprintln(os.Stderr,err); os.Exit(1)
	}
	response := map[string]any{"state":"READY","lifetime":"SSH_INDEPENDENT","broker":broker,"port":discovery.Port,"streamPort":discovery.StreamPort,"token":discovery.Token,"serviceId":discovery.ServiceID,"epoch":discovery.Epoch,"build":discovery.Build,"protocol":discovery.Protocol}
	if err := json.NewEncoder(os.Stdout).Encode(response); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
}

func controllerJavaLibraryPath(root, java string) string {
	if runtime.GOOS != "linux" || !strings.HasPrefix(java,filepath.Join(root,"runtimes")+string(os.PathSeparator)) { return "" }
	home := filepath.Dir(filepath.Dir(java))
	return filepath.Join(home,"lib")+":"+filepath.Join(home,"lib","server")
}

func controllerArguments(release string, layout *controllerAccountLayout, manifest *controllerManifest, launchID string) []string {
    identity := []string{}
    if launchID != "" { identity = append(identity,"-Drestudio.controller.launchId="+launchID) }
    if controllerDefaultJVM() {
        identity = append(identity, "-XX:MinHeapFreeRatio=20", "-XX:MaxHeapFreeRatio=40", "-XX:G1PeriodicGCInterval=60000")
    }
    return append(identity,[]string{"-Xms32m", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Drestudio.userDataDir="+layout.UserDataPath, "-Drestudio.controller.releaseId="+manifest.ReleaseID, "-Drestudio.controller.manifestSha256="+filepath.Base(release), "-Drestudio.controller.selectionFile="+filepath.Join(filepath.Dir(filepath.Dir(release)),"selected.json"), "-cp", controllerClasspath(release, manifest), manifest.MainClass, layout.RuntimePath}...)
}


func controllerDefaultJVM() bool {
    for _, entry := range os.Environ() {
        key, value, found := strings.Cut(entry, "=")
        if !found || strings.TrimSpace(value) == "" { continue }
        for _, name := range []string{"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"} {
            if key == name || runtime.GOOS == "windows" && strings.EqualFold(key, name) { return false }
        }
    }
    return true
}

func readControllerSelection(root string) (*controllerSelection, error) {
	path := filepath.Join(root, "selected.json")
	raw, err := readControllerBytes(path, 65536)
	if errors.Is(err, os.ErrNotExist) { return nil, nil }
	if err != nil { return nil, err }
	if err := controllerSecretPath(path); err != nil { return nil, err }
    var selected controllerSelection
    fields := []string{"schemaVersion","manifestSha256","releaseId","buildId","serviceId","epoch","previous","committedAt","javaPath","javaSha256","javaBytes","javaMode","launchId"}
    if runtime.GOOS == "windows" { fields = append(fields,"storage") }
    if err := decodeControllerRecord(raw,&selected,fields); err != nil { return nil,err }
    if !filepath.IsAbs(selected.JavaPath) || !controllerDigest(selected.JavaSHA256) || selected.JavaBytes < 1 || selected.JavaBytes > 134217728 || selected.JavaMode != "PRIVATE" && selected.JavaMode != "EXISTING" { return nil,errors.New("Selected Controller Java Identity Is Invalid") }
    if !controllerActivationPattern.MatchString(selected.LaunchID) { return nil,errors.New("Selected Controller Launch Identity Is Missing") }
    if runtime.GOOS == "windows" {
        if len(selected.Storage) != 5 { return nil,errors.New("Selected Controller Storage Roles Are Missing") }
        roles := map[string]bool{"install":false,"runtime":false,"java":false,"release":false,"userData":false}
        for _,storage := range selected.Storage { if seen,exists := roles[storage.Role]; !exists || seen { return nil,errors.New("Selected Controller Storage Roles Changed") }; roles[storage.Role] = true }
    }
    if selected.SchemaVersion != 1 || !controllerDigest(selected.ManifestSHA256) || !controllerToken(selected.ReleaseID) || !controllerToken(selected.BuildID) {
		return nil, errors.New("Installed Controller Selection Is Invalid")
	}
	return &selected, nil
}

func readControllerRetirement(runtimeDir string) (*controllerRetirement, string, error) {
	path := filepath.Join(runtimeDir, "retirement.json")
	if _, err := os.Lstat(path); os.IsNotExist(err) { return nil, "ABSENT", nil } else if err != nil { return nil, "", err }
	if err := controllerSecretPath(path); err != nil { return nil, "", err }
	raw, err := readControllerBytes(path, 8192)
	if err != nil { return nil, "", err }
	var receipt controllerRetirement
	reader := json.NewDecoder(bytes.NewReader(raw))
	token, err := reader.Token()
	if err != nil || token != json.Delim('{') { return nil, "", errors.New("Controller Retirement Record Is Not An Object") }
	values := make(map[string]json.RawMessage)
	for reader.More() {
		token, err := reader.Token()
		if err != nil { return nil, "", err }
		name, valid := token.(string)
		if !valid { return nil, "", errors.New("Controller Retirement Field Is Invalid") }
		if _, exists := values[name]; exists { return nil, "", errors.New("Controller Retirement Record Contains Duplicate Fields") }
		var value json.RawMessage
		if err := reader.Decode(&value); err != nil { return nil, "", err }
		values[name] = value
	}
	if token, err := reader.Token(); err != nil || token != json.Delim('}') { return nil, "", errors.New("Controller Retirement Record Is Incomplete") }
	if err := reader.Decode(new(any)); err != io.EOF { return nil, "", errors.New("Controller Retirement Record Has Trailing Data") }
	fields := []string{"schemaVersion","activationId","serviceId","epoch","buildId","releaseId","manifestSha256","operationId","state","pendingEffects","recoveryRequired","recordSha256"}
	if len(values) != len(fields) { return nil, "", errors.New("Controller Retirement Record Requires Owner Recovery") }
	for _, field := range fields { if value, exists := values[field]; !exists || string(value) == "null" { return nil, "", errors.New("Controller Retirement Field Is Missing") } }
	canonical, err := json.Marshal(values)
	if err != nil { return nil, "", err }
	decoder := json.NewDecoder(bytes.NewReader(canonical))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&receipt); err != nil { return nil, "", err }
	if !controllerRetirementChecksum(&receipt) {
		return nil, "", errors.New("Controller Retirement Record Is Partial Or Unconfirmed")
	}
	if receipt.State == "PARKED" {
        if err := verifyControllerParkedRecovery(runtimeDir, &receipt); err != nil { return nil, "", err }
    } else if receipt.State != "ACTIVE" && receipt.State != "SETTLED" || receipt.PendingEffects != 0 || receipt.State == "ACTIVE" && !receipt.RecoveryRequired || receipt.State == "SETTLED" && receipt.RecoveryRequired {
		return nil, "", errors.New("Controller Retirement State Requires Owner Recovery")
	}
	return &receipt, receipt.State+":"+receipt.ActivationID+":"+controllerBytesDigest(raw), nil
}

func controllerRetirementOperation(receipt *controllerRetirement) (string, string, error) {
    if receipt.State != "PARKED" { return receipt.OperationID, "", nil }
    parts := strings.Split(receipt.OperationID, ":recovery:")
    if len(parts) != 2 || !controllerActivationPattern.MatchString(parts[0]) || !controllerDigest(parts[1]) || receipt.PendingEffects < 1 || receipt.PendingEffects > 4096 || !receipt.RecoveryRequired {
        return "", "", errors.New("Parked Controller Recovery Identity Is Invalid")
    }
    return parts[0], parts[1], nil
}

func verifyControllerParkedRecovery(runtimeDir string, receipt *controllerRetirement) error {
    _, digest, err := controllerRetirementOperation(receipt)
    if err != nil { return err }
    if receipt.State != "PARKED" { return errors.New("Parked Controller Recovery Is Required") }
    path := filepath.Join(runtimeDir, "controller-state", "registry.json")
    if err := controllerSecretPath(path); err != nil { return err }
    raw, err := readControllerBytes(path, 8*1024*1024)
    if err != nil { return err }
    if controllerBytesDigest(raw) != digest { return errors.New("Parked Controller Recovery Changed Before Handoff") }
    return controllerModernRegistry(runtimeDir, receipt.ServiceID)
}

func controllerRetirementChecksum(receipt *controllerRetirement) bool {
    if receipt == nil || receipt.SchemaVersion != 2 || !controllerActivationPattern.MatchString(receipt.ActivationID) || !controllerDigest(receipt.RecordSHA256) { return false }
    identity := []string{strconv.Itoa(receipt.SchemaVersion),receipt.ActivationID,receipt.ServiceID,receipt.Epoch,receipt.BuildID,receipt.ReleaseID,receipt.ManifestSHA256,receipt.OperationID,receipt.State,strconv.Itoa(receipt.PendingEffects),strconv.FormatBool(receipt.RecoveryRequired)}
    return controllerBytesDigest([]byte(strings.Join(identity,"\n")+"\n")) == receipt.RecordSHA256
}

func requireControllerRetirement(runtimeDir string, selected *controllerSelection, expectedEpoch string) error {
	receipt, _, err := readControllerRetirement(runtimeDir)
	if err != nil { return err }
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
	if err != nil { return err }
	stage, err := controllerCreateTemporary(root, ".commit-")
	if err != nil { return err }
	path := stage.Name()
	defer os.Remove(path)
	_, writeErr := stage.Write(append(raw, '\n'))
	syncErr := stage.Sync()
	closeErr := stage.Close()
	if writeErr != nil { return writeErr }
	if syncErr != nil { return syncErr }
	if closeErr != nil { return closeErr }
	if err := controllerProtectNewPath(path, false); err != nil { return err }
	return replaceControllerFile(path, filepath.Join(root, name))
}

func readControllerDiscovery(runtimeDir string) (*controllerDiscovery, error) {
	path := filepath.Join(runtimeDir, "controller.properties")
	if err := controllerSecretPath(path); err != nil { return nil, err }
	raw, err := readControllerBytes(path, 16384)
	if err != nil { return nil, err }
	values := make(map[string]string)
	for _, line := range strings.Split(strings.ReplaceAll(string(raw), "\r\n", "\n"), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, "!") { continue }
		parts := strings.SplitN(line, "=", 2)
		if len(parts) != 2 || values[parts[0]] != "" { return nil, errors.New("Controller Discovery Is Invalid") }
		values[parts[0]] = parts[1]
	}
	port, err := strconv.Atoi(values["port"])
	if err != nil { return nil, err }
	stream, err := strconv.Atoi(values["streamPort"])
	if err != nil { return nil, err }
	pid, err := strconv.ParseInt(values["pid"],10,64)
	if err != nil || pid < 1 { return nil,errors.New("Controller Process Identity Is Invalid") }
	protocol, err := strconv.Atoi(values["protocolVersion"])
	if err != nil { return nil, err }
	if port < 1 || port > 65535 || stream < 1 || stream > 65535 || values["token"] == "" || values["serviceId"] == "" || values["epoch"] == "" || values["buildId"] == "" || protocol < 1 {
		return nil, errors.New("Controller Discovery Is Incomplete")
	}
	return &controllerDiscovery{LaunchID:values["launchId"],PID:pid,Port:port, StreamPort:stream, Token:values["token"], ServiceID:values["serviceId"], Epoch:values["epoch"], Build:values["buildId"], Protocol:protocol}, nil
}

func controllerGET(discovery *controllerDiscovery, path string, result any) error {
	if !strings.HasPrefix(path, "/controller/") || strings.ContainsAny(path, "\r\n\\") { return errors.New("Controller Request Path Is Invalid") }
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://127.0.0.1:"+strconv.Itoa(discovery.Port)+path, nil)
	if err != nil { return err }
	request.Header.Set("Authorization", "Bearer "+discovery.Token)
	transport := &http.Transport{Proxy:nil, DisableKeepAlives:true}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport:transport, Timeout:10*time.Second, CheckRedirect:func(*http.Request, []*http.Request) error { return errors.New("Controller Redirect Was Refused") }}
	response, err := client.Do(request)
	if err != nil { return err }
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK { return errors.New("Controller Owner Request Was Refused") }
	if response.Header.Get("X-ReStudio-Controller-Epoch") != discovery.Epoch || response.Header.Get("X-ReStudio-Controller-Id") != discovery.ServiceID || discovery.LaunchID != "" && response.Header.Get("X-ReStudio-Controller-Launch") != discovery.LaunchID { return errors.New("Controller Owner Identity Changed During Request") }
	raw, err := io.ReadAll(io.LimitReader(response.Body, 4194305))
	if err != nil { return err }
	if len(raw) > 4194304 { return errors.New("Controller Response Is Too Large") }
	decoder := json.NewDecoder(bytes.NewReader(raw))
	if err := decoder.Decode(result); err != nil { return err }
	if err := decoder.Decode(new(any)); err != io.EOF { return errors.New("Controller Response Has Trailing Data") }
	return nil
}

func controllerAttachable(ready string) bool {
	return ready == "READY" || ready == "STARTING" || ready == "RECOVERY"
}

func inspectInstalledController(discovery *controllerDiscovery) (*controllerRemoteInfo, error) {
	info, err := inspectControllerOwner(discovery)
	if err != nil { return nil, err }
	if !controllerAttachable(info.Ready) {
		if info.Detail == "" { return nil, errors.New("Controller Is Not Ready: " + info.Ready) }
		return nil, errors.New("Controller Is Not Ready: " + info.Detail)
	}
	return info, nil
}

func inspectControllerOwner(discovery *controllerDiscovery) (*controllerRemoteInfo, error) {
	var info controllerRemoteInfo
	if err := controllerGET(discovery, "/controller/info", &info); err != nil { return nil, err }
	if info.ServiceID != discovery.ServiceID || info.Epoch != discovery.Epoch || info.Build != discovery.Build || info.ProtocolVersion != discovery.Protocol {
		return nil, errors.New("Controller Identity Changed")
	}
	return &info, nil
}

func rollbackControllerActivation(root,runtimeDir string,previous,next *controllerSelection,expectedRetirement string) error {
	unlock, err := controllerFileLock(filepath.Join(runtimeDir,"service.lock"))
	if err != nil { return err }
	defer unlock()
	if expectedRetirement != "ABSENT" && !strings.HasPrefix(expectedRetirement,"SETTLED:") && !strings.HasPrefix(expectedRetirement,"PARKED:") { return errors.New("Previous Controller Activation Was Not Terminal. Preserve Owner Recovery") }
	if expectedRetirement == "ABSENT" && previous != nil { return errors.New("Previous Controller Retirement Is Missing. Preserve Owner Recovery") }
	stamp, err := controllerRetirementStamp(runtimeDir)
	if err != nil || stamp != expectedRetirement { return errors.New("Controller Activation May Have Admitted Effects. Preserve Owner Recovery") }
	current, err := readControllerSelection(root)
	if err != nil { return err }
	if current == nil || current.ManifestSHA256 != next.ManifestSHA256 || current.CommittedAt != next.CommittedAt || current.ServiceID != next.ServiceID { return errors.New("Controller Selection Changed Before Rollback") }
	if previous == nil {
		if err := os.Remove(filepath.Join(root,"selected.json")); err != nil { return err }
		if err := syncControllerDirectory(root); err != nil { return err }
	} else if err := writeControllerJSON(root,"selected.json",previous); err != nil { return err }
	return writeControllerJSON(root,"activation.pending.json",map[string]any{"schemaVersion":1,"state":"ROLLED_BACK","previous":previous,"next":next})
}

func controllerRetirementStamp(runtimeDir string) (string,error) {
	_, stamp, err := readControllerRetirement(runtimeDir)
	return stamp, err
}

func controllerEmptyRuntime(runtimeDir string) error {
	entries, err := os.ReadDir(runtimeDir)
	if err != nil { return err }
	for _, entry := range entries {
		if entry.Name() == "service.lock" { continue }
		if entry.Name() == "controller-launch.log" {
			info, err := entry.Info()
			if err != nil { return err }
			if info.Mode().IsRegular() && info.Size() == 0 { continue }
		}
		return errors.New("Controller Selection Is Missing But Runtime Authority Exists. Preserve Owner Recovery")
	}
	return nil
}
