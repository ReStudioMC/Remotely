package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

const scopedControllerMain = "restudio.rebase.process.ManagedProcessControllerMain"

type scopedExecutionAuthority struct {
	account, scope, layout, locator, install, runtime string
	metadata                                          map[string]string
	selection                                         *scopedExecutionSelection
	requests                                          *os.File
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
}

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
	if _, err := authority.selected(); err != nil {
		return err
	}
	executable, err := os.Executable()
	if err != nil || filepath.Dir(executable) != filepath.Join(authority.install, "resume-bootstrap") || !controllerDigest(filepath.Base(executable)) {
		return errors.New("Scoped Execution Host Must Start From The Verified Package Location")
	}
	if err := controllerSecretPath(executable); err != nil {
		return err
	}
	if err := detachExecutionHost(); err != nil {
		return err
	}
	unlock, err := controllerFileLockWait(filepath.Join(authority.install, "execution.lock"), false)
	if err != nil {
		return err
	}
	defer unlock()
	if err := authority.pinRequests(); err != nil {
		return err
	}
	defer authority.requests.Close()
	host, err := newExecutionHost(authority.prove, nil)
	if err != nil {
		return err
	}
	return serveExecutionHost(filepath.Join(authority.locator, "execution-"+strings.ReplaceAll(scope, "/", "-")+".sock"), host)
}

func (authority *scopedExecutionAuthority) pinRequests() error {
	path := filepath.Join(authority.runtime, "execution")
	if err := controllerPrivateDirectory(path); err != nil {
		return err
	}
	fd, err := unix.Open(path, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	authority.requests = os.NewFile(uintptr(fd), path)
	if err := authority.requestsCurrent(); err != nil {
		_ = authority.requests.Close()
		authority.requests = nil
		return err
	}
	return nil
}

func (authority *scopedExecutionAuthority) requestsCurrent() error {
	var held, named unix.Stat_t
	if authority.requests == nil || unix.Fstat(int(authority.requests.Fd()), &held) != nil || unix.Lstat(authority.requests.Name(), &named) != nil ||
		held.Dev != named.Dev || held.Ino != named.Ino || named.Mode&unix.S_IFMT != unix.S_IFDIR || named.Mode&0077 != 0 || named.Uid != uint32(os.Geteuid()) {
		return errors.New("Scoped Execution Guard Directory Changed")
	}
	return nil
}

func openScopedExecutionAuthority(account *controllerAccountIdentity, scope string) (*scopedExecutionAuthority, error) {
	if scope != "remotely/development" && scope != "relaunched/development" {
		return nil, errors.New("Scoped Execution Product Or Channel Is Unavailable")
	}
	directory := filepath.Join(account.LocatorDirectory, "scopes", scope)
	authority := &scopedExecutionAuthority{account: account.ID, scope: scope, locator: account.LocatorDirectory,
		install: filepath.Join(directory, "installation"), runtime: filepath.Join(directory, "runtime"), metadata: make(map[string]string)}
	for _, path := range []string{directory, authority.runtime, authority.install, filepath.Join(directory, "data")} {
		if err := controllerPrivateRoot(path); err != nil {
			return nil, err
		}
	}
	var enrolled struct {
		Schema  int    `json:"schemaVersion"`
		Account string `json:"accountId"`
		ID      string `json:"enrollmentId"`
	}
	enrollment := filepath.Join(authority.locator, "layout.json")
	raw, stamp, err := readScopedExecutionDocument(enrollment)
	if err != nil {
		return nil, err
	}
	if err := decodeControllerRecord(raw, &enrolled, []string{"schemaVersion", "accountId", "enrollmentId"}); err != nil ||
		enrolled.Schema != 2 || enrolled.Account != account.ID || !controllerActivationPattern.MatchString(enrolled.ID) {
		return nil, errors.New("Scoped Execution Requires Fresh Account Enrollment")
	}
	authority.metadata[enrollment] = stamp
	var layout struct {
		Schema     int    `json:"schemaVersion"`
		Account    string `json:"accountId"`
		Enrollment string `json:"enrollmentId"`
		Scope      string `json:"scope"`
		ID         string `json:"layoutId"`
	}
	path := filepath.Join(directory, "layout.json")
	raw, stamp, err = readScopedExecutionDocument(path)
	if err != nil {
		return nil, err
	}
	if err := decodeControllerRecord(raw, &layout, []string{"schemaVersion", "accountId", "enrollmentId", "scope", "layoutId"}); err != nil ||
		layout.Schema != 1 || layout.Account != account.ID || layout.Enrollment != enrolled.ID || layout.Scope != scope || !controllerActivationPattern.MatchString(layout.ID) {
		return nil, errors.New("Scoped Execution Layout Identity Is Invalid")
	}
	authority.layout, authority.metadata[path] = layout.ID, stamp
	return authority, nil
}

func readScopedExecutionDocument(path string) ([]byte, string, error) {
	if err := controllerSecretPath(path); err != nil {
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
	fields := []string{"schemaVersion", "kind", "accountId", "layoutId", "releaseId", "buildId", "artifactPath", "artifactSha256", "artifactBytes",
		"javaPath", "javaSha256", "javaBytes", "launchId", "storage", "previousSelectionBase64", "previousSelectionSha256"}
	if err := decodeControllerRecord(raw, selection, fields); err != nil || selection.Schema != 4 || selection.Kind != "LOCAL_JAVA" ||
		selection.Account != authority.account || selection.Layout != authority.layout || !controllerActivationPattern.MatchString(selection.Launch) ||
		!controllerToken(selection.Build) || !controllerDigest(selection.ArtifactHash) || !controllerDigest(selection.JavaHash) ||
		selection.Release != "local-"+selection.ArtifactHash || selection.Previous != "" || selection.PreviousHash != controllerBytesDigest(nil) ||
		!bytes.Equal(bytes.TrimSpace(selection.Storage), []byte("[]")) {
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
		if err := controllerPrivateRoot(filepath.Dir(file.path)); err != nil {
			return nil, err
		}
		if err := controllerSecretPath(file.path); err != nil {
			return nil, err
		}
		*file.identity, err = controllerFileIdentity(file.path)
		if err != nil {
			return nil, err
		}
		if err := verifyControllerFile(file.path, file.hash, file.size); err != nil {
			return nil, err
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

func validScopedExecutionPath(path string) bool {
	return filepath.IsAbs(path) && filepath.Clean(path) == path && !strings.ContainsAny(path, "\x00\r\n:")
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
	selected, err := authority.selected()
	if err != nil {
		return nil, err
	}
	discoveryPath := filepath.Join(authority.runtime, "controller.properties")
	discoveryStamp, err := controllerFileIdentity(discoveryPath)
	if err != nil {
		return nil, err
	}
	discovery, err := readControllerLegacyDiscovery(authority.runtime)
	if err != nil || discovery.PID != int64(pid) || discovery.Protocol != 7 || discovery.ProcessStart == "" ||
		discovery.LaunchID != selected.Launch || discovery.BuildID != selected.Build || !controllerActivationPattern.MatchString(discovery.ServiceID) {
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
		identity.LaunchID != selected.Launch || identity.Executable != selected.Java || identity.ExecutableIdentity != selected.javaID {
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
	if err != nil || active == nil || active.SchemaVersion != controllerClaimRetirement || active.State != "ACTIVE" || active.OperationID != "" ||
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
	if err := grant.current(pid); err != nil {
		return nil, err
	}
	if err := requireScopedExecutionOwner(endpoint); err != nil {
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
	env, err := controllerHostEnvironment(selected.Java)
	if err != nil {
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
	raw, err := readControllerBytes(filepath.Join("/proc", strconv.Itoa(pid), "cmdline"), 1<<20)
	if err != nil || len(raw) == 0 || raw[len(raw)-1] != 0 {
		return errors.New("Scoped Execution Peer Command Is Unavailable")
	}
	args := strings.Split(string(raw[:len(raw)-1]), "\x00")
	end := len(args)
	if end < 10 || args[end-4] != "-cp" || args[end-3] != selected.Artifact || args[end-2] != scopedControllerMain || args[end-1] != authority.runtime {
		return errors.New("Scoped Execution Peer Classpath Or Entry Is Invalid")
	}
	product, _, _ := strings.Cut(authority.scope, "/")
	required := map[string]string{"restudio.controller.scopedProduct": product, "restudio.controller.selectionFile": filepath.Join(authority.install, "selected.json"),
		"restudio.controller.releaseId": selected.Release, "restudio.controller.manifestSha256": selected.ArtifactHash, "restudio.controller.launchId": selected.Launch}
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

func (authority *scopedExecutionAuthority) openLock(pid int) (*scopedExecutionGrant, error) {
	path := filepath.Join(authority.runtime, "service.lock")
	stamp, err := controllerFileIdentity(path)
	if err != nil {
		return nil, err
	}
	fd, err := unix.Open(path, unix.O_RDWR|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	file := os.NewFile(uintptr(fd), path)
	var info unix.Stat_t
	var birth unix.Statx_t
	if err := unix.Fstat(fd, &info); err != nil || info.Mode&unix.S_IFMT != unix.S_IFREG || info.Nlink != 1 || info.Uid != uint32(os.Geteuid()) ||
		unix.Statx(fd, "", unix.AT_EMPTY_PATH, unix.STATX_BTIME, &birth) != nil || birth.Mask&unix.STATX_BTIME == 0 {
		_ = file.Close()
		return nil, errors.New("Scoped Execution Runtime Lock Identity Is Unavailable")
	}
	grant := &scopedExecutionGrant{authority: authority, pid: pid, lock: file, lockStamp: stamp,
		lockKey: fmt.Sprintf("(dev=%x,ino=%d):", info.Dev, info.Ino), lockBirth: time.Unix(birth.Btime.Sec, int64(birth.Btime.Nsec))}
	if err := grant.lockCurrent(pid); err != nil {
		_ = file.Close()
		return nil, err
	}
	return grant, nil
}

func (grant *scopedExecutionGrant) lockCurrent(pid int) error {
	path := filepath.Join(grant.authority.runtime, "service.lock")
	var file, named unix.Stat_t
	fd := int(grant.lock.Fd())
	region := unix.Flock_t{Type: unix.F_WRLCK, Whence: 0, Start: 0, Len: 1}
	stamp, err := controllerFileIdentity(path)
	if pid != grant.pid || err != nil || stamp != grant.lockStamp || unix.Fstat(fd, &file) != nil || unix.Lstat(path, &named) != nil ||
		file.Dev != named.Dev || file.Ino != named.Ino || unix.FcntlFlock(uintptr(fd), unix.F_GETLK, &region) != nil ||
		region.Type != unix.F_WRLCK || region.Whence != 0 || region.Start != 0 || region.Pid != int32(pid) {
		return errors.New("Scoped Execution Peer No Longer Owns Its Runtime Lock")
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
	return grant.lockCurrent(pid)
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
	if err := decodeControllerRecord(raw, &receipt, fields); err != nil || receipt.Schema != 1 || receipt.Account != next.authority.account ||
		receipt.Runtime != next.authority.runtime || receipt.PID != previous.pid || receipt.Start != previous.start || receipt.Executable != previous.selection.Java ||
		receipt.Selected != previous.selection.digest || receipt.PublicationSelection != previous.selection.digest || receipt.Discovery != previous.discovery || receipt.Broker != "" ||
		receipt.ReplacementLaunch != next.selection.Launch || receipt.ReplacementHash != next.selection.digest || !receipt.ProcessTerminal ||
		!receipt.OriginalRuntimeLockAcquired || !controllerActivationPattern.MatchString(receipt.Operation) {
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
