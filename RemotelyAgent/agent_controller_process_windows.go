package main

import (
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"unicode/utf16"
	"unsafe"

	"golang.org/x/sys/windows"
)

type controllerWindowsProcess struct {
	value  controllerProcessIdentity
	handle windows.Handle
}

func controllerPowerShell(script string) ([]byte, error) {
	return controllerWindowsPowerShell(script, true)
}

func controllerPowerShellQuery(script string) ([]byte, error) {
	return controllerWindowsPowerShell(script, false)
}

func controllerWindowsPowerShell(script string, enrolled bool) ([]byte, error) {
	directory, err := windows.GetSystemDirectory()
	if err != nil {
		return nil, err
	}
	executable := filepath.Join(directory, "WindowsPowerShell", "v1.0", "powershell.exe")
	if err := controllerSecurePath(executable, false); err != nil {
		return nil, err
	}
	environment, err := controllerWindowsEnvironment(executable, enrolled)
	if err != nil {
		return nil, err
	}
	units := utf16.Encode([]rune("$ProgressPreference='SilentlyContinue'; " + script))
	encoded := make([]byte, len(units)*2)
	for index, value := range units {
		binary.LittleEndian.PutUint16(encoded[index*2:], value)
	}
	return runControllerHostWithEnvironment(executable, environment, "-NoProfile", "-NonInteractive", "-EncodedCommand", base64.StdEncoding.EncodeToString(encoded))
}

func controllerWindowsCommandLine(handle windows.Handle) (string, error) {
	var needed uint32
	windows.NtQueryInformationProcess(handle, windows.ProcessCommandLineInformation, nil, 0, &needed)
	header := uint32(unsafe.Sizeof(windows.NTUnicodeString{}))
	for attempt := 0; attempt < 3; attempt++ {
		if needed < header || needed > 131072 {
			return "", errors.New("Controller Process Command Size Is Invalid")
		}
		buffer := make([]byte, needed)
		err := windows.NtQueryInformationProcess(handle, windows.ProcessCommandLineInformation, unsafe.Pointer(&buffer[0]), uint32(len(buffer)), &needed)
		if err != nil {
			if needed > uint32(len(buffer)) {
				continue
			}
			return "", err
		}
		value := (*windows.NTUnicodeString)(unsafe.Pointer(&buffer[0]))
		base := uintptr(unsafe.Pointer(&buffer[0]))
		address := uintptr(unsafe.Pointer(value.Buffer))
		length := uintptr(value.Length)
		if length == 0 || length%2 != 0 || value.Length > value.MaximumLength || address < base+uintptr(header) || address > base+uintptr(len(buffer)) || length > base+uintptr(len(buffer))-address {
			return "", errors.New("Controller Process Command Bounds Are Invalid")
		}
		units := unsafe.Slice(value.Buffer, length/2)
		for _, unit := range units {
			if unit == 0 {
				return "", errors.New("Controller Process Command Contains A Null")
			}
		}
		command := string(utf16.Decode(units))
		runtime.KeepAlive(buffer)
		return command, nil
	}
	return "", errors.New("Controller Process Command Changed During Inspection")
}

func (watch *controllerWindowsProcess) readIdentity(handle windows.Handle) (controllerProcessIdentity, error) {
	pid := watch.value.PID
	empty := controllerProcessIdentity{}
	ended, err := windows.WaitForSingleObject(handle, 0)
	if err != nil || ended != uint32(windows.WAIT_TIMEOUT) {
		return empty, errors.New("Controller Process Is Not Live")
	}
	var creation, exit, kernel, userTime windows.Filetime
	if err := windows.GetProcessTimes(handle, &creation, &exit, &kernel, &userTime); err != nil {
		return empty, fmt.Errorf("Controller Process Creation Time Is Unavailable: %w", err)
	}
	created := uint64(creation.HighDateTime)<<32 | uint64(creation.LowDateTime)
	start := strconv.FormatUint(created, 10)
	account, err := watch.account(handle)
	if err != nil {
		return empty, err
	}
	if account != controllerCurrentAccountID() {
		return empty, errors.New("Controller Process SID Changed")
	}
	path := make([]uint16, 32768)
	length := uint32(len(path))
	if err := windows.QueryFullProcessImageName(handle, 0, &path[0], &length); err != nil || length == 0 || length >= uint32(len(path)) {
		return empty, errors.New("Controller Process Image Is Unavailable")
	}
	executable := windows.UTF16ToString(path[:length])
	storage, err := controllerStoragePath("java", executable)
	if err != nil {
		return empty, fmt.Errorf("Controller Process Executable Storage Is Unavailable: %w", err)
	}
	command, err := controllerWindowsCommandLine(handle)
	if err != nil {
		return empty, fmt.Errorf("Controller Process Command Is Unavailable: %w", err)
	}
	arguments, err := windows.DecomposeCommandLine(command)
	if err != nil {
		return empty, err
	}
	ended, err = windows.WaitForSingleObject(handle, 0)
	if err != nil || ended != uint32(windows.WAIT_TIMEOUT) {
		return empty, errors.New("Controller Exited During Process Admission")
	}
	identity, err := controllerProcessArguments(pid, account, start, executable, storage.VolumeSerial+":"+storage.FileID, arguments)
	if err != nil {
		return empty, err
	}
	if identity.Kind == "" && len(arguments) == 2 && strings.HasPrefix(arguments[1], "@") {
		path := strings.TrimPrefix(arguments[1], "@")
		if filepath.IsAbs(path) && filepath.Clean(path) == path && filepath.Base(path) == "controller-child.args" {
			proof, err := controllerWindowsObject(path, false, false)
			if err != nil {
				return empty, err
			}
			proof.close()
			identity.Kind = "PROCESS_CONTROLLER"
			identity.RuntimePath = filepath.Dir(path)
		}
	}
	return identity, nil
}

func (watch *controllerWindowsProcess) account(handle windows.Handle) (string, error) {
	var token windows.Token
	if err := windows.OpenProcessToken(handle, windows.TOKEN_QUERY, &token); err != nil {
		if err == windows.ERROR_ACCESS_DENIED {
			return "", controllerUnavailable("WINDOWS_PROCESS_IDENTITY", "Windows Denied Direct Query Access To The Controller Process Token")
		}
		return "", fmt.Errorf("Controller Process Token Is Unavailable: %w", err)
	}
	defer token.Close()
	user, err := token.GetTokenUser()
	if err != nil {
		return "", fmt.Errorf("Controller Process Token User Is Unavailable: %w", err)
	}
	return user.User.Sid.String(), nil
}

func observeControllerProcess(pid int64) (controllerProcessWatch, error) {
	if pid < 1 || pid > 4294967295 {
		return nil, errors.New("Controller Process ID Is Invalid")
	}
	handle, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.SYNCHRONIZE, false, uint32(pid))
	if err != nil {
		return nil, controllerUnavailable("WINDOWS_PROCESS_IDENTITY", "A Same-Account Process Handle With Query And Synchronize Access Is Required")
	}
	watch := &controllerWindowsProcess{value: controllerProcessIdentity{PID: pid}, handle: handle}
	value, err := watch.readIdentity(handle)
	if err != nil {
		watch.close()
		return nil, err
	}
	watch.value = value
	if err := watch.current(); err != nil {
		watch.close()
		return nil, err
	}
	return watch, nil
}
func (watch *controllerWindowsProcess) identity() controllerProcessIdentity { return watch.value }
func (watch *controllerWindowsProcess) close() {
	if watch.handle != 0 {
		windows.CloseHandle(watch.handle)
		watch.handle = 0
	}
}
func (watch *controllerWindowsProcess) terminal() (bool, error) {
	if watch.handle == 0 {
		return false, errors.New("Controller Process Observation Is Closed")
	}
	state, err := windows.WaitForSingleObject(watch.handle, 0)
	if err != nil {
		return false, err
	}
	if state == windows.WAIT_OBJECT_0 {
		return true, nil
	}
	if state != uint32(windows.WAIT_TIMEOUT) {
		return false, errors.New("Controller Process Observation Failed")
	}
	return false, nil
}
func (watch *controllerWindowsProcess) current() error {
	actual, err := watch.readIdentity(watch.handle)
	if err != nil {
		return err
	}
	if !sameControllerProcess(watch.value, actual) {
		return errors.New("Original Controller Process Identity Changed")
	}
	return nil
}

func (watch *controllerWindowsProcess) terminate() error {
	handle, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.SYNCHRONIZE|windows.PROCESS_TERMINATE, false, uint32(watch.value.PID))
	if err != nil { return err }
	defer windows.CloseHandle(handle)
	identity, err := watch.readIdentity(handle)
	if err != nil { return err }
	if !sameControllerProcess(watch.value, identity) { return errors.New("Original Controller Process Identity Changed") }
	return windows.TerminateProcess(handle, 1)
}

func controllerOriginalPorts(discovery *controllerLegacyDiscovery) error {
	query := windows.NewLazySystemDLL("iphlpapi.dll").NewProc("GetExtendedTcpTable")
	if err := query.Find(); err != nil {
		return err
	}
	found := map[int]bool{discovery.Port: false, discovery.StreamPort: false}
	for _, family := range []uint32{2, 23} {
		size := uint32(0)
		query.Call(0, uintptr(unsafe.Pointer(&size)), 0, uintptr(family), 3, 0)
		for attempt := 0; attempt < 3; attempt++ {
			if size < 4 || size > 16*1024*1024 {
				return errors.New("Controller Port Owner Table Exceeds Its Bound")
			}
			buffer := make([]byte, size)
			status, _, _ := query.Call(uintptr(unsafe.Pointer(&buffer[0])), uintptr(unsafe.Pointer(&size)), 0, uintptr(family), 3, 0)
			if status == uintptr(windows.ERROR_INSUFFICIENT_BUFFER) {
				continue
			}
			if status != 0 {
				return errors.New("Controller Port Owner Table Is Unavailable")
			}
			rowSize, portOffset, pidOffset, stateOffset := 24, 8, 20, 0
			if family == 23 {
				rowSize, portOffset, pidOffset, stateOffset = 56, 20, 52, 48
			}
			count := uint64(binary.LittleEndian.Uint32(buffer[:4]))
			if count > uint64((len(buffer)-4)/rowSize) {
				return errors.New("Controller Port Owner Table Is Invalid")
			}
			for index := 0; index < int(count); index++ {
				row := buffer[4+index*rowSize : 4+(index+1)*rowSize]
				port := int(binary.BigEndian.Uint16(row[portOffset : portOffset+2]))
				if _, selected := found[port]; selected && binary.LittleEndian.Uint32(row[pidOffset:pidOffset+4]) == uint32(discovery.PID) && binary.LittleEndian.Uint32(row[stateOffset:stateOffset+4]) == 2 {
					found[port] = true
				}
			}
			runtime.KeepAlive(buffer)
			break
		}
		if found[discovery.Port] && found[discovery.StreamPort] {
			return nil
		}
	}
	return errors.New("Controller Ports Do Not Belong To The Recorded Process")
}

func controllerOriginalProcessGone(expected controllerProcessIdentity) (bool, error) {
	if expected.PID < 1 || expected.PID > 4294967295 {
		return false, errors.New("Controller Process ID Is Invalid")
	}
	handle, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.SYNCHRONIZE, false, uint32(expected.PID))
	if errors.Is(err, windows.ERROR_INVALID_PARAMETER) {
		return true, nil
	}
	if err != nil {
		return false, err
	}
	defer windows.CloseHandle(handle)
	state, err := windows.WaitForSingleObject(handle, 0)
	if err != nil {
		return false, err
	}
	if state == windows.WAIT_OBJECT_0 {
		return true, nil
	}
	if state != uint32(windows.WAIT_TIMEOUT) {
		return false, errors.New("Controller Process Observation Failed")
	}
	var creation, exit, kernel, user windows.Filetime
	if err := windows.GetProcessTimes(handle, &creation, &exit, &kernel, &user); err != nil {
		return false, err
	}
	start := strconv.FormatUint(uint64(creation.HighDateTime)<<32|uint64(creation.LowDateTime), 10)
	return start != expected.Start, nil
}
