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
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type controllerLegacyDiscovery struct {
	PID        int64
	Port       int
	StreamPort int
	Epoch      string
	Token      string
	SHA256     string
	ServiceID  string
	BuildID    string
	Protocol   int
	LaunchID   string
}
type controllerLegacyFeatures struct {
	OK              bool   `json:"ok"`
	Error           string `json:"error"`
	Protocol        int    `json:"protocolVersion"`
	MinimumProtocol int    `json:"minimumProtocolVersion"`
	BuildID         string `json:"controllerBuildId"`
	UpgradeDrain    bool   `json:"upgradeDrain"`
	ActiveProcesses int    `json:"activeProcesses"`
}
type controllerLegacyInspection struct {
	SchemaVersion   int                       `json:"schemaVersion"`
	Kind            string                    `json:"kind"`
	ManifestSHA256  string                    `json:"manifestSha256"`
	Layout          controllerAccountLayout   `json:"layout"`
	Process         controllerProcessIdentity `json:"process"`
	DiscoverySHA256 string                    `json:"discoverySha256"`
	Epoch           string                    `json:"epoch"`
	BuildID         string                    `json:"buildId"`
	Protocol        int                       `json:"protocol"`
	MinimumProtocol int                       `json:"minimumProtocol"`
	OperationID     string                    `json:"operationId"`
	LockIdentity    string                    `json:"lockIdentity"`
	Modern          *controllerRetirement     `json:"modern,omitempty"`
}
type controllerLegacyDrain struct {
	OK       bool   `json:"ok"`
	Error    string `json:"error"`
	Epoch    string `json:"epoch"`
	Complete bool   `json:"complete"`
}
type controllerLegacyRetirement struct {
	SchemaVersion               int                        `json:"schemaVersion"`
	State                       string                     `json:"state"`
	Original                    controllerLegacyInspection `json:"original"`
	Drain                       controllerLegacyDrain      `json:"drain"`
	ProcessTerminal             bool                       `json:"processTerminal"`
	OriginalRuntimeLockAcquired bool                       `json:"originalRuntimeLockAcquired"`
	Settlement                  *controllerRetirement      `json:"settlement,omitempty"`
}

func cmdControllerLegacy(args []string) {
	flags := flag.NewFlagSet("controller-legacy", flag.ContinueOnError)
	mode := flags.String("mode", "inspect", "Explicit legacy action")
	digest := flags.String("manifest-sha256", "", "Authenticated selected release identity")
	staged := flags.String("staged-manifest", "", "Private account anchor manifest path")
	observation := flags.String("observation-sha256", "", "Exact approved original owner observation")
	expires := flags.Int64("expires-at", 0, "Explicit approval expiration")
	if err := flags.Parse(args); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	result, err := controllerLegacyAction(*mode, *digest, *observation, *expires, *staged)
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err, &unavailable) {
			_ = json.NewEncoder(os.Stdout).Encode(map[string]string{"state": "UNAVAILABLE", "capability": unavailable.Capability, "detail": unavailable.Detail})
			return
		}
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if err := json.NewEncoder(os.Stdout).Encode(result); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func controllerLegacyAction(mode, digest, expected string, expires int64, staged string) (any, error) {
	if !controllerDigest(digest) || mode != "inspect" && mode != "retire" && mode != "retire-stopped" {
		return nil, errors.New("Controller Legacy Action Identity Is Invalid")
	}
	account, err := controllerAccount()
	if err != nil {
		return nil, err
	}
	root, evidence, manifestPath, err := controllerLegacyAdmission(account, staged, digest)
	if err != nil {
		return nil, err
	}
	gate, err := controllerAccountLock(account)
	if err != nil {
		return nil, err
	}
	defer gate()
	if err := controllerLegacyRevalidate(account); err != nil {
		return nil, err
	}
	install, err := controllerFileLock(filepath.Join(evidence, "install.lock"))
	if err != nil {
		return nil, err
	}
	defer install()
	if _, _, err := readControllerManifest(manifestPath, digest); err != nil {
		return nil, err
	}
	if mode == "retire-stopped" {
		if staged == "" || !controllerDigest(expected) || expires <= time.Now().UnixMilli() || expires > time.Now().Add(5*time.Minute).UnixMilli() {
			return nil, errors.New("Stopped Controller Recovery Identity Or Deadline Changed")
		}
		return controllerRetireStoppedDiscovery(account, root, digest, expected, expires)
	}
	prior, err := readControllerLegacyRetirement(root)
	if err != nil {
		return nil, err
	}
	resuming := false
	if prior != nil && prior.State == "PREPARED" {
		abandoned, err := abandonControllerPreparedRetirement(root, prior)
		if err != nil {
			return nil, err
		}
		if abandoned {
			prior = nil
		} else {
			resuming = true
		}
	}
	if resuming && mode == "inspect" {
		raw, err := readControllerBytes(filepath.Join(controllerLegacyEvidence(root), "legacy-inspection.json"), 65536)
		if err != nil {
			return nil, err
		}
		var record controllerLegacyInspection
		if err := json.Unmarshal(raw, &record); err != nil {
			return nil, err
		}
		if record.OperationID != prior.Original.OperationID {
			return nil, errors.New("Prepared Original Retirement Changed")
		}
		return map[string]any{"state": "LEGACY", "operationId": record.OperationID, "observationSha256": controllerBytesDigest(raw), "observation": record, "serverTimeMillis": time.Now().UnixMilli()}, nil
	}
	if prior != nil && prior.State != "TERMINAL" && !resuming {
		if mode != "inspect" {
			return nil, errors.New("Original Owner Retirement Evidence Requires Recovery Before Another Operation")
		}
		return map[string]any{"state": "RECOVERY", "operationId": prior.Original.OperationID, "observation": prior.Original}, nil
	}
	if mode == "inspect" {
		layout, processes, err := controllerOriginalLayout(root, account)
		if err != nil {
			return nil, err
		}
		var process *controllerProcessIdentity
		for _, candidate := range processes {
			if candidate.RuntimePath != layout.RuntimePath {
				return nil, errors.New("Another Controller Runtime Requires Recovery")
			}
			if process != nil {
				return nil, errors.New("Multiple Controller Processes Require Recovery")
			}
			copy := candidate
			process = &copy
		}
        if process == nil {
            if prior != nil {
                if prior.Original.Layout != *layout { return nil, errors.New("Original Retirement Layout Changed") }
                if err := controllerOriginalReceipt(account, layout); err != nil { return nil, err }
                return map[string]string{"state": "TERMINAL", "operationId": prior.Original.OperationID}, nil
            }
            return map[string]string{"state": "NONE"}, nil
        }
		discovery, err := readControllerLegacyDiscovery(layout.RuntimePath)
		if err != nil {
			return nil, err
		}
		watch, err := observeControllerProcess(discovery.PID)
		if err != nil {
			return nil, err
		}
		defer watch.close()
		if !sameControllerProcess(*process, watch.identity()) {
			return nil, errors.New("Legacy Controller Process Changed During Inspection")
		}
        if err := controllerOriginalPorts(discovery); err != nil { return nil, err }
		var features controllerLegacyFeatures
		if err := controllerLegacyRequest(context.Background(), discovery, http.MethodGet, "/features", nil, &features); err != nil {
			return nil, err
		}
		modern, err := verifyControllerOriginalOwner(root, account, layout, discovery, features)
		if err != nil {
			return nil, err
		}
		if err := watch.current(); err != nil {
			return nil, err
		}
		operation, err := controllerUUID()
		if err != nil {
			return nil, err
		}
		kind := "SOURCE_PROTOCOL6"
		if modern != nil {
			kind = "SOURCE_PROTOCOL7"
		}
		lockIdentity, err := controllerFileIdentity(filepath.Join(layout.RuntimePath, "service.lock"))
		if err != nil {
			return nil, err
		}
		record := controllerLegacyInspection{LockIdentity: lockIdentity, SchemaVersion: 1, Kind: kind, ManifestSHA256: digest, Layout: *layout, Process: *process, DiscoverySHA256: discovery.SHA256, Epoch: discovery.Epoch, BuildID: features.BuildID, Protocol: features.Protocol, MinimumProtocol: features.MinimumProtocol, OperationID: operation, Modern: modern}
		if err := writeControllerLegacyJSON(root, "legacy-inspection.json", record); err != nil {
			return nil, err
		}
		raw, err := readControllerBytes(filepath.Join(controllerLegacyEvidence(root), "legacy-inspection.json"), 65536)
		if err != nil {
			return nil, err
		}
		return map[string]any{"state": "LEGACY", "operationId": record.OperationID, "observationSha256": controllerBytesDigest(raw), "observation": record, "serverTimeMillis": time.Now().UnixMilli()}, nil
	}
	if !controllerDigest(expected) || expires <= time.Now().UnixMilli() || expires > time.Now().Add(5*time.Minute).UnixMilli() {
		return nil, errors.New("Explicit Legacy Retirement Approval Expired Or Changed")
	}
	path := filepath.Join(controllerLegacyEvidence(root), "legacy-inspection.json")
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil || controllerBytesDigest(raw) != expected {
		return nil, errors.New("Approved Original Legacy Observation Changed")
	}
	var approved controllerLegacyInspection
	fields := []string{"schemaVersion", "kind", "manifestSha256", "layout", "process", "discoverySha256", "epoch", "buildId", "protocol", "minimumProtocol", "operationId", "lockIdentity"}
	var header struct {
		Kind string `json:"kind"`
	}
	if err := json.Unmarshal(raw, &header); err != nil {
		return nil, err
	}
	if header.Kind == "SOURCE_PROTOCOL7" {
		fields = append(fields, "modern")
	}
	if err := decodeControllerRecord(raw, &approved, fields); err != nil {
		return nil, err
	}
	if err := validateControllerOriginalObservation(&approved); err != nil {
		return nil, err
	}
	if (!resuming && approved.ManifestSHA256 != digest) || approved.Layout.AccountID != account.ID || approved.Layout.InstallPath != root || approved.Process.RuntimePath != approved.Layout.RuntimePath {
		return nil, errors.New("Approval Does Not Match The Original Owner")
	}
	if resuming && (prior.Original.OperationID != approved.OperationID || prior.Original.ManifestSHA256 != approved.ManifestSHA256) {
		return nil, errors.New("Prepared Original Retirement Changed")
	}
	if prior != nil && prior.State == "TERMINAL" && prior.Original.OperationID == approved.OperationID {
		return map[string]string{"state": "TERMINAL", "operationId": approved.OperationID, "observationSha256": expected}, nil
	}
    if err := retireControllerLegacy(root, account, &approved, expires); err != nil {
        return nil, err
    }
    if err := controllerOriginalReceipt(account, &approved.Layout); err != nil { return nil, err }
	return map[string]string{"state": "TERMINAL", "operationId": approved.OperationID, "observationSha256": expected}, nil
}

func controllerLegacyRuntime(runtimeDir string) error {
	for _, name := range []string{"controller-state", "retirement.json"} {
		if _, err := os.Lstat(filepath.Join(runtimeDir, name)); err == nil {
			return errors.New("Modern Controller Authority Requires Its Original Retirement Receipt")
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	return controllerSecurePath(runtimeDir, true)
}

func readControllerLegacyDiscovery(runtimeDir string) (*controllerLegacyDiscovery, error) {
	path := filepath.Join(runtimeDir, "controller.properties")
	if err := controllerOriginalDiscovery(path); err != nil {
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
		key, value, valid := strings.Cut(line, "=")
		if !valid || value == "" || strings.ContainsAny(key+value, "\\\x00\r\n") {
			return nil, errors.New("Original Legacy Discovery Has An Unsupported Shape")
		}
		if _, exists := values[key]; exists {
			return nil, errors.New("Original Legacy Discovery Has Duplicate Fields")
		}
		values[key] = value
	}
	if len(values) != 5 && len(values) != 8 && len(values) != 9 {
		return nil, errors.New("Only Source-Qualified Protocol6 Or Protocol7 Discovery Is Supported")
	}
	if len(values) >= 8 {
		for _, name := range []string{"serviceId", "protocolVersion", "buildId"} {
			if values[name] == "" {
				return nil, errors.New("Original Modern Discovery Is Incomplete")
			}
		}
		if values["protocolVersion"] != "7" || !controllerToken(values["serviceId"]) || !controllerToken(values["buildId"]) {
			return nil, errors.New("Original Modern Discovery Version Or Identity Is Unsupported")
		}
	}
	if len(values) == 9 && !controllerActivationPattern.MatchString(values["launchId"]) {
		return nil, errors.New("Original Modern Launch Identity Is Invalid")
	}
	for _, name := range []string{"pid", "port", "streamPort", "token", "epoch"} {
		if values[name] == "" {
			return nil, errors.New("Original Legacy Discovery Is Incomplete")
		}
	}
	pid, err := strconv.ParseInt(values["pid"], 10, 64)
	if err != nil || pid <= 0 {
		return nil, errors.New("Original Legacy Process ID Is Invalid")
	}
	port, err := strconv.Atoi(values["port"])
	if err != nil || port < 1 || port > 65535 {
		return nil, errors.New("Original Legacy HTTP Port Is Invalid")
	}
	stream, err := strconv.Atoi(values["streamPort"])
	if err != nil || stream < 1 || stream > 65535 || stream == port {
		return nil, errors.New("Original Legacy Stream Port Is Invalid")
	}
	if !controllerToken(values["token"]) || !controllerActivationPattern.MatchString(values["epoch"]) {
		return nil, errors.New("Original Legacy Authentication Identity Is Invalid")
	}
	protocol := 6
	if len(values) >= 8 {
		protocol = 7
	}
	return &controllerLegacyDiscovery{PID: pid, Port: port, StreamPort: stream, Epoch: values["epoch"], Token: values["token"], SHA256: controllerBytesDigest(raw), LaunchID: values["launchId"], ServiceID: values["serviceId"], BuildID: values["buildId"], Protocol: protocol}, nil
}

func verifyControllerLegacyFeatures(features controllerLegacyFeatures) error {
	if !features.OK || features.Error != "" || features.Protocol != 6 || features.MinimumProtocol != 6 || !features.UpgradeDrain || !controllerToken(features.BuildID) || features.ActiveProcesses < 0 {
		return errors.New("Original Controller Is Not The Source-Qualified Protocol6 Drain Owner")
	}
	return nil
}

func readControllerLegacyRetirement(root string) (*controllerLegacyRetirement, error) {
	path := filepath.Join(controllerLegacyEvidence(root), "legacy-retirement.json")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return nil, nil
	} else if err != nil {
		return nil, err
	}
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil {
		return nil, err
	}
	var header struct {
		State    string `json:"state"`
		Original struct {
			Kind string `json:"kind"`
		} `json:"original"`
	}
	if err := json.Unmarshal(raw, &header); err != nil {
		return nil, err
	}
	fields := []string{"schemaVersion", "state", "original"}
	if header.State != "PREPARED" {
		fields = append(fields, "drain")
	}
	if header.State == "TERMINAL" {
		fields = append(fields, "processTerminal", "originalRuntimeLockAcquired")
		if header.Original.Kind == "SOURCE_PROTOCOL7" {
			fields = append(fields, "settlement")
		}
	}
	if header.State != "PREPARED" && header.State != "DRAINED" && header.State != "SHUTDOWN_REQUESTED" && header.State != "TERMINAL" {
		return nil, errors.New("Original Legacy Retirement State Requires Recovery")
	}
	var record controllerLegacyRetirement
	if err := decodeControllerRecord(raw, &record, fields); err != nil {
		return nil, err
	}
	if record.SchemaVersion != 1 {
		return nil, errors.New("Original Retirement Schema Is Unsupported")
	}
	if err := validateControllerOriginalObservation(&record.Original); err != nil {
		return nil, err
	}
	if record.State == "TERMINAL" && record.Original.Modern != nil {
		if err := verifyControllerModernSettlement(&record.Original, record.Settlement); err != nil {
			return nil, err
		}
	}
	if record.State != "PREPARED" && (!record.Drain.OK || !record.Drain.Complete || record.Drain.Error != "" || record.Drain.Epoch != record.Original.Epoch) {
		return nil, errors.New("Original Legacy Drain Receipt Is Not Terminal")
	}
	if record.State == "TERMINAL" && (!record.ProcessTerminal || !record.OriginalRuntimeLockAcquired) {
		return nil, errors.New("Original Legacy Process Retirement Is Unconfirmed")
	}
	return &record, nil
}

func abandonControllerPreparedRetirement(root string, prior *controllerLegacyRetirement) (bool, error) {
	unlock, err := controllerFileLock(filepath.Join(prior.Original.Layout.RuntimePath, "service.lock"))
	if err != nil {
		return false, nil
	}
	defer unlock()
	path := filepath.Join(controllerLegacyEvidence(root), "legacy-retirement.json")
	raw, err := readControllerBytes(path, 65536)
	if err != nil {
		return false, err
	}
	if err := writeControllerLegacyJSON(root, "legacy-retirement-abandoned-"+prior.Original.OperationID+".json", json.RawMessage(raw)); err != nil {
		return false, err
	}
	if err := os.Remove(path); err != nil {
		return false, err
	}
	return true, syncControllerDirectory(filepath.Dir(path))
}

func controllerLegacyRequest(ctx context.Context, discovery *controllerLegacyDiscovery, method, path string, body, result any) error {
	if path != "/features" && path != "/drain" && path != "/shutdown" {
		return errors.New("Legacy Controller Route Is Invalid")
	}
	raw := []byte("{}")
	var err error
	if body != nil {
		raw, err = json.Marshal(body)
		if err != nil {
			return err
		}
	}
	request, err := http.NewRequestWithContext(ctx, method, "http://127.0.0.1:"+strconv.Itoa(discovery.Port)+path, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	request.Header.Set("Authorization", "Bearer "+discovery.Token)
	request.Header.Set("Content-Type", "application/json")
	transport := &http.Transport{Proxy: nil, DisableKeepAlives: true}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, Timeout: 180 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Do(request)
	if err != nil {
		return errors.New("Original Legacy Request Outcome Requires Recovery")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		var refusal struct {
			Error string `json:"error"`
		}
		detail, _ := io.ReadAll(io.LimitReader(response.Body, 4096))
		if json.Unmarshal(detail, &refusal) == nil && refusal.Error != "" && len(refusal.Error) <= 512 && !strings.ContainsAny(refusal.Error, "\r\n") {
			return errors.New("Original Legacy Owner Refused The Request: " + refusal.Error)
		}
		return errors.New("Original Legacy Owner Refused The Request")
	}
	payload, err := io.ReadAll(io.LimitReader(response.Body, 4194305))
	if err != nil || len(payload) > 4194304 {
		return errors.New("Original Legacy Response Is Incomplete Or Too Large")
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	if err := decoder.Decode(result); err != nil {
		return err
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return errors.New("Original Legacy Response Has Trailing Data")
	}
	return nil
}

func retireControllerLegacy(root string, account *controllerAccountIdentity, approved *controllerLegacyInspection, expires int64) error {
	discovery, err := readControllerLegacyDiscovery(approved.Layout.RuntimePath)
	if err != nil {
		return err
	}
	if discovery.SHA256 != approved.DiscoverySHA256 || discovery.Epoch != approved.Epoch || discovery.PID != approved.Process.PID {
		return errors.New("Approved Original Legacy Discovery Changed")
	}
	originalLock, err := retainControllerRuntimeLock(filepath.Join(approved.Layout.RuntimePath, "service.lock"), approved.LockIdentity)
	if err != nil {
		return err
	}
	defer originalLock.close()
	watch, err := observeControllerProcess(discovery.PID)
	if err != nil {
		return err
	}
	defer watch.close()
	if !sameControllerProcess(approved.Process, watch.identity()) {
		return errors.New("Approved Original Legacy Process Changed")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 190*time.Second)
	defer cancel()
    if err := controllerOriginalPorts(discovery); err != nil { return err }
	var features controllerLegacyFeatures
	if err := controllerLegacyRequest(ctx, discovery, http.MethodGet, "/features", nil, &features); err != nil {
		return err
	}
	modern, err := verifyControllerOriginalOwner(root, account, &approved.Layout, discovery, features)
	if err != nil {
		return err
	}
	if !sameControllerModernActivation(approved.Modern, modern) {
		return errors.New("Approved Original Activation Changed")
	}
	if features.BuildID != approved.BuildID || time.Now().UnixMilli() >= expires {
		return errors.New("Approved Original Legacy Build Or Deadline Changed")
	}
	if err := watch.current(); err != nil {
		return err
	}
	if err := archiveControllerOriginalRetirement(controllerLegacyEvidence(root)); err != nil {
		return err
	}
	if time.Now().UnixMilli() >= expires {
		return errors.New("Original Owner Approval Expired Before Drain")
	}
	if err := writeControllerLegacyJSON(root, "legacy-retirement.json", map[string]any{"schemaVersion": 1, "state": "PREPARED", "original": approved}); err != nil {
		return err
	}
	var drain controllerLegacyDrain
	for {
		if err := watch.current(); err != nil {
			return err
		}
		drain = controllerLegacyDrain{}
		if err := controllerLegacyRequest(ctx, discovery, http.MethodPost, "/drain", map[string]string{"epoch": approved.Epoch, "operationId": approved.OperationID}, &drain); err != nil {
			return err
		}
		if !drain.OK || drain.Error != "" || drain.Epoch != approved.Epoch {
			return errors.New("Original Owner Effects Require Recovery")
		}
		if drain.Complete {
			break
		}
		select {
		case <-ctx.Done():
			return errors.New("Original Owner Drain Requires Recovery")
		case <-time.After(100 * time.Millisecond):
		}
	}
	if err := writeControllerLegacyJSON(root, "legacy-retirement.json", map[string]any{"schemaVersion": 1, "state": "DRAINED", "original": approved, "drain": drain}); err != nil {
		return err
	}
	if err := watch.current(); err != nil {
		return err
	}
	var shutdown struct {
		OK    bool   `json:"ok"`
		Error string `json:"error"`
	}
	if err := controllerLegacyRequest(ctx, discovery, http.MethodPost, "/shutdown", nil, &shutdown); err != nil {
		return err
	}
	if !shutdown.OK || shutdown.Error != "" {
		return errors.New("Original Legacy Shutdown Request Was Refused")
	}
	if err := writeControllerLegacyJSON(root, "legacy-retirement.json", map[string]any{"schemaVersion": 1, "state": "SHUTDOWN_REQUESTED", "original": approved, "drain": drain}); err != nil {
		return err
	}
	deadline := time.Now().Add(20 * time.Second)
	for {
		terminal, err := watch.terminal()
		if err != nil {
			return err
		}
		if terminal {
			break
		}
		if time.Now().After(deadline) || ctx.Err() != nil {
			return errors.New("Original Legacy Process Exit Requires Recovery")
		}
		time.Sleep(50 * time.Millisecond)
	}
	if err := originalLock.acquire(); err != nil {
		return err
	}
	var settlement *controllerRetirement
	if approved.Modern == nil {
		if err := controllerLegacyRuntime(approved.Layout.RuntimePath); err != nil {
			return err
		}
	} else {
		settlement, _, err = readControllerRetirement(approved.Layout.RuntimePath)
		if err != nil {
			return err
		}
		if err := verifyControllerModernSettlement(approved, settlement); err != nil {
			return err
		}
		if err := controllerModernRegistry(approved.Layout.RuntimePath, approved.Modern.ServiceID); err != nil {
			return err
		}
	}
	remaining, err := readControllerBytes(filepath.Join(approved.Layout.RuntimePath, "controller.properties"), 16384)
	if err == nil && controllerBytesDigest(remaining) != approved.DiscoverySHA256 || err != nil && !errors.Is(err, os.ErrNotExist) {
		return errors.New("A Replacement Controller Discovery Requires Recovery")
	}
	if _, err := os.Lstat(filepath.Join(account.LocatorDirectory, "layout.json")); errors.Is(err, os.ErrNotExist) {
		if err := controllerLegacyPublishLayout(account, &approved.Layout, nil); err != nil {
			return err
		}
	} else if err != nil {
		return err
	} else {
		current, err := readControllerAccountLayout(root)
		if err != nil || *current != approved.Layout {
			return errors.New("Original Legacy Layout Changed Before Adoption")
		}
	}
	terminal := map[string]any{"schemaVersion": 1, "state": "TERMINAL", "original": approved, "drain": drain, "processTerminal": true, "originalRuntimeLockAcquired": true}
	if settlement != nil {
		terminal["settlement"] = settlement
	}
	if err := originalLock.current(); err != nil {
		return err
	}
	return writeControllerLegacyJSON(root, "legacy-retirement.json", terminal)
}
