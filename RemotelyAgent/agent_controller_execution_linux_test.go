package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func TestExecutionObserveReplacesAnExpiredReplyDeadline(t *testing.T) {
	watch, err := observeControllerProcess(int64(os.Getpid()))
	if err != nil {
		t.Fatal(err)
	}
	defer watch.close()
	host, err := newExecutionHost(nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	host.owner = &executionOwner{watch: watch}
	host.grant = "fixture"
	path := filepath.Join(t.TempDir(), "execution.sock")
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	client, err := net.DialUnix("unix", nil, listener.Addr().(*net.UnixAddr))
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	if err := client.SetDeadline(time.Now().Add(2 * time.Second)); err != nil {
		t.Fatal(err)
	}
	server, err := listener.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	if err := server.SetWriteDeadline(time.Now().Add(-time.Second)); err != nil {
		t.Fatal(err)
	}
	active := make(chan struct{}, 1)
	active <- struct{}{}
	go serveExecutionConnection(server, host, active, &executionTransportLog{last: make(map[string]time.Time)})
	if err := writeExecutionFrame(client, executionRequest{Action: "observe", Host: host.id, Grant: host.grant}); err != nil {
		t.Fatal(err)
	}
	waitUntil := time.Now().Add(time.Second)
	for {
		host.mu.Lock()
		waiting := host.observing
		host.mu.Unlock()
		if waiting {
			break
		}
		if time.Now().After(waitUntil) {
			t.Fatal("observer did not enter the long poll")
		}
		time.Sleep(time.Millisecond)
	}
	host.changed()
	var reply executionReply
	if err := readExecutionFrame(client, &reply); err != nil || reply.Error != "" || reply.Revision != 1 {
		t.Fatalf("observation did not write after its old deadline: %+v, %v", reply, err)
	}
}

func TestScopedExecutionAuthorityRecognizesPackagedJavaOwner(t *testing.T) {
	rawPID := os.Getenv("RESTUDIO_TEST_SCOPED_EXECUTION_PID")
	if rawPID == "" {
		t.Skip("requires a live packaged Java owner in a disposable scoped account")
	}
	pid, err := strconv.Atoi(rawPID)
	if err != nil || pid < 1 || pid == os.Getpid() {
		t.Fatal("fixture owner PID is invalid")
	}
	account, err := controllerAccount()
	if err != nil {
		t.Fatal(err)
	}
	authority, err := openScopedExecutionAuthority(account, os.Getenv("RESTUDIO_TEST_SCOPED_EXECUTION_SCOPE"))
	if err != nil {
		t.Fatal(err)
	}
	host, err := newExecutionHost(authority.prove, nil)
	if err != nil {
		t.Fatal(err)
	}
	originalGrant, _, _, err := host.admit(pid)
	if err != nil || originalGrant == "" {
		t.Fatalf("packaged owner admission failed: %v", err)
	}
	owner := host.owner
	defer func() { host.owner.close() }()
	if owner.start == nil || owner.scoped.active.State != "ACTIVE" || owner.scoped.active.Epoch != owner.epoch || owner.scoped.active.ServiceID != owner.service {
		t.Fatal("packaged owner's activation is incomplete")
	}
	if err := owner.scoped.current(pid); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := host.admit(os.Getpid()); err == nil {
		t.Fatal("unrelated native peer admitted")
	}
	t.Logf("verified %s PID %d kernel start %s v4 artifact %s ACTIVE epoch %s", authority.scope, pid, owner.watch.identity().Start,
		owner.scoped.selection.ArtifactHash, owner.epoch)
	if os.Getenv("RESTUDIO_TEST_SCOPED_EXECUTION_SUCCESSOR") == "1" {
		fmt.Println("SCOPED_EXECUTION_AWAITS_SUCCESSOR")
		var nextPID int
		if _, err := fmt.Fscan(os.Stdin, &nextPID); err != nil || nextPID == pid {
			t.Fatal("fixture successor PID is unavailable")
		}
		if ended, err := owner.watch.terminal(); err != nil || !ended || owner.scoped.current(pid) == nil {
			t.Fatal("original owner was not retired and revoked")
		}
		nextGrant, _, _, err := host.admit(nextPID)
		if err != nil || nextGrant == "" || nextGrant == originalGrant {
			t.Fatalf("packaged successor admission failed: %v", err)
		}
		next := host.owner
		if next.scoped.selection.ArtifactHash == owner.scoped.selection.ArtifactHash {
			t.Fatal("fixture did not select a different release")
		}
		t.Logf("verified exact scoped handoff to PID %d artifact %s ACTIVE epoch %s", nextPID, next.scoped.selection.ArtifactHash, next.epoch)
	}
}

func TestControllerExecutionHostAdoptsNativePTY(t *testing.T) {
	if socket := os.Getenv("RESTUDIO_TEST_EXECUTION_PEER"); socket != "" {
		if path := os.Getenv("RESTUDIO_TEST_EXECUTION_LOCK"); path != "" {
			fd, err := unix.Open(path, unix.O_RDWR|unix.O_CREAT|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0600)
			if err != nil {
				t.Fatal(err)
			}
			defer unix.Close(fd)
			region := unix.Flock_t{Type: unix.F_WRLCK, Whence: 0, Start: 0, Len: 1}
			if err := unix.FcntlFlock(uintptr(fd), unix.F_SETLK, &region); err != nil {
				t.Fatal(err)
			}
		}
		decoder, encoder := json.NewDecoder(os.Stdin), json.NewEncoder(os.Stdout)
		for {
			var request executionRequest
			if err := decoder.Decode(&request); err != nil {
				if err == io.EOF {
					return
				}
				t.Fatal(err)
			}
			conn, err := net.DialTimeout("unix", socket, time.Second)
			if err != nil {
				t.Fatal(err)
			}
			_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
			if err := writeExecutionFrame(conn, request); err != nil {
				t.Fatal(err)
			}
			var reply executionReply
			if err := readExecutionFrame(conn, &reply); err != nil {
				t.Fatal(err)
			}
			conn.Close()
			if err := encoder.Encode(reply); err != nil {
				t.Fatal(err)
			}
		}
	}
	jar := os.Getenv("RESTUDIO_TEST_EXECUTION_GUARD_JAR")
	if jar == "" {
		t.Skip("requires the packaged guarded JVM launcher")
	}
	if err := unix.Prctl(unix.PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = unix.Prctl(unix.PR_SET_CHILD_SUBREAPER, 0, 0, 0, 0) })
	root := t.TempDir()
	if err := os.Chmod(root, 0700); err != nil {
		t.Fatal(err)
	}
	instance := filepath.Join(root, "instance")
	if err := os.Mkdir(instance, 0700); err != nil {
		t.Fatal(err)
	}
	script := `import os, pathlib, socket, sys, threading, time
for name in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'):
    assert os.environ[name] == '-XX:RestudioFixtureOption=1'
assert not any(key.startswith('RESTUDIO_GUARDED_WORKLOAD_') for key in os.environ)
assert os.environ['LC_ALL'] == 'C.UTF-8'
s = socket.socket(); s.bind(('127.0.0.1', 0)); s.listen()
def held():
    c, _ = s.accept()
    with c, c.makefile('rb') as f:
        for i, line in enumerate(f, 1):
            if line == b'gap\n': print('OUT GAP', flush=True)
            if line == b'slow\n': print('OUT DURING PROOF', flush=True)
            c.sendall(str(i).encode() + b' ' + line)
threading.Thread(target=held, daemon=True).start()
pathlib.Path('listener').write_text(str(s.getsockname()[1]))
print('OUT READY', flush=True)
for line in sys.stdin:
    if line.strip() == 'stop': break
    if line.strip() == 'burst': print('B'*300000, flush=True); continue
    if line.strip() == 'split':
        if os.fork() == 0:
            os.setpgid(0, 0)
            for fd in (0, 1, 2): os.close(fd)
            pathlib.Path('descendant').write_text(str(os.getpid()) + '\n')
            deadline = time.monotonic() + 12
            while not pathlib.Path('release-descendant').exists() and time.monotonic() < deadline: time.sleep(0.03)
            os._exit(0)
        continue
    size = os.get_terminal_size()
    print('OUT ' + line.strip() + ' ' + str(size.lines) + 'x' + str(size.columns), flush=True)
`
	python, err := exec.LookPath("python3")
	if err != nil {
		t.Fatal(err)
	}
	java, err := exec.LookPath("java")
	if err != nil {
		t.Fatal(err)
	}
	var stat unix.Statx_t
	if err := unix.Statx(unix.AT_FDCWD, instance, 0, unix.STATX_BASIC_STATS|unix.STATX_BTIME, &stat); err != nil {
		t.Fatal(err)
	}
	witness := fmt.Sprintf("%d:%d/%d:%d:%d:%d:%d:%d", stat.Dev_major, stat.Dev_minor, stat.Dev_major, stat.Dev_minor, stat.Ino, stat.Btime.Sec, stat.Btime.Nsec, stat.Mode&unix.S_IFMT)
	type peer struct {
		command *exec.Cmd
		call    func(executionRequest) executionReply
	}
	socket := filepath.Join(root, "host.sock")
	if len(socket) > 100 {
		short, err := os.MkdirTemp("", "exhost-")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = os.RemoveAll(short) })
		socket = filepath.Join(short, "host.sock")
	}
	spawn := func(lock string) peer {
		command := exec.Command(os.Args[0], "-test.run=^TestControllerExecutionHostAdoptsNativePTY$")
		command.Env = append(os.Environ(), "RESTUDIO_TEST_EXECUTION_PEER="+socket, "RESTUDIO_TEST_EXECUTION_LOCK="+lock)
		input, err := command.StdinPipe()
		if err != nil {
			t.Fatal(err)
		}
		output, err := command.StdoutPipe()
		if err != nil {
			t.Fatal(err)
		}
		command.Stderr = os.Stderr
		if err := command.Start(); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = command.Process.Kill(); _ = command.Wait() })
		writer, reader := json.NewEncoder(input), json.NewDecoder(output)
		return peer{command, func(request executionRequest) executionReply {
			t.Helper()
			if err := writer.Encode(request); err != nil {
				t.Fatal(err)
			}
			var reply executionReply
			if err := reader.Decode(&reply); err != nil {
				t.Fatal(err)
			}
			return reply
		}}
	}
	first, second := spawn(filepath.Join(root, "service.lock")), spawn("")
	var slow atomic.Bool
	entered, release := make(chan struct{}), make(chan struct{})
	unblock := sync.OnceFunc(func() { close(release) })
	t.Cleanup(unblock)
	config := executionLauncherConfig{directory: root, requests: root, java: java, classpath: jar, env: []string{"PATH=/usr/bin:/bin"}, current: func() error { return nil }}
	host, err := newExecutionHost(func(pid int) (*executionOwner, error) {
		epoch := "first"
		if pid == second.command.Process.Pid {
			if slow.Load() {
				close(entered)
				<-release
			}
			epoch = "second"
		} else if pid != first.command.Process.Pid {
			return nil, errors.New("disposable peer is unknown")
		}
		watch, err := observeControllerProcess(int64(pid))
		if err != nil {
			return nil, err
		}
		return &executionOwner{service: "same", epoch: epoch, watch: watch}, nil
	}, config.start)
	if err != nil {
		t.Fatal(err)
	}
	finished := make(chan error, 1)
	host.bootstrap = strings.Repeat("a", 64)
	go func() { finished <- serveExecutionHost(socket, host) }()
	wait := func(predicate func() bool) {
		t.Helper()
		until := time.Now().Add(5 * time.Second)
		for time.Now().Before(until) {
			if predicate() {
				return
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatal("native execution evidence did not arrive")
	}
	wait(func() bool { _, err := os.Lstat(socket); return err == nil })
	proof := first.call(executionRequest{Action: "grant"})
	if proof.Error != "" || proof.Grant == "" || proof.Bootstrap != host.bootstrap || second.call(executionRequest{Action: "grant"}).Error == "" {
		t.Fatal("native execution grant was not exclusive")
	}
	operation := "e5273ed0-6487-4b5b-8ff7-b8c324c18c64"
	request := executionRequest{Host: proof.Host, Grant: proof.Grant, ProcessID: "fixture:pty", Generation: 4}
	checked := func(peer peer, value executionRequest) executionReply {
		t.Helper()
		reply := peer.call(value)
		if reply.Error != "" {
			t.Fatal(reply.Error)
		}
		return reply
	}
	start := request
	start.Action, start.OperationID, start.Rows, start.Columns = "start", operation, 24, 80
	start.Start = &executionSpec{Directory: instance, Witness: witness, Command: []string{python, "-u", "-c", script},
		Env: map[string]string{"JAVA_TOOL_OPTIONS": "-XX:RestudioFixtureOption=1",
			"JDK_JAVA_OPTIONS": "-XX:RestudioFixtureOption=1", "_JAVA_OPTIONS": "-XX:RestudioFixtureOption=1"}}
	provisional := checked(first, start).Process
	if provisional.Phase != executionProvisional || provisional.Released {
		t.Fatal("guarded start was released before its journal acknowledgement")
	}
	changed := start
	changed.Rows = 25
	if first.call(changed).Error == "" {
		t.Fatal("changed guarded start reused the original receipt")
	}
	t.Cleanup(func() {
		if elapsed, err := executionProcessStart(provisional.PID); err == nil && elapsed == provisional.Start {
			_ = unix.Kill(provisional.PID, unix.SIGKILL)
		}
	})
	wait(func() bool {
		raw, _ := os.ReadFile(provisional.Ready)
		probe := request
		probe.Action, probe.Limit = "read", executionReplayLimit
		if reply := checked(first, probe); reply.Process.Exit != nil {
			t.Fatalf("native guard exited %d before readiness: %q, witness %s", *reply.Process.Exit, reply.Data, witness)
		}
		return string(raw) == strconv.Itoa(provisional.PID)
	})
	listener := filepath.Join(instance, "listener")
	if _, err := os.Stat(listener); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("workload executed before the guarded release")
	}
	ack := request
	ack.Action, ack.OperationID = "release", "784ab83c-a62f-4138-b13a-031de5af2276"
	if first.call(ack).Error == "" {
		t.Fatal("different operation released the original guard")
	}
	ack.OperationID = operation
	identity := checked(first, ack).Process
	if !identity.Released || identity.Phase != executionReleased || identity.PID != provisional.PID || identity.Start != provisional.Start {
		t.Fatal("release acknowledgement did not retain original guard identity")
	}
	if retried := checked(first, ack).Process; *retried != *identity {
		t.Fatal("release retry changed the original acknowledgement")
	}
	park := executionRequest{Action: "park-empty", Host: proof.Host, Grant: proof.Grant}
	if first.call(park).Error != "Execution Host Still Owns Processes" {
		t.Fatal("occupied execution host allowed retirement")
	}
	wait(func() bool { _, err := os.Stat(listener); return err == nil })
	port, err := os.ReadFile(listener)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialTimeout("tcp", "127.0.0.1:"+string(port), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	lines := bufio.NewReader(conn)
	held := func(payload, expected string) {
		t.Helper()
		_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
		if _, err := io.WriteString(conn, payload+"\n"); err != nil {
			t.Fatal(err)
		}
		if raw, err := lines.ReadString('\n'); err != nil || raw != expected+"\n" {
			t.Fatalf("held connection reply %q: %v", raw, err)
		}
	}
	read := request
	read.Action, read.Limit = "read", executionReplayLimit
	wait(func() bool {
		reply := checked(first, read)
		read.After = reply.Cursor
		return bytes.Contains(reply.Data, []byte("OUT READY"))
	})
	held("before", "1 before")
	observer := request
	observer.Action, observer.After = "observe", host.revision.Load()
	observed := make(chan executionReply, 1)
	go func() { observed <- host.handle(first.command.Process.Pid, observer) }()
	wait(func() bool {
		host.mu.Lock()
		defer host.mu.Unlock()
		return host.observing
	})
	slow.Store(true)
	stalled := make(chan executionReply, 1)
	go func() { stalled <- second.call(executionRequest{Action: "grant"}) }()
	select {
	case <-entered:
	case <-time.After(time.Second):
		t.Fatal("prospective grant did not reach the slow verifier")
	}
	if reply := first.call(executionRequest{Action: "grant"}); reply.Error != "Execution Grant Verification Is Pending" {
		t.Fatal("another prospective grant occupied the blocked verifier")
	}
	held("slow", "2 slow")
	select {
	case update := <-observed:
		if update.Error != "" || update.Revision <= observer.After {
			t.Fatalf("event-driven output returned no new revision: %+v", update)
		}
	case <-time.After(time.Second):
		t.Fatal("native output did not wake the observer during blocked grant proof")
	}
	wait(func() bool {
		reply := checked(first, read)
		read.After = reply.Cursor
		return bytes.Contains(reply.Data, []byte("OUT DURING PROOF"))
	})
	slow.Store(false)
	unblock()
	if reply := <-stalled; reply.Error == "" {
		t.Fatal("prospective grant displaced the live owner")
	}
	verifyScopedRevocation(t, root, host, first.command.Process.Pid, request, first.call)
	if err := first.command.Process.Kill(); err != nil {
		t.Fatal(err)
	}
	_ = first.command.Wait()
	held("gap", "3 gap")
	secondProof := checked(second, executionRequest{Action: "grant"})
	if secondProof.Host != proof.Host || secondProof.Grant == proof.Grant || second.call(request).Error == "" {
		t.Fatal("old execution grant survived its controller")
	}
	request.Grant, read.Grant = secondProof.Grant, secondProof.Grant
	wait(func() bool { return bytes.Contains(checked(second, read).Data, []byte("OUT GAP")) })
	status := request
	status.Action = "status"
	adopted := checked(second, status).Process
	actualStart, err := executionProcessStart(adopted.PID)
	if err != nil || *adopted != *identity || actualStart != identity.Start {
		t.Fatalf("original workload identity changed: %v", err)
	}
	resize := request
	resize.Action, resize.Rows, resize.Columns = "resize", 47, 111
	checked(second, resize)
	input := request
	input.Action, input.Sequence, input.OperationID, input.Input = "input", 1, "14cf9695-ad40-4b32-8ac5-d9cf212784cd", []byte("adopted\n")
	checked(second, input)
	checked(second, input)
	mutated := input
	mutated.Input = []byte("different\n")
	if second.call(mutated).Error == "" {
		t.Fatal("changed input reused the original receipt")
	}
	wait(func() bool { return bytes.Count(checked(second, read).Data, []byte("OUT adopted 47x111")) == 1 })
	held("after", "4 after")
	input.Sequence, input.OperationID, input.Input = 2, "d638849e-0b5a-47c6-a320-8e697b624ab5", []byte("burst\n")
	checked(second, input)
	wait(func() bool {
		reply := checked(second, read)
		return reply.Gap && reply.Next-reply.First == executionSpoolLimit && len(reply.Data) == executionReplayLimit
	})
	input.Sequence, input.OperationID, input.Input = 3, "98efcf72-2a02-4914-bc46-4d69acf5649b", []byte("split\n")
	checked(second, input)
	descendantFile := filepath.Join(instance, "descendant")
	releaseDescendant := filepath.Join(instance, "release-descendant")
	t.Cleanup(func() { _ = os.WriteFile(releaseDescendant, nil, 0600) })
	descendant := 0
	wait(func() bool {
		raw, err := os.ReadFile(descendantFile)
		if err != nil || !bytes.HasSuffix(raw, []byte("\n")) {
			return false
		}
		descendant, err = strconv.Atoi(strings.TrimSpace(string(raw)))
		return err == nil && descendant > 0
	})
	session, sidErr := unix.Getsid(descendant)
	group, groupErr := unix.Getpgid(descendant)
	if sidErr != nil || groupErr != nil || session != identity.Session || group == identity.Session {
		t.Fatal("fixture descendant does not occupy a different group in the original session")
	}
	input.Sequence, input.OperationID, input.Input = 4, "5f78ce7e-f05f-4fbe-938a-b4500c090fc7", []byte("stop\n")
	checked(second, input)
	wait(func() bool {
		leader, err := readExecutionProc(identity.PID)
		return err == nil && leader.dead() && leader.session == identity.Session
	})
	status.Action, status.OperationID = "forget", operation
	member, err := readExecutionProc(descendant)
	if err != nil || member.session != identity.Session || member.dead() || second.call(status).Error == "" {
		t.Fatal("live descendant in another process group did not block Forget")
	}
	stop := request
	stop.Action, stop.OperationID = "terminate", operation
	if stopped := checked(second, stop).Process; !stopped.StopRequested {
		t.Fatal("same-session force was not accepted")
	}
	wait(func() bool {
		pid, err := unix.Wait4(descendant, nil, unix.WNOHANG, nil)
		if err != nil {
			t.Fatal(err)
		}
		return pid == descendant
	})
	status.Action = "status"
	wait(func() bool {
		terminal := checked(second, status).Process
		return terminal.Exit != nil && *terminal.Exit == 0 && terminal.Phase == executionTerminal && terminal.Released
	})
	status.Action, status.OperationID = "forget", operation
	checked(second, status)
	checked(second, status)
	if _, err := os.Lstat(identity.Ready); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("terminal forget left original guarded readiness marker")
	}
	park.Grant = status.Grant
	checked(second, park)
	select {
	case err := <-finished:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("empty execution host did not retire")
	}
}

func verifyScopedRevocation(t *testing.T, root string, host *executionHost, pid int, request executionRequest, call func(executionRequest) executionReply) {
	t.Helper()
	authority := &scopedExecutionAuthority{runtime: root, install: root}
	if err := authority.pinRequests(); err != nil {
		t.Fatal(err)
	}
	defer authority.requests.Close()
	grant, err := authority.openLock(pid)
	if err != nil {
		t.Fatal(err)
	}
	defer grant.lock.Close()
	selected := filepath.Join(root, "selected.json")
	if err := writeControllerJSON(root, "selected.json", map[string]string{"fixture": "selected"}); err != nil {
		t.Fatal(err)
	}
	stamp, err := controllerFileIdentity(selected)
	if err != nil {
		t.Fatal(err)
	}
	grant.selection = &scopedExecutionSelection{Artifact: selected, Java: selected, artifactID: stamp, javaID: stamp, stamp: stamp}
	if err := writeControllerJSON(root, "retirement.json", map[string]string{"state": "ACTIVE"}); err != nil {
		t.Fatal(err)
	}
	grant.retirement, err = controllerFileIdentity(filepath.Join(root, "retirement.json"))
	if err != nil {
		t.Fatal(err)
	}
	host.mu.Lock()
	host.owner.scoped = grant
	host.mu.Unlock()
	defer func() {
		host.mu.Lock()
		host.owner.scoped = nil
		host.mu.Unlock()
	}()
	request.Action = "list"
	if reply := call(request); reply.Error != "" || len(reply.Processes) != 1 {
		t.Fatalf("active scoped owner cannot list work: %s", reply.Error)
	}
	guardPath := authority.requests.Name()
	oldGuardPath := guardPath + "-original"
	if err := os.Rename(guardPath, oldGuardPath); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(guardPath, 0700); err != nil {
		t.Fatal(err)
	}
	if reply := call(request); reply.Error != "Scoped Execution Guard Directory Changed" {
		t.Fatal("replaced guard directory retained authority")
	}
	if err := os.Remove(guardPath); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(oldGuardPath, guardPath); err != nil {
		t.Fatal(err)
	}
	if err := writeControllerJSON(root, "retirement.json", map[string]string{"state": "SETTLED"}); err != nil {
		t.Fatal(err)
	}
	if err := host.owner.watch.current(); err != nil {
		t.Fatal("fixture peer exited before revocation")
	}
	request.Limit = executionReplayLimit
	for _, operation := range []string{"read", "status", "list"} {
		request.Action = operation
		if reply := call(request); reply.Error != "Scoped Execution Authority Changed" {
			t.Fatalf("retired live scoped owner can still %s: %s", operation, reply.Error)
		}
	}
}

func TestExecutionHostFencesRejectedStartAndProvesAbsentReservations(t *testing.T) {
	var startCalls atomic.Int32
	var allowStart atomic.Bool
	host, err := newExecutionHost(func(pid int) (*executionOwner, error) {
		watch, err := observeControllerProcess(int64(pid))
		if err != nil {
			return nil, err
		}
		return &executionOwner{service: "svc", epoch: "epoch-1", watch: watch}, nil
	}, func(request executionRequest) (*executionProcess, error) {
		startCalls.Add(1)
		if !allowStart.Load() {
			return nil, errors.New("Working Directory Does Not Exist")
		}
		return &executionProcess{
			status: executionStatus{
				ProcessID:   request.ProcessID,
				Generation:  request.Generation,
				OperationID: request.OperationID,
				PID:         os.Getpid(),
				Start:       "fixture-start",
				Session:     os.Getpid(),
				Phase:       executionReleased,
				Released:    true,
				NextInput:   1,
			},
			release: func() (bool, error) { return true, nil },
			forget:  func() error { return nil },
		}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if host.owner != nil {
			host.owner.close()
		}
	}()
	pid := os.Getpid()
	grantReply := host.handle(pid, executionRequest{Action: "grant"})
	if grantReply.Error != "" || grantReply.Grant == "" {
		t.Fatalf("grant failed: %+v", grantReply)
	}
	op1, err := controllerUUID()
	if err != nil {
		t.Fatal(err)
	}
	op2, err := controllerUUID()
	if err != nil {
		t.Fatal(err)
	}
	op3, err := controllerUUID()
	if err != nil {
		t.Fatal(err)
	}
	spec := &executionSpec{Directory: t.TempDir(), Witness: "w", Command: []string{"/bin/true"}}
	rejected := host.handle(pid, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op1, Start: spec,
	})
	if !rejected.Rejected || rejected.Error != "Working Directory Does Not Exist" || startCalls.Load() != 1 {
		t.Fatalf("expected fenced pre-creation rejection: %+v calls=%d", rejected, startCalls.Load())
	}
	allowStart.Store(true)
	duplicate := host.handle(pid, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op1, Start: spec,
	})
	if !duplicate.Rejected || duplicate.Error != "Working Directory Does Not Exist" || startCalls.Load() != 1 {
		t.Fatalf("fenced rejected operation must not execute on retry: %+v calls=%d", duplicate, startCalls.Load())
	}
	status := host.handle(pid, executionRequest{
		Action: "status", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op1,
	})
	if !status.Rejected || status.Error != "Working Directory Does Not Exist" {
		t.Fatalf("status did not report recorded rejection: %+v", status)
	}
	absent := host.handle(pid, executionRequest{
		Action: "reject-absent", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op2,
	})
	if absent.Error != "" || !absent.Rejected || absent.Process != nil {
		t.Fatalf("reject-absent did not fence unadmitted operation: %+v", absent)
	}
	late := host.handle(pid, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op2, Start: spec,
	})
	if !late.Rejected || startCalls.Load() != 1 {
		t.Fatalf("late start after reject-absent executed unexpectedly: %+v calls=%d", late, startCalls.Load())
	}
	admitted := host.handle(pid, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 2, OperationID: op3, Start: spec,
	})
	if admitted.Error != "" || admitted.Rejected || admitted.Process == nil || startCalls.Load() != 2 {
		t.Fatalf("fresh operation above rejected floor should succeed: %+v calls=%d", admitted, startCalls.Load())
	}
}

type fixtureProcessWatch struct {
	info  controllerProcessIdentity
	ended atomic.Bool
}

func (watch *fixtureProcessWatch) identity() controllerProcessIdentity { return watch.info }
func (watch *fixtureProcessWatch) current() error {
	if watch.ended.Load() {
		return errors.New("Fixture Owner Exited")
	}
	return nil
}
func (watch *fixtureProcessWatch) terminal() (bool, error) { return watch.ended.Load(), nil }
func (watch *fixtureProcessWatch) terminate() error {
	watch.ended.Store(true)
	return nil
}
func (watch *fixtureProcessWatch) close() {}

func TestExecutionHostReportsGenerationFloorsAcrossOwnerHandoff(t *testing.T) {
	firstPID := 10001
	secondPID := 10002
	firstWatch := &fixtureProcessWatch{info: controllerProcessIdentity{
		Kind: "PROCESS_CONTROLLER", PID: int64(firstPID), AccountID: "uid:1000",
		Start: "boot:1", Executable: "/usr/bin/java", ExecutableIdentity: "exec-1",
		CommandSHA256: strings.Repeat("a", 64),
	}}
	secondWatch := &fixtureProcessWatch{info: controllerProcessIdentity{
		Kind: "PROCESS_CONTROLLER", PID: int64(secondPID), AccountID: "uid:1000",
		Start: "boot:2", Executable: "/usr/bin/java", ExecutableIdentity: "exec-2",
		CommandSHA256: strings.Repeat("b", 64),
	}}
	exitZero := 0
	host, err := newExecutionHost(func(pid int) (*executionOwner, error) {
		if pid == firstPID {
			return &executionOwner{service: "same-service", epoch: "epoch-1", watch: firstWatch}, nil
		}
		if pid == secondPID {
			return &executionOwner{service: "same-service", epoch: "epoch-2", watch: secondWatch}, nil
		}
		return nil, errors.New("Unknown Fixture Peer")
	}, func(request executionRequest) (*executionProcess, error) {
		status := executionStatus{
			ProcessID:   request.ProcessID,
			Generation:  request.Generation,
			OperationID: request.OperationID,
			PID:         secondPID,
			Start:       "fixture-start",
			Session:     secondPID,
			Phase:       executionReleased,
			Released:    true,
			NextInput:   1,
		}
		if request.ProcessID == "remotely-server:a" {
			status.Phase = executionTerminal
			status.Exit = &exitZero
		}
		return &executionProcess{
			status:  status,
			release: func() (bool, error) { return true, nil },
			forget:  func() error { return nil },
		}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if host.owner != nil {
			host.owner.close()
		}
	}()
	grant1 := host.handle(firstPID, executionRequest{Action: "grant"})
	if grant1.Error != "" {
		t.Fatalf("first grant failed: %+v", grant1)
	}
	spec := &executionSpec{Directory: t.TempDir(), Witness: "w", Command: []string{"/bin/true"}}
	opA, _ := controllerUUID()
	opB, _ := controllerUUID()
	if reply := host.handle(firstPID, executionRequest{
		Action: "start", Host: host.id, Grant: grant1.Grant,
		ProcessID: "remotely-server:a", Generation: 2, OperationID: opA, Start: spec,
	}); reply.Error != "" {
		t.Fatalf("start A failed: %+v", reply)
	}
	if reply := host.handle(firstPID, executionRequest{
		Action: "forget", Host: host.id, Grant: grant1.Grant,
		ProcessID: "remotely-server:a", Generation: 2, OperationID: opA,
	}); reply.Error != "" {
		t.Fatalf("forget A failed: %+v", reply)
	}
	if reply := host.handle(firstPID, executionRequest{
		Action: "start", Host: host.id, Grant: grant1.Grant,
		ProcessID: "remotely-server:b", Generation: 3, OperationID: opB, Start: spec,
	}); reply.Error != "" {
		t.Fatalf("start B failed: %+v", reply)
	}
	listed := host.handle(firstPID, executionRequest{Action: "list", Host: host.id, Grant: grant1.Grant})
	if listed.Error != "" || listed.GenerationFloors["remotely-server:a"] != 2 || listed.GenerationFloors["remotely-server:b"] != 3 {
		t.Fatalf("list did not report both forgotten and active floors: %+v", listed)
	}
	firstWatch.ended.Store(true)
	grant2 := host.handle(secondPID, executionRequest{Action: "grant"})
	if grant2.Error != "" || grant2.GenerationFloors["remotely-server:a"] != 2 || grant2.GenerationFloors["remotely-server:b"] != 3 {
		t.Fatalf("handoff grant lost stopped server generation floor: %+v", grant2)
	}
	opReused, _ := controllerUUID()
	reused := host.handle(secondPID, executionRequest{
		Action: "start", Host: host.id, Grant: grant2.Grant,
		ProcessID: "remotely-server:a", Generation: 1, OperationID: opReused, Start: spec,
	})
	if !reused.Rejected {
		t.Fatalf("expected reused generation 1 to be fenced-rejected: %+v", reused)
	}
	opNext, _ := controllerUUID()
	next := host.handle(secondPID, executionRequest{
		Action: "start", Host: host.id, Grant: grant2.Grant,
		ProcessID: "remotely-server:a", Generation: 3, OperationID: opNext, Start: spec,
	})
	if next.Error != "" || next.Process == nil || next.Process.Generation != 3 {
		t.Fatalf("next generation above floor should succeed: %+v", next)
	}
}

func TestExecutionProcVisibleSupportsNamespacesHidepidAndStackedProc(t *testing.T) {
	nestedStatus := []byte("Name:\tRemotelyAgent\nPid:\t17\nNSpid:\t42100\t17\n")
	stackedHidepid := []byte(strings.Join([]string{
		"25 1 0:21 / /proc rw,nosuid,nodev,noexec,relatime - proc proc rw",
		"88 25 0:42 / /proc rw,nosuid,nodev,noexec,relatime - proc proc rw,hidepid=2",
	}, "\n"))
	if !executionProcVisibleData(nestedStatus, stackedHidepid, 17) {
		t.Fatal("nested NSpid with stacked hidepid=2 /proc mount should be accepted")
	}
	invisibleMount := []byte("25 1 0:21 / /proc rw,relatime - proc proc rw,hidepid=invisible\n")
	if !executionProcVisibleData(nestedStatus, invisibleMount, 17) {
		t.Fatal("hidepid=invisible /proc mount should be accepted")
	}
	overriddenMount := []byte(strings.Join([]string{
		"25 1 0:21 / /proc rw,relatime - proc proc rw",
		"88 25 0:42 / /proc rw,relatime - tmpfs tmpfs rw",
	}, "\n"))
	if executionProcVisibleData(nestedStatus, overriddenMount, 17) {
		t.Fatal("non-proc final /proc mount must be rejected")
	}
	if executionProcVisibleData(nestedStatus, stackedHidepid, 42100) {
		t.Fatal("outer namespace PID must not match innermost self PID")
	}
	innerStat := []byte("17 (RemotelyAgent) S 1 17 17 0 -1 4194304 0 0 0 0 0 0 0 0 20 0 4 0 98765 0 0\n")
	outerStat := []byte("42100 (RemotelyAgent) S 1 42100 42100 0 -1 4194304 0 0 0 0 0 0 0 0 20 0 4 0 98765 0 0\n")
	otherStartStat := []byte("17 (RemotelyAgent) S 1 17 17 0 -1 4194304 0 0 0 0 0 0 0 0 20 0 4 0 55555 0 0\n")
	if !executionProcSelfMatches(innerStat, innerStat, 17) {
		t.Fatal("matching inner /proc/self/stat and /proc/<pid>/stat should succeed")
	}
	if executionProcSelfMatches(outerStat, innerStat, 17) {
		t.Fatal("ancestor-mounted /proc reporting outer PID in /proc/self/stat must be rejected")
	}
	if executionProcSelfMatches(innerStat, otherStartStat, 17) {
		t.Fatal("mismatched /proc/self/stat vs /proc/<pid>/stat start ticks must be rejected")
	}
	if !executionProcVisible() {
		t.Fatal("live host executionProcVisible() should succeed")
	}
}

func TestRejectAbsentFloorSurvivesRejectionMapEviction(t *testing.T) {
	ownerPID := 20001
	watch := &fixtureProcessWatch{info: controllerProcessIdentity{
		Kind: "PROCESS_CONTROLLER", PID: int64(ownerPID), AccountID: "uid:1000",
		Start: "boot:1", Executable: "/usr/bin/java", ExecutableIdentity: "exec-1",
		CommandSHA256: strings.Repeat("a", 64),
	}}
	var startCalls atomic.Int32
	host, err := newExecutionHost(func(pid int) (*executionOwner, error) {
		return &executionOwner{service: "svc", epoch: "epoch-1", watch: watch}, nil
	}, func(request executionRequest) (*executionProcess, error) {
		startCalls.Add(1)
		return &executionProcess{
			status: executionStatus{
				ProcessID:   request.ProcessID,
				Generation:  request.Generation,
				OperationID: request.OperationID,
				PID:         ownerPID,
				Start:       "fixture-start",
				Session:     ownerPID,
				Phase:       executionReleased,
				Released:    true,
				NextInput:   1,
			},
			release: func() (bool, error) { return true, nil },
			forget:  func() error { return nil },
		}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	grantReply := host.handle(ownerPID, executionRequest{Action: "grant"})
	if grantReply.Error != "" {
		t.Fatalf("grant failed: %+v", grantReply)
	}
	op1, _ := controllerUUID()
	absent := host.handle(ownerPID, executionRequest{
		Action: "reject-absent", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op1,
	})
	if absent.Error != "" || !absent.Rejected {
		t.Fatalf("reject-absent failed: %+v", absent)
	}
	for i := 0; i < executionRejectedLimit+20; i++ {
		floodOp, _ := controllerUUID()
		_ = host.handle(ownerPID, executionRequest{
			Action: "reject-absent", Host: host.id, Grant: grantReply.Grant,
			ProcessID: "remotely-server:beta", Generation: uint64(i + 1), OperationID: floodOp,
		})
	}
	spec := &executionSpec{Directory: t.TempDir(), Witness: "w", Command: []string{"/bin/true"}}
	late := host.handle(ownerPID, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 1, OperationID: op1, Start: spec,
	})
	if !late.Rejected || startCalls.Load() != 0 {
		t.Fatalf("delayed start for fenced generation must stay rejected after eviction: %+v calls=%d", late, startCalls.Load())
	}
	listed := host.handle(ownerPID, executionRequest{Action: "list", Host: host.id, Grant: grantReply.Grant})
	if listed.GenerationFloors["remotely-server:alpha"] != 1 {
		t.Fatalf("expected generation floor 1 for fenced process: %+v", listed.GenerationFloors)
	}
	op2, _ := controllerUUID()
	next := host.handle(ownerPID, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 2, OperationID: op2, Start: spec,
	})
	if next.Error != "" || next.Process == nil || next.Process.Generation != 2 || startCalls.Load() != 1 {
		t.Fatalf("next generation after fenced floor should succeed: %+v calls=%d", next, startCalls.Load())
	}
	op3, _ := controllerUUID()
	rejectedWhileActive := host.handle(ownerPID, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 3, OperationID: op3, Start: spec,
	})
	if !rejectedWhileActive.Rejected {
		t.Fatalf("start for gen 3 while gen 2 is active must be rejected: %+v", rejectedWhileActive)
	}
	for i := 0; i < executionRejectedLimit+20; i++ {
		floodOp, _ := controllerUUID()
		_ = host.handle(ownerPID, executionRequest{
			Action: "reject-absent", Host: host.id, Grant: grantReply.Grant,
			ProcessID: "remotely-server:beta", Generation: uint64(executionRejectedLimit + 50 + i), OperationID: floodOp,
		})
	}
	exitZero := 0
	host.mu.Lock()
	host.process["remotely-server:alpha"].status.Phase = executionTerminal
	host.process["remotely-server:alpha"].status.Exit = &exitZero
	host.mu.Unlock()
	if reply := host.handle(ownerPID, executionRequest{
		Action: "forget", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 2, OperationID: op2,
	}); reply.Error != "" {
		t.Fatalf("forget gen 2 failed: %+v", reply)
	}
	afterForget := host.handle(ownerPID, executionRequest{Action: "list", Host: host.id, Grant: grantReply.Grant})
	if afterForget.GenerationFloors["remotely-server:alpha"] != 3 {
		t.Fatalf("expected active-time rejected floor 3 to survive forget: %+v", afterForget.GenerationFloors)
	}
	lateGen3 := host.handle(ownerPID, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 3, OperationID: op3, Start: spec,
	})
	if !lateGen3.Rejected || startCalls.Load() != 1 {
		t.Fatalf("delayed start for gen 3 must stay rejected after eviction and forget: %+v calls=%d", lateGen3, startCalls.Load())
	}
	op4, _ := controllerUUID()
	gen4 := host.handle(ownerPID, executionRequest{
		Action: "start", Host: host.id, Grant: grantReply.Grant,
		ProcessID: "remotely-server:alpha", Generation: 4, OperationID: op4, Start: spec,
	})
	if gen4.Error != "" || gen4.Process == nil || gen4.Process.Generation != 4 || startCalls.Load() != 2 {
		t.Fatalf("gen 4 above rejected floor 3 should succeed: %+v calls=%d", gen4, startCalls.Load())
	}
}
