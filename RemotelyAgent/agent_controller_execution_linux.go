package main

import (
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
	"time"

	"github.com/creack/pty"
	"golang.org/x/sys/unix"
)

const executionLauncher = "restudio.rebase.process.ManagedProcessUnixLauncherMain"

func init() { controllerExecutionHostCommand = runControllerExecutionHost }

func runControllerExecutionHost(args []string) error {
	if len(args) == 1 && args[0] == "--capability" {
		fmt.Println("restudio-controller-execution-host/1")
		return nil
	}
	if len(args) != 0 {
		if len(args) != 2 || args[0] != "--scope" {
			return errors.New("Execution Host Scope Is Invalid")
		}
		return runScopedExecutionHost(args[1])
	}
	account, err := controllerAccount()
	if err != nil {
		return err
	}
	root := filepath.Join(account.LocatorDirectory, "installation")
	layout, err := readControllerAccountLayout(root)
	if err != nil {
		return err
	}
	selected, err := readControllerSelection(root)
	if err != nil {
		return err
	}
	if !selected.claims() {
		return errors.New("Execution Host Requires A Claim-Capable Native Selection")
	}
	boot, err := os.Executable()
	if err != nil {
		return err
	}
	release := filepath.Join(root, "releases", selected.ManifestSHA256)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), selected.ManifestSHA256)
	if err != nil {
		return err
	}
	if manifest.ReleaseID != selected.ReleaseID || manifest.BuildID != selected.BuildID {
		return errors.New("Execution Host Release Does Not Match Its Selection")
	}
	if err := verifyControllerFile(boot, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes); err != nil {
		return err
	}
	classpath := controllerClasspath(release, manifest)
	stamps := make(map[string]string)
	for _, path := range append(strings.Split(classpath, ":"), selected.JavaPath) {
		stamp, err := controllerFileIdentity(path)
		if err != nil {
			return err
		}
		stamps[path] = stamp
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return err
	}
	if err := verifyControllerFile(selected.JavaPath, selected.JavaSHA256, selected.JavaBytes); err != nil {
		return err
	}
	currentArtifacts := func() error {
		for path, expected := range stamps {
			stamp, err := controllerFileIdentity(path)
			if err != nil || stamp != expected {
				return errors.New("Execution Launcher Artifact Changed")
			}
		}
		return nil
	}
	if err := currentArtifacts(); err != nil {
		return err
	}
	prove := func(pid int) (*executionOwner, error) {
		currentLayout, err := readControllerAccountLayout(root)
		if err != nil || *currentLayout != *layout {
			return nil, errors.New("Execution Host Account Layout Changed")
		}
		current, err := readControllerSelection(root)
		if err != nil {
			return nil, err
		}
		if err := requireControllerSelectionFloor(selected, current); err != nil {
			return nil, err
		}
		discovery, err := readControllerDiscovery(layout.RuntimePath)
		if err != nil || discovery.PID != int64(pid) {
			return nil, errors.New("Execution Peer Is Not The Discovered Controller")
		}
		watch, err := observeControllerProcess(int64(pid))
		if err != nil {
			return nil, err
		}
		admitted := false
		defer func() {
			if !admitted {
				watch.close()
			}
		}()
		identity := watch.identity()
		if identity.Kind != "PROCESS_CONTROLLER" || identity.AccountID != account.ID || identity.RuntimePath != layout.RuntimePath ||
			identity.LaunchID != current.LaunchID || identity.Executable != current.JavaPath || identity.ExecutableIdentity != stamps[current.JavaPath] {
			return nil, errors.New("Execution Peer Native Identity Does Not Match Its Selection")
		}
		info, err := inspectInstalledController(discovery)
		if err != nil {
			return nil, err
		}
		if err := requireControllerActiveSelection(layout.RuntimePath, current, discovery, info); err != nil {
			return nil, err
		}
		receipt, err := requireControllerBrokerReceipt(root, current)
		if err != nil {
			return nil, err
		}
		if err := verifyControllerHostBroker(root, receipt, discovery); err != nil {
			return nil, err
		}
		if err := watch.current(); err != nil {
			return nil, err
		}
		again, err := readControllerSelection(root)
		if err != nil || !sameControllerActivationSelection(current, again) {
			return nil, errors.New("Execution Peer Selection Changed During Admission")
		}
		admitted = true
		return &executionOwner{service: info.ServiceID, epoch: info.Epoch, watch: watch}, nil
	}
	if err := detachExecutionHost(); err != nil {
		return err
	}
	unlock, err := controllerFileLockWait(filepath.Join(root, "execution.lock"), false)
	if err != nil {
		return err
	}
	defer unlock()
	requests := filepath.Join(layout.RuntimePath, "execution")
	if err := controllerPrivateDirectory(requests); err != nil {
		return err
	}
	env, err := controllerHostEnvironment(selected.JavaPath)
	if err != nil {
		return err
	}
	if library := controllerJavaLibraryPath(root, selected.JavaPath); library != "" {
		env = append(env, "LD_LIBRARY_PATH="+library)
	}
	config := executionLauncherConfig{directory: layout.RuntimePath, requests: requests, java: selected.JavaPath, classpath: classpath, env: env, current: currentArtifacts}
	host, err := newExecutionHost(prove, config.start)
	if err != nil {
		return err
	}
	return serveExecutionHost(filepath.Join(root, "execution.sock"), host)
}

func detachExecutionHost() error {
	if sid, err := unix.Getsid(0); err != nil || sid != os.Getpid() {
		if _, err := unix.Setsid(); err != nil {
			return errors.New("Execution Host Could Not Leave The Controller Session")
		}
	}
	return nil
}

func serveExecutionHost(path string, host *executionHost) error {
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0600 {
			return errors.New("Execution Socket Path Is Not A Private Socket")
		}
		if err := os.Remove(path); err != nil {
			return err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return err
	}
	defer listener.Close()
	if err := os.Chmod(path, 0600); err != nil {
		return err
	}
	active := make(chan struct{}, 16)
	for {
		if host.park() {
			return nil
		}
		if err := listener.SetDeadline(time.Now().Add(time.Second)); err != nil {
			return err
		}
		conn, err := listener.AcceptUnix()
		if err != nil {
			var timeout net.Error
			if !errors.As(err, &timeout) || !timeout.Timeout() {
				return err
			}
			continue
		}
		select {
		case active <- struct{}{}:
			go func() {
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(15 * time.Second))
				peer, err := executionPeer(conn)
				var request executionRequest
				if err != nil || readExecutionFrame(conn, &request) != nil {
					<-active
					return
				}
				if request.Action == "observe" {
					<-active
					_ = writeExecutionFrame(conn, host.handle(peer, request))
					return
				}
				defer func() { <-active }()
				_ = writeExecutionFrame(conn, host.handle(peer, request))
			}()
		default:
			conn.Close()
		}
	}
}

func executionPeer(conn *net.UnixConn) (int, error) {
	raw, err := conn.SyscallConn()
	if err != nil {
		return 0, err
	}
	var credentials *unix.Ucred
	var query error
	if err := raw.Control(func(fd uintptr) {
		credentials, query = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
	}); err != nil {
		return 0, err
	}
	if query != nil || credentials.Uid != uint32(os.Geteuid()) || credentials.Pid < 1 {
		return 0, errors.New("Execution Socket Peer Is Not The Account Owner")
	}
	return int(credentials.Pid), nil
}

type executionLauncherConfig struct {
	directory string
	requests  string
	java      string
	classpath string
	env       []string
	current   func() error
}

func (config executionLauncherConfig) start(request executionRequest) (*executionProcess, error) {
	spec := request.Start
	if !validExecutionSize(request.Rows, request.Columns) || !filepath.IsAbs(spec.Directory) || filepath.Clean(spec.Directory) != spec.Directory ||
		strings.ContainsAny(spec.Directory, "\x00\r\n") || spec.Witness == "" || len(spec.Witness) > 1024 || strings.ContainsAny(spec.Witness, "\x00\r\n") ||
		len(spec.Command) < 1 || len(spec.Command) > 4096 || spec.Command[0] == "" {
		return nil, errors.New("Guarded Execution Start Is Invalid")
	}
	for _, argument := range spec.Command {
		if strings.ContainsRune(argument, 0) {
			return nil, errors.New("Guarded Execution Argument Is Invalid")
		}
	}
	env := append(append([]string(nil), config.env...), "LANG=C.UTF-8", "LC_ALL=C.UTF-8", "TERM=xterm-256color")
	for name, value := range spec.Env {
		if name == "" || strings.HasPrefix(name, "LD_") || name == "JAVA_TOOL_OPTIONS" || name == "JDK_JAVA_OPTIONS" || name == "_JAVA_OPTIONS" || name == "LC_ALL" ||
			strings.ContainsAny(name, "=\x00") || strings.ContainsRune(value, 0) {
			return nil, errors.New("Guarded Execution Environment Is Invalid")
		}
		env = append(env, name+"="+value)
	}
	ready := filepath.Join(config.requests, request.OperationID+".cwd")
	release := filepath.Join(config.requests, request.OperationID+".release")
	if err := config.current(); err != nil {
		return nil, err
	}
	guard, err := newExecutionGuard(config.requests, request.OperationID)
	if err != nil {
		return nil, err
	}
	if err := config.current(); err != nil {
		return nil, err
	}
	arguments := []string{"-Xms16m", "-XX:+UseSerialGC", "-XX:CICompilerCount=2", "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=" + config.requests, "-cp", config.classpath, executionLauncher,
		"--restudio-native-working-directory", spec.Directory, spec.Witness, ready, release}
	command := exec.Command(config.java, append(arguments, spec.Command...)...)
	command.Dir, command.Env = config.directory, env
	return startExecutionPTY(command, request, ready, release, guard)
}

type executionGuard struct {
	directory string
	stat      unix.Stat_t
	ready     string
	release   string
	published *unix.Stat_t
}

func newExecutionGuard(directory, operation string) (*executionGuard, error) {
	guard := &executionGuard{directory: directory, ready: operation + ".cwd", release: operation + ".release"}
	if err := unix.Lstat(directory, &guard.stat); err != nil {
		return nil, err
	}
	fd, err := guard.open()
	if err != nil {
		return nil, err
	}
	defer unix.Close(fd)
	for _, name := range []string{guard.ready, guard.release} {
		if err := unix.Fstatat(fd, name, new(unix.Stat_t), unix.AT_SYMLINK_NOFOLLOW); !errors.Is(err, unix.ENOENT) {
			return nil, errors.New("Original Guarded Start Has Unsettled Release Evidence")
		}
	}
	return guard, nil
}

func (guard *executionGuard) open() (int, error) {
	fd, err := unix.Open(guard.directory, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return -1, err
	}
	var actual unix.Stat_t
	if err := unix.Fstat(fd, &actual); err != nil || actual.Dev != guard.stat.Dev || actual.Ino != guard.stat.Ino ||
		actual.Uid != uint32(os.Geteuid()) || actual.Mode&0077 != 0 {
		_ = unix.Close(fd)
		return -1, errors.New("Original Execution Guard Directory Changed")
	}
	return fd, nil
}

func (guard *executionGuard) admitted(fd, pid int) (bool, error) {
	handle, err := unix.Openat(fd, guard.ready, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if errors.Is(err, unix.ENOENT) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	file := os.NewFile(uintptr(handle), guard.ready)
	defer file.Close()
	var stat unix.Stat_t
	if err := unix.Fstat(handle, &stat); err != nil || stat.Mode&unix.S_IFMT != unix.S_IFREG || stat.Nlink != 1 || stat.Uid != uint32(os.Geteuid()) || stat.Size > 20 {
		return false, errors.New("Execution Guard Readiness Evidence Is Invalid")
	}
	raw, err := io.ReadAll(io.LimitReader(file, 21))
	if err != nil {
		return false, err
	}
	if len(raw) == 0 {
		return false, nil
	}
	if string(raw) != strconv.Itoa(pid) {
		return false, errors.New("Execution Guard Readiness Identity Changed")
	}
	return true, nil
}

func (guard *executionGuard) dispatch(pid int, start string) (bool, error) {
	fd, err := guard.open()
	if err != nil {
		return false, err
	}
	defer unix.Close(fd)
	ready, err := guard.admitted(fd, pid)
	if err != nil || !ready {
		return false, err
	}
	if actual, err := executionProcessStart(pid); err != nil || actual != start {
		return false, errors.New("Original Execution Guard Is No Longer Live")
	}
	release, err := unix.Openat(fd, guard.release, unix.O_WRONLY|unix.O_CREAT|unix.O_EXCL|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0600)
	if err != nil {
		return false, errors.New("Original Execution Release Could Not Be Published")
	}
	var identity unix.Stat_t
	if err := unix.Fstat(release, &identity); err == nil {
		guard.published = &identity
	}
	_ = unix.Close(release)
	return true, nil
}

func (guard *executionGuard) forget(pid int) error {
	fd, err := guard.open()
	if err != nil {
		return err
	}
	defer unix.Close(fd)
	if guard.published != nil {
		var published unix.Stat_t
		err := unix.Fstatat(fd, guard.release, &published, unix.AT_SYMLINK_NOFOLLOW)
		if err == nil {
			if published.Dev != guard.published.Dev || published.Ino != guard.published.Ino ||
				published.Uid != uint32(os.Geteuid()) || published.Nlink != 1 || published.Size != 0 ||
				published.Mode&unix.S_IFMT != unix.S_IFREG || published.Mode&0077 != 0 {
				return errors.New("Execution Release Evidence Changed")
			}
			err = unix.Unlinkat(fd, guard.release, 0)
		}
		if err != nil && !errors.Is(err, unix.ENOENT) {
			return err
		}
	}
	ready, err := guard.admitted(fd, pid)
	if err != nil || !ready {
		return err
	}
	return unix.Unlinkat(fd, guard.ready, 0)
}

func startExecutionPTY(command *exec.Cmd, request executionRequest, ready, release string, guard *executionGuard) (*executionProcess, error) {
	terminal, err := pty.StartWithSize(command, &pty.Winsize{Rows: request.Rows, Cols: request.Columns})
	if err != nil {
		return nil, err
	}
	admitted := false
	defer func() {
		if !admitted {
			_ = command.Process.Kill()
			_ = terminal.Close()
			_ = command.Wait()
		}
	}()
	pid := command.Process.Pid
	sid, err := unix.Getsid(pid)
	if err != nil || sid != pid {
		return nil, errors.New("Guarded Workload Session Could Not Be Proved")
	}
	start, err := executionProcessStart(pid)
	if err != nil {
		return nil, err
	}
	fd := int(terminal.Fd())
	if err := unix.SetNonblock(fd, true); err != nil {
		return nil, err
	}
	process := &executionProcess{status: executionStatus{ProcessID: request.ProcessID, Generation: request.Generation, OperationID: request.OperationID,
		PID: pid, Start: start, Session: sid, Ready: ready, Release: release, Phase: executionProvisional, NextInput: 1}}
	ended := make(chan struct{})
	var native sync.Mutex
	process.release = func() (bool, error) { return guard.dispatch(pid, start) }
	process.forget = func() error { return guard.forget(pid) }
	process.terminate = func() { go terminateExecutionSession(pid, start, ended, &native) }
	process.write = func(input []byte) error {
		if n, err := unix.Write(fd, input); err != nil || n != len(input) {
			return io.ErrShortWrite
		}
		return nil
	}
	process.resize = func(rows, columns uint16) error {
		return unix.IoctlSetWinsize(fd, unix.TIOCSWINSZ, &unix.Winsize{Row: rows, Col: columns})
	}
	admitted = true
	go process.drainPTY(command, terminal, fd, ended, &native)
	return process, nil
}

func (process *executionProcess) drainPTY(command *exec.Cmd, terminal *os.File, fd int, ended chan struct{}, native *sync.Mutex) {
	var buffer [8192]byte
	for {
		ready := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN}}
		if _, err := unix.Poll(ready, -1); err != nil {
			if errors.Is(err, unix.EINTR) {
				continue
			}
			break
		}
		n, err := unix.Read(fd, buffer[:])
		if n > 0 {
			process.append(buffer[:n])
		}
		if errors.Is(err, unix.EAGAIN) || errors.Is(err, unix.EINTR) {
			continue
		}
		if n == 0 || err != nil {
			break
		}
	}
	pid := command.Process.Pid
	retry := 100 * time.Millisecond
	for {
		err := unix.Waitid(unix.P_PID, pid, new(unix.Siginfo), unix.WEXITED|unix.WNOWAIT, nil)
		if err == nil && executionSessionEmpty(pid, process.status.Start) {
			break
		}
		if !errors.Is(err, unix.EINTR) {
			time.Sleep(retry)
			retry = min(retry*2, 5*time.Second)
		}
	}
	native.Lock()
	_ = command.Wait()
	close(ended)
	native.Unlock()
	process.mu.Lock()
	defer process.mu.Unlock()
	terminal.Close()
	if command.ProcessState == nil {
		process.write = func([]byte) error { return os.ErrClosed }
		process.resize = func(uint16, uint16) error { return os.ErrClosed }
		return
	}
	code := command.ProcessState.ExitCode()
	process.status.Exit = &code
	process.status.Phase = executionTerminal
	if process.changed != nil {
		process.changed()
	}
}

func terminateExecutionSession(pid int, start string, ended <-chan struct{}, native *sync.Mutex) {
	delay := 100 * time.Millisecond
	for {
		native.Lock()
		select {
		case <-ended:
			native.Unlock()
			return
		default:
		}
		killExecutionMember(pid, pid, start)
		if proc, err := os.Open("/proc"); err == nil {
			for {
				names, err := proc.Readdirnames(128)
				for _, name := range names {
					if member, err := strconv.Atoi(name); err == nil && member > 0 && member != pid {
						stat, err := readExecutionProc(member)
						if err == nil && stat.session == pid && !stat.dead() {
							killExecutionMember(member, pid, start)
						}
					}
				}
				if err != nil {
					break
				}
			}
			_ = proc.Close()
		}
		native.Unlock()
		timer := time.NewTimer(delay)
		select {
		case <-ended:
			timer.Stop()
			return
		case <-timer.C:
		}
		delay = min(delay*2, 5*time.Second)
	}
}

func killExecutionMember(member, leader int, start string) {
	_, ticks, valid := strings.Cut(start, ":")
	if !valid {
		return
	}
	fd, err := unix.PidfdOpen(member, 0)
	if err != nil {
		return
	}
	defer unix.Close(fd)
	owner, ownerErr := readExecutionProc(leader)
	candidate, err := readExecutionProc(member)
	if ownerErr == nil && owner.session == leader && owner.start == ticks && err == nil && candidate.session == leader && !candidate.dead() {
		_ = unix.PidfdSendSignal(fd, unix.SIGKILL, nil, 0)
	}
}

func executionProcessStart(pid int) (string, error) {
	boot, err := readControllerBytes("/proc/sys/kernel/random/boot_id", 64)
	if err != nil || !controllerActivationPattern.MatchString(strings.TrimSpace(string(boot))) {
		return "", errors.New("Execution Kernel Boot Identity Is Invalid")
	}
	stat, err := readExecutionProc(pid)
	if err != nil {
		return "", err
	}
	if stat.dead() {
		return "", errors.New("Execution Kernel Process Is Not Live")
	}
	return fmt.Sprintf("%s:%s", strings.TrimSpace(string(boot)), stat.start), nil
}

type executionProc struct {
	state   string
	session int
	threads int
	start   string
}

func (stat executionProc) dead() bool {
	return stat.threads == 1 && (stat.state == "Z" || stat.state == "X")
}

func readExecutionProc(pid int) (executionProc, error) {
	name := strconv.Itoa(pid)
	raw, err := readControllerBytes(filepath.Join("/proc", name, "stat"), 65536)
	if err != nil {
		return executionProc{}, err
	}
	stat := string(raw)
	open, close := strings.IndexByte(stat, '('), strings.LastIndexByte(stat, ')')
	if open < 1 || close <= open || strings.TrimSpace(stat[:open]) != name {
		return executionProc{}, errors.New("Execution Kernel Process Record Is Invalid")
	}
	fields := strings.Fields(stat[close+1:])
	if len(fields) < 20 || len(fields[0]) != 1 {
		return executionProc{}, errors.New("Execution Kernel Process Record Is Incomplete")
	}
	session, sessionErr := strconv.Atoi(fields[3])
	threads, threadsErr := strconv.Atoi(fields[17])
	_, startErr := strconv.ParseUint(fields[19], 10, 64)
	if sessionErr != nil || threadsErr != nil || startErr != nil || session < 0 || threads < 1 {
		return executionProc{}, errors.New("Execution Kernel Process Session Is Invalid")
	}
	return executionProc{state: fields[0], session: session, threads: threads, start: fields[19]}, nil
}

func executionSessionEmpty(pid int, start string) bool {
	_, ticks, valid := strings.Cut(start, ":")
	leader, err := readExecutionProc(pid)
	if !valid || err != nil || leader.session != pid || leader.start != ticks || !leader.dead() || !executionProcVisible() {
		return false
	}
	forks, err := executionForkCount()
	if err != nil {
		return false
	}
	proc, err := os.Open("/proc")
	if err != nil {
		return false
	}
	defer proc.Close()
	for {
		names, err := proc.Readdirnames(128)
		if err != nil && err != io.EOF {
			return false
		}
		for _, name := range names {
			candidate, err := strconv.Atoi(name)
			if err != nil || candidate < 1 || candidate == pid {
				continue
			}
			member, err := readExecutionProc(candidate)
			if err != nil || member.session == pid && !member.dead() {
				return false
			}
		}
		if err == io.EOF {
			break
		}
	}
	after, err := executionForkCount()
	return err == nil && after == forks
}

func executionProcVisible() bool {
	process, err := readControllerBytes("/proc/self/status", 65536)
	if err != nil {
		return false
	}
	_, namespace, found := strings.Cut(string(process), "\nNSpid:")
	if !found {
		return false
	}
	namespace, _, _ = strings.Cut(namespace, "\n")
	if strings.TrimSpace(namespace) != strconv.Itoa(os.Getpid()) {
		return false
	}
	mounts, err := readControllerBytes("/proc/self/mountinfo", 1<<20)
	if err != nil {
		return false
	}
	proc := false
	for _, line := range strings.Split(string(mounts), "\n") {
		left, right, valid := strings.Cut(line, " - ")
		fields, filesystem := strings.Fields(left), strings.Fields(right)
		if !valid || len(fields) < 6 || fields[4] != "/proc" {
			continue
		}
		if proc || fields[3] != "/" || len(filesystem) != 3 || filesystem[0] != "proc" {
			return false
		}
		for _, option := range strings.Split(fields[5]+","+filesystem[2], ",") {
			if strings.HasPrefix(option, "hidepid=") && option != "hidepid=0" && option != "hidepid=off" {
				return false
			}
		}
		proc = true
	}
	return proc
}

func executionForkCount() (uint64, error) {
	stat, err := readControllerBytes("/proc/stat", 1<<20)
	if err != nil {
		return 0, err
	}
	_, processes, valid := strings.Cut(string(stat), "\nprocesses ")
	if !valid {
		return 0, errors.New("Execution Kernel Fork Counter Is Unavailable")
	}
	processes, _, _ = strings.Cut(processes, "\n")
	return strconv.ParseUint(processes, 10, 64)
}
