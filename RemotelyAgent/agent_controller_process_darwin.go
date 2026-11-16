package main

import (
	"encoding/binary"
	"errors"
	"fmt"
	"os"
	"strings"
	"runtime"
	"unsafe"

	"golang.org/x/sys/unix"
)

type controllerDarwinProcess struct {
	value controllerProcessIdentity
	queue int
	ended bool
	version uint32
}

func controllerDarwinProcessIdentity(pid int64) (controllerProcessIdentity, error) {
	empty := controllerProcessIdentity{}
	process, err := unix.SysctlKinfoProc("kern.proc.pid", int(pid))
	if err != nil {
		return empty, err
	}
	if int64(process.Proc.P_pid) != pid || process.Eproc.Ucred.Uid != uint32(os.Geteuid()) || process.Eproc.Pcred.P_ruid != uint32(os.Getuid()) {
		return empty, errors.New("Controller Process Account Is Unconfirmed")
	}
	raw, err := unix.SysctlRaw("kern.procargs2", int(pid))
	if err != nil || len(raw) < 6 || len(raw) > 4194304 {
		return empty, errors.New("Controller Process Arguments Are Unavailable")
	}
	count := int(binary.LittleEndian.Uint32(raw[:4]))
	if count < 1 || count > 65536 {
		return empty, errors.New("Controller Argument Count Is Invalid")
	}
	executableEnd := strings.IndexByte(string(raw[4:]), 0)
	if executableEnd < 1 {
		return empty, errors.New("Controller Executable Path Is Missing")
	}
	executable := string(raw[4 : 4+executableEnd])
	offset := 4 + executableEnd
	for offset < len(raw) && raw[offset] == 0 {
		offset++
	}
	arguments := make([]string, 0, count)
	for len(arguments) < count {
		if offset >= len(raw) {
			return empty, errors.New("Controller Argument Record Is Truncated")
		}
		length := strings.IndexByte(string(raw[offset:]), 0)
		if length < 0 {
			return empty, errors.New("Controller Argument Record Is Truncated")
		}
		arguments = append(arguments, string(raw[offset:offset+length]))
		offset += length + 1
	}
	start := fmt.Sprintf("%d:%d", process.Proc.P_starttime.Sec, process.Proc.P_starttime.Usec)
	identity, err := controllerProcessArguments(pid, controllerCurrentAccountID(), start, executable, "", arguments)
	if err != nil || identity.Kind == "" {
		return identity, err
	}
	identity.ExecutableIdentity, err = controllerFileIdentity(executable)
	return identity, err
}

func observeControllerProcess(pid int64) (controllerProcessWatch, error) {
	identity, err := controllerDarwinProcessIdentity(pid)
	if err != nil {
		return nil, err
	}
	queue, err := unix.Kqueue()
	if err != nil {
		return nil, err
	}
	unix.CloseOnExec(queue)
	watch := &controllerDarwinProcess{value: identity, queue: queue}
	var unique [56]byte
	size, _, errno := unix.Syscall6(unix.SYS_PROC_INFO, 2, uintptr(pid), 17, 0, uintptr(unsafe.Pointer(&unique[0])), uintptr(len(unique)))
	if errno == 0 && size == uintptr(len(unique)) { watch.version = binary.LittleEndian.Uint32(unique[32:36]) }
	change := unix.Kevent_t{Ident: uint64(pid), Filter: unix.EVFILT_PROC, Flags: unix.EV_ADD | unix.EV_ONESHOT, Fflags: unix.NOTE_EXIT}
	if _, err := unix.Kevent(queue, []unix.Kevent_t{change}, nil, nil); err != nil {
		watch.close()
		return nil, controllerUnavailable("DARWIN_PROCESS_IDENTITY", "A Same-Account Kernel Process Exit Observation Is Required")
	}
	if err := watch.current(); err != nil {
		watch.close()
		return nil, err
	}
	return watch, nil
}
func (watch *controllerDarwinProcess) identity() controllerProcessIdentity { return watch.value }
func (watch *controllerDarwinProcess) terminate() error {
	if err := watch.current(); err != nil { return err }
	if watch.version == 0 { return controllerUnavailable("DARWIN_PROCESS_CONTROL", "An Exact Native Process Token Is Required For Recovery Handoff") }
	token := [8]uint32{0, uint32(os.Geteuid()), uint32(os.Getegid()), uint32(os.Getuid()), uint32(os.Getgid()), uint32(watch.value.PID), 0, watch.version}
	_, _, errno := unix.Syscall6(unix.SYS_PROC_INFO, 0x11, 0, uintptr(unix.SIGKILL), 0, uintptr(unsafe.Pointer(&token[0])), uintptr(unsafe.Sizeof(token)))
	runtime.KeepAlive(token)
	if errno != 0 { return errno }
	return nil
}
func (watch *controllerDarwinProcess) close() {
	if watch.queue >= 0 {
		unix.Close(watch.queue)
		watch.queue = -1
	}
}
func (watch *controllerDarwinProcess) terminal() (bool, error) {
	if watch.queue < 0 {
		return false, errors.New("Controller Process Observation Is Closed")
	}
	if watch.ended {
		return true, nil
	}
	events := make([]unix.Kevent_t, 1)
	count, err := unix.Kevent(watch.queue, nil, events, &unix.Timespec{})
	if err != nil {
		return false, err
	}
	if count == 0 {
		return false, nil
	}
	event := events[0]
	if event.Flags&unix.EV_ERROR != 0 || event.Filter != unix.EVFILT_PROC || event.Ident != uint64(watch.value.PID) || event.Fflags&unix.NOTE_EXIT == 0 {
		return false, errors.New("Controller Kernel Exit Observation Is Invalid")
	}
	watch.ended = true
	return true, nil
}
func (watch *controllerDarwinProcess) current() error {
	ended, err := watch.terminal()
	if err != nil {
		return err
	}
	if ended {
		return errors.New("Original Controller Is No Longer Live")
	}
	actual, err := controllerDarwinProcessIdentity(watch.value.PID)
	if err != nil {
		return err
	}
	if !sameControllerProcess(watch.value, actual) {
		return errors.New("Original Controller Process Identity Changed")
	}
	return nil
}
func controllerProcessInventory() ([]controllerProcessIdentity, error) {
	processes, err := unix.SysctlKinfoProcSlice("kern.proc.uid", os.Getuid())
	if err != nil {
		return nil, controllerUnavailable("DARWIN_PROCESS_INVENTORY", "The Complete Same-Account Kernel Process Inventory Is Required")
	}
	result := []controllerProcessIdentity{}
	for _, process := range processes {
		if process.Proc.P_pid <= 0 || process.Proc.P_stat == 5 {
			continue
		}
		identity, err := controllerDarwinProcessIdentity(int64(process.Proc.P_pid))
		if err != nil {
			expected := controllerProcessIdentity{PID: int64(process.Proc.P_pid), Start: fmt.Sprintf("%d:%d", process.Proc.P_starttime.Sec, process.Proc.P_starttime.Usec)}
			gone, probeErr := controllerOriginalProcessGone(expected)
			if probeErr != nil {
				return nil, probeErr
			}
			if gone {
				continue
			}
			return nil, err
		}
		if identity.Kind != "" && identity.RuntimePath == "" {
			return nil, errors.New("Controller Launcher Must Settle Before Enrollment")
		}
		if identity.RuntimePath != "" {
			result = append(result, identity)
		}
	}
	return result, nil
}

func controllerOriginalProcessGone(expected controllerProcessIdentity) (bool, error) {
	process, err := unix.SysctlKinfoProc("kern.proc.pid", int(expected.PID))
	if errors.Is(err, unix.ESRCH) {
		return true, nil
	}
	if err != nil {
		return false, err
	}
	if process.Proc.P_pid == 0 {
		return true, nil
	}
	if int64(process.Proc.P_pid) != expected.PID {
		return false, errors.New("Controller Kernel Process ID Changed")
	}
	start := fmt.Sprintf("%d:%d", process.Proc.P_starttime.Sec, process.Proc.P_starttime.Usec)
	return start != expected.Start || process.Proc.P_stat == 5, nil
}
