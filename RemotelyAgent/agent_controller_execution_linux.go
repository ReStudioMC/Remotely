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
	if handled, err := controllerSSHExecutionCommand(args); handled {
		return err
	}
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
	host.bootstrap = manifest.Bootstrap.SHA256
	return serveExecutionHost(filepath.Join(root, "execution.sock"), host)
}

func controllerSSHExecutionImage(identity controllerProcessIdentity) bool {
	stamp, err := controllerFileIdentity(identity.Executable)
	return err == nil && stamp == identity.ExecutableIdentity
}

func startControllerSSHExecution(root, bootstrap string) error {
	if err := controllerSecurePath("/usr/bin/systemd-run", false); err != nil {
		return err
	}
	environment, err := controllerHostEnvironment("/usr/bin/systemctl")
	if err != nil {
		return err
	}
	_, err = runControllerHostWithEnvironment("/usr/bin/systemd-run", environment, "--user", "--quiet", "--collect",
		"--unit="+controllerStartupName(root)+"-execution.service", "--property=Type=exec", "--property=UMask=0077",
		"--property=UnsetEnvironment=LD_PRELOAD LD_LIBRARY_PATH JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS",
		"--working-directory="+root, "--", bootstrap, "controller-execution-host", "--ssh-host")
	return err
}

func detachExecutionHost() error {
	if sid, err := unix.Getsid(0); err != nil || sid != os.Getpid() {
		if _, err := unix.Setsid(); err != nil {
			return errors.New("Execution Host Could Not Leave The Controller Session")
		}
	}
	return nil
}

func listenExecutionSocket(path string) (*net.UnixListener, error) {
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0600 {
			return nil, errors.New("Execution Socket Path Is Not A Private Socket")
		}
		if err := os.Remove(path); err != nil {
			return nil, err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return nil, err
	}

	if err := os.Chmod(path, 0600); err != nil {
		listener.Close()
		return nil, err
	}
	return listener, nil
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

func (config executionLauncherConfig) startExecutionPTY(command *exec.Cmd, request executionRequest, ready, release string, guard *executionGuard) (*executionProcess, error) {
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
	if !valid || !executionProcVisible() {
		return false
	}
	for pass := 0; pass < 2; pass++ {
		leader, err := readExecutionProc(pid)
		if err != nil || leader.session != pid || leader.start != ticks || !leader.dead() {
			return false
		}
		if !executionSessionScanEmpty(pid) {
			return false
		}
	}
	leader, err := readExecutionProc(pid)
	return err == nil && leader.session == pid && leader.start == ticks && leader.dead()
}

func executionSessionScanEmpty(pid int) bool {
	proc, err := os.Open("/proc")
	if err != nil {
		return false
	}
	defer proc.Close()
	selfUID := os.Geteuid()
	for {
		names, err := proc.Readdirnames(128)
		if err != nil && err != io.EOF {
			return false
		}
		for _, name := range names {
			candidate, convErr := strconv.Atoi(name)
			if convErr != nil || candidate < 1 || candidate == pid {
				continue
			}
			member, statErr := readExecutionProc(candidate)
			if statErr != nil {
				if errors.Is(statErr, os.ErrNotExist) || errors.Is(statErr, unix.ENOENT) || errors.Is(statErr, unix.ESRCH) {
					continue
				}
				if errors.Is(statErr, os.ErrPermission) || errors.Is(statErr, unix.EACCES) || errors.Is(statErr, unix.EPERM) {
					if executionForeignProcDir(candidate, selfUID) {
						continue
					}
				}
				return false
			}
			if member.session == pid && !member.dead() {
				return false
			}
		}
		if err == io.EOF {
			break
		}
	}
	return true
}

func executionForeignProcDir(pid, selfUID int) bool {
	var stat unix.Stat_t
	err := unix.Stat(filepath.Join("/proc", strconv.Itoa(pid)), &stat)
	if err != nil {
		return errors.Is(err, unix.ENOENT) || errors.Is(err, unix.ESRCH)
	}
	return int(stat.Uid) != selfUID
}

func executionProcVisible() bool {
	selfPID := os.Getpid()
	process, err := readControllerBytes("/proc/self/status", 65536)
	if err != nil {
		return false
	}
	mounts, err := readControllerBytes("/proc/self/mountinfo", 1<<20)
	if err != nil {
		return false
	}
	if !executionProcVisibleData(process, mounts, selfPID) {
		return false
	}
	selfStat, err := readControllerBytes("/proc/self/stat", 65536)
	if err != nil {
		return false
	}
	pidStat, err := readControllerBytes(filepath.Join("/proc", strconv.Itoa(selfPID), "stat"), 65536)
	if err != nil {
		return false
	}
	return executionProcSelfMatches(selfStat, pidStat, selfPID)
}

func executionProcSelfMatches(selfStat, pidStat []byte, selfPID int) bool {
	expected := strconv.Itoa(selfPID)
	selfOpen, selfClose := strings.IndexByte(string(selfStat), '('), strings.LastIndexByte(string(selfStat), ')')
	pidOpen, pidClose := strings.IndexByte(string(pidStat), '('), strings.LastIndexByte(string(pidStat), ')')
	if selfOpen < 1 || selfClose <= selfOpen || pidOpen < 1 || pidClose <= pidOpen {
		return false
	}
	if strings.TrimSpace(string(selfStat[:selfOpen])) != expected || strings.TrimSpace(string(pidStat[:pidOpen])) != expected {
		return false
	}
	if string(selfStat[selfOpen:selfClose+1]) != string(pidStat[pidOpen:pidClose+1]) {
		return false
	}
	selfFields := strings.Fields(string(selfStat[selfClose+1:]))
	pidFields := strings.Fields(string(pidStat[pidClose+1:]))
	if len(selfFields) < 20 || len(pidFields) < 20 {
		return false
	}
	if _, err := strconv.ParseUint(selfFields[19], 10, 64); err != nil {
		return false
	}
	return selfFields[19] == pidFields[19]
}

func executionProcVisibleData(statusBytes, mountinfoBytes []byte, selfPID int) bool {
	_, namespace, found := strings.Cut(string(statusBytes), "\nNSpid:")
	if !found {
		return false
	}
	namespace, _, _ = strings.Cut(namespace, "\n")
	nsFields := strings.Fields(namespace)
	if len(nsFields) == 0 || nsFields[len(nsFields)-1] != strconv.Itoa(selfPID) {
		return false
	}
	foundProc := false
	lastProcValid := false
	for _, line := range strings.Split(string(mountinfoBytes), "\n") {
		left, right, valid := strings.Cut(line, " - ")
		fields, filesystem := strings.Fields(left), strings.Fields(right)
		if !valid || len(fields) < 6 || fields[4] != "/proc" {
			continue
		}
		foundProc = true
		lastProcValid = fields[3] == "/" && len(filesystem) >= 3 && filesystem[0] == "proc"
	}
	return foundProc && lastProcValid
}
