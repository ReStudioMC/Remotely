package main

import (
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

func listenExecutionSocket(path string) (*net.UnixListener, error) {
	if err := scopedPrivatePath(filepath.Dir(path), true); err != nil {
		return nil, err
	}
	info, err := os.Lstat(path)
	if err == nil {
		if info.Mode()&os.ModeSocket == 0 {
			return nil, errors.New("Execution Socket Path Is Not A Unix Socket")
		}
		if err = os.Remove(path); err != nil {
			return nil, err
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	return net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
}

func executionPeer(conn *net.UnixConn) (int, error) {
	raw, err := conn.SyscallConn()
	if err != nil {
		return 0, err
	}
	var pid, n uint32
	var query error
	const getPeerPID = 0x58000100
	err = raw.Control(func(fd uintptr) {
		query = windows.WSAIoctl(windows.Handle(fd), getPeerPID, nil, 0, (*byte)(unsafe.Pointer(&pid)), 4, &n, nil, 0)
	})
	if err != nil {
		return 0, err
	}
	if query != nil {
		return 0, query
	}
	if pid == 0 || (n != 0 && n != 4) {
		return 0, errors.New("Windows Execution Peer Identity Is Unavailable")
	}
	return int(pid), nil
}

type executionGuard struct {
	directory, ready, release string
	parent                    os.FileInfo
	published                 os.FileInfo
}

func newExecutionGuard(directory, operation string) (*executionGuard, error) {
	parent, err := os.Lstat(directory)
	if err != nil {
		return nil, err
	}
	g := &executionGuard{directory: directory, parent: parent, ready: filepath.Join(directory, operation+".cwd"), release: filepath.Join(directory, operation+".release")}
	if err := g.current(); err != nil {
		return nil, err
	}
	for _, path := range []string{g.ready, g.release} {
		if _, err = os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
			return nil, errors.New("Original Guarded Start Has Unsettled Release Evidence")
		}
	}
	return g, nil
}

func (g *executionGuard) current() error {
	info, err := os.Lstat(g.directory)
	if err != nil || !info.IsDir() || !os.SameFile(info, g.parent) {
		return errors.New("Original Windows Execution Guard Directory Changed")
	}
	return nil
}

func (g *executionGuard) admission(pid int) (os.FileInfo, error) {
	info, err := os.Lstat(g.ready)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() > 20 {
		return nil, errors.New("Windows Guard Readiness Evidence Is Invalid")
	}
	proof, err := controllerWindowsObjectAccess(g.ready, false, false, true)
	if err != nil {
		if errors.Is(err, windows.ERROR_SHARING_VIOLATION) {
			return nil, nil
		}
		return nil, err
	}
	defer proof.close()
	if err := controllerWindowsPrivateAccess(proof.handle(), controllerCurrentAccountID(), false, false); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(g.ready, 20)
	if err != nil {
		return nil, err
	}
	if len(raw) == 0 {
		return nil, nil
	}
	if string(raw) != strconv.Itoa(pid) {
		return nil, errors.New("Original Windows Guard Identity Changed")
	}
	return info, nil
}

func (g *executionGuard) dispatch(h windows.Handle, pid int) (bool, error) {
	if err := g.current(); err != nil {
		return false, err
	}
	ready, err := g.admission(pid)
	if err != nil || ready == nil {
		return false, err
	}
	state, err := windows.WaitForSingleObject(h, 0)
	if err != nil || state != uint32(windows.WAIT_TIMEOUT) {
		return false, errors.New("Original Windows Guard Has Ended")
	}
	f, err := os.OpenFile(g.release, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return false, err
	}
	g.published, err = f.Stat()
	closed := f.Close()
	return err == nil && closed == nil, errors.Join(err, closed)
}

func (g *executionGuard) forget(pid int) error {
	if err := g.current(); err != nil {
		return err
	}
	if g.published != nil {
		info, err := os.Lstat(g.release)
		if err == nil {
			if !os.SameFile(g.published, info) || info.Size() != 0 {
				return errors.New("Windows Guard Release Identity Changed")
			}
			if err := os.Remove(g.release); err != nil {
				return err
			}
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	info, err := g.admission(pid)
	if err != nil || info == nil {
		return err
	}
	return os.Remove(g.ready)
}

type windowsExecutionConsole struct {
	library       *conptyLibrary
	hpc           windows.Handle
	size          windows.Coord
	input, output *os.File
	job           *agentProcessJob
	native        sync.Mutex
	writeGate     chan struct{}
}

func newExecutionConsole(size windows.Coord, library *conptyLibrary) (*windowsExecutionConsole, error) {
	job, err := newAgentProcessJob()
	if err != nil {
		return nil, err
	}
	c := &windowsExecutionConsole{job: job, library: library, size: size, writeGate: make(chan struct{}, 1)}
	var input, output windows.Handle
	var inWrite, outRead windows.Handle
	if err = windows.CreatePipe(&input, &inWrite, nil, 0); err != nil {
		job.close()
		return nil, err
	}
	defer windows.CloseHandle(input)
	c.input = os.NewFile(uintptr(inWrite), "ConPTY input")
	if err = windows.CreatePipe(&outRead, &output, nil, 0); err != nil {
		c.close()
		return nil, err
	}
	defer windows.CloseHandle(output)
	c.output = os.NewFile(uintptr(outRead), "ConPTY output")
	if err = library.open(size, input, output, &c.hpc); err != nil {
		c.output.Close()
		c.close()
		return nil, err
	}
	return c, nil
}

func (c *windowsExecutionConsole) close() {
	c.native.Lock()
	console := c.hpc
	c.hpc = 0
	c.native.Unlock()
	c.job.close()
	if console != 0 {
		c.library.close.Call(uintptr(console))
	}
	if c.input != nil {
		c.input.Close()
	}
}

func (c *windowsExecutionConsole) waitEmpty() {
	var accounting struct {
		UserTime, KernelTime, PeriodUserTime, PeriodKernelTime int64
		PageFaults, Processes, Active, Terminated              uint32
	}
	delay := 50 * time.Millisecond
	for {
		err := windows.QueryInformationJobObject(c.job.handle, windows.JobObjectBasicAccountingInformation, uintptr(unsafe.Pointer(&accounting)), uint32(unsafe.Sizeof(accounting)), nil)
		if err == nil && accounting.Active == 0 {
			return
		}
		time.Sleep(delay)
		delay = min(delay*2, 2*time.Second)
	}
}

func (c *windowsExecutionConsole) write(data []byte) error {
	select {
	case c.writeGate <- struct{}{}:
	default:
		return errors.New("Windows Console Input Is Still Pending")
	}
	done := make(chan error, 1)
	go func() {
		count, err := c.input.Write(data)
		if err == nil && count != len(data) {
			err = io.ErrShortWrite
		}
		<-c.writeGate
		done <- err
	}()
	timer := time.NewTimer(time.Second)
	defer timer.Stop()
	select {
	case err := <-done:
		return err
	case <-timer.C:
		return errors.New("Windows Console Input Delivery Is Uncertain")
	}
}

func (c *windowsExecutionConsole) resize(rows, columns uint16) error {
	c.native.Lock()
	defer c.native.Unlock()
	if c.hpc == 0 {
		return os.ErrClosed
	}
	size := windows.Coord{X: int16(columns), Y: int16(rows)}
	if c.size == size {
		return nil
	}
	if err := c.library.setSize(c.hpc, size); err != nil {
		return err
	}
	c.size = size
	return nil
}

func executionWindowsEnvironment(command *exec.Cmd) ([]uint16, error) {
	values := command.Environ()
	sort.SliceStable(values, func(i, j int) bool { return strings.ToUpper(values[i]) < strings.ToUpper(values[j]) })
	var block []uint16
	for _, value := range values {
		units, err := windows.UTF16FromString(value)
		if err != nil {
			return nil, err
		}
		block = append(block, units...)
	}
	return append(block, 0), nil
}

func (c *windowsExecutionConsole) launch(command *exec.Cmd) (*windows.ProcessInformation, error) {
	image, err := windows.UTF16PtrFromString(command.Path)
	if err != nil {
		return nil, err
	}
	line, err := windows.UTF16FromString(windows.ComposeCommandLine(command.Args))
	if err != nil || len(line) > 32767 {
		return nil, errors.New("Windows Guard Command Exceeds The CreateProcess Limit")
	}
	cwd, err := windows.UTF16PtrFromString(command.Dir)
	if err != nil {
		return nil, err
	}
	env, err := executionWindowsEnvironment(command)
	if err != nil {
		return nil, err
	}
	attrs, err := windows.NewProcThreadAttributeList(1)
	if err != nil {
		return nil, err
	}
	defer attrs.Delete()
	if err = attrs.Update(windows.PROC_THREAD_ATTRIBUTE_PSEUDOCONSOLE, unsafe.Pointer(uintptr(c.hpc)), unsafe.Sizeof(c.hpc)); err != nil {
		return nil, err
	}
	si := windows.StartupInfoEx{ProcThreadAttributeList: attrs.List()}
	si.Cb = uint32(unsafe.Sizeof(si))
	si.Flags = windows.STARTF_USESTDHANDLES
	var child windows.ProcessInformation
	flags := uint32(windows.CREATE_SUSPENDED | windows.CREATE_UNICODE_ENVIRONMENT | windows.EXTENDED_STARTUPINFO_PRESENT)
	err = windows.CreateProcess(image, &line[0], nil, nil, false, flags, &env[0], cwd, &si.StartupInfo, &child)
	if err != nil {
		return nil, err
	}
	if err = windows.AssignProcessToJobObject(c.job.handle, child.Process); err != nil {
		windows.TerminateProcess(child.Process, 125)
		windows.WaitForSingleObject(child.Process, windows.INFINITE)
		windows.CloseHandle(child.Process)
		windows.CloseHandle(child.Thread)
		return nil, err
	}
	return &child, nil
}

var executionWindowsNonce = sync.OnceValues(controllerUUID)

func (config executionLauncherConfig) startExecutionPTY(command *exec.Cmd, request executionRequest, ready, release string, guard *executionGuard) (*executionProcess, error) {
	nonce, err := executionWindowsNonce()
	if err != nil {
		return nil, err
	}
	library, err := config.conpty()
	if err != nil {
		return nil, err
	}
	c, err := newExecutionConsole(windows.Coord{X: int16(request.Columns), Y: int16(request.Rows)}, library)
	if err != nil {
		return nil, err
	}
	p := &executionProcess{}
	drained := make(chan struct{})
	go func() {
		defer close(drained)
		defer c.output.Close()
		var buffer [8192]byte
		for {
			n, err := c.output.Read(buffer[:])
			if n > 0 {
				p.append(buffer[:n])
			}
			if err != nil {
				return
			}
		}
	}()
	child, err := c.launch(command)
	if err != nil {
		c.close()
		<-drained
		return nil, err
	}
	defer windows.CloseHandle(child.Thread)
	var creation, exit, kernel, user windows.Filetime
	err = windows.GetProcessTimes(child.Process, &creation, &exit, &kernel, &user)
	if err == nil {
		_, err = windows.ResumeThread(child.Thread)
	}
	if err != nil {
		c.close()
		windows.CloseHandle(child.Process)
		<-drained
		return nil, err
	}
	pid := int(child.ProcessId)
	ticks := uint64(creation.HighDateTime)<<32 | uint64(creation.LowDateTime)
	p.status = executionStatus{ProcessID: request.ProcessID, Generation: request.Generation, OperationID: request.OperationID, PID: pid, Session: pid, Start: fmt.Sprintf("%s:%d", nonce, ticks), Ready: ready, Release: release, Phase: executionProvisional, NextInput: 1}
	p.release = func() (bool, error) { return guard.dispatch(child.Process, pid) }
	p.forget = func() error { return guard.forget(pid) }
	p.terminate = func() { _ = c.job.terminate(1) }
	p.write = c.write
	p.resize = c.resize
	go func() {
		defer windows.CloseHandle(child.Process)
		_, err := windows.WaitForSingleObject(child.Process, windows.INFINITE)
		var code uint32
		if err == nil {
			err = windows.GetExitCodeProcess(child.Process, &code)
		}
		if err != nil {
			code = 1
		}
		c.waitEmpty()
		c.close()
		<-drained
		p.mu.Lock()
		defer p.mu.Unlock()
		result := int(int32(code))
		p.status.Phase = executionTerminal
		p.status.Exit = &result
		if p.changed != nil {
			p.changed()
		}
	}()
	return p, nil
}
