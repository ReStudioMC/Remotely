package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"golang.org/x/sys/unix"
)

type controllerLinuxProcess struct {
	value      controllerProcessIdentity
	descriptor int
}

func controllerLinuxProcessIdentity(pid int64) (controllerProcessIdentity, error) {
	empty := controllerProcessIdentity{}
	root := filepath.Join("/proc", strconv.FormatInt(pid, 10))
	status, err := readControllerBytes(filepath.Join(root, "status"), 1048576)
	if err != nil {
		return empty, err
	}
	owner := ""
	for _, line := range strings.Split(string(status), "\n") {
		if strings.HasPrefix(line, "Uid:") {
			fields := strings.Fields(line)
			if len(fields) != 5 || fields[1] != fields[2] {
				return empty, errors.New("Controller Process Account Is Ambiguous")
			}
			owner = "uid:" + fields[2]
		}
	}
	if owner != controllerCurrentAccountID() {
		return empty, errors.New("Controller Process Belongs To Another Account")
	}
	stat, err := readControllerBytes(filepath.Join(root, "stat"), 1048576)
	if err != nil {
		return empty, err
	}
	end := strings.LastIndexByte(string(stat), ')')
	if end < 1 {
		return empty, errors.New("Controller Kernel Process Record Is Invalid")
	}
	fields := strings.Fields(string(stat)[end+1:])
	if len(fields) < 20 || fields[0] == "Z" || fields[0] == "X" {
		return empty, errors.New("Controller Process Is Not Live")
	}
	if _, err := strconv.ParseUint(fields[19], 10, 64); err != nil {
		return empty, err
	}
	executable, err := os.Readlink(filepath.Join(root, "exe"))
	if err != nil || !filepath.IsAbs(executable) || strings.HasSuffix(executable, " (deleted)") {
		return empty, errors.New("Controller Executable Is Unconfirmed")
	}
	identity, err := controllerFileIdentity(executable)
	if err != nil {
		return empty, err
	}
	var mapped, named unix.Stat_t
	if err := unix.Stat(filepath.Join(root, "exe"), &mapped); err != nil {
		return empty, err
	}
	if err := unix.Stat(executable, &named); err != nil {
		return empty, err
	}
	if mapped.Dev != named.Dev || mapped.Ino != named.Ino {
		return empty, errors.New("Controller Executable Mapping Changed")
	}
	raw, err := readControllerBytes(filepath.Join(root, "cmdline"), 4194304)
	if err != nil {
		return empty, err
	}
	if len(raw) == 0 || raw[len(raw)-1] != 0 {
		return empty, errors.New("Controller Process Command Is Unavailable")
	}
	arguments := strings.Split(string(raw[:len(raw)-1]), "\x00")
	boot, err := readControllerBytes("/proc/sys/kernel/random/boot_id", 64)
	if err != nil {
		return empty, err
	}
	bootID := strings.TrimSpace(string(boot))
	if !controllerActivationPattern.MatchString(bootID) {
		return empty, errors.New("Controller Kernel Boot Identity Is Invalid")
	}
	return controllerProcessArguments(pid, owner, bootID+":"+fields[19], executable, identity, arguments)
}

func observeControllerProcess(pid int64) (controllerProcessWatch, error) {
	before, err := controllerLinuxProcessIdentity(pid)
	if err != nil {
		return nil, err
	}
	descriptor, err := unix.PidfdOpen(int(pid), 0)
	if err != nil {
		return nil, controllerUnavailable("LINUX_PROCESS_IDENTITY", "A Readable PIDFD Is Required To Retire The Original Controller")
	}
	watch := &controllerLinuxProcess{value: before, descriptor: descriptor}
	if err := watch.current(); err != nil {
		watch.close()
		return nil, err
	}
	return watch, nil
}

func (watch *controllerLinuxProcess) identity() controllerProcessIdentity { return watch.value }
func (watch *controllerLinuxProcess) terminate() error {
	if err := watch.current(); err != nil { return err }
	return unix.PidfdSendSignal(watch.descriptor, unix.SIGKILL, nil, 0)
}
func (watch *controllerLinuxProcess) close() {
	if watch.descriptor >= 0 {
		unix.Close(watch.descriptor)
		watch.descriptor = -1
	}
}
func (watch *controllerLinuxProcess) terminal() (bool, error) {
	if watch.descriptor < 0 {
		return false, errors.New("Controller Process Observation Is Closed")
	}
	events := []unix.PollFd{{Fd: int32(watch.descriptor), Events: unix.POLLIN}}
	_, err := unix.Poll(events, 0)
	for errors.Is(err, unix.EINTR) {
		_, err = unix.Poll(events, 0)
	}
	if err != nil {
		return false, err
	}
	if events[0].Revents&(unix.POLLNVAL|unix.POLLERR) != 0 {
		return false, errors.New("Controller PIDFD Observation Failed")
	}
	return events[0].Revents&(unix.POLLIN|unix.POLLHUP) != 0, nil
}
func (watch *controllerLinuxProcess) current() error {
	ended, err := watch.terminal()
	if err != nil {
		return err
	}
	if ended {
		return errors.New("Original Controller Is No Longer Live")
	}
	actual, err := controllerLinuxProcessIdentity(watch.value.PID)
	if err != nil {
		return err
	}
	if !sameControllerProcess(watch.value, actual) {
		return errors.New("Original Controller Process Identity Changed")
	}
	return nil
}

func controllerProcessInventory() ([]controllerProcessIdentity, error) {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil, err
	}
	result := []controllerProcessIdentity{}
	for _, entry := range entries {
		pid, err := strconv.ParseInt(entry.Name(), 10, 64)
		if err != nil || pid <= 0 {
			continue
		}
		status, err := os.ReadFile(filepath.Join("/proc", entry.Name(), "status"))
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return nil, controllerUnavailable("LINUX_PROCESS_INVENTORY", "The Complete Same-Account Process Inventory Is Not Readable")
		}
		own := false
		for _, line := range strings.Split(string(status), "\n") {
			if strings.HasPrefix(line, "Uid:") {
				fields := strings.Fields(line)
				if len(fields) != 5 {
					return nil, errors.New("Controller Process Inventory Has An Invalid Account Record")
				}
				own = fields[1] == strconv.Itoa(os.Getuid()) || fields[2] == strconv.Itoa(os.Geteuid())
			}
		}
		if !own {
			continue
		}
		raw, err := os.ReadFile(filepath.Join("/proc", entry.Name(), "cmdline"))
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil || len(raw) > 4194304 {
			return nil, controllerUnavailable("LINUX_PROCESS_INVENTORY", "A Same-Account Process Command Cannot Be Inspected")
		}
		if !strings.Contains(string(raw), "restudio.rebase.process.ManagedProcessController") && !strings.Contains(string(raw), "restudio.rebase.process.ManagedProcessDetachedLauncherMain") && !strings.Contains(string(raw), "LocalServerController") && !strings.Contains(string(raw), "restudio.rebase.localcontrol.") {
			continue
		}
		identity, err := controllerLinuxProcessIdentity(pid)
		if err != nil {
			return nil, fmt.Errorf("Controller Process Inventory Requires Recovery: %w", err)
		}
		if identity.RuntimePath == "" {
			return nil, errors.New("Controller Launcher Must Settle Before Enrollment")
		}
		result = append(result, identity)
	}
	return result, nil
}

func controllerOriginalProcessGone(expected controllerProcessIdentity) (bool, error) {
	boot, err := readControllerBytes("/proc/sys/kernel/random/boot_id", 64)
	if err != nil {
		return false, err
	}
	bootID := strings.TrimSpace(string(boot))
	if !controllerActivationPattern.MatchString(bootID) {
		return false, errors.New("Controller Kernel Boot Identity Is Invalid")
	}
	if !strings.HasPrefix(expected.Start, bootID+":") {
		return true, nil
	}
	raw, err := readControllerBytes(filepath.Join("/proc", strconv.FormatInt(expected.PID, 10), "stat"), 1048576)
	if errors.Is(err, os.ErrNotExist) {
		return true, nil
	}
	if err != nil {
		return false, err
	}
	end := strings.LastIndexByte(string(raw), ')')
	if end < 1 {
		return false, errors.New("Controller Kernel Process Record Is Invalid")
	}
	fields := strings.Fields(string(raw)[end+1:])
	if len(fields) < 20 {
		return false, errors.New("Controller Kernel Process Record Is Invalid")
	}
	if _, err := strconv.ParseUint(fields[19], 10, 64); err != nil {
		return false, err
	}
	return bootID+":"+fields[19] != expected.Start || fields[0] == "Z" || fields[0] == "X", nil
}
