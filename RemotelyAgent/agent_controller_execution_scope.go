//go:build linux || windows

package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const scopedControllerMain = "restudio.rebase.process.ManagedProcessControllerMain"

type scopedExecutionAuthority struct {
	account, scope, layout, locator, install, runtime, data string
	discovery, service, enrollmentHash                      string
	brokerHash                                              string
	adopted                                                 bool
	metadata                                                map[string]string
	verifiedHashes                                          map[string]string
	selection                                               *scopedExecutionSelection
	requests                                                *os.File
	closeRequests                                           func()
}

type scopedExecutionSelection struct {
	Schema             int             `json:"schemaVersion"`
	Kind               string          `json:"kind"`
	Account            string          `json:"accountId"`
	Layout             string          `json:"layoutId"`
	Release            string          `json:"releaseId"`
	Build              string          `json:"buildId"`
	Artifact           string          `json:"artifactPath"`
	ArtifactHash       string          `json:"artifactSha256"`
	ArtifactBytes      int64           `json:"artifactBytes"`
	Java               string          `json:"javaPath"`
	JavaHash           string          `json:"javaSha256"`
	JavaBytes          int64           `json:"javaBytes"`
	Launch             string          `json:"launchId"`
	Storage            json.RawMessage `json:"storage"`
	Previous           string          `json:"previousSelectionBase64"`
	PreviousHash       string          `json:"previousSelectionSha256"`
	digest, stamp      string
	artifactID, javaID string
	imageID            string
}

var scopedExecutionSelectionFields = []string{"schemaVersion", "kind", "accountId", "layoutId", "releaseId", "buildId", "artifactPath", "artifactSha256", "artifactBytes",
	"javaPath", "javaSha256", "javaBytes", "launchId", "storage", "previousSelectionBase64", "previousSelectionSha256"}

type scopedExecutionGrant struct {
	authority  *scopedExecutionAuthority
	selection  *scopedExecutionSelection
	active     controllerRetirement
	retirement string
	discovery  string
	start      string
	pid        int
	lock       *os.File
	lockStamp  string
	lockKey    string
	lockBirth  time.Time
	verifiedAt time.Time
}

func runScopedExecutionHost(scope string) error {
	account, err := controllerAccount()
	if err != nil {
		return err
	}
	authority, err := openScopedExecutionAuthority(account, scope)
	if err != nil {
		return err
	}
	if err := authority.pinRequests(); err != nil {
		return err
	}
	defer authority.closeRequests()
	if err := authority.seal(account); err != nil {
		return err
	}
	if _, err := authority.selected(); err != nil {
		return err
	}
	executable, err := os.Executable()
	digest := strings.TrimSuffix(filepath.Base(executable), executionSuffix)
	if err != nil || filepath.Dir(executable) != filepath.Join(authority.install, "resume-bootstrap") || !controllerDigest(digest) {
		return errors.New("Scoped Execution Host Must Start From The Verified Package Location")
	}
	if err := scopedPrivatePath(executable, false); err != nil {
		return err
	}
	binary, err := os.Stat(executable)
	if err != nil || binary.Size() < 1 || binary.Size() > 128*1024*1024 {
		return errors.New("Scoped Execution Bootstrap Is Unavailable")
	}
	if err := verifyControllerFile(executable, digest, binary.Size()); err != nil {
		return err
	}
	if err := detachExecutionHost(); err != nil {
		return err
	}
	unlock, err := lockScopedHost(filepath.Join(authority.install, "execution.lock"))
	if err != nil {
		return err
	}
	defer unlock()
	host, err := newExecutionHost(authority.prove, nil)
	if err != nil {
		return err
	}
	host.bootstrap = digest
	return serveExecutionHost(filepath.Join(authority.locator, "execution-"+strings.ReplaceAll(scope, "/", "-")+".sock"), host)
}

func openScopedExecutionAuthority(account *controllerAccountIdentity, scope string) (*scopedExecutionAuthority, error) {
	return openDesktopAuthority(account, scope, true)
}

func openDesktopAuthority(account *controllerAccountIdentity, scope string, forExecution bool) (*scopedExecutionAuthority, error) {
	product, channel, selected := strings.Cut(scope, "/")
	if !selected || product != "remotely" && product != "relaunched" || channel != "stable" && channel != "development" {
		return nil, errors.New("Scoped Execution Product Or Channel Is Unavailable")
	}
	authority := &scopedExecutionAuthority{account: account.ID, scope: scope, locator: account.LocatorDirectory,
		discovery: "controller.properties", metadata: make(map[string]string), verifiedHashes: make(map[string]string)}
	enrollment := filepath.Join(authority.locator, "layout.json")
	raw, stamp, err := scopedExecutionEnrollment(account, enrollment)
	if err != nil {
		return nil, err
	}
	enrolled, err := parseScopedExecutionEnrollment(raw, account.ID)
	if err != nil {
		return nil, err
	}
	authority.metadata[enrollment] = stamp
	authority.enrollmentHash = controllerBytesDigest(raw)
	if enrolled.adoptedScope() == scope {
		if (forExecution && runtime.GOOS != "windows") || product != "remotely" {
			return nil, errors.New("Retained Execution Requires An Anchored Windows Remotely Layout")
		}
		original, err := parseControllerAccountLayout(filepath.Join(authority.locator, "installation"), enrolled.original)
		if err != nil {
			return nil, err
		}
		authority.layout, authority.install, authority.runtime, authority.data = original.LayoutID, original.InstallPath, original.RuntimePath, original.UserDataPath
		authority.discovery, authority.service, authority.adopted = "controller-scoped.properties", enrolled.service, true
		brokerPath := filepath.Join(authority.install, "broker-run.json")
		if _, err := os.Lstat(brokerPath); err == nil {
			broker, stamp, err := readScopedExecutionDocument(brokerPath)
			if err != nil {
				return nil, err
			}
			authority.brokerHash = controllerBytesDigest(broker)
			authority.metadata[brokerPath] = stamp
		} else if !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
	} else if err := authority.openFreshLayout(enrolled.ID); err != nil {
		return nil, err
	}
	if enrolled.partitionID != "" {
		if err := authority.requirePartition(enrolled); err != nil {
			return nil, err
		}
	}
	return authority, nil
}

func (authority *scopedExecutionAuthority) openFreshLayout(enrollment string) error {
	directory := filepath.Join(authority.locator, "scopes", authority.scope)
	authority.install, authority.runtime, authority.data = filepath.Join(directory, "installation"), filepath.Join(directory, "runtime"), filepath.Join(directory, "data")
	for _, path := range []string{directory, authority.runtime, authority.install, authority.data} {
		if err := scopedPrivatePath(path, true); err != nil {
			return err
		}
	}
	var layout struct {
		Schema     int    `json:"schemaVersion"`
		Account    string `json:"accountId"`
		Enrollment string `json:"enrollmentId"`
		Scope      string `json:"scope"`
		ID         string `json:"layoutId"`
	}
	path := filepath.Join(directory, "layout.json")
	raw, stamp, err := readScopedExecutionDocument(path)
	if err != nil {
		return err
	}
	if err := decodeControllerRecord(raw, &layout, []string{"schemaVersion", "accountId", "enrollmentId", "scope", "layoutId"}); err != nil ||
		layout.Schema != 1 || layout.Account != authority.account || layout.Enrollment != enrollment || layout.Scope != authority.scope || !controllerActivationPattern.MatchString(layout.ID) {
		return errors.New("Scoped Execution Layout Identity Is Invalid")
	}
	authority.layout, authority.metadata[path] = layout.ID, stamp
	return nil
}

type scopedExecutionEnrollmentRecord struct {
	Schema                                                int             `json:"schemaVersion"`
	Account                                               string          `json:"accountId"`
	ID                                                    string          `json:"enrollmentId"`
	Adopted                                               json.RawMessage `json:"adopted"`
	product, channel, service, partitionID, partitionHash string
	original                                              []byte
}

func parseScopedExecutionEnrollment(raw []byte, account string) (scopedExecutionEnrollmentRecord, error) {
	var record scopedExecutionEnrollmentRecord
	fields := []string{"schemaVersion", "accountId", "enrollmentId"}
	if err := decodeControllerRecord(raw, &record, fields); err != nil {
		if err := decodeControllerRecord(raw, &record, append(fields, "adopted")); err != nil {
			return record, err
		}
		var adopted struct {
			Product         string `json:"product"`
			Channel         string `json:"channel"`
			Original        string `json:"originalLayoutBase64"`
			Service         string `json:"serviceId"`
			PartitionID     string `json:"partitionId"`
			PartitionSHA256 string `json:"partitionSha256"`
		}
		fields := []string{"product", "originalLayoutBase64", "serviceId"}
		if err := decodeControllerRecord(record.Adopted, &adopted, fields); err != nil {
			fields = append(fields, "channel")
			if err := decodeControllerRecord(record.Adopted, &adopted, fields); err != nil {
				if err := decodeControllerRecord(record.Adopted, &adopted, append(fields, "partitionId", "partitionSha256")); err != nil {
					return record, err
				}
				if adopted.Product != "remotely" || !controllerActivationPattern.MatchString(adopted.PartitionID) || !controllerDigest(adopted.PartitionSHA256) {
					return record, errors.New("Scoped Execution Partition Identity Is Invalid")
				}
			}
		} else {
			adopted.Channel = "development"
		}
		original, err := base64.StdEncoding.DecodeString(adopted.Original)
		if err != nil || base64.StdEncoding.EncodeToString(original) != adopted.Original || len(original) == 0 || len(original) > 48000 ||
			adopted.Product != "remotely" && adopted.Product != "relaunched" || adopted.Channel != "stable" && adopted.Channel != "development" ||
			!controllerActivationPattern.MatchString(adopted.Service) {
			return record, errors.New("Scoped Execution Adoption Identity Is Invalid")
		}
		record.product, record.channel, record.original = adopted.Product, adopted.Channel, original
		record.service, record.partitionID, record.partitionHash = adopted.Service, adopted.PartitionID, adopted.PartitionSHA256
	}
	if record.Schema != 2 || record.Account != account || !controllerActivationPattern.MatchString(record.ID) {
		return record, errors.New("Scoped Execution Enrollment Identity Is Invalid")
	}
	return record, nil
}

func (r scopedExecutionEnrollmentRecord) adoptedScope() string { return r.product + "/" + r.channel }

func readScopedExecutionDocument(path string) ([]byte, string, error) {
	if err := scopedPrivatePath(path, false); err != nil {
		return nil, "", err
	}
	stamp, err := controllerFileIdentity(path)
	if err != nil {
		return nil, "", err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil {
		return nil, "", err
	}
	if err := requireScopedExecutionStamp(path, stamp); err != nil {
		return nil, "", err
	}
	return raw, stamp, nil
}

func requireScopedExecutionStamp(path, expected string) error {
	stamp, err := controllerFileIdentity(path)
	if err != nil || stamp != expected {
		return errors.New("Scoped Execution Authority Changed")
	}
	publication, err := controllerDocumentPublication(path)
	if err != nil {
		return err
	}
	if pending, err := publication.pending(); err != nil || pending {
		return errors.New("Scoped Execution Publication Requires Recovery")
	}
	return nil
}

func (authority *scopedExecutionAuthority) selected() (*scopedExecutionSelection, error) {
	for path, expected := range authority.metadata {
		if err := requireScopedExecutionStamp(path, expected); err != nil {
			return nil, err
		}
	}
	path := filepath.Join(authority.install, "selected.json")
	if resident := authority.selection; resident != nil && requireScopedExecutionStamp(path, resident.stamp) == nil && resident.filesCurrent() == nil {
		return resident, nil
	}
	raw, stamp, err := readScopedExecutionDocument(path)
	if err != nil {
		return nil, err
	}
	selection := &scopedExecutionSelection{stamp: stamp, digest: controllerBytesDigest(raw)}
	if err := decodeControllerRecord(raw, selection, scopedExecutionSelectionFields); err != nil || (selection.Schema != 4 && !(authority.scope == "" && selection.Schema == 2)) || selection.Kind != "LOCAL_JAVA" ||
		selection.Account != authority.account || selection.Layout != authority.layout || !controllerActivationPattern.MatchString(selection.Launch) ||
		!controllerToken(selection.Build) || !controllerDigest(selection.ArtifactHash) || !controllerDigest(selection.JavaHash) ||
		selection.Release != "local-"+selection.ArtifactHash || !authority.validPreviousSelection(selection) ||
		!authority.validStorage(selection) {
		return nil, errors.New("Claim-Capable Scoped Java Selection Is Invalid")
	}
	if !validScopedExecutionPath(selection.Artifact) || !validScopedExecutionPath(selection.Java) ||
		filepath.Dir(selection.Artifact) != filepath.Join(authority.runtime, "controller-classpath") ||
		filepath.Base(selection.Artifact) != selection.Build+"-artifact-"+selection.ArtifactHash+".jar" ||
		selection.ArtifactBytes < 1 || selection.ArtifactBytes > 16<<30 || selection.JavaBytes < 1 || selection.JavaBytes > 512<<20 {
		return nil, errors.New("Scoped Java Artifact Or Runtime Path Is Invalid")
	}
	for _, file := range []struct {
		path, hash string
		size       int64
		identity   *string
	}{{selection.Artifact, selection.ArtifactHash, selection.ArtifactBytes, &selection.artifactID}, {selection.Java, selection.JavaHash, selection.JavaBytes, &selection.javaID}} {
		if err := scopedPrivatePath(filepath.Dir(file.path), true); err != nil {
			return nil, err
		}
		if err := scopedPrivatePath(file.path, false); err != nil {
			return nil, err
		}
		*file.identity, err = controllerFileIdentity(file.path)
		if err != nil {
			return nil, err
		}
		cacheKey := file.path + "\x00" + *file.identity + "\x00" + strconv.FormatInt(file.size, 10)
		if authority.verifiedHashes == nil || authority.verifiedHashes[cacheKey] != file.hash {
			if err := verifyControllerFile(file.path, file.hash, file.size); err != nil {
				return nil, err
			}
			if authority.verifiedHashes != nil {
				if len(authority.verifiedHashes) >= 32 {
					clear(authority.verifiedHashes)
				}
				authority.verifiedHashes[cacheKey] = file.hash
			}
		}
	}
	if err := selection.filesCurrent(); err != nil {
		return nil, err
	}
	if err := requireScopedExecutionStamp(path, stamp); err != nil {
		return nil, err
	}
	authority.selection = selection
	return selection, nil
}

func (authority *scopedExecutionAuthority) validPreviousSelection(selection *scopedExecutionSelection) bool {
	if selection.Previous == "" {
		return selection.PreviousHash == controllerBytesDigest(nil)
	}
	if !authority.adopted && authority.scope != "" {
		return false
	}
	raw, err := base64.StdEncoding.DecodeString(selection.Previous)
	if err != nil || len(raw) > 49152 || base64.StdEncoding.EncodeToString(raw) != selection.Previous || controllerBytesDigest(raw) != selection.PreviousHash {
		return false
	}
	var previous scopedExecutionSelection
	if decodeControllerRecord(raw, &previous, scopedExecutionSelectionFields) != nil {
		_, err := parseControllerSelection(raw)
		return len(raw) <= 24576 && err == nil
	}
	if selection.Schema != 4 || runtime.GOOS != "windows" || previous.Schema != 2 || previous.Kind != "LOCAL_JAVA" || previous.Account != authority.account || previous.Layout != authority.layout ||
		!controllerActivationPattern.MatchString(previous.Launch) || !controllerToken(previous.Build) || !controllerDigest(previous.ArtifactHash) ||
		previous.Release != "local-"+previous.ArtifactHash || !controllerDigest(previous.JavaHash) || !validScopedExecutionPath(previous.Java) ||
		!validScopedExecutionPath(previous.Artifact) || filepath.Dir(previous.Artifact) != filepath.Join(authority.runtime, "controller-classpath") ||
		previous.ArtifactBytes < 1 || previous.ArtifactBytes > 16<<30 || previous.JavaBytes < 1 || previous.JavaBytes > 512<<20 {
		return false
	}
	if previous.Previous == "" {
		return previous.PreviousHash == controllerBytesDigest(nil)
	}
	native, err := base64.StdEncoding.DecodeString(previous.Previous)
	if err != nil || len(native) > 24576 || base64.StdEncoding.EncodeToString(native) != previous.Previous || controllerBytesDigest(native) != previous.PreviousHash {
		return false
	}
	_, err = parseControllerSelection(native)
	return err == nil
}

func validScopedExecutionPath(path string) bool {
	return filepath.IsAbs(path) && filepath.Clean(path) == path && !strings.ContainsAny(strings.TrimPrefix(path, filepath.VolumeName(path)), "\x00\r\n:")
}

func (selection *scopedExecutionSelection) filesCurrent() error {
	artifact, artifactErr := controllerFileIdentity(selection.Artifact)
	java, javaErr := controllerFileIdentity(selection.Java)
	if artifactErr != nil || javaErr != nil || artifact != selection.artifactID || java != selection.javaID {
		return errors.New("Scoped Execution Launcher Artifact Changed")
	}
	return nil
}

func (authority *scopedExecutionAuthority) prove(pid int) (*executionOwner, error) {
	owner, err := authority.observeOwner(pid, requireScopedExecutionOwner)
	if err != nil {
		return nil, err
	}
	selected := owner.scoped.selection
	env, err := executionEnvironment(selected.Java, authority.runtime)
	if err != nil {
		owner.close()
		return nil, err
	}
	config := executionLauncherConfig{directory: authority.runtime, requests: filepath.Join(authority.runtime, "execution"),
		java: selected.Java, classpath: selected.Artifact, env: env, current: func() error {
			if err := authority.requestsCurrent(); err != nil {
				return err
			}
			return selected.filesCurrent()
		}}
	owner.start = config.start
	return owner, nil
}

func (authority *scopedExecutionAuthority) observeOwner(pid int, authenticate func(*controllerDiscovery) error) (*executionOwner, error) {
	selected, err := authority.selected()
	if err != nil {
		return nil, err
	}
	discoveryPath := filepath.Join(authority.runtime, authority.discovery)
	discoveryStamp, err := controllerFileIdentity(discoveryPath)
	if err != nil {
		return nil, err
	}
	discovery, err := readControllerDiscoveryFile(discoveryPath)
	if err != nil || discovery.PID != int64(pid) || discovery.Protocol != 7 || discovery.ProcessStart == "" ||
		discovery.LaunchID != selected.Launch || discovery.BuildID != selected.Build || !controllerActivationPattern.MatchString(discovery.ServiceID) ||
		authority.service != "" && discovery.ServiceID != authority.service {
		return nil, errors.New("Scoped Execution Peer Is Not The Selected Controller")
	}
	watch, err := observeControllerProcess(int64(pid))
	if err != nil {
		return nil, err
	}
	owner := &executionOwner{service: discovery.ServiceID, epoch: discovery.Epoch, watch: watch}
	admitted := false
	defer func() {
		if !admitted {
			owner.close()
		}
	}()
	identity := watch.identity()
	if identity.Kind != "PROCESS_CONTROLLER" || identity.AccountID != authority.account || identity.RuntimePath != authority.runtime ||
		identity.LaunchID != selected.Launch || identity.Executable != selected.Java || !selected.matchesImage(identity.ExecutableIdentity) {
		return nil, errors.New("Scoped Execution Kernel Peer Does Not Match Its Selection")
	}
	if err := authority.requireCommand(pid, selected); err != nil {
		return nil, err
	}
	endpoint := &controllerDiscovery{PID: discovery.PID, Port: discovery.Port, StreamPort: discovery.StreamPort, Token: discovery.Token,
		ServiceID: discovery.ServiceID, Epoch: discovery.Epoch, Build: discovery.BuildID, LaunchID: discovery.LaunchID, Protocol: discovery.Protocol}
	retirement, err := controllerFileIdentity(filepath.Join(authority.runtime, "retirement.json"))
	if err != nil {
		return nil, err
	}
	active, _, err := readControllerRetirement(authority.runtime)
	expectedSchema := controllerClaimRetirement
	if selected.Schema == 2 {
		expectedSchema = 2
	}
	if err != nil || active == nil || active.SchemaVersion != expectedSchema || active.State != "ACTIVE" || active.OperationID != "" ||
		active.ServiceID != owner.service || active.Epoch != owner.epoch || active.BuildID != selected.Build || active.ReleaseID != selected.Release ||
		active.ManifestSHA256 != selected.ArtifactHash || active.PendingEffects != 0 || !active.RecoveryRequired {
		return nil, errors.New("Scoped Execution Peer Has No Matching Active Retirement")
	}
	grant, err := authority.openLock(pid)
	if err != nil {
		return nil, err
	}
	owner.scoped = grant
	grant.selection, grant.active, grant.retirement, grant.discovery, grant.start = selected, *active, retirement, discovery.SHA256, discovery.ProcessStart
	if err := authenticate(endpoint); err != nil {
		return nil, err
	}
	if err := grant.current(pid); err != nil {
		return nil, err
	}
	if err := watch.current(); err != nil {
		return nil, err
	}
	if stamp, err := controllerFileIdentity(discoveryPath); err != nil || stamp != discoveryStamp {
		return nil, errors.New("Scoped Execution Discovery Changed During Admission")
	}
	admitted = true
	return owner, nil
}

func requireScopedExecutionOwner(endpoint *controllerDiscovery) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://127.0.0.1:"+strconv.Itoa(endpoint.Port)+"/controller/execution-owner", strings.NewReader("{}"))
	if err != nil {
		return err
	}
	request.Header.Set("Authorization", "Bearer "+endpoint.Token)
	request.Header.Set("Content-Type", "application/json")
	transport := &http.Transport{Proxy: nil, DisableKeepAlives: true}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Do(request)
	if err != nil {
		return errors.New("Scoped Execution Owner Readiness Could Not Be Verified")
	}
	defer response.Body.Close()
	if response.Header.Get("X-ReStudio-Controller-Epoch") != endpoint.Epoch ||
		response.Header.Get("X-ReStudio-Controller-Id") != endpoint.ServiceID ||
		response.Header.Get("X-ReStudio-Controller-Launch") != endpoint.LaunchID {
		return errors.New("Scoped Execution Owner Identity Changed During Request")
	}
	raw, err := io.ReadAll(io.LimitReader(response.Body, 8193))
	if err != nil || len(raw) > 8192 {
		return errors.New("Scoped Execution Owner Readiness Is Invalid")
	}
	var info controllerRemoteInfo
	switch response.StatusCode {
	case http.StatusConflict:
		var refusal struct {
			Error string `json:"error"`
		}
		if json.Unmarshal(raw, &refusal) != nil || refusal.Error != "Controller Route Is Unavailable" {
			return errors.New("Scoped Execution Owner Request Was Refused")
		}
		old, err := inspectInstalledController(endpoint)
		if err != nil || old.Ready != "READY" {
			return errors.New("Scoped Execution Peer Is Not Ready")
		}
		return nil
	case http.StatusOK:
		if json.Unmarshal(raw, &info) != nil {
			return errors.New("Scoped Execution Owner Readiness Is Invalid")
		}
	default:
		return errors.New("Scoped Execution Owner Request Was Refused")
	}
	if info.ServiceID != endpoint.ServiceID || info.Epoch != endpoint.Epoch || info.Build != endpoint.Build ||
		info.ProtocolVersion != 7 || info.MinimumProtocolVersion != 6 || info.Ready != "READY" {
		return errors.New("Scoped Execution Peer Is Not Ready")
	}
	return nil
}

func (authority *scopedExecutionAuthority) requireCommand(pid int, selected *scopedExecutionSelection) error {
	args, err := executionControllerArgs(pid)
	if err != nil {
		return err
	}
	end := len(args)
	if end < 10 || args[end-4] != "-cp" || args[end-3] != selected.Artifact || args[end-2] != scopedControllerMain || args[end-1] != authority.runtime {
		return errors.New("Scoped Execution Peer Classpath Or Entry Is Invalid")
	}
	product, channel, _ := strings.Cut(authority.scope, "/")
	required := map[string]string{"restudio.controller.selectionFile": filepath.Join(authority.install, "selected.json"),
		"restudio.controller.releaseId": selected.Release, "restudio.controller.manifestSha256": selected.ArtifactHash, "restudio.controller.launchId": selected.Launch}
	if authority.scope != "" {
		required["restudio.controller.scopedProduct"] = product
	}
	if channel == "stable" {
		required["restudio.controller.scopedChannel"] = channel
	}
	seen := make(map[string]bool)
	for _, argument := range args[1 : end-4] {
		if strings.HasPrefix(argument, "@") || argument == "-cp" || argument == "-classpath" || strings.HasPrefix(argument, "--class-path") ||
			strings.HasPrefix(argument, "-Drebase.managedProcess.isolated") || strings.HasPrefix(argument, "-javaagent:") || strings.HasPrefix(argument, "-agentlib:") || strings.HasPrefix(argument, "-agentpath:") {
			return errors.New("Scoped Execution Peer Has An Alternate Startup Entry")
		}
		if !strings.HasPrefix(argument, "-D") {
			continue
		}
		key, value, _ := strings.Cut(argument[2:], "=")
		if key == "restudio.controller.scopedChannel" && channel != "stable" || key == "restudio.controller.scopedProduct" && authority.scope == "" {
			return errors.New("Scoped Execution Peer Startup Identity Changed")
		}
		if expected, required := required[key]; required {
			if seen[key] || value != expected {
				return errors.New("Scoped Execution Peer Startup Identity Changed")
			}
			seen[key] = true
		}
	}
	if len(seen) != len(required) {
		return errors.New("Scoped Execution Peer Startup Identity Is Incomplete")
	}
	return nil
}

func (grant *scopedExecutionGrant) current(pid int) error {
	if grant.authority.requests != nil {
		if err := grant.authority.requestsCurrent(); err != nil {
			return err
		}
	}
	for path, expected := range grant.authority.metadata {
		if err := requireScopedExecutionStamp(path, expected); err != nil {
			return err
		}
	}
	if err := requireScopedExecutionStamp(filepath.Join(grant.authority.install, "selected.json"), grant.selection.stamp); err != nil {
		return err
	}
	if err := requireScopedExecutionStamp(filepath.Join(grant.authority.runtime, "retirement.json"), grant.retirement); err != nil {
		return err
	}
	if err := grant.selection.filesCurrent(); err != nil {
		return err
	}
	if err := grant.lockCurrent(pid); err != nil {
		return err
	}
	grant.verifiedAt = time.Now()
	return nil
}

func (grant *scopedExecutionGrant) currentRead(pid int) error {
	if grant.pid == pid && !grant.verifiedAt.IsZero() && time.Since(grant.verifiedAt) < 250*time.Millisecond {
		return nil
	}
	return grant.current(pid)
}

func requireScopedExecutionSuccessor(previous, next *scopedExecutionGrant) error {
	if previous == nil || next == nil || previous.authority != next.authority || previous.active.ServiceID != next.active.ServiceID ||
		previous.active.Epoch == next.active.Epoch || previous.active.ActivationID == next.active.ActivationID || previous.lockStamp != next.lockStamp {
		return errors.New("Scoped Execution Successor Does Not Match The Original Owner")
	}
	if previous.selection.digest == next.selection.digest && previous.selection.stamp == next.selection.stamp {
		return nil
	}
	path := filepath.Join(next.authority.runtime, "controller-state", "local-handoffs", previous.active.ActivationID+".json")
	raw, stamp, err := readScopedExecutionDocument(path)
	if err != nil {
		return err
	}
	var receipt struct {
		Schema                      int             `json:"schemaVersion"`
		Account                     string          `json:"accountId"`
		Runtime                     string          `json:"runtime"`
		Operation                   string          `json:"operationId"`
		Active                      json.RawMessage `json:"active"`
		Endpoint                    json.RawMessage `json:"endpoint"`
		PID                         int             `json:"pid"`
		Start                       string          `json:"start"`
		Executable                  string          `json:"executable"`
		Selected                    string          `json:"selectedSha256"`
		Broker                      string          `json:"brokerSha256"`
		Discovery                   string          `json:"discoverySha256"`
		Lock                        string          `json:"lockIdentity"`
		Settlement                  json.RawMessage `json:"settlement"`
		ProcessTerminal             bool            `json:"processTerminal"`
		OriginalRuntimeLockAcquired bool            `json:"originalRuntimeLockAcquired"`
		PublicationSelection        string          `json:"publicationSelectionSha256"`
		ReplacementLaunch           string          `json:"replacementLaunchId"`
		ReplacementHash             string          `json:"replacementSelectionSha256"`
	}
	fields := []string{"schemaVersion", "accountId", "runtime", "operationId", "active", "endpoint", "pid", "start", "executable",
		"selectedSha256", "brokerSha256", "discoverySha256", "lockIdentity", "settlement", "processTerminal", "originalRuntimeLockAcquired",
		"publicationSelectionSha256", "replacementLaunchId", "replacementSelectionSha256"}
	rolledBack := previous.selection.digest == next.selection.digest
	if err := decodeControllerRecord(raw, &receipt, fields); err != nil || receipt.Schema != 1 || receipt.Account != next.authority.account ||
		receipt.Runtime != next.authority.runtime || receipt.PID != previous.pid || receipt.Start != previous.start || receipt.Executable != previous.selection.Java ||
		receipt.Selected != previous.selection.digest || receipt.PublicationSelection != previous.selection.digest || receipt.Discovery != previous.discovery || receipt.Broker != previous.authority.brokerHash ||
		!receipt.ProcessTerminal || !receipt.OriginalRuntimeLockAcquired || !controllerActivationPattern.MatchString(receipt.Operation) {
		return errors.New("Scoped Execution Replacement Does Not Match The Exact Committed Handoff")
	}
	if rolledBack {
		if !controllerActivationPattern.MatchString(receipt.ReplacementLaunch) || !controllerDigest(receipt.ReplacementHash) ||
			receipt.ReplacementLaunch == previous.selection.Launch || receipt.ReplacementHash == previous.selection.digest ||
			previous.selection.Launch != next.selection.Launch {
			return errors.New("Restored Execution Selection Has No Exact Candidate Handoff")
		}
	} else if receipt.ReplacementLaunch != next.selection.Launch || receipt.ReplacementHash != next.selection.digest {
		return errors.New("Scoped Execution Replacement Does Not Match The Exact Committed Handoff")
	}
	birth, valid := strings.CutPrefix(receipt.Lock, previous.lockKey)
	lockBirth, err := time.Parse(time.RFC3339Nano, birth)
	if !valid || err != nil || !lockBirth.Equal(previous.lockBirth) || previous.lockKey != next.lockKey || !previous.lockBirth.Equal(next.lockBirth) {
		return errors.New("Scoped Execution Handoff Runtime Lock Changed")
	}
	active, err := parseScopedExecutionRetirement(receipt.Active)
	if err != nil || active != previous.active {
		return errors.New("Scoped Execution Handoff Does Not Match The Admitted Activation")
	}
	settled, err := parseScopedExecutionRetirement(receipt.Settlement)
	if err != nil || settled.State != "SETTLED" || settled.OperationID != receipt.Operation || settled.PendingEffects != 0 || settled.RecoveryRequired ||
		settled.ActivationID != active.ActivationID || settled.ServiceID != active.ServiceID || settled.Epoch != active.Epoch || settled.BuildID != active.BuildID ||
		settled.ReleaseID != active.ReleaseID || settled.ManifestSHA256 != active.ManifestSHA256 {
		return errors.New("Scoped Execution Original Activation Has No Genuine Settlement")
	}
	var endpoint struct {
		Port    int    `json:"port"`
		Stream  int    `json:"streamPort"`
		Token   string `json:"token"`
		PID     int    `json:"pid"`
		Epoch   string `json:"epoch"`
		Service string `json:"serviceId"`
		Build   string `json:"buildId"`
		Launch  string `json:"launchId"`
		Start   string `json:"processStart"`
	}
	if err := decodeControllerRecord(receipt.Endpoint, &endpoint, []string{"port", "streamPort", "token", "pid", "epoch", "serviceId", "buildId", "launchId", "processStart"}); err != nil ||
		endpoint.PID != previous.pid || endpoint.Epoch != active.Epoch || endpoint.Service != active.ServiceID || endpoint.Build != active.BuildID ||
		endpoint.Start != previous.start || endpoint.Launch != previous.selection.Launch {
		return errors.New("Scoped Execution Handoff Discovery Identity Changed")
	}
	if err := requireScopedExecutionStamp(path, stamp); err != nil {
		return err
	}
	return next.current(next.pid)
}

func parseScopedExecutionRetirement(raw []byte) (controllerRetirement, error) {
	var value controllerRetirement
	fields := []string{"schemaVersion", "activationId", "serviceId", "epoch", "buildId", "releaseId", "manifestSha256", "operationId", "state", "pendingEffects", "recoveryRequired", "recordSha256"}
	if err := decodeControllerRecord(raw, &value, fields); err != nil || value.SchemaVersion != controllerClaimRetirement || !controllerRetirementChecksum(&value) {
		return value, errors.New("Scoped Execution Handoff Retirement Is Invalid")
	}
	return value, nil
}
