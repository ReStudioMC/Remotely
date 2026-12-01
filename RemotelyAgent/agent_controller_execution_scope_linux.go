package main

import (
	"bytes"
	"errors"
	"fmt"
	"golang.org/x/sys/unix"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const executionSuffix = ""

func scopedExecutionEnrollment(_ *controllerAccountIdentity, path string) ([]byte, string, error) {
	return readScopedExecutionDocument(path)
}

func (a *scopedExecutionAuthority) requirePartition(_ scopedExecutionEnrollmentRecord) error {
	return errors.New("Scoped Execution Partition Requires Windows")
}

func scopedPrivatePath(path string, directory bool) error {
	if directory {
		return controllerPrivateRoot(path)
	}
	return controllerSecretPath(path)
}
func lockScopedHost(path string) (func(), error)                { return controllerFileLockWait(path, false) }
func (s *scopedExecutionSelection) matchesImage(id string) bool { return id == s.javaID }
func (a *scopedExecutionAuthority) validStorage(s *scopedExecutionSelection) bool {
	return bytes.Equal(bytes.TrimSpace(s.Storage), []byte("[]"))
}
func executionEnvironment(java, runtimeDir string) ([]string, error) {
	return controllerHostEnvironment(java)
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
	authority.closeRequests = func() { _ = authority.requests.Close() }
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

func executionControllerArgs(pid int) ([]string, error) {
	raw, err := readControllerBytes(filepath.Join("/proc", strconv.Itoa(pid), "cmdline"), 1<<20)
	if err != nil || len(raw) == 0 || raw[len(raw)-1] != 0 {
		return nil, errors.New("Scoped Execution Peer Command Is Unavailable")
	}
	return strings.Split(string(raw[:len(raw)-1]), "\x00"), nil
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

func (authority *scopedExecutionAuthority) seal(account *controllerAccountIdentity) error { return nil }
